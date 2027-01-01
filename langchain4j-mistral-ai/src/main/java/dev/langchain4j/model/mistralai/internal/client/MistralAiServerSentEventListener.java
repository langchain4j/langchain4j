package dev.langchain4j.model.mistralai.internal.client;

import static dev.langchain4j.http.client.sse.ServerSentEventParsingHandleUtils.toStreamingHandle;
import static dev.langchain4j.internal.InternalStreamingChatResponseHandlerUtils.onCompleteResponse;
import static dev.langchain4j.internal.InternalStreamingChatResponseHandlerUtils.onCompleteToolCall;
import static dev.langchain4j.internal.InternalStreamingChatResponseHandlerUtils.onPartialResponse;
import static dev.langchain4j.internal.InternalStreamingChatResponseHandlerUtils.onPartialThinking;
import static dev.langchain4j.internal.InternalStreamingChatResponseHandlerUtils.onUnmappedRawEvent;
import static dev.langchain4j.internal.InternalStreamingChatResponseHandlerUtils.withLoggingExceptions;
import static dev.langchain4j.internal.Utils.isNotNullOrBlank;
import static dev.langchain4j.internal.Utils.isNotNullOrEmpty;
import static dev.langchain4j.internal.Utils.isNullOrBlank;
import static dev.langchain4j.internal.Utils.isNullOrEmpty;
import static dev.langchain4j.model.mistralai.internal.client.MistralAiJsonUtils.fromJson;
import static dev.langchain4j.model.mistralai.internal.mapper.MistralAiMapper.*;
import static java.util.Collections.emptyList;

import dev.langchain4j.Internal;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.http.client.SuccessfulHttpResponse;
import dev.langchain4j.http.client.sse.CancellationUnsupportedHandle;
import dev.langchain4j.http.client.sse.ServerSentEvent;
import dev.langchain4j.http.client.sse.ServerSentEventContext;
import dev.langchain4j.http.client.sse.ServerSentEventListener;
import dev.langchain4j.internal.ExceptionMapper;
import dev.langchain4j.internal.MappingTrackingStreamingChatResponseHandler;
import dev.langchain4j.internal.ToolCallBuilder;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import dev.langchain4j.model.chat.response.StreamingHandle;
import dev.langchain4j.model.mistralai.MistralAiChatResponseMetadata;
import dev.langchain4j.model.mistralai.internal.api.MistralAiChatCompletionChoice;
import dev.langchain4j.model.mistralai.internal.api.MistralAiChatCompletionResponse;
import dev.langchain4j.model.mistralai.internal.api.MistralAiFunctionCall;
import dev.langchain4j.model.mistralai.internal.api.MistralAiMessageContent;
import dev.langchain4j.model.mistralai.internal.api.MistralAiTextContent;
import dev.langchain4j.model.mistralai.internal.api.MistralAiThinkingContent;
import dev.langchain4j.model.mistralai.internal.api.MistralAiToolCall;
import dev.langchain4j.model.mistralai.internal.api.MistralAiUsage;
import dev.langchain4j.model.output.FinishReason;
import dev.langchain4j.model.output.TokenUsage;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicReference;

@Internal
class MistralAiServerSentEventListener implements ServerSentEventListener {

    private final StringBuffer textBuilder;

    private final StringBuffer thinkingBuilder;
    private final boolean returnThinking;

    private final MappingTrackingStreamingChatResponseHandler handler;

    private final ToolCallBuilder toolCallBuilder = new ToolCallBuilder();
    private Integer toolCallIndex;

    private TokenUsage tokenUsage;
    private FinishReason finishReason;

    private String modelName;
    private String id;
    private volatile StreamingHandle streamingHandle;

    final AtomicReference<SuccessfulHttpResponse> rawHttpResponse = new AtomicReference<>();
    final Queue<ServerSentEvent> rawServerSentEvents = new ConcurrentLinkedQueue<>();

    public MistralAiServerSentEventListener(StreamingChatResponseHandler handler, boolean returnThinking) {
        this.textBuilder = new StringBuffer();
        this.thinkingBuilder = returnThinking ? new StringBuffer() : null;
        this.returnThinking = returnThinking;
        this.handler = new MappingTrackingStreamingChatResponseHandler(handler);
    }

    @Override
    public void onOpen(SuccessfulHttpResponse response) {
        rawHttpResponse.set(response);
    }

    @Override
    public void onEvent(ServerSentEvent event) {
        onEvent(event, new ServerSentEventContext(new CancellationUnsupportedHandle()));
    }

