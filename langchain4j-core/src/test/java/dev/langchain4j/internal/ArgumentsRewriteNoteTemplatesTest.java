package dev.langchain4j.internal;

import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.model.input.PromptTemplate;
import org.junit.jupiter.api.Test;

class ArgumentsRewriteNoteTemplatesTest {

    @Test
    void the_variables_are_filled_in_one_pass() {
        var template = PromptTemplate.from("changed: {{arguments}}\n{{result}}");

        assertThat(ArgumentsRewriteNoteTemplates.render(template, "{\"a\":\"{{result}}\"}")
                        .apply("done {{arguments}}"))
                .isEqualTo("changed: {\"a\":\"{{result}}\"}\ndone {{arguments}}");
    }

    @Test
    void a_template_without_text_of_its_own_renders_an_empty_result_as_it_is() {
        var template = PromptTemplate.from("{{result}}");

        assertThat(ArgumentsRewriteNoteTemplates.render(template, "{\"a\":1}").apply(""))
                .isEmpty();
    }

    @Test
    void a_valid_template_is_returned_as_is() {
        var template = PromptTemplate.from("{{result}}");

        assertThat(ArgumentsRewriteNoteTemplates.ensureValid(template)).isSameAs(template);
    }
}
