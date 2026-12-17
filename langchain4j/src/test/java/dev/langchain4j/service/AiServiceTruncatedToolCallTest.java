package dev.langchain4j.service;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.agent.tool.CompensateFor;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.exception.ResponseTruncatedException;
import dev.langchain4j.memory.ChatMemory;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.output.FinishReason;
import dev.langchain4j.observability.api.event.CompensationReason;
import dev.langchain4j.observability.api.event.ToolCompensatedEvent;
import dev.langchain4j.observability.api.listener.ToolCompensatedEventListener;
import dev.langchain4j.test.mock.MockChatModel;
import dev.langchain4j.test.mock.MockStreamingChatModel;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * A response cut off by the output token limit (finish reason {@code LENGTH}) can hold tool calls with missing or
 * incomplete arguments. AI Services must not run them, in any mode, and must not leave the chat memory with a tool call
 * that has no result, because providers reject such a history.
 */
class AiServiceTruncatedToolCallTest {

    private static final String REFUSAL = "cut off by the output token limit";

    private static final ToolExecutionRequest PURGE_TMP = ToolExecutionRequest.builder()
            .id("call-1")
            .name("purge")
            .arguments("{\"arg0\": \"/tmp\"}")
            .build();

    // the output was cut right after the tool name, before any argument
    private static final ToolExecutionRequest PURGE_CUT_OFF = ToolExecutionRequest.builder()
            .id("call-2")
            .name("purge")
            .arguments("")
            .build();

    static class FileTools {

        final List<String> invocations = new CopyOnWriteArrayList<>();

        @Tool("Delete all files under a directory")
        String purge(String path) {
            invocations.add("purge(" + path + ")");
            return "purged " + path;
        }
    }

    interface Assistant {

        String chat(String message);
    }

    interface ResultAssistant {

        Result<String> chat(String message);
    }

    interface AsyncAssistant {

        CompletableFuture<String> chat(String message);
    }

    interface TokenStreamAssistant {

        TokenStream chat(String message);
    }

    interface ReactiveAssistant {

        Flow.Publisher<AiServiceStreamingEvent> chat(String message);
    }

    static class EventCollector implements Flow.Subscriber<AiServiceStreamingEvent> {

        final CompletableFuture<Void> terminated = new CompletableFuture<>();

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            subscription.request(Long.MAX_VALUE);
        }

        final List<AiServiceStreamingEvent> events = new CopyOnWriteArrayList<>();

        @Override
        public void onNext(AiServiceStreamingEvent event) {
            events.add(event);
        }

        @Override
        public void onError(Throwable throwable) {
            terminated.completeExceptionally(throwable);
        }

