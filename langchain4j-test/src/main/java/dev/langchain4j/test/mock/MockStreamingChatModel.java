package dev.langchain4j.test.mock;

import static dev.langchain4j.internal.InternalStreamingChatResponseHandlerUtils.onCompleteResponse;
import static dev.langchain4j.internal.InternalStreamingChatResponseHandlerUtils.onCompleteToolCall;
import static dev.langchain4j.internal.InternalStreamingChatResponseHandlerUtils.onPartialResponse;
import static dev.langchain4j.internal.InternalStreamingChatResponseHandlerUtils.onPartialThinking;
import static dev.langchain4j.internal.InternalStreamingChatResponseHandlerUtils.onPartialToolCall;
import static dev.langchain4j.internal.InternalStreamingChatResponseHandlerUtils.withLoggingExceptions;
import static dev.langchain4j.internal.Utils.isNullOrBlank;
import static dev.langchain4j.internal.ValidationUtils.ensureNotEmpty;
import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;
import static java.util.Objects.requireNonNull;

import dev.langchain4j.Experimental;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.model.chat.Capability;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.listener.ChatModelListener;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatModelStreamingEvent;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.CompleteResponse;
import dev.langchain4j.model.chat.response.CompleteToolCall;
import dev.langchain4j.model.chat.response.PartialResponse;
import dev.langchain4j.model.chat.response.PartialThinking;
import dev.langchain4j.model.chat.response.PartialToolCall;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import dev.langchain4j.model.chat.response.StreamingHandle;
import dev.langchain4j.model.output.FinishReason;
import dev.langchain4j.model.output.TokenUsage;
import dev.langchain4j.test.mock.ScriptedResponses.Step;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Flow.Publisher;
import java.util.concurrent.Flow.Subscriber;
import java.util.concurrent.Flow.Subscription;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.function.Supplier;
import mutiny.zero.BackpressureStrategy;
import mutiny.zero.Tube;
import mutiny.zero.TubeConfiguration;
import mutiny.zero.ZeroPublisher;
import org.jspecify.annotations.Nullable;

/**
 * A {@link StreamingChatModel} for tests: it needs no network, streams the answers the test tells it to, and records
 * the requests it receives.
 * <p>
 * Script the answers step by step, one step per request. For example, a model that first calls a tool and then streams
 * text:
 * <pre>{@code
 * MockStreamingChatModel model = MockStreamingChatModel.thatCallsTool("cancelBooking", Map.of("bookingNumber", "MS-777"))
 *         .thenResponds("Booking MS-777 is cancelled.");
 * }</pre>
 * To control exactly which tokens are streamed, use {@link #thatStreams(String...)}. To test a stream that
 * breaks, let a response fail after its tokens:
 * <pre>{@code
 * MockStreamingChatModel model = MockStreamingChatModel.thatStreams("Hel", "lo")
 *         .andFails(new RuntimeException("connection reset"));
 * }</pre>
 * Every {@code that...} method creates a mock with its first step (one step per message for the message-list forms),
 * and every {@code then...} method adds a step. Each step answers exactly one request. A request after the last step
 * gets an {@link IllegalStateException} in {@code onError} that shows the request, so a test notices when the code
 * calls the model more often than the script expects, unless the code under test handles the error itself. To answer
 * every further request with the last step, end the script with {@link #thenRepeats()}, for example
 * {@code MockStreamingChatModel.thatResponds("Hello!").thenRepeats()}. A step can compute its answer from the request
 * with {@link #thatResponds(Function)}.
 * <p>
 * An answer is streamed the way a provider streams it: first its thinking, then its text, then its tool calls, each
 * tool call as partial tool calls followed by the complete tool call. Text, thinking and tool call arguments are
 * streamed in word-like tokens, the way a tokenizer splits text before it encodes it: a word with the space before it,
 * up to three digits of a number, a run of punctuation, or whitespace. So {@code "Hello, world!"} is streamed as
 * {@code "Hello"}, {@code ","}, {@code " world"} and {@code "!"}, and {@code "Order 12345"} as {@code "Order"},
 * {@code " "}, {@code "123"} and {@code "45"}. Chinese and Japanese text, written without spaces between words, is
 * streamed one character per token. The complete response reports what a provider reports: the model name of the
 * request, and the finish reason {@link FinishReason#TOOL_EXECUTION} for an answer with tool calls, otherwise
 * {@link FinishReason#STOP}. To report token usage in every response, use {@link #withTokenUsage(TokenUsage)}. To
 * report anything else, for example {@link FinishReason#LENGTH} or a different token usage per step, give the whole
 * response: {@link #thatResponds(ChatResponse)}.
 * <p>
 * By default, the mock reports no capabilities. To test code that checks the capabilities of a model, for example a
 * {@code RoutingStreamingChatModel} that sends a request with a JSON schema response format only to the models that
 * support it, use {@code withSupportedCapabilities(Capability.RESPONSE_FORMAT_JSON_SCHEMA)}.
 * <p>
 * Like a provider, the mock produces its answer on its own thread. {@code chat(request, handler)} returns immediately
 * and calls the handler on another thread, also for a failure, so a test has to wait for {@code onCompleteResponse} or
 * {@code onError}, for example with a {@code CompletableFuture}. The {@code Publisher} returned by
 * {@code chat(request)} produces its events on a new thread for each subscription and delivers each one only after the
 * subscriber requested it, either on that thread or, for an event that was waiting, on the thread that requests it.
 * Each subscription to that {@code Publisher} is one request: the mock records the request and takes the next step when
 * the {@code Publisher} is subscribed to, not when {@code chat(request)} returns, so a retry that subscribes again gets
 * the next step.
 * <p>
 * A mock remembers which steps were taken and which requests it received, so create a new one for each test. A mock
 * shared between tests, for example as a bean, fails with a clear message as soon as its script runs out, unless the
 * script ends with {@link #thenRepeats()}. The steps are taken in the order the requests arrive. A mock keeps every
 * request it receives, so it is not meant for load tests or other long runs.
 */
