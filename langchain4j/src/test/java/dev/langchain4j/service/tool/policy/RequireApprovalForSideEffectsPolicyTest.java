package dev.langchain4j.service.tool.policy;

import static dev.langchain4j.agent.tool.ToolHint.CLOSED_WORLD;
import static dev.langchain4j.agent.tool.ToolHint.NON_DESTRUCTIVE;
import static dev.langchain4j.agent.tool.ToolHint.READ_ONLY;
import static dev.langchain4j.service.tool.policy.ToolCallPolicyTestData.NO_HINTS_REASON;
import static dev.langchain4j.service.tool.policy.ToolCallPolicyTestData.aiServiceTool;
import static dev.langchain4j.service.tool.policy.ToolCallPolicyTestData.call;
import static dev.langchain4j.service.tool.policy.ToolCallPolicyTestData.request;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.agent.tool.ToolHint;
import dev.langchain4j.service.tool.AiServiceTool;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.ExecutionException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

class RequireApprovalForSideEffectsPolicyTest {

    private final ToolCallPolicy policy = ToolCallPolicy.requireApprovalForSideEffects();

    static List<Arguments> hints_and_decisions() {
        return List.of(
                Arguments.of(new ToolHint[] {READ_ONLY}, true),
                Arguments.of(new ToolHint[] {READ_ONLY, NON_DESTRUCTIVE}, true),
                Arguments.of(new ToolHint[] {READ_ONLY, CLOSED_WORLD}, true),
                Arguments.of(new ToolHint[] {READ_ONLY, NON_DESTRUCTIVE, CLOSED_WORLD}, true),
                Arguments.of(new ToolHint[] {NON_DESTRUCTIVE, CLOSED_WORLD}, true),
                Arguments.of(new ToolHint[] {NON_DESTRUCTIVE}, false),
                Arguments.of(new ToolHint[] {CLOSED_WORLD}, false),
                Arguments.of(new ToolHint[] {}, false));
    }

    @ParameterizedTest
    @MethodSource("hints_and_decisions")
    void allows_a_read_only_tool_or_a_non_destructive_and_closed_world_tool(ToolHint[] hints, boolean allowed) {
        ToolCallPolicyDecision decision = decisionFor(aiServiceTool("tool", hints));

        assertThat(decision.isAllowed()).isEqualTo(allowed);
        assertThat(decision.isApprovalRequired()).isEqualTo(!allowed);
        assertThat(decision.isApplicationApprovalRequired()).isFalse();
    }

    @ParameterizedTest
    @MethodSource("hints_and_decisions")
    void has_side_effects_to_approve_follows_the_rule_of_the_policy(ToolHint[] hints, boolean allowed) {
        assertThat(ToolCallPolicy.hasSideEffectsToApprove(aiServiceTool("tool", hints))).isEqualTo(!allowed);
    }

    @Test
    void has_side_effects_to_approve_fails_on_a_null_tool() {
        assertThatThrownBy(() -> ToolCallPolicy.hasSideEffectsToApprove(null))
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("tool cannot be null");
    }

    @Test
    void says_what_a_tool_without_hints_may_do() {
        assertThat(decisionFor(aiServiceTool("transferMoney")))
                .isEqualTo(ToolCallPolicyDecision.requireApproval(NO_HINTS_REASON));
    }

    @Test
    void says_what_a_tool_may_do_when_its_hints_are_not_enough() {
        assertThat(decisionFor(aiServiceTool("sendEmail", NON_DESTRUCTIVE)))
                .isEqualTo(ToolCallPolicyDecision.requireApproval("The tool may change data (no READ_ONLY hint) and may "
                        + "reach the outside world (no CLOSED_WORLD hint)."));
        assertThat(decisionFor(aiServiceTool("deleteNote", CLOSED_WORLD)).approvalRequiredReason())
                .isEqualTo("The tool may change data (no READ_ONLY hint) and may delete or overwrite data "
                        + "(no NON_DESTRUCTIVE hint).");
    }

    @Test
    void decides_about_every_call_in_order() {
        ToolCallPolicyRequest request = request(
                List.of(
                        aiServiceTool("getBalance", READ_ONLY),
                        aiServiceTool("addNote", NON_DESTRUCTIVE, CLOSED_WORLD),
                        aiServiceTool("transferMoney")),
                call("1", "transferMoney"),
                call("2", "getBalance"),
                call("3", "addNote"));

        assertThat(policy.decide(request).decisions())
                .containsExactly(
                        ToolCallPolicyDecision.requireApproval(NO_HINTS_REASON),
                        ToolCallPolicyDecision.allow(),
                        ToolCallPolicyDecision.allow());
    }

    @Test
    void allows_a_call_of_an_unknown_tool() {
        ToolCallPolicyRequest request = request(List.of(aiServiceTool("getBalance", READ_ONLY)), call("1", "madeUp"));

        assertThat(policy.decide(request).decisions()).containsExactly(ToolCallPolicyDecision.allow());
    }

    @Test
    void decides_asynchronously_without_blocking() {
        ToolCallPolicyRequest request = request(
                List.of(aiServiceTool("getBalance", READ_ONLY), aiServiceTool("transferMoney")),
                call("1", "transferMoney"),
                call("2", "getBalance"));

        assertThat(policy.decideAsync(request))
                .succeedsWithin(Duration.ofSeconds(1))
                .extracting(ToolCallPolicyResult::decisions)
                .isEqualTo(policy.decide(request).decisions());
    }

    @Test
    void decide_async_reports_a_null_request_through_the_future() {
        assertThat(policy.decideAsync(null))
                .failsWithin(Duration.ofSeconds(1))
                .withThrowableOfType(ExecutionException.class)
                .havingCause()
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .withMessage("request cannot be null");
    }

    @Test
    void decide_fails_on_a_null_request() {
        assertThatThrownBy(() -> policy.decide(null))
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("request cannot be null");
    }

    @Test
    void can_be_made_stricter_by_naming_tools() {
        ToolCallPolicy strict =
                ToolCallPolicy.strictest(policy, ToolCallPolicy.requireApprovalFor("searchWeb"));

        assertThat(strict.decide(request(
                                List.of(aiServiceTool("getBalance", READ_ONLY), aiServiceTool("searchWeb", READ_ONLY)),
                                call("1", "getBalance"),
                                call("2", "searchWeb")))
                        .decisions())
                .extracting(ToolCallPolicyDecision::isApprovalRequired)
                .containsExactly(false, true);
    }

    @Test
    void can_require_approval() {
        assertThat(policy.canRequireApproval()).isTrue();
    }

    @Test
    void to_string() {
        assertThat(policy).hasToString("ToolCallPolicy.requireApprovalForSideEffects()");
    }

    private ToolCallPolicyDecision decisionFor(AiServiceTool tool) {
        return policy.decide(request(List.of(tool), call("1", tool.name())))
                .decisions()
                .get(0);
    }
}
