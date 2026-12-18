package dev.langchain4j.service.tool;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.Content;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.observability.api.event.CompensationReason;
import dev.langchain4j.service.guardrail.GuardedToolExecution;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiFunction;
import org.jspecify.annotations.Nullable;

/**
 * One call of a tool-calling round, at its position in the order of the LLM: the request it was executed with, the
 * result the LLM sees, and what the compensation of the round needs beyond that result.
 * <p>
 * The calls of a round are handled by position, not looked up by request: two calls of the LLM can be executed with
 * equal requests (an input guardrail can rewrite two calls without an id to the same arguments), and each keeps its own
 * result.
 * </p>
 * <p>
 * The result the LLM sees decides whether a round has a failed step. The result of the tool as it ran decides whether
 * the tool is compensable, and is what its compensating action receives, so a tool whose output a guardrail rejected is
 * rolled back with its original result.
 * </p>
 *
 * @param request          the request the call is reported with: the request it was executed with, or the call of
 *                         the AI message at its position (see {@link #withRequest(ToolExecutionRequest)})
 * @param result           the result the LLM sees, after the tool guardrails, or {@code null} if the call never ran
 * @param toolResult       the result of the tool before its output guardrails, or {@code null} when the tool did not
 *                         run or the round has no record of it
 * @param guardrailFailure why the call rolls the other tools back when a tool guardrail turned it into an error result,
 *                         or {@code null}
 * @param execution        the execution of the call through its tool guardrails, or {@code null} when it has none
 *                         (the call failed with an exception, or the round has no record of it)
 * @param notRun           whether the call was denied by a tool call policy or rejected by its approver: its tool did
 *                         not run, so it has no {@code ToolExecution}, no {@code ToolExecutedEvent}, and is never
 *                         compensable
 * @param failed           whether the call failed with an exception that ends the invocation (for example a fatal
 *                         tool guardrail failure, or a tool error that its handler rethrows); its {@code result} then
 *                         carries the text of the exception, which the chat memory never gets
 * @param compensatingAction the resolved compensating action, or {@code null} when the call is not compensable
 * @param executedRequest  the request the call was executed with, which its compensating action gets; the same as
 *                         {@code request} unless the call is reported with another one
 */
record ToolExecutionRoundCall(
        ToolExecutionRequest request,
        @Nullable ToolExecutionResult result,
        @Nullable ToolExecutionResult toolResult,
        @Nullable CompensationReason guardrailFailure,
        @Nullable GuardedToolExecution execution,
        boolean notRun,
        boolean failed,
        @Nullable BiFunction<ToolExecution, InvocationContext, CompletableFuture<Void>> compensatingAction,
        ToolExecutionRequest executedRequest) {

    static ToolExecutionRoundCall unguarded(ToolExecutionRequest request, ToolExecutionResult result) {
        return new ToolExecutionRoundCall(request, result, null, null, null, false, false, null, request);
    }

    static List<ToolExecutionRoundCall> unguarded(
            List<ToolExecutionRequest> requests, Map<ToolExecutionRequest, ToolExecutionResult> results) {
        return requests.stream()
                .map(request -> unguarded(request, results.get(request)))
                .toList();
    }

    /**
     * Returns the call reported with {@code request}, which keeps the request the call was executed with for its
     * compensating action.
     */
    ToolExecutionRoundCall withRequest(ToolExecutionRequest request) {
        return new ToolExecutionRoundCall(
                request,
                result,
                toolResult,
                guardrailFailure,
                execution,
                notRun,
                failed,
                compensatingAction,
                executedRequest);
    }

    /** Returns the call with {@code result} as the result the LLM sees. */
    ToolExecutionRoundCall withResult(ToolExecutionResult result) {
        return new ToolExecutionRoundCall(
                request,
                result,
                toolResult,
                guardrailFailure,
                execution,
                notRun,
                failed,
                compensatingAction,
                executedRequest);
    }

    /** Returns a call with the resolved action, or no action when {@code null}. */
    ToolExecutionRoundCall withCompensatingAction(
            @Nullable BiFunction<ToolExecution, InvocationContext, CompletableFuture<Void>> compensatingAction) {
        return new ToolExecutionRoundCall(
                request,
                result,
                toolResult,
                guardrailFailure,
                execution,
                notRun,
                failed,
                compensatingAction,
                executedRequest);
    }

    /**
     * The execution its compensating action gets: the request the call was executed with, and the result of the tool
     * as it ran.
     */
    ToolExecution compensationExecution(InvocationContext invocationContext) {
        return ToolExecution.builder()
                .request(executedRequest)
                .result(ranResult())
                .invocationContext(invocationContext)
                .build();
    }

    /**
     * The result of the tool as it ran, or the result the LLM sees when the round has no record of it;
     * {@code null} if the call never ran.
     */
    @Nullable ToolExecutionResult ranResult() {
        return Optional.ofNullable(toolResult).orElse(result);
    }

    List<Content> resultContentsForLlm(List<Content> contents) {
        return Optional.ofNullable(execution)
                .map(guarded -> guarded.resultContentsForLlm(contents))
                .orElse(contents);
    }

    boolean isResultReplaced() {
        return (execution != null) && execution.isResultReplaced();
    }

    /**
     * Whether the tool ran successfully and so may need to be rolled back, whatever its guardrails made of the result.
     */
    boolean hasRunSuccessfully() {
        ToolExecutionResult ranResult = ranResult();
        return !notRun && (ranResult != null) && !ranResult.isError();
    }

    CompensationReason compensationReason() {
        return Optional.ofNullable(guardrailFailure).orElse(CompensationReason.TOOL_EXECUTION_FAILED);
    }
}
