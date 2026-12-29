package dev.langchain4j.guardrail.config;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class OutputGuardrailsConfigTest {

    @Test
    void should_use_the_default_max_retries_when_unset() {
        assertThat(OutputGuardrailsConfig.builder().build().maxRetries())
                .isEqualTo(OutputGuardrailsConfig.MAX_RETRIES_DEFAULT);
    }

    @Test
    void should_use_the_default_max_retries_for_negative_values() {
        assertThat(OutputGuardrailsConfig.builder().maxRetries(-1).build().maxRetries())
                .isEqualTo(OutputGuardrailsConfig.MAX_RETRIES_DEFAULT);
        assertThat(OutputGuardrailsConfig.builder()
                        .maxRetries(Integer.MIN_VALUE)
                        .build()
                        .maxRetries())
                .isEqualTo(OutputGuardrailsConfig.MAX_RETRIES_DEFAULT);
    }

    @Test
    void should_preserve_non_negative_max_retries_values() {
        assertThat(OutputGuardrailsConfig.builder().maxRetries(0).build().maxRetries())
                .isZero();
        assertThat(OutputGuardrailsConfig.builder().maxRetries(1).build().maxRetries())
                .isOne();
        assertThat(OutputGuardrailsConfig.builder().maxRetries(3).build().maxRetries())
                .isEqualTo(3);
    }
}
