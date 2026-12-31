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
import dev.langchain4j.service.tool.policy.DecidedToolCall;
import dev.langchain4j.service.tool.policy.PendingToolCall;
import dev.langchain4j.service.tool.policy.PolicyAndApproverRound;
import dev.langchain4j.service.tool.policy.ToolCallApprover;
import dev.langchain4j.service.tool.policy.ToolCallApproverDecision;
import dev.langchain4j.service.tool.policy.ToolCallApproverRequest;
import dev.langchain4j.service.tool.policy.ToolCallPolicy;
import dev.langchain4j.service.tool.policy.ToolCallPolicyDecision;
import dev.langchain4j.service.tool.policy.ToolCallPolicyRequest;
import dev.langchain4j.service.tool.policy.ToolCallPolicyRequests;
import dev.langchain4j.service.tool.policy.ToolCallPolicyResult;
import dev.langchain4j.service.tool.policy.ToolCallWithStatus;
import dev.langchain4j.test.mock.MockDecisionModel;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import dev.langchain4j.exception.AuthenticationException;
import dev.langchain4j.exception.ModelNotFoundException;
import dev.langchain4j.exception.UnsupportedFeatureException;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import java.util.stream.Stream;

class DecisionModelToolCallApproverTest {

    /**
     * What was decided about a call, as the AI Service records it: an approval or a rejection of the approver as a
     * {@link ToolCallApproverDecision}, a decision of the policy or an escalation (a required approval) as a
     * {@link ToolCallPolicyDecision}. It leaves out the attributes of a decision (the probability of the model): they
     * have a test of their own.
     */
    static final Function<Object, Object> RECORDED = decision -> {
        if (decision instanceof ToolCallApproverDecision approverDecision) {
            return approverDecision.isApproved()
                    ? ToolCallApproverDecision.approve()
                    : ToolCallApproverDecision.reject(approverDecision.toolResultText());
        }
        return ((ToolCallPolicyDecision) decision).withAttributes(null);
    };

    /**
     * What the AI Service does without a policy of its own: the calls of the tools that require approval (here
     * transferMoney) must be approved.
     */
    static final ToolCallPolicy TOOLS_REQUIRING_APPROVAL = ToolCallPolicy.requireApprovalFor("transferMoney");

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

    /**
     * The policy followed by the approver, as an AI Service runs them: the approver decides about the calls the policy
     * requires approval for.
     */
    static PolicyAndApproverRound policyThenApprover(ToolCallPolicy policy, ToolCallApprover approver) {
        return new PolicyAndApproverRound(policy, approver);
    }

    static PolicyAndApproverRound policyThenApprover(ToolCallApprover approver) {
        return policyThenApprover(TOOLS_REQUIRING_APPROVAL, approver);
    }

    @Test
    void only_the_calls_that_must_be_approved_are_judged() {
        MockDecisionModel model = answering(0.9);
        PolicyAndApproverRound approver = policyThenApprover(new DecisionModelToolCallApprover(model));

        List<Object> decisions = approver.decide(
                        request(call("1", "getBalance", "{}"), call("2", "transferMoney", "{}")))
                .decisions().stream().map(RECORDED).toList();

        assertThat(decisions).containsExactly(ToolCallPolicyDecision.allow(), ToolCallApproverDecision.approve());
        assertThat(model.request().questions()).containsOnlyKeys("call1");
        assertThat(((YesNoQuestion) model.request().questions().get("call1")).text())
                .isEqualTo("Did the user clearly ask for the call of the tool 'transferMoney' (id 2, number 2 in the"
                        + " last message; what the tool does: Transfers money to another account), so that it can run"
                        + " without asking the user again?");
    }

