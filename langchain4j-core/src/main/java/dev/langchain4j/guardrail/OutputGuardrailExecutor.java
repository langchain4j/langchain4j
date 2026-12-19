package dev.langchain4j.guardrail;

import static dev.langchain4j.guardrail.OutputGuardrailResult.successWith;
import static dev.langchain4j.internal.CompletableFutureUtils.failOnThrow;
import static dev.langchain4j.internal.Exceptions.unwrapCompletionException;
import static dev.langchain4j.observability.api.event.OutputGuardrailExecutedEvent.OutputGuardrailExecutedEventBuilder;

import dev.langchain4j.Internal;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.guardrail.OutputGuardrailResult.Failure;
import dev.langchain4j.guardrail.config.OutputGuardrailsConfig;
import dev.langchain4j.internal.CancellationChain;
import dev.langchain4j.internal.CurrentInvocation;
import dev.langchain4j.memory.ChatMemory;
import dev.langchain4j.model.chat.ChatExchange;
import dev.langchain4j.observability.api.event.OutputGuardrailExecutedEvent;
import dev.langchain4j.spi.guardrail.OutputGuardrailExecutorBuilderFactory;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.ServiceLoader;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * The {@link GuardrailExecutor} for {@link OutputGuardrail}s.
 * <p>
 *     When executing output guardrails, if any {@link OutputGuardrail} triggers a reprompt or retry,
 *     the new response has to go back through the entire chain of output guardrails to ensure the new response
 *     passes all the output guardrails.
 * </p>
 */
