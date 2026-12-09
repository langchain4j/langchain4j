package dev.langchain4j.service;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNoException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;

import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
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
import dev.langchain4j.service.tool.policy.ToolCallPolicy;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.PartialResponse;
import dev.langchain4j.model.chat.response.PartialResponseContext;
import dev.langchain4j.model.chat.response.PartialThinking;
import dev.langchain4j.model.chat.response.PartialThinkingContext;
import dev.langchain4j.model.chat.response.PartialToolCall;
import dev.langchain4j.model.chat.response.PartialToolCallContext;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import dev.langchain4j.rag.content.Content;
import dev.langchain4j.service.tool.BeforeToolExecution;
import dev.langchain4j.service.tool.ToolErrorHandlerResult;
import dev.langchain4j.test.mock.MockStreamingChatModel;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import org.junit.jupiter.api.BeforeEach;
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
                .toolArgumentsErrorHandler((e, c) -> {
                    throw new RuntimeException(e);
                })
                .toolExecutionErrorHandler((e, c) -> ToolErrorHandlerResult.text(e.getMessage()))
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
                .toolArgumentsErrorHandler((e, c) -> {
                    throw new RuntimeException(e);
                })
                .toolExecutionErrorHandler((e, c) -> ToolErrorHandlerResult.text(e.getMessage()))
                .build());
    }
}
