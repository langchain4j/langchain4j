# Tool loop re-audit for #7218

December 18, 2026 · [Issue](https://github.com/langchain4j/langchain4j/issues/7218) · [Plan](PLAN.md) · [PR draft](PR.md) · [First audit](read-only-audit.md) · [Fix record](read-only-audit-fixes.md)

**Ready with minor notes.** I found no correctness defect in the four AI Service styles, and all ten findings from the first audit are fixed at the root cause. Three behavior changes are missing from `PR.md`, and two naming/contract points in the new experimental API are cheap to settle now. Nothing here needs a code change before the PR is opened, but N1–N3 and D1 should be decided first.

**Scope.** Branch `gh-7218-tool-loop-driver`, HEAD `c8b522df8`, equal to `origin/gh-7218-tool-loop-driver`. Base `98887945e` is the merge base and equals remote `main` (`gh api compare`: identical). The diff is 144 files, +32126/−4860: 52 main, 54 test, 7 core, 8 docs and 23 plan files. 59 Java files are added (28 main, 31 test). I did not modify any tracked or untracked file in the repository. All builds, mutations and probes ran in disposable clones under `~/.hermes/cache/scratch/reaudit/` (`head/`, `base/`, `probe/`), which were restored and verified clean after each change. One disclosure: my strict-Javadoc control run left an untracked `javac.20261218_180323.args` in the repo root. I deleted it, and `git status --short` is empty again.

I read the diff before opening either earlier document. Reading coverage: `DefaultToolLoopRunner` (all but lines 1–55), `ToolLoopRound`, `ToolTurnMemory`, `CanceledRunCleanup`, `TokenStreamDelivery`, `AiServiceStreamingResponseHandler`, `AiServiceStreamingEventPublisher` (publisher core), `ToolLoopRequest`, `ToolLoopConfig` and `PR.md`. I read only the relevant ranges of `ToolService` (about 4,263 lines), `DefaultAiServices`, `AiServiceTokenStream` and the eight docs files. I did not read all 31 new test files; for those I used counts, mutation checks and the base-test run below.

---

## 1. Verification gates

| Gate | Result | Evidence and limits |
|---|---|---|
| `git diff --check 98887945e` | Pass | exit 0, empty output |
| Revapi 0.15.1 vs 1.25.0 (`langchain4j-core`, `langchain4j`) | Pass | `-am verify`, both modules "API checks completed without failures". **Gate proven live**: removing public `ModerationException.moderation()` in a scratch copy gave `java.method.removed` and BUILD FAILURE. Two earlier control attempts never reached Revapi (tests no longer compiled); the third used `-Dmaven.test.skip=true`. Revapi excludes `@Internal`, and the branch changes no pom or Revapi config. |
| Spotless on the 59 new Java files only (per `PLAN.md`) | Pass | explicit `-DspotlessFiles`. Control A, a bad format in a new file, fails. Control B, a violation in a pre-existing file, is not flagged, so the scope is right. Nothing flagged in upstream files. |
| Strict Javadoc (`-Xdoclint:all,-missing -Werror`, `--release 17`), 56 changed main/core files | Pass | exit 0, 0 messages. A control with a broken `{@link}` failed (exit 4). My first attempt failed on a missing `mutiny-zero` jar, which I added to the classpath. |
| Focused regression, 11 classes | 604 tests, 0 failures | covers the three batches' tests |
| Flakiness | 0 failures | 12 concurrency-heavy classes (1,027 tests) × 8 runs on JDK 25; 15 classes (1,107 tests) once on JDK 17.0.21 (confirmed from the surefire XML) |
| Wrapper modules (`-am`) | Pass | core 2291/0/0/5, `langchain4j` 5270/0/0/19, test 406, agentic 864/0/0/0, guardrails 390/0/0/0, open-ai 478, gemini 561, ollama 148, others green; BUILD SUCCESS |
| Service ITs (`dev.langchain4j.service.**.*IT`) | **Effectively unverified** | 348 run, 345 skipped (no provider credentials) |
| Full 127-project unit build, 17,331 executions (`PR.md`) | Not re-run by me | taken from `read-only-audit-fixes.md` |

Some of my first attempts failed for tooling reasons and were superseded by the reruns above: an offline `install`, Revapi without `-am`, a mutation script with stale anchors, and a first base-test compile pass.

---

## 2. Status of prior findings 1–10

Method: for each fix I reverted the root-cause edit in a scratch clone and ran the permanent test(s).

| # | Finding | Status | Evidence | Test pins it? |
|---|---|---|---|---|
| 1 | Double execution on approval resume | **Fixed** | `DefaultAiServices.java:1740` snapshots history; `ToolService.java:1802-1818` (`requestForResume`, `isClaimedByFramework`) reads the attribute on the reply instead of live memory. Streaming resumes copy messages in the constructors and claim under the runner (`DefaultToolLoopRunner.java:310`). | `AiServiceToolLoopDispatchTest.java:160` fails 2/2 when **both** halves are reverted. Reverting either half alone still passes (2/2, and 829 wide tests): the layers are redundant (N4). |
| 2 | Publisher overflow allows new work | **Fixed** | `AiServiceStreamingEventPublisher.java:327` cancels before notification; the runner error stays primary | `StreamingToolLoopTest.java:197, 231, 281`; mutation: 3/3 fail |
| 3 | Framework tools lose the registered undo | **Fixed** | `ToolService.java:1867`, `compensatingActionOf` | `FrameworkToolContextCompensationTest.java:72, 88`; mutation: 2 of 8 fail |
| 4 | Sync input guardrail cancels, tool still runs | **Fixed** | `ToolExecutionRound.java:564` | `ToolLoopCancellationTest.java:1135`; mutation fails |
| 5 | Delayed rollback rewrites the wrong turn | **Fixed, thinly pinned** | `ToolTurnMemory.java:56` (identity first) | Pre-fix order fails 15/15. Removing only the identity-first branch passes all four dedicated tests (`ToolLoopCancellationTest.java:390, 447` and two siblings). Only `StreamingToolLoopTest.cancellation_after_a_failed_reply_write_only_answers_a_persisted_call` fails (N5). |
| 6 | Claimed async resume loses results | **Fixed** | `DefaultToolLoopRunner.java:65` | `FrameworkToolLoopTest.java:516, 485`; mutation: 1 error |
| 7 | Static empty provider weakens call limit | **Fixed** | `ToolService.java:1314` and `ToolLoopResult.java:613` | Two independent guards, each pinned by different tests: runner-only revert fails 2, service-only fails 1, both fail 5 |
| 8 | Provider invalidates captured approval | **Fixed** | `ToolService.java:131, 1298` (captured flag) | `AiServiceToolLoopDispatchTest.java:349, 367, 386`; mutation: 4 fail |
| 9 | Executor accepts then throws | **Fixed** | `TokenStreamDelivery.java:146` | `TokenStreamDeliveryTest.java:893`; mutation fails |
| 10 | Gatekeeper exception identity | **Fixed** | `DefaultToolLoopRunner.java:628`, `ToolLoopRound.java:176` | `ToolRoundGatekeeperTest.java:164`, `ToolLoopAnnouncementTest.java:505`; mutation: 6 fail (2 methods) |

**Interactions between the batches.** I found none. The 8× repeat and the JDK 17 run showed no order- or timing-dependent failure.

**Concern retracted.** `AiServiceStreamingEventPublisher.java:337` calls `cancellation.getNow(null)`. `getNow` throws on a cancelled future, but this branch is reached only when `cancel(true)` returned false. That happens only when the future already completed normally (`complete(cause)` or `complete(null)`), so `getNow` returns a value. Not a defect.

---

## 3. New findings

### N1 · Medium · Cancelling from `beforeToolExecution` now stops the tool (undisclosed)

`AiServiceInvocationEventsTest.java:822` (`should_fire_one_terminal_event_when_token_stream_is_cancelled_between_tool_rounds`). In 1.25.0 and on base the test cancelled from `beforeToolExecution` and asserted the tool still ran (`toolExecuted.await() == true`). The branch rewrote it to assert the opposite (`successfulCalls == 0`, `afterCallbacks == 0`). The base test run against HEAD fails with "Expecting value to be true but was false" (line 848). `TokenStream.beforeToolExecution` and `StreamingHandle.cancel()` are both in 1.25.0, so this is a released-API behavior change. `PLAN.md` and `task-03e-review.md` discuss the rule, but `PR.md` never mentions it (grep for `beforeToolExecution`: 0).

This conflicts with the issue's "no behavior change… existing tests are the safety net", because the safety-net test itself was changed.

**Decision D2**
- **Problem:** document or revert the new cancel-from-`beforeToolExecution` semantics.
- **Options:**
  - (A) Keep and add a bullet to `PR.md` under "Cancellation and memory".
  - (B) Keep, and also state it in the `TokenStream.beforeToolExecution` Javadoc.
  - (C) Restore the old behavior (tool runs after the callback cancels).
- **Compatibility impact:**
  - (A) and (B) change nothing in code. Functional behavior differs from 1.25.0, but it is now disclosed. No binary or source break.
  - (C) is code-only and reintroduces a tool side effect after a cancel request.
- **Recommendation:** (B), which includes (A).
- **Why:** it matches the documented `TokenStream.cancel()` contract ("starts no further tool"). Reviewers must see that an existing test changed.

### N2 · Medium · Future and publisher memory contents after cancel and rollback differ from 1.25.0 (undisclosed)

Two released-mode test methods, six parameterized variants over `COMPLETABLE_FUTURE` and `REACTIVE`, fail when the base assertions run on HEAD:
- `AiServiceToolCompensationTest.should_say_in_the_chat_memory_that_rolling_back_a_tool_failed_after_a_cancellation`: base expects `toolResultTexts(memory, "reserve")` empty, HEAD stores `"Tool 'reserve' was executed successfully but was rolled back because the invocation was cancelled"`.
- `AiServiceToolCompensationTest.should_not_rewrite_the_result_of_an_earlier_turn_when_a_tool_is_rolled_back_after_a_cancellation`: base expects `["credited"]`, HEAD stores `["credited", <rollback note>]`.

Both exist unchanged in 1.25.0. The rewritten assertion carries the comment "The runner saves the canceled round before rollback". This follows `PLAN.md` row 92 ("no tool call left without a result"), so it was decided. `PR.md` lines 88-94 describe cleanup but not that future and publisher memory now gains rollback-note messages.

**Decision D3** (disclosure only)
- **Options:** (A) add a `PR.md` bullet; (B) also add a sentence to `non-blocking.md` near the existing cleanup paragraph.
- **Compatibility impact:** none in code. Functional difference for existing conversations stored by apps that cancel with compensation enabled.
- **Recommendation:** (A) now, (B) optional.

### N3 · Medium · #6711: the NPE is gone, but the bridge's cancel semantics changed, and `PR.md` is silent

I ran the issue's reproducer (`ToolServiceAsyncCancellationTest`, 8 cases) unchanged on both trees:
- **Base:** 3 failures, all `NullPointerException: Cannot enter synchronized block because "this.compensableExecutions" is null`, all with compensation disabled.
- **HEAD:** no NPE, but 4 failures, in `should_cancel_after_an_already_started_tool_finishes` and `should_preserve_the_tools_cancellation_exception`, both parameter values.

A probe on HEAD shows why. After `cancel()`, the `executeInferenceAndToolsLoopAsync` result is already done (failed with `CancellationException`) before the started tool finishes, and with compensation enabled it does not wait for the asynchronous rollback. The rollback runs afterwards (`compensatedCalls=1`, then `events=1` once the rollback completes). The tool's own `CancellationException` instance is not preserved either; a different one is surfaced. The issue's expected behavior says the loop should "await asynchronous rollback before surfacing cancellation". On base the compensation-enabled controls passed, so this is a change for compensation-enabled calls.

Public AI Service callers are largely unaffected: the issue itself notes the outer future is already cancelled for them. The bridge is `@Internal` and deprecated for removal, and Quarkus calls only the synchronous bridge methods. The plan recorded "No separate change to the retired async loop for #6711 is necessary" and #6711 is open. `PR.md` never mentions #6711 (grep: 0), and the issue says to keep #6711 separate.

**Decision D4**
- **Problem:** how to represent #6711 in the PR.
- **Options:**
  - (A) State in `PR.md` that the NPE can no longer occur because `AsyncToolLoop` is gone, and that the reproducer's wait-for-started-tool and wait-for-rollback expectations no longer hold on the deprecated bridge. Leave #6711 open.
  - (B) Restore waiting semantics in the runner for that profile.
  - (C) Say nothing.
- **Compatibility impact:**
  - (A): none in code.
  - (B): changes the TokenStream/future cleanup timing that `PLAN.md` decided and the rewritten tests pin, so it touches observable behavior.
  - (C): hides a deviation the maintainers asked to keep separate.
- **Recommendation:** (A).
- **Why:** it keeps the PR within the plan and gives #6711's author an accurate status.

### N4 · Low · Finding 1's test pins the combination of two layers, not each

Reverting only the snapshot (`DefaultAiServices.java:1740`) or only the claim predicate (`ToolService.java:1816`) still passes the dedicated test. Each layer alone is enough for the probe; only reverting both fails it. This is defense in depth and not a bug. Optional: one test that forces a shared live list through a path where the snapshot is bypassed, to pin the predicate on its own.

### N5 · Low · Finding 5's identity-first branch is pinned by one test outside the dedicated set

See the finding 5 row above. A test that reuses the same `UserMessage` object while an equal earlier prefix exists, and asserts the rewritten turn, would pin it directly.

### N6 · Low · Spelling of canceled/cancelled is now mixed, including text the model sees

On main and core sources, base has 182 "cancelled" and 37 "canceled"; HEAD has 109 and 58. Added lines use "canceled" 26 times and "cancelled" 14 times. Only 3 pre-existing lines were respelled (`AiServiceCancelledEvent` Javadoc ×2 and one comment). Public names stay British (`AiServiceCancelledEvent`, `onCancelled`, `ToolService.cancelledResultMessage`). Strings stored in memory or logged still say "cancelled": `ToolService.java:4176`, `ToolApprovalMarker.java:212`, `CanceledRunCleanup.java:92`. The new stored string `ToolExecutionRound.java:89` says "canceled". The same conversation can therefore contain both spellings. `CONTRIBUTING.md` has no spelling guidance.

**Decision D5**
- **Options:**
  - (a) Align the new, unreleased stored string to the sibling's "cancelled" and leave the rest.
  - (b) Keep American in new prose and strings.
  - (c) Unify everything.
- **Compatibility impact:**
  - (a) and (b) change no released behavior.
  - (c) changes existing stored and logged strings, a functional break for anyone matching the text.
- **Recommendation:** (a), plus the matching quote in `PR.md` line 94. Do not do (c).

### N7 · Low · Test hygiene

Five new test classes have no class-level `@Timeout`: `StreamingToolLoopTest`, `AiServiceRoundTripLimitTest`, `AiServiceToolLoopExecutionTest`, `FrameworkToolLoopRunnerTest` and `FrameworkWholeLoopDelegationTest`. 23 of the 31 added files carry one. The 8 that do not are these five classes and three helpers (`ToolResultsInMemory`, `PendingResultsMemory`, `ScriptedModel`).

I checked the five bare `join()` calls:
- Four follow a bounded wait. `AiServiceRoundTripLimitTest.java:247` follows an `orTimeout(...).join()`. `:303` follows `runTasksUntil(answer)`, which throws `AssertionError` after `TIMEOUT`. `AiServiceToolLoopExecutionTest.java:180` follows `assertThat(store.writeStarted).succeedsWithin(TIMEOUT)` at `:162`. `FrameworkToolLoopRunnerTest.java:158` follows `assertThat(original).succeedsWithin(TIMEOUT)` at `:152`.
- The fifth, `StreamingToolLoopTest.java:288`, calls `subscription.join()` inside an error listener. The test subscriber completes that future in `onSubscribe` (`:1611`). I infer it is already complete when the listener fires, but I did not confirm it. If that assumption broke, the test would hang instead of failing.

The module sets no global surefire timeout (`junit-platform.properties` only configures parallelism). No `Thread.sleep` and no `@Disabled` in new tests.

### N8 · Low · `PR.md` wording and inventory

- It does not name the new public `@Experimental` default method `GuardrailService.executeGuardrailsWithAsyncReprompts` (`GuardrailService.java:187`). It is the only addition to a pre-existing, externally reachable, non-`@Internal` type. `guardrails.md:487` documents it.
- It does not state that the issue's "No public API change" is intentionally relaxed. The relaxation is recorded in `PLAN.md` row 87: 20 new public top-level types, of which 19 are `@Experimental` and 1 (`ToolLoopContexts`) is `@Internal`, plus 11 more public nested types in `tool.loop`.
- "Ran the available unit and integration suites" is generous: 345 of 348 service ITs skip without credentials.
- Two added lines exceed 120 columns: `ToolService.java:1871` (a comment, in a pre-existing file) and `ToolLoopRequest.java:588` (a string literal; Spotless passes the file).

---

## 4. Compatibility and API notes

### Result

**There are zero removals or narrowings that are non-deprecated, non-`@Internal` and non-private on a public class**, against both `98887945e` and 1.25.0. That is the top-priority category. Counts (ASM dumps of `langchain4j` main and core):

| | vs 1.25.0 | vs base `98887945e` |
|---|---|---|
| rows (removed, narrowed or changed) | 195 | 200 |
| non-private rows | 52 | 55 |
| externally reachable rows (every enclosing type public) | 34 | 36 |
| reachable and not `@Internal` | **0** | **0** |
| `PR.md` figures reproduced (public/protected on reachable types) | 31 methods + 2 nested types | 33 methods + 2 nested types |

Core has one narrowed member: the `protected` constructor of `StreamingToSynchronousChatExecutor` became package-private. The class is `@Internal`, package-private and final; it is identical against 1.25.0 and base. Core also shows two private-method removals in `DecisionScoringModel` against 1.25.0 only; they are private and irrelevant. `Tool.hints()` shows as an added abstract method against 1.25.0 only; it is not part of this branch.

### Classification table

Generated from the dumps by script. "Differs from": `both` means the row exists against 1.25.0 and base; otherwise only that one. "Prev. deprecated" is read from the old artifact. `@Internal`: an unannotated member inside an `@Internal` class counts as `@Internal`. Every reachable row is a binary and source break for direct callers and is skipped by Revapi because of `@Internal`; unreachable rows have no external impact.

| Class | Members (name/arity) | Change | Prev. deprecated? | `@Internal`? | Member vis. | Enclosing vis. | Differs from |
|---|---|---|---|---|---|---|---|
| `AiServiceTokenStreamParameters` | `toolSpecifications/0` | removed | Yes, since 1.12.0, not forRemoval | n/a (class is `@Internal`) | public | public | both |
| `AiServiceTokenStreamParameters` | `availableTools/0`, `effectiveTools/0`, `toolExecutors/0` | removed | Yes, since 1.13.0, not forRemoval | n/a | public | public | both |
| `AiServiceTokenStreamParameters$Builder` | `toolSpecifications/1` | removed | Yes, since 1.12.0, not forRemoval | n/a | public | public | both |
| `AiServiceTokenStreamParameters$Builder` | `availableTools/1`, `effectiveTools/1`, `toolExecutors/1` | removed | Yes, since 1.13.0, not forRemoval | n/a | public | public | both |
| `ToolExecutionRound` | `skippedOnCancellation/0` | narrowed public→package-private | No | Yes (class) | public | public | both |
| `ToolExecutionRound` | `skipOnCancellation/2` | removed | No | Yes (class) | public | public | base only |
| `ToolExecutionRound` | `failBeforeRethrow/5` | removed | No | Yes (class) | public | public | both |
| `ToolService` | `processToolResults/5` | narrowed public→package-private | No | Yes (class) | public | public | both |
| `ToolService` | `fireToolExecutedEventsOfFailedRound/5`, `saveResultsOfFailedRoundAsync/5` | narrowed public→package-private | No | Yes (member) | public | public | both |
| `ToolService` | `executeTool/5`, `processToolResults/6`, `startTool/6` | narrowed public→package-private | Yes, since 1.25.0, not forRemoval | n/a | public | public | both |
| `ToolService` | `collectCompensableRound/3`, `fireEventsOfFailedRound/3`, `persistToolResultsAndResolveMessages/5`, `persistToolResultsAndResolveMessagesSync/5`, `prepareNextChatRequest/7`, `resolveMessagesForNextRequest/3` | removed | No | Yes (class) | public | public | both |
| `ToolService` | `compensatingActionOf/2` | removed | No | Yes (class) | package-private | public | both |
| `ToolService` | `settleTruncatedRoundAsync/7` | removed | No | Yes (member) | public | public | base only |
| `ToolService` | `compensateCollectedRoundAsync/10`, `compensateOnCancellation/6`, `compensateOnCancellationAsync/7`, `persistToolResultsAndResolveMessages/6`, `processToolResultsOfFailedRound/6` | removed | No | Yes (member) | public | public | both |
| `ToolService` | `collectCompensableRound/4`, `combineToolResultsCollectingErrors/1`, `compensateIfNeeded/9`, `prepareNextChatRequest/7` | removed | Yes, since 1.25.0, not forRemoval | n/a | public | public | both |
| `ToolService$CombinedToolResults` | (nested type) | removed | No | Yes (enclosing) | public | public | both |
| `ToolService$NextChatRequest` | (nested type) | removed | No | Yes (enclosing) | public | public | both |
| `AiServiceStreamingEventPublisher$Loop$1` | (nested type) | removed | No | No | package-private | package-private | both |
| `AiServiceStreamingResponseHandler` | `<init>/29` | changed | No | Yes (class) | package-private | package-private | 1.25.0 only |
| `AiServiceStreamingResponseHandler` | `<init>/29`, `cancelRound/0` | changed/removed | No | Yes (class) | package-private | package-private | base only |
| `AiServiceStreamingResponseHandler` | `resume/1`, `unknownToolCallPosition/2` | removed | No | Yes (class) | package-private | package-private | both |
| `AiServiceStreamingResponseHandler$1` | (nested type) | removed | No | No | package-private | package-private | both |
| `DefaultAiServices$ResumeSetup` | `invocationContext/0`, `response/0`, `suspendedAiMessage/0` | narrowed public→package-private | No | Yes (enclosing) | public | **private** | both |
| `DefaultAiServices$ResumeSetup` | `chatRequest/0`, `commonGuardrailParam/0`, `memoryId/0` | removed | No | Yes (enclosing) | public | private | both |
| `DefaultAiServices$ResumeSetup` | `started/1` | removed | No | Yes (enclosing) | package-private | private | both |
| `FailedTokenStream` | `<init>/1` | removed | No | No | package-private | package-private | 1.25.0 only |
| `TokenStreamCancellation` | `startRound/1` | removed | No | No | package-private | package-private | base only |
| `ToolAwareRepromptExecutor` | `wrap/7`, `wrapAsync/7` | removed | No | Yes (class) | package-private | package-private | both |
| `ToolAwareRepromptExecutor$1`, `$2` | `<init>/7` | removed | No | No | package-private | package-private | both |
| `ToolExecutionRoundCall` | `withResult/1` | removed | No | No | package-private | package-private | both |

Not in the table: 159 `private` members and nested types (for example 77 in `AiServiceStreamingResponseHandler`, 31 in `ToolService`, 15 in `AiServiceTokenStream`, and private nested types such as `AiServiceStreamingEventPublisher$Loop`, `ToolService$AsyncToolLoop` and `DefaultAiServices$ReviewInput`). Rows that exist only against base are unreleased code.

### Other compatibility facts

- **Newly deprecated for removal, still source- and binary-compatible:** 18 pre-existing members (6 `AiServiceTokenStreamParameters`, 6 `AiServiceTokenStreamParameters$Builder`, 6 `ToolService` loop methods), plus 6 members that are new in 1.26.0 and already `forRemoval` (`ToolLoopContexts.finalContext`, `withClaimedSuspension`, `withPreparedTools`, `ToolService.requestWithPreparedTools`, `ToolServiceResult.buildRepromptRequest`). Callers get removal warnings; builds with `-Werror` need `@SuppressWarnings("removal")`, which `PR.md` already says. The branch adds 14 `@SuppressWarnings("removal")` in main code.
- **Additions to pre-existing reachable types:** 34 public/protected members vs base, 33 of them `@Internal` (`ToolService` 21, `ToolExecutionRound` 6, `AiServiceContext` 2, `ToolServiceResult` 2, `ToolApprovalMarker` 1, `ToolSearchService` 1); the 34th is `GuardrailService.executeGuardrailsWithAsyncReprompts` (N8). In core, 3 additions, all in `@Internal` classes. No `@Internal` type leaks through the signatures of the public experimental `tool.loop` types (checked from the descriptors of 29 reachable types, 11 nested).
- **Quarkus (depth-1 clone of `quarkiverse/quarkus-langchain4j` main, `6649343`, grep only, not a compile):**
  - Zero uses of any removed or narrowed `ToolService` or `ToolExecutionRound` member.
  - Zero uses of the two removed nested types.
  - The eight removed `AiServiceTokenStreamParameters` members are unused: the `.effectiveTools()`, `.availableTools()` and `.toolExecutors()` calls at `AiServiceMethodImplementationSupport.java:876-878` are on `ToolServiceContext.builder()`.
  - Its `AiServiceTokenStreamParameters` builder (lines 915-924) calls `toolServiceContext`, `streamingChatModel`, `toolExecutor` and the two error-handler setters, which are now `forRemoval`: warnings only.
  - It calls the deprecated bridge at `ToolAwareRepromptExecutor.java:106` and `AiServiceMethodImplementationSupport.java:646` (resume) and `:667`. All of these are synchronous methods.
  - The Quarkus context extends `AiServiceContext` and builds `new ToolService()`; nothing there extends `ToolService`.
  - Zero uses of the new runner API.
  - I could not tell whether Quarkus compiles with `-Werror`.
- **Experimental surface locks in less than stable API.** `docs/docs/stability-and-versioning.md:38` says `@Experimental` can change incompatibly. That is why the two naming points below are cheaper to fix before the PR than after, but not irreversible.

### Naming and contract friction

**D1 · Fix before merge (new public, experimental API): `ToolLoopConfig.toolApprovalEnabled()` vs `isToolApprovalEnabled()`** (`ToolLoopConfig.java:123` and `:132`). The first returns the raw flag; the second is derived (`raw || approver present || policy can require approval`). The Javadoc explains the difference, but the names invite the wrong call. The raw getter has one caller, the builder copy constructor (`ToolLoopConfig.java:215`); the derived one has 26. `ToolService` has the same pair on base, so the pattern pre-exists, but only as an `@Internal` class.
- **Options:**
  - (a) Rename the raw getter to `hasExplicitToolApproval()`, following `ToolService.hasExplicitArgumentsErrorHandler()` (used in `ToolErrorHandlingNotice.java:59`).
  - (b) Keep the names and sharpen the Javadoc.
  - (c) Drop the raw getter from the interface and carry the flag through the builder copy via the sealed default implementation.
- **Compatibility impact:** the type is new in 1.26.0 and `@Experimental`, so none of the options breaks binary or source compatibility of released API, and none changes observable behavior.
- **Recommendation:** (a). (c) works too but adds a cast in the copy constructor.
- **Why:** a one-word rename now avoids the confusion permanently.

**Post-PR candidates (`@Internal`, no lock-in):**
- `ToolService` has three public `createContext` overloads (`:1274` three-argument, `:1373` four-argument `@since 1.25.0`, `:1388` five-argument `@Internal`), one public `createContextForLoop` (`:1289`) and a private overload with the same name plus a boolean (`:1307`). A `ThreadLocal<CapturedApproval>` (`:131`, set around `:1396-1404`, read in `isApprovalEnabledFor` at `:1298`) carries the captured flag to overrides that predate the argument. It works and is tested, but it is a hidden channel. Consider a rename such as `bindInitialTools` and passing the flag explicitly once framework overrides are gone.
- `requestForResume` (`ToolService.java:1802`, private) decides claimed-vs-unclaimed from the absence of a message attribute (`isClaimedByFramework`, `:1816`). The contract is "a marked reply means core claims; an unmarked one means the framework already claimed". It is documented in `PR.md`, and the deprecated bridge cannot gain a parameter. A name like `resumeRequest` plus a `ClaimOwner` enum would be clearer when the bridge goes.
- The publisher's `CompletableFuture<Throwable> cancellation` (`AiServiceStreamingEventPublisher.java:242`) carries three meanings: `cancel(true)` is cancelled, `complete(cause)` is a runner error, `complete(null)` is "delivered". It is handed to the runner as `ToolLoopRequest.cancellation()`, whose Javadoc says completing it normally does not stop the run. The code is correct (see section 2), but a small dedicated type would remove the overload.

---

## 5. Docs and PR draft

Verified accurate:
- `PR.md` signature counts (31 methods + 2 nested types vs 1.25.0; 33 vs base) and the eight retired stream methods.
- "Spotless passed for all 59 Java additions."
- `docs/docs/tutorials/tool-approval.md:2170-2255` correctly says `AiServiceContext` and `AiServices.builder(AiServiceContext)` are `@Internal` (`AiServiceContext.java:28`, `AiServices.java:244`) and that the loop settings are captured at `build()`.
- `ai-services.md:809` (the cancel paragraph, unchanged in substance from base) is consistent with the code, including "writes and any rollback can finish after `cancel()` returns".
- The inherited-limitations section matches the tests I touched.

Gaps, with the same decisions as above:
- N1: cancel from `beforeToolExecution` now prevents the tool (D2).
- N2: rollback notes in future and publisher memory after cancel (D3).
- N3: #6711 status (D4).
- N8: the `GuardrailService` addition, the relaxed "no public API change" constraint, and the wording of "ran the available integration suites".
- Spelling in the stored string quoted at `PR.md` line 94 (D5).

I read the added docs lines selectively (strong-claim phrases such as "never", "exactly once", "cannot"), not every one of the 342 insertions.

---

## 6. Base tests run against HEAD main

To see which existing tests the branch had to change, I restored the base content of the 23 modified pre-existing main-module test files in a scratch probe (the 31 added test files removed) and ran them against HEAD main.
- Two files could not compile against the removed internal APIs (`ToolServiceTest`, `ToolExecutionRoundAsyncFailuresTest`), so I kept their HEAD versions.
- Result: 21 classes, 954 tests, 30 failures in **24 distinct methods** across 4 classes: `AiServiceToolCompensationTest` (17 methods), `AiServiceTokenStreamTest` (4), `ToolApprovalCancellationTest` (2), `AiServiceInvocationEventsTest` (1).
- **Released-API behavior:** three of the 24 map to behavior that exists in 1.25.0 (N1, and the two N2 methods).
- **Unreleased `TokenStream.cancel()`:** by test name and by the absence of `TokenStream.cancel()` from the 1.25.0 dump, the other 21 pin cancel timing and memory content for `TokenStream.cancel()` and approval-resume cancellation. Those exist on upstream `main` but are not released. I did not open every one.
- **Pattern:** the failures are timing (results now written asynchronously after `cancel()`; the branch added `await(...)` in `AiServiceTokenStreamTest` and moved thread expectations to the cleanup executor) and memory content. `PR.md` line 90 documents the timing.
- **Not weakened:** I reviewed the removed assertions in the other pre-existing test files (`OutputGuardrailChatRequestTest`, `ToolServiceTest`, `ToolExecutionRoundAsyncFailuresTest`, `AiServiceToolCallMemoryTest`) and found refactors or strengthened assertions, not dropped coverage. Net `@Test` lines in modified files: +50 / −1 (the one removal is a rename plus parameterization).

---

## 7. Code quality, naming and smells

**Fix before merge**
- D1 only (new experimental API naming). Everything else below is internal.

**Post-PR refactor candidates (do not bloat #7218)**
- `DefaultToolLoopRunner.Run` is lines 110-1067: 958 lines, 63 methods, 26 fields, 8 non-final (`initialTools`, `tools`, `firstRequest`, `lastRequest`, `roundNumber`, and volatile `currentRound`, `isRoundCollected`, `unanswered`). `tools` is reassigned and referenced in about 21 places. Natural cut lines are start/resume (296-400), the failure-settlement helpers (763-849), and request building (948-1007). Methods are short (my approximate scan found none of 60 lines or more in `DefaultToolLoopRunner` or `ToolLoopRound`), so this is a cohesion issue, not a God-method one.
- Thread-safety of the non-volatile fields rests on happens-before through the `CompletableFuture` chain. I found no race, and the 8× repeat plus JDK 17 run did not show one, but there is no stress test of it. `settlementObserverFailures` is a plain `ArrayList` (`:130`) written from `notifySettlementObserver`; the comment says the rollback stage reports sequentially, which I did not verify with a concurrent-rounds test.
- `ToolService` is 4,263 lines (4,901 on base) with 205 non-synthetic methods (193 on base); public methods went 98 → 97 while `@Internal`-annotated public members went 12 → 25. It is smaller, but still the dominant class.
- `DefaultAiServices.java` has the same line count as base (2,836) with 279 insertions and 279 deletions in 64 hunks (270/270 ignoring whitespace). That churn is the review-burden cost of the migration.
- Javadoc and comment quality is high: strict doclint passes on all 56 changed files. I found no TODO, FIXME, `printStackTrace` or `System.out` in added main lines, and no secrets in the diff.

---

## 8. Pre-PR polish: decisions in one place

I have not recorded any of these in `PLAN.md` or `PR.md`. They are yours to decide.

| ID | Item | Recommendation | Compatibility if taken |
|---|---|---|---|
| D1 | Rename `ToolLoopConfig.toolApprovalEnabled()` → `hasExplicitToolApproval()` | (a) | None: new experimental type |
| D2 | Disclose cancel-from-`beforeToolExecution` | (B): `PR.md` bullet plus Javadoc | None in code; functional difference from 1.25.0 is disclosed |
| D3 | Disclose rollback notes in future/publisher memory | (A): `PR.md` bullet | None in code |
| D4 | State #6711 status and the bridge's cancel semantics | (A): `PR.md` paragraph, leave #6711 open | None in code |
| D5 | Align the one new stored string to the existing British spelling | (a), including the quote in `PR.md` line 94 | None: new unreleased string |

No-decision items: the `GuardrailService` and "No public API change" wording in `PR.md` (N8), optional tests for N4 and N5, and optional class-level `@Timeout` on five test classes (N7).

---

## 9. Not verified

- The full 127-project build and Revapi totals in `PR.md` and `read-only-audit-fixes.md`: not re-run.
- Provider-backed ITs: 345 of 348 skipped.
- The Quarkus check is a grep of a depth-1 clone at `6649343`, not a compile against this branch.
- I did not review `docs/docs/tutorials/AGENTS.md`'s content. On this case-insensitive filesystem it resolves to the tracked `agents.md` (same inode, same blob hash as the index), and this branch does not touch it.
- I did not read all of `ToolService.java`, all 31 new test files or all 342 added docs lines.
