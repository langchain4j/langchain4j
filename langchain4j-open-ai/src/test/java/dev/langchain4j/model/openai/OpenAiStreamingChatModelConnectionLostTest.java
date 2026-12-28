package dev.langchain4j.model.openai;

import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.http.client.HttpClient;
import dev.langchain4j.http.client.MockHttpClient;
import dev.langchain4j.http.client.MockHttpClientBuilder;
import dev.langchain4j.http.client.sse.ServerSentEvent;
import dev.langchain4j.model.StreamingResponseHandler;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import dev.langchain4j.model.output.Response;
import java.io.IOException;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;

class OpenAiStreamingChatModelConnectionLostTest {

    private static final String HELLO_CHUNK =
            "{\"id\":\"chatcmpl-1\",\"object\":\"chat.completion.chunk\",\"created\":1,\"model\":\"gpt-4o-mini\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"Hello\"}}]}";

    private static final String WORLD_CHUNK =
            "{\"id\":\"chatcmpl-1\",\"object\":\"chat.completion.chunk\",\"created\":1,\"model\":\"gpt-4o-mini\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\" world\"}}]}";

    private static final String ERROR_EVENT = "event: error\ndata: {\"error\":{\"message\":\"overloaded\"}}\n\n";

    @Test
    void should_only_report_the_error_when_the_connection_is_lost_during_the_stream() {
        IOException connectionLost = new IOException("Connection reset");

        RecordingHandler handler = chat(MockHttpClient.thatLosesConnectionAfter(sse(HELLO_CHUNK), connectionLost));

        assertThat(handler.partialResponses).containsExactly("Hello");
        assertThat(handler.errors).hasSize(1);
        assertThat(handler.errors.get(0)).hasRootCause(connectionLost);
        assertThat(handler.completeResponses).isEmpty();
    }

    @Test
    void should_complete_when_the_connection_is_lost_after_the_end_of_the_stream() {
        IOException connectionLost = new IOException("Connection reset");

        RecordingHandler handler = chat(MockHttpClient.thatLosesConnectionAfter(
                sse(HELLO_CHUNK) + sse(WORLD_CHUNK) + sse("[DONE]"), connectionLost));

        assertThat(handler.partialResponses).containsExactly("Hello", " world");
        assertThat(handler.errors).isEmpty();
        assertThat(handler.completeResponses).hasSize(1);
        assertThat(handler.completeResponses.get(0).aiMessage().text()).isEqualTo("Hello world");
    }

    @Test
    void should_report_only_one_error_when_the_connection_is_lost_before_the_first_event() {
        IOException connectionLost = new IOException("Connection reset");

        RecordingHandler handler = chat(MockHttpClient.thatLosesConnectionAfter("", connectionLost));

        assertThat(handler.partialResponses).isEmpty();
        assertThat(handler.errors).hasSize(1);
        assertThat(handler.errors.get(0)).hasRootCause(connectionLost);
        assertThat(handler.completeResponses).isEmpty();
    }

    @Test
    void should_only_report_the_error_when_the_stream_contains_an_error_event() {
        MockHttpClient httpClient = MockHttpClient.thatAlwaysResponds(List.of(
                new ServerSentEvent(null, HELLO_CHUNK),
                new ServerSentEvent("error", "{\"error\":{\"message\":\"overloaded\"}}"),
                new ServerSentEvent(null, "[DONE]")));

        RecordingHandler handler = chat(httpClient);

        assertThat(handler.partialResponses).containsExactly("Hello");
        assertThat(handler.errors).hasSize(1);
        assertThat(handler.errors.get(0)).hasMessageContaining("overloaded");
        assertThat(handler.completeResponses).isEmpty();
    }

    @Test
    void should_ignore_events_after_an_error_event() {
        MockHttpClient httpClient = MockHttpClient.thatAlwaysResponds(List.of(
                new ServerSentEvent(null, HELLO_CHUNK),
                new ServerSentEvent("error", "{\"error\":{\"message\":\"overloaded\"}}"),
                new ServerSentEvent(null, WORLD_CHUNK),
                new ServerSentEvent(null, "[DONE]")));

        RecordingHandler handler = chat(httpClient);

        assertThat(handler.partialResponses).containsExactly("Hello");
        assertThat(handler.errors).hasSize(1);
        assertThat(handler.errors.get(0)).hasMessageContaining("overloaded");
        assertThat(handler.completeResponses).isEmpty();
    }

