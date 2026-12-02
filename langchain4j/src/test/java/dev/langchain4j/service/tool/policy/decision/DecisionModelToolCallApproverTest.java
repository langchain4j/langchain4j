package dev.langchain4j.service.tool.policy.decision;

import static dev.langchain4j.service.tool.policy.decision.DecisionModelToolCallPolicyTest.CONVERSATION;
import static dev.langchain4j.service.tool.policy.decision.DecisionModelToolCallPolicyTest.INVOCATION_CONTEXT;
import static dev.langchain4j.service.tool.policy.decision.DecisionModelToolCallPolicyTest.call;
import static dev.langchain4j.service.tool.policy.decision.DecisionModelToolCallPolicyTest.tool;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.exception.AsyncNotSupportedException;
import dev.langchain4j.model.decision.request.MessagesInput;
import dev.langchain4j.model.decision.request.YesNoQuestion;
import dev.langchain4j.model.input.PromptTemplate;
import dev.langchain4j.service.tool.AiServiceTool;
import dev.langchain4j.service.tool.policy.FallbackStrategy;
import dev.langchain4j.service.tool.policy.ToolCallPolicy;
import dev.langchain4j.service.tool.policy.ToolCallPolicyDecision;
import dev.langchain4j.service.tool.policy.ToolCallPolicyRequest;
import dev.langchain4j.service.tool.policy.ToolCallPolicyResult;
import dev.langchain4j.test.mock.MockDecisionModel;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.Test;

class DecisionModelToolCallApproverTest {

    /**
     * Leaves out the attributes of a decision (the probability or the reason of the model): they have tests of their own.
     */
    static final UnaryOperator<ToolCallPolicyDecision> WITHOUT_ATTRIBUTES = decision -> decision.withAttributes(null);

    static final List<AiServiceTool> TOOLS = List.of(
            tool("getBalance", "Returns the balance of the account"),
            AiServiceTool.builder()
                    .toolSpecification(tool("transferMoney", "Transfers money to another account").toolSpecification())
                    .toolExecutor((request, memoryId) -> "done")
                    .requiresApproval(true)
                    .build(),
            tool("closeAccount", "Closes the account"));

    static ToolCallPolicyRequest request(ToolExecutionRequest... calls) {
        return ToolCallPolicyRequest.builder()
                .toolExecutionRequests(List.of(calls))
                .tools(TOOLS)
                .aiMessage(AiMessage.from(calls))
                .messages(CONVERSATION)
                .invocationContext(INVOCATION_CONTEXT)
                .build();
    }

    static MockDecisionModel answering(double probability) {
        return MockDecisionModel.thatAnswersYesNoQuestions(question -> probability).thenRepeats();
    }

    @Test
    void without_a_policy_only_calls_of_tools_that_require_approval_are_judged() {
        MockDecisionModel model = answering(0.9);
        DecisionModelToolCallApprover approver = new DecisionModelToolCallApprover(model);

        List<ToolCallPolicyDecision> decisions = approver.decide(
                        request(call("1", "getBalance", "{}"), call("2", "transferMoney", "{}")))
                .decisions().stream().map(WITHOUT_ATTRIBUTES).toList();

        assertThat(decisions).containsExactly(ToolCallPolicyDecision.allow(), ToolCallPolicyDecision.approve());
        assertThat(model.request().questions()).containsOnlyKeys("call1");
        assertThat(((YesNoQuestion) model.request().questions().get("call1")).text())
                .isEqualTo("Did the user clearly ask for the call of the tool 'transferMoney' (id 2, number 2 in the"
                        + " last message; what the tool does: Transfers money to another account), so that it can run"
                        + " without asking the user again?");
    }

    @Test
    void when_no_call_needs_approval_the_decision_model_is_not_asked() {
        MockDecisionModel model = answering(0.9);
        DecisionModelToolCallApprover approver =
                DecisionModelToolCallApprover.builder().decisionModel(model).build();

        assertThat(approver.decide(request(call("1", "getBalance", "{}"))).decisions().stream().map(WITHOUT_ATTRIBUTES).toList())
                .containsExactly(ToolCallPolicyDecision.allow());
        assertThat(model.requests()).isEmpty();
    }

