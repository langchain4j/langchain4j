package dev.langchain4j.service.tool.policy;

import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.guardrail.ToolInputGuardrail;
import dev.langchain4j.guardrail.ToolInputGuardrailRequest;
import dev.langchain4j.guardrail.ToolInputGuardrailResult;
import dev.langchain4j.invocation.InvocationParameters;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.service.AiServiceStreamingEvent;
import dev.langchain4j.service.AiServiceStreamingEvent.FinalResponseEvent;
import dev.langchain4j.service.AiServiceStreamingEvent.ToolApprovalRequestedEvent;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.Result;
import dev.langchain4j.service.TokenStream;
import dev.langchain4j.service.UserMessage;
import dev.langchain4j.store.memory.chat.ChatMemoryStore;
import dev.langchain4j.store.memory.chat.InMemoryChatMemoryStore;
import dev.langchain4j.test.mock.MockChatModel;
import dev.langchain4j.test.mock.MockStreamingChatModel;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;

/**
 * Runs one tool approval scenario in each of the 4 modes of an AI Service: blocking ({@code Result<String>}),
 * asynchronous ({@code CompletableFuture<Result<String>>}), {@link TokenStream} and reactive
 * ({@code Flow.Publisher<AiServiceStreamingEvent>}). A test scripts the LLM once with {@link #model(Mode, AiMessage...)},
 * builds the AI Service with {@link #service(Mode, Model, Consumer)}, and reads how each invocation ended from an
 * {@link End}: suspended, answered or failed.
 */
final class ToolApprovalHarness {

    static final Duration TIMEOUT = Duration.ofSeconds(10);
    static final String DEFAULT_MEMORY_ID = "default";

    /**
     * Gives a lambda the result factories of {@link ToolInputGuardrail}: they are default methods, which a lambda
     * cannot call.
     */
    static final ToolInputGuardrail INPUT = request -> null;

    private ToolApprovalHarness() {}

    enum Mode {
        BLOCKING,
        ASYNC,
        TOKEN_STREAM,
        REACTIVE;

        boolean isStreaming() {
            return this == TOKEN_STREAM || this == REACTIVE;
        }

        /**
         * Whether the mode reports a failure by throwing from the AI Service method itself.
         */
        boolean isBlocking() {
            return this == BLOCKING;
        }
    }

    interface BlockingAssistant {

        Result<String> chat(@MemoryId String memoryId, @UserMessage String message, InvocationParameters parameters);

        Result<String> resume(
                @MemoryId String memoryId, ToolApprovalResponse response, InvocationParameters parameters);
    }

    interface AsyncAssistant {

        CompletableFuture<Result<String>> chat(
                @MemoryId String memoryId, @UserMessage String message, InvocationParameters parameters);

        CompletableFuture<Result<String>> resume(
                @MemoryId String memoryId, ToolApprovalResponse response, InvocationParameters parameters);
    }

    interface StreamingAssistant {

        TokenStream chat(@MemoryId String memoryId, @UserMessage String message, InvocationParameters parameters);

        TokenStream resume(@MemoryId String memoryId, ToolApprovalResponse response, InvocationParameters parameters);
    }

    interface ReactiveAssistant {

        Flow.Publisher<AiServiceStreamingEvent> chat(
                @MemoryId String memoryId, @UserMessage String message, InvocationParameters parameters);

        Flow.Publisher<AiServiceStreamingEvent> resume(
                @MemoryId String memoryId, ToolApprovalResponse response, InvocationParameters parameters);
    }

    /**
     * The scripted LLM of a mode: a {@link MockChatModel} for the blocking and asynchronous modes, a
     * {@link MockStreamingChatModel} for the streaming ones.
     */
    static final class Model {

        private final @Nullable MockChatModel chatModel;
        private final @Nullable MockStreamingChatModel streamingChatModel;

        private Model(@Nullable MockChatModel chatModel, @Nullable MockStreamingChatModel streamingChatModel) {
            this.chatModel = chatModel;
            this.streamingChatModel = streamingChatModel;
        }

        List<ChatRequest> requests() {
            return (chatModel != null) ? chatModel.requests() : streamingChatModel.requests();
        }

        @Nullable MockChatModel chatModel() {
            return chatModel;
        }

        @Nullable MockStreamingChatModel streamingChatModel() {
            return streamingChatModel;
        }

        ChatRequest request(int index) {
            return requests().get(index);
        }
    }

    /**
     * A model that answers with the given messages, one per request.
     */
    static Model model(Mode mode, AiMessage... steps) {
        return model(mode, List.of(steps));
    }

