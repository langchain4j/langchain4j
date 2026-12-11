# Issue #7218 — One tool-loop driver for AI Services

## Mission

Consolidate the blocking, `CompletableFuture`, `TokenStream`, and `Flow.Publisher` tool loops into one asynchronous driver in `dev.langchain4j.service.tool`. Include approval resume and tool-aware output-guardrail reprompts. Preserve the supported public API and existing observable behavior except for the two round-limit corrections below. [Issue #7218](https://github.com/langchain4j/langchain4j/issues/7218)

Quarkus LangChain4j is an intended consumer. Its generated AI Services should be able to delegate the entire tool loop to this same driver, keeping build-time metadata, CDI wiring, and generated tool invokers in the extension. The downstream guardrail migration is related work. [Quarkus LangChain4j #3162](https://github.com/quarkiverse/quarkus-langchain4j/issues/3162)

## Before each task

Before starting any task below, rebase the feature branch onto the latest `main` from `langchain4j/langchain4j`. Begin the task once the rebase completes.

```sh
git switch gh-7218-tool-loop-driver
git fetch upstream main
git rebase upstream/main
```

## Task plan

- [x] [01 · Establish the behavior baseline](task-01-establish-baseline.md)
- [x] [02 · Correct and test round-limit behavior](task-02-correct-round-limits.md)
- [ ] [03 · Build the shared asynchronous driver](task-03-build-shared-driver.md)
- [ ] [04 · Migrate blocking and future invocations](task-04-migrate-blocking-and-future.md)
- [ ] [05 · Migrate TokenStream and publisher adapters](task-05-migrate-streaming-adapters.md)
- [ ] [06 · Remove obsolete internals and verify compatibility](task-06-verify-and-document.md)

Start with the behavior baseline. Carry the boundary tests through the refactor. Both adapter migrations use the shared driver, and final verification covers all four styles. Mark each task complete after checking its criteria and recording the evidence under Outcomes.

Keep the plan and task updates on the single feature branch `gh-7218-tool-loop-driver` alongside the implementation. When the PR is ready to merge, remove `.plans/gh-7218-tool-loop-driver/` from the branch in a cleanup commit, following the workflow used for [PR #7202](https://github.com/langchain4j/langchain4j/pull/7202).

## Agreed decisions

| Area | Implementation contract |
|---|---|
| Single entry and exit point | Everything the driver needs arrives through its entry point's input, and everything it produces leaves through its result. The driver does not read settings that may or may not be set elsewhere (`ToolService` or `AiServiceContext` fields). Service-level settings such as limits, handlers, executors, policy, and listeners travel in the same input. Core's own AI Services build that input the same way a framework does. The input is a single object, not a long parameter list: a sealed interface with a nested `Builder` and `toBuilder()`, implemented by a package-private record, so fields can be added later. It references two types (decided 2026-12-11; names to be decided). **Service-level settings** are built and validated once per AI service, then shared because they are immutable. They hold the round limit, checks, error handlers, unknown-tool strategy, compensation flag, tool executor, execution callbacks, call policy and approver, listener registrar, and guardrail service. The **per-invocation request** is built for every call, with the settings required up front (`builder(settings)`). It holds the invocation context, tools (`ToolServiceContext`), messages, chat memory, first response, model invoker, cancellation, and method key. `build()` checks required fields and resolves every default, so the driver never sees an unset value. Service-level instances are not reused through `toBuilder()`, and builders are not shared between invocations: a shared builder races between concurrent calls and can carry one invocation's memory into the next. The result follows the same pattern. Whether it reuses or replaces `ToolServiceResult` is decided in Task 03. |
| Round ownership | The driver owns registration before dispatch, deduplication by tool-call position, completion, cancellation, and compensation. A streaming adapter requests an eager start through an internal handle. The driver can settle the round even if the complete model response never arrives. |
| Execution | The driver selects policy, tool execution, and memory operations once per invocation. The adapter supplies the model invoker, including for reprompts. Preserve each style’s existing hooks, threads, context, and exception behavior. TokenStream uses asynchronous policy decisions and synchronous memory. |
| Events | Adapters deliver model-stream events directly. The driver reports events arising from round execution. Adapters deliver those notifications through their existing callbacks or publisher. A publisher subscriber may see an announcement and cancel before the tool starts. |
| Round counting | Each response containing one or more tool calls consumes one round. A final text answer consumes none. Blocking and future invocations will now accept that answer after exactly the allowed number of rounds. |
| Eager starts at the limit | Decline each eager start belonging to a round beyond the budget. Preserve announcement delivery and report the existing limit error when the full response arrives. All otherwise-eligible positions in the last permitted round may start. |

## Shared context

The planning baseline was `1d11759a0`. Task 01 rebased onto `1e3a57117`, Task 02 onto `3c96e3370`. The prerequisite guardrail PR merged, and its round type on this baseline is `ToolExecutionRound`. The documented limit counts model responses containing tool calls. Tasks 02 and 06 cover the two approved behavior changes in this PR. [Guardrail PR #7202](https://github.com/langchain4j/langchain4j/pull/7202) · [Round-limit Javadoc](../../langchain4j/src/main/java/dev/langchain4j/service/AiServices.java)

## Discussion and scope

Task 01 must establish whether an existing entry point can serve an external framework. If Quarkus needs an additional API or SPI, discuss its shape, visibility, and compatibility commitment before implementing it. Round lifecycle ownership stays private to the driver. Use the downstream investigation as a starting point and verify it against current source. [Quarkus integration notes](https://github.com/quarkiverse/quarkus-langchain4j/issues/3162#issuecomment-7041587374)

If characterization uncovers another observable difference, record the reproducing scenario and discuss it before changing the behavior. Handling truncated tool calls and the async cancellation bug remain separate work. [Issue #7169](https://github.com/langchain4j/langchain4j/issues/7169) · [Issue #6711](https://github.com/langchain4j/langchain4j/issues/6711)

## Outcomes

Record each completed task’s result and verification evidence here.

### Task 01 · Behavior baseline (complete)

Rebased onto `1e3a57117`. None of the new upstream commits touch `langchain4j/`.

#### How Quarkus uses the loop today

The investigation notes are out of date. Quarkus LangChain4j `befca76ae` (#3367, merged 2026-12-11, LangChain4j 1.25.0) deleted its own loop. It already delegates the whole loop through two `@Internal` entry points:

| Quarkus return type | Entry point it calls | What Quarkus still does itself |
|---|---|---|
| Blocking (`String`, POJO, `Result<T>`) | `ToolService.executeInferenceAndToolsLoop(.., Function<ChatRequest, ChatResponse>)` | Calls the model for the first response. Checks `maxToolCallsPerResponse` inside its invoker. Runs output guardrails with a plain `ChatExecutor` after the loop. Throws `UnsupportedFeatureException` on a suspension. Resolves the immediate-return value. |
| `TokenStream` | `new AiServiceTokenStream(AiServiceTokenStreamParameters)` | Wraps the model in `ToolExecutionDispatchingStreamingChatModel` (below). |
| `Multi`, `Flow.Publisher` | `AiServiceTokenStream`, inside `TokenStreamMulti` | Same wrapper. Applies output guardrails and retries on the `Multi`. Cancels through an `AtomicBoolean` and `CancellableToolExecutor`. |

Quarkus does not use core's `CompletableFuture` loop or `AiServiceStreamingEventPublisher`.

The streaming wrapper depends on these core behaviors:

- **Thread.** Without a tool executor, core runs the tools and makes the next model call on the thread that delivers `onCompleteResponse`. The wrapper picks that thread: it stays on the event loop, or moves to a worker or virtual thread.
- **Eager starts.** Some models never report calls through `onCompleteToolCall`. The wrapper reports those calls itself.
- **Over-budget eager starts.** The wrapper stops reporting calls once the history since the last user message holds `maxToolCallingRoundTrips` tool responses. Its Javadoc names the upstream defect: tools start before the limit check. Correction 2 makes that workaround unnecessary.
- **`maxToolCallsPerResponse`.** With a per-response call limit set, the wrapper turns eager starts off. It rejects the response in `onCompleteResponse` before core sees it. Core has no hook for this check.

Tool guardrails remain the Quarkus wrapper `ToolGuardrailsWrapper` (#3162). Tool approval is unsupported. `langchain4j-cdi` calls none of these entry points.

Evidence is in `FrameworkWholeLoopDelegationTest` (`dev.langchain4j.service.tool.framework`, public API only). It drives the blocking entry point with a framework invoker and tools that exist only in the `ToolServiceContext`. It also drives `AiServiceTokenStream` with a framework model that delivers the complete response on its own thread. The test checks that the tool runs once, the follow-up request carries the result, memory holds the four expected messages, and the tool and the next model call run on the framework's thread.

#### Decisions needed before Task 03

1. **Entry points Quarkus calls.** `executeInferenceAndToolsLoop(.., Function)` and `AiServiceTokenStream(AiServiceTokenStreamParameters)` are `@Internal`, but a released Quarkus calls them. **Decided (2026-12-11):** the driver gets a new framework entry point, and Quarkus moves to it as part of [#3162](https://github.com/quarkiverse/quarkus-langchain4j/issues/3162). Its shape, visibility, and compatibility commitment are still to be agreed.
   - **Temporary adapters (decided 2026-12-11):** the members Quarkus calls today keep working as thin adapters over the driver for one release, so Quarkus can upgrade before it migrates. Each one is `@Deprecated(since = "1.26.0", forRemoval = true)`. Its Javadoc states that it is a temporary bridge for frameworks that call the tool loop directly, links the new entry point, and says it will be removed once frameworks have moved to it, linking #3162 rather than a release. Remove them after #3162 merges.
   - **Scope:** only members that exist just for Quarkus. `ToolService.executeInferenceAndToolsLoop(.., Function)` is temporary as a whole. `AiServiceTokenStream` and its constructor stay, since core builds every `TokenStream` with them. Only the `AiServiceTokenStreamParameters` setters that core no longer needs are deprecated, likely `toolExecutor` and the two error-handler setters. Task 06 confirms the list.
2. **Per-response eligibility hook.** Should the driver accept a check that rejects a response before any of its calls start? Quarkus `maxToolCallsPerResponse` needs this today. Without it, Quarkus keeps turning eager starts off when the limit is set.
   - **Decided (2026-12-11):** a generic hook made of **ordered checks**, not an interceptor chain. The driver asks each check at two fixed points: a call announced while the response streams (start it now, or wait for the complete response), and the complete response (go ahead, or fail the invocation). The driver enforces the answers and keeps the round lifecycle (eager starts, cancellation, compensation) private. Checks run in registration order. One "wait" holds the call back, and the first failure ends the invocation through the normal failure path. Checks run before a tool call policy. They are synchronous and must not block. The built-in round limit is implemented as a check (correction 2). Quarkus `maxToolCallsPerResponse` becomes a check too.
   - **Decided:** the hook is `@Experimental`.
   - **Decided, type rules (these would apply to any hook design):** the check is a plain interface, and any method added later must be `default`. Inputs are sealed interfaces with a nested `Builder` and `toBuilder()`, implemented by package-private records. Framework tests use the builders. Verdicts are sealed interfaces obtained only through static factories, not records or enums.
   - **Decided, registration:** checks are passed to the framework entry point per invocation, not stored on `ToolService` and not exposed on the `AiServices` builder (a builder method can be added later). The built-in round limit always runs first, and frameworks cannot remove it. Framework checks run after it, in the order given.
   - **Decided, no verdict context:** failure data travels in the exception passed to `fail(..)`, per-invocation state in `InvocationContext`, and the reason a call was held back only in DEBUG logs. Verdict factories can be added later without breaking anything.
3. **Output-guardrail reprompts.** The Quarkus blocking path reprompts through a plain `ChatExecutor`. A reprompt that requests a tool does not go through the loop there. Is the tool-aware reprompt executor in scope as a framework entry point? It is package-private today. Or does it stay a Quarkus follow-up?
   - **Decided (2026-12-11):** the driver does not own AI Service output guardrails, the method-level guardrails that check the model's final answer. Core's AI Services and Quarkus keep running them. When a reprompt's answer requests tools, the caller runs them through the driver's one entry point: core through `ToolAwareRepromptExecutor`, Quarkus through its own reprompt executor. That fixes the Quarkus bug without new API. Tool output guardrails (#7065) stay inside the round, which the driver owns.
   - **Decided, reprompt budget:** each reprompt's tool loop keeps its own fresh `maxToolCallingRoundTrips` budget, as today. One budget for the whole AI Service call would be an unapproved behavior change. A late reprompt could fail with a round-limit error instead of a guardrail error, and the budget would have to cross the guardrail boundary. Task 06 documents the per-loop budget in the Javadoc and in the PR body. If a per-call budget is wanted, open a separate issue.

#### Entry paths and coverage

| Path | Loop code | Main existing coverage | Gaps |
|---|---|---|---|
| Blocking | `ToolService.toolsLoop` | `AiServicesWithToolsIT` (round limit needs `OPENAI_API_KEY`), the four-style suites below, `FrameworkToolContextCompensationTest` | The round limit had no unit test. `AiServiceRoundTripLimitTest` adds one. |
| `CompletableFuture` | `ToolService.AsyncToolLoop` | `AiServicesAsyncTest` (limit with `max=2`), four-style suites | None found |
| `TokenStream` | `AiServiceStreamingResponseHandler` | `AiServiceTokenStreamTest`, `AiServiceTokenStreamCompleteResponseProcessingExecutorTest`, `StreamingToolResultCorrelationTest`, `AiServiceToolCallMemoryTest` | The no-executor thread test only asserted "not the executor thread". `FrameworkWholeLoopDelegationTest` pins the delivering thread. |
| `Flow.Publisher` | `AiServiceStreamingEventPublisher.Loop` | `AiServiceStreamingPublisherTest`, `StreamingPublisherToolResultCorrelationTest` | None found |
| Approval resume, all styles | `resumeInferenceAndToolsLoop[Async]`, `AiServiceStreamingResponseHandler.resume`, publisher resume | `tool/policy/*` through `ToolApprovalHarness` (all four styles), including `ToolApprovalToolLoopTest` limits | None found |
| Output-guardrail reprompt | `ToolAwareRepromptExecutor.wrap` / `wrapAsync` | `OutputGuardrailChatRequestTest`, `OutputGuardrailWithoutChatMemoryTest` (all four styles), `ToolAwareRepromptExecutorTest` (cancellation) | Each reprompt loop has a fresh `maxToolCallingRoundTrips` budget. `OutputGuardrailChatRequestTest.each_reprompt_should_get_its_own_tool_calling_round_trip_budget` now covers it in all four styles. |

Four-style suites by concern:

- **Compensation:** `AiServiceToolCompensationTest`; also `ToolGuardrailCompensationTest` (blocking and future only).
- **Callback failures:** `ToolCallbackFailureTest`.
- **Cancellation before a tool starts:** `ToolCancellationBeforeStartTest` (no blocking).
- **Rewritten results:** `ToolExecutionResultReplacedTest`.
- **Non-blocking guardrails:** `ToolGuardrailNonBlockingExecutionTest`.
- **Error handlers:** `AiServicesWithToolErrorHandlerTest` (blocking and future).
- **Events:** `AiServiceInvocationEventsTest`.
- **Context:** `AiServicesContextPropagationTest`.

#### Round-limit baseline

A throwaway probe confirmed the following with `max=1` (`max=0` for the last row). `AiServiceRoundTripLimitTest` keeps only the behavior that both corrections preserve: a second tool round fails with the same message in all four styles. The model is called twice, and memory keeps only the answered round.

| Scenario | Blocking | Future | TokenStream | Publisher | Changed by |
|---|---|---|---|---|---|
| Tool, then text | fails | fails | succeeds | succeeds | Correction 1 |
| Text only, `max=0` | fails | fails | succeeds | succeeds | Correction 1. Today, `max=0` breaks every blocking and future invocation, including ones without tools. |
| Tool, then tool (eager start) | 2nd tool not run | 2nd tool not run | not run by default; runs with a tool executor | **2nd tool runs**, then the error | Correction 2 |

#### Other differences (preserved unless decided otherwise)

- **Where each style counts.** Blocking and future count every response. The streaming styles count only responses with tool calls. A resume counts its resumed round. Each invocation and each resume gets its own budget (`ToolApprovalToolLoopTest`). The publisher's resume decrements without checking. That matters only if the limit is `0` when an invocation resumes.
- **Eager starts.** The publisher starts announced calls eagerly by default. `TokenStream` does so only with a tool executor. Neither starts calls eagerly when a tool call policy is set.
- **Tool executor contract.** Future and publisher need `ToolExecutor.executeAsync`; the default fails with `AsyncNotSupportedException`. Blocking and `TokenStream` use `execute`.
- **Announced but missing call.** A streaming response that announces a call the final response lacks fails with `IllegalStateException` ("announced a tool call at position"). That call may already have run. Covered in both streaming suites.

### Task 02 · Round-limit corrections (complete)

Rebased onto `3c96e3370` (#7526, `TokenStream.cancel()` and tool loop fixes). It changes the streaming adapters' cancellation, not how they count rounds.

#### Changes

- **Correction 1 (`ToolService`).** The blocking loop and the future loop check the limit only for a response that requests tools, as both streaming styles already did. A final text answer after the last allowed round completes the invocation. With `maxToolCallingRoundTrips(0)`, an invocation answered without tools succeeds.
- **Correction 2 (`AiServiceStreamingResponseHandler`, `AiServiceStreamingEventPublisher`).** A call announced in a round over the limit does not start. The publisher still emits its `CompleteToolCallEvent`. Both styles report the existing limit error when the complete response is processed. Eligibility is read once per round (the publisher captures it when the round starts; the `TokenStream` handler is one round), so every announced call of the last allowed round can start.

#### Evidence

`AiServiceRoundTripLimitTest` (20 tests). Against the unchanged code, 9 failed, all as predicted:

| Test | Styles that failed before |
|---|---|
| `a_text_answer_after_the_last_allowed_tool_round_completes_the_invocation` | Blocking, future |
| `a_text_answer_consumes_no_round` (`max=0`) | Blocking, future |
| `a_response_with_two_tool_calls_consumes_one_round` | Blocking, future |
| `a_tool_round_over_the_limit_fails_the_invocation_and_keeps_only_the_answered_round_in_memory` (now also asserts that the second call never runs) | Publisher |
| `a_tool_announced_in_a_round_over_the_limit_never_starts` (eager starts on a test-controlled executor, complete response withheld) | `TokenStream`, publisher |
| `every_tool_announced_in_the_last_allowed_round_starts_before_the_response_completes` | None: it guards against a per-call budget |

After the corrections, all 20 pass (6 repeated runs), and the whole `langchain4j` module passes (4111 tests, 19 skipped).

#### Commits and docs

- `ee21725fd` holds correction 1 and its tests (16 tests pass on that commit alone). `9a5874507` holds correction 2, its tests, and the docs.
- **Decided (2026-12-11):** the docs state that a streamed round over the limit starts no tool. That is in the `maxToolCallingRoundTrips` Javadoc, `tools.md` (Executing Tools Concurrently), and `non-blocking.md` (Event ordering). Task 06 still documents the per-loop reprompt budget.

