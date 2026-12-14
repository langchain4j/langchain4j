# Task 03d — The async() and asyncDecisionsOnly() profiles

## Goal

Run the same loop on the two other profiles, each calling only its own contracts.

## What to do

- Implement the package-private operations behind each profile, so the runner calls the profile polymorphically (Execution profile row): `async()` uses `decideAsync`, `addAsync`, `executeAsync`; `asyncDecisionsOnly()` uses `decideAsync`, `add`, `execute`.
- Keep `sync()` free of asynchronous hops, so everything runs on the calling thread and its future is complete when `run` returns.
- Revisit `compensationObserverFailures` for [decision 4b](PLAN.md#observer-failures). Test rollback reporting on another thread and ensure all writes finish and are visible before `start().whenComplete` attaches failures in report order. Protect the collection if callbacks can overlap.

## Tests

Group 1 parameterized over the three profiles, and all of group 2 (trap fakes that throw on the wrong contract). See the test groups in the Build strategy row of [PLAN.md](PLAN.md#agreed-decisions).

Extend the guardrail contract test from Task 03b. The `async()` profile calls `validateAsync` on input and output guardrails, including when validation completes on another thread. The `asyncDecisionsOnly()` profile keeps using `validate` for both, as in `ToolGuardrailNonBlockingExecutionTest`.

## Affected areas

`dev.langchain4j.service.tool.loop`.

## Session rules

- Before starting, run the routine in [Before each task and step](PLAN.md#before-each-task-and-step).
- Read [PLAN.md](PLAN.md) first, especially [Agreed decisions](PLAN.md#agreed-decisions) (the Naming row overrides placeholder names in other rows) and the check sub-bullets under Task 01, decision 2. Do not change a decision while implementing: raise any conflict for discussion.
- Leave all work uncommitted for the user's review; the user decides how it splits into commits. No PR.
- [Run Spotless on new files only](PLAN.md#spotless-on-new-files-only).
- Keep the existing loops untouched (Build strategy row): Tasks 04 and 05 migrate them.
- Run the `langchain4j` module tests before reporting the step done.

## Done when

- [ ] The behavior suite passes on all three profiles.
- [ ] Each profile calls only its own contracts.

[Return to Task 03](task-03-build-shared-driver.md) · [Return to the task plan](PLAN.md)
