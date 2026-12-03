package dev.langchain4j.guardrail.config;

import dev.langchain4j.Experimental;
import dev.langchain4j.spi.guardrail.config.ToolOutputGuardrailsConfigBuilderFactory;
import java.util.ServiceLoader;

/**
 * Configuration specifically for tool output guardrails.
 * <p>
 *     Unlike {@link OutputGuardrailsConfig}, it has no maximum number of retries, because tool guardrails are not
 *     retried. {@link #stopOnFirstFailure()} is the opt-in that stops the chain at the first non-fatal failure;
 *     it is off by default.
 *     Frameworks that extend this library (like Quarkus or Spring) may provide their own implementations of this configuration.
 * </p>
 *
 * @since 1.25.0
 */
@Experimental
public interface ToolOutputGuardrailsConfig extends GuardrailsConfig {

    /**
     * Whether the chain stops at the first non-fatal failure, instead of running the remaining guardrails
     * and aggregating their failures. Disabled by default: like AI service guardrails, the chain keeps
     * running so that later (possibly paid) guardrails still run and all failures reach the LLM.
     * Enable this to skip the rest of the chain once a result is already rejected. A fatal failure always
     * stops the chain, whether this setting is on or off.
     *
     * @return {@code true} if the chain stops at the first non-fatal failure
     */
    default boolean stopOnFirstFailure() {
        return false;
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
         * Sets whether the chain stops at the first non-fatal failure. Disabled by default.
         *
         * @param stopOnFirstFailure {@code true} to stop the chain at the first non-fatal failure
         * @return this builder
         * @see ToolOutputGuardrailsConfig#stopOnFirstFailure()
         */
        ToolOutputGuardrailsConfigBuilder stopOnFirstFailure(boolean stopOnFirstFailure);
    }
}
