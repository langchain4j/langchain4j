package dev.langchain4j.service.tool.policy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

class ToolCallPolicyResultTest {

    @Test
    void keeps_the_decisions_in_order() {
        ToolCallPolicyResult result = ToolCallPolicyResult.from(
                List.of(ToolCallPolicyDecision.allow(), ToolCallPolicyDecision.requireApproval()));

        assertThat(result.decisions())
                .containsExactly(ToolCallPolicyDecision.allow(), ToolCallPolicyDecision.requireApproval());
    }

    @Test
    void copies_the_decisions_and_cannot_be_modified() {
        List<ToolCallPolicyDecision> decisions = new ArrayList<>(List.of(ToolCallPolicyDecision.allow()));

        ToolCallPolicyResult result = ToolCallPolicyResult.from(decisions);
        decisions.add(ToolCallPolicyDecision.requireApproval());

        assertThat(result.decisions()).containsExactly(ToolCallPolicyDecision.allow());
        assertThatThrownBy(() -> result.decisions().add(ToolCallPolicyDecision.allow()))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void fails_without_decisions() {
        assertThatThrownBy(() -> ToolCallPolicyResult.from((List<ToolCallPolicyDecision>) null))
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("decisions cannot be null or empty");
        assertThatThrownBy(() -> ToolCallPolicyResult.from(List.of()))
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("decisions cannot be null or empty");
    }

    @Test
    void varargs_keeps_the_decisions_in_order() {
        ToolCallPolicyResult result =
                ToolCallPolicyResult.from(ToolCallPolicyDecision.allow(), ToolCallPolicyDecision.deny("no"));

        assertThat(result.decisions())
                .containsExactly(ToolCallPolicyDecision.allow(), ToolCallPolicyDecision.deny("no"));
        assertThat(result)
                .isEqualTo(ToolCallPolicyResult.from(
                        List.of(ToolCallPolicyDecision.allow(), ToolCallPolicyDecision.deny("no"))));
    }

    @Test
    void varargs_validates_like_the_list_version() {
        assertThatThrownBy(() -> ToolCallPolicyResult.from((ToolCallPolicyDecision[]) null))
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("decisions cannot be null or empty");
        assertThatThrownBy(() -> ToolCallPolicyResult.from(new ToolCallPolicyDecision[0]))
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("decisions cannot be null or empty");
        assertThatThrownBy(() -> ToolCallPolicyResult.from(ToolCallPolicyDecision.allow(), null))
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("decisions[1] cannot be null");
    }

    @Test
    void fails_on_a_null_decision() {
        List<ToolCallPolicyDecision> decisions = Arrays.asList(ToolCallPolicyDecision.allow(), null);

        assertThatThrownBy(() -> ToolCallPolicyResult.from(decisions))
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("decisions[1] cannot be null");
    }

    @Test
    void equals_and_hash_code() {
        ToolCallPolicyResult result = ToolCallPolicyResult.from(List.of(ToolCallPolicyDecision.deny("no")));

        assertThat(result)
                .isEqualTo(ToolCallPolicyResult.from(List.of(ToolCallPolicyDecision.deny("no"))))
                .hasSameHashCodeAs(ToolCallPolicyResult.from(List.of(ToolCallPolicyDecision.deny("no"))))
                .isNotEqualTo(ToolCallPolicyResult.from(List.of(ToolCallPolicyDecision.allow())));
    }
}
