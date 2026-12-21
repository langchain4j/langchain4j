package dev.langchain4j.model.chat;

import static dev.langchain4j.internal.Exceptions.unwrapCompletionException;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.exception.AsyncNotSupportedException;
import dev.langchain4j.model.chat.listener.ChatModelErrorContext;
import dev.langchain4j.model.chat.listener.ChatModelListener;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.ChatResponseMetadata;
import dev.langchain4j.test.mock.MockChatModel;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class ChatModelAsyncDefaultTest {

    /**
     * A model that implements only the blocking {@link ChatModel#doChat(ChatRequest)}, leaving
     * {@link ChatModel#doChatAsync(ChatRequest)} as the throwing default.
     */
    static class BlockingOnlyChatModel implements ChatModel {
        @Override
        public ChatResponse doChat(ChatRequest chatRequest) {
            return ChatResponse.builder()
                    .aiMessage(AiMessage.from("Berlin"))
                    .metadata(ChatResponseMetadata.builder().build())
                    .build();
        }
    }

    @Test
    void chatAsync_of_a_blocking_only_model_fails_with_AsyncNotSupportedException() {
        ChatModel model = new BlockingOnlyChatModel();

        CompletableFuture<ChatResponse> future = model.chatAsync(
                ChatRequest.builder().messages(UserMessage.from("hi")).build());

        // The "not async" signal is an AsyncNotSupportedException (not an opaque RuntimeException), so the
        // asynchronous RAG orchestrators can recognize it and offload or fail loudly. It is delivered through the
        // future, not thrown synchronously.
        assertThatThrownBy(() -> future.get(5, SECONDS))
                .isInstanceOf(ExecutionException.class)
                .cause()
                .isExactlyInstanceOf(AsyncNotSupportedException.class)
                .hasMessageContaining("doChatAsync");
    }

    @Test
    void doChatAsync_default_returns_a_failed_future() {
        ChatModel model = new BlockingOnlyChatModel();

        CompletableFuture<ChatResponse> future = model.doChatAsync(
                ChatRequest.builder().messages(UserMessage.from("hi")).build());

        // The default signals "not async" through the returned future rather than throwing synchronously.
        assertThat(future).isCompletedExceptionally();
        assertThatThrownBy(future::get)
                .isInstanceOf(ExecutionException.class)
                .cause()
                .isExactlyInstanceOf(AsyncNotSupportedException.class)
                .hasMessageContaining("doChatAsync");
    }

    @Test
    void chat_of_a_blocking_only_model_still_works() {
        ChatModel model = new BlockingOnlyChatModel();

        ChatResponse response = model.chat(
                ChatRequest.builder().messages(UserMessage.from("hi")).build());

        assertThat(response.aiMessage().text()).isEqualTo("Berlin");
    }

    @Test
    void chatAsync_with_empty_list_of_messages_returns_a_failed_future() {
        ChatModel model = MockChatModel.thatResponds("Berlin");

        assertThat(model.chatAsync(List.of()))
                .failsWithin(Duration.ofSeconds(1))
                .withThrowableOfType(ExecutionException.class)
                .withCauseInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void chatAsync_without_messages_returns_a_failed_future() {
        ChatModel model = MockChatModel.thatResponds("Berlin");

        assertThat(model.chatAsync(new ChatMessage[0]))
                .failsWithin(Duration.ofSeconds(1))
                .withThrowableOfType(ExecutionException.class)
                .withCauseInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void chatAsync_with_null_user_message_returns_a_failed_future() {
        ChatModel model = MockChatModel.thatResponds("Berlin");

        assertThat(model.chatAsync((String) null))
                .failsWithin(Duration.ofSeconds(1))
                .withThrowableOfType(ExecutionException.class)
                .withCauseInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void chatAsync_with_null_chat_request_returns_a_failed_future() {
        ChatModel model = MockChatModel.thatResponds("Berlin");

        assertThat(model.chatAsync((ChatRequest) null))
                .failsWithin(Duration.ofSeconds(1))
                .withThrowableOfType(ExecutionException.class)
                .havingCause()
                .isInstanceOf(IllegalArgumentException.class)
                .withMessage("chatRequest cannot be null");
    }

    @Test
    void chatAsync_returns_a_failed_future_without_notifying_listeners_when_listeners_cannot_be_obtained() {
        MockChatModel model = spy(MockChatModel.thatResponds("Berlin"));
        IllegalStateException error = new IllegalStateException("cannot obtain listeners");
        doThrow(error).when(model).listeners();

        assertThat(model.chatAsync(
                        ChatRequest.builder().messages(UserMessage.from("hi")).build()))
                .failsWithin(Duration.ofSeconds(1))
                .withThrowableOfType(ExecutionException.class)
                .havingCause()
                .isSameAs(error);
        assertThat(model.requests()).isEmpty();
    }

    @Test
    void chatAsync_with_user_message_propagates_cancellation_to_the_model_call() {
        MockChatModel model = spy(MockChatModel.thatResponds("Berlin"));
        CompletableFuture<ChatResponse> inFlight = new CompletableFuture<>();
        doReturn(inFlight).when(model).chatAsync(any(ChatRequest.class));

        model.chatAsync("hi").cancel(true);

        assertThat(inFlight).isCancelled();
    }

    @Test
    void chatAsync_returns_a_failed_future_without_notifying_listeners_when_the_request_cannot_be_prepared() {
        ChatModelListener listener = mock(ChatModelListener.class);
        MockChatModel model = spy(MockChatModel.thatResponds("Berlin").withListeners(listener));
        IllegalStateException error = new IllegalStateException("cannot merge default parameters");
        doThrow(error).when(model).defaultRequestParameters();

        CompletableFuture<ChatResponse> future = model.chatAsync(
                ChatRequest.builder().messages(UserMessage.from("hi")).build());

        assertThat(future)
                .failsWithin(Duration.ofSeconds(1))
                .withThrowableOfType(ExecutionException.class)
                .havingCause()
                .isSameAs(error);
        verifyNoInteractions(listener);
    }

    @Test
    void chatAsync_returns_a_failed_future_and_notifies_listeners_once_when_doChatAsync_returns_null() {
        ChatModelListener listener = mock(ChatModelListener.class);
        MockChatModel model = spy(MockChatModel.thatResponds("Berlin").withListeners(listener));
        doReturn(null).when(model).doChatAsync(any());

        CompletableFuture<ChatResponse> future = model.chatAsync(
                ChatRequest.builder().messages(UserMessage.from("hi")).build());

        assertThat(future)
                .failsWithin(Duration.ofSeconds(1))
                .withThrowableOfType(ExecutionException.class)
                .havingCause()
                .isInstanceOf(IllegalStateException.class)
                .withMessageContaining("doChatAsync(ChatRequest) returned null");
        Throwable failure = unwrapCompletionException(
                future.handle((response, error) -> error).join());
        ArgumentCaptor<ChatModelErrorContext> errorContext = ArgumentCaptor.forClass(ChatModelErrorContext.class);
        verify(listener).onRequest(any());
        verify(listener).onError(errorContext.capture());
        verify(listener, never()).onResponse(any());
        assertThat(errorContext.getValue().error()).isSameAs(failure);
    }

    @Test
    void chatAsync_returns_a_failed_future_and_notifies_listeners_once_when_doChatAsync_throws_an_error() {
        ChatModelListener listener = mock(ChatModelListener.class);
        MockChatModel model = spy(MockChatModel.thatResponds("Berlin").withListeners(listener));
        NoClassDefFoundError error = new NoClassDefFoundError("MissingOptionalDependency");
        doThrow(error).when(model).doChatAsync(any());

        CompletableFuture<ChatResponse> future = model.chatAsync(
                ChatRequest.builder().messages(UserMessage.from("hi")).build());

        assertThat(future)
                .failsWithin(Duration.ofSeconds(1))
                .withThrowableOfType(ExecutionException.class)
                .havingCause()
                .isSameAs(error);
        ArgumentCaptor<ChatModelErrorContext> errorContext = ArgumentCaptor.forClass(ChatModelErrorContext.class);
        verify(listener).onRequest(any());
        verify(listener).onError(errorContext.capture());
        verify(listener, never()).onResponse(any());
        assertThat(errorContext.getValue().error()).isSameAs(error);
    }

    @Test
    void chatAsync_returns_a_failed_future_when_the_overload_with_options_throws() {
        MockChatModel model = spy(MockChatModel.thatResponds("Berlin"));
        IllegalStateException failure = new IllegalStateException("cannot prepare the request");
        doThrow(failure).when(model).chatAsync(any(ChatRequest.class), any(ChatRequestOptions.class));

        CompletableFuture<ChatResponse> future = model.chatAsync(
                ChatRequest.builder().messages(UserMessage.from("hi")).build());

        assertThat(future)
                .failsWithin(Duration.ofSeconds(1))
                .withThrowableOfType(ExecutionException.class)
                .havingCause()
                .isSameAs(failure);
    }

    @Test
    void chatAsync_returns_a_failed_future_when_the_overload_with_options_returns_null() {
        MockChatModel model = spy(MockChatModel.thatResponds("Berlin"));
        doReturn(null).when(model).chatAsync(any(ChatRequest.class), any(ChatRequestOptions.class));

        CompletableFuture<ChatResponse> future = model.chatAsync(
                ChatRequest.builder().messages(UserMessage.from("hi")).build());

        assertThat(future)
                .failsWithin(Duration.ofSeconds(1))
                .withThrowableOfType(ExecutionException.class)
                .havingCause()
                .isInstanceOf(IllegalStateException.class)
                .withMessageEndingWith(".chatAsync(ChatRequest, ChatRequestOptions) returned null");
    }

    @Test
    void chatAsync_returns_a_failed_future_without_calling_the_model_when_a_listener_on_request_throws_an_error() {
        ChatModelListener listener = mock(ChatModelListener.class);
        NoClassDefFoundError error = new NoClassDefFoundError("MissingOptionalDependency");
        doThrow(error).when(listener).onRequest(any());
        MockChatModel model = spy(MockChatModel.thatResponds("Berlin").withListeners(listener));

        CompletableFuture<ChatResponse> future = model.chatAsync(
                ChatRequest.builder().messages(UserMessage.from("hi")).build());

        assertThat(future)
                .failsWithin(Duration.ofSeconds(1))
                .withThrowableOfType(ExecutionException.class)
                .havingCause()
                .isSameAs(error);
        verify(model, never()).doChatAsync(any());
    }
}
