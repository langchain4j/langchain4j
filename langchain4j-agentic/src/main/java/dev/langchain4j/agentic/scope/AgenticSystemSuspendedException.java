package dev.langchain4j.agentic.scope;

/**
 * Thrown when a persistent agentic system suspends because it contains unresolved
 * {@link dev.langchain4j.agentic.internal.SuspendedResponse} entries (typically
 * from a HumanInTheLoop agent). The system's state has been checkpointed
 * and the calling thread is released.
 * <p>
 * It is also thrown by the {@code readState} methods of {@link AgenticScope} when the key holds such a response
 * that is still to be completed, instead of blocking until the answer is there, also when they are called outside
 * of a call of the agentic system. {@link AgenticScope#pendingResponseIds()} tells it without an exception. Inside
 * the agentic system, this is what suspends it when an agent or a condition reads that response: code that reads
 * the scope there, like an agent action or a condition, lets this exception propagate instead of catching it.
 * <p>
 * To resume the agentic system:
 * <ol>
 *   <li>Provide the human response via {@link AgenticScope#completePendingResponse(String, Object)}, which also
 *       saves a persistent scope to its store, or {@link AgenticScope#writeState(String, Object)}</li>
 *   <li>Re-invoke the agent method with the same memory ID</li>
 * </ol>
 */
public class AgenticSystemSuspendedException extends RuntimeException {

    private final AgenticScope scope;
    private final boolean thrownByRead;

    public AgenticSystemSuspendedException(AgenticScope scope) {
        this(scope, false);
    }

    AgenticSystemSuspendedException(AgenticScope scope, boolean thrownByRead) {
        super("Agentic system suspended: awaiting responses for " + scope.pendingResponseIds(),
                null, false, false);
        this.scope = scope;
        this.thrownByRead = thrownByRead;
    }

    public AgenticScope scope() {
        return scope;
    }

    /**
     * @return whether a {@code readState} method of the scope threw this exception, so that the agent it interrupted
     *         did not do its work and has to be invoked again once the response is completed, unlike an agent that
     *         suspends the agentic system itself, with a response of its own
     */
    boolean thrownByRead() {
        return thrownByRead;
    }
}