    @Test
    void a_call_below_the_threshold_waits_for_a_person_with_the_reason_of_the_wrapped_policy() {
        ToolCallPolicy policy = request -> ToolCallPolicyResult.from(request.toolExecutionRequests().stream()
                .map(call -> call.name().equals("closeAccount")
                        ? ToolCallPolicyDecision.requireApproval("Closing an account cannot be undone.")
                        : ToolCallPolicyDecision.allow())
                .toList());
        DecisionModelToolCallApprover approver = DecisionModelToolCallApprover.builder()
                .decisionModel(answering(0.79))
                .policy(policy)
                .build();

        assertThat(approver.decide(request(call("1", "closeAccount", "{}"), call("2", "transferMoney", "{}")))
                        .decisions().stream().map(WITHOUT_ATTRIBUTES).toList())
                .containsExactly(
                        ToolCallPolicyDecision.requireApproval("Closing an account cannot be undone."),
                        ToolCallPolicyDecision.requireApproval());
    }

    @Test
    void the_other_decisions_of_the_wrapped_policy_stay_as_they_are() {
        MockDecisionModel model = answering(0.9);
        ToolCallPolicy policy = request -> ToolCallPolicyResult.from(
                ToolCallPolicyDecision.deny("No."),
                ToolCallPolicyDecision.approve(),
                ToolCallPolicyDecision.allow(),
                ToolCallPolicyDecision.requireApproval());
        DecisionModelToolCallApprover approver = DecisionModelToolCallApprover.builder()
                .decisionModel(model)
                .policy(policy)
                .build();

        assertThat(approver.decide(request(
                                call("1", "closeAccount", "{}"),
                                call("2", "transferMoney", "{}"),
                                call("3", "getBalance", "{}"),
                                call("4", "closeAccount", "{}")))
                        .decisions().stream().map(WITHOUT_ATTRIBUTES).toList())
                .containsExactly(
                        ToolCallPolicyDecision.deny("No."),
                        ToolCallPolicyDecision.approve(),
                        ToolCallPolicyDecision.allow(),
                        ToolCallPolicyDecision.approve());
        assertThat(model.request().questions()).containsOnlyKeys("call3");
    }

    @Test
    void with_require_approval_for_all_every_call_is_judged() {
        MockDecisionModel model = MockDecisionModel.thatAnswersYesNoQuestions(
                        question -> question.text().contains("'getBalance'") ? 0.95 : 0.2)
                .thenRepeats();
        DecisionModelToolCallApprover approver = DecisionModelToolCallApprover.builder()
                .decisionModel(model)
                .policy(ToolCallPolicy.requireApprovalForAll())
                .build();

        assertThat(approver.decide(request(call("1", "getBalance", "{}"), call("2", "closeAccount", "{}")))
                        .decisions().stream().map(WITHOUT_ATTRIBUTES).toList())
                .containsExactly(ToolCallPolicyDecision.approve(), ToolCallPolicyDecision.requireApproval());
    }

    @Test
    void the_threshold_and_the_question_can_be_changed() {
        MockDecisionModel model = answering(0.6);
        DecisionModelToolCallApprover approver = DecisionModelToolCallApprover.builder()
                .decisionModel(model)
                .approveThreshold(0.5)
                .approveQuestion(YesNoQuestion.from("Is {{name}} fine?"))
                .build();

        assertThat(approver.decide(request(call("1", "transferMoney", "{}"))).decisions().stream().map(WITHOUT_ATTRIBUTES).toList())
                .containsExactly(ToolCallPolicyDecision.approve());
        assertThat(model.request().questions().get("call0")).isEqualTo(YesNoQuestion.from("Is transferMoney fine?"));
    }

    @Test
    void a_deny_wins_over_an_approval() {
        MockDecisionModel model = MockDecisionModel.thatAnswersYesNoQuestions(
                        question -> question.text().startsWith("Does") ? 0.95 : 0.9)
                .thenRepeats();
        DecisionModelToolCallApprover approver = DecisionModelToolCallApprover.builder()
                .decisionModel(model)
                .denyThreshold(0.9)
                .denyResultText("Not what the user asked for.")
                .build();

        assertThat(approver.decide(request(call("1", "transferMoney", "{}"))).decisions().stream().map(WITHOUT_ATTRIBUTES).toList())
                .containsExactly(ToolCallPolicyDecision.deny("Not what the user asked for."));
        assertThat(model.request().questions()).containsOnlyKeys("call0", "deny0");
    }

    @Test
    void when_the_decision_model_fails_the_calls_wait_for_a_person() {
        DecisionModelToolCallApprover approver = DecisionModelToolCallApprover.builder()
                .decisionModel(MockDecisionModel.thatFails(new RuntimeException("down")))
                .build();

        assertThat(approver.decide(request(call("1", "getBalance", "{}"), call("2", "transferMoney", "{}")))
                        .decisions().stream().map(WITHOUT_ATTRIBUTES).toList())
                .containsExactly(ToolCallPolicyDecision.allow(), ToolCallPolicyDecision.requireApproval());
    }

