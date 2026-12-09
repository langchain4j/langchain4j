package dev.langchain4j.service.tool.policy;

import static dev.langchain4j.agent.tool.ToolSpecifications.toolSpecificationFrom;
import static dev.langchain4j.test.mock.MockChatModel.toolCall;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.InstanceOfAssertFactories.type;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.memory.ChatMemory;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.observability.api.listener.AiServiceCompletedListener;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.IllegalConfigurationException;
import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.Result;
import dev.langchain4j.service.TokenStream;
import dev.langchain4j.service.UserMessage;
import dev.langchain4j.service.tool.AiServiceTool;
import dev.langchain4j.service.tool.DefaultToolExecutor;
import dev.langchain4j.service.tool.ToolExecutor;
import dev.langchain4j.service.tool.ToolProvider;
import dev.langchain4j.service.tool.ToolProviderResult;
import dev.langchain4j.test.mock.MockChatModel;
import dev.langchain4j.test.mock.MockStreamingChatModel;
import dev.langchain4j.service.tool.policy.ToolApprovalStateException.Kind;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

/**
 * Cases found by reviews: calls that could run without the approval they need, or run twice.
 */
class ToolApprovalHardeningTest {

    interface Assistant {

        Result<String> chat(String message);

        Result<String> resume(ToolApprovalResponse response);
    }

    interface MultiUserAssistant {

        Result<String> chat(@MemoryId String userId, @UserMessage String message);

        Result<String> resume(@MemoryId String userId, ToolApprovalResponse response);
    }

    interface StreamingAssistant {

        TokenStream chat(String message);

        Result<String> resume(ToolApprovalResponse response);
    }

    static class Bank {

        final List<String> calls = new CopyOnWriteArrayList<>();

        @Tool(requiresApproval = true)
        String transfer(@P(name = "to") String to, @P(name = "amount") int amount) {
            calls.add("transfer " + to + " " + amount);
            return "transferred";
        }

        @Tool
        String balance() {
            calls.add("balance");
            return "100 EUR";
        }
    }

    final Bank bank = new Bank();

    static ToolExecutionRequest transferWithoutId(String to, int amount) {
        return ToolExecutionRequest.builder()
                .name("transfer")
                .arguments("{\"to\":\"" + to + "\",\"amount\":" + amount + "}")
                .build();
    }

    @Test
    void a_tool_given_as_a_specification_and_its_default_executor_still_requires_approval() throws Exception {
        // a framework registers a proxied @Tool bean this way
        Method transfer = Bank.class.getDeclaredMethod("transfer", String.class, int.class);
        ToolSpecification specification = toolSpecificationFrom(transfer);
        Map<ToolSpecification, ToolExecutor> tools =
                Map.of(specification, new DefaultToolExecutor(bank, transfer, transfer));
        MockChatModel model = MockChatModel.thatResponds(
                        AiMessage.from(toolCall("transfer", Map.of("to", "Bob", "amount", 5))))
                .thenResponds("Sent.");
        Assistant assistant = AiServices.builder(Assistant.class)
                .chatModel(model)
                .chatMemory(MessageWindowChatMemory.withMaxMessages(20))
                .tools(tools)
                .build();

        Result<String> suspended = assistant.chat("Pay Bob 5 EUR");

        assertThat(suspended.toolApprovalRequest()).isNotNull();
        assertThat(bank.calls).isEmpty();
    }

    @Test
    void the_annotation_cannot_be_weakened_by_the_builder() throws Exception {
        Method transfer = Bank.class.getDeclaredMethod("transfer", String.class, int.class);

        AiServiceTool tool = AiServiceTool.builder()
                .toolSpecification(toolSpecificationFrom(transfer))
                .toolExecutor(new DefaultToolExecutor(bank, transfer, transfer))
                .requiresApproval(false)
                .build();

        assertThat(tool.requiresApproval()).isTrue();
        assertThat(tool.toBuilder().build().requiresApproval()).isTrue();
    }

    @Test
    void the_answers_to_a_suspension_cannot_resume_a_later_suspension_with_the_same_calls() {
        MockChatModel model = MockChatModel.thatResponds(AiMessage.from(transferWithoutId("Bob", 5)))
                .thenResponds("Sent.")
                .thenResponds(AiMessage.from(transferWithoutId("Bob", 5)));
        Assistant assistant = AiServices.builder(Assistant.class)
                .chatModel(model)
                .chatMemory(MessageWindowChatMemory.withMaxMessages(20))
                .tools(bank)
                .build();
        ToolApprovalResponse firstAnswers =
                assistant.chat("Pay Bob 5 EUR").toolApprovalRequest().approveAll();
        assistant.resume(firstAnswers);
        assertThat(bank.calls).containsExactly("transfer Bob 5");

        Result<String> secondSuspension = assistant.chat("Pay Bob 5 EUR again");

        assertThatThrownBy(() -> assistant.resume(firstAnswers)).isExactlyInstanceOf(ToolApprovalStateException.class);
        assertThat(bank.calls).containsExactly("transfer Bob 5");
        assertThat(secondSuspension.toolApprovalRequest()).isNotEqualTo(firstAnswers.toolApprovalRequest());
    }

