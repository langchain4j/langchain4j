package dev.langchain4j.service.tool.policy;

import static dev.langchain4j.service.tool.policy.ToolApprovalHarness.model;
import static dev.langchain4j.service.tool.policy.ToolApprovalHarness.service;
import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.memory.ChatMemory;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.service.AiServiceStreamingEvent;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.Result;
import dev.langchain4j.service.TokenStream;
import dev.langchain4j.service.tool.policy.ToolApprovalHarness.End;
import dev.langchain4j.service.tool.policy.ToolApprovalHarness.Mode;
import dev.langchain4j.service.tool.policy.ToolApprovalHarness.Model;
import dev.langchain4j.service.tool.policy.ToolApprovalHarness.Service;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * Equal tool calls in one LLM response (the same id, name and arguments, as from an LLM that sends no ids) are still
 * separate calls: each one gets its own decision, its own execution and its own result, in the order of the LLM.
 */
class ToolApprovalEqualCallsTest {

    static final String ONLY_ONE = "Only one reminder, please.";

    static class Reminders {

        final AtomicInteger sent = new AtomicInteger();
        final List<String> calls = new CopyOnWriteArrayList<>();

        @Tool
        String sendReminder(@P(name = "to") String to) {
            calls.add(to);
            return "Reminder " + sent.incrementAndGet() + " sent to " + to;
        }
    }

    final Reminders reminders = new Reminders();

    static ToolExecutionRequest reminderToBob() {
        return ToolExecutionRequest.builder()
                .name("sendReminder")
                .arguments("{\"to\":\"Bob\"}")
                .build();
    }

    /**
     * A model that sends tool calls without ids, as some providers do, so that two calls of the same tool with the
     * same arguments reach the AI Service as equal calls.
     */
    static Model modelWithoutToolCallIds(Mode mode, AiMessage... steps) {
        Model model = model(mode, steps);
        if (model.chatModel() != null) {
            model.chatModel().withToolCallIdsAsGiven();
        } else {
            model.streamingChatModel().withToolCallIdsAsGiven();
        }
        return model;
    }

    static List<String> toolResults(List<ChatMessage> memory) {
        return memory.stream()
                .filter(ToolExecutionResultMessage.class::isInstance)
                .map(message -> ((ToolExecutionResultMessage) message).text())
                .toList();
    }

    interface BlockingAssistant {

        Result<String> chat(String message);
    }

    interface AsyncAssistant {

        CompletableFuture<Result<String>> chat(String message);
    }

    interface StreamingAssistant {

        TokenStream chat(String message);
    }

    interface ReactiveAssistant {

