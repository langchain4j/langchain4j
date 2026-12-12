package dev.langchain4j.observability.event;

import static dev.langchain4j.internal.Utils.copy;
import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;

import dev.langchain4j.Experimental;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.observability.api.event.ToolCallDecidedEvent;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * Default implementation of {@link ToolCallDecidedEvent}.
 *
 * @since 1.25.0
 */
@Experimental
public class DefaultToolCallDecidedEvent extends AbstractAiServiceEvent implements ToolCallDecidedEvent {

    private final ToolExecutionRequest toolExecutionRequest;
    private final Outcome outcome;
    private final @Nullable String toolResultText;
    private final @Nullable String approvalRequiredReason;
    private final DecidedBy decidedBy;
    private final Map<String, Object> attributes;

    public DefaultToolCallDecidedEvent(ToolCallDecidedEventBuilder builder) {
        super(builder);
        this.toolExecutionRequest = ensureNotNull(builder.toolExecutionRequest(), "toolExecutionRequest");
        this.outcome = ensureNotNull(builder.outcome(), "outcome");
        this.toolResultText = builder.toolResultText();
        this.approvalRequiredReason = builder.approvalRequiredReason();
        this.decidedBy = ensureNotNull(builder.decidedBy(), "decidedBy");
        this.attributes = copy(builder.attributes());
    }

    @Override
    public ToolExecutionRequest toolExecutionRequest() {
        return toolExecutionRequest;
    }

    @Override
    public Outcome outcome() {
        return outcome;
    }

    @Override
    public @Nullable String toolResultText() {
        return toolResultText;
    }

    @Override
    public @Nullable String approvalRequiredReason() {
        return approvalRequiredReason;
    }

    @Override
    public DecidedBy decidedBy() {
        return decidedBy;
    }

    @Override
    public Map<String, Object> attributes() {
        return attributes;
    }
}
