# Tool loop audit for #7218

December 18, 2026 · [Issue and discussion](https://github.com/langchain4j/langchain4j/issues/7218) · [Plan](PLAN.md) · [Prior cumulative reviews](cumulative-review.md) · [Local PR draft](PR.md)

**Request changes.** The four AI Service styles now use a shared asynchronous loop. The 127-module unit build and configured Revapi checks passed. Project Spotless failed in two modules. The integration runs reported 16 failures or errors and two incomplete classes. The most serious issues can affect real tool side effects. I reproduced a double transfer on approval resume, a tool running after a subscriber error, and missing or incorrect rollback through a retained framework API. Each of those tests passed on the upstream base.

**Snapshot scope.** The checkout changed while isolated tests were running. This report does not evaluate subsequent fixes or claim they still fail. It covers the working tree captured at `1e428b069`, including all 40 locally modified tracked files and the untracked PR draft. The baseline is `98887945e`, the merge base and local `upstream/main` and `origin/main`. The diff spans 18 commits plus local work, 55 production and 54 test Java files, seven tutorial files and the planning material. The tracked diff's SHA-256 from `git diff --binary 98887945e` was `40ad86a62ee42b54ecb2c35220163bea9e7e87d87fabcdb199cf1e0d85384a0d`.

I built independent copies and added regression probes only in disposable test trees. Probe failures below are separate from failures in the repository's suites. Line numbers refer to the audited working tree. Java references below start in [service](../../langchain4j/src/main/java/dev/langchain4j/service/), [tool](../../langchain4j/src/main/java/dev/langchain4j/service/tool/) or [loop](../../langchain4j/src/main/java/dev/langchain4j/service/tool/loop/). I made no implementation, test, formatting, Git history or remote changes in the checkout.

[Findings](#findings-in-priority-order) · [Task review](#task-by-task-assessment) · [Compatibility](#compatibility-ledger) · [Deprecation dates](#deprecation-history-of-the-lost-signatures) · [Internal and nonpublic members](#internal-annotations-and-declaring-class-visibility) · [Checks](#project-wide-verification) · [Runnable examples](#reproduction-appendix)

## Findings in priority order

### 1. Critical · One approval can run the same tool twice

**Confirmed regression in Task 04.** [DefaultAiServices.java, lines 1739–1764](../../langchain4j/src/main/java/dev/langchain4j/service/DefaultAiServices.java#L1739) and [ToolService.java, lines 1777–1788](../../langchain4j/src/main/java/dev/langchain4j/service/tool/ToolService.java#L1777).

The blocking adapter retains the list returned by `ChatMemory.messages()` across provider lookup. A list can be an unmodifiable **live view**. The bridge treats an absent marker in that list as proof that this caller already claimed the suspension. Another resume can consume the marker during lookup. The outer invocation then takes the framework fast path and executes the same approved request again. This violates the [single-use guarantee](../../docs/docs/tutorials/tool-approval.md#L319).

**Probe.** Return `Collections.unmodifiableList(history)` over a `CopyOnWriteArrayList` and require approval for a transfer. In the outer resume's provider, trigger a second resume once with the same approval and let it finish. No parallel writes or timing assumptions are needed. Upstream executed one transfer and declined one resume. The branch executed **two transfers**. The future path shares the setup. The reproduction exercised blocking.

**Change requested.** Capture immutable history before the pre-check and callbacks. Make the bridge distinguish a claim acquired by the framework from an ordinary core resume without inferring ownership from mutable history. Test both styles and retain the existing framework-first claim test.

### 2. High · Publisher overflow allows new work after the terminal error

**Confirmed regression in Task 05.** [AiServiceStreamingEventPublisher.java, lines 246–247, 302–305, 332–342 and 435–438](../../langchain4j/src/main/java/dev/langchain4j/service/AiServiceStreamingEventPublisher.java#L246), [DefaultToolLoopRunner.java, lines 656–660 and 714–716](../../langchain4j/src/main/java/dev/langchain4j/service/tool/loop/DefaultToolLoopRunner.java#L656).

The runner receives cancellation from `whenCancelled`. A full Mutiny Zero buffer can signal `onError` and terminate without invoking that callback. The termination hook stops model and validation resources, while the runner can continue from `onIntermediateResponse`. The old publisher checked the tube before dispatch.

**Probe.** Give the event publisher a buffer of one, request one event, emit two partials and then a complete response requesting an unannounced credit. Use a direct tool executor. Upstream stopped at `model 1 → partial → error`. The branch produced **`model 1 → partial → error → credit → model 2`**. The error was the expected overflow exception.

**Change requested.** Stop an active run when the delivery channel fails independently. Coordinate the listener and subscriber terminal signals so an existing runner error stays primary. Assert zero new tools or model calls and test cleanup of any earlier eager work.

### 3. High · Framework-prepared tools can lose the registered undo action

**Two confirmed regressions in Tasks 04 and 06.** [ToolService.java, lines 1824–1833 and 2206–2220](../../langchain4j/src/main/java/dev/langchain4j/service/tool/ToolService.java#L1824), [DefaultToolLoopRunner.java, lines 93–100 and 178–188](../../langchain4j/src/main/java/dev/langchain4j/service/tool/loop/DefaultToolLoopRunner.java#L93).

The bridge transfers the prepared context to a new `ToolService`. Its `guardedTools` registry is empty. The annotated-action priority check consults that registry, so a test calling a round directly on the original service passes while the actual dispatch method loses the action.

| Blocking framework probe through `executeInferenceAndToolsLoop` | Upstream | Audited tree |
|---|---|---|
| Register `reserve`, `@CompensateFor("reserve") release` and a failing `pay`. Build the context from the same specifications and executors without descriptors. Enable compensation. | `reserve → pay → release` | `reserve → pay` |
| Copy the prepared descriptor, replace only its programmatic compensator and invoke the action received by the registration callback. | Annotated undo | Programmatic undo |

**Change requested.** Carry the effective registered annotation into the prepared tools before handing them to the runner. Keep the framework's executor and guardrail bindings. Exercise both variants through the retained dispatch methods. The Task 06 outcome and PR draft overstate the preserved precedence.

### 4. High · A synchronous input guardrail can cancel the request and the tool still runs

**Runner contract gap in Tasks 03d–03e.** [ToolExecutionRound.java, lines 562–580 and 647–659](../../langchain4j/src/main/java/dev/langchain4j/service/tool/ToolExecutionRound.java#L562). This concerns the newly exposed runner contract. The underlying synchronous guardrail path predates the branch.

**Probe.** With no policy, compensation disabled and a counting credit tool, have the input guardrail cancel the supplied cancellation future and then return success. The run was canceled in all three profiles. Both `sync()` and `asyncDecisionsOnly()` invoked the executor once. The `async()` control invoked it zero times. A check before entering the guardrail cannot cover cancellation during validation.

**Change requested.** Check cancellation at the transition from validation to actual synchronous execution. Preserve the distinction between a skipped call and one that ran and threw. Verify zero effects, a cancellation result in memory and no follow-up on all profiles.

### 5. High · Delayed rollback rewrites the wrong turn after window eviction

**Task 05 finding 67 and C6 remain incomplete.** [ToolTurnMemory.java, lines 51–65](../../langchain4j/src/main/java/dev/langchain4j/service/tool/loop/ToolTurnMemory.java#L51), [tools guide](../../docs/docs/tutorials/tools.md#L2467).

**Probe.** Fill a six-message window with two equal user, tool-call and credit-result triples. Cancel the second turn while it waits for its follow-up. Pause its undo, append an equal third turn so the first is evicted, then release undo. The retained user objects have distinct identities. All three profiles left the canceled result as `credited` and marked **the later result** rolled back. There was no concurrent write during the cleanup read and write.

The equal-prefix check runs before the unique-identity lookup. The shifted history therefore looks like the old prefix. Prefer retained identity when unique, verify the reply and decline ambiguous matches when only copies remain. Test a shifted equal prefix and an ambiguous copied store. This is a memory attribution error. The probe did not establish that the wrong external action ran.

### 6. High · An already claimed asynchronous resume can lose every result

**Task 03f and Task 04 findings 56 and 62.** [DefaultToolLoopRunner.java, lines 61–64 and 371–378](../../langchain4j/src/main/java/dev/langchain4j/service/tool/loop/DefaultToolLoopRunner.java#L61), [ToolService.java, lines 1733–1772](../../langchain4j/src/main/java/dev/langchain4j/service/tool/ToolService.java#L1733).

**Probe.** Use the two-call fixture in `FrameworkToolLoopTest`. Complete `startResumeAsync`, cancel the supplied future and only then enter `resumeInferenceAndToolsLoopAsync`. No tool ran, the marker was gone and the stored result IDs remained `[]` after ten seconds instead of `["1", "2"]`. The runner returns before constructing a run, so no repair is registered. The bridge explicitly tells frameworks to skip their own repair for cancellation.

**Change requested.** When the framework has already consumed the mark, own missing-result repair even for a pre-canceled request. Preserve the fast exit for fresh or unclaimed requests. Assert exactly one result per call before dispatch and during execution.

### 7. Medium · A static provider returning no tools weakens a per-turn call limit

**Confirmed regression in Tasks 03c and 04.** [ToolService.java, lines 1299–1305](../../langchain4j/src/main/java/dev/langchain4j/service/tool/ToolService.java#L1299), [ToolRoundDecider.java, lines 199–202 and 388](../../langchain4j/src/main/java/dev/langchain4j/service/tool/policy/ToolRoundDecider.java#L199) and `LimitCallsPolicy.java:58–67`.

**Probe.** Use a static provider returning an empty list, `limitCalls("weather", 2)`, a two-message window, a counting unknown-tool handler and three successive weather requests. Upstream called the handler twice. The branch called it **three times**. The empty context drops call history once memory evicts the earlier request. The existing empty-provider test enables approval, which forces a regular context.

**Change requested.** Keep per-invocation history for policies even when they cannot suspend. Test an empty static provider, empty dynamic provider and a non-approving policy. This limit is distinct from the model round budget.

### 8. Medium · The provider can invalidate the captured approval configuration

**C8 remains incomplete.** [ToolService.java, lines 1269–1290 and 1374–1386](../../langchain4j/src/main/java/dev/langchain4j/service/tool/ToolService.java#L1374), `DefaultAiServices.java:2333–2336` and `ToolLoopRequest.java:630–631`.

**Probe.** Build with `requireApprovalForAll()`. Inside a static provider clear the live service policy and return no tools. Both blocking and future invocations failed with `methodKey cannot be null or blank` instead of suspending the unknown request. The equality shortcut sees matching flags before lookup but delegates to a path that reads the live flag again afterward. The empty context then loses its method key.

**Change requested.** Carry the captured approval flag through resolution and context creation, including paths that preserve framework overrides. Test mutation during lookup as well as before invocation. The probe failed before execution.

### 9. Medium · An executor that accepts and throws can trigger callbacks after termination

**Task 05 and C11, final delivery path.** [TokenStreamDelivery.java, lines 127–138](../../langchain4j/src/main/java/dev/langchain4j/service/TokenStreamDelivery.java#L127) and [AiServiceTokenStream.java, lines 391–423 and 516–559](../../langchain4j/src/main/java/dev/langchain4j/service/AiServiceTokenStream.java#L391).

**Probe.** Delay the decorated runner's result with a future. Buffer a partial response behind an output guardrail. Let the response processor accept the first task normally and throw after accepting the final handoff. A queued task produced `error → validation → partial`. An inline task produced `validation → partial → answer → error`. This requires an unusual executor plus a delayed result. Other submissions already guard against this pattern.

**Change requested.** Use one ownership decision for the submitted task and scheduling failure before invoking callbacks. Assert no partials after an error and no error after successful completion.

### 10. Low · An explicit gatekeeper exception loses its identity

**Task 03b and D22.** [ToolCallResponseVerdict.java, lines 24–31](../../langchain4j/src/main/java/dev/langchain4j/service/tool/loop/ToolCallResponseVerdict.java#L24) promises the exact instance. `DefaultToolLoopRunner.java:428,621` unwraps an explicit `CompletionException`. A synchronous gatekeeper returning `fail(new CompletionException("denied", cause))` delivered the underlying `IllegalArgumentException` to `handle`. Preserve the supplied verdict error across completion stages or explicitly document the exception to that guarantee. Test object identity and suppressed errors.

## Inherited limitations

These cases should stay distinct from new regressions. The first two failed in both upstream and branch probes with inline model delivery.

- **Undelivered approval after a committed write reports failure.** In `DefaultToolLoopRunner.java:695–707,758–775,819–822`, failed-write repair filters for `RECORDED_OUTCOME`. Suspensions use `NOT_COMPLETED_TEXT`. A store that persists the marked AI message and then throws leaves a pending approval the user never received. Throwing before persistence left no mark in either tree. Reconcile the exact persisted marker without executing tools or masking the write failure. C5 covers removal of an existing mark, a different operation.
- **Cancellation during validation after a reprompt.** A TokenStream draft triggers a reprompt that credits an account and returns final text. Cancel inside validation of that text and drain the controlled executor. Both trees produced `credit → validating → canceled` with no undo. The original run retains late cancellation, while the finished reprompt has a separate undo list. See `StreamingToolLoopAdapter.java:87,112,353–356,441`, `DefaultToolLoopRunner.java:163,431–446` and [the cancellation guarantee](../../docs/docs/tutorials/tools.md#L2476). Cover the interval after the retry tool finishes, in addition to cancellation while it runs.
- **Partial offset announcements.** The [known follow-up](task-06-verify-and-document.md#after-opening-the-pr) remains. Announcing A at position 1 and then receiving [A, B] can run A twice and attribute its first result to B. `ToolLoopRound.java:191–234` accepts the in-range offset and switches to zero-based positions for a partially announced response. I traced this recorded preexisting issue without rerunning it. The PR draft flags it. Filing is conditional on a later request.

## Task-by-task assessment

The original issue asks for a single implementation, pluggable model invocation, unchanged observable behavior, retirement of low-level steps and framework reuse. The issue discussion explicitly describes the two round-limit corrections. The plan also accepts new experimental API and other behavior changes. Those decisions go beyond a literal reading of “no public API change” and “no behavior change.” Reviewers should approve them explicitly.

| Task | Result and evidence |
|---|---|
| [01 · Baseline](task-01-establish-baseline.md) | The return-style matrix, approval and reprompt paths, framework inputs and characterization tests are present. The baseline missed live views, downstream buffer overflow and descriptor-free framework compensation. I compared those directly with upstream. |
| [02 · Round limits](task-02-correct-round-limits.md) | Pass. Dedicated commits `9e3966db9` and `5c67656b9`. All 20 boundary tests passed. A text answer after the final allowed round succeeds. A further tool round fails before side effects. The latest announcement waits for a new distinct position or completion under upstream #7340. That supersedes the original “both start before completion” example. |
| [03 · Shared driver](task-03-build-shared-driver.md) | One progression loop owns round decisions. `ToolLoopRound` owns announcements and eligibility, `ToolExecutionRound` owns individual calls and settlement, and `CanceledRunCleanup` handles cancellation. The old per-adapter loops are gone. The plan deliberately places the runner in a subpackage, so some low-level methods remain public internal API. |
| [03a · API](task-03a-api-surface.md) | The request checks start modes and reuse exclusions. Experimental inputs have builders, copied lists and hidden implementations. The three known endings are sealed individually. The parent result remains extensible by design. See finding 10 for a public contract mismatch. |
| [03b · Synchronous execution](task-03b-sync-loop.md) | First request, supplied response, transformed follow-ups, dynamic tools, search, immediate return, memory and token aggregation are centralized. Limit and policy gatekeepers precede custom checks. Findings 4 and 10 qualify cancellation and error behavior. |
| [03c · Policy, compensation and reuse](task-03c-policy-suspension-compensation.md) | The normal cases cover suspension before side effects, guardrail identity, per-invocation reuse, observer ordering and rollback. Findings 3 and 7 affect the bridge and policy counts. Also see both inherited failure cases. |
| [03d · Execution profiles](task-03d-async-profiles.md) | The three profiles separate memory, validation and decision contracts. All 24 profile tests passed. The new cancellation probe exposes a gap between validation and dispatch in the two synchronous execution paths. |
| [03e · Announcements and cancellation](task-03e-eager-starts-and-cancellation.md) | All 126 announcement tests passed. Registration precedes dispatch, duplicated positions do not release the held call, and cancellation need not wait for a final response. Findings 2, 4 and 5 remain. Truncation comes from upstream. No separate change to the retired async loop for #6711 is necessary here. |
| [03f · Resume](task-03f-resume.md) | Direct runner claim, stale checks, asynchronous read cancellation, marker removal and retry repair are present. Bridge cases 1 and 6 break the single-use and missing-result guarantees. |
| [03g · Framework proof](task-03g-framework-proof-and-wrap-up.md) | All 53 tests in the three framework classes passed. The public runner accepts an external model invoker and guarded tools and initiates the second request. The simulations do not prove the legacy prepared-context variants in findings 3 and 6. No live Quarkus application was exercised. |
| [04 · Blocking and future](task-04-migrate-blocking-and-future.md) | Both delegate through the retained override points. First model calls remain outside the runner, and tool-aware reprompts bypass overrides and use the decorator. Findings 1, 3, 6, 7 and 8 prevent compatibility sign-off. |
| [05 · Streaming](task-05-migrate-streaming-adapters.md) | Shared preparation and runner delegation are present. The 81 streaming adapter tests passed. Overflow, cancellation and final handoff still have gaps in findings 2, 4, 5 and 9. |
| [06 · Retirement and verification](task-06-verify-and-document.md) | Partial. Obsolete steps were removed or narrowed, temporary APIs deprecated, and seven guides updated. The PR draft identifies material behavior changes. Revisit compensation precedence, approval snapshot and cancellation guarantees. Repository formatting fails. See verification for integration coverage. The offset issue remains a post-PR action. |

### Downstream call sites

I rechecked three files at the plan's pinned Quarkus LangChain4j revision `664934343`. [AiServiceMethodImplementationSupport](https://github.com/quarkiverse/quarkus-langchain4j/blob/66493434367c88341ace0e3950c8b33e4447fbe5/core/runtime/src/main/java/io/quarkiverse/langchain4j/runtime/aiservice/AiServiceMethodImplementationSupport.java#L838-L890) builds descriptors, guardrail keys and invocation executors. Its [stream parameters](https://github.com/quarkiverse/quarkus-langchain4j/blob/66493434367c88341ace0e3950c8b33e4447fbe5/core/runtime/src/main/java/io/quarkiverse/langchain4j/runtime/aiservice/AiServiceMethodImplementationSupport.java#L912-L926) use retained properties. [ToolApprovalSupport](https://github.com/quarkiverse/quarkus-langchain4j/blob/66493434367c88341ace0e3950c8b33e4447fbe5/core/runtime/src/main/java/io/quarkiverse/langchain4j/runtime/aiservice/ToolApprovalSupport.java#L286-L305) calls the blocking `startResume`. [ToolAwareRepromptExecutor](https://github.com/quarkiverse/quarkus-langchain4j/blob/66493434367c88341ace0e3950c8b33e4447fbe5/core/runtime/src/main/java/io/quarkiverse/langchain4j/runtime/aiservice/ToolAwareRepromptExecutor.java#L92-L118) delegates tool-bearing reprompts through the retained blocking entry point and counts rounds separately. Findings 3 and 6 demonstrate risks for consumers of those internal APIs. They do not establish that this exact downstream revision takes the descriptor-free or pre-canceled asynchronous path.

### Prior review disposition

I compared the recorded decisions with current code, tests and the draft. A passing test for the original example does not cover all combinations. I did not independently replay every historical intermediate commit or every old IntelliJ inspection.

| Review | What remains relevant |
|---|---|
| [03e](task-03e-review.md), [03f](task-03f-review.md) | Registration, executor handoff, cancellation cleanup, observer failure ordering, asynchronous read cancellation, claim release and replacement reconciliation are implemented. Findings 4–6 show additional boundaries around those decisions. |
| [03g](task-03g-review.md) | Missing-service documentation, same-service reuse, invocation identity, rejection of extra memory/providers, null-element checks, copy semantics and framework proof are present. Finding 3 reaches the old API through a different route. |
| [04](task-04-review.md) | Both claim orders and cancellation during execution have coverage. Finding 56's ownership inference and finding 62's advice to skip framework writes remain unsafe in findings 1 and 6. The compensation priority test needs to cross the bridge. |
| [05](task-05-review.md) | Initial submission failures, provider error delivery, response processing, the single-worker reprompt and context restoration have targeted coverage. Finding 67 remains open for shifted equal histories. The final delivery handoff in finding 9 is adjacent to the earlier rejection work. A failed initial suspension write is distinct from finding 68's cancellation case. |
| [C1–C19](cumulative-review.md#implementation-follow-up) | Settlement, positional correlation, same-invocation reuse, decorator copies, immediate results, subscriber validation, resume listener lifecycle and controlled scheduling are visible. Revisit C6 and C8. Extend C11's ownership rule to final delivery. C12 and C13 have executable regression coverage and explicit compatibility notes. |
| [D1–D31](cumulative-review.md#second-cumulative-review-2026-12-18) | Registrar replacement, WARN logging, interrupted waits, negative limits, failed conversions and model exception identity have coverage. The redundant cancellation input is gone (D18). The position mapping, stale-provider test, timeouts and real incompatible guardrail case are present (D19, D25–D31). D22's new exact-error wording conflicts with finding 10. The Task 06 outcome supersedes the older “D18 waits” status in the Task 05 outcome. |

## Compatibility ledger

### Binary and source compatibility

I compared public and protected JVM member descriptors with `javap -protected -s` for the two changed modules against separately compiled upstream classes and the published 1.25.0 jars. I found no missing supported public or protected member in either comparison. Core lost no public or protected descriptor on a public class. Revapi excludes `@Internal` via [the parent POM](../../langchain4j-parent/pom.xml#L626). External consumers can still link to those classes.

The main module lost **two public nested types** and **31 old method descriptors on surviving public types relative to 1.25.0**. Against upstream the method count is **33**. These counts include narrowed visibility and replaced signatures, and exclude methods of the two removed types.

| Internal family | Against 1.25.0 | Additional difference against upstream |
|---|---|---|
| `AiServiceTokenStreamParameters` and `Builder` | Eight methods removed. Getters and setters for `toolSpecifications`, `effectiveTools`, `availableTools`, `toolExecutors`. | None |
| `ToolExecutionRound` | `failBeforeRethrow` removed, `skippedOnCancellation` narrowed. | `skipOnCancellation` removed. |
| `ToolService` nested types | `NextChatRequest` and `CombinedToolResults` removed. | None |
| `ToolService` result handling | Both context-based `processToolResults` overloads, `saveResultsOfFailedRoundAsync`, `startTool`, `executeTool` and map-based `fireToolExecutedEventsOfFailedRound` narrowed. Removed `processToolResultsOfFailedRound`, three-argument `fireEventsOfFailedRound` and `combineToolResultsCollectingErrors`. | None |
| `ToolService` persistence and request preparation | Removed both `persistToolResultsAndResolveMessages` overloads, the `Sync` variant, `resolveMessagesForNextRequest` and both `prepareNextChatRequest` overloads. | None |
| `ToolService` compensation | Removed both `collectCompensableRound` signatures, `compensateCollectedRoundAsync` and map-based `compensateIfNeeded`. Both `compensateOnCancellation` signatures changed, including the async version. | `settleTruncatedRoundAsync` lost the final emitter argument. |

Old binaries can see `NoSuchMethodError`, `IllegalAccessError` or `NoClassDefFoundError`. Recompilation exposes the same calls as source breaks. The six legacy dispatch methods, six prepared-tool or reprompt helpers and six remaining stream getter/setter pairs have removal deprecations. Previously compiled callers of retained descriptors still link. Removal warnings may fail a build using `-Werror`. The ignored error handlers remain ignored.

The experimental loop package, `CompensatedToolExecution`, configuration and runner fields and the default `GuardrailService.executeGuardrailsWithAsyncReprompts` method expand the API. The new default supports existing implementations. Core adds internal guardrail and validation helpers. The framework entry point is deliberate. Internal step exposure remains a trade-off of crossing package boundaries. No Revapi exclusion was added.

### Deprecation history of the lost signatures

**15 of the 31 affected methods in 1.25.0 were already deprecated.** Of those, 12 were deleted and three became package-private. The other **16 methods and both removed nested types had no prior deprecation**. The two additional upstream-only losses also had no deprecation. None of the 15 earlier annotations set `forRemoval = true`.

I checked the published 1.25.0 source jar, the upstream base, the release tags and the history of the declarations. Dates below distinguish when the annotation entered the source from the first release tag containing it. The deprecation column gives the annotation's literal `since` value. The API itself can be older.

| Affected members | Change here | Deprecated since | Added to source | First published version identified |
|---|---|---|---|---|
| `AiServiceTokenStreamParameters.toolSpecifications()` and `Builder.toolSpecifications(List)` | 2 deleted | `1.12.0` | [Feb 23, 2026](https://github.com/langchain4j/langchain4j/commit/68178d398a4227fe48d0ef160f6a478569c004ef) | [1.12.1, Mar 5, 2026](https://github.com/langchain4j/langchain4j/blob/1.12.1/langchain4j/src/main/java/dev/langchain4j/service/AiServiceTokenStreamParameters.java) |
| `effectiveTools`, `availableTools` and `toolExecutors` getters and matching builder setters | 6 deleted | `1.13.0` | [Mar 20, 2026](https://github.com/langchain4j/langchain4j/commit/573dbeb13bfa984fb8412daf751f1bf9050e40da) | [1.13.0, Apr 9, 2026](https://github.com/langchain4j/langchain4j/blob/1.13.0/langchain4j/src/main/java/dev/langchain4j/service/AiServiceTokenStreamParameters.java) |
| `ToolService.startTool` and `executeTool` taking an executor map | 2 narrowed | `1.25.0` | [Dec 1, 2026](https://github.com/langchain4j/langchain4j/commit/b6f4283db94d891cfea6d735c07177d8bcc7358b) | [1.25.0, Dec 10, 2026](https://github.com/langchain4j/langchain4j/blob/1.25.0/langchain4j/src/main/java/dev/langchain4j/service/tool/ToolService.java) |
| `ToolService.processToolResults` taking a request list and result map | 1 narrowed | `1.25.0` | [Dec 9, 2026](https://github.com/langchain4j/langchain4j/commit/897255fc2a35acbd5bc2ee2ba45b29a86d4d004c) | 1.25.0, Dec 10, 2026 |
| `ToolService.prepareNextChatRequest`, `compensateIfNeeded` and `collectCompensableRound` taking a result map, plus `combineToolResultsCollectingErrors(Map)` | 4 deleted | `1.25.0` | [Dec 9, 2026](https://github.com/langchain4j/langchain4j/commit/897255fc2a35acbd5bc2ee2ba45b29a86d4d004c) | 1.25.0, Dec 10, 2026 |

The `toolSpecifications` annotation says **1.12.0**. The local release tags and [Maven Central version history](https://repo.maven.apache.org/maven2/dev/langchain4j/langchain4j/maven-metadata.xml) jump from 1.11.15 to **1.12.1**, where both annotations are present. The 1.25.0 deprecations had only one published release of notice before this proposed change.

**All remaining losses in the binary table had no prior deprecation.** In particular, the `Collection` overload of `prepareNextChatRequest`, the `Outcome` overloads of `processToolResults` and `collectCompensableRound`, all persistence methods, both old cancellation signatures, both failed-round event helpers, the failed-round result and save helpers, `resolveMessagesForNextRequest`, `compensateCollectedRoundAsync`, all affected `ToolExecutionRound` members, and the `NextChatRequest` and `CombinedToolResults` types carried no warning. The upstream-only `settleTruncatedRoundAsync` signature and `skipOnCancellation` also carried none. Deprecating a method that returns a type does not deprecate the type itself.

**Retained warnings are separate.** The stream's argument and execution error handler getters and setters already carry `@Deprecated(since = "1.26.0")` on upstream main. They were not deprecated in 1.25.0. This branch adds `forRemoval = true`. The other four retained stream property pairs and the six existing loop dispatch methods first receive removal warnings here. The six temporary helpers are new and deprecated on arrival. The former replacement for the eight deleted stream methods, `toolServiceContext`, is itself now marked for removal. Long-term consumers should plan around `ToolLoopRunner`.

### Internal annotations and declaring-class visibility

**All 16 previously undeprecated method losses relative to 1.25.0 were on public classes annotated `@Internal`.** Seven methods also carried the annotation directly. Nine relied on the declaring class alone. **Zero of the 16** were on nonpublic classes, and **zero** were outside the internal API. The two lost public types are counted separately below. This classification uses the **old declarations**, before removal or narrowing.

| Prior coverage | Count | Affected methods from 1.25.0 |
|---|---:|---|
| Direct `@Internal` on the method and on [`ToolService`](https://github.com/langchain4j/langchain4j/blob/1.25.0/langchain4j/src/main/java/dev/langchain4j/service/tool/ToolService.java) | 7 | `processToolResultsOfFailedRound`, six-argument `persistToolResultsAndResolveMessages` ending in `Runnable`, `compensateCollectedRoundAsync`, the old `compensateOnCancellation` and `compensateOnCancellationAsync` signatures, `saveResultsOfFailedRoundAsync`, map-based `fireToolExecutedEventsOfFailedRound` |
| Declaring class only, `ToolService` | 7 | `processToolResults` taking `Outcome`, five-argument `persistToolResultsAndResolveMessages`, `persistToolResultsAndResolveMessagesSync`, `resolveMessagesForNextRequest`, `prepareNextChatRequest` taking `Collection`, `collectCompensableRound` taking `Outcome`, three-argument `fireEventsOfFailedRound` |
| Declaring class only, [`ToolExecutionRound`](https://github.com/langchain4j/langchain4j/blob/1.25.0/langchain4j/src/main/java/dev/langchain4j/service/tool/ToolExecutionRound.java) | 2 | `failBeforeRethrow`, `skippedOnCancellation` |

Of those 16, four became package-private (`processToolResults` taking `Outcome`, `saveResultsOfFailedRoundAsync`, `fireToolExecutedEventsOfFailedRound` and `skippedOnCancellation`). The other 12 old signatures disappeared, including replacements with different parameters. **Counting only those 12**, five were annotated directly and seven through their class alone.

**The two public records** `ToolService.NextChatRequest` and `ToolService.CombinedToolResults` were public members of the annotated `ToolService`. Neither record had its own `@Internal` annotation. They count toward the enclosing-type total. The enclosing annotation is a statement of API scope. Java does not copy it onto nested types. Including the two records gives **18 previously undeprecated losses** against 1.25.0, seven directly annotated and eleven covered only by a declaring or enclosing class. Record constructors, accessors and generated methods are not counted a second time.

**Upstream-only delta.** The seven-argument `ToolService.settleTruncatedRoundAsync` had a direct `@Internal`. `ToolExecutionRound.skipOnCancellation` was covered only by the class. Against `98887945e`, the method counts therefore become **8 direct and 10 class-only**. With the two public records, the counts are **8 direct and 12 class-only**. None is in a nonpublic class.

#### Separate inventory of nonpublic implementation classes

For completeness, I checked named nonpublic classes in the changed sources with `javap -p -v`. These losses are **outside** the public-class totals above. The table groups removed types as units, without counting their generated methods or individual implementation details again. It also includes nonprivate members removed or narrowed on surviving nonpublic classes. Anonymous classes, synthetic bridges and private helper churn are excluded.

| Nonpublic owner in 1.25.0 | Members lost or narrowed without prior deprecation | Prior internal status |
|---|---|---|
| Package-private `AiServiceStreamingResponseHandler` | Old constructor, `resume(ToolApprovalResponse)`, `unknownToolCallPosition(Set, int)` | Class annotated |
| Package-private `ToolAwareRepromptExecutor` | Old `wrap` and `wrapAsync` overloads taking a prepared `ToolServiceContext` and a `Function` | Class annotated |
| Package-private final `StreamingToSynchronousChatExecutor` in core | Constructor taking `StreamingToSynchronousBuilder` changed from protected to package-private | Class annotated |
| Private `DefaultAiServices.ResumeSetup` | Removed `started(ResumeStart)`, `memoryId()`, `commonGuardrailParam()`, `chatRequest()`. Narrowed `response()`, `invocationContext()`, `suspendedAiMessage()` | Enclosing `DefaultAiServices` annotated |
| Package-private `ToolExecutionRoundCall` | `withResult(ToolExecutionResult)` | No direct or class annotation |

This gives **14 members on five surviving nonpublic types** relative to 1.25.0. Six were on annotated classes, seven on a private record inside an annotated class and one on an unannotated package-private record. None was directly annotated. Relative to upstream, add `AiServiceStreamingResponseHandler.cancelRound()` (class annotated) and `TokenStreamCancellation.startRound(AiServiceStreamingResponseHandler)` (unannotated package-private class), giving **16 members on six nonpublic types**.

**Seven private nested types also disappeared** in both comparisons. All were inside an `@Internal` outer class and none was directly annotated. They were `AiServiceStreamingEventPublisher.Loop` and its `InflightRound`, `StartedRound` and `StartedCall` records, `AiServiceStreamingResponseHandler.StartedTool`, `DefaultAiServices.ReviewInput` and `ToolService.AsyncToolLoop`. The review input now lives in `ToolApprovalReviewInput`. The package-private and private changes can affect same-package code or reflection, but do not remove an externally accessible supported API.

### Functional compatibility

The following changes are separate from the unintended failures above. The [draft](PR.md) describes the main user-facing changes. Code depending on the old outcomes should be tested before upgrading.

| Area | Observable change and migration impact |
|---|---|
| Round budget | Blocking and future accept a final answer at the boundary. Streaming still announces over-budget requests but prevents eager side effects and reports failure with the complete response. Budgets remain per loop. Reprompts and resumes start fresh, and the previously accepted suspended round is not charged again. Negative limits remain effectively unlimited for AI Services. |
| Built configuration (C8) | Replacing handlers, transformer, executor, policy, approver, approval settings, compensation or budget on a retained builder or service no longer reliably changes a built service. Rebuild or replace its config to apply new restrictions. Callbacks are captured by reference. Registrar, tools, providers and execution callbacks remain live through supported registration paths. Streaming captures search and guardrail service. The temporary blocking and future bridge also uses live preparation. See finding 8. |
| Framework overrides and providers | Decorate the runner to observe reprompts. Ordinary and resumed calls retain the old dispatch hooks. A resume override may now receive still-marked history. Providers can run before a competing claim fails. The invocation memory ID wins. A TokenStream resolves static providers per start, on the starting thread. Publisher lookup follows preparation and may use its completing worker. A provider's explicit completion wrapper survives in TokenStream, while the publisher exposes its cause. |
| Tool sets and policy | Reprompts reuse the initial tools. A tool first discovered later can be unknown on a streaming reprompt. Async search now uses a tool worker. A policy can suspend unknown calls even without a provider. An unknown tool has no executor to guard. Approved inputs are not validated a second time. See finding 7 for the non-approving policy gap. |
| Validation and events (C12, C13) | An incompatible publisher guardrail result now produces subscriber and listener errors instead of hanging. Timeouts and retry behavior can change. A canceled future or publisher resume after the start event now emits one cancellation event. Remove compensating lifecycle workarounds. Cancellation before the pre-check finishes stays silent. A failed claim after start can emit start then error. |
| Streaming failures and scheduling | Missing announced positions now fail even on deferred paths. Direct model throws use TokenStream error delivery. A failed intermediate callback settles the round. A tool error can remain primary with executor rejection suppressed. Fatal callback errors may escape or be logged. Built-in guardrail retries can release the draft delivery thread and finish elsewhere. Stale approval and changed-source errors arrive on start, with different behavior under `ignoreErrors()`. |
| Cancellation and memory | Cleanup can outlive cancellation. Recorded denials and errors survive. Interrupted output validation uses replacement text in memory and events and reserves raw output for undo. A framework supplying an augmented model message must retain the stored original for turn matching. Ambiguous turn repair is intended to skip the edit, subject to finding 5. |
| Direct internal collection mutation | `ToolService.java:1412–1438,4163–4169` exposes specification and executor collections but resolves registered tools from `guardedTools`. A framework mutating the returned map can no longer assume the next invocation picks up that replacement. Replacing the `lookup` executor in the returned map changed the next context upstream. The branch retained the original executor. Use registration methods. |

## Code quality, naming and documentation

- `finishRun`, `startRound`, `settleFailedCalls`, `HeldBackToolCall` and `PendingToolCall` make useful distinctions. The profile implementations prevent four independent control flows. The changed production lines have one over-120 exception, the approved 133-character builder message. The loop test classes have bounded waits.
- `DefaultToolLoopRunner.Run` combines scheduling, claims, storage, recovery and completion for most of a 1,061-line file. The hardest state to verify is the combination of `currentRound`, `isRoundCollected` and `unanswered`. Recording who owns a claim and which reply was durably stored would make findings 1 and 6 easier to prevent. Keep one progression loop.
- `ToolService` still spans 4,216 lines. The overloads named `createContext` and `createContextForLoop` hide whether approval comes from captured or live settings. Make that source explicit. `ToolLoopConfig.toolApprovalEnabled()` and `isToolApprovalEnabled()` have different meanings despite similar names. The former is the raw switch. Consider `explicitToolApprovalEnabled()` before the API ships. `requestForResume` should express claim ownership in its inputs.
- The seven guides cover the budget, framework handoff and major behavior changes. Qualify “partial responses” in `AiServiceTokenStreamParameters.java:291` as unbuffered responses. Guarded text can be replayed by the response processor at `AiServiceTokenStream.java:516–520`. Keep the same guardrail service on the prepared context and captured configuration for reuse. Reconcile the draft and plan claims about compensation precedence and capture after findings 3 and 8. Keep the existing offer to restore the eight older stream methods.

## Project-wide verification

I used the Maven 3.9.16 wrapper on macOS arm64. JDK 25 activates the largest reactor, including the JDK-specific modules. The separate JDK 21 run targeted the modules in the plan. Counts overlap. Unit totals use Maven execution summaries, including the second `langchain4j-test` pass without the main library, which reuses XML report names.

| Check | Result |
|---|---|
| Full unit reactor, JDK 25 | **Pass**. 127/127 projects successful. 17,275 test executions, 17,148 passed, 127 skipped, no errors or failures. Includes 5,214 in main, 864 in agentic, the 390 guardrail cases and the publisher TCKs. All 679 tests across 15 loop suites passed. |
| Affected 17-module verify, JDK 21 | **Pass for the selection**. 11,882 executions, 570 skipped, zero failures or errors. The package filters selected 348 main and 170 agentic integration cases. The broader JDK 25 run covered all 599 main integration cases, with 244 passing and 355 skipped. Do not sum these runs. |
| Project integration tests, JDK 25 | **Fail**. The initial serial reactor had 118 successes, five failed projects and four downstream skips. Across 624 XML reports from the reactor and targeted follow-ups, 9,957 test executions yielded 5,895 passes, 4,046 skips, 10 failures and 6 errors. The counts include the isolated Vespa case and exclude incomplete workers and audit probes. |
| Project Spotless 3.12.0 | **Fail**. The regular profile failed in core. The full diagnostic traversal visited 127 modules. Five core files and 35 main-module files need formatting. All 59 new Java files passed the separate plan-only check. |
| Project Revapi 0.15.1 | **Pass with a baseline caveat**. All 127 projects succeeded in the separate verify run. 125 Revapi goals, 108 comparisons, 107 with an old artifact. The internal `langchain4j-docu-chatbot-updater` had no resolvable release and compared against an empty baseline. Other noncomparisons were parent, BOM and integration-test projects. Both changed artifacts compared against 1.25.0. |
| Aggregate Javadoc and packages | **Pass**. Packaging and `javadoc:aggregate` succeeded across the JDK 25 reactor. A separate scan of 109 non-test snapshot jars outside the integration-test tree found no split class packages. Only the main jar contains the new loop package. |
| Patch hygiene | **Pass**. `git diff --check 98887945e` was clean. No formatter apply goal ran. |

### Integration results and limits

**Of 16 failures and errors in Failsafe reports, 13 reproduced on the upstream base and three were database setup errors.** A skipped test or class with no completed report counts as unverified. The main service module had 244 passes and 355 skips. Agentic had 30 passes and 140 skips. Neither had a reported failure. I counted each module and XML class name once across the serial reactor, timeout recoveries and supplemental storage checks. The upstream controls are excluded.

- **Vespa** timed out after 1,200 seconds in the supplemental run. I isolated `VespaEmbeddingStoreIT.should_return_correct_score` on both revisions. Both timed out at `EmbeddingStoreWithoutMetadataIT.java:364` after waiting five minutes for one searchable embedding and finding zero. Only that local test has a completed report. The other local cases remain unverified. All nine cloud cases skipped.

- **Db2** could not start. The registry reported no Linux arm64 image for `icr.io/db2_community/db2:12.1.2.0`. `Db2HibernateEmbeddingStoreIT` reported a container fetch error. `Db2HibernateEmbeddingStoreRemovalIT` hit the 600-second worker limit retrying the same image and produced no XML result.
- **Infinispan** exceeded the initial 300-second worker limit. Rerunning the remaining two classes with the CI timeout reported 113 tests, two skips and no failures or errors. The filtering class alone took 1,111 seconds.

- **Hibernate with Oracle** failed `OracleHibernateEmbeddingStoreIT.should_find_with_min_score`. The shared test expected two results near the minimum-score threshold and got one. The same assertion failed at `EmbeddingStoreWithoutMetadataIT.java:338` on the upstream base.
- **Hibernate with SQL Server** failed to start both `SQLServerHibernateEmbeddingStoreRemovalIT` and `SQLServerHibernateEmbeddingStoreIT` when rerun in separate JVMs. Testcontainers reported an amd64 image on an arm64 machine, connection resets during JDBC prelogin and a startup timeout after about 240 seconds for each. These are setup errors. I could not verify application behavior on that database.
- **Elasticsearch** exceeded the initial worker timeout. The four completed classes and three remaining classes rerun with the CI timeout all passed their enabled cases.
- **Chroma V2** had seven assertion failures. The expected and returned floating-point vectors differed by small amounts, for example `0.04754343` versus `0.047543433`. The same seven test names and failure messages matched exactly in the upstream XML. The failures in `ChromaEmbeddingStoreV2IT` were `should_add_embedding`, `should_add_embedding_with_id`, `should_add_embedding_with_segment`, `should_add_embedding_with_segment_with_metadata`, `should_add_multiple_embeddings`, `should_add_multiple_embeddings_with_segments` and `should_add_multiple_embeddings_with_ids_and_segments`.
- **MCP transport** had two failures and two errors under Podman. In `DockerMcpTransportIT`, `executeABiggerTool` timed out during initialization, `executeTool` had a null executor, `executeToolWithWrongArgument` got a null-pointer exception instead of the expected tool exception and `verifyToolSpecifications` found zero tools instead of two. The upstream run reproduced all four exception types and messages. The logs show tool discovery timing out. They do not establish the underlying cause.
- **MCP timeout recovery.** The serial run's 300-second worker timeout interrupted the core MCP module. I selected the 30 classes missing XML reports and the two downstream MCP integration suites with the CI timeout of 7,200 seconds. All 77 core MCP classes reported results across the two runs. Of 498 tests, 21 skipped and none failed. Four `McpAgentIT` tests skipped. The transport failures above are separate.

The four downstream skips in the serial run were MCP transport, agentic MCP, Hibernate Milvus and the Jackson 3 integration-test module. I ran the first three in follow-up checks. The Jackson 3 module has no separate Failsafe IT classes. Its unit phase passed in the full reactor.

The first integration-only experiment selected just `ValidationUtilsTest` and failed the core JaCoCo threshold. The full unit run supplied the coverage, and normal verification passed that check. A subsequent parallel integration run produced three WireMock bind errors on port 8083. They affected `JdkHttpClientTimeoutIT.should_timeout_on_read_sync`, `JdkHttpClientTimeoutIT.should_not_time_out_on_read_async_when_read_timeout_is_zero` and `OkHttpClientTimeoutIT.should_not_time_out_on_read_sync_when_read_timeout_is_zero`. The serial rerun passed all four timeout tests in each of JDK, OkHttp and Apache. I stopped the duplicate parallel run after the collision. These were test setup failures, with no evidence tying them to the tool loop.

The first serial run used the [CI exclusions](../../.github/workflows/main.yaml#L315) for Azure AI Search, Jlama, LocalAI, Milvus, Ollama, Oracle and Vespa. A supplemental run selected the six storage modules for Azure AI Search, both Milvus integrations, Hibernate Milvus, Oracle and Vespa using local containers and disabling external database connections. I retained CI's exclusions for Jlama, LocalAI and Ollama integrations, which depend on local models, a running service or model downloads and persistent image creation. All three modules participated in the unit and Revapi runs. Live-provider checks, including `AiServicesWithToolsIT`, skipped when credentials were unavailable. The full provider and CI JDK matrices remain unverified.

### Spotless inventory

The repository uses an [`origin/main` ratchet](../../langchain4j-parent/pom.xml#L540). The [plan's explicit additions list](PLAN.md#spotless-on-new-files-only) excludes modified upstream files. The [CI workflow](../../.github/workflows/main.yaml#L500) includes them. I cross-checked the module totals against the clean file indexes in the fresh copy. These are whole-file violations. Some concern preexisting lines.

| Module and source set | Files needing formatting, omitting `.java` |
|---|---|
| Core production (3) | `ChatExecutor`, `OutputGuardrailExecutor`, `StreamingToSynchronousChatExecutor` |
| Core tests (2) | `OutputGuardrailExecutorChatRequestTest`, `ValidationUtilsTest` |
| Main production (14) | `AiServiceStreamingEvent`, `AiServiceStreamingEventPublisher`, `AiServiceStreamingResponseHandler`, `AiServiceTokenStream`, `AiServices`, `DefaultAiServices`, `TokenStream`, `ToolAwareRepromptExecutor`, `ToolExecutionRound`, `ToolExecutionRoundCall`, `ToolService`, `ToolServiceResult`, `ToolApprovalMarker`, `ToolSearchService` |
| Main tests (21) | `AiServiceInvocationEventsTest`, `AiServiceStreamingPublisherGuardrailTest`, `AiServiceTokenStreamCompleteResponseProcessingExecutorTest`, `AiServiceTokenStreamEarlyFailuresTest`, `AiServiceTokenStreamTest`, `AiServiceToolCallMemoryTest`, `AiServiceToolCompensationTest`, `GuardrailServiceTest`, `MethodKeyResolutionTest`, `OutputGuardrailChatRequestTest`, `ToolExecutionRoundAsyncFailuresTest`, `ToolServiceTest`, `FrameworkToolLoopTest`, `ToolApprovalCancellationTest`, `ToolApprovalEventsTest`, `ToolApprovalInputGuardrailsTest`, `ToolApprovalIntegrityTest`, `ToolApprovalOutputGuardrailsTest`, `ToolApprovalRetrievalTest`, `ToolApprovalTokenStreamTest`, `ToolApprovalToolSourcesTest` |

### Reproduction commands

Run from a fresh copy with the same working files and `origin/main` as the baseline. The Revapi run reused the full unit build's coverage. The serial integration command isolated Failsafe from the already completed unit and coverage checks. The ordinary Spotless command is authoritative. The `-fn` diagnostic run enumerated all modules despite formatting errors, so its exit code is unsuitable for a gate.

```sh
# JDK 25
./mvnw -B -ntp -T4 -fae -DembeddingsSkipDownload test
./mvnw -B -ntp -T3 -fae -DembeddingsSkipDownload -DskipTests package javadoc:aggregate
./mvnw -B -ntp -fae -T3 -DskipTests -DskipITs -DembeddingsSkipDownload -Dmaven.javadoc.skip=true verify
./mvnw -B -ntp -o -Pspotless validate
./mvnw -B -ntp -o -Pspotless -fn validate
./mvnw -B -ntp -fae -Djacoco.skip=true -Dtest=ValidationUtilsTest -Dsurefire.failIfNoSpecifiedTests=false \
  -DskipAzureAiSearchITs -DskipJlamaITs -DskipLocalAiITs -DskipMilvusITs -DskipOllamaITs \
  -DskipOracleITs -DskipVespaITs -Dfailsafe.timeout=300 -Dmaven.javadoc.skip=true -Dtinylog.writer.level=info verify

# JDK 21
./mvnw -B -ntp -pl langchain4j,langchain4j-agentic,langchain4j-test,integration-tests/integration-tests-guardrails \
  -am -fae -Dspotless.skip=true \
  '-Dit.test=dev.langchain4j.agentic.**.*IT,dev.langchain4j.service.**.*IT,dev.langchain4j.guardrail.**.*IT' \
  -Dfailsafe.failIfNoSpecifiedTests=false verify
```


For the additional Failsafe checks I selected the unfinished test classes by name with `-Dit.test`, `-am` and `-Dfailsafe.failIfNoSpecifiedTests=false`. I raised the timeout to 7,200 seconds for MCP, Elasticsearch and Infinispan. Hibernate used separate selections for the other databases, a 600-second timeout for Db2 and separate 300-second workers for SQL Server. The six extra storage modules used a 1,200-second timeout. Of the 18 projects in that supplemental reactor, 17 succeeded and Vespa timed out. Use [CI's 7,200-second setting](../../.github/workflows/main.yaml#L317) for a fresh full run to avoid the shorter worker limits.

## Reproduction appendix

These six tests isolate the regressions in findings 1, 2, 3 and 7 and the internal map change in the compatibility ledger. I ran each against the merge base and the working tree in separate copies. For another comparison, place the selected classes in their declared packages under `langchain4j/src/test/java` in a disposable copy. They use the project's existing test dependencies. They expect the upstream behavior.

```sh
./mvnw -B -ntp -o -pl langchain4j -am -Dsurefire.failIfNoSpecifiedTests=false \
  '-Dtest=LiveHistoryResumeAuditTest,PublisherOverflowAuditTest,FrameworkRollbackAuditTest,ToolLoopCompensationPriorityAuditTest,EmptyProviderAuditTest,ExecutorMapAuditTest' test
```

<details>
<summary>1 · Competing approval resumes · LiveHistoryResumeAuditTest.java</summary>

```java
package dev.langchain4j.service;

import static dev.langchain4j.test.mock.MockChatModel.toolCall;
import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.memory.ChatMemory;
import dev.langchain4j.service.tool.ToolProviderResult;
import dev.langchain4j.service.tool.policy.ToolApprovalResponse;
import dev.langchain4j.service.tool.policy.ToolApprovalStateException;
import dev.langchain4j.service.tool.policy.ToolCallPolicy;
import dev.langchain4j.test.mock.MockChatModel;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class LiveHistoryResumeAuditTest {
    interface Assistant {
        Result<String> chat(String message);

        Result<String> resume(ToolApprovalResponse response);
    }

    private static class TransferTool {
        private final AtomicInteger executions = new AtomicInteger();

        @Tool
        String transfer() {
            executions.incrementAndGet();
            return "Done";
        }
    }

    private static class LiveMemory implements ChatMemory {
        private final List<ChatMessage> history = new CopyOnWriteArrayList<>();

        @Override
        public Object id() {
            return "default";
        }

        @Override
        public void add(ChatMessage message) {
            history.add(message);
        }

        @Override
        public List<ChatMessage> messages() {
            return Collections.unmodifiableList(history);
        }

        @Override
        public void clear() {
            history.clear();
        }
    }

    @Test
    void overlapping_resumes_execute_an_approved_tool_only_once() {
        var tool = new TransferTool();
        var resumeDuringLookup = new AtomicReference<Runnable>(() -> {});
        var declined = new AtomicInteger();
        var call = AiMessage.from(toolCall("transfer", Map.of()));
        var answer = AiMessage.from("Complete");
        var assistant = AiServices.builder(Assistant.class)
                .chatMemory(new LiveMemory())
                .chatModel(MockChatModel.thatResponds(call, answer, answer))
                .toolCallPolicy(ToolCallPolicy.requireApprovalForAll())
                .tools(tool)
                .toolProvider(input -> {
                    resumeDuringLookup.getAndSet(() -> {})
                            .run();
                    return new ToolProviderResult(List.of());
                })
                .build();
        var response = assistant.chat("Pay")
                .toolApprovalRequest()
                .approveAll();
        Runnable resume = () -> {
            try {
                assistant.resume(response);
            } catch (ToolApprovalStateException expected) {
                declined.incrementAndGet();
            }
        };

        resumeDuringLookup.set(resume);
        resume.run();

        assertThat(tool.executions).hasValue(1);
        assertThat(declined).hasValue(1);
    }
}
```

</details>

<details>
<summary>2 · Publisher overflow · PublisherOverflowAuditTest.java</summary>

```java
package dev.langchain4j.service;

import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatModelStreamingEvent;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.CompleteResponse;
import dev.langchain4j.model.chat.response.PartialResponse;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicInteger;
import mutiny.zero.TubeConfiguration;
import mutiny.zero.ZeroPublisher;
import org.junit.jupiter.api.Test;

class PublisherOverflowAuditTest {
    interface Assistant {
        Flow.Publisher<AiServiceStreamingEvent> events(String message);
    }

    private final List<String> trace = new CopyOnWriteArrayList<>();

    private final class Account {
        @Tool
        String credit() {
            trace.add("credit");
            return "done";
        }
    }

    @Test
    void publisher_overflow_stops_tool_dispatch() {
        var calls = new AtomicInteger();
        var model = new StreamingChatModel() {
            @Override
            public Flow.Publisher<ChatModelStreamingEvent> chat(ChatRequest request) {
                var index = calls.incrementAndGet();
                trace.add("model %d".formatted(index));
                return ZeroPublisher.create(new TubeConfiguration(), tube -> {
                    if (index == 1) {
                        tube.send(new PartialResponse("a"));
                        tube.send(new PartialResponse("b"));
                        var credit = ToolExecutionRequest.builder()
                                .id("1")
                                .name("credit")
                                .arguments("{}")
                                .build();
                        tube.send(new CompleteResponse(ChatResponse.builder()
                                .aiMessage(AiMessage.from(credit))
                                .build()));
                    } else {
                        tube.send(new CompleteResponse(ChatResponse.builder()
                                .aiMessage(AiMessage.from("Done"))
                                .build()));
                    }
                    tube.complete();
                });
            }
        };
        var assistant = AiServices.builder(Assistant.class)
                .streamingChatModel(model)
                .tools(new Account())
                .executeToolsConcurrently(Runnable::run)
                .streamingBufferSize(1)
                .build();
        var errors = new CopyOnWriteArrayList<Throwable>();
        assistant.events("Credit")
                .subscribe(new Flow.Subscriber<>() {
                    @Override
                    public void onSubscribe(Flow.Subscription subscription) {
                        subscription.request(1);
                    }

                    @Override
                    public void onNext(AiServiceStreamingEvent event) {
                        trace.add("partial");
                    }

                    @Override
                    public void onError(Throwable failure) {
                        trace.add("error");
                        errors.add(failure);
                    }

                    @Override
                    public void onComplete() {
                        trace.add("complete");
                    }
                });

        assertThat(errors)
                .singleElement()
                .isInstanceOfSatisfying(IllegalStateException.class, error -> assertThat(error)
                        .hasMessageContaining("overflow buffer is full"));
        assertThat(trace).containsExactly("model 1", "partial", "error");
    }
}
```

</details>

<details>
<summary>3 · Missing annotated action · FrameworkRollbackAuditTest.java</summary>

```java
package dev.langchain4j.service.tool;

import static dev.langchain4j.test.mock.MockChatModel.toolCall;
import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.agent.tool.CompensateFor;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.model.chat.request.ChatRequestParameters;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.service.AiServiceContext;
import dev.langchain4j.test.mock.MockChatModel;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class FrameworkRollbackAuditTest {

    interface Assistant {
        String chat(String message);
    }

    private static class Actions {
        private final List<String> calls = new ArrayList<>();

        @Tool
        String reserve() {
            calls.add("reserve");
            return "reserved";
        }

        @CompensateFor("reserve")
        void release() {
            calls.add("release");
        }

        @Tool
        String pay() {
            calls.add("pay");
            throw new IllegalStateException("insufficient funds");
        }
    }

    @Test
    void a_framework_context_with_the_registered_executors_keeps_annotated_rollback() {
        var context = AiServiceContext.create(Assistant.class);
        context.chatModel = MockChatModel.thatResponds("done");
        var actions = new Actions();
        var service = context.toolService;
        service.compensateOnToolErrors(true);
        service.tools(List.<Object>of(actions));
        service.executionErrorHandler((error, input) -> ToolErrorHandlerResult.text(error.getMessage()));
        var tools = ToolServiceContext.builder()
                .availableTools(service.toolSpecifications())
                .effectiveTools(service.toolSpecifications())
                .toolExecutors(service.toolExecutors())
                .build();
        var commands = AiMessage.from(toolCall("reserve", Map.of()), toolCall("pay", Map.of()));
        var response = ChatResponse.builder()
                .aiMessage(commands)
                .build();
        var user = UserMessage.from("book");
        service.executeInferenceAndToolsLoop(
                context,
                null,
                response,
                ChatRequestParameters.builder()
                        .build(),
                new ArrayList<ChatMessage>(List.of(user)),
                null,
                InvocationContext.builder()
                        .userMessage(user)
                        .build(),
                tools,
                false);
        assertThat(actions.calls).containsExactly("reserve", "pay", "release");
    }
}
```

</details>

<details>
<summary>3 · Wrong action precedence · ToolLoopCompensationPriorityAuditTest.java</summary>

```java
package dev.langchain4j.service.tool;

import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.agent.tool.CompensateFor;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.model.chat.request.ChatRequestParameters;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.service.AiServiceContext;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;

class ToolLoopCompensationPriorityAuditTest {
    @Test
    @SuppressWarnings("removal")
    void loop_preserves_registered_annotated_action_before_a_framework_action() {
        var calls = new ArrayList<String>();
        var bank = new Object() {
            @Tool
            String credit() {
                return "credited";
            }

            @CompensateFor("credit")
            void undoCredit(ToolExecution execution) {
                calls.add("annotated");
            }
        };
        var service = AiServiceContext.create(ToolLoopCompensationPriorityAuditTest.class);
        var tools = service.toolService;
        tools.tools(List.<Object>of(bank));
        var user = UserMessage.from("transfer");
        var invocation = InvocationContext.builder()
                .userMessage(user)
                .chatMemoryId("default")
                .build();
        var prepared = tools.createContext(invocation, user, List.of(user));
        var credit = prepared.tools()
                .get("credit")
                .toBuilder()
                .compensatingAction(execution -> {
                    calls.add("programmatic");
                    return CompletableFuture.completedFuture(null);
                })
                .build();
        var context = prepared.toBuilder()
                .tools(Map.of("credit", credit))
                .build();
        var compensations = new ArrayList<Runnable>();
        tools.onCompensableToolExecution((execution, action) -> compensations.add(() -> action.accept(execution)));
        var request = ToolExecutionRequest.builder()
                .id("1")
                .name("credit")
                .arguments("{}")
                .build();
        var response = ChatResponse.builder()
                .aiMessage(AiMessage.from(request))
                .build();
        var answer = ChatResponse.builder()
                .aiMessage(AiMessage.from("done"))
                .build();

        tools.executeInferenceAndToolsLoop(
                service,
                "default",
                response,
                ChatRequestParameters.builder()
                        .toolSpecifications(credit.toolSpecification())
                        .build(),
                new ArrayList<ChatMessage>(List.of(user)),
                null,
                invocation,
                context,
                input -> answer);

        assertThat(compensations)
                .singleElement()
                .satisfies(Runnable::run);
        assertThat(calls).containsExactly("annotated");
    }
}
```

</details>

<details>
<summary>7 · Calls after eviction · EmptyProviderAuditTest.java</summary>

```java
package dev.langchain4j.service;

import static dev.langchain4j.test.mock.MockChatModel.toolCall;
import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.service.tool.ToolProviderResult;
import dev.langchain4j.service.tool.policy.ToolCallPolicy;
import dev.langchain4j.test.mock.MockChatModel;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class EmptyProviderAuditTest {
    interface Assistant {
        String chat(String message);
    }

    @Test
    void empty_static_provider_preserves_the_limit_after_eviction() {
        var handled = new AtomicInteger();
        var model = MockChatModel.thatResponds(
                AiMessage.from(toolCall("weather", Map.of())),
                AiMessage.from(toolCall("weather", Map.of())),
                AiMessage.from(toolCall("weather", Map.of())),
                AiMessage.from("End"));
        var assistant = AiServices.builder(Assistant.class)
                .chatMemory(MessageWindowChatMemory.withMaxMessages(2))
                .chatModel(model)
                .toolCallPolicy(ToolCallPolicy.limitCalls("weather", 2))
                .toolProvider(request -> new ToolProviderResult(List.of()))
                .hallucinatedToolNameStrategy(request -> {
                    handled.incrementAndGet();
                    return ToolExecutionResultMessage.from(request, "unknown");
                })
                .build();

        assertThat(assistant.chat("weather")).isEqualTo("End");
        assertThat(handled).hasValue(2);
    }
}
```

</details>

<details>
<summary>Internal compatibility · ExecutorMapAuditTest.java</summary>

```java
package dev.langchain4j.service;

import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.service.tool.ToolExecutor;
import dev.langchain4j.service.tool.ToolService;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ExecutorMapAuditTest {
    @Test
    void replacing_an_executor_in_the_exposed_map_updates_the_next_context() {
        var service = new ToolService();
        var specification = ToolSpecification.builder()
                .name("lookup")
                .build();
        ToolExecutor original = (request, memoryId) -> "original";
        ToolExecutor replacement = (request, memoryId) -> "replacement";
        service.tools(Map.of(specification, original));
        service.toolExecutors().put("lookup", replacement);
        var user = UserMessage.from("find");
        var invocation = InvocationContext.builder()
                .userMessage(user)
                .build();

        var prepared = service.createContext(invocation, user, List.of(user));

        assertThat(prepared.toolExecutors()).containsEntry("lookup", replacement);
    }
}
```

</details>
