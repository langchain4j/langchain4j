package dev.langchain4j.service;

import dev.langchain4j.service.tool.policy.ToolCallPolicy;
import dev.langchain4j.service.tool.policy.ToolApprovalResponse;
import dev.langchain4j.service.tool.policy.ToolApprovalRequest;
import dev.langchain4j.Experimental;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.exception.UnsupportedFeatureException;
import dev.langchain4j.guardrail.InputGuardrailException;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.PartialResponse;
import dev.langchain4j.model.chat.response.PartialResponseContext;
import dev.langchain4j.model.chat.response.PartialThinking;
import dev.langchain4j.model.chat.response.PartialThinkingContext;
import dev.langchain4j.model.chat.response.PartialToolCall;
import dev.langchain4j.model.chat.response.PartialToolCallContext;
import dev.langchain4j.model.chat.response.StreamingHandle;
import dev.langchain4j.rag.RetrievalAugmentor;
import dev.langchain4j.rag.content.Content;
import dev.langchain4j.service.tool.BeforeToolExecution;
import dev.langchain4j.service.tool.ToolExecution;
import dev.langchain4j.service.tool.policy.ToolApprovalStateException;
import java.util.List;
import java.util.concurrent.Flow;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * Represents a token stream from the model to which you can subscribe and receive updates
 * when a new partial response (usually a single token) is available,
 *  when the model finishes streaming, or when an error occurs during streaming.
 * It is intended to be used as a return type in AI Service.
 */
public interface TokenStream {

    /**
     * The provided consumer will be invoked every time a new partial textual response (usually a single token)
     * from a language model is available.
     * <p>
     * Either this or the {@link #onPartialResponseWithContext(BiConsumer)} callback can be used
     * if you want to consume tokens as soon as they become available.
     * <p>
     * This callback does not provide a {@link StreamingHandle}. To cancel the streaming, call {@link #cancel()}, or
     * use {@link #onPartialResponseWithContext(BiConsumer)} to get a {@link StreamingHandle}.
     *
     * @param partialResponseHandler lambda that will be invoked when a model generates a new partial textual response
     * @return token stream instance used to configure or start stream processing
     * @see #onPartialResponseWithContext(BiConsumer)
     */
    TokenStream onPartialResponse(Consumer<String> partialResponseHandler);

    /**
     * The provided consumer will be invoked every time a new partial textual response (usually a single token)
     * from a language model is available.
     * <p>
     * Either this or the {@link #onPartialResponse(Consumer)} callback can be used
     * if you want to consume tokens as soon as they become available.
     *
     * @param handler lambda that will be invoked when a model generates a new partial textual response
     * @return token stream instance used to configure or start stream processing
     * @see #onPartialResponse(Consumer)
     * @since 1.8.0
     */
    @Experimental
    default TokenStream onPartialResponseWithContext(BiConsumer<PartialResponse, PartialResponseContext> handler) {
        throw new UnsupportedOperationException("not implemented");
    }

    /**
     * The provided consumer will be invoked every time a new partial thinking/reasoning text (usually a single token)
     * from a language model is available.
     * <p>
     * Either this or the {@link #onPartialThinkingWithContext(BiConsumer)} callback can be used
     * if you want to consume thinking tokens as soon as they become available.
     * <p>
     * This callback does not provide a {@link StreamingHandle}. To cancel the streaming, call {@link #cancel()}, or
     * use {@link #onPartialThinkingWithContext(BiConsumer)} to get a {@link StreamingHandle}.
     *
     * @param partialThinkingHandler lambda that will be invoked when a model generates a new partial thinking/reasoning text
     * @return token stream instance used to configure or start stream processing
     * @see #onPartialThinkingWithContext(BiConsumer)
     * @since 1.2.0
     */
    @Experimental
    default TokenStream onPartialThinking(Consumer<PartialThinking> partialThinkingHandler) {
        throw new UnsupportedOperationException("not implemented");
    }

    /**
     * The provided consumer will be invoked every time a new partial thinking/reasoning text (usually a single token)
     * from a language model is available.
     * <p>
     * Either this or the {@link #onPartialThinking(Consumer)} callback can be used
     * if you want to consume thinking tokens as soon as they become available.
     *
     * @param handler lambda that will be invoked when a model generates a new partial thinking/reasoning text
     * @return token stream instance used to configure or start stream processing
     * @see #onPartialThinking(Consumer)
     * @since 1.8.0
     */
    @Experimental
    default TokenStream onPartialThinkingWithContext(BiConsumer<PartialThinking, PartialThinkingContext> handler) {
        throw new UnsupportedOperationException("not implemented");
    }

