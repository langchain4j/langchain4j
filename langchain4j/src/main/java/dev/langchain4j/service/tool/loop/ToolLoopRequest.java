package dev.langchain4j.service.tool.loop;

import static dev.langchain4j.internal.Exceptions.illegalArgument;
import static dev.langchain4j.internal.ValidationUtils.ensureNoNullElements;
import static dev.langchain4j.internal.ValidationUtils.ensureNotBlank;
import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;
import static dev.langchain4j.internal.ValidationUtils.ensureNotNullAndNoNullElements;
import static dev.langchain4j.internal.ValidationUtils.ensureTrue;

import dev.langchain4j.Experimental;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.guardrail.GuardrailRequestParams;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.memory.ChatMemory;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.request.ChatRequestParameters;
import dev.langchain4j.model.chat.request.DefaultChatRequestParameters;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.service.tool.ToolArgumentsErrorHandler;
import dev.langchain4j.service.tool.ToolExecutionErrorHandler;
import dev.langchain4j.service.tool.ToolProvider;
import dev.langchain4j.service.tool.policy.ToolApprovalResponse;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;

/**
 * Inputs for a single run. Start with exactly one of a first request, a first response or
 * an approval response. Supply the invocation context, model invoker and execution profile.
 * Use a fresh builder for each invocation so memory and cancellation belong to that invocation.
 *
 * @since 1.26.0
 */
@Experimental
public sealed interface ToolLoopRequest permits DefaultToolLoopRequest {

    /**
     * Returns the shared service settings.
     *
     * @since 1.26.0
     */
    ToolLoopConfig config();

    /**
     * Returns the context of the current invocation.
     *
     * @since 1.26.0
     */
    InvocationContext invocationContext();

    /**
     * Returns the invoker for each model request.
     *
     * @since 1.26.0
     */
    ToolLoopModelInvoker modelInvoker();

    /**
     * Returns the contracts for policy decisions, memory and tools.
     *
     * @since 1.26.0
     */
    ToolLoopExecutionProfile executionProfile();

    /**
     * Returns the configured argument error handler or the default for this profile.
     *
     * @since 1.26.0
     */
    ToolArgumentsErrorHandler argumentsErrorHandler();

    /**
     * Returns the configured execution error handler or the default for this profile.
     *
     * @since 1.26.0
     */
    ToolExecutionErrorHandler executionErrorHandler();

    /**
     * Returns the initial request, if the runner makes the first model call.
     *
     * @since 1.26.0
     */
    Optional<ChatRequest> firstRequest();

    /**
     * Returns the first response already received, if supplied.
     *
     * @since 1.26.0
     */
    Optional<ChatResponse> firstResponse();

    /**
     * Returns the decisions for a suspended round, if resuming.
     *
     * @since 1.26.0
     */
    Optional<ToolApprovalResponse> resume();

    /**
     * Returns the conversation before the run, defaulting to the first request's messages.
     *
     * @since 1.26.0
     */
    List<ChatMessage> messages();

    /**
     * Returns the memory that receives AI messages and tool results, if configured, empty when reusing tools.
     *
     * @since 1.26.0
     */
    Optional<ChatMemory> chatMemory();

    /**
     * Returns the user message to send in follow-up requests when it differs from the one in chat memory.
     * If absent, the runner uses the messages from memory as they are. It applies only with a chat memory.
     * <p>
     * The runner finds the stored turn again, for example to answer its tool calls when the invocation is canceled,
     * through {@link InvocationContext#originalUserMessage()}. It must be the message that the chat memory holds.
     * Without it, a cancellation still rolls the tools back, but the runner cannot identify the turn: it logs a
     * warning and leaves the chat memory unchanged, so the stored tool calls stay without results.
     *
     * @since 1.26.0
     */
    Optional<UserMessage> userMessageForModel();

    /**
     * Returns the invocation parameters for follow-up requests.
     *
     * @since 1.26.0
     */
    ChatRequestParameters parameters();

    /**
     * Returns the resolver for this run. Empty when reusing tools or when the request carries its own tools,
     * which only the internal and deprecated framework APIs set.
     *
     * @since 1.26.0
     */
    Optional<StaticToolResolver> staticToolResolver();

