package dev.langchain4j.service.guardrail;

import static dev.langchain4j.internal.CompletableFutureUtils.failOnThrow;
import static dev.langchain4j.internal.CompletableFutureUtils.propagateCancellation;
import static dev.langchain4j.internal.Exceptions.unwrapCompletionException;
import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;
import static java.util.function.Predicate.not;

import dev.langchain4j.Internal;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.exception.ToolArgumentsException;
import dev.langchain4j.guardrail.GuardrailRequestParams;
import dev.langchain4j.guardrail.ToolInputGuardrailException;
import dev.langchain4j.guardrail.ToolInputGuardrailRequest;
import dev.langchain4j.guardrail.ToolInputGuardrailResult;
import dev.langchain4j.guardrail.ToolOutputGuardrailException;
import dev.langchain4j.guardrail.ToolOutputGuardrailRequest;
import dev.langchain4j.guardrail.ToolOutputGuardrailResult;
import dev.langchain4j.guardrail.config.ToolInputGuardrailsConfig;
import dev.langchain4j.guardrail.config.ToolOutputGuardrailsConfig;
import dev.langchain4j.internal.Json;
import dev.langchain4j.internal.ToolArgumentsParser;
import dev.langchain4j.service.guardrail.ToolGuardrailService.ToolKey;
import dev.langchain4j.service.tool.ToolExecutionResult;
import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.IntStream;
import org.jspecify.annotations.Nullable;

/**
 * The default implementations of the two steps of running a tool call through the tool guardrails of its tool (see
 * {@link ToolGuardrailService#guardInput(ToolKey, ToolExecutionRequest, GuardrailRequestParams)} and
 * {@link ToolGuardrailService#executeToolAndOutputGuardrails(ToolKey, ToolExecutionRequest, ToolExecutionRequest,
 * GuardrailRequestParams, Function)}), and their composition, which AI services use. Running the two steps one after
 * the other gives the same result as {@link ToolGuardrailService#executeGuardrails(ToolKey, ToolExecutionRequest,
 * GuardrailRequestParams, Function)}.
 *
 * @since 1.25.0
 */
@Internal
public final class ToolGuardrailSteps {

    private ToolGuardrailSteps() {}

    /**
     * The default implementation of {@link ToolGuardrailService#executeGuardrails(ToolKey, ToolExecutionRequest,
     * GuardrailRequestParams, Function)} after its checks, which AI services also use: the two steps of
     * {@code service}, one after the other.
     */
    public static GuardedToolExecution guard(
            ToolGuardrailService service,
            ToolKey key,
            ToolExecutionRequest request,
            GuardrailRequestParams requestParams,
            Function<ToolExecutionRequest, ToolExecutionResult> tool) {
        GuardedToolInput input = service.guardInput(key, request, requestParams);
        return input.passed()
                ? service.executeToolAndOutputGuardrails(
                        key, request, input.toolExecutionRequest(), requestParams, tool)
                : input.failure();
    }

    /**
     * Non-blocking counterpart of {@link #guard(ToolGuardrailService, ToolKey, ToolExecutionRequest,
     * GuardrailRequestParams, Function)}. Nothing is thrown: every failure fails the returned future, and canceling it
     * cancels the step in flight; once it is canceled, no further step starts.
     */
    public static CompletableFuture<GuardedToolExecution> guardAsync(
            ToolGuardrailService service,
            ToolKey key,
            ToolExecutionRequest request,
            GuardrailRequestParams requestParams,
            Function<ToolExecutionRequest, CompletableFuture<ToolExecutionResult>> tool) {
        var result = new CompletableFuture<GuardedToolExecution>();
        var inFlight = new AtomicReference<CompletableFuture<?>>();

        result.whenComplete((ignored, error) -> {
            if (result.isCancelled()) {
                Optional.ofNullable(inFlight.get()).ifPresent(stage -> stage.cancel(true));
            }
        });

        startStage(
                        result,
                        inFlight,
                        () -> service.guardInputAsync(key, request, requestParams),
                        service,
                        "guardInputAsync(ToolKey, ToolExecutionRequest, GuardrailRequestParams)")
                .thenCompose(input -> input.passed()
                        ? startStage(
                                result,
                                inFlight,
                                () -> service.executeToolAndOutputGuardrailsAsync(
                                        key, request, input.toolExecutionRequest(), requestParams, tool),
                                service,
                                "executeToolAndOutputGuardrailsAsync(ToolKey, ToolExecutionRequest,"
                                        + " ToolExecutionRequest, GuardrailRequestParams, Function)")
                        : CompletableFuture.completedFuture(input.failure()))
                .whenComplete((execution, error) -> {
                    if (error != null) {
                        result.completeExceptionally(unwrapCompletionException(error));
                    } else {
                        result.complete(execution);
                    }
                });

        return result;
    }

