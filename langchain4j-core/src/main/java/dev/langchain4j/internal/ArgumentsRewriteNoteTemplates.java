package dev.langchain4j.internal;

import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;

import dev.langchain4j.Internal;
import dev.langchain4j.guardrail.config.ToolInputGuardrailsConfig;
import dev.langchain4j.model.input.PromptTemplate;
import java.util.Map;
import java.util.UUID;
import java.util.function.UnaryOperator;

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

    private ArgumentsRewriteNoteTemplates() {}

    /**
     * Renders the note, once: the date and time variables of the template keep their value for every result the note
     * is put into. The variables are filled in one pass, so {@code {{arguments}}} or {@code {{result}}} in the
     * arguments or in the result stay as they are. The text may be empty: a template with no text of its own around
     * {@code {{result}}} gives the text of the result as is, also when it is empty.
     *
     * @param template         the template of the note
     * @param changedArguments the changed arguments, as a JSON object
     * @return the function that gives the text the LLM gets for the text of a result of the tool
     */
    public static UnaryOperator<String> render(PromptTemplate template, String changedArguments) {
        // the result goes in after rendering, since a rendered prompt cannot be blank and the result may be empty; the
        // placeholder is new for every note, so the arguments cannot contain it
        String placeholder = newPlaceholder();
        String rendered = template.apply(Map.of(ARGUMENTS, changedArguments, RESULT, placeholder))
                .text();
        return resultText -> rendered.replace(placeholder, resultText);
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
        String probe = newPlaceholder();
        String rendered;
        try {
            rendered = render(template, "{}").apply(probe);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException(
                    "The template of the arguments rewrite note '%s' cannot be rendered: it may only use the variables {{arguments}} and {{result}}"
                            .formatted(template.template()),
                    e);
        }
        if (!rendered.contains(probe)) {
            throw new IllegalArgumentException(
                    "The template of the arguments rewrite note '%s' must contain {{result}}, or the LLM would not get the result of the tool"
                            .formatted(template.template()));
        }
        return template;
    }

    private static String newPlaceholder() {
        return "<langchain4j-arguments-rewrite-note-result-%s>".formatted(UUID.randomUUID());
    }
}
