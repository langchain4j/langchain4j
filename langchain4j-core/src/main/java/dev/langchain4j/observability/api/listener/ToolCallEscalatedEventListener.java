package dev.langchain4j.observability.api.listener;

import dev.langchain4j.Experimental;
import dev.langchain4j.observability.api.event.ToolCallEscalatedEvent;

/**
 * A listener for {@link ToolCallEscalatedEvent}, which represents an event that occurs when a tool call the LLM made
 * is escalated: a tool call policy requires approval for it, or an automatic tool call approver escalates it to have a
 * person decide.
 * This interface extends {@link AiServiceListener}, specializing it for handling tool-call escalations.
 * <p>
 * These events may occur multiple times within a single invocation.
 *
 * @since 1.25.0
 */
@FunctionalInterface
@Experimental
public interface ToolCallEscalatedEventListener extends AiServiceListener<ToolCallEscalatedEvent> {
    @Override
    default Class<ToolCallEscalatedEvent> getEventClass() {
        return ToolCallEscalatedEvent.class;
    }
}
