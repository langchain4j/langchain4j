# Task 03c — Policy, suspension, compensation, and reuse

## Goal

Complete the `sync()` loop with policy decisions, suspension, compensation on failure, and tool reuse for reprompts.

## What to do

- Decide rounds with the config's tool call policy and approver after the gatekeepers; a suspension stores the marked response and ends with `Suspended` (Result endings row).
- Fire `onIntermediateResponse` after the policy decision and after storing the response, also for a suspended response (store the marked response, fire the event, then end with `Suspended`); fire nothing when the decision fails, since the response is not stored. Correct the `ToolLoopObserver.onIntermediateResponse` Javadoc, which says the event comes before the calls are decided ([Intermediate response notification](PLAN.md#task-03b--intermediate-response-notification-decided-2026-12-14), policy order bullet).
- Apply the observer failure decisions (4a and 4b) in [PLAN.md](PLAN.md#observer-failures). Fail an already stored round with its calls when the intermediate observer throws. Finish reporting and storing rollback results before propagating compensation observer failures. Preserve the original failure when one exists.
- Compensate on failure when the config enables it, reporting each undone tool through `onToolCompensated(CompensatedToolExecution)` and the registrar (Events row).
- Preserve cross-agent registration and error notification through the service's `ToolExecutionObserver`. Report compensable executions with their original results and undo actions before reporting a round error. Keep registration separate from running the actions.
- Implement `reusingToolsOf(previousResult)`: reuse the start-of-run tool state, never call `resolve()`, and reject results built from scratch. [Task 04 review finding 17](task-04-review.md) extended reuse to copies of runner results (Builder construction row).

## Tests

Event order around the policy decision on `sync()`: an approved round fires the event after the decision with the response already in memory; a suspended round fires it with the marked response in memory and before `Suspended` is returned; a failed decision fires nothing. The suspension, compensation-on-failure, guardrail-compensation, and endings parts of group 1, on `sync()`; the `sync()` `decide` contract test of group 2; the `reusingToolsOf` parts of group 6. See the test groups in the Build strategy row of [PLAN.md](PLAN.md#agreed-decisions).

Cover a throwing intermediate observer on approved and suspended rounds. Cover a throwing compensation observer on handled and rethrown tool errors. Check the stored results, every rollback notification and the primary and suppressed failures.

## Affected areas

`dev.langchain4j.service.tool.loop`, `ToolService`, `ToolExecutionRound`.

## Session rules

- Before starting, run the routine in [Before each task and step](PLAN.md#before-each-task-and-step).
- Read [PLAN.md](PLAN.md) first, especially [Agreed decisions](PLAN.md#agreed-decisions) (the Naming row overrides placeholder names in other rows) and the check sub-bullets under Task 01, decision 2. Do not change a decision while implementing: raise any conflict for discussion.
- Leave all work uncommitted for the user's review; the user decides how it splits into commits. No PR.
- [Run Spotless on new files only](PLAN.md#spotless-on-new-files-only).
- Keep the existing loops untouched (Build strategy row): Tasks 04 and 05 migrate them.
- Run the `langchain4j` module tests before reporting the step done.

## Done when

- [x] Suspension, compensation on failure, and `reusingToolsOf` work on `sync()`.
- [x] The extended behavior suite and the remaining builder validation tests pass.

[Return to Task 03](task-03-build-shared-driver.md) · [Return to the task plan](PLAN.md)
