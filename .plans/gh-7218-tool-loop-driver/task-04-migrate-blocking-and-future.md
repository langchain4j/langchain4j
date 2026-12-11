# Task 04 — Migrate blocking and future invocations

## Goal

Run blocking and future AI Services through the driver with their existing execution contracts.

## What to do

- Connect ordinary invocation and approval resume in `DefaultAiServices`. Connect both tool-aware reprompt paths with their existing model invokers.
- Exercise a blocking service with sync-only dependencies. Capture the execution thread for a single tool and the follow-up model call. Verify the caller observes the original failure type when an operation throws.
- Hold the future path’s memory write incomplete. Verify the invocation yields an incomplete future, the next model call waits for persistence, and completing the write allows progression. Preserve invocation context and cancellation propagation.

## Affected areas

`DefaultAiServices`, `ToolService`, `ToolAwareRepromptExecutor`, `AiServicesAsyncTest`, `ToolAwareRepromptExecutorTest`, and approval tests.

## Done when

- [ ] Ordinary, resumed, and reprompt invocations pass their baseline tests through the shared driver.
- [ ] Blocking and asynchronous callers retain their respective hook, threading, and exception behavior.

[Return to the task plan](PLAN.md)
