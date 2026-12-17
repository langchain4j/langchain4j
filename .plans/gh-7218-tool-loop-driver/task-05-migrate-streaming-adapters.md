# Task 05 — Migrate TokenStream and publisher adapters

## Goal

Preserve each adapter’s event delivery while `ToolLoopRunner` (Task 03) owns eager execution and cancellation, and delete the old streaming loops.

## What to do

- Read the Agreed decisions in [PLAN.md](PLAN.md#agreed-decisions) first; the Build strategy row lists this task's scope.
- Keep the approved [behavior change for approval without registered tools](PLAN.md#approval-without-registered-tools) through the runner. Task 04 already applies it to the legacy streaming loops through `ToolService.createContextForLoop` and tests it for `TokenStream` and the publisher ([fourth review, finding 35](task-04-review.md#fourth-review-2026-12-16)); those tests must keep passing. Verify suspension both with no providers and with a provider that returns no tools. Pass the method key, review inputs and guardrail parameters even when the resolved tool list is empty.
- `TokenStream` runs with the `asyncDecisionsOnly()` profile, the publisher with `async()`. Each invoker announces every completed tool call through `ToolLoopModelRequest.announce(..)`; the runner decides whether it starts (gatekeepers, the policy gatekeeper, the profile's eager-start capability). Adapter steps stay before `run` (Entry point shape row). Each adapter implements `ToolLoopObserver` once.
- Pass `userMessageForModel(augmentedUserMessage)` from both adapters when `storeRetrievedContentInChatMemory` is `false` and augmentation changed the message; pass none on resume (Augmented user message row). The streaming case of `AiServicesRagChatMemoryBehaviorTest` must keep passing.
- Connect approval resume through the `resume(ToolApprovalResponse)` start mode for both. Core's `TokenStream` resume keeps only the tool-free pre-check `ToolApprovalMarker.suspendedReplyAnsweredBy` before returning the stream; a tool-source failure now reaches `onError` (Resume row, and a design question listed in PR notes for reviewers). Add tests for both paths.
- Deprecate the `AiServiceTokenStreamParameters` setters core no longer needs (Task 01, decision 1; Task 06 confirms the list).
- Check what a streaming reprompt can call (03g tenth review, finding 61). Legacy wraps the reprompt with the current round's `ToolServiceContext`, so tools added by search or a dynamic provider in an earlier round may be callable, while `reusingToolsOf` carries only the start-of-run tools. Write a streaming test in which search or a dynamic provider adds a tool in round 1 and the output-guardrail reprompt then calls it, and compare legacy and runner behavior. If they differ, bring the decision to the user and add a PR note.
- Connect eager-start requests, full responses, and cancellation at the existing callback or publisher delivery points. Deliver partial text, thinking, and model tool-call announcements through the adapter. Translate driver notifications into the existing callbacks and publisher events.
- Deliver every failure the runner reports to the application through `AiServiceStreamingResponseHandler.notifyError`, as upstream #7611 requires (03g eleventh review, finding 66). Add a test that an `onError` throwing on the `start()` thread for a tool-loop failure comes out of `start()`, and that a throw on a later or other thread is only logged.
- Cover the [observer failure compatibility change](PLAN.md#observer-failures) for `TokenStream`. A throwing intermediate handler must reach the error handler with the original failure, leave no unanswered calls or pending approval and roll back earlier compensable executions when enabled.
- Verify policy-gated calls wait for a complete response, duplicate positions start at most once, and TokenStream still supports sync-only memory with asynchronous policy decisions. Preserve callback executors, subscriber demand, and listener order.
- Cancel before registration and assert zero starts. Then cancel after a compensable tool starts, withhold the full response, let the tool succeed, and assert one compensation and zero follow-up model calls. Exercise publisher cancellation between announcement delivery and eager start.
- Verify the [cancellation result rules](PLAN.md#agreed-decisions) and retain the PR notes. A call stopped before executor invocation gets `ToolService.cancelledResultMessage` only if the round has no recorded result. Keep existing denial, rejection and unknown-tool messages.
- Cancel the publisher after it stores the AI message and while output validation is pending. Legacy leaves the call unanswered and reports `java.util.concurrent.CancellationException` in the compensation event. Verify that memory and the event now explain that execution finished before validation was interrupted, without exposing the tool output. Only the undo action receives the raw result. Verify that synchronous `TokenStream` validation can finish and report its guarded result.
- Resume a suspended tool call and assert one stored tool-call message and one input-guardrail execution. Exercise a streaming-only output-guardrail reprompt that requests another tool.
- Run both adapters through `context.toolLoopRunner` with `context.toolLoopConfig`, the decoration point and `build()` snapshot that Task 04 documents for every AI Service loop ([Task 04 review, finding 22](task-04-review.md)). Add a decorator test for `TokenStream` and for the publisher, as in `AiServiceToolLoopDispatchTest.decorates_the_shared_runner_and_post_processes_its_answer`.
- Pass the runner's result to both streaming reprompts (`ToolAwareRepromptExecutor.wrap` for `TokenStream`, `wrapAsync` for the publisher) so they reuse tools. Today both pass `null` and fall back to `ToolService.requestWithPreparedTools`. A result rebuilt by a decorator stays reusable (Task 04 review, finding 17). If the finding-61 comparison above decides otherwise, record that the fallback stays and why, and keep `requestWithPreparedTools` off the bridge removal list in Task 06 until streaming stops using it.
- Until this task lands, streaming reprompts read the `build()` snapshot through that fallback while the rest of the stream reads `ToolService` live.
- Once the publisher runs through the runner, it stores the canceled round's results before rolling back, as the future path does since Task 04. Collapse the `COMPLETABLE_FUTURE`/`REACTIVE` branches that Task 04 added to the two cancellation tests in `AiServiceToolCompensationTest` (`should_say_in_the_chat_memory_that_rolling_back_a_tool_failed_after_a_cancellation` and `should_not_rewrite_the_result_of_an_earlier_turn_when_a_tool_is_rolled_back_after_a_cancellation`), and extend the "Memory after a canceled future" PR note to the publisher ([Task 04 third review](task-04-review.md#third-review-2026-12-16)).

## Affected areas

`AiServiceTokenStream`, `AiServiceTokenStreamParameters`, `AiServiceStreamingResponseHandler`, `AiServiceStreamingEventPublisher`, `DefaultAiServices` (`resumeStreaming`), `StreamingAiServicesWithAsyncToolsTest`, `AiServiceTokenStreamTest`, `AiServiceStreamingPublisherTest`, and `FrameworkWholeLoopDelegationTest`.

## Done when

- [ ] Both adapters pass the round-limit cases and retain event ordering, executor selection, and cancellation behavior.
- [ ] Cancellation cleanup succeeds when the full response never arrives.
- [ ] Both adapters delegate round progression to the runner, and the old streaming loops are gone.
- [ ] `FrameworkWholeLoopDelegationTest` still passes through `AiServiceTokenStream`.
- [ ] Streaming invocations and their reprompts use the same settings captured at `build()`.
- [ ] Both adapters run through `context.toolLoopRunner` and `context.toolLoopConfig`, and a decorator test covers each.
- [ ] Both streaming reprompts pass the runner's result and reuse tools, or the recorded finding-61 decision explains why the fallback stays.

## Session rules

- Before starting, run the routine in [Before each task and step](PLAN.md#before-each-task-and-step).
- Leave all work uncommitted for the user's review. No PR. Raise any conflict with a recorded decision instead of changing it.
- [Run Spotless on new files only](PLAN.md#spotless-on-new-files-only).

[Return to the task plan](PLAN.md)
