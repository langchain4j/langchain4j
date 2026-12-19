package dev.langchain4j.service.tool.loop;

import static dev.langchain4j.internal.ValidationUtils.ensureNotEmpty;
import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;
import static dev.langchain4j.internal.ValidationUtils.ensureNotNullAndNoNullElements;
import static dev.langchain4j.internal.ValidationUtils.ensureTrue;

import dev.langchain4j.Experimental;
import dev.langchain4j.agent.tool.ReturnBehavior;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.output.TokenUsage;
import dev.langchain4j.service.guardrail.ToolGuardrailService;
import dev.langchain4j.service.tool.ToolExecution;
import dev.langchain4j.service.tool.ToolServiceContext;
import dev.langchain4j.service.tool.policy.ToolApprovalRequest;
import dev.langchain4j.service.tool.search.ToolSearchService;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;

/**
 * The outcome of a tool loop. Handle {@link Completed}, {@link ReturnedImmediately} and
 * {@link Suspended} with {@code instanceof} and include a fallback for unknown endings.
 * Additional endings may be introduced in the future.
 * <p>
 * A result from the shared runner and its {@code toBuilder()} copies can supply tools to a reprompt.
 * Results built from scratch for tests or custom runners have no reusable tool state.
 *
 * @since 1.26.0
 */
@Experimental
public interface ToolLoopResult {

    /**
     * Returns the responses before the ending, excluding the final or suspended response.
     *
     * @since 1.26.0
     */
    List<ChatResponse> intermediateResponses();

    /**
     * Returns the executions across all rounds in call order.
     *
     * @since 1.26.0
     */
    List<ToolExecution> toolExecutions();

    /**
     * Returns the total reported token usage, empty if the model reported none.
     *
     * @since 1.26.0
     */
    Optional<TokenUsage> aggregateTokenUsage();

    /**
     * Returns the last request sent by the runner, empty if it made no model call.
     *
     * @since 1.26.0
     */
    Optional<ChatRequest> lastChatRequest();

    /**
     * Returns the behavior of the named tool at the end of the run, including dynamically
     * added tools. Defaults to {@link ReturnBehavior#TO_LLM}.
     *
     * @since 1.26.0
     */
    ReturnBehavior returnBehavior(String toolName);

    private static ChatResponse withAggregateTokenUsage(ChatResponse response, Optional<TokenUsage> usage) {
        var metadata =
                response.metadata().toBuilder().tokenUsage(usage.orElse(null)).build();
        return response.toBuilder().metadata(metadata).build();
    }

    /**
     * The model supplied the final answer.
     *
     * @since 1.26.0
     */
    @Experimental
    sealed interface Completed extends ToolLoopResult permits DefaultCompleted {

        /**
         * Returns the final answer with the usage of its own model call.
         *
         * @since 1.26.0
         */
        ChatResponse finalResponse();

        /**
         * Returns the conversation at the end of the run, empty when chat memory holds it.
         *
         * @since 1.26.0
         */
        List<ChatMessage> messages();

        /**
         * Returns the final answer with the aggregate token usage of the run.
         *
         * @since 1.26.0
         */
        default ChatResponse aggregateResponse() {
            return withAggregateTokenUsage(finalResponse(), aggregateTokenUsage());
        }

        /**
         * Creates a builder for this ending.
         *
         * @since 1.26.0
         */
        static Builder builder() {
            return new Builder();
        }

        /**
         * Copies the result into a builder, including any tool state supplied by the runner.
         *
         * @since 1.26.0
         */
        default Builder toBuilder() {
            return new Builder(this);
        }

        /**
         * Builds a {@link Completed} result.
         *
         * @since 1.26.0
         */
        @Experimental
        final class Builder {

            List<ChatResponse> intermediateResponses = List.of();
            List<ToolExecution> toolExecutions = List.of();
            TokenUsage aggregateTokenUsage;
            ChatRequest lastChatRequest;
            Map<String, ReturnBehavior> returnBehaviors = Map.of();

            @Nullable
            ToolLoopContexts toolLoopContexts;

