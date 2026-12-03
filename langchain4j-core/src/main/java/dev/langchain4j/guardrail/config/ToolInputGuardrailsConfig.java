package dev.langchain4j.guardrail.config;

import dev.langchain4j.Experimental;
import dev.langchain4j.model.input.PromptTemplate;
import dev.langchain4j.spi.guardrail.config.ToolInputGuardrailsConfigBuilderFactory;
import java.util.ServiceLoader;

/**
 * Configuration specifically for tool input guardrails.
 * <p>
 *     It sets the <b>arguments rewrite note</b>: the chat memory keeps a tool call as the LLM made it, so when an input
 *     guardrail changed the value of an argument the LLM sent, the tool result that the LLM gets says so, in a note
 *     followed by the result of the tool. The values are compared parsed, so a rewrite that only changes the spacing
 *     or the order of the keys adds no note. Otherwise the LLM would read, on every later turn, that the call it made ran as it made it (a transfer
 *     of 10000 that a guardrail capped to 1000, for example). The note is in the first text content of the result (a
 *     result without text gets it as a text content of its own, in front of the other contents), and only the LLM
 *     gets it: the events and {@code toolExecutions()} keep the result of the tool as is.
 * </p>
 * <p>
 *     Frameworks that extend this library (like Quarkus or Spring) may provide their own implementations of this
 *     configuration.
 * </p>
 *
 * @since 1.25.0
 */
@Experimental
public interface ToolInputGuardrailsConfig extends GuardrailsConfig {

    /**
     * The default template of the arguments rewrite note: the note in its own tag, then the result of the tool.
     */
    PromptTemplate DEFAULT_ARGUMENTS_REWRITE_NOTE_TEMPLATE = PromptTemplate.from(
            "<tool_arguments_changed>The arguments of this call were changed before it ran: {{arguments}}"
                    + "</tool_arguments_changed>\n{{result}}");

    /**
     * Whether the tool result that the LLM gets carries the arguments rewrite note when an input guardrail changed
     * the arguments of the call. Enabled by default.
     *
     * @return {@code true} if the note is added
     */
    default boolean isArgumentsRewriteNoteEnabled() {
        return true;
    }

    /**
     * The template of the text of a tool result whose call an input guardrail changed. Its variables:
     * <ul>
     *     <li>{@code {{arguments}}}: the changed arguments, as a JSON object: the values the LLM sent whose values
     *     changed, with their new values (a removed one as {@code null}). An object argument is compared field by
     *     field, and only its changed fields are in it, nested where they are nested; a list is compared, and shown, as
     *     a whole. A value that a guardrail added is never in it, except inside a list that changed.</li>
     *     <li>{@code {{result}}}: the text of the result of the tool. Required, so the LLM still gets the result.</li>
     * </ul>
     * Both are filled in one pass, so {@code {{arguments}}} or {@code {{result}}} in the arguments or in the result is
     * not expanded. The date and time variables of {@link PromptTemplate} can be used too; any other variable makes
     * the template invalid, which the AI service reports when it is built. Defaults to
     * {@link #DEFAULT_ARGUMENTS_REWRITE_NOTE_TEMPLATE}.
     * <p>
     *     The note is stored in the chat memory. A value a guardrail added (a tenant or a user id from the invocation,
     *     for example) is not in it, but a guardrail that overwrites a value the LLM sent with a value the LLM must not
     *     see does show that value. The LLM decides which keys it sends (a prompt injection can make it send any key),
     *     so a value a guardrail adds is an overwrite whenever the LLM sends that key too: for a guardrail that puts in
     *     a value the LLM must not see, leave {@code {{arguments}}} out of the template, or disable the note.
     * </p>
     *
     * @return the template, which contains {@code {{result}}}
     */
    default PromptTemplate argumentsRewriteNoteTemplate() {
        return DEFAULT_ARGUMENTS_REWRITE_NOTE_TEMPLATE;
    }

    /**
     * Whether the chain stops at the first non-fatal failure, instead of running the remaining guardrails
     * and aggregating their failures. Disabled by default: like AI service guardrails, the chain keeps
     * running so that later (possibly paid) guardrails still run and all failures reach the LLM.
     * Enable this to skip the rest of the chain once a call is already rejected. A fatal failure always
     * stops the chain, whether this setting is on or off.
     *
     * @return {@code true} if the chain stops at the first non-fatal failure
     */
    default boolean stopOnFirstFailure() {
        return false;
    }

    /**
     * Gets a builder instance for building {@link ToolInputGuardrailsConfig} instances: the builder of the first
     * {@link ToolInputGuardrailsConfigBuilderFactory} that {@link ServiceLoader} finds, looked up
     * once, or the default one.
     * @return A {@link ToolInputGuardrailsConfigBuilder} for building {@link ToolInputGuardrailsConfig} instances.
     */
    static ToolInputGuardrailsConfigBuilder builder() {
        return ToolGuardrailsConfigBuilderFactories.INPUT
                .map(ToolInputGuardrailsConfigBuilderFactory::get)
                .orElseGet(DefaultToolInputGuardrailsConfig::builder);
    }

    /**
     * Builder for {@link ToolInputGuardrailsConfig} instances.
     * <p>
     *     This is needed so other frameworks (like Quarkus and Spring) can extend the configuration mechanism with their own
     *     implementations while also adhering to the interfaces and specs defined here.
     * </p>
     *
     * @since 1.25.0
     */
    @Experimental
    interface ToolInputGuardrailsConfigBuilder extends GuardrailsConfigBuilder<ToolInputGuardrailsConfig> {

        /**
         * Sets whether the tool result that the LLM gets carries the arguments rewrite note. Enabled by default.
         *
         * @param isEnabled whether the note is added
         * @return this builder
         * @see ToolInputGuardrailsConfig#isArgumentsRewriteNoteEnabled()
         */
        ToolInputGuardrailsConfigBuilder argumentsRewriteNoteEnabled(boolean isEnabled);

        /**
         * Sets the template of the arguments rewrite note.
         *
         * @param template the template; must contain {@code {{result}}}, so the LLM still gets the result of the tool,
         *                 and use no variable other than those of
         *                 {@link ToolInputGuardrailsConfig#argumentsRewriteNoteTemplate()}
         * @return this builder
         * @see ToolInputGuardrailsConfig#argumentsRewriteNoteTemplate()
         */
        ToolInputGuardrailsConfigBuilder argumentsRewriteNoteTemplate(PromptTemplate template);

        /**
         * Sets whether the chain stops at the first non-fatal failure. Disabled by default.
         *
         * @param stopOnFirstFailure {@code true} to stop the chain at the first non-fatal failure
         * @return this builder
         * @see ToolInputGuardrailsConfig#stopOnFirstFailure()
         */
        ToolInputGuardrailsConfigBuilder stopOnFirstFailure(boolean stopOnFirstFailure);
    }
}
