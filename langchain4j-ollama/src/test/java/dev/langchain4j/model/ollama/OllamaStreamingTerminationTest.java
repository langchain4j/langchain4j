package dev.langchain4j.model.ollama;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import dev.langchain4j.exception.RetriableException;
import dev.langchain4j.model.StreamingResponseHandler;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.PartialResponse;
import dev.langchain4j.model.chat.response.PartialResponseContext;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import dev.langchain4j.model.output.Response;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Verifies that a stream delivers exactly one terminal signal (completion or error), whatever way it ends, and none
 * when the caller cancels it. A local {@link HttpServer} replays the responses, so Ollama is not needed.
 */
class OllamaStreamingTerminationTest {

    private static final String CHAT_CHUNK =
            "{\"model\":\"llama3\",\"message\":{\"role\":\"assistant\",\"content\":\"Hel\"},\"done\":false}\n";
    private static final String LAST_CHAT_CHUNK =
            "{\"model\":\"llama3\",\"message\":{\"role\":\"assistant\",\"content\":\"lo\"},\"done\":true,"
                    + "\"done_reason\":\"stop\",\"prompt_eval_count\":1,\"eval_count\":2}\n";
    private static final String COMPLETION_CHUNK = "{\"model\":\"llama3\",\"response\":\"Hel\",\"done\":false}\n";
    private static final String LAST_COMPLETION_CHUNK =
            "{\"model\":\"llama3\",\"response\":\"lo\",\"done\":true,\"prompt_eval_count\":1,\"eval_count\":2}\n";
    private static final String ERROR = "{\"error\":\"model runner has unexpectedly stopped\"}\n";

    private final BlockingQueue<Object> terminalSignals = new LinkedBlockingQueue<>();

    private HttpServer server;
    private String body;
    private int missingBytes;

    @BeforeEach
    void startServer() throws Exception {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            byte[] bytes = body.getBytes(UTF_8);
            int contentLength = bytes.length + missingBytes;
            exchange.sendResponseHeaders(200, contentLength == 0 ? -1 : contentLength);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    @Test
    void chat_should_complete_once_when_stream_ends_with_done() throws Exception {
        body = CHAT_CHUNK + LAST_CHAT_CHUNK;

        chat();

        ChatResponse response = (ChatResponse) theOnlyTerminalSignal();
        assertThat(response.aiMessage().text()).isEqualTo("Hello");
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "", // empty body
                CHAT_CHUNK, // the last chunk is missing
                CHAT_CHUNK + "{\"model\":\"llama3\",\"message\":{\"role\":\"assis" // the last chunk is cut off
            })
    void chat_should_fail_once_when_stream_ends_before_done(String truncatedBody) throws Exception {
        body = truncatedBody;

        chat();

        assertThat(theOnlyTerminalSignal())
                .isInstanceOf(RetriableException.class)
                .hasToString("dev.langchain4j.exception.RetriableException: "
                        + "Ollama stream ended before a chunk with \"done\": true");
    }

    @Test
    void chat_should_fail_once_when_stream_contains_error() throws Exception {
        body = CHAT_CHUNK + ERROR;

        chat();

        assertThat(theOnlyTerminalSignal()).isInstanceOf(OllamaStreamingException.class);
    }

    @Test
    void chat_should_fail_once_when_connection_is_cut() throws Exception {
        body = CHAT_CHUNK;
        missingBytes = 100;

        chat();

        assertThat(theOnlyTerminalSignal()).isInstanceOf(Exception.class).isNotInstanceOf(RetriableException.class);
    }

    @Test
    void chat_should_complete_once_when_connection_is_cut_after_done() throws Exception {
        body = CHAT_CHUNK + LAST_CHAT_CHUNK;
        missingBytes = 100;

        chat();

        assertThat(theOnlyTerminalSignal()).isInstanceOf(ChatResponse.class);
    }

    @Test
    void chat_should_not_report_anything_when_cancelled_by_caller() throws Exception {
        body = CHAT_CHUNK + CHAT_CHUNK;

        chatModel().chat("Hi", new RecordingChatHandler() {
            @Override
            public void onPartialResponse(PartialResponse partialResponse, PartialResponseContext context) {
                context.streamingHandle().cancel();
            }
        });

        assertThat(terminalSignals.poll(1, SECONDS)).isNull();
    }

    @Test
    void completion_should_complete_once_when_stream_ends_with_done() throws Exception {
        body = COMPLETION_CHUNK + LAST_COMPLETION_CHUNK;

        complete();

        Response<?> response = (Response<?>) theOnlyTerminalSignal();
        assertThat(response.content()).isEqualTo("Hello");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", COMPLETION_CHUNK})
    void completion_should_fail_once_when_stream_ends_before_done(String truncatedBody) throws Exception {
        body = truncatedBody;

        complete();

        assertThat(theOnlyTerminalSignal()).isInstanceOf(RetriableException.class);
    }

    @Test
    void completion_should_fail_once_when_stream_contains_error() throws Exception {
        body = COMPLETION_CHUNK + ERROR;

        complete();

        assertThat(theOnlyTerminalSignal()).isInstanceOf(OllamaStreamingException.class);
    }

    private Object theOnlyTerminalSignal() throws InterruptedException {
        Object signal = terminalSignals.poll(5, SECONDS);
        assertThat(signal).as("terminal signal").isNotNull();
        assertThat(terminalSignals.poll(300, MILLISECONDS))
                .as("second terminal signal")
                .isNull();
        return signal;
    }

    private void chat() {
        chatModel().chat("Hi", new RecordingChatHandler());
    }

    private OllamaStreamingChatModel chatModel() {
        return OllamaStreamingChatModel.builder()
                .baseUrl(baseUrl())
                .modelName("llama3")
                .build();
    }

    private void complete() {
        OllamaStreamingLanguageModel.builder()
                .baseUrl(baseUrl())
                .modelName("llama3")
                .build()
                .generate("Hi", new StreamingResponseHandler<>() {
                    @Override
                    public void onNext(String token) {}

                    @Override
                    public void onComplete(Response<String> response) {
                        terminalSignals.add(response);
                    }

                    @Override
                    public void onError(Throwable error) {
                        terminalSignals.add(error);
                    }
                });
    }

    private String baseUrl() {
        return "http://" + server.getAddress().getAddress().getHostAddress() + ":"
                + server.getAddress().getPort();
    }

    private class RecordingChatHandler implements StreamingChatResponseHandler {

        @Override
        public void onCompleteResponse(ChatResponse completeResponse) {
            terminalSignals.add(completeResponse);
        }

        @Override
        public void onError(Throwable error) {
            terminalSignals.add(error);
        }
    }
}
