package dev.langchain4j.service.guardrail;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.guardrail.ChatExecutor;
import dev.langchain4j.guardrail.GuardrailRequestParams;
import dev.langchain4j.guardrail.InputGuardrail;
import dev.langchain4j.guardrail.InputGuardrailException;
import dev.langchain4j.guardrail.InputGuardrailExecutor;
import dev.langchain4j.guardrail.InputGuardrailRequest;
import dev.langchain4j.guardrail.InputGuardrailResult;
import dev.langchain4j.guardrail.OutputGuardrail;
import dev.langchain4j.guardrail.OutputGuardrailException;
import dev.langchain4j.guardrail.OutputGuardrailExecutor;
import dev.langchain4j.guardrail.OutputGuardrailRequest;
import dev.langchain4j.guardrail.OutputGuardrailResult;
import dev.langchain4j.guardrail.config.OutputGuardrailsConfig;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.service.AiServiceContext;
import dev.langchain4j.service.AiServiceStreamingEvent;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.TokenStream;
import dev.langchain4j.test.mock.MockStreamingChatModel;
import java.lang.reflect.Method;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * A framework whose method keys are not {@link Method}s (here, plain strings) tells the service how to translate the
 * {@link Method} an AI service passes at invocation time. The translation must apply to every lookup, blocking or not.
 */
class MethodKeyResolutionTest {

    interface MyAiService {
        String chat(String message);

        String other(String message);
    }

    interface StreamingAiService {
        TokenStream chat(String message);
    }

    interface ReactiveAiService {
        Flow.Publisher<AiServiceStreamingEvent> events(String message);

        Flow.Publisher<String> text(String message);
    }

    private static final InputGuardrail REJECTING = new InputGuardrail() {
        @Override
        public InputGuardrailResult validate(UserMessage userMessage) {
            return failure("rejected");
        }

        @Override
        public CompletableFuture<InputGuardrailResult> validateAsync(InputGuardrailRequest request) {
            return CompletableFuture.completedFuture(validate(request.userMessage()));
        }
    };

    private static final InputGuardrailRequest REQUEST = InputGuardrailRequest.builder()
            .userMessage(UserMessage.from("hi"))
            .commonParams(GuardrailRequestParams.builder()
                    .userMessageTemplate("t")
                    .variables(Map.of())
                    .invocationContext(InvocationContext.builder().build())
                    .build())
            .build();

    private static final OutputGuardrail REJECTING_OUTPUT = new OutputGuardrail() {
        @Override
        public OutputGuardrailResult validate(AiMessage responseFromLLM) {
            return failure("rejected");
        }

        @Override
        public CompletableFuture<OutputGuardrailResult> validateAsync(OutputGuardrailRequest request) {
            return CompletableFuture.completedFuture(validate(request));
        }
    };

    private static final ChatResponse RESPONSE =
            ChatResponse.builder().aiMessage(AiMessage.from("hi")).build();

    private static final OutputGuardrailRequest OUTPUT_REQUEST = OutputGuardrailRequest.builder()
            .responseFromLLM(RESPONSE)
            .requestParams(REQUEST.requestParams())
            .chatExecutor(new ChatExecutor() {
                @Override
                public ChatResponse execute() {
                    return RESPONSE;
                }

                @Override
                public ChatResponse execute(List<ChatMessage> chatMessages) {
                    return RESPONSE;
                }
            })
            .build();

    /** Registered under the name of the method, like a framework that keys methods by a string. */
    private static DefaultGuardrailService serviceKeyedByMethodName() {
        return new DefaultGuardrailService(
                MyAiService.class,
                Map.of(
                        "chat",
                        InputGuardrailExecutor.builder().guardrails(REJECTING).build()),
                Map.of(),
                method -> Optional.of(method.getName()));
    }

    private static Method method(String name) throws NoSuchMethodException {
        return MyAiService.class.getMethod(name, String.class);
    }

