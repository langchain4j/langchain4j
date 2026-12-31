package dev.langchain4j.model.chat;

import static dev.langchain4j.internal.Utils.isNullOrEmpty;

import dev.langchain4j.Internal;
import dev.langchain4j.internal.CurrentInvocation;
import dev.langchain4j.model.ModelProvider;
import dev.langchain4j.model.chat.listener.ChatModelErrorContext;
import dev.langchain4j.model.chat.listener.ChatModelListener;
import dev.langchain4j.model.chat.listener.ChatModelPartialResponseContext;
import dev.langchain4j.model.chat.listener.ChatModelRequestContext;
import dev.langchain4j.model.chat.listener.ChatModelResponseContext;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

@Internal
class ChatModelListenerUtils {

    private static final Logger LOG = LoggerFactory.getLogger(ChatModelListenerUtils.class);

    private ChatModelListenerUtils() {}

    static void onRequest(
            ChatRequest chatRequest,
            ModelProvider modelProvider,
            Map<Object, Object> attributes,
            UUID invocationId,
            List<ChatModelListener> listeners) {
        if (isNullOrEmpty(listeners)) {
            return;
        }
        ChatModelRequestContext requestContext = ChatModelRequestContext.builder()
                .chatRequest(chatRequest)
                .modelProvider(modelProvider)
                .attributes(attributes)
                .invocationId(invocationId)
                .build();
        CurrentInvocation.runWithout(() -> listeners.forEach(listener -> {
            try {
                listener.onRequest(requestContext);
            } catch (Exception e) {
                LOG.warn(
                        "An exception occurred during the invocation of the chat model listener. "
                                + "This exception has been ignored.",
                        e);
            }
        }));
    }

    static void onFirstPartialResponse(
            ChatRequest chatRequest,
            ModelProvider modelProvider,
            Map<Object, Object> attributes,
            UUID invocationId,
            List<ChatModelListener> listeners) {
        if (isNullOrEmpty(listeners)) {
            return;
        }
        ChatModelPartialResponseContext partialResponseContext = ChatModelPartialResponseContext.builder()
                .chatRequest(chatRequest)
                .modelProvider(modelProvider)
                .attributes(attributes)
                .invocationId(invocationId)
                .build();
        CurrentInvocation.runWithout(() -> listeners.forEach(listener -> {
            try {
                listener.onFirstPartialResponse(partialResponseContext);
            } catch (Exception e) {
                LOG.warn(
                        "An exception occurred during the invocation of the chat model listener. "
                                + "This exception has been ignored.",
                        e);
            }
        }));
    }

    static void onResponse(
            ChatResponse chatResponse,
            ChatRequest chatRequest,
            ModelProvider modelProvider,
            Map<Object, Object> attributes,
            UUID invocationId,
            List<ChatModelListener> listeners) {
        if (isNullOrEmpty(listeners)) {
            return;
        }
        ChatModelResponseContext responseContext = ChatModelResponseContext.builder()
                .chatResponse(chatResponse)
                .chatRequest(chatRequest)
                .modelProvider(modelProvider)
                .attributes(attributes)
                .invocationId(invocationId)
                .build();
        CurrentInvocation.runWithout(() -> listeners.forEach(listener -> {
            try {
                listener.onResponse(responseContext);
            } catch (Exception e) {
                LOG.warn(
                        "An exception occurred during the invocation of the chat model listener. "
                                + "This exception has been ignored.",
                        e);
            }
        }));
    }

    static void onError(
            Throwable error,
            ChatRequest chatRequest,
            ModelProvider modelProvider,
            Map<Object, Object> attributes,
            UUID invocationId,
            List<ChatModelListener> listeners) {
        if (isNullOrEmpty(listeners)) {
            return;
        }
        ChatModelErrorContext errorContext = ChatModelErrorContext.builder()
                .error(error)
                .chatRequest(chatRequest)
                .modelProvider(modelProvider)
                .attributes(attributes)
                .invocationId(invocationId)
                .build();
        CurrentInvocation.runWithout(() -> listeners.forEach(listener -> {
            try {
                listener.onError(errorContext);
            } catch (Exception e) {
                LOG.warn(
                        "An exception occurred during the invocation of the chat model listener. "
                                + "This exception has been ignored.",
                        e);
            }
        }));
    }
}
