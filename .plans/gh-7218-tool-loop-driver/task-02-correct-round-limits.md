# Task 02 — Correct and test round-limit behavior

## Goal

Make both approved corrections independently reviewable within the #7218 PR.

## What to do

- With `maxToolCallingRoundTrips(1)`, script a tool response followed by text for each style. Assert one tool execution, two model calls, and the final text. Demonstrate the existing blocking and future failures before correcting their checks.
- Repeat with a second tool-requesting response and assert the limit error. For both streaming adapters, configure eager execution, withhold the second full response after its indexed announcement, and verify the second tool never starts. Use an executor the test controls. The publisher still delivers the announcement, and the error is delivered when the full response is processed.
- In a separate run, announce two distinct positions in the first response. Verify both eligible tools can start before response completion, each executes once, and the subsequent text answer succeeds. Eligibility belongs to the round.
- Keep the counting correction in a focused commit within the PR. Retain these tests when the driver takes over the checks.

## Affected areas

`ToolService`, `AiServiceStreamingResponseHandler`, `AiServiceStreamingEventPublisher`, and the blocking, future, TokenStream, and publisher tests.

## Done when

- [ ] All four styles accept the final text answer and reject a second tool-requesting round.
- [ ] Both streaming paths prevent over-budget side effects and preserve error timing.
- [ ] Two calls in one response consume one round.

[Return to the task plan](PLAN.md)