    @Test
    void the_method_passed_at_invocation_time_is_translated_for_blocking_executions() throws Exception {
        var service = serviceKeyedByMethodName();

        assertThat(service.hasInputGuardrails(method("chat"))).isTrue();
        assertThatThrownBy(() -> service.executeInputGuardrails(method("chat"), REQUEST))
                .isInstanceOf(InputGuardrailException.class);
    }

    @Test
    void the_method_passed_at_invocation_time_is_translated_for_non_blocking_executions() throws Exception {
        var service = serviceKeyedByMethodName();

        assertThat(service.executeInputGuardrailsAsync(method("chat"), REQUEST))
                .failsWithin(Duration.ofSeconds(5))
                .withThrowableThat()
                .havingRootCause()
                .isInstanceOf(InputGuardrailException.class);
    }

    @Test
    void the_method_passed_at_invocation_time_is_translated_for_output_guardrails() throws Exception {
        var service = new DefaultGuardrailService(
                MyAiService.class,
                Map.of(),
                Map.of(
                        "chat",
                        OutputGuardrailExecutor.builder()
                                .guardrails(REJECTING_OUTPUT)
                                .build()),
                method -> Optional.of(method.getName()));

        assertThat(service.hasOutputGuardrails(method("chat"))).isTrue();
        assertThatThrownBy(() -> service.executeOutputGuardrails(method("chat"), OUTPUT_REQUEST))
                .isInstanceOf(OutputGuardrailException.class);
        assertThat(service.executeOutputGuardrailsAsync(method("chat"), OUTPUT_REQUEST))
                .failsWithin(Duration.ofSeconds(5))
                .withThrowableThat()
                .havingRootCause()
                .isInstanceOf(OutputGuardrailException.class);
    }

    @Test
    void async_reprompts_preserve_output_validation_overridden_by_a_custom_service() {
        var service = new AbstractGuardrailService(MyAiService.class, Map.of(), Map.of()) {
            @Override
            public <MethodKey> OutputGuardrailResult executeOutputGuardrails(
                    MethodKey method, OutputGuardrailRequest request) {
                return OutputGuardrailResult.successWithResult("custom service");
            }
        };

        CompletableFuture<String> response = service.executeGuardrailsWithAsyncReprompts("chat", OUTPUT_REQUEST);

        assertThat(response)
                .succeedsWithin(Duration.ofSeconds(5))
                .isEqualTo("custom service");
    }

