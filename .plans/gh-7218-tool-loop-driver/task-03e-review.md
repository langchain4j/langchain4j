# Review of Task 03e (#7218): hand-off to the implementing agent

Review of the uncommitted Task 03e work on `gh-7218-tool-loop-driver`, written 2026-12-15. Task 03e is reopened. Two design decisions came out of the review and are recorded in `.plans/gh-7218-tool-loop-driver/PLAN.md` under Agreed decisions. The PLAN.md rows are authoritative, and this file summarizes them. The task file `task-03e-eager-starts-and-cancellation.md` has new "What to do" bullets and two unchecked "Done when" items. `task-03f-resume.md` has one new bullet for the resume case.

This review file lives next to the task file. The user decides whether to commit it.

## Session rules (unchanged from the task file)

- Run the routine in PLAN.md "Before each task and step" first.
- Leave everything uncommitted for the user's review. No PR.
- Do not change a decision while implementing. Raise any conflict with the user.
- Run Spotless on new files only.
- Run the `langchain4j` module tests before reporting done, and update the Task 03e Outcome in PLAN.md with the new evidence. Its heading now says "reopened 2026-12-15".

## Part 1: implement two new decisions

### Decision A: Missing results after cancellation (PLAN.md row of that name)

Problem: `decideAndStoreResponse` stores the AI message before its calls run. If cancellation arrives before `processToolResults` stores the results, `compensateOnCancellation` passes the drained round's requests as unsaved, so `rewriteChatMemoryForCompensatedTools` skips them, and nothing else writes a result. Memory then ends with an `AiMessage` whose tool calls have no results, and providers reject that on the next call. The same happens to a marked suspension message when the run is canceled before `Suspended` is delivered. The loop package never calls `ToolApprovalMarker.storeMissingResults` or `ToolService.cancelledResultMessage`. Legacy does both (`AiServiceStreamingResponseHandler.java` around lines 669 and 805-830).

What to build:
1. **Always, not only with compensation.** `DefaultToolLoopRunner.finishRun` (around line 217) currently gates all cancellation cleanup on `config.compensateOnToolErrors()`. Split it: storing missing results always runs, and the rollback stays gated.
2. **Order: store first, then roll back.** Once the round's started tools settle, store a result for each call of the stored AI message that has none, in call order. A call that ran gets its real result, and a call that never started gets `ToolService.cancelledResultMessage`. Then run the cancellation rollback, which rewrites compensated results through the existing `rewriteChatMemoryForCompensatedTools`, and stop passing the current round as `unsavedRequests`. Accepted cost: compensated calls are written twice.
3. **Suspension.** "Delivered" means the run future completed normally with `ToolLoopResult.Suspended`. If the run future ends canceled after the marked message was stored, store results with `ToolApprovalMarker.storeMissingResults`, or `storeMissingResultsAsync` on the `async()` profile. That helper writes only while the message is still last in memory, and the write ends the suspension. Leave a delivered suspension alone. Keep the legacy texts: `ToolApprovalMarker`'s "not completed" text for suspension calls and `cancelledResultMessage` for round calls.
4. **Failures.** Log a failed store at WARN (SLF4J) with the exception, worded like legacy's "Failed to store the results of the tool calls of an invocation that was cancelled". The rollback and its `onToolCompensated` reports still run, and the run stays canceled. Rethrow a `VirtualMachineError` thrown synchronously, as `reportCompensation` does.
5. **Track state.** `collected` only covers the rollback. You also need to know whether the current round's AI message (plain or marked) was stored, and whether its results were stored.
6. **Memory contract.** Use the profile's memory contract: `add` on `sync()` and `asyncDecisionsOnly()`, `addAsync` on `async()`. Without chat memory, only the internal history changes. That history is never returned after a cancellation, so nothing extra is needed there.

Tests go in `ToolLoopCancellationTest` (all profiles, `MessageWindowChatMemory`). Each asserts that every tool call in memory has a result, in call order:
1. Cancel inside the first of two calls, compensation on and off (parameterized). Memory ends as user, AI (two calls), call 1's result, call 2's canceled result. Call 1's result is the rolled-back text with compensation on, or the real result with it off.
2. Cancel after an eager start, before the response arrives. No AI message is stored, so no results are stored, but the started tool is still rolled back.
3. A suspension canceled before delivery: an escalating approver, with cancellation from `onIntermediateResponse`. The run is canceled, and the marked message is followed by "not completed" results.
4. A suspension that was delivered, then canceled. The result is `Suspended`, and memory still ends with the marked message without results.
5. A failed store: a small local `ChatMemory` test double whose `add`/`addAsync` fails after the cancellation. The run is canceled with nothing suppressed, and the rollback is still reported to `onToolCompensated`.

Do not assert the WARN log: the module has no log-capture utility, and the rules say not to add test libraries. Say so in the Outcome. Do not repeat the last-message guard here; `ToolApprovalUnansweredCallsTest` covers it.

### Decision B: Failures after an eager start (PLAN.md row of that name)

Problem: suppose a call of the current round started eagerly, and the run then fails for a reason other than cancellation:
- a failed model call;
- a `decideOnAnnouncedCall` that throws or returns null for a later announcement (`ToolLoopRound.java` line 86);
- a `decideOnResponse` failure (`currentRound.checkToolCallResponse` in `processModelResponse`, around line 295).

Then `finishRun` fails the run at once. The started tools keep running, `onToolExecuted` fires after the run ended, no registrar `ToolExecutedEvent` fires, and their successes never reach the compensable accumulator.

What to build:
1. Wait for the started calls (`ToolLoopRound.awaitStartedTools`) before failing the run, as the missing-position path (`failRound`) already does.
2. Complete and record the round like a normal round: `ToolExecutedEvent`s fire, and successful compensable tools are recorded so cross-agent compensation hears about them through `onCompensableToolExecution`.
3. No local rollback and no `onToolExecutionError`. This extends the existing "Failures before a tool round" decision to eagerly started tools.
4. Fail with the original error. Suppress failures that happen while settling (a tool error, a throwing `onToolExecuted`) on it, following the 4b pattern.
5. A hung tool holds the run until the caller cancels. Cancellation then cancels the run at once, and Decision A's cleanup takes over.
6. The missing-position failure keeps following the round-failure path, as in legacy. Do not change it.

Tests (all profiles, compensation enabled, queued tool executor):
- In `ToolLoopAnnouncementTest`, one test parameterized over an enum of the three failures, using a switch expression for the setup. It replaces `a_null_announcement_verdict_fails_the_run_even_if_the_model_never_finishes`, now with an earlier started call. For each failure:
  - the run isn't done until the queued tool runs;
  - a `ToolExecutedEvent` reaches the registrar before the failure;
  - `onCompensableToolExecution` reports the success;
  - the compensating action never runs, and `onToolExecutionError` never fires;
  - `join()` throws the original error.
- In `ToolLoopAnnouncementTest`: the model fails and `onToolExecuted` throws for the eager tool. The model error is primary, with the observer failure suppressed.
- In `ToolLoopCancellationTest`: the model fails while the eager tool is still running, then the caller cancels. The run future is canceled at once, and once the tool finishes it is rolled back as `INVOCATION_CANCELLED`.

## Part 2: other findings

Fix every finding below. The user settled the open choices on 2026-12-15: finding 3 uses the suggested rule, finding 4 restores the legacy behavior, and finding 7 keeps the renames.

3. **Which thread runs the rollback after a cancellation (fix).**
   - The `sync()` and `asyncDecisionsOnly()` default, `ToolLoopOperations.compensateOnCancellation` (`ToolLoopExecutionProfile.java` around line 110), uses `CompletableFuture.runAsync` on the common pool. That is not the configured or default tool executor, and it does not restore captured context with `CapturedContextSupport.restoringIn`, so MDC or the Quarkus request context is lost.
   - `async()` (around line 240) calls `compensateOnCancellationAsync`, which runs compensating actions inline. When tools have already finished, they run on the thread that called `cancellation.cancel()`, which the Sync code comment says to avoid.
   - Fix: use one rule for every profile. Start the cancellation cleanup, Decision A's result store included, on `CapturedContextSupport.restoringIn(service.effectiveToolExecutor(), invocation)`. Never run it on the canceling thread or the common pool. Each profile keeps its own memory contract inside that task: blocking `compensateOnCancellation` for `sync()` and `asyncDecisionsOnly()`, `compensateOnCancellationAsync` for `async()`.
   - Test (all profiles, configured executor that records its threads): cancel after a compensable tool succeeded. The compensating action runs on the configured executor, not on the canceling thread, and sees the captured context restored. Follow how `ToolLoopAsyncTest` checks the executor and how `CapturedContextSupport` is tested elsewhere.
4. **Shared-code changes that also change the legacy loops (fix: restore the legacy behavior).** The session rule says to keep the existing loops untouched, so every legacy call path must behave exactly as it did before 03e. These 03e changes reach the legacy loops:
   - `ToolService.startTool(ToolExecutionRound, Call, ...)` now goes through `ToolExecutionRound.dispatchToolExecution`. Legacy callers reach it through `ToolExecutionRound.startTool`: `AiServiceStreamingEventPublisher` lines 459 and 920, and the legacy async loop's `startTools` in `ToolService` (around line 2144, rounds from `resumeInferenceAndToolsLoopAsync` that carry a cancellation).
   - `ToolExecutionRound.executeToolAsync` now sets `claimed.future`, so `completeAsync` also waits for calls from `AiServiceStreamingResponseHandler` line 373 and `ToolService.executeConcurrently` (around line 4570).
   - `ToolService.executeSequentially` now stops once `round.isCancelled()`. It is shared by the legacy blocking path (`executeToolsOrThrow`) and the runner's `executeToolsAndCollectOutcome`.

   Fix: restore the pre-03e behavior for each legacy path, and give the runner its own paths. One way is new `@Internal` methods on `ToolExecutionRound`/`ToolService`, called only from the loop package, with names that say how they differ (for example, a dispatch that cancellation can release while queued). Choose the exact shape, but don't add a boolean flag that legacy callers have to pass. For `executeSequentially`, first check whether any legacy caller can pass a round that has a cancellation. If none can, the check is a no-op for legacy: keep it and say so in a comment. Otherwise, give the runner its own loop. Verify with `git diff a740f7e98 -- langchain4j/src/main/java/dev/langchain4j/service/tool/ToolService.java langchain4j/src/main/java/dev/langchain4j/service/tool/ToolExecutionRound.java`: apart from the kept renames, everything a legacy caller reaches must be unchanged. List the result in the Outcome. The legacy streaming and `TokenStream` tests in the module suite must pass unchanged.
5. **`ToolLoopRound.announce` (fix).**
   - The `catch (RuntimeException | Error error)` at line 86 also catches a `VirtualMachineError` into `response.completeExceptionally`. Rethrow it, as every other runner site does.
   - `canStartEagerly` (line 99) asks the configured gatekeepers before `operations.canStartEagerly(context)` (line 113), while holding the round monitor. On `sync()` without an executor, gatekeepers then see calls that can never start, and a throwing or null gatekeeper fails a run that would never start anything early. Check the profile first.
   - Decision B's test needs a gatekeeper failure on a later announcement, so it uses a profile that can start eagerly. The class config sets an executor, so that holds.