public non-sealed class OutputGuardrailExecutor
        extends AbstractGuardrailExecutor<
                OutputGuardrailsConfig,
                OutputGuardrailRequest,
                OutputGuardrailResult,
                OutputGuardrail,
                OutputGuardrailExecutedEvent,
                Failure> {

    public static final String MAX_RETRIES_MESSAGE_TEMPLATE = """
            Output validation failed. The guardrails have reached the maximum number of retries.
            Guardrail messages:

            %s
            """;

    private final Function<OutputGuardrailRequest, CompletableFuture<OutputGuardrailResult>> tokenStreamValidation;

    protected OutputGuardrailExecutor(OutputGuardrailsConfig config, List<OutputGuardrail> guardrails) {
        super(config, guardrails);
        // Framework subclasses can override execute() to own the entire retry loop.
        this.tokenStreamValidation = request -> failOnThrow(() -> CompletableFuture.completedFuture(execute(request)));
    }

    private OutputGuardrailExecutor(OutputGuardrailExecutorBuilder builder) {
        super(builder.config(), builder.guardrails());
        this.tokenStreamValidation = this::validateTokenStreamOutput;
    }

    /**
     * Executes the {@link OutputGuardrail}s on the given {@link OutputGuardrailRequest}.
     *
     * @param request     The {@link OutputGuardrailRequest} to validate
     * @return The {@link OutputGuardrailResult} of the validation
     */
    @Override
    public OutputGuardrailResult execute(OutputGuardrailRequest request) {
        var current = request;
        for (int remaining = maxAttempts(); ; remaining--) {
            var result = validateAttempt(request, current, remaining);
            if (result.isSuccess()) {
                return result;
            }
            var exchange = current.chatExecutor()
                    .exchange(retryMessages(current, result));
            current = nextRequest(request, exchange);
        }
    }

    /**
     * Runs synchronous output guardrails and memory operations for TokenStream with concurrent tools.
     * The built-in builder allows a retry to finish asynchronously. Existing subclasses retain their
     * {@link #execute(OutputGuardrailRequest)} behavior unless they override this method.
     *
     * @since 1.26.0
     */
    @Internal
    public CompletableFuture<OutputGuardrailResult> executeWithAsyncReprompts(OutputGuardrailRequest request) {
        return tokenStreamValidation.apply(request);
    }

    private CompletableFuture<OutputGuardrailResult> validateTokenStreamOutput(OutputGuardrailRequest request) {
        var result = new CompletableFuture<OutputGuardrailResult>();
        var cancellation = new CancellationChain(result);
        var attempts = failOnThrow(() -> validateWithAsyncReprompts(request, request, maxAttempts(), cancellation));
        return completeAfterAttempts(result, attempts);
    }

    private CompletableFuture<OutputGuardrailResult> validateWithAsyncReprompts(
            OutputGuardrailRequest original,
            OutputGuardrailRequest current,
            int remaining,
            CancellationChain cancellation) {
        while (!cancellation.cancelled()) {
            var result = validateAttempt(original, current, remaining);
            if (result.isSuccess()) {
                return CompletableFuture.completedFuture(result);
            }
            // The caller may have canceled while the guardrails were running.
            if (cancellation.cancelled()) {
                break;
            }
            var exchange = cancellation.track(current.chatExecutor()
                    .exchangeAsync(retryMessages(current, result)));
            remaining--;
            if (!exchange.isDone()) {
                int attemptsLeft = remaining;
                return exchange.thenCompose(answer -> validateWithAsyncReprompts(
                        original, nextRequest(original, answer), attemptsLeft, cancellation));
            }
            // Only read completed exchanges here. Inline retries need no recursive continuation.
            current = nextRequest(original, exchange.join());
        }
        return CompletableFuture.failedFuture(new CancellationException());
    }

    private int maxAttempts() {
        var retries = config().maxRetries();
        return (retries < 0) ? OutputGuardrailsConfig.MAX_RETRIES_DEFAULT : Math.max(1, retries);
    }

    private OutputGuardrailResult validateAttempt(
            OutputGuardrailRequest original, OutputGuardrailRequest current, int remaining) {
        var result = rewriteResult(original, current, executeGuardrails(current));
        if (result.isSuccess()) {
            return result;
        } else if (!result.isRetry()) {
            removeViolatingMessageIfRequested(result, original);
            throw new OutputGuardrailException(result.toString(), result.getFirstFailureException(), result);
        } else if (remaining == 1) {
            var failureMessages = result.failures().stream()
                    .map(GuardrailResult.Failure::message)
                    .collect(Collectors.joining(System.lineSeparator()));
            removeViolatingMessageIfRequested(result, original);
            throw new OutputGuardrailException(MAX_RETRIES_MESSAGE_TEMPLATE.formatted(failureMessages), null, result);
        } else {
            return result;
        }
    }

    private List<ChatMessage> retryMessages(OutputGuardrailRequest request, OutputGuardrailResult result) {
        var invocation = invocationContextOf(request);
        var messages = Optional.ofNullable(request.requestParams().chatMemory())
                .map(memory -> CurrentInvocation.callWith(invocation, memory::messages))
                .map(ArrayList::new)
                .orElseGet(ArrayList::new);
        result.getReprompt().map(UserMessage::from).ifPresent(messages::add);
        return messages;
    }

    private static OutputGuardrailRequest nextRequest(OutputGuardrailRequest original, ChatExchange exchange) {
        return OutputGuardrailRequest.builder()
                .responseFromLLM(exchange.response())
                .chatExecutor(original.chatExecutor())
                .requestParams(original.requestParams())
                .chatRequest(exchange.request())
                .build();
    }

    /**
     * Non-blocking counterpart of {@link #execute(OutputGuardrailRequest)}. Runs the same reprompt/retry loop, but
     * the per-attempt model re-call goes through {@link ChatExecutor#executeAsync(java.util.List)} so the calling
     * thread is never blocked while the model produces the reprompted response.
     */
    @Override
    public CompletableFuture<OutputGuardrailResult> executeAsync(OutputGuardrailRequest request) {
        var maxAttempts = maxAttempts();
        CompletableFuture<OutputGuardrailResult> result = new CompletableFuture<>();
        CancellationChain chain = new CancellationChain(result);
        return completeAfterAttempts(result, attemptAsync(request, request, 0, maxAttempts, chain));
    }

    private static CompletableFuture<OutputGuardrailResult> completeAfterAttempts(
            CompletableFuture<OutputGuardrailResult> result, CompletableFuture<OutputGuardrailResult> attempts) {
        attempts.whenComplete((attemptResult, error) -> {
            if (error != null) {
                result.completeExceptionally(unwrapCompletionException(error));
            } else {
                result.complete(attemptResult);
            }
        });
        return result;
    }

    private CompletableFuture<OutputGuardrailResult> attemptAsync(
            OutputGuardrailRequest request,
            OutputGuardrailRequest accumulatedRequest,
            int attempt,
            int maxAttempts,
            CancellationChain chain) {

        return executeGuardrailsAsync(accumulatedRequest, chain).thenCompose(rawResult -> {
            var result = rewriteResult(request, accumulatedRequest, rawResult);

            if (result.isSuccess()) {
                return CompletableFuture.completedFuture(result);
            }

            if (!result.isRetry()) {
                return removeViolatingMessageIfRequestedAsync(result, request)
                        .thenCompose(ignored -> CompletableFuture.<OutputGuardrailResult>failedFuture(
                                new OutputGuardrailException(
                                        result.toString(), result.getFirstFailureException(), result)));
            }

            var nextAttempt = attempt + 1;
            if (nextAttempt < maxAttempts) {
                ChatMemory memory = accumulatedRequest.requestParams().chatMemory();
                CompletableFuture<List<ChatMessage>> memoryMessages = memory != null
                        ? chain.track(CurrentInvocation.callWith(
                                invocationContextOf(accumulatedRequest), memory::messagesAsync))
                        : CompletableFuture.completedFuture(new ArrayList<>());
                return memoryMessages.thenCompose(currentMessages -> {
                    var chatMessages = new ArrayList<>(currentMessages);
                    result.getReprompt().map(UserMessage::from).ifPresent(chatMessages::add);

                    return chain.track(accumulatedRequest.chatExecutor().exchangeAsync(chatMessages))
                            .thenCompose(exchange -> {
                                var nextRequest = nextRequest(request, exchange);
                                return attemptAsync(request, nextRequest, nextAttempt, maxAttempts, chain);
                            });
                });
            }

            var failureMessages = result.failures().stream()
                    .map(GuardrailResult.Failure::message)
                    .collect(Collectors.joining(System.lineSeparator()));

            return removeViolatingMessageIfRequestedAsync(result, request)
                    .thenCompose(ignored -> CompletableFuture.<OutputGuardrailResult>failedFuture(
                            new OutputGuardrailException(
                                    MAX_RETRIES_MESSAGE_TEMPLATE.formatted(failureMessages), null, result)));
        });
    }

    /**
     * Non-blocking counterpart of {@link #removeViolatingMessageIfRequested(OutputGuardrailResult, OutputGuardrailRequest)}:
     * reads and replaces the chat memory via {@code messagesAsync}/{@code setAsync} instead of the blocking
     * {@code messages()}/{@code clear()}, so it never blocks the delivery thread on the async/reactive paths.
     */
    private CompletableFuture<Void> removeViolatingMessageIfRequestedAsync(
            OutputGuardrailResult result, OutputGuardrailRequest request) {
        if (!result.shouldRemoveViolatingMessage()) {
            return CompletableFuture.completedFuture(null);
        }
        ChatMemory memory = request.requestParams().chatMemory();
        if (memory == null) {
            return CompletableFuture.completedFuture(null);
        }
        var invocationContext = invocationContextOf(request);
        return CurrentInvocation.callWith(invocationContext, memory::messagesAsync).thenCompose(current -> {
            var messages = new ArrayList<>(current);
            var it = messages.listIterator(messages.size());
            while (it.hasPrevious()) {
                ChatMessage msg = it.previous();
                if (msg instanceof AiMessage) {
                    it.remove();
                    break;
                }
            }
            return CurrentInvocation.callWith(invocationContext, () -> memory.setAsync(messages));
        });
    }

    private void removeViolatingMessageIfRequested(OutputGuardrailResult result, OutputGuardrailRequest request) {
        if (!result.shouldRemoveViolatingMessage()) {
            return;
        }
        ChatMemory memory = request.requestParams().chatMemory();
        if (memory == null) {
            return;
        }
        // Remove the last AiMessage — the one that failed the guardrail
        CurrentInvocation.callWith(invocationContextOf(request), () -> {
            removeLastAiMessage(memory);
            return null;
        });
    }

    private static void removeLastAiMessage(ChatMemory memory) {
        var messages = new java.util.ArrayList<>(memory.messages());
        var it = messages.listIterator(messages.size());
        while (it.hasPrevious()) {
            ChatMessage msg = it.previous();
            if (msg instanceof AiMessage) {
                it.remove();
                break;
            }
        }
        memory.clear();
        messages.forEach(memory::add);
    }

    private OutputGuardrailResult rewriteResult(
            OutputGuardrailRequest originalRequest,
            OutputGuardrailRequest validatedRequest,
            OutputGuardrailResult result) {
        if (result.isSuccess() && !result.hasRewrittenResult()) {
            String originalText = originalRequest.responseFromLLM().aiMessage().text();
            String validatedText =
                    validatedRequest.responseFromLLM().aiMessage().text();
            if (!originalText.equals(validatedText)) {
                // The text validated by the output guardrail is different form the original one because of a
                // successful reprompt, so we need to create a new success result with the new text
                return successWith(
                        originalRequest.responseFromLLM().aiMessage().withText(validatedText),
                        result.successfulResult());
            }
        }
        return result;
    }

    /**
     * Creates a failure result from some {@link Failure}s.
     * @param failures The failures
     * @return A {@link OutputGuardrailResult} containing the failures
     */
    @Override
    protected OutputGuardrailResult createFailure(List<Failure> failures) {
        return OutputGuardrailResult.failure(failures);
    }

    /**
     * Creates a success result.
     * @return A {@link OutputGuardrailResult} representing success
     */
    @Override
    protected OutputGuardrailResult createSuccess() {
        return OutputGuardrailResult.success();
    }

    @Override
    protected OutputGuardrailException createGuardrailException(String message, Throwable cause) {
        return new OutputGuardrailException(message, cause);
    }

    /**
     * Composes the results like {@link AbstractGuardrailExecutor#composeResult(GuardrailResult, GuardrailResult)},
     * additionally keeping the result object when the newer result succeeded without a rewrite: the object
     * attached by the newer result wins, otherwise the one attached by the older result is preserved.
     */
    @Override
    protected OutputGuardrailResult composeResult(OutputGuardrailResult oldResult, OutputGuardrailResult newResult) {
        var composedResult = super.composeResult(oldResult, newResult);

        if (oldResult.isSuccess() && newResult.isSuccess() && !newResult.hasRewrittenResult()) {
            var successfulResult =
                    Optional.ofNullable(newResult.successfulResult()).orElseGet(oldResult::successfulResult);
            return composedResult.withSuccessfulResult(successfulResult);
        }

        return composedResult;
    }

    @Override
    protected OutputGuardrailResult handleFatalResult(
            OutputGuardrailResult accumulatedResult, OutputGuardrailResult result) {
        return accumulatedResult.hasRewrittenResult() ? result.blockRetry() : result;
    }

    @Override
    protected OutputGuardrailExecutedEventBuilder createEmptyObservabilityEventBuilderInstance() {
        return OutputGuardrailExecutedEvent.builder();
    }

    /**
     * Creates a new instance of {@link OutputGuardrailExecutorBuilder}.
     * The builder is used to construct and configure instances of {@link OutputGuardrailExecutorBuilder}.
     * @return A new {@link OutputGuardrailExecutorBuilder} instance.
     */
    public static OutputGuardrailExecutorBuilder builder() {
        return ServiceLoader.load(OutputGuardrailExecutorBuilderFactory.class)
                .findFirst()
                .map(OutputGuardrailExecutorBuilderFactory::getBuilder)
                .orElseGet(OutputGuardrailExecutorBuilder::new);
    }

    /**
     * Builder class for constructing instances of {@link OutputGuardrailExecutor}.
     *
     * This builder allows configuration of an {@link OutputGuardrailExecutor} by specifying the associated configuration
     * type ({@link OutputGuardrailsConfig}) and the output guardrails to be executed.
     *
     * Extends {@link GuardrailExecutorBuilder} for the specific types:
     * - Configuration type: {@link OutputGuardrailsConfig}
     * - Result type: {@link OutputGuardrailResult}
     * - Parameter type: {@link OutputGuardrailRequest}
     * - Guardrail type: {@link OutputGuardrail}
     *
     * Provides the {@code build()} method to create an {@link OutputGuardrailExecutor} instance.
     */
    public static non-sealed class OutputGuardrailExecutorBuilder
            extends GuardrailExecutorBuilder<
                    OutputGuardrailsConfig,
                    OutputGuardrailResult,
                    OutputGuardrailRequest,
                    OutputGuardrail,
                    OutputGuardrailExecutedEvent,
                    OutputGuardrailExecutorBuilder> {

        protected OutputGuardrailExecutorBuilder() {
            super(OutputGuardrailsConfig.builder().build());
        }

        @Override
        public OutputGuardrailExecutor build() {
            return new OutputGuardrailExecutor(this);
        }
    }
}
