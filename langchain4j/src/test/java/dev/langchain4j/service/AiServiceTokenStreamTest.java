package dev.langchain4j.service;

import static dev.langchain4j.service.ToolResultsInMemory.toolResultsIn;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatNoException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;

import dev.langchain4j.agent.tool.CompensateFor;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.exception.UnsupportedFeatureException;
import dev.langchain4j.guardrail.GuardrailRequestParams;
import dev.langchain4j.guardrail.OutputGuardrail;
import dev.langchain4j.guardrail.OutputGuardrailResult;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.invocation.InvocationParameters;
import dev.langchain4j.memory.ChatMemory;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.service.tool.policy.ToolApprovalRequest;
import dev.langchain4j.service.tool.policy.ToolApprovalStateException;
import dev.langchain4j.service.tool.policy.ToolApprovalMarker;
import dev.langchain4j.service.tool.policy.ToolApprovalResponse;
import dev.langchain4j.service.tool.policy.ToolCallPolicy;
import dev.langchain4j.service.tool.policy.ToolCallPolicyDecision;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.request.ChatRequestParameters;
import dev.langchain4j.model.chat.request.ToolChoice;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.CompleteToolCall;
import dev.langchain4j.model.chat.response.PartialResponse;
import dev.langchain4j.model.chat.response.PartialResponseContext;
import dev.langchain4j.model.chat.response.PartialThinking;
import dev.langchain4j.model.chat.response.PartialThinkingContext;
import dev.langchain4j.model.chat.response.PartialToolCall;
import dev.langchain4j.model.chat.response.PartialToolCallContext;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import dev.langchain4j.model.chat.response.StreamingHandle;
import dev.langchain4j.observability.api.listener.AiServiceCancelledListener;
import dev.langchain4j.observability.api.listener.AiServiceCompletedListener;
import dev.langchain4j.observability.api.listener.AiServiceErrorListener;
import dev.langchain4j.observability.api.listener.AiServiceRequestIssuedListener;
import dev.langchain4j.rag.content.Content;
import dev.langchain4j.service.tool.BeforeToolExecution;
import dev.langchain4j.service.tool.ToolExecution;
import dev.langchain4j.test.mock.MockStreamingChatModel;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Predicate;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class AiServiceTokenStreamTest {

    private static final InvocationContext DEFAULT_INVOCATION_CONTEXT = InvocationContext.builder()
            .interfaceName("SomeInterface")
            .methodName("someMethod")
            .methodArgument("one")
            .methodArgument("two")
            .chatMemoryId("one")
            .build();

    static Consumer<String> DUMMY_PARTIAL_RESPONSE_HANDLER = (partialResponse) -> {};
    static BiConsumer<PartialResponse, PartialResponseContext> DUMMY_PARTIAL_RESPONSE_WITH_CONTEXT_HANDLER =
            (partialResponse, partialResponseContext) -> {};
    static Consumer<PartialThinking> DUMMY_PARTIAL_THINKING_HANDLER = (partialThinking) -> {};
    static BiConsumer<PartialThinking, PartialThinkingContext> DUMMY_PARTIAL_THINKING_WITH_CONTEXT_HANDLER =
            (partialThinking, partialThinkingContext) -> {};
    static Consumer<PartialToolCall> DUMMY_PARTIAL_TOOL_CALL_HANDLER = (partialToolCall) -> {};
    static BiConsumer<PartialToolCall, PartialToolCallContext> DUMMY_PARTIAL_TOOL_CALL_WITH_CONTEXT_HANDLER =
            (partialToolCall, partialToolCallContext) -> {};
    static Consumer<Throwable> DUMMY_ERROR_HANDLER = (error) -> {};
    static Consumer<ChatResponse> DUMMY_CHAT_RESPONSE_HANDLER = (chatResponse) -> {};
    static Consumer<BeforeToolExecution> DUMMY_BEFORE_TOOL_EXECUTION_HANDLER = (beforeToolExecution) -> {};
    static Consumer<Object> DUMMY_RAW_EVENT_HANDLER = (rawEvent) -> {};

    List<ChatMessage> messages = new ArrayList<>();

    List<Content> content = new ArrayList<>();

    @Mock
    Object memoryId;

    AiServiceTokenStream tokenStream;

    @BeforeEach
    void prepareMessages() {
        this.messages.add(dev.langchain4j.data.message.SystemMessage.from("A system message"));
        this.tokenStream = setupAiServiceTokenStream();
    }

    @Test
    void start_with_onPartialResponse_shouldNotThrowException() {
        tokenStream.onPartialResponse(DUMMY_PARTIAL_RESPONSE_HANDLER).ignoreErrors();

        assertThatNoException().isThrownBy(() -> tokenStream.start());
    }

    @Test
    void start_onPartialResponseNotInvoked_withOnCompleteResponse_shouldNotThrowException() {
        tokenStream.onCompleteResponse(DUMMY_CHAT_RESPONSE_HANDLER).ignoreErrors();

        assertThatNoException().isThrownBy(() -> tokenStream.start());
    }

    @Test
    void start_withOnPartialResponseAndOnCompleteResponse_shouldNotThrowException() {
        tokenStream
                .onPartialResponse(DUMMY_PARTIAL_RESPONSE_HANDLER)
                .onCompleteResponse(DUMMY_CHAT_RESPONSE_HANDLER)
                .ignoreErrors();

        assertThatNoException().isThrownBy(() -> tokenStream.start());
    }

    @Test
    void start_onPartialResponseInvokedMultipleTimes_shouldThrowException() {
        tokenStream
                .onPartialResponse(DUMMY_PARTIAL_RESPONSE_HANDLER)
                .onPartialResponse(DUMMY_PARTIAL_RESPONSE_HANDLER)
                .ignoreErrors();

        assertThatThrownBy(() -> tokenStream.start())
                .isExactlyInstanceOf(IllegalConfigurationException.class)
                .hasMessage("One of [onPartialResponse, onPartialResponseWithContext] can be invoked on TokenStream "
                        + "at most 1 time");
    }

    @Test
    void start_onPartialResponse_and_onPartialResponseWithContext_shouldThrowException() {
        tokenStream
                .onPartialResponse(DUMMY_PARTIAL_RESPONSE_HANDLER)
                .onPartialResponseWithContext(DUMMY_PARTIAL_RESPONSE_WITH_CONTEXT_HANDLER)
                .ignoreErrors();

        assertThatThrownBy(() -> tokenStream.start())
                .isExactlyInstanceOf(IllegalConfigurationException.class)
                .hasMessage("One of [onPartialResponse, onPartialResponseWithContext] can be invoked on TokenStream "
                        + "at most 1 time");
    }

    @Test
    void start_beforeToolExecutionInvoked_shouldNotThrowException() {
        tokenStream.beforeToolExecution(DUMMY_BEFORE_TOOL_EXECUTION_HANDLER).ignoreErrors();

        assertThatNoException().isThrownBy(() -> tokenStream.start());
    }

    @Test
    void start_beforeToolExecutionInvokedMultipleTimes_shouldThrowException() {
        tokenStream
                .beforeToolExecution(DUMMY_BEFORE_TOOL_EXECUTION_HANDLER)
                .beforeToolExecution(DUMMY_BEFORE_TOOL_EXECUTION_HANDLER)
                .ignoreErrors();

        assertThatThrownBy(() -> tokenStream.start())
                .isExactlyInstanceOf(IllegalConfigurationException.class)
                .hasMessage("beforeToolExecution can be invoked on TokenStream at most 1 time");
    }

    @Test
    void start_onUnmappedRawEventInvoked_shouldNotThrowException() {
        tokenStream.onUnmappedRawEvent(DUMMY_RAW_EVENT_HANDLER).ignoreErrors();

        assertThatNoException().isThrownBy(() -> tokenStream.start());
    }

    @Test
    void start_onUnmappedRawEventInvokedMultipleTimes_shouldThrowException() {
        tokenStream
                .onUnmappedRawEvent(DUMMY_RAW_EVENT_HANDLER)
                .onUnmappedRawEvent(DUMMY_RAW_EVENT_HANDLER)
                .ignoreErrors();

        assertThatThrownBy(() -> tokenStream.start())
                .isExactlyInstanceOf(IllegalConfigurationException.class)
                .hasMessage("onUnmappedRawEvent can be invoked on TokenStream at most 1 time");
    }

    @Test
    void start_shouldForwardRawEventCallbacks() {
        StreamingChatModel streamingModel = mock(StreamingChatModel.class);
        tokenStream = setupAiServiceTokenStream(streamingModel);
        List<Object> rawEvents = new ArrayList<>();
        Object rawEvent = "raw.event";

        tokenStream.onUnmappedRawEvent(rawEvents::add).ignoreErrors();

        tokenStream.start();

        ArgumentCaptor<StreamingChatResponseHandler> handlerCaptor =
                ArgumentCaptor.forClass(StreamingChatResponseHandler.class);
        verify(streamingModel).chat(any(ChatRequest.class), handlerCaptor.capture());
        StreamingChatResponseHandler handler = handlerCaptor.getValue();

        handler.onUnmappedRawEvent(rawEvent);

        assertThat(rawEvents).containsExactly(rawEvent);
    }

    @Test
    void start_onErrorNorIgnoreErrorsInvoked_shouldThrowException() {
        tokenStream.onPartialResponse(DUMMY_PARTIAL_RESPONSE_HANDLER);

        assertThatThrownBy(() -> tokenStream.start())
                .isExactlyInstanceOf(IllegalConfigurationException.class)
                .hasMessage("One of [onError, ignoreErrors] must be invoked on TokenStream exactly 1 time");
    }

    @Test
    void start_onErrorAndIgnoreErrorsInvoked_shouldThrowException() {
        tokenStream.onError(DUMMY_ERROR_HANDLER).ignoreErrors();

        assertThatThrownBy(() -> tokenStream.start())
                .isExactlyInstanceOf(IllegalConfigurationException.class)
                .hasMessage("One of [onError, ignoreErrors] must be invoked on TokenStream exactly 1 time");
    }

    @Test
    void start_onPartialThinkingInvokedMultipleTimes_shouldThrowException() {
        tokenStream
                .onPartialThinking(DUMMY_PARTIAL_THINKING_HANDLER)
                .onPartialThinking(DUMMY_PARTIAL_THINKING_HANDLER)
                .ignoreErrors();

        assertThatThrownBy(() -> tokenStream.start())
                .isExactlyInstanceOf(IllegalConfigurationException.class)
                .hasMessage("One of [onPartialThinking, onPartialThinkingWithContext] can be invoked on TokenStream "
                        + "at most 1 time");
    }

    @Test
    void start_onPartialThinking_and_onPartialThinkingWithContext_shouldThrowException() {
        tokenStream
                .onPartialThinking(DUMMY_PARTIAL_THINKING_HANDLER)
                .onPartialThinkingWithContext(DUMMY_PARTIAL_THINKING_WITH_CONTEXT_HANDLER)
                .ignoreErrors();

        assertThatThrownBy(() -> tokenStream.start())
                .isExactlyInstanceOf(IllegalConfigurationException.class)
                .hasMessage("One of [onPartialThinking, onPartialThinkingWithContext] can be invoked on TokenStream "
                        + "at most 1 time");
    }

    @Test
    void start_with_onPartialToolCall_Consumer_shouldNotThrowException() {
        tokenStream.onPartialToolCall(DUMMY_PARTIAL_TOOL_CALL_HANDLER).ignoreErrors();

        assertThatNoException().isThrownBy(() -> tokenStream.start());
    }

    @Test
    void start_with_onPartialToolCallWithContext_BiConsumer_shouldNotThrowException() {
        tokenStream
                .onPartialToolCallWithContext(DUMMY_PARTIAL_TOOL_CALL_WITH_CONTEXT_HANDLER)
                .ignoreErrors();

        assertThatNoException().isThrownBy(() -> tokenStream.start());
    }

    @Test
    void start_onPartialToolCallInvokedMultipleTimes_shouldThrowException() {
        tokenStream
                .onPartialToolCall(DUMMY_PARTIAL_TOOL_CALL_HANDLER)
                .onPartialToolCall(DUMMY_PARTIAL_TOOL_CALL_HANDLER)
                .ignoreErrors();

        assertThatThrownBy(() -> tokenStream.start())
                .isExactlyInstanceOf(IllegalConfigurationException.class)
                .hasMessage("One of [onPartialToolCall, onPartialToolCallWithContext] can be "
                        + "invoked on TokenStream at most 1 time");
    }

    @Test
    void start_onPartialToolCall_Consumer_and_onPartialToolCallWithContext_BiConsumer_shouldThrowException() {
        tokenStream
                .onPartialToolCall(DUMMY_PARTIAL_TOOL_CALL_HANDLER)
                .onPartialToolCallWithContext(DUMMY_PARTIAL_TOOL_CALL_WITH_CONTEXT_HANDLER)
                .ignoreErrors();

        assertThatThrownBy(() -> tokenStream.start())
                .isExactlyInstanceOf(IllegalConfigurationException.class)
                .hasMessage("One of [onPartialToolCall, onPartialToolCallWithContext] can be "
                        + "invoked on TokenStream at most 1 time");
    }

    @Test
    void start_onCompleteResponseInvokedMultipleTimes_shouldThrowException() {
        tokenStream
                .onCompleteResponse(DUMMY_CHAT_RESPONSE_HANDLER)
                .onCompleteResponse(DUMMY_CHAT_RESPONSE_HANDLER)
                .ignoreErrors();

        assertThatThrownBy(() -> tokenStream.start())
                .isExactlyInstanceOf(IllegalConfigurationException.class)
                .hasMessage("onCompleteResponse can be invoked on TokenStream at most 1 time");
    }

    @Test
    void start_onIntermediateResponseInvokedMultipleTimes_shouldThrowException() {
        tokenStream
                .onIntermediateResponse(DUMMY_CHAT_RESPONSE_HANDLER)
                .onIntermediateResponse(DUMMY_CHAT_RESPONSE_HANDLER)
                .ignoreErrors();

        assertThatThrownBy(() -> tokenStream.start())
                .isExactlyInstanceOf(IllegalConfigurationException.class)
                .hasMessage("onIntermediateResponse can be invoked on TokenStream at most 1 time");
    }

    interface Assistant {

        TokenStream chat(String message);
    }

    @Test
    void start_with_ignoreErrors_should_neither_throw_nor_call_another_callback_when_the_model_throws() {
        MockStreamingChatModel model = spy(MockStreamingChatModel.thatResponds("Hi"));
        doThrow(new UnsupportedFeatureException("'topK' parameter is not supported"))
                .when(model)
                .doChat(any(ChatRequest.class), any(StreamingChatResponseHandler.class));
        Assistant assistant =
                AiServices.builder(Assistant.class).streamingChatModel(model).build();
        List<Object> callbacks = new CopyOnWriteArrayList<>();
        TokenStream tokenStream = assistant
                .chat("Hello")
                .onPartialResponse(callbacks::add)
                .onCompleteResponse(callbacks::add)
                .ignoreErrors();

        assertThatNoException().isThrownBy(tokenStream::start);

        assertThat(callbacks).isEmpty();
    }

    static class Tools {

        @Tool
        String currentTemperature() {
            return "42";
        }
    }

    static class RejectBadAnswers implements OutputGuardrail {

        @Override
        public OutputGuardrailResult validate(AiMessage responseFromLLM) {
            return responseFromLLM.text().startsWith("BAD") ? reprompt("bad answer", "Use the tool") : success();
        }
    }

    @Test
    void should_call_the_streaming_model_of_its_parameters_for_every_request() throws Exception {
        MockStreamingChatModel modelOfTheService = MockStreamingChatModel.thatResponds("not expected");
        MockStreamingChatModel modelOfTheInvocation = MockStreamingChatModel.thatCallsTool(
                        "currentTemperature", Map.of())
                .thenResponds("It is 42 degrees");
        AiServiceContext context = contextWithTools(modelOfTheService);
        TokenStream tokenStream = new AiServiceTokenStream(
                parametersWithTools(context).streamingChatModel(modelOfTheInvocation).build());

        assertThat(answerOf(tokenStream)).isEqualTo("It is 42 degrees");

        assertThat(modelOfTheInvocation.requests()).hasSize(2); // the first one, and the one after the tool ran
        assertThat(modelOfTheService.requests()).isEmpty();
    }

    @Test
    void should_isolate_models_of_streams_created_on_the_same_context() throws Exception {
        MockStreamingChatModel firstModel = MockStreamingChatModel.thatCallsTool("currentTemperature", Map.of())
                .thenResponds("first");
        MockStreamingChatModel secondModel = MockStreamingChatModel.thatCallsTool("currentTemperature", Map.of())
                .thenResponds("second");
        MockStreamingChatModel contextModel = MockStreamingChatModel.thatResponds("context");
        AiServiceContext context = contextWithTools(contextModel);
        UserMessage firstMessage = UserMessage.from("first question");
        UserMessage secondMessage = UserMessage.from("second question");
        UserMessage thirdMessage = UserMessage.from("third question");
        TokenStream first = new AiServiceTokenStream(
                parametersWithTools(context, firstMessage).streamingChatModel(firstModel).build());
        TokenStream second = new AiServiceTokenStream(
                parametersWithTools(context, secondMessage).streamingChatModel(secondModel).build());
        TokenStream third = new AiServiceTokenStream(parametersWithTools(context, thirdMessage).build());

        assertThat(answerOf(first)).isEqualTo("first");
        assertThat(answerOf(second)).isEqualTo("second");
        assertThat(answerOf(third)).isEqualTo("context");

        assertThat(firstModel.requests()).hasSize(2).allSatisfy(request ->
                assertThat(request.messages()).contains(firstMessage).doesNotContain(secondMessage, thirdMessage));
        assertThat(secondModel.requests()).hasSize(2).allSatisfy(request ->
                assertThat(request.messages()).contains(secondMessage).doesNotContain(firstMessage, thirdMessage));
        assertThat(contextModel.requests()).singleElement().satisfies(request ->
                assertThat(request.messages()).containsExactly(thirdMessage));
    }

    @Test
    void should_use_the_parameters_model_when_resuming_an_approved_tool_call() throws Exception {
        MockStreamingChatModel contextModel = MockStreamingChatModel.thatResponds("not expected");
        MockStreamingChatModel model = MockStreamingChatModel.thatCallsTool("currentTemperature", Map.of())
                .thenResponds("It is 42 degrees");
        AiServiceContext context = contextWithTools(contextModel);
        ChatMemory memory = MessageWindowChatMemory.withMaxMessages(20);
        context.initChatMemories(memory);
        context.toolService.toolCallPolicy(ToolCallPolicy.requireApprovalFor("currentTemperature"));
        AiServiceTokenStreamParameters parameters = parametersWithTools(context).build();
        memory.add(parameters.messages().get(0));
        CompletableFuture<ToolApprovalRequest> suspension = new CompletableFuture<>();
        new AiServiceTokenStream(parametersWithTools(context)
                .streamingChatModel(model)
                .toolServiceContext(parameters.toolServiceContext().toBuilder().methodKey("chat").build())
                .build())
                .onToolApprovalRequested(suspension::complete)
                .onError(suspension::completeExceptionally)
                .start();

        TokenStream resumed = new AiServiceTokenStream(parametersWithTools(context)
                .messages(memory.messages())
                .streamingChatModel(model)
                .toolServiceContext(parameters.toolServiceContext().toBuilder().methodKey("chat").build())
                .toolApprovalResponse(suspension.get(10, SECONDS).approveAll())
                .build())
                .onToolApprovalRequested(ignored -> {});

        assertThat(answerOf(resumed)).isEqualTo("It is 42 degrees");
        assertThat(model.requests()).hasSize(2);
        assertThat(contextModel.requests()).isEmpty();
    }

    @Test
    void should_call_the_streaming_model_of_the_ai_service_when_its_parameters_have_none() throws Exception {
        MockStreamingChatModel modelOfTheService = MockStreamingChatModel.thatCallsTool(
                        "currentTemperature", Map.of())
                .thenResponds("It is 42 degrees");
        AiServiceContext context = contextWithTools(modelOfTheService);
        TokenStream tokenStream =
                new AiServiceTokenStream(parametersWithTools(context).build());

        assertThat(answerOf(tokenStream)).isEqualTo("It is 42 degrees");

        assertThat(modelOfTheService.requests()).hasSize(2);
    }

    @Test
    void should_call_the_current_streaming_model_of_the_ai_service_when_its_parameters_have_none() throws Exception {
        MockStreamingChatModel modelWhenCreated = MockStreamingChatModel.thatResponds("not expected");
        MockStreamingChatModel modelWhenStarted = MockStreamingChatModel.thatResponds("Hello");
        AiServiceContext context = contextWithTools(modelWhenCreated);
        TokenStream tokenStream = new AiServiceTokenStream(parametersWithTools(context).build());

        context.streamingChatModel = modelWhenStarted;

        assertThat(answerOf(tokenStream)).isEqualTo("Hello");
        assertThat(modelWhenStarted.requests()).hasSize(1);
        assertThat(modelWhenCreated.requests()).isEmpty();
    }

    @Test
    void should_call_the_streaming_model_of_its_parameters_when_the_ai_service_has_none() throws Exception {
        MockStreamingChatModel modelOfTheInvocation = MockStreamingChatModel.thatResponds("Hello");
        AiServiceContext context = contextWithTools(null);
        TokenStream tokenStream = new AiServiceTokenStream(
                parametersWithTools(context).streamingChatModel(modelOfTheInvocation).build());

        assertThat(answerOf(tokenStream)).isEqualTo("Hello");
    }

    @Test
    void should_fail_when_neither_its_parameters_nor_the_ai_service_have_a_streaming_model() {
        AiServiceContext context = contextWithTools(null);
        AiServiceTokenStreamParameters parameters = parametersWithTools(context).build();

        assertThatThrownBy(() -> new AiServiceTokenStream(parameters))
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("streamingChatModel cannot be null");
    }

    @Test
    void should_call_the_streaming_model_of_its_parameters_when_an_output_guardrail_reprompts() throws Exception {
        MockStreamingChatModel modelOfTheService = MockStreamingChatModel.thatResponds("not expected");
        // the answer the guardrail rejects, the answer to its reprompt, and the answer after the tool ran
        MockStreamingChatModel modelOfTheInvocation = MockStreamingChatModel.thatResponds("BAD answer")
                .thenCallsTool("currentTemperature", Map.of())
                .thenResponds("It is 42 degrees");
        AiServiceContext context = contextWithTools(modelOfTheService);
        context.guardrailServiceBuilder.outputGuardrails(List.of(new RejectBadAnswers()));
        AiServiceTokenStreamParameters.Builder parameters = parametersWithTools(context);
        InvocationContext invocationContext = parameters.build().invocationContext();
        TokenStream tokenStream = new AiServiceTokenStream(parameters
                .streamingChatModel(modelOfTheInvocation)
                .methodKey(Assistant.class.getMethod("chat", String.class))
                .commonGuardrailParams(GuardrailRequestParams.builder()
                        .userMessageTemplate("")
                        .variables(Map.of())
                        .invocationContext(invocationContext)
                        .build())
                .build());

        assertThat(answerOf(tokenStream)).isEqualTo("It is 42 degrees");

        assertThat(modelOfTheInvocation.requests()).hasSize(3);
        assertThat(modelOfTheService.requests()).isEmpty();
    }

    @Test
    void should_not_invoke_onRetrieved_without_a_retrieval_augmentor() throws Exception {
        AiServiceContext context = contextWithTools(MockStreamingChatModel.thatResponds("Hello"));
        List<List<Content>> retrieved = new CopyOnWriteArrayList<>();
        TokenStream tokenStream =
                new AiServiceTokenStream(parametersWithTools(context).build()).onRetrieved(retrieved::add);

        assertThat(answerOf(tokenStream)).isEqualTo("Hello");

        assertThat(retrieved).isEmpty();
    }

    @Test
    void should_not_invoke_onRetrieved_when_the_retrieval_augmentor_retrieved_nothing() throws Exception {
        AiServiceContext context = contextWithTools(MockStreamingChatModel.thatResponds("Hello"));
        List<List<Content>> retrieved = new CopyOnWriteArrayList<>();
        TokenStream tokenStream = new AiServiceTokenStream(
                        parametersWithTools(context).retrievedContents(List.of()).build())
                .onRetrieved(retrieved::add);

        assertThat(answerOf(tokenStream)).isEqualTo("Hello");

        assertThat(retrieved).isEmpty();
    }

    @Test
    void should_invoke_onRetrieved_once_before_the_first_model_call() throws Exception {
        MockStreamingChatModel model = MockStreamingChatModel.thatCallsTool("currentTemperature", Map.of())
                .thenResponds("It is 42 degrees");
        AiServiceContext context = contextWithTools(model);
        List<Content> contents = List.of(Content.from("It is warm today"));
        List<List<Content>> retrieved = new CopyOnWriteArrayList<>();
        List<Integer> modelCallsWhenRetrieved = new CopyOnWriteArrayList<>();
        TokenStream tokenStream = new AiServiceTokenStream(
                        parametersWithTools(context).retrievedContents(contents).build())
                .onRetrieved(retrievedContents -> {
                    retrieved.add(retrievedContents);
                    modelCallsWhenRetrieved.add(model.requests().size());
                });

        assertThat(answerOf(tokenStream)).isEqualTo("It is 42 degrees");

        assertThat(model.requests()).hasSize(2);
        assertThat(retrieved).containsExactly(contents);
        assertThat(modelCallsWhenRetrieved).containsExactly(0);
    }

    /** A streaming model that a test drives by hand: it keeps the handler of each call and streams nothing itself. */
    static class HandDrivenStreamingChatModel implements StreamingChatModel {

        private final BlockingQueue<StreamingChatResponseHandler> calls = new LinkedBlockingQueue<>();

        @Override
        public void doChat(ChatRequest chatRequest, StreamingChatResponseHandler handler) {
            calls.add(handler);
        }

        /** The handler of the next call of the model, in the order of the calls. */
        StreamingChatResponseHandler nextCall() throws InterruptedException {
            StreamingChatResponseHandler handler = calls.poll(10, SECONDS);
            assertThat(handler).as("the model was called").isNotNull();
            return handler;
        }

        boolean wasCalledAgain() {
            return !calls.isEmpty();
        }
    }

    static class RecordingStreamingHandle implements StreamingHandle {

        private final AtomicInteger cancellations = new AtomicInteger();

        @Override
        public void cancel() {
            cancellations.incrementAndGet();
        }

        @Override
        public boolean isCancelled() {
            return cancellations.get() > 0;
        }
    }

    static class TwoTools {

        final List<String> ran = new CopyOnWriteArrayList<>();
        volatile Runnable whileFirstRuns = () -> {};

        @Tool
        String first() {
            ran.add("first");
            whileFirstRuns.run();
            return "first result";
        }

        @Tool
        String second() {
            ran.add("second");
            return "second result";
        }
    }

    private static final ToolExecutionRequest CALL_FIRST =
            ToolExecutionRequest.builder().id("1").name("first").arguments("{}").build();
    private static final ToolExecutionRequest CALL_SECOND =
            ToolExecutionRequest.builder().id("2").name("second").arguments("{}").build();

    private static ChatResponse responseOf(AiMessage aiMessage) {
        return ChatResponse.builder().aiMessage(aiMessage).build();
    }

    private static void streamText(StreamingChatResponseHandler modelCall, String text, StreamingHandle handle) {
        modelCall.onPartialResponse(new PartialResponse(text), new PartialResponseContext(handle));
    }

    /** What a stream delivered to its callbacks, and the streaming handle its first partial response came with. */
    static class Delivered {

        final List<String> callbacks = new CopyOnWriteArrayList<>();
        final AtomicReference<StreamingHandle> firstHandle = new AtomicReference<>();

        TokenStream of(TokenStream tokenStream) {
            return tokenStream
                    .onPartialResponseWithContext((partialResponse, context) -> {
                        callbacks.add(partialResponse.text());
                        firstHandle.compareAndSet(null, context.streamingHandle());
                    })
                    .onIntermediateResponse(response -> callbacks.add("intermediate response"))
                    .onToolExecuted(execution -> callbacks.add("executed " + execution.request().name()))
                    .onCompleteResponse(response -> callbacks.add("complete response"))
                    .onCancelled(() -> callbacks.add("cancelled"))
                    .onError(error -> callbacks.add("error " + error));
        }
    }

    @Test
    void should_cancel_the_run_with_the_streaming_handle_of_an_earlier_round() throws Exception {
        HandDrivenStreamingChatModel model = new HandDrivenStreamingChatModel();
        Delivered delivered = new Delivered();
        delivered.of(new AiServiceTokenStream(parametersWithTools(contextWithTools(model)).build()))
                .start();

        StreamingChatResponseHandler firstRound = model.nextCall();
        streamText(firstRound, "Checking", new RecordingStreamingHandle());
        firstRound.onCompleteResponse(responseOf(AiMessage.from(
                "Checking",
                List.of(ToolExecutionRequest.builder()
                        .id("1")
                        .name("currentTemperature")
                        .arguments("{}")
                        .build()))));
        StreamingChatResponseHandler secondRound = model.nextCall();
        RecordingStreamingHandle handleOfSecondModelCall = new RecordingStreamingHandle();
        streamText(secondRound, "It is", handleOfSecondModelCall);

        delivered.firstHandle.get().cancel();

        streamText(secondRound, " 42 degrees", handleOfSecondModelCall);
        secondRound.onCompleteResponse(responseOf(AiMessage.from("It is 42 degrees")));
        assertThat(delivered.callbacks)
                .containsExactly(
                        "Checking", "intermediate response", "executed currentTemperature", "It is", "cancelled");
        assertThat(handleOfSecondModelCall.cancellations).hasValue(1);
        assertThat(delivered.firstHandle.get().isCancelled()).isTrue();
    }

    @Test
    void should_not_start_the_next_tool_when_cancelled_while_a_tool_runs() throws Exception {
        HandDrivenStreamingChatModel model = new HandDrivenStreamingChatModel();
        TwoTools tools = new TwoTools();
        AiServiceContext context = AiServiceContext.create(Assistant.class);
        context.streamingChatModel = model;
        context.toolService.tools(List.of(tools));
        ChatMemory memory = MessageWindowChatMemory.withMaxMessages(20);
        context.initChatMemories(memory);
        AiServiceTokenStreamParameters parameters = parametersWithTools(context).build();
        memory.add(parameters.messages().get(0));
        Delivered delivered = new Delivered();
        delivered.of(new AiServiceTokenStream(parameters)).start();
        // the tools run one after the other, on the thread that delivers the response
        tools.whileFirstRuns = () -> delivered.firstHandle.get().cancel();

        StreamingChatResponseHandler firstRound = model.nextCall();
        streamText(firstRound, "Working", new RecordingStreamingHandle());
        firstRound.onCompleteResponse(responseOf(AiMessage.from("Working", List.of(CALL_FIRST, CALL_SECOND))));

        await().atMost(10, SECONDS)
                .until(() -> toolResultsIn(memory).size() == 2);
        assertThat(tools.ran).containsExactly("first");
        // told at once, while the tool that is running still ends
        assertThat(delivered.callbacks)
                .containsExactly("Working", "intermediate response", "cancelled", "executed first");
        assertThat(toolResultsIn(memory))
                .extracting(ToolExecutionResultMessage::id, ToolExecutionResultMessage::text)
                .containsExactly(
                        tuple("1", "first result"),
                        tuple("2", "The invocation was cancelled before this tool was executed"));
        assertThat(model.wasCalledAgain()).isFalse();
    }

    @Test
    void should_not_cancel_the_streaming_handle_of_a_model_call_that_has_ended() throws Exception {
        HandDrivenStreamingChatModel model = new HandDrivenStreamingChatModel();
        TwoTools tools = new TwoTools();
        AiServiceContext context = AiServiceContext.create(Assistant.class);
        context.streamingChatModel = model;
        context.toolService.tools(List.of(tools));
        Delivered delivered = new Delivered();
        TokenStream tokenStream =
                delivered.of(new AiServiceTokenStream(parametersWithTools(context).build()));
        // cancelled while a tool runs: the response that asked for it is complete, so its stream has ended
        tools.whileFirstRuns = tokenStream::cancel;
        tokenStream.start();

        StreamingChatResponseHandler modelCall = model.nextCall();
        RecordingStreamingHandle handleOfModelCall = new RecordingStreamingHandle();
        streamText(modelCall, "Working", handleOfModelCall);
        modelCall.onCompleteResponse(responseOf(AiMessage.from("Working", List.of(CALL_FIRST))));

        assertThat(delivered.callbacks)
                .containsExactly("Working", "intermediate response", "cancelled", "executed first");
        assertThat(handleOfModelCall.cancellations).hasValue(0);
        // the handle the application got says that the invocation was cancelled
        assertThat(delivered.firstHandle.get().isCancelled()).isTrue();
        assertThat(model.wasCalledAgain()).isFalse();
    }

    @Test
    void should_only_tell_the_cancellation_when_cancelled_before_the_first_partial_response() throws Exception {
        HandDrivenStreamingChatModel model = new HandDrivenStreamingChatModel();
        Delivered delivered = new Delivered();
        TokenStream tokenStream =
                delivered.of(new AiServiceTokenStream(parametersWithTools(contextWithTools(model)).build()));
        tokenStream.start();
        StreamingChatResponseHandler modelCall = model.nextCall();

        tokenStream.cancel();

        // the model could not be stopped before it gave a handle: it is with the first one it gives
        RecordingStreamingHandle handleOfModelCall = new RecordingStreamingHandle();
        streamText(modelCall, "It is", handleOfModelCall);
        streamText(modelCall, " 42 degrees", handleOfModelCall);
        modelCall.onCompleteResponse(responseOf(AiMessage.from("It is 42 degrees")));
        assertThat(delivered.callbacks).containsExactly("cancelled");
        assertThat(handleOfModelCall.cancellations).hasValue(1);
    }

    @Test
    void should_not_deliver_an_error_that_follows_the_cancellation() throws Exception {
        HandDrivenStreamingChatModel model = new HandDrivenStreamingChatModel();
        Delivered delivered = new Delivered();
        TokenStream tokenStream =
                delivered.of(new AiServiceTokenStream(parametersWithTools(contextWithTools(model)).build()));
        tokenStream.start();
        StreamingChatResponseHandler modelCall = model.nextCall();
        streamText(modelCall, "It is", new RecordingStreamingHandle());

        tokenStream.cancel();
        // like a provider that reports the call that was cancelled as a failure
        modelCall.onError(new RuntimeException("the connection was closed"));

        assertThat(delivered.callbacks).containsExactly("It is", "cancelled");
    }

    @Test
    void should_cancel_a_stream_whose_model_gives_no_streaming_handle() throws Exception {
        HandDrivenStreamingChatModel model = new HandDrivenStreamingChatModel();
        List<String> callbacks = new CopyOnWriteArrayList<>();
        TokenStream tokenStream = new AiServiceTokenStream(
                        parametersWithTools(contextWithTools(model)).build())
                .onPartialResponse(callbacks::add)
                .onCompleteResponse(response -> callbacks.add("complete response"))
                .onError(error -> callbacks.add("error " + error));
        tokenStream.start();
        StreamingChatResponseHandler modelCall = model.nextCall();
        modelCall.onPartialResponse("It is");

        tokenStream.cancel();

        // the model call runs to its end, and what it streams is dropped
        modelCall.onPartialResponse(" 42 degrees");
        modelCall.onCompleteResponse(responseOf(AiMessage.from("It is 42 degrees")));
        assertThat(callbacks).containsExactly("It is");
    }

    @Test
    void should_not_start_when_cancelled_before_start_and_start_again_afterwards() throws Exception {
        HandDrivenStreamingChatModel model = new HandDrivenStreamingChatModel();
        Delivered delivered = new Delivered();
        TokenStream tokenStream =
                delivered.of(new AiServiceTokenStream(parametersWithTools(contextWithTools(model)).build()));

        tokenStream.cancel();
        tokenStream.start();

        assertThat(model.wasCalledAgain()).isFalse();
        // told by start(), since nothing ran when it was cancelled
        assertThat(delivered.callbacks).containsExactly("cancelled");

        // each call of start() is an invocation of its own
        tokenStream.start();

        StreamingChatResponseHandler modelCall = model.nextCall();
        modelCall.onCompleteResponse(responseOf(AiMessage.from("It is 42 degrees")));
        assertThat(delivered.callbacks).containsExactly("cancelled", "complete response");
    }

    @Test
    void should_do_nothing_when_cancelled_after_the_run_ended() throws Exception {
        HandDrivenStreamingChatModel model = new HandDrivenStreamingChatModel();
        Delivered delivered = new Delivered();
        TokenStream tokenStream =
                delivered.of(new AiServiceTokenStream(parametersWithTools(contextWithTools(model)).build()));
        tokenStream.start();
        StreamingChatResponseHandler modelCall = model.nextCall();
        RecordingStreamingHandle handleOfModelCall = new RecordingStreamingHandle();
        streamText(modelCall, "It is 42 degrees", handleOfModelCall);
        modelCall.onCompleteResponse(responseOf(AiMessage.from("It is 42 degrees")));

        tokenStream.cancel();

        assertThat(delivered.callbacks).containsExactly("It is 42 degrees", "complete response");
        assertThat(handleOfModelCall.cancellations).hasValue(0);
    }

    @Test
    void should_not_send_the_request_of_the_next_round_when_cancelled_while_it_is_prepared() throws Exception {
        HandDrivenStreamingChatModel model = new HandDrivenStreamingChatModel();
        AiServiceContext context = contextWithTools(model);
        ChatMemory memory = MessageWindowChatMemory.withMaxMessages(20);
        context.initChatMemories(memory);
        AiServiceTokenStreamParameters parameters = parametersWithTools(context).build();
        memory.add(parameters.messages().get(0));
        Delivered delivered = new Delivered();
        TokenStream tokenStream = delivered.of(new AiServiceTokenStream(parameters));
        // the transformer runs for the request of each round, after the results of the tools were saved
        context.chatRequestTransformer = (request, memoryId) -> {
            if (request.messages().stream().anyMatch(ToolExecutionResultMessage.class::isInstance)) {
                tokenStream.cancel();
            }
            return request;
        };
        tokenStream.start();

        StreamingChatResponseHandler firstRound = model.nextCall();
        firstRound.onCompleteResponse(responseOf(AiMessage.from(ToolExecutionRequest.builder()
                .id("1")
                .name("currentTemperature")
                .arguments("{}")
                .build())));

        assertThat(model.wasCalledAgain()).isFalse();
        assertThat(delivered.callbacks)
                .containsExactly("intermediate response", "executed currentTemperature", "cancelled");
        assertThat(toolResultsIn(memory))
                .extracting(ToolExecutionResultMessage::id, ToolExecutionResultMessage::text)
                .containsExactly(tuple("1", "42"));
    }

    @Test
    void should_throw_from_cancel_when_a_token_stream_does_not_support_cancellation() {
        TokenStream tokenStream = mock(TokenStream.class, org.mockito.Mockito.CALLS_REAL_METHODS);

        assertThatThrownBy(tokenStream::cancel)
                .isExactlyInstanceOf(UnsupportedFeatureException.class)
                .hasMessageContaining("does not support cancellation");
        assertThatThrownBy(() -> tokenStream.onCancelled(() -> {}))
                .isExactlyInstanceOf(UnsupportedFeatureException.class)
                .hasMessageContaining("does not support cancellation");
    }

    @Test
    void should_not_send_the_first_request_when_cancelled_from_on_retrieved() throws Exception {
        HandDrivenStreamingChatModel model = new HandDrivenStreamingChatModel();
        AiServiceContext context = contextWithTools(model);
        List<String> terminalEvents = terminalEventsOf(context);
        Delivered delivered = new Delivered();
        AtomicReference<TokenStream> toCancel = new AtomicReference<>();
        TokenStream tokenStream = delivered.of(new AiServiceTokenStream(parametersWithTools(context)
                        .retrievedContents(List.of(Content.from("It is warm today")))
                        .build()))
                .onRetrieved(contents -> toCancel.get().cancel());
        toCancel.set(tokenStream);

        tokenStream.start();

        assertThat(model.wasCalledAgain()).isFalse();
        assertThat(delivered.callbacks).containsExactly("cancelled");
        assertThat(terminalEvents).containsExactly("cancelled");
    }

    @Test
    void should_not_send_the_first_request_when_cancelled_by_a_listener_of_the_request() throws Exception {
        HandDrivenStreamingChatModel model = new HandDrivenStreamingChatModel();
        AiServiceContext context = contextWithTools(model);
        AtomicReference<TokenStream> toCancel = new AtomicReference<>();
        context.eventListenerRegistrar.register(
                (AiServiceRequestIssuedListener) event -> toCancel.get().cancel());
        Delivered delivered = new Delivered();
        TokenStream tokenStream = delivered.of(new AiServiceTokenStream(parametersWithTools(context).build()));
        toCancel.set(tokenStream);

        tokenStream.start();

        assertThat(model.wasCalledAgain()).isFalse();
        assertThat(delivered.callbacks).containsExactly("cancelled");
    }

    @Test
    void should_cancel_with_the_handle_of_a_callback_without_context() throws Exception {
        HandDrivenStreamingChatModel model = new HandDrivenStreamingChatModel();
        Delivered delivered = new Delivered();
        TokenStream tokenStream = delivered.of(new AiServiceTokenStream(
                parametersWithTools(contextWithTools(model)).build()));
        tokenStream.start();
        StreamingChatResponseHandler modelCall = model.nextCall();

        // a model that gives no handle: the callback with context gets one that cancels the run
        modelCall.onPartialResponse("It is");
        assertThatCode(() -> delivered.firstHandle.get().cancel()).doesNotThrowAnyException();

        assertThat(delivered.firstHandle.get().isCancelled()).isTrue();
        modelCall.onPartialResponse(" 42 degrees");
        modelCall.onCompleteResponse(responseOf(AiMessage.from("It is 42 degrees")));
        assertThat(delivered.callbacks).containsExactly("It is", "cancelled");
    }

    @Test
    void should_cancel_when_the_model_cannot_cancel_its_call() throws Exception {
        HandDrivenStreamingChatModel model = new HandDrivenStreamingChatModel();
        Delivered delivered = new Delivered();
        TokenStream tokenStream = delivered.of(new AiServiceTokenStream(
                parametersWithTools(contextWithTools(model)).build()));
        tokenStream.start();
        StreamingChatResponseHandler modelCall = model.nextCall();
        StreamingHandle cannotCancel = new StreamingHandle() {
            @Override
            public void cancel() {
                throw new UnsupportedFeatureException("this model cannot cancel its call");
            }

            @Override
            public boolean isCancelled() {
                return false;
            }
        };
        modelCall.onPartialResponse(new PartialResponse("It is"), new PartialResponseContext(cannotCancel));

        assertThatCode(tokenStream::cancel).doesNotThrowAnyException();

        // what the model streams afterwards is dropped
        modelCall.onPartialResponse(new PartialResponse(" 42 degrees"), new PartialResponseContext(cannotCancel));
        modelCall.onCompleteResponse(responseOf(AiMessage.from("It is 42 degrees")));
        assertThat(delivered.callbacks).containsExactly("It is", "cancelled");
    }

    @Test
    void should_give_a_result_to_every_tool_call_of_a_decided_round_when_cancelled_before_its_tools_start()
            throws Exception {
        HandDrivenStreamingChatModel model = new HandDrivenStreamingChatModel();
        ChatMemory memory = MessageWindowChatMemory.withMaxMessages(20);
        Counter tools = new Counter();
        AtomicInteger executions = tools.executions;
        TokenStream tokenStream = AiServices.builder(AssistantWithApproval.class)
                .streamingChatModel(model)
                .chatMemory(memory)
                .tools(tools)
                .executeToolsConcurrently(Runnable::run)
                .toolCallPolicy(ToolCallPolicy.forEachToolCall((toolCall, request) -> ToolCallPolicyDecision.allow()))
                .build()
                .chat("Count twice");
        List<String> callbacks = new CopyOnWriteArrayList<>();
        AtomicReference<TokenStream> toCancel = new AtomicReference<>();
        tokenStream
                .onPartialResponse(callbacks::add)
                .onIntermediateResponse(response -> toCancel.get().cancel())
                .onToolApprovalRequested(request -> callbacks.add("approval requested"))
                .onCompleteResponse(response -> callbacks.add("complete response"))
                .onCancelled(() -> callbacks.add("cancelled"))
                .onError(error -> callbacks.add("error " + error));
        toCancel.set(tokenStream);
        tokenStream.start();
        StreamingChatResponseHandler modelCall = model.nextCall();
        List<ToolExecutionRequest> calls = List.of(countCall("call-1"), countCall("call-2"));
        for (int i = 0; i < calls.size(); i++) {
            modelCall.onCompleteToolCall(new CompleteToolCall(i, calls.get(i)));
        }

        modelCall.onCompleteResponse(responseOf(AiMessage.from(calls)));

        await().atMost(10, SECONDS)
                .until(() -> toolResultsIn(memory).size() == 2);
        assertThat(executions).hasValue(0);
        assertThat(callbacks).containsExactly("cancelled");
        assertThat(memory.messages())
                .filteredOn(ToolExecutionResultMessage.class::isInstance)
                .extracting(message -> ((ToolExecutionResultMessage) message).id())
                .containsExactly("call-1", "call-2");
    }

    @RepeatedTest(5)
    void should_not_start_a_tool_while_the_model_call_is_being_cancelled() throws Exception {
        HandDrivenStreamingChatModel model = new HandDrivenStreamingChatModel();
        CountDownLatch cancelEntered = new CountDownLatch(1);
        CountDownLatch releaseCancel = new CountDownLatch(1);
        StreamingHandle slowToCancel = new RecordingStreamingHandle() {
            @Override
            public void cancel() {
                super.cancel();
                cancelEntered.countDown();
                try {
                    releaseCancel.await(10, SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        };
        Counter tools = new Counter();
        AtomicInteger executions = tools.executions;
        ExecutorService toolExecutor = Executors.newSingleThreadExecutor();
        ExecutorService cancelling = Executors.newSingleThreadExecutor();
        try {
            TokenStream tokenStream = AiServices.builder(Assistant.class)
                    .streamingChatModel(model)
                    .tools(tools)
                    .executeToolsConcurrently(toolExecutor)
                    .build()
                    .chat("Count");
            List<String> callbacks = new CopyOnWriteArrayList<>();
            tokenStream
                    .onPartialResponseWithContext((partial, context) -> callbacks.add(partial.text()))
                    .onCancelled(() -> callbacks.add("cancelled"))
                    .onError(error -> callbacks.add("error " + error))
                    .start();
            StreamingChatResponseHandler modelCall = model.nextCall();
            modelCall.onPartialResponse(new PartialResponse("Counting"), new PartialResponseContext(slowToCancel));
            Future<?> cancellation = cancelling.submit(tokenStream::cancel);
            assertThat(cancelEntered.await(10, SECONDS)).isTrue();

            // announced while the model call is being cancelled
            modelCall.onCompleteToolCall(new CompleteToolCall(0, countCall("late-call")));
            toolExecutor.submit(() -> {}).get(10, SECONDS);
            releaseCancel.countDown();
            cancellation.get(10, SECONDS);

            assertThat(executions).hasValue(0);
            assertThat(callbacks).containsExactly("Counting", "cancelled");
        } finally {
            releaseCancel.countDown();
            cancelling.shutdownNow();
            toolExecutor.shutdownNow();
        }
    }

    interface AssistantWithApproval extends Assistant {

        TokenStream resume(ToolApprovalResponse response);
    }

    static class Counter {

        final AtomicInteger executions = new AtomicInteger();

        @Tool
        String count() {
            executions.incrementAndGet();
            return "counted";
        }
    }

    private static ToolExecutionRequest countCall(String id) {
        return ToolExecutionRequest.builder().id(id).name("count").arguments("{}").build();
    }

    private static List<String> terminalEventsOf(AiServiceContext context) {
        List<String> terminalEvents = new CopyOnWriteArrayList<>();
        context.eventListenerRegistrar.register((AiServiceCompletedListener) event -> terminalEvents.add("completed"));
        context.eventListenerRegistrar.register((AiServiceErrorListener) event -> terminalEvents.add("error"));
        context.eventListenerRegistrar.register((AiServiceCancelledListener) event -> terminalEvents.add("cancelled"));
        return terminalEvents;
    }

    @Test
    void should_do_nothing_when_cancelled_after_start_failed() {
        HandDrivenStreamingChatModel model = new HandDrivenStreamingChatModel();
        AiServiceContext context = contextWithTools(model);
        List<String> terminalEvents = terminalEventsOf(context);
        TokenStream tokenStream = new AiServiceTokenStream(parametersWithTools(context)
                        .retrievedContents(List.of(Content.from("It is warm today")))
                        .build())
                .onRetrieved(contents -> {
                    throw new IllegalStateException("cannot show the sources");
                })
                .onCancelled(() -> terminalEvents.add("onCancelled"))
                .onError(error -> terminalEvents.add("onError: " + error.getMessage()));

        tokenStream.start();
        tokenStream.cancel(); // for example in a finally block of the caller

        assertThat(terminalEvents).containsExactly("error", "onError: cannot show the sources");
    }

    @Test
    void should_end_with_the_failure_of_start_when_cancelled_before_a_start_that_throws() {
        AiServiceContext context = contextWithTools(new HandDrivenStreamingChatModel());
        List<String> terminalEvents = terminalEventsOf(context);
        // neither onError nor ignoreErrors: start() throws before anything starts
        TokenStream tokenStream = new AiServiceTokenStream(parametersWithTools(context).build());

        tokenStream.cancel();
        assertThatThrownBy(tokenStream::start).isExactlyInstanceOf(IllegalConfigurationException.class);

        assertThat(terminalEvents).containsExactly("error");
    }

    static class CompensableTools {

        final List<String> ran = new CopyOnWriteArrayList<>();

        @Tool
        String credit() {
            ran.add("credit");
            return "credited";
        }

        @CompensateFor("credit")
        void uncredit(ToolExecution execution) {
            ran.add("uncredit");
        }
    }

    /**
     * A model with a {@code chat} method of its own, which reports nothing through the handler: it answers its first
     * call with a tool call, on the calling thread, and throws from the next one.
     */
    static class ModelThrowingFromItsSecondCall implements StreamingChatModel {

        private final AtomicInteger calls = new AtomicInteger();

        @Override
        public void chat(ChatRequest chatRequest, StreamingChatResponseHandler handler) {
            if (calls.incrementAndGet() > 1) {
                throw new IllegalStateException("the model is down");
            }
            handler.onCompleteResponse(responseOf(AiMessage.from(ToolExecutionRequest.builder()
                    .id("1")
                    .name("credit")
                    .arguments("{}")
                    .build())));
        }
    }

    @Test
    void should_not_roll_back_the_tools_when_cancelled_after_start_failed() {
        CompensableTools tools = new CompensableTools();
        AiServiceContext context = AiServiceContext.create(Assistant.class);
        context.streamingChatModel = new ModelThrowingFromItsSecondCall();
        context.toolService.compensateOnToolErrors(true);
        context.toolService.tools(List.of(tools));
        List<String> terminalEvents = terminalEventsOf(context);
        List<Throwable> errors = new CopyOnWriteArrayList<>();
        TokenStream tokenStream =
                new AiServiceTokenStream(parametersWithTools(context).build()).onError(errors::add);

        tokenStream.start();
        tokenStream.cancel();

        assertThat(errors).singleElement().satisfies(error -> assertThat(error)
                .isExactlyInstanceOf(IllegalStateException.class)
                .hasMessage("the model is down"));
        // only a tool error or a cancellation rolls back, and this invocation had ended with the failure of the model
        assertThat(tools.ran).containsExactly("credit");
        assertThat(terminalEvents).containsExactly("error");
    }

    /** A chat memory that runs an action when a message of a given kind is added to it, before it adds the message. */
    static class HookedChatMemory implements ChatMemory {

        private final ChatMemory delegate = MessageWindowChatMemory.withMaxMessages(20);
        volatile Predicate<ChatMessage> when = message -> false;
        volatile Runnable action = () -> {};

        @Override
        public Object id() {
            return delegate.id();
        }

        @Override
        public void add(ChatMessage message) {
            if (when.test(message)) {
                action.run();
            }
            delegate.add(message);
        }

        @Override
        public List<ChatMessage> messages() {
            return delegate.messages();
        }

        @Override
        public void clear() {
            delegate.clear();
        }
    }

    @Test
    void should_not_deliver_the_final_answer_when_cancelled_while_it_is_processed() throws Exception {
        HandDrivenStreamingChatModel model = new HandDrivenStreamingChatModel();
        CompensableTools tools = new CompensableTools();
        AiServiceContext context = AiServiceContext.create(Assistant.class);
        context.streamingChatModel = model;
        context.toolService.compensateOnToolErrors(true);
        context.toolService.tools(List.of(tools));
        HookedChatMemory memory = new HookedChatMemory();
        context.initChatMemories(memory);
        List<String> terminalEvents = terminalEventsOf(context);
        AiServiceTokenStreamParameters parameters = parametersWithTools(context).build();
        memory.add(parameters.messages().get(0));
        Delivered delivered = new Delivered();
        TokenStream tokenStream = delivered.of(new AiServiceTokenStream(parameters));
        // the final answer is added to the chat memory once its processing has started
        memory.when = message -> message instanceof AiMessage aiMessage && !aiMessage.hasToolExecutionRequests();
        memory.action = tokenStream::cancel;
        tokenStream.start();

        model.nextCall().onCompleteResponse(responseOf(AiMessage.from(ToolExecutionRequest.builder()
                .id("1")
                .name("credit")
                .arguments("{}")
                .build())));
        model.nextCall().onCompleteResponse(responseOf(AiMessage.from("Credited")));

        // the invocation ended once, as cancelled: for the listeners, for the application and for the tools
        assertThat(terminalEvents).containsExactly("cancelled");
        assertThat(delivered.callbacks).containsExactly("intermediate response", "executed credit", "cancelled");
        await().atMost(10, SECONDS)
                .untilAsserted(() -> assertThat(tools.ran).containsExactly("credit", "uncredit"));
    }

    static class CancellingOutputGuardrail implements OutputGuardrail {

        volatile Runnable cancel = () -> {};

        @Override
        public OutputGuardrailResult validate(AiMessage responseFromLLM) {
            cancel.run();
            return success();
        }
    }

    @Test
    void should_only_tell_the_cancellation_when_cancelled_while_the_output_guardrails_of_the_final_answer_run()
            throws Exception {
        HandDrivenStreamingChatModel model = new HandDrivenStreamingChatModel();
        AiServiceContext context = contextWithTools(model);
        CancellingOutputGuardrail guardrail = new CancellingOutputGuardrail();
        context.guardrailServiceBuilder.outputGuardrails(List.of(guardrail));
        List<String> terminalEvents = terminalEventsOf(context);
        AiServiceTokenStreamParameters.Builder parameters = parametersWithTools(context);
        Delivered delivered = new Delivered();
        TokenStream tokenStream = delivered.of(new AiServiceTokenStream(parameters
                .methodKey(Assistant.class.getMethod("chat", String.class))
                .commonGuardrailParams(GuardrailRequestParams.builder()
                        .userMessageTemplate("")
                        .variables(Map.of())
                        .invocationContext(parameters.build().invocationContext())
                        .build())
                .build()));
        guardrail.cancel = tokenStream::cancel;
        tokenStream.start();

        // with output guardrails, the partial responses are held back until the guardrails accepted the answer
        StreamingChatResponseHandler modelCall = model.nextCall();
        streamText(modelCall, "It is 42 degrees", new RecordingStreamingHandle());
        modelCall.onCompleteResponse(responseOf(AiMessage.from("It is 42 degrees")));

        assertThat(terminalEvents).containsExactly("cancelled");
        assertThat(delivered.callbacks).containsExactly("cancelled");
    }

    @Test
    void should_not_ask_for_approval_when_cancelled_while_the_invocation_suspends() throws Exception {
        HandDrivenStreamingChatModel model = new HandDrivenStreamingChatModel();
        AiServiceContext context = contextWithTools(model);
        ChatMemory memory = MessageWindowChatMemory.withMaxMessages(20);
        context.initChatMemories(memory);
        context.toolService.toolCallPolicy(ToolCallPolicy.requireApprovalFor("currentTemperature"));
        List<String> terminalEvents = terminalEventsOf(context);
        AiServiceTokenStreamParameters parameters = parametersWithTools(context).build();
        memory.add(parameters.messages().get(0));
        List<Object> approvalRequests = new CopyOnWriteArrayList<>();
        AtomicReference<TokenStream> toCancel = new AtomicReference<>();
        TokenStream tokenStream = new AiServiceTokenStream(parametersWithTools(context)
                        .toolServiceContext(parameters.toolServiceContext().toBuilder()
                                .methodKey("chat")
                                .build())
                        .build())
                // called once the suspension is stored, before the application is asked to approve
                .onIntermediateResponse(response -> toCancel.get().cancel())
                .onToolApprovalRequested(approvalRequests::add)
                .onCancelled(() -> approvalRequests.add("cancelled"))
                .onError(approvalRequests::add);
        toCancel.set(tokenStream);
        tokenStream.start();

        model.nextCall().onCompleteResponse(responseOf(AiMessage.from(ToolExecutionRequest.builder()
                .id("1")
                .name("currentTemperature")
                .arguments("{}")
                .build())));

        assertThat(terminalEvents).containsExactly("cancelled");
        assertThat(approvalRequests).containsExactly("cancelled");
        // nobody got the request of this suspension, so the conversation does not wait for an answer to it
        await().atMost(10, SECONDS)
                .until(() -> toolResultsIn(memory).size() == 1);
        assertThat(ToolApprovalMarker.suspendedRound(memory.messages())).isEmpty();
        assertThat(toolResultsIn(memory))
                .extracting(ToolExecutionResultMessage::id)
                .containsExactly("1");
    }

    @Test
    void should_complete_when_the_cancellation_comes_after_the_invocation_completed() throws Exception {
        HandDrivenStreamingChatModel model = new HandDrivenStreamingChatModel();
        AiServiceContext context = contextWithTools(model);
        List<String> terminalEvents = terminalEventsOf(context);
        Delivered delivered = new Delivered();
        TokenStream tokenStream =
                delivered.of(new AiServiceTokenStream(parametersWithTools(context).build()));
        // the listeners are told that the invocation completed right before the application is: a cancellation that
        // comes then returns before onCompleteResponse is invoked, and cannot know that it came too late
        context.eventListenerRegistrar.register((AiServiceCompletedListener) event -> tokenStream.cancel());
        tokenStream.start();

        model.nextCall().onCompleteResponse(responseOf(AiMessage.from("It is 42 degrees")));

        assertThat(terminalEvents).containsExactly("completed");
        assertThat(delivered.callbacks).containsExactly("complete response");
    }

    @Test
    void should_not_throw_from_cancel_and_roll_back_when_the_handler_of_the_cancellation_throws() throws Exception {
        HandDrivenStreamingChatModel model = new HandDrivenStreamingChatModel();
        CompensableTools tools = new CompensableTools();
        AiServiceContext context = AiServiceContext.create(Assistant.class);
        context.streamingChatModel = model;
        context.toolService.compensateOnToolErrors(true);
        context.toolService.tools(List.of(tools));
        TokenStream tokenStream = new AiServiceTokenStream(parametersWithTools(context).build())
                .onCancelled(() -> {
                    throw new IllegalStateException("cannot tell the user");
                })
                .onError(error -> {});
        tokenStream.start();
        model.nextCall().onCompleteResponse(responseOf(AiMessage.from(ToolExecutionRequest.builder()
                .id("1")
                .name("credit")
                .arguments("{}")
                .build())));
        model.nextCall(); // the LLM is asked again, and has not answered yet

        assertThatNoException().isThrownBy(tokenStream::cancel);

        await().atMost(10, SECONDS)
                .untilAsserted(() -> assertThat(tools.ran).containsExactly("credit", "uncredit"));
    }

    @Test
    void start_onCancelledInvokedMultipleTimes_shouldThrowException() {
        tokenStream.onCancelled(() -> {}).onCancelled(() -> {}).ignoreErrors();

        assertThatThrownBy(() -> tokenStream.start())
                .isExactlyInstanceOf(IllegalConfigurationException.class)
                .hasMessage("onCancelled can be invoked on TokenStream at most 1 time");
    }

    @Test
    void should_not_carry_a_cancellation_over_to_the_next_start() throws Exception {
        HandDrivenStreamingChatModel model = new HandDrivenStreamingChatModel();
        Delivered delivered = new Delivered();
        TokenStream tokenStream =
                delivered.of(new AiServiceTokenStream(parametersWithTools(contextWithTools(model)).build()));
        tokenStream.start();
        model.nextCall().onCompleteResponse(responseOf(AiMessage.from("It is 42 degrees")));

        // for example in a finally block, once the first run has ended
        tokenStream.cancel();
        tokenStream.start();

        model.nextCall().onCompleteResponse(responseOf(AiMessage.from("It is 42 degrees")));
        assertThat(delivered.callbacks).containsExactly("complete response", "complete response");
    }

    @Test
    void should_complete_every_run_when_start_is_called_from_several_threads_at_once() throws Exception {
        HandDrivenStreamingChatModel model = new HandDrivenStreamingChatModel();
        AtomicInteger completed = new AtomicInteger();
        TokenStream tokenStream = new AiServiceTokenStream(
                        parametersWithTools(contextWithTools(model)).build())
                .onCompleteResponse(response -> completed.incrementAndGet())
                .onError(error -> {});
        int threads = 4;
        int startsPerThread = 5_000;
        CountDownLatch go = new CountDownLatch(1);
        List<Thread> starters = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            Thread starter = new Thread(() -> {
                try {
                    go.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                for (int start = 0; start < startsPerThread; start++) {
                    tokenStream.start();
                }
            });
            starters.add(starter);
            starter.start();
        }
        go.countDown();
        for (Thread starter : starters) {
            starter.join(60_000);
        }

        // each call of start() is a run of its own: none of them ends for another one
        int starts = threads * startsPerThread;
        for (int i = 0; i < starts; i++) {
            model.nextCall().onCompleteResponse(responseOf(AiMessage.from("done")));
        }
        assertThat(completed).hasValue(starts);
    }

    @Test
    void should_not_tell_a_tool_approval_failure_of_start_after_the_cancellation() {
        HandDrivenStreamingChatModel model = new HandDrivenStreamingChatModel();
        Delivered delivered = new Delivered();
        AtomicReference<TokenStream> toCancel = new AtomicReference<>();
        TokenStream tokenStream = delivered.of(new AiServiceTokenStream(parametersWithTools(contextWithTools(model))
                        .retrievedContents(List.of(Content.from("It is warm today")))
                        .build()))
                // start() passes this kind of failure to the error handler instead of throwing it
                .onRetrieved(contents -> {
                    toCancel.get().cancel();
                    throw new ToolApprovalStateException(
                            ToolApprovalStateException.Kind.RESUME_IN_PROGRESS, "Another resume is running", null);
                });
        toCancel.set(tokenStream);

        tokenStream.start();

        assertThat(delivered.callbacks).containsExactly("cancelled");
    }

    @Test
    void should_tell_either_the_error_or_the_cancellation_when_they_come_at_the_same_time() throws Exception {
        HandDrivenStreamingChatModel model = new HandDrivenStreamingChatModel();
        AiServiceContext context = contextWithTools(model);
        ExecutorService threads = Executors.newFixedThreadPool(2);
        try {
            for (int i = 0; i < 5_000; i++) {
                List<String> ends = new CopyOnWriteArrayList<>();
                TokenStream tokenStream = new AiServiceTokenStream(
                                parametersWithTools(context).build())
                        .onCancelled(() -> ends.add("cancelled"))
                        .onError(error -> ends.add("error"));
                tokenStream.start();
                StreamingChatResponseHandler modelCall = model.nextCall();
                CyclicBarrier together = new CyclicBarrier(2);
                Future<?> failing = threads.submit(() -> {
                    together.await();
                    modelCall.onError(new IllegalStateException("the model failed"));
                    return null;
                });
                Future<?> cancelling = threads.submit(() -> {
                    together.await();
                    tokenStream.cancel();
                    return null;
                });
                failing.get(10, SECONDS);
                cancelling.get(10, SECONDS);

                // the run ends once: as failed or as cancelled, never as both
                assertThat(ends).as("run %s", i).hasSize(1);
            }
        } finally {
            threads.shutdownNow();
        }
    }

    private static final ChatRequestParameters AUTO_TOOL_CHOICE =
            ChatRequestParameters.builder().toolChoice(ToolChoice.AUTO).build();

    @Test
    void should_default_the_requests_after_a_round_of_tools_to_the_parameters_of_the_tool_context() throws Exception {
        MockStreamingChatModel model = MockStreamingChatModel.thatCallsTool("currentTemperature", Map.of())
                .thenResponds("It is 42 degrees");
        AiServiceContext context = contextWithTools(model);
        List<ChatRequest> issued = new CopyOnWriteArrayList<>();
        context.eventListenerRegistrar.register((AiServiceRequestIssuedListener) event -> issued.add(event.request()));
        AiServiceTokenStreamParameters.Builder parameters = parametersWithTools(context);
        TokenStream tokenStream = new AiServiceTokenStream(parameters
                .toolServiceContext(parameters.build().toolServiceContext().toBuilder()
                        .requestParametersAfterTools(AUTO_TOOL_CHOICE)
                        .build())
                .build());

        assertThat(answerOf(tokenStream)).isEqualTo("It is 42 degrees");

        assertThat(model.requests())
                .extracting(request -> request.parameters().toolChoice())
                .containsExactly(null, ToolChoice.AUTO);
        // the events carry the requests that are sent
        assertThat(issued)
                .extracting(request -> request.parameters().toolChoice())
                .containsExactly(null, ToolChoice.AUTO);
    }

    @Test
    void should_let_the_parameters_of_the_invocation_win_over_the_parameters_after_tools() throws Exception {
        MockStreamingChatModel model = MockStreamingChatModel.thatCallsTool("currentTemperature", Map.of())
                .thenResponds("It is 42 degrees");
        AiServiceContext context = contextWithTools(model);
        AiServiceTokenStreamParameters.Builder parameters = parametersWithTools(context);
        // the parameters of the invocation are an argument of the AI Service method
        InvocationContext invocationContext = parameters.build().invocationContext().toBuilder()
                .methodArguments(List.of(
                        ChatRequestParameters.builder().toolChoice(ToolChoice.REQUIRED).build()))
                .build();
        TokenStream tokenStream = new AiServiceTokenStream(parameters
                .invocationContext(invocationContext)
                .toolServiceContext(parameters.build().toolServiceContext().toBuilder()
                        .requestParametersAfterTools(AUTO_TOOL_CHOICE)
                        .build())
                .build());

        assertThat(answerOf(tokenStream)).isEqualTo("It is 42 degrees");

        assertThat(model.requests())
                .extracting(request -> request.parameters().toolChoice())
                .containsExactly(ToolChoice.REQUIRED, ToolChoice.REQUIRED);
    }

    private static AiServiceContext contextWithTools(StreamingChatModel modelOfTheService) {
        AiServiceContext context = AiServiceContext.create(Assistant.class);
        context.streamingChatModel = modelOfTheService;
        context.toolService.tools(List.of(new Tools()));
        return context;
    }

    private static AiServiceTokenStreamParameters.Builder parametersWithTools(AiServiceContext context) {
        return parametersWithTools(context, UserMessage.from("What is the temperature?"));
    }

    private static AiServiceTokenStreamParameters.Builder parametersWithTools(
            AiServiceContext context, UserMessage userMessage) {
        List<ChatMessage> messages = List.of(userMessage);
        InvocationContext invocationContext = InvocationContext.builder()
                .interfaceName(Assistant.class.getName())
                .methodName("chat")
                .chatMemoryId("default")
                .userMessage(userMessage)
                .build();
        return AiServiceTokenStreamParameters.builder()
                .messages(messages)
                .toolServiceContext(context.toolService.createContext(invocationContext, userMessage, messages))
                .context(context)
                .invocationContext(invocationContext);
    }

    private static String answerOf(TokenStream tokenStream) throws Exception {
        CompletableFuture<ChatResponse> completeResponse = new CompletableFuture<>();
        tokenStream
                .onCompleteResponse(completeResponse::complete)
                .onError(completeResponse::completeExceptionally)
                .start();
        return completeResponse.get(10, SECONDS).aiMessage().text();
    }

    private AiServiceTokenStream setupAiServiceTokenStream() {
        return setupAiServiceTokenStream(mock(StreamingChatModel.class));
    }

    private AiServiceTokenStream setupAiServiceTokenStream(StreamingChatModel streamingModel) {
        ChatModel chatModel = mock(ChatModel.class);

        AiServiceContext context = AiServiceContext.create(getClass());
        context.streamingChatModel = streamingModel;
        context.chatModel = chatModel;

        return new AiServiceTokenStream(AiServiceTokenStreamParameters.builder()
                .messages(messages)
                .retrievedContents(content)
                .context(context)
                .invocationContext(InvocationContext.builder()
                        .chatMemoryId(memoryId)
                        .invocationParameters(new InvocationParameters())
                        .build())
                .commonGuardrailParams(GuardrailRequestParams.builder()
                        .chatMemory(null)
                        .augmentationResult(null)
                        .userMessageTemplate("")
                        .variables(Map.of())
                        .invocationContext(DEFAULT_INVOCATION_CONTEXT)
                        .build())
                .build());
    }
}
