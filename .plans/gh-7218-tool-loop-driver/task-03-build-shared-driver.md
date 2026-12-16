# Task 03 — Build the shared asynchronous driver

## Goal

Give one implementation ownership of round progression and the lifetime of in-flight tools: the `ToolLoopRunner` in `dev.langchain4j.service.tool.loop`, built alongside the existing loops, which Tasks 04 and 05 migrate onto it.

## Design

Every design decision is recorded in [PLAN.md](PLAN.md#agreed-decisions) (decided 2026-12-11): Single entry and exit point, Visibility, Entry point shape, Tool inputs, First request and static tools, Result endings, Execution profile, Driver type, Package, Naming, Build strategy (scope and tests), and Resume, plus the check sub-bullets under Task 01, decision 2. The Naming row overrides placeholder names elsewhere. Behavior changes and questions for reviewers are collected under [PR notes for reviewers](PLAN.md#pr-notes-for-reviewers).

## Steps

Implement in order; each step leaves the module compiling and its tests passing, and each is implemented in its own session and reviewed uncommitted.

- [x] [03a · API surface](task-03a-api-surface.md)
- [x] [03b · The loop on the sync() profile](task-03b-sync-loop.md)
- [x] [03c · Policy, suspension, compensation, and reuse](task-03c-policy-suspension-compensation.md)
- [x] [03d · The async() and asyncDecisionsOnly() profiles](task-03d-async-profiles.md)
- [x] [03e · Eager starts and cancellation](task-03e-eager-starts-and-cancellation.md)
- [x] [03f · Resume](task-03f-resume.md)
- [x] [03g · Framework proof and wrap-up](task-03g-framework-proof-and-wrap-up.md)

The riskiest machinery (eager starts, cancellation without a complete response, resume) is built on a loop that is already proven, and the asynchronous profiles follow the synchronous loop so that profile bugs and loop bugs can be told apart.

## Affected areas

The new package `dev.langchain4j.service.tool.loop`, `CompensatedToolExecution` in `dev.langchain4j.service.tool`, the `ToolService` and `ToolExecutionRound` members the runner needs (made `public @Internal`), and collection validation in `langchain4j-core`'s `ValidationUtils`. The existing loops stay untouched.

## Done when

- [x] A caller outside the LangChain4j service packages can use `ToolLoopRunner` with framework-supplied invokers. The runner owns the next-round decision, guardrail execution, and cancellation.
- [x] One loop decides when to continue, suspend, return immediately, complete, or fail.
- [x] An adapter can request an eager start without managing round state or cleanup.
- [x] The runner uses one eligibility rule for eager starts and complete responses.
- [x] All seven steps are done and their evidence is recorded under Outcomes in PLAN.md.

[Return to the task plan](PLAN.md)
