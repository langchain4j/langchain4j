package dev.langchain4j.mcp.client.transport.websocket;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import dev.langchain4j.mcp.client.transport.McpOperationHandler;
import java.net.http.WebSocket;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.slf4j.LoggerFactory;

/**
 * A server must not be able to make the client buffer an unbounded amount of data
 * by sending a WebSocket message that never ends.
 */
class WebSocketMcpListenerTest {

    private final McpOperationHandler operationHandler = mock(McpOperationHandler.class);
    private final WebSocket webSocket = mock(WebSocket.class);
    private final AtomicInteger closeCallbacks = new AtomicInteger();

    private WebSocketMcpListener listener(int maxMessageSize) {
        when(webSocket.sendClose(anyInt(), anyString())).thenReturn(CompletableFuture.completedFuture(webSocket));
        return new WebSocketMcpListener(
                operationHandler,
                LoggerFactory.getLogger(WebSocketMcpListenerTest.class),
                false,
                closeCallbacks::incrementAndGet,
                () -> {},
                maxMessageSize);
    }

    @Test
    void should_deliver_a_message_split_across_frames_below_the_limit() {
        WebSocketMcpListener listener = listener(10);

        listener.onText(webSocket, "12345", false);
        listener.onText(webSocket, "67890", true);

        verify(operationHandler).onMessage("1234567890");
        verify(webSocket, times(2)).request(1);
        verify(webSocket, never()).sendClose(anyInt(), anyString());
    }

    @Test
    void should_close_the_connection_when_a_message_exceeds_the_limit() {
        WebSocketMcpListener listener = listener(10);

        listener.onText(webSocket, "123456", false);
        listener.onText(webSocket, "789012", false);

        verify(operationHandler, never()).onMessage(anyString());
        verify(operationHandler).cancelAllPendingOperations(contains("exceeds the maximum size of 10 bytes"));
        assertThat(closeCallbacks.get()).isEqualTo(1);
        verify(webSocket).sendClose(1009, "Message too big");
        verify(webSocket).abort();
        verify(webSocket, times(1)).request(anyLong());
    }

    @Test
    void should_limit_each_message_separately() {
        WebSocketMcpListener listener = listener(10);

        listener.onText(webSocket, "12345678", true);
        listener.onText(webSocket, "87654321", true);

        verify(operationHandler).onMessage("12345678");
        verify(operationHandler).onMessage("87654321");
        verify(webSocket, never()).sendClose(anyInt(), anyString());
    }

    @Test
    void should_count_the_message_size_in_utf8_bytes() {
        WebSocketMcpListener listener = listener(4);

        listener.onText(webSocket, "žž", true);
        listener.onText(webSocket, "🦋", true);
        verify(webSocket, never()).sendClose(anyInt(), anyString());

        listener.onText(webSocket, "žžž", true);
        verify(webSocket).sendClose(1009, "Message too big");
    }

