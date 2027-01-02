package dev.langchain4j.service;

import static dev.langchain4j.service.StreamingTestModels.streamingOnCallingThread;
import static dev.langchain4j.test.mock.MockChatModel.toolCall;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.guardrail.InputGuardrail;
import dev.langchain4j.guardrail.InputGuardrailException;
import dev.langchain4j.guardrail.InputGuardrailResult;
import dev.langchain4j.internal.CurrentInvocation;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import dev.langchain4j.observability.api.event.AiServiceCancelledEvent;
import dev.langchain4j.observability.api.event.AiServiceErrorEvent;
import dev.langchain4j.observability.api.listener.AiServiceCancelledListener;
import dev.langchain4j.observability.api.listener.AiServiceErrorListener;
import dev.langchain4j.test.mock.MockStreamingChatModel;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.api.parallel.Isolated;

/**
 * A failure that happens when a {@link TokenStream} method of an AI Service is called, before the stream starts, is
 * passed to {@link TokenStream#onError} when the stream is started: the method call does not throw it.
 */
// Swaps System.err to read the log, which is process-wide. @Isolated already runs the class alone.
@Isolated
class AiServiceTokenStreamEarlyFailuresTest {

    interface Assistant {

        TokenStream chat(String message);
    }

    interface AssistantWithTwoMessages {

        TokenStream chat(String first, String second);
    }

    interface AssistantWithMemory {

        TokenStream chat(@MemoryId String memoryId, @dev.langchain4j.service.UserMessage String message);
    }

    interface AssistantWithAdaptedType {

        TokenStreamBox chat(String message);
    }

    static class RejectingInputGuardrail implements InputGuardrail {

        @Override
        public InputGuardrailResult validate(UserMessage userMessage) {
            return failure("not allowed");
        }
    }

    private final IllegalArgumentException modelFailure = new IllegalArgumentException("direct model failure");
    private final AtomicInteger responses = new AtomicInteger();
    private final MockStreamingChatModel model = MockStreamingChatModel.thatResponds("unused");
    private final List<Throwable> errors = new CopyOnWriteArrayList<>();
    private final List<AiServiceErrorEvent> errorEvents = new CopyOnWriteArrayList<>();

    @Test
    void should_pass_a_failed_input_guardrail_to_on_error() {
        Assistant assistant = AiServices.builder(Assistant.class)
                .streamingChatModel(model)
                .inputGuardrails(new RejectingInputGuardrail())
                .registerListener((AiServiceErrorListener) errorEvents::add)
                .build();

        TokenStream tokenStream = assistant.chat("Hello");
        tokenStream.onPartialResponse(token -> {}).onError(errors::add).start();

        assertThat(errors)
                .singleElement()
                .isInstanceOf(InputGuardrailException.class)
                .satisfies(error -> assertThat(error.getMessage()).contains("not allowed"));
        assertThat(errorEvents).hasSize(1);
        assertThat(model.requests()).isEmpty();
    }

    @Test
    void should_pass_a_failed_content_retriever_to_on_error() {
        Assistant assistant = AiServices.builder(Assistant.class)
                .streamingChatModel(model)
                .contentRetriever(query -> {
                    throw new IllegalStateException("the vector store is down");
                })
                .registerListener((AiServiceErrorListener) errorEvents::add)
                .build();

        TokenStream tokenStream = assistant.chat("Hello");
        tokenStream.onPartialResponse(token -> {}).onError(errors::add).start();

        assertThat(errors).singleElement().satisfies(error -> assertThat(error).hasMessage("the vector store is down"));
        assertThat(errorEvents).hasSize(1);
        assertThat(model.requests()).isEmpty();
    }

    @Test
    void should_pass_a_configuration_error_of_the_method_to_on_error() {
        AssistantWithTwoMessages assistant = AiServices.builder(AssistantWithTwoMessages.class)
                .streamingChatModel(model)
                .build();

        TokenStream tokenStream = assistant.chat("Hello", "World");
        tokenStream.onPartialResponse(token -> {}).onError(errors::add).start();

        assertThat(errors)
                .singleElement()
                .isInstanceOf(IllegalConfigurationException.class)
                .satisfies(error -> assertThat(error).hasMessageContaining("must be annotated"));
        assertThat(model.requests()).isEmpty();
    }

