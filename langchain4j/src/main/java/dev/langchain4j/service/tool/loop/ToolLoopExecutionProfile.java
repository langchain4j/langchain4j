package dev.langchain4j.service.tool.loop;

import static dev.langchain4j.internal.CompletableFutureUtils.failOnThrow;
import static java.util.concurrent.CompletableFuture.completedFuture;

import dev.langchain4j.Experimental;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.invocation.CapturedContextSupport;
import dev.langchain4j.memory.ChatMemory;
import dev.langchain4j.service.tool.ToolArgumentsErrorHandler;
import dev.langchain4j.service.tool.ToolExecutionErrorHandler;
import dev.langchain4j.service.tool.ToolExecutionRound;
import dev.langchain4j.service.tool.ToolService;
import dev.langchain4j.service.tool.ToolServiceContext;
import dev.langchain4j.service.tool.policy.ToolApprovalMarker;
import dev.langchain4j.service.tool.policy.ToolCallPolicy;
import dev.langchain4j.service.tool.policy.ToolCallWithStatus;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import org.jspecify.annotations.Nullable;

/**
 * Selects the contracts used for policy and approver decisions, chat memory and tools.
 * The profile is independent of how the invoker delivers model responses. Dependencies
 * must implement the selected methods, including the asynchronous methods when selected.
 *
 * @since 1.26.0
 */
@Experimental
public sealed interface ToolLoopExecutionProfile permits ToolLoopOperations {

    /**
     * Uses {@code decide}, {@code messages}, {@code add}, {@code set} (on a resume),
     * {@code execute} and {@code validate} for blocking invocations.
     * Eager starts require a configured tool executor.
     *
     * @since 1.26.0
     */
    static ToolLoopExecutionProfile sync() {
        return SyncProfile.INSTANCE;
    }

    /**
     * Uses {@code decideAsync}, {@code messagesAsync}, {@code addAsync}, {@code setAsync}
     * (on a resume) and {@code executeAsync} for futures and publishers.
     * Both tool guardrails use {@code validateAsync}. All tools, including search tools and eager
     * starts, are dispatched to the configured or default tool executor. Supply an executor that
     * runs tasks off the model response thread.
     *
     * @since 1.26.0
     */
    static ToolLoopExecutionProfile async() {
        return AsyncProfile.INSTANCE;
    }

    /**
     * Uses {@code decideAsync} for policies and approvers with synchronous {@code messages},
     * {@code add}, {@code set} (on a resume) and {@code execute} for token streams.
     * Input guardrails use {@code validateAsync} when a policy or a tool requiring approval
     * triggers a decision, and {@code validate} otherwise.
     * Output guardrails always use {@code validate}. Eager starts require a configured tool executor.
     *
     * @since 1.26.0
     */
    static ToolLoopExecutionProfile asyncDecisionsOnly() {
        return AsyncDecisionsOnlyProfile.INSTANCE;
    }
}

