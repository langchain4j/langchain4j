package dev.langchain4j.internal;

import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;

import dev.langchain4j.Internal;
import dev.langchain4j.guardrail.config.ToolInputGuardrailsConfig;
import dev.langchain4j.model.input.PromptTemplate;
import java.util.Map;

/**
 * Renders and checks the template of the arguments rewrite note of {@link ToolInputGuardrailsConfig}: the one place
 * that knows the names of its variables.
 *
 * @since 1.25.0
 */
@Internal
public final class ArgumentsRewriteNoteTemplates {

    private static final String ARGUMENTS = "arguments";
    private static final String RESULT = "result";
    private static final String PROBE = "<langchain4j-arguments-rewrite-note-result-probe>";

    private ArgumentsRewriteNoteTemplates() {}

    /**
     * Renders the note. The variables are filled in one pass, so {@code {{arguments}}} or {@code {{result}}} in the
     * arguments or in the result stay as they are. The text may be empty: a template with no text of its own around
     * {@code {{result}}} gives the text of the result as is, also when it is empty.
     *
     * @param template         the template of the note
     * @param changedArguments the changed arguments, as a JSON object
     * @param resultText       the text of the result of the tool
     * @return the text the LLM gets
     */
    public static String render(PromptTemplate template, String changedArguments, String resultText) {
        // the result goes in after rendering, since a rendered prompt cannot be blank and the result may be empty
        return template.apply(Map.of(ARGUMENTS, changedArguments, RESULT, PROBE))
                .text()
                .replace(PROBE, resultText);
    }

    /**
     * Checks that the template renders with the variables of the note, and that the text it renders contains the
     * result of the tool, so that a bad template fails before a tool runs rather than after it.
     *
     * @param template the template to check
     * @return the template
     * @throws IllegalArgumentException if the template is {@code null}, uses a variable other than
     *                                  {@code {{arguments}}}, {@code {{result}}} and the date and time variables of
     *                                  {@link PromptTemplate}, cannot be rendered, or leaves out {@code {{result}}}
     */
    public static PromptTemplate ensureValid(PromptTemplate template) {
        ensureNotNull(template, "template");
        String rendered;
        try {
            rendered = render(template, "{}", PROBE);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException(
                    "The template of the arguments rewrite note '%s' cannot be rendered: it may only use the variables {{arguments}} and {{result}}"
                            .formatted(template.template()),
                    e);
        }
        if (!rendered.contains(PROBE)) {
            throw new IllegalArgumentException(
                    "The template of the arguments rewrite note '%s' must contain {{result}}, or the LLM would not get the result of the tool"
                            .formatted(template.template()));
        }
        return template;
    }
}