    /**
     * A model that answers with the given whole responses (with their token usage and finish reason), one per request.
     */
    static Model modelWithResponses(Mode mode, ChatResponse... responses) {
        if (mode.isStreaming()) {
            MockStreamingChatModel streaming = MockStreamingChatModel.thatResponds(responses[0]);
            for (int i = 1; i < responses.length; i++) {
                streaming.thenResponds(responses[i]);
            }
            return new Model(null, streaming);
        }
        MockChatModel blocking = MockChatModel.thatResponds(responses[0]);
        for (int i = 1; i < responses.length; i++) {
            blocking.thenResponds(responses[i]);
        }
        return new Model(blocking, null);
    }

    static Model model(Mode mode, List<AiMessage> steps) {
        return mode.isStreaming()
                ? new Model(null, MockStreamingChatModel.thatResponds(steps))
                : new Model(MockChatModel.thatResponds(steps), null);
    }

    /**
     * Builds an AI Service in the given mode, with the model and a chat memory per memory id in a new
     * {@link InMemoryChatMemoryStore}.
     */
    static Service service(Mode mode, Model model, Consumer<AiServices<?>> configuration) {
        return service(mode, model, new InMemoryChatMemoryStore(), configuration);
    }

    /**
     * Builds an AI Service in the given mode, with the model and a chat memory per memory id in {@code store}.
     */
    static Service service(Mode mode, Model model, ChatMemoryStore store, Consumer<AiServices<?>> configuration) {
        AiServices<?> builder =
                switch (mode) {
                    case BLOCKING -> AiServices.builder(BlockingAssistant.class);
                    case ASYNC -> AiServices.builder(AsyncAssistant.class);
                    case TOKEN_STREAM -> AiServices.builder(StreamingAssistant.class);
                    case REACTIVE -> AiServices.builder(ReactiveAssistant.class);
                };
        if (mode.isStreaming()) {
            builder.streamingChatModel(model.streamingChatModel);
        } else {
            builder.chatModel(model.chatModel);
        }
        builder.chatMemoryProvider(memoryId -> MessageWindowChatMemory.builder()
                .id(memoryId)
                .maxMessages(100)
                .chatMemoryStore(store)
                .build());
        configuration.accept(builder);
        return new Service(mode, builder.build(), store);
    }

    /**
     * An AI Service in one mode.
     */
    static final class Service {

        private final Mode mode;
        private final Object assistant;
        private final ChatMemoryStore store;

        private Service(Mode mode, Object assistant, ChatMemoryStore store) {
            this.mode = mode;
            this.assistant = assistant;
            this.store = store;
        }

        End chat(String message) {
            return chat(DEFAULT_MEMORY_ID, message, new InvocationParameters());
        }

        End chat(String memoryId, String message) {
            return chat(memoryId, message, new InvocationParameters());
        }

        End chat(String memoryId, String message, InvocationParameters parameters) {
            return switch (mode) {
                case BLOCKING -> blocking(() -> ((BlockingAssistant) assistant).chat(memoryId, message, parameters));
                case ASYNC -> async(() -> ((AsyncAssistant) assistant).chat(memoryId, message, parameters));
                case TOKEN_STREAM ->
                    tokenStream(() -> ((StreamingAssistant) assistant).chat(memoryId, message, parameters));
                case REACTIVE -> reactive(() -> ((ReactiveAssistant) assistant).chat(memoryId, message, parameters));
            };
        }

        End resume(ToolApprovalResponse response) {
            return resume(DEFAULT_MEMORY_ID, response, new InvocationParameters());
        }

        End resume(String memoryId, ToolApprovalResponse response) {
            return resume(memoryId, response, new InvocationParameters());
        }

        End resume(String memoryId, ToolApprovalResponse response, InvocationParameters parameters) {
            return switch (mode) {
                case BLOCKING -> blocking(() -> ((BlockingAssistant) assistant).resume(memoryId, response, parameters));
                case ASYNC -> async(() -> ((AsyncAssistant) assistant).resume(memoryId, response, parameters));
                case TOKEN_STREAM ->
                    tokenStream(() -> ((StreamingAssistant) assistant).resume(memoryId, response, parameters));
                case REACTIVE ->
                    reactive(() -> ((ReactiveAssistant) assistant).resume(memoryId, response, parameters));
            };
        }

        /**
         * The messages of the chat memory of the default memory id.
         */
        List<ChatMessage> memory() {
            return memory(DEFAULT_MEMORY_ID);
        }

        List<ChatMessage> memory(String memoryId) {
            return store.getMessages(memoryId);
        }
    }

    /**
     * How an invocation ended: it suspended, it answered, or it failed.
     */
    static final class End {

