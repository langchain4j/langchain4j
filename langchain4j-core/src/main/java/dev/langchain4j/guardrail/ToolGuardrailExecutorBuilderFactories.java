package dev.langchain4j.guardrail;

import dev.langchain4j.spi.guardrail.ToolInputGuardrailExecutorBuilderFactory;
import dev.langchain4j.spi.guardrail.ToolOutputGuardrailExecutorBuilderFactory;
import java.util.Optional;
import java.util.ServiceLoader;

/**
 * The builder factories of the tool guardrail executors, looked up once: executors are built whenever a tool is bound,
 * which is once per invocation for the tools of a {@code ToolProvider}.
 */
final class ToolGuardrailExecutorBuilderFactories {

    static final Optional<ToolInputGuardrailExecutorBuilderFactory> INPUT =
            ServiceLoader.load(ToolInputGuardrailExecutorBuilderFactory.class).findFirst();

    static final Optional<ToolOutputGuardrailExecutorBuilderFactory> OUTPUT =
            ServiceLoader.load(ToolOutputGuardrailExecutorBuilderFactory.class).findFirst();

    private ToolGuardrailExecutorBuilderFactories() {}
}
