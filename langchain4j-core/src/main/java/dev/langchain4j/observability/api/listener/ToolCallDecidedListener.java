package dev.langchain4j.observability.api.listener;

import dev.langchain4j.Experimental;
import dev.langchain4j.observability.api.event.ToolCallDecidedEvent;

/**
 * A listener for {@link ToolCallDecidedEvent}, which represents an event that occurs when it is decided whether a
 * tool call the LLM made may run: by a tool call policy, by an automatic tool call approver, or by your application
 * when it approves or rejects a call.
 * This interface extends {@link AiServiceListener}, specializing it for handling tool-call decisions.
 * <p>
 * These events may occur multiple times within a single invocation.
 *
 * @since 1.25.0
 */
@FunctionalInterface
@Experimental
public interface ToolCallDecidedEventListener extends AiServiceListener<ToolCallDecidedEvent> {
    @Override
    default Class<ToolCallDecidedEvent> getEventClass() {
        return ToolCallDecidedEvent.class;
    }
}
