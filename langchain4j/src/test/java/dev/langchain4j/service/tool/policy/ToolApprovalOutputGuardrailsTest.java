package dev.langchain4j.service.tool.policy;

import static dev.langchain4j.service.tool.policy.ToolApprovalHarness.TIMEOUT;
import static dev.langchain4j.service.tool.policy.ToolApprovalHarness.model;
import static dev.langchain4j.test.mock.MockChatModel.toolCall;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.exception.UnsupportedFeatureException;
import dev.langchain4j.guardrail.OutputGuardrail;
import dev.langchain4j.guardrail.OutputGuardrailRequest;
import dev.langchain4j.guardrail.OutputGuardrailResult;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.model.chat.Capability;
import dev.langchain4j.model.chat.request.ResponseFormatType;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.Result;
import dev.langchain4j.service.tool.ToolProvider;
import dev.langchain4j.service.tool.ToolProviderRequest;
import dev.langchain4j.service.tool.ToolProviderResult;
import dev.langchain4j.service.tool.ToolService;
import dev.langchain4j.service.tool.policy.ToolApprovalHarness.End;
import dev.langchain4j.service.tool.policy.ToolApprovalHarness.Mode;
import dev.langchain4j.service.tool.policy.ToolApprovalHarness.Model;
import dev.langchain4j.service.tool.policy.ToolApprovalHarness.Service;
import dev.langchain4j.test.mock.MockChatModel;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * Output guardrails and structured output in an invocation that suspends for approval: the guardrails check the final
 * answer of the resume, not the suspension; a reprompt after a resume works; a reprompt in which the LLM calls a tool that
 * requires approval fails, since a reprompt cannot suspend; and a resume parses the answer as the suspended method returns
 * it.
 */
class ToolApprovalOutputGuardrailsTest {

    static class Bank {

        final List<String> calls = new CopyOnWriteArrayList<>();

        @Tool(requiresApproval = true)
        String transfer(@P(name = "to") String to) {
            calls.add("transfer " + to);
            return "transferred";
        }
    }

    /**
     * Records the answers it checks, and reprompts once for an answer that is a draft.
     */
    static class CheckingGuardrail implements OutputGuardrail {

        final List<String> checked = new CopyOnWriteArrayList<>();

        @Override
        public OutputGuardrailResult validate(AiMessage responseFromLLM) {
            checked.add(responseFromLLM.text());
            return (responseFromLLM.text() != null && responseFromLLM.text().contains("draft"))
                    ? reprompt("The answer is a draft.", "Give the final answer.")
                    : success();
        }

        @Override
        public CompletableFuture<OutputGuardrailResult> validateAsync(OutputGuardrailRequest request) {
            try {
                return CompletableFuture.completedFuture(validate(request));
            } catch (Throwable e) {
                return CompletableFuture.failedFuture(e);
            }
        }
    }

    final Bank bank = new Bank();
    final CheckingGuardrail guardrail = new CheckingGuardrail();