    @Test
    void the_answers_to_a_suspension_cannot_resume_another_conversation_with_the_same_calls() {
        MockChatModel model = MockChatModel.thatResponds(AiMessage.from(transferWithoutId("Bob", 5)))
                .thenResponds(AiMessage.from(transferWithoutId("Bob", 5)));
        Map<Object, ChatMemory> memories = new ConcurrentHashMap<>();
        MultiUserAssistant assistant = AiServices.builder(MultiUserAssistant.class)
                .chatModel(model)
                .chatMemoryProvider(
                        id -> memories.computeIfAbsent(id, ignored -> MessageWindowChatMemory.withMaxMessages(20)))
                .tools(bank)
                .build();
        ToolApprovalResponse aliceAnswers =
                assistant.chat("alice", "Pay Bob 5 EUR").toolApprovalRequest().approveAll();
        assistant.chat("mallory", "Pay Bob 5 EUR");

        assertThatThrownBy(() -> assistant.resume("mallory", aliceAnswers))
                .isExactlyInstanceOf(ToolApprovalStateException.class);
        assertThat(bank.calls).isEmpty();
    }

    @Test
    void a_call_allowed_at_the_suspension_of_a_tool_that_requires_approval_at_the_resume_does_not_run() {
        AtomicBoolean requiresApprovalNow = new AtomicBoolean(false);
        List<String> calls = new CopyOnWriteArrayList<>();
        ToolProvider provider = request -> ToolProviderResult.builder()
                .add(AiServiceTool.builder()
                        .toolSpecification(ToolSpecification.builder().name("wire").build())
                        .toolExecutor((call, memoryId) -> {
                            calls.add("wire");
                            return "wired";
                        })
                        .requiresApproval(requiresApprovalNow.get())
                        .build())
                .build();
        MockChatModel model = MockChatModel.thatResponds(AiMessage.from(
                        toolCall("wire", Map.of()), toolCall("transfer", Map.of("to", "Bob", "amount", 5))))
                .thenResponds("Done.");
        ChatMemory memory = MessageWindowChatMemory.withMaxMessages(20);
        Assistant assistant = AiServices.builder(Assistant.class)
                .chatModel(model)
                .chatMemory(memory)
                .tools(bank)
                .toolProvider(provider)
                .toolCallPolicy(ToolCallPolicy.requireApprovalFor("transfer"))
                .build();
        ToolApprovalRequest request = assistant.chat("Wire and pay").toolApprovalRequest();
        requiresApprovalNow.set(true);

        Result<String> result = assistant.resume(request.approveAll());

        // the call that the policy allowed does not run with a tool that requires approval now, the approved one runs
        assertThat(result.content()).isEqualTo("Done.");
        assertThat(calls).isEmpty();
        assertThat(bank.calls).containsExactly("transfer Bob 5");
        assertThat(ToolApprovalMarker.suspendedRound(memory.messages())).isEmpty();
        assertThat(model.requests().get(1).messages())
                .filteredOn(ToolExecutionResultMessage.class::isInstance)
                .extracting(message -> ((ToolExecutionResultMessage) message).text())
                .containsExactly("The tool was not called: it changed since the call was decided", "transferred");
    }

    @Test
    void a_changed_suspended_round_in_the_chat_memory_fails_the_resume() {
        MockChatModel model = MockChatModel.thatResponds(
                AiMessage.from(toolCall("transfer", Map.of("to", "Bob", "amount", 5))));
        ChatMemory memory = MessageWindowChatMemory.withMaxMessages(20);
        Assistant assistant = AiServices.builder(Assistant.class)
                .chatModel(model)
                .chatMemory(memory)
                .tools(bank)
                .build();
        ToolApprovalRequest request = assistant.chat("Pay Bob 5 EUR").toolApprovalRequest();
        List<ChatMessage> messages = new ArrayList<>(memory.messages());
        AiMessage suspended = (AiMessage) messages.get(messages.size() - 1);
        // the reply now holds another call than the one in the suspension
        messages.set(
                messages.size() - 1,
                suspended.toBuilder()
                        .toolExecutionRequests(List.of(toolCall("balance", Map.of())))
                        .build());
        memory.set(messages);

        assertThatThrownBy(() -> assistant.resume(request.approveAll()))
                .isExactlyInstanceOf(ToolApprovalStateException.class)
                .hasMessageContaining("not the calls of the suspended LLM response")
                .asInstanceOf(type(ToolApprovalStateException.class))
                .extracting(ToolApprovalStateException::kind)
                .isEqualTo(Kind.CHAT_MEMORY_CHANGED);
        assertThat(bank.calls).isEmpty();
    }