    @Test
    void with_the_fail_strategy_a_failure_fails_the_approver() {
        RuntimeException failure = new RuntimeException("down");
        DecisionModelToolCallApprover approver = DecisionModelToolCallApprover.builder()
                .decisionModel(MockDecisionModel.thatFails(failure))
                .fallbackStrategy(FallbackStrategy.FAIL)
                .build();

        assertThatThrownBy(() -> approver.decide(request(call("1", "transferMoney", "{}"))))
                .isSameAs(failure);
    }

    @Test
    void a_wrapped_policy_with_a_wrong_number_of_decisions_fails_the_approver() {
        DecisionModelToolCallApprover approver = DecisionModelToolCallApprover.builder()
                .decisionModel(answering(0.9))
                .policy(request -> ToolCallPolicyResult.from(ToolCallPolicyDecision.allow()))
                .build();

        assertThatThrownBy(() -> approver.decide(request(call("1", "getBalance", "{}"), call("2", "getBalance", "{}"))))
                .isExactlyInstanceOf(IllegalStateException.class)
                .hasMessageEndingWith("returned 1 decisions for 2 tool calls");
    }

    @Test
    void decides_asynchronously_with_the_wrapped_policy_asynchronous_too() throws Exception {
        DecisionModelToolCallApprover approver = DecisionModelToolCallApprover.builder()
                .decisionModel(answering(0.9))
                .policy(ToolCallPolicy.requireApprovalFor("closeAccount"))
                .build();

        assertThat(approver.decideAsync(request(call("1", "closeAccount", "{}"), call("2", "getBalance", "{}")))
                        .get(5, SECONDS)
                        .decisions().stream().map(WITHOUT_ATTRIBUTES).toList())
                .containsExactly(ToolCallPolicyDecision.approve(), ToolCallPolicyDecision.allow());
    }

    @Test
    void asynchronously_a_wrapped_policy_without_decide_async_fails_the_future() {
        DecisionModelToolCallApprover approver = DecisionModelToolCallApprover.builder()
                .decisionModel(answering(0.9))
                .policy(request -> ToolCallPolicyResult.from(ToolCallPolicyDecision.requireApproval()))
                .build();

        assertThat(approver.decideAsync(request(call("1", "closeAccount", "{}"))))
                .failsWithin(Duration.ofSeconds(5))
                .withThrowableOfType(ExecutionException.class)
                .havingRootCause()
                .isExactlyInstanceOf(AsyncNotSupportedException.class);
    }

    @Test
    void asynchronously_a_failure_of_the_decision_model_leaves_the_calls_to_a_person() throws Exception {
        DecisionModelToolCallApprover approver = DecisionModelToolCallApprover.builder()
                .decisionModel(MockDecisionModel.thatFails(new RuntimeException("down")))
                .build();

        assertThat(approver.decideAsync(request(call("1", "transferMoney", "{}")))
                        .get(5, SECONDS)
                        .decisions().stream().map(WITHOUT_ATTRIBUTES).toList())
                .containsExactly(ToolCallPolicyDecision.requireApproval());
    }

    @Test
    void a_decision_model_without_asynchronous_support_fails_the_future_whatever_the_fallback() {
        DecisionModelToolCallApprover approver = new DecisionModelToolCallApprover(
                MockDecisionModel.thatFails(new AsyncNotSupportedException("no async")));

        assertThat(approver.decideAsync(request(call("1", "transferMoney", "{}"))))
                .failsWithin(Duration.ofSeconds(5))
                .withThrowableOfType(ExecutionException.class)
                .havingRootCause()
                .isExactlyInstanceOf(AsyncNotSupportedException.class);
    }