    /**
     * The provided consumer will be invoked every time a new partial tool call
     * (usually containing a single token of the tool's arguments) from a language model is available.
     * <p>
     * Either this or the {@link #onPartialToolCallWithContext(BiConsumer)} callback can be used
     * if you want to consume partial tool calls as soon as they become available.
     * <p>
     * This callback does not provide a {@link StreamingHandle}. To cancel the streaming, call {@link #cancel()}, or
     * use {@link #onPartialToolCallWithContext(BiConsumer)} to get a {@link StreamingHandle}.
     *
     * @param partialToolCallHandler lambda that will be invoked when a model generates a new partial tool call
     * @return token stream instance used to configure or start stream processing
     * @see #onPartialToolCallWithContext(BiConsumer)
     * @since 1.11.0
     */
    @Experimental
    default TokenStream onPartialToolCall(Consumer<PartialToolCall> partialToolCallHandler) {
        throw new UnsupportedOperationException("not implemented");
    }

    /**
     * The provided consumer will be invoked every time a new partial tool call
     * (usually containing a single token of the tool's arguments) from a language model is available.
     * <p>
     * Either this or the {@link #onPartialToolCall(Consumer)} callback can be used
     * if you want to consume partial tool calls as soon as they become available.
     *
     * @param handler lambda that will be invoked when a model generates a new partial tool call
     * @return token stream instance used to configure or start stream processing
     * @see #onPartialToolCall(Consumer)
     * @since 1.11.0
     */
    @Experimental
    default TokenStream onPartialToolCallWithContext(BiConsumer<PartialToolCall, PartialToolCallContext> handler) {
        throw new UnsupportedOperationException("not implemented");
    }

    /**
     * The provided consumer will be invoked if any {@link Content}s are retrieved using {@link RetrievalAugmentor}.
     * <p>
     * The invocation happens before any call is made to the language model.
     *
     * @param contentHandler lambda that consumes all retrieved contents
     * @return token stream instance used to configure or start stream processing
     */
    TokenStream onRetrieved(Consumer<List<Content>> contentHandler);

    /**
     * The provided consumer will be invoked when a language model finishes streaming the <i>intermediate</i> chat response,
     * as opposed to the final response (see {@link #onCompleteResponse(Consumer)}).
     * Intermediate chat responses contain {@link ToolExecutionRequest}s, AI service will execute them
     * after returning from this consumer.
     *
     * @param intermediateResponseHandler lambda that consumes intermediate chat responses
     * @return token stream instance used to configure or start stream processing
     * @see #onCompleteResponse(Consumer)
     * @since 1.2.0
     */
    default TokenStream onIntermediateResponse(Consumer<ChatResponse> intermediateResponseHandler) {
        throw new UnsupportedOperationException("Consuming intermediate responses is not supported "
                + "by this implementation of TokenStream: " + this.getClass().getName());
    }

    /**
     * The provided consumer will be invoked before each tool execution.
     * <p>
     * It is invoked before the tool input guardrails run, so it sees the arguments exactly as the LLM generated them.
     * A guardrail can still rewrite the arguments. It can also reject the call, and then the tool is not executed.
     * When tools are executed concurrently, the consumer can be invoked from several threads at the same time.
     *
     * @param beforeToolExecutionHandler lambda that consumes {@link BeforeToolExecution}
     * @return token stream instance used to configure or start stream processing
     * @since 1.2.0
     */
    default TokenStream beforeToolExecution(Consumer<BeforeToolExecution> beforeToolExecutionHandler) {
        throw new UnsupportedOperationException("not implemented");
    }