    @Override
    public void onEvent(ServerSentEvent event, ServerSentEventContext context) {
        if (streamingHandle == null) {
            streamingHandle = toStreamingHandle(context.parsingHandle());
        }

        rawServerSentEvents.add(event);
        handler.resetMappingTracking();
        boolean hasToolCalls = false;

        String data = event.data();
        if ("[DONE]".equals(data)) {
            completeToolCall();
            ChatResponse response = ChatResponse.builder()
                    .aiMessage(createAiMessage())
                    .metadata(createMetadata())
                    .build();
            onCompleteResponse(handler, response);
        } else {
            MistralAiChatCompletionResponse chatCompletionResponse =
                    fromJson(data, MistralAiChatCompletionResponse.class);
            MistralAiChatCompletionChoice choice =
                    chatCompletionResponse.getChoices().get(0);

            this.modelName = chatCompletionResponse.getModel();
            this.id = chatCompletionResponse.getId();

            List<MistralAiMessageContent> chunks = choice.getDelta().getContent();
            if (isNotNullOrEmpty(chunks)) {
                for (var chunk : chunks) {
                    if (returnThinking && chunk instanceof MistralAiThinkingContent thinkingContent) {
                        List<String> thinkingChunks = getThinkingChunks(thinkingContent);
                        for (String thinkingChunk : thinkingChunks) {
                            thinkingBuilder.append(thinkingChunk);
                            onPartialThinking(handler, thinkingChunk, streamingHandle);
                        }
                    }
                    if (chunk instanceof MistralAiTextContent textContent) {
                        String text = textContent.getText();
                        if (isNotNullOrEmpty(text)) {
                            textBuilder.append(text);
                            onPartialResponse(handler, text, streamingHandle);
                        }
                    }
                }
            }

            List<MistralAiToolCall> toolCalls = choice.getDelta().getToolCalls();
            if (isNotNullOrEmpty(toolCalls)) {
                hasToolCalls = true;
                for (int i = 0; i < toolCalls.size(); i++) {
                    // the entries of one chunk are separate calls, even when they share an index
                    if (i > 0 || !continuesToolCall(toolCalls.get(i))) {
                        completeToolCall();
                    }
                    appendToolCall(toolCalls.get(i));
                }
            }

            MistralAiUsage usageInfo = chatCompletionResponse.getUsage();
            if (usageInfo != null) {
                this.tokenUsage = tokenUsageFrom(usageInfo);
            }

            String finishReasonString = choice.getFinishReason();
            if (finishReasonString != null) {
                this.finishReason = finishReasonFrom(finishReasonString);
                completeToolCall();
            }
        }

        // tool calls are delivered through onCompleteToolCall, possibly only with a later event
        if (!handler.wasMapped() && !hasToolCalls) {
            onUnmappedRawEvent(handler, event);
        }
    }

    /**
     * Mistral streams whole tool calls, several of them possibly under the same index, but a call may also arrive
     * in pieces the way OpenAI streams it: id and name first, then the arguments, matched by index. A differing id,
     * or a name for a call that already has one, starts a new call.
     */
    private boolean continuesToolCall(MistralAiToolCall toolCall) {
        if (toolCall.getIndex() != null
                && toolCallIndex != null
                && !toolCall.getIndex().equals(toolCallIndex)) {
            return false;
        }
        if (isNotNullOrBlank(toolCall.getId()) && toolCallBuilder.id() != null) {
            return toolCall.getId().equals(toolCallBuilder.id());
        }
        MistralAiFunctionCall function = toolCall.getFunction();
        return function == null || isNullOrBlank(function.getName()) || toolCallBuilder.name() == null;
    }

    private void appendToolCall(MistralAiToolCall toolCall) {
        if (toolCall.getIndex() != null) {
            toolCallIndex = toolCall.getIndex();
        }
        toolCallBuilder.updateId(toolCall.getId());
        MistralAiFunctionCall function = toolCall.getFunction();
        if (function != null) {
            toolCallBuilder.updateName(function.getName());
            toolCallBuilder.appendArguments(function.getArguments());
        }
    }

    private void completeToolCall() {
        if (toolCallBuilder.name() != null) {
            onCompleteToolCall(handler, toolCallBuilder.buildAndReset());
            toolCallBuilder.updateIndex(toolCallBuilder.index() + 1);
        }
        toolCallIndex = null;
    }

    private static List<String> getThinkingChunks(MistralAiThinkingContent thinkingContent) {
        if (thinkingContent == null) {
            return emptyList();
        }
        if (isNullOrEmpty(thinkingContent.getThinking())) {
            return emptyList();
        }
        List<String> thinkingChunks = new ArrayList<>(1);
        for (MistralAiTextContent thinkingTextContent : thinkingContent.getThinking()) {
            String thinkingText = thinkingTextContent.getText();
            if (isNotNullOrEmpty(thinkingText)) {
                thinkingChunks.add(thinkingText);
            }
        }
        return thinkingChunks;
    }

    private AiMessage createAiMessage() {
        AiMessage.Builder aiMessageBuilder = AiMessage.builder();
        if (!textBuilder.toString().isEmpty()) {
            aiMessageBuilder.text(textBuilder.toString());
        }
        if (returnThinking && !thinkingBuilder.isEmpty()) {
            aiMessageBuilder.thinking(thinkingBuilder.toString());
        }
        if (toolCallBuilder.hasRequests()) {
            aiMessageBuilder.toolExecutionRequests(toolCallBuilder.allRequests());
        }
        return aiMessageBuilder.build();
    }

    private MistralAiChatResponseMetadata createMetadata() {
        var metadataBuilder = MistralAiChatResponseMetadata.builder();

        metadataBuilder
                .tokenUsage(tokenUsage)
                .finishReason(finishReason)
                .modelName(modelName)
                .id(id);

        if (rawHttpResponse.get() != null) {
            metadataBuilder.rawHttpResponse(rawHttpResponse.get());
        }
        if (!rawServerSentEvents.isEmpty()) {
            metadataBuilder.rawServerSentEvents(new ArrayList<>(rawServerSentEvents));
        }

        return metadataBuilder.build();
    }

    @Override
    public void onError(Throwable error) {
        RuntimeException mappedError = ExceptionMapper.DEFAULT.mapException(error);
        withLoggingExceptions(() -> handler.onError(mappedError));
    }
}
