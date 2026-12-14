package dev.langchain4j.service.tool.loop;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.service.tool.ToolArgumentsErrorHandler;
import dev.langchain4j.service.tool.ToolExecutionErrorHandler;
import dev.langchain4j.service.tool.ToolServiceContext;
import dev.langchain4j.service.tool.policy.PendingToolCall;
import dev.langchain4j.service.tool.policy.ToolApprovalRequest;
import dev.langchain4j.service.tool.policy.ToolApprovalResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Function;
import org.junit.jupiter.api.Test;

class ToolLoopRequestTest {

    private final ToolLoopConfig config = ToolLoopConfig.builder()
            .build();
    private final InvocationContext context = InvocationContext.builder()
            .build();
    private final ChatRequest first = ChatRequest.builder()
            .messages(UserMessage.from("Weather?"))
            .modelName("forecast")
            .build();
    private final ChatResponse answer = ChatResponse.builder()
            .aiMessage(AiMessage.from("Rain"))
            .build();
    private final ToolApprovalResponse approval = ToolApprovalRequest.builder()
            .suspendedMethodKey("weather")
            .toolCalls(List.of(PendingToolCall.builder()
                    .toolExecutionRequest(ToolExecutionRequest.builder()
                            .name("weather")
                            .build())
                    .build()))
            .build()
            .approveAll();

    private ToolLoopRequest.Builder request() {
        return ToolLoopRequest.builder(config)
                .executionProfile(ToolLoopExecutionProfile.sync())
                .invocationContext(context)
                .modelInvoker(request -> CompletableFuture.completedFuture(answer));
    }