    /**
     * Returns the previous result supplying the initial tools of a reprompt.
     *
     * @since 1.26.0
     */
    Optional<ToolLoopResult> reusingToolsOf();

    /**
     * Returns the dynamic providers supplied separately. Empty when reusing tools or when the request carries its
     * own tools, which only the internal and deprecated framework APIs set. In those cases the runner refreshes
     * the providers of the reused or carried tools between rounds.
     *
     * @since 1.26.0
     */
    List<ToolProvider> dynamicToolProviders();

    /**
     * Returns the original user message for policy review, when different from the stored message.
     *
     * @since 1.26.0
     */
    Optional<UserMessage> userMessageForReview();

    /**
     * Returns the retrieved texts identified separately for policy review.
     *
     * @since 1.26.0
     */
    List<String> retrievedTextsForReview();

    /**
     * Returns the defaults applied after tools, below the invocation parameters.
     *
     * @since 1.26.0
     */
    Optional<ChatRequestParameters> requestParametersAfterTools();

    /**
     * Returns the invocation parameters supplied to tool guardrails.
     *
     * @since 1.26.0
     */
    Optional<GuardrailRequestParams> guardrailRequestParams();

    /**
     * Returns the key identifying the AI Service method for approval.
     *
     * @since 1.26.0
     */
    Optional<String> methodKey();

    /**
     * Returns the per-invocation observer, which ignores events by default.
     *
     * @since 1.26.0
     */
    ToolLoopObserver observer();

    /**
     * Returns the future the caller cancels to stop this invocation. Canceling it also cancels
     * the future returned by {@link ToolLoopRunner#run}. Completing it normally does not stop the run.
     *
     * @since 1.26.0
     */
    CompletableFuture<?> cancellation();

    /**
     * Creates a builder for one invocation with the given service configuration.
     *
     * @since 1.26.0
     */
    static Builder builder(ToolLoopConfig config) {
        return new Builder(config);
    }

    /**
     * Creates an independent builder initialized with these values.
     * The copy holds the resolved messages and parameters, so set them again when changing the start.
     * It shares this request's cancellation future, so set a new one for another invocation.
     *
     * @since 1.26.0
     */
    default Builder toBuilder() {
        return toBuilder(config());
    }

    /**
     * Copies this request with different service settings for this run. All other inputs,
     * including cancellation and any input that an internal or deprecated framework API set, are retained.
     * The replacement must be compatible with the guardrails bound to prepared or reused tools.
     * The builder validates these constraints when built.
     *
     * @param config the settings for the copy
     * @return an independent builder
     * @since 1.26.0
     */
    default Builder toBuilder(ToolLoopConfig config) {
        return new Builder(this, config);
    }

    /**
     * Builds a {@link ToolLoopRequest}.
     *
     * @since 1.26.0
     */
    @Experimental
    final class Builder {

        private static final StaticToolResolver NO_TOOLS = List::of;
        static final ToolLoopObserver NO_OP_OBSERVER = new ToolLoopObserver() {};

        final ToolLoopConfig config;
        InvocationContext invocationContext;
        ToolLoopModelInvoker modelInvoker;
        ToolLoopExecutionProfile executionProfile;
        ChatRequest firstRequest;
        ChatResponse firstResponse;
        ToolApprovalResponse resume;
        List<ChatMessage> messages;
        ChatMemory chatMemory;
        UserMessage userMessageForModel;
        ChatRequestParameters parameters;
        StaticToolResolver staticToolResolver;
        InitialTools preparedTools;
        private final boolean guardrailServiceChanged;
        StreamingOptions streamingOptions;
        UnmarkedSuspension claimedSuspension;
        ToolLoopResult reusingToolsOf;
        List<ToolProvider> dynamicToolProviders = List.of();
        UserMessage userMessageForReview;
        List<String> retrievedTextsForReview = List.of();
        ChatRequestParameters requestParametersAfterTools;
        GuardrailRequestParams guardrailRequestParams;
        String methodKey;
        ToolLoopObserver observer = NO_OP_OBSERVER;
        CompletableFuture<?> cancellation;

        private Builder(ToolLoopConfig config) {
            this.config = config;
            this.guardrailServiceChanged = false;
        }