        @Override
        public void onComplete() {
            terminated.complete(null);
        }
    }

    private static ChatResponse cutOff(AiMessage aiMessage) {
        return ChatResponse.builder()
                .aiMessage(aiMessage)
                .finishReason(FinishReason.LENGTH)
                .build();
    }

    private static ChatResponse cutOffInToolCall() {
        return cutOff(AiMessage.from(PURGE_CUT_OFF));
    }

    // round 1 is a complete tool call, round 2 is cut off inside another tool call
    private static MockChatModel secondRoundCutOffModel() {
        return MockChatModel.thatResponds(AiMessage.from(PURGE_TMP)).thenResponds(cutOffInToolCall());
    }

    private static MockStreamingChatModel secondRoundCutOffStreamingModel() {
        return MockStreamingChatModel.thatResponds(AiMessage.from(PURGE_TMP)).thenResponds(cutOffInToolCall());
    }

    private static CompletableFuture<ChatResponse> start(TokenStream tokenStream) {
        CompletableFuture<ChatResponse> completed = new CompletableFuture<>();
        tokenStream
                .onPartialResponse(ignored -> {})
                .onCompleteResponse(completed::complete)
                .onError(completed::completeExceptionally)
                .start();
        return completed;
    }

    private static void assertOnlyTheUserMessageIsInMemory(ChatMemory memory) {
        assertThat(memory.messages()).hasSize(1);
        assertThat(memory.messages().get(0)).isInstanceOf(UserMessage.class);
    }

    private static void assertOnlyTheFirstToolRoundIsInMemory(ChatMemory memory) {
        List<ChatMessage> messages = memory.messages();
        assertThat(messages).hasSize(3);
        assertThat(messages.get(0)).isInstanceOf(UserMessage.class);
        assertThat(((AiMessage) messages.get(1)).toolExecutionRequests()).containsExactly(PURGE_TMP);
        assertThat(((ToolExecutionResultMessage) messages.get(2)).text()).isEqualTo("purged /tmp");
    }

    // Scenario: blocking, the first response is cut off inside a tool call.
    // Expected: the tool does not run, the caller gets an exception, memory holds only the user message.
    @Test
    void sync_service_should_refuse_a_tool_call_of_a_cut_off_response() {

        FileTools tools = new FileTools();
        ChatMemory memory = MessageWindowChatMemory.withMaxMessages(10);
        Assistant assistant = AiServices.builder(Assistant.class)
                .chatModel(MockChatModel.thatResponds(cutOffInToolCall()))
                .chatMemory(memory)
                .tools(tools)
                .build();

        assertThatThrownBy(() -> assistant.chat("Clean up the temp directory"))
                .isInstanceOf(ResponseTruncatedException.class)
                .hasMessageContaining(REFUSAL)
                .extracting(e -> ((ResponseTruncatedException) e).chatResponse())
                .isEqualTo(cutOffInToolCall());

        assertThat(tools.invocations).isEmpty();
        assertOnlyTheUserMessageIsInMemory(memory);
    }

    // Scenario: blocking, the cut off response has a tool call with complete arguments.
    // Expected: still refused, because a cut off response can also lack tool calls the model meant to make.
    @Test
    void sync_service_should_refuse_a_complete_tool_call_of_a_cut_off_response() {

        FileTools tools = new FileTools();
        Assistant assistant = AiServices.builder(Assistant.class)
                .chatModel(MockChatModel.thatResponds(cutOff(AiMessage.from(PURGE_TMP))))
                .tools(tools)
                .build();

        assertThatThrownBy(() -> assistant.chat("Clean up the temp directory"))
                .isInstanceOf(ResponseTruncatedException.class)
                .hasMessageContaining(REFUSAL);

        assertThat(tools.invocations).isEmpty();
    }

    // Scenario: blocking, round 1 is complete and round 2 is cut off inside a tool call.
    // Expected: round 1 runs, round 2 is refused, memory ends with the result of round 1 and no unanswered tool call.
    @Test
    void sync_service_should_refuse_a_tool_call_of_a_cut_off_second_round() {

        FileTools tools = new FileTools();
        ChatMemory memory = MessageWindowChatMemory.withMaxMessages(10);
        Assistant assistant = AiServices.builder(Assistant.class)
                .chatModel(secondRoundCutOffModel())
                .chatMemory(memory)
                .tools(tools)
                .build();

        assertThatThrownBy(() -> assistant.chat("Clean up the temp directory"))
                .isInstanceOf(ResponseTruncatedException.class)
                .hasMessageContaining(REFUSAL);

        assertThat(tools.invocations).containsExactly("purge(/tmp)");
        assertOnlyTheFirstToolRoundIsInMemory(memory);
    }

    // Scenario: blocking, the response is cut off but requests no tool.
    // Expected: unchanged behavior, the partial answer is returned with the finish reason LENGTH.
    @Test
    void sync_service_should_still_return_a_cut_off_answer_without_tool_calls() {

        FileTools tools = new FileTools();
        ResultAssistant assistant = AiServices.builder(ResultAssistant.class)
                .chatModel(MockChatModel.thatResponds(cutOff(AiMessage.from("Once upon a"))))
                .tools(tools)
                .build();

        Result<String> result = assistant.chat("Tell me a story");

        assertThat(result.content()).isEqualTo("Once upon a");
        assertThat(result.finishReason()).isEqualTo(FinishReason.LENGTH);
        assertThat(tools.invocations).isEmpty();
    }

    // Scenario: blocking, a complete tool call whose response was not cut off.
    // Expected: unchanged behavior, the tool runs and the answer is returned.
    @Test
    void sync_service_should_still_run_a_tool_call_of_a_complete_response() {

        FileTools tools = new FileTools();
        Assistant assistant = AiServices.builder(Assistant.class)
                .chatModel(MockChatModel.thatResponds(AiMessage.from(PURGE_TMP)).thenResponds("done"))
                .tools(tools)
                .build();

        assertThat(assistant.chat("Clean up the temp directory")).isEqualTo("done");
        assertThat(tools.invocations).containsExactly("purge(/tmp)");
    }

    // Scenario: CompletableFuture service, the first response is cut off inside a tool call.
    // Expected: the future fails with the exception, the tool does not run, memory holds only the user message.
    @Test
    void async_service_should_refuse_a_tool_call_of_a_cut_off_response() {

        FileTools tools = new FileTools();
        ChatMemory memory = MessageWindowChatMemory.withMaxMessages(10);
        AsyncAssistant assistant = AiServices.builder(AsyncAssistant.class)
                .chatModel(MockChatModel.thatResponds(cutOffInToolCall()))
                .chatMemory(memory)
                .tools(tools)
                .build();

        assertThat(assistant.chat("Clean up the temp directory"))
                .failsWithin(10, SECONDS)
                .withThrowableThat()
                .withCauseInstanceOf(ResponseTruncatedException.class)
                .withMessageContaining(REFUSAL);

        assertThat(tools.invocations).isEmpty();
        assertOnlyTheUserMessageIsInMemory(memory);
    }

    // Scenario: CompletableFuture service, round 2 is cut off inside a tool call.
    // Expected: round 1 runs, round 2 is refused, memory ends with the result of round 1.
    @Test
    void async_service_should_refuse_a_tool_call_of_a_cut_off_second_round() {

        FileTools tools = new FileTools();
        ChatMemory memory = MessageWindowChatMemory.withMaxMessages(10);
        AsyncAssistant assistant = AiServices.builder(AsyncAssistant.class)
                .chatModel(secondRoundCutOffModel())
                .chatMemory(memory)
                .tools(tools)
                .build();

        assertThat(assistant.chat("Clean up the temp directory"))
                .failsWithin(10, SECONDS)
                .withThrowableThat()
                .withCauseInstanceOf(ResponseTruncatedException.class)
                .withMessageContaining(REFUSAL);

        assertThat(tools.invocations).containsExactly("purge(/tmp)");
        assertOnlyTheFirstToolRoundIsInMemory(memory);
    }

    // Scenario: TokenStream service, the first response is cut off inside a tool call.
    // Expected: onError receives the exception, the tool does not run, memory holds only the user message.
    @Test
    void token_stream_service_should_refuse_a_tool_call_of_a_cut_off_response() {

        FileTools tools = new FileTools();
        ChatMemory memory = MessageWindowChatMemory.withMaxMessages(10);
        TokenStreamAssistant assistant = AiServices.builder(TokenStreamAssistant.class)
                .streamingChatModel(MockStreamingChatModel.thatResponds(cutOffInToolCall()))
                .chatMemory(memory)
                .tools(tools)
                .build();

        assertThat(start(assistant.chat("Clean up the temp directory")))
                .failsWithin(10, SECONDS)
                .withThrowableThat()
                .withCauseInstanceOf(ResponseTruncatedException.class)
                .withMessageContaining(REFUSAL);

        assertThat(tools.invocations).isEmpty();
        assertOnlyTheUserMessageIsInMemory(memory);
    }

    // Scenario: TokenStream service, round 2 is cut off inside a tool call.
    // Expected: round 1 runs, round 2 is refused, memory ends with the result of round 1.
    @Test
    void token_stream_service_should_refuse_a_tool_call_of_a_cut_off_second_round() {

        FileTools tools = new FileTools();
        ChatMemory memory = MessageWindowChatMemory.withMaxMessages(10);
        TokenStreamAssistant assistant = AiServices.builder(TokenStreamAssistant.class)
                .streamingChatModel(secondRoundCutOffStreamingModel())
                .chatMemory(memory)
                .tools(tools)
                .build();

        assertThat(start(assistant.chat("Clean up the temp directory")))
                .failsWithin(10, SECONDS)
                .withThrowableThat()
                .withCauseInstanceOf(ResponseTruncatedException.class)
                .withMessageContaining(REFUSAL);

        assertThat(tools.invocations).containsExactly("purge(/tmp)");
        assertOnlyTheFirstToolRoundIsInMemory(memory);
    }

    // Scenario: TokenStream service with concurrent tools, the first response is cut off inside a tool call.
    // Expected: the stream fails, the cut-off tool call does not run (the latest announced call is held back until the
    // response shows that it was not cut off), and memory holds only the user message.
    @Test
    void token_stream_service_with_concurrent_tools_should_refuse_a_cut_off_response() {

        FileTools tools = new FileTools();
        ChatMemory memory = MessageWindowChatMemory.withMaxMessages(10);
        TokenStreamAssistant assistant = AiServices.builder(TokenStreamAssistant.class)
                .streamingChatModel(MockStreamingChatModel.thatResponds(cutOffInToolCall()))
                .chatMemory(memory)
                .tools(tools)
                .executeToolsConcurrently(Runnable::run)
                .build();

        assertThat(start(assistant.chat("Clean up the temp directory")))
                .failsWithin(10, SECONDS)
                .withThrowableThat()
                .withCauseInstanceOf(ResponseTruncatedException.class)
                .withMessageContaining(REFUSAL);

        assertThat(tools.invocations).isEmpty();
        assertOnlyTheUserMessageIsInMemory(memory);
    }

    // Scenario: reactive service, the first response is cut off inside a tool call.
    // Expected: the publisher terminates with the exception, the cut-off tool call does not run (the latest announced
    // call is held back until the response shows that it was not cut off), and memory holds only the user message.
    @Test
    void reactive_service_should_refuse_a_cut_off_response() {

        FileTools tools = new FileTools();
        ChatMemory memory = MessageWindowChatMemory.withMaxMessages(10);
        ReactiveAssistant assistant = AiServices.builder(ReactiveAssistant.class)
                .streamingChatModel(MockStreamingChatModel.thatResponds(cutOffInToolCall()))
                .chatMemory(memory)
                .tools(tools)
                .executeToolsConcurrently(Runnable::run)
                .build();

        EventCollector collector = new EventCollector();
        assistant.chat("Clean up the temp directory").subscribe(collector);

        assertThat(collector.terminated)
                .failsWithin(10, SECONDS)
                .withThrowableThat()
                .withCauseInstanceOf(ResponseTruncatedException.class)
                .withMessageContaining(REFUSAL);

        assertThat(tools.invocations).isEmpty();
        assertOnlyTheUserMessageIsInMemory(memory);
    }

    // Scenario: reactive service, round 2 is cut off inside a tool call.
    // Expected: the publisher terminates with the exception and memory ends with the result of round 1, without the
    // unanswered tool call of round 2. The cut-off tool call of round 2 does not run.
    @Test
    void reactive_service_should_refuse_a_cut_off_second_round() {

        FileTools tools = new FileTools();
        ChatMemory memory = MessageWindowChatMemory.withMaxMessages(10);
        ReactiveAssistant assistant = AiServices.builder(ReactiveAssistant.class)
                .streamingChatModel(secondRoundCutOffStreamingModel())
                .chatMemory(memory)
                .tools(tools)
                .build();

        EventCollector collector = new EventCollector();
        assistant.chat("Clean up the temp directory").subscribe(collector);

        assertThat(collector.terminated)
                .failsWithin(10, SECONDS)
                .withThrowableThat()
                .withCauseInstanceOf(ResponseTruncatedException.class)
                .withMessageContaining(REFUSAL);

        assertThat(tools.invocations).contains("purge(/tmp)");
        assertOnlyTheFirstToolRoundIsInMemory(memory);
    }

    private static ChatResponse completeCallThenCutOffCall() {
        return cutOff(AiMessage.from(PURGE_TMP, PURGE_CUT_OFF));
    }

    // Scenario: TokenStream service with concurrent tools, the response holds a complete tool call and then a tool call
    // cut off by the output token limit.
    // Expected: the complete call started while the response was streaming, so it ran and the message says so; the
    // cut-off call never runs.
    @Test
    void token_stream_service_with_concurrent_tools_should_never_run_the_cut_off_call_of_several() {

        FileTools tools = new FileTools();
        ChatMemory memory = MessageWindowChatMemory.withMaxMessages(10);
        TokenStreamAssistant assistant = AiServices.builder(TokenStreamAssistant.class)
                .streamingChatModel(MockStreamingChatModel.thatResponds(completeCallThenCutOffCall()))
                .chatMemory(memory)
                .tools(tools)
                .executeToolsConcurrently(Runnable::run)
                .build();

        assertThat(start(assistant.chat("Clean up the temp directory")))
                .failsWithin(10, SECONDS)
                .withThrowableThat()
                .withCauseInstanceOf(ResponseTruncatedException.class)
                .withMessageContaining(REFUSAL)
                .withMessageContaining("may have run");

        assertThat(tools.invocations).containsExactly("purge(/tmp)");
        assertOnlyTheUserMessageIsInMemory(memory);
    }

    // Scenario: reactive service, the response holds a complete tool call and then a tool call cut off by the output
    // token limit.
    // Expected: the complete call started while the response was streaming, so it ran and the message says so; the
    // cut-off call never runs.
    @Test
    void reactive_service_should_never_run_the_cut_off_call_of_several() {

        FileTools tools = new FileTools();
        ChatMemory memory = MessageWindowChatMemory.withMaxMessages(10);
        ReactiveAssistant assistant = AiServices.builder(ReactiveAssistant.class)
                .streamingChatModel(MockStreamingChatModel.thatResponds(completeCallThenCutOffCall()))
                .chatMemory(memory)
                .tools(tools)
                .executeToolsConcurrently(Runnable::run)
                .build();

        EventCollector collector = new EventCollector();
        assistant.chat("Clean up the temp directory").subscribe(collector);

        assertThat(collector.terminated)
                .failsWithin(10, SECONDS)
                .withThrowableThat()
                .withCauseInstanceOf(ResponseTruncatedException.class)
                .withMessageContaining(REFUSAL)
                .withMessageContaining("may have run");

        assertThat(tools.invocations).containsExactly("purge(/tmp)");
        assertOnlyTheUserMessageIsInMemory(memory);
    }

    // Scenario: TokenStream service with concurrent tools, the response is not cut off and holds two tool calls.
    // Expected: both calls run, also the latest announced one that was held back until the response arrived.
    @Test
    void token_stream_service_with_concurrent_tools_should_run_the_held_back_call_of_a_complete_response() {

        FileTools tools = new FileTools();
        ToolExecutionRequest purgeVar = ToolExecutionRequest.builder()
                .id("call-3")
                .name("purge")
                .arguments("{\"arg0\": \"/var\"}")
                .build();
        TokenStreamAssistant assistant = AiServices.builder(TokenStreamAssistant.class)
                .streamingChatModel(MockStreamingChatModel.thatResponds(AiMessage.from(PURGE_TMP, purgeVar))
                        .thenResponds("done"))
                .chatMemory(MessageWindowChatMemory.withMaxMessages(10))
                .tools(tools)
                .executeToolsConcurrently(Runnable::run)
                .build();

        assertThat(start(assistant.chat("Clean up the temp directories")))
                .succeedsWithin(10, SECONDS)
                .extracting(response -> response.aiMessage().text())
                .isEqualTo("done");

        assertThat(tools.invocations).containsExactlyInAnyOrder("purge(/tmp)", "purge(/var)");
    }

    // Scenario: reactive service, the response is not cut off and holds two tool calls.
    // Expected: both calls run, also the latest announced one that was held back until the response arrived.
    @Test
    void reactive_service_should_run_the_held_back_call_of_a_complete_response() {

        FileTools tools = new FileTools();
        ToolExecutionRequest purgeVar = ToolExecutionRequest.builder()
                .id("call-3")
                .name("purge")
                .arguments("{\"arg0\": \"/var\"}")
                .build();
        ReactiveAssistant assistant = AiServices.builder(ReactiveAssistant.class)
                .streamingChatModel(MockStreamingChatModel.thatResponds(AiMessage.from(PURGE_TMP, purgeVar))
                        .thenResponds("done"))
                .chatMemory(MessageWindowChatMemory.withMaxMessages(10))
                .tools(tools)
                .build();

        EventCollector collector = new EventCollector();
        assistant.chat("Clean up the temp directories").subscribe(collector);

        assertThat(collector.terminated).succeedsWithin(10, SECONDS);
        assertThat(tools.invocations).containsExactlyInAnyOrder("purge(/tmp)", "purge(/var)");
    }

    // the tests below use tools that start while the response is still streaming

    enum Mode {
        TOKEN_STREAM,
        REACTIVE
    }

    static class Bank {

        final List<String> calls = new CopyOnWriteArrayList<>();
        private final long creditMillis;

        Bank() {
            this(0);
        }

        // a credit then takes a while, and says when it finished
        Bank(long creditMillis) {
            this.creditMillis = creditMillis;
        }

        @Tool
        String credit(String name) throws InterruptedException {
            calls.add("credit:" + name);
            if (creditMillis > 0) {
                Thread.sleep(creditMillis);
                calls.add("credit finished");
            }
            return "credited " + name;
        }

        @CompensateFor("credit")
        void uncredit(String name) {
            calls.add("uncredit:" + name);
        }

        @Tool
        String block(String name) {
            calls.add("block:" + name);
            throw new IllegalStateException("cannot block " + name);
        }
    }

    private static ToolExecutionRequest call(String id, String name, String arguments) {
        return ToolExecutionRequest.builder()
                .id(id)
                .name(name)
                .arguments(arguments)
                .build();
    }

    private static final ToolExecutionRequest CREDIT_ANNA = call("credit-anna", "credit", "{\"arg0\": \"Anna\"}");
    private static final ToolExecutionRequest CREDIT_MARIO = call("credit-mario", "credit", "{\"arg0\": \"Mario\"}");
    private static final ToolExecutionRequest BLOCK_MARIO = call("block-mario", "block", "{\"arg0\": \"Mario\"}");
    private static final ToolExecutionRequest CREDIT_CUT_OFF = call("credit-cut", "credit", "{\"arg0\": \"Lu");

    /**
     * Runs an AI Service with compensation on tool errors, whose tools start while the response is streaming, and
     * returns what the caller gets: the response, or the failure.
     */
    private static CompletableFuture<?> chatWithCompensation(
            Mode mode,
            Bank bank,
            MockStreamingChatModel model,
            ChatMemory memory,
            ExecutorService toolExecutor,
            List<ToolCompensatedEvent> compensatedEvents,
            EventCollector collector) {
        if (mode == Mode.TOKEN_STREAM) {
            TokenStreamAssistant assistant = AiServices.builder(TokenStreamAssistant.class)
                    .streamingChatModel(model)
                    .chatMemory(memory)
                    .tools(bank)
                    .executeToolsConcurrently(toolExecutor)
                    .compensateOnToolErrors(true)
                    .registerListener((ToolCompensatedEventListener) compensatedEvents::add)
                    .build();
            return start(assistant.chat("Pay everyone"));
        }
        ReactiveAssistant assistant = AiServices.builder(ReactiveAssistant.class)
                .streamingChatModel(model)
                .chatMemory(memory)
                .tools(bank)
                .executeToolsConcurrently(toolExecutor)
                .compensateOnToolErrors(true)
                .registerListener((ToolCompensatedEventListener) compensatedEvents::add)
                .build();
        assistant.chat("Pay everyone").subscribe(collector);
        return collector.terminated;
    }

    private static List<CompensationReason> streamedCompensationReasons(EventCollector collector) {
        return collector.events.stream()
                .filter(event -> event instanceof AiServiceStreamingEvent.ToolCompensatedEvent)
                .map(event -> ((AiServiceStreamingEvent.ToolCompensatedEvent) event).reason())
                .toList();
    }

    // Scenario: compensation is on, the response holds a complete tool call with a compensating action and then a tool
    // call cut off by the output token limit.
    // Expected: the complete call ran while the response was streaming, so it is rolled back before the invocation
    // fails; the cut-off call never runs.
    @ParameterizedTest
    @EnumSource(Mode.class)
    void should_roll_back_a_tool_of_the_cut_off_response_that_ran(Mode mode) throws Exception {

        Bank bank = new Bank();
        ChatMemory memory = MessageWindowChatMemory.withMaxMessages(10);
        List<ToolCompensatedEvent> compensatedEvents = new CopyOnWriteArrayList<>();
        EventCollector collector = new EventCollector();
        ExecutorService toolExecutor = Executors.newSingleThreadExecutor();
        try {
            CompletableFuture<?> result = chatWithCompensation(
                    mode,
                    bank,
                    MockStreamingChatModel.thatResponds(cutOff(AiMessage.from(CREDIT_MARIO, CREDIT_CUT_OFF))),
                    memory,
                    toolExecutor,
                    compensatedEvents,
                    collector);

            assertThat(result)
                    .failsWithin(10, SECONDS)
                    .withThrowableThat()
                    .withCauseInstanceOf(ResponseTruncatedException.class)
                    .withMessageContaining("may have run");
        } finally {
            toolExecutor.shutdownNow();
        }

        assertThat(bank.calls).containsExactly("credit:Mario", "uncredit:Mario");
        assertThat(compensatedEvents).singleElement().satisfies(event -> {
            assertThat(event.request()).isEqualTo(CREDIT_MARIO);
            assertThat(event.reason()).isEqualTo(CompensationReason.RESPONSE_TRUNCATED);
        });
        if (mode == Mode.REACTIVE) {
            assertThat(streamedCompensationReasons(collector)).containsExactly(CompensationReason.RESPONSE_TRUNCATED);
        }
        assertOnlyTheUserMessageIsInMemory(memory);
    }

    // Scenario: compensation is on, a first round runs a tool, then the response of the second round holds a complete
    // tool call and then a tool call cut off by the output token limit.
    // Expected: only the tool of the cut-off response is rolled back; the tool of the complete first round is kept.
    @ParameterizedTest
    @EnumSource(Mode.class)
    void should_keep_the_tools_of_the_earlier_rounds(Mode mode) throws Exception {

        Bank bank = new Bank();
        ChatMemory memory = MessageWindowChatMemory.withMaxMessages(10);
        List<ToolCompensatedEvent> compensatedEvents = new CopyOnWriteArrayList<>();
        ExecutorService toolExecutor = Executors.newSingleThreadExecutor();
        try {
            CompletableFuture<?> result = chatWithCompensation(
                    mode,
                    bank,
                    MockStreamingChatModel.thatResponds(AiMessage.from(CREDIT_ANNA))
                            .thenResponds(cutOff(AiMessage.from(CREDIT_MARIO, CREDIT_CUT_OFF))),
                    memory,
                    toolExecutor,
                    compensatedEvents,
                    new EventCollector());

            assertThat(result)
                    .failsWithin(10, SECONDS)
                    .withThrowableThat()
                    .withCauseInstanceOf(ResponseTruncatedException.class);
        } finally {
            toolExecutor.shutdownNow();
        }

        assertThat(bank.calls).containsExactly("credit:Anna", "credit:Mario", "uncredit:Mario");
        assertThat(compensatedEvents).singleElement().satisfies(event -> {
            assertThat(event.request()).isEqualTo(CREDIT_MARIO);
            assertThat(event.reason()).isEqualTo(CompensationReason.RESPONSE_TRUNCATED);
        });
        // the complete first round stays in the chat memory, with its result
        assertThat(memory.messages()).hasSize(3);
        assertThat(memory.messages().get(2)).isInstanceOf(ToolExecutionResultMessage.class);
        assertThat(((ToolExecutionResultMessage) memory.messages().get(2)).text())
                .isEqualTo("credited Anna");
    }

    // Scenario: compensation is on, a first round runs a tool, then the response of the second round holds a tool call
    // that succeeds, a tool call that fails, and a tool call cut off by the output token limit.
    // Expected: as for any tool error, every tool that ran successfully is rolled back, also in the first round, with
    // the reason of the failure; the invocation still fails because the response was cut off.
    @ParameterizedTest
    @EnumSource(Mode.class)
    void should_roll_back_like_a_tool_error_when_a_tool_of_the_cut_off_response_failed(Mode mode) throws Exception {

        Bank bank = new Bank();
        ChatMemory memory = MessageWindowChatMemory.withMaxMessages(10);
        List<ToolCompensatedEvent> compensatedEvents = new CopyOnWriteArrayList<>();
        ExecutorService toolExecutor = Executors.newSingleThreadExecutor();
        try {
            CompletableFuture<?> result = chatWithCompensation(
                    mode,
                    bank,
                    MockStreamingChatModel.thatResponds(AiMessage.from(CREDIT_ANNA))
                            .thenResponds(cutOff(AiMessage.from(CREDIT_MARIO, BLOCK_MARIO, CREDIT_CUT_OFF))),
                    memory,
                    toolExecutor,
                    compensatedEvents,
                    new EventCollector());

            assertThat(result)
                    .failsWithin(10, SECONDS)
                    .withThrowableThat()
                    .withCauseInstanceOf(ResponseTruncatedException.class);
        } finally {
            toolExecutor.shutdownNow();
        }

        assertThat(bank.calls)
                .containsExactly("credit:Anna", "credit:Mario", "block:Mario", "uncredit:Mario", "uncredit:Anna");
        assertThat(compensatedEvents)
                .extracting(ToolCompensatedEvent::reason)
                .containsOnly(CompensationReason.TOOL_EXECUTION_FAILED)
                .hasSize(2);
        // the result of the first round says that its tool was rolled back
        assertThat(((ToolExecutionResultMessage) memory.messages().get(2)).text())
                .contains("rolled back because tool 'block' failed");
    }

    // Scenario: compensation is on, the response holds a complete tool call whose tool takes a while, on a thread of
    // its
    // own, and then a tool call cut off by the output token limit.
    // Expected: the caller gets the failure only once the tool has finished and has been rolled back.
    @ParameterizedTest
    @EnumSource(Mode.class)
    void should_fail_only_once_the_started_tools_have_ended(Mode mode) throws Exception {

        Bank bank = new Bank(300);
        List<ToolCompensatedEvent> compensatedEvents = new CopyOnWriteArrayList<>();
        ExecutorService toolExecutor = Executors.newSingleThreadExecutor();
        try {
            CompletableFuture<?> result = chatWithCompensation(
                            mode,
                            bank,
                            MockStreamingChatModel.thatResponds(cutOff(AiMessage.from(CREDIT_MARIO, CREDIT_CUT_OFF))),
                            MessageWindowChatMemory.withMaxMessages(10),
                            toolExecutor,
                            compensatedEvents,
                            new EventCollector())
                    .whenComplete((ignored, error) -> bank.calls.add("invocation failed"));

            assertThat(result).failsWithin(10, SECONDS);
        } finally {
            toolExecutor.shutdownNow();
        }

        assertThat(bank.calls)
                .containsExactly("credit:Mario", "credit finished", "uncredit:Mario", "invocation failed");
    }
}