@Experimental
public class MockStreamingChatModel implements StreamingChatModel {

    private static final String MOCK_NAME = "MockStreamingChatModel";
    private static final TubeConfiguration UNBOUNDED_BUFFER =
            new TubeConfiguration().withBackpressureStrategy(BackpressureStrategy.UNBOUNDED_BUFFER);

    private final ScriptedResponses script;
    private final RecordedRequests<ChatRequest> requests = new RecordedRequests<>("chat");
    private List<ChatModelListener> listeners = List.of();
    private Set<Capability> supportedCapabilities = Set.of();

    MockStreamingChatModel(List<Step> steps) {
        this.script = new ScriptedResponses(MOCK_NAME, steps);
    }

    /**
     * Adds a step: the next request is answered by streaming the given text, in word-like tokens.
     *
     * @throws IllegalArgumentException if the text is empty, see {@link #thatResponds(String)}
     * @throws IllegalStateException    if the script already ends with {@link #thenRepeats()}
     */
    public MockStreamingChatModel thenResponds(String text) {
        return thenResponds(AiMessage.from(text));
    }

    /**
     * Adds a step: the next request is answered by streaming exactly the given tokens, which together make up one
     * answer. Each argument is one token; to split a text into word-like tokens, use {@link #thenResponds(String)}.
     * Without tokens, nothing is streamed and the answer has no text.
     *
     * @throws IllegalArgumentException if a token is empty
     * @throws IllegalStateException    if the script already ends with {@link #thenRepeats()}
     */
    public MockStreamingChatModel thenStreams(String... tokens) {
        script.add(Step.streaming(tokens));
        return this;
    }

    /**
     * Adds a step: the next request is answered by streaming exactly the given tokens, see
     * {@link #thenStreams(String...)}.
     *
     * @throws IllegalArgumentException if a token is empty
     * @throws IllegalStateException    if the script already ends with {@link #thenRepeats()}
     */
    public MockStreamingChatModel thenStreams(List<String> tokens) {
        return thenStreams(ensureNotNull(tokens, "tokens").toArray(String[]::new));
    }