        Flow.Publisher<AiServiceStreamingEvent> chat(String message);
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void without_approval_both_equal_calls_run_and_each_keeps_its_own_result(Mode mode) {
        Model model = modelWithoutToolCallIds(mode, AiMessage.from(reminderToBob(), reminderToBob()), AiMessage.from("Done."));
        ChatMemory memory = MessageWindowChatMemory.withMaxMessages(10);

        End end =
                switch (mode) {
                    case BLOCKING -> ToolApprovalHarness.blocking(() -> AiServices.builder(BlockingAssistant.class)
                            .chatModel(model.chatModel())
                            .chatMemory(memory)
                            .tools(reminders)
                            .build()
                            .chat("Remind Bob twice"));
                    case ASYNC -> ToolApprovalHarness.async(() -> AiServices.builder(AsyncAssistant.class)
                            .chatModel(model.chatModel())
                            .chatMemory(memory)
                            .tools(reminders)
                            .build()
                            .chat("Remind Bob twice"));
                    case TOKEN_STREAM -> ToolApprovalHarness.tokenStream(
                            () -> AiServices.builder(StreamingAssistant.class)
                                    .streamingChatModel(model.streamingChatModel())
                                    .chatMemory(memory)
                                    .tools(reminders)
                                    .build()
                                    .chat("Remind Bob twice"));
                    case REACTIVE -> ToolApprovalHarness.reactive(() -> AiServices.builder(ReactiveAssistant.class)
                            .streamingChatModel(model.streamingChatModel())
                            .chatMemory(memory)
                            .tools(reminders)
                            .build()
                            .chat("Remind Bob twice"));
                };

        assertThat(end.answer()).isEqualTo("Done.");
        assertThat(reminders.calls).containsExactly("Bob", "Bob");
        assertThat(toolResults(memory.messages()))
                .containsExactlyInAnyOrder("Reminder 1 sent to Bob", "Reminder 2 sent to Bob");
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void the_same_call_object_twice_is_two_calls(Mode mode) {
        ToolExecutionRequest call = reminderToBob();
        Model model = modelWithoutToolCallIds(mode, AiMessage.from(call, call), AiMessage.from("Done."));
        AtomicInteger asked = new AtomicInteger();
        Service service = service(mode, model, services -> services.tools(reminders)
                .toolCallPolicy(ToolCallPolicy.forEachToolCall((toolCall, request) -> asked.getAndIncrement() == 0
                        ? ToolCallPolicyDecision.allow()
                        : ToolCallPolicyDecision.deny(ONLY_ONE))));

        assertThat(service.chat("Remind Bob twice").answer()).isEqualTo("Done.");

        assertThat(reminders.calls).containsExactly("Bob");
        assertThat(toolResults(service.memory())).containsExactly("Reminder 1 sent to Bob", ONLY_ONE);
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void the_policy_decides_about_each_equal_call(Mode mode) {
        Model model = modelWithoutToolCallIds(mode, AiMessage.from(reminderToBob(), reminderToBob()), AiMessage.from("Done."));
        AtomicInteger asked = new AtomicInteger();
        Service service = service(mode, model, services -> services.tools(reminders)
                .toolCallPolicy(ToolCallPolicy.forEachToolCall((toolCall, request) -> asked.getAndIncrement() == 0
                        ? ToolCallPolicyDecision.deny(ONLY_ONE)
                        : ToolCallPolicyDecision.allow())));

        assertThat(service.chat("Remind Bob twice").answer()).isEqualTo("Done.");

        assertThat(reminders.calls).containsExactly("Bob");
        assertThat(toolResults(service.memory())).containsExactly(ONLY_ONE, "Reminder 1 sent to Bob");
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void the_approver_decides_about_each_equal_call(Mode mode) {
        Model model = modelWithoutToolCallIds(mode, AiMessage.from(reminderToBob(), reminderToBob()), AiMessage.from("Done."));
        AtomicInteger asked = new AtomicInteger();
        Service service = service(mode, model, services -> services.tools(reminders)
                .toolCallPolicy(ToolCallPolicy.requireApprovalFor("sendReminder"))
                .toolCallApprover(ToolCallApprover.forEachToolCall((toolCall, request) -> asked.getAndIncrement() == 0
                        ? ToolCallApproverDecision.approve()
                        : ToolCallApproverDecision.reject(ONLY_ONE))));

        assertThat(service.chat("Remind Bob twice").answer()).isEqualTo("Done.");

        assertThat(reminders.calls).containsExactly("Bob");
        assertThat(toolResults(service.memory())).containsExactly("Reminder 1 sent to Bob", ONLY_ONE);
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void the_application_approves_one_equal_call_and_rejects_the_other(Mode mode) {
        Model model = modelWithoutToolCallIds(mode, AiMessage.from(reminderToBob(), reminderToBob()), AiMessage.from("Done."));
        Service service = service(mode, model, services -> services.tools(reminders)
                .toolCallPolicy(ToolCallPolicy.requireApprovalFor("sendReminder")));
        ToolApprovalRequest suspended = service.chat("Remind Bob twice").suspension();
        assertThat(suspended.pendingToolCalls()).hasSize(2);

        AtomicInteger decided = new AtomicInteger();
        ToolApprovalResponse response = ToolApprovalRequest.fromJson(suspended.toJson())
                .decide(call -> decided.getAndIncrement() == 0
                        ? ToolApprovalDecision.reject(ONLY_ONE)
                        : ToolApprovalDecision.approve());

        assertThat(service.resume(response).answer()).isEqualTo("Done.");

        assertThat(reminders.calls).containsExactly("Bob");
        assertThat(toolResults(service.memory())).containsExactly(ONLY_ONE, "Reminder 1 sent to Bob");
    }
}
