# Task 04 — Migrate blocking and future invocations

## Goal

Run blocking and future AI Services through `ToolLoopRunner` (Task 03) with their existing execution contracts, and delete their old loops.

## What to do

- Read the Agreed decisions in [PLAN.md](PLAN.md#agreed-decisions) first; the Build strategy row lists this task's scope.
- Cover the approved [behavior change for approval without registered tools](PLAN.md#approval-without-registered-tools). Verify suspension both with no providers and with a provider that returns no tools. Pass the method key, review inputs and guardrail parameters even when the resolved tool list is empty.
- Add the factory that builds a `ToolLoopConfig` from core's `ToolService` and `AiServiceContext` (built once per AI service), core's static tool resolution in `ToolService.createContext` (used by every `DefaultAiServices` call site; the `StaticToolResolver` form comes with removal of the deprecated methods, [review finding 19](task-04-review.md)), and the `ToolLoopRunner` field on `AiServiceContext`, defaulting to `ToolLoopRunner.instance()`.
- In the config factory, adapt the request transformer with `ChatRequestTransformer.from(..)`. Map the existing `AiServices.hallucinatedToolNameStrategy(..)` setting to `ToolLoopConfig.Builder.unknownToolHandler(UnknownToolHandler.from(strategy))` (Configuration callbacks row). Keep the existing `AiServices` signatures.
- Adapt the four existing service callbacks through `ToolExecutionObserver`. Preserve late registration by `AgentInvocationHandler.enableCrossAgentCompensation()`. Its synchronous undo callback must wait for the future from `ToolCompensatingAction.compensate(..)` when rollback runs, so actions still finish in reverse execution order. Registering the callback must leave the action pending.
- Pass `userMessageForModel(augmentedUserMessage)` when `storeRetrievedContentInChatMemory` is `false` and augmentation changed the message, in both blocking and future; pass none on resume (Augmented user message row). `AiServicesRagChatMemoryBehaviorTest` must keep passing.
- Connect ordinary invocations through the `ToolService` dispatch methods ([Overridden ToolService loop methods row](PLAN.md#agreed-decisions)), not by calling the runner from `DefaultAiServices`:
  - Blocking keeps calling `executeInferenceAndToolsLoop(.., Function)`. The `boolean` overload still delegates to it. It runs the `sync()` profile with an invoker that wraps the `Function` in a completed future, joins the result, and rethrows the original exception.
  - Future keeps calling `executeInferenceAndToolsLoopAsync(..)` (both overloads), which runs the `async()` profile and passes the cancellation future through.
  - Each method keeps its signature and delegates to `context.toolLoopRunner`. It builds the `ToolLoopRequest` from the per-service `ToolLoopConfig` and its own arguments.
  - Keep the existing first model call in `DefaultAiServices` and start the runner with `firstResponse(chatResponse)`, not `firstRequest` (First call in the Overridden ToolService loop methods row; a temporary exception to the First request and static tools row). The first call keeps today's tools added with `defaultedBy`, events, moderation check and `invokeAsync` cancellation propagation.
  - Pass the tools of the received `ToolServiceContext` and its search service through `ToolLoopContexts.withPreparedTools` ([review findings 1 and 2](task-04-review.md)). Only this internal bridge sets the package-private request field. Allow it with `firstResponse` or `resume`, reject a simultaneous static resolver, non-empty provider list or `reusingToolsOf`, and preserve the field in `toBuilder()`. Refresh the prepared context's dynamic providers starting in round two. Test the builder rules, search state, dynamic refresh, approved sources and both resume overrides.
  - Document the settings captured at build time on `AiServiceContext.toolLoopConfig` and `ToolService.createToolLoopConfig` ([finding 4](task-04-review.md)). Test that the policy comes from the snapshot and a callback registered later still runs.
  - Apply [findings 3 and 5–14](task-04-review.md), including compatibility Javadoc, the public internals table, the shared blocking helper on `ToolService`, decision and memory cancellation tests, separate streaming checks and reprompt fallback, narrow warning suppressions, the guardrail key comment and test cleanup. Record removals in Task 06.
  - Verify that the first response's tool calls count as round 1, as with a `firstRequest` start (`AiServiceRoundTripLimitTest` for blocking and future).
  - A private `toToolServiceResult(ToolLoopRequest, ToolLoopResult)` translates each ending into a `ToolServiceResult` with every field set, including `lastRoundToolExecutions`, `toolApprovalRequest`, `immediateToolReturn`, `messages` and `lastChatRequest`. `DefaultAiServices.processToolServiceResult` remains the only translator into the method's return value. Keep its fallback for a result without `lastRoundToolExecutions`.
- Connect approval resume through `resume(ToolApprovalResponse)` with `parameters(..)`. For all four modes, `resumeSetup` checks for a stale approval before the started event, then prepares the full tool context. Only `checkedStreamingResumeSetup` also records calls and checks sources during setup. For blocking and future calls the runner rechecks the stored round and validates tool sources under its claim, then records calls and applies approvals. A concurrent claim failure reports the started event before the error. Keep `a_resume_that_finds_nothing_to_resume_reports_an_error_but_no_start_in_every_mode` unchanged. Verify the first guardrail retry offers the resumed tools with just two provider resolutions across the original call and resume.
- Connect both tool-aware reprompt paths (`ToolAwareRepromptExecutor.wrap` and `wrapAsync`) with `firstResponse(..)` and `reusingToolsOf(previousResult)`, each with a fresh round budget. Build each reprompt request from the original with `toBuilder()`.
  - Clear the original start with `firstRequest(null)` and pass the reprompt response to `firstResponse(..)`. Set `messages(chatMessages)` to the reprompt's conversation.
  - Set `chatMemory(null)` and `userMessageForModel(null)` because the reprompt conversation is not stored. `build()` rejects chat memory with `reusingToolsOf` but can't check the messages.
  - Copy the request through `ToolLoopContexts.withoutBridgeInputs` to clear both the prepared tools and any claimed suspension. Clear the resolver with `staticToolResolver(null)`. Bridge requests already have an empty `dynamicToolProviders` list. The reprompt reuses the original providers and tool search.
  - Keep the parameters and the cancellation future, which belong to the same invocation.
  - Reprompts call the runner directly, because the old method signatures can't express `reusingToolsOf`. So a `ToolService` override no longer applies to tool calls made during a reprompt. State this in the deprecated methods' Javadoc and add it to [PR notes for reviewers](PLAN.md#pr-notes-for-reviewers).
  - Add a test for both blocking and future invocations in which the model calls a tool during a reprompt. Verify that chat memory has the same contents as in the legacy paths and that the follow-up request uses the reprompt's conversation.
- Deprecate all six dispatch methods (both `executeInferenceAndToolsLoop` overloads, both `executeInferenceAndToolsLoopAsync` overloads, `resumeInferenceAndToolsLoop` and `resumeInferenceAndToolsLoopAsync`) with `@Deprecated(since = "1.26.0", forRemoval = true)` (Task 01 decision 1, extended by the Overridden ToolService loop methods row). Put `@SuppressWarnings("removal")` only on core's own call sites. `FrameworkWholeLoopDelegationTest` must still pass through the `Function` method.
  - Put the how-to-adapt Javadoc on `executeInferenceAndToolsLoop(.., Function)`; the other methods link to it from `@deprecated`.
  - It tells frameworks that call the loop directly to build a `ToolLoopRequest` and call `ToolLoopRunner.run(..)`.
  - It tells integrations that change or post-process an AI service's loop to set `AiServiceContext.toolLoopRunner` to a decorator over `ToolLoopRunner.instance()` that maps the `ToolLoopResult`, instead of subclassing `ToolService`. Include a short `{@code}` snippet of the decorator.
  - It says the method is a temporary bridge, removed once frameworks have moved to `ToolLoopRunner`, without naming a release or linking #3162 ([third review, finding 34](task-04-review.md#third-review-2026-12-16)).
  - It notes the reprompt gap.
- Test the dispatch points in `ImmediateReturnWithReplacedToolServiceTest` or a sibling in `dev.langchain4j.service`. Keep the existing test unchanged: with dispatch through the override, it checks the fallback again. Add one test for each path (blocking, future, blocking resume, future resume). Each test overrides the matching method to count calls and delegate to `super`, then asserts that the override ran exactly once and the answer is correct. Add a test that the documented decorator, set on `AiServiceContext`, wraps `ToolLoopRunner.instance()` and is called.
- Check `docs/docs/tutorials/tool-approval.md`, which mentions `ToolService`, and update it if it describes the loop methods. Add the deprecation to [PR notes for reviewers](PLAN.md#pr-notes-for-reviewers).
- Delete the blocking and future loops (`toolsLoop`, `AsyncToolLoop`, and their resume wiring) once nothing calls them. Only the dispatch methods' public signatures remain.
- Exercise a blocking service with sync-only dependencies. Capture the execution thread for a single tool and the follow-up model call. Verify the caller observes the original failure type when an operation throws.
- Hold the future path’s memory write incomplete. Verify the invocation yields an incomplete future, the next model call waits for persistence, and completing the write allows progression. Preserve invocation context and cancellation propagation.
- Fix the second-review findings in [task-04-review.md](task-04-review.md#second-review-2026-12-16) as decided there:
  - 15: `build()` rejects `dynamicToolProviders` with prepared tools. `requestFromFirstResponse` stops setting them and replaces `loopRequest`. `repromptRequest` stops clearing them.
  - 16: the `AiServiceContext.toolLoopRunner` Javadoc says what a decorator can change on bridge requests. The four prepared-tools `build()` messages name the deprecated `ToolService` bridge.
  - 17: `toBuilder()` copies of runner results keep the runner's state (the PLAN.md Builder construction row is revised). Update the Javadoc and the copy rejection test, and add the decorator reprompt and immediate-return tests.
  - 18: the runner and config field Javadoc and `tool-approval.md` say when to set each field.
  - 19: a private `resolveStaticTools(..)` that returns a `List` replaces `staticToolResolver(..)`, with no `Stream.forEach`.
  - 20: `withPreparedTools` checks `context` for `null`.
  - 21: drop `ToolService.toolSearchStrategy`. `ToolSearchService.strategy()` feeds the config. Add it to the public internals table.
  - 24: tidy `userMessageForModel`, replace `LoopDispatch` with static methods, rename `ResumeSetup.chatRequest()` to `buildChatRequest()`, and make `previousResult` `@Nullable` with Javadoc.
  - 25: write normal chains in the new and changed tests (no statement or temp-variable workarounds; accept Spotless joining short chains in new files). Rename the late cross-agent test, split the prepared-source resume test, move `requireApprovalForAll()` out of `@BeforeEach`, use a `CopyOnWriteArrayList` for captured threads, and use `allSatisfy` instead of the assertion loop.
- Fix the third-review findings in [task-04-review.md](task-04-review.md#third-review-2026-12-16) as decided there:
  - 26: the `AiServiceContext.toolLoopConfig` and `ToolService.createToolLoopConfig` Javadoc and `tool-approval.md` drop tool search and the tool guardrail service from the captured settings and say they come from the `ToolService` on every call while the deprecated loop methods remain. A replacement config keeps the service's guardrail service. Add the live search strategy test to `AiServiceToolLoopDispatchTest`.
  - 27: add the claim-order sentence from the review to the Javadoc of both resume methods.
  - 28: `@Nullable ToolLoopContexts` fields instead of `Optional` in the three result builders, and `@Nullable` on `ToolServiceResult.Builder.repromptSource`.
  - 29: the review's wording for the `staticToolResolver()`, `dynamicToolProviders()` and `ToolServiceResult.repromptRequest` Javadoc.
  - 30: rename `ToolService.requestFromFirstResponse` to `requestWithPreparedTools` and `DefaultAiServices.resumeToolLoopAsync` to `resumeAndProcessResultAsync` with IntelliJ. Update the Task 04 Outcome paragraph and internals table.
  - 31: the five style fixes in the review (bridge message template, `resumeAsync` chain and `if`/`else`, `resolveStaticTools` `if`/`else` and single copy, one argument per line in four `DefaultAiServices` calls, `retry.toolSpecifications()`).
  - 32: restore the original import order in `ToolService` and `ToolAwareRepromptExecutor`, so the import hunks have only real additions and removals.
  - 33: rewrite the approval-cancellation test without the profile `if` (ternary expectations), and chain the `AiServiceToolLoopDispatchTest` assertions named in the review.
  - 34: remove the #3162 references from the `AiServiceContext.toolLoopRunner` and `executeInferenceAndToolsLoop(.., Function)` Javadoc and from `tool-approval.md`, using the wording in the review.

- Fix the fourth-review findings in [task-04-review.md](task-04-review.md#fourth-review-2026-12-16) as decided there:
  - 35: add a `TokenStream` and a publisher test (no providers, and a provider that returns no tools) in which an unknown call that needs approval suspends with the method key and review inputs. Record in the Outcome that the context change already applies to the legacy streaming loops.
  - 36: `DefaultToolLoopRunner.resumeLoop` decides the tool source once (prepared tools, or the resolver's tools built from the read messages) and passes it to `removeSuspension`, with no `Optional` parameter.
  - 37: rename the private `ToolAwareRepromptExecutor.repromptRequest` with IntelliJ, for example to `reusingOrFallbackRepromptRequest`.
  - 38: add `RESERVE_ROLLED_BACK_ON_CANCELLATION` to `AiServiceToolCompensationTest` and use it instead of the inlined text.

- Fix the fifth-review findings in [task-04-review.md](task-04-review.md#fifth-review-2026-12-16) as decided there:
  - 39: the `AiServiceContext.toolLoopConfig` Javadoc keeps the full text and says "this field" instead of linking to itself or saying "that field". `ToolService.createToolLoopConfig` says only that it creates a configuration from the current settings and that `build()` stores it in `AiServiceContext#toolLoopConfig`, which describes the captured and live settings.
  - 40: `userMessageForModel` puts its second return in an `else`.
  - 41: the `executeSequentially` Javadoc says the loop also stops when the round is canceled. Keep the `break`.
  - 42: rename the private `ToolService.runSync`/`runAsync` with IntelliJ, for example to `runForToolServiceResult`/`runForToolServiceResultAsync`.
  - 43: member `@Internal` on `createToolLoopConfig` and `requestWithPreparedTools`; the `requestWithPreparedTools` Javadoc says it creates a request builder; a comment on `Collectors.toUnmodifiableList()` in `resolveStaticTools` says it rejects `null` elements.
  - 44: `resumeLoop` chooses the tool source through two small named methods instead of the type witness and curried lambda.
  - 45: parenthesize the whole ternary condition in `ToolLoopRequest.Builder.effectiveStaticToolResolver`.
  - 46: rename the boolean parameters in `AiServiceToolLoopDispatchTest` to `isAsync` and `hasEmptyProvider`, and chain the two `assertThat(result)` calls in `a_resume_override_can_supply_the_approved_tool_missing_from_the_provider`.
  - 47: add the `tool-approval.md` sentence on creating the context with `AiServiceContext.create(..)` and `AiServices.builder(AiServiceContext)`, and that `AiServiceContext` is internal.

- Fix the sixth-review findings in [task-04-review.md](task-04-review.md#sixth-review-2026-12-16) as decided there:
  - 48: a private `ToolService.syncModelInvoker(..)` next to `asyncModelInvoker`, used by `executeInferenceAndToolsLoop(.., Function)` and `resumeInferenceAndToolsLoop`. The `wrap` fallback stays.
  - 49: drop `ResumeSetup.memoryId`. The resume dispatch helpers pass `setup.invocationContext().chatMemoryId()`.
  - 50: the review's wording for the `resumeAsync` comment.
  - 51: the reprompt test checks the override matching `isAsync` and uses `returns(.., Result::content)`. Add a `resume(assistant, response, isAsync)` helper.

- Fix the seventh-review findings in [task-04-review.md](task-04-review.md#seventh-review-2026-12-16) as decided there:
  - 52: use IntelliJ to rename the Task 04 `ToolServiceContext` parameters and locals named `tools` to `toolServiceContext`. That covers `dispatchToolLoop`, `dispatchToolLoopAsync`, `resumeSetup`, `checkedStreamingResumeSetup`, `requestWithPreparedTools` and `firstResponseRepromptRequest`. In the dispatch helpers, rename `memory` and `invocation` to `chatMemory` and `invocationContext`. Make `setup` the first parameter of `resumeAndProcessResultAsync`.
  - 53: the `AiServiceContext.toolLoopRunner` Javadoc says the field must not be `null`.
  - 54: the `@deprecated` tags say "how reprompts differ". The `Function` overload says "temporary bridge" only once. The `requestWithPreparedTools` Javadoc says that results from older overrides also use the fallback.
  - 55: the `dispatches_once_to_*` tests assert all four counters. Add a `chat(ImmediateAssistant, boolean isAsync)` overload for the immediate-return test.

- Fix the eighth-review findings in [task-04-review.md](task-04-review.md#eighth-review-2026-12-16) as decided there:
  - 56: both deprecated resume methods also accept a suspension already claimed by `startResume`/`startResumeAsync`. If the supplied `messages` have no mark, pass the supplied reply, messages and context through a package-private `ToolLoopContexts` input. The runner skips its claim, memory read, mark check and mark removal, and leaves missing results to the caller on failures other than cancellation (see finding 62). Add the `build()` rules, the Javadoc for both orders and the tutorial sentence. Add blocking and future tests of `startResume` followed by the resume method, and builder tests.
  - 57: the `toolLoopRunner` Javadoc and `tool-approval.md` drop cancellation from what a decorator can change, and say the service's model invoker follows the invocation's cancellation.
  - 58: rename the remaining `invocation`/`memory` parameters in `ToolService` and `ToolAwareRepromptExecutor` with IntelliJ. `invokeResume` builds the chat request before the dispatch.
  - 59: rename `ToolServiceResult.repromptRequest` to `buildRepromptRequest` with IntelliJ and update the Outcome's internals table.
  - 60: `{@code}` for `ToolService` and `ToolServiceResult` in the three Javadoc spots.
  - 61: `CountingToolService.dispatchCounts()` for the counter assertions.

- Apply the [ninth-review decisions](task-04-review.md#ninth-review-2026-12-16).
  - 62 (a). Document that the runner stores missing results after reporting cancellation of an asynchronous resume. Cancel during the approved tool and verify one recorded result per call.
  - 63. Leave import ordering to Spotless.
  - 64. Rename the reprompt helper to `withoutBridgeInputs`, validate the claimed reply and messages in the same order as the record, and use the shared bridge error template.
  - 65. Check the original failure in both profiles with one `satisfies` assertion.

## Affected areas

`DefaultAiServices`, `AiServiceContext`, `ToolService`, `ToolServiceResult`, `ToolAwareRepromptExecutor`, the two streaming call sites, `ToolApprovalMarker`, `ToolLoopContexts`, `DefaultToolLoopRunner`, `ToolLoopRequest`, `ToolLoopResult`, `CanceledRunCleanup`, `ToolSearchService`, `AiServiceToolLoopDispatchTest`, `AiServiceToolLoopExecutionTest`, the loop tests (`ToolLoopRequestTest`, `ToolLoopResultTest`, `ToolLoopResumeTest`, `ToolLoopRunnerTest`, `ToolLoopCancellationTest`, `ToolLoopPolicyTest`), `AiServiceToolCompensationTest`, `OutputGuardrailChatRequestTest`, `AiServicesAsyncTest`, `ToolAwareRepromptExecutorTest`, approval tests, `FrameworkToolLoopTest`, `FrameworkWholeLoopDelegationTest`, `ImmediateReturnWithReplacedToolServiceTest`, and `docs/docs/tutorials/tool-approval.md`.

## Done when

- [x] Ordinary, resumed, and reprompt invocations pass their baseline tests through the shared driver.
- [x] Blocking and asynchronous callers retain their respective hook, threading, and exception behavior.
- [x] The Task 01 baseline suites and `AiServiceRoundTripLimitTest` pass for blocking and future, and the old blocking and future loops are gone.
- [x] The runner takes prepared tools only through the explicit internal request field, never by checking a resolver's class, and loop tests cover it ([review](task-04-review.md), finding 1).
- [x] All six `ToolService` dispatch methods run with the tools of the context they receive, including resume, and tests cover a resume override that adds a tool ([review](task-04-review.md), finding 2).
- [x] The `build()`-time config snapshot is documented and pinned by a test ([review](task-04-review.md), finding 4).
- [x] Review findings 3 and 5–14 are fixed as decided in [the review](task-04-review.md).
- [x] Second-review findings 15–25 are addressed as decided in [the review](task-04-review.md#second-review-2026-12-16), including the Task 05 follow-ups and the Task 04 outcome notes.
- [x] Third-review findings are addressed as decided in [the review](task-04-review.md#third-review-2026-12-16).
- [x] No public code or docs from #7218 reference Quarkus LangChain4j #3162.
- [x] Fourth-review findings are addressed as decided in [the review](task-04-review.md#fourth-review-2026-12-16).
- [x] Fifth-review findings are addressed as decided in [the review](task-04-review.md#fifth-review-2026-12-16).
- [x] Sixth-review findings are addressed as decided in [the review](task-04-review.md#sixth-review-2026-12-16).
- [x] Seventh-review findings are addressed as decided in [the review](task-04-review.md#seventh-review-2026-12-16).
- [x] Eighth-review findings are addressed as decided in [the review](task-04-review.md#eighth-review-2026-12-16), including a framework resume through `startResume` followed by the deprecated resume methods.
- [x] The [ninth-review decisions](task-04-review.md#ninth-review-2026-12-16) are applied. Canceling during the approved transfer preserves both tool results exactly once.

## Session rules

- Before starting, run the routine in [Before each task and step](PLAN.md#before-each-task-and-step).
- Leave all work uncommitted for the user's review. No PR. Raise any conflict with a recorded decision instead of changing it.
- [Run Spotless on new files only](PLAN.md#spotless-on-new-files-only).

[Return to the task plan](PLAN.md)
