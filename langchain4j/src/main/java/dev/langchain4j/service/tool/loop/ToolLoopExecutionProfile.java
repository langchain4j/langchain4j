package dev.langchain4j.service.tool.loop;

import static dev.langchain4j.internal.CompletableFutureUtils.failOnThrow;
import static java.util.concurrent.CompletableFuture.completedFuture;

import java.util.List;
import java.util.concurrent.CompletableFuture;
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
import dev.langchain4j.service.tool.policy.ToolCallPolicy;
import dev.langchain4j.service.tool.policy.ToolCallWithStatus;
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
     * Uses {@code decide}, {@code add}, {@code execute} and {@code validate} for blocking invocations.
     * Eager starts require a configured tool executor.
     *
     * @since 1.26.0
     */
    static ToolLoopExecutionProfile sync() {
        return Sync.INSTANCE;
    }

    /**
     * Uses {@code decideAsync}, {@code addAsync} and {@code executeAsync} for futures and publishers.
     * Both tool guardrails use {@code validateAsync}. All tools, including search tools and eager
     * starts, are dispatched to the configured or default tool executor. Supply an executor that
     * runs tasks off the model response thread.
     *
     * @since 1.26.0
     */
    static ToolLoopExecutionProfile async() {
        return Async.INSTANCE;
    }

    /**
     * Uses {@code decideAsync} for policies and approvers with synchronous {@code add} and
     * {@code execute} for token streams. Input guardrails use {@code validateAsync} when a policy
     * or a tool requiring approval triggers a decision, and {@code validate} otherwise.
     * Output guardrails always use {@code validate}. Eager starts require a configured tool executor.
     *
     * @since 1.26.0
     */
    static ToolLoopExecutionProfile asyncDecisionsOnly() {
        return AsyncDecisionsOnly.INSTANCE;
    }
}

sealed interface ToolLoopOperations extends ToolLoopExecutionProfile permits Sync, Async, AsyncDecisionsOnly {

    static ToolLoopOperations from(ToolLoopExecutionProfile profile) {
        // The sealed ToolLoopExecutionProfile permits only ToolLoopOperations as a direct subtype.
        return (ToolLoopOperations) profile;
    }

    // All defaults use the synchronous contracts.
    default CompletableFuture<List<ChatMessage>> messages(ChatMemory memory) {
        return completedFuture(memory.messages());
    }

    default CompletableFuture<Void> add(ChatMemory memory, List<ChatMessage> messages) {
        messages.forEach(memory::add);
        return completedFuture(null);
    }

    default CompletableFuture<List<ToolCallWithStatus>> decide(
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

    default CompletableFuture<ToolExecutionRound.Outcome> execute(
            RoundContext context, List<ToolExecutionRequest> calls) {
        return completedFuture(context.service()
                .executeTools(
                        context.round(),
                        calls,
                        context.compensableExecutions(),
                        context.request().chatMemory().orElse(null),
                        context.history()));
    }

    default CompletableFuture<Void> compensate(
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

    default CompletableFuture<Void> fail(RoundContext context, List<ToolExecutionRequest> stored, Throwable error) {
        context.round()
                .failBeforeRethrow(
                        stored,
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
        return ToolExecutionErrorHandler.sendExceptionMessageToLlm();
    }

    record RoundContext(
            ToolLoopRequest request,
            ToolService service,
            ToolServiceContext tools,
            ToolExecutionRound round,
            @Nullable List<ToolService.CompensableToolExecution> compensableExecutions,
            List<ChatMessage> history) {}
}

enum Sync implements ToolLoopOperations {
    INSTANCE
}

enum AsyncDecisionsOnly implements ToolLoopOperations {
    INSTANCE;

    @Override
    public CompletableFuture<List<ToolCallWithStatus>> decide(
            RoundContext context, ToolCallPolicy policy, AiMessage message, List<ChatMessage> messages) {
        return Async.INSTANCE.decide(context, policy, message, messages);
    }
}

enum Async implements ToolLoopOperations {
    INSTANCE;

    @Override
    public CompletableFuture<List<ToolCallWithStatus>> decide(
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
    public CompletableFuture<List<ChatMessage>> messages(ChatMemory memory) {
        return failOnThrow(memory, "messagesAsync()", memory::messagesAsync);
    }

    @Override
    public CompletableFuture<Void> add(ChatMemory memory, List<ChatMessage> messages) {
        return failOnThrow(memory, "addAsync(List)", () -> memory.addAsync(messages));
    }

    @Override
    public CompletableFuture<ToolExecutionRound.Outcome> execute(
            RoundContext context, List<ToolExecutionRequest> calls) {
        var executor = CapturedContextSupport.restoringIn(
                context.service().effectiveToolExecutor(), context.request().invocationContext());
        for (int i = 0; i < calls.size(); i++) {
            context.round().startTool(i, calls.get(i), null, null, executor);
        }

        return context.round().completeAsync();
    }

    @Override
    public CompletableFuture<Void> compensate(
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
    public CompletableFuture<Void> fail(RoundContext context, List<ToolExecutionRequest> stored, Throwable error) {
        return context.round()
                .failBeforeRethrowAsync(
                        stored,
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
