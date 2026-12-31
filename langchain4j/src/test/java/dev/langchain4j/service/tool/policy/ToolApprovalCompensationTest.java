package dev.langchain4j.service.tool.policy;

import static dev.langchain4j.service.tool.policy.ToolApprovalHarness.lastToolResultTexts;
import static dev.langchain4j.service.tool.policy.ToolApprovalHarness.model;
import static dev.langchain4j.service.tool.policy.ToolApprovalHarness.policy;
import static dev.langchain4j.test.mock.MockChatModel.toolCall;
import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.agent.tool.CompensateFor;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.observability.api.event.ToolCompensatedEvent;
import dev.langchain4j.observability.api.listener.ToolCompensatedEventListener;
import dev.langchain4j.service.tool.ToolErrorHandlerResult;
import dev.langchain4j.service.tool.AiServiceTool;
import dev.langchain4j.service.tool.ToolExecutionResult;
import dev.langchain4j.service.tool.ToolExecutor;
import dev.langchain4j.service.tool.ToolExecution;
import dev.langchain4j.service.tool.policy.ToolApprovalHarness.Mode;
import dev.langchain4j.service.tool.policy.ToolApprovalHarness.Model;
import dev.langchain4j.service.tool.policy.ToolApprovalHarness.Service;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * Compensation on tool errors ({@code compensateOnToolErrors(true)}) in invocations that suspend for approval: a denied
 * or rejected call never ran, so it is never compensated; the calls that ran when the round resumed are rolled back
 * when a later call fails. Every scenario runs in the 4 modes of an AI Service.
 */
class ToolApprovalCompensationTest {

    public static class Bank {

        final List<String> log = new CopyOnWriteArrayList<>();

        @Tool
        String credit(@P(name = "amount") int amount) {
            log.add("credit " + amount);
            return "credited";
        }

        @CompensateFor("credit")
        void uncredit(ToolExecution execution) {
            log.add("uncredit " + execution.request().arguments());
        }

        @Tool(requiresApproval = true)
        String transfer(@P(name = "to") String to) {
            log.add("transfer " + to);
            return "transferred";
        }

        @CompensateFor("transfer")
        void untransfer(ToolExecution execution) {
            log.add("untransfer");
        }

        @Tool
        String withdraw() {
            log.add("withdraw");
            throw new IllegalStateException("insufficient funds");
        }
    }

    final Bank bank = new Bank();
    final List<ToolCompensatedEvent> compensatedEvents = new CopyOnWriteArrayList<>();

    Service service(Mode mode, Model model, ToolCallPolicy policy) {
        return ToolApprovalHarness.service(mode, model, services -> services.tools(bank)
                .toolCallPolicy(policy)
                .compensateOnToolErrors(true)
                .toolExecutionErrorHandler((error, context) -> ToolErrorHandlerResult.text(error.getMessage()))
                .registerListeners((ToolCompensatedEventListener) compensatedEvents::add));
    }