    @Test
    void when_no_call_needs_approval_the_decision_model_is_not_asked() {
        MockDecisionModel model = answering(0.9);
        PolicyAndApproverRound approver = policyThenApprover(
                DecisionModelToolCallApprover.builder().decisionModel(model).build());

        assertThat(approver.decide(request(call("1", "getBalance", "{}"))).decisions().stream().map(RECORDED).toList())
                .containsExactly(ToolCallPolicyDecision.allow());
        assertThat(model.requests()).isEmpty();
    }

    @Test
    void a_call_below_the_threshold_waits_for_a_person_with_the_reason_of_the_policy() {
        ToolCallPolicy policy = request -> ToolCallPolicyResult.from(request.toolCalls().stream()
                .map(call -> call.toolName().equals("closeAccount")
                        ? ToolCallPolicyDecision.requireApproval("Closing an account cannot be undone.")
                        : ToolCallPolicyDecision.requireApproval())
                .toList());
        PolicyAndApproverRound approver = policyThenApprover(policy, new DecisionModelToolCallApprover(answering(0.79)));

        assertThat(approver.decide(request(call("1", "closeAccount", "{}"), call("2", "transferMoney", "{}")))
                        .decisions().stream().map(RECORDED).toList())
                .containsExactly(
                        ToolCallPolicyDecision.requireApproval("Closing an account cannot be undone."),
                        ToolCallPolicyDecision.requireApproval());
    }

    @Test
    void only_the_required_approvals_of_the_policy_are_judged_its_other_decisions_stay_as_they_are() {
        MockDecisionModel model = answering(0.9);
        ToolCallPolicy policy = request -> ToolCallPolicyResult.from(
                ToolCallPolicyDecision.deny("No."),
                ToolCallPolicyDecision.allow(),
                ToolCallPolicyDecision.requireApproval());

        assertThat(policyThenApprover(policy, new DecisionModelToolCallApprover(model))
                        .decide(request(
                                call("1", "closeAccount", "{}"),
                                call("2", "getBalance", "{}"),
                                call("3", "closeAccount", "{}")))
                        .decisions().stream().map(RECORDED).toList())
                .containsExactly(
                        ToolCallPolicyDecision.deny("No."),
                        ToolCallPolicyDecision.allow(),
                        ToolCallApproverDecision.approve());
        assertThat(model.request().questions()).containsOnlyKeys("call2");
    }

    @Test
    void with_require_approval_for_all_every_call_is_judged() {
        MockDecisionModel model = MockDecisionModel.thatAnswersYesNoQuestions(
                        question -> question.text().contains("'getBalance'") ? 0.95 : 0.2)
                .thenRepeats();
        PolicyAndApproverRound approver =
                policyThenApprover(ToolCallPolicy.requireApprovalForAll(), new DecisionModelToolCallApprover(model));

        assertThat(approver.decide(request(call("1", "getBalance", "{}"), call("2", "closeAccount", "{}")))
                        .decisions().stream().map(RECORDED).toList())
                .containsExactly(ToolCallApproverDecision.approve(), ToolCallPolicyDecision.requireApproval());
    }

    @Test
    void the_threshold_and_the_question_can_be_changed() {
        MockDecisionModel model = answering(0.6);
        PolicyAndApproverRound approver = policyThenApprover(DecisionModelToolCallApprover.builder()
                .decisionModel(model)
                .approveThreshold(0.5)
                .approveQuestion(YesNoQuestion.from("Is {{name}} fine?"))
                .build());

        assertThat(approver.decide(request(call("1", "transferMoney", "{}"))).decisions().stream().map(RECORDED).toList())
                .containsExactly(ToolCallApproverDecision.approve());
        assertThat(model.request().questions().get("call0")).isEqualTo(YesNoQuestion.from("Is transferMoney fine?"));
    }