    @Test
    void should_pass_a_null_memory_id_to_on_error() {
        AssistantWithMemory assistant = AiServices.builder(AssistantWithMemory.class)
                .streamingChatModel(model)
                .chatMemoryProvider(memoryId -> MessageWindowChatMemory.withMaxMessages(10))
                .build();

        TokenStream tokenStream = assistant.chat(null, "Hello");
        tokenStream.onPartialResponse(token -> {}).onError(errors::add).start();

        assertThat(errors)
                .singleElement()
                .isInstanceOf(IllegalArgumentException.class)
                .satisfies(error -> assertThat(error.getMessage()).contains("@MemoryId"));
        assertThat(model.requests()).isEmpty();
    }

    @Test
    void should_pass_an_early_failure_to_on_error_of_an_adapted_token_stream() {
        AssistantWithAdaptedType assistant = AiServices.builder(AssistantWithAdaptedType.class)
                .streamingChatModel(model)
                .inputGuardrails(new RejectingInputGuardrail())
                .build();

        TokenStreamBox box = assistant.chat("Hello");
        box.tokenStream().onPartialResponse(token -> {}).onError(errors::add).start();

        assertThat(errors).singleElement().isInstanceOf(InputGuardrailException.class);
        assertThat(model.requests()).isEmpty();
    }

    @Test
    void should_throw_a_failure_from_before_the_stream_from_start_when_errors_are_ignored() {
        Assistant assistant = AiServices.builder(Assistant.class)
                .streamingChatModel(model)
                .inputGuardrails(new RejectingInputGuardrail())
                .build();

        TokenStream tokenStream = assistant.chat("Hello").onPartialResponse(token -> {}).ignoreErrors();

        assertThatThrownBy(tokenStream::start).isInstanceOf(InputGuardrailException.class);
        assertThat(model.requests()).isEmpty();
    }

    @Test
    void should_throw_a_failure_of_start_from_start_when_errors_are_ignored() {
        Assistant assistant = AiServices.builder(Assistant.class)
                .streamingChatModel(model)
                .chatRequestTransformer(chatRequest -> {
                    throw new IllegalStateException("transformer failed");
                })
                .registerListener((AiServiceErrorListener) errorEvents::add)
                .build();

        TokenStream tokenStream = assistant.chat("Hello").onPartialResponse(token -> {}).ignoreErrors();

        assertThatThrownBy(tokenStream::start)
                .isExactlyInstanceOf(IllegalStateException.class)
                .hasMessage("transformer failed");
        assertThat(errorEvents).hasSize(1);
        assertThat(model.requests()).isEmpty();
    }

    @Test
    void should_throw_from_start_what_the_error_handler_throws_for_a_failure_of_start() {
        Assistant assistant = AiServices.builder(Assistant.class)
                .streamingChatModel(model)
                .chatRequestTransformer(chatRequest -> {
                    throw new IllegalStateException("transformer failed");
                })
                .build();

        TokenStream tokenStream = assistant.chat("Hello").onPartialResponse(token -> {}).onError(error -> {
            errors.add(error);
            throw new IllegalStateException("the error handler failed");
        });

        assertThatThrownBy(tokenStream::start).hasMessage("the error handler failed");
        assertThat(errors).singleElement().satisfies(error -> assertThat(error).hasMessage("transformer failed"));
        assertThat(model.requests()).isEmpty();
    }

    @Test
    void should_throw_from_start_what_the_error_handler_throws_for_a_failure_from_before_the_stream() {
        Assistant assistant = AiServices.builder(Assistant.class)
                .streamingChatModel(model)
                .inputGuardrails(new RejectingInputGuardrail())
                .build();

        TokenStream tokenStream = assistant.chat("Hello").onPartialResponse(token -> {}).onError(error -> {
            errors.add(error);
            throw new IllegalStateException("the error handler failed");
        });

        assertThatThrownBy(tokenStream::start).hasMessage("the error handler failed");
        assertThat(errors).singleElement().isInstanceOf(InputGuardrailException.class);
        assertThat(model.requests()).isEmpty();
    }

