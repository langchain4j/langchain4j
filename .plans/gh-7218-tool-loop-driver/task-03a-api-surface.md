# Task 03a — API surface

## Goal

Publish the runner's complete public API with validated builders, so later steps only add behavior.

## What to do

- Create `dev.langchain4j.service.tool.loop` with `package-info.java` explaining the runner to frameworks (Package row).
- Use `ChatRequestTransformer` and `UnknownToolHandler` in `ToolLoopConfig`. Test their `from(..)` adapters, null validation, builder defaults and copying through `toBuilder()` (Configuration callbacks row).
- Group service callbacks in `ToolExecutionObserver` and use `ToolCallAnnouncer` for model request announcements. Test the observer defaults, separate service and invocation scopes, and the `BiConsumer` adapter (Service observer and announcements row).
- Add every type under its decided name (Naming row): `ToolLoopRunner` (`run`, `instance()`), `ToolLoopConfig`, `ToolLoopRequest` (`builder(config)`), `ToolLoopResult` with nested sealed `Completed`, `ReturnedImmediately`, and `Suspended` under an unsealed parent (Result endings row; `Completed` and `ReturnedImmediately` both have `finalResponse()` and a `default` `aggregateResponse()` derived from it and `aggregateTokenUsage()`), `ToolLoopModelInvoker`, `ToolLoopModelRequest`, `StaticToolResolver`, `ToolLoopExecutionProfile` (`sync()`, `async()`, `asyncDecisionsOnly()`, Execution profile row), `ToolLoopObserver` (`on…` methods with no-op defaults, Events row), `ToolRoundGatekeeper` with its inputs and verdicts (check sub-bullets), and `CompensatedToolExecution` in `dev.langchain4j.service.tool`.
- Follow the type rules: sealed interfaces with nested `Builder` and `toBuilder()`, implemented by package-private records; verdicts and profiles only through static factories; `@Experimental` on each public type, including nested types and builders, with no repetition on their methods or constructors (Visibility row); Javadoc and `@since 1.26.0` on every public type and member; `announce(..)` returns `void` (Entry point shape row); a gatekeeper returning `null` and a late `announce(..)` throw `IllegalStateException`, documented in the Javadoc (exceptions sub-bullet under Task 01, decision 2).
- Validate in `build()`: required fields, exactly one start mode (`firstRequest`, `firstResponse`, `resume`), `staticToolResolver` and `reusingToolsOf` mutually exclusive, resume mode needs a chat memory and `parameters(..)`, defaults resolved so the runner never sees an unset value (Single entry and exit point row).
- Add a package-private `DefaultToolLoopRunner` that compiles; it need not run a loop yet.

## Tests

Group 6 of the Task 03 tests (Build strategy row), apart from the resolver call counts, which need a running loop (Task 03b). See the test groups in the Build strategy row of [PLAN.md](PLAN.md#agreed-decisions).

## Affected areas

New package `dev.langchain4j.service.tool.loop`, `CompensatedToolExecution` in `dev.langchain4j.service.tool`, tests in `langchain4j/src/test/java/dev/langchain4j/service/tool/loop/`.

## Session rules

- Before starting, run the routine in [Before each task and step](PLAN.md#before-each-task-and-step).
- Read [PLAN.md](PLAN.md) first, especially [Agreed decisions](PLAN.md#agreed-decisions) (the Naming row overrides placeholder names in other rows) and the check sub-bullets under Task 01, decision 2. Do not change a decision while implementing: raise any conflict for discussion.
- Leave all work uncommitted for the user's review; the user decides how it splits into commits. No PR.
- [Run Spotless on new files only](PLAN.md#spotless-on-new-files-only).
- Keep the existing loops untouched (Build strategy row): Tasks 04 and 05 migrate them.
- Run the `langchain4j` module tests before reporting the step done.

## Done when

- [x] Every decided type exists under its decided name, with Javadoc on all public members.
- [x] Builder validation tests (test group 6, without the resolver call counts) pass.

[Return to Task 03](task-03-build-shared-driver.md) · [Return to the task plan](PLAN.md)
