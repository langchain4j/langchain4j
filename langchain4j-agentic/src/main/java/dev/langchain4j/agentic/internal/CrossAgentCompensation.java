package dev.langchain4j.agentic.internal;

import dev.langchain4j.Internal;
import dev.langchain4j.invocation.LangChain4jManaged;

/**
 * Tells that the tools an agent executes during one of its invocations take part in the cross-agent compensation of
 * the agentic system. The invoker of the agent puts it in the {@link LangChain4jManaged} parameters of the invocation
 * when the invocation of the workflow that invokes the agent compensates on error: the workflow is configured to, or
 * it is itself invoked by an invocation that has this marker. So the decision of the outermost workflow that
 * compensates goes down the calls of an invocation, through the workflows nested in it.
 * <p>
 * This is decided for each invocation, and not once for the agent, because an agent or a workflow can be a subagent of
 * several workflows, of which only some compensate on error, and it only knows the last one that got it.
 */
@Internal
public enum CrossAgentCompensation implements LangChain4jManaged {
    ENABLED
}
