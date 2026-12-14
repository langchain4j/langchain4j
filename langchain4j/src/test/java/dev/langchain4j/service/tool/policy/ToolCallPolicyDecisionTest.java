package dev.langchain4j.service.tool.policy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

class ToolCallPolicyDecisionTest {

    @Test
    void allow() {
        ToolCallPolicyDecision decision = ToolCallPolicyDecision.allow();

        assertThat(decision.isAllowed()).isTrue();
        assertThat(decision.isDenied()).isFalse();
        assertThat(decision.isApprovalRequired()).isFalse();
        assertThat(decision.isApplicationApprovalRequired()).isFalse();
        assertThat(decision.toolResultText()).isNull();
        assertThat(decision.approvalRequiredReason()).isNull();
        assertThat(decision).hasToString("ToolCallPolicyDecision.allow()");
    }

    @Test
    void deny() {
        ToolCallPolicyDecision decision = ToolCallPolicyDecision.deny("Not allowed for this user.");

        assertThat(decision.isAllowed()).isFalse();
        assertThat(decision.isDenied()).isTrue();
        assertThat(decision.isApprovalRequired()).isFalse();
        assertThat(decision.isApplicationApprovalRequired()).isFalse();
        assertThat(decision.toolResultText()).isEqualTo("Not allowed for this user.");
        assertThat(decision.approvalRequiredReason()).isNull();
        assertThat(decision).hasToString("ToolCallPolicyDecision.deny(\"Not allowed for this user.\")");
    }

    @Test
    void require_approval_without_reason() {
        ToolCallPolicyDecision decision = ToolCallPolicyDecision.requireApproval();

        assertThat(decision.isAllowed()).isFalse();
        assertThat(decision.isDenied()).isFalse();
        assertThat(decision.isApprovalRequired()).isTrue();
        assertThat(decision.isApplicationApprovalRequired()).isFalse();
        assertThat(decision.toolResultText()).isNull();
        assertThat(decision.approvalRequiredReason()).isNull();
        assertThat(decision).hasToString("ToolCallPolicyDecision.requireApproval()");
    }

    @Test
    void require_application_approval_without_reason() {
        ToolCallPolicyDecision decision = ToolCallPolicyDecision.requireApplicationApproval();

        assertThat(decision.isAllowed()).isFalse();
        assertThat(decision.isDenied()).isFalse();
        assertThat(decision.isApprovalRequired()).isFalse();
        assertThat(decision.isApplicationApprovalRequired()).isTrue();
        assertThat(decision.toolResultText()).isNull();
        assertThat(decision.approvalRequiredReason()).isNull();
        assertThat(decision).hasToString("ToolCallPolicyDecision.requireApplicationApproval()");
    }

    @Test
    void require_application_approval_with_reason() {
        ToolCallPolicyDecision decision = ToolCallPolicyDecision.requireApplicationApproval("Only the owner decides");

        assertThat(decision.isAllowed()).isFalse();
        assertThat(decision.isDenied()).isFalse();
        assertThat(decision.isApprovalRequired()).isFalse();
        assertThat(decision.isApplicationApprovalRequired()).isTrue();
        assertThat(decision.approvalRequiredReason()).isEqualTo("Only the owner decides");
        assertThat(decision.toolResultText()).isNull();
        assertThat(decision)
                .hasToString("ToolCallPolicyDecision.requireApplicationApproval(\"Only the owner decides\")");
    }