    /**
     * Adds a step: the next request is answered by streaming the given message, in word-like tokens.
     *
     * @throws IllegalArgumentException if the text of the message is empty, see {@link #thatResponds(String)}
     * @throws IllegalStateException    if the script already ends with {@link #thenRepeats()}
     */
    public MockStreamingChatModel thenResponds(AiMessage aiMessage) {
        script.add(Step.responding(ensureNotEmptyText(aiMessage)));
        return this;
    }

    /**
     * Adds a step: the next request is answered by streaming the message of the given response, in word-like
     * tokens, and completing with exactly that response, including its metadata, for example its token usage. Only tool
     * calls without an id get the next id of the mock, see {@link MockChatModel#toolCall(String, Map)}.
     *
     * @throws IllegalStateException if the script already ends with {@link #thenRepeats()}
     */
    public MockStreamingChatModel thenResponds(ChatResponse chatResponse) {
        script.add(Step.responding(chatResponse));
        return this;
    }

    /**
     * Adds a step: the next request is answered with a call of the given tool.
     *
     * @param toolName  the name of the tool
     * @param arguments the arguments of the tool, by name
     * @throws IllegalStateException if the script already ends with {@link #thenRepeats()}
     */
    public MockStreamingChatModel thenCallsTool(String toolName, Map<String, ?> arguments) {
        return thenCallsTool(toolName, MockChatModel.toJson(arguments));
    }

    /**
     * Adds a step: the next request is answered with a call of the given tool. Use it for arguments that cannot be
     * given as a map, for example invalid JSON.
     *
     * @param toolName      the name of the tool
     * @param jsonArguments the arguments of the tool, as JSON
     * @throws IllegalStateException if the script already ends with {@link #thenRepeats()}
     */
    public MockStreamingChatModel thenCallsTool(String toolName, String jsonArguments) {
        script.add(Step.callingTool(toolName, jsonArguments));
        return this;
    }

    /**
     * Adds a step: the next request fails with the given exception before anything is streamed. To let a response fail
     * after its tokens, use {@link #andFails(RuntimeException)}.
     *
     * @throws IllegalStateException if the script already ends with {@link #thenRepeats()}
     */
    public MockStreamingChatModel thenFails(RuntimeException exception) {
        script.add(Step.failing(exception));
        return this;
    }

    /**
     * Makes the response of the last step fail after its thinking and text were streamed, the way a broken connection
     * does: the handler gets the partial responses and then the error, but no tool calls and no complete response. It
     * does not add a step: to let the next request fail before anything is streamed, use
     * {@link #thenFails(RuntimeException)}.
     *
     * @throws IllegalStateException if the last step already fails, computes its answer or has no text or thinking to
     *                               stream, if the mock already answered the last step, or if the script already ends
     *                               with {@link #thenRepeats()}
     */
    public MockStreamingChatModel andFails(RuntimeException exception) {
        script.failLastAfterTokens(exception);
        return this;
    }

    /**
     * Answers every further request with the last step of the script. Only the last step repeats; the script does not
     * start over. A last step that computes its answer computes it again for each request. Without it, a request after
     * the last step fails. It must be the last call of the script.
     * <p>
     * A step that calls a tool cannot repeat. To test a model that keeps calling a tool, for example the limit set with
     * {@code maxToolCallingRoundTrips}, compute the answer:
     * {@code thatResponds(request -> AiMessage.from(MockChatModel.toolCall("getWeather", Map.of()))).thenRepeats()}.
     *
     * @throws IllegalStateException if the last step calls a tool, because an AI Service would then call the tool again
     *                               and again, or if the script already ends with {@code thenRepeats()}
     */
    public MockStreamingChatModel thenRepeats() {
        script.repeatLastStep();
        return this;
    }

    /**
     * Reports the given token usage in the response to every request, except for a step that gives the whole response:
     * that one reports exactly its own token usage. For different token usages per step, give the whole responses, see
     * {@link #thenResponds(ChatResponse)}.
     *
     * @param tokenUsage the token usage, or {@code null} for no token usage, which is also the default
     */
    public MockStreamingChatModel withTokenUsage(@Nullable TokenUsage tokenUsage) {
        script.defaultTokenUsage(tokenUsage);
        return this;
    }

