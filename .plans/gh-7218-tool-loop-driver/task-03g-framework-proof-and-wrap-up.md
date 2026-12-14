# Task 03g — Framework proof and wrap-up

## Goal

Prove that a caller outside the LangChain4j service packages can use the runner, and close Task 03.

## What to do

- Add the framework test in the test-only package `dev.langchain4j.service.tool.framework` (public API only): a framework invoker delivering responses on its own thread, with tools only through the resolver.
- Confirm the final list of members made `public @Internal` and record it in PLAN.md.
- Review the Javadoc of every public type and member.
- Run the whole `langchain4j` module; record Task 03's outcomes and evidence under Outcomes in PLAN.md, and tick Task 03 and its steps.

## Tests

Group 7. See the test groups in the Build strategy row of [PLAN.md](PLAN.md#agreed-decisions).

## Affected areas

`langchain4j/src/test/java/dev/langchain4j/service/tool/framework/`, PLAN.md.

## Session rules

- Before starting, run the routine in [Before each task and step](PLAN.md#before-each-task-and-step).
- Read [PLAN.md](PLAN.md) first, especially [Agreed decisions](PLAN.md#agreed-decisions) (the Naming row overrides placeholder names in other rows) and the check sub-bullets under Task 01, decision 2. Do not change a decision while implementing: raise any conflict for discussion.
- Leave all work uncommitted for the user's review; the user decides how it splits into commits. No PR.
- [Run Spotless on new files only](PLAN.md#spotless-on-new-files-only).
- Keep the existing loops untouched (Build strategy row): Tasks 04 and 05 migrate them.
- Run the `langchain4j` module tests before reporting the step done.

## Done when

- [ ] The framework test passes using public API only.
- [ ] Task 03's own criteria in [task-03-build-shared-driver.md](task-03-build-shared-driver.md) are met and recorded.

[Return to Task 03](task-03-build-shared-driver.md) · [Return to the task plan](PLAN.md)