    /**
     * Runs the input guardrails of a call, blocking. A fatal failure throws a
     * {@link ToolInputGuardrailException}, and a
     * {@link ToolArgumentsException} thrown by an input guardrail is thrown as is, as
     * {@link ToolGuardrailService#executeGuardrails(ToolKey, ToolExecutionRequest, GuardrailRequestParams, Function)}
     * does.
     *
     * @param service       the service that bound the tool
     * @param key           the key of the tool
     * @param call          the call of the LLM
     * @param requestParams the parameters of the guardrail requests
     * @return what the input guardrails decided
     */
    public static GuardedToolInput guardInput(
            ToolGuardrailService service,
            ToolKey key,
            ToolExecutionRequest call,
            GuardrailRequestParams requestParams) {
        var inputResult = service.hasInputGuardrails(key)
                ? service.executeInputGuardrails(key, inputRequest(key, call, requestParams))
                : ToolInputGuardrailResult.success();
        return inputOutcome(inputResult, call);
    }

    /**
     * Non-blocking counterpart of {@link #guardInput(ToolGuardrailService, ToolKey, ToolExecutionRequest,
     * GuardrailRequestParams)}. Nothing is thrown: every failure fails the returned future, and canceling it cancels
     * the guardrails in flight.
     */
    public static CompletableFuture<GuardedToolInput> guardInputAsync(
            ToolGuardrailService service,
            ToolKey key,
            ToolExecutionRequest call,
            GuardrailRequestParams requestParams) {
        return failOnThrow(() -> {
            if (!service.hasInputGuardrails(key)) {
                return CompletableFuture.completedFuture(inputOutcome(ToolInputGuardrailResult.success(), call));
            }
            CompletableFuture<ToolInputGuardrailResult> inputResult = failOnThrow(
                    service,
                    "executeInputGuardrailsAsync(ToolKey, ToolInputGuardrailRequest)",
                    () -> service.executeInputGuardrailsAsync(key, inputRequest(key, call, requestParams)));
            // composed on the future of the service, so that what follows starts in its continuation, as in
            // ToolGuardrailService#executeGuardrailsAsync
            CompletableFuture<GuardedToolInput> outcome =
                    inputResult.thenCompose(result -> CompletableFuture.completedFuture(inputOutcome(result, call)));
            propagateCancellation(outcome, inputResult);
            return outcome;
        });
    }

    private static GuardedToolInput inputOutcome(ToolInputGuardrailResult inputResult, ToolExecutionRequest call) {
        var effectiveRequest = effectiveRequest(inputResult, call);
        return inputResult.isSuccess()
                ? GuardedToolInput.passed(effectiveRequest)
                : GuardedToolInput.rejected(guardedExecution(
                        effectiveRequest,
                        errorResult(inputResult.failureMessage()),
                        Optional.of(ToolGuardrailStage.INPUT)));
    }

