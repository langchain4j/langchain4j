# Task 03f — Resume

## Goal

Resume a suspended invocation entirely inside the runner.

## What to do

- Check the [Quarkus approval callers listed in Task 06](task-06-verify-and-document.md#reverify-before-removing-the-plan) before changing resume helpers. Quarkus now claims the suspension in stored history and updates its separate working memory before continuing the loop.
- Implement the `resume(ToolApprovalResponse)` start mode (Resume row): claim the suspension, call the `StaticToolResolver` on the thread calling `run` (before the memory read), read the memory, check that the conversation ends with the round the response answers, build the tool context (resolved tools, dynamic providers, stored messages) and check tool sources, remove the mark before any tool runs, record the calls of the turn, apply the approvals, and run the round without input guardrails and without asking the gatekeepers (round 1 of the budget), then continue with `parameters(..)`.
- Use the profile's memory contract (`messages`/`set` or `messagesAsync`/`setAsync`).
- Follow [Resolver thread](PLAN.md#agreed-decisions) in the Resume row (decided 2026-12-15 before 03f): the resolver promise in `StaticToolResolver` holds for a resume on every profile, so its Javadoc stays as is. Add to the `ToolLoopRunner.run` Javadoc that on a resume the resumed round runs before the first model call, so with `async()` that call starts on the thread that completes the round's last step.
- Apply [Missing results after cancellation](PLAN.md#agreed-decisions) to a resumed suspension canceled before its round runs: no call of the resumed response is left without a result.
- Move the cancellation cleanup out of `DefaultToolLoopRunner.Run` into its own package-private class (for example `CanceledRunCleanup`), so a canceled run and a canceled resume share it (decided 2026-12-15 in the fourth [Task 03e review](task-03e-review.md)). It covers `cleanUpCanceledRun`, `createCancellationExecutor`, `handOffInlineExecution`, `storeResultsAndRollBackCanceledRound`, `compensateAfterResultStore` and `writeToChatMemoryIfPresent`. These read the run's `currentRound`, `isRoundCollected` and `unanswered` fields, plus `config`, `request`, `operations`, `service`, the compensable accumulator and the invocation. `Run` reaches this code only through `finishRun`. Keep the behavior and tests of 03e unchanged. The new file gets Spotless.
- Do not call `ToolLoopObserver.onIntermediateResponse` for the resumed response: the suspended invocation reported it ([Intermediate response notification](PLAN.md#task-03b--intermediate-response-notification-decided-2026-12-14)).
- Fix findings 3 to 11 of the [first review](task-03f-review.md#first-review-2026-12-15) (decided 2026-12-15), as recorded under each finding:
  - split the profile-branching resolver test;
  - make `CanceledRunCleanup` independent of `DefaultToolLoopRunner`, with `StoredToolCalls`, `prepareCancellationFailureLog` and its own logger, and start it through a static `start(..)` that takes the run's operations;
  - rename the synchronous helper to `storeMissingResultsWithoutThrowing` and say when it is called;
  - name the start modes in the `ToolLoopRunner.run` Javadoc and restore the undelivered-suspension sentence;
  - return an `UnmarkedSuspension` record instead of casting;
  - add `resumeMemory()`;
  - copy the resolver's list in `resolveStaticTools()` for every start mode, with a `null` test;
  - comment the fields that a resume sets late.
- Fix findings 1, 2 and 12 of the [first review](task-03f-review.md#first-review-2026-12-15) (decided 2026-12-15):
  - read the resume's memory through `readHistory()`, so a cancel during the read releases the claim ([Resume](PLAN.md#agreed-decisions), "Canceled read"), with a test;
  - drop the no-op `compensate` parameter and add the resumed-round rollback test;
  - list the 03e test setup refactor and the "JUnit test setup" section in the Outcome.
- Apply finding 13 of the [second review](task-03f-review.md#second-review-2026-12-15) (decided 2026-12-15: keep the legacy behavior). See [Resume](PLAN.md#agreed-decisions), "Failed resume". Don't change `failResume`. Add to the `ToolLoopRequest.Builder.resume` Javadoc that a resume that fails after its mark was removed stores a "not completed" result for each call of the resumed response that has none, including calls whose tools already ran, before reporting the failure. Add a code comment in `failResume` that says the generic text is legacy behavior on purpose, so no one "fixes" it to use the recorded results.
- Fix findings 14 to 18 of the [second review](task-03f-review.md#second-review-2026-12-15) (decided 2026-12-15), as recorded under each finding:
  - move `startRound()` into `executeResumedRound` and extract `initializeResumedTools(..)` from `removeSuspension`;
  - let the `Compensation` enum carry `isCompensating`, `expectedResult` and `expectedRollbacks(id)`, so the test has no derived boolean or ternary;
  - move the memory methods into each profile method's Javadoc and drop the type-level resume sentence in `ToolLoopExecutionProfile`;
  - unwrap the hard-wrapped 03f Outcome paragraphs in PLAN.md;
  - reorder the members of `CanceledRunCleanup` (`ToolLoopResumeTest` stays as it is).
- Fix findings 19 to 22 of the [third review](task-03f-review.md#third-review-2026-12-15) (decided 2026-12-15), as recorded under each finding:
  - in `executeResumedRound`, set `unanswered` (suspended) before `startRound()`, so a failure anywhere after the memory write gets the legacy fill, and reword the comment above it (option (a); this replaces the order in finding 14's decision);
  - make `Run.search` a `@Nullable ToolSearchService` and pass `Optional.ofNullable(search)` to `InitialTools`;
  - reword the `ToolLoopRunner.run` Javadoc so it names the round that runs first for `firstResponse` and for a resume;
  - add a `ToolLoopResumeTest` case where a throwing `ToolCallDecidedListener` (with `shouldThrowExceptionOnEventError(true)`) fails the resume after the mark was removed: the run fails with the listener's error, every call gets the "not completed" text in call order, no tool runs, and no model request is made.
- Fix findings 23 and 24 of the [fourth review](task-03f-review.md#fourth-review-2026-12-15) (decided 2026-12-15), as recorded under each finding:
  - replace `StoredToolCalls.isSuspended` with a `MissingResults` enum (`NOT_COMPLETED_TEXT`, `RECORDED_OUTCOME`) nested in `CanceledRunCleanup`, and switch on it in `storeResultsAndRollBackCanceledRound` (option (a); no behavior change);
  - add a `ScriptedModel.NOT_COMPLETED` constant, use it in `ToolLoopResumeTest` and `ToolLoopResumeMemoryTest`, and make `cancellation_during_approval_answers_every_call_without_running_tools` and `ToolLoopCancellationTest` line 500 assert the exact text with `tuple`s instead of `contains("not completed")`.
- Fix findings 25 to 27 of the [fifth review](task-03f-review.md#fifth-review-2026-12-15) (decided 2026-12-15), as recorded under each finding:
  - in `CanceledRunCleanup.storeResultsAndRollBackCanceledRound`, move the `return switch` into an `else` branch so no branch returns early;
  - in `DefaultToolLoopRunner`, replace the static imports of `NOT_COMPLETED_TEXT` and `RECORDED_OUTCOME` with an import of `CanceledRunCleanup.MissingResults`, qualify the constants, and pick the constant into a local `missingResults` in `decideAndStoreResponse` (option (a); no behavior change);
  - in `ToolLoopResumeTest`, add an `executions` field and a `createCountingWeatherTool()` helper, use them in the three tests that count `weather` runs, and let the approval cancellation test suspend with the counting tool.
- Place the `CanceledRunCleanup` constructor after the fields, enum and record and before all methods. This supersedes the constructor placement in finding 18.
- Fix findings 28 and 29 of the [sixth review](task-03f-review.md#sixth-review-2026-12-15) (decided 2026-12-15), as recorded under each finding:
  - rename `DefaultToolLoopRunner.startModelRound()` to `startLoop()`, `DefaultToolLoopRunner.resumeMemory()` to `requireChatMemory()` and `ToolLoopResumeTest.resumeRequestBuilder(..)` to `createResumeRequestBuilder(..)`, with IntelliJ (no behavior change; earlier bullets keep the old names);
  - in `ToolLoopResumeMemoryTest`, statically import `failedFuture` for `ResumeMemory.addAsync`, and write the retry request in the write-cancellation test with one call per line, like the read-cancellation test.

## Tests

Group 5. See the test groups in the Build strategy row of [PLAN.md](PLAN.md#agreed-decisions).

Also, for the resolver thread on `async()`, use a chat memory whose `messagesAsync` completes on another thread. Assert that `resolve()` runs on the thread calling `run`, inside the invocation scope. Add a stale-resume case (another round): `resolve()` is called once, and the run fails with the stale-resume error. Add a concurrent-resume case: the second claim fails, and `resolve()` isn't called for it.

## Affected areas

`dev.langchain4j.service.tool.loop`, `ToolService` (approval helpers), `ToolRoundDecider`.

## Session rules

- Before starting, run the routine in [Before each task and step](PLAN.md#before-each-task-and-step).
- Read [PLAN.md](PLAN.md) first, especially [Agreed decisions](PLAN.md#agreed-decisions) (the Naming row overrides placeholder names in other rows) and the check sub-bullets under Task 01, decision 2. Do not change a decision while implementing: raise any conflict for discussion.
- Leave all work uncommitted for the user's review; the user decides how it splits into commits. No PR.
- [Run Spotless on new files only](PLAN.md#spotless-on-new-files-only).
- Keep the existing loops untouched (Build strategy row): Tasks 04 and 05 migrate them.
- Run the `langchain4j` module tests before reporting the step done.

## Done when

- [x] A suspended invocation resumes through `ToolLoopRunner.run` alone.
- [x] The resume tests pass on all three profiles.
- [x] On a resume, `StaticToolResolver.resolve()` runs on the thread calling `run` on all three profiles, including `async()` with a memory read that completes on another thread.
- [x] The first review's findings 1 to 12 are fixed. A resume canceled during its memory read releases the claim, `CanceledRunCleanup` imports nothing from `DefaultToolLoopRunner`, and no 03f test chooses its assertions with an `if` on the profile.
- [x] The `langchain4j` module tests pass after the fixes, and the 03f Outcome in PLAN.md records the first review.
- [x] Second-review findings 13 to 18 are applied: the `ToolLoopRequest.Builder.resume` Javadoc describes the failure fill, `failResume` is unchanged apart from its comment, `removeSuspension` no longer starts the round, the `Compensation` test has no ternary, each profile's Javadoc names its memory methods, the 03f Outcome has no hard-wrapped paragraphs, and Javadoc passes with `-Xdoclint:all,-missing -Werror` for the loop package. Spotless passes on new files only (including `CanceledRunCleanup`, not `ToolApprovalMarker`).
- [x] The `langchain4j` module tests pass, and the 03f Outcome in PLAN.md records the second review.
- [x] Third-review findings 19 to 22 are applied: `executeResumedRound` sets `unanswered` before `startRound()`, `Run.search` is no longer an `Optional`, the `ToolLoopRunner.run` Javadoc names the round that runs first, and the new failure-before-execution test passes on all three profiles. Javadoc passes with `-Xdoclint:all,-missing -Werror` for the loop package, Spotless passes on new files only, and no new or changed line is longer than 120 characters.
- [x] The `langchain4j` module tests pass, and the 03f Outcome in PLAN.md records the third review. Then check 03f again in PLAN.md and `task-03-build-shared-driver.md`, and set the Outcome heading back to "(complete)".
- [x] Fourth-review findings 23 and 24 are applied: `StoredToolCalls` carries a `MissingResults` enum instead of `isSuspended`, the cleanup switches on it, no loop test checks the "not completed" text with `contains`, and the 03f tests use `ScriptedModel.NOT_COMPLETED`. Spotless passes on new files only, and no new or changed line is longer than 120 characters.
- [x] The `langchain4j` module tests pass, and the 03f Outcome in PLAN.md records the fourth review, including the `ToolLoopCancellationTest` change. Then check 03f again in PLAN.md and `task-03-build-shared-driver.md`, and set the Outcome heading back to "(complete)".
- [x] Fifth-review findings 25 to 27 are applied: `storeResultsAndRollBackCanceledRound` has no early return, `DefaultToolLoopRunner` has no static import from `CanceledRunCleanup` and writes `MissingResults.` before each constant, and no `ToolLoopResumeTest` case declares its own counting `weather` tool. Spotless passes on new files only, and no new or changed line is longer than 120 characters.
- [x] The `langchain4j` module tests pass, and the 03f Outcome in PLAN.md records the fifth review. Then check 03f again in PLAN.md and `task-03-build-shared-driver.md`, and set the Outcome heading back to "(complete)".
- [x] Sixth-review findings 28 and 29 are applied: no `startModelRound`, `resumeMemory` or `resumeRequestBuilder` is left in the code, `ToolLoopResumeMemoryTest` writes `failedFuture` without its class name, and both retry requests there have one call per line. Spotless passes on new files only, and no new or changed line is longer than 120 characters.
- [x] The `langchain4j` module tests pass, and the 03f Outcome in PLAN.md records the sixth review, including the three renames. Then check 03f again in PLAN.md and `task-03-build-shared-driver.md`, and set the Outcome heading back to "(complete)".

[Return to Task 03](task-03-build-shared-driver.md) · [Return to the task plan](PLAN.md)