        private Builder(ToolLoopRequest source, ToolLoopConfig config) {
            this.config = config;
            this.invocationContext = source.invocationContext();
            this.modelInvoker = source.modelInvoker();
            this.executionProfile = source.executionProfile();
            this.firstRequest = source.firstRequest().orElse(null);
            this.firstResponse = source.firstResponse().orElse(null);
            this.resume = source.resume().orElse(null);
            this.messages = source.messages();
            this.chatMemory = source.chatMemory().orElse(null);
            this.userMessageForModel = source.userMessageForModel().orElse(null);
            this.parameters = source.parameters();
            this.staticToolResolver = source.staticToolResolver()
                    .filter(resolver -> resolver != NO_TOOLS)
                    .orElse(null);
            var request = (DefaultToolLoopRequest) source;
            this.streamingOptions = request.streamingOptions().orElse(null);
            this.preparedTools = request.preparedTools().orElse(null);
            this.guardrailServiceChanged = (config != null)
                    && (source.config().toolGuardrailService().orElse(null)
                            != config.toolGuardrailService().orElse(null));
            this.claimedSuspension = request.claimedSuspension().orElse(null);
            this.reusingToolsOf = source.reusingToolsOf().orElse(null);
            this.dynamicToolProviders = source.dynamicToolProviders();
            this.userMessageForReview = source.userMessageForReview().orElse(null);
            this.retrievedTextsForReview = source.retrievedTextsForReview();
            this.requestParametersAfterTools =
                    source.requestParametersAfterTools().orElse(null);
            this.guardrailRequestParams = source.guardrailRequestParams().orElse(null);
            this.methodKey = source.methodKey().orElse(null);
            this.observer = source.observer();
            this.cancellation = source.cancellation();
        }

        /**
         * Sets the context of the current invocation.
         *
         * @since 1.26.0
         */
        public Builder invocationContext(InvocationContext invocationContext) {
            this.invocationContext = invocationContext;
            return this;
        }

        /**
         * Sets the invoker for each model request.
         *
         * @since 1.26.0
         */
        public Builder modelInvoker(ToolLoopModelInvoker modelInvoker) {
            this.modelInvoker = modelInvoker;
            return this;
        }

        /**
         * Sets the contracts for policy decisions, memory and tools.
         *
         * @since 1.26.0
         */
        public Builder executionProfile(ToolLoopExecutionProfile executionProfile) {
            this.executionProfile = executionProfile;
            return this;
        }

        /**
         * Starts from a request. Leave loop tools to the runner. Explicit tool specifications win
         * on this first request. The loop's effective tools take precedence on later requests.
         *
         * @since 1.26.0
         */
        public Builder firstRequest(@Nullable ChatRequest firstRequest) {
            this.firstRequest = firstRequest;
            return this;
        }

        /**
         * Starts from a response already obtained by the caller, such as a guardrail reprompt
         * or the first model call of a blocking or future AI Service. Supply the conversation
         * through {@link #messages(List) messages} and the invocation parameters through
         * {@link #parameters(ChatRequestParameters) parameters}.
         *
         * @since 1.26.0
         */
        public Builder firstResponse(@Nullable ChatResponse firstResponse) {
            this.firstResponse = firstResponse;
            return this;
        }

        /**
         * Resumes a suspended round using the supplied decisions. Requires chat memory and
         * explicit parameters. The runner claims the suspension before calling a supplied static
         * resolver and reading memory. A stale response can therefore trigger resolution. The memory
         * must reflect the removal of the suspension immediately so another resume cannot
         * run the same calls. The runner checks tool sources before removing the mark.
         * The resumed round counts as round one and skips gatekeepers, policy decisions
         * and input guardrails. Approved calls use the arguments recorded at suspension.
         * If the resume fails after the mark was removed, the runner stores a "not completed"
         * result for each call in the resumed response that has no result, including calls
         * whose tools already ran, before reporting the failure.
         *
         * @since 1.26.0
         */
        public Builder resume(@Nullable ToolApprovalResponse resume) {
            this.resume = resume;
            return this;
        }

        /**
         * Sets the conversation that produced the first response. For an initial request
         * its messages are the default. A resume reads the conversation from chat memory.
         *
         * @since 1.26.0
         */
        public Builder messages(@Nullable List<ChatMessage> messages) {
            this.messages = messages;
            return this;
        }