    /**
     * Runs a call that passed its input guardrails, blocking: {@code tool} with the call as the input guardrails left
     * it, then the output guardrails, and adds the arguments rewrite note when an input guardrail changed a value the
     * LLM sent. A fatal output failure throws a {@link ToolOutputGuardrailException}, and an
     * exception thrown by {@code tool} propagates as is.
     *
     * @param service        the service that bound the tool
     * @param key            the key of the tool
     * @param call           the call of the LLM, for the arguments rewrite note
     * @param guardedRequest the call as the input guardrails left it (see
     *                       {@link GuardedToolInput#toolExecutionRequest()})
     * @param requestParams  the parameters of the guardrail requests
     * @param tool           executes the tool for the request it is given and returns its result
     * @return the request the tool ran with, and the result to send to the LLM
     */
    public static GuardedToolExecution executeToolAndOutputGuardrails(
            ToolGuardrailService service,
            ToolKey key,
            ToolExecutionRequest call,
            ToolExecutionRequest guardedRequest,
            GuardrailRequestParams requestParams,
            Function<ToolExecutionRequest, ToolExecutionResult> tool) {
        boolean outputGuardrails = service.hasOutputGuardrails(key); // checks the key before the tool runs
        int maxAttempts = maxAttempts(service, key);
        for (int attempt = 1; ; attempt++) {
            var toolResult = tool.apply(guardedRequest);
            if (!outputGuardrails) {
                return withArgumentsRewriteNote(
                        service, guardedExecution(guardedRequest, toolResult, toolResult), call);
            }
            var guardrailRequest = outputRequest(key, guardedRequest, toolResult, requestParams);
            var outputResult = service.executeOutputGuardrails(key, guardrailRequest);
            if (outputResult.isSuccess() || attempt >= maxAttempts) {
                return withArgumentsRewriteNote(
                        service,
                        guardedExecution(
                                guardedRequest, toolResult, guardedResult(outputResult, guardrailRequest, toolResult)),
                        call);
            }
        }
    }

    /**
     * How many times the tool runs for one call, including the first run: {@link ToolOutputGuardrailsConfig#maxAttempts()}
     * for an idempotent tool whose output guardrails reject its result with a non-fatal failure, once otherwise.
     */
    private static int maxAttempts(ToolGuardrailService service, ToolKey key) {
        return isIdempotent(key.toolSpecification())
                ? Math.max(
                        1,
                        ensureNotNull(service.toolOutputGuardrailsConfig(), "toolOutputGuardrailsConfig")
                                .maxAttempts())
                : 1;
    }

    private static boolean isIdempotent(ToolSpecification toolSpecification) {
        return toolSpecification.metadata() != null
                && Boolean.TRUE.equals(toolSpecification.metadata().get(ToolSpecification.METADATA_IDEMPOTENT));
    }

    /**
     * Non-blocking counterpart of {@link #executeToolAndOutputGuardrails(ToolGuardrailService, ToolKey,
     * ToolExecutionRequest, ToolExecutionRequest, GuardrailRequestParams, Function)}. Nothing is thrown: every failure
     * fails the returned future, and canceling it cancels the tool or the output guardrails in flight; once it is
     * canceled, no further stage starts. Nothing moves to another thread: {@code tool} is started on the calling
     * thread.
     */
    public static CompletableFuture<GuardedToolExecution> executeToolAndOutputGuardrailsAsync(
            ToolGuardrailService service,
            ToolKey key,
            ToolExecutionRequest call,
            ToolExecutionRequest guardedRequest,
            GuardrailRequestParams requestParams,
            Function<ToolExecutionRequest, CompletableFuture<ToolExecutionResult>> tool) {
        var result = new CompletableFuture<GuardedToolExecution>();
        var inFlight = new AtomicReference<CompletableFuture<?>>();

        result.whenComplete((ignored, error) -> {
            if (result.isCancelled()) {
                Optional.ofNullable(inFlight.get()).ifPresent(stage -> stage.cancel(true));
            }
        });

        failOnThrow(() ->
                        toolAndOutputStages(service, key, call, guardedRequest, requestParams, tool, result, inFlight))
                .whenComplete((execution, error) -> {
                    if (error != null) {
                        result.completeExceptionally(unwrapCompletionException(error));
                    } else {
                        result.complete(execution);
                    }
                });

        return result;
    }

