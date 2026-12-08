package dev.langchain4j.guardrail.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.model.input.PromptTemplate;
import org.junit.jupiter.api.Test;

class ToolGuardrailsConfigTest {

    @Test
    void should_build_default_tool_input_guardrails_config() {
        assertThat(ToolInputGuardrailsConfig.builder().build())
                .isInstanceOf(GuardrailsConfig.class)
                .returns(true, ToolInputGuardrailsConfig::isArgumentsRewriteNoteEnabled)
                .returns(
                        ToolInputGuardrailsConfig.DEFAULT_ARGUMENTS_REWRITE_NOTE_TEMPLATE,
                        ToolInputGuardrailsConfig::argumentsRewriteNoteTemplate)
                .returns(false, ToolInputGuardrailsConfig::stopOnFirstFailure);
    }

    @Test
    void should_build_default_tool_output_guardrails_config() {
        assertThat(ToolOutputGuardrailsConfig.builder().build())
                .isNotNull()
                .isInstanceOf(GuardrailsConfig.class)
                .returns(false, ToolOutputGuardrailsConfig::stopOnFirstFailure);
    }

    @Test
    void should_build_a_tool_output_guardrails_config_that_stops_on_the_first_failure() {
        var config =
                ToolOutputGuardrailsConfig.builder().stopOnFirstFailure(true).build();

        assertThat(config)
                .returns(true, ToolOutputGuardrailsConfig::stopOnFirstFailure)
                .isEqualTo(ToolOutputGuardrailsConfig.builder()
                        .stopOnFirstFailure(true)
                        .build())
                .hasSameHashCodeAs(ToolOutputGuardrailsConfig.builder()
                        .stopOnFirstFailure(true)
                        .build())
                .isNotEqualTo(ToolOutputGuardrailsConfig.builder().build());
    }

    @Test
    void the_default_note_tag_precedes_the_result() {
        assertThat(ToolInputGuardrailsConfig.DEFAULT_ARGUMENTS_REWRITE_NOTE_TEMPLATE.template())
                .startsWith("<tool_arguments_changed>")
                .contains("{{arguments}}")
                .endsWith("</tool_arguments_changed>\n{{result}}");
    }

    @Test
    void should_build_a_tool_input_guardrails_config_with_the_note_disabled_or_another_template() {
        var template = PromptTemplate.from("{{result}}\n(ran with {{arguments}})");
        var config = ToolInputGuardrailsConfig.builder()
                .argumentsRewriteNoteEnabled(false)
                .argumentsRewriteNoteTemplate(template)
                .stopOnFirstFailure(true)
                .build();

        assertThat(config)
                .returns(false, ToolInputGuardrailsConfig::isArgumentsRewriteNoteEnabled)
                .returns(template, ToolInputGuardrailsConfig::argumentsRewriteNoteTemplate)
                .returns(true, ToolInputGuardrailsConfig::stopOnFirstFailure)
                // PromptTemplate has no equals: configs with templates of the same text are equal
                .isEqualTo(ToolInputGuardrailsConfig.builder()
                        .argumentsRewriteNoteEnabled(false)
                        .argumentsRewriteNoteTemplate(PromptTemplate.from("{{result}}\n(ran with {{arguments}})"))
                        .stopOnFirstFailure(true)
                        .build())
                .hasSameHashCodeAs(ToolInputGuardrailsConfig.builder()
                        .argumentsRewriteNoteEnabled(false)
                        .argumentsRewriteNoteTemplate(PromptTemplate.from("{{result}}\n(ran with {{arguments}})"))
                        .stopOnFirstFailure(true)
                        .build())
                .isNotEqualTo(ToolInputGuardrailsConfig.builder()
                        .argumentsRewriteNoteEnabled(false)
                        .argumentsRewriteNoteTemplate(PromptTemplate.from("{{result}}"))
                        .stopOnFirstFailure(true)
                        .build())
                .isNotEqualTo(ToolInputGuardrailsConfig.builder()
                        .argumentsRewriteNoteEnabled(false)
                        .argumentsRewriteNoteTemplate(template)
                        .build());
    }

    @Test
    void a_template_with_spaces_inside_the_braces_is_accepted() {
        var template = PromptTemplate.from("{{ result }} ({{ arguments }})");

        assertThat(ToolInputGuardrailsConfig.builder()
                        .argumentsRewriteNoteTemplate(template)
                        .build())
                .returns(template, ToolInputGuardrailsConfig::argumentsRewriteNoteTemplate);
    }

    @Test
    void a_template_without_the_result_variable_is_rejected() {
        var template = PromptTemplate.from("changed: {{arguments}}");

        assertThatThrownBy(() -> ToolInputGuardrailsConfig.builder().argumentsRewriteNoteTemplate(template))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("{{result}}");
    }

    @Test
    void a_template_with_an_unknown_variable_is_rejected() {
        var template = PromptTemplate.from("{{result}} for {{tenant}}");

        assertThatThrownBy(() -> ToolInputGuardrailsConfig.builder().argumentsRewriteNoteTemplate(template))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("{{arguments}} and {{result}}")
                .cause()
                .hasMessageContaining("tenant");
    }

    @Test
    void a_null_template_is_rejected() {
        assertThatThrownBy(() -> ToolInputGuardrailsConfig.builder().argumentsRewriteNoteTemplate(null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("template");
    }
}
