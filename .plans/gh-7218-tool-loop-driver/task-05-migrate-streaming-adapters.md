# Task 05 — Migrate TokenStream and publisher adapters

## Goal

Preserve each adapter’s event delivery while the driver owns eager execution and cancellation.

## What to do

- Connect eager-start requests, full responses, and cancellation at the existing callback or publisher delivery points. Deliver partial text, thinking, and model tool-call announcements through the adapter. Translate driver notifications into the existing callbacks and publisher events.
- Verify policy-gated calls wait for a complete response, duplicate positions start at most once, and TokenStream still supports sync-only memory with asynchronous policy decisions. Preserve callback executors, subscriber demand, and listener order.
- Cancel before registration and assert zero starts. Then cancel after a compensable tool starts, withhold the full response, let the tool succeed, and assert one compensation and zero follow-up model calls. Exercise publisher cancellation between announcement delivery and eager start.
- Resume a suspended tool call and assert one stored tool-call message and one input-guardrail execution. Exercise a streaming-only output-guardrail reprompt that requests another tool.

## Affected areas

`AiServiceTokenStream`, `AiServiceStreamingResponseHandler`, `AiServiceStreamingEventPublisher`, `StreamingAiServicesWithAsyncToolsTest`, `AiServiceTokenStreamTest`, and `AiServiceStreamingPublisherTest`.

## Done when

- [ ] Both adapters pass the round-limit cases and retain event ordering, executor selection, and cancellation behavior.
- [ ] Cancellation cleanup succeeds when the full response never arrives.
- [ ] Both adapters delegate round progression to the driver.

[Return to the task plan](PLAN.md)