    /**
     * Answers with the tool calls exactly as scripted: a tool call without an id reaches the caller without an id, as
     * from a provider that sends no tool call ids. By default, the mock gives such a call the next id of the mock, see
     * {@link MockChatModel#toolCall(String, Map)}. Two calls of the same tool with the same arguments and no id are then
     * equal, which lets a test check how the caller tells them apart.
     */
    public MockStreamingChatModel withToolCallIdsAsGiven() {
        script.toolCallIdsAsGiven();
        return this;
    }

    /**
     * Notifies the given listeners of each call, like a real model does.
     */
    public MockStreamingChatModel withListeners(ChatModelListener... listeners) {
        this.listeners = List.of(listeners);
        return this;
    }

    /**
     * Notifies the given listeners of each call, like a real model does.
     */
    public MockStreamingChatModel withListeners(List<ChatModelListener> listeners) {
        this.listeners = List.copyOf(listeners);
        return this;
    }

    /**
     * Reports the given capabilities from {@link #supportedCapabilities()}, like a model that supports them. For
     * example, with {@link Capability#RESPONSE_FORMAT_JSON_SCHEMA}, a {@code RoutingStreamingChatModel} can send a
     * request with a JSON schema response format to this mock. The mock only reports the capabilities: it still
     * answers with the steps of its script, and it does not check the requests or the answers against the
     * capabilities.
     */
    public MockStreamingChatModel withSupportedCapabilities(Capability... capabilities) {
        this.supportedCapabilities = Set.copyOf(Arrays.asList(ensureNotNull(capabilities, "capabilities")));
        return this;
    }

    /**
     * Reports the given capabilities from {@link #supportedCapabilities()}, see
     * {@link #withSupportedCapabilities(Capability...)}.
     */
    public MockStreamingChatModel withSupportedCapabilities(Set<Capability> capabilities) {
        this.supportedCapabilities = Set.copyOf(ensureNotNull(capabilities, "capabilities"));
        return this;
    }

    @Override
    public List<ChatModelListener> listeners() {
        return listeners;
    }

    @Override
    public Set<Capability> supportedCapabilities() {
        return supportedCapabilities;
    }

    /**
     * Emits {@link PartialThinking} and {@link PartialResponse} events, then {@link PartialToolCall} and
     * {@link CompleteToolCall} events, then the {@link CompleteResponse}. They are produced on a new thread for each
     * subscription, and each one is delivered only after the subscriber requested it, either on that thread or, for an
     * event that was waiting, on the thread that requests it. A failure is reported with {@code onError}, never thrown.
     */
    @Override
    public Publisher<ChatModelStreamingEvent> doChat(ChatRequest chatRequest) {
        return subscriber -> {
            DeliveryCounter counter = new DeliveryCounter(requireNonNull(subscriber, "subscriber"));
            ZeroPublisher.<ChatModelStreamingEvent>create(UNBOUNDED_BUFFER, tube -> {
                        Step step = takeStep(chatRequest);
                        MockThreads.newThreadPerTask(MOCK_NAME)
                                .execute(() -> counter.emit(tube, () -> script.answer(step, chatRequest)));
                    })
                    .subscribe(counter);
        };
    }

    private Step takeStep(ChatRequest chatRequest) {
        try {
            return script.take(requests, chatRequest);
        } catch (RuntimeException e) {
            return Step.failing(e); // a null request, reported like every other failure
        }
    }

    /**
     * Forwards the signals of one subscription and gives it its terminal signal, {@code onComplete} or {@code onError},
     * only once the last event of the answer was delivered. A tube reports a failure at once, before the events it
     * still holds for a subscriber that has not requested them yet, and its delayed completion can be missed while
     * another thread delivers the last event, so the mock leaves neither of them to the tube.
     */
    private static final class DeliveryCounter implements Subscriber<ChatModelStreamingEvent> {

