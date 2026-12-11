package dev.langchain4j.agentic.internal;

import dev.langchain4j.Internal;
import dev.langchain4j.invocation.LangChain4jManaged;

/**
 * Tells that the tools an agent executes during one of its invocations take part in the cross-agent compensation of
 * the agentic system. The invoker of the agent puts it in the {@link LangChain4jManaged} parameters of the invocation
 * when the workflow invoking the agent compensates on error.
 * <p>
 * This is decided for each invocation, and not once for the agent, because an agent can be a subagent of several
 * workflows, of which only some compensate on error.
 */
@Internal
public enum CrossAgentCompensation implements LangChain4jManaged {
    ENABLED
}