        /**
         * Sets the memory that receives AI messages and tool results, if configured.
         * Mutually exclusive with {@link #reusingToolsOf(ToolLoopResult) reusingToolsOf},
         * because a reprompt's conversation is not stored.
         *
         * @since 1.26.0
         */
        public Builder chatMemory(@Nullable ChatMemory chatMemory) {
            this.chatMemory = chatMemory;
            return this;
        }

        /**
         * Replaces the last user message in follow-up requests built from chat memory, leaving memory
         * unchanged. Use this to send retrieved content while storing only the original user message.
         * Pass {@code null} to use the message in memory. It has no effect without a chat memory.
         * <p>
         * Set {@link InvocationContext#originalUserMessage()} to the message that the chat memory holds. The runner
         * needs it to find the stored turn after a cancellation, see {@link ToolLoopRequest#userMessageForModel()}.
         *
         * @since 1.26.0
         */
        public Builder userMessageForModel(@Nullable UserMessage userMessageForModel) {
            this.userMessageForModel = userMessageForModel;
            return this;
        }

        /**
         * Sets the invocation parameters for follow-up requests. Defaults to the first request's
         * parameters or empty parameters for a first response. Required when resuming.
         *
         * @since 1.26.0
         */
        public Builder parameters(@Nullable ChatRequestParameters parameters) {
            this.parameters = parameters;
            return this;
        }

        /**
         * Sets the resolver for static tools. Defaults to no static tools.
         * Mutually exclusive with {@link #reusingToolsOf(ToolLoopResult) reusingToolsOf}.
         *
         * @since 1.26.0
         */
        public Builder staticToolResolver(@Nullable StaticToolResolver staticToolResolver) {
            this.staticToolResolver = staticToolResolver;
            return this;
        }

        /**
         * Reuses the initial tools of a run in the same invocation, excluding tools later discovered by search.
         * The invocation ID must match. Without an ID, use the same invocation context instance.
         * Reprompts share the turn's policy counts. A new invocation must resolve its own tools.
         * The run keeps refreshing the previous run's dynamic tool providers and uses its tool search.
         * The configuration's tool search strategy does not apply.
         * Requires the same tool guardrail service instance as the run that produced the result,
         * or none when that run had none.
         * The service need not match when the previous run had no static tools, dynamic tool providers or tool search.
         * A copy of a runner result made with {@code toBuilder()} retains its tools.
         * A result built from scratch has no reusable state and is rejected.
         * Mutually exclusive with {@link #resume(ToolApprovalResponse) resume},
         * {@link #staticToolResolver(StaticToolResolver) staticToolResolver},
         * a non-empty {@link #dynamicToolProviders(List) dynamicToolProviders} list
         * and {@link #chatMemory(ChatMemory) chatMemory}.
         * A reprompt's conversation is not stored.
         *
         * @since 1.26.0
         */
        public Builder reusingToolsOf(@Nullable ToolLoopResult reusingToolsOf) {
            this.reusingToolsOf = reusingToolsOf;
            return this;
        }

        /**
         * Sets the dynamic providers refreshed between rounds.
         * A non-empty list is mutually exclusive with {@link #reusingToolsOf(ToolLoopResult) reusingToolsOf},
         * which keeps the previous run's providers. Requests from the deprecated {@code ToolService} bridge
         * also carry their own providers and reject a non-empty list.
         *
         * @since 1.26.0
         */
        public Builder dynamicToolProviders(List<ToolProvider> dynamicToolProviders) {
            this.dynamicToolProviders = dynamicToolProviders;
            return this;
        }

        /**
         * Sets the original user message for policy review, when different from the stored message.
         *
         * @since 1.26.0
         */
        public Builder userMessageForReview(@Nullable UserMessage userMessageForReview) {
            this.userMessageForReview = userMessageForReview;
            return this;
        }

        /**
         * Sets the retrieved texts identified separately for policy review.
         *
         * @since 1.26.0
         */
        public Builder retrievedTextsForReview(List<String> retrievedTextsForReview) {
            this.retrievedTextsForReview = retrievedTextsForReview;
            return this;
        }

        /**
         * Sets the defaults applied after tools, below the invocation parameters.
         *
         * @since 1.26.0
         */
        public Builder requestParametersAfterTools(@Nullable ChatRequestParameters requestParametersAfterTools) {
            this.requestParametersAfterTools = requestParametersAfterTools;
            return this;
        }

