package dev.langchain4j.service.tool.policy;

import static dev.langchain4j.agent.tool.ToolSpecifications.toolSpecificationFrom;
import static dev.langchain4j.service.tool.policy.ToolCallPolicyTestData.NO_HINTS_REASON;
import static dev.langchain4j.test.mock.MockChatModel.toolCall;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolHint;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.service.tool.AiServiceTool;
import dev.langchain4j.service.tool.DefaultToolExecutor;
import dev.langchain4j.service.tool.ToolExecutor;
import dev.langchain4j.service.tool.ToolProviderResult;
import dev.langchain4j.service.tool.policy.ToolApprovalHarness.End;
import dev.langchain4j.service.tool.policy.ToolApprovalHarness.Mode;
import dev.langchain4j.service.tool.policy.ToolApprovalHarness.Model;
import dev.langchain4j.service.tool.policy.ToolApprovalHarness.Service;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * {@link ToolCallPolicy#requireApprovalForSideEffects()} and {@link ToolCallPolicy#requireApprovalUnlessAll(ToolHint...)}
 * read the hints of {@code @Tool} methods, of tools given as a map and of tools of a tool provider. Every scenario runs
 * in the 4 modes of an AI Service.
 */
class ToolApprovalToolHintsTest {

    static class Bank {

        final List<String> calls = new CopyOnWriteArrayList<>();

        @Tool(description = "Returns the balance", hints = ToolHint.READ_ONLY)
        String balance() {
            calls.add("balance");
            return "100 EUR";
        }

        @Tool(description = "Adds a note", hints = {ToolHint.NON_DESTRUCTIVE, ToolHint.CLOSED_WORLD})
        String addNote(@P(name = "note") String note) {
            calls.add("addNote " + note);
            return "added";
        }

        @Tool(description = "Sends an email", hints = ToolHint.NON_DESTRUCTIVE)
        String sendEmail(@P(name = "to") String to) {
            calls.add("sendEmail " + to);
            return "sent";
        }

        @Tool("Transfers money")
        String transferMoney(@P(name = "to") String to) {
            calls.add("transferMoney " + to);
            return "transferred";
        }
    }

    static class CardTools {

        final List<String> calls = new CopyOnWriteArrayList<>();

        @Tool(description = "Shows the full card number", hints = ToolHint.READ_ONLY, requiresApproval = true)
        String cardNumber() {
            calls.add("cardNumber");
            return "4111 1111 1111 1111";
        }
    }

    final Bank bank = new Bank();

    static Model model(Mode mode, AiMessage toolCalls) {
        return ToolApprovalHarness.model(mode, toolCalls, AiMessage.from("Done."));
    }

    static AiMessage allToolsCalled() {
        return AiMessage.from(
                toolCall("balance", Map.of()),
                toolCall("addNote", Map.of("note", "VIP")),
                toolCall("sendEmail", Map.of("to", "Ann")),
                toolCall("transferMoney", Map.of("to", "Bob")));
    }

    Service service(Mode mode, Model model, ToolCallPolicy policy) {
        return ToolApprovalHarness.service(
                mode, model, services -> services.tools(bank).toolCallPolicy(policy));
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void calls_without_side_effects_run_and_the_others_must_be_approved(Mode mode) {
        Service service = service(mode, model(mode, allToolsCalled()), ToolCallPolicy.requireApprovalForSideEffects());

        ToolApprovalRequest suspended = service.chat("Do everything").suspension();

        assertThat(suspended.toolCalls())
                .extracting(
                        ToolCallWithStatus::toolName,
                        ToolCallWithStatus::status,
                        ToolCallPolicyTestData::approvalRequiredReasonOf)
                .containsExactly(
                        tuple("balance", ToolCallWithStatus.Status.ALLOWED, null),
                        tuple("addNote", ToolCallWithStatus.Status.ALLOWED, null),
                        tuple(
                                "sendEmail",
                                ToolCallWithStatus.Status.APPROVAL_REQUIRED,
                                "The tool may change data (no READ_ONLY hint) and may reach the outside world "
                                        + "(no CLOSED_WORLD hint)."),
                        tuple("transferMoney", ToolCallWithStatus.Status.APPROVAL_REQUIRED, NO_HINTS_REASON));
        assertThat(bank.calls).isEmpty();

        End resumed = service.resume(suspended.approveAll());

        assertThat(resumed.answer()).isEqualTo("Done.");
        assertThat(bank.calls).containsExactlyInAnyOrder("balance", "addNote VIP", "sendEmail Ann", "transferMoney Bob");
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void a_tool_that_requires_approval_waits_whatever_its_hints_are(Mode mode) {
        CardTools cardTools = new CardTools();
        Service service = ToolApprovalHarness.service(
                mode,
                model(mode, AiMessage.from(toolCall("cardNumber", Map.of()))),
                services -> services.tools(cardTools).toolCallPolicy(ToolCallPolicy.requireApprovalForSideEffects()));

        ToolApprovalRequest suspended = service.chat("Show my card number").suspension();

        // the policy allows the call because of the READ_ONLY hint: no reason of a missing hint is given
        assertThat(suspended.toolCalls())
                .extracting(
                        ToolCallWithStatus::toolName,
                        ToolCallWithStatus::status,
                        ToolCallPolicyTestData::approvalRequiredReasonOf)
                .containsExactly(tuple("cardNumber", ToolCallWithStatus.Status.APPROVAL_REQUIRED, null));
        assertThat(cardTools.calls).isEmpty();
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void a_round_of_calls_without_side_effects_does_not_suspend(Mode mode) {
        Service service = service(
                mode,
                model(mode, AiMessage.from(toolCall("balance", Map.of()), toolCall("addNote", Map.of("note", "VIP")))),
                ToolCallPolicy.requireApprovalForSideEffects());

        End end = service.chat("Check my balance and note that I am a VIP");

        assertThat(end.answer()).isEqualTo("Done.");
        assertThat(bank.calls).containsExactlyInAnyOrder("balance", "addNote VIP");
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void only_calls_of_tools_with_all_the_hints_run_without_approval(Mode mode) {
        Service service = service(
                mode,
                model(mode, allToolsCalled()),
                ToolCallPolicy.requireApprovalUnlessAll(ToolHint.READ_ONLY));

        ToolApprovalRequest suspended = service.chat("Do everything").suspension();

        assertThat(suspended.toolCalls())
                .extracting(
                        ToolCallWithStatus::toolName,
                        ToolCallWithStatus::status,
                        ToolCallPolicyTestData::approvalRequiredReasonOf)
                .containsExactly(
                        tuple("balance", ToolCallWithStatus.Status.ALLOWED, null),
                        tuple(
                                "addNote",
                                ToolCallWithStatus.Status.APPROVAL_REQUIRED,
                                "The tool may change data (no READ_ONLY hint)."),
                        tuple(
                                "sendEmail",
                                ToolCallWithStatus.Status.APPROVAL_REQUIRED,
                                "The tool may change data (no READ_ONLY hint)."),
                        tuple(
                                "transferMoney",
                                ToolCallWithStatus.Status.APPROVAL_REQUIRED,
                                "The tool may change data (no READ_ONLY hint)."));
        assertThat(bank.calls).isEmpty();
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void reads_the_hints_of_a_tool_given_as_a_specification_and_its_default_executor(Mode mode) throws Exception {
        // a framework registers a proxied @Tool bean this way
        Method balance = Bank.class.getDeclaredMethod("balance");
        Method transfer = Bank.class.getDeclaredMethod("transferMoney", String.class);
        Map<ToolSpecification, ToolExecutor> tools = Map.of(
                toolSpecificationFrom(balance), new DefaultToolExecutor(bank, balance, balance),
                toolSpecificationFrom(transfer), new DefaultToolExecutor(bank, transfer, transfer));
        Service service = ToolApprovalHarness.service(
                mode,
                model(mode, AiMessage.from(toolCall("balance", Map.of()), toolCall("transferMoney", Map.of("to", "Bob")))),
                services -> services.tools(tools).toolCallPolicy(ToolCallPolicy.requireApprovalForSideEffects()));

        ToolApprovalRequest suspended = service.chat("Check my balance and pay Bob").suspension();

        assertThat(suspended.toolCalls())
                .extracting(ToolCallWithStatus::toolName, ToolCallWithStatus::status)
                .containsExactly(
                        tuple("balance", ToolCallWithStatus.Status.ALLOWED),
                        tuple("transferMoney", ToolCallWithStatus.Status.APPROVAL_REQUIRED));
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void reads_the_hints_of_the_tools_of_a_tool_provider(Mode mode) {
        AiServiceTool search = AiServiceTool.builder()
                .toolSpecification(ToolSpecification.builder().name("search").build())
                .toolExecutor((request, memoryId) -> "found")
                .hints(ToolHint.READ_ONLY)
                .build();
        AiServiceTool post = AiServiceTool.builder()
                .toolSpecification(ToolSpecification.builder().name("post").build())
                .toolExecutor((request, memoryId) -> "posted")
                .build();
        Service service = ToolApprovalHarness.service(
                mode,
                model(mode, AiMessage.from(toolCall("search", Map.of()), toolCall("post", Map.of()))),
                services -> services.toolProvider(
                                request -> ToolProviderResult.builder().add(search).add(post).build())
                        .toolCallPolicy(ToolCallPolicy.requireApprovalForSideEffects()));

        ToolApprovalRequest suspended = service.chat("Search and post").suspension();

        assertThat(suspended.toolCalls())
                .extracting(ToolCallWithStatus::toolName, ToolCallWithStatus::status)
                .containsExactly(
                        tuple("search", ToolCallWithStatus.Status.ALLOWED),
                        tuple("post", ToolCallWithStatus.Status.APPROVAL_REQUIRED));
    }
}