    @Test
    void start_rethrows_the_error_handler_failure_for_an_inline_tool_loop_failure() {
        var failure = new IllegalStateException("error handler failed");
        var assistant = AiServices.builder(Assistant.class)
                .streamingChatModel(streamingOnCallingThread(MockStreamingChatModel.thatCallsTool("missing", Map.of())))
                .build();
        var stream = assistant.chat("Call a tool")
                .onError(error -> {
                    errors.add(error);
                    throw failure;
                });

        assertThatThrownBy(stream::start).isSameAs(failure);
        assertThat(errors)
                .singleElement()
                .satisfies(error -> assertThat(error)
                        .isExactlyInstanceOf(RuntimeException.class)
                        .hasMessageContaining("missing"));
    }

    @Test
    void a_late_tool_loop_failure_logs_the_error_handler_failure_without_throwing_it_to_the_model() throws Exception {
        var controlledModel = new AiServiceTokenStreamTest.HandDrivenStreamingChatModel();
        var assistant = AiServices.builder(Assistant.class)
                .streamingChatModel(controlledModel)
                .build();
        assistant.chat("Call a tool")
                .onError(error -> {
                    errors.add(error);
                    throw new IllegalStateException("error handler failed");
                })
                .start();
        var handler = controlledModel.nextCall();
        var response = ChatResponse.builder()
                .aiMessage(AiMessage.from(toolCall("missing", Map.of())))
                .build();

        var log = captureErrorLog(() -> CompletableFuture.runAsync(() -> handler.onCompleteResponse(response))
                .orTimeout(5, SECONDS)
                .join());
        assertThat(log)
                .contains("ERROR", "error handler failed")
                .containsOnlyOnce("...the following error happened");
        assertThat(errors)
                .singleElement()
                .satisfies(error -> assertThat(error)
                        .isExactlyInstanceOf(RuntimeException.class)
                        .hasMessageContaining("missing"));
    }

    @Test
    void ignore_errors_logs_a_direct_model_failure_once_without_delivering_a_response() {
        var stream = streamThrowingDirectly().ignoreErrors();

        var log = captureErrorLog(stream::start);

        assertThat(log)
                .contains("WARN", "direct model failure")
                .containsOnlyOnce("Ignored error");
        assertThat(responses).hasValue(0);
    }

    @Test
    void start_delivers_a_direct_model_failure_to_the_error_handler_once() {
        var stream = streamThrowingDirectly().onError(errors::add);

        assertThatCode(stream::start).doesNotThrowAnyException();
        assertThat(errors)
                .singleElement()
                .isSameAs(modelFailure);
        assertThat(responses).hasValue(0);
    }

    @Test
    void start_rethrows_the_error_handler_failure_after_a_direct_model_failure() {
        var handlerFailure = new IllegalStateException("handler failure");
        var stream = streamThrowingDirectly().onError(error -> {
            errors.add(error);
            throw handlerFailure;
        });

        assertThatThrownBy(stream::start).isSameAs(handlerFailure);
        assertThat(errors)
                .singleElement()
                .isSameAs(modelFailure);
        assertThat(responses).hasValue(0);
    }

    @Test
    void a_model_completion_exception_reaches_the_listener_and_callback_unchanged() throws Exception {
        var failure = new CompletionException(modelFailure);
        var controlled = new AiServiceTokenStreamTest.HandDrivenStreamingChatModel();
        AiServices.builder(Assistant.class)
                .streamingChatModel(controlled)
                .registerListener((AiServiceErrorListener) errorEvents::add)
                .build()
                .chat("Hello")
                .onError(errors::add)
                .start();

        controlled.nextCall().onError(failure);

        assertThat(errors)
                .singleElement()
                .isSameAs(failure);
        assertThat(errorEvents)
                .singleElement()
                .satisfies(event -> assertThat(event.error()).isSameAs(failure));
    }

    @Test
    void a_fatal_error_handler_failure_propagates_to_the_delivering_thread() throws Exception {
        var fatal = new StackOverflowError("simulated");
        // Expose the adapter directly, outside the default chat() method's handler guard.
        var controlled = new AiServiceTokenStreamTest.HandDrivenStreamingChatModel() {
            @Override
            public void chat(ChatRequest request, StreamingChatResponseHandler handler) {
                doChat(request, handler);
            }
        };
        AiServices.builder(Assistant.class)
                .streamingChatModel(controlled)
                .build()
                .chat("Hello")
                .onError(error -> {
                    errors.add(error);
                    throw fatal;
                })
                .start();
        var handler = controlled.nextCall();

        assertThatThrownBy(() -> handler.onError(modelFailure)).isSameAs(fatal);
        assertThat(errors).containsExactly(modelFailure);
    }

