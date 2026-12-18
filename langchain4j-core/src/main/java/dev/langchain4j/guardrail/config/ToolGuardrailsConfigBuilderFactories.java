package dev.langchain4j.guardrail.config;

import dev.langchain4j.spi.guardrail.config.ToolInputGuardrailsConfigBuilderFactory;
import dev.langchain4j.spi.guardrail.config.ToolOutputGuardrailsConfigBuilderFactory;
import java.util.Optional;
import java.util.ServiceLoader;

/**
 * The builder factories of the tool guardrail configurations, looked up once: the executor builders create a
 * configuration whenever a tool is bound, which is once per invocation for the tools of a {@code ToolProvider}.
 */
final class ToolGuardrailsConfigBuilderFactories {

    static final Optional<ToolInputGuardrailsConfigBuilderFactory> INPUT =
            ServiceLoader.load(ToolInputGuardrailsConfigBuilderFactory.class).findFirst();

    static final Optional<ToolOutputGuardrailsConfigBuilderFactory> OUTPUT =
            ServiceLoader.load(ToolOutputGuardrailsConfigBuilderFactory.class).findFirst();

    private ToolGuardrailsConfigBuilderFactories() {}
}
