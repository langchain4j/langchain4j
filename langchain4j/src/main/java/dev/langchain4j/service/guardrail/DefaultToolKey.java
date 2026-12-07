package dev.langchain4j.service.guardrail;

import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;

import dev.langchain4j.agent.tool.ToolHint;
import dev.langchain4j.agent.tool.ToolSource;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.guardrail.ToolInputGuardrailExecutor;
import dev.langchain4j.guardrail.ToolOutputGuardrailExecutor;
import java.util.Optional;
import java.util.Set;

record DefaultToolKey(
        DefaultToolGuardrailService owner,
        ToolSpecification toolSpecification,
        ToolSource toolSource,
        Set<ToolHint> toolHints,
        Optional<ToolInputGuardrailExecutor> inputExecutor,
        Optional<ToolOutputGuardrailExecutor> outputExecutor)
        implements ToolGuardrailService.ToolKey {

    DefaultToolKey {
        ensureNotNull(owner, "owner");
        ensureNotNull(toolSpecification, "toolSpecification");
        ensureNotNull(toolSource, "toolSource");
        toolHints = Set.copyOf(ensureNotNull(toolHints, "toolHints"));
        ensureNotNull(inputExecutor, "inputExecutor");
        ensureNotNull(outputExecutor, "outputExecutor");
    }

    boolean isOwnedBy(DefaultToolGuardrailService service) {
        return this.owner == service;
    }

    @Override
    public String toString() {
        return "DefaultToolKey{toolName=%s, toolSource=%s, hasInputGuardrails=%s, hasOutputGuardrails=%s}"
                .formatted(toolName(), toolSource, inputExecutor.isPresent(), outputExecutor.isPresent());
    }
}
