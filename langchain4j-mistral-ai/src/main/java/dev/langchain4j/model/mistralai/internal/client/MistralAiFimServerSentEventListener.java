package dev.langchain4j.model.mistralai.internal.client;

import static dev.langchain4j.internal.InternalStreamingChatResponseHandlerUtils.withLoggingExceptions;
import static dev.langchain4j.internal.Utils.isNotNullOrEmpty;
import static dev.langchain4j.internal.Utils.isNullOrEmpty;
import static dev.langchain4j.model.mistralai.internal.client.MistralAiJsonUtils.fromJson;
import static dev.langchain4j.model.mistralai.internal.mapper.MistralAiMapper.finishReasonFrom;
import static dev.langchain4j.model.mistralai.internal.mapper.MistralAiMapper.toToolExecutionRequests;
import static dev.langchain4j.model.mistralai.internal.mapper.MistralAiMapper.tokenUsageFrom;

import dev.langchain4j.Internal;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.exception.RetriableException;
import dev.langchain4j.http.client.sse.ServerSentEvent;
import dev.langchain4j.http.client.sse.ServerSentEventListener;
import dev.langchain4j.internal.ExceptionMapper;
import dev.langchain4j.model.StreamingResponseHandler;
import dev.langchain4j.model.mistralai.internal.api.MistralAiChatCompletionChoice;
import dev.langchain4j.model.mistralai.internal.api.MistralAiChatCompletionResponse;
import dev.langchain4j.model.mistralai.internal.api.MistralAiMessageContent;
import dev.langchain4j.model.mistralai.internal.api.MistralAiTextContent;
import dev.langchain4j.model.mistralai.internal.api.MistralAiToolCall;
import dev.langchain4j.model.mistralai.internal.api.MistralAiUsage;
import dev.langchain4j.model.output.FinishReason;
import dev.langchain4j.model.output.Response;
import dev.langchain4j.model.output.TokenUsage;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiFunction;

@Internal
class MistralAiFimServerSentEventListener implements ServerSentEventListener {

    private final StringBuffer contentBuilder;
    private final StreamingResponseHandler<String> handler;
    private final BiFunction<String, List<ToolExecutionRequest>, String> toResponse;

    private List<ToolExecutionRequest> toolExecutionRequests;
    private TokenUsage tokenUsage;
    private FinishReason finishReason;
    private final AtomicBoolean terminated = new AtomicBoolean();

    public MistralAiFimServerSentEventListener(
            StreamingResponseHandler<String> handler,
            BiFunction<String, List<ToolExecutionRequest>, String> toResponse) {
        this.contentBuilder = new StringBuffer();
        this.handler = handler;
        this.toResponse = toResponse;
    }

    @Override
    public void onEvent(ServerSentEvent event) {
        String data = event.data();
        if ("[DONE]".equals(data)) {
            terminated.set(true);
            String responseContent = toResponse.apply(contentBuilder.toString(), toolExecutionRequests);
            Response<String> response = Response.from(responseContent, tokenUsage, finishReason);
            try {
                handler.onComplete(response);
            } catch (Exception e) {
                withLoggingExceptions(() -> handler.onError(e));
            }
        } else {
            MistralAiChatCompletionResponse chatCompletionResponse =
                    fromJson(data, MistralAiChatCompletionResponse.class);
            MistralAiChatCompletionChoice choice =
                    chatCompletionResponse.getChoices().get(0);

            List<MistralAiMessageContent> chunks = choice.getDelta().getContent();
            if (isNotNullOrEmpty(chunks)) {
                for (var chunk : chunks) {
                    if (chunk instanceof MistralAiTextContent textContent) {
                        String text = textContent.getText();
                        if (isNotNullOrEmpty(text)) {
                            contentBuilder.append(text);
                            try {
                                handler.onNext(text);
                            } catch (Exception e) {
                                withLoggingExceptions(() -> handler.onError(e));
                            }
                        }
                    }
                }
            }

            List<MistralAiToolCall> toolCalls = choice.getDelta().getToolCalls();
            if (!isNullOrEmpty(toolCalls)) {
                toolExecutionRequests = toToolExecutionRequests(toolCalls);
            }

            MistralAiUsage usageInfo = chatCompletionResponse.getUsage();
            if (usageInfo != null) {
                this.tokenUsage = tokenUsageFrom(usageInfo);
            }

            String finishReasonString = choice.getFinishReason();
            if (finishReasonString != null) {
                this.finishReason = finishReasonFrom(finishReasonString);
            }
        }
    }

    @Override
    public void onError(Throwable error) {
        terminated.set(true);
        RuntimeException mappedError = ExceptionMapper.DEFAULT.mapException(error);
        withLoggingExceptions(() -> handler.onError(mappedError));
    }

    /**
     * Without this, a stream that ends before the {@code [DONE]} event would never call the handler,
     * so the caller would wait forever.
     */
    @Override
    public void onClose() {
        if (terminated.compareAndSet(false, true)) {
            RetriableException error =
                    new RetriableException(MistralAiServerSentEventListener.streamEndedBeforeDoneMessage(finishReason));
            withLoggingExceptions(() -> handler.onError(error));
        }
    }
}