    /**
     * Runs the tool, then the output guardrails, as stages of {@code execution}: once it is canceled, no further stage
     * starts, and the stage in flight is in {@code inFlight}.
     */
    static CompletableFuture<GuardedToolExecution> toolAndOutputStages(
            ToolGuardrailService service,
            ToolKey key,
            ToolExecutionRequest call,
            ToolExecutionRequest guardedRequest,
            GuardrailRequestParams requestParams,
            Function<ToolExecutionRequest, CompletableFuture<ToolExecutionResult>> tool,
            CompletableFuture<?> execution,
            AtomicReference<CompletableFuture<?>> inFlight) {
        service.hasOutputGuardrails(key); // checks the key before the tool runs
        return toolAndOutputAttempts(
                        service,
                        key,
                        guardedRequest,
                        requestParams,
                        tool,
                        execution,
                        inFlight,
                        1,
                        maxAttempts(service, key))
                .thenApply(guarded -> withArgumentsRewriteNote(service, guarded, call));
    }

    /**
     * Runs the tool, then its output guardrails, and runs the tool again while the guardrails reject its result with a
     * non-fatal failure and {@code attempt} is below {@code maxAttempts}.
     */
    private static CompletableFuture<GuardedToolExecution> toolAndOutputAttempts(
            ToolGuardrailService service,
            ToolKey key,
            ToolExecutionRequest request,
            GuardrailRequestParams requestParams,
            Function<ToolExecutionRequest, CompletableFuture<ToolExecutionResult>> tool,
            CompletableFuture<?> execution,
            AtomicReference<CompletableFuture<?>> inFlight,
            int attempt,
            int maxAttempts) {
        return startStage(execution, inFlight, () -> tool.apply(request), tool, "apply(ToolExecutionRequest)")
                .thenCompose(toolResult -> {
                    if (!service.hasOutputGuardrails(key)) {
                        return CompletableFuture.completedFuture(guardedExecution(request, toolResult, toolResult));
                    }
                    var guardrailRequest = outputRequest(key, request, toolResult, requestParams);
                    return startStage(
                                    execution,
                                    inFlight,
                                    () -> service.executeOutputGuardrailsAsync(key, guardrailRequest),
                                    service,
                                    "executeOutputGuardrailsAsync(ToolKey, ToolOutputGuardrailRequest)")
                            .thenCompose(outputResult -> outputResult.isSuccess() || attempt >= maxAttempts
                                    ? CompletableFuture.completedFuture(guardedExecution(
                                            request,
                                            toolResult,
                                            guardedResult(outputResult, guardrailRequest, toolResult)))
                                    : toolAndOutputAttempts(
                                            service,
                                            key,
                                            request,
                                            requestParams,
                                            tool,
                                            execution,
                                            inFlight,
                                            attempt + 1,
                                            maxAttempts));
                });
    }

    /**
     * Starts a stage of an asynchronous execution, turning anything thrown while starting it into a failed future
     * (and a {@code null} future into one that names {@code method} of {@code target}), and makes it the stage that a
     * cancellation cancels. Once {@code execution} is canceled, no stage starts any more: a cancellation that comes
     * after the previous stage ended, but before this one is the stage in flight, would otherwise cancel nothing.
     */
    static <T> CompletableFuture<T> startStage(
            CompletableFuture<?> execution,
            AtomicReference<CompletableFuture<?>> inFlight,
            Supplier<CompletableFuture<T>> stage,
            Object target,
            String method) {
        CompletableFuture<T> future = execution.isCancelled()
                ? CompletableFuture.failedFuture(new CancellationException())
                : failOnThrow(target, method, stage);
        inFlight.set(future);

        // a cancellation that came after the check above canceled the previous stage, not this one
        if (execution.isCancelled()) {
            future.cancel(true);
        }

        return future;
    }

    private static ToolInputGuardrailRequest inputRequest(
            ToolKey key, ToolExecutionRequest request, GuardrailRequestParams requestParams) {

        return ToolInputGuardrailRequest.builder()
                .toolExecutionRequest(request)
                .toolSpecification(key.toolSpecification())
                .toolSource(key.toolSource())
                .requestParams(requestParams)
                .build();
    }

    private static ToolOutputGuardrailRequest outputRequest(
            ToolKey key,
            ToolExecutionRequest request,
            ToolExecutionResult toolResult,
            GuardrailRequestParams requestParams) {

        return ToolOutputGuardrailRequest.builder()
                .toolExecutionRequest(request)
                .toolSpecification(key.toolSpecification())
                .toolSource(key.toolSource())
                .requestParams(requestParams)
                .resultContents(toolResult.resultContents())
                .isError(toolResult.isError())
                .build();
    }

