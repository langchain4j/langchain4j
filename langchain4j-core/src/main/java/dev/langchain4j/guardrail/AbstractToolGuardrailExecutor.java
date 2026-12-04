package dev.langchain4j.guardrail;

import static dev.langchain4j.internal.Exceptions.unwrapCompletionException;

import dev.langchain4j.Internal;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.guardrail.config.GuardrailsConfig;
import dev.langchain4j.guardrail.config.ToolInputGuardrailsConfig;
import dev.langchain4j.guardrail.config.ToolOutputGuardrailsConfig;
import dev.langchain4j.internal.CancellationChain;
import dev.langchain4j.observability.api.event.GuardrailExecutedEvent;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

/**
 * Base class of the {@link GuardrailExecutor}s of tool guardrails, which share the same semantics:
 * <ul>
 *     <li>the guardrails run once, with no retry or reprompt;</li>
 *     <li>a non-fatal failure is <strong>returned</strong>, not thrown, so that the caller can turn it into an
 *     error tool result. By default the chain keeps running and the failures are aggregated. When
 *     {@link ToolInputGuardrailsConfig#stopOnFirstFailure()} or
 *     {@link ToolOutputGuardrailsConfig#stopOnFirstFailure()} is enabled, the chain stops after the first
 *     non-fatal failure;</li>
 *     <li>a fatal failure stops the chain and is thrown (async: fails the future) as the
 *     {@link GuardrailException} created by {@link #createGuardrailException(String, Throwable)}, which names the
 *     tool in its message and carries the tool call it stopped ({@code toolExecutionRequest()}). This covers a fatal
 *     result, a guardrail that throws, and, for the input guardrails, a rewrite to something that is not a JSON
 *     object.</li>
 * </ul>
 *
 * @param <C>
 *            The type of {@link GuardrailsConfig} to use for configuration
 * @param <P>
 *            The type of {@link GuardrailRequest} to validate
 * @param <R>
 *            The type of {@link GuardrailResult} to return
 * @param <G>
 *            The type of {@link Guardrail}s being executed
 * @param <E> The type of {@link GuardrailExecutedEvent} to be fired
 * @param <F>
 *            The type of {@link GuardrailResult.Failure} to return
 * @since 1.25.0
 */
@Internal
public abstract sealed class AbstractToolGuardrailExecutor<
                C extends GuardrailsConfig,
                P extends GuardrailRequest<P>,
                R extends GuardrailResult<R>,
                G extends Guardrail<P, R>,
                E extends GuardrailExecutedEvent<P, R, G>,
                F extends GuardrailResult.Failure>
        extends AbstractGuardrailExecutor<C, P, R, G, E, F>
        permits ToolInputGuardrailExecutor, ToolOutputGuardrailExecutor {

    protected AbstractToolGuardrailExecutor(C config, List<G> guardrails) {
        super(config, guardrails);
    }

    @Override
    protected boolean stopAfterNonFatalFailure() {
        var config = config();
        if (config instanceof ToolInputGuardrailsConfig inputConfig) {
            return inputConfig.stopOnFirstFailure();
        }
        if (config instanceof ToolOutputGuardrailsConfig outputConfig) {
            return outputConfig.stopOnFirstFailure();
        }
        return false;
    }

    /**
     * Executes the guardrails on the given request.
     *
     * @param request The request to validate
     * @return The result of the validation. A non-fatal failure is returned, not thrown.
     * @throws GuardrailException If a guardrail returned a fatal failure, or threw
     */
    @Override
    public R execute(P request) {
        var result = executeGuardrails(request);
        throwIfFatal(request, result);
        return result;
    }

    /**
     * Non-blocking counterpart of {@link #execute(GuardrailRequest)}. A fatal failure completes the future
     * exceptionally with a {@link GuardrailException}.
     */
    @Override
    public CompletableFuture<R> executeAsync(P request) {
        return executeGuardrailsAsyncAndFinish(request, result -> {
            throwIfFatal(request, result);
            return result;
        });
    }

    private void throwIfFatal(P request, R result) {
        if (result.isFatal()) {
            throw withToolCall(
                    createGuardrailException(result.toString(), result.getFirstFailureException()),
                    validatedCall(request, result));
        }
    }

    /**
     * Records on the exception of a guardrail that threw the tool call it validated.
     */
    @Override
    protected R validate(P request, G guardrail) {
        try {
            return super.validate(request, guardrail);
        } catch (GuardrailException e) {
            throw withToolCall(e, toolCallOf(request));
        }
    }

    /**
     * Non-blocking counterpart of {@link #validate(GuardrailRequest, Guardrail)}.
     */
    @Override
    protected CompletableFuture<R> validateAsync(P request, G guardrail, CancellationChain chain) {
        return super.validateAsync(request, guardrail, chain).handle((result, error) -> {
            if (error != null) {
                var cause = unwrapCompletionException(error);
                throw (cause instanceof GuardrailException e)
                        ? new CompletionException(withToolCall(e, toolCallOf(request)))
                        : ((error instanceof CompletionException completion)
                                ? completion
                                : new CompletionException(cause));
            }
            return result;
        });
    }

    /**
     * The tool call that the failing guardrail of a fatal result validated: for the input guardrails, the call with
     * the arguments the guardrails before it rewrote, otherwise the call of the request.
     */
    private ToolExecutionRequest validatedCall(P request, R result) {
        var call = toolCallOf(request);
        return Optional.of(result)
                .filter(ToolInputGuardrailResult.class::isInstance)
                .map(ToolInputGuardrailResult.class::cast)
                .flatMap(ToolInputGuardrailResult::rewrittenArguments)
                .map(arguments -> call.toBuilder().arguments(arguments).build())
                .orElse(call);
    }

    private static ToolExecutionRequest toolCallOf(GuardrailRequest<?> request) {
        return (request instanceof ToolInputGuardrailRequest inputRequest)
                ? inputRequest.toolExecutionRequest()
                : ((ToolOutputGuardrailRequest) request).toolExecutionRequest();
    }

    static GuardrailException withToolCall(GuardrailException exception, ToolExecutionRequest call) {
        var message = "Tool '%s': %s".formatted(call.name(), exception.getMessage());
        GuardrailException withCall = exception;
        if ((exception instanceof ToolInputGuardrailException input)
                && input.toolExecutionRequest().isEmpty()) {
            withCall = input.withToolExecutionRequest(message, call);
        } else if ((exception instanceof ToolOutputGuardrailException output)
                && output.toolExecutionRequest().isEmpty()) {
            withCall = output.withToolExecutionRequest(message, call);
        }
        return withCall;
    }
}