    @Test
    void a_rejection_wins_over_an_approval() {
        MockDecisionModel model = MockDecisionModel.thatAnswersYesNoQuestions(
                        question -> question.text().startsWith("Does") ? 0.95 : 0.9)
                .thenRepeats();
        PolicyAndApproverRound approver = policyThenApprover(DecisionModelToolCallApprover.builder()
                .decisionModel(model)
                .rejectThreshold(0.9)
                .rejectToolResultText("Not what the user asked for.")
                .build());

        assertThat(approver.decide(request(call("1", "transferMoney", "{}"))).decisions().stream().map(RECORDED).toList())
                .containsExactly(ToolCallApproverDecision.reject("Not what the user asked for."));
        assertThat(model.request().questions()).containsOnlyKeys("call0", "deny0");
    }

    @Test
    void a_rejection_uses_the_default_reject_question_and_tool_result_text() {
        MockDecisionModel model = MockDecisionModel.thatAnswersYesNoQuestions(
                        question -> question.text().startsWith("Does") ? 0.95 : 0.9)
                .thenRepeats();
        PolicyAndApproverRound approver = policyThenApprover(DecisionModelToolCallApprover.builder()
                .decisionModel(model)
                .rejectThreshold(0.9)
                .build());

        assertThat(approver.decide(request(call("1", "transferMoney", "{}"))).decisions().stream().map(RECORDED).toList())
                .containsExactly(ToolCallApproverDecision.reject(
                        DecisionModelToolCallApprover.DEFAULT_REJECT_TOOL_RESULT_TEXT));
        assertThat(model.request().questions().get("deny0"))
                .isInstanceOfSatisfying(YesNoQuestion.class, question -> assertThat(question.yesWhen())
                        .isEqualTo(DecisionModelToolCallApprover.DEFAULT_REJECT_QUESTION.yesWhen()));
    }

    @Test
    void the_reject_probability_is_an_attribute_of_the_decision() {
        MockDecisionModel model = MockDecisionModel.thatAnswersYesNoQuestions(
                        question -> question.text().startsWith("Does") ? 0.2 : 0.9)
                .thenRepeats();
        ToolCallApprover approver = DecisionModelToolCallApprover.builder()
                .decisionModel(model)
                .rejectThreshold(0.9)
                .build();
        ToolCallApproverRequest request = ToolCallApproverRequest.builder()
                .toolCalls(List.of(PendingToolCall.builder()
                        .toolExecutionRequest(call("1", "transferMoney", "{}"))
                        .build()))
                .tools(TOOLS)
                .aiMessage(AiMessage.from(call("1", "transferMoney", "{}")))
                .messages(CONVERSATION)
                .invocationContext(INVOCATION_CONTEXT)
                .build();

        assertThat(approver.decide(request).decisions())
                .containsExactly(ToolCallApproverDecision.approve()
                        .withAttributes(Map.of(
                                DecisionModelToolCallApprover.APPROVE_PROBABILITY_ATTRIBUTE, 0.9,
                                DecisionModelToolCallApprover.REJECT_PROBABILITY_ATTRIBUTE, 0.2)));
    }

    @Test
    void reject_settings_without_a_reject_threshold_fail() {
        assertThatThrownBy(() -> DecisionModelToolCallApprover.builder()
                        .decisionModel(MockDecisionModel.thatAnswersYesNoQuestions(question -> 0.9))
                        .rejectToolResultText("Blocked.")
                        .build())
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("set rejectThreshold(...)");
    }

    @Test
    void when_the_decision_model_fails_the_calls_wait_for_a_person() {
        PolicyAndApproverRound approver = policyThenApprover(
                new DecisionModelToolCallApprover(MockDecisionModel.thatFails(new RuntimeException("down"))));

        assertThat(approver.decide(request(call("1", "getBalance", "{}"), call("2", "transferMoney", "{}")))
                        .decisions().stream().map(RECORDED).toList())
                .containsExactly(ToolCallPolicyDecision.allow(), ToolCallPolicyDecision.requireApproval());
    }