    /**
     * The request as the input guardrails left it. A rejected call is reported with the arguments as the guardrails
     * before the rejection left them.
     */
    private static ToolExecutionRequest effectiveRequest(
            ToolInputGuardrailResult inputResult, ToolExecutionRequest request) {

        return inputResult
                .rewrittenArguments()
                .map(arguments -> request.toBuilder().arguments(arguments).build())
                .orElse(request);
    }

    /**
     * The result the LLM sees after the output guardrails. The raw {@code result()} is dropped on a rewrite: it no
     * longer matches what the LLM sees. The attributes are kept.
     */
    private static ToolExecutionResult guardedResult(
            ToolOutputGuardrailResult outputResult,
            ToolOutputGuardrailRequest guardrailRequest,
            ToolExecutionResult toolResult) {

        if (!outputResult.isSuccess()) {
            return errorResult(outputResult.failureMessage());
        } else if (outputResult.hasRewrittenResult()) {
            return ToolExecutionResult.builder()
                    .resultContents(outputResult.rewrittenContents(guardrailRequest))
                    .isError(outputResult.rewrittenIsError(guardrailRequest))
                    .attributes(toolResult.attributes())
                    .build();
        }

        return toolResult;
    }

    /**
     * The execution of a call whose tool ran, with the arguments rewrite note when an input guardrail changed the
     * value the LLM sent and the note is enabled: the chat memory keeps the call as the LLM made it, so
     * the note tells the LLM what ran.
     *
     * @param call the call of the LLM
     */
    private static GuardedToolExecution withArgumentsRewriteNote(
            ToolGuardrailService service, GuardedToolExecution execution, ToolExecutionRequest call) {
        var config = service.toolInputGuardrailsConfig();
        return Optional.of(config)
                .filter(ToolInputGuardrailsConfig::isArgumentsRewriteNoteEnabled)
                .flatMap(enabled -> changedArguments(call, execution.toolExecutionRequest()))
                .map(changedArguments -> execution.toBuilder()
                        .argumentsRewriteNote(config.argumentsRewriteNoteTemplate(), changedArguments)
                        .build())
                .orElse(execution);
    }

    /**
     * The values the LLM sent that the tool ran with changed, with their new values (a removed one as {@code null}),
     * as a JSON object, or empty when no value changed. The values are compared parsed, so a rewrite that only changes
     * the spacing or the order of the keys changes nothing. An object argument is compared field by field, at any
     * depth, and only its changed fields are shown, nested where they are nested; a list is compared, and shown, as a
     * whole. A value that a guardrail added is left out: it may be a value the LLM must not see (a tenant or a user id,
     * a token). When the arguments of the LLM cannot be parsed, none changed, so the call gets no note.
     * <p>
     *     A call that no input guardrail rewrote is not parsed at all: its arguments may be malformed JSON, which the
     *     tool and its error handling deal with.
     * </p>
     *
     * @param call     the call of the LLM
     * @param executed the call as the tool ran with it
     */
    private static Optional<String> changedArguments(ToolExecutionRequest call, ToolExecutionRequest executed) {
        return Optional.of(executed)
                .filter(request -> !Objects.equals(request.arguments(), call.arguments()))
                .flatMap(request -> modelArguments(call)
                        // a rewrite is a JSON object (an input guardrail that rewrites to anything else fails), so it
                        // parses
                        .map(modelArguments ->
                                changedValues(modelArguments, ToolArgumentsParser.argumentsAsMap(request.arguments()))))
                .filter(not(Map::isEmpty))
                .map(Json::toJson);
    }

    /**
     * The entries of {@code modelValues} whose values changed in {@code executedValues}, with their new values: for an
     * object that is still an object, only its changed fields.
     */
    private static Map<String, Object> changedValues(Map<?, ?> modelValues, Map<?, ?> executedValues) {
        return modelValues.entrySet().stream()
                .filter(entry -> !executedValues.containsKey(entry.getKey())
                        || isChanged(entry.getValue(), executedValues.get(entry.getKey())))
                .collect(
                        LinkedHashMap::new,
                        (map, entry) -> map.put(
                                String.valueOf(entry.getKey()),
                                changedValue(entry.getValue(), executedValues.get(entry.getKey()))),
                        Map::putAll);
    }