6. **An Outcome claim with no test behind it (fix).** The Task 03e Outcome says the first callback failure "is logged with the tool name and exception", but no test captures the log. Reword it to say the log was checked by hand or is not asserted.
7. **Renames mixed into the diff (fix: keep them and list them separately).** These renames have nothing to do with eager starts or cancellation. They follow the user's method-naming rule, so keep them:
   - test helpers: the `ScriptedModel` helpers `call`/`calls`/`tool`/`profiles`, `AiServiceRoundTripLimitTest.run` → `runWithRoundLimit`, and renames in `OutputGuardrailChatRequestTest`, `FrameworkWholeLoopDelegationTest`, `ToolRoundGatekeeperTest`, `ToolLoopPolicyTest` and `ToolLoopRequestTest`;
   - production code: `ToolService.executeTools` → `executeToolsOrThrow`, `notExecutedToolResultMessage` → `buildSkippedToolResultMessage`, the private helpers in `ToolLoopResult`, and the `ToolLoopOperations` methods;
   - plan text: the "Before each task and step" wording and the Task 06 checklist items.

   Also rename these internal types (decided by the user 2026-12-15; see the Naming row in PLAN.md) and list them in the same paragraph: `Step`/`Next`/`End` (private, in `DefaultToolLoopRunner.Run`) → `LoopStep`/`NextModelResponse`/`RunEnding`; `Start`/`WaitForResponse` (package-private permits of `AnnouncedToolCallVerdict`) → `StartVerdict`/`WaitForResponseVerdict`; `Proceed`/`Failure` (package-private permits of `ToolCallResponseVerdict`) → `ProceedVerdict`/`FailVerdict`; `Sync`/`Async`/`AsyncDecisionsOnly` (package-private profile enums) → `SyncProfile`/`AsyncProfile`/`AsyncDecisionsOnlyProfile`; `RoundLimit` (private, in `ToolLoopRound`) → `RoundLimitGatekeeper`. Keep `RoundContext`: in this codebase `*Context` names a state object passed to the code that acts on it (`AiServiceContext`, `ToolServiceContext`, the listener contexts), and `RoundContext` holds one round's state. Also keep `Run`, `InitialTools`, `RunnerResult` and `ToolLoopOperations`. Use the IDE's rename refactoring so tests, Javadoc and `permits` clauses follow.

   Fix: add a "Renames outside 03e" paragraph to the Task 03e Outcome in PLAN.md. List each rename and each file that changed only because of renames, so the user can put them in a separate commit. Don't mix further renames into the files Part 1 touches, and give any new method a descriptive name from the start.
8. **Nits (fix).**
   - Revert the import reordering in `ToolExecutionRound`. It is an upstream file, so this is diff noise against the Spotless-on-new-files-only rule.
   - Rewrap the `completeAsync` Javadoc line in `ToolExecutionRound` (line 1104) to 120 characters. Spotless does not reflow that file.
   - `Run.currentRound` and `Run.collected` (`DefaultToolLoopRunner` lines 73-74) are plain fields that `finishRun` can read on the canceling thread. They are safe only because `CompletableFuture` completions order memory. Make them `volatile`, or add a comment saying why that's enough. This becomes more important with Decision A's new state.
   - `ToolLoopRound.executeRemainingTools` (line 153) mutates the `started` `HashMap` without the monitor. It is safe only because the runner's earlier call to the synchronized `findAnnouncementPositionError` orders it after any in-flight `announce`, and late announcements throw. Synchronize it, or document that.
   - In `ToolLoopCompensationTest.cancellation_reports_every_rollback_even_when_the_first_report_throws`, the local `failure` shadows the field and the local `timeout` duplicates `TIMEOUT`.
   - `ToolLoopRunner.run` Javadoc: state that canceling the returned future does not stop the run (`propagateCancellation` only goes one way); only `ToolLoopRequest.cancellation()` does.
   - Add a test for a gatekeeper that throws, not just one that returns null, in `decideOnAnnouncedCall`. Decision B's parameterized test can cover it.

## What already looks right (keep)

- Announcements and complete responses share one gatekeeper chain: round limit, then policy, then configured gatekeepers. The policy is read after the dynamic-provider refresh.
- Each position is registered before dispatch. Late announcements are rejected, including from another completion callback.
- `finishRun` handles cancellation racing a normal or failed completion. `isCancelled()` is true, and `join()` throws `CancellationException` with nothing suppressed.
- `dispatchToolExecution` lets cancellation release a queued dispatch without waiting for the executor.
- 4c is implemented as decided, and 4b still governs the other reasons.

## Done when

- Both new "Done when" items in `task-03e-eager-starts-and-cancellation.md` are checked.
- Every finding in Part 2 is fixed, including the legacy-path restoration (finding 4), checked against the diff since `a740f7e98`.
- The `langchain4j` module tests pass (`./mvnw -B -ntp -pl langchain4j -o -Dspotless.skip=true test`), and Spotless has been applied to new files only.
- The Task 03e Outcome in PLAN.md is updated, and 03e is checked again in the PLAN.md and task-03 lists.

## Second review (2026-12-15)

Everything the first review asked for is in place:
- Decisions A and B are implemented, with the tests listed above.
- Findings 3 to 8 are fixed. The renames are listed under "Renames outside 03e" in PLAN.md.
- The legacy diff since `a740f7e98` checks out: legacy `startTool`, `executeToolAsync` and `completeAsync` are unchanged, the runner has its own `@Internal` paths, and only the runner reaches the new `executeSequentially` cancellation check (legacy blocking and resume rounds come from the three-argument `startRound` or `registeredToolsRound`, with no cancellation).

All 363 `service.tool.loop` tests pass. I reran them during this review. I did not rerun the whole module.

Two new findings reopen the step. Both are decided and recorded in PLAN.md.

### New findings

9. **A failure after an eager start still signals `onToolExecutionError` when an eager tool errored (fix).** The user decided on 2026-12-15 to keep Decision B as written: no error signal, even when an eager tool errored. It is recorded in the PLAN.md row "Failures after an eager start" under "Errored eager tools".
   - `failAfterEagerStarts` (`DefaultToolLoopRunner`, around line 467) records the round with `service.processToolResults(..)`. That method calls `onToolExecutionError` when any result is an error (`ToolService`, around line 2513). An eager call's result is an error both after a handled tool error (`sendExceptionMessageToLlm`, the `sync()` default) and after a rethrown one (`ToolExecutionRound.settled` turns `call.error` into an error result).
   - With a service `ToolExecutionObserver`, a model, gatekeeper or `decideOnResponse` failure after an eager tool errored therefore tells the workflow that a tool failed, and the workflow rolls back. This contradicts Decision B ("no `onToolExecutionError`") and the Javadoc of `ToolExecutionObserver.onToolExecutionError`, `ToolRoundGatekeeper` and `ToolLoopConfig.compensateOnToolErrors`.
   - No test catches it. `a_failure_after_an_eager_start_waits_and_reports_the_tool_without_rolling_back` registers the observer, but its tool succeeds. `a_model_failure_keeps_the_eager_tool_callback_failure_as_suppressed` and `a_model_failure_suppresses_eager_tool_failures_in_call_order` make the tool fail, but register no service observer.
   - Fix: record the settled eager round without the error signal, through a new `@Internal` path only the loop package calls, with a name that says it skips the signal. It must still fire `ToolExecutedEvent`s and `onCompensableToolExecution`. Leave the legacy `processToolResults` unchanged (finding 4).
   - Test (`ToolLoopAnnouncementTest`, all profiles): the model fails after an eager tool errored, once with the default handler and once with `ToolExecutionErrorHandler.failInvocation()`, with a service observer that records `onToolExecutionError`. Expect no error signal, the `ToolExecutedEvent`, the model error as primary, and the rethrown tool failure suppressed on it.

10. **After a cancellation, a call stopped at its start is stored as failed, not canceled (fix).** The user decided on 2026-12-15 to store the canceled text, recording whether the tool executor was invoked. It is recorded in the PLAN.md row "Missing results after cancellation" under "Calls stopped at their start", and Task 05 lists the legacy behavior change. The decision supersedes the recommendation and conflict bullets below.
    - `outcomeAfterCancellation` treats a call as never started only when it is unclaimed, skipped, or has no `startedRequest`. The round sets `startedRequest` before the last cancellation checks run: the runner's own `checkCancellation` in `beforeToolExecution` (`DefaultToolLoopRunner` line 134), and the `isCanceledBeforeStart`/`isCancelled()` checks in `ToolService.executeToolAsync` and `ToolExecutionRound.executeAsync`. A call stopped there has an error and no result, so `resultMessagesAfterCancellation` stores `failedToolResultMessage`: "Tool 'credit' failed, so the request was stopped".
    - The tool body never ran, but the model is told the tool failed. The Missing results row says a call that never started gets `ToolService.cancelledResultMessage`.
    - It happens when `onBeforeToolExecution` cancels (as in `canceling_before_the_tool_body_prevents_its_side_effects`, which uses no memory), or when another thread cancels between dispatch and the tool body.
    - Conflict for the user: the row also says the texts stay as in legacy. The legacy streaming handler gives the canceled text only to dispatch-skipped positions (`skippedOnCancellation`) and stores the round's error result for a call stopped this way. As far as I can tell, that is the error text of the `CancellationException`. The runner matches neither.
    - Recommendation: use the canceled text, because the tool did not run. Record the stop explicitly where the cancellation check fires, rather than inferring it from a `CancellationException`, which a tool could throw itself. Note the legacy difference for Task 05.
    - Test (`ToolLoopCancellationTest`, all profiles, `MessageWindowChatMemory`, with and without a tool executor): `onBeforeToolExecution` cancels the first of two calls. Memory ends with the user message, the AI message and two canceled results, in call order.

### Done when

- Findings 9 and 10 are fixed and tested, the Task 03e Outcome is updated, and the module tests pass.

## Third review (2026-12-15)

Findings 9 and 10 are in place:
- **Finding 9.** Only `failAfterEagerStarts` calls `ToolService.recordEagerToolResultsWithoutErrorSignal`. It fires `ToolExecutedEvent`s and `onCompensableToolExecution` without `onToolExecutionError`. Legacy `processToolResults` is unchanged. `a_model_failure_reports_errored_eager_tools_without_signaling_a_workflow_rollback` covers the default handler, `sendExceptionMessageToLlm()` and `failInvocation()` on every profile.
- **Finding 10.** `Call.executorInvoked` is set where the tool executor runs, including the queued hand-off after an asynchronous input guardrail. `outcomeAfterCancellation` reads that flag. `ToolLoopCancellationTest` covers a cancel in the first before-callback (with and without an executor) and a tool that throws `CancellationException` itself. `ToolLoopAsyncTest` covers the queued case. Task 05 and the PR notes record the legacy change.
- Findings 3 to 8 are still fixed. The `ToolExecutionRound` imports are back in their original order, the fields are `volatile`, `executeRemainingTools` is documented, the shadowing in `ToolLoopCompensationTest` is gone, the `ToolLoopRunner.run` Javadoc is updated, and a throwing gatekeeper is tested.

I reran the 382 `service.tool.loop` tests, and all pass. I did not rerun the whole module.

### New findings

11. **After a cancellation, unvalidated tool output can reach chat memory (fix).** The user decided on 2026-12-15 to use the recommended new text. It is recorded in the PLAN.md row "Missing results after cancellation" under "Calls stopped during output validation". The decision supersedes the "Decision needed" bullet below.
    - On `async()`, cancellation stops an output guardrail that is still running (`cancelUnlessToolRuns` in `ToolExecutionRound.executeAsync`). The call then has no `execution`, but it does have `toolResult`.
    - `callAfterCancellation` (`ToolExecutionRound` line 1196) builds the call with `result(call).orElse(call.toolResult)`, so the raw tool result goes into the slot the model sees. `resultMessagesAfterCancellation` (`ToolService` line 4938) checks `call.result() != null` first and stores that raw text in memory.
    - This breaks the `ToolExecutionRoundCall` contract: `result` is "the result the LLM sees, after the tool guardrails". It also bypasses the output guardrail, for example one that redacts personal data, and the next invocation sends the stored text to the model. The rollback rewrite replaces the text only when compensation is on and the tool has a compensating action. Compensation is off by default.
    - The compensation events also get the raw result. `collectCompensable` builds the "guarded" execution from `call.result()`.
    - Legacy stores no tool output here. The settled round turns the call's `CancellationException` into an error result.
    - Why the fallback exists: `endedCalls` keeps only calls with a non-null `result`, so without it the call would drop out of the rollback. Rollback inclusion and the stored text need to be separate. `ranResult()` already gives the compensating action the raw result through `toolResult`.
    - Decision needed: what the model sees for a call whose tool ran but whose output validation was canceled. `cancelledResultMessage` says "cancelled before this tool was executed", which is false here and could lead the model to run a side-effecting tool again. The "failed" text is also wrong. Recommendation: a new fixed text, for example "The invocation was cancelled before the result of this tool was validated", with no tool output in it. Keep the call in the rollback, and give the compensation events the same text.
    - Test (`ToolLoopCancellationTest`, `async()` only, `MessageWindowChatMemory`, compensation off and on): an output guardrail whose `validateAsync` never completes, then cancel. Memory must not contain the raw tool text. With compensation on, the rollback still runs once with the raw result passed to the compensating action.