    /**
     * The provided consumer will be invoked when a provider emits a raw streaming event that is <b>not</b> already
     * exposed through one of the typed callbacks (such as {@link #onPartialResponse(Consumer)},
     * {@link #onPartialThinking(Consumer)} or {@link #onToolExecuted(Consumer)}).
     * <p>
     * This acts as an escape hatch for provider-specific events that langchain4j does not model, such as
     * server-tool lifecycle events (e.g., OpenAI's {@code response.web_search_call.in_progress}).
     * <p>
     * An event that causes a typed callback is not repeated here. This is decided for each event separately, so another
     * event can still contain data that a typed callback has already delivered: for example, OpenAI sends the complete
     * text and the complete tool call once more at the end. The events delivered here can also change between releases,
     * when more of them get a typed callback.
     * <p>
     * Raw events are unfiltered provider data. They can contain, for example, thinking that the model is configured
     * not to return.
     * They are delivered immediately, also when output guardrails hold back the partial responses,
     * so they can contain text that the output guardrails have not checked yet.
     * <p>
     * Not all model integrations deliver raw events.
     * The event type depends on the provider implementation. Implementations using the
     * {@code dev.langchain4j.http.client.HttpClient} abstraction (e.g., OpenAI, Anthropic, Google AI Gemini)
     * typically expose {@code ServerSentEvent}; other implementations can expose provider-specific event objects
     * (e.g., the OpenAI official Responses model exposes the SDK's {@code ResponseStreamEvent}).
     *
     * @param rawEventHandler lambda that consumes raw provider streaming events. It can be set at most once.
     * @return token stream instance used to configure or start stream processing
     * @throws UnsupportedOperationException if this implementation of {@code TokenStream} does not support raw events
     * @since 1.17.0
     */
    default TokenStream onUnmappedRawEvent(Consumer<Object> rawEventHandler) {
        throw new UnsupportedOperationException("not implemented");
    }

    /**
     * The provided consumer will be invoked right after a tool is executed.
     * <p>
     * The invocation happens after the tool method has finished and before any other tool is executed.
     *
     * @param toolExecuteHandler lambda that consumes {@link ToolExecution}
     * @return token stream instance used to configure or start stream processing
     */
    TokenStream onToolExecuted(Consumer<ToolExecution> toolExecuteHandler);

    /**
     * The provided consumer will be invoked when a language model finishes streaming the <i>final</i> chat response,
     * as opposed to the intermediate response (see {@link #onIntermediateResponse(Consumer)}).
     * <p>
     * Please note that {@link ChatResponse#tokenUsage()} contains aggregate token usage across all calls to the LLM.
     * It is a sum of {@link ChatResponse#tokenUsage()}s of all intermediate responses
     * ({@link #onIntermediateResponse(Consumer)}).
     *
     * @param completeResponseHandler lambda that will be invoked when language model finishes streaming
     * @return token stream instance used to configure or start stream processing
     * @see #onIntermediateResponse(Consumer)
     */
    TokenStream onCompleteResponse(Consumer<ChatResponse> completeResponseHandler);

    /**
     * The provided consumer will be invoked when the invocation suspends because a tool call the LLM made requires
     * approval (see {@link Tool#requiresApproval()} and
     * {@link AiServices#toolCallPolicy(ToolCallPolicy)}). It is invoked <i>instead of</i>
     * {@link #onCompleteResponse(Consumer)}: no tool call of that LLM response ran. Let your application approve or
     * reject the calls, then continue the conversation with the resume method of the AI Service, which takes the
     * {@link ToolApprovalResponse}.
     * <p>
     * It must be set when an invocation can suspend: when the AI Service has a tool call policy that can require approval
     * (see {@link ToolCallPolicy#canRequireApproval()}) or a tool that requires approval. {@link #start()} throws an
     * {@link IllegalConfigurationException} otherwise.
     * <p>
     * The suspension is stored in the chat memory before this consumer is invoked. If this consumer throws an
     * exception, the exception is passed to {@link #onError(Consumer)} (with {@link #ignoreErrors()}, it is logged),
     * and {@link #onCompleteResponse(Consumer)} is not invoked. The suspension stays as it is: no tool call of that LLM
     * response ran, and the invocation can still be resumed with the {@link ToolApprovalRequest}. If the request was
     * lost, a new message to the same chat memory fails with a {@link ToolApprovalStateException} whose
     * {@link ToolApprovalStateException#toolApprovalRequest()} holds it.
     *
     * @implSpec The default implementation throws an {@link UnsupportedOperationException}: a {@link TokenStream} that
     * supports tool approval overrides this method.
     * @param toolApprovalRequestedHandler lambda that consumes the tool calls that wait for approval
     * @return token stream instance used to configure or start stream processing
     * @throws IllegalArgumentException      if {@code toolApprovalRequestedHandler} is {@code null}.
     * @throws UnsupportedOperationException if this {@link TokenStream} does not support tool approval (the default
     *                                       implementation).
     * @since 1.25.0
     */
    @Experimental
    default TokenStream onToolApprovalRequested(Consumer<ToolApprovalRequest> toolApprovalRequestedHandler) {
        throw new UnsupportedOperationException(
                getClass().getName() + " does not support tool approval: it does not implement onToolApprovalRequested");
    }

