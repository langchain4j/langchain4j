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
import dev.langchain4j.exception.SchemaEnforcementFailedException;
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

/**
 * A response the provider could not keep to the requested JSON schema (finish reason
 * {@code SCHEMA_ENFORCEMENT_FAILED}, Anthropic's {@code schema_enforcement_failed}) can be empty or cut short and hold
 * incomplete tool calls. AI Services must not run its tool calls, must not return it, and must not add it to the chat
 * memory, in any mode, with or without tool calls.
 */
class AiServiceSchemaEnforcementFailedTest {

    private static final String REFUSAL = "SCHEMA_ENFORCEMENT_FAILED";

    private static final ToolExecutionRequest PURGE_TMP = ToolExecutionRequest.builder()
            .id("call-1")
            .name("purge")
            .arguments("{\"arg0\": \"/tmp\"}")
            .build();

    private static final ToolExecutionRequest PURGE_HOME = ToolExecutionRequest.builder()
            .id("call-2")
            .name("purge")
            .arguments("{\"arg0\": \"/home\"}")
            .build();

    static class FileTools {

        final List<String> invocations = new CopyOnWriteArrayList<>();

        @Tool("Delete all files under a directory")
        String purge(String path) {
            invocations.add("purge(" + path + ")");
            return "purged " + path;
        }
    }

    static class Bank {

        final List<String> calls = new CopyOnWriteArrayList<>();

        @Tool
        String credit(String name) {
            calls.add("credit:" + name);
            return "credited " + name;
        }

        @CompensateFor("credit")
        void uncredit(String name) {
            calls.add("uncredit:" + name);
        }
    }

    interface Assistant {

        String chat(String message);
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

        @Override
        public void onNext(AiServiceStreamingEvent event) {}

        @Override
        public void onError(Throwable throwable) {
            terminated.completeExceptionally(throwable);
        }

        @Override
        public void onComplete() {
            terminated.complete(null);
        }
    }

