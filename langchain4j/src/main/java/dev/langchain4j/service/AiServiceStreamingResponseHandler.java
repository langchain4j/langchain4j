package dev.langchain4j.service;

import static dev.langchain4j.internal.Exceptions.restoreInterruptIfInterrupted;

import dev.langchain4j.Internal;
import dev.langchain4j.internal.CurrentInvocation;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.CompleteToolCall;
import dev.langchain4j.model.chat.response.PartialResponse;
import dev.langchain4j.model.chat.response.PartialResponseContext;
import dev.langchain4j.model.chat.response.PartialThinking;
import dev.langchain4j.model.chat.response.PartialThinkingContext;
import dev.langchain4j.model.chat.response.PartialToolCall;
import dev.langchain4j.model.chat.response.PartialToolCallContext;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import dev.langchain4j.model.chat.response.StreamingHandle;
import dev.langchain4j.service.tool.loop.ToolLoopModelRequest;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Delivers partial events from one model call and forwards announcements and the full response to the runner.
 */
@Internal
class AiServiceStreamingResponseHandler implements StreamingChatResponseHandler {

    private static final Logger LOG = LoggerFactory.getLogger(AiServiceStreamingResponseHandler.class);
    private static final StreamingHandle CANCELLATION_UNSUPPORTED = new CancellationUnsupportedStreamingHandle();

    private final TokenStreamCancellation run;
    private final ToolLoopModelRequest request;
    private final CompletableFuture<ChatResponse> response = new CompletableFuture<>();
    private volatile ObservedStreamingHandle observedStreamingHandle;
    private final boolean hasOutputGuardrails;
    private final List<String> responseBuffer = new ArrayList<>();
    private final TokenStreamDelivery delivery;
    private final Callbacks callbacks;

    record Callbacks(
            Consumer<String> partialResponseHandler,
            BiConsumer<PartialResponse, PartialResponseContext> partialResponseWithContextHandler,
            Consumer<PartialThinking> partialThinkingHandler,
            BiConsumer<PartialThinking, PartialThinkingContext> partialThinkingWithContextHandler,
            Consumer<PartialToolCall> partialToolCallHandler,
            BiConsumer<PartialToolCall, PartialToolCallContext> partialToolCallWithContextHandler,
            Consumer<Object> rawEventHandler) {}

    AiServiceStreamingResponseHandler(
            ToolLoopModelRequest request,
            TokenStreamCancellation run,
            TokenStreamDelivery delivery,
            boolean hasOutputGuardrails,
            Callbacks callbacks) {
        this.request = request;
        this.run = run;
        this.delivery = delivery;
        this.hasOutputGuardrails = hasOutputGuardrails;
        this.callbacks = callbacks;
    }

    void stopModelCall() {
        if (response.cancel(false)) {
            run.stopModelCall();
        }
    }

    private boolean acceptHandle(StreamingHandle handle) {
        if (response.isCancelled()) {
            TokenStreamCancellation.cancelModelCall(handle);
            return false;
        }
        return !response.isDone() && run.keepModelHandle(handle);
    }

    CompletableFuture<ChatResponse> response() {
        return response;
    }

    private void deliverBufferedResponses() {
        for (var text : responseBuffer) {
            if (!run.isCancelled()) {
                if (callbacks.partialResponseHandler() != null) {
                    callbacks.partialResponseHandler().accept(text);
                } else if (callbacks.partialResponseWithContextHandler() != null) {
                    var context = new PartialResponseContext(observeCancellation(CANCELLATION_UNSUPPORTED));
                    callbacks.partialResponseWithContextHandler().accept(new PartialResponse(text), context);
                }
            }
        }
        responseBuffer.clear();
    }

    @Override
    public void onPartialResponse(String partialResponse) {
        if (response.isDone() || run.isCancelled()) {
            return; // nothing is delivered once the run is cancelled
        }
        // If we're using output guardrails, then buffer the partial response until the guardrails have completed
        if (hasOutputGuardrails) {
            responseBuffer.add(partialResponse);
        } else if (callbacks.partialResponseHandler() != null) {
            callbacks.partialResponseHandler().accept(partialResponse);
        } else if (callbacks.partialResponseWithContextHandler() != null) {
            PartialResponseContext context = new PartialResponseContext(observeCancellation(CANCELLATION_UNSUPPORTED));
            callbacks.partialResponseWithContextHandler().accept(new PartialResponse(partialResponse), context);
        }
    }

    @Override
    public void onPartialResponse(PartialResponse partialResponse, PartialResponseContext context) {
        if (!acceptHandle(context.streamingHandle())) {
            return;
        }
        // If we're using output guardrails, then buffer the partial response until the guardrails have completed
        if (hasOutputGuardrails) {
            responseBuffer.add(partialResponse.text());
        } else if (callbacks.partialResponseHandler() != null) {
            callbacks.partialResponseHandler().accept(partialResponse.text());
        } else if (callbacks.partialResponseWithContextHandler() != null) {
            callbacks.partialResponseWithContextHandler().accept(
                    partialResponse, new PartialResponseContext(observeCancellation(context.streamingHandle())));
        }
    }

