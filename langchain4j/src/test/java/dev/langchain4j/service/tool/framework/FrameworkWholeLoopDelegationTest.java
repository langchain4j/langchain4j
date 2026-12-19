package dev.langchain4j.service.tool.framework;

import static dev.langchain4j.data.message.ChatMessageType.AI;
import static dev.langchain4j.data.message.ChatMessageType.TOOL_EXECUTION_RESULT;
import static dev.langchain4j.data.message.ChatMessageType.USER;
import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.memory.ChatMemory;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.request.ChatRequestParameters;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.CompleteToolCall;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import dev.langchain4j.service.AiServiceContext;
import dev.langchain4j.service.AiServiceTokenStream;
import dev.langchain4j.service.AiServiceTokenStreamParameters;
import dev.langchain4j.service.tool.ToolExecutor;
import dev.langchain4j.service.tool.ToolServiceContext;
import dev.langchain4j.service.tool.ToolServiceResult;
import dev.langchain4j.test.mock.MockChatModel;
import dev.langchain4j.test.mock.MockStreamingChatModel;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * A framework that implements the AI Service methods itself, as Quarkus LangChain4j does, delegates the whole tool loop
 * to LangChain4j: it gives the tools of each invocation in a {@link ToolServiceContext} it builds, never registers them
 * on the tool service, and makes the model calls itself.
 */
