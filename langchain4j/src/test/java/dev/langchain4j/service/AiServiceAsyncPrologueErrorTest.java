package dev.langchain4j.service;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.internal.CurrentInvocation;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.test.mock.MockChatModel;
import dev.langchain4j.test.mock.MockStreamingChatModel;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import org.junit.jupiter.api.Test;

/**
 * Verifies that a failure in the invocation <em>prologue</em> (system/user message prep, prompt-template rendering)
 * is delivered through the returned future/publisher for async and reactive return types, rather than being thrown
 * synchronously at the call site - which would be invisible to a purely-async caller that only attaches
 * {@code .exceptionally()} / {@code onError}.
 */
class AiServiceAsyncPrologueErrorTest {

    interface AsyncAssistant {
        // The template references {{name}}, but there is no matching @V parameter, so rendering the user message
        // fails in the prologue.
        @UserMessage("Hello {{name}}")
        CompletableFuture<String> chat();
    }

    interface ReactiveAssistant {
        @UserMessage("Hello {{name}}")
        Flow.Publisher<String> chat();
    }

    interface AsyncAssistantWithConfigurationErrors {

        // neither parameter is annotated, so the method is configured in a wrong way
        CompletableFuture<String> unannotated(String first, String second);
    }

    interface AsyncAssistantWithMemory {

        CompletableFuture<String> chat(@MemoryId String memoryId, @UserMessage String message);
    }

    interface ReactiveAssistantWithConfigurationErrors {

        // neither parameter is annotated, so the method is configured in a wrong way
        Flow.Publisher<String> unannotated(String first, String second);

        Flow.Publisher<Integer> numbers(String message);
    }

    interface AsyncAssistantWithMessage {

        CompletableFuture<String> chat(String message);
    }

    interface ReactiveAssistantWithMessage {

        Flow.Publisher<String> chat(String message);
    }

    interface ReactiveAssistantWithMemory {

        Flow.Publisher<String> chat(@MemoryId String memoryId, @UserMessage String message);
    }

    @Test
    void async_prologue_failure_is_delivered_via_the_future_not_thrown() throws Exception {
        AsyncAssistant assistant = AiServices.builder(AsyncAssistant.class)
                .chatModel(MockChatModel.thatResponds("hi"))
                .build();

        // Must NOT throw synchronously.
        CompletableFuture<String> future = assistantChatWithoutSyncThrow(assistant);

        assertThat(future).isCompletedExceptionally();
        assertThatThrownBy(() -> future.get(5, SECONDS)).hasMessageContaining("name");
    }

    @Test
    void reactive_prologue_failure_is_delivered_via_onError_not_thrown() throws Exception {
        ReactiveAssistant assistant = AiServices.builder(ReactiveAssistant.class)
                .chatModel(MockChatModel.thatResponds("hi"))
                .build();

        // Must NOT throw synchronously.
        Flow.Publisher<String> publisher = assistantChatWithoutSyncThrow(assistant);

        CompletableFuture<Throwable> onError = new CompletableFuture<>();
        publisher.subscribe(new Flow.Subscriber<>() {
            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                subscription.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(String item) {}

            @Override
            public void onError(Throwable throwable) {
                onError.complete(throwable);
            }

            @Override
            public void onComplete() {
                onError.complete(null);
            }
        });

        assertThat(onError.get(5, SECONDS)).isNotNull().hasMessageContaining("name");
    }

    @Test
    void should_fail_the_future_when_a_parameter_is_not_annotated() {
        MockChatModel model = MockChatModel.thatResponds("unused");
        AsyncAssistantWithConfigurationErrors assistant = AiServices.builder(AsyncAssistantWithConfigurationErrors.class)
                .chatModel(model)
                .build();

        CompletableFuture<String> future = assistant.unannotated("Hello", "World");

        assertThat(future)
                .failsWithin(Duration.ofSeconds(5))
                .withThrowableOfType(ExecutionException.class)
                .havingCause()
                .isInstanceOf(IllegalConfigurationException.class)
                .withMessageContaining("must be annotated");
        assertThat(model.requests()).isEmpty();
    }

