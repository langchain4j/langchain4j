package dev.langchain4j.service.tool.policy;

import static dev.langchain4j.agent.tool.ToolHint.CLOSED_WORLD;
import static dev.langchain4j.agent.tool.ToolHint.NON_DESTRUCTIVE;
import static dev.langchain4j.agent.tool.ToolHint.READ_ONLY;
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

class RequireApprovalUnlessAllPolicyTest {

    private final ToolCallPolicy policy = ToolCallPolicy.requireApprovalUnlessAll(CLOSED_WORLD, READ_ONLY);

    @Test
    void allows_a_call_only_when_its_tool_has_all_the_hints() {
        assertThat(decisionFor(aiServiceTool("getBalance", READ_ONLY, CLOSED_WORLD)))
                .isEqualTo(ToolCallPolicyDecision.allow());
        assertThat(decisionFor(aiServiceTool("getBalance", READ_ONLY, NON_DESTRUCTIVE, CLOSED_WORLD)))
                .isEqualTo(ToolCallPolicyDecision.allow());
    }

    @Test
    void requires_approval_and_says_what_the_tool_may_do() {
        assertThat(decisionFor(aiServiceTool("searchWeb", READ_ONLY)))
                .isEqualTo(ToolCallPolicyDecision.requireApproval(
                        "The tool may reach the outside world (no CLOSED_WORLD hint)."));
        assertThat(decisionFor(aiServiceTool("addNote", NON_DESTRUCTIVE, CLOSED_WORLD)))
                .isEqualTo(ToolCallPolicyDecision.requireApproval("The tool may change data (no READ_ONLY hint)."));
        assertThat(decisionFor(aiServiceTool("transferMoney")))
                .isEqualTo(
                        ToolCallPolicyDecision.requireApproval(
                                "The tool may change data (no READ_ONLY hint) and may reach the outside world (no CLOSED_WORLD hint)."));
    }

    @Test
    void is_stricter_than_require_approval_for_side_effects_for_a_read_only_open_world_tool() {
        AiServiceTool searchWeb = aiServiceTool("searchWeb", READ_ONLY);

        assertThat(ToolCallPolicy.requireApprovalForSideEffects()
                        .decide(request(List.of(searchWeb), call("1", "searchWeb")))
                        .decisions())
                .containsExactly(ToolCallPolicyDecision.allow());
        assertThat(decisionFor(searchWeb).isApprovalRequired()).isTrue();
    }

    @Test
    void says_what_a_tool_without_the_idempotent_hint_may_do() {
        ToolCallPolicy idempotent = ToolCallPolicy.requireApprovalUnlessAll(ToolHint.IDEMPOTENT);

        assertThat(idempotent
                        .decide(request(
                                List.of(aiServiceTool("getBalance", READ_ONLY), aiServiceTool("sendEmail")),
                                call("1", "getBalance"),
                                call("2", "sendEmail")))
                        .decisions())
                .containsExactly(
                        ToolCallPolicyDecision.allow(),
                        ToolCallPolicyDecision.requireApproval(
                                "The tool may have more effect when called again (no IDEMPOTENT hint)."));
    }

    @Test
    void with_one_hint() {
        ToolCallPolicy readOnly = ToolCallPolicy.requireApprovalUnlessAll(READ_ONLY);

        assertThat(readOnly.decide(request(
                                List.of(
                                        aiServiceTool("getBalance", READ_ONLY),
                                        aiServiceTool("addNote", NON_DESTRUCTIVE)),
                                call("1", "getBalance"),
                                call("2", "addNote")))
                        .decisions())
                .containsExactly(
                        ToolCallPolicyDecision.allow(),
                        ToolCallPolicyDecision.requireApproval("The tool may change data (no READ_ONLY hint)."));
    }

    @Test
    void non_destructive_can_be_a_required_hint() {
        ToolCallPolicy nonDestructiveClosedWorld =
                ToolCallPolicy.requireApprovalUnlessAll(NON_DESTRUCTIVE, CLOSED_WORLD);

        assertThat(nonDestructiveClosedWorld
                        .decide(request(
                                List.of(
                                        aiServiceTool("updateAddress", CLOSED_WORLD),
                                        aiServiceTool("addNote", NON_DESTRUCTIVE, CLOSED_WORLD),
                                        aiServiceTool("getBalance", READ_ONLY, CLOSED_WORLD)),
                                call("1", "updateAddress"),
                                call("2", "addNote"),
                                call("3", "getBalance")))
                        .decisions())
                .containsExactly(
                        ToolCallPolicyDecision.requireApproval(
                                "The tool may delete or overwrite data (no NON_DESTRUCTIVE hint)."),
                        ToolCallPolicyDecision.allow(),
                        ToolCallPolicyDecision.allow());
    }

    @Test
    void a_read_only_tool_is_non_destructive() {
        ToolCallPolicy nonDestructive = ToolCallPolicy.requireApprovalUnlessAll(NON_DESTRUCTIVE);

        assertThat(nonDestructive
                        .decide(request(List.of(aiServiceTool("getBalance", READ_ONLY)), call("1", "getBalance")))
                        .decisions())
                .containsExactly(ToolCallPolicyDecision.allow());
    }

    @Test
    void ignores_repeated_hints() {
        ToolCallPolicy readOnly = ToolCallPolicy.requireApprovalUnlessAll(READ_ONLY, READ_ONLY);

        assertThat(readOnly).hasToString("ToolCallPolicy.requireApprovalUnlessAll([READ_ONLY])");
        assertThat(readOnly.decide(request(List.of(aiServiceTool("getBalance", READ_ONLY)), call("1", "getBalance")))
                        .decisions())
                .containsExactly(ToolCallPolicyDecision.allow());
    }

    @Test
    void allows_a_call_of_an_unknown_tool() {
        ToolCallPolicyRequest request = request(List.of(aiServiceTool("getBalance")), call("1", "madeUp"));

        assertThat(policy.decide(request).decisions()).containsExactly(ToolCallPolicyDecision.allow());
    }

    @Test
    void needs_at_least_one_hint() {
        assertThatThrownBy(ToolCallPolicy::requireApprovalUnlessAll)
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("hints cannot be null or empty");
        assertThatThrownBy(() -> ToolCallPolicy.requireApprovalUnlessAll((ToolHint[]) null))
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("hints cannot be null or empty");
    }

    @Test
    void fails_on_a_null_hint() {
        assertThatThrownBy(() -> ToolCallPolicy.requireApprovalUnlessAll(READ_ONLY, null))
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("hints[1] cannot be null");
    }

    @Test
    void decides_asynchronously_without_blocking() {
        ToolCallPolicyRequest request = request(
                List.of(aiServiceTool("getBalance", READ_ONLY, CLOSED_WORLD), aiServiceTool("transferMoney")),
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
    void can_require_approval() {
        assertThat(policy.canRequireApproval()).isTrue();
    }

    @Test
    void to_string_names_the_hints_in_their_order() {
        assertThat(policy).hasToString("ToolCallPolicy.requireApprovalUnlessAll([READ_ONLY, CLOSED_WORLD])");
    }

    private ToolCallPolicyDecision decisionFor(AiServiceTool tool) {
        return policy.decide(request(List.of(tool), call("1", tool.name())))
                .decisions()
                .get(0);
    }
}
