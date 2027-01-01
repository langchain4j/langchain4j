package dev.langchain4j.http.client.apache;

import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.http.client.HttpMethod;
import dev.langchain4j.http.client.HttpRequest;
import dev.langchain4j.http.client.sse.ServerSentEvent;
import dev.langchain4j.http.client.sse.ServerSentEventListener;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class ApacheHttpClientStreamingDeliveryTest {

    @Test
    void delivers_each_event_when_it_arrives_instead_of_buffering_the_whole_response() throws Exception {
        try (ServerSocket server = new ServerSocket(0)) {
            CountDownLatch releaseServer = new CountDownLatch(1);
            Thread serverThread = new Thread(() -> {
                try (Socket socket = server.accept()) {
                    socket.getInputStream().read(new byte[10_000]);
                    OutputStream out = socket.getOutputStream();
                    out.write("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nConnection: close\r\n\r\n"
                            .getBytes(StandardCharsets.UTF_8));
                    out.write("data: first\n\n".getBytes(StandardCharsets.UTF_8));
                    out.flush();
                    // keep the response open until the first event has been delivered
                    releaseServer.await(10, TimeUnit.SECONDS);
                    out.write("data: second\n\n".getBytes(StandardCharsets.UTF_8));
                    out.flush();
                } catch (Exception ignored) {
                    // the client closing the connection ends the server thread
                }
            });
            serverThread.setDaemon(true);
            serverThread.start();

            List<String> events = new CopyOnWriteArrayList<>();
            CountDownLatch firstEvent = new CountDownLatch(1);
            CountDownLatch closed = new CountDownLatch(1);
            HttpRequest request = HttpRequest.builder()
                    .method(HttpMethod.GET)
                    .url("http://localhost:" + server.getLocalPort())
                    .build();

            ApacheHttpClient.builder().build().execute(request, new ServerSentEventListener() {
                @Override
                public void onEvent(ServerSentEvent event) {
                    events.add(event.data());
                    firstEvent.countDown();
                }

                @Override
                public void onError(Throwable throwable) {
                    closed.countDown();
                }

                @Override
                public void onClose() {
                    closed.countDown();
                }
            });

            boolean deliveredWhileOpen = firstEvent.await(5, TimeUnit.SECONDS);
            releaseServer.countDown();
            assertThat(deliveredWhileOpen)
                    .as("first event delivered before the response ended")
                    .isTrue();
            assertThat(closed.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(events).containsExactly("first", "second");
        }
    }
}
