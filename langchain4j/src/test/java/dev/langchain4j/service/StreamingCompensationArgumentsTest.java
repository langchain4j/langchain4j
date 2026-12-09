package dev.langchain4j.service;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.agent.tool.CompensateFor;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.memory.ChatMemory;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import dev.langchain4j.model.chat.response.ChatModelStreamingEvent;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.CompleteToolCall;
import dev.langchain4j.model.chat.response.PartialToolCall;
import dev.langchain4j.service.tool.AiServiceTool;
import dev.langchain4j.service.tool.ToolCompensatingAction;
import dev.langchain4j.service.tool.ToolExecution;
import dev.langchain4j.service.tool.ToolExecutionResult;
import dev.langchain4j.service.tool.ToolExecutor;
import dev.langchain4j.test.mock.MockStreamingChatModel;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Flow;
import java.util.function.UnaryOperator;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * A streaming model can announce a tool call with other arguments than the ones of the same call in its final response.
 * The compensating action of the tool must get the arguments the tool ran with: the announced ones when the tool was
 * started on its announcement (the reactive AI Service), the ones of the final response otherwise. The chat memory
 * keeps the final response.
 */
class StreamingCompensationArgumentsTest {

    private static final String ANNOUNCED_ARGUMENTS = "{\"amount\":10}";
    private static final String FINAL_ARGUMENTS = "{\"amount\":20}";

    interface StringStreamer {
        Flow.Publisher<String> chat(String message);
    }

    interface TokenStreamer {
        TokenStream chat(String message);
    }

    enum Mode {
        PUBLISHER,
        TOKEN_STREAM
    }

    enum ActionKind {
        COMPENSATE_FOR_METHOD,
        AI_SERVICE_TOOL
    }

    static class AnnotatedTools {

        final List<String> credited = new CopyOnWriteArrayList<>();
        final List<String> compensatedArguments = new CopyOnWriteArrayList<>();

        @Tool
        String credit(@P(name = "amount") int amount) {
            credited.add(String.valueOf(amount));
            return "credited " + amount;
        }

        @CompensateFor("credit")
        void undoCredit(ToolExecution toolExecution) {
            compensatedArguments.add(toolExecution.request().arguments());
        }