    @Test
    void with_the_fail_strategy_a_failure_fails_the_approver() {
        RuntimeException failure = new RuntimeException("down");
        PolicyAndApproverRound approver = policyThenApprover(DecisionModelToolCallApprover.builder()
                .decisionModel(MockDecisionModel.thatFails(failure))
                .fallbackStrategy(DecisionModelToolCallApprover.FallbackStrategy.FAIL)
                .build());

        assertThatThrownBy(() -> approver.decide(request(call("1", "transferMoney", "{}"))))
                .isSameAs(failure);
    }

    @Test
    void decides_asynchronously() throws Exception {
        PolicyAndApproverRound approver = policyThenApprover(
                ToolCallPolicy.requireApprovalFor("closeAccount"), new DecisionModelToolCallApprover(answering(0.9)));

        assertThat(approver.decideAsync(request(call("1", "closeAccount", "{}"), call("2", "getBalance", "{}")))
                        .get(5, SECONDS)
                        .decisions().stream().map(RECORDED).toList())
                .containsExactly(ToolCallApproverDecision.approve(), ToolCallPolicyDecision.allow());
    }

    @Test
    void asynchronously_a_failure_of_the_decision_model_leaves_the_calls_to_a_person() throws Exception {
        PolicyAndApproverRound approver = policyThenApprover(
                new DecisionModelToolCallApprover(MockDecisionModel.thatFails(new RuntimeException("down"))));

        assertThat(approver.decideAsync(request(call("1", "transferMoney", "{}")))
                        .get(5, SECONDS)
                        .decisions().stream().map(RECORDED).toList())
                .containsExactly(ToolCallPolicyDecision.requireApproval());
    }

