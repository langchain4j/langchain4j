package dev.langchain4j.service.tool.policy;

import static dev.langchain4j.service.tool.policy.ToolApprovalHarness.model;
import static dev.langchain4j.service.tool.policy.ToolApprovalHarness.policy;
import static dev.langchain4j.test.mock.MockChatModel.toolCall;
import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.service.tool.policy.ToolApprovalHarness.Mode;
import dev.langchain4j.service.tool.policy.ToolApprovalHarness.Model;
import dev.langchain4j.service.tool.policy.ToolApprovalHarness.RecordingPolicy;
import dev.langchain4j.service.tool.policy.ToolApprovalHarness.Service;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * What a tool call policy gets in each round, the same in the 4 modes of an AI Service: the conversation before the
 * reply as kept in the chat memory, the reply, and the context of the invocation, also in a round of a resume.
 */
class ToolApprovalPolicyRequestTest {

    static class Bank {

        @Tool
        String balance() {
            return "100 EUR";
        }

        @Tool(requiresApproval = true)
        String transfer(@P(name = "to") String to) {
            return "transferred";
        }
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void the_policy_gets_the_conversation_before_the_reply_as_kept_in_the_chat_memory(Mode mode) {
        AiMessage balanceCall = AiMessage.from(toolCall("balance", Map.of()));
        AiMessage transferCall = AiMessage.from(toolCall("transfer", Map.of("to", "Bob")));
        Model model = model(
                mode,
                balanceCall,
                transferCall,
                AiMessage.from(toolCall("balance", Map.of())),
                AiMessage.from("Done."));
        RecordingPolicy policy = policy(call -> ToolCallPolicyDecision.allow());
        Service service = ToolApprovalHarness.service(mode, model, services -> services.tools(new Bank())
                .systemMessage("You are a bank assistant.")
                .toolCallPolicy(policy));

        ToolApprovalRequest suspended = service.chat("alice", "Check, then pay Bob").suspension();
        service.resume("alice", suspended.approveAll()).answer();

        assertThat(policy.requests).hasSize(3);
        assertThat(policy.requests.get(0).messages())
                .containsExactly(
                        SystemMessage.from("You are a bank assistant."), UserMessage.from("Check, then pay Bob"));
        assertThat(policy.requests.get(0).aiMessage().toolExecutionRequests())
                .extracting(call -> call.name())
                .containsExactly("balance");
        List<ChatMessage> beforeTransfer = policy.requests.get(1).messages();
        assertThat(beforeTransfer).hasSize(4);
        assertThat(beforeTransfer.get(3)).isInstanceOf(ToolExecutionResultMessage.class);
        // the round of the resume gets the conversation with the results of the resumed round
        List<ChatMessage> inResume = policy.requests.get(2).messages();
        assertThat(inResume).hasSize(6);
        assertThat(((ToolExecutionResultMessage) inResume.get(5)).text()).isEqualTo("transferred");
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void the_policy_gets_the_memory_id_and_the_user_message_also_in_a_round_of_a_resume(Mode mode) {
        Model model = model(
                mode,
                AiMessage.from(toolCall("transfer", Map.of("to", "Bob"))),
                AiMessage.from(toolCall("balance", Map.of())),
                AiMessage.from("Done."));
        RecordingPolicy policy = policy(call -> ToolCallPolicyDecision.allow());
        Service service = ToolApprovalHarness.service(
                mode, model, services -> services.tools(new Bank()).toolCallPolicy(policy));

        ToolApprovalRequest suspended = service.chat("alice", "Pay Bob, then check").suspension();
        service.resume("alice", suspended.approveAll()).answer();

        assertThat(policy.requests)
                .extracting(request -> request.invocationContext().chatMemoryId())
                .containsExactly("alice", "alice");
        assertThat(policy.requests)
                .extracting(request -> request.invocationContext().userMessage().singleText())
                .containsExactly("Pay Bob, then check", "Pay Bob, then check");
    }
}