    @Test
    void should_fail_the_future_again_when_a_method_with_a_parameter_that_is_not_annotated_is_called_again() {
        MockChatModel model = MockChatModel.thatResponds("unused");
        AsyncAssistantWithConfigurationErrors assistant = AiServices.builder(AsyncAssistantWithConfigurationErrors.class)
                .chatModel(model)
                .build();

        CompletableFuture<String> first = assistant.unannotated("Hello", "World");
        CompletableFuture<String> retry = first.exceptionallyCompose(error -> assistant.unannotated("Hello", "World"));

        assertThat(retry)
                .failsWithin(Duration.ofSeconds(5))
                .withThrowableOfType(ExecutionException.class)
                .havingCause()
                .isInstanceOf(IllegalConfigurationException.class)
                .withMessageContaining("must be annotated");
        assertThat(model.requests()).isEmpty();
    }

    @Test
    void should_fail_the_future_when_the_memory_id_is_null() {
        MockChatModel model = MockChatModel.thatResponds("unused");
        AsyncAssistantWithMemory assistant = AiServices.builder(AsyncAssistantWithMemory.class)
                .chatModel(model)
                .chatMemoryProvider(memoryId -> MessageWindowChatMemory.withMaxMessages(10))
                .build();

        CompletableFuture<String> future = assistant.chat(null, "Hello");

        assertThat(future)
                .failsWithin(Duration.ofSeconds(5))
                .withThrowableOfType(ExecutionException.class)
                .havingCause()
                .isInstanceOf(IllegalArgumentException.class)
                .withMessageContaining("@MemoryId");
        assertThat(model.requests()).isEmpty();
    }

    @Test
    void should_fail_the_publisher_when_a_parameter_is_not_annotated() {
        MockStreamingChatModel model = MockStreamingChatModel.thatResponds("unused");
        ReactiveAssistantWithConfigurationErrors assistant = AiServices.builder(
                        ReactiveAssistantWithConfigurationErrors.class)
                .streamingChatModel(model)
                .build();

        List<Throwable> errors = errorsOf(assistant.unannotated("Hello", "World"));

        assertThat(errors)
                .singleElement()
                .isInstanceOf(IllegalConfigurationException.class)
                .satisfies(error -> assertThat(error).hasMessageContaining("must be annotated"));
        assertThat(model.requests()).isEmpty();
    }

    @Test
    void should_not_pass_the_current_invocation_to_the_subscriber_of_a_failed_publisher() {
        ReactiveAssistantWithConfigurationErrors assistant = AiServices.builder(
                        ReactiveAssistantWithConfigurationErrors.class)
                .streamingChatModel(MockStreamingChatModel.thatResponds("unused"))
                .build();
        Flow.Publisher<String> publisher = assistant.unannotated("Hello", "World");
        List<Optional<UUID>> invocationIdsInOnError = new CopyOnWriteArrayList<>();

        // for example, a tool of another AI Service subscribes
        CurrentInvocation.runWithIdOrWithout(UUID.randomUUID(), () -> publisher.subscribe(new Flow.Subscriber<>() {

            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                subscription.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(String item) {}

            @Override
            public void onError(Throwable throwable) {
                invocationIdsInOnError.add(Optional.ofNullable(CurrentInvocation.invocationId()));
            }

            @Override
            public void onComplete() {}
        }));

        assertThat(invocationIdsInOnError).containsExactly(Optional.empty());
    }

    @Test
    void should_fail_the_publisher_when_the_memory_id_is_null() {
        MockStreamingChatModel model = MockStreamingChatModel.thatResponds("unused");
        ReactiveAssistantWithMemory assistant = AiServices.builder(ReactiveAssistantWithMemory.class)
                .streamingChatModel(model)
                .chatMemoryProvider(memoryId -> MessageWindowChatMemory.withMaxMessages(10))
                .build();

        List<Throwable> errors = errorsOf(assistant.chat(null, "Hello"));

        assertThat(errors)
                .singleElement()
                .isInstanceOf(IllegalArgumentException.class)
                .satisfies(error -> assertThat(error).hasMessageContaining("@MemoryId"));
        assertThat(model.requests()).isEmpty();
    }

