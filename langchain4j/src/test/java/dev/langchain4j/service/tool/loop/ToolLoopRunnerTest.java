package dev.langchain4j.service.tool.loop;

import static dev.langchain4j.agent.tool.ReturnBehavior.IMMEDIATE;
import static dev.langchain4j.agent.tool.ReturnBehavior.IMMEDIATE_IF_LAST;
import static dev.langchain4j.agent.tool.ReturnBehavior.TO_LLM;
import static dev.langchain4j.service.tool.loop.ScriptedModel.ANSWER;
import static dev.langchain4j.service.tool.loop.ScriptedModel.FIRST;
import static dev.langchain4j.service.tool.loop.ScriptedModel.USER;
import static dev.langchain4j.service.tool.loop.ScriptedModel.WEATHER;
import static dev.langchain4j.service.tool.loop.ScriptedModel.createMemoryWithUserMessage;
import static dev.langchain4j.service.tool.loop.ScriptedModel.responseWithToolCalls;
import static dev.langchain4j.service.tool.loop.ScriptedModel.scriptedTool;
import static dev.langchain4j.service.tool.loop.ScriptedModel.toolCall;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.guardrail.ToolOutputGuardrailResult;
import dev.langchain4j.internal.CurrentInvocation;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.request.ChatRequestParameters;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.output.TokenUsage;
import dev.langchain4j.observability.api.AiServiceListenerRegistrar;
import dev.langchain4j.observability.api.listener.AiServiceRequestIssuedListener;
import dev.langchain4j.observability.api.listener.AiServiceResponseReceivedListener;
import dev.langchain4j.observability.api.listener.ToolExecutedEventListener;
import dev.langchain4j.service.IllegalConfigurationException;
import dev.langchain4j.service.tool.BeforeToolExecution;
import dev.langchain4j.service.tool.ToolExecution;
import dev.langchain4j.service.tool.ToolProviderRequest;
import dev.langchain4j.service.tool.ToolProviderResult;
import dev.langchain4j.service.tool.ToolService;
import dev.langchain4j.service.tool.ToolServiceContext;
import dev.langchain4j.service.tool.policy.ToolCallPolicy;
import dev.langchain4j.service.tool.search.ToolSearchRequest;
import dev.langchain4j.service.tool.search.ToolSearchResult;
import dev.langchain4j.service.tool.search.ToolSearchService;
import dev.langchain4j.service.tool.search.ToolSearchStrategy;
import dev.langchain4j.service.tool.search.simple.SimpleToolSearchStrategy;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.Parameter;
import org.junit.jupiter.params.ParameterizedClass;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