    @Override
    public void onPartialThinking(PartialThinking partialThinking) {
        if (response.isDone() || run.isCancelled()) {
            return;
        }
        if (callbacks.partialThinkingHandler() != null) {
            callbacks.partialThinkingHandler().accept(partialThinking);
        } else if (callbacks.partialThinkingWithContextHandler() != null) {
            PartialThinkingContext context = new PartialThinkingContext(observeCancellation(CANCELLATION_UNSUPPORTED));
            callbacks.partialThinkingWithContextHandler().accept(partialThinking, context);
        }
    }

    @Override
    public void onPartialThinking(PartialThinking partialThinking, PartialThinkingContext context) {
        if (!acceptHandle(context.streamingHandle())) {
            return;
        }
        if (callbacks.partialThinkingHandler() != null) {
            callbacks.partialThinkingHandler().accept(partialThinking);
        } else if (callbacks.partialThinkingWithContextHandler() != null) {
            callbacks.partialThinkingWithContextHandler().accept(
                    partialThinking, new PartialThinkingContext(observeCancellation(context.streamingHandle())));
        }
    }

    @Override
    public void onPartialToolCall(PartialToolCall partialToolCall) {
        if (response.isDone() || run.isCancelled()) {
            return;
        }
        if (callbacks.partialToolCallHandler() != null) {
            callbacks.partialToolCallHandler().accept(partialToolCall);
        } else if (callbacks.partialToolCallWithContextHandler() != null) {
            PartialToolCallContext context = new PartialToolCallContext(observeCancellation(CANCELLATION_UNSUPPORTED));
            callbacks.partialToolCallWithContextHandler().accept(partialToolCall, context);
        }
    }

    @Override
    public void onPartialToolCall(PartialToolCall partialToolCall, PartialToolCallContext context) {
        if (!acceptHandle(context.streamingHandle())) {
            return;
        }
        if (callbacks.partialToolCallHandler() != null) {
            callbacks.partialToolCallHandler().accept(partialToolCall);
        } else if (callbacks.partialToolCallWithContextHandler() != null) {
            callbacks.partialToolCallWithContextHandler().accept(
                    partialToolCall, new PartialToolCallContext(observeCancellation(context.streamingHandle())));
        }
    }

    @Override
    public void onCompleteToolCall(CompleteToolCall completeToolCall) {
        if (!run.isCancelled() && !response.isDone()) {
            delivery.receive(() -> request.announce(completeToolCall.index(), completeToolCall.toolExecutionRequest()));
        }
    }

    @Override
    public void onCompleteResponse(ChatResponse chatResponse) {
        if (!response.isDone()) {
            run.modelCallEnded();
            delivery.receiveResponse(this::deliverBufferedResponses, () -> response.complete(chatResponse));
        }
    }

    @Override
    public void onError(Throwable error) {
        if (!response.isDone()) {
            run.modelCallEnded();
            delivery.receive(() -> response.completeExceptionally(error));
        }
    }

    @Override
    public void onUnmappedRawEvent(Object rawEvent) {
        if ((callbacks.rawEventHandler() != null) && !response.isDone() && !run.isCancelled()) {
            callbacks.rawEventHandler().accept(rawEvent);
        }
    }

    private StreamingHandle observeCancellation(StreamingHandle streamingHandle) {
        ObservedStreamingHandle observed = this.observedStreamingHandle;
        if (observed == null || observed.delegate != streamingHandle) {
            observed = new ObservedStreamingHandle(streamingHandle);
            this.observedStreamingHandle = observed;
        }
        return observed;
    }

    private class ObservedStreamingHandle implements StreamingHandle {

        private final StreamingHandle delegate;

        ObservedStreamingHandle(StreamingHandle delegate) {
            this.delegate = delegate;
        }

        @Override
        public void cancel() {
            // the run, not only the model call of this handle: the handle of an earlier round cancels it too
            run.cancel();
        }

        @Override
        public boolean isCancelled() {
            return delegate.isCancelled() || run.isCancelled();
        }
    }

    /**
     * Tells the application that the run ended as cancelled, which is the only thing it is told from then on. Like
     * the error handler, a handler that throws an {@link Exception} is logged.
     */
    static void notifyCancelled(@Nullable Runnable cancelledHandler) {
        if (cancelledHandler != null) {
            try {
                // like the other callbacks: a cancellation can come from a tool, which runs as part of the invocation
                CurrentInvocation.runWithout(cancelledHandler);
            } catch (Exception e) {
                LOG.error("The handler of the cancellation failed", e);
            }
        }
    }

    /**
     * Tells the application about the failure that ends the run. What the handler throws on the thread that runs
     * {@link TokenStream#start()}, before it returns, is thrown from {@link TokenStream#start()}; what it throws later or
     * on another thread is logged.
     */
    static void notifyError(Consumer<Throwable> errorHandler, Throwable error, TokenStreamCancellation run) {
        try {
            errorHandler.accept(error);
        } catch (VirtualMachineError e) {
            throw e;
        } catch (Throwable thrown) {
            restoreInterruptIfInterrupted(thrown);
            if (!run.keepErrorHandlerFailure(thrown)) {
                LOG.error("While handling the following error...", error);
                LOG.error("...the following error happened", thrown);
            }
        }
    }
}
