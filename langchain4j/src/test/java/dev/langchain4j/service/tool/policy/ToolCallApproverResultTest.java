package dev.langchain4j.service.tool.policy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

class ToolCallApproverResultTest {

    @Test
    void keeps_the_decisions_in_order() {
        ToolCallApproverResult result = ToolCallApproverResult.from(
                List.of(ToolCallApproverDecision.approve(), ToolCallApproverDecision.escalate()));

        assertThat(result.decisions())
                .containsExactly(ToolCallApproverDecision.approve(), ToolCallApproverDecision.escalate());
    }

    @Test
    void copies_the_decisions_and_cannot_be_modified() {
        List<ToolCallApproverDecision> decisions = new ArrayList<>(List.of(ToolCallApproverDecision.approve()));

        ToolCallApproverResult result = ToolCallApproverResult.from(decisions);
        decisions.add(ToolCallApproverDecision.escalate());

        assertThat(result.decisions()).containsExactly(ToolCallApproverDecision.approve());
        assertThatThrownBy(() -> result.decisions().add(ToolCallApproverDecision.approve()))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void fails_without_decisions() {
        assertThatThrownBy(() -> ToolCallApproverResult.from((List<ToolCallApproverDecision>) null))
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("decisions cannot be null or empty");
        assertThatThrownBy(() -> ToolCallApproverResult.from(List.of()))
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("decisions cannot be null or empty");
    }

    @Test
    void varargs_keeps_the_decisions_in_order() {
        ToolCallApproverResult result =
                ToolCallApproverResult.from(ToolCallApproverDecision.approve(), ToolCallApproverDecision.reject("no"));

        assertThat(result.decisions())
                .containsExactly(ToolCallApproverDecision.approve(), ToolCallApproverDecision.reject("no"));
        assertThat(result)
                .isEqualTo(ToolCallApproverResult.from(
                        List.of(ToolCallApproverDecision.approve(), ToolCallApproverDecision.reject("no"))));
    }

    @Test
    void varargs_validates_like_the_list_version() {
        assertThatThrownBy(() -> ToolCallApproverResult.from((ToolCallApproverDecision[]) null))
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("decisions cannot be null or empty");
        assertThatThrownBy(() -> ToolCallApproverResult.from(new ToolCallApproverDecision[0]))
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("decisions cannot be null or empty");
        assertThatThrownBy(() -> ToolCallApproverResult.from(ToolCallApproverDecision.approve(), null))
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("decisions[1] cannot be null");
    }

    @Test
    void fails_on_a_null_decision() {
        List<ToolCallApproverDecision> decisions = Arrays.asList(ToolCallApproverDecision.approve(), null);

        assertThatThrownBy(() -> ToolCallApproverResult.from(decisions))
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("decisions[1] cannot be null");
    }

    @Test
    void equals_and_hash_code() {
        ToolCallApproverResult result = ToolCallApproverResult.from(List.of(ToolCallApproverDecision.reject("no")));

        assertThat(result)
                .isEqualTo(ToolCallApproverResult.from(List.of(ToolCallApproverDecision.reject("no"))))
                .hasSameHashCodeAs(ToolCallApproverResult.from(List.of(ToolCallApproverDecision.reject("no"))))
                .isNotEqualTo(ToolCallApproverResult.from(List.of(ToolCallApproverDecision.approve())));
    }

    @Test
    void to_string_shows_the_decisions() {
        ToolCallApproverResult result = ToolCallApproverResult.from(ToolCallApproverDecision.approve());

        assertThat(result)
                .hasToString("ToolCallApproverResult{decisions=[ToolCallApproverDecision.approve()]}");
    }
}