            ChatResponse finalResponse;
            List<ChatMessage> messages = List.of();

            private Builder() {}

            private Builder(Completed source) {
                this.intermediateResponses = source.intermediateResponses();
                this.toolExecutions = source.toolExecutions();
                this.aggregateTokenUsage =
                        ((RunnerResult) source).explicitAggregateTokenUsage().orElse(null);
                this.lastChatRequest = source.lastChatRequest().orElse(null);
                this.returnBehaviors = ((RunnerResult) source).returnBehaviors();
                this.toolLoopContexts = ToolLoopContexts.of(source).orElse(null);
                this.finalResponse = source.finalResponse();
                this.messages = source.messages();
            }

            /**
             * Sets the responses before the response that ended the run.
             *
             * @since 1.26.0
             */
            public Builder intermediateResponses(List<ChatResponse> intermediateResponses) {
                this.intermediateResponses = intermediateResponses;
                return this;
            }

            /**
             * Sets the executions across all rounds in call order.
             *
             * @since 1.26.0
             */
            public Builder toolExecutions(List<ToolExecution> toolExecutions) {
                this.toolExecutions = toolExecutions;
                return this;
            }

            /**
             * Sets the total token usage. By default the builder sums the reported usage of the responses.
             * A builder that copies a result sets it only if the result's value was set here. Otherwise it sums
             * the usage of the responses it ends up with.
             *
             * @since 1.26.0
             */
            public Builder aggregateTokenUsage(@Nullable TokenUsage aggregateTokenUsage) {
                this.aggregateTokenUsage = aggregateTokenUsage;
                return this;
            }

            /**
             * Sets the last request made by the runner, if any.
             *
             * @since 1.26.0
             */
            public Builder lastChatRequest(@Nullable ChatRequest lastChatRequest) {
                this.lastChatRequest = lastChatRequest;
                return this;
            }

            /**
             * Sets the return behaviors by tool name at the end of the run.
             *
             * @since 1.26.0
             */
            public Builder returnBehaviors(Map<String, ReturnBehavior> returnBehaviors) {
                this.returnBehaviors = returnBehaviors;
                return this;
            }

            /**
             * Sets the final answer with the usage of its own model call.
             *
             * @since 1.26.0
             */
            public Builder finalResponse(ChatResponse finalResponse) {
                this.finalResponse = finalResponse;
                return this;
            }

            /**
             * Sets the conversation at the end of the run, empty when chat memory holds it.
             *
             * @since 1.26.0
             */
            public Builder messages(List<ChatMessage> messages) {
                this.messages = messages;
                return this;
            }

            /**
             * Validates the required fields and creates the result. A builder from {@code toBuilder()}
             * preserves the runner's tool state, if present. A fresh builder has none.
             *
             * @throws IllegalArgumentException if a required input is missing or invalid
             *
             * @since 1.26.0
             */
            public Completed build() {
                return new DefaultCompleted(this, Optional.ofNullable(toolLoopContexts));
            }

            Completed build(ToolLoopContexts contexts) {
                return new DefaultCompleted(this, Optional.of(contexts));
            }
        }
    }

    /**
     * Tool results can be returned directly without another model call.
     *
     * @since 1.26.0
     */
    @Experimental
    sealed interface ReturnedImmediately extends ToolLoopResult permits DefaultReturnedImmediately {

        /**
         * Returns the response that requested the tools whose results are returned.
         *
         * @since 1.26.0
         */
        ChatResponse finalResponse();

        /**
         * Returns the executions of the round that triggered immediate return.
         *
         * @since 1.26.0
         */
        List<ToolExecution> lastRoundToolExecutions();

        /**
         * Returns the response that requested the last round of tools with the aggregate token usage of the run.
         *
         * @since 1.26.0
         */
        default ChatResponse aggregateResponse() {
            return withAggregateTokenUsage(finalResponse(), aggregateTokenUsage());
        }

        /**
         * Creates a builder for this ending.
         *
         * @since 1.26.0
         */
        static Builder builder() {
            return new Builder();
        }