        private final Subscriber<? super ChatModelStreamingEvent> subscriber;
        private final AtomicLong undelivered = new AtomicLong();
        private volatile @Nullable Tube<ChatModelStreamingEvent> tube;
        private volatile @Nullable Throwable failure;

        private DeliveryCounter(Subscriber<? super ChatModelStreamingEvent> subscriber) {
            this.subscriber = subscriber;
        }

        private void emit(Tube<ChatModelStreamingEvent> tube, Supplier<Step> answer) {
            List<ChatModelStreamingEvent> events;
            Step step;
            try {
                step = answer.get();
                events = toEvents(step);
            } catch (RuntimeException | Error e) {
                tube.fail(e); // for example an AssertionError thrown by a function that computes the answer
                return;
            }
            if (events.isEmpty()) {
                terminate(tube, step.failure());
                return;
            }
            this.tube = tube;
            this.failure = step.failure();
            // set before the first event is sent, so that only the delivery of the last event brings it to 0
            undelivered.set(events.size());
            events.forEach(tube::send);
        }

        private static void terminate(Tube<ChatModelStreamingEvent> tube, @Nullable Throwable failure) {
            if (failure == null) {
                tube.complete();
            } else {
                tube.fail(failure); // a failure needs no demand, like a provider's error response
            }
        }

        @Override
        public void onSubscribe(Subscription subscription) {
            subscriber.onSubscribe(subscription);
        }

        @Override
        public void onNext(ChatModelStreamingEvent event) {
            subscriber.onNext(event);
            Tube<ChatModelStreamingEvent> target = tube;
            if (undelivered.decrementAndGet() == 0 && target != null) {
                terminate(target, failure);
            }
        }

        @Override
        public void onError(Throwable error) {
            subscriber.onError(error);
        }

        @Override
        public void onComplete() {
            subscriber.onComplete();
        }
    }

    /**
     * The events of a step, without the failure that follows them, if any.
     */
    private static List<ChatModelStreamingEvent> toEvents(Step step) {
        List<ChatModelStreamingEvent> events = new ArrayList<>();
        step.thinkingTokens().forEach(token -> events.add(new PartialThinking(token)));
        step.tokens().forEach(token -> events.add(new PartialResponse(token)));
        if (step.failure() == null) {
            List<ToolExecutionRequest> toolCalls = step.aiMessage().toolExecutionRequests();
            for (int i = 0; i < toolCalls.size(); i++) {
                events.addAll(partialToolCalls(i, toolCalls.get(i)));
                events.add(new CompleteToolCall(i, toolCalls.get(i)));
            }
            events.add(new CompleteResponse(step.response()));
        }
        return events;
    }

    private static List<PartialToolCall> partialToolCalls(int index, ToolExecutionRequest toolCall) {
        if (isNullOrBlank(toolCall.name())) {
            return List.of(); // a partial tool call needs a name, which a hand-written tool call may not have
        }
        return ScriptedResponses.splitIntoTokens(toolCall.arguments()).stream()
                .map(token -> PartialToolCall.builder()
                        .index(index)
                        .id(toolCall.id())
                        .name(toolCall.name())
                        .partialArguments(token)
                        .build())
                .toList();
    }

    @Override
    public void doChat(ChatRequest chatRequest, StreamingChatResponseHandler handler) {
        Step step = takeStep(chatRequest);
        MockThreads.newThreadPerTask(MOCK_NAME).execute(() -> {
            Throwable failure;
            try {
                failure = stream(script.answer(step, chatRequest), handler);
            } catch (RuntimeException | Error e) {
                // without it, this thread would end without a final call, and a test waiting for one would hang
                failure = e;
            }
            if (failure != null) {
                // outside the try, so that an Error thrown by onError itself does not lead to a second onError
                Throwable error = failure;
                withLoggingExceptions(() -> handler.onError(error));
            }
        });
    }