    @Test
    void should_reject_a_non_positive_limit() {
        assertThatThrownBy(() -> WebSocketMcpTransport.builder()
                        .url("ws://localhost/mcp")
                        .maxMessageSize(0)
                        .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("maxMessageSize");
    }

    @Test
    void should_cancel_pending_operations_and_run_callbacks_in_order_on_error() {
        Runnable onClose = mock(Runnable.class);
        Runnable onFailure = mock(Runnable.class);
        WebSocketMcpListener listener = new WebSocketMcpListener(
                operationHandler, LoggerFactory.getLogger(WebSocketMcpListenerTest.class), false, onClose, onFailure);

        listener.onError(webSocket, new RuntimeException("connection reset"));

        InOrder inOrder = inOrder(onClose, operationHandler, onFailure);
        inOrder.verify(onClose).run();
        inOrder.verify(operationHandler).cancelAllPendingOperations("connection reset");
        inOrder.verify(onFailure).run();
    }

    @Test
    void should_handle_null_callbacks_and_missing_error_message_on_error() {
        newListenerWithNullCallbacks().onError(webSocket, new IllegalStateException());
        verify(operationHandler).cancelAllPendingOperations("IllegalStateException");

        newListenerWithNullCallbacks().onError(webSocket, new IllegalStateException("   "));
        verify(operationHandler, times(2)).cancelAllPendingOperations("IllegalStateException");

        newListenerWithNullCallbacks().onError(webSocket, null);
        verify(operationHandler).cancelAllPendingOperations("WebSocket error");

        assertThatCode(() -> newListenerWithNullCallbacks().onClose(webSocket, 1000, "bye"))
                .doesNotThrowAnyException();
        verify(operationHandler).cancelAllPendingOperations("Status 1000, Reason: bye");

        when(webSocket.sendClose(anyInt(), anyString())).thenReturn(CompletableFuture.completedFuture(webSocket));
        WebSocketMcpListener sizeLimited = new WebSocketMcpListener(
                operationHandler, LoggerFactory.getLogger(WebSocketMcpListenerTest.class), false, null, null, 4);
        assertThatCode(() -> sizeLimited.onText(webSocket, "123456", false)).doesNotThrowAnyException();
        verify(operationHandler).cancelAllPendingOperations(contains("exceeds the maximum size of 4 bytes"));
        verify(webSocket).sendClose(1009, "Message too big");
    }

    @Test
    void should_ignore_subsequent_error_after_message_too_big() {
        when(webSocket.sendClose(anyInt(), anyString())).thenReturn(CompletableFuture.completedFuture(webSocket));
        Runnable onClose = mock(Runnable.class);
        Runnable onFailure = mock(Runnable.class);
        WebSocketMcpListener listener = new WebSocketMcpListener(
                operationHandler,
                LoggerFactory.getLogger(WebSocketMcpListenerTest.class),
                false,
                onClose,
                onFailure,
                4);

        listener.onText(webSocket, "123456", false);
        listener.onError(webSocket, new RuntimeException("socket aborted"));

        verify(onClose, times(1)).run();
        verify(operationHandler, times(1)).cancelAllPendingOperations(anyString());
        verifyNoInteractions(onFailure);
    }

    @Test
    void should_skip_cancellation_and_failure_when_termination_gate_returns_false() {
        when(webSocket.sendClose(anyInt(), anyString())).thenReturn(CompletableFuture.completedFuture(webSocket));
        Runnable onFailure = mock(Runnable.class);

        WebSocketMcpListener onErrorListener = WebSocketMcpListener.withTerminationGate(
                operationHandler,
                LoggerFactory.getLogger(WebSocketMcpListenerTest.class),
                false,
                () -> false,
                onFailure,
                4);
        onErrorListener.onError(webSocket, new RuntimeException("stale"));

        WebSocketMcpListener onCloseListener = WebSocketMcpListener.withTerminationGate(
                operationHandler,
                LoggerFactory.getLogger(WebSocketMcpListenerTest.class),
                false,
                () -> false,
                onFailure,
                4);
        onCloseListener.onClose(webSocket, 1000, "stale");

        WebSocketMcpListener tooBigListener = WebSocketMcpListener.withTerminationGate(
                operationHandler,
                LoggerFactory.getLogger(WebSocketMcpListenerTest.class),
                false,
                () -> false,
                onFailure,
                4);
        tooBigListener.onText(webSocket, "123456", false);

        verify(operationHandler, never()).cancelAllPendingOperations(anyString());
        verifyNoInteractions(onFailure);
        verify(webSocket).sendClose(1009, "Message too big");
    }

    @Test
    void should_ignore_duplicate_terminal_callbacks() {
        Runnable onClose = mock(Runnable.class);
        Runnable onFailure = mock(Runnable.class);
        WebSocketMcpListener listener = new WebSocketMcpListener(
                operationHandler, LoggerFactory.getLogger(WebSocketMcpListenerTest.class), false, onClose, onFailure);

        listener.onClose(webSocket, 1000, "normal");
        listener.onError(webSocket, new RuntimeException("late"));

        verify(onClose, times(1)).run();
        verify(operationHandler, times(1)).cancelAllPendingOperations("Status 1000, Reason: normal");
        verifyNoInteractions(onFailure);
    }

    private WebSocketMcpListener newListenerWithNullCallbacks() {
        return new WebSocketMcpListener(
                operationHandler, LoggerFactory.getLogger(WebSocketMcpListenerTest.class), false, null, null);
    }
}
