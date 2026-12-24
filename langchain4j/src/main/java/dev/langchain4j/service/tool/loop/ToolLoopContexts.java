package dev.langchain4j.service.tool.loop;

import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;

import dev.langchain4j.Internal;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.service.tool.ToolServiceContext;
import dev.langchain4j.service.tool.search.ToolSearchService;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicReference;
import org.jspecify.annotations.Nullable;

/**
 * Adapts streaming invocations and deprecated {@code ToolService} methods to the runner. Reprompts use tools from
 * the start of the run. Immediate returns use the tools from the last round.
 *
 * @since 1.26.0
 */
@Internal
public final class ToolLoopContexts {
    private final InvocationContext invocation;
    private final InitialTools initialTools;
    private final ToolServiceContext finalContext;
    private final Optional<ChatRequest> firstRequest;

    ToolLoopContexts(
            InvocationContext invocation,
            InitialTools initialTools,
            ToolServiceContext finalContext,
            Optional<ChatRequest> firstRequest) {
        this.invocation = invocation;
        this.firstRequest = firstRequest;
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

    /**
     * Returns the tools offered at the start of the invocation for a streaming output guardrail reprompt.
     *
     * @since 1.26.0
     */
    public List<ToolSpecification> initialToolSpecifications() {
        return initialTools.context().effectiveTools();
    }

    /**
     * Returns the transformed request that started a completed loop, when it started from a request.
     *
     * @since 1.26.0
     */
    public Optional<ChatRequest> firstRequest() {
        return firstRequest;
    }

    /**
     * Configures how the runner delivers a streaming request.
     *
     * @param builder the request builder that receives the streaming options
     * @return a builder that finishes the request with the selected options
     * @since 1.26.0
     */
    public static StreamingOptionsBuilder withStreamingOptions(ToolLoopRequest.Builder builder) {
        return new StreamingOptionsBuilder(builder);
    }

    /**
     * Selects the delivery and cleanup behavior for one streaming request.
     *
     * @since 1.26.0
     */
    @Internal
    public static final class StreamingOptionsBuilder {
        private final ToolLoopRequest.Builder request;
        private @Nullable Executor responseExecutor;
        private @Nullable Executor cleanupExecutor;
        private Executor afterRegistration = Runnable::run;
        private boolean dispatchWithoutJoining;
        private boolean preserveExceptionIdentity;
        private boolean recordEagerResults;
        private boolean cancelableAfterCompletion;
        private boolean recordsRepromptSource;

        private StreamingOptionsBuilder(ToolLoopRequest.Builder request) {
            this.request = ensureNotNull(request, "builder");
        }

        /**
         * Sets the optional response processor. Cleanup prefers this executor and falls back
         * to the default executor if it rejects the task or runs it inline.
         *
         * @since 1.26.0
         */
        public StreamingOptionsBuilder responseExecutor(@Nullable Executor responseExecutor) {
            this.responseExecutor = responseExecutor;
            return this;
        }

        /**
         * Supplies the raw processor for cleanup, which restores the invocation context itself.
         * Defaults to the response executor when omitted.
         *
         * @since 1.26.0
         */
        public StreamingOptionsBuilder cleanupExecutor(@Nullable Executor cleanupExecutor) {
            this.cleanupExecutor = cleanupExecutor;
            return this;
        }

        /**
         * Schedules model calls and response tasks after the runner registers their continuations.
         *
         * @since 1.26.0
         */
        public StreamingOptionsBuilder afterRegistration(Executor afterRegistration) {
            this.afterRegistration = ensureNotNull(afterRegistration, "afterRegistration");
            return this;
        }

        /**
         * Dispatches deferred tools without waiting on a worker shared with the response processor.
         *
         * @since 1.26.0
         */
        public StreamingOptionsBuilder dispatchWithoutJoining(boolean dispatchWithoutJoining) {
            this.dispatchWithoutJoining = dispatchWithoutJoining;
            return this;
        }

        /**
         * Preserves explicit completion exceptions from models and tools.
         *
         * @since 1.26.0
         */
        public StreamingOptionsBuilder preserveExceptionIdentity(boolean preserveExceptionIdentity) {
            this.preserveExceptionIdentity = preserveExceptionIdentity;
            return this;
        }

        /**
         * Keeps a tool-call response being processed after an eager start and reports the
         * executed calls even if cancellation precedes the reply write. Queued calls stay skipped.
         *
         * @since 1.26.0
         */
        public StreamingOptionsBuilder recordEagerResults(boolean recordEagerResults) {
            this.recordEagerResults = recordEagerResults;
            return this;
        }

        /**
         * Keeps cancellation active after the runner completes while the adapter validates or buffers the result.
         *
         * @since 1.26.0
         */
        public StreamingOptionsBuilder cancelableAfterCompletion(boolean cancelableAfterCompletion) {
            this.cancelableAfterCompletion = cancelableAfterCompletion;
            return this;
        }

        /**
         * Keeps the original request and tools for reprompts when a decorator replaces the result.
         *
         * @since 1.26.0
         */
        public StreamingOptionsBuilder recordsRepromptSource(boolean recordsRepromptSource) {
            this.recordsRepromptSource = recordsRepromptSource;
            return this;
        }

        /**
         * Builds the request with the selected streaming options.
         *
         * @since 1.26.0
         */
        public ToolLoopRequest build() {
            request.streamingOptions = new StreamingOptions(
                    Optional.ofNullable(responseExecutor),
                    Optional.ofNullable(cleanupExecutor).or(() -> Optional.ofNullable(responseExecutor)),
                    afterRegistration,
                    dispatchWithoutJoining,
                    preserveExceptionIdentity,
                    recordEagerResults,
                    cancelableAfterCompletion,
                    recordsRepromptSource,
                    new AtomicReference<>());
            return request.build();
        }
    }

    /**
     * Starts a streaming model call once the runner is listening for its response.
     * Outside the runner the call starts immediately.
     *
     * @since 1.26.0
     */
    public static void startModelCallAfterRegistration(ToolLoopModelRequest request, Runnable start) {
        ((DefaultToolLoopModelRequest) request).afterRegistration().execute(start);
    }

    /**
     * Supplies the initial tools for a streaming reprompt when a decorator built its own answer.
     * Reuse the delegated run when available. A cache hit that bypassed the runner needs to
     * resolve tools only if a guardrail actually reprompts.
     *
     * @since 1.26.0
     */
    public static ToolLoopResult.Completed streamingRepromptSource(
            ToolLoopRequest request, ToolLoopResult.Completed result, List<ChatMessage> messages) {
        if (of(result).isPresent()) {
            return result;
        }
        var original = (DefaultToolLoopRequest) request;
        var source = original.streamingOptions()
                .map(options -> options.repromptContexts().get())
                .orElseGet(() -> {
                    var tools = original.preparedTools()
                            .orElseGet(() -> DefaultToolLoopRunner.resolveInitialTools(original, messages))
                            .withPolicyHistory(original.config());
                    return new ToolLoopContexts(original.invocationContext(), tools, tools.context(), Optional.empty());
                });
        return result.toBuilder().build(source);
    }

    boolean belongsTo(InvocationContext candidate) {
        // Frameworks may omit the ID. In that case only the same context proves ownership.
        var id = invocation.invocationId();
        return (invocation == candidate) || ((id != null) && id.equals(candidate.invocationId()));
    }

    InitialTools initialTools() {
        return initialTools;
    }

    /**
     * Returns the context of the last round for the legacy {@code ToolServiceResult}.
     *
     * @deprecated Temporary bridge for legacy results. Use {@link ToolLoopResult#returnBehavior}
     * to determine how a last-round tool returns. This method will be removed when frameworks
     * migrate to {@link ToolLoopRunner#run}.
     * @since 1.26.0
     */
    @Deprecated(since = "1.26.0", forRemoval = true)
    public ToolServiceContext finalContext() {
        return finalContext;
    }

    /**
     * Supplies tools prepared for a first response, an approval resume or a framework stream.
     * Its search executors, guardrail keys and first dynamic provider results belong to round one.
     *
     * @deprecated Temporary bridge for callers that already prepared a tool context. Use
     * {@link ToolLoopRunner#run} with {@link ToolLoopRequest.Builder#staticToolResolver} and
     * {@link ToolLoopRequest.Builder#dynamicToolProviders}. This method will be removed when
     * frameworks migrate to the runner.
     * @since 1.26.0
     */
    @Deprecated(since = "1.26.0", forRemoval = true)
    public static ToolLoopRequest.Builder withPreparedTools(
            ToolLoopRequest.Builder builder, ToolServiceContext context, @Nullable ToolSearchService search) {
        builder.preparedTools = new InitialTools(ensureNotNull(context, "context"), Optional.ofNullable(search));
        return builder;
    }

    /**
     * Supplies the unmarked reply and conversation returned by a framework's call to
     * {@code ToolService.startResume} or {@code ToolService.startResumeAsync}.
     *
     * @deprecated Temporary bridge for frameworks that already claimed a suspension.
     * Let {@link ToolLoopRunner#run} claim it by setting {@link ToolLoopRequest.Builder#resume}
     * without calling {@code startResume} or {@code startResumeAsync} first. This method will
     * be removed when frameworks migrate to the runner.
     * @since 1.26.0
     */
    @Deprecated(since = "1.26.0", forRemoval = true)
    public static ToolLoopRequest.Builder withClaimedSuspension(
            ToolLoopRequest.Builder builder, AiMessage reply, List<ChatMessage> messages) {
        builder.claimedSuspension =
                new UnmarkedSuspension(ensureNotNull(reply, "reply"), List.copyOf(ensureNotNull(messages, "messages")));
        return builder;
    }

    /**
     * Copies a request without the prepared tools, claimed suspension or streaming delivery options.
     *
     * @since 1.26.0
     */
    public static ToolLoopRequest.Builder withoutBridgeInputs(ToolLoopRequest request) {
        return withoutBridgeInputs(request, request.config());
    }

    /**
     * Copies a request with the supplied configuration and no bridge inputs.
     *
     * @since 1.26.0
     */
    public static ToolLoopRequest.Builder withoutBridgeInputs(ToolLoopRequest request, ToolLoopConfig config) {
        var builder = request.toBuilder(config);
        builder.preparedTools = null;
        builder.claimedSuspension = null;
        builder.streamingOptions = null;
        return builder;
    }
}

record UnmarkedSuspension(AiMessage reply, List<ChatMessage> messages) {}

/**
 * @param responseExecutor Optional executor for response processing.
 * @param cleanupExecutor Processor before context restoration for cancellation cleanup.
 * @param afterRegistration Schedules model calls and response tasks once their continuations are registered.
 * @param dispatchWithoutJoining TokenStream processing and tools may share the only worker.
 * @param preserveExceptionIdentity TokenStream reports explicit completion exceptions unchanged.
 * @param recordEagerResults TokenStream saves a claimed response and reports eager results after cancellation.
 * @param cancelableAfterCompletion Watch for cancellation during final validation or buffered delivery.
 * @param recordsRepromptSource Retain the first request and tools when a decorator replaces the completed result.
 * @param repromptContexts Holds the delegated run's tool contexts and first request for a later reprompt.
 */
@Internal
record StreamingOptions(
        Optional<Executor> responseExecutor,
        Optional<Executor> cleanupExecutor,
        Executor afterRegistration,
        boolean dispatchWithoutJoining,
        boolean preserveExceptionIdentity,
        boolean recordEagerResults,
        boolean cancelableAfterCompletion,
        boolean recordsRepromptSource,
        AtomicReference<ToolLoopContexts> repromptContexts) {}