        /**
         * Copies the result into a builder, including any tool state supplied by the runner.
         *
         * @since 1.26.0
         */
        default Builder toBuilder() {
            return new Builder(this);
        }

        /**
         * Builds a {@link ReturnedImmediately} result.
         *
         * @since 1.26.0
         */
        @Experimental
        final class Builder {

            List<ChatResponse> intermediateResponses = List.of();
            List<ToolExecution> toolExecutions = List.of();
            TokenUsage aggregateTokenUsage;
            ChatRequest lastChatRequest;
            Map<String, ReturnBehavior> returnBehaviors = Map.of();

            @Nullable
            ToolLoopContexts toolLoopContexts;

            ChatResponse finalResponse;
            List<ToolExecution> lastRoundToolExecutions;

            private Builder() {}

            private Builder(ReturnedImmediately source) {
                this.intermediateResponses = source.intermediateResponses();
                this.toolExecutions = source.toolExecutions();
                this.aggregateTokenUsage =
                        ((RunnerResult) source).explicitAggregateTokenUsage().orElse(null);
                this.lastChatRequest = source.lastChatRequest().orElse(null);
                this.returnBehaviors = ((RunnerResult) source).returnBehaviors();
                this.toolLoopContexts = ToolLoopContexts.of(source).orElse(null);
                this.finalResponse = source.finalResponse();
                this.lastRoundToolExecutions = source.lastRoundToolExecutions();
            }

            /**
             * Sets the responses before the response that ended the run.
             *
             * @since 1.26.0
             */
            public Builder intermediateResponses(List<ChatResponse> intermediateResponses) {
                this.intermediateResponses = intermediateResponses;
                return this;
            }

            /**
             * Sets the executions across all rounds in call order.
             *
             * @since 1.26.0
             */
            public Builder toolExecutions(List<ToolExecution> toolExecutions) {
                this.toolExecutions = toolExecutions;
                return this;
            }

            /**
             * Sets the total token usage. By default the builder sums the reported usage of the responses.
             * A builder that copies a result sets it only if the result's value was set here. Otherwise it sums
             * the usage of the responses it ends up with.
             *
             * @since 1.26.0
             */
            public Builder aggregateTokenUsage(@Nullable TokenUsage aggregateTokenUsage) {
                this.aggregateTokenUsage = aggregateTokenUsage;
                return this;
            }

            /**
             * Sets the last request made by the runner, if any.
             *
             * @since 1.26.0
             */
            public Builder lastChatRequest(@Nullable ChatRequest lastChatRequest) {
                this.lastChatRequest = lastChatRequest;
                return this;
            }

            /**
             * Sets the return behaviors by tool name at the end of the run.
             *
             * @since 1.26.0
             */
            public Builder returnBehaviors(Map<String, ReturnBehavior> returnBehaviors) {
                this.returnBehaviors = returnBehaviors;
                return this;
            }

            /**
             * Sets the response that requested the tools whose results are returned.
             *
             * @since 1.26.0
             */
            public Builder finalResponse(ChatResponse finalResponse) {
                this.finalResponse = finalResponse;
                return this;
            }

            /**
             * Sets the executions of the round that triggered immediate return.
             *
             * @since 1.26.0
             */
            public Builder lastRoundToolExecutions(List<ToolExecution> lastRoundToolExecutions) {
                this.lastRoundToolExecutions = lastRoundToolExecutions;
                return this;
            }

            /**
             * Validates the required fields and creates the result. A builder from {@code toBuilder()}
             * preserves the runner's tool state, if present. A fresh builder has none.
             *
             * @throws IllegalArgumentException if a required input is missing or invalid
             *
             * @since 1.26.0
             */
            public ReturnedImmediately build() {
                return new DefaultReturnedImmediately(this, Optional.ofNullable(toolLoopContexts));
            }

            ReturnedImmediately build(ToolLoopContexts contexts) {
                return new DefaultReturnedImmediately(this, Optional.of(contexts));
            }
        }
    }

    /**
     * The invocation awaits approval. No tool in the suspended round has run.
     *
     * @since 1.26.0
     */
    @Experimental
    sealed interface Suspended extends ToolLoopResult permits DefaultSuspended {

