package dev.langchain4j.service.tool.loop;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Named.named;
import static org.junit.jupiter.params.provider.Arguments.arguments;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.service.guardrail.ToolGuardrailService;
import dev.langchain4j.service.tool.ToolArgumentsErrorHandler;
import dev.langchain4j.service.tool.ToolExecutionErrorHandler;
import dev.langchain4j.service.tool.ToolProviderResult;
import dev.langchain4j.service.tool.ToolServiceContext;
import dev.langchain4j.service.tool.policy.PendingToolCall;
import dev.langchain4j.service.tool.policy.ToolApprovalRequest;
import dev.langchain4j.service.tool.policy.ToolApprovalResponse;
import dev.langchain4j.service.tool.search.simple.SimpleToolSearchStrategy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

@Timeout(value = 15, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class ToolLoopRequestTest {

    private final ToolLoopConfig config = ToolLoopConfig.builder().build();
    private final InvocationContext context = InvocationContext.builder().build();
    private final ChatRequest first = ChatRequest.builder()
            .messages(UserMessage.from("Weather?"))
            .modelName("forecast")
            .build();
    private final ChatResponse answer =
            ChatResponse.builder().aiMessage(AiMessage.from("Rain")).build();
    private final ToolApprovalResponse approval = ToolApprovalRequest.builder()
            .suspendedMethodKey("weather")
            .toolCalls(List.of(PendingToolCall.builder()
                    .toolExecutionRequest(
                            ToolExecutionRequest.builder().name("weather").build())
                    .build()))
            .build()
            .approveAll();

    private ToolLoopRequest.Builder requestBuilder() {
        return requestBuilder(config);
    }

    private ToolLoopRequest.Builder requestBuilder(ToolLoopConfig serviceConfig) {
        return ToolLoopRequest.builder(serviceConfig)
                .executionProfile(ToolLoopExecutionProfile.sync())
                .invocationContext(context)
                .modelInvoker(request -> CompletableFuture.completedFuture(answer));
    }

    @Test
    void prepared_tools_can_be_copied_for_a_first_response_or_resume_only() {
        var tools = ToolServiceContext.Empty.INSTANCE;
        var firstRound = ToolLoopContexts.withPreparedTools(requestBuilder(), tools, null)
                .firstResponse(answer)
                .build();
        var resume = firstRound.toBuilder()
                .firstResponse(null)
                .resume(approval)
                .parameters(first.parameters())
                .chatMemory(MessageWindowChatMemory.withMaxMessages(5))
                .build();

        assertThat(List.of(firstRound, resume)).allSatisfy(request -> {
            assertThat(request.staticToolResolver()).isEmpty();
            assertThat(((DefaultToolLoopRequest) request).preparedTools())
                    .map(InitialTools::context)
                    .containsSame(tools);
        });
        assertThatIllegalArgumentException()
                .isThrownBy(() -> firstRound.toBuilder()
                        .firstResponse(null)
                        .firstRequest(first)
                        .build())
                .withMessageContainingAll("deprecated ToolService bridge", "requires firstResponse or resume");
    }

    @Test
    void a_claimed_suspension_requires_a_resume_with_prepared_tools() {
        var reply =
                AiMessage.from(ToolExecutionRequest.builder().name("weather").build());
        var messages = List.of(UserMessage.from("Weather?"), reply);
        var builder = ToolLoopContexts.withClaimedSuspension(requestBuilder(), reply, messages)
                .resume(approval)
                .parameters(first.parameters())
                .chatMemory(MessageWindowChatMemory.withMaxMessages(5));

        assertThatIllegalArgumentException()
                .isThrownBy(builder::build)
                .withMessageContainingAll(
                        "deprecated ToolService bridge", "claimed suspension", "requires prepared tools");

        var request = ToolLoopContexts.withPreparedTools(builder, ToolServiceContext.Empty.INSTANCE, null)
                .build();
        var replacement = config.toBuilder().maxToolCallingRoundTrips(2).build();
        var copy = (DefaultToolLoopRequest) request.toBuilder(replacement).build();
        assertThat(copy.config()).isSameAs(replacement);
        assertThat(copy.claimedSuspension()).contains(new UnmarkedSuspension(reply, messages));
        assertThatIllegalArgumentException()
                .isThrownBy(copy.toBuilder().resume(null).firstResponse(answer)::build)
                .withMessageContainingAll("deprecated ToolService bridge", "claimed suspension", "requires resume");
    }

    @Test
    void a_claimed_suspension_requires_both_the_reply_and_the_messages() {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> ToolLoopContexts.withClaimedSuspension(requestBuilder(), null, first.messages()))
                .withMessageContaining("reply");
        assertThatIllegalArgumentException()
                .isThrownBy(() -> ToolLoopContexts.withClaimedSuspension(requestBuilder(), answer.aiMessage(), null))
                .withMessageContaining("messages");
    }

    @Test
    void prepared_tools_require_a_context() {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> ToolLoopContexts.withPreparedTools(requestBuilder(), null, null))
                .withMessageContaining("context");
    }

    @Test
    void prepared_tools_exclude_other_tool_sources() {
        var prepared = ToolLoopContexts.withPreparedTools(requestBuilder(), ToolServiceContext.Empty.INSTANCE, null)
                .firstResponse(answer)
                .build();
        var previous = runWithWeatherTool(config);

        assertThatIllegalArgumentException()
                .isThrownBy(prepared.toBuilder().staticToolResolver(List::of)::build)
                .withMessageContainingAll("deprecated ToolService bridge", "cannot specify staticToolResolver");
        assertThatIllegalArgumentException()
                .isThrownBy(prepared.toBuilder()
                        .dynamicToolProviders(List.of(input -> new ToolProviderResult(List.of())))::build)
                .withMessageContainingAll("deprecated ToolService bridge", "cannot specify dynamicToolProviders");
        assertThatIllegalArgumentException()
                .isThrownBy(prepared.toBuilder().reusingToolsOf(previous)::build)
                .withMessageContainingAll("deprecated ToolService bridge", "cannot specify reusingToolsOf");
    }

    @Test
    void user_message_for_model_is_optional_and_copied_by_to_builder() {
        var run = requestBuilder().firstRequest(first).build();
        var augmented = UserMessage.from("Weather? [forecast]");
        var withMessage = run.toBuilder().userMessageForModel(augmented).build();

        assertThat(run.userMessageForModel()).isEmpty();
        assertThat(withMessage.toBuilder().build().userMessageForModel()).containsSame(augmented);
        assertThat(withMessage.toBuilder().userMessageForModel(null).build()).isEqualTo(run);
    }

    @Test
    void requires_the_service_config_context_profile_invoker_and_observer() {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> ToolLoopRequest.builder(null).build())
                .withMessageContaining("config");
        assertThatIllegalArgumentException()
                .isThrownBy(() -> requestBuilder()
                        .firstRequest(first)
                        .invocationContext(null)
                        .build())
                .withMessageContaining("invocationContext");
        assertThatIllegalArgumentException()
                .isThrownBy(() -> requestBuilder()
                        .firstRequest(first)
                        .executionProfile(null)
                        .build())
                .withMessageContaining("executionProfile");
        assertThatIllegalArgumentException()
                .isThrownBy(() ->
                        requestBuilder().firstRequest(first).modelInvoker(null).build())
                .withMessageContaining("modelInvoker");
        assertThatIllegalArgumentException()
                .isThrownBy(() ->
                        requestBuilder().firstRequest(first).observer(null).build())
                .withMessageContaining("observer");
    }

    @Test
    void requires_a_method_key_when_the_service_can_suspend() {
        var service = ToolLoopConfig.builder().toolApprovalEnabled(true).build();
        var builder = ToolLoopRequest.builder(service)
                .executionProfile(ToolLoopExecutionProfile.sync())
                .firstRequest(first)
                .invocationContext(context)
                .modelInvoker(request -> CompletableFuture.completedFuture(answer));

        assertThatIllegalArgumentException().isThrownBy(builder::build).withMessageContaining("methodKey");
        var run = builder.methodKey("weather").build();
        assertThat(run.methodKey()).contains("weather");
    }

    @Test
    void requires_exactly_one_start_mode() {
        for (var invalid : List.of(
                requestBuilder(),
                requestBuilder().firstRequest(first).firstResponse(answer),
                requestBuilder().firstRequest(first).resume(approval),
                requestBuilder().firstResponse(answer).resume(approval),
                requestBuilder().firstRequest(first).firstResponse(answer).resume(approval))) {
            assertThatIllegalArgumentException()
                    .isThrownBy(invalid::build)
                    .withMessageContainingAll("firstRequest", "firstResponse", "resume");
        }
    }

    @Test
    void requires_both_memory_and_parameters_to_resume() {
        var memory = MessageWindowChatMemory.withMaxMessages(10);
        var builder = requestBuilder().resume(approval);
        assertThatIllegalArgumentException()
                .isThrownBy(() -> requestBuilder()
                        .resume(approval)
                        .parameters(first.parameters())
                        .build())
                .withMessageContaining("chatMemory");
        assertThatIllegalArgumentException()
                .isThrownBy(() -> builder.chatMemory(memory).build())
                .withMessageContaining("parameters");

        var resumed = builder.parameters(first.parameters()).build();
        assertThat(resumed.resume()).containsSame(approval);
        assertThat(resumed.chatMemory()).containsSame(memory);
        assertThat(resumed.parameters()).isSameAs(first.parameters());
    }

    @Test
    void rejects_reusing_tools_of_a_hand_built_result() {
        var result = ToolLoopResult.Completed.builder().finalResponse(answer).build();

        assertThatIllegalArgumentException()
                .isThrownBy(requestBuilder().firstResponse(answer).reusingToolsOf(result)::build)
                .withMessageContainingAll("reusingToolsOf", "produced by the runner");
    }

    @Test
    void copying_a_request_keeps_the_result_that_supplies_its_tools() {
        var previous = runWithWeatherTool(config);
        var reprompt =
                requestBuilder().firstResponse(answer).reusingToolsOf(previous).build();

        assertThat(reprompt.staticToolResolver()).isEmpty();
        assertThat(reprompt.toBuilder().build().reusingToolsOf()).containsSame(previous);
    }

    @Test
    void reusing_tools_rejects_a_different_guardrail_service_instance() {
        var previous = (ToolLoopResult.Completed) runWithWeatherTool(createConfigWithGuardrailService());
        var differentService = createConfigWithGuardrailService();

        assertGuardrailServiceMismatch(previous, differentService);
        assertGuardrailServiceMismatch(previous.toBuilder().build(), differentService);
    }

    @Test
    void reusing_tools_rejects_adding_a_guardrail_service() {
        var previous = runWithWeatherTool(config);

        assertGuardrailServiceMismatch(previous, createConfigWithGuardrailService());
    }

    @Test
    void reusing_tools_rejects_removing_the_guardrail_service() {
        var previous = runWithWeatherTool(createConfigWithGuardrailService());

        assertGuardrailServiceMismatch(previous, config);
    }

    @Test
    void reusing_tools_accepts_different_configs_with_the_same_guardrail_service_or_none() {
        for (var original : List.of(config, createConfigWithGuardrailService())) {
            var previous = runWithWeatherTool(original);
            var copy = original.toBuilder().maxToolCallingRoundTrips(1).build();

            var reprompt = requestBuilder(copy)
                    .firstResponse(answer)
                    .reusingToolsOf(previous)
                    .build();

            assertThat(reprompt.reusingToolsOf()).containsSame(previous);
        }
    }

    @ParameterizedTest(name = "search only = {0}")
    @ValueSource(booleans = {true, false})
    void an_empty_provider_or_search_alone_requires_the_same_guardrail_service_instance(boolean isSearchOnly) {
        var originalConfig = createConfigWithGuardrailService().toBuilder()
                .toolSearchStrategy(isSearchOnly ? new SimpleToolSearchStrategy() : null)
                .build();
        var original = requestBuilder(originalConfig)
                .firstResponse(answer)
                .dynamicToolProviders(isSearchOnly ? List.of() : List.of(input -> new ToolProviderResult(List.of())))
                .build();
        var previous = ToolLoopRunner.instance().run(original).join();

        var reprompt = requestBuilder(originalConfig)
                .firstResponse(answer)
                .reusingToolsOf(previous)
                .build();

        assertThat(reprompt.reusingToolsOf()).containsSame(previous);
        assertGuardrailServiceMismatch(previous, createConfigWithGuardrailService());
    }

    @ParameterizedTest
    @MethodSource("dev.langchain4j.service.tool.loop.ScriptedModel#executionProfiles")
    void copied_results_allow_reprompts_only_within_the_same_invocation(ToolLoopExecutionProfile profile) {
        var invocation = context.toBuilder()
                .invocationId(UUID.randomUUID())
                .chatMemoryId("shared")
                .build();
        var request = requestBuilder()
                .executionProfile(profile)
                .invocationContext(invocation)
                .firstResponse(answer)
                .staticToolResolver(() -> List.of(ScriptedModel.WEATHER))
                .build();
        var original = (ToolLoopResult.Completed)
                ToolLoopRunner.instance().run(request).join();
        var copy = original.toBuilder().build();
        var retry =
                requestBuilder().executionProfile(profile).firstResponse(answer).reusingToolsOf(copy);
        assertThat(retry.invocationContext(invocation.toBuilder().build())
                        .build()
                        .reusingToolsOf())
                .containsSame(copy);
        var other = invocation.toBuilder().invocationId(UUID.randomUUID()).build();
        assertThatIllegalArgumentException()
                .isThrownBy(retry.invocationContext(other)::build)
                .withMessageContaining("same invocation");
        assertThatIllegalArgumentException()
                .isThrownBy(
                        retry.invocationContext(invocation).build().toBuilder(createConfigWithGuardrailService())
                                ::build)
                .withMessageContaining("tool guardrail service");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void reusing_a_run_without_tools_allows_a_different_guardrail_service(boolean approvalEnabled) {
        var original = requestBuilder(
                        config.toBuilder().toolApprovalEnabled(approvalEnabled).build())
                .methodKey("weather")
                .firstResponse(answer)
                .build();
        var previous = ToolLoopRunner.instance().run(original).join();

        var reprompt = requestBuilder(createConfigWithGuardrailService())
                .firstResponse(answer)
                .reusingToolsOf(previous)
                .build();

        assertThat(reprompt.reusingToolsOf()).containsSame(previous);
    }

    private ToolLoopConfig createConfigWithGuardrailService() {
        return config.toBuilder()
                .toolGuardrailService(
                        ToolGuardrailService.builder(ToolLoopRequestTest.class).build())
                .build();
    }

    private ToolLoopResult runWithWeatherTool(ToolLoopConfig serviceConfig) {
        var request = requestBuilder(serviceConfig)
                .firstResponse(answer)
                .staticToolResolver(() -> List.of(ScriptedModel.WEATHER))
                .build();
        return ToolLoopRunner.instance().run(request).join();
    }

    private void assertGuardrailServiceMismatch(ToolLoopResult previous, ToolLoopConfig repromptConfig) {
        var reprompt = requestBuilder(repromptConfig).firstResponse(answer).reusingToolsOf(previous);

        assertThatIllegalArgumentException()
                .isThrownBy(reprompt::build)
                .withMessageContainingAll("reusingToolsOf", "tool guardrail service");
    }

    @Test
    void a_resume_cannot_reuse_tools_even_from_a_runner_result() {
        var withoutTools = ToolLoopRunner.instance()
                .run(requestBuilder().firstResponse(answer).build())
                .join();
        var withGuardrails = runWithWeatherTool(createConfigWithGuardrailService());
        for (var previous : List.of(withoutTools, withGuardrails)) {
            var builder = requestBuilder()
                    .resume(approval)
                    .parameters(first.parameters())
                    .chatMemory(MessageWindowChatMemory.withMaxMessages(10))
                    .reusingToolsOf(previous);

            assertThatIllegalArgumentException()
                    .isThrownBy(builder::build)
                    .withMessageContaining("resolve tools again");
        }
    }

    @Test
    void reusing_tools_rejects_a_static_tool_resolver() {
        var builder = requestBuilder()
                .firstResponse(answer)
                .staticToolResolver(List::of)
                .reusingToolsOf(ToolLoopRunner.instance()
                        .run(requestBuilder().firstResponse(answer).build())
                        .join());

        assertThatIllegalArgumentException()
                .isThrownBy(builder::build)
                .withMessageContainingAll("staticToolResolver", "reusingToolsOf");
    }

    @Test
    void reusing_tools_rejects_dynamic_tool_providers() {
        var previous = runWithWeatherTool(config);
        var reprompt = requestBuilder()
                .firstResponse(answer)
                .dynamicToolProviders(List.of(input -> new ToolProviderResult(List.of(ScriptedModel.WEATHER))))
                .reusingToolsOf(previous);

        assertThatIllegalArgumentException()
                .isThrownBy(reprompt::build)
                .withMessageContainingAll("dynamicToolProviders", "reusingToolsOf");
    }

    @Test
    void reusing_tools_rejects_chat_memory() {
        var previous = runWithWeatherTool(config);
        var reprompt = requestBuilder()
                .firstResponse(answer)
                .chatMemory(MessageWindowChatMemory.withMaxMessages(10))
                .reusingToolsOf(previous);

        assertThatIllegalArgumentException()
                .isThrownBy(reprompt::build)
                .withMessageContainingAll("chatMemory", "reusingToolsOf");
    }

    private static Stream<Arguments> nullListsAndElements() {
        return Stream.of(
                createNullInputCase(
                        "dynamicToolProviders", "null provider list", builder -> builder.dynamicToolProviders(null)),
                createNullInputCase(
                        "dynamicToolProviders",
                        "null provider",
                        builder -> builder.dynamicToolProviders(Collections.singletonList(null))),
                createNullInputCase(
                        "retrievedTextsForReview", "null text list", builder -> builder.retrievedTextsForReview(null)),
                createNullInputCase(
                        "retrievedTextsForReview",
                        "null text",
                        builder -> builder.retrievedTextsForReview(Collections.singletonList(null))),
                createNullInputCase(
                        "messages", "null message", builder -> builder.messages(Collections.singletonList(null))));
    }

    private static Arguments createNullInputCase(
            String field, String description, Consumer<ToolLoopRequest.Builder> setNullInput) {
        return arguments(field, named(description, setNullInput));
    }

    @ParameterizedTest(name = "{1}")
    @MethodSource("nullListsAndElements")
    void rejects_a_null_list_or_element(String field, Consumer<ToolLoopRequest.Builder> invalidInput) {
        var builder = requestBuilder().firstRequest(first);
        invalidInput.accept(builder);

        assertThatIllegalArgumentException().isThrownBy(builder::build).withMessageContaining(field);
    }

    @Test
    void resolves_defaults_per_invocation_without_resolving_tools_at_build_time() {
        var builder = requestBuilder().firstRequest(first);
        var run = builder.build();
        assertThat(run.config()).isSameAs(config);
        assertThat(run.firstRequest()).containsSame(first);
        assertThat(run.parameters()).isSameAs(first.parameters());
        assertThat(run.messages()).containsExactlyElementsOf(first.messages());
        assertThat(run.dynamicToolProviders()).isEmpty();
        assertThat(run.staticToolResolver()).isPresent();
        assertThat(run.observer()).isNotNull();
        assertThat(run.cancellation()).isNotDone().isNotSameAs(builder.build().cancellation());

        var copy = run.toBuilder()
                .staticToolResolver(() -> {
                    throw new AssertionError("Unexpected tool resolution during build");
                })
                .build();
        assertThat(copy.cancellation()).isSameAs(run.cancellation());
        assertThat(copy.config()).isSameAs(config);
    }

    @Test
    void requires_a_model_request_and_preserves_its_announcement_handler() {
        var builder = ToolLoopModelRequest.builder();
        assertThatIllegalArgumentException().isThrownBy(builder::build).withMessageContaining("chatRequest");

        var builderWithNullHandler =
                ToolLoopModelRequest.builder().chatRequest(first).onAnnouncement(null);
        assertThatIllegalArgumentException()
                .isThrownBy(builderWithNullHandler::build)
                .withMessageContaining("onAnnouncement");

        var calls = new ArrayList<ToolExecutionRequest>();
        var request = builder.chatRequest(first).onAnnouncement(calls::add).build();
        var copy = request.toBuilder().build();
        var call = ToolExecutionRequest.builder().name("weather").build();
        copy.announce(0, call);

        assertThat(copy.chatRequest()).isSameAs(first);
        assertThat(calls).containsExactly(call);
        assertThatIllegalArgumentException()
                .isThrownBy(() -> request.announce(-1, call))
                .withMessageContaining("position");
    }

    @Test
    void forwards_the_position_and_call_to_an_existing_announcement_callback() {
        var call = ToolExecutionRequest.builder().name("weather").build();
        var positions = new ArrayList<Integer>();
        BiConsumer<Integer, ToolExecutionRequest> callback = (position, announced) -> {
            positions.add(position);
            assertThat(announced).isSameAs(call);
        };
        var request = ToolLoopModelRequest.builder()
                .chatRequest(first)
                .onAnnouncement(ToolCallAnnouncer.from(callback))
                .build();

        request.announce(3, call);

        assertThat(positions).containsExactly(3);
    }

    @Test
    void keeps_the_service_observer_across_config_copies_and_invocations() {
        var observer = new ToolExecutionObserver() {};
        var service = config.toBuilder().toolExecutionObserver(observer).build();
        var copy = service.toBuilder().build();
        var invocationObserver = new ToolLoopObserver() {};
        var run = ToolLoopRequest.builder(copy)
                .invocationContext(context)
                .executionProfile(ToolLoopExecutionProfile.sync())
                .firstRequest(first)
                .modelInvoker(request -> CompletableFuture.completedFuture(answer))
                .observer(invocationObserver)
                .build();

        assertThat(run.config().toolExecutionObserver()).isSameAs(observer).isNotSameAs(config.toolExecutionObserver());
        assertThat(run.observer()).isSameAs(invocationObserver);
    }

    @Test
    void uses_the_configured_error_handlers_in_every_profile() {
        var service = ToolLoopConfig.builder()
                .argumentsErrorHandler(ToolArgumentsErrorHandler.failInvocation())
                .executionErrorHandler(ToolExecutionErrorHandler.failInvocation())
                .build();
        for (var profile : List.of(
                ToolLoopExecutionProfile.sync(),
                ToolLoopExecutionProfile.async(),
                ToolLoopExecutionProfile.asyncDecisionsOnly())) {
            var run = ToolLoopRequest.builder(service)
                    .executionProfile(profile)
                    .invocationContext(context)
                    .modelInvoker(request -> CompletableFuture.completedFuture(answer))
                    .firstRequest(first)
                    .build();
            assertThat(service.argumentsErrorHandler()).containsSame(run.argumentsErrorHandler());
            assertThat(service.executionErrorHandler()).containsSame(run.executionErrorHandler());
        }
    }

    @Test
    void validates_the_limit_and_snapshots_the_gatekeepers_in_order() {
        var firstCheck = new ToolRoundGatekeeper() {};
        var secondCheck = new ToolRoundGatekeeper() {};
        var checks = new ArrayList<>(List.of(firstCheck, secondCheck));
        var service = ToolLoopConfig.builder()
                .maxToolCallingRoundTrips(0)
                .gatekeepers(checks)
                .build();
        checks.clear();

        assertThat(service.gatekeepers()).containsExactly(firstCheck, secondCheck);
        assertThat(service.maxToolCallingRoundTrips()).isZero();
        assertThat(config.maxToolCallingRoundTrips()).isEqualTo(100);
        assertThat(config.toolExecutor()).isEmpty();
        assertThatIllegalArgumentException()
                .isThrownBy(
                        () -> service.toBuilder().maxToolCallingRoundTrips(-1).build())
                .withMessageContaining("maxToolCallingRoundTrips");
    }

    @Test
    void leaves_requests_unchanged_and_rejects_unknown_tools_by_default() {
        var call = ToolExecutionRequest.builder().name("missing").build();

        assertThat(config.chatRequestTransformer().transform(first, "id")).isSameAs(first);
        assertThatThrownBy(() -> config.unknownToolHandler().handle(call))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("missing");
    }

    @Test
    void adapts_existing_service_functions_and_preserves_them_when_copying_the_config() {
        var memoryId = new Object();
        var transformed = ChatRequest.builder()
                .messages(UserMessage.from("Weather tomorrow?"))
                .build();
        var call = ToolExecutionRequest.builder().name("missing").build();
        var result = ToolExecutionResultMessage.from(call, "Choose another tool");
        BiFunction<ChatRequest, Object, ChatRequest> transformer = (request, id) -> {
            assertThat(request).isSameAs(first);
            assertThat(id).isSameAs(memoryId);
            return transformed;
        };
        Function<ToolExecutionRequest, ToolExecutionResultMessage> handler = request -> {
            assertThat(request).isSameAs(call);
            return result;
        };

        var copy = config.toBuilder()
                .chatRequestTransformer(ChatRequestTransformer.from(transformer))
                .unknownToolHandler(UnknownToolHandler.from(handler))
                .build()
                .toBuilder()
                .build();

        assertThat(copy.chatRequestTransformer().transform(first, memoryId)).isSameAs(transformed);
        assertThat(copy.unknownToolHandler().handle(call)).isSameAs(result);
    }

    @Test
    void rejects_null_functions_when_adapting_them() {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> ChatRequestTransformer.from(null))
                .withMessageContaining("transformer");
        assertThatIllegalArgumentException()
                .isThrownBy(() -> UnknownToolHandler.from(null))
                .withMessageContaining("handler");
        assertThatIllegalArgumentException()
                .isThrownBy(() -> ToolCallAnnouncer.from(null))
                .withMessageContaining("consumer");
    }

    private static Stream<Arguments> nullConfigInputs() {
        return Stream.of(
                createNullConfigInputCase(
                        "chatRequestTransformer",
                        "null request transformer",
                        builder -> builder.chatRequestTransformer(null)),
                createNullConfigInputCase(
                        "unknownToolHandler", "null unknown tool handler", builder -> builder.unknownToolHandler(null)),
                createNullConfigInputCase(
                        "toolExecutionObserver",
                        "null tool execution observer",
                        builder -> builder.toolExecutionObserver(null)),
                createNullConfigInputCase("gatekeepers", "null gatekeeper list", builder -> builder.gatekeepers(null)),
                createNullConfigInputCase(
                        "gatekeepers",
                        "null gatekeeper",
                        builder -> builder.gatekeepers(Collections.singletonList(null))),
                createNullConfigInputCase(
                        "eventListenerRegistrar", "null registrar", builder -> builder.eventListenerRegistrar(null)));
    }

    private static Arguments createNullConfigInputCase(
            String field, String description, Consumer<ToolLoopConfig.Builder> setNullInput) {
        return arguments(field, named(description, setNullInput));
    }

    @ParameterizedTest(name = "{1}")
    @MethodSource("nullConfigInputs")
    void rejects_a_null_config_input(String field, Consumer<ToolLoopConfig.Builder> invalidInput) {
        var builder = ToolLoopConfig.builder();
        invalidInput.accept(builder);

        assertThatIllegalArgumentException().isThrownBy(builder::build).withMessageContaining(field);
    }
}
