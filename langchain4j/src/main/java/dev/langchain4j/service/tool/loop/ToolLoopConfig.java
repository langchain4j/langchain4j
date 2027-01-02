package dev.langchain4j.service.tool.loop;

import static dev.langchain4j.internal.ValidationUtils.ensureNotNegative;
import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;
import static dev.langchain4j.internal.ValidationUtils.ensureNotNullAndNoNullElements;

import dev.langchain4j.Experimental;
import dev.langchain4j.observability.api.AiServiceListenerRegistrar;
import dev.langchain4j.service.guardrail.ToolGuardrailService;
import dev.langchain4j.service.tool.HallucinatedToolNameStrategy;
import dev.langchain4j.service.tool.ToolArgumentsErrorHandler;
import dev.langchain4j.service.tool.ToolExecutionErrorHandler;
import dev.langchain4j.service.tool.policy.ToolCallApprover;
import dev.langchain4j.service.tool.policy.ToolCallPolicy;
import dev.langchain4j.service.tool.search.ToolSearchStrategy;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Executor;
import org.jspecify.annotations.Nullable;

/**
 * Immutable settings shared by the invocations of one AI Service. Build once and pass to
 * {@link ToolLoopRequest#builder}. Callbacks, providers and other shared collaborators
 * must support concurrent invocations.
 *
 * @since 1.27.0
 */
@Experimental
public sealed interface ToolLoopConfig permits DefaultToolLoopConfig {

    /**
     * Returns the maximum number of responses requesting tools per run (default 100).
     *
     * @since 1.27.0
     */
    int maxToolCallingRoundTrips();

    /**
     * Returns the transformer applied to each prepared request with the memory ID.
     *
     * @since 1.27.0
     */
    ChatRequestTransformer chatRequestTransformer();

    /**
     * Returns the strategy for discovering tools on demand.
     *
     * @since 1.27.0
     */
    Optional<ToolSearchStrategy> toolSearchStrategy();

    /**
     * Returns the additional gatekeepers in registration order, after the built-in checks.
     *
     * @since 1.27.0
     */
    List<ToolRoundGatekeeper> gatekeepers();

    /**
     * Returns the explicit override for the profile's argument error handler.
     *
     * @since 1.27.0
     */
    Optional<ToolArgumentsErrorHandler> argumentsErrorHandler();

    /**
     * Returns the explicit override for the profile's execution error handler.
     *
     * @since 1.27.0
     */
    Optional<ToolExecutionErrorHandler> executionErrorHandler();

    /**
     * Returns the handler for unknown tool names, which throws by default.
     *
     * @since 1.27.0
     */
    UnknownToolHandler unknownToolHandler();

    /**
     * Returns whether to attempt compensation on tool errors or cancellation.
     * Tool errors include failed policy or approver decisions and tool guardrail failures.
     * A gatekeeper rejection or a failed model call leaves earlier rounds and eager calls in place.
     *
     * @since 1.27.0
     */
    boolean compensateOnToolErrors();

    /**
     * Returns the optional executor for concurrent tool calls.
     *
     * @since 1.27.0
     */
    Optional<Executor> toolExecutor();

    /**
     * Returns the tool execution observer shared by all invocations of this service.
     *
     * @since 1.27.0
     */
    ToolExecutionObserver toolExecutionObserver();

    /**
     * Returns the policy for deciding tool calls.
     *
     * @since 1.27.0
     */
    Optional<ToolCallPolicy> toolCallPolicy();

    /**
     * Returns the approver for pending calls.
     *
     * @since 1.27.0
     */
    Optional<ToolCallApprover> toolCallApprover();

    /**
     * Returns whether the service explicitly enables tool approval. This is the flag as it was set, which does not
     * count a policy or an approver. Use {@link #isToolApprovalEnabled()} to find out whether a run can suspend.
     *
     * @since 1.27.0
     */
    boolean hasExplicitToolApproval();

    /**
     * Returns whether this service can suspend, including through a policy or an approver.
     * It does not count tools that require approval, which only the tool service knows: for a service that has
     * such tools, enable approval explicitly.
     *
     * @since 1.27.0
     */
    default boolean isToolApprovalEnabled() {
        return hasExplicitToolApproval()
                || toolCallApprover().isPresent()
                || toolCallPolicy().map(ToolCallPolicy::canRequireApproval).orElse(false);
    }

    /**
     * Returns the registrar for AI Service events.
     *
     * @since 1.27.0
     */
    AiServiceListenerRegistrar eventListenerRegistrar();

    /**
     * Returns the service that runs tool guardrails. When empty, no tool guardrails run, and a run fails
     * if a tool has guardrails set on its {@link dev.langchain4j.service.tool.AiServiceTool}.
     *
     * @since 1.27.0
     */
    Optional<ToolGuardrailService> toolGuardrailService();

    /**
     * Creates a builder for a new {@link ToolLoopConfig}.
     *
     * @since 1.27.0
     */
    static Builder builder() {
        return new Builder();
    }

    /**
     * Creates an independent builder initialized with these values.
     *
     * @since 1.27.0
     */
    default Builder toBuilder() {
        return new Builder(this);
    }