@Timeout(value = 15, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class FrameworkWholeLoopDelegationTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final String MEMORY_ID = "conversation-1";
    private static final String FRAMEWORK_THREAD = "framework-worker";
    private static final ToolSpecification LOOKUP =
            ToolSpecification.builder().name("lookup").description("Looks up").build();

    private static final ToolExecutionRequest LOOKUP_CALL = ToolExecutionRequest.builder()
            .id("1")
            .name("lookup")
            .arguments("{}")
            .build();

    private static final UserMessage USER_MESSAGE = UserMessage.from("Look it up");
    private static final InvocationContext INVOCATION = InvocationContext.builder()
            .interfaceName("Assistant")
            .methodName("chat")
            .chatMemoryId(MEMORY_ID)
            .userMessage(USER_MESSAGE)
            .build();

    interface Assistant {
        String chat(String message);
    }

    private final ExecutorService frameworkExecutor =
            Executors.newSingleThreadExecutor(runnable -> new Thread(runnable, FRAMEWORK_THREAD));

    private final List<String> toolThreads = new CopyOnWriteArrayList<>();

    private final ToolExecutor lookup = (request, memoryId) -> {
        toolThreads.add(Thread.currentThread().getName());
        return "found";
    };

    @AfterEach
    void shutDownFrameworkExecutor() {
        frameworkExecutor.shutdownNow();
    }

    /** The tools of one invocation, as a framework builds them. */
    private ToolServiceContext buildFrameworkToolContext() {
        return ToolServiceContext.builder()
                .effectiveTools(List.of(LOOKUP))
                .availableTools(List.of(LOOKUP))
                .toolExecutors(Map.of("lookup", lookup))
                .build();
    }

    private static ChatMemory createMemoryWithUserMessage() {
        ChatMemory memory =
                MessageWindowChatMemory.builder().id(MEMORY_ID).maxMessages(10).build();
        memory.add(USER_MESSAGE);
        return memory;
    }

    @Test
    void a_blocking_invocation_runs_the_tools_and_calls_the_model_of_the_framework_until_the_final_answer() {
        AiServiceContext context = AiServiceContext.create(Assistant.class);
        ChatMemory memory = createMemoryWithUserMessage();
        MockChatModel frameworkModel = MockChatModel.thatResponds("It was found");
        var frameworkRequests = new CopyOnWriteArrayList<ChatRequest>();

        ToolServiceResult result = context.toolService.executeInferenceAndToolsLoop(
                context,
                MEMORY_ID,
                ChatResponse.builder().aiMessage(AiMessage.from(LOOKUP_CALL)).build(),
                ChatRequestParameters.builder().build(),
                new ArrayList<>(memory.messages()),
                memory,
                INVOCATION,
                buildFrameworkToolContext(),
                request -> {
                    frameworkRequests.add(request);
                    return frameworkModel.chat(request);
                });

        assertThat(result.toolApprovalRequest()).isNull();
        assertThat(result.immediateToolReturn()).isFalse();
        assertThat(result.finalResponse().aiMessage().text()).isEqualTo("It was found");
        assertThat(result.toolExecutions())
                .singleElement()
                .satisfies(execution -> assertThat(execution.result()).isEqualTo("found"));
        assertThat(result.intermediateResponses())
                .singleElement()
                .satisfies(response ->
                        assertThat(response.aiMessage().toolExecutionRequests()).containsExactly(LOOKUP_CALL));
        assertThat(toolThreads).singleElement().isEqualTo(Thread.currentThread().getName());
        assertThat(frameworkRequests)
                .singleElement()
                .satisfies(request -> assertThat(request.messages())
                        .last()
                        .isInstanceOfSatisfying(
                                ToolExecutionResultMessage.class,
                                message -> assertThat(message.text()).isEqualTo("found")));
        assertThat(memory.messages())
                .extracting(ChatMessage::type)
                .containsExactly(USER, AI, TOOL_EXECUTION_RESULT, AI);
    }

    @Test
    void a_token_stream_runs_the_tools_and_calls_the_model_again_on_the_thread_the_framework_delivers_the_response_on()
            throws Exception {
        AiServiceContext context = AiServiceContext.create(Assistant.class);
        ChatMemory memory = createMemoryWithUserMessage();
        context.initChatMemories(memory);
        MockStreamingChatModel model =
                MockStreamingChatModel.thatResponds(AiMessage.from(LOOKUP_CALL), AiMessage.from("It was found"));
        DispatchingStreamingChatModel frameworkModel = new DispatchingStreamingChatModel(model, frameworkExecutor);

        AiServiceTokenStream tokenStream = new AiServiceTokenStream(AiServiceTokenStreamParameters.builder()
                .messages(new ArrayList<>(memory.messages()))
                .toolServiceContext(buildFrameworkToolContext())
                .context(context)
                .invocationContext(INVOCATION)
                .streamingChatModel(frameworkModel)
                .toolExecutor(context.toolService.executor())
                .toolArgumentsErrorHandler(context.toolService.argumentsErrorHandler())
                .toolExecutionErrorHandler(context.toolService.executionErrorHandler())
                .build());

        var answer = new CompletableFuture<ChatResponse>();
        tokenStream
                .onCompleteResponse(answer::complete)
                .onError(answer::completeExceptionally)
                .start();

        assertThat(answer)
                .succeedsWithin(TIMEOUT)
                .satisfies(response -> assertThat(response.aiMessage().text()).isEqualTo("It was found"));
        // without a tool executor, the tools run, and the model is called again, on the thread that delivers the
        // complete response: a framework chooses that thread when it delivers the response
        assertThat(toolThreads).containsExactly(FRAMEWORK_THREAD);
        assertThat(frameworkModel.callingThreads)
                .containsExactly(Thread.currentThread().getName(), FRAMEWORK_THREAD);
        assertThat(model.requests())
                .last()
                .satisfies(request -> assertThat(request.messages())
                        .last()
                        .isInstanceOfSatisfying(
                                ToolExecutionResultMessage.class,
                                message -> assertThat(message.text()).isEqualTo("found")));
        assertThat(memory.messages())
                .extracting(ChatMessage::type)
                .containsExactly(USER, AI, TOOL_EXECUTION_RESULT, AI);
    }

    /**
     * A streaming model of a framework that delivers each complete response on a thread of its own choice, as Quarkus
     * LangChain4j does to leave the event loop before the tools run.
     */
    private static final class DispatchingStreamingChatModel implements StreamingChatModel {
        private final StreamingChatModel delegate;
        private final ExecutorService executor;
        private final List<String> callingThreads = new CopyOnWriteArrayList<>();

        private DispatchingStreamingChatModel(StreamingChatModel delegate, ExecutorService executor) {
            this.delegate = delegate;
            this.executor = executor;
        }

        @Override
        public void chat(ChatRequest chatRequest, StreamingChatResponseHandler handler) {
            callingThreads.add(Thread.currentThread().getName());
            delegate.chat(chatRequest, new StreamingChatResponseHandler() {

                @Override
                public void onPartialResponse(String partialResponse) {
                    handler.onPartialResponse(partialResponse);
                }

                @Override
                public void onCompleteToolCall(CompleteToolCall completeToolCall) {
                    handler.onCompleteToolCall(completeToolCall);
                }

                @Override
                public void onCompleteResponse(ChatResponse completeResponse) {
                    executor.execute(() -> handler.onCompleteResponse(completeResponse));
                }

                @Override
                public void onError(Throwable error) {
                    handler.onError(error);
                }
            });
        }
    }
}