sealed interface ToolLoopOperations extends ToolLoopExecutionProfile
        permits SyncProfile, AsyncProfile, AsyncDecisionsOnlyProfile {

    static ToolLoopOperations from(ToolLoopExecutionProfile profile) {
        // The sealed ToolLoopExecutionProfile permits only ToolLoopOperations as a direct subtype.
        return (ToolLoopOperations) profile;
    }

    // All defaults use the synchronous contracts.
    default CompletableFuture<List<ChatMessage>> readMessages(ChatMemory memory) {
        return completedFuture(memory.messages());
    }

    default CompletableFuture<Void> replaceMessages(ChatMemory memory, List<ChatMessage> messages) {
        memory.set(messages);
        return completedFuture(null);
    }

    default CompletableFuture<Void> addMessages(ChatMemory memory, List<ChatMessage> messages) {
        messages.forEach(memory::add);
        return completedFuture(null);
    }

    default CompletableFuture<List<ToolCallWithStatus>> decideRound(
            RoundContext context, ToolCallPolicy policy, AiMessage message, List<ChatMessage> messages) {
        return completedFuture(context.service()
                .decideRound(
                        context.round(),
                        policy,
                        message,
                        messages,
                        context.tools(),
                        context.request().invocationContext(),
                        context.request().config().eventListenerRegistrar()));
    }

    default boolean canProfileStartEagerly(RoundContext context) {
        return context.request().config().toolExecutor().isPresent();
    }

    default boolean shouldDispatchAfterResponse(RoundContext context, int callCount) {
        return canProfileStartEagerly(context);
    }

    /**
     * Whether a {@link java.util.concurrent.CompletionException} that the model throws or reports is delivered
     * unchanged, as the same instance, instead of its cause. This concerns the failure of the model only: a failure of
     * a tool or of a callback is always delivered as its cause. Streaming requests decide this themselves.
     */
    default boolean preservesModelExceptionIdentity() {
        return false;
    }

    default CompletableFuture<?> startTool(RoundContext context, int position, ToolExecutionRequest call) {
        // Both announced and deferred calls use the captured context on the configured executor.
        var executor = CapturedContextSupport.restoringIn(
                context.request().config().toolExecutor().orElseThrow(),
                context.request().invocationContext());
        return context.round().executeToolAsync(position, call, null, null, executor);
    }

    default CompletableFuture<Void> storeMissingSuspensionResults(ChatMemory memory, AiMessage message) {
        return ToolApprovalMarker.storeMissingResultsWithoutThrowing(memory, message);
    }

    default CompletableFuture<Void> compensateOnCancellation(
            RoundContext context, ToolExecutionRound.@Nullable Outcome uncollected, @Nullable ChatMemory memory) {
        context.service()
                .compensateOnCancellation(
                        uncollected,
                        List.of(),
                        context.compensableExecutions(),
                        memory,
                        context.request().invocationContext(),
                        context.request().config().eventListenerRegistrar());
        return completedFuture(null);
    }

    default CompletableFuture<ToolExecutionRound.Outcome> executeTools(
            RoundContext context, List<ToolExecutionRequest> calls) {
        return completedFuture(context.service().executeToolsAndCollectOutcome(context.round(), calls));
    }

    default CompletableFuture<Void> compensateIfNeeded(
            RoundContext context, ToolExecutionRound.Outcome outcome, ToolService.ToolResultsOutcome results) {
        context.service()
                .compensateIfNeeded(
                        outcome,
                        results.resultMessages(),
                        context.compensableExecutions(),
                        results.anyToolErrored(),
                        context.request().chatMemory().orElse(null),
                        context.history(),
                        context.request().invocationContext(),
                        context.request().config().eventListenerRegistrar());
        return completedFuture(null);
    }

    default CompletableFuture<Void> failRound(
            RoundContext context, ToolExecutionRound.Outcome outcome, boolean responseInHistory, Throwable error) {
        context.round()
                .failSettledRound(
                        outcome,
                        responseInHistory,
                        error,
                        context.compensableExecutions(),
                        context.request().chatMemory().orElse(null),
                        context.history());
        return completedFuture(null);
    }

    default ToolArgumentsErrorHandler defaultArgumentsErrorHandler() {
        return ToolArgumentsErrorHandler.failInvocation();
    }

    default ToolExecutionErrorHandler defaultExecutionErrorHandler() {
        // Logs at WARN as well, as the blocking and TokenStream AI Services always did
        return ToolService.defaultSyncExecutionErrorHandler();
    }

    record RoundContext(
            ToolLoopRequest request,
            ToolService service,
            ToolServiceContext tools,
            ToolExecutionRound round,
            @Nullable List<ToolService.CompensableToolExecution> compensableExecutions,
            List<ChatMessage> history,
            List<ChatMessage> precedingMessages) {

        boolean isCanceled() {
            return request.cancellation().isCancelled();
        }
    }
}

enum SyncProfile implements ToolLoopOperations {
    INSTANCE;

    @Override
    public boolean preservesModelExceptionIdentity() {
        // A blocking caller has always seen the exception that its model threw.
        return true;
    }

    @Override
    public boolean shouldDispatchAfterResponse(RoundContext context, int callCount) {
        // As in executeToolsAndCollectOutcome, a single synchronous call stays on the caller.
        return (callCount > 1) && context.request().config().toolExecutor().isPresent();
    }
}

