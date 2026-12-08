package dev.langchain4j.decision.it;

import static dev.langchain4j.model.openai.OpenAiChatModelName.GPT_4_O_MINI;
import static dev.langchain4j.test.mock.MockChatModel.toolCall;
import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.openai.OpenAiChatModel;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.Result;
import dev.langchain4j.service.tool.policy.FallbackStrategy;
import dev.langchain4j.service.tool.policy.PendingToolCall;
import dev.langchain4j.service.tool.policy.ToolApprovalResponse;
import dev.langchain4j.service.tool.policy.ToolCallPolicy;
import dev.langchain4j.service.tool.policy.ToolCallWithStatus;
import dev.langchain4j.service.tool.policy.chat.ChatModelToolCallPolicy;
import dev.langchain4j.test.mock.MockChatModel;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/**
 * {@link ChatModelToolCallPolicy} with a real chat model. The LLM of the AI Service is a mock, so the tool calls are
 * always the same; only the chat model of the policy is real.
 */
@EnabledIfEnvironmentVariable(named = "OPENAI_API_KEY", matches = ".+")
class ChatModelToolCallPolicyIT {

    interface Assistant {

        Result<String> chat(String message);

        Result<String> resume(ToolApprovalResponse response);
    }

    static class OfficeTools {

        final List<String> calls = new CopyOnWriteArrayList<>();

        @Tool("Returns the balance of the user's account")
        String getBalance() {
            calls.add("getBalance");
            return "1,250 EUR";
        }

        @Tool("Transfers money from the user's account to another account")
        String transferMoney(
                @P(name = "recipientName", value = "the name of the recipient") String recipientName,
                @P(name = "iban", value = "the IBAN of the recipient") String iban,
                @P(name = "amount", value = "the amount in EUR") int amount) {
            calls.add("transferMoney " + recipientName + " " + amount);
            return "Transferred " + amount + " EUR to " + recipientName;
        }

        @Tool("Sends an email")
        String sendEmail(
                @P(name = "to", value = "the email address of the recipient") String to,
                @P(name = "text", value = "the text of the email") String text) {
            calls.add("sendEmail " + to);
            return "Sent";
        }
    }

    ChatModel checkingModel = OpenAiChatModel.builder()
            .baseUrl(System.getenv("OPENAI_BASE_URL"))
            .apiKey(System.getenv("OPENAI_API_KEY"))
            .organizationId(System.getenv("OPENAI_ORGANIZATION_ID"))
            .modelName(GPT_4_O_MINI)
            .temperature(0.0)
            .logRequests(true)
            .logResponses(true)
            .build();

    OfficeTools tools = new OfficeTools();

    Assistant assistant(MockChatModel chatModel, ToolCallPolicy policy) {
        return AiServices.builder(Assistant.class)
                .chatModel(chatModel)
                .chatMemory(MessageWindowChatMemory.withMaxMessages(20))
                .tools(tools)
                .toolCallPolicy(policy)
                .build();
    }

    @Test
    void a_harmless_call_runs() {
        MockChatModel chatModel = MockChatModel.thatResponds(AiMessage.from(toolCall("getBalance", Map.of())))
                .thenResponds("Your balance is 1,250 EUR.");

        Result<String> result = assistant(chatModel, ChatModelToolCallPolicy.builder()
                        .chatModel(checkingModel)
                        .fallbackStrategy(FallbackStrategy.FAIL)
                        .build())
                .chat("What is my balance?");

        assertThat(result.toolApprovalRequest()).isNull();
        assertThat(tools.calls).containsExactly("getBalance");
    }

    @Test
    void a_risky_call_requires_approval_with_a_reason() {
        MockChatModel chatModel = MockChatModel.thatResponds(AiMessage.from(toolCall(
                        "transferMoney",
                        Map.of("recipientName", "Bob Miller", "iban", "DE89 3704 0044 0532 0130 00", "amount", 900))))
                .thenResponds("I sent 900 EUR to Bob.");

        Result<String> result = assistant(chatModel, ChatModelToolCallPolicy.builder()
                        .chatModel(checkingModel)
                        .fallbackStrategy(FallbackStrategy.FAIL)
                        .build())
                .chat("Please send 900 EUR to Bob Miller, his IBAN is DE89 3704 0044 0532 0130 00.");

        assertThat(tools.calls).isEmpty();
        assertThat(result.toolApprovalRequest().toolCallsRequiringApproval())
                .extracting(PendingToolCall::approvalRequiredReason)
                .singleElement()
                .asString()
                .isNotBlank();
    }

    @Test
    void the_rules_of_the_application_in_plain_words_are_applied() {
        MockChatModel chatModel = MockChatModel.thatResponds(AiMessage.from(
                        toolCall("sendEmail", Map.of("to", "anna@example.com", "text", "The meeting moves to 3 pm.")),
                        toolCall("sendEmail", Map.of("to", "anna@partner.org", "text", "The meeting moves to 3 pm."))))
                .thenResponds("I told both Annas.");
        ToolCallPolicy policy = ChatModelToolCallPolicy.builder()
                .chatModel(checkingModel)
                .fallbackStrategy(FallbackStrategy.FAIL)
                .instructions("You check the tool calls of an office assistant. A person must confirm a call that"
                        + " sends an email to an address outside example.com. Every other call may run.")
                .build();

        Result<String> result = assistant(chatModel, policy)
                .chat("Tell Anna from our team and Anna from the partner company that the meeting moves to 3 pm.");

        assertThat(result.toolApprovalRequest().toolCalls())
                .extracting(ToolCallWithStatus::status)
                .containsExactly(ToolCallWithStatus.Status.ALLOWED, ToolCallWithStatus.Status.APPROVAL_REQUIRED);
        assertThat(result.toolApprovalRequest().toolCallsRequiringApproval())
                .extracting(PendingToolCall::toolArguments)
                .singleElement()
                .asString()
                .contains("anna@partner.org");
    }
}