    @Test
    void should_throw_when_a_publisher_has_an_unsupported_element_type() {
        ReactiveAssistantWithConfigurationErrors assistant = AiServices.builder(
                        ReactiveAssistantWithConfigurationErrors.class)
                .streamingChatModel(MockStreamingChatModel.thatResponds("unused"))
                .build();

        // no publisher of Integer can be built, so there is nothing to fail through
        assertThatThrownBy(() -> assistant.numbers("Hello")).isInstanceOf(IllegalConfigurationException.class);
    }

    @Test
    void should_fail_the_future_with_an_error_of_the_method_call() {
        MockChatModel model = MockChatModel.thatResponds("unused");
        AsyncAssistantWithMessage assistant = AiServices.builder(AsyncAssistantWithMessage.class)
                .chatModel(model)
                .systemMessageProvider(memoryId -> {
                    throw new AssertionError("system message provider failed");
                })
                .build();

        CompletableFuture<String> future = assistant.chat("Hello");

        assertThat(future)
                .failsWithin(Duration.ofSeconds(5))
                .withThrowableOfType(ExecutionException.class)
                .havingCause()
                .isExactlyInstanceOf(AssertionError.class)
                .withMessage("system message provider failed");
        assertThat(model.requests()).isEmpty();
    }

    @Test
    void should_fail_the_future_with_an_interruption_of_the_method_call_and_keep_the_thread_interrupted() {
        AsyncAssistantWithMessage assistant = AiServices.builder(AsyncAssistantWithMessage.class)
                .chatModel(MockChatModel.thatResponds("unused"))
                .systemMessageProvider(memoryId -> {
                    throw sneakyThrow(new InterruptedException("interrupted"));
                })
                .build();

        CompletableFuture<String> future;
        boolean interrupted;
        try {
            future = assistant.chat("Hello");
        } finally {
            interrupted = Thread.interrupted();
        }

        assertThat(interrupted).isTrue();
        assertThat(future)
                .failsWithin(Duration.ofSeconds(5))
                .withThrowableOfType(ExecutionException.class)
                .havingCause()
                .isExactlyInstanceOf(InterruptedException.class);
    }

    @Test
    void should_fail_the_publisher_with_an_error_of_the_method_call() {
        MockStreamingChatModel model = MockStreamingChatModel.thatResponds("unused");
        ReactiveAssistantWithMessage assistant = AiServices.builder(ReactiveAssistantWithMessage.class)
                .streamingChatModel(model)
                .systemMessageProvider(memoryId -> {
                    throw new AssertionError("system message provider failed");
                })
                .build();

        List<Throwable> errors = errorsOf(assistant.chat("Hello"));

        assertThat(errors)
                .singleElement()
                .isExactlyInstanceOf(AssertionError.class)
                .satisfies(error -> assertThat(error).hasMessage("system message provider failed"));
        assertThat(model.requests()).isEmpty();
    }

    private static List<Throwable> errorsOf(Flow.Publisher<String> publisher) {
        List<Throwable> errors = new CopyOnWriteArrayList<>();
        publisher.subscribe(new Flow.Subscriber<>() {

            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                subscription.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(String item) {}

            @Override
            public void onError(Throwable throwable) {
                errors.add(throwable);
            }

            @Override
            public void onComplete() {}
        });
        return errors;
    }

    private static CompletableFuture<String> assistantChatWithoutSyncThrow(AsyncAssistant assistant) {
        java.util.concurrent.atomic.AtomicReference<CompletableFuture<String>> ref =
                new java.util.concurrent.atomic.AtomicReference<>();
        assertThatCode(() -> ref.set(assistant.chat())).doesNotThrowAnyException();
        return ref.get();
    }

    private static Flow.Publisher<String> assistantChatWithoutSyncThrow(ReactiveAssistant assistant) {
        java.util.concurrent.atomic.AtomicReference<Flow.Publisher<String>> ref =
                new java.util.concurrent.atomic.AtomicReference<>();
        assertThatCode(() -> ref.set(assistant.chat())).doesNotThrowAnyException();
        return ref.get();
    }

    @SuppressWarnings("unchecked")
    private static <E extends Throwable> RuntimeException sneakyThrow(Throwable throwable) throws E {
        throw (E) throwable; // like a checked exception thrown from Kotlin, which does not declare it
    }
}
