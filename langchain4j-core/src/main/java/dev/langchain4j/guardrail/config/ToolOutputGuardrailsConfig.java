package dev.langchain4j.guardrail.config;

import dev.langchain4j.Experimental;
import dev.langchain4j.spi.guardrail.config.ToolOutputGuardrailsConfigBuilderFactory;
import java.util.ServiceLoader;

/**
 * Configuration specifically for tool output guardrails.
 * <p>
 *     Unlike {@link OutputGuardrailsConfig}, a failure does not reprompt the LLM: the failure message is the result the
 *     LLM gets. Only an idempotent tool (see {@link dev.langchain4j.agent.tool.ToolHint#IDEMPOTENT}) can run again, up to
 *     {@link #maxAttempts()} times.
 *     Frameworks that extend this library (like Quarkus or Spring) may provide their own implementations of this configuration.
 * </p>
 *
 * @since 1.25.0
 */
@Experimental
public interface ToolOutputGuardrailsConfig extends GuardrailsConfig {

    /**
     * Default value of {@link #maxAttempts()}: the tool runs once, a failure is not retried.
     */
    int MAX_ATTEMPTS_DEFAULT = 1;

    /**
     * Returns the maximum number of times an idempotent tool runs for one tool call, including the first run, when a
     * non-fatal output guardrail failure rejects its result. The tool runs again with the same call, and the output
     * guardrails check the new result. When the last run is still rejected, the failure message is the result the LLM
     * gets, as without retries.
     * <p>
     *     Only a tool with the hint {@link dev.langchain4j.agent.tool.ToolHint#IDEMPOTENT} runs again, for example
     *     {@code @Tool(hints = ToolHint.IDEMPOTENT)}; a {@link dev.langchain4j.agent.tool.ToolHint#READ_ONLY} tool is
     *     idempotent too. A fatal failure, a rewrite and a failure of an input guardrail (the tool did not run) are
     *     never retried.
     * </p>
     * A value of {@code 1} or less disables retries. The default is {@link #MAX_ATTEMPTS_DEFAULT}.
     * <p>
     *     This is a default method, so implementations written before it was added keep working: they return
     *     {@link #MAX_ATTEMPTS_DEFAULT} and never retry.
     * </p>
     *
     * @return the maximum number of runs of an idempotent tool for one call, including the first one
     */
    default int maxAttempts() {
        return MAX_ATTEMPTS_DEFAULT;
    }

    /**
     * Gets a builder instance for building {@link ToolOutputGuardrailsConfig} instances: the builder of the first
     * {@link ToolOutputGuardrailsConfigBuilderFactory} that {@link ServiceLoader} finds, looked up
     * once, or the default one.
     * @return A {@link ToolOutputGuardrailsConfigBuilder} for building {@link ToolOutputGuardrailsConfig} instances.
     */
    static ToolOutputGuardrailsConfigBuilder builder() {
        return ToolGuardrailsConfigBuilderFactories.OUTPUT
                .map(ToolOutputGuardrailsConfigBuilderFactory::get)
                .orElseGet(DefaultToolOutputGuardrailsConfig::builder);
    }

    /**
     * Builder for {@link ToolOutputGuardrailsConfig} instances.
     * <p>
     *     This is needed so other frameworks (like Quarkus and Spring) can extend the configuration mechanism with their own
     *     implementations while also adhering to the interfaces and specs defined here.
     * </p>
     *
     * @since 1.25.0
     */
    @Experimental
    interface ToolOutputGuardrailsConfigBuilder extends GuardrailsConfigBuilder<ToolOutputGuardrailsConfig> {
        /**
         * Sets the maximum number of times an idempotent tool runs for one tool call, including the first run.
         * <p>
         *     The default implementation uses {@link ToolOutputGuardrailsConfig#MAX_ATTEMPTS_DEFAULT} if not set.
         * </p>
         * @param maxAttempts The maximum number of runs, including the first one
         * @return This builder
         * @throws UnsupportedOperationException if this builder does not support it; the default method throws, so
         *         builders written before this method was added keep compiling
         * @see ToolOutputGuardrailsConfig#maxAttempts()
         */
        default ToolOutputGuardrailsConfigBuilder maxAttempts(int maxAttempts) {
            throw new UnsupportedOperationException(
                    "This ToolOutputGuardrailsConfigBuilder does not support maxAttempts");
        }
    }
}
