package dev.langchain4j.service.tool.policy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

class ToolCallApproverDecisionTest {

    @Test
    void approve() {
        ToolCallApproverDecision decision = ToolCallApproverDecision.approve();

        assertThat(decision.isApproved()).isTrue();
        assertThat(decision.isRejected()).isFalse();
        assertThat(decision.isEscalated()).isFalse();
        assertThat(decision.toolResultText()).isNull();
        assertThat(decision.approvalRequiredReason()).isNull();
        assertThat(decision.attributes()).isEmpty();
        assertThat(decision).hasToString("ToolCallApproverDecision.approve()");
    }

    @Test
    void reject() {
        ToolCallApproverDecision decision = ToolCallApproverDecision.reject("Not allowed for this user.");

        assertThat(decision.isApproved()).isFalse();
        assertThat(decision.isRejected()).isTrue();
        assertThat(decision.isEscalated()).isFalse();
        assertThat(decision.toolResultText()).isEqualTo("Not allowed for this user.");
        assertThat(decision.approvalRequiredReason()).isNull();
        assertThat(decision).hasToString("ToolCallApproverDecision.reject(\"Not allowed for this user.\")");
    }

    @Test
    void escalate_without_reason() {
        ToolCallApproverDecision decision = ToolCallApproverDecision.escalate();

        assertThat(decision.isApproved()).isFalse();
        assertThat(decision.isRejected()).isFalse();
        assertThat(decision.isEscalated()).isTrue();
        assertThat(decision.toolResultText()).isNull();
        assertThat(decision.approvalRequiredReason()).isNull();
        assertThat(decision).hasToString("ToolCallApproverDecision.escalate()");
    }

    @Test
    void escalate_with_reason() {
        ToolCallApproverDecision decision = ToolCallApproverDecision.escalate("Amount over 1000");

        assertThat(decision.isEscalated()).isTrue();
        assertThat(decision.isApproved()).isFalse();
        assertThat(decision.isRejected()).isFalse();
        assertThat(decision.approvalRequiredReason()).isEqualTo("Amount over 1000");
        assertThat(decision.toolResultText()).isNull();
        assertThat(decision).hasToString("ToolCallApproverDecision.escalate(\"Amount over 1000\")");
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" ", "\n"})
    void reject_needs_a_result_text(String toolResultText) {
        assertThatThrownBy(() -> ToolCallApproverDecision.reject(toolResultText))
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("toolResultText cannot be null or blank");
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" ", "\n"})
    void escalate_with_reason_needs_an_approval_reason(String approvalRequiredReason) {
        assertThatThrownBy(() -> ToolCallApproverDecision.escalate(approvalRequiredReason))
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("approvalRequiredReason cannot be null or blank");
    }

    @Test
    void equals_and_hash_code() {
        assertThat(ToolCallApproverDecision.reject("no"))
                .isEqualTo(ToolCallApproverDecision.reject("no"))
                .hasSameHashCodeAs(ToolCallApproverDecision.reject("no"))
                .isNotEqualTo(ToolCallApproverDecision.reject("never"));
        assertThat(ToolCallApproverDecision.escalate("why"))
                .isEqualTo(ToolCallApproverDecision.escalate("why"))
                .hasSameHashCodeAs(ToolCallApproverDecision.escalate("why"))
                .isNotEqualTo(ToolCallApproverDecision.escalate("other"))
                .isNotEqualTo(ToolCallApproverDecision.escalate());
        assertThat(ToolCallApproverDecision.approve())
                .isEqualTo(ToolCallApproverDecision.approve())
                .isNotEqualTo(ToolCallApproverDecision.escalate())
                .isNotEqualTo(ToolCallApproverDecision.reject("no"));
    }

    @Test
    void attributes_are_empty_by_default_and_replaced_by_withAttributes() {
        Map<String, Object> attributes = new HashMap<>(Map.of("by", "alice"));
        ToolCallApproverDecision decision = ToolCallApproverDecision.reject("No deletes.").withAttributes(attributes);
        attributes.put("other", "value");

        assertThat(ToolCallApproverDecision.reject("No deletes.").attributes()).isEmpty();
        assertThat(decision.attributes()).containsExactly(Map.entry("by", "alice"));
        assertThat(decision.toolResultText()).isEqualTo("No deletes.");
        assertThat(decision.withAttributes(null).attributes()).isEmpty();
        assertThat(decision.withAttributes(Map.of("rule", "r")).attributes()).containsExactly(Map.entry("rule", "r"));
        assertThatThrownBy(() -> decision.attributes().put("x", "y")).isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void withAttributes_keeps_the_kind_and_does_not_change_the_original() {
        ToolCallApproverDecision approved = ToolCallApproverDecision.approve();
        ToolCallApproverDecision escalated = ToolCallApproverDecision.escalate("why");

        ToolCallApproverDecision approvedWithAttributes = approved.withAttributes(Map.of("p", 0.99));
        ToolCallApproverDecision escalatedWithAttributes = escalated.withAttributes(Map.of("p", 0.5));

        assertThat(approvedWithAttributes.isApproved()).isTrue();
        assertThat(escalatedWithAttributes.isEscalated()).isTrue();
        assertThat(escalatedWithAttributes.approvalRequiredReason()).isEqualTo("why");
        assertThat(approved.attributes()).isEmpty();
        assertThat(escalated.attributes()).isEmpty();
        assertThat(ToolCallApproverDecision.approve().attributes()).isEmpty();
    }

    @Test
    void attributes_count_in_equals_and_show_in_toString() {
        ToolCallApproverDecision decision =
                ToolCallApproverDecision.reject("No deletes.").withAttributes(Map.of("by", "alice"));

        assertThat(decision)
                .isEqualTo(ToolCallApproverDecision.reject("No deletes.").withAttributes(Map.of("by", "alice")))
                .hasSameHashCodeAs(
                        ToolCallApproverDecision.reject("No deletes.").withAttributes(Map.of("by", "alice")))
                .isNotEqualTo(ToolCallApproverDecision.reject("No deletes."));
        assertThat(decision.toString()).endsWith(".withAttributes({by=alice})");
        assertThat(ToolCallApproverDecision.reject("No deletes.").toString()).doesNotContain("withAttributes");
    }
}