        /**
         * Sets the invocation parameters supplied to tool guardrails.
         *
         * @since 1.26.0
         */
        public Builder guardrailRequestParams(@Nullable GuardrailRequestParams guardrailRequestParams) {
            this.guardrailRequestParams = guardrailRequestParams;
            return this;
        }

        /**
         * Sets the AI Service method key. Required when the service can suspend for approval.
         *
         * @since 1.26.0
         */
        public Builder methodKey(@Nullable String methodKey) {
            this.methodKey = methodKey;
            return this;
        }

        /**
         * Sets the per-invocation observer, which ignores events by default.
         *
         * @since 1.26.0
         */
        public Builder observer(ToolLoopObserver observer) {
            this.observer = observer;
            return this;
        }

        /**
         * Sets the future the caller cancels to stop this invocation.
         * Defaults to a new future, available from {@link ToolLoopRequest#cancellation()}.
         *
         * @since 1.26.0
         */
        public Builder cancellation(@Nullable CompletableFuture<?> cancellation) {
            this.cancellation = cancellation;
            return this;
        }

        /**
         * Validates the start mode and required inputs and applies the defaults.
         *
         * @throws IllegalArgumentException if inputs are missing or incompatible
         *
         * @since 1.26.0
         */
        public ToolLoopRequest build() {
            ensureNotNull(config, "config");
            var startModes = Stream.of(firstRequest, firstResponse, resume)
                    .filter(Objects::nonNull)
                    .count();
            ensureTrue(startModes == 1, "Specify exactly one of firstRequest, firstResponse or resume");
            ensureNotNullAndNoNullElements(dynamicToolProviders, "dynamicToolProviders");
            var bridgeMessage = "A request from the deprecated ToolService bridge %s";
            if (claimedSuspension != null) {
                ensureTrue(resume != null, bridgeMessage.formatted("with a claimed suspension requires resume"));
                ensureTrue(
                        preparedTools != null,
                        bridgeMessage.formatted("with a claimed suspension requires prepared tools"));
            }
            if (preparedTools != null) {
                ensureTrue(
                        (firstRequest == null) || (streamingOptions != null),
                        bridgeMessage.formatted(
                                "with prepared tools requires firstResponse or resume unless streaming options allow firstRequest"));
                ensureTrue(
                        !guardrailServiceChanged
                                || preparedTools.acceptsGuardrailService(config.toolGuardrailService()),
                        "Prepared tools require the same tool guardrail service instance");
                ensureTrue(
                        staticToolResolver == null,
                        bridgeMessage.formatted("carries its tools and cannot specify staticToolResolver"));
                ensureTrue(
                        reusingToolsOf == null,
                        bridgeMessage.formatted("carries its tools and cannot specify reusingToolsOf"));
                ensureTrue(
                        dynamicToolProviders.isEmpty(),
                        bridgeMessage.formatted("carries its tools and cannot specify dynamicToolProviders"));
            }
            ensureTrue(
                    (staticToolResolver == null) || (reusingToolsOf == null),
                    "staticToolResolver and reusingToolsOf are mutually exclusive");
            ensureTrue(
                    dynamicToolProviders.isEmpty() || (reusingToolsOf == null),
                    "dynamicToolProviders and reusingToolsOf are mutually exclusive");
            ensureTrue((resume == null) || (reusingToolsOf == null), "A resume must resolve tools again");
            ensureTrue(
                    (chatMemory == null) || (reusingToolsOf == null),
                    "chatMemory and reusingToolsOf are mutually exclusive");

            if (reusingToolsOf != null) {
                var source = ToolLoopContexts.of(reusingToolsOf)
                        .orElseThrow(() -> illegalArgument("reusingToolsOf requires a result produced by the runner"));
                ensureTrue(
                        source.belongsTo(ensureNotNull(invocationContext, "invocationContext")),
                        "reusingToolsOf requires a result from the same invocation");
                ensureTrue(
                        source.initialTools().acceptsGuardrailService(config.toolGuardrailService()),
                        "reusingToolsOf requires the same tool guardrail service instance as the run it reuses");
            }

            if (resume != null) {
                ensureNotNull(chatMemory, "chatMemory");
                ensureNotNull(parameters, "parameters");
            }

            if (config.isToolApprovalEnabled() || (methodKey != null)) {
                ensureNotBlank(methodKey, "methodKey");
            }

            ensureNotNull(executionProfile, "executionProfile");
            return new DefaultToolLoopRequest(this, ToolLoopOperations.from(executionProfile));
        }