    @Test
    void should_report_only_one_error_when_the_connection_is_lost_after_an_error_event() {
        IOException connectionLost = new IOException("Connection reset");

        RecordingHandler handler =
                chat(MockHttpClient.thatLosesConnectionAfter(sse(HELLO_CHUNK) + ERROR_EVENT, connectionLost));

        assertThat(handler.partialResponses).containsExactly("Hello");
        assertThat(handler.errors).hasSize(1);
        assertThat(handler.errors.get(0)).hasMessageContaining("overloaded");
        assertThat(handler.completeResponses).isEmpty();
    }

    @Test
    void should_only_report_the_error_when_a_chunk_cannot_be_parsed() {
        MockHttpClient httpClient = MockHttpClient.thatAlwaysResponds(List.of(
                new ServerSentEvent(null, HELLO_CHUNK),
                new ServerSentEvent(null, "{not json"),
                new ServerSentEvent(null, WORLD_CHUNK),
                new ServerSentEvent(null, "[DONE]")));

        RecordingHandler handler = chat(httpClient);

        assertThat(handler.partialResponses).containsExactly("Hello");
        assertThat(handler.errors).hasSize(1);
        assertThat(handler.completeResponses).isEmpty();
    }

    @Test
    void should_keep_streaming_and_complete_when_a_language_model_callback_throws() {
        MockHttpClient httpClient = MockHttpClient.thatAlwaysResponds(List.of(
                new ServerSentEvent(null, completionChunk("Hello")),
                new ServerSentEvent(null, completionChunk(" world")),
                new ServerSentEvent(null, "[DONE]")));
        OpenAiStreamingLanguageModel model = OpenAiStreamingLanguageModel.builder()
                .httpClientBuilder(new MockHttpClientBuilder(httpClient))
                .baseUrl("http://localhost")
                .apiKey("does not matter")
                .modelName("gpt-3.5-turbo-instruct")
                .build();
        RuntimeException userException = new RuntimeException("user code failed");
        List<String> tokens = new CopyOnWriteArrayList<>();
        List<Throwable> errors = new CopyOnWriteArrayList<>();
        List<Response<String>> completeResponses = new CopyOnWriteArrayList<>();

        model.generate("Hi", new StreamingResponseHandler<>() {

            @Override
            public void onNext(String token) {
                tokens.add(token);
                throw userException;
            }

            @Override
            public void onComplete(Response<String> response) {
                completeResponses.add(response);
            }

            @Override
            public void onError(Throwable error) {
                errors.add(error);
            }
        });

        assertThat(tokens).containsExactly("Hello", " world");
        assertThat(errors).hasSize(2);
        assertThat(errors).containsOnly(userException);
        assertThat(completeResponses).hasSize(1);
        assertThat(completeResponses.get(0).content()).isEqualTo("Hello world");
    }

    private static String sse(String data) {
        return "data: " + data + "\n\n";
    }

    private static String completionChunk(String text) {
        return "{\"id\":\"cmpl-1\",\"object\":\"text_completion\",\"created\":1,\"model\":\"gpt-3.5-turbo-instruct\",\"choices\":[{\"index\":0,\"text\":\""
                + text + "\"}]}";
    }

    private static RecordingHandler chat(HttpClient httpClient) {
        OpenAiStreamingChatModel model = OpenAiStreamingChatModel.builder()
                .httpClientBuilder(new MockHttpClientBuilder(httpClient))
                .baseUrl("http://localhost")
                .apiKey("does not matter")
                .modelName("gpt-4o-mini")
                .build();
        RecordingHandler handler = new RecordingHandler();
        model.chat("Hi", handler);
        return handler;
    }

    private static class RecordingHandler implements StreamingChatResponseHandler {

        final List<String> partialResponses = new CopyOnWriteArrayList<>();
        final List<ChatResponse> completeResponses = new CopyOnWriteArrayList<>();
        final List<Throwable> errors = new CopyOnWriteArrayList<>();

        @Override
        public void onPartialResponse(String partialResponse) {
            partialResponses.add(partialResponse);
        }

        @Override
        public void onCompleteResponse(ChatResponse completeResponse) {
            completeResponses.add(completeResponse);
        }

        @Override
        public void onError(Throwable error) {
            errors.add(error);
        }
    }
}