    private static boolean isChanged(@Nullable Object modelValue, @Nullable Object executedValue) {
        return ((modelValue instanceof Map<?, ?> modelObject) && (executedValue instanceof Map<?, ?> executedObject))
                ? modelObject.entrySet().stream()
                        .anyMatch(field -> !executedObject.containsKey(field.getKey())
                                || isChanged(field.getValue(), executedObject.get(field.getKey())))
                : !isSameValue(modelValue, executedValue);
    }

    /**
     * Whether two parsed JSON values are the same: numbers are compared by value, since a guardrail that rewrites the
     * arguments can turn {@code 500} into {@code 500.0} without changing it.
     */
    private static boolean isSameValue(@Nullable Object first, @Nullable Object second) {
        if ((first instanceof Number firstNumber) && (second instanceof Number secondNumber)) {
            return new BigDecimal(firstNumber.toString()).compareTo(new BigDecimal(secondNumber.toString())) == 0;
        } else if ((first instanceof Map<?, ?> firstObject) && (second instanceof Map<?, ?> secondObject)) {
            return firstObject.keySet().equals(secondObject.keySet())
                    && firstObject.entrySet().stream()
                            .allMatch(field -> isSameValue(field.getValue(), secondObject.get(field.getKey())));
        } else if ((first instanceof List<?> firstList) && (second instanceof List<?> secondList)) {
            return (firstList.size() == secondList.size())
                    && IntStream.range(0, firstList.size())
                            .allMatch(i -> isSameValue(firstList.get(i), secondList.get(i)));
        }
        return Objects.equals(first, second);
    }

    private static @Nullable Object changedValue(@Nullable Object modelValue, @Nullable Object executedValue) {
        return ((modelValue instanceof Map<?, ?> modelObject) && (executedValue instanceof Map<?, ?> executedObject))
                ? changedValues(modelObject, executedObject)
                : executedValue;
    }

    /**
     * The arguments of the LLM, parsed, or empty when they cannot be parsed. The parser throws what the JSON codec
     * throws, not only a {@link ToolArgumentsException}.
     */
    private static Optional<Map<String, Object>> modelArguments(ToolExecutionRequest call) {
        Optional<Map<String, Object>> arguments;
        try {
            arguments = Optional.of(ToolArgumentsParser.argumentsAsMap(call.arguments()));
        } catch (RuntimeException unparseable) {
            arguments = Optional.empty();
        }
        return arguments;
    }

    private static GuardedToolExecution guardedExecution(
            ToolExecutionRequest request, ToolExecutionResult result, Optional<ToolGuardrailStage> failedStage) {
        return GuardedToolExecution.builder()
                .toolExecutionRequest(request)
                .result(result)
                .failedStage(failedStage.orElse(null))
                .build();
    }

    /**
     * The execution of a call whose tool ran. The output guardrails return the result of the tool itself when they
     * keep it, and a new one when they replace it.
     */
    private static GuardedToolExecution guardedExecution(
            ToolExecutionRequest request, ToolExecutionResult toolResult, ToolExecutionResult guardedResult) {
        return GuardedToolExecution.builder()
                .toolExecutionRequest(request)
                .result(guardedResult)
                .failedStage(failedOutputStage(toolResult, guardedResult).orElse(null))
                .resultReplaced(guardedResult != toolResult)
                .build();
    }

    /**
     * The output stage failed the call when its guardrails turned the successful result of the tool into an error
     * result. A tool that failed on its own did not fail because of a guardrail, whatever the guardrails then did
     * with its error result.
     */
    private static Optional<ToolGuardrailStage> failedOutputStage(
            ToolExecutionResult toolResult, ToolExecutionResult guardedResult) {
        return (guardedResult.isError() && !toolResult.isError())
                ? Optional.of(ToolGuardrailStage.OUTPUT)
                : Optional.empty();
    }

    private static ToolExecutionResult errorResult(String message) {
        return ToolExecutionResult.builder().isError(true).resultText(message).build();
    }
}
