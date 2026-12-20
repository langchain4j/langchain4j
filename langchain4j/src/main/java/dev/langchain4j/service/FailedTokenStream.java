package dev.langchain4j.service;

import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;

import dev.langchain4j.internal.CurrentInvocation;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.PartialResponse;
import dev.langchain4j.model.chat.response.PartialResponseContext;
import dev.langchain4j.model.chat.response.PartialThinking;
import dev.langchain4j.model.chat.response.PartialThinkingContext;
import dev.langchain4j.model.chat.response.PartialToolCall;
import dev.langchain4j.model.chat.response.PartialToolCallContext;
import dev.langchain4j.rag.content.Content;
import dev.langchain4j.service.tool.BeforeToolExecution;
import dev.langchain4j.service.tool.ToolExecution;
import dev.langchain4j.service.tool.policy.ToolApprovalRequest;
import java.util.List;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * The {@link TokenStream} of an invocation that failed before its stream could start, for example because an input
 * guardrail failed, the retrieval augmentor failed, a tool provider gave two tools with the same name, or the
 * conversation waits for tool call approvals: {@link #start()} gives the failure to the error handler, the same way a
 * stream reports a failure while it runs, and throws what the error handler throws. With {@link #ignoreErrors()},
 * {@link #start()} throws the failure: nothing can take it. Like any {@link TokenStream}, {@link #start()} throws an
 * {@link IllegalConfigurationException} instead when not exactly one of {@link #onError(Consumer)} and
 * {@link #ignoreErrors()} was called; the failure is then added to it as a suppressed exception.
 */
final class FailedTokenStream implements TokenStream {

    private final Throwable failure;
    private Consumer<Throwable> errorHandler;
    private int onErrorInvoked;
    private int ignoreErrorsInvoked;

    FailedTokenStream(Throwable failure) {
        this.failure = ensureNotNull(failure, "failure");
    }

    @Override
    public TokenStream onPartialResponse(Consumer<String> partialResponseHandler) {
        return this;
    }

    @Override
    public TokenStream onPartialResponseWithContext(BiConsumer<PartialResponse, PartialResponseContext> handler) {
        return this;
    }

    @Override
    public TokenStream onPartialThinking(Consumer<PartialThinking> partialThinkingHandler) {
        return this;
    }

    @Override
    public TokenStream onPartialThinkingWithContext(BiConsumer<PartialThinking, PartialThinkingContext> handler) {
        return this;
    }

    @Override
    public TokenStream onPartialToolCall(Consumer<PartialToolCall> partialToolCallHandler) {
        return this;
    }

    @Override
    public TokenStream onPartialToolCallWithContext(BiConsumer<PartialToolCall, PartialToolCallContext> handler) {
        return this;
    }

    @Override
    public TokenStream onRetrieved(Consumer<List<Content>> contentHandler) {
        return this;
    }

    @Override
    public TokenStream onIntermediateResponse(Consumer<ChatResponse> intermediateResponseHandler) {
        return this;
    }

    @Override
    public TokenStream beforeToolExecution(Consumer<BeforeToolExecution> beforeToolExecutionHandler) {
        return this;
    }

    @Override
    public TokenStream onUnmappedRawEvent(Consumer<Object> rawEventHandler) {
        return this;
    }

    @Override
    public TokenStream onToolExecuted(Consumer<ToolExecution> toolExecuteHandler) {
        return this;
    }

    @Override
    public TokenStream onCompleteResponse(Consumer<ChatResponse> completeResponseHandler) {
        return this;
    }

    @Override
    public TokenStream onToolApprovalRequested(Consumer<ToolApprovalRequest> toolApprovalRequestedHandler) {
        ensureNotNull(toolApprovalRequestedHandler, "toolApprovalRequestedHandler");
        return this;
    }

    @Override
    public TokenStream onCancelled(Runnable cancelledHandler) {
        return this;
    }

    @Override
    public TokenStream onError(Consumer<Throwable> errorHandler) {
        this.errorHandler = errorHandler;
        this.onErrorInvoked++;
        return this;
    }

    @Override
    public TokenStream ignoreErrors() {
        this.errorHandler = null;
        this.ignoreErrorsInvoked++;
        return this;
    }

    @Override
    public void start() {
        if (onErrorInvoked + ignoreErrorsInvoked != 1) {
            IllegalConfigurationException wrongSetup = new IllegalConfigurationException(
                    "One of [onError, ignoreErrors] must be invoked on TokenStream exactly 1 time");
            wrongSetup.addSuppressed(failure);
            throw wrongSetup;
        }
        if (errorHandler == null) {
            throwUnchecked(failure);
        }
        CurrentInvocation.runWithout(() -> errorHandler.accept(failure));
    }

    private static void throwUnchecked(Throwable failure) {
        if (failure instanceof RuntimeException runtimeException) {
            throw runtimeException;
        }
        if (failure instanceof Error error) {
            throw error;
        }
        throw new RuntimeException(failure);
    }

    @Override
    public void cancel() {
        // nothing runs, so there is nothing to cancel
    }
}