        /**
         * Returns the model response containing the suspended calls.
         *
         * @since 1.26.0
         */
        ChatResponse suspendedResponse();

        /**
         * Returns the approval request for this round.
         *
         * @since 1.26.0
         */
        ToolApprovalRequest toolApprovalRequest();

        /**
         * Returns the conversation at the end of the run, empty when chat memory holds it.
         *
         * @since 1.26.0
         */
        List<ChatMessage> messages();

        /**
         * Creates a builder for this ending.
         *
         * @since 1.26.0
         */
        static Builder builder() {
            return new Builder();
        }

        /**
         * Copies the result into a builder, including any tool state supplied by the runner.
         *
         * @since 1.26.0
         */
        default Builder toBuilder() {
            return new Builder(this);
        }

        /**
         * Builds a {@link Suspended} result.
         *
         * @since 1.26.0
         */
        @Experimental
        final class Builder {

            List<ChatResponse> intermediateResponses = List.of();
            List<ToolExecution> toolExecutions = List.of();
            TokenUsage aggregateTokenUsage;
            ChatRequest lastChatRequest;
            Map<String, ReturnBehavior> returnBehaviors = Map.of();

            @Nullable
            ToolLoopContexts toolLoopContexts;

            ChatResponse suspendedResponse;
            ToolApprovalRequest toolApprovalRequest;
            List<ChatMessage> messages = List.of();

            private Builder() {}

            private Builder(Suspended source) {
                this.intermediateResponses = source.intermediateResponses();
                this.toolExecutions = source.toolExecutions();
                this.aggregateTokenUsage =
                        ((RunnerResult) source).explicitAggregateTokenUsage().orElse(null);
                this.lastChatRequest = source.lastChatRequest().orElse(null);
                this.returnBehaviors = ((RunnerResult) source).returnBehaviors();
                this.toolLoopContexts = ToolLoopContexts.of(source).orElse(null);
                this.suspendedResponse = source.suspendedResponse();
                this.toolApprovalRequest = source.toolApprovalRequest();
                this.messages = source.messages();
            }

            /**
             * Sets the responses before the response that ended the run.
             *
             * @since 1.26.0
             */
            public Builder intermediateResponses(List<ChatResponse> intermediateResponses) {
                this.intermediateResponses = intermediateResponses;
                return this;
            }

            /**
             * Sets the executions across all rounds in call order.
             *
             * @since 1.26.0
             */
            public Builder toolExecutions(List<ToolExecution> toolExecutions) {
                this.toolExecutions = toolExecutions;
                return this;
            }

            /**
             * Sets the total token usage. By default the builder sums the reported usage of the responses.
             * A builder that copies a result sets it only if the result's value was set here. Otherwise it sums
             * the usage of the responses it ends up with.
             *
             * @since 1.26.0
             */
            public Builder aggregateTokenUsage(@Nullable TokenUsage aggregateTokenUsage) {
                this.aggregateTokenUsage = aggregateTokenUsage;
                return this;
            }

            /**
             * Sets the last request made by the runner, if any.
             *
             * @since 1.26.0
             */
            public Builder lastChatRequest(@Nullable ChatRequest lastChatRequest) {
                this.lastChatRequest = lastChatRequest;
                return this;
            }

            /**
             * Sets the return behaviors by tool name at the end of the run.
             *
             * @since 1.26.0
             */
            public Builder returnBehaviors(Map<String, ReturnBehavior> returnBehaviors) {
                this.returnBehaviors = returnBehaviors;
                return this;
            }

            /**
             * Sets the model response containing the suspended calls.
             *
             * @since 1.26.0
             */
            public Builder suspendedResponse(ChatResponse suspendedResponse) {
                this.suspendedResponse = suspendedResponse;
                return this;
            }

            /**
             * Sets the approval request for this round.
             *
             * @since 1.26.0
             */
            public Builder toolApprovalRequest(ToolApprovalRequest toolApprovalRequest) {
                this.toolApprovalRequest = toolApprovalRequest;
                return this;
            }