    Service service(Mode mode, Model model) {
        return ToolApprovalHarness.service(
                mode, model, services -> services.tools(bank).outputGuardrails(guardrail));
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void output_guardrails_check_the_final_answer_of_the_resume_and_not_the_suspension(Mode mode) {
        Model model = model(mode, AiMessage.from(toolCall("transfer", Map.of("to", "Bob"))), AiMessage.from("Sent."));
        Service service = service(mode, model);

        ToolApprovalRequest suspended = service.chat("Pay Bob").suspension();
        assertThat(guardrail.checked).isEmpty();

        assertThat(service.resume(suspended.approveAll()).answer()).isEqualTo("Sent.");
        assertThat(guardrail.checked).containsExactly("Sent.");
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void an_output_guardrail_can_reprompt_after_a_resume(Mode mode) {
        Model model = model(
                mode,
                AiMessage.from(toolCall("transfer", Map.of("to", "Bob"))),
                AiMessage.from("A draft: sent."),
                AiMessage.from("Sent."));
        Service service = service(mode, model);

        End resumed = service.resume(service.chat("Pay Bob").suspension().approveAll());

        assertThat(resumed.answer()).isEqualTo("Sent.");
        assertThat(guardrail.checked).containsExactly("A draft: sent.", "Sent.");
        assertThat(bank.calls).containsExactly("transfer Bob");
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void a_reprompt_after_approval_offers_and_reuses_the_tools_resolved_for_the_resume(Mode mode) {
        var model = model(
                mode,
                AiMessage.from(toolCall("transfer", Map.of("to", "Bob"))),
                AiMessage.from("A draft: sent."),
                AiMessage.from(toolCall("balance", Map.of())),
                AiMessage.from("Sent."));
        var resolutions = new AtomicInteger();
        var service = ToolApprovalHarness.service(mode, model, services -> services.tools(bank)
                .toolProvider(request -> {
                    resolutions.incrementAndGet();
                    return new ToolProviderResult(ToolService.findTools(new Balance()));
                })
                .outputGuardrails(guardrail));

        var approval = service.chat("Pay Bob")
                .suspension()
                .approveAll();
        var resumed = service.resume(approval);

        assertThat(resumed.answer()).isEqualTo("Sent.");
        assertThat(resolutions).hasValue(2);
        var retry = model.request(2);
        assertThat(retry.toolSpecifications())
                .extracting(ToolSpecification::name)
                .containsExactlyInAnyOrder("transfer", "balance");
        assertThat(ToolApprovalHarness.lastToolResultTexts(model.request(3))).containsExactly("100 EUR");
        assertThat(bank.calls).containsExactly("transfer Bob");
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void a_reprompt_uses_only_the_initial_tools_even_when_a_provider_added_another_tool(Mode mode) {
        var model = model(
                mode,
                AiMessage.from(toolCall("account", Map.of())),
                AiMessage.from("A draft."),
                AiMessage.from(toolCall("balance", Map.of())),
                AiMessage.from("100 EUR"));
        var service = ToolApprovalHarness.service(mode, model, services -> services.tools(new Account())
                .toolProvider(new ToolProvider() {
                    @Override
                    public boolean isDynamic() {
                        return true;
                    }

                    @Override
                    public ToolProviderResult provideTools(ToolProviderRequest request) {
                        if (request.messages().stream()
                                .anyMatch(ToolExecutionResultMessage.class::isInstance)) {
                            return new ToolProviderResult(ToolService.findTools(new Balance()));
                        } else {
                            return new ToolProviderResult(List.of());
                        }
                    }
                })
                .outputGuardrails(guardrail));

        var end = service.chat("Check my balance");

        assertThat(model.request(0).toolSpecifications())
                .extracting(ToolSpecification::name)
                .containsExactly("account");
        assertThat(model.request(1).toolSpecifications())
                .extracting(ToolSpecification::name)
                .containsExactlyInAnyOrder("account", "balance");
        assertThat(model.request(2).toolSpecifications())
                .extracting(ToolSpecification::name)
                .containsExactly("account");
        assertThat(end.failure())
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("the 'balance' tool, but no such tool exists");
        assertThat(model.requests()).hasSize(3);
        assertThat(guardrail.checked).containsExactly("A draft.");
    }

    static class Account {
        @Tool
        String account() {
            return "Checking";
        }
    }

    static class Balance {
        @Tool
        String balance() {
            return "100 EUR";
        }
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void a_reprompt_in_which_the_llm_calls_a_tool_that_requires_approval_fails_and_the_call_does_not_run(Mode mode) {
        Model model = model(
                mode, AiMessage.from("A draft."), AiMessage.from(toolCall("transfer", Map.of("to", "Bob"))));
        Service service = service(mode, model);

        End end = service.chat("Pay Bob");

        assertThat(end.failure()).isInstanceOf(UnsupportedFeatureException.class);
        assertThat(end.failedOnCall()).isEqualTo(mode.isBlocking());
        assertThat(bank.calls).isEmpty();
        // the reprompt is not part of the conversation: nothing waits for approval
        assertThat(ToolApprovalMarker.suspendedRound(service.memory())).isEmpty();
    }

    record Order(String item, int quantity) {}

    interface OrderAssistant {

        Result<Order> order(String message);

        Result<Order> resume(ToolApprovalResponse response);
    }

    interface AsyncOrderAssistant {

        CompletableFuture<Result<Order>> order(String message);

        CompletableFuture<Result<Order>> resume(ToolApprovalResponse response);
    }

    @Test
    void a_resume_asks_for_and_parses_the_structured_output_of_the_suspended_method() {
        MockChatModel model = MockChatModel.thatResponds(
                        AiMessage.from(toolCall("transfer", Map.of("to", "Shop"))),
                        AiMessage.from("{\"item\":\"book\",\"quantity\":2}"))
                .withSupportedCapabilities(Capability.RESPONSE_FORMAT_JSON_SCHEMA);
        OrderAssistant assistant = AiServices.builder(OrderAssistant.class)
                .chatModel(model)
                .chatMemory(MessageWindowChatMemory.withMaxMessages(20))
                .tools(bank)
                .build();

        Result<Order> suspended = assistant.order("Order 2 books and pay the shop");
        Result<Order> resumed = assistant.resume(suspended.toolApprovalRequest().approveAll());

        assertThat(resumed.content()).isEqualTo(new Order("book", 2));
        assertThat(model.requests().get(0).responseFormat().type()).isEqualTo(ResponseFormatType.JSON);
        assertThat(model.requests().get(1).responseFormat()).isEqualTo(model.requests().get(0).responseFormat());
    }

    @Test
    void an_async_resume_parses_the_structured_output_of_the_suspended_method() throws Exception {
        MockChatModel model = MockChatModel.thatResponds(
                AiMessage.from(toolCall("transfer", Map.of("to", "Shop"))),
                AiMessage.from("{\"item\":\"book\",\"quantity\":2}"));
        AsyncOrderAssistant assistant = AiServices.builder(AsyncOrderAssistant.class)
                .chatModel(model)
                .chatMemory(MessageWindowChatMemory.withMaxMessages(20))
                .tools(bank)
                .build();

        Result<Order> suspended = assistant.order("Order 2 books and pay the shop").get(TIMEOUT.toMillis(), MILLISECONDS);
        Result<Order> resumed = assistant.resume(suspended.toolApprovalRequest().approveAll())
                .get(TIMEOUT.toMillis(), MILLISECONDS);

        assertThat(resumed.content()).isEqualTo(new Order("book", 2));
        assertThat(bank.calls).containsExactly("transfer Shop");
    }
}
