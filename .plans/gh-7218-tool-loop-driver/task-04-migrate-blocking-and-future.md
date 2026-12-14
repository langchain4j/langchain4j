# Task 04 — Migrate blocking and future invocations

## Goal

Run blocking and future AI Services through `ToolLoopRunner` (Task 03) with their existing execution contracts, and delete their old loops.

## What to do

- Read the Agreed decisions in [PLAN.md](PLAN.md#agreed-decisions) first; the Build strategy row lists this task's scope.
- Cover the approved [behavior change for approval without registered tools](PLAN.md#approval-without-registered-tools). Verify suspension both with no providers and with a provider that returns no tools. Pass the method key, review inputs and guardrail parameters even when the resolved tool list is empty.
- Add the factory that builds a `ToolLoopConfig` from core's `ToolService` and `AiServiceContext` (built once per AI service), core's `StaticToolResolver` (from `createContextFromStaticToolsAndProviders`, used by every `DefaultAiServices` call site), and the `ToolLoopRunner` field on `AiServiceContext`, defaulting to `ToolLoopRunner.instance()`.
- In the config factory, adapt the request transformer with `ChatRequestTransformer.from(..)`. Map the existing `AiServices.hallucinatedToolNameStrategy(..)` setting to `ToolLoopConfig.Builder.unknownToolHandler(UnknownToolHandler.from(strategy))` (Configuration callbacks row). Keep the existing `AiServices` signatures.
- Adapt the four existing service callbacks through `ToolExecutionObserver`. Preserve late registration by `AgentInvocationHandler.enableCrossAgentCompensation()`. Its synchronous undo callback must wait for the future from `ToolCompensatingAction.compensate(..)` when rollback runs, so actions still finish in reverse execution order. Registering the callback must leave the action pending.
- Pass `userMessageForModel(augmentedUserMessage)` when `storeRetrievedContentInChatMemory` is `false` and augmentation changed the message, in both blocking and future; pass none on resume (Augmented user message row). `AiServicesRagChatMemoryBehaviorTest` must keep passing.
- Connect ordinary invocations: blocking with the `sync()` profile and an invoker returning a completed future (join and rethrow the original exception), future with `async()`. Pass `firstRequest` without tool specifications (First request and static tools row). Translate each `ToolLoopResult` ending as today.
- Connect approval resume through the `resume(ToolApprovalResponse)` start mode with `parameters(..)` (Resume row). Core's resume setup, including `AiServiceStartedEvent`, now runs before the runner's claim (a behavior change listed in PR notes for reviewers); add a test that a resume failing its claim fires the started event before the error.
- Connect both tool-aware reprompt paths (`ToolAwareRepromptExecutor.wrap` and `wrapAsync`) with `firstResponse(..)` and `reusingToolsOf(previousResult)`, each with a fresh round budget.
- Turn `ToolService.executeInferenceAndToolsLoop(.., Function)` into the deprecated temporary adapter over the runner (Task 01, decision 1); `FrameworkWholeLoopDelegationTest` must still pass through it.
- Delete the blocking and future loops (`toolsLoop`, `AsyncToolLoop`, and their resume wiring) once nothing calls them.
- Exercise a blocking service with sync-only dependencies. Capture the execution thread for a single tool and the follow-up model call. Verify the caller observes the original failure type when an operation throws.
- Hold the future path’s memory write incomplete. Verify the invocation yields an incomplete future, the next model call waits for persistence, and completing the write allows progression. Preserve invocation context and cancellation propagation.

## Affected areas

`DefaultAiServices`, `AiServiceContext`, `ToolService`, `ToolAwareRepromptExecutor`, `AiServicesAsyncTest`, `ToolAwareRepromptExecutorTest`, approval tests, and `FrameworkWholeLoopDelegationTest`.

## Done when

- [ ] Ordinary, resumed, and reprompt invocations pass their baseline tests through the shared driver.
- [ ] Blocking and asynchronous callers retain their respective hook, threading, and exception behavior.
- [ ] The Task 01 baseline suites and `AiServiceRoundTripLimitTest` pass for blocking and future, and the old blocking and future loops are gone.

## Session rules

- Before starting, run the routine in [Before each task and step](PLAN.md#before-each-task-and-step).
- Leave all work uncommitted for the user's review. No PR. Raise any conflict with a recorded decision instead of changing it.
- [Run Spotless on new files only](PLAN.md#spotless-on-new-files-only).

[Return to the task plan](PLAN.md)
