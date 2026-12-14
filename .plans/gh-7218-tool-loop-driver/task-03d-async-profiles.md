# Task 03d — The async() and asyncDecisionsOnly() profiles

## Goal

Run the same loop on the two other profiles, each calling only its own contracts.

## What to do

- Implement the package-private operations behind each profile, so the runner calls the profile polymorphically (Execution profile row): `async()` uses `decideAsync`, `addAsync`, `executeAsync`; `asyncDecisionsOnly()` uses `decideAsync`, `add`, `execute`.
- Keep `sync()` free of asynchronous hops, so everything runs on the calling thread and its future is complete when `run` returns.
- Dispatch every `async()` tool through `startTool` on the configured or default tool executor. Implement `executeAsync` on the built-in search executor and verify search runs off the model delivery thread with both executor choices. Task 03e applies the same rule to eager starts.
- Revisit `compensationObserverFailures` for [decision 4b](PLAN.md#observer-failures). Test rollback reporting on another thread and ensure all writes finish and are visible before `start().whenComplete` attaches failures in report order. Protect the collection if callbacks can overlap.

## Tests

Group 1 parameterized over the three profiles (cancellation remains in Task 03e), and all of group 2 (trap fakes that throw on the wrong contract). See the test groups in the Build strategy row of [PLAN.md](PLAN.md#agreed-decisions).

Extend the guardrail contract test from Task 03b. The `async()` profile calls `validateAsync` on input and output guardrails, including when validation completes on another thread. The `asyncDecisionsOnly()` profile matches `TokenStream`: without a policy or a tool that requires approval, it calls `validate` on both, as in `ToolGuardrailNonBlockingExecutionTest`; with one, the input guardrails run in the decision step and call `validateAsync` (as `decideRoundAsync` does today, see `tool-guardrails.md`), and the output guardrails still call `validate`. The trap fakes cover both cases.

## Affected areas

`dev.langchain4j.service.tool.loop`, shared round and compensation helpers in `ToolExecutionRound` and `ToolService`, the built-in executor in `ToolSearchService`, and the search and approval case in `ToolApprovalToolSourcesTest`.

## Session rules

- Before starting, run the routine in [Before each task and step](PLAN.md#before-each-task-and-step).
- Read [PLAN.md](PLAN.md) first, especially [Agreed decisions](PLAN.md#agreed-decisions) (the Naming row overrides placeholder names in other rows) and the check sub-bullets under Task 01, decision 2. Do not change a decision while implementing: raise any conflict for discussion.
- Leave all work uncommitted for the user's review; the user decides how it splits into commits. No PR.
- [Run Spotless on new files only](PLAN.md#spotless-on-new-files-only).
- Keep the existing loops untouched (Build strategy row): Tasks 04 and 05 migrate them.
- Run the `langchain4j` module tests before reporting the step done.

## Done when

- [x] The behavior suite passes on all three profiles.
- [x] Each profile calls only its own contracts.

[Return to Task 03](task-03-build-shared-driver.md) · [Return to the task plan](PLAN.md)