12. **Denied, rejected and unknown-tool calls lose their result text after a cancellation (fix).** The user decided on 2026-12-15 to keep any result the round already recorded. It is recorded in the PLAN.md row "Missing results after cancellation" under "Calls with a recorded result". Test (`ToolLoopCancellationTest`, all profiles, `MessageWindowChatMemory`): a round with a denied call and an allowed call, canceled while the allowed call runs; memory keeps the denial text, in call order. `executorInvoked` stays false for calls that `isNotRun` (policy denial, approver rejection) and for the hallucination-strategy path (`recordAsync`). After a cancellation, `callAfterCancellation` replaces their denial or "no such tool" text with `cancelledResultMessage`. This matches the decision's wording (their executor never ran), but the model loses the reason, for example that a user denied the call. Keeping a result that is already recorded and never came from a tool would keep that reason. User decision.

13. **The Outcome's legacy check now points at a stale commit (fix).** "Legacy paths" runs `git diff a740f7e98`, but the two rebases since then moved the base, so that diff now includes upstream commits. All 03e work is uncommitted, so `git diff HEAD -- …/ToolService.java …/ToolExecutionRound.java` is the right check. I ran it. Apart from the kept renames, the only changes a legacy caller reaches are:
    - the wider visibility of `ToolService.executeToolAsync`;
    - the `executeSequentially` cancellation check, which legacy never triggers;
    - `executorInvoked` being set, which legacy never reads;
    - the `completeAsync` Javadoc.

    Update the command and wording in the Outcome.

### Code quality (nits)

14. `recordEagerToolResultsWithoutErrorSignal` (`ToolService` line 2533):
    - It copies the per-call block of `processToolResults` (build the `ToolExecution`, add it, fire the event, report it as compensable).
    - Its `executions` parameter is never read afterward: the run fails right after, so the list is never returned. Drop the parameter.
    - Decided by the user on 2026-12-15: extract a private `recordExecutedCall(call, invocationContext, registrar)` in `ToolService`. It builds the `ToolExecution`, fires the `ToolExecutedEvent`, reports the call as compensable and returns the execution. The private `processToolResults` adds the returned execution to its list, and the eager path ignores it. This only moves code, so legacy behavior is unchanged (finding 4). The legacy streaming and blocking tests must pass unchanged, and the Outcome lists it as the one legacy-reached change of this round. No boolean flag.
15. `executeToolsAndCollectOutcome` (`ToolService` line 4224):
    - `throw fatal` inside `handle` doesn't rethrow the `VirtualMachineError` directly. The stage completes with a `CompletionException` that wraps it, and `join()` throws that.
    - `executeSequentially` rethrows the error itself. The run still fails with the VME, because `finishRun` unwraps it, but the code doesn't do what it appears to.
    - Prefer `join()` in a `try` that unwraps and rethrows a `VirtualMachineError`. The `CompletableFuture[]` is also a raw type.
16. `ToolLoopOperations.storeMissingSuspensionResults` (`ToolLoopExecutionProfile` line 113) creates a `CancellationException` only to collect suppressed write failures. The comment explains why, but a loop-only helper that returns the failure would say it directly.
17. `cancellationExecutor()` (`DefaultToolLoopRunner` line 261) builds an anonymous executor around an `AtomicReference` to detect inline execution. A small named helper (for example `handOffInlineExecution`) would make the hand-off rule easier to read and test.
18. `Call.executorInvoked` (`ToolExecutionRound` line 118) uses a `//` comment, while every other `Call` field has a `/** */` comment. Use one Javadoc sentence, as the sibling fields do.
19. In `a_model_failure_reports_errored_eager_tools_without_signaling_a_workflow_rollback`, the switch expression that computes `rethrowsToolFailure` also configures `config` inside its `yield` blocks. Setting up the test and computing the expected result in one expression hides the setup. Give the enum the handler, and compute the expectation separately.

### Done when

- Findings 11 and 13 are fixed (11 after the user decides on its text), and finding 12 is decided. Nits 14 to 19 are fixed: the user decided on 2026-12-15 to address all of them.
- The user reopened 03e on 2026-12-15. It is unchecked in PLAN.md and `task-03-build-shared-driver.md`, and the task file has three new "Done when" items. Check them, and 03e again, once the module tests pass and the Outcome is updated.
- Finding 11 follow-up: check what the legacy streaming handler and publisher store when cancellation stops an output guardrail. If it is the error text of the `CancellationException`, add the change to Task 05 and the PR notes.

## Fourth review (2026-12-15)

Everything the third review asked for is in place:
- **Finding 11.** `ToolExecutionRound.resultAfterCancellation` stores the output-validation text, never the raw output, for a call whose output guardrail cancellation stopped. Only the compensating action gets the raw result. `cancellation_during_output_validation_keeps_raw_output_private_to_the_undo_action` covers every profile, with compensation on and off and the eager case.
- **Finding 12.** A recorded result is kept. `cancellation_during_an_allowed_call_preserves_the_previous_result` covers a denial, an approver rejection and an unknown tool.
- **Finding 13.** The Outcome's legacy check uses `git diff HEAD`.
- **Nits 14 to 19.** `recordExecutedCall` is extracted and the unused parameter is gone (see finding 21). `executeToolsAndCollectOutcome` joins each future and rethrows a `VirtualMachineError`, covered by `ToolServiceTest.concurrent_runner_tools_rethrow_the_original_virtual_machine_error`. `ToolApprovalMarker.storeMissingResultsForCanceledSuspension` returns write failures through its future. `handOffInlineExecution` is a named helper. `Call.executorInvoked` has field Javadoc. `EagerToolErrorHandling` holds the handler and computes the expectation separately.
- **Finding 11 follow-up.** The legacy comparison is in the Outcome, Task 05 and the PR notes.

I reran the 403 `service.tool.loop` tests, and all pass. I did not rerun the whole module. No added line in `langchain4j/src/main` is longer than 120 characters.

The user decided on findings 20, 21, 25 and 26 on 2026-12-15. They are recorded in PLAN.md and `task-03f-resume.md`, and those records are authoritative. The other findings follow existing rules and need no decision.

### New findings

20. **Cleanup after a cancellation is lost when the tool executor rejects the task (fix).** Recorded in the PLAN.md row "Missing results after cancellation" under "Rejected cleanup".
    - `cleanUpCanceledRun` (`DefaultToolLoopRunner` line 250) and the rollback after a pending result write (line 313) start cleanup with `thenComposeAsync(..., executor)`. `handOffInlineExecution` calls `executor.execute(...)` without catching `RejectedExecutionException`.
    - When the started tools already settled, the JDK catches the rejection, and the cleanup ends with only the WARN "Failed to clean up tools after cancellation". When a tool is still running, `UniCompletion.claim()` throws the rejection into the thread that completes the last tool, so the cleanup never runs and nothing is logged. Either way no results are stored and nothing is rolled back.
    - A shut-down executor (an application canceling in-flight requests at shutdown) or a full queue with `AbortPolicy` triggers it. With a persistent `ChatMemory`, the conversation keeps unanswered tool calls, and the next call fails at the provider.
    - Fix: when the configured executor rejects a cleanup task, hand that task to the default executor, as `handOffInlineExecution` already does for an inline executor. This covers both cleanup tasks. Cleanup still never runs on the canceling thread or the common pool. If the default executor rejects too, nothing more is done: that gap is accepted.
    - Test (`ToolLoopCancellationTest`, all profiles, `MessageWindowChatMemory`): a configured executor that runs the tool and rejects later tasks, once with the tools settled at cancellation and once with a tool still running. Memory gets the results, and the rollback is reported.

21. **`recordExecutedCall` changed the legacy order (fix).** Recorded in the PLAN.md row "Failures after an eager start" under "Legacy order".
    - Legacy `processToolResults` used to add each execution to `toolExecutions` before firing the `ToolExecutedEvent` and reporting the call as compensable. With the helper, the add comes last, so a throwing registrar listener or `onCompensableToolExecution` consumer leaves the call out of the caller's list. No legacy caller reads the list after such a failure today, but finding 4's rule is that legacy paths stay unchanged, and PLAN.md calls this a pure extraction.
    - Fix: replace the helper with two private helpers in `ToolService`. `buildToolExecution(call, invocationContext)` returns the execution. `reportExecutedCall(call, execution, invocationContext, registrar)` fires the event and reports the call as compensable. Legacy `processToolResults` builds, adds and reports. `recordEagerToolResultsWithoutErrorSignal` builds and reports. Update the Outcome's "Legacy paths" paragraph to match.

22. **Two cases of the recorded-result rule are untested (fix).** The rule in "Calls with a recorded result" also covers an input guardrail block and a handled arguments error. `RecordedResult` in `ToolLoopCancellationTest` only has `DENIED`, `REJECTED` and `UNKNOWN`. Add a constant for each missing case to `cancellation_during_an_allowed_call_preserves_the_previous_result`.

23. **Conditional assertions in the output-validation test (fix).** `cancellation_during_output_validation_keeps_raw_output_private_to_the_undo_action` uses three flags (an `async()` profile, `compensate`, `eager`) that drive five `if`/`else` groups of assertions. Its `@CsvSource` of raw booleans leaves out the "no compensation, eager" case without saying why. Split it into a test for `async()`, where cancellation interrupts validation, and a test for the synchronous profiles, where validation finishes. Each test states its expected memory and events directly. Cover the eager case, or say in a comment why it is left out.

24. **`Optional` arguments and a hidden rule in the cleanup (fix).**
    - `storeResultsAndCompensate(..., Optional<Outcome>, ...)` and `ToolLoopOperations.compensateOnCancellation(..., Optional<Outcome>)` take `Optional` arguments and turn them back into `null` with `orElse(null)`.
    - `storeMissingResults` calls `outcome.orElseThrow()`. That relies on the branch order in `completeCanceledRound`: a stored message that is not a suspension always comes with an outcome. A violation would surface as a `NoSuchElementException` logged as "Failed to store the results…".
    - Fix: let each branch of `completeCanceledRound` start its own store directly, and pass the outcome still to be collected as `@Nullable`. Finding 25 moves this code in 03f, so fix it here first.

25. **The cancellation cleanup belongs in its own class (03f).** Recorded as a "What to do" bullet in `task-03f-resume.md`. 03f moves `cleanUpCanceledRun`, `cancellationExecutor`, `handOffInlineExecution`, `completeCanceledRound`, `storeResultsAndCompensate` and `storeMissingResults` out of `Run`, so a canceled run and a canceled resume share them. Nothing to do in 03e.