    @Test
    void should_throw_from_start_what_the_error_handler_throws_when_the_model_fails_on_the_calling_thread() {
        Assistant assistant = AiServices.builder(Assistant.class)
                .streamingChatModel(
                        streamingOnCallingThread(MockStreamingChatModel.thatFails(new RuntimeException("model failed"))))
                .build();

        TokenStream tokenStream = assistant.chat("Hello").onPartialResponse(token -> {}).onError(error -> {
            errors.add(error);
            throw new IllegalStateException("the error handler failed");
        });

        assertThatThrownBy(tokenStream::start).hasMessage("the error handler failed");
        assertThat(errors).singleElement().satisfies(error -> assertThat(error).hasMessage("model failed"));
    }

    @Test
    void should_not_throw_from_start_what_the_error_handler_throws_when_the_model_fails_on_another_thread() {
        Assistant assistant = AiServices.builder(Assistant.class)
                .streamingChatModel(MockStreamingChatModel.thatFails(new RuntimeException("model failed")))
                .build();
        CompletableFuture<Throwable> handled = new CompletableFuture<>();

        TokenStream tokenStream = assistant.chat("Hello").onPartialResponse(token -> {}).onError(error -> {
            handled.complete(error);
            throw new IllegalStateException("the error handler failed");
        });

        // the model reports on its own thread: what the error handler throws there is logged
        assertThatCode(tokenStream::start).doesNotThrowAnyException();
        assertThat(handled)
                .succeedsWithin(Duration.ofSeconds(5))
                .satisfies(error -> assertThat(error).hasMessage("model failed"));
    }

    @Test
    void should_pass_an_error_of_the_method_call_to_on_error() {
        Assistant assistant = AiServices.builder(Assistant.class)
                .streamingChatModel(model)
                .systemMessageProvider(memoryId -> {
                    throw new AssertionError("system message provider failed");
                })
                .build();

        TokenStream tokenStream = assistant.chat("Hello");
        tokenStream.onPartialResponse(token -> {}).onError(errors::add).start();

        assertThat(errors)
                .singleElement()
                .isExactlyInstanceOf(AssertionError.class)
                .satisfies(error -> assertThat(error).hasMessage("system message provider failed"));
        assertThat(model.requests()).isEmpty();
    }