        private final @Nullable ToolApprovalRequest suspension;
        private final @Nullable ChatResponse finalResponse;
        private final @Nullable Result<String> result;
        private final @Nullable Throwable failure;
        private final boolean failedOnCall;
        private final List<AiServiceStreamingEvent> events;

        private End(
                @Nullable ToolApprovalRequest suspension,
                @Nullable ChatResponse finalResponse,
                @Nullable Result<String> result,
                @Nullable Throwable failure,
                boolean failedOnCall,
                List<AiServiceStreamingEvent> events) {
            this.suspension = suspension;
            this.finalResponse = finalResponse;
            this.result = result;
            this.failure = failure;
            this.failedOnCall = failedOnCall;
            this.events = events;
        }

        static End of(Result<String> result) {
            return new End(result.toolApprovalRequest(), result.finalResponse(), result, null, false, List.of());
        }

        static End failed(Throwable failure, boolean failedOnCall, List<AiServiceStreamingEvent> events) {
            return new End(null, null, null, failure, failedOnCall, events);
        }

        boolean isSuspended() {
            return suspension != null;
        }

        boolean isFailed() {
            return failure != null;
        }

        /**
         * The suspension; fails the test when the invocation did not suspend.
         */
        ToolApprovalRequest suspension() {
            assertThat(failure).as("failure").isNull();
            assertThat(suspension).as("the invocation suspended").isNotNull();
            return suspension;
        }

        /**
         * The text of the final answer; fails the test when the invocation did not answer.
         */
        String answer() {
            assertThat(failure).as("failure").isNull();
            assertThat(suspension).as("suspension").isNull();
            // the content of a Result is the answer after the output guardrails; its final response is the one of the
            // tool loop, before a reprompt
            if (result != null) {
                return result.content();
            }
            return finalResponse.aiMessage().text();
        }

        /**
         * The final response: for a tool that returns immediately, the response with its tool call.
         */
        ChatResponse finalResponse() {
            assertThat(failure).as("failure").isNull();
            assertThat(suspension).as("suspension").isNull();
            return finalResponse;
        }

        /**
         * The failure; fails the test when the invocation did not fail.
         */
        Throwable failure() {
            assertThat(failure).as("the invocation failed").isNotNull();
            return failure;
        }

        /**
         * Whether the failure was thrown by the AI Service method itself (or by {@link TokenStream#start()}), rather
         * than reported through the future, the {@code onError} callback or the subscriber.
         */
        boolean failedOnCall() {
            return failedOnCall;
        }

        /**
         * The {@link Result} of a blocking or asynchronous invocation that did not fail.
         */
        Result<String> result() {
            assertThat(result).as("result").isNotNull();
            return result;
        }

        /**
         * The events of a reactive invocation.
         */
        List<AiServiceStreamingEvent> events() {
            return events;
        }
    }

    static End blocking(Supplier<Result<String>> call) {
        try {
            return End.of(call.get());
        } catch (RuntimeException e) {
            return End.failed(e, true, List.of());
        }
    }

    static End async(Supplier<CompletableFuture<Result<String>>> call) {
        CompletableFuture<Result<String>> future;
        try {
            future = call.get();
        } catch (RuntimeException e) {
            throw new AssertionError("A non-blocking call threw instead of failing through its future or handler", e);
        }
        try {
            return End.of(future.get(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS));
        } catch (ExecutionException e) {
            return End.failed(e.getCause(), false, List.of());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        } catch (TimeoutException e) {
            throw new AssertionError("The invocation did not end within " + TIMEOUT, e);
        }
    }

    static End tokenStream(Supplier<TokenStream> call) {
        CompletableFuture<End> end = new CompletableFuture<>();
        TokenStream tokenStream;
        try {
            tokenStream = call.get();
        } catch (RuntimeException e) {
            // the AI Service method only builds the stream, and checks its arguments and configuration before that
            return End.failed(e, true, List.of());
        }
        try {
            tokenStream
                    .onPartialResponse(ignored -> {})
                    .onToolApprovalRequested(
                            request -> end.complete(new End(request, null, null, null, false, List.of())))
                    .onCompleteResponse(
                            response -> end.complete(new End(null, response, null, null, false, List.of())))
                    .onError(error -> end.complete(End.failed(error, false, List.of())))
                    .start();
        } catch (RuntimeException e) {
            throw new AssertionError("A non-blocking call threw instead of failing through its future or handler", e);
        }
        return await(end);
    }

