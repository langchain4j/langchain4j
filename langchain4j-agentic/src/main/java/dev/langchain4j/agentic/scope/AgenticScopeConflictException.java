package dev.langchain4j.agentic.scope;

import dev.langchain4j.exception.LangChain4jException;

/**
 * Thrown when the {@link AgenticScopeStore} refuses to save an {@link AgenticScope} because the copy it holds is not
 * the one this instance loaded or last saved: another instance of the application saved the same scope in the
 * meantime, for example while resuming the same call. The call that failed to save the scope stops, and the other
 * instance goes on with it.
 */
public class AgenticScopeConflictException extends LangChain4jException {

    private final AgenticScopeKey key;
    private final long expectedVersion;

    public AgenticScopeConflictException(AgenticScopeKey key, long expectedVersion) {
        super("AgenticScope '" + key.memoryId() + "' of agent '" + key.agentId()
                + "' was not saved: the store no longer holds version " + expectedVersion
                + ", so another instance saved it in the meantime");
        this.key = key;
        this.expectedVersion = expectedVersion;
    }

    public AgenticScopeKey key() {
        return key;
    }

    public long expectedVersion() {
        return expectedVersion;
    }
}
