# Task 01 — Establish the behavior baseline

## Goal

Identify the observable contract for each return style before moving the loops.

## What to do

- Trace blocking and future calls from `DefaultAiServices` into `ToolService`, and streaming calls through `AiServiceStreamingResponseHandler` and `AiServiceStreamingEventPublisher`. Include approval resume and output-guardrail reprompts through `ToolAwareRepromptExecutor`.
- Map tests to event order, listener notifications, exception types, invocation context, executors, memory contents, immediate return, error handlers, cancellation, and compensation. Add characterization tests where existing coverage leaves an observable boundary untested.
- Use controlled model responses, futures, or latches for ordering. Record any additional caller-visible differences in PLAN.md for discussion.

## Affected areas

`AiServicesWithToolsIT`, `AiServiceToolCallMemoryTest`, `AiServicesWithToolErrorHandlerTest`, `AiServiceToolCompensationTest`, the approval and guardrail suites, and the two streaming test suites.

## Done when

- [ ] Each applicable entry path has a baseline test or a recorded coverage gap.
- [ ] The baseline distinguishes the two approved round-limit corrections from all other observed behavior.

[Return to the task plan](PLAN.md)
