package dev.langchain4j.observability.event;

import static dev.langchain4j.internal.Utils.copy;
import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;

import dev.langchain4j.Experimental;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.observability.api.event.ToolCallEscalatedEvent;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * Default implementation of {@link ToolCallEscalatedEvent}.
 *
 * @since 1.25.0
 */
@Experimental
public class DefaultToolCallEscalatedEvent extends AbstractAiServiceEvent implements ToolCallEscalatedEvent {

    private final ToolExecutionRequest toolExecutionRequest;
    private final EscalatedBy escalatedBy;
    private final @Nullable String approvalRequiredReason;
    private final Map<String, Object> attributes;

    public DefaultToolCallEscalatedEvent(ToolCallEscalatedEventBuilder builder) {
        super(builder);
        this.toolExecutionRequest = ensureNotNull(builder.toolExecutionRequest(), "toolExecutionRequest");
        this.escalatedBy = ensureNotNull(builder.escalatedBy(), "escalatedBy");
        this.approvalRequiredReason = builder.approvalRequiredReason();
        this.attributes = copy(builder.attributes());
    }

    @Override
    public ToolExecutionRequest toolExecutionRequest() {
        return toolExecutionRequest;
    }

    @Override
    public EscalatedBy escalatedBy() {
        return escalatedBy;
    }

    @Override
    public @Nullable String approvalRequiredReason() {
        return approvalRequiredReason;
    }

    @Override
    public Map<String, Object> attributes() {
        return attributes;
    }
}