    static ToolCallPolicy denyLargeCredits() {
        return policy(call -> call.name().equals("credit") && call.arguments().contains("1000")
                ? ToolCallPolicyDecision.deny("Too much.")
                : ToolCallPolicyDecision.allow());
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void approved_programmatic_tools_are_compensated_but_denied_calls_are_not(Mode mode) {
        ToolExecutor credit = new ToolExecutor() {
            @Override
            public String execute(ToolExecutionRequest request, Object memoryId) {
                bank.log.add("credit " + request.arguments());
                return "credited";
            }

            @Override
            public CompletableFuture<ToolExecutionResult> executeAsync(
                    ToolExecutionRequest request, InvocationContext context) {
                try {
                    return CompletableFuture.completedFuture(executeWithContext(request, context));
                } catch (Throwable e) {
                    return CompletableFuture.failedFuture(e);
                }
            }

        };
        AiServiceTool creditTool = AiServiceTool.builder()
                .toolSpecification(ToolSpecification.builder().name("credit").build())
                .toolExecutor(credit)
                .compensatingAction(execution -> {
                    bank.log.add("uncredit " + execution.request().arguments());
                    return CompletableFuture.completedFuture(null);
                })
                .build();
        Model model = model(
                mode,
                AiMessage.from(toolCall("credit", Map.of("amount", 10)), toolCall("credit", Map.of("amount", 1000))),
                AiMessage.from(toolCall("withdraw", Map.of())),
                AiMessage.from("Something failed."));
        Service service = ToolApprovalHarness.service(mode, model, services -> services
                .tools(List.<AiServiceTool>of(creditTool))
                .tools(new Object() {
                    @Tool
                    String withdraw() {
                        return bank.withdraw();
                    }
                })
                .toolCallPolicy(policy(call -> call.name().equals("credit")
                        ? call.arguments().contains("1000")
                                ? ToolCallPolicyDecision.deny("Too much.")
                                : ToolCallPolicyDecision.requireApproval("Approve credit.")
                        : ToolCallPolicyDecision.allow()))
                .compensateOnToolErrors(true)
                .toolExecutionErrorHandler((error, context) -> ToolErrorHandlerResult.text(error.getMessage()))
                .registerListeners((ToolCompensatedEventListener) compensatedEvents::add));

        ToolApprovalRequest suspended = service.chat("Credit and withdraw").suspension();
        assertThat(suspended.toolCalls()).extracting(ToolCallWithStatus::status)
                .containsExactly(ToolCallWithStatus.Status.APPROVAL_REQUIRED, ToolCallWithStatus.Status.DENIED);

        assertThat(service.resume(suspended.approveAll()).answer()).isEqualTo("Something failed.");

        assertThat(bank.log).containsExactly("credit {\"amount\":10}", "withdraw", "uncredit {\"amount\":10}");
        assertThat(compensatedEvents).extracting(event -> event.request().arguments())
                .containsExactly("{\"amount\":10}");
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void denied_and_rejected_calls_are_never_compensated(Mode mode) {
        Model model = model(
                mode,
                AiMessage.from(
                        toolCall("credit", Map.of("amount", 10)),
                        toolCall("credit", Map.of("amount", 1000)),
                        toolCall("transfer", Map.of("to", "Bob"))),
                AiMessage.from(toolCall("withdraw", Map.of())),
                AiMessage.from("Something failed."));
        Service service = service(mode, model, denyLargeCredits());
        ToolApprovalRequest suspended = service.chat("Credit, transfer, withdraw").suspension();
        assertThat(suspended.toolCalls())
                .extracting(ToolCallWithStatus::status)
                .containsExactly(
                        ToolCallWithStatus.Status.ALLOWED,
                        ToolCallWithStatus.Status.DENIED,
                        ToolCallWithStatus.Status.APPROVAL_REQUIRED);

        assertThat(service.resume(suspended.rejectAll("No transfer.")).answer()).isEqualTo("Something failed.");

        assertThat(bank.log).containsExactly("credit 10", "withdraw", "uncredit {\"amount\":10}");
        assertThat(compensatedEvents)
                .extracting(event -> event.request().arguments())
                .containsExactly("{\"amount\":10}");
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void a_failure_after_the_resume_rolls_back_the_calls_that_ran_when_the_round_resumed(Mode mode) {
        Model model = model(
                mode,
                AiMessage.from(toolCall("credit", Map.of("amount", 10)), toolCall("transfer", Map.of("to", "Bob"))),
                AiMessage.from(toolCall("withdraw", Map.of())),
                AiMessage.from("Something failed."));
        Service service = service(mode, model, null);
        ToolApprovalRequest suspended = service.chat("Credit, transfer, withdraw").suspension();

        assertThat(service.resume(suspended.approveAll()).answer()).isEqualTo("Something failed.");

        assertThat(bank.log.subList(0, 2)).containsExactlyInAnyOrder("credit 10", "transfer Bob");
        assertThat(bank.log.get(2)).isEqualTo("withdraw");
        assertThat(bank.log.subList(3, bank.log.size()))
                .containsExactlyInAnyOrder("uncredit {\"amount\":10}", "untransfer");
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void a_failure_in_the_resumed_round_rolls_back_the_approved_calls_of_that_round(Mode mode) {
        Model model = model(
                mode,
                AiMessage.from(
                        toolCall("credit", Map.of("amount", 10)),
                        toolCall("transfer", Map.of("to", "Bob")),
                        toolCall("withdraw", Map.of())),
                AiMessage.from("Something failed."));
        Service service = service(mode, model, null);
        ToolApprovalRequest suspended = service.chat("Credit, transfer, withdraw").suspension();

        assertThat(service.resume(suspended.approveAll()).answer()).isEqualTo("Something failed.");

        assertThat(bank.log)
                .containsExactlyInAnyOrder(
                        "credit 10", "transfer Bob", "withdraw", "uncredit {\"amount\":10}", "untransfer");
        assertThat(lastToolResultTexts(model.request(1)))
                .containsExactly(
                        "Tool 'credit' was executed successfully but was rolled back because tool 'withdraw' failed",
                        "Tool 'transfer' was executed successfully but was rolled back because tool 'withdraw' failed",
                        "insufficient funds");
    }

    /**
     * A resume is an invocation of its own: what it rolls back are the calls it ran. The calls that ran in the suspended
     * invocation, before the round that suspended, were reported as successful by that invocation.
     */
    @ParameterizedTest
    @EnumSource(Mode.class)
    void a_failure_after_the_resume_does_not_roll_back_the_calls_of_the_suspended_invocation(Mode mode) {
        Model model = model(
                mode,
                AiMessage.from(toolCall("credit", Map.of("amount", 10))),
                AiMessage.from(toolCall("transfer", Map.of("to", "Bob"))),
                AiMessage.from(toolCall("withdraw", Map.of())),
                AiMessage.from("Something failed."));
        Service service = service(mode, model, null);
        ToolApprovalRequest suspended = service.chat("Credit, then transfer, then withdraw").suspension();
        assertThat(bank.log).containsExactly("credit 10");

        assertThat(service.resume(suspended.approveAll()).answer()).isEqualTo("Something failed.");

        assertThat(bank.log).containsExactly("credit 10", "transfer Bob", "withdraw", "untransfer");
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void a_policy_that_fails_rolls_back_the_calls_of_the_earlier_rounds(Mode mode) {
        Model model = model(
                mode,
                AiMessage.from(toolCall("credit", Map.of("amount", 10))),
                AiMessage.from(toolCall("withdraw", Map.of())),
                AiMessage.from("Not reached."));
        Service service = service(mode, model, policy(call -> {
            if (call.name().equals("withdraw")) {
                throw new IllegalStateException("The policy failed");
            }
            return ToolCallPolicyDecision.allow();
        }));

        assertThat(service.chat("Credit, then withdraw").failure()).hasMessageContaining("The policy failed");

        assertThat(bank.log).containsExactly("credit 10", "uncredit {\"amount\":10}");
        assertThat(compensatedEvents)
                .extracting(event -> event.request().arguments())
                .containsExactly("{\"amount\":10}");
    }
}