    @Test
    void async_reprompts_translate_the_method_key_and_preserve_the_custom_executor_override() throws Exception {
        var calls = new AtomicInteger();
        var config = OutputGuardrailsConfig.builder()
                .build();
        var custom = new OutputGuardrailExecutor(config, List.of(REJECTING_OUTPUT)) {
            @Override
            public OutputGuardrailResult execute(OutputGuardrailRequest request) {
                calls.incrementAndGet();
                return OutputGuardrailResult.successWithResult("custom executor");
            }
        };
        var service = new DefaultGuardrailService(
                MyAiService.class, Map.of(), Map.of("chat", custom), method -> Optional.of(method.getName()));

        CompletableFuture<String> response =
                service.executeGuardrailsWithAsyncReprompts(method("chat"), OUTPUT_REQUEST);
        CompletableFuture<ChatResponse> other =
                service.executeGuardrailsWithAsyncReprompts(method("other"), OUTPUT_REQUEST);

        assertThat(response)
                .succeedsWithin(Duration.ofSeconds(5))
                .isEqualTo("custom executor");
        assertThat(other)
                .succeedsWithin(Duration.ofSeconds(5))
                .isEqualTo(RESPONSE);
        assertThat(calls).hasValue(1);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void token_stream_preserves_an_explicit_completion_exception_from_a_custom_override(boolean customService) {
        var failure = new CompletionException(new IllegalArgumentException("custom failure"));
        var guardrails = failingGuardrails(customService, failure);
        var context = new AiServiceContext(StreamingAiService.class) {
            @Override
            public GuardrailService guardrailService() {
                return guardrails;
            }
        };
        var service = AiServices.<StreamingAiService>builder(context)
                .streamingChatModel(MockStreamingChatModel.thatResponds("draft"))
                .executeToolsConcurrently(Runnable::run)
                .build();
        var error = new CompletableFuture<Throwable>();

        service.chat("hi")
                .onCompleteResponse(answer -> error.complete(new AssertionError("Unexpected answer")))
                .onError(error::complete)
                .start();

        assertThat(error)
                .succeedsWithin(Duration.ofSeconds(5))
                .isSameAs(failure);
    }

    private static GuardrailService failingGuardrails(boolean customService, RuntimeException failure) {
        if (customService) {
            return new AbstractGuardrailService(StreamingAiService.class, Map.of(), Map.of()) {
                @Override
                public <MethodKey> boolean hasOutputGuardrails(MethodKey method) {
                    return true;
                }

                @Override
                public <MethodKey, T> T executeGuardrails(MethodKey method, OutputGuardrailRequest request) {
                    throw failure;
                }
            };
        } else {
            var config = OutputGuardrailsConfig.builder()
                    .build();
            var executor = new OutputGuardrailExecutor(config, List.of(REJECTING_OUTPUT)) {
                @Override
                public OutputGuardrailResult execute(OutputGuardrailRequest request) {
                    throw failure;
                }
            };
            return new DefaultGuardrailService(
                    StreamingAiService.class,
                    Map.of(),
                    Map.of("chat", executor),
                    method -> Optional.of(method.getName()));
        }
    }

    @Test
    void a_custom_executor_can_opt_into_async_reprompts_and_receive_cancellation() {
        var pending = new CompletableFuture<OutputGuardrailResult>();
        var config = OutputGuardrailsConfig.builder()
                .build();
        var custom = new OutputGuardrailExecutor(config, List.of(REJECTING_OUTPUT)) {
            @Override
            public CompletableFuture<OutputGuardrailResult> executeWithAsyncReprompts(OutputGuardrailRequest request) {
                return pending;
            }
        };
        var service = new DefaultGuardrailService(
                MyAiService.class, Map.of(), Map.of("chat", custom), method -> Optional.empty());

        var response = service.executeGuardrailsWithAsyncReprompts("chat", OUTPUT_REQUEST);

        assertThat(response).isNotDone();
        response.cancel(false);
        assertThat(pending).isCancelled();
    }

    @Test
    void a_method_without_a_key_has_no_guardrails() throws Exception {
        var service = serviceKeyedByMethodName();

        assertThat(service.hasInputGuardrails(method("other"))).isFalse();
        assertThat(service.executeInputGuardrails(method("other"), REQUEST).isSuccess())
                .isTrue();
        assertThat(service.executeInputGuardrailsAsync(method("other"), REQUEST))
                .succeedsWithin(Duration.ofSeconds(5))
                .satisfies(result -> assertThat(result.isSuccess()).isTrue());
    }

    @Test
    void a_method_registered_as_is_needs_no_resolver() throws Exception {
        var chat = method("chat");
        var service = new DefaultGuardrailService(
                MyAiService.class,
                Map.of(
                        chat,
                        InputGuardrailExecutor.builder().guardrails(REJECTING).build()),
                Map.of(),
                method -> Optional.empty());

        assertThat(service.hasInputGuardrails(chat)).isTrue();
        assertThat(service.hasInputGuardrails(method("other"))).isFalse();
    }

    @Test
    void a_subclass_built_with_the_protected_constructor_uses_the_keys_as_is() throws Exception {
        var chat = method("chat");
        var service = new AbstractGuardrailService(
                MyAiService.class,
                Map.of(
                        chat,
                        InputGuardrailExecutor.builder().guardrails(REJECTING).build()),
                Map.of()) {};

        assertThat(service.hasInputGuardrails(chat)).isTrue();
        assertThatThrownBy(() -> service.executeInputGuardrails(chat, REQUEST))
                .isInstanceOf(InputGuardrailException.class);
        assertThat(service.hasInputGuardrails(method("other"))).isFalse();
        assertThat(service.hasInputGuardrails(null)).isFalse();
        assertThat(service.executeInputGuardrails(null, REQUEST).isSuccess()).isTrue();
    }

    @Test
    void a_subclass_built_with_the_protected_constructor_does_not_translate_a_method() throws Exception {
        var service = new AbstractGuardrailService(
                MyAiService.class,
                Map.of(
                        "chat",
                        InputGuardrailExecutor.builder().guardrails(REJECTING).build()),
                Map.of()) {};

        assertThat(service.hasInputGuardrails("chat")).isTrue();
        assertThat(service.hasInputGuardrails(method("chat"))).isFalse();
    }

    @Test
    void the_key_resolver_is_called_once_per_method_for_input_and_output_guardrails() throws Exception {
        var resolverCalls = new AtomicInteger();
        var service = new DefaultGuardrailService(
                MyAiService.class,
                Map.of(
                        "chat",
                        InputGuardrailExecutor.builder().guardrails(REJECTING).build()),
                Map.of(
                        "chat",
                        OutputGuardrailExecutor.builder()
                                .guardrails(REJECTING_OUTPUT)
                                .build()),
                method -> {
                    resolverCalls.incrementAndGet();
                    return Optional.of(method.getName());
                });

        assertThat(service.hasInputGuardrails(method("chat"))).isTrue();
        assertThat(service.hasOutputGuardrails(method("chat"))).isTrue();
        assertThat(service.hasInputGuardrails(method("chat"))).isTrue();
        assertThat(service.hasOutputGuardrails(method("chat"))).isTrue();

        assertThat(resolverCalls).hasValue(1);
    }

    /** A service that records the methods it warns about instead of logging them. */
    private static final class WarningRecordingService extends AbstractGuardrailService {
        private final List<Method> warnedAbout = new CopyOnWriteArrayList<>();

        WarningRecordingService(
                Map<Object, InputGuardrailExecutor> inputGuardrails,
                Map<Object, OutputGuardrailExecutor> outputGuardrails,
                Function<Method, Optional<?>> methodKeyResolver) {
            super(MyAiService.class, inputGuardrails, outputGuardrails, methodKeyResolver);
        }

        @Override
        void warnNoKeyFor(Method method) {
            this.warnedAbout.add(method);
        }
    }

    private static Map<Object, InputGuardrailExecutor> rejectingInputOf(Object key) {
        return Map.of(
                key, InputGuardrailExecutor.builder().guardrails(REJECTING).build());
    }

    private static Map<Object, OutputGuardrailExecutor> rejectingOutputOf(Object key) {
        return Map.of(
                key,
                OutputGuardrailExecutor.builder().guardrails(REJECTING_OUTPUT).build());
    }

    @Test
    void a_method_without_a_key_among_keys_that_are_not_methods_is_warned_about_once() throws Exception {
        var service = new WarningRecordingService(
                rejectingInputOf("chat"), rejectingOutputOf("chat"), method -> Optional.empty());

        assertThat(service.hasInputGuardrails(method("chat"))).isFalse();
        assertThat(service.hasOutputGuardrails(method("chat"))).isFalse();
        assertThat(service.executeInputGuardrails(method("chat"), REQUEST).isSuccess())
                .isTrue();
        assertThat(service.executeInputGuardrailsAsync(method("chat"), REQUEST)).succeedsWithin(Duration.ofSeconds(5));
        assertThat(service.executeOutputGuardrailsAsync(method("chat"), OUTPUT_REQUEST))
                .succeedsWithin(Duration.ofSeconds(5));
        assertThat(service.hasInputGuardrails(method("other"))).isFalse();

        assertThat(service.warnedAbout).containsExactly(method("chat"), method("other"));
    }

    @Test
    void a_subclass_built_with_the_protected_constructor_warns_about_a_method_it_cannot_translate() throws Exception {
        var warnedAbout = new CopyOnWriteArrayList<Method>();
        var service = new AbstractGuardrailService(MyAiService.class, rejectingInputOf("chat"), Map.of()) {
            @Override
            void warnNoKeyFor(Method method) {
                warnedAbout.add(method);
            }
        };

        assertThat(service.hasInputGuardrails("chat")).isTrue();
        assertThat(warnedAbout).isEmpty();

        assertThat(service.hasInputGuardrails(method("chat"))).isFalse();
        assertThat(service.hasInputGuardrails(method("chat"))).isFalse();
        assertThat(warnedAbout).containsExactly(method("chat"));
    }

    @Test
    void a_method_whose_key_is_resolved_is_not_warned_about() throws Exception {
        var service = new WarningRecordingService(
                rejectingInputOf("chat"), Map.of(), method -> Optional.of(method.getName()));

        assertThat(service.hasInputGuardrails(method("chat"))).isTrue();
        assertThat(service.hasInputGuardrails(method("other"))).isFalse();

        assertThat(service.warnedAbout).isEmpty();
    }

    @Test
    void a_method_without_a_key_is_not_warned_about_when_a_registered_key_is_a_method() throws Exception {
        var service = new WarningRecordingService(
                rejectingInputOf(method("chat")), rejectingOutputOf("other"), method -> Optional.empty());

        assertThat(service.hasInputGuardrails(method("chat"))).isTrue();
        assertThat(service.hasOutputGuardrails(method("other"))).isFalse();

        assertThat(service.warnedAbout).isEmpty();
    }

    @Test
    void a_service_without_guardrails_warns_about_nothing() throws Exception {
        var service = new WarningRecordingService(Map.of(), null, method -> Optional.empty());

        assertThat(service.hasInputGuardrails(method("chat"))).isFalse();
        assertThat(service.hasOutputGuardrails(method("chat"))).isFalse();

        assertThat(service.warnedAbout).isEmpty();
    }

    @Test
    void a_failing_key_resolver_fails_a_reactive_stream_of_events() {
        var failure = new IllegalStateException("the key resolver failed");

        assertThat(terminalSignal(reactiveServiceWithKeyResolverFailing(failure).events("hi")))
                .failsWithin(Duration.ofSeconds(5))
                .withThrowableThat()
                .havingRootCause()
                .isSameAs(failure);
    }

    @Test
    void a_failing_key_resolver_fails_a_reactive_stream_of_text_instead_of_throwing() {
        var failure = new IllegalStateException("the key resolver failed");

        Flow.Publisher<String> text =
                reactiveServiceWithKeyResolverFailing(failure).text("hi");

        assertThat(terminalSignal(text))
                .failsWithin(Duration.ofSeconds(5))
                .withThrowableThat()
                .havingRootCause()
                .isSameAs(failure);
    }

    private static ReactiveAiService reactiveServiceWithKeyResolverFailing(RuntimeException failure) {
        var guardrailService = new DefaultGuardrailService(ReactiveAiService.class, Map.of(), Map.of(), method -> {
            throw failure;
        });
        var context = new AiServiceContext(ReactiveAiService.class) {
            @Override
            public GuardrailService guardrailService() {
                return guardrailService;
            }
        };
        return AiServices.<ReactiveAiService>builder(context)
                .streamingChatModel(MockStreamingChatModel.thatResponds("hi"))
                .build();
    }

    private static <T> CompletableFuture<Void> terminalSignal(Flow.Publisher<T> publisher) {
        var terminal = new CompletableFuture<Void>();
        publisher.subscribe(new Flow.Subscriber<T>() {
            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                subscription.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(T item) {}

            @Override
            public void onError(Throwable throwable) {
                terminal.completeExceptionally(throwable);
            }

            @Override
            public void onComplete() {
                terminal.complete(null);
            }
        });
        return terminal;
    }
}