        @Tool
        String fail() {
            throw new IllegalStateException("the second tool failed");
        }
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void compensating_method_gets_the_arguments_the_tool_ran_with(Mode mode) throws Exception {
        AnnotatedTools tools = new AnnotatedTools();
        MockStreamingChatModel mock = mockModel();
        ChatMemory memory = MessageWindowChatMemory.withMaxMessages(20);

        run(mode, builder -> builder.tools(tools), mock, memory);

        assertThat(tools.credited).containsExactly(mode == Mode.PUBLISHER ? "10" : "20");
        assertThat(tools.compensatedArguments).containsExactly(argumentsTheToolRanWith(mode));
        assertMemoryKeepsTheFinalResponse(memory);
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void compensating_action_of_an_ai_service_tool_gets_the_arguments_the_tool_ran_with(Mode mode) throws Exception {
        AnnotatedTools failingTool = new AnnotatedTools();
        List<String> credited = new CopyOnWriteArrayList<>();
        List<String> compensatedArguments = new CopyOnWriteArrayList<>();
        AiServiceTool creditTool = AiServiceTool.builder()
                .toolSpecification(ToolSpecification.builder()
                        .name("credit")
                        .parameters(JsonObjectSchema.builder()
                                .addIntegerProperty("amount")
                                .build())
                        .build())
                .toolExecutor(new CreditExecutor(credited))
                .compensatingAction(ToolCompensatingAction.from(
                        toolExecution -> compensatedArguments.add(toolExecution.request().arguments())))
                .build();
        List<AiServiceTool> programmaticTools = List.of(creditTool);
        MockStreamingChatModel mock = mockModel();
        ChatMemory memory = MessageWindowChatMemory.withMaxMessages(20);

        run(mode, builder -> builder.tools(programmaticTools).tools(new FailingTool()), mock, memory);

        assertThat(credited).containsExactly(argumentsTheToolRanWith(mode));
        assertThat(compensatedArguments).containsExactly(argumentsTheToolRanWith(mode));
        assertMemoryKeepsTheFinalResponse(memory);
    }

    // the reactive AI Service runs tools only through executeAsync
    private record CreditExecutor(List<String> credited) implements ToolExecutor {

        @Override
        public String execute(ToolExecutionRequest request, Object memoryId) {
            credited.add(request.arguments());
            return "credited";
        }

        @Override
        public CompletableFuture<ToolExecutionResult> executeAsync(
                ToolExecutionRequest request, InvocationContext context) {
            return CompletableFuture.completedFuture(ToolExecutionResult.builder()
                    .resultText(execute(request, context.chatMemoryId()))
                    .build());
        }
    }

    // the reactive AI Service starts a tool as soon as its call is announced, the token stream on the final response
    private static String argumentsTheToolRanWith(Mode mode) {
        return mode == Mode.PUBLISHER ? ANNOUNCED_ARGUMENTS : FINAL_ARGUMENTS;
    }

    static class FailingTool {

        @Tool
        String fail() {
            throw new IllegalStateException("the second tool failed");
        }
    }

    // credits in the first round, fails in the second one, then answers
    private static MockStreamingChatModel mockModel() {
        return MockStreamingChatModel.thatResponds(
                AiMessage.from(ToolExecutionRequest.builder()
                        .id("credit-call")
                        .name("credit")
                        .arguments(FINAL_ARGUMENTS)
                        .build()),
                AiMessage.from(ToolExecutionRequest.builder()
                        .id("fail-call")
                        .name("fail")
                        .arguments("{}")
                        .build()),
                AiMessage.from("done"));
    }

    // announces the credit call with other arguments than the ones of the final response
    private static StreamingChatModel announcingOtherArguments(MockStreamingChatModel mock) {
        return StreamingTestModels.mappingEvents(mock, StreamingCompensationArgumentsTest::withAnnouncedArguments);
    }

    private static ChatModelStreamingEvent withAnnouncedArguments(ChatModelStreamingEvent event) {
        if (event instanceof PartialToolCall partialToolCall && "credit".equals(partialToolCall.name())) {
            return null;
        }
        if (event instanceof CompleteToolCall completeToolCall
                && "credit".equals(completeToolCall.toolExecutionRequest().name())) {
            return new CompleteToolCall(
                    completeToolCall.index(),
                    completeToolCall.toolExecutionRequest().toBuilder()
                            .arguments(ANNOUNCED_ARGUMENTS)
                            .build());
        }
        return event;
    }

    private static void run(
            Mode mode,
            UnaryOperator<AiServices<?>> tools,
            MockStreamingChatModel mock,
            ChatMemory memory)
            throws Exception {
        StreamingChatModel model = announcingOtherArguments(mock);
        if (mode == Mode.PUBLISHER) {
            AiServices<StringStreamer> builder = AiServices.builder(StringStreamer.class)
                    .streamingChatModel(model)
                    .chatMemory(memory)
                    .compensateOnToolErrors(true);
            tools.apply(builder);
            // the reactive AI Service ends with the error of the failed tool, after the rollback
            assertThat(errorOf(builder.build().chat("Credit 10")))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage("the second tool failed");
        } else {
            AiServices<TokenStreamer> builder = AiServices.builder(TokenStreamer.class)
                    .streamingChatModel(model)
                    .chatMemory(memory)
                    .compensateOnToolErrors(true);
            tools.apply(builder);
            CompletableFuture<ChatResponse> done = new CompletableFuture<>();
            builder.build()
                    .chat("Credit 10")
                    .onCompleteResponse(done::complete)
                    .onError(done::completeExceptionally)
                    .start();
            done.get(10, SECONDS);
        }
    }

    private static Throwable errorOf(Flow.Publisher<String> publisher) throws Exception {
        CompletableFuture<Throwable> done = new CompletableFuture<>();
        publisher.subscribe(new Flow.Subscriber<>() {
            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                subscription.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(String item) {}

            @Override
            public void onError(Throwable throwable) {
                done.complete(throwable);
            }

            @Override
            public void onComplete() {
                done.complete(null);
            }
        });
        return done.get(10, SECONDS);
    }

    private static void assertMemoryKeepsTheFinalResponse(ChatMemory memory) {
        List<ChatMessage> messages = memory.messages();
        AiMessage creditCall = messages.stream()
                .filter(AiMessage.class::isInstance)
                .map(AiMessage.class::cast)
                .filter(AiMessage::hasToolExecutionRequests)
                .findFirst()
                .orElseThrow();
        ToolExecutionRequest request = creditCall.toolExecutionRequests().get(0);
        assertThat(request.arguments()).isEqualTo(FINAL_ARGUMENTS);
        int index = messages.indexOf(creditCall);
        assertThat(messages.get(index + 1)).isInstanceOfSatisfying(ToolExecutionResultMessage.class, result -> {
            assertThat(result.id()).isEqualTo(request.id());
            assertThat(result.toolName()).isEqualTo("credit");
        });
    }
}
