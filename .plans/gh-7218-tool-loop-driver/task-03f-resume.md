# Task 03f — Resume

## Goal

Resume a suspended invocation entirely inside the runner.

## What to do

- Check the [Quarkus approval callers listed in Task 06](task-06-verify-and-document.md#reverify-before-removing-the-plan) before changing resume helpers. Quarkus now claims the suspension in stored history and updates its separate working memory before continuing the loop.
- Implement the `resume(ToolApprovalResponse)` start mode (Resume row): claim the suspension, read the memory, check that the conversation ends with the round the response answers, resolve tools and check tool sources, remove the mark before any tool runs, record the calls of the turn, apply the approvals, and run the round without input guardrails and without asking the gatekeepers (round 1 of the budget), then continue with `parameters(..)`.
- Use the profile's memory contract (`messages`/`set` or `messagesAsync`/`setAsync`).
- Apply [Missing results after cancellation](PLAN.md#agreed-decisions) to a resumed suspension canceled before its round runs: no call of the resumed response is left without a result.
- Move the cancellation cleanup out of `DefaultToolLoopRunner.Run` into its own package-private class (for example `CanceledRunCleanup`), so a canceled run and a canceled resume share it (decided 2026-12-15 in the fourth [Task 03e review](task-03e-review.md)). It covers `cleanUpCanceledRun`, `createCancellationExecutor`, `handOffInlineExecution`, `storeResultsAndRollBackCanceledRound`, `compensateAfterResultStore` and `writeToChatMemoryIfPresent`. These read the run's `currentRound`, `isRoundCollected` and `unanswered` fields, plus `config`, `request`, `operations`, `service`, the compensable accumulator and the invocation. `Run` reaches this code only through `finishRun`. Keep the behavior and tests of 03e unchanged. The new file gets Spotless.
- Do not call `ToolLoopObserver.onIntermediateResponse` for the resumed response: the suspended invocation reported it ([Intermediate response notification](PLAN.md#task-03b--intermediate-response-notification-decided-2026-12-14)).

## Tests

Group 5. See the test groups in the Build strategy row of [PLAN.md](PLAN.md#agreed-decisions).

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

- [ ] A suspended invocation resumes through `ToolLoopRunner.run` alone.
- [ ] The resume tests pass on all three profiles.

[Return to Task 03](task-03-build-shared-driver.md) · [Return to the task plan](PLAN.md)