            /**
             * Sets the conversation at the end of the run, empty when chat memory holds it.
             *
             * @since 1.26.0
             */
            public Builder messages(List<ChatMessage> messages) {
                this.messages = messages;
                return this;
            }

            /**
             * Validates the required fields and creates the result. A builder from {@code toBuilder()}
             * preserves the runner's tool state, if present. A fresh builder has none.
             *
             * @throws IllegalArgumentException if a required input is missing or invalid
             *
             * @since 1.26.0
             */
            public Suspended build() {
                return new DefaultSuspended(this, Optional.ofNullable(toolLoopContexts));
            }

            Suspended build(ToolLoopContexts contexts) {
                return new DefaultSuspended(this, Optional.of(contexts));
            }
        }
    }
}

record InitialTools(ToolServiceContext context, Optional<ToolSearchService> search) {

    InitialTools withPolicyHistory(ToolLoopConfig config) {
        // A framework may supply the singleton. Allocate once so reprompts share this invocation's calls.
        if ((context instanceof ToolServiceContext.Empty)
                && (config.toolCallPolicy().isPresent() || config.isToolApprovalEnabled())) {
            return new InitialTools(ToolServiceContext.builder().build(), search);
        } else {
            return this;
        }
    }

    boolean acceptsGuardrailService(Optional<ToolGuardrailService> service) {
        var hasBindings = !context.toolExecutors().isEmpty()
                || !context.dynamicToolProviders().isEmpty()
                || search.isPresent();
        return !hasBindings || (context.toolGuardrailService().orElse(null) == service.orElse(null));
    }
}

sealed interface RunnerResult extends ToolLoopResult
        permits DefaultCompleted, DefaultReturnedImmediately, DefaultSuspended {

    Optional<ToolLoopContexts> toolLoopContexts();

    /**
     * The total token usage that a builder set, as opposed to the sum that the result derives from its responses.
     * A copy of the result keeps only this one.
     */
    Optional<TokenUsage> explicitAggregateTokenUsage();

    static Optional<InitialTools> initialToolsOf(ToolLoopResult result) {
        return ToolLoopContexts.of(result).map(ToolLoopContexts::initialTools);
    }

    static Optional<TokenUsage> sumTokenUsage(List<ChatResponse> intermediate, ChatResponse last) {
        return Stream.concat(intermediate.stream(), Stream.of(last))
                .filter(Objects::nonNull)
                .map(ChatResponse::tokenUsage)
                .filter(Objects::nonNull)
                .reduce(TokenUsage::sum);
    }

    static Map<String, ReturnBehavior> copyReturnBehaviors(Map<String, ReturnBehavior> returnBehaviors) {
        ensureNotNull(returnBehaviors, "returnBehaviors");
        ensureTrue(
                returnBehaviors.entrySet().stream()
                        .noneMatch(entry -> (entry.getKey() == null) || (entry.getValue() == null)),
                "returnBehaviors cannot contain null keys or values");
        return Map.copyOf(returnBehaviors);
    }

    Map<String, ReturnBehavior> returnBehaviors();

    @Override
    default ReturnBehavior returnBehavior(String toolName) {
        return returnBehaviors().getOrDefault(toolName, ReturnBehavior.TO_LLM);
    }
}

record DefaultCompleted(
        List<ChatResponse> intermediateResponses,
        List<ToolExecution> toolExecutions,
        Optional<TokenUsage> aggregateTokenUsage,
        Optional<TokenUsage> explicitAggregateTokenUsage,
        Optional<ChatRequest> lastChatRequest,
        Map<String, ReturnBehavior> returnBehaviors,
        ChatResponse finalResponse,
        List<ChatMessage> messages,
        Optional<ToolLoopContexts> toolLoopContexts)
        implements ToolLoopResult.Completed, RunnerResult {

    DefaultCompleted(ToolLoopResult.Completed.Builder builder, Optional<ToolLoopContexts> toolLoopContexts) {
        this(
                List.copyOf(ensureNotNullAndNoNullElements(builder.intermediateResponses, "intermediateResponses")),
                List.copyOf(ensureNotNullAndNoNullElements(builder.toolExecutions, "toolExecutions")),
                Optional.ofNullable(builder.aggregateTokenUsage)
                        .or(() -> RunnerResult.sumTokenUsage(builder.intermediateResponses, builder.finalResponse)),
                Optional.ofNullable(builder.aggregateTokenUsage),
                Optional.ofNullable(builder.lastChatRequest),
                RunnerResult.copyReturnBehaviors(builder.returnBehaviors),
                ensureNotNull(builder.finalResponse, "finalResponse"),
                List.copyOf(ensureNotNullAndNoNullElements(builder.messages, "messages")),
                toolLoopContexts);
    }
}