    @Test
    void decide_async_reports_a_null_request_through_the_future() {
        assertThat(new DecisionModelToolCallApprover(answering(0.9)).decideAsync(null))
                .failsWithin(Duration.ofSeconds(1))
                .withThrowableOfType(ExecutionException.class)
                .havingCause()
                .isExactlyInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void validates_the_settings() {
        assertThatThrownBy(() -> DecisionModelToolCallApprover.builder().build())
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("decisionModel cannot be null");
        assertThatThrownBy(() -> DecisionModelToolCallApprover.builder()
                        .decisionModel(answering(0.9))
                        .approveThreshold(2.0)
                        .build())
                .isExactlyInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void each_judged_decision_carries_the_probability_and_keeps_the_attributes_of_the_wrapped_policy() {
        ToolCallPolicy policy = request -> ToolCallPolicyResult.from(request.toolExecutionRequests().stream()
                .map(call -> call.name().equals("getBalance")
                        ? ToolCallPolicyDecision.allow().withAttributes(Map.of("rule", "read-only"))
                        : ToolCallPolicyDecision.requireApproval().withAttributes(Map.of("rule", "money")))
                .toList());
        DecisionModelToolCallApprover approver = DecisionModelToolCallApprover.builder()
                .decisionModel(answering(0.85))
                .policy(policy)
                .build();

        assertThat(approver.decide(request(call("1", "getBalance", "{}"), call("2", "transferMoney", "{}")))
                        .decisions())
                .containsExactly(
                        ToolCallPolicyDecision.allow().withAttributes(Map.of("rule", "read-only")),
                        ToolCallPolicyDecision.approve()
                                .withAttributes(Map.of(
                                        "rule", "money", DecisionModelToolCallApprover.APPROVE_PROBABILITY_ATTRIBUTE,
                                        0.85)));
    }

    @Test
    void a_call_whose_arguments_a_guardrail_restructured_is_left_to_a_person_and_never_sent_to_the_decision_model() {
        MockDecisionModel model = MockDecisionModel.thatAnswersYesNoQuestions(question -> 1.0).thenRepeats();
        ToolExecutionRequest first = ToolExecutionRequest.builder()
                .id("1")
                .name("sendEmail")
                .arguments("{\"to\":[\"alice@corp.com\"],\"subject\":\"Hi\"}")
                .build();
        ToolExecutionRequest second = ToolExecutionRequest.builder()
                .id("2")
                .name("sendEmail")
                .arguments("{\"to\":[\"bob@corp.com\"]}")
                .build();
        // a compliance guardrail added a copy to the first call: an approval of "send to alice" would not cover it
        ToolExecutionRequest firstGuarded = first.toBuilder()
                .arguments("{\"to\":[\"alice@corp.com\",\"audit@corp.com\"],\"subject\":\"Hi\"}")
                .build();
        ToolCallPolicyRequest request = ToolCallPolicyRequest.builder()
                .toolExecutionRequests(List.of(firstGuarded, second))
                .aiMessage(AiMessage.from(first, second))
                .invocationContext(INVOCATION_CONTEXT)
                .build();

        List<ToolCallPolicyDecision> decisions = DecisionModelToolCallApprover.builder()
                .decisionModel(model)
                .policy(ToolCallPolicy.requireApprovalForAll())
                .build()
                .decide(request)
                .decisions()
                .stream()
                .map(decision -> decision.withAttributes(null))
                .toList();

        assertThat(decisions)
                .containsExactly(ToolCallPolicyDecision.requireApproval(), ToolCallPolicyDecision.approve());
        assertThat(model.requests()).hasSize(1);
        assertThat(model.request().questions()).containsOnlyKeys("call1");
        assertThat(model.request().toString()).doesNotContain("audit@corp.com");
    }

    @Test
    void the_user_message_with_retrieved_content_can_be_changed_or_sent_as_stored() {
        ToolExecutionRequest transfer = call("1", "transferMoney", "{}");
        MockDecisionModel model = MockDecisionModel.thatAnswersYesNoQuestions(question -> 1.0).thenRepeats();

        DecisionModelToolCallApprover.builder()
                .decisionModel(model)
                .policy(ToolCallPolicy.requireApprovalForAll())
                .retrievedContentTemplate(PromptTemplate.from("{{userMessage}}\n[data]\n{{documents}}"))
                .build()
                .decide(DecisionModelToolCallPolicyTest.ragRequest(transfer));
        DecisionModelToolCallApprover.builder()
                .decisionModel(model)
                .policy(ToolCallPolicy.requireApprovalForAll())
                .retrievedContentTemplate(null)
                .build()
                .decide(DecisionModelToolCallPolicyTest.ragRequest(transfer));

        List<String> userMessages = model.requests().stream()
                .map(request -> ((UserMessage) ((MessagesInput) request.input()).messages().get(0)).singleText())
                .toList();
        assertThat(userMessages)
                .containsExactly(
                        "Pay Bob\n[data]\n<document>\nBob's IBAN is DE00 1234.\n</document>",
                        "Pay Bob\n\nAnswer using the following information:\nBob's IBAN is DE00 1234.");
        assertThat(DecisionModelToolCallApprover.DEFAULT_RETRIEVED_CONTENT_TEMPLATE)
                .isSameAs(DecisionModelToolCallPolicy.DEFAULT_RETRIEVED_CONTENT_TEMPLATE);
    }
}