26. **Nits (fix).**
    - The new model-facing text uses US spelling: "The invocation was canceled after this tool was executed, before its result was validated". Recorded in the PLAN.md row "Missing results after cancellation". Change `OUTPUT_VALIDATION_CANCELED` in `ToolExecutionRound` and the string in `ToolLoopCancellationTest`. Legacy texts such as `cancelledResultMessage` keep "cancelled".
    - Rename `Run.collected` to a question, for example `isRoundCollected`, following the naming rule for booleans. Keep `Call.executorInvoked`, which matches its upstream siblings `skipped` and `notRun`.
    - Mark `Run.compensableExecutions` `@Nullable`, as `RoundContext` does. It is `null` when compensation is off. The `isEmpty()` call in `cleanUpCanceledRun` is safe only because `config.compensateOnToolErrors()` is checked first.
    - `ToolLoopRound.suppressStartedToolFailures` uses `whenComplete` to read futures that have already completed, and is correct only because it runs after `awaitStartedTools`. Read each failure with `handle(...).join()`, so the code says it reads them now. Also say why `positionsInResponseOrder` and this method may read `started` and `announced` without the lock, as `executeRemainingTools` does.
    - Add to the Javadoc of `ToolApprovalMarker.storeMissingResultsForCanceledSuspension` that nothing is written unless the message is still last in memory, as its siblings say. Add a comment that it repeats the body of `storeMissingResults(ChatMemory, AiMessage, Throwable)` so that the legacy method stays unchanged.

### Done when

- Findings 20 to 24 and 26 are fixed and tested, and finding 25 is left to 03f.
- The legacy check (`git diff HEAD -- …/ToolService.java …/ToolExecutionRound.java`) shows no change a legacy caller reaches besides those already listed in the Outcome, with the exact legacy order of `processToolResults` restored.
- The `langchain4j` module tests pass, and Spotless has been applied to new files only.
- The user reopened 03e on 2026-12-15. It is unchecked in PLAN.md and `task-03-build-shared-driver.md`, and the task file has two new "Done when" items. Check them, and 03e again, once the module tests pass and the Outcome is updated.

## Fifth review (2026-12-15)

Everything the fourth review asked for is in place:
- **Finding 20.** `handOffInlineExecution` catches `RejectedExecutionException` from the configured executor and hands the task to the default executor. It does not retry when the default executor itself rejected, or when an inline handoff already ran. Both cleanup submissions go through it: the first cleanup task, and the rollback after a pending result write. `rejected_cleanup_still_stores_results_and_rolls_back_on_the_default_executor` (running and settled, all profiles) and `ToolLoopAsyncTest.rejected_rollback_after_a_pending_cancellation_write_uses_the_default_executor` cover it.
- **Finding 21.** `buildToolExecution` and `reportExecutedCall` replace `recordExecutedCall`. Legacy `processToolResults` builds the execution, adds it to the list and then reports it, in its original order. The eager path only builds and reports.
- **Finding 22.** `RecordedResult` now has `INPUT_GUARDRAIL_BLOCK` and `HANDLED_ARGUMENTS_ERROR`.
- **Finding 23.** `ToolLoopOutputValidationCancellationTest` splits interrupted `async()` validation from finished synchronous validation. It has 12 cases, and the eager case is covered.
- **Finding 24.** Each branch of `completeCanceledRound` starts its own store, and the rollback receives a `@Nullable` uncollected outcome. No `Optional` argument and no `orElseThrow()` on an outcome remain.
- **Finding 26.** The text says "canceled". `isRoundCollected` replaces `collected`. `compensableExecutions` is `@Nullable`. `suppressStartedToolFailures` reads with `handle(...).join()`, and the lock-free reads are commented. The `ToolApprovalMarker` Javadoc and comment are added.
- Every "Done when" item in the task file is checked, and 03e is checked in PLAN.md and `task-03-build-shared-driver.md`.

I reran the module: 4,630 tests, 19 skipped, no failures or errors. That includes all 419 `service.tool.loop` tests, `ToolServiceTest`, the legacy `TokenStream` and publisher suites and `ToolApprovalUnansweredCallsTest`. I found no new correctness bug. I traced the cleanup races: cancellation against a normal or failed completion, a late announcement after cancellation, cancellation while `failAfterEagerStarts` waits, and the `isRoundCollected`/`unanswered` handoff. All of them hold, because the cleanup only starts after the loop chain has completed. The findings below are code quality, test strength and documentation. None of them needs a design decision except finding 31, which the user decided on 2026-12-15.

### New findings

27. **`Run.unanswered` is an `Optional` field (fix).**
    - `DefaultToolLoopRunner` line 83 declares `private volatile Optional<StoredToolCalls> unanswered`. `cleanUpCanceledRun` reads it with `isPresent()`, and `completeCanceledRound` reads it with `isEmpty()` and then `orElseThrow()`. That is the `isPresent()`/`get()` pattern the coding rules advise against. `Optional` fields are also a known smell, since `Optional` is meant for return values.
    - Finding 24 removed the `Optional` arguments for the same reason, and the sibling field `compensableExecutions` is `@Nullable`.
    - Fix: make it `private volatile @Nullable StoredToolCalls unanswered`, and let `completeCanceledRound` branch on `null`. Also rename the record component `StoredToolCalls.suspended` to `isSuspended`, following the boolean naming rule. Finding 25 moves this code in 03f, so fix it here first, as finding 24 did.

28. **New methods are not verb-first, and an overload pair hides its scope (fix).** These methods are new in 03e, so renaming them is 03e work, not a "rename outside 03e". The naming rule asks for verb-first names that make scope clear at the call site, especially when similar methods work on different things.
    - `ToolExecutionRound.outcomeAfterCancellation(List, List)` (line 1191) builds the outcome for the calls of a stored AI message. `outcomeAfterCancellation()` (line 1205) builds the outcome for the eager calls when no message was stored. The call sites in `completeCanceledRound` look alike, but the two methods cover different calls. Suggested names: `buildStoredCallsOutcomeAfterCancellation` and `buildEagerCallsOutcomeAfterCancellation`.
    - `ToolService.resultMessagesAfterCancellation` (line 4941) → `buildResultMessagesAfterCancellation`.
    - Private helpers in `ToolExecutionRound`: `callAfterCancellation` → `buildCallAfterCancellation`, and `resultAfterCancellation` → `findResultAfterCancellation`.
    - `DefaultToolLoopRunner`:
      - `cancellationExecutor()` → `createCancellationExecutor()`.
      - `completeCanceledRound` completes nothing. It stores missing results and rolls back, so `storeResultsAndRollBackCanceledRound`.
      - `storeMissingResults(Function)` has the same name as `ToolApprovalMarker.storeMissingResults`, but it only applies a write to the chat memory when there is one. Suggested name: `writeToChatMemoryIfPresent`.
    - `ToolLoopRound.positionsInResponseOrder` → `listPositionsInResponseOrder`.
    - Use the IDE rename so the Javadoc `{@link}`s follow.

29. **The running-tool case of the rejected-cleanup test does not prove the fallback (fix).**
    - `rejected_cleanup_still_stores_results_and_rolls_back_on_the_default_executor` (`ToolLoopCancellationTest` line 358) only asserts that the undo thread is not the test thread.
    - In the `SETTLED` case, the test thread submits the cleanup, so the assertion means something. In the `RUNNING` case, the tool's own thread completes the last tool and submits the cleanup. An implementation that caught the rejection and ran the cleanup inline would then run the undo on the tool thread, and the test would still pass.
    - Fix: record the tool's thread and assert that the undo thread is neither the test thread nor the tool's thread. Also assert that the fallback ran, for example with a wrapped default executor or a thread-name check. Otherwise the test name ("on the default executor") claims more than it checks.

30. **More tests branch their assertions on a flag (fix).** Finding 23 split one test for this reason. These tests still pick their expectations with `if`/`else` on a boolean parameter:
    - `cancellation_stores_the_real_and_skipped_results_in_order_before_any_rollback(boolean compensate)` (`ToolLoopCancellationTest` line 406): two different expected memories and event lists.
    - `cancellation_ends_only_an_undelivered_suspension(boolean delivered)` (line 543): a delivered and an undelivered suspension have different setups, outcomes and memory.
    - Smaller cases are `cancellation_drains_running_calls_without_waiting_for_queued_calls_or_the_model(boolean modelFailed)` (line 233) and `ToolLoopAnnouncementTest.only_the_async_profile_can_start_without_a_configured_executor` (lines 120 and 127, branching on the profile).
    - Fix: split the first two into one test per outcome, as finding 23 did. The smaller ones can stay if the user prefers, but each should then say in a comment why one test covers both.

31. **Executors that discard tasks silently also lose the cleanup (document).** The user decided on 2026-12-15 to document it as an accepted gap. It is recorded in the PLAN.md row "Missing results after cancellation" under "Discarding executors". The decision supersedes the recommendation bullet below.
    - The Rejected cleanup rule handles a `RejectedExecutionException`. A `ThreadPoolExecutor` with `DiscardPolicy` or `DiscardOldestPolicy` drops a task without throwing. So does a shut-down one with `CallerRunsPolicy`: the JDK says "if the executor has been shut down, the task is discarded".
    - Shutdown is the case that motivated finding 20, and `CallerRunsPolicy` is a common choice. With it, no results are stored, nothing is rolled back and nothing is logged.
    - The runner can't detect a discard without a timeout, so this is a documentation gap, not a code fix. Recommendation: in the PLAN.md row "Missing results after cancellation" ("Accepted gap") and in the `ToolLoopRunner.run` Javadoc, which says "If that executor also rejects the task, cleanup cannot finish", add that an executor that silently discards tasks loses the cleanup too.

32. **Two lines over 120 characters in a new file (fix).** `ToolLoopRound.java` lines 153-154 hold the message of the missing-position `IllegalStateException`. The fourth review's check ("no added line in `langchain4j/src/main` is longer than 120 characters") used `git diff HEAD`, which skips untracked files such as `ToolLoopRound.java`. Split the string, or use a text block with `formatted(...)`. Run future length checks over untracked files as well.
    - Scope (decided by the user 2026-12-15): new and modified lines only, including untracked files. Leave the 38 pre-existing long lines in `ToolService`, `ToolExecutionRound` and `ToolApprovalMarker` alone: rewrapping them is diff noise in upstream files, which the Spotless rule and finding 8 rule out. One of them, `ToolService.bindResolvedTools` (line 1305), was added by Task 03b (`d1ca5f771`), not 03e, so it is out of scope here. The user decided on 2026-12-15 to track it in the "Line length" item of `task-06-verify-and-document.md`.

33. **A Spotless-only hunk is not listed for its own commit (fix).** `git diff HEAD -- …/ToolLoopRequest.java` also moves the `java.util` imports below the `dev.langchain4j` imports. That is Spotless fixing a file that was committed unformatted in an earlier step. The file is new since upstream, so the change follows the Spotless rule. But the "Renames outside 03e" paragraph lists only the `resolver` rename for this file. Add the import move there, so it can go in the separate Spotless commit.

34. **Test-setup nits in `cancellation_during_an_allowed_call_preserves_the_previous_result` (fix).**
    - `INPUT_GUARDRAIL_BLOCK` (`ToolLoopCancellationTest` line 499) creates a throwaway `ToolInputGuardrail guardrail` only to reach its default `failure(..)`/`success()` methods. An anonymous `ScriptedInput` that calls its own `failure(reason)` would say that directly.
    - `HANDLED_ARGUMENTS_ERROR` (line 507) causes the parse error by calling `input.toolArgumentsAsMap()` in an input guardrail, because the scripted tool ignores its arguments. That is the interesting case: the executor never ran, yet the recorded result must win over the canceled text. Add a one-line comment that says so.
    - `config.toolGuardrailService(..)` is set for all five cases, though only the two guardrail cases need it. Move it into those switch arms.

35. **Nullability and naming of `ToolLoopRound.source` (fix).** `private volatile CompletableFuture<ChatResponse> source` (line 33) is `null` until `awaitModelResponse` runs, and `isModelFutureDone()` checks for `null`, but the field isn't `@Nullable`. `Run.currentRound` has the same gap (null until `startRound`; `finishRun` checks it). Mark both `@Nullable`, as `compensableExecutions` is. Rename `source` to `modelFuture` so it pairs with `isModelFutureDone()` and doesn't read as an alternative to the round's own `response`.