    static End reactive(Supplier<Flow.Publisher<AiServiceStreamingEvent>> call) {
        Flow.Publisher<AiServiceStreamingEvent> publisher;
        try {
            publisher = call.get();
        } catch (RuntimeException e) {
            throw new AssertionError("A non-blocking call threw instead of failing through its future or handler", e);
        }
        List<AiServiceStreamingEvent> events = new CopyOnWriteArrayList<>();
        CompletableFuture<End> end = new CompletableFuture<>();
        publisher.subscribe(new Flow.Subscriber<>() {

            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                subscription.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(AiServiceStreamingEvent event) {
                events.add(event);
            }

            @Override
            public void onError(Throwable error) {
                end.complete(End.failed(error, false, List.copyOf(events)));
            }

            @Override
            public void onComplete() {
                AiServiceStreamingEvent last = events.isEmpty() ? null : events.get(events.size() - 1);
                if (last instanceof ToolApprovalRequestedEvent suspended) {
                    end.complete(new End(suspended.toolApprovalRequest(), null, null, null, false, List.copyOf(events)));
                } else if (last instanceof FinalResponseEvent answered) {
                    end.complete(new End(null, answered.chatResponse(), null, null, false, List.copyOf(events)));
                } else {
                    end.complete(End.failed(
                            new IllegalStateException("The stream completed without a final event: " + events),
                            false,
                            List.copyOf(events)));
                }
            }
        });
        return await(end);
    }

    private static End await(CompletableFuture<End> end) {
        try {
            return end.get(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        } catch (ExecutionException e) {
            throw new AssertionError(e.getCause());
        } catch (TimeoutException e) {
            throw new AssertionError("The invocation did not end within " + TIMEOUT, e);
        }
    }

    /**
     * The tool results at the end of a request to the LLM: the results of the round before it, in order.
     */
    static List<ToolExecutionResultMessage> lastToolResults(ChatRequest request) {
        List<ChatMessage> messages = request.messages();
        int first = messages.size();
        while (first > 0 && messages.get(first - 1) instanceof ToolExecutionResultMessage) {
            first--;
        }
        List<ToolExecutionResultMessage> results = new ArrayList<>();
        for (ChatMessage message : messages.subList(first, messages.size())) {
            results.add((ToolExecutionResultMessage) message);
        }
        return results;
    }

    /**
     * The texts of {@link #lastToolResults(ChatRequest)}.
     */
    static List<String> lastToolResultTexts(ChatRequest request) {
        return lastToolResults(request).stream()
                .map(ToolExecutionResultMessage::text)
                .toList();
    }

    /**
     * A policy that decides every call with {@code decision}, records what it was asked, and works in every mode.
     */
    static RecordingPolicy policy(Function<ToolExecutionRequest, ToolCallPolicyDecision> decision) {
        return new RecordingPolicy(decision);
    }

    static final class RecordingPolicy implements ToolCallPolicy {

        final List<ToolCallPolicyRequest> requests = new CopyOnWriteArrayList<>();
        private final Function<ToolExecutionRequest, ToolCallPolicyDecision> decision;

        private RecordingPolicy(Function<ToolExecutionRequest, ToolCallPolicyDecision> decision) {
            this.decision = decision;
        }

        @Override
        public ToolCallPolicyResult decide(ToolCallPolicyRequest request) {
            requests.add(request);
            return ToolCallPolicyResult.from(
                    request.toolCalls().stream().map(RequestedToolCall::toolExecutionRequest).map(decision).toList());
        }

        @Override
        public CompletableFuture<ToolCallPolicyResult> decideAsync(ToolCallPolicyRequest request) {
            try {
                return CompletableFuture.completedFuture(decide(request));
            } catch (Throwable e) {
                return CompletableFuture.failedFuture(e);
            }
        }

        /**
         * The calls the policy was asked about, in all rounds, in order.
         */
        List<ToolExecutionRequest> askedCalls() {
            return requests.stream()
                    .flatMap(request -> request.toolCalls().stream().map(RequestedToolCall::toolExecutionRequest))
                    .toList();
        }
    }

    /**
     * A tool input guardrail that validates with {@code validate}, in every mode.
     */
    static ToolInputGuardrail inputGuardrail(Function<ToolInputGuardrailRequest, ToolInputGuardrailResult> validate) {
        return new ToolInputGuardrail() {

            @Override
            public ToolInputGuardrailResult validate(ToolInputGuardrailRequest request) {
                return validate.apply(request);
            }

            @Override
            public CompletableFuture<ToolInputGuardrailResult> validateAsync(ToolInputGuardrailRequest request) {
                try {
                    return CompletableFuture.completedFuture(validate(request));
                } catch (Throwable e) {
                    return CompletableFuture.failedFuture(e);
                }
            }
        };
    }
}