    private static ChatResponse schemaFailed(AiMessage aiMessage) {
        return ChatResponse.builder()
                .aiMessage(aiMessage)
                .finishReason(FinishReason.SCHEMA_ENFORCEMENT_FAILED)
                .build();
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

    // Scenario: blocking, the response requests a tool call and the provider stopped enforcing the schema.
    // Expected: the tool does not run, the caller gets the exception with the response, memory holds only the user
    // message.
    @Test
    void sync_service_should_refuse_the_tool_calls_of_the_response() {

        FileTools tools = new FileTools();
        ChatMemory memory = MessageWindowChatMemory.withMaxMessages(10);
        ChatResponse response = schemaFailed(AiMessage.from(PURGE_TMP));
        Assistant assistant = AiServices.builder(Assistant.class)
                .chatModel(MockChatModel.thatResponds(response))
                .chatMemory(memory)
                .tools(tools)
                .build();

        assertThatThrownBy(() -> assistant.chat("Clean up the temp directory"))
                .isInstanceOf(SchemaEnforcementFailedException.class)
                .hasMessageContaining(REFUSAL)
                .extracting(e -> ((SchemaEnforcementFailedException) e).chatResponse())
                .isEqualTo(response);

        assertThat(tools.invocations).isEmpty();
        assertOnlyTheUserMessageIsInMemory(memory);
    }

    // Scenario: blocking, no tools, the response is a cut-short JSON answer.
    // Expected: unlike a LENGTH answer, it is not returned (it would reach the output parser as if complete) and it is
    // not added to memory.
    @Test
    void sync_service_should_not_return_an_answer_without_tool_calls() {

        ChatMemory memory = MessageWindowChatMemory.withMaxMessages(10);
        Assistant assistant = AiServices.builder(Assistant.class)
                .chatModel(MockChatModel.thatResponds(schemaFailed(AiMessage.from("{\"next\": {\"next\": "))))
                .chatMemory(memory)
                .build();

        assertThatThrownBy(() -> assistant.chat("Give me the JSON"))
                .isInstanceOf(SchemaEnforcementFailedException.class)
                .hasMessageContaining(REFUSAL);

        assertOnlyTheUserMessageIsInMemory(memory);
    }

    // Scenario: blocking, round 1 is a normal tool call, the response of round 2 failed schema enforcement.
    // Expected: round 1 runs and stays in memory; round 2 is refused and not added.
    @Test
    void sync_service_should_refuse_a_second_round() {

        FileTools tools = new FileTools();
        ChatMemory memory = MessageWindowChatMemory.withMaxMessages(10);
        Assistant assistant = AiServices.builder(Assistant.class)
                .chatModel(MockChatModel.thatResponds(AiMessage.from(PURGE_TMP))
                        .thenResponds(schemaFailed(AiMessage.from(PURGE_HOME))))
                .chatMemory(memory)
                .tools(tools)
                .build();

        assertThatThrownBy(() -> assistant.chat("Clean up"))
                .isInstanceOf(SchemaEnforcementFailedException.class)
                .hasMessageContaining(REFUSAL);

        assertThat(tools.invocations).containsExactly("purge(/tmp)");
        List<ChatMessage> messages = memory.messages();
        assertThat(messages).hasSize(3);
        assertThat(((AiMessage) messages.get(1)).toolExecutionRequests()).containsExactly(PURGE_TMP);
        assertThat(((ToolExecutionResultMessage) messages.get(2)).text()).isEqualTo("purged /tmp");
    }

    // Scenario: CompletableFuture service, the response requests a tool call.
    // Expected: the future fails with the exception, the tool does not run, memory holds only the user message.
    @Test
    void async_service_should_refuse_the_response() {

        FileTools tools = new FileTools();
        ChatMemory memory = MessageWindowChatMemory.withMaxMessages(10);
        AsyncAssistant assistant = AiServices.builder(AsyncAssistant.class)
                .chatModel(MockChatModel.thatResponds(schemaFailed(AiMessage.from(PURGE_TMP))))
                .chatMemory(memory)
                .tools(tools)
                .build();

        assertThat(assistant.chat("Clean up the temp directory"))
                .failsWithin(10, SECONDS)
                .withThrowableThat()
                .withCauseInstanceOf(SchemaEnforcementFailedException.class)
                .withMessageContaining(REFUSAL);

        assertThat(tools.invocations).isEmpty();
        assertOnlyTheUserMessageIsInMemory(memory);
    }

    // Scenario: TokenStream service, no tool calls.
    // Expected: onError receives the exception and memory holds only the user message.
    @Test
    void token_stream_service_should_refuse_an_answer_without_tool_calls() {

        ChatMemory memory = MessageWindowChatMemory.withMaxMessages(10);
        TokenStreamAssistant assistant = AiServices.builder(TokenStreamAssistant.class)
                .streamingChatModel(MockStreamingChatModel.thatResponds(schemaFailed(AiMessage.from("{\"next\""))))
                .chatMemory(memory)
                .build();

        assertThat(start(assistant.chat("Give me the JSON")))
                .failsWithin(10, SECONDS)
                .withThrowableThat()
                .withCauseInstanceOf(SchemaEnforcementFailedException.class)
                .withMessageContaining(REFUSAL);

        assertOnlyTheUserMessageIsInMemory(memory);
    }

    // Scenario: TokenStream service without concurrent tools, the response requests a tool call.
    // Expected: the tool does not run, onError receives the exception, memory holds only the user message.
    @Test
    void token_stream_service_should_refuse_the_tool_calls_of_the_response() {

        FileTools tools = new FileTools();
        ChatMemory memory = MessageWindowChatMemory.withMaxMessages(10);
        TokenStreamAssistant assistant = AiServices.builder(TokenStreamAssistant.class)
                .streamingChatModel(MockStreamingChatModel.thatResponds(schemaFailed(AiMessage.from(PURGE_TMP))))
                .chatMemory(memory)
                .tools(tools)
                .build();

        assertThat(start(assistant.chat("Clean up the temp directory")))
                .failsWithin(10, SECONDS)
                .withThrowableThat()
                .withCauseInstanceOf(SchemaEnforcementFailedException.class)
                .withMessageContaining(REFUSAL);

        assertThat(tools.invocations).isEmpty();
        assertOnlyTheUserMessageIsInMemory(memory);
    }

    // Scenario: reactive service with concurrent tools and compensation on, the response holds two tool calls (earlier
    // strict tool calls can stay in such a response). The first one starts while the response streams; the last one is
    // held back until the response ends.
    // Expected: the held-back call never runs, the one that ran is rolled back, the message says tools may have run,
    // memory holds only the user message.
    @Test
    void reactive_service_with_concurrent_tools_should_roll_back_a_tool_that_ran() {

        Bank bank = new Bank();
        ChatMemory memory = MessageWindowChatMemory.withMaxMessages(10);
        List<ToolCompensatedEvent> compensatedEvents = new CopyOnWriteArrayList<>();
        ToolExecutionRequest creditMario = ToolExecutionRequest.builder()
                .id("credit-mario")
                .name("credit")
                .arguments("{\"arg0\": \"Mario\"}")
                .build();
        ToolExecutionRequest creditAnna = ToolExecutionRequest.builder()
                .id("credit-anna")
                .name("credit")
                .arguments("{\"arg0\": \"Anna\"}")
                .build();
        ExecutorService toolExecutor = Executors.newSingleThreadExecutor();
        EventCollector collector = new EventCollector();
        try {
            ReactiveAssistant assistant = AiServices.builder(ReactiveAssistant.class)
                    .streamingChatModel(
                            MockStreamingChatModel.thatResponds(schemaFailed(AiMessage.from(creditMario, creditAnna))))
                    .chatMemory(memory)
                    .tools(bank)
                    .executeToolsConcurrently(toolExecutor)
                    .compensateOnToolErrors(true)
                    .registerListener((ToolCompensatedEventListener) compensatedEvents::add)
                    .build();
            assistant.chat("Pay everyone").subscribe(collector);

            assertThat(collector.terminated)
                    .failsWithin(10, SECONDS)
                    .withThrowableThat()
                    .withCauseInstanceOf(SchemaEnforcementFailedException.class)
                    .withMessageContaining(REFUSAL)
                    .withMessageContaining("may have run");
        } finally {
            toolExecutor.shutdownNow();
        }

        assertThat(bank.calls).containsExactly("credit:Mario", "uncredit:Mario");
        assertThat(compensatedEvents).singleElement().satisfies(event -> {
            assertThat(event.request()).isEqualTo(creditMario);
            assertThat(event.reason()).isEqualTo(CompensationReason.RESPONSE_TRUNCATED);
        });
        assertOnlyTheUserMessageIsInMemory(memory);
    }
}
