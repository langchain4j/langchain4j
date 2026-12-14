# Task 03b — The loop on the sync() profile

## Goal

Run complete tool loops on the `sync()` profile, with one place deciding when to continue, return immediately, or complete.

## What to do

- Implement the run in `DefaultToolLoopRunner` for `sync()`: call `StaticToolResolver.resolve()` once before the first model call (First request and static tools row), build the private tool context, add the effective tools to the first request with `defaultedBy` and to later requests with `overrideWith`, and apply the config's chat-request transformer to every request.
- Run rounds through `ToolExecutionRound`, with error handlers and the unknown-tool strategy; refresh dynamic providers each round; apply tool search (`adjust` before the first request, `addFoundTools` after each round) from the config's `ToolSearchStrategy` (Tool inputs row).
- Fire listener-registrar events from the config's registrar. For events shared by both observers, call the config's `ToolExecutionObserver` before the request's `ToolLoopObserver` (Events row).
- Implement the built-in round-limit gatekeeper, always first, then the config's gatekeepers in order; ask them only about responses that request tools (check sub-bullets).
- Produce `Completed` and `ReturnedImmediately` results, with the opaque start-of-run tool state and the return-behavior lookup (Result endings row).
- Keep the duties the old loops perform (Build strategy row, scope): `ensureToolApprovalIsPossible` when the tool context is built; the tool executor wrapped with `CapturedContextSupport.restoringIn(.., invocationContext)`; the memory split (the caller stores system and user messages, the runner stores every AI message, including the final answer, and every tool result).
- Make public `@Internal` only the `ToolService` and `ToolExecutionRound` members the runner needs (Package row).

## Tests

Group 1 on `sync()` only (without suspension, compensation, and policy), the complete-response parts of group 3 (announced-call cases are in Task 03e), the `sync()` memory and tool contract tests of group 2 (the `decide` contract is in Task 03c), and the resolver call counts from group 6. See the test groups in the Build strategy row of [PLAN.md](PLAN.md#agreed-decisions).

Include a behavior-suite test that an immediate return carries the response whose calls ran as `finalResponse()`, excluded from `intermediateResponses()`, with the run's `aggregateTokenUsage()` in `aggregateResponse()`.

## Affected areas

`dev.langchain4j.service.tool.loop`, `ToolService`, `ToolExecutionRound`.

## Session rules

- Before starting, run the routine in [Before each task and step](PLAN.md#before-each-task-and-step).
- Read [PLAN.md](PLAN.md) first, especially [Agreed decisions](PLAN.md#agreed-decisions) (the Naming row overrides placeholder names in other rows) and the check sub-bullets under Task 01, decision 2. Do not change a decision while implementing: raise any conflict for discussion.
- Leave all work uncommitted for the user's review; the user decides how it splits into commits. No spotless. No PR.
- Keep the existing loops untouched (Build strategy row): Tasks 04 and 05 migrate them.
- Run the `langchain4j` module tests before reporting the step done.

## Done when

- [ ] One loop decides when to continue, return immediately, or complete on `sync()`.
- [ ] The behavior suite on `sync()`, the gatekeeper tests, the `sync()` contract tests, and the resolver call counts pass.

[Return to Task 03](task-03-build-shared-driver.md) · [Return to the task plan](PLAN.md)