enum AsyncDecisionsOnlyProfile implements ToolLoopOperations {
    INSTANCE;

    @Override
    public CompletableFuture<List<ToolCallWithStatus>> decideRound(
            RoundContext context, ToolCallPolicy policy, AiMessage message, List<ChatMessage> messages) {
        return AsyncProfile.INSTANCE.decideRound(context, policy, message, messages);
    }
}

enum AsyncProfile implements ToolLoopOperations {
    INSTANCE;

    @Override
    public CompletableFuture<List<ToolCallWithStatus>> decideRound(
            RoundContext context, ToolCallPolicy policy, AiMessage message, List<ChatMessage> messages) {
        return context.service()
                .decideRoundAsync(
                        context.round(),
                        policy,
                        message,
                        messages,
                        context.tools(),
                        context.request().invocationContext(),
                        context.request().config().eventListenerRegistrar());
    }

    @Override
    public CompletableFuture<List<ChatMessage>> readMessages(ChatMemory memory) {
        return failOnThrow(memory, "messagesAsync()", memory::messagesAsync);
    }

    @Override
    public CompletableFuture<Void> replaceMessages(ChatMemory memory, List<ChatMessage> messages) {
        return failOnThrow(memory, "setAsync(List)", () -> memory.setAsync(messages));
    }

    @Override
    public CompletableFuture<Void> addMessages(ChatMemory memory, List<ChatMessage> messages) {
        return failOnThrow(memory, "addAsync(List)", () -> memory.addAsync(messages));
    }

    @Override
    public boolean canProfileStartEagerly(RoundContext context) {
        return true;
    }

    @Override
    public CompletableFuture<?> startTool(RoundContext context, int position, ToolExecutionRequest call) {
        var executor = CapturedContextSupport.restoringIn(
                context.service().effectiveToolExecutor(), context.request().invocationContext());
        return context.round().startToolWithCancelableDispatch(position, call, executor);
    }

    @Override
    public CompletableFuture<ToolExecutionRound.Outcome> executeTools(
            RoundContext context, List<ToolExecutionRequest> calls) {
        for (int i = 0; (i < calls.size()) && !context.isCanceled(); i++) {
            startTool(context, i, calls.get(i));
        }
        return context.round().completeAsync();
    }

    @Override
    public CompletableFuture<Void> storeMissingSuspensionResults(ChatMemory memory, AiMessage message) {
        return ToolApprovalMarker.storeMissingResultsAsync(memory, message);
    }

    @Override
    public CompletableFuture<Void> compensateOnCancellation(
            RoundContext context, ToolExecutionRound.@Nullable Outcome uncollected, @Nullable ChatMemory memory) {
        return context.service()
                .compensateOnCancellationAsync(
                        uncollected,
                        List.of(),
                        context.compensableExecutions(),
                        memory,
                        null,
                        context.request().invocationContext(),
                        context.request().config().eventListenerRegistrar());
    }

    @Override
    public CompletableFuture<Void> compensateIfNeeded(
            RoundContext context, ToolExecutionRound.Outcome outcome, ToolService.ToolResultsOutcome results) {
        return context.service()
                .compensateIfNeededAsync(
                        outcome,
                        results,
                        context.compensableExecutions(),
                        context.request().chatMemory().orElse(null),
                        context.history(),
                        context.request().invocationContext(),
                        context.request().config().eventListenerRegistrar());
    }

    @Override
    public CompletableFuture<Void> failRound(
            RoundContext context, ToolExecutionRound.Outcome outcome, boolean responseInHistory, Throwable error) {
        return context.round()
                .failSettledRoundAsync(
                        outcome,
                        responseInHistory,
                        error,
                        context.compensableExecutions(),
                        context.request().chatMemory().orElse(null),
                        context.history());
    }

    @Override
    public ToolArgumentsErrorHandler defaultArgumentsErrorHandler() {
        return ToolArgumentsErrorHandler.sendExceptionMessageToLlm();
    }

    @Override
    public ToolExecutionErrorHandler defaultExecutionErrorHandler() {
        return ToolExecutionErrorHandler.failInvocationUnlessVisibleToLlm();
    }
}
