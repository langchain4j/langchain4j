# Task 03 — Build the shared asynchronous driver

## Goal

Give one implementation ownership of round progression and the lifetime of in-flight tools.

## What to do

- Reuse `ToolExecutionRound` in `dev.langchain4j.service.tool`. At invocation setup, select the existing policy, tool execution, and memory operations for the return style. Accept the adapter’s model invoker, including reprompt invokers.
- Centralize response inspection, round eligibility, guardrails, approval decisions and suspension, result processing, immediate return, compensation, memory persistence, and next-request preparation. Carry forward tool executions, intermediate responses, aggregate token usage, and the last model request.
- Provide the internal eager-start handle. Register a call before dispatch, deduplicate by position, and apply the current round’s eligibility to each announcement. Own cancellation and compensation privately even if the model never completes the response.
- Report round execution events at the points where they occur. Preserve listener ordering, dynamic tool specifications, and tool search across rounds.

## Affected areas

`ToolService`, `ToolExecutionRound`, and the shared tool-loop implementation in `dev.langchain4j.service.tool`.

## Done when

- [ ] A caller outside the LangChain4j service packages can use the agreed entry point with framework-supplied invokers. The driver owns the next-round decision, guardrail execution, and cancellation.
- [ ] One loop decides when to continue, suspend, return immediately, complete, or fail.
- [ ] An adapter can request an eager start without managing round state or cleanup.
- [ ] The driver uses one eligibility rule for eager starts and completed responses.

[Return to the task plan](PLAN.md)