    /**
     * Builds a {@link ToolLoopConfig}.
     *
     * @since 1.27.0
     */
    @Experimental
    final class Builder {

        static final ToolExecutionObserver NO_OP_OBSERVER = new ToolExecutionObserver() {};

        int maxToolCallingRoundTrips = 100;
        ChatRequestTransformer chatRequestTransformer = (request, memoryId) -> request;
        ToolSearchStrategy toolSearchStrategy;
        List<ToolRoundGatekeeper> gatekeepers = List.of();
        ToolArgumentsErrorHandler argumentsErrorHandler;
        ToolExecutionErrorHandler executionErrorHandler;
        UnknownToolHandler unknownToolHandler = UnknownToolHandler.from(HallucinatedToolNameStrategy.THROW_EXCEPTION);
        boolean compensateOnToolErrors;
        Executor toolExecutor;
        ToolExecutionObserver toolExecutionObserver = NO_OP_OBSERVER;
        ToolCallPolicy toolCallPolicy;
        ToolCallApprover toolCallApprover;
        boolean toolApprovalEnabled;
        AiServiceListenerRegistrar eventListenerRegistrar;
        ToolGuardrailService toolGuardrailService;

        private Builder() {
            // Only a new builder needs a registrar. A copy takes the one of its source, and creating another
            // would load the registrar providers and register the observability listeners on it for nothing.
            this.eventListenerRegistrar = AiServiceListenerRegistrar.newInstance();
        }

        private Builder(ToolLoopConfig source) {
            this.maxToolCallingRoundTrips = source.maxToolCallingRoundTrips();
            this.chatRequestTransformer = source.chatRequestTransformer();
            this.toolSearchStrategy = source.toolSearchStrategy().orElse(null);
            this.gatekeepers = source.gatekeepers();
            this.argumentsErrorHandler = source.argumentsErrorHandler().orElse(null);
            this.executionErrorHandler = source.executionErrorHandler().orElse(null);
            this.unknownToolHandler = source.unknownToolHandler();
            this.compensateOnToolErrors = source.compensateOnToolErrors();
            this.toolExecutor = source.toolExecutor().orElse(null);
            this.toolExecutionObserver = source.toolExecutionObserver();
            this.toolCallPolicy = source.toolCallPolicy().orElse(null);
            this.toolCallApprover = source.toolCallApprover().orElse(null);
            this.toolApprovalEnabled = source.hasExplicitToolApproval();
            this.eventListenerRegistrar = source.eventListenerRegistrar();
            this.toolGuardrailService = source.toolGuardrailService().orElse(null);
        }

        /**
         * Sets the nonnegative round limit. A text answer consumes no round, even at the limit.
         * Each reprompt has a fresh budget. A resumed round consumes its first round.
         *
         * @since 1.27.0
         */
        public Builder maxToolCallingRoundTrips(int maxToolCallingRoundTrips) {
            this.maxToolCallingRoundTrips = maxToolCallingRoundTrips;
            return this;
        }

        /**
         * Sets the transformer applied before each model call. By default the request goes through unchanged.
         * Use {@link ChatRequestTransformer#from} to adapt an existing AI Service transformer.
         *
         * @since 1.27.0
         */
        public Builder chatRequestTransformer(ChatRequestTransformer chatRequestTransformer) {
            this.chatRequestTransformer = chatRequestTransformer;
            return this;
        }

        /**
         * Sets the strategy for discovering tools on demand.
         *
         * @since 1.27.0
         */
        public Builder toolSearchStrategy(@Nullable ToolSearchStrategy toolSearchStrategy) {
            this.toolSearchStrategy = toolSearchStrategy;
            return this;
        }

        /**
         * Sets the additional gatekeepers in registration order, after the built-in checks.
         *
         * @since 1.27.0
         */
        public Builder gatekeepers(List<ToolRoundGatekeeper> gatekeepers) {
            this.gatekeepers = gatekeepers;
            return this;
        }

        /**
         * Sets the explicit override for the profile's argument error handler.
         *
         * @since 1.27.0
         */
        public Builder argumentsErrorHandler(@Nullable ToolArgumentsErrorHandler argumentsErrorHandler) {
            this.argumentsErrorHandler = argumentsErrorHandler;
            return this;
        }

        /**
         * Sets the explicit override for the profile's execution error handler.
         *
         * @since 1.27.0
         */
        public Builder executionErrorHandler(@Nullable ToolExecutionErrorHandler executionErrorHandler) {
            this.executionErrorHandler = executionErrorHandler;
            return this;
        }

        /**
         * Sets the handler for unknown tool names. The default is {@link HallucinatedToolNameStrategy#THROW_EXCEPTION}.
         * Use {@link UnknownToolHandler#from} to adapt an existing AI Service strategy.
         *
         * @since 1.27.0
         */
        public Builder unknownToolHandler(UnknownToolHandler unknownToolHandler) {
            this.unknownToolHandler = unknownToolHandler;
            return this;
        }

