package dev.langchain4j.agentic.observability;

import dev.langchain4j.invocation.LangChain4jManaged;
import java.util.UUID;

/**
 * Identifies one invocation of an agent and the invocation that triggered it.
 * <p>
 * The {@link AgentRequest}, {@link AgentResponse} and {@link AgentInvocationError} of an invocation carry the same
 * context. While an agent runs, its context is also available through {@link #current()} to the code it calls on
 * its own thread, like a tool run on the agent's thread, so that an agent invoked from there is recorded as a child
 * of the running one. The context is bound to that thread: on other threads, as when the tools of an AI agent are
 * executed concurrently, in the tool callbacks of a streaming agent returning a {@code TokenStream}, or during the
 * model call of a supervisor planning its next step, {@link #current()} returns {@code null} and an agentic system
 * invoked there is a root invocation. Inside the callbacks of an {@link AgentListener}, {@link #current()} returns
 * the context of the invoking workflow or pattern, if any, not the one of the agent, so listeners should use the ids
 * carried by the events.
 * <p>
 * Each invocation of an asynchronous agent keeps its id from submission to completion, while resuming a suspended
 * agentic system creates new contexts.
 *
 * @param invocationId the id of this invocation, a random UUID string; a retry or a resume is a new invocation
 *                     with a new id
 * @param parentInvocationId the id of the invocation of the workflow or pattern that triggered this one, or of the
 *                           agent running on the calling thread when a root agent is invoked on that thread, or
 *                           {@code null} for a root invocation with no enclosing invocation
 */
public record AgentInvocationContext(String invocationId, String parentInvocationId) implements LangChain4jManaged {

    /**
     * @return a new context with a fresh id and no parent
     */
    public static AgentInvocationContext root() {
        return new AgentInvocationContext(UUID.randomUUID().toString(), null);
    }

    /**
     * @param parent the context of the triggering invocation, or {@code null} if there is none
     * @return a new context with a fresh id, whose parent is the given context
     */
    public static AgentInvocationContext childOf(AgentInvocationContext parent) {
        return new AgentInvocationContext(UUID.randomUUID().toString(), parent == null ? null : parent.invocationId());
    }

    /**
     * @return the context of the agent invocation running on the current thread, or {@code null} if there is none
     */
    public static AgentInvocationContext current() {
        return LangChain4jManaged.current(AgentInvocationContext.class);
    }

    /**
     * @return a new context whose parent is the one of the agent invocation running on the current thread, if any
     */
    public static AgentInvocationContext childOfCurrent() {
        return childOf(current());
    }
}