    @Test
    void a_suspension_that_cannot_be_read_fails_new_messages_with_guidance() {
        ChatMemory memory = MessageWindowChatMemory.withMaxMessages(20);
        memory.add(AiMessage.builder()
                .toolExecutionRequests(List.of(toolCall("transfer", Map.of("to", "Bob", "amount", 5))))
                .attributes(Map.of(ToolApprovalMarker.ATTRIBUTE, "{\"version\":99}"))
                .build());
        Assistant assistant = AiServices.builder(Assistant.class)
                .chatModel(MockChatModel.thatResponds("unused"))
                .chatMemory(memory)
                .tools(bank)
                .build();

        assertThatThrownBy(() -> assistant.chat("Hello?"))
                .isExactlyInstanceOf(ToolApprovalStateException.class)
                .hasMessageContaining("cannot be read")
                .hasMessageContaining("clear the chat memory")
                .asInstanceOf(type(ToolApprovalStateException.class))
                .extracting(ToolApprovalStateException::kind)
                .isEqualTo(Kind.SUSPENSION_UNREADABLE);
    }

    @Test
    void a_streaming_invocation_can_be_resumed_by_a_blocking_method() throws Exception {
        MockStreamingChatModel streamingModel = MockStreamingChatModel.thatResponds(
                AiMessage.from(toolCall("transfer", Map.of("to", "Bob", "amount", 5))));
        MockChatModel model = MockChatModel.thatResponds("Sent.");
        StreamingAssistant assistant = AiServices.builder(StreamingAssistant.class)
                .streamingChatModel(streamingModel)
                .chatModel(model)
                .chatMemory(MessageWindowChatMemory.withMaxMessages(20))
                .tools(bank)
                .build();
        CompletableFuture<Object> end = new CompletableFuture<>();
        assistant.chat("Pay Bob 5 EUR")
                .onPartialResponse(ignored -> {})
                .onToolApprovalRequested(end::complete)
                .onCompleteResponse(end::complete)
                .onError(end::complete)
                .start();
        ToolApprovalRequest request = (ToolApprovalRequest) end.get(10, SECONDS);

        Result<String> resumed = assistant.resume(request.approveAll());

        assertThat(resumed.content()).isEqualTo("Sent.");
        assertThat(bank.calls).containsExactly("transfer Bob 5");
    }

    @Test
    void a_suspended_stream_reports_the_suspended_response_with_its_mark_to_listeners() throws Exception {
        MockStreamingChatModel streamingModel = MockStreamingChatModel.thatResponds(
                AiMessage.from(toolCall("transfer", Map.of("to", "Bob", "amount", 5))));
        List<Object> results = new CopyOnWriteArrayList<>();
        StreamingAssistant assistant = AiServices.builder(StreamingAssistant.class)
                .streamingChatModel(streamingModel)
                .chatModel(MockChatModel.thatResponds("unused")) // for its resume method, which returns a Result
                .chatMemory(MessageWindowChatMemory.withMaxMessages(20))
                .tools(bank)
                .registerListeners((AiServiceCompletedListener) event -> results.add(event.result().orElse(null)))
                .build();
        CompletableFuture<Object> end = new CompletableFuture<>();

        assistant.chat("Pay Bob 5 EUR")
                .onPartialResponse(ignored -> {})
                .onToolApprovalRequested(end::complete)
                .onCompleteResponse(end::complete)
                .onError(end::complete)
                .start();
        end.get(10, SECONDS);

        assertThat(results).hasSize(1);
        AiMessage reported = ((ChatResponse) results.get(0)).aiMessage();
        assertThat(ToolApprovalMarker.suspendedRound(reported)).isPresent();
    }

    @Test
    void a_resume_method_with_a_parameter_it_cannot_take_fails_the_build_not_the_resume() {
        interface Wrong {
            Result<String> chat(String message);

            Result<String> resume(ToolApprovalResponse response, String note);
        }

        assertThatThrownBy(() -> AiServices.builder(Wrong.class)
                        .chatModel(MockChatModel.thatResponds("unused"))
                        .chatMemory(MessageWindowChatMemory.withMaxMessages(20))
                        .tools(bank)
                        .build())
                .isExactlyInstanceOf(IllegalConfigurationException.class);
    }
}
