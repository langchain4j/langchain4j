# Task 03e — Eager starts and cancellation

## Goal

Let an adapter request eager starts without managing round state, and settle a round even if the complete response never arrives.

## What to do

- Start with the [Task 03e review](task-03e-review.md) (2026-12-15): it records the decisions and findings from all ten reviews.

- Implement `ToolLoopModelRequest.announce(..)` (Entry point shape and Round ownership rows): register the call before dispatch, start each position at most once, ask the gatekeepers (an announced call defaults to wait), and reject an announcement after the invoker's future completed.
- Let the profile decide whether an announcement can start eagerly at all (Execution profile row, eager-start capability): `async()` always, on the config's tool executor or the default one; `sync()` and `asyncDecisionsOnly()` only with a configured tool executor, otherwise the announcement waits.
- Reuse the async dispatch from 03d for eager calls. Test that an announced search starts on the configured or default tool executor, off the delivery thread, before the complete response arrives.
- Add the built-in policy gatekeeper (check sub-bullets in PLAN.md): after the round limit, it holds every announced call of a round that a policy decides.
- Fail the run with today's `IllegalStateException` and message when a call announced while streaming is missing from the complete response; reject an `announce(..)` after the invoker's future completed with `IllegalStateException` (exceptions sub-bullet in PLAN.md).
- Implement cancellation through the request's `cancellation` future: nothing starts after it; a tool that already started is compensated once, with no follow-up model call, also when the complete response never arrives.
- Verify cancellation at the returned future for both completed and pending stages. A dependent `thenCompose` can wrap `CancellationException` in `CompletionException` even when the runner never joins a canceled stage. Check `isCancelled()` and what callers observe on `join()`.
- Implement and test [decision 4c](PLAN.md#agreed-decisions) for `onToolCompensated` failures during cancellation ([decision 4b](PLAN.md#observer-failures) still covers a failing invocation and a handled tool error):
  - In `DefaultToolLoopRunner.reportCompensation`, branch on the execution's reason. With `INVOCATION_CANCELLED`, log a `VirtualMachineError` at ERROR and other callback failures at WARN, then continue reporting. Rethrow a `VirtualMachineError` for other rollback reasons.
  - Extend the `ToolLoopObserver.onToolCompensated` Javadoc: after a cancellation, callback failures are logged and the run still ends canceled. Adjust the type-level sentence "A callback failure fails the invocation" to match.
  - Tests in `ToolLoopCompensationTest`, parameterized over the three profiles: (a) cancel after two compensable tools succeed, with an observer that throws on the first report; both attempts are reported, the run future is canceled (`isCancelled()`, and `join()` throws `CancellationException`), and nothing is suppressed; (b) the same, with the rollback released only after the run future completed: the same observations and no unhandled exception; (c) a tool-error rollback still follows 4b.
- Implement and test [Missing results after cancellation](PLAN.md#agreed-decisions) (decided 2026-12-15 during review): after a cancellation, store the missing results of a stored AI message (real results first, then the rollback rewrite), end an undelivered suspension with the appropriate `ToolApprovalMarker` helper, log a `VirtualMachineError` at ERROR and other store failures at WARN, and run this whether or not compensation is enabled.
- Implement and test [Failures after an eager start](PLAN.md#agreed-decisions) (decided 2026-12-15 during review): when a model call, an announcement gatekeeper or `decideOnResponse` fails the run, wait for the started calls, complete and record the round without a local rollback or `onToolExecutionError`, then fail with the original error and suppress any settling failures on it.
- Fix findings 9 and 10 of the [second review](task-03e-review.md#second-review-2026-12-15) (decided 2026-12-15): record errored eager tools without `onToolExecutionError` ([Failures after an eager start](PLAN.md#agreed-decisions), "Errored eager tools"), and store the canceled text for a call with no recorded result whose tool executor never ran ([Missing results after cancellation](PLAN.md#agreed-decisions), "Calls stopped at their start").
- Fix findings 11 to 19 of the [third review](task-03e-review.md#third-review-2026-12-15) (decided 2026-12-15): store the output-validation text, never the tool output, for a call whose output guardrail cancellation stopped ([Missing results after cancellation](PLAN.md#agreed-decisions), "Calls stopped during output validation"); keep a result the round already recorded (same row, "Calls with a recorded result"); point the Outcome's legacy check at `HEAD`; and fix nits 14 to 19, including the shared `recordExecutedCall` helper in `ToolService`.
- Fix findings 20 to 24 and 26 of the [fourth review](task-03e-review.md#fourth-review-2026-12-15) (decided 2026-12-15): hand a cleanup task the configured executor rejects to the default executor ([Missing results after cancellation](PLAN.md#agreed-decisions), "Rejected cleanup"); split `recordExecutedCall` so legacy `processToolResults` keeps its order ([Failures after an eager start](PLAN.md#agreed-decisions), "Legacy order"); test the input guardrail block and the handled arguments error after a cancellation; split the output-validation test; remove the `Optional` arguments from the cleanup; and fix the nits, including "canceled" in the output-validation text. Finding 25 belongs to Task 03f.
- Fix findings 27 to 35 of the [fifth review](task-03e-review.md#fifth-review-2026-12-15) (2026-12-15): make `Run.unanswered` a `@Nullable` field and rename `StoredToolCalls.suspended` to `isSuspended`; give the new 03e methods verb-first names that show their scope; prove the default-executor fallback in the rejected-cleanup test; split the tests that branch their assertions on a flag; document executors that discard tasks as an accepted gap in the `ToolLoopRunner.run` Javadoc ([Missing results after cancellation](PLAN.md#agreed-decisions), "Discarding executors"); wrap the long lines in `ToolLoopRound`; list the `ToolLoopRequest` Spotless hunk under "Renames outside 03e"; fix the test-setup nits; and mark `ToolLoopRound.source` (renamed `modelFuture`) and `Run.currentRound` `@Nullable`.
- Address findings 36–40 of the [sixth review](task-03e-review.md#sixth-review-2026-12-15). Document the mixed Spotless hunks, clarify the cleanup decisions, split profile and handler expectations, isolate the executor-provider tests and address the test setup and wrapping nits.
- Address findings 41–45 and 47 of the [seventh review](task-03e-review.md#seventh-review-2026-12-15). Continue cancellation cleanup after fatal write or notification errors, run gatekeepers outside the round monitor, synchronize all collection access and clarify the policy field and eager-start method names. Leave 46 and 48 unchanged as decided.
- Address findings 49–53 of the [eighth review](task-03e-review.md#eighth-review-2026-12-15) (decided 2026-12-15). Keep the gatekeepers outside the round monitor and log a late announcement gatekeeper failure at WARN ([Failures after an eager start](PLAN.md#agreed-decisions), "Late announcement failures"). Document late failures and gatekeeper thread safety in the `ToolRoundGatekeeper` Javadoc. Fix the latch gatekeeper's assertion, comment the compensation setting in the cancellation latch test, move `ToolStartTiming` and rename `claimAnnouncement` to `tryClaimAnnouncement`, and let `failingCancellationMemory` take the error to throw.
- Fix findings 54–60 of the [ninth review](task-03e-review.md#ninth-review-2026-12-15) (decided 2026-12-15: fix all). State the executor invariant behind `orElseThrow()` in the synchronous profiles' `startTool`. Move the null-verdict expectation into `FailurePoint`. Leave the internal history alone in the `async()` cancellation rollback, as the synchronous profiles do. Rename the local `source` in `invokeModel` to `modelFuture`. Describe the late-failure window in the `ToolRoundGatekeeper` Javadoc and its WARN message without naming the internal response future. Make the failing-memory helper `void recordCanceledWrite(String)`. Make `PendingResultsMemory.history` safe across threads.
- [x] Fix findings 61–63 of the [tenth review](task-03e-review.md#tenth-review-2026-12-15) (decided 2026-12-15: fix all). Let `ToolApprovalMarker.storeMissingResultsForCanceledSuspension` return any failure, including an `Error`, as a failed future through `failOnThrow`, and test that through the profile contract. Look up the announcement position error in `processModelResponse` where it is used, with an `Optional` chain instead of `isPresent()`/`orElseThrow()`. Hold the `PendingResultsMemory` history as an immutable list in an `AtomicReference`, as decided in finding 63.
- Extend the `ToolLoopObserver.onIntermediateResponse` Javadoc: a tool announced while the response streams may start, and report its execution events, before the response is reported ([Intermediate response notification](PLAN.md#task-03b--intermediate-response-notification-decided-2026-12-14)).

## Tests

Group 4, the announced-call parts of group 3 (an announced call defaults to wait, any wait holds it, the round limit starts within the budget), the policy gatekeeper (a decided round starts nothing eagerly, including a tool requiring approval added by a dynamic provider), the eager-start capability per profile, and the compensation-on-cancellation part of group 1. See the test groups in the Build strategy row of [PLAN.md](PLAN.md#agreed-decisions).

## Affected areas

`dev.langchain4j.service.tool.loop`, `ToolExecutionRound`.

## Session rules

- Before starting, run the routine in [Before each task and step](PLAN.md#before-each-task-and-step).
- Read [PLAN.md](PLAN.md) first, especially [Agreed decisions](PLAN.md#agreed-decisions) (the Naming row overrides placeholder names in other rows) and the check sub-bullets under Task 01, decision 2. Do not change a decision while implementing: raise any conflict for discussion.
- Leave all work uncommitted for the user's review; the user decides how it splits into commits. No PR.
- [Run Spotless on new files only](PLAN.md#spotless-on-new-files-only).
- Keep the existing loops untouched (Build strategy row): Tasks 04 and 05 migrate them.
- Run the `langchain4j` module tests before reporting the step done.

## Done when

- [x] An adapter can request an eager start without managing round state or cleanup.
- [x] The runner uses one eligibility rule for eager starts and complete responses.
- [x] Cancellation cleanup succeeds when the complete response never arrives.
- [x] No tool call in the chat memory is left without a result after a cancellation.
- [x] A run that fails after an eager start reports and records its started calls before it fails.
- [x] A failure after an eager start never signals `onToolExecutionError`, even when an eager tool errored.
- [x] After a cancellation, a call with no recorded result whose executor never ran is stored with the canceled text.
- [x] After a cancellation, chat memory never holds tool output that an output guardrail did not approve.
- [x] After a cancellation, a call keeps any result the round already recorded.
- [x] The third review's legacy check and nits 14 to 19 are done.
- [x] Cancellation cleanup still runs when the configured tool executor rejects it.
- [x] The fourth review's findings 21 to 24 and 26 are done, and legacy `processToolResults` keeps its original order.
- [x] The fifth review's findings 27 to 30 and 32 to 35 are done, and the `ToolLoopRunner.run` Javadoc documents executors that discard tasks (finding 31).
- [x] No line that 03e adds or changes under `langchain4j/src/main` is longer than 120 characters: new and modified lines only (`git diff HEAD`), plus every line of untracked files. Lines 03e doesn't touch stay as they are.
- [x] The sixth review's findings 36–40 are addressed, including the executor isolation and test nits requested by the user.
- [x] The seventh review's findings 41–45 and 47 are addressed, including tests for cleanup errors and blocked announcement gatekeepers. Findings 46 and 48 remain intentionally skipped.
- [x] A gatekeeper failure after the complete response arrived is logged at WARN unless the run is canceled, and the `ToolRoundGatekeeper` Javadoc covers late failures and thread safety (finding 49).
- [x] The eighth review's findings 50–53 are fixed.
- [x] The ninth review's production nits 54, 56, 57 and 58 are fixed, and no public Javadoc or log message names the round's internal response future.
- [x] The ninth review's test nits 55, 59 and 60 are fixed, and no new 03e test chooses its assertion with an `if` on a parameter.
- [x] The tenth review's production nits 61 and 62 are fixed: every profile returns a failed suspension write as a failed future, and no 03e code reads an `Optional` with `isPresent()` and then `orElseThrow()`.
- [x] The tenth review's test nit 63 is fixed: `PendingResultsMemory` replaces its history atomically, and the tests read it through `history()`.

[Return to Task 03](task-03-build-shared-driver.md) · [Return to the task plan](PLAN.md)
