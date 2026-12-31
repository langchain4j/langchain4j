package dev.langchain4j.exception;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ToolExecutionExceptionTest {

    @Test
    void existing_constructors_have_empty_attributes_and_preserve_error_details() {
        RuntimeException cause = new RuntimeException("original");
        List<ToolExecutionException> errors = List.of(
                new ToolExecutionException("failed"),
                new ToolExecutionException(cause),
                new ToolExecutionException("failed", 12),
                new ToolExecutionException("failed", cause),
                new ToolExecutionException(cause, 12),
                new ToolExecutionException("failed", cause, 12),
                new LlmVisibleToolExecutionException("failed"));

        for (ToolExecutionException error : errors) {
            assertThat(error.attributes()).isEmpty();
            assertThat(error.getMessage()).isNotBlank();
        }
        assertThat(errors.get(0).getCause())
                .isExactlyInstanceOf(RuntimeException.class)
                .hasMessage("failed");
        assertThat(errors.get(1).getCause()).isSameAs(cause);
        assertThat(errors.get(2).errorCode()).isEqualTo(12);
        assertThat(errors.get(3).getCause()).isSameAs(cause);
        assertThat(errors.get(4).errorCode()).isEqualTo(12);
        assertThat(errors.get(5).getMessage()).isEqualTo("failed");
        assertThat(errors.get(6).getCause()).isNull();
    }

    @Test
    void attributes_are_an_unmodifiable_defensive_copy_preserving_optional_values() {
        Map<String, Object> attributes = new LinkedHashMap<>();
        attributes.put("code", "unavailable");
        attributes.put("optional", null);
        RuntimeException cause = new RuntimeException("original");
        ToolExecutionException error = new ToolExecutionException("failed", cause, 42, attributes);
        attributes.clear();

        assertThat(error.getMessage()).isEqualTo("failed");
        assertThat(error.getCause()).isSameAs(cause);
        assertThat(error.errorCode()).isEqualTo(42);
        assertThat(error.attributes()).containsEntry("code", "unavailable").containsEntry("optional", null);
        assertThatThrownBy(() -> error.attributes().put("other", "value"))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThat(new ToolExecutionException("failed", cause, 42, null).attributes())
                .isEmpty();
    }

    @Test
    void llm_visible_error_retains_message_and_cause_separately_from_attributes() {
        RuntimeException cause = new RuntimeException("original");
        LlmVisibleToolExecutionException error =
                new LlmVisibleToolExecutionException("for model", cause, Map.of("code", "unavailable"));

        assertThat(error.attributes()).containsExactly(Map.entry("code", "unavailable"));
        assertThat(error.getCause()).isSameAs(cause);
        assertThat(error.errorCode()).isNull();
        assertThat(error.messageForLlm()).isEqualTo("for model");
    }
}