    @Test
    void require_approval_with_reason() {
        ToolCallPolicyDecision decision = ToolCallPolicyDecision.requireApproval("Amount over 1000");

        assertThat(decision.isApprovalRequired()).isTrue();
        assertThat(decision.approvalRequiredReason()).isEqualTo("Amount over 1000");
        assertThat(decision.toolResultText()).isNull();
        assertThat(decision).hasToString("ToolCallPolicyDecision.requireApproval(\"Amount over 1000\")");
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" ", "\n"})
    void deny_needs_a_result_text(String toolResultText) {
        assertThatThrownBy(() -> ToolCallPolicyDecision.deny(toolResultText))
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("toolResultText cannot be null or blank");
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" ", "\n"})
    void require_approval_with_reason_needs_an_approval_reason(String approvalRequiredReason) {
        assertThatThrownBy(() -> ToolCallPolicyDecision.requireApproval(approvalRequiredReason))
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("approvalRequiredReason cannot be null or blank");
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" ", "\n"})
    void require_application_approval_with_reason_needs_an_approval_reason(String approvalRequiredReason) {
        assertThatThrownBy(() -> ToolCallPolicyDecision.requireApplicationApproval(approvalRequiredReason))
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("approvalRequiredReason cannot be null or blank");
    }

    @Test
    void equals_and_hash_code() {
        assertThat(ToolCallPolicyDecision.deny("no"))
                .isEqualTo(ToolCallPolicyDecision.deny("no"))
                .hasSameHashCodeAs(ToolCallPolicyDecision.deny("no"))
                .isNotEqualTo(ToolCallPolicyDecision.deny("never"));
        assertThat(ToolCallPolicyDecision.requireApproval("why"))
                .isEqualTo(ToolCallPolicyDecision.requireApproval("why"))
                .isNotEqualTo(ToolCallPolicyDecision.requireApproval());
        assertThat(ToolCallPolicyDecision.allow())
                .isEqualTo(ToolCallPolicyDecision.allow())
                .isNotEqualTo(ToolCallPolicyDecision.requireApproval());
        assertThat(ToolCallPolicyDecision.requireApplicationApproval("why"))
                .isEqualTo(ToolCallPolicyDecision.requireApplicationApproval("why"))
                .hasSameHashCodeAs(ToolCallPolicyDecision.requireApplicationApproval("why"))
                .isNotEqualTo(ToolCallPolicyDecision.requireApplicationApproval())
                .isNotEqualTo(ToolCallPolicyDecision.requireApproval("why"));
        assertThat(ToolCallPolicyDecision.requireApplicationApproval())
                .isEqualTo(ToolCallPolicyDecision.requireApplicationApproval())
                .hasSameHashCodeAs(ToolCallPolicyDecision.requireApplicationApproval())
                .isNotEqualTo(ToolCallPolicyDecision.requireApproval());
    }

    @Test
    void with_attributes_keeps_the_application_approval() {
        ToolCallPolicyDecision decision =
                ToolCallPolicyDecision.requireApplicationApproval("why").withAttributes(Map.of("rule", "r"));

        assertThat(decision.isApplicationApprovalRequired()).isTrue();
        assertThat(decision.isApprovalRequired()).isFalse();
        assertThat(decision.approvalRequiredReason()).isEqualTo("why");
        assertThat(decision.attributes()).containsExactly(Map.entry("rule", "r"));
        assertThat(decision)
                .hasToString("ToolCallPolicyDecision.requireApplicationApproval(\"why\").withAttributes({rule=r})");
    }

    @Test
    void attributes_are_empty_by_default_and_replaced_by_withAttributes() {
        Map<String, Object> attributes = new HashMap<>(Map.of("by", "alice"));
        ToolCallPolicyDecision decision = ToolCallPolicyDecision.deny("No deletes.").withAttributes(attributes);
        attributes.put("other", "value");

        assertThat(ToolCallPolicyDecision.deny("No deletes.").attributes()).isEmpty();
        assertThat(decision.attributes()).containsExactly(Map.entry("by", "alice"));
        assertThat(decision.toolResultText()).isEqualTo(ToolCallPolicyDecision.deny("No deletes.").toolResultText());
        assertThat(decision.withAttributes(null).attributes()).isEmpty();
        assertThat(decision.withAttributes(Map.of("rule", "r")).attributes()).containsExactly(Map.entry("rule", "r"));
        assertThatThrownBy(() -> decision.attributes().put("x", "y")).isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void attributes_count_in_equals_and_show_in_toString() {
        ToolCallPolicyDecision decision = ToolCallPolicyDecision.deny("No deletes.").withAttributes(Map.of("by", "alice"));

        assertThat(decision)
                .isEqualTo(ToolCallPolicyDecision.deny("No deletes.").withAttributes(Map.of("by", "alice")))
                .hasSameHashCodeAs(ToolCallPolicyDecision.deny("No deletes.").withAttributes(Map.of("by", "alice")))
                .isNotEqualTo(ToolCallPolicyDecision.deny("No deletes."));
        assertThat(decision.toString()).endsWith(".withAttributes({by=alice})");
        assertThat(ToolCallPolicyDecision.deny("No deletes.").toString()).doesNotContain("withAttributes");
    }
}
