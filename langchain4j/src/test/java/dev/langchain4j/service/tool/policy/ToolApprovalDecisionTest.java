package dev.langchain4j.service.tool.policy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

class ToolApprovalDecisionTest {

    @Test
    void approve() {
        ToolApprovalDecision decision = ToolApprovalDecision.approve();

        assertThat(decision.isApproved()).isTrue();
        assertThat(decision.toolResultText()).isNull();
        assertThat(decision).hasToString("ToolApprovalDecision.approve()");
    }

    @Test
    void reject() {
        ToolApprovalDecision decision = ToolApprovalDecision.reject("The user said no.");

        assertThat(decision.isApproved()).isFalse();
        assertThat(decision.toolResultText()).isEqualTo("The user said no.");
        assertThat(decision).hasToString("ToolApprovalDecision.reject(\"The user said no.\")");
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" ", "\t"})
    void reject_needs_a_result_text(String toolResultText) {
        assertThatThrownBy(() -> ToolApprovalDecision.reject(toolResultText))
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("toolResultText cannot be null or blank");
    }

    @Test
    void equals_and_hash_code() {
        assertThat(ToolApprovalDecision.reject("no"))
                .isEqualTo(ToolApprovalDecision.reject("no"))
                .hasSameHashCodeAs(ToolApprovalDecision.reject("no"))
                .isNotEqualTo(ToolApprovalDecision.reject("never"))
                .isNotEqualTo(ToolApprovalDecision.approve());
        assertThat(ToolApprovalDecision.approve()).isEqualTo(ToolApprovalDecision.approve());
    }

    @Test
    void attributes_are_empty_by_default_and_replaced_by_withAttributes() {
        Map<String, Object> attributes = new HashMap<>(Map.of("by", "alice"));
        ToolApprovalDecision decision = ToolApprovalDecision.reject("Not now.").withAttributes(attributes);
        attributes.put("other", "value");

        assertThat(ToolApprovalDecision.reject("Not now.").attributes()).isEmpty();
        assertThat(decision.attributes()).containsExactly(Map.entry("by", "alice"));
        assertThat(decision.toolResultText()).isEqualTo(ToolApprovalDecision.reject("Not now.").toolResultText());
        assertThat(decision.withAttributes(null).attributes()).isEmpty();
        assertThat(decision.withAttributes(Map.of("rule", "r")).attributes()).containsExactly(Map.entry("rule", "r"));
        assertThatThrownBy(() -> decision.attributes().put("x", "y")).isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void attributes_count_in_equals_and_show_in_toString() {
        ToolApprovalDecision decision = ToolApprovalDecision.reject("Not now.").withAttributes(Map.of("by", "alice"));

        assertThat(decision)
                .isEqualTo(ToolApprovalDecision.reject("Not now.").withAttributes(Map.of("by", "alice")))
                .hasSameHashCodeAs(ToolApprovalDecision.reject("Not now.").withAttributes(Map.of("by", "alice")))
                .isNotEqualTo(ToolApprovalDecision.reject("Not now."));
        assertThat(decision.toString()).endsWith(".withAttributes({by=alice})");
        assertThat(ToolApprovalDecision.reject("Not now.").toString()).doesNotContain("withAttributes");
    }
}