### Done when

- Findings 27 to 30 and 32 to 35 are fixed, and finding 31 is decided and documented.
- Renames from finding 28 are listed in the Task 03e Outcome as 03e work. The Spotless hunk from finding 33 is listed under "Renames outside 03e".
- The `langchain4j` module tests pass, Spotless is applied to new files only, and the line-length check covers new and modified lines, including untracked files.
- The user reopened 03e on 2026-12-15. It is unchecked in PLAN.md and `task-03-build-shared-driver.md`, the Outcome heading says "reopened 2026-12-15", and the task file has a new "What to do" bullet and two new "Done when" items. Check them, and 03e again, once the module tests pass and the Outcome is updated.

## Sixth review (2026-12-15)

Everything the fifth review asked for is in place:
- **Finding 27.** `Run.unanswered` is `volatile @Nullable StoredToolCalls`, read once in `storeResultsAndRollBackCanceledRound`. The record component is `isSuspended`.
- **Finding 28.** All suggested names are in place (`buildStoredCallsOutcomeAfterCancellation`, `buildEagerCallsOutcomeAfterCancellation`, `buildCallAfterCancellation`, `findResultAfterCancellation`, `buildResultMessagesAfterCancellation`, `createCancellationExecutor`, `storeResultsAndRollBackCanceledRound`, `writeToChatMemoryIfPresent`, `listPositionsInResponseOrder`) and listed in the Outcome as 03e work.
- **Finding 29.** The rejected-cleanup test wraps the default executor and asserts the undo ran on its worker, not on the test or tool thread.
- **Finding 30.** The compensation and suspension tests are split, and the model-failure case has its own test. One case is left (finding 37).
- **Finding 31.** Documented in the `ToolLoopRunner.run` Javadoc and in the PLAN.md row. The placement in the row needs fixing (finding 38).
- **Findings 32 to 35.** No added or modified line under `langchain4j/src/main` is longer than 120 characters, including the untracked `ToolLoopRound.java`. The `ToolLoopRequest` Spotless hunk is listed. The test-setup nits are fixed. `modelFuture` and `currentRound` are `@Nullable`.

I reran the `service.tool.loop` tests and `ToolServiceTest` (offline, Spotless skipped): 452 tests, no failures or errors. I did not rerun the whole module. I found no new correctness bug. I also checked that sync-profile eager starts release a queued dispatch on cancellation: legacy `ToolExecutionRound.executeToolAsync` already does that, so the profiles agree.

### New findings

36. **Two more Spotless import hunks are not listed (fix).** Spotless also moved the `java.util` imports below the `dev.langchain4j` imports in `DefaultToolLoopRunner.java` and `ToolLoopExecutionProfile.java`. Both files are new since upstream, so the move follows the Spotless rule. But "Renames outside 03e" lists only `ToolLoopRequest.java`. In these two files the move is mixed with imports that 03e adds, so it can't go in a separate commit cleanly. List both, and say that their import blocks change for both reasons.