    /**
     * Calls the handler for each event of the step, and returns the failure to report with {@code onError}: the
     * failure of the step, or {@code null} if it has none or the handler cancelled the stream.
     */
    private static @Nullable RuntimeException stream(Step step, StreamingChatResponseHandler handler) {
        StreamingHandle streamingHandle = new SimpleStreamingHandle();
        for (ChatModelStreamingEvent event : toEvents(step)) {
            if (streamingHandle.isCancelled()) {
                return null;
            }
            if (event instanceof PartialThinking partialThinking) {
                onPartialThinking(handler, partialThinking.text(), streamingHandle);
            } else if (event instanceof PartialResponse partialResponse) {
                onPartialResponse(handler, partialResponse.text(), streamingHandle);
            } else if (event instanceof PartialToolCall partialToolCall) {
                onPartialToolCall(handler, partialToolCall, streamingHandle);
            } else if (event instanceof CompleteToolCall completeToolCall) {
                onCompleteToolCall(handler, completeToolCall);
            } else if (event instanceof CompleteResponse completeResponse) {
                onCompleteResponse(handler, completeResponse.chatResponse());
            }
        }
        return streamingHandle.isCancelled() ? null : step.failure();
    }

    /**
     * A copy of the requests received so far, in the order they arrived.
     */
    public List<ChatRequest> requests() {
        return requests.all();
    }

    /**
     * The only request received so far. To check it, for example:
     * {@code LangChain4jAssertions.assertThat(model.request()).hasLastUserMessageContaining("MS-777")}.
     *
     * @throws IllegalStateException if the mock received no request or several requests
     */
    public ChatRequest request() {
        return requests.only();
    }

    /**
     * The last request received so far. For example, the request that follows the tool results.
     *
     * @throws IllegalStateException if the mock received no request
     */
    public ChatRequest lastRequest() {
        return requests.last();
    }

    private static class SimpleStreamingHandle implements StreamingHandle {

        private volatile boolean isCancelled;

        @Override
        public void cancel() {
            isCancelled = true;
        }

        @Override
        public boolean isCancelled() {
            return isCancelled;
        }
    }

    /**
     * A model that answers the first request by streaming the given text, in word-like tokens. Add the next steps
     * with {@code then...} methods, or answer every request with this text:
     * {@code thatResponds("Hello!").thenRepeats()}.
     * To control exactly which tokens are streamed, use {@link #thatStreams(String...)}.
     * <p>
     * The text cannot be empty: a provider that streams no text completes with no text ({@code null}), not with
     * {@code ""}. To stream an answer without text, use {@link #thatStreams(String...)} without tokens. To complete
     * with exactly {@code ""} anyway, give the whole response: {@link #thatResponds(ChatResponse)}.
     *
     * @throws IllegalArgumentException if the text is empty
     */
    public static MockStreamingChatModel thatResponds(String text) {
        return thatResponds(AiMessage.from(text));
    }

    /**
     * A model that answers the first request by streaming exactly the given tokens, which together make up one answer:
     * {@code thatStreams("Hel", "lo")} streams {@code "Hel"} and then {@code "lo"}, and completes with {@code "Hello"}.
     * Each argument is one token, so {@code thatStreams("Hello, world!")} streams one token; to split a text into
     * word-like tokens, use {@link #thatResponds(String)}. Without tokens, nothing is streamed and the answer has no
     * text. Add the next steps with {@code then...} methods.
     *
     * @throws IllegalArgumentException if a token is empty
     */
    public static MockStreamingChatModel thatStreams(String... tokens) {
        return new MockStreamingChatModel(List.of(Step.streaming(tokens)));
    }

    /**
     * A model that answers the first request by streaming exactly the given tokens, see
     * {@link #thatStreams(String...)}.
     *
     * @throws IllegalArgumentException if a token is empty
     */
    public static MockStreamingChatModel thatStreams(List<String> tokens) {
        return thatStreams(ensureNotNull(tokens, "tokens").toArray(String[]::new));
    }

    /**
     * A model that streams the given messages in order, one per request, in word-like tokens. Add further steps
     * with {@code then...} methods. Use it for answers that {@link #thatCallsTool(String, Map)} cannot express, for
     * example several tool calls in one answer, built with {@link MockChatModel#toolCall(String, Map)}.
     *
     * @throws IllegalArgumentException if no message is given, or if the text of a message is empty, see
     *                                  {@link #thatResponds(String)}
     */
    public static MockStreamingChatModel thatResponds(AiMessage... aiMessages) {
        return thatResponds(Arrays.asList(ensureNotNull(aiMessages, "aiMessages")));
    }

