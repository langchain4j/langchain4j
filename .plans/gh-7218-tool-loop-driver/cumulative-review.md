# Cumulative review of the #7218 tool loop driver

Reviewed December 17, 2026. The [implementation follow-up](#implementation-follow-up) records the corrections for all 19 findings. No cumulative review finding remains open.
The findings below describe the original review snapshot. Task 06 and the upstream integration work remain separate merge requirements.

## Scope and evidence

The comparison starts at the merge base `8cbf85452`, includes all 17 commits through `2c15b7bb6`, and includes working-tree changes and untracked files. The review covered 51 production and 45 test Java files, five guides, and 19 plan and review files. Locations below refer to the reviewed tree. These are cumulative finding numbers, independent of the task-specific reviews. The initial review made no production or test edits.

The probes ran outside the checkout using the module test classpath. “All profiles” means `sync()`, `async()` and `asyncDecisionsOnly()`. The four AI Service modes are blocking, future, TokenStream and publisher. Findings explicitly marked inherited also reproduced against the merge base. Findings about the new runner describe its current behavior without assuming the corresponding legacy path was correct.

## High priority

### C1. A checked gatekeeper failure can still allow a tool to execute

`ToolLoopRound.java:124–141`, `DefaultToolLoopRunner.java:552–563`, `ToolRoundGatekeeper.java:13–23`.

A gatekeeper throwing an `IOException` from `decideOnAnnouncedCall` escaped the announcement callback, leaving the run pending. When the invoker then supplied the response, the tool ran once and the run completed successfully. A checked exception from `decideOnResponse` after an eager execution failed the run but emitted zero execution events. Both catches only handle `RuntimeException | Error`. A JVM language such as Kotlin can throw a checked exception from either method. The project already tests this case for application callbacks.

Handle all nonfatal throwables at both boundaries, restore interruption where applicable and preserve the existing fatal-error and late-announcement decisions. In `ToolLoopAnnouncementTest`, deliver the announcement after the invoker returns its future. Check failure without a final response, zero execution after a late response, and settlement of any previously started sibling before the error is delivered.

### C2. Response listeners and memory writes can let an eager side effect happen after terminal failure

`DefaultToolLoopRunner.java:506–519,612–635,671–687`.

Queue an eager credit on a controlled executor. Deliver the full response, then either throw from a response-received listener with listener error propagation enabled or fail the first AI-message write. In both probes the run failed **before** the worker was released. Draining the queue executed the credit once after failure and registered zero compensating actions. In the model-failure control, the runner waited and registered the successful credit before exposing the failure.

Cover these paths with the same settlement guarantee as a model, gatekeeper or initial processor failure. Keep the original error primary, avoid duplicate reporting and distinguish failure before persistence from a lost acknowledgment. Test queued and already running tools, cancellation while waiting, event order, compensation registration and absent orphan results.

### C3. Service observer failures can prevent rollback and leave stored calls unanswered

`DefaultToolLoopRunner.java:767–779`, `ToolService.java:2066–2089,2918–2955,2959–2999`.

With compensation enabled, run a successful credit followed by a failing sibling. The control rolled the credit back once. Throwing from `ToolExecutionObserver.onToolExecutionError` caused **zero undos** on all profiles. The original tool failure carried the observer error as suppressed. Reporting and rollback share a failure boundary, so the exception skips rollback itself. In a second probe, throwing from `onCompensableToolExecution` after a single successful credit left only the user and AI messages in memory. The call had run and no result was stored.

Isolate workflow reporting from local settlement. Ensure remaining registrations, rollback when required, and result writes still happen, preserving primary and suppressed errors. Explicitly define the outcome when the registration callback is the only failure. Extend `ToolLoopCompensationTest` beyond the existing per-invocation `onToolCompensated` cases to both service callbacks, handled and rethrown tool failures, and all profiles.

### C4. Failed streaming rounds can answer the wrong call

`ToolExecutionRound.java:456–515,1138–1160`, `ToolLoopRound.java:180–213`, `DefaultToolLoopRunner.java:690–697,749–765`.

Two reproductions failed on all profiles.

- Announce A and B at positions 1 and 2, start A, defer B in a gatekeeper and throw from the intermediate observer. The stored AI message requested IDs `[1, 2]`. The two stored results had IDs `[1, 1]`, one saying A never ran and one reporting its success. B was unanswered. Both calls were announced. This differs from the already tracked partially announced offset case.
- Announce at ordinary positions 0 and 1 with provisional IDs `early-A` and `early-B`. Give the calls final IDs `1` and `2` in the complete response. A throwing intermediate observer or an unhandled failure of B stored results with the provisional IDs.

The successful path correlates the outcome with the final AI requests. The failure path rebuilds it from the original calls and fills gaps at zero-based indexes. Use the same position mapping and final requests on all paths. Undo actions still need the actual execution inputs. Test stored IDs and names, listener requests, guarded arguments, skipped calls and undo inputs.

### C5. Losing acknowledgment of approval removal strands the conversation

`DefaultToolLoopRunner.java:292–300,318–363`, `ToolLoopRequest.java:351–365`.

Have `set` or `setAsync` persist the unmarked suspension, then throw or fail its future. All profiles reported the write failure. The tool never ran, the approval was gone, the stored AI call was unanswered and retrying the same approval failed with “Nothing to resume”. The runner sets `unanswered` only after the replacement reports success. The existing failed-replacement test fails before persistence.

Reconcile the actual stored state under the claim before releasing it on a failed replacement. Leave a still-marked suspension available. If this invocation removed the mark, fill the missing results without executing approved tools. Avoid altering a different turn. Add before-commit and after-commit failures, with and without cancellation, to `ToolLoopResumeMemoryTest`.

### C6. Ordinary window eviction defeats cancellation repair in stores that return copies

`DefaultToolLoopRunner.java:263–269,370–380`, `CanceledTurnMemory.java:50–93`, `CanceledRunCleanup.java:161–188`.

Start a three-message window with an older user, older answer and the current distinct user. Persist the current tool-call reply, which evicts only the older user. Cancel in the intermediate observer. A memory returning fresh, equal copies retained the older answer, current user and unanswered tool call. The same window retaining references wrote the skipped result correctly. A ten-message window with copies also passed. No later turn or concurrent writer was involved.

The first match requires the entire pre-write history. After any prefix eviction the only remaining checks use object identity. Match a uniquely retained suffix using the current turn and expected reply position, with conservative handling of system messages. Preserve the agreed no-write and warning fallback for genuinely ambiguous or missing turns. Test copied, full windows with an unstarted call, a successful credit awaiting rollback, and an ambiguous repeated turn.

## Medium priority

### C7. Reusing resolved tools shares mutable policy counts between independent runs

`DefaultToolLoopRunner.java:150–171,233–244`, `ToolServiceContext.java:60–61,276–291`, `ToolRoundDecider.java:388`, `LimitCallsPolicy.java:58–69`.

Create an original result with an available credit tool and no calls. Start two requests with different invocation IDs, distinct user messages, no chat memory, `limitCalls("credit", 1)` and `reusingToolsOf(original)`. The first ran one credit. The second reported zero executions because the first had consumed its allowance. All profiles reproduced this. The context copy shares the mutable `callsOfTheTurn` list, so one reuse mutates the state reached through the original result.

Keep the per-turn policy history separate from reusable tool bindings. Preserve the intended limits within one user turn, including resumes, without sharing a mutable list between unrelated requests. Add sibling and concurrent reuse tests. If cross-invocation reuse is unsupported, enforce and document that boundary instead of silently sharing counts.

### C8. The build-time snapshot is inconsistent across the blocking and future bridge

`DefaultAiServices.java:873–899,1079–1098,1204–1208,2307–2310`, `ToolService.java:1277–1283,1394–1411`, `AiServiceContext.java:62–79`.

- Replace the context's transformer after build and request one tool round plus a final answer. Blocking and future used `[live, built]`. Both streaming styles used `[built, built]`. At the merge base all four used `[live, live]`. The temporary bridge preserves the first call outside the runner, but the documented snapshot does not explain that a single invocation can switch transformers.
- Build a service with approval for all calls and no registered tools. Clear the live policy after build, leaving the captured policy intact. Both blocking and future failed with `methodKey cannot be null or blank`. The live service chose an empty context and dropped the method key before the captured policy could suspend the unknown call.

Use the captured settings for the first transform and for approval-dependent preparation. If the first-transform exception is intentional, document it explicitly. Test changes in both directions, including a replacement config and a provider returning no tools. Preserve the explicitly live search and guardrail behavior of the temporary bridge.

### C9. The documented per-request configuration override is unavailable to decorators

`AiServiceContext.java:46–60`, `ToolLoopRequest.java:212–238,263–268`, `ToolLoopContexts.java:283–301`, `tool-approval.md:2204–2213`.

The guide and Javadoc say a decorator can change the configuration. The public copy builder retains a final config and has no replacement method. The copy constructor accepting another config is package-private. The internal `withoutBridgeInputs` overload clears the prepared tools, claimed suspension and streaming options. Rebuilding a request from scratch cannot retain these hidden inputs.

Provide a supported copy operation retaining the bridge state and revalidating compatibility, or narrow the documentation. Test a decorator compiled outside the package changing only a limit and retaining tool dispatch, resume ownership and streaming delivery.

### C10. A rebuilt immediate result loses its explicit return behavior

`ToolService.java:1821–1844`, `DefaultAiServices.java:1971–1988`, `AiServiceToolLoopDispatchTest.java:385–412`.

Extend the dynamic booking example to build a fresh `ReturnedImmediately` with the same responses, executions, last request and explicit `book → IMMEDIATE` mapping. Both blocking and future rejected it as `TO_LLM` after booking had executed. A `toBuilder()` copy returned “booked”. The bridge uses the opaque final context or the initial tool context and ignores the public result's `returnBehavior` when the result is built from scratch.

Carry the public return-behavior lookup through conversion. Keep the existing fallback for a legacy override without a runner result. Test both result construction styles and a mixed immediate/non-immediate round in both modes.

### C11. A custom executor can enqueue a tool, throw, then execute the rejected call

`ToolExecutionRound.java:276–325,365–388`, `CanceledRunCleanup.java:109–134`.

A controlled executor queued a runnable and threw `RejectedExecutionException`. The caller received the rejection with zero executions. Draining the queue then executed the credit once with zero undos on all profiles. This requires an executor that throws after accepting work, a case already handled for cleanup in finding 66. The synchronous dispatch code predates this branch. The asynchronous dispatch path is new.

Use one ownership decision for rejection, cancellation and task start. A rejected queued task must be inert. A task already started must settle exactly once. Repeat the cleanup executor tests for ordinary and eager dispatch.

### C12. A publisher can wait indefinitely for an incompatible guardrail result

`AiServiceStreamingEventPublisher.java:479–501`, `AiServiceTokenStream.java:485–513`. **Inherited.**

Return `OutputGuardrailResult.successWithResult("wrong type")` from an asynchronous validator. Validation finished, but neither a terminal subscriber signal nor a terminal listener event arrived. The typed `whenComplete` callback casts before its body executes. Its discarded dependent future absorbs the exception. The equivalent TokenStream case is now covered.

Validate the value inside the publisher's failure boundary, including null, and assert one subscriber error and one error event. Cover both immediately completed and delayed guardrail futures. This reproduced at the merge base and on the current tree.

### C13. Canceling a started asynchronous resume leaves its listener lifecycle open

`DefaultAiServices.java:1563–1605,1793–1869`, `AiServiceStreamingEventPublisher.java:246–248`. **Inherited.**

Suspend, approve, hold the approved tool on a queued executor, then cancel the resumed future or subscription. Memory correctly recorded the skipped result and zero tools executed. The observed lifecycle was `started, completed, started` in both modes and both trees. Ordinary invocations install a cancellation listener. These resume paths do not.

After a resume actually starts, apply the same single-terminal-event rule used for ordinary invocations. Keep pre-check cancellation separate. Add listener assertions to `ToolApprovalCancellationTest` at both boundaries.

### C14. The framework cancellation test depends on worker scheduling

`FrameworkToolLoopTest.java:485–518,1076–1084`. **Known Task 04 issue, included in this cumulative diff.**

The transfer cancels the run when it starts. The test assumes lookup has already started and that the recorded order is lookup then transfer. Previous controlled runs on this branch showed the lookup can legitimately be skipped or complete in the other order. The test passed in this review's full run. An unordered final assertion alone still leaves the earlier memory assertion vulnerable. Coordinate lookup entry before releasing transfer, or explicitly test both schedules and their different valid memory contents. Bound the waits and release workers even on assertion failure.

## Lower priority and maintainability

### C15. The no-tools exception for guardrail service reuse is narrower than documented

`ToolLoopRequest.java:428–446,581–586`, `ToolLoopResult.java:606–611`, `ToolService.java:1277–1283`.

A run with no static tools, dynamic providers or search accepted reuse with a different guardrail service while approval was off. Enabling approval alone made the same reuse fail. The implementation checks whether the context is `ToolServiceContext.Empty`. Approval requires a nonempty context even without tools. Decide the exemption using the presence of bindings, dynamic providers and search, or explicitly document the extra constraint. Add the approval-enabled permutation to `ToolLoopRequestTest.reusing_a_run_without_tools_allows_a_different_guardrail_service`.

### C16. Seven migration references resolve to builder fields

`ToolService.java:1708–1709,1725`, `ToolServiceResult.java:239`.

Strict Javadoc passed, but inspection of the generated HTML confirmed that the references to `staticToolResolver`, `dynamicToolProviders`, `firstResponse` and `reusingToolsOf` target the fields in private output and render as plain code without links in protected output. Use parameter-qualified links such as `ToolLoopRequest.Builder#firstResponse(ChatResponse)` and verify the public HTML anchors.

### C17. The runner has multiple independent ways to finish a failed round

`DefaultToolLoopRunner.java:506–519,612–638,671–697,730–779`, `ToolExecutionRound.java:456–515`, `ToolService.java:2918–3002`.

The concrete consequences are C1–C4. Dispatch, persistence, observer notification and rollback each decide when to report or reconstruct calls. In particular, `isRoundCollected` becomes true before failure cleanup runs, and the failure path can discard a previously correlated outcome. Centralize the decision about which calls started, which reply was saved, which outcomes were collected and which work remains. Keep error semantics distinct for model failures, tool errors, cancellations and fatal processor errors. A shared set of fault-injection tests should assert execution count, stored IDs, registrations, undos and terminal signal order for each stage. A class split alone would leave the defects intact.

### C18. Test waits and style

- `AiServiceToolLoopDispatchTest.java:113,140–141,182,190,198` uses unbounded `join()` in asynchronous dispatch and resume cases. Unlike an already checked completed future, these calls can hold a failing test until the process timeout. Use the existing bounded AssertJ future assertions or a class timeout with a separate thread for tests that may block inside the call.
- `DefaultAiServices.java:1220` is missing parentheses around the null comparison in a compound expression. The moved schema-building block at lines 1729–1737 uses `isPresent()` and `get()` plus a nullable assignment. Prefer the project's optional mapping convention. The two explicitly typed allocations in `FrameworkWholeLoopDelegationTest.java:108,168` are candidates for `var` with explicit constructor type arguments.
- The added-line audit found no additional production line over 120 columns beyond the explicitly approved bridge message. No new JUnit or Hamcrest assertions, sleeps, TODOs or multiple statements on one line surfaced. The isolated error-log capture uses the previously approved test pattern. The verdict identity assertions call the same factory twice intentionally. The reflective tool methods and compatibility-test deprecations are intentional too.

## C19. Cancellation can lose an eager execution after TokenStream claims the response

Found while verifying the cumulative changes. In `AiServiceToolCompensationTest`, credit was running on a single worker and withdraw was still queued. Canceling between `AiServiceResponseReceivedEvent` and the reply write rolled credit back but left the execution event list empty. The earlier test sometimes passed because its latch also let response processing advance before cancellation.

The regression test now holds the response listener until cancellation. The runner finishes recording a claimed response with eager tools, reports executed calls once, answers the skipped call and rolls back the credit. Cancellation still blocks further tool dispatch and model calls. This retains the TokenStream behavior at the merge base. The publisher and calls canceled before response processing retain their existing behavior.

## Integration and existing follow-ups

- **Upstream #7340 is a merge requirement.** The locally available `upstream/main` is `ebf7a0a87`, 12 commits ahead of the merge base. It adds refusal and settlement of responses truncated at the output limit to the old loops. A direct runner probe with `FinishReason.LENGTH` and a tool request ran one tool and returned a normal completion on this branch. This is a known upstream integration gap, separate from regressions against `8cbf85452`. Preserve the upstream semantics in the shared driver during the planned sync, including eager work and compensation, and run its tests against the migrated adapters.
- **Partially announced offset calls** are already assigned a separate follow-up in Task 06. C4 occurred even with complete announcements. The follow-up tests cover that case.
- **Task 06 remains pending.** Its inventory covers obsolete internals, removal decisions, downstream consumer verification, formal Revapi checks, documentation of per-loop budgets and final PR notes. The task now lists both core and the AI Service module. No rebase, push, issue or PR was performed during this review.

## Verification and coverage

- The unfiltered offline Maven reactor on JDK 21 targeting Java 17 passed **8,101 of 8,169 tests**, with 68 skipped, zero errors and zero failures. All 29 cross-agent compensation cases passed separately. The green run includes 579 tests in 15 loop suites, 52 framework cases, 702 approval cases, 20 round-limit cases, 28 blocking/future dispatch and execution cases, 72 streaming loop cases and 52 delivery cases. These are subsets of the reactor totals.
- The round-limit matrix covers the final text boundary, zero budget, calls within a round, eager starts at the boundary and simulated provider delivery. I found no new round-counting defect. The resumed round's previously approved zero-budget behavior is intentional.
- Additional probes covered all-profile approval removal, failed-round correlation, service-observer failures, tool reuse and executor rejection. Separate probes compared the four adapter transformer paths, publisher validation and resume cancellation with baseline classes. The probes are excluded from the Maven totals and the checkout.
- IntelliJ analyzed all 96 changed Java files. Spotless checked the 52-file addition list. Strict Javadoc passed for all 51 changed production sources with both private and protected output using Java 17 doclint and the project's `implSpec` tag. The cumulative tracked diff passed `git diff --check`.
- A `javap -protected` comparison against separately compiled merge-base sources found no missing or changed public/protected declarations on the baseline's public types. Removed private implementation classes, including the superseded loops, were excluded. This checks signatures only. It does not establish behavioral compatibility, replace Revapi, or verify a downstream build.

## Cumulative review decisions

- **C2 — Option A.** On a response listener or AI-message write failure, wait for already dispatched tools to settle before reporting the original failure. Report executions and register successful compensable actions exactly once. Suppress secondary failures on the original error. Do not trigger local rollback or signal a tool error solely because of the listener or write failure. Start no further model round. Preserve cancellation while waiting. Test queued and running calls, failure before persistence and after a lost acknowledgment, event order, compensation registration and absence of orphan results.

- **C3 — Option A.** A nonfatal service observer failure must not interrupt settlement. Attempt the remaining compensation registrations, run any rollback already required and store results for all outstanding calls. Keep any existing failure primary and suppress secondary failures. When compensation registration alone fails, keep successful tool effects, store their successful results, fail the invocation with the observer error and start no further model round. Do not trigger local rollback or signal `onToolExecutionError` solely because registration failed. Preserve the fatal JVM error policy. Test both observer callbacks, multiple successful calls, handled and unhandled tool errors, compensation enabled and disabled, across all three profiles.

- **C7 — Option C.** Restrict `reusingToolsOf` to the same logical invocation. Reject cross-invocation reuse before tools or policy state are accessed. Preserve the original invocation identity through result copies, and keep call counts across its reprompts. Independent invocations resolve their own tools. Approval resumes still resolve tools anew and reconstruct the turn's counts from memory. Test same-invocation retries, copies, distinct invocations using the same memory ID, and all execution profiles. This preserves existing AI Service behavior on `main`. The restriction applies to the new experimental runner API.

- **C8 — Option A.** Apply the configuration captured at build time consistently, including the first blocking and future request and approval-dependent tool preparation. Keep the agreed live settings. Test transformer replacement before invocation and during a tool round in all four modes. Test adding and removing a live approval policy after build, with no tools and with an empty provider, and replacing the captured configuration. Verify rebuild behavior and update the guides and public Javadoc. Explicitly disclose the functional backward-compatibility change and affected cases in the PR body using the [PR notes](PLAN.md#pr-notes-for-reviewers).

- **C9 — Option A.** Add `ToolLoopRequest.toBuilder(ToolLoopConfig config)` and have the no-argument overload retain the original configuration. Preserve the request's prepared tools, approval claim, cancellation, streaming delivery options, reprompt state and other inputs. Validate the replacement at build time, including compatibility with prepared and reused tools and the tool guardrail service. Test an external decorator changing a round limit, concurrent isolation and incompatible replacements. This is additive to the new experimental API and leaves existing behavior on `main` unchanged.

- **C12 — Option A.** Address the inherited publisher hang in this PR. Validate the guardrail result inside the publisher's failure boundary. Report an incompatible value as a `ClassCastException` and reject a null response. Deliver exactly one subscriber error and one AI Service error event, without a final response or completion. Preserve cancellation and valid results. Cover immediate and delayed validation, null responses and cancellation. Include the observable behavior change and affected cases in the PR body.

- **C13 — Option A.** Report exactly one `AiServiceCancelledEvent` when cancellation wins after a future or publisher resume starts. Do not add a listener event before the start or a terminal signal to a canceled subscriber. Retain normal resume, memory and compensation semantics. Cover both sides of the start boundary, cancellation during execution, repeated cancellation and completion races. Include the functional backward-compatibility change in the PR.

## Implementation follow-up

- **C1–C4 and C17** — The runner waits for dispatched calls, matches provider positions to the final response and uses the outcome for events, compensation and memory. Tool and intermediate-observer errors retain their rollback rules. Model, gatekeeper, response-listener and initial reply-write errors leave successful effects in place. The runner checks what reached memory before adding results. Failure of an execution observer cannot skip later registrations, rollback or storage. Tests cover checked exceptions, secondary errors, cancellation while waiting, guarded inputs, provisional IDs and offset positions.
- **C5–C6** — Failed approval removal now checks the actual turn while holding the claim. The runner answers a committed unmarked reply without running tools. A still-marked or different turn remains unchanged. Cancellation cleanup recognizes a uniquely retained turn through its expected reply in a copied rolling window. It skips ambiguous matches.
- **C7–C10 and C15** — Reuse is scoped to the original invocation and preserves its policy counts. The no-tools exemption checks bindings, providers and search. The first request and approval preparation use captured settings. The replacement-config copy retains prepared tools, claims and delivery options. Immediate returns use the result's explicit behaviors with the legacy fallback for integrations.
- **C11–C14** — Dispatch and rejection share one ownership decision. An invalid publisher guardrail response ends the active subscription with one error. Cancellation of a started future or publisher resume closes its listener lifecycle once. The framework cancellation test completes lookup before transfer can cancel the run.
- **C16 and C18** — The migration links specify method signatures. Dispatch tests have a separate-thread timeout. The schema mapping, comparisons, local declarations and builder copies follow the project conventions.
- **C19** — The controlled test failed on the original cancellation path with zero execution events. It passed 40 consecutive runs both with the separately compiled merge-base classes and after the correction. All 959 cases in the focused streaming, compensation, approval, framework and loop rerun passed.

The [PR notes](PLAN.md#pr-notes-for-reviewers) and [Task 06 checklist](task-06-verify-and-document.md) record the functional changes from `main` for C8, C12 and C13. C7 restricts only the new runner API. C9 adds a copy overload. No remote changes were made.

### Follow-up verification

The first full run caught a regression in the settlement change. A policy can reserve every call position before execution. Matching call counts alone lost a later denial's text when an earlier tool failed. The runner now checks that every call has a result before reusing an outcome. All 544 cases in the focused rerun passed, including the existing unanswered-call matrix.

The original standalone probes confirmed that the four adapters used the captured transformer on both requests, both resume styles emitted one cancellation event, invalid publisher output terminated with one error and all twelve failed-round correlation cases stored IDs `[1, 2]`. Queued rejections produced no tool side effects. The framework cancellation case, concurrent configuration copies and a publisher resume covering early and late cancellation each passed 40 consecutive executions.

**Final verification on December 17, 2026.** The ten-module offline Maven reactor on JDK 21 targeting Java 17 passed **8,211 of 8,279 tests**, with 68 skipped and zero failures or errors. The run includes all 246 AI Service compensation tests and all 18 unanswered-call tests. The separate cross-agent compensation run passed all 29 tests. The focused and repeated runs above are separate checks, not additional reactor tests.

Spotless checked all 52 added Java files. Strict private and protected Javadoc checks passed for all 53 changed production sources. The protected HTML contains seven links to the intended builder methods. The cumulative whitespace and line-length checks passed with the previously approved bridge message exception. The signature comparison found no missing or changed declarations among 586 baseline public and protected declarations on public types. This comparison excludes removed private helpers and does not replace Task 06 Revapi or downstream verification.

## Second cumulative review (2026-12-18)

**Reopened #7218.** Reviewed the whole uncommitted tree against `2c15b7bb6` and the merge-base `8cbf85452`: the runner package, `ToolService`, `ToolExecutionRound`, both streaming adapters, the blocking and future bridges, the guardrail changes, the tests and the guides. Four read-only reviewers covered the runner API, `ToolService`, `DefaultAiServices` with the guardrails, and tests with docs. I re-checked each High and Medium finding myself. "Verified" means I traced or ran it. "Reported" means a reviewer traced it and I confirmed the cited code by reading, without running it. No production or test source was changed. The two temporary artifacts (a probe test and a baseline worktree) were removed.

The 19 earlier findings (C1–C19) and findings 1–74 of Task 05 are not repeated. None of them regressed in the spot checks.

### High priority

**D1. The agentic module regressed: tool-loop events no longer reach agent listeners.** Verified by running the tests. `AgentAiServiceEventTest` fails 3 tests and errors in 1 on this tree (`ai_service_events_are_notified_between_the_agent_invocation_callbacks`, `tool_compensation_is_notified_when_the_ai_service_compensates_on_tool_errors`, `ai_service_events_of_a_streaming_agent_are_notified`, and a 10 s timeout in `cancellation_of_a_streaming_agent_is_notified`). All 26 pass at `8cbf85452`. The rest of the module passes (861 tests, those four are the only failures).
- `AgentBuilder.java:267–268` evaluates `aiServices.build()` before constructing `AgentInvocationHandler`. `DefaultAiServices.java:218` therefore captures the original registrar in `context.toolLoopConfig` through `ToolService.createToolLoopConfig` (`:1452`). The `AgentInvocationHandler` constructor (`:81`) then replaces `context.eventListenerRegistrar` with a `ForwardingRegistrar`, which is how agent listeners get `AgentAiServiceEvent`.
- `DefaultToolLoopRunner` fires through `config.eventListenerRegistrar()` (`:146`, `:544`, `:951`), the stale one. Events fired in the loop never reach the agent: `ToolExecutedEvent`, `ToolCompensatedEvent`, the request and response events of rounds 2 and later, and (for streaming) the completed, error and cancelled events. `Started` and the first round still use the live field, so the stream of events is partial rather than absent.
- The task 04 review noted that agentic "sets only the four live callbacks" and missed the registrar swap. Task 06 owns only `CrossAgentCompensationTest` for this module, so the plan would not have caught it.
- **Decision needed.** Options: (a) the config captures a registrar that delegates to `context.eventListenerRegistrar` on every call, which keeps the old live behavior and is invisible to frameworks; (b) `AgentInvocationHandler` refreshes `context.toolLoopConfig` after installing the forwarding registrar, or installs it before `build()`. Option (a) fixes every framework that swaps the registrar after build, while (b) fixes only agentic. Whichever is chosen, add a core test that replaces `context.eventListenerRegistrar` after `build()` and asserts loop events reach it, and run the whole agentic module in Task 06, not only the cross-agent cases.

**D1 decision and fix (2026-12-18): delegating registrar (option a).** `ToolService.createToolLoopConfig` now captures a private `LiveListenerRegistrar` that forwards `register`, `unregister`, `fireEvent` and `shouldThrowExceptionOnEventError` to the registrar the context has at the time of the call. Option b (agentic only) and option c (both) were rejected: b leaves other frameworks that swap the registrar broken, and c adds a second change with no behavior gain. The new `AiServiceListenerRegistrarSwapTest` replaces the registrar after `build()` and checks one `ToolExecutedEvent`, two request events and one completed event on the replacement, none on the original, for blocking, future, TokenStream and publisher calls. All four failed before the change. `AgentAiServiceEventTest` passes 26 of 26 again. The C8 paragraph in `PLAN.md` now names the registrar as the one live exception to the snapshot.

### Medium priority

**D2. The per-failure WARN for a tool execution error is gone in blocking and TokenStream modes.** Verified with a probe. Blocking call, one tool that throws `IllegalStateException("probe-boom")`, default handlers: the answer is delivered, and `probe-boom` does not appear in stderr.
- At the merge-base `ToolService.EXECUTION_ERROR_TO_LLM` (`ToolService.java:129–142` there) logged "Tool '{}' execution failed. The error message is being returned to the LLM… Error: {}" with the stack trace for each failure.
- `createToolLoopConfig` now passes the raw, nullable handler. `DefaultToolLoopRequest` falls back to `profile::defaultExecutionErrorHandler`, which for the sync profile is the plain `ToolExecutionErrorHandler.sendExceptionMessageToLlm()` with no logging (`ToolLoopExecutionProfile.java:178–180`). The runner applies it to its per-run service, so the field default is no longer used on the runner path.
- `ToolErrorLoggingTest` still passes because it calls `new ToolService().executionErrorHandler()` directly.
- No decision in the plan covers this. A developer relying on defaults no longer sees which tool failed, although the message still goes to the LLM. **Decision needed:** restore the log by making the sync default a logging handler, or record the removal in the PR notes. Add a test through the AI Service, not through the service getter.

**D2 decision and fix (2026-12-18): restore the log (option a).** `ToolService.defaultSyncExecutionErrorHandler()` (`@Internal`, `@since 1.26.0`) exposes the merge-base default, which sends the error to the LLM and logs the WARN. `ToolLoopOperations.defaultExecutionErrorHandler()` now returns it, so the sync and asyncDecisionsOnly profiles (blocking and TokenStream) log again. The async profile still fails the invocation unless the error is visible to the LLM. The new `ToolExecutionErrorLoggingTest` goes through a real blocking call and a real TokenStream, and checks the WARN with the tool name and the exception, and that a custom handler silences it. The two default-path tests failed before the change. The service, agentic and test modules pass (4,857, 861 and 406 tests, 0 failures).

**D3. Waiting for concurrent tools in a blocking call can no longer be interrupted.** Verified by reading. The merge-base waited with `future.get()` and, on `InterruptedException`, restored the flag and threw (`ToolService.java:4360–4366` there). `executeToolsAndCollectOutcome` (`:3763`) calls `execution.join()`, which ignores interrupts. With `executeToolsConcurrently()` and two or more calls, a caller thread that is interrupted by a timeout or a cancel stays blocked while any tool hangs. The same applies to the response or tool worker that runs a TokenStream sync round. Wait with `get()`, restore the flag, settle or abandon the remaining waits and fail with a runtime exception. Test with a hung tool and an interrupted caller.

**D3 fix (2026-12-18).** `ToolService.executeToolsAndCollectOutcome` waits with `execution.get()` again. An `InterruptedException` restores the interrupt flag and throws `RuntimeException(interrupted)`, as the merge-base did. A fatal error from a call is still rethrown, and an ordinary failure still waits for the other calls. The new `ToolWaitInterruptionTest` interrupts a blocking call that waits for a hung tool and a quick one. It passes at the merge-base, timed out after 5 s on this tree before the change, and passes after it. I probed memory after the interrupt: both this tree and the merge-base leave the user and AI messages with no tool results, so the interrupted call leaves its tool calls unanswered in either version. That is not a regression, so I did not add a memory assertion, but it means a later call on the same memory would send an AI message with unanswered tool calls. I left it alone: tell me if you want it tracked as a separate finding. The service, agentic and test modules pass (4,858, 861 and 406 tests, 0 failures).

**D4. A negative `maxToolCallingRoundTrips` used to mean "no limit" and now fails at `build()`.** Verified by reading. The old loops tested `roundTripsLeft-- == 0` (`ToolService` and `AiServiceStreamingResponseHandler` at the merge-base), which a negative start never reaches. `createToolLoopConfig` runs from `DefaultAiServices.build()` and `DefaultToolLoopConfig` calls `ensureNotNegative` (`ToolLoopConfig.java:404`), so `maxToolCallingRoundTrips(-1)` throws at startup. The `AiServices` Javadoc is silent. Either map a negative value to unlimited (compatible) or document the range and add a PR note.

**D4 decision and fix (2026-12-18): keep a negative limit working (option a).** `ToolService.createToolLoopConfig` maps a negative `maxToolCallingRoundTrips` to `Integer.MAX_VALUE`. The round-limit gatekeeper only compares `round > maximum`, so there is no overflow. A limit of 0 still rejects the first tool call, and `ToolLoopConfig` still rejects a negative value set directly on its builder. The `AiServices.maxToolCallingRoundTrips` Javadoc now says "A negative value means that the number of responses is not limited." The new `NegativeRoundLimitTest` fails on this tree before the change for blocking and TokenStream with the `build()` error, and passes after. It also pins that a limit of 0 rejects the first call. The only added line over 120 characters is still the approved one. The service, agentic and test modules pass (4,861, 861 and 406 tests, 0 failures). No PR note is needed, since the behavior matches `main`.

**D5. One unconvertible tool result aborts both result storage and the rollback after cancellation.** Verified by reading. `buildResultMessagesAfterCancellation` (`ToolService.java:4438–4450`) calls `toResultMessage(call)` unguarded. The failed-round paths use `convertibleResultMessage`, which falls back to a "tool failed" text when `resultContents()` throws. On the cancellation path the exception escapes `storeResultsAndRollBackCanceledRound`, the cleanup logs a WARN, no results are written (the stored AI message keeps unanswered calls) and `compensateAfterResultStore` never runs. Use the same fallback and add a cancellation test with a throwing result supplier.

**D5 fix (2026-12-18).** Three unguarded conversions of an unconvertible result sat on the cancellation path, and all three had to change before the rollback worked. `buildResultMessagesAfterCancellation` now converts each result with a guard that falls back to the "tool failed" text and logs a WARN. `resultMessages`, which `takeCompensableOnCancellation` uses to collect the compensable executions, now uses the existing `resultMessageOrFailed`. `fireCompensatedEvents` converts the contents for the `ToolCompensatedEvent` with a guard (`convertibleResultContents`) so one bad result cannot hide the events of the other rolled-back tools. The new `ToolLoopCancellationTest.cancellation_answers_a_call_whose_result_cannot_be_converted_and_still_rolls_back` runs in all three profiles. It cancels after an eager credit whose result supplier throws, then checks that the stored call gets a result, the undo runs once and the compensation is reported. Without the first two edits it errored in all three profiles (the result was never stored and the undo never ran). With them the event conversion was the last failing step. The service, agentic and test modules pass (4,864, 861 and 406 tests, 0 failures).

**D6. The runner reads `InvocationContext.originalUserMessage()` to find the turn in memory.** Reported, traced end to end by the reviewer, not run. `DefaultToolLoopRunner.startLoop` (`:276–279`) replaces the augmented user message with `invocation.originalUserMessage()` before building the round's preceding messages. A framework that passes `userMessageForModel(augmented)` with a context that has no `originalUserMessage` (the default is `null`) leaves the augmented message in the prefix. `ToolTurnMemory.findSnapshot` then cannot match the stored turn, cleanup logs "Cannot identify the canceled turn", leaves memory unchanged, and the stored tool calls get no results. This is the implicit contract the plan's "Single entry and exit point" and "Augmented user message" rows try to avoid, and the public Javadoc of `ToolLoopRequest.Builder.userMessageForModel` does not state it. Pass the stored message explicitly, or validate and document the requirement. Add a cancellation test with a context that has no original message.

**D6 decision and fix (2026-12-18): document the contract and pin it with tests (option a1).** A `build()` check was rejected: `ToolService.userMessageForModel` returns the augmented message whenever it differs from `originalUserMessage()`, and a null original always differs, so the deprecated bridge already produces that combination for any framework whose context lacks the original message (`ToolService.java:1851–1852`). A check would make those calls throw although only cancellation repair is affected. An explicit `storedUserMessage` input (option b) was not chosen. The `ToolLoopRequest.userMessageForModel()` and `Builder.userMessageForModel` Javadoc now state that it applies only with chat memory, that `InvocationContext.originalUserMessage()` must be the message the chat memory holds, and what happens without it: the tools are still rolled back, but the runner logs "Cannot identify the canceled turn", leaves memory unchanged, and the stored tool calls stay without results. The new parameterized `ToolLoopCancellationTest.cancellation_repair_needs_the_original_user_message_when_the_model_gets_an_augmented_one` pins both sides in all three profiles: with the original message the stored call is answered, without it the undo still runs once and memory is left unchanged. The service, agentic and test modules pass (see below).

**D7. Blocking calls lose an explicit `CompletionException` thrown by the model in rounds 2 and later.** Reported, read-verified. `invokeModel` unwraps unless `preserveExceptionIdentity` (`DefaultToolLoopRunner.java:969–972`), `finishRun` unwraps again and `runToolLoopSync` a third time, so a `ChatModel` that throws `new CompletionException(cause)` surfaces `cause` in round 2, while its first call (made in `DefaultAiServices`) throws the wrapper. The merge-base propagated the same instance. Task 05 finding 22 and its decision covered TokenStream only. Keep identity for blocking too, or record the change in the PR notes.

**D7 decision and fix (2026-12-18): preserve identity for blocking calls (option a).** `ToolLoopOperations.preservesModelExceptionIdentity()` is `false` by default and `true` for the sync profile. The runner combines it with the streaming option into `preserveModelExceptionIdentity` and uses it only for the model failure in `invokeModel`, so a failure of a tool or of a callback is still delivered as its cause (`ConcurrentToolFailureTest` pins that). `ToolService.runToolLoopSync` reads the failure with `handle()`, so an explicit `CompletionException` that the model threw is no longer confused with the one `join()` adds, and rethrows it unchanged. The async profile is unchanged. The new `ModelCompletionExceptionIdentityTest` checks, for a blocking call, that an explicit `CompletionException` reaches the caller as the same instance on the first request and on a request after a tool call, and that an ordinary exception does too. The later-request case failed before the change and the first-request case passed, which is the inconsistency the finding described. The first draft of the change also unwrapped nothing for a tool failure by mistake: `ConcurrentToolFailureTest` caught it and the model-only scope fixed it. I could not compare the future path against the merge-base, because a handler-only `ChatModel` has no `doChatAsync`. I did not change it. The service, agentic and test modules pass (4,873, 861 and 406 tests, 0 failures).

**D8. User guides contradict the new behavior or use internal terms.** Verified by reading and against the code.
- `non-blocking.md:207–209` still says compensating actions "are not offloaded: they run on the thread that starts the rollback". Cancellation cleanup now runs on the tool executor (or the TokenStream response processor) with the captured context restored (`CanceledRunCleanup`, `TokenStreamDeliveryTest.cancellation_restores_context_once…`). `tools.md:2318` points back to a paragraph that no longer says this, and the "captured context" list at `non-blocking.md:330` omits cleanup.
- `non-blocking.md:279` still says "gatekeeper, response listener or initial reply write". Finding 52a fixed the same word only in `tools.md` and the `AiServices` Javadoc. "Local rollback" is also undefined there.
- `ai-services.md:722`, `tools.md:2183,2432` and `guardrails.md:474–481` describe a "response processing executor" and a "separate response processor". Users cannot configure either (`AiServiceTokenStreamParameters` is `@Internal`, its setter is deprecated for removal). Say "a framework-supplied response executor", or move the notes to the framework section, and use one term.

### Low priority

**Code**
- **D9. Orphaned Javadoc in `ToolService.java:3064–3081`.** The block that describes `resultMessagesOfFailedRound` now sits above the Javadoc of `buildResultsAfterFailedWrite`, and `resultMessagesOfFailedRound` (`:3083`) has none. Move it back.
- **D10. `reportCompensation` does not restore the interrupt flag in its cancellation branch.** `DefaultToolLoopRunner.java:229–238`. Every other `Throwable` catch in the file calls `restoreInterruptIfInterrupted`.
- **D11. `ToolLoopConfig.Builder(ToolLoopConfig)` runs the registrar field initializer.** `ToolLoopConfig.java:190,195–211`. `AiServiceListenerRegistrar.newInstance()` loads providers and registers observability listeners on a throwaway registrar, then line 209 overwrites it. `StreamingToolLoopAdapter.java:138` and `:441` copy the config per streaming invocation, so the cost is per call. Leave the field null and default it in `DefaultToolLoopConfig`.
- **D12. A result's `toBuilder()` copies the derived `aggregateTokenUsage`.** `ToolLoopResult.java:155,325,494`. The copy keeps the old sum, so changing the responses on a copy leaves a stale aggregate, and the "by default the builder sums the reported usage" Javadoc is false for copies. Track whether it was set explicitly, or document it.
- **D13. `toolApprovalEnabled()` and `isToolApprovalEnabled()` on `ToolLoopConfig` differ in meaning.** `:122,129–133`. The first is the raw flag. The second also counts the approver and a policy that can require approval, and neither counts registered tools that require approval (only `ToolService` does). Rename the raw flag or drop it from the interface.
- **D14. `userMessageForModel` is silently ignored without chat memory.** `DefaultToolLoopRunner.java:916–918`. State it in the Javadoc, or reject the combination in `build()`.
- **D15. `AiServiceContext.toolLoopRunner` "must not be null" is not enforced.** A null fails with an NPE after the first model call (blocking) or inside a future. Check it in `DefaultAiServices.build()`.
- **D16. Three code paths decide what to do when `toolLoopConfig` is null.** `DefaultAiServices.java:1206–1213`, `AiServiceContext.java:135–137` and the bridge. `build()` always sets it, so the branches are dead in core and keep a second source of truth. Use one helper or drop the branches.
- **D17. `ToolApprovalReviewInput` lives in package-private `DefaultAiServices` but is imported by the public parameters class.** `ResumeInvocation` and `ResumeSetup` copy five fields by hand under two names for the guardrail parameters (`guardrailParams`, `commonGuardrailParam`). Make the record top level and let `ResumeSetup` embed `ResumeInvocation`.
- **D18. Dead `unsavedRequests` parameter.** `compensateOnCancellation(Async)` now always receives `List.of()`, so `withoutToolsOf` and `indexOf` are unreachable from the runner. Remove them with the deprecated methods in Task 06 and mark the sync `currentRound` `@Nullable`.
- **D19. `settleFailedCalls` pairs `calls()` with the stored requests by list index.** Suspicion. `ToolExecutionRound.java:490–511,1200–1209`. A call skipped by a cancellation race shortens `calls()`, which would shift the pairing. The window is narrow (the runner checks cancellation just before). Match by position as `buildStoredCallsOutcomeAfterCancellation` does.
- **D20. Smaller style points.** The `BiFunction` overloads of `ToolAwareRepromptExecutor.wrap` and `wrapAsync` (`:127–131,188–191`) have no Javadoc. `DefaultGuardrailService.executeGuardrailsWithAsyncReprompts` (`:44–55`) uses `isEmpty()` with `orElseThrow()` instead of `map` and `orElseGet`. `AnnouncedToolCall` reports a missing position as "must not be negative, but is: null" (`:73,146`). `DefaultToolLoopModelRequest.announce` can throw `IllegalArgumentException` that its Javadoc does not list.

**Javadoc and documentation**
- **D21.** Public `@Experimental` Javadoc and `build()` messages name internal bridge concepts: "prepared tools", "approval claim", "streaming delivery" and "the deprecated ToolService bridge" (`ToolLoopRequest.java:134–153,229–230,474–475,569–593`). Say "inputs set through internal bridge APIs" in public text and keep the details in `@Internal` Javadoc.
- **D22.** Javadoc gaps in the runner API: `ToolLoopObserver` does not say that tool callbacks can run concurrently on executor threads, or that `onIntermediateResponse` is skipped after cancellation. `ToolCallResponseVerdict.fail` says "original cause" but the runner throws that exact instance and adds suppressed exceptions to it, so callers must create a new one per call (same for `ToolRoundGatekeeper`). The gatekeeper announcement check short-circuits (`ToolLoopRound.java:122`), so a configured gatekeeper is not consulted once an earlier one waits, and never in a policy-decided round.
- **D23.** "The four tool execution callbacks remain live" (`AiServiceContext.java:70`, `tool-approval.md:2246`) does not name them, and `onToolCompensated` is a fifth that is wired only through the runner. List them.
- **D24.** Wording: "by default" in `tools.md:1333`, a publisher-only sentence in the dynamic-tools section (`:1339`), "must become available again" (`guardrails.md:308–310`), "This does not prevent compensation" (`TokenStream.cancel()`), "replacing the memory snapshot" (`tools.md:2455`).
- **D25.** Task 06 items that are still open and verified missing: the per-tool-loop `maxToolCallingRoundTrips` budget on `AiServices` and in `ai-services.md`, the `toolGuardrailService` note in `tool-approval.md`, and a test that a stale approval is rejected before providers run (no provider-counting stale-resume case exists in any style).

**Tests**
- **D26.** About 60 `join()` calls in the async `tool/loop` test classes have no timeout, and those classes have no `@Timeout` (suspicion; `ToolLoopAnnouncementTest`, `ToolLoopCancellationTest`, `ToolLoopAsyncTest`, `ToolLoopCleanupExecutorTest` and others). A regression hangs until the 240 s surefire limit, as in Task 05 finding 63.
- **D27.** `ToolResultsInMemory` is package-private in `dev.langchain4j.service`, so the same filter chain is repeated in `tool.loop`, `tool.framework` and three times inside `StreamingToolLoopTest`.
- **D28.** `@Isolated` and `@Execution(SAME_THREAD)` have no recorded reason except in `ToolLoopCleanupExecutorTest`. The explicit `SAME_THREAD` is redundant with `@Isolated`.
- **D29.** Four new test methods exceed 80 lines (`ToolLoopAnnouncementTest:295` at about 133 lines, `ToolLoopCancellationTest:215`, `ToolLoopExecutionProfileTest:243`, `TokenStreamDeliveryTest:226`). Extract the inline memory and gatekeeper.
- **D30.** Two test names claim more than they assert, and one negative assertion is immediate (suspicion): `copying_the_request_preserves_delivery_and_the_captured_transformer` and `the_publisher_rolls_back_a_canceled_eager_call_without_reporting_an_executed_event` (`StreamingToolLoopTest:693–718,1331–1357`).
- **D31.** The `guardrails.md` example of a `ClassCastException` for a `Flow.Publisher` is tested only through a custom `GuardrailService`. Add a case with a real `OutputGuardrail` that returns `successWithResult("Approved")`, or reword the guide.

### Fixes without a decision (2026-12-18)

The items below had one reasonable fix, so they were done without asking. Each is checked by the full service, agentic and test-module run (4,874, 861 and 406 tests, 0 failures), strict Javadoc on the changed sources, and `git diff --check`.

- **D8.** `non-blocking.md` now says that the rollback runs on the thread that processes the round after a tool error, and on the tool executor with the captured context restored after a cancellation, and lists cleanup among the tasks that get the captured context. The sentence that named a "gatekeeper" and an undefined "local rollback" now names the model call, a response listener, the round limit and saving the reply, and says that only a tool error or a cancellation rolls tools back. `tools.md:2318` matches. Three guides now say "a framework-supplied response executor" instead of three different names.
- **D9, D10, D11, D15, D20.** The orphaned Javadoc is back on `resultMessagesOfFailedRound`. `reportCompensation` restores the interrupt flag in its cancellation branch. `ToolLoopConfig.Builder` creates the registrar in its no-argument constructor, so a copy no longer loads the providers for nothing. `DefaultAiServices.build()` rejects a null `toolLoopRunner` (`NegativeRoundLimitTest` covers it). `AnnouncedToolCall` reports a missing position as "must not be null", `announce` lists its `IllegalArgumentException`, the two `BiFunction` overloads have Javadoc and `DefaultGuardrailService` uses `map` and `orElseGet`.
- **D13, D14.** The Javadoc of `toolApprovalEnabled()` and `isToolApprovalEnabled()` says what each counts. D14's Javadoc is the D6 change.
- **D21, D22, D23, D24, D25.** Public Javadoc of `ToolLoopRequest` no longer names the bridge. `ToolLoopObserver`, `ToolRoundGatekeeper` and `ToolCallResponseVerdict` state the threading, the short-circuit and the exception-instance rules. The captured-settings note names the four callbacks and says that the listener registrar is live (the D1 change). The wording fixes in `tools.md`, `guardrails.md` and `TokenStream.cancel()` are done, and the publisher's single subscription with chat memory moved to `non-blocking.md`. The per-loop `maxToolCallingRoundTrips` budget is on `AiServices` and in `ai-services.md`, and `tool-approval.md` has the tool guardrail note.

### D26 fix (2026-12-18)

The suspicion held, and it was larger than the "about 60" in the finding: 105 `join()` calls in 15 `tool/loop` test classes, and none of them had a `@Timeout` (the module's `junit-platform.properties` sets no default timeout). All 15 classes now have `@Timeout(value = 15, threadMode = SEPARATE_THREAD)`, the same bound as `TokenStreamDeliveryTest`. The separate thread matters, because a thread blocked in `CompletableFuture.join()` ignores a same-thread interrupt. A temporary test that joined a never-completed future failed by name after 15 s, where before it would have run until the 240 s surefire limit. It was removed. The 670 `tool.loop` tests still pass.

### Decisions and fixes for D12, D16, D17 and D27 (2026-12-18)

- **D12: track whether the usage was set explicitly (your choice).** Each result record (`DefaultCompleted`, `DefaultReturnedImmediately`, `DefaultSuspended`) now also holds `explicitAggregateTokenUsage`, the value a builder set, and `toBuilder()` copies only that one. A copy sums the usage of the responses it ends up with, so changing `finalResponse` on a copy no longer leaves the old total. A value that was set survives copies and can be replaced. The builder Javadoc says so. `ToolLoopResultTest` has three new cases (a copy re-sums, a set value survives and can be replaced, suspended and immediate copies re-sum). The result API is unreleased, so no compatibility note is needed. `ImmediateReturnWithReplacedToolServiceTest`, which copies the total by hand, still passes.
- **D16: one helper (your choice).** `AiServiceContext.effectiveToolLoopConfig()` returns the captured config or creates one, and `DefaultAiServices.transformChatRequest` and `StreamingToolLoopAdapter.configuration` use it. I did not use it in `AiServiceContext.isToolApprovalEnabled()`: that check runs while the AI Service method runs, before any start or subscription, and creating a config there would move a configuration failure out of the run's error handling. `StreamingToolLoopTest.a_publisher_setup_failure_reaches_the_subscriber_and_listener_after_subscription` caught this on the first attempt. The method says why. The transformer branch of `DefaultAiServices` used `context.chatRequestTransformer` directly when the config was null, and the config's transformer wraps that same one, so behavior is unchanged.
- **D17: `ToolApprovalReviewInput` is a top-level package-private record, and `ResumeSetup` embeds `ResumeInvocation`.** I did not need a decision: the type is package-private, as before, so no visibility or annotation question came up. The parameters class no longer imports a nested type of `DefaultAiServices`. `ResumeSetup` no longer repeats five fields under two names (`guardrailParams` and `commonGuardrailParam`). It keeps one name, `guardrailParams`.
- **D27: only the copies inside `StreamingToolLoopTest` (your choice).** Three chains now use `ToolResultsInMemory`. The other packages keep their copies, as finding 43 decided.

The service, agentic and test modules pass (4,877, 861 and 406 tests, 0 failures), Spotless checked the new and reformatted test file, and `git diff --check` passes.

### D19, D25 test, D28–D31 (2026-12-18)

- **D19 was a real bug, now fixed.** `ToolExecutionRound.settleFailedCalls` paired `calls()` with the stored requests by list index, but `calls()` leaves out a call that was skipped on cancellation. A probe skipped the first of two queued calls and ran the second: the settled outcome reported request `1/a` (the skipped one) with `result-b`. It now pairs by position: the stored requests are keyed by the positions the caller passed, and each reported call takes the request at its own position. `ToolExecutionRoundSettleAfterCancellationTest` pins it and fails without the fix (`expected "2" but was "1"`). The window is narrow, because the runner checks cancellation just before, which is why the existing suites never hit it.
- **D25, the provider-count test.** `ToolApprovalIntegrityTest.a_stale_resume_fails_before_any_tool_provider_runs` runs in all four modes. A counting `ToolProvider` is not called again by a second resume of the same response, which fails with `NOTHING_TO_RESUME`. With a temporary change that resolves providers before the stale check, all four modes failed, so the test can fail.
- **D28.** The 11 `@Isolated` classes now say why in a comment: process-wide `System.err` (the log capture tests), `ExecutorProvider` (`TokenStreamDeliveryTest`, `ToolLoopExecutionProfileTest`, `ToolLoopCleanupExecutorTest`) or the default `Locale`. `@Execution(SAME_THREAD)` is gone from the classes this branch adds or changes, because `@Isolated` already runs a class alone. Pre-existing classes that this branch does not otherwise touch keep it. `StreamingToolLoopTest` is `@Isolated` but I found no process-wide state in it: I did not invent a reason, and it is still isolated. If you want it parallel, that is a one-line change plus a run to see whether anything in it depends on exclusive timing.
- **D29.** Four long methods are now 67, 38, 55 and 65 lines (from 133, 88, 87 and 85). Failing stores, gatekeepers, guardrails and models became small named helpers in the same class, and the assertions did not change. The class counts are unchanged (123, 102, 24 and 52 tests).
- **D30.** `copying_the_request_preserves_delivery_and_the_captured_transformer` is now `a_decorator_copying_the_request_with_new_settings_still_streams_and_uses_the_captured_transformer`, which is what it checks. The negative assertion in `the_publisher_rolls_back_a_canceled_eager_call_without_reporting_an_executed_event` now keeps checking for 300 ms (Awaitility `during`) because a wrong event would arrive after the rollback.
- **D31.** `AiServiceStreamingPublisherGuardrailTest` has a case with a real `OutputGuardrail` that returns `successWithResult("Approved")`. The subscriber ends with a `ClassCastException`, there is no final event, and one error event fires, as the guide says.

The service, agentic and test modules pass (4,883, 861 and 406 tests, 0 failures). `git diff --check` passes and Spotless checked the new and reformatted test files.

### Task 06 follow-up (2026-12-18)

- **D18 is complete.** Both cancellation paths now accept a nullable current round. Removed `unsavedRequests`, `withoutToolsOf` and its identity search. The caller audit confirmed that the deprecated framework dispatch methods do not depend on them. See the [Task 06 outcome](PLAN.md#task-06--retire-unused-steps-and-verify-compatibility).

### Checked without new findings

- **Public API:** a signature comparison of public and protected members for every changed file against `8cbf85452` found nothing removed or changed outside `@Internal` or package-private types. The new `GuardrailService` default method follows the `executeGuardrailsAsync` precedent. All six `ToolService` loop methods, the `ToolLoopContexts` helpers and `ToolServiceResult.buildRepromptRequest` carry `@Deprecated(since = "1.26.0", forRemoval = true)` with accurate replacement text. Every new public type has `@Experimental` or `@Internal` and `@since 1.26.0`.
- **Copy completeness:** all 15 components of the config, all 26 of the request and every result builder survive their copies.
- **Guardrail executor:** attempt counting for `maxRetries` of 0, negative and positive, the reprompt history, `CancellationChain` handling, recursion depth and exception types match the old loop.
- **Blocking and future paths:** event order and exactly-once terminal events, the stale-resume pre-check before the started event and provider resolution, cancel wiring for futures and resumes, `userMessageForModel` against the old rule, and immediate return.
- **Round internals:** the `claimed`/`taken` handoff in `dispatchToolExecution` and `executeToolAsync` completes each future once, and `recordEagerToolResultsWithoutErrorSignal` does not double-report.
- **Standards:** `git diff --check` passes. The only added line over 120 characters is the approved one. No `System.out`, `printStackTrace`, `Thread.sleep` or TODO in added code. No JUnit or Hamcrest assertions. No unused imports in the changed production files. No mention of #3162 or a release name in added public text. Spotless passes on all 52 new Java files.

### Verification

- Focused run (`StreamingToolLoopTest`, `TokenStreamDeliveryTest`, `AiServiceTokenStreamEarlyFailuresTest`, `AiServiceStreamingPublisherTest`, `AiServiceTokenStreamTest`, the guardrail and runner suites, `AiServiceToolLoopDispatchTest`): 959 tests, 0 failures, JDK 21 targeting Java 17.
- Agentic module, `dev.langchain4j.agentic.**.*Test`: 861 tests, 3 failures and 1 error, all in `AgentAiServiceEventTest` (D1). The same class passes 26 of 26 at `8cbf85452`.
- D2 probe: removed after the run. The worktree was removed and pruned.
- Not run: the full ten-module reactor, Revapi, strict Javadoc, `-Xlint` removal checks. The branch is 12 upstream commits behind `upstream/main`, including #7340, which changes `AiServiceStreamingEventPublisher`, `AiServiceStreamingResponseHandler` and `ToolService`. Task 06 already owns that sync.

### Bookkeeping done during this review

- Task 06 checklist: added an item for findings D1–D31, with D1 as a blocker for the PR and a requirement to run the whole agentic module.
