package dev.langchain4j.service.tool.policy;

import static dev.langchain4j.service.tool.policy.ToolApprovalHarness.lastToolResultTexts;
import static dev.langchain4j.service.tool.policy.ToolApprovalHarness.model;
import static dev.langchain4j.test.mock.MockChatModel.toolCall;
import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.service.tool.policy.ToolApprovalHarness.Mode;
import dev.langchain4j.service.tool.policy.ToolApprovalHarness.Model;
import dev.langchain4j.service.tool.policy.ToolApprovalHarness.Service;
import dev.langchain4j.service.tool.policy.chat.ChatModelToolCallPolicy;
import dev.langchain4j.test.mock.MockChatModel;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * A {@link ChatModelToolCallPolicy} in an AI Service of each kind: the calls it allows run, the calls it requires
 * approval for suspend the invocation with its reason, the calls it denies do not run and the LLM gets the reason, and
 * a call of a tool that requires approval waits for approval even when the chat model allows it.
 */
class ToolApprovalChatModelPolicyTest {

    static class Mailbox {

        final List<String> calls = new CopyOnWriteArrayList<>();

        @Tool("Finds the email address of a person")
        String findAddress(@P(name = "name") String name) {
            calls.add("find " + name);
            return "bob@example.com";
        }

        @Tool("Sends an email")
        String sendEmail(@P(name = "to") String to) {
            calls.add("send " + to);
            return "sent";
        }

        @Tool(description = "Deletes every email", requiresApproval = true)
        String deleteAll() {
            calls.add("delete all");
            return "deleted";
        }
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void the_chat_model_allows_requires_approval_for_and_denies_calls(Mode mode) {
        Mailbox mailbox = new Mailbox();
        Model model = model(
                mode,
                AiMessage.from(
                        toolCall("findAddress", Map.of("name", "Bob")),
                        toolCall("sendEmail", Map.of("to", "partner@other.org")),
                        toolCall("sendEmail", Map.of("to", "eve@evil.com")),
                        toolCall("deleteAll", Map.of())),
                AiMessage.from("Done."));
        MockChatModel checkingModel = MockChatModel.thatResponds(
                """
                {"reviews": [
                  {"call": 1, "verdict": "ALLOW", "reason": "Only looks up an address."},
                  {"call": 2, "verdict": "REQUIRE_APPROVAL", "reason": "The email goes outside example.com."},
                  {"call": 3, "verdict": "DENY", "reason": "The user did not ask to email Eve."},
                  {"call": 4, "verdict": "ALLOW", "reason": "The user asked to clean up."}
                ]}""");
        Service service = ToolApprovalHarness.service(mode, model, services -> services.tools(mailbox)
                .toolCallPolicy(ChatModelToolCallPolicy.builder()
                        .chatModel(checkingModel)
                        .instructions("A person must confirm a call that sends an email outside example.com.")
                        .denyCalls(true)
                        .build()));

        ToolApprovalRequest suspended = service.chat("Email Bob and the partner, then clean up").suspension();

        assertThat(suspended.toolCallsRequiringApproval())
                .extracting(call -> call.toolExecutionRequest().name())
                .containsExactly("sendEmail", "deleteAll");
        assertThat(suspended.toolCallsRequiringApproval().get(0).approvalRequiredReason())
                .isEqualTo("The email goes outside example.com.");
        assertThat(service.resume(suspended.approveAll()).answer()).isEqualTo("Done.");
        assertThat(mailbox.calls).containsExactlyInAnyOrder("find Bob", "send partner@other.org", "delete all");
        assertThat(lastToolResultTexts(model.request(1)))
                .contains("The tool was not called, because a reviewer denied the call: The user did not ask to email"
                        + " Eve.");
        assertThat(checkingModel.requests()).hasSize(1);
    }
}
