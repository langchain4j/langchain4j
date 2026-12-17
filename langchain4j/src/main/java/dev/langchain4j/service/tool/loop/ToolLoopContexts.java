package dev.langchain4j.service.tool.loop;

import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;

import dev.langchain4j.Internal;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.service.tool.ToolServiceContext;
import dev.langchain4j.service.tool.search.ToolSearchService;
import java.util.List;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/**
 * Bridges the deprecated {@code ToolService} methods and the runner. Reprompts use the tools from
 * the start of the run. Immediate returns use the tools from the last round.
 *
 * @since 1.26.0
 */
@Internal
public final class ToolLoopContexts {
    private final InitialTools initialTools;
    private final ToolServiceContext finalContext;

    ToolLoopContexts(InitialTools initialTools, ToolServiceContext finalContext) {
        this.initialTools = initialTools;
        this.finalContext = finalContext;
    }

    /**
     * Returns the contexts of a runner result or a copy of it. A result built from scratch has none.
     *
     * @since 1.26.0
     */
    public static Optional<ToolLoopContexts> of(ToolLoopResult result) {
        return (result instanceof RunnerResult runnerResult) ? runnerResult.toolLoopContexts() : Optional.empty();
    }

    InitialTools initialTools() {
        return initialTools;
    }

    /**
     * Returns the context of the last round for the legacy {@code ToolServiceResult}.
     *
     * @since 1.26.0
     */
    public ToolServiceContext finalContext() {
        return finalContext;
    }

    /**
     * Supplies the context already prepared for a first response or approval resume.
     * Its search executors, guardrail keys and first dynamic provider results belong to round one.
     *
     * @since 1.26.0
     */
    public static ToolLoopRequest.Builder withPreparedTools(
            ToolLoopRequest.Builder builder, ToolServiceContext context, @Nullable ToolSearchService search) {
        builder.preparedTools = new InitialTools(ensureNotNull(context, "context"), Optional.ofNullable(search));
        return builder;
    }

    /**
     * Supplies the unmarked reply and conversation returned by a framework's call to
     * {@code ToolService.startResume} or {@code ToolService.startResumeAsync}.
     *
     * @since 1.26.0
     */
    public static ToolLoopRequest.Builder withClaimedSuspension(
            ToolLoopRequest.Builder builder, AiMessage reply, List<ChatMessage> messages) {
        builder.claimedSuspension =
                new UnmarkedSuspension(ensureNotNull(reply, "reply"), List.copyOf(ensureNotNull(messages, "messages")));
        return builder;
    }

    /**
     * Copies a request without the prepared tools or claimed suspension so a reprompt can reuse the runner result.
     *
     * @since 1.26.0
     */
    public static ToolLoopRequest.Builder withoutBridgeInputs(ToolLoopRequest request) {
        var builder = request.toBuilder();
        builder.preparedTools = null;
        builder.claimedSuspension = null;
        return builder;
    }
}

record UnmarkedSuspension(AiMessage reply, List<ChatMessage> messages) {}