    @Test
    void requires_the_service_config_context_profile_and_invoker() {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> ToolLoopRequest.builder(null)
                        .build())
                .withMessageContaining("config");
        assertThatIllegalArgumentException()
                .isThrownBy(() -> request()
                        .firstRequest(first)
                        .invocationContext(null)
                        .build())
                .withMessageContaining("invocationContext");
        assertThatIllegalArgumentException()
                .isThrownBy(() -> request()
                        .firstRequest(first)
                        .executionProfile(null)
                        .build())
                .withMessageContaining("executionProfile");
        assertThatIllegalArgumentException()
                .isThrownBy(() -> request()
                        .firstRequest(first)
                        .modelInvoker(null)
                        .build())
                .withMessageContaining("modelInvoker");
    }

    @Test
    void requires_a_method_key_when_the_service_can_suspend() {
        var service = ToolLoopConfig.builder()
                .toolApprovalEnabled(true)
                .build();
        var builder = ToolLoopRequest.builder(service)
                .executionProfile(ToolLoopExecutionProfile.sync())
                .firstRequest(first)
                .invocationContext(context)
                .modelInvoker(request -> CompletableFuture.completedFuture(answer));

        assertThatIllegalArgumentException()
                .isThrownBy(builder::build)
                .withMessageContaining("methodKey");
        var run = builder.methodKey("weather")
                .build();
        assertThat(run.methodKey())
                .contains("weather");
    }

    @Test
    void requires_exactly_one_start_mode() {
        for (var invalid : List.of(
                request(),
                request()
                        .firstRequest(first)
                        .firstResponse(answer),
                request()
                        .firstRequest(first)
                        .resume(approval),
                request()
                        .firstResponse(answer)
                        .resume(approval),
                request()
                        .firstRequest(first)
                        .firstResponse(answer)
                        .resume(approval))) {
            assertThatIllegalArgumentException()
                    .isThrownBy(invalid::build)
                    .withMessageContainingAll("firstRequest", "firstResponse", "resume");
        }
    }

    @Test
    void requires_both_memory_and_parameters_to_resume() {
        var memory = MessageWindowChatMemory.withMaxMessages(10);
        var builder = request()
                .resume(approval);
        assertThatIllegalArgumentException()
                .isThrownBy(() -> request()
                        .resume(approval)
                        .parameters(first.parameters())
                        .build())
                .withMessageContaining("chatMemory");
        assertThatIllegalArgumentException()
                .isThrownBy(() -> builder.chatMemory(memory)
                        .build())
                .withMessageContaining("parameters");

        var resumed = builder.parameters(first.parameters())
                .build();
        assertThat(resumed.resume())
                .containsSame(approval);
        assertThat(resumed.chatMemory())
                .containsSame(memory);
        assertThat(resumed.parameters())
                .isSameAs(first.parameters());
    }

    @Test
    void rejects_a_hand_built_result_and_a_copy_of_a_runner_result() {
        var previous = new DefaultCompleted(
                ToolLoopResult.Completed.builder()
                        .finalResponse(answer),
                Optional.of(ToolServiceContext.Empty.INSTANCE));
        var original = request()
                .firstResponse(answer)
                .build();
        var reprompt = original.toBuilder()
                .reusingToolsOf(previous)
                .build();

        assertThat(reprompt.staticToolResolver())
                .isEmpty();
        var copy = reprompt.toBuilder()
                .build();
        assertThat(copy.reusingToolsOf())
                .containsSame(previous);
        for (var result : List.of(
                ToolLoopResult.Completed.builder()
                        .finalResponse(answer)
                        .build(),
                previous.toBuilder()
                        .build())) {
            assertThatIllegalArgumentException()
                    .isThrownBy(() -> request()
                            .firstResponse(answer)
                            .reusingToolsOf(result)
                            .build())
                    .withMessageContaining("reusingToolsOf");
        }
    }

    @Test
    void rejects_two_tool_sources() {
        var builder = request()
                .firstResponse(answer)
                .staticToolResolver(List::of)
                .reusingToolsOf(new DefaultCompleted(
                        ToolLoopResult.Completed.builder()
                                .finalResponse(answer),
                        Optional.of(ToolServiceContext.Empty.INSTANCE)));

        assertThatIllegalArgumentException()
                .isThrownBy(builder::build)
                .withMessageContainingAll("staticToolResolver", "reusingToolsOf");
    }

    @Test
    void resolves_defaults_per_invocation_without_resolving_tools_at_build_time() {
        var builder = request()
                .firstRequest(first);
        var run = builder.build();
        assertThat(run.config())
                .isSameAs(config);
        assertThat(run.firstRequest())
                .containsSame(first);
        assertThat(run.parameters())
                .isSameAs(first.parameters());
        assertThat(run.messages())
                .containsExactlyElementsOf(first.messages());
        assertThat(run.dynamicToolProviders())
                .isEmpty();
        assertThat(run.staticToolResolver())
                .isPresent();
        assertThat(run.observer())
                .isNotNull();
        assertThat(run.cancellation())
                .isNotDone()
                .isNotSameAs(builder.build().cancellation());

        var copy = run.toBuilder()
                .staticToolResolver(() -> {
                    throw new AssertionError("Unexpected tool resolution during build");
                })
                .build();
        assertThat(copy.cancellation())
                .isSameAs(run.cancellation());
        assertThat(copy.config())
                .isSameAs(config);
    }

    @Test
    void requires_a_model_request_and_preserves_its_announcement_handler() {
        var builder = ToolLoopModelRequest.builder();
        assertThatIllegalArgumentException()
                .isThrownBy(builder::build)
                .withMessageContaining("chatRequest");

        var calls = new ArrayList<ToolExecutionRequest>();
        var request = builder.chatRequest(first)
                .onAnnouncement(calls::add)
                .build();
        var copy = request.toBuilder()
                .build();
        var call = ToolExecutionRequest.builder()
                .name("weather")
                .build();
        copy.announce(0, call);

        assertThat(copy.chatRequest())
                .isSameAs(first);
        assertThat(calls)
                .containsExactly(call);
        assertThatIllegalArgumentException()
                .isThrownBy(() -> request.announce(-1, call))
                .withMessageContaining("position");
    }

    @Test
    void forwards_the_position_and_call_to_an_existing_announcement_callback() {
        var call = ToolExecutionRequest.builder()
                .name("weather")
                .build();
        var positions = new ArrayList<Integer>();
        BiConsumer<Integer, ToolExecutionRequest> callback = (position, announced) -> {
            positions.add(position);
            assertThat(announced)
                    .isSameAs(call);
        };
        var request = ToolLoopModelRequest.builder()
                .chatRequest(first)
                .onAnnouncement(ToolCallAnnouncer.from(callback))
                .build();

        request.announce(3, call);

        assertThat(positions)
                .containsExactly(3);
    }

    @Test
    void keeps_the_service_observer_across_config_copies_and_invocations() {
        var observer = new ToolExecutionObserver() {};
        var service = config.toBuilder()
                .toolExecutionObserver(observer)
                .build();
        var copy = service.toBuilder()
                .build();
        var invocationObserver = new ToolLoopObserver() {};
        var run = ToolLoopRequest.builder(copy)
                .invocationContext(context)
                .executionProfile(ToolLoopExecutionProfile.sync())
                .firstRequest(first)
                .modelInvoker(request -> CompletableFuture.completedFuture(answer))
                .observer(invocationObserver)
                .build();

        assertThat(run.config()
                        .toolExecutionObserver())
                .isSameAs(observer)
                .isNotSameAs(config.toolExecutionObserver());
        assertThat(run.observer())
                .isSameAs(invocationObserver);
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
            assertThat(service.argumentsErrorHandler())
                    .containsSame(run.argumentsErrorHandler());
            assertThat(service.executionErrorHandler())
                    .containsSame(run.executionErrorHandler());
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

        assertThat(service.gatekeepers())
                .containsExactly(firstCheck, secondCheck);
        assertThat(service.maxToolCallingRoundTrips())
                .isZero();
        assertThat(config.maxToolCallingRoundTrips())
                .isEqualTo(100);
        assertThat(config.toolExecutor())
                .isEmpty();
        assertThatIllegalArgumentException()
                .isThrownBy(() -> service.toBuilder()
                        .maxToolCallingRoundTrips(-1)
                        .build())
                .withMessageContaining("maxToolCallingRoundTrips");
    }

    @Test
    void leaves_requests_unchanged_and_rejects_unknown_tools_by_default() {
        var call = ToolExecutionRequest.builder()
                .name("missing")
                .build();

        assertThat(config.chatRequestTransformer()
                        .transform(first, "id"))
                .isSameAs(first);
        assertThatThrownBy(() -> config.unknownToolHandler()
                        .handle(call))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("missing");
    }

    @Test
    void adapts_existing_service_functions_and_preserves_them_when_copying_the_config() {
        var memoryId = new Object();
        var transformed = ChatRequest.builder()
                .messages(UserMessage.from("Weather tomorrow?"))
                .build();
        var call = ToolExecutionRequest.builder()
                .name("missing")
                .build();
        var result = ToolExecutionResultMessage.from(call, "Choose another tool");
        BiFunction<ChatRequest, Object, ChatRequest> transformer = (request, id) -> {
            assertThat(request)
                    .isSameAs(first);
            assertThat(id)
                    .isSameAs(memoryId);
            return transformed;
        };
        Function<ToolExecutionRequest, ToolExecutionResultMessage> handler = request -> {
            assertThat(request)
                    .isSameAs(call);
            return result;
        };

        var copy = config.toBuilder()
                .chatRequestTransformer(ChatRequestTransformer.from(transformer))
                .unknownToolHandler(UnknownToolHandler.from(handler))
                .build()
                .toBuilder()
                .build();

        assertThat(copy.chatRequestTransformer()
                        .transform(first, memoryId))
                .isSameAs(transformed);
        assertThat(copy.unknownToolHandler()
                        .handle(call))
                .isSameAs(result);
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

    @Test
    void rejects_explicit_null_callbacks_when_building_the_config() {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> ToolLoopConfig.builder()
                        .chatRequestTransformer(null)
                        .build())
                .withMessageContaining("chatRequestTransformer");
        assertThatIllegalArgumentException()
                .isThrownBy(() -> ToolLoopConfig.builder()
                        .unknownToolHandler(null)
                        .build())
                .withMessageContaining("unknownToolHandler");
        assertThatIllegalArgumentException()
                .isThrownBy(() -> ToolLoopConfig.builder()
                        .toolExecutionObserver(null)
                        .build())
                .withMessageContaining("toolExecutionObserver");
        assertThatIllegalArgumentException()
                .isThrownBy(() -> ToolLoopModelRequest.builder()
                        .chatRequest(first)
                        .onAnnouncement(null)
                        .build())
                .withMessageContaining("onAnnouncement");
    }
}