    @Test
    void should_pass_an_interruption_of_the_method_call_to_on_error_and_keep_the_thread_interrupted() {
        Assistant assistant = AiServices.builder(Assistant.class)
                .streamingChatModel(model)
                .systemMessageProvider(memoryId -> {
                    throw sneakyThrow(new InterruptedException("interrupted"));
                })
                .build();

        try {
            TokenStream tokenStream = assistant.chat("Hello");
            tokenStream.onPartialResponse(token -> {}).onError(errors::add).start();

            assertThat(errors).singleElement().isExactlyInstanceOf(InterruptedException.class);
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void should_pass_an_interruption_of_start_to_on_error_and_keep_the_thread_interrupted() {
        Assistant assistant = AiServices.builder(Assistant.class)
                .streamingChatModel(model)
                .chatRequestTransformer(chatRequest -> {
                    throw sneakyThrow(new InterruptedException("interrupted"));
                })
                .build();

        try {
            assistant.chat("Hello").onPartialResponse(token -> {}).onError(errors::add).start();

            assertThat(errors).singleElement().isExactlyInstanceOf(InterruptedException.class);
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();
        }
        assertThat(model.requests()).isEmpty();
    }

    @Test
    void should_throw_from_start_of_a_failed_invocation_when_not_exactly_one_of_on_error_and_ignore_errors_was_called() {
        Assistant assistant = AiServices.builder(Assistant.class)
                .streamingChatModel(model)
                .inputGuardrails(new RejectingInputGuardrail())
                .build();

        TokenStream neither = assistant.chat("Hello").onPartialResponse(token -> {});
        TokenStream both = assistant.chat("Hello")
                .onPartialResponse(token -> {})
                .onError(errors::add)
                .ignoreErrors();
        TokenStream onErrorTwice = assistant.chat("Hello")
                .onPartialResponse(token -> {})
                .onError(errors::add)
                .onError(errors::add);

        for (TokenStream tokenStream : List.of(neither, both, onErrorTwice)) {
            assertThatThrownBy(tokenStream::start)
                    .isExactlyInstanceOf(IllegalConfigurationException.class)
                    .hasMessage("One of [onError, ignoreErrors] must be invoked on TokenStream exactly 1 time")
                    .satisfies(error ->
                            assertThat(error.getSuppressed()).singleElement().isInstanceOf(InputGuardrailException.class));
        }
        assertThat(errors).isEmpty();
        assertThat(model.requests()).isEmpty();
    }

    @Test
    void should_still_throw_from_start_when_the_handlers_are_set_in_a_wrong_way() {
        Assistant assistant = AiServices.builder(Assistant.class)
                .streamingChatModel(model)
                .build();

        // neither onError nor ignoreErrors
        TokenStream tokenStream = assistant.chat("Hello").onPartialResponse(token -> {});

        assertThatThrownBy(tokenStream::start).isExactlyInstanceOf(IllegalConfigurationException.class);
        assertThat(model.requests()).isEmpty();
    }

    @Test
    void should_not_pass_the_current_invocation_to_the_error_handler_of_a_failed_invocation() {
        Assistant assistant = AiServices.builder(Assistant.class)
                .streamingChatModel(model)
                .inputGuardrails(new RejectingInputGuardrail())
                .build();
        UUID outerInvocationId = UUID.randomUUID();
        List<Optional<UUID>> invocationIdsInErrorHandler = new CopyOnWriteArrayList<>();

        // for example, a tool of another AI Service starts the token stream
        CurrentInvocation.runWithIdOrWithout(outerInvocationId, () -> assistant.chat("Hello")
                .onPartialResponse(token -> {})
                .onError(error -> invocationIdsInErrorHandler.add(Optional.ofNullable(CurrentInvocation.invocationId())))
                .start());

        assertThat(invocationIdsInErrorHandler).containsExactly(Optional.empty());
    }

    @Test
    void should_end_as_cancelled_when_cancelled_while_it_is_prepared() {
        AtomicReference<TokenStream> tokenStream = new AtomicReference<>();
        List<AiServiceCancelledEvent> cancelledEvents = new CopyOnWriteArrayList<>();
        AtomicInteger cancelled = new AtomicInteger();
        Assistant assistant = AiServices.builder(Assistant.class)
                .streamingChatModel(model)
                .chatRequestTransformer(chatRequest -> {
                    tokenStream.get().cancel();
                    throw new IllegalStateException("transformer failed after the cancellation");
                })
                .registerListener((AiServiceErrorListener) errorEvents::add)
                .registerListener((AiServiceCancelledListener) cancelledEvents::add)
                .build();
        tokenStream.set(assistant.chat("Hello")
                .onPartialResponse(token -> {})
                .onCancelled(cancelled::incrementAndGet)
                .onError(errors::add));

        assertThatCode(tokenStream.get()::start).doesNotThrowAnyException();

        assertThat(cancelled).hasValue(1);
        assertThat(cancelledEvents).hasSize(1);
        assertThat(errors).isEmpty();
        assertThat(errorEvents).isEmpty();
        assertThat(model.requests()).isEmpty();
    }

    @SuppressWarnings("unchecked")
    static <E extends Throwable> RuntimeException sneakyThrow(Throwable throwable) throws E {
        throw (E) throwable; // like a checked exception thrown from Kotlin, which does not declare it
    }

    private TokenStream streamThrowingDirectly() {
        var throwingModel = new StreamingChatModel() {
            @Override
            public void chat(ChatRequest request, StreamingChatResponseHandler handler) {
                throw modelFailure;
            }
        };
        return AiServices.builder(Assistant.class)
                .streamingChatModel(throwingModel)
                .build()
                .chat("Hello")
                .onPartialResponse(partial -> responses.incrementAndGet())
                .onCompleteResponse(response -> responses.incrementAndGet());
    }

    static String captureErrorLog(Runnable action) {
        var original = System.err;
        var captured = new ByteArrayOutputStream();
        try (var output = new PrintStream(captured, true, StandardCharsets.UTF_8)) {
            System.setErr(output);
            action.run();
        } finally {
            System.setErr(original);
        }
        return captured.toString(StandardCharsets.UTF_8);
    }
}