    /**
     * A model that streams the given messages in order, one per request, in word-like tokens. Add further steps
     * with {@code then...} methods.
     *
     * @throws IllegalArgumentException if the list is empty, or if the text of a message is empty, see
     *                                  {@link #thatResponds(String)}
     */
    public static MockStreamingChatModel thatResponds(List<AiMessage> aiMessages) {
        ensureNotEmpty(aiMessages, "aiMessages");
        return new MockStreamingChatModel(aiMessages.stream()
                .map(aiMessage -> Step.responding(ensureNotEmptyText(aiMessage)))
                .toList());
    }

    /**
     * A model that answers the first request by streaming the message of the given response, in word-like tokens,
     * and completing with exactly that response, including its metadata, for example its token usage, model name or
     * finish reason. Only tool calls without an id get the next id of the mock, see
     * {@link MockChatModel#toolCall(String, Map)}. Add the next steps with {@code then...} methods.
     */
    public static MockStreamingChatModel thatResponds(ChatResponse chatResponse) {
        return new MockStreamingChatModel(List.of(Step.responding(chatResponse)));
    }

    /**
     * A model that computes the answer to the first request from the request and streams it, in word-like tokens. Add
     * the next steps with {@code then...} methods, or compute the answer to every request:
     * {@code thatResponds(request -> ...).thenRepeats()}. If the function throws, the request fails with that
     * exception, unchanged. An answer with the text {@code ""} fails the request with an
     * {@link IllegalArgumentException}, see {@link #thatResponds(String)}. The function runs on the thread that streams
     * the answer.
     */
    public static MockStreamingChatModel thatResponds(Function<ChatRequest, AiMessage> answers) {
        ensureNotNull(answers, "answers");
        return new MockStreamingChatModel(
                List.of(Step.computing(request -> ensureNotEmptyText(answers.apply(request)))));
    }

    /**
     * A model that answers the first request with a call of the given tool. Add the next steps with {@code then...}
     * methods. The call gets the next id of the mock, see {@link MockChatModel#toolCall(String, Map)}.
     *
     * @param toolName  the name of the tool
     * @param arguments the arguments of the tool, by name
     */
    public static MockStreamingChatModel thatCallsTool(String toolName, Map<String, ?> arguments) {
        return thatCallsTool(toolName, MockChatModel.toJson(arguments));
    }

    /**
     * A model that answers the first request with a call of the given tool. Add the next steps with {@code then...}
     * methods. Use it for arguments that cannot be given as a map, for example invalid JSON.
     *
     * @param toolName      the name of the tool
     * @param jsonArguments the arguments of the tool, as JSON
     */
    public static MockStreamingChatModel thatCallsTool(String toolName, String jsonArguments) {
        return new MockStreamingChatModel(List.of(Step.callingTool(toolName, jsonArguments)));
    }

    private static AiMessage ensureNotEmptyText(AiMessage aiMessage) {
        if (aiMessage != null && "".equals(aiMessage.text())) {
            throw new IllegalArgumentException("The mock cannot stream the text \"\": a provider that streams no text"
                    + " completes with no text (null), not with \"\". To stream an answer without text, use"
                    + " thatStreams() or thenStreams() without tokens, or answer with an AiMessage without text, for"
                    + " example AiMessage.builder().build(). To complete with exactly \"\" anyway, give the whole"
                    + " ChatResponse, for example with thatResponds(ChatResponse).");
        }
        return aiMessage;
    }

    /**
     * A model whose first request fails with the given exception, before anything is streamed: the handler gets it in
     * {@code onError}. To let every request fail, add {@link #thenRepeats()}. To let later requests succeed, add steps
     * with {@code then...} methods.
     */
    public static MockStreamingChatModel thatFails(RuntimeException exception) {
        return new MockStreamingChatModel(List.of(Step.failing(exception)));
    }
}