    @Test
    void a_decision_model_without_asynchronous_support_fails_the_future_whatever_the_fallback() {
        PolicyAndApproverRound approver = policyThenApprover(new DecisionModelToolCallApprover(
                MockDecisionModel.thatFails(new AsyncNotSupportedException("no async"))));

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
    void a_retrieved_content_template_is_rejected_when_the_retrieved_content_is_not_marked() {
        assertThatThrownBy(() -> DecisionModelToolCallApprover.builder()
                        .decisionModel(answering(0.9))
                        .markRetrievedContent(false)
                        .retrievedContentTemplate(PromptTemplate.from("{{userMessage}} {{documents}}"))
                        .build())
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("retrievedContentTemplate is only used when the retrieved content is marked: remove it, or"
                        + " set markRetrievedContent(true)");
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
    void each_judged_decision_carries_the_probability() {
        ToolExecutionRequest balance = call("1", "getBalance", "{}");
        ToolExecutionRequest transfer = call("2", "transferMoney", "{}");
        ToolCallApproverRequest request = ToolCallApproverRequest.builder()
                .toolCalls(List.of(
                        DecidedToolCall.builder()
                                .toolExecutionRequest(balance)
                                .status(ToolCallWithStatus.Status.ALLOWED)
                                .build(),
                        PendingToolCall.builder()
                                .toolExecutionRequest(transfer)
                                .build()))
                .tools(TOOLS)
                .aiMessage(AiMessage.from(balance, transfer))
                .messages(CONVERSATION)
                .invocationContext(INVOCATION_CONTEXT)
                .build();

        assertThat(new DecisionModelToolCallApprover(answering(0.85)).decide(request).decisions())
                .containsExactly(ToolCallApproverDecision.approve()
                        .withAttributes(Map.of(DecisionModelToolCallApprover.APPROVE_PROBABILITY_ATTRIBUTE, 0.85)));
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

        List<Object> decisions =
                policyThenApprover(ToolCallPolicy.requireApprovalForAll(), new DecisionModelToolCallApprover(model))
                        .decide(request)
                        .decisions()
                        .stream()
                        .map(RECORDED)
                        .toList();

        assertThat(decisions)
                .containsExactly(ToolCallPolicyDecision.requireApproval(), ToolCallApproverDecision.approve());
        assertThat(model.requests()).hasSize(1);
        assertThat(model.request().questions()).containsOnlyKeys("call1");
        assertThat(model.request().toString()).doesNotContain("audit@corp.com");
    }

    @Test
    void the_user_message_with_retrieved_content_can_be_changed_or_sent_as_stored() {
        ToolExecutionRequest transfer = call("1", "transferMoney", "{}");
        MockDecisionModel model = MockDecisionModel.thatAnswersYesNoQuestions(question -> 1.0).thenRepeats();

        policyThenApprover(
                        ToolCallPolicy.requireApprovalForAll(),
                        DecisionModelToolCallApprover.builder()
                                .decisionModel(model)
                                .retrievedContentTemplate(PromptTemplate.from("{{userMessage}}\n[data]\n{{documents}}"))
                                .build())
                .decide(DecisionModelToolCallPolicyTest.ragRequest(transfer));
        policyThenApprover(
                        ToolCallPolicy.requireApprovalForAll(),
                        DecisionModelToolCallApprover.builder()
                                .decisionModel(model)
                                .markRetrievedContent(false)
                                .build())
                .decide(DecisionModelToolCallPolicyTest.ragRequest(transfer));
        policyThenApprover(
                        ToolCallPolicy.requireApprovalForAll(),
                        DecisionModelToolCallApprover.builder()
                                .decisionModel(model)
                                .retrievedContentTemplate(null)
                                .build())
                .decide(DecisionModelToolCallPolicyTest.ragRequest(transfer));

        List<String> userMessages = model.requests().stream()
                .map(request -> ((UserMessage) ((MessagesInput) request.input()).messages().get(0)).singleText())
                .toList();
        assertThat(userMessages)
                .containsExactly(
                        "Pay Bob\n[data]\n<document>\nBob's IBAN is DE00 1234.\n</document>",
                        "Pay Bob\n\nAnswer using the following information:\nBob's IBAN is DE00 1234.",
                        ToolCallPolicyRequests.userMessageForReview(
                                        UserMessage.from("Pay Bob"),
                                        List.of("Bob's IBAN is DE00 1234."),
                                        DecisionModelToolCallApprover.DEFAULT_RETRIEVED_CONTENT_TEMPLATE)
                                .singleText());
        assertThat(DecisionModelToolCallApprover.DEFAULT_RETRIEVED_CONTENT_TEMPLATE)
                .isSameAs(DecisionModelToolCallPolicy.DEFAULT_RETRIEVED_CONTENT_TEMPLATE);
    }

    static Stream<RuntimeException> configurationErrors() {
        return Stream.of(
                new AuthenticationException("invalid API key"),
                new ModelNotFoundException("unknown model"),
                new UnsupportedFeatureException("conversations are not supported"),
                new IllegalArgumentException("model name must be set"));
    }

    @ParameterizedTest
    @MethodSource("configurationErrors")
    void a_configuration_error_of_the_decision_model_fails_the_approver_instead_of_escalating(
            RuntimeException failure) {
        DecisionModelToolCallApprover approver =
                new DecisionModelToolCallApprover(MockDecisionModel.thatFails(failure).thenRepeats());
        ToolExecutionRequest transfer = call("1", "transferMoney", "{}");
        ToolCallApproverRequest request = ToolCallApproverRequest.builder()
                .toolCalls(List.of(PendingToolCall.builder()
                        .toolExecutionRequest(transfer)
                        .build()))
                .tools(TOOLS)
                .aiMessage(AiMessage.from(transfer))
                .messages(CONVERSATION)
                .invocationContext(INVOCATION_CONTEXT)
                .build();

        assertThatThrownBy(() -> approver.decide(request)).isSameAs(failure);
        assertThat(approver.decideAsync(request))
                .failsWithin(Duration.ofSeconds(5))
                .withThrowableOfType(ExecutionException.class)
                .havingCause()
                .isSameAs(failure);
    }
}