        /**
         * Enables or disables {@link ToolLoopConfig#compensateOnToolErrors() compensation on tool errors
         * or cancellation}. Disabled by default.
         *
         * @since 1.27.0
         */
        public Builder compensateOnToolErrors(boolean compensateOnToolErrors) {
            this.compensateOnToolErrors = compensateOnToolErrors;
            return this;
        }

        /**
         * Sets the optional executor for concurrent tool calls.
         *
         * @since 1.27.0
         */
        public Builder toolExecutor(@Nullable Executor toolExecutor) {
            this.toolExecutor = toolExecutor;
            return this;
        }

        /**
         * Sets the service observer, which runs before the corresponding callbacks on
         * {@link ToolLoopRequest#observer()}. The default ignores all notifications.
         *
         * @since 1.27.0
         */
        public Builder toolExecutionObserver(ToolExecutionObserver toolExecutionObserver) {
            this.toolExecutionObserver = toolExecutionObserver;
            return this;
        }

        /**
         * Sets the policy for deciding tool calls.
         *
         * @since 1.27.0
         */
        public Builder toolCallPolicy(@Nullable ToolCallPolicy toolCallPolicy) {
            this.toolCallPolicy = toolCallPolicy;
            return this;
        }

        /**
         * Sets the approver for pending calls.
         *
         * @since 1.27.0
         */
        public Builder toolCallApprover(@Nullable ToolCallApprover toolCallApprover) {
            this.toolCallApprover = toolCallApprover;
            return this;
        }

        /**
         * Declares that the service supports suspension, for example for tools requiring approval.
         * A policy that can require approval or an approver also enables suspension.
         *
         * @since 1.27.0
         */
        public Builder toolApprovalEnabled(boolean toolApprovalEnabled) {
            this.toolApprovalEnabled = toolApprovalEnabled;
            return this;
        }

        /**
         * Sets the registrar for AI Service events.
         *
         * @since 1.27.0
         */
        public Builder eventListenerRegistrar(AiServiceListenerRegistrar eventListenerRegistrar) {
            this.eventListenerRegistrar = eventListenerRegistrar;
            return this;
        }

        /**
         * Sets the service that runs tool guardrails. Without it, no tool guardrails run.
         * The run fails with an {@link IllegalStateException} if a tool from the {@link StaticToolResolver}
         * or a dynamic tool provider has guardrails set on its
         * {@link dev.langchain4j.service.tool.AiServiceTool}. When a dynamic provider adds such a tool
         * between rounds, tools from earlier rounds have already run and are not compensated.
         * Guardrails declared only by annotation are not detected and are skipped.
         *
         * @since 1.27.0
         */
        public Builder toolGuardrailService(@Nullable ToolGuardrailService toolGuardrailService) {
            this.toolGuardrailService = toolGuardrailService;
            return this;
        }

        /**
         * Validates the inputs and builds the value.
         *
         * @throws IllegalArgumentException if a required input is missing or invalid
         *
         * @since 1.27.0
         */
        public ToolLoopConfig build() {
            return new DefaultToolLoopConfig(this);
        }
    }
}

record DefaultToolLoopConfig(
        int maxToolCallingRoundTrips,
        ChatRequestTransformer chatRequestTransformer,
        Optional<ToolSearchStrategy> toolSearchStrategy,
        List<ToolRoundGatekeeper> gatekeepers,
        Optional<ToolArgumentsErrorHandler> argumentsErrorHandler,
        Optional<ToolExecutionErrorHandler> executionErrorHandler,
        UnknownToolHandler unknownToolHandler,
        boolean compensateOnToolErrors,
        Optional<Executor> toolExecutor,
        ToolExecutionObserver toolExecutionObserver,
        Optional<ToolCallPolicy> toolCallPolicy,
        Optional<ToolCallApprover> toolCallApprover,
        boolean hasExplicitToolApproval,
        AiServiceListenerRegistrar eventListenerRegistrar,
        Optional<ToolGuardrailService> toolGuardrailService)
        implements ToolLoopConfig {

    DefaultToolLoopConfig(ToolLoopConfig.Builder builder) {
        this(
                ensureNotNegative(builder.maxToolCallingRoundTrips, "maxToolCallingRoundTrips"),
                ensureNotNull(builder.chatRequestTransformer, "chatRequestTransformer"),
                Optional.ofNullable(builder.toolSearchStrategy),
                List.copyOf(ensureNotNullAndNoNullElements(builder.gatekeepers, "gatekeepers")),
                Optional.ofNullable(builder.argumentsErrorHandler),
                Optional.ofNullable(builder.executionErrorHandler),
                ensureNotNull(builder.unknownToolHandler, "unknownToolHandler"),
                builder.compensateOnToolErrors,
                Optional.ofNullable(builder.toolExecutor),
                ensureNotNull(builder.toolExecutionObserver, "toolExecutionObserver"),
                Optional.ofNullable(builder.toolCallPolicy),
                Optional.ofNullable(builder.toolCallApprover),
                builder.toolApprovalEnabled,
                ensureNotNull(builder.eventListenerRegistrar, "eventListenerRegistrar"),
                Optional.ofNullable(builder.toolGuardrailService));
    }
}