        Optional<StaticToolResolver> effectiveStaticToolResolver() {
            return ((reusingToolsOf == null) && (preparedTools == null))
                    ? Optional.of(Objects.requireNonNullElse(staticToolResolver, NO_TOOLS))
                    : Optional.empty();
        }

        List<ChatMessage> initialMessages() {
            if (messages != null) {
                ensureNoNullElements(messages, "messages");
                return List.copyOf(messages);
            } else {
                return Optional.ofNullable(firstRequest)
                        .map(ChatRequest::messages)
                        .orElse(List.of());
            }
        }

        ChatRequestParameters invocationParameters() {
            return Optional.ofNullable(parameters)
                    .orElseGet(() ->
                            (firstRequest == null) ? DefaultChatRequestParameters.EMPTY : firstRequest.parameters());
        }
    }
}

record DefaultToolLoopRequest(
        ToolLoopConfig config,
        InvocationContext invocationContext,
        ToolLoopModelInvoker modelInvoker,
        ToolLoopExecutionProfile executionProfile,
        ToolArgumentsErrorHandler argumentsErrorHandler,
        ToolExecutionErrorHandler executionErrorHandler,
        Optional<ChatRequest> firstRequest,
        Optional<ChatResponse> firstResponse,
        Optional<ToolApprovalResponse> resume,
        List<ChatMessage> messages,
        Optional<ChatMemory> chatMemory,
        Optional<UserMessage> userMessageForModel,
        ChatRequestParameters parameters,
        Optional<StaticToolResolver> staticToolResolver,
        Optional<InitialTools> preparedTools,
        Optional<StreamingOptions> streamingOptions,
        Optional<UnmarkedSuspension> claimedSuspension,
        Optional<ToolLoopResult> reusingToolsOf,
        List<ToolProvider> dynamicToolProviders,
        Optional<UserMessage> userMessageForReview,
        List<String> retrievedTextsForReview,
        Optional<ChatRequestParameters> requestParametersAfterTools,
        Optional<GuardrailRequestParams> guardrailRequestParams,
        Optional<String> methodKey,
        ToolLoopObserver observer,
        CompletableFuture<?> cancellation)
        implements ToolLoopRequest {

    DefaultToolLoopRequest(ToolLoopRequest.Builder builder, ToolLoopOperations profile) {
        this(
                builder.config,
                ensureNotNull(builder.invocationContext, "invocationContext"),
                ensureNotNull(builder.modelInvoker, "modelInvoker"),
                profile,
                builder.config.argumentsErrorHandler().orElseGet(profile::defaultArgumentsErrorHandler),
                builder.config.executionErrorHandler().orElseGet(profile::defaultExecutionErrorHandler),
                Optional.ofNullable(builder.firstRequest),
                Optional.ofNullable(builder.firstResponse),
                Optional.ofNullable(builder.resume),
                builder.initialMessages(),
                Optional.ofNullable(builder.chatMemory),
                Optional.ofNullable(builder.userMessageForModel),
                builder.invocationParameters(),
                builder.effectiveStaticToolResolver(),
                Optional.ofNullable(builder.preparedTools),
                Optional.ofNullable(builder.streamingOptions),
                Optional.ofNullable(builder.claimedSuspension),
                Optional.ofNullable(builder.reusingToolsOf),
                List.copyOf(builder.dynamicToolProviders),
                Optional.ofNullable(builder.userMessageForReview),
                List.copyOf(ensureNotNullAndNoNullElements(builder.retrievedTextsForReview, "retrievedTextsForReview")),
                Optional.ofNullable(builder.requestParametersAfterTools),
                Optional.ofNullable(builder.guardrailRequestParams),
                Optional.ofNullable(builder.methodKey),
                ensureNotNull(builder.observer, "observer"),
                Optional.ofNullable(builder.cancellation).orElseGet(CompletableFuture::new));
    }
}