record DefaultReturnedImmediately(
        List<ChatResponse> intermediateResponses,
        List<ToolExecution> toolExecutions,
        Optional<TokenUsage> aggregateTokenUsage,
        Optional<TokenUsage> explicitAggregateTokenUsage,
        Optional<ChatRequest> lastChatRequest,
        Map<String, ReturnBehavior> returnBehaviors,
        ChatResponse finalResponse,
        List<ToolExecution> lastRoundToolExecutions,
        Optional<ToolLoopContexts> toolLoopContexts)
        implements ToolLoopResult.ReturnedImmediately, RunnerResult {

    DefaultReturnedImmediately(
            ToolLoopResult.ReturnedImmediately.Builder builder, Optional<ToolLoopContexts> toolLoopContexts) {
        this(
                List.copyOf(ensureNotNullAndNoNullElements(builder.intermediateResponses, "intermediateResponses")),
                List.copyOf(ensureNotNullAndNoNullElements(builder.toolExecutions, "toolExecutions")),
                Optional.ofNullable(builder.aggregateTokenUsage)
                        .or(() -> RunnerResult.sumTokenUsage(builder.intermediateResponses, builder.finalResponse)),
                Optional.ofNullable(builder.aggregateTokenUsage),
                Optional.ofNullable(builder.lastChatRequest),
                RunnerResult.copyReturnBehaviors(builder.returnBehaviors),
                ensureNotNull(builder.finalResponse, "finalResponse"),
                List.copyOf(ensureNotEmpty(
                        ensureNotNullAndNoNullElements(builder.lastRoundToolExecutions, "lastRoundToolExecutions"),
                        "lastRoundToolExecutions")),
                toolLoopContexts);
    }
}

record DefaultSuspended(
        List<ChatResponse> intermediateResponses,
        List<ToolExecution> toolExecutions,
        Optional<TokenUsage> aggregateTokenUsage,
        Optional<TokenUsage> explicitAggregateTokenUsage,
        Optional<ChatRequest> lastChatRequest,
        Map<String, ReturnBehavior> returnBehaviors,
        ChatResponse suspendedResponse,
        ToolApprovalRequest toolApprovalRequest,
        List<ChatMessage> messages,
        Optional<ToolLoopContexts> toolLoopContexts)
        implements ToolLoopResult.Suspended, RunnerResult {

    DefaultSuspended(ToolLoopResult.Suspended.Builder builder, Optional<ToolLoopContexts> toolLoopContexts) {
        this(
                List.copyOf(ensureNotNullAndNoNullElements(builder.intermediateResponses, "intermediateResponses")),
                List.copyOf(ensureNotNullAndNoNullElements(builder.toolExecutions, "toolExecutions")),
                Optional.ofNullable(builder.aggregateTokenUsage)
                        .or(() -> RunnerResult.sumTokenUsage(builder.intermediateResponses, builder.suspendedResponse)),
                Optional.ofNullable(builder.aggregateTokenUsage),
                Optional.ofNullable(builder.lastChatRequest),
                RunnerResult.copyReturnBehaviors(builder.returnBehaviors),
                ensureNotNull(builder.suspendedResponse, "suspendedResponse"),
                ensureNotNull(builder.toolApprovalRequest, "toolApprovalRequest"),
                List.copyOf(ensureNotNullAndNoNullElements(builder.messages, "messages")),
                toolLoopContexts);
    }
}