@ParameterizedClass
@MethodSource("dev.langchain4j.service.tool.loop.ScriptedModel#executionProfiles")
@Timeout(value = 15, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class ToolLoopRunnerTest {

    @Parameter
    ToolLoopExecutionProfile profile;

    private final ToolLoopRunner runner = ToolLoopRunner.instance();
    private final ToolLoopConfig defaults = ToolLoopConfig.builder().build();
    private final ChatResponse first = responseWithToolCalls(toolCall("1", "weather"));
    private final ChatResponse second = responseWithToolCalls(toolCall("2", "weather"));

    @Test
    void resolves_once_in_scope_before_the_first_call_and_collects_the_whole_conversation() {
        var model = new ScriptedModel(first, second, ANSWER);
        var caller = Thread.currentThread();
        var resolutions = new AtomicInteger();
        var request = model.requestBuilder(defaults, profile)
                .staticToolResolver(() -> {
                    assertThat(Thread.currentThread()).isSameAs(caller);
                    assertThat(CurrentInvocation.invocationId()).isEqualTo(model.invocation.invocationId());
                    assertThat(model.requests).isEmpty();
                    resolutions.incrementAndGet();
                    return List.of(WEATHER);
                })
                .build();

        var result = (ToolLoopResult.Completed) runner.run(request).join();

        assertThat(resolutions).hasValue(1);
        assertThat(model.requests)
                .hasSize(3)
                .allSatisfy(requestSent ->
                        assertThat(requestSent.toolSpecifications()).containsExactly(WEATHER.toolSpecification()));
        assertThat(result)
                .returns(ANSWER, ToolLoopResult.Completed::finalResponse)
                .returns(List.of(first, second), ToolLoopResult::intermediateResponses)
                .returns(Optional.of(model.requests.get(2)), ToolLoopResult::lastChatRequest)
                .returns(Optional.of(new TokenUsage(8, 11)), ToolLoopResult::aggregateTokenUsage)
                .extracting(ToolLoopResult.Completed::aggregateResponse)
                .returns(ANSWER.aiMessage(), ChatResponse::aiMessage)
                .returns(new TokenUsage(8, 11), ChatResponse::tokenUsage);
        assertThat(result.toolExecutions())
                .extracting(execution -> execution.request().id())
                .containsExactly("1", "2");
        assertThat(result.messages())
                .startsWith(model.requests.get(2).messages().toArray(ChatMessage[]::new))
                .endsWith(ANSWER.aiMessage())
                .hasSize(6)
                .filteredOn(ToolExecutionResultMessage.class::isInstance)
                .map(ToolExecutionResultMessage.class::cast)
                .extracting(ToolExecutionResultMessage::id)
                .containsExactly("1", "2");
    }

    @Test
    void completion_keeps_the_whole_turn_in_chat_memory_in_call_order() {
        var memory = createMemoryWithUserMessage();
        var response = responseWithToolCalls(toolCall("1", "weather"), toolCall("2", "weather"));
        var model = new ScriptedModel(response, ANSWER);
        var request = model.requestBuilder(defaults, profile).chatMemory(memory).build();

        var result = (ToolLoopResult.Completed) runner.run(request).join();

        var firstResult = ToolExecutionResultMessage.builder()
                .id("1")
                .toolName("weather")
                .text("rain")
                .isError(false)
                .build();
        var secondResult = firstResult.toBuilder().id("2").build();
        assertThat(result.messages()).isEmpty();
        assertThat(model.requests.get(1).messages())
                .containsExactly(USER, response.aiMessage(), firstResult, secondResult);
        assertThat(memory.messages())
                .containsExactly(USER, response.aiMessage(), firstResult, secondResult, ANSWER.aiMessage());
    }

    @Test
    void a_run_without_tools_uses_the_empty_context_and_completes_in_one_call() {
        var model = new ScriptedModel(ANSWER);
        var request = model.requestBuilder(defaults, profile)
                .staticToolResolver(List::of)
                .build();

        var result = (ToolLoopResult.Completed) runner.run(request).join();

        assertThat(model.requests).containsExactly(FIRST);
        assertThat(result)
                .returns(ANSWER, ToolLoopResult.Completed::finalResponse)
                .returns(List.of(USER, ANSWER.aiMessage()), ToolLoopResult.Completed::messages)
                .returns(List.of(), ToolLoopResult::toolExecutions);
        assertThat(RunnerResult.initialToolsOf(result).map(InitialTools::context))
                .containsSame(ToolServiceContext.Empty.INSTANCE);
    }

    @Test
    void search_remains_available_without_static_tools_or_providers() {
        var search = new SimpleToolSearchStrategy();
        var config = defaults.toBuilder().toolSearchStrategy(search).build();
        var model = new ScriptedModel(ANSWER);
        var request = model.requestBuilder(config, profile)
                .staticToolResolver(List::of)
                .build();

        runner.run(request).join();

        assertThat(model.requests)
                .singleElement()
                .returns(search.getToolSearchTools(model.invocation), ChatRequest::toolSpecifications);
    }

    @Test
    void a_dynamic_provider_can_supply_the_only_tool() {
        var model = new ScriptedModel(first, ANSWER);
        var request = model.requestBuilder(defaults, profile)
                .staticToolResolver(List::of)
                .dynamicToolProviders(List.of(input -> new ToolProviderResult(List.of(WEATHER))))
                .build();

        var result = runner.run(request).join();

        assertThat(model.requests.get(0).toolSpecifications()).containsExactly(WEATHER.toolSpecification());
        assertThat(result.toolExecutions()).singleElement().returns("rain", ToolExecution::result);
    }

    @Test
    void a_resolution_failure_fails_the_future_before_the_model_call() {
        var model = new ScriptedModel();
        var failure = new IllegalArgumentException("resolution failed");
        var request = model.requestBuilder(defaults, profile)
                .staticToolResolver(() -> {
                    throw failure;
                })
                .build();

        var result = runner.run(request);

        assertThatThrownBy(result::join).cause().isSameAs(failure);
        assertThat(model.requests).isEmpty();
    }

    @Test
    void rejects_a_resolved_tool_requiring_approval_before_the_first_request() {
        var model = new ScriptedModel();
        var restricted = WEATHER.toBuilder().requiresApproval(true).build();
        var request = model.requestBuilder(defaults, profile)
                .staticToolResolver(() -> List.of(restricted))
                .build();

        assertThatThrownBy(() -> runner.run(request).join())
                .cause()
                .isInstanceOf(IllegalConfigurationException.class)
                .hasMessageContaining("'weather' requires approval");
        assertThat(model.requests).isEmpty();
    }

    @Test
    void a_reprompt_can_supply_the_first_response_without_a_model_call_or_duplicate_events() {
        var model = new ScriptedModel();
        var registrar = AiServiceListenerRegistrar.newInstance();
        var responses = new ArrayList<ChatResponse>();
        registrar.register((AiServiceResponseReceivedListener) event -> responses.add(event.response()));
        var config = defaults.toBuilder().eventListenerRegistrar(registrar).build();
        var request = model.requestBuilder(config, profile)
                .firstRequest(null)
                .firstResponse(first)
                .messages(List.of(USER))
                .staticToolResolver(() ->
                        List.of(WEATHER.toBuilder().returnBehavior(IMMEDIATE).build()))
                .build();

        var result = (ToolLoopResult.ReturnedImmediately) runner.run(request).join();

        assertThat(result)
                .returns(first, ToolLoopResult.ReturnedImmediately::finalResponse)
                .returns(Optional.empty(), ToolLoopResult::lastChatRequest);
        assertThat(model.requests).isEmpty();
        assertThat(responses).isEmpty();
    }

    @Test
    void a_dynamic_tool_returns_the_last_round_immediately_and_preserves_initial_tools() {
        var last = responseWithToolCalls(toolCall("2", "weather"), toolCall("3", "finish"));
        var model = new ScriptedModel(first, last);
        var finish = scriptedTool("finish", (call, id) -> "done").toBuilder()
                .returnBehavior(IMMEDIATE_IF_LAST)
                .build();
        var memory = createMemoryWithUserMessage();
        var refreshes = new ArrayList<ToolProviderRequest>();
        var notifications = new ArrayList<ChatResponse>();
        var request = model.requestBuilder(defaults, profile)
                .chatMemory(memory)
                .dynamicToolProviders(List.of(input -> {
                    refreshes.add(input);
                    return new ToolProviderResult((input.messages().size() > 1) ? List.of(finish) : List.of());
                }))
                .observer(new ToolLoopObserver() {
                    @Override
                    public void onIntermediateResponse(ChatResponse response) {
                        notifications.add(response);
                    }
                })
                .build();

        var result = (ToolLoopResult.ReturnedImmediately) runner.run(request).join();

        assertThat(refreshes)
                .extracting(ToolProviderRequest::messages)
                .containsExactly(
                        model.requests.get(0).messages(), model.requests.get(1).messages());
        assertThat(model.requests)
                .extracting(ChatRequest::toolSpecifications)
                .containsExactly(
                        List.of(WEATHER.toolSpecification()),
                        List.of(WEATHER.toolSpecification(), finish.toolSpecification()));
        assertThat(result.finalResponse()).isSameAs(last);
        assertThat(notifications).containsExactly(first, last);
        assertThat(result.intermediateResponses()).containsExactly(first);
        var usage = new TokenUsage(4, 6);
        assertThat(result)
                .returns(Optional.of(usage), ToolLoopResult::aggregateTokenUsage)
                .returns(IMMEDIATE_IF_LAST, run -> run.returnBehavior("finish"))
                .returns(TO_LLM, run -> run.returnBehavior("unknown"))
                .extracting(ToolLoopResult.ReturnedImmediately::aggregateResponse)
                .returns(last.aiMessage(), ChatResponse::aiMessage)
                .returns(usage, ChatResponse::tokenUsage);
        assertThat(result.toolExecutions())
                .hasSize(3)
                .endsWith(result.lastRoundToolExecutions().toArray(ToolExecution[]::new));
        assertThat(result.lastRoundToolExecutions())
                .extracting(ToolExecution::result)
                .containsExactly("rain", "done");
        assertThat(RunnerResult.initialToolsOf(result.toBuilder().build()))
                .containsSame(RunnerResult.initialToolsOf(result).orElseThrow());
        assertThat(RunnerResult.initialToolsOf(result).orElseThrow().context().tools())
                .containsOnlyKeys("weather");
        assertThat(memory.messages())
                .hasSize(6)
                .startsWith(USER, first.aiMessage())
                .last()
                .isInstanceOfSatisfying(
                        ToolExecutionResultMessage.class,
                        message -> assertThat(message.text()).isEqualTo("done"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void only_an_explicit_model_message_replaces_the_last_user_message_across_rounds(boolean override) {
        var previous = UserMessage.from("Earlier");
        var augmented = UserMessage.from("Weather? [forecast]");
        var memory = MessageWindowChatMemory.withMaxMessages(12);
        memory.add(previous, ANSWER.aiMessage(), USER);
        var model = new ScriptedModel(first, second, ANSWER);
        var request = model.requestBuilder(defaults, profile)
                .firstRequest(ChatRequest.builder()
                        .messages(previous, ANSWER.aiMessage(), augmented)
                        .build())
                .chatMemory(memory)
                .userMessageForModel(override ? augmented : null)
                .build();

        var result = (ToolLoopResult.Completed) runner.run(request).join();

        assertThat(result.messages()).isEmpty();
        assertThat(model.requests)
                .allSatisfy(input -> assertThat(input.messages()).startsWith(previous, ANSWER.aiMessage()))
                .extracting(input -> UserMessage.findLast(input.messages()).orElseThrow())
                .containsExactly(augmented, override ? augmented : USER, override ? augmented : USER);
        assertThat(memory.messages())
                .hasSize(8)
                .startsWith(previous, ANSWER.aiMessage(), USER, first.aiMessage())
                .doesNotContain(augmented)
                .endsWith(ANSWER.aiMessage());
    }

    @Test
    void applies_tool_precedence_and_parameter_defaults_before_transforming_each_request() {
        var model = new ScriptedModel(first, second, ANSWER);
        var explicit = ToolSpecification.builder().name("explicit").build();
        var original = FIRST.toBuilder()
                .toolSpecifications(List.of(explicit))
                .temperature(0.4)
                .build();
        var seen = new ArrayList<ChatRequest>();
        var config = defaults.toBuilder()
                .chatRequestTransformer((input, id) -> {
                    assertThat(id).isEqualTo("conversation");
                    assertThat(CurrentInvocation.invocationId()).isEqualTo(model.invocation.invocationId());
                    seen.add(input);
                    return input.toBuilder()
                            .modelName("model-%d".formatted(seen.size()))
                            .build();
                })
                .build();
        var request = model.requestBuilder(config, profile)
                .firstRequest(original)
                .requestParametersAfterTools(ChatRequestParameters.builder()
                        .temperature(0.8)
                        .maxOutputTokens(42)
                        .build())
                .build();

        var result = runner.run(request).join();

        assertThat(seen)
                .extracting(ChatRequest::toolSpecifications)
                .containsExactly(
                        List.of(explicit), List.of(WEATHER.toolSpecification()), List.of(WEATHER.toolSpecification()));
        assertThat(seen).extracting(ChatRequest::maxOutputTokens).containsExactly(null, 42, 42);
        assertThat(model.requests)
                .allSatisfy(input -> assertThat(input.temperature()).isEqualTo(0.4))
                .extracting(ChatRequest::modelName)
                .containsExactly("model-1", "model-2", "model-3");
        assertThat(result.lastChatRequest()).containsSame(model.requests.get(2));
    }

    @Test
    void a_reprompt_uses_the_initial_tools_with_a_fresh_round_budget_and_its_own_history() {
        var resolutions = new AtomicInteger();
        var config = defaults.toBuilder().maxToolCallingRoundTrips(1).build();
        var model = new ScriptedModel(first, ANSWER, ANSWER);
        var original = model.requestBuilder(config, profile)
                .staticToolResolver(() -> {
                    resolutions.incrementAndGet();
                    return List.of(WEATHER);
                })
                .build();
        var previous = runner.run(original).join();
        var retry = UserMessage.from("Try again");
        var reprompt = original.toBuilder()
                .firstRequest(null)
                .firstResponse(second)
                .messages(List.of(retry))
                .staticToolResolver(null)
                .reusingToolsOf(previous)
                .build();

        var result = (ToolLoopResult.Completed) runner.run(reprompt).join();

        assertThat(resolutions).hasValue(1);
        assertThat(model.requests).hasSize(3);
        assertThat(result.messages())
                .hasSize(4)
                .startsWith(retry, second.aiMessage())
                .endsWith(ANSWER.aiMessage());
        assertThat(result.toolExecutions()).singleElement().returns("rain", ToolExecution::result);
        assertThat(result.intermediateResponses()).containsExactly(second);
    }

    @Test
    void a_reprompt_reuses_initial_dynamic_tools_and_refreshes_them_only_after_execution() {
        var model = new ScriptedModel(first, ANSWER, ANSWER);
        var refreshes = new AtomicInteger();
        var request = model.requestBuilder(defaults, profile)
                .staticToolResolver(List::of)
                .dynamicToolProviders(List.of(input -> {
                    var value = "forecast %s".formatted(refreshes.incrementAndGet());
                    return new ToolProviderResult(List.of(scriptedTool("weather", (call, id) -> value)));
                }))
                .build();
        var previous = runner.run(request).join();
        var reprompt = request.toBuilder()
                .firstRequest(null)
                .firstResponse(second)
                .messages(List.of(UserMessage.from("Try again")))
                .staticToolResolver(null)
                .dynamicToolProviders(List.of())
                .reusingToolsOf(previous)
                .build();

        var result = runner.run(reprompt).join();

        assertThat(refreshes).hasValue(3);
        assertThat(result.toolExecutions()).singleElement().returns("forecast 1", ToolExecution::result);
    }

    @Test
    void a_reprompt_cannot_enable_search_when_reusing_tools_from_a_run_without_search() {
        var model = new ScriptedModel(ANSWER, ANSWER);
        var original = model.requestBuilder(defaults, profile).build();
        var previous = runner.run(original).join();
        var repromptConfig = defaults.toBuilder()
                .toolSearchStrategy(new SimpleToolSearchStrategy())
                .build();
        var reprompt = model.requestBuilder(repromptConfig, profile)
                .firstRequest(null)
                .firstResponse(first)
                .staticToolResolver(null)
                .reusingToolsOf(previous)
                .build();

        var result = runner.run(reprompt).join();

        var tools = List.of(WEATHER.toolSpecification());
        assertThat(result.toolExecutions()).singleElement().returns("rain", ToolExecution::result);
        assertThat(model.requests).extracting(ChatRequest::toolSpecifications).containsExactly(tools, tools);
    }

    @Test
    void prepared_tools_without_a_guardrail_service_accept_a_guarded_tool_added_between_rounds() {
        var model = new ScriptedModel(ANSWER);
        var guarded = scriptedTool("late", (call, id) -> "raw").toBuilder()
                .toolOutputGuardrails(output -> ToolOutputGuardrailResult.success())
                .build();
        var isPrepared = new AtomicBoolean();
        var prepared = new ToolService()
                .createContextForLoop(
                        List.of(WEATHER),
                        List.of(input ->
                                new ToolProviderResult(isPrepared.getAndSet(true) ? List.of(guarded) : List.of())),
                        FIRST.messages(),
                        model.invocation);
        var request = ToolLoopContexts.withPreparedTools(ToolLoopRequest.builder(defaults), prepared, null)
                .invocationContext(model.invocation)
                .executionProfile(profile)
                .modelInvoker(model)
                .messages(FIRST.messages())
                .firstResponse(responseWithToolCalls(toolCall("1", "weather")))
                .build();

        runner.run(request).join();

        assertThat(model.requests)
                .singleElement()
                .returns(
                        List.of(WEATHER.toolSpecification(), guarded.toolSpecification()),
                        ChatRequest::toolSpecifications);
    }

    @Test
    void a_prepared_first_response_keeps_search_executors_and_refreshes_providers_only_for_the_follow_up() {
        var model = new ScriptedModel(ANSWER);
        var searchTool = searchToolSpecification();
        var search = new ToolSearchService(weatherSearchStrategy(searchTool));
        var service = new ToolService();
        service.toolSearchService(search);
        var refreshes = new ArrayList<List<ChatMessage>>();
        var prepared = service.createContextForLoop(
                List.of(WEATHER),
                List.of(input -> {
                    refreshes.add(input.messages());
                    return new ToolProviderResult(List.of());
                }),
                FIRST.messages(),
                model.invocation);
        var config = defaults.toBuilder()
                .toolCallPolicy(ToolCallPolicy.requireApprovalFor("search"))
                .build();
        var request = ToolLoopContexts.withPreparedTools(ToolLoopRequest.builder(config), prepared, search)
                .invocationContext(model.invocation)
                .executionProfile(profile)
                .modelInvoker(model)
                .methodKey("forecast")
                .messages(FIRST.messages())
                .firstResponse(responseWithToolCalls(toolCall("1", "search")))
                .build();

        var result = runner.run(request).join();

        assertThat(request.staticToolResolver()).isEmpty();
        assertThat(result.toolExecutions())
                .singleElement()
                .returns("found", ToolExecution::result)
                .returns(false, ToolExecution::hasFailed);
        assertThat(model.requests).hasSize(1);
        var followUp = model.requests.get(0);
        assertThat(refreshes).containsExactly(FIRST.messages(), followUp.messages());
        assertThat(followUp.toolSpecifications()).containsExactly(searchTool, WEATHER.toolSpecification());
        assertThat(RunnerResult.initialToolsOf(result))
                .flatMap(InitialTools::search)
                .containsSame(search);
    }

    private static ToolSpecification searchToolSpecification() {
        return ToolSpecification.builder().name("search").build();
    }

    private static ToolSearchStrategy weatherSearchStrategy(ToolSpecification search) {
        return new ToolSearchStrategy() {
            @Override
            public List<ToolSpecification> getToolSearchTools(InvocationContext context) {
                return List.of(search);
            }

            @Override
            public ToolSearchResult search(ToolSearchRequest request) {
                assertThat(request.searchableTools()).containsExactly(WEATHER.toolSpecification());
                return new ToolSearchResult(List.of("weather"), "found");
            }
        };
    }

    @ParameterizedTest(name = "search configured on reprompt = {0}")
    @ValueSource(booleans = {true, false})
    void search_exposes_found_tools_on_later_requests_and_a_reprompt_keeps_only_the_search_tool(
            boolean hasSearchStrategy) {
        var search = searchToolSpecification();
        var strategy = weatherSearchStrategy(search);
        var config = defaults.toBuilder()
                .toolSearchStrategy(strategy)
                .toolCallPolicy(ToolCallPolicy.requireApprovalFor("search"))
                .build();
        var model = new ScriptedModel(
                responseWithToolCalls(toolCall("1", "search")),
                second,
                ANSWER,
                responseWithToolCalls(toolCall("3", "search")),
                ANSWER);
        var request =
                model.requestBuilder(config, profile).methodKey("forecast").build();
        var result = runner.run(request).join();
        var repromptConfig = hasSearchStrategy
                ? config
                : config.toBuilder().toolSearchStrategy(null).build();
        var reprompt = model.requestBuilder(repromptConfig, profile)
                .methodKey("forecast")
                .staticToolResolver(null)
                .reusingToolsOf(result)
                .build();

        var reused = runner.run(reprompt).join();

        var discovered = List.of(search, WEATHER.toolSpecification());
        assertThat(model.requests)
                .extracting(ChatRequest::toolSpecifications)
                .containsExactly(List.of(search), discovered, discovered, List.of(search), discovered);
        assertThat(reused.toolExecutions()).singleElement().returns("found", ToolExecution::result);
        assertThat(RunnerResult.initialToolsOf(result).orElseThrow().context().effectiveTools())
                .containsExactly(search);
        assertThat(result.toolExecutions()).extracting(ToolExecution::result).containsExactly("found", "rain");
    }

    @Test
    void delivers_model_and_tool_events_in_order_with_the_service_observer_first() {
        var events = new ArrayList<Object>();
        var memory = createMemoryWithUserMessage();
        var registrar = AiServiceListenerRegistrar.newInstance();
        registrar.register((AiServiceRequestIssuedListener) event -> events.add(event.request()));
        registrar.register((AiServiceResponseReceivedListener) event -> events.add(event.response()));
        registrar.register((ToolExecutedEventListener) event -> events.add(event.resultText()));
        var config = defaults.toBuilder()
                .eventListenerRegistrar(registrar)
                .toolExecutionObserver(new ToolExecutionObserver() {
                    @Override
                    public void onBeforeToolExecution(BeforeToolExecution execution) {
                        events.add("service before");
                    }

                    @Override
                    public void onToolExecuted(ToolExecution execution) {
                        events.add("service after");
                    }
                })
                .build();
        var model = new ScriptedModel(first, ANSWER);
        var request = model.requestBuilder(config, profile)
                .chatMemory(memory)
                .observer(new ToolLoopObserver() {
                    @Override
                    public void onBeforeToolExecution(BeforeToolExecution execution) {
                        events.add("invocation before");
                    }

                    @Override
                    public void onToolExecuted(ToolExecution execution) {
                        events.add("invocation after");
                    }

                    @Override
                    public void onIntermediateResponse(ChatResponse response) {
                        assertThat(response).isSameAs(first);
                        assertThat(memory.messages()).containsExactly(USER, response.aiMessage());
                        events.add("intermediate");
                    }
                })
                .build();

        runner.run(request).join();

        assertThat(events)
                .containsExactly(
                        model.requests.get(0),
                        first,
                        "intermediate",
                        "service before",
                        "invocation before",
                        "service after",
                        "invocation after",
                        "rain",
                        model.requests.get(1),
                        ANSWER);
    }

    @Test
    void waits_for_an_incomplete_model_response_without_blocking_the_caller() {
        var pending = new CompletableFuture<ChatResponse>();
        var model = new ScriptedModel(first, ANSWER);
        var request = model.requestBuilder(defaults, profile)
                .modelInvoker(input -> model.invoke(input)
                        .thenCompose(response ->
                                (response == first) ? pending : CompletableFuture.completedFuture(response)))
                .build();

        var result = runner.run(request);
        assertThat(result).isNotDone();
        assertThat(model.requests).hasSize(1);
        pending.complete(first);
        if (profile == ToolLoopExecutionProfile.async()) {
            assertThat(result.join()).isInstanceOf(ToolLoopResult.Completed.class);
        } else {
            assertThat(result).isCompletedWithValueMatching(ToolLoopResult.Completed.class::isInstance);
        }
        assertThat(model.requests).hasSize(2);
    }
}