    /**
     * The provided consumer will be invoked when an error occurs, before or during streaming. A failure of the model
     * call, including an invalid request, is passed to this consumer and is not thrown from {@link #start()}. The
     * consumer can be called before {@link #start()} returns.
     * <p>
     * Any failure that happens when the AI Service method is called, before the stream starts, is passed to this
     * consumer too, when {@link #start()} is called: for example a failed input guardrail, a failure of the retrieval
     * augmentor or of the chat memory, a configuration error (such as two tools with the same name), or a new message
     * while tool calls wait for approval. The AI Service method does not throw it. If {@link #start()} is never
     * called, the application does not receive it.
     * <p>
     * If this consumer throws on the thread that calls {@link #start()}, before {@link #start()} returns, the exception
     * comes out of {@link #start()} (a checked exception wrapped in a {@link RuntimeException}). If it throws later, or
     * on another thread, the exception is logged.
     *
     * @param errorHandler lambda that will be invoked when an error occurs
     * @return token stream instance used to configure or start stream processing
     */
    TokenStream onError(Consumer<Throwable> errorHandler);

    /**
     * The provided callback will be invoked when the processing ends because it was cancelled, with {@link #cancel()}
     * or with a {@link StreamingHandle}. It is invoked <i>instead of</i> {@link #onCompleteResponse(Consumer)},
     * {@link #onToolApprovalRequested(Consumer)} and {@link #onError(Consumer)}: the processing ends once, so a
     * processing that was cancelled invokes none of them, also when it fails at the same moment, and one that
     * completed or failed does not invoke this callback. Use it to stop waiting for the response, for example to cancel a
     * {@code CompletableFuture} or to complete a reactive sink that the other callbacks complete: the code that
     * cancels cannot know by itself whether its cancellation came before the response was complete.
     * <p>
     * It is invoked once, on the thread that cancels, before {@link #cancel()} returns; or on the thread that calls
     * {@link #start()}, when the token stream was cancelled before it started. It is invoked when the cancellation
     * takes effect, not when everything has stopped: a tool that is running still ends, and the tools that ran can
     * still be rolled back afterwards (see {@link #cancel()}). It is not invoked when {@link #cancel()} is called
     * after the processing ended.
     * <p>
     * If this callback throws an {@link Exception}, it is logged and not thrown.
     *
     * @implSpec The default implementation throws an {@link UnsupportedFeatureException}: a {@link TokenStream}
     * that supports cancellation overrides this method.
     * @param cancelledHandler callback that will be invoked when the processing is cancelled
     * @return token stream instance used to configure or start stream processing
     * @throws UnsupportedFeatureException if this {@link TokenStream} does not support cancellation (the default
     *                                     implementation).
     * @since 1.26.0
     */
    @Experimental
    default TokenStream onCancelled(Runnable cancelledHandler) {
        throw new UnsupportedFeatureException(
                getClass().getName() + " does not support cancellation: it does not implement onCancelled");
    }

    /**
     * Every failure that would be passed to {@link #onError(Consumer)} during streaming, including an invalid
     * request, is ignored and logged with the WARN level. It is not thrown from {@link #start()}. A failure that
     * happens before the model is called (see {@link #onError(Consumer)} and {@link #start()}) is not ignored:
     * {@link #start()} throws it,
     * for example an {@link InputGuardrailException} or a {@link ToolApprovalStateException}. After a
     * failure of the model call, no other callback is called, so code that waits for
     * {@link #onCompleteResponse(Consumer)} would wait forever: to also finish on a failure, use
     * {@link #onError(Consumer)} instead.
     *
     * @return token stream instance used to configure or start stream processing
     */
    TokenStream ignoreErrors();

