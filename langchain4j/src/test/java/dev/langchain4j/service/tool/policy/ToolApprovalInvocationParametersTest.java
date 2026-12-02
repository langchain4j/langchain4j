package dev.langchain4j.service.tool.policy;

import static dev.langchain4j.service.tool.policy.ToolApprovalHarness.DEFAULT_MEMORY_ID;
import static dev.langchain4j.service.tool.policy.ToolApprovalHarness.model;
import static dev.langchain4j.service.tool.policy.ToolApprovalHarness.policy;
import static dev.langchain4j.test.mock.MockChatModel.toolCall;
import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.invocation.InvocationParameters;
import dev.langchain4j.service.tool.policy.ToolApprovalHarness.Mode;
import dev.langchain4j.service.tool.policy.ToolApprovalHarness.Model;
import dev.langchain4j.service.tool.policy.ToolApprovalHarness.RecordingPolicy;
import dev.langchain4j.service.tool.policy.ToolApprovalHarness.Service;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * {@link InvocationParameters} in an invocation that suspends for approval: the approved calls run with the parameters of
 * the resume (for example a fresh access token), not with those of the invocation that suspended, and the policy decides
 * each round with the parameters of its own invocation. Every scenario runs in the 4 modes of an AI Service.
 */
class ToolApprovalInvocationParametersTest {

    static class Bank {

        final List<String> calls = new CopyOnWriteArrayList<>();

        @Tool
        String balance(InvocationParameters parameters) {
            calls.add("balance with " + parameters.get("token"));
            return "100 EUR";
        }

        @Tool(requiresApproval = true)
        String transfer(@P(name = "to") String to, InvocationParameters parameters) {
            calls.add("transfer with " + parameters.get("token"));
            return "transferred";
        }
    }

    final Bank bank = new Bank();

    @ParameterizedTest
    @EnumSource(Mode.class)
    void the_calls_of_a_resumed_round_run_with_the_invocation_parameters_of_the_resume(Mode mode) {
        Model model = model(
                mode,
                AiMessage.from(toolCall("balance", Map.of()), toolCall("transfer", Map.of("to", "Bob"))),
                AiMessage.from("Done."));
        Service service = ToolApprovalHarness.service(mode, model, services -> services.tools(bank));

        ToolApprovalRequest suspended = service.chat(
                        DEFAULT_MEMORY_ID, "Pay Bob", InvocationParameters.from("token", "expired token"))
                .suspension();
        String resumed = service.resume(
                        DEFAULT_MEMORY_ID, suspended.approveAll(), InvocationParameters.from("token", "fresh token"))
                .answer();

        assertThat(resumed).isEqualTo("Done.");
        assertThat(bank.calls)
                .containsExactlyInAnyOrder("balance with fresh token", "transfer with fresh token");
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void the_policy_decides_each_round_with_the_invocation_parameters_of_its_invocation(Mode mode) {
        Model model = model(
                mode,
                AiMessage.from(toolCall("transfer", Map.of("to", "Bob"))),
                AiMessage.from(toolCall("balance", Map.of())),
                AiMessage.from("Done."));
        List<String> roles = new CopyOnWriteArrayList<>();
        RecordingPolicy policy = policy(call -> ToolCallPolicyDecision.allow());
        Service service = ToolApprovalHarness.service(mode, model, services -> services.tools(bank)
                .toolCallPolicy(new ToolCallPolicy() {

                    @Override
                    public ToolCallPolicyResult decide(ToolCallPolicyRequest request) {
                        roles.add(request.invocationContext().invocationParameters().get("role"));
                        return policy.decide(request);
                    }

                    @Override
                    public CompletableFuture<ToolCallPolicyResult> decideAsync(
                            ToolCallPolicyRequest request) {
                        roles.add(request.invocationContext().invocationParameters().get("role"));
                        return policy.decideAsync(request);
                    }
                }));

        ToolApprovalRequest suspended = service.chat(DEFAULT_MEMORY_ID, "Pay Bob", InvocationParameters.from("role", "user"))
                .suspension();
        String resumed = service.resume(DEFAULT_MEMORY_ID, suspended.approveAll(), InvocationParameters.from("role", "admin"))
                .answer();

        assertThat(resumed).isEqualTo("Done.");
        assertThat(roles).containsExactly("user", "admin");
    }
}