37. **Some new tests still choose their expectation from a flag or profile (fix or comment).** Finding 30's rule is to split the test, or to say in a comment why one test covers both cases.
    - `ToolLoopAnnouncementTest.a_profile_without_an_executor_only_checks_announcements_it_can_start` (line 401): `(profile == async()) ? List.of(0) : List.of()`. This is the same split as `ToolLoopAsyncTest.async_tools_start_on_the_default_executor_…` / `synchronous_tools_without_an_executor_…`. Move it next to those tests and give each profile group its own method source.
    - `ToolLoopCancellationTest.a_tool_that_throws_cancellation_exception_keeps_its_error_result(boolean rethrow)` (line 849): picks both the handler and the expected text from the flag. Use an enum that carries both, as `EagerToolErrorHandling` does.
    - `ToolLoopAnnouncementTest.a_model_failure_reports_errored_eager_tools_without_signaling_a_workflow_rollback` (lines 309-313) still branches its assertion on `rethrowsToolFailure`. A method that returns the expected suppressed list would remove the `if`. `EagerToolErrorHandling` also holds an `Optional` field (finding 27's smell). A `@Nullable` handler would avoid it.
    - Smaller cases (one ternary each, fine with a comment): the `"addAsync" : "add"` expectations in `a_failed_suspension_result_write_…` and `a_failed_result_write_…` (lines 747 and 767), the `if (eager)` assertion block added to `ToolLoopAsyncTest.async_search_runs_on_the_tool_executor_…` and its `@CsvSource` of raw booleans (finding 23's pattern), and the two inverse `if (pending)` blocks in `cancellation_during_a_completed_or_pending_model_call_…`.

38. **"Discarding executors" splits the "Rejected cleanup" decision in PLAN.md (fix).** In the row "Missing results after cancellation", the new **Discarding executors** paragraph sits between the Rejected cleanup's accepted gap and its **Test** and **Rejected:** sentences. The rejected-cleanup test and the rejected alternatives ("running on the current thread…", "only logging the rejection") now read as if they belonged to the discard decision. Move the Discarding executors paragraph after them. Also reword "The PLAN row and the `ToolLoopRunner.run` Javadoc say so", which the row says about itself. Say "The `ToolLoopRunner.run` Javadoc says so as well".

39. **The whole `ToolLoopCancellationTest` class is `@Isolated` for one test (nit).** Only `rejected_cleanup_still_stores_results_and_rolls_back_on_the_default_executor` swaps the process-wide `ExecutorProvider`. The module runs classes concurrently (`junit-platform.properties`), so the other cases of this class (81 in all) also run alone and sequentially. Move that test into its own small `@Isolated` class, as `AiServicesContextPropagationTest` does, and drop `@Isolated`/`SAME_THREAD` here.

40. **Small nits.**
    - `ToolLoopAsyncTest.rejected_rollback_after_a_pending_cancellation_write_uses_the_default_executor` only asserts that the undo didn't run on the test thread. The name says "default executor", which finding 29 made the other test prove. The class isn't `@Isolated`, so either assert less in the name (for example "…hands the rollback off the completing thread") or move it into the isolated class from finding 39 and wrap the default executor.
    - In `cancellation_during_an_allowed_call_preserves_the_previous_result`, `var credit` holds a builder (`scriptedTool(..).toBuilder()`). Call it `creditBuilder`. The two guardrail arms build the same `ToolGuardrailService` with different wrapping, so one helper would remove the duplication.
    - `ToolServiceTest` has one added line with 121 characters (`assertThatThrownBy(() -> service.processToolResults(…))`). It is an upstream test file, so Spotless won't wrap it. Wrap it by hand.

### Done when

- Findings 36 to 38 are fixed (37: split, or a comment where one test covers both cases). Findings 39 and 40 are the user's call.
- The `langchain4j` module tests pass, and the Outcome lists the new Spotless hunks.

## Seventh review (2026-12-15)

Everything the sixth review asked for is in place:
- **Finding 36.** The Outcome lists the import moves in `DefaultToolLoopRunner.java` and `ToolLoopExecutionProfile.java` and says their hunks can't be split out.
- **Finding 37.** `ToolLoopAsyncTest` has separate profile sources for the no-executor cases. `CancellationExceptionHandling` carries the handler and the expected text. `EagerToolErrorHandling` has a `@Nullable` handler and `expectedSuppressedFailures`. The remaining ternaries (`expectedMemoryWriteMethod`, the `eager` block in `ToolLoopAsyncTest`) carry a comment.
- **Finding 38.** In the PLAN.md row, the Discarding executors paragraph now follows the Rejected cleanup tests and rejected alternatives.
- **Findings 39 and 40.** Only `ToolLoopCleanupExecutorTest` is `@Isolated`, and it holds both the pending-write and the rejection cases. `creditBuilder` and the shared guardrail helper are in place. The `ToolServiceTest` line is wrapped (longest added line: 112).

I reran the `service.tool.loop` tests and `ToolServiceTest` (451 tests), the streaming and approval suites (201 tests), and the whole module (`./mvnw -B -ntp -pl langchain4j -o -Dspotless.skip=true test`): 4,630 tests, 19 skipped, no failures or errors, matching the Outcome. No added or modified line under `langchain4j/src/main`, including untracked files, is longer than 120 characters. `spotless:check` reports no file under `tool/loop`. Its failures are in upstream files, as before. I found no new correctness bug in the cancellation or eager-failure paths. The findings below are a rule that can't be observed (41), locking and naming in `ToolLoopRound`, and documentation. Finding 41 needs a user decision.

### New findings

41. **The `VirtualMachineError` rethrow in the cleanup cannot do what the decision says (decide).**
    - The Missing results row and Decision A item 4 say a synchronously thrown `VirtualMachineError` is rethrown. `writeToChatMemoryIfPresent` (`DefaultToolLoopRunner` line 353) does `catch (VirtualMachineError fatal) { throw fatal; }`.
    - Every caller runs inside a stage on the cleanup executor: `thenComposeAsync(..., executor)` at line 260, and the rollback at line 342. A `CompletableFuture` stage catches the error and completes with `CompletionException`. I confirmed this with a standalone `thenComposeAsync` that throws `StackOverflowError`: `join()` and `whenComplete` both see a `CompletionException`. The fatal error ends up in the `log.warn("Failed to clean up tools after cancellation", ...)` at line 263 and is swallowed.
    - No test covers it: `ToolLoopCancellationTest` and `ToolLoopCleanupExecutorTest` never throw a `VirtualMachineError`. The `VirtualMachineError` tests are for the gatekeeper, the policy decision and `ToolServiceTest`.
    - The same applies to the catch in `reportCompensation` (line 160) for a rollback with reason `INVOCATION_CANCELLED`. `ToolService.fireCompensatedEvents` calls the observer inside the rollback stage, and `failOnThrow` catches `Throwable`, so the rethrow is dead code there. For other reasons the rollback runs in the loop chain, and the rethrow still reaches the caller through the run future.
    - Decided by the user on 2026-12-15: **(a+)**. A `VirtualMachineError` during cancellation cleanup is logged at ERROR, not WARN, so it stands out. The run stays canceled and the cleanup carries on.
      - `writeToChatMemoryIfPresent`: delete the `catch (VirtualMachineError)`. The generic catch then returns a failed future, `compensateAfterResultStore` logs it, and the rollback still runs, as for any failed store.
      - `reportCompensation`: for `INVOCATION_CANCELLED`, log a `VirtualMachineError` at ERROR and don't rethrow. Keep the rethrow for the other reasons.
      - The cleanup's `whenComplete` log (line 263) and the store-failure log (line 331) log at ERROR when the cause is a `VirtualMachineError`, and at WARN otherwise.
      - Update the Missing results row (the **Failures** sentence, "A synchronously thrown `VirtualMachineError` is rethrown (same rule as 4c)") and the 4c row, and the `ToolLoopRunner.run` Javadoc.
      - Test (`ToolLoopCancellationTest`, all profiles, `MessageWindowChatMemory`): a memory whose write throws `StackOverflowError` after the cancellation, and an observer whose `onToolCompensated` throws one. The run is canceled with nothing suppressed, and the rollback is still reported. The ERROR log isn't asserted, as for the WARN logs.
    - Rejected: handing the error to the thread's uncaught-exception handler (new behavior, nobody to rethrow to after the run future completed).

42. **`ToolLoopRound` calls user code while holding its monitor (fix or document).**
    - `announce` (line 76) holds `synchronized (this)` while `canStartEagerly(position, call)` (line 108) runs every configured gatekeeper. `hasStartedTools`, `awaitStartedTools` and `findAnnouncementPositionError` take the same monitor.
    - `finishRun` reaches `cleanUpCanceledRun`, which calls `hasStartedTools()` and `awaitStartedTools()`, from whichever thread completes the loop chain. On a cancellation while the model response is pending, `propagateCancellation` completes `response` on the canceling thread, so that thread takes the monitor. A slow or blocking gatekeeper therefore blocks `cancellation.cancel()`, which the runner otherwise keeps off the cleanup path.
    - Decided by the user on 2026-12-15: **move the gatekeeper calls outside the lock.**
      - Under the lock: reject a late announcement and claim the position with `announced.add`. Release the lock. Run `canStartEagerly(position, call)` and `operations.canStartEagerly(context)`. Take the lock again, recheck `!response.isDone() && !context.isCanceled() && !isModelFutureDone()` and `!started.containsKey(position)`, then record the start.
      - A response that completes while a gatekeeper runs is handled by the recheck: the call isn't started eagerly, and `executeRemainingTools` starts it with the complete response. Keep the profile check before the gatekeepers (finding 5).
      - Keep the failure path: a throwing or null gatekeeper still completes `response` exceptionally, and a `VirtualMachineError` is still rethrown.
      - Tests (`ToolLoopAnnouncementTest`, all profiles): (1) a gatekeeper that blocks on a latch while the caller cancels. `cancellation.cancel()` returns, and the run future is canceled at once. (2) A gatekeeper that blocks while the complete response arrives. The call starts exactly once, through the response. (3) The existing duplicate and late announcement tests still pass.
    - Rejected: only documenting in the `ToolRoundGatekeeper` Javadoc that `decideOnAnnouncedCall` must not block (a misbehaving gatekeeper would still block the canceling thread).

43. **`started` and `announced` are guarded two ways (nit).** They are a `TreeMap` and a `TreeSet`. Three methods use the monitor (`findAnnouncementPositionError`, `hasStartedTools`, `awaitStartedTools`). Three read or write without it: `executeRemainingTools` (line 162), `listPositionsInResponseOrder` (line 182) and `suppressStartedToolFailures` (line 196). Each has a comment that explains why it is safe, and I traced them: they hold. But the safety rests on three separate arguments that the next change must keep in mind. Taking the monitor in all three costs nothing, since none of them runs on a hot path. Do it together with finding 42, which moves the gatekeeper call out of the lock.

44. **`ToolLoopRound.policy` is an `Optional` field (nit).** Line 29 is `private final Optional<ToolCallPolicy> policy`, with an accessor that returns it. Findings 24 and 27 removed the same smell from `DefaultToolLoopRunner`. The only reader is `Run.decideAndStoreResponse`, which maps over it, and the constructor, which asks `isPresent()`. A `@Nullable ToolCallPolicy` field, with `policy()` returning `Optional.ofNullable(...)`, would match the sibling fields.

45. **Two `canStartEagerly` methods mean different things (nit, finding 28's rule).** `ToolLoopOperations.canStartEagerly(RoundContext)` asks whether the profile has an executor. The private `ToolLoopRound.canStartEagerly(int, ToolExecutionRequest)` asks the gatekeepers. Both are called in one condition in `announce` (lines 84-85), so the call site reads like one question asked twice. Suggested names: `canProfileStartEagerly` and `doGatekeepersAllowEagerStart`.

46. **One added test line is longer than 120 characters (nit, user's call).** `AiServiceRoundTripLimitTest.java` line 404 is a Javadoc line of 124 characters, from the `announced` to `toolCallsAnnounced` rename. Finding 40 asked for the same hand wrap in `ToolServiceTest`. Spotless does not reflow this upstream file. The 120 rule in the task file is for `src/main`, so this is the user's call. Decided by the user on 2026-12-15: skip. Leave the line as it is.

47. **The task file and the Outcome intro stop at the fifth review (fix).**
    - `task-03e-eager-starts-and-cancellation.md` has a "What to do" bullet and "Done when" items for reviews one to five, none for findings 36 to 40. The earlier reviews each added them.
    - The Outcome intro (PLAN.md line 352) lists the reopenings up to the fifth review and still says "The second sync rebased...". The sixth review has its own paragraph but is not in the intro.
    - Add one bullet and one "Done when" item for the sixth review, and extend the intro. Don't record a decision for the user: findings 39 and 40 were the user's call in the sixth review, so the Outcome should say they were done at the user's request.

48. **Test constants are repeated (nit, user's call).** `TIMEOUT = Duration.ofSeconds(5)` is declared in six test classes, and `orTimeout(5, TimeUnit.SECONDS)` appears about 15 times, including `PendingResultsMemory`. A shared constant in `ScriptedModel` would keep one value to tune if CI is slow.
    - Decided by the user on 2026-12-15: skip. Leave the constants as they are.

### Done when

- Finding 41 is fixed as decided (a+): the code, the Missing results and 4c rows, the `ToolLoopRunner.run` Javadoc and a test agree. Findings 42 to 45 and 47 are fixed (42 and 43 together). Findings 46 and 48 are skipped by the user's decision.
- The `langchain4j` module tests pass, and no new file under `tool/loop` is flagged by Spotless.

## Eighth review (2026-12-15)

Everything the seventh review asked for is in place:
- **Finding 41 (a+).** `writeToChatMemoryIfPresent` no longer catches `VirtualMachineError`. A synchronous write error becomes a failed future, and the rollback still runs. `reportCompensation` logs an `INVOCATION_CANCELLED` failure through `prepareCancellationFailureLog` and rethrows a `VirtualMachineError` only for other reasons. The store-failure log and the cleanup's `whenComplete` log choose ERROR or WARN from the unwrapped cause. The 4c and Missing results rows, the `ToolLoopRunner.run` Javadoc and the `ToolLoopObserver.onToolCompensated` Javadoc agree. `virtual_machine_errors_during_cancellation_do_not_prevent_rollback_or_later_reports` runs on all profiles. `ToolLoopCompensationTest.a_virtual_machine_error_reporting_a_tool_error_rollback_fails_the_run` keeps the 4b rethrow.
- **Findings 42 and 43.** `claimAnnouncement` claims the position under the monitor. The profile check and the gatekeepers run outside it. `startToolOnce` rechecks the response, the model future, the cancellation and the position before it registers an eager start. Every access to `announced` and `started` is synchronized, and dispatch and waiting use snapshots outside the monitor. I traced the races: a response that arrives while a gatekeeper decides (the call starts once, through `executeTools` or `startToolOnce(AFTER_RESPONSE)`), a model failure during the decision (`failAfterEagerStarts` sees no late start), and a cancellation during the decision (the cleanup snapshot can't miss a start, because the start rechecks the cancellation under the same monitor). All of them hold. Both latch tests are in `ToolLoopAnnouncementTest`.
- **Finding 44.** `ToolLoopRound.policy` is a `@Nullable` field, and `policy()` returns `Optional.ofNullable(...)`.
- **Finding 45.** `canProfileStartEagerly` and `doGatekeepersAllowEagerStart`.
- **Finding 47.** The task file has bullets and "Done when" items for the sixth and seventh reviews. The Outcome intro covers all seven reviews and says that findings 39 and 40 were done at the user's request.
- Findings 46 and 48 are skipped, as decided.

The branch is 13 ahead of and 0 behind `upstream/main` (`f73fb3d60`) and matches the fork. I reran the module (`./mvnw -B -ntp -pl langchain4j -o -Dspotless.skip=true test`): 4,642 tests, 19 skipped, no failures or errors. That includes 431 `service.tool.loop` tests, matching the Outcome. No added or modified line under `langchain4j/src/main` is longer than 120 characters, including the untracked `ToolLoopRound.java`. `spotless:check` flags no file under `tool/loop`. The only "cancelled" spellings in added text are a legacy quote in this file and an upstream message asserted in a test. I found no correctness bug in the cancellation cleanup. Finding 49 is a low-severity diagnostics gap that predates finding 42. The other findings are test and code-quality nits. On 2026-12-15 the user decided 49, chose to fix 50 to 53 and reopened 03e.

### New findings

49. **A gatekeeper failure after the response or a cancellation is silently dropped (decided: log at WARN).**
    - `ToolLoopRound.announce` (lines 81-85) reports a throwing or null gatekeeper with `response.completeExceptionally(error)`. The response can complete, or the run can be canceled, while a gatekeeper is still deciding. `completeExceptionally` then returns `false`, and the error disappears: it isn't logged, suppressed or rethrown. The complete response is checked by `decideOnResponse`, a different method, so a bug in `decideOnAnnouncedCall` can go unnoticed in this window.
    - Finding 42 did not create or widen this window (corrected 2026-12-15). `model.whenComplete` and `propagateCancellation` complete `response` without the round monitor. Even with the gatekeepers inside the lock, the response or a cancellation could arrive at any point while a gatekeeper ran.
    - Severity: low, a diagnostics gap only. It needs a buggy gatekeeper that fails inside the window. The outcome is still correct: the call doesn't start eagerly, it runs once from the complete response, `decideOnResponse` still checks the response, and no result or rollback is lost. A gatekeeper that always fails still fails the run on an announcement that arrives before the response. Only a failure that lands in the window leaves no trace.
    - The `ToolRoundGatekeeper.decideOnAnnouncedCall` Javadoc says that "the runner ignores a late start verdict", but says nothing about a late failure. The type-level Javadoc doesn't say a gatekeeper must be thread-safe. A `ToolLoopConfig` is built once and shared across invocations, so its gatekeepers were already called concurrently. Since finding 42, calls for one round are no longer serialized either.
    - Decided by the user on 2026-12-15: **(a), log at WARN.** Recorded in the PLAN.md row "Failures after an eager start" under "Late announcement failures".
      - Keep the gatekeepers outside the round monitor.
      - In `ToolLoopRound.announce`, when `response.completeExceptionally(error)` returns `false` and the run isn't canceled, log the failure at WARN with the gatekeeper class and the cause. No ERROR branch is needed: `announce` already rethrows a `VirtualMachineError` to the announcing thread before it reaches `completeExceptionally`.
      - `ToolRoundGatekeeper` Javadoc: `decideOnAnnouncedCall` says that a failure after the response arrived is logged and does not fail the run. The type level says that gatekeepers can be called concurrently and must be thread-safe.
      - Test (`ToolLoopAnnouncementTest`, all profiles): a gatekeeper blocks on a latch while the complete response arrives, then throws. The run completes normally, and the call runs once, through the response. The log isn't asserted, as for the other WARN logs.
    - Rejected:
      - Running the gatekeepers inside the round monitor again. It doesn't close the window, because response completion and cancellation never take the monitor. A slow gatekeeper would also block `cancellation.cancel()` again, which finding 42 fixed.
      - Making the response wait for announcement decisions still in progress. It adds a wait and more state for a failure that changes no outcome.
      - (b) Documenting the gap without a log. An intermittent gatekeeper bug would leave no trace.

50. **`BlockingAnnouncementGatekeeper` asserts inside code that swallows its errors (nit, fix: decided by the user on 2026-12-15).**
    - `ToolLoopAnnouncementTest.BlockingAnnouncementGatekeeper.decideOnAnnouncedCall` (lines 77-88) calls `assertThat(release.await(10, SECONDS)).isTrue()` and throws `AssertionError` on interrupt. Both run on the announcing thread inside the code under test. `ToolLoopRound.announce` catches `Error` and passes it to `response.completeExceptionally`. In both tests the response is already done or canceled by then, so the error is dropped (finding 49), and `announcement` still `succeedsWithin(5, SECONDS)`. Neither failure can fail the test.
    - Fix: record the outcome of `await` in a `CompletableFuture<Boolean>` field and assert it on the test thread after `announcement` completes, or drop the assertion and let the `succeedsWithin` on `announcement` catch a hang.

51. **The cancellation latch test relies on an unexplained setting (nit, fix: decided by the user on 2026-12-15).**
    - `cancellation_returns_while_the_announcement_gatekeeper_is_blocked` (line 97) sets `compensateOnToolErrors(true)`. That setting is what makes the canceling thread take the round monitor: with compensation off, `cleanUpCanceledRun` short-circuits before `round.hasStartedTools()`, and `failAfterEagerStarts` returns early on a canceled run. Without it, the test would also pass against the old locking from before finding 42.
    - Fix: add a comment, for example "Compensation makes cleanup read the round's started tools on the canceling thread."

52. **`ToolLoopRound` structure and naming (nit, fix: decided by the user on 2026-12-15).**
    - The private enum `ToolStartTiming` (lines 97-100) sits between `claimAnnouncement` and `startToolOnce`. The class's other nested types (`RoundLimitGatekeeper`, `PolicyGatekeeper`) are at the bottom. Move it there.
    - `claimAnnouncement` returns whether the claim succeeded and can also throw for a late announcement. The boolean naming rule asks for a name that reads as a question. `tryClaimAnnouncement` is the usual idiom for a side-effecting boolean. Use the IDE rename.

53. **The VME cancellation test injects its error through an observer callback (nit, fix: decided by the user on 2026-12-15).**
    - `failingCancellationMemory(Consumer<String> onCanceledWrite)` records which write method ran, then throws its own `IllegalStateException`. `virtual_machine_errors_during_cancellation_do_not_prevent_rollback_or_later_reports` (line 604) makes the consumer throw `StackOverflowError`, so the helper's own throw is never reached. The helper's contract ("record the write") is used to inject a different failure.
    - Fix: give the helper the error to throw (a `Supplier<? extends Throwable>`, or an overload with the `Throwable`), and keep the consumer for recording. The other caller keeps `IllegalStateException`.
    - The test covers only a write that throws synchronously, on every profile. A write future that fails with a `VirtualMachineError` takes the same `store.exceptionally` path, so no extra test is needed. Say so in a one-line comment in the test.

### Done when

- Finding 49 is fixed as decided (a): the WARN log, the `ToolRoundGatekeeper` Javadoc (late failure and thread safety), the PLAN.md row and a test agree.
- Findings 50 to 53 are fixed, as the user decided on 2026-12-15.
- The `langchain4j` module tests pass, no new file under `tool/loop` is flagged by Spotless, and the Outcome records the eighth review.
- The user reopened 03e on 2026-12-15. It is unchecked in PLAN.md and `task-03-build-shared-driver.md`, the Outcome heading says "reopened 2026-12-15", and the task file has a new "What to do" bullet and two new "Done when" items. Check them, and 03e again, once the module tests pass and the Outcome is updated.

## Ninth review (2026-12-15)

Everything the eighth review asked for is in place:
- **Finding 49.** `ToolLoopRound.doesGatekeeperAllowEagerStart` logs the gatekeeper class and cause at WARN when `response.completeExceptionally` returns `false` and the run isn't canceled. A `VirtualMachineError` is still rethrown before that point. The gatekeepers still run outside the round monitor. The `ToolRoundGatekeeper` Javadoc covers late failures and thread safety, and the PLAN.md row "Failures after an eager start" has the "Late announcement failures" paragraph.
- **Finding 50.** `BlockingAnnouncementGatekeeper` records the latch result in `released`, and the test thread asserts it after the announcement completes.
- **Finding 51.** `cancellation_returns_while_the_announcement_gatekeeper_is_blocked` explains why it enables compensation.
- **Finding 52.** `ToolStartTiming` sits with the other nested types at the bottom of `ToolLoopRound`, and the method is `tryClaimAnnouncement`.
- **Finding 53.** `failingCancellationMemory` takes the fatal error to throw. The consumer only records the write method, and the test comment explains why a failed write future needs no separate case.
- The last "What to do" bullet is done: the `ToolLoopObserver.onIntermediateResponse` Javadoc says an announced call may start and report its events before the notification.

The branch is 13 ahead of and 0 behind `upstream/main`, and 0/0 against the fork. I reran the module (`./mvnw -B -ntp -pl langchain4j -o -Dspotless.skip=true test`): 4,654 tests, 19 skipped, no failures or errors, matching the Outcome (84 in `ToolLoopAnnouncementTest`, 78 in `ToolLoopCancellationTest`). `spotless:check` on the 39 files added since upstream passes. No added or modified line under `langchain4j/src/main`, including the untracked `ToolLoopRound.java`, is longer than 120 characters. The only longer test line is the one finding 46 skipped. Every "cancelled" in added lines is an upstream identifier or text.

I found no correctness bug. I traced these races again: a late announcement claim against the complete response and the missing-position check, cancellation against the delivery of a `Suspended` ending, the cleanup snapshot against late eager starts, and the position mapping when one round mixes eager and non-eager calls. All of them hold. The findings below are code quality and test nits, so none of them needs to reopen 03e unless the user wants them fixed.

### New findings

54. **The synchronous profiles' `startTool` relies on an unstated invariant (nit).**
    - The default `ToolLoopOperations.startTool` (`ToolLoopExecutionProfile.java`, around line 104) calls `config.toolExecutor().orElseThrow()`. That is safe only because `canProfileStartEagerly` blocks eager starts without an executor, and `ToolLoopRound.executeRemainingTools` calls `startToolOnce(..., AFTER_RESPONSE)` only when an eager start already happened. A future caller that breaks either rule gets a bare `NoSuchElementException`.
    - This is the smell finding 24 removed from the cleanup (`orElseThrow()` that relies on branch order elsewhere).
    - Fix: add a one-line comment stating the invariant, or replace `orElseThrow()` with `orElseThrow(() -> new IllegalStateException("..."))` that names it. Don't fall back to `effectiveToolExecutor()`: that would hide the bug by running a synchronous-profile tool on the default executor.

55. **One more test chooses its assertion from a parameter (nit, the rule from findings 30 and 37).**
    - `ToolLoopAnnouncementTest.a_failure_after_an_eager_start_waits_and_reports_the_tool_without_rolling_back` (around line 324) asserts a null-verdict `IllegalStateException` in an `if (point == FailurePoint.NULL_VERDICT)` block and the original failure in the `else`.
    - Fix: give `FailurePoint` the expectation, as `EagerToolErrorHandling` does (for example, a method that returns the expected cause type and message), or split the null-verdict case out. The `switch (point)` that triggers the failure is setup and can stay.

56. **The two cancellation rollbacks treat the internal history differently (nit).**
    - `AsyncProfile.compensateOnCancellation` passes `context.history()`, so without chat memory the async rollback rewrites the run's `history` `ArrayList` from the cleanup thread. The default for `sync()` and `asyncDecisionsOnly()` calls the legacy blocking `compensateOnCancellation`, which has no history parameter, so it leaves the history alone.
    - Decision A item 6 says the history is never returned after a cancellation, so the async rewrite does nothing useful. It also writes a list the loop owns from another thread. It is safe only because the cleanup starts after the loop chain has completed.
    - Fix: pass `null` for `messages` on `async()` (the parameter is `@Nullable`), so both profiles leave the history alone. Otherwise, add a comment saying why the profiles differ.

57. **`invokeModel` still calls the model future `source` (nit, finding 35).** Finding 35 renamed the field `ToolLoopRound.source` to `modelFuture`, so it pairs with `isModelFutureDone()`. The local `var source = failOnThrow(...)` in `DefaultToolLoopRunner.invokeModel` (around line 635) is new in 03e and is passed to `awaitModelResponse(model)`. Rename it to `modelFuture` too.

58. **The public Javadoc and the WARN message name an internal future (nit).**
    - The `ToolRoundGatekeeper.decideOnAnnouncedCall` Javadoc says "after the response future completes", and the log says "after the response future completed". The public API's only "response future" is the invoker's future (`ToolLoopModelRequest`). The future that `ToolLoopRound` checks is internal, and it also settles when an earlier announcement's gatekeeper failed the run. So the warning can appear before the invoker's future completed.
    - Fix: describe what the caller sees, for example "after the complete response arrived, the model call failed, or another announcement already failed the run". Adjust the log text to match.

59. **The failing-memory test helper both returns and throws (nit, after finding 53).**
    - In `ToolLoopCancellationTest.failingCancellationMemory`, `recordCanceledWriteAndGetFailure` returns the ordinary `IllegalStateException` for the caller to throw, but throws the fatal error itself. The name says "get". Because of this, `addAsync` throws synchronously in the fatal case instead of returning a failed future, which the test comment has to explain.
    - Fix: make it `void recordCanceledWrite(String method)`, which records the method and throws the fatal error if one is set. Each caller then creates and throws (or returns as a failed future) its own `IllegalStateException`. The test comment can stay.

60. **`PendingResultsMemory.history` is a plain `ArrayList` shared across threads (nit).** `addAsync` adds the results in `save.thenRun(...)` on whichever thread completes `save`, and `messagesAsync` reads the list on the loop's thread. That is safe only because the tests order these steps through futures. Use a `CopyOnWriteArrayList`, as the tests' `events` lists do, or add a comment saying why the ordering is enough.

### Done when

- Decided by the user on 2026-12-15: fix all of findings 54 to 60, and 03e is reopened. For finding 56, pass `null` on `async()`. For finding 58, describe the window as "after the complete response arrived, the model call failed, or another announcement already failed the run".
- Findings 54 to 60 are fixed.
- The `langchain4j` module tests pass, Spotless passes on new files only, and the line-length check covers new and modified lines, including untracked files.
- 03e is unchecked in PLAN.md and `task-03-build-shared-driver.md`, the Outcome heading says "reopened 2026-12-15", and the task file has a new "What to do" bullet and two new "Done when" items. Check them, and 03e again, once the module tests pass and the Outcome records the ninth review.

## Tenth review (2026-12-15)

Everything the ninth review asked for is in place:
- **Finding 54.** The default `ToolLoopOperations.startTool` has a comment that states the invariant: only rounds with an eager start reach it, and eager starts need a configured executor on these profiles. It keeps `orElseThrow()` and does not fall back to `effectiveToolExecutor()`.
- **Finding 55.** `FailurePoint.expectedCause(failure, gatekeeper)` holds the expectation: the original failure by identity, or the null-verdict `IllegalStateException` with its message. No `if` on the parameter is left. The `switch (point)` that triggers the failure is setup, as allowed.
- **Finding 56.** `AsyncProfile.compensateOnCancellation` passes `null` for `messages`. With a chat memory, `rewriteChatMemoryForCompensatedToolsAsync` still rewrites it. Without one, both arguments are `null` and the rewrite does nothing. The PLAN.md row says that all profiles leave the private history alone.
- **Finding 57.** The local variable in `invokeModel` is `modelFuture`.
- **Finding 58.** The `decideOnAnnouncedCall` Javadoc and the WARN text block in `ToolLoopRound.doesGatekeeperAllowEagerStart` use the agreed wording. The only remaining "response future" mentions are the `@throws` on `ToolLoopModelRequest.announce` and the late-announcement `IllegalStateException`. Both mean the invoker's future, which is public, so they are correct.
- **Finding 59.** `recordCanceledWrite(String)` is `void`. It records the method and throws the configured fatal error. `add` throws its own `IllegalStateException`, and `addAsync` returns it as a failed future.
- **Finding 60.** `PendingResultsMemory.history` is a `CopyOnWriteArrayList` (see finding 63 for one remaining gap).
- The task file's ninth-review bullet and both "Done when" items are checked. 03e is checked in PLAN.md and `task-03-build-shared-driver.md`, and the Outcome records the ninth review.

The branch is 13 ahead of and 0 behind `upstream/main` (`f73fb3d60`), and 0/0 against the fork. I reran the module (`./mvnw -B -ntp -pl langchain4j -o -Dspotless.skip=true test`): 4,654 tests, 19 skipped, no failures or errors. That includes 443 `service.tool.loop` tests (84 in `ToolLoopAnnouncementTest`, 78 in `ToolLoopCancellationTest`, 7 in `ToolLoopCleanupExecutorTest`, 12 in `ToolLoopOutputValidationCancellationTest`), which matches the Outcome. `spotless:check` flags nine files. All of them are upstream files that were already unformatted, and none is one of the 39 files added since upstream. No added or modified line under `langchain4j/src/main`, including the untracked `ToolLoopRound.java`, is longer than 120 characters. The only longer test line is the one finding 46 skipped.

I found no correctness bug. I traced these again:
- A gatekeeper that is still deciding when the response arrives: the call starts once, through `executeTools` or `startToolOnce(AFTER_RESPONSE)`.
- A cancellation that arrives after `failAfterEagerStarts` reported the eager tools to the workflow. The local cancellation rollback then also undoes them. This is the same overlap that `processToolResults` has before `isRoundCollected` is set, and the decided cancellation rule covers it.
- The async rollback without chat memory after finding 56.

The findings below are code-quality nits. None of them needs a decision, and none needs 03e reopened unless the user wants them fixed.

### New findings

61. **`ToolApprovalMarker.storeMissingResultsForCanceledSuspension` can still throw (nit).**
    - The helper returns a `CompletableFuture`, and its Javadoc says "A write failure fails the returned future". But it catches only `RuntimeException`. An `Error` from `memory.messages()` or `memory.add(..)` is thrown to the caller instead.
    - The codebase's rule, from the `CompletableFutureUtils.failOnThrow` Javadoc, is that a method returning a `CompletableFuture` returns anything thrown, including an `Error`, as a failed future. Its sibling `storeMissingResultsAsync` follows it through `failOnThrow`.
    - It has no effect today. The only caller, `writeToChatMemoryIfPresent`, catches `RuntimeException | Error` and logs a `VirtualMachineError` at ERROR (finding 41). But the helper is `public @Internal`, and the 03f cleanup class (finding 25) will call it from the resume path as well.
    - Fix: wrap the body in `failOnThrow(() -> { ... })` and drop the `try`/`catch`, as the sibling does. `failOnThrow` also restores the interrupt flag. No new test is needed, because the runner cannot tell the two shapes apart.
    - Decided by the user on 2026-12-15: **fix it with `failOnThrow`.** This corrects the "No new test" note above: a test of the profile contract can tell the two shapes apart.
      - `storeMissingResultsForCanceledSuspension` returns `failOnThrow(() -> { ... })` around the existing body, and the `try`/`catch` goes away. The Javadoc says that any failure, including an `Error`, fails the returned future, and that nothing is thrown. Keep the comment explaining why the body repeats the legacy write. `ToolApprovalMarker` is an upstream file, so wrap it by hand and don't run Spotless on it.
      - Test (`ToolLoopExecutionProfileTest`, all profiles): `a_canceled_suspension_write_error_fails_the_future_instead_of_throwing`. `ToolLoopOperations.from(profile).storeMissingSuspensionResults(..)` gets a small `ChatMemory` double whose `messages()` and `messagesAsync()` throw a `StackOverflowError`. The returned future fails with that same error as its cause. During the review I checked that this test fails on `sync()` and `asyncDecisionsOnly()` before the fix and passes on `async()`. I then removed the test, so it still needs to be written.

62. **`processModelResponse` reads the position error with `isPresent()`/`orElseThrow()` (nit).**
    - `DefaultToolLoopRunner.processModelResponse` computes `positionError` before the `checkToolCallResponse` block, uses it only after that block, and then calls `if (positionError.isPresent()) { ... positionError.orElseThrow() ... }`. That is the `isPresent()`/`get()` pattern the coding rules advise against, and it is new in 03e.
    - Computing it early used to matter. The first review (finding 8) relied on the synchronized `findAnnouncementPositionError` to order `executeRemainingTools` after any in-flight `announce`. Since finding 43, every access to `announced` and `started` is synchronized, so that reason is gone. A late announcement can't change the result either, because `tryClaimAnnouncement` returns `false` once the response is done.
    - Fix: move the lookup down to where it's used, and branch on it with an `Optional` chain. For example: `return round.findAnnouncementPositionError(count).<CompletableFuture<LoopStep>>map(error -> failRound(context, List.of(), error)).orElseGet(() -> ...)`, with the existing tool-call and text branches inside `orElseGet`. If that nesting reads worse than the `if`, keep the `if` and add a one-line comment saying why the check runs after the gatekeepers. The user's rule is to show both options when a chain becomes hard to read.
    - Decided by the user on 2026-12-15: **the `Optional` chain, with the remaining branches in an extracted helper.**
      - In `processModelResponse`, keep the `checkToolCallResponse` block as it is, then end with `return round.findAnnouncementPositionError(message.toolExecutionRequests().size()).<CompletableFuture<LoopStep>>map(error -> failRound(context, List.of(), error)).orElseGet(() -> processToolCallsOrFinalAnswer(context, response));`, with one chained call per line.
      - Add `private CompletableFuture<LoopStep> processToolCallsOrFinalAnswer(RoundContext context, ChatResponse response)`. It holds the existing `if`/`else`: the tool-call branch (`decideAndStoreResponse`, then a suspension or `executeRound`) and the final-answer branch (`addToHistory`, then `RunEnding` with `buildCompletedResult`). Each branch returns directly.
      - Behavior doesn't change. A gatekeeper failure still wins over a position error, and the lookup can't see a later announcement, because `tryClaimAnnouncement` returns `false` once the response is done. The existing missing-position, gatekeeper and text-answer tests cover it, so no new test is needed.
      - Rejected: keeping the `if` with a comment (it keeps the `isPresent()`/`orElseThrow()` pattern), and nesting both branches inside `orElseGet` without a helper (too deep to read).

63. **`PendingResultsMemory.setAsync` replaces the history in two steps (nit, after finding 60).** `setAsync` calls `history.clear()` and then `history.addAll(messages)`. A `CopyOnWriteArrayList` makes each call safe, but not the pair. A `messagesAsync` that runs between them sees an empty history. The tests order the rollback rewrite before the test thread reads, so nothing fails today. Fix: make `setAsync` and `messagesAsync` `synchronized`, or hold the history in a `volatile` field that `setAsync` replaces with `List.copyOf(messages)` (`addAsync` would then replace it too). Otherwise, add a comment that the tests order these calls.
    - Decided by the user on 2026-12-15: **an `AtomicReference` that holds an immutable list.** This supersedes the options above.
      - Replace the field with `private final AtomicReference<List<ChatMessage>> history = new AtomicReference<>(List.of(USER))`, and add a package-private accessor `List<ChatMessage> history()` that returns `history.get()`.
      - `messagesAsync` returns `history.get()`, which is already an immutable snapshot. `setAsync` calls `history.set(List.copyOf(messages))`.
      - Both `addAsync` branches call a private `appendToHistory(List<ChatMessage>)`, which does `history.updateAndGet(current -> Stream.concat(current.stream(), messages.stream()).toList())`. The pending-results branch calls it inside `save.thenRun(...)`.
      - Change the three test reads from `memory.history` to `memory.history()`: `ToolLoopAsyncTest` (two places) and `ToolLoopCleanupExecutorTest` (one). `ToolLoopExecutionProfileTest` has its own memory class and does not change.
      - Rejected: `synchronized` methods (a lock where swapping whole lists is enough), a `volatile` field (an append is a read-modify-write, so a concurrent `addAsync` and `setAsync` could lose an update), and only a comment (it leaves the fixture looking safe when it isn't).

### Done when

- Decided by the user on 2026-12-15: fix all of findings 61 to 63, as recorded under each finding, and 03e is reopened. For 61, use `failOnThrow` and add the profile-contract test. For 62, use the `Optional` chain with `processToolCallsOrFinalAnswer`. For 63, use the `AtomicReference` holding an immutable list.
- Findings 61 to 63 are fixed. The `langchain4j` module tests pass, Spotless passes on new files only (not on `ToolApprovalMarker`), and the line-length check covers new and modified lines, including untracked files.
- 03e is unchecked in PLAN.md and `task-03-build-shared-driver.md`, the Outcome heading says "reopened 2026-12-15", and the task file has a new "What to do" bullet and two new "Done when" items. Check them, and 03e again, once the module tests pass and the Outcome records the tenth review.

## Eleventh review (2026-12-15)

Everything the tenth review asked for is in place:
- **Finding 61.** `ToolApprovalMarker.storeMissingResultsForCanceledSuspension` returns `failOnThrow(() -> { ... })` around the existing body, with no `try`/`catch`. The Javadoc says the method never throws and that any failure, including an `Error`, fails the returned future. The comment about repeating the legacy write is kept, and the upstream file was wrapped by hand. `ToolLoopExecutionProfileTest.a_canceled_suspension_write_error_fails_the_future_instead_of_throwing` runs on all three profiles (it is a `@Test` in the `@ParameterizedClass`). It calls `ToolLoopOperations.from(profile).storeMissingSuspensionResults(..)` with a memory double whose `messages()` and `messagesAsync()` throw a `StackOverflowError`, and checks the cause by identity.
- **Finding 62.** `processModelResponse` keeps the `checkToolCallResponse` block, then returns `round.findAnnouncementPositionError(..)` mapped to `failRound(context, List.of(), error)`, or `processToolCallsOrFinalAnswer(context, response)` from `orElseGet`. The helper holds the tool-call and final-answer branches, and each returns directly. A text answer still runs the position check with a count of 0, as before, so a call announced before a text answer still fails the run. No 03e code under `langchain4j/src/main` reads an `Optional` with `isPresent()` and then `orElseThrow()` or `get()`. The remaining `orElseThrow()` in `ToolLoopOperations.startTool` is the commented invariant from finding 54.
- **Finding 63.** `PendingResultsMemory` holds `AtomicReference<List<ChatMessage>>` starting at `List.of(USER)`, exposes `history()`, replaces the list with `List.copyOf(messages)` in `setAsync`, and appends through `appendToHistory` with `updateAndGet` in both `addAsync` branches (the pending branch inside `save.thenRun`). The three reads in `ToolLoopAsyncTest` (two) and `ToolLoopCleanupExecutorTest` (one) use `history()`. `ToolLoopExecutionProfileTest` keeps its own memory class.
- The task file's tenth-review bullet and both "Done when" items are checked. 03e is checked in PLAN.md and `task-03-build-shared-driver.md`, the Outcome heading says "complete", and the Outcome has a "Tenth review (findings 61–63)" paragraph.

The branch is 13 ahead of and 0 behind `upstream/main`, and 0/0 against the fork. I reran the module (`./mvnw -B -ntp -pl langchain4j -o -Dspotless.skip=true test`): 4,657 tests, 19 skipped, no failures or errors. That includes 446 `service.tool.loop` tests (24 in `ToolLoopExecutionProfileTest`), which matches the Outcome. No added or modified line under `langchain4j/src/main`, including the untracked `ToolLoopRound.java`, is longer than 120 characters. The new `processToolCallsOrFinalAnswer` signature is exactly 120. The only longer test line is the one finding 46 skipped.

I found no correctness bug. I checked these again:
- The order in `processModelResponse`: a gatekeeper failure still wins over a position error, and a late announcement cannot change the lookup, because `tryClaimAnnouncement` returns `false` once the response is done.
- `failOnThrow` catches `Throwable`, restores the interrupt flag, and turns a `null` future into a failed future, so the synchronous profiles now match the `async()` helper's contract.
- No 03e code reads `PendingResultsMemory`'s list directly any more.

### New findings

64. **The `storeMissingResultsForCanceledSuspension` Javadoc names only one caller (nit, for Task 03f).**
    - The first sentence says the helper writes results "for an undelivered suspension". That is right for its only caller today, `writeToChatMemoryIfPresent`. But finding 61 says the 03f cleanup class (finding 25) will also call it from the resume path, for a resumed suspension canceled before its round runs. That suspension was delivered.
    - Nothing to change in 03e. When 03f adds the resume caller, either reword the sentence to cover both cases (for example, "for a suspension whose run was canceled before its calls got results") or, if resume ends up using the stored-calls path instead, leave it as it is.

The finding above is a note for 03f. Nothing in this review needs a decision, and 03e can stay checked.