    /**
     * Completes the current token stream building and starts processing.
     * <p>
     * Will send a request to LLM and start response streaming.
     * <p>
     * A failure of the model call, including an invalid request, is passed to {@link #onError(Consumer)} (possibly
     * before this method returns) and is not thrown from this method. This method throws an
     * {@link IllegalConfigurationException} if this token stream is not configured correctly, for example if neither
     * or both of {@link #onError(Consumer)} and {@link #ignoreErrors()} were called. Any other failure before the
     * model call, for example a failure of the AI Service method call (see {@link #onError(Consumer)}), of the
     * {@link #onRetrieved(Consumer)} callback or of the chat request transformer of the AI Service, is passed to
     * {@link #onError(Consumer)}. With {@link #ignoreErrors()}, this method throws it.
     * <p>
     * Each call is a separate AI Service invocation with its own invocation id. A second call reuses the retrieved
     * contents, the result of the input guardrails and the messages prepared when the AI Service method was called:
     * only the model call, the tools and the output guardrails run again. When the AI Service method call itself failed
     * (see {@link #onError(Consumer)}), the invocation ended with that failure already: each call of this method passes
     * the same failure to {@link #onError(Consumer)}, and the model is not called.
     * <p>
     * When this token stream resumes a suspended invocation (it was returned by a resume method of the AI Service, see
     * {@link #onToolApprovalRequested(Consumer)}), this method first runs the approved and allowed tool calls of the
     * suspended LLM response on the calling thread, and returns only after they ran and their results were stored in
     * the chat memory. So it blocks as long as these tools run. When the AI Service executes tools concurrently
     * ({@link AiServices#executeToolsConcurrently()}), the calls run on the threads of its executor, and this method
     * does not wait for them. For code that must not block, use a resume method that returns a {@link Flow.Publisher}
     * of {@link AiServiceStreamingEvent}s instead.
     */
    void start();

    /**
     * Cancels the processing that {@link #start()} began, from anywhere: unlike a {@link StreamingHandle}, it needs
     * no callback, so it also works before the first partial response, between two calls of the LLM, and with a model
     * that gives no {@link StreamingHandle}. Cancelling the {@link StreamingHandle} that a callback of this token
     * stream got does the same, whichever call of the LLM it came from.
     * <p>
     * Once cancelled, the token stream invokes {@link #onCancelled(Runnable)} and then no callback any more,
     * {@link #onError(Consumer)} included (a failure that follows the cancellation is logged). It sends no further
     * request to the LLM and starts no further tool: the tool calls of the current LLM response that have not started
     * get a result that says so, in the chat memory, so that the conversation can go on. An
     * {@code AiServiceCancelledEvent} is fired, and the tools that ran are rolled back when the AI Service compensates
     * on tool errors ({@link AiServices#compensateOnToolErrors(boolean)}).
     * <p>
     * This method can run code on the calling thread before it returns: {@link #onCancelled(Runnable)}, the
     * listeners of the {@code AiServiceCancelledEvent}, the cancellation of the model call, and the rollback of the
     * tools when no tool is running. Keep that in mind when calling it from a thread that must not block, such as an
     * event loop.
     * <p>
     * What it cannot stop:
     * <ul>
     *     <li>a tool that has started is not interrupted: it runs to its end, and {@link #onToolExecuted(Consumer)}
     *     is still invoked for it;</li>
     *     <li>a model that gave no {@link StreamingHandle} yet (see
     *     {@link #onPartialResponseWithContext(BiConsumer)}) keeps generating until it gives one, or to the end of its
     *     response if it never does: what it streams is dropped;</li>
     *     <li>an LLM response with tool calls that had completely arrived and is being processed:
     *     {@link #onIntermediateResponse(Consumer)} can still be invoked for it;</li>
     *     <li>the output guardrails of a final answer that is being processed: they run to their end, and the
     *     requests they send to the LLM are not cancelled. The answer is then not delivered.</li>
     * </ul>
     * <p>
     * The processing ends once, either as completed or as cancelled: when {@link #onCompleteResponse(Consumer)} or
     * {@link #onToolApprovalRequested(Consumer)} is invoked, it has completed, and cancelling does nothing; when the
     * cancellation comes first, neither is invoked, and {@link #onCancelled(Runnable)} is. Code that calls this
     * method cannot tell which of the two happened, so let {@link #onCancelled(Runnable)} end what waits for the
     * response.
     * <p>
     * It does nothing once the processing has ended, and it does not carry over to a later call of
     * {@link #start()}: each call begins a processing of its own. So when it runs at the same time as another call of
     * {@link #start()}, it either cancels the processing that this call begins, or it comes before that call and does
     * nothing. Only before the first call of {@link #start()} it is remembered: that call then starts nothing. When
     * {@link #start()} was called several times, it cancels the processing that the last call began.
     *
     * @implSpec The default implementation throws an {@link UnsupportedFeatureException}: a {@link TokenStream}
     * that supports cancellation overrides this method.
     * @throws UnsupportedFeatureException if this {@link TokenStream} does not support cancellation (the default
     *                                     implementation).
     * @since 1.26.0
     */
    @Experimental
    default void cancel() {
        throw new UnsupportedFeatureException(
                getClass().getName() + " does not support cancellation: it does not implement cancel");
    }
}
