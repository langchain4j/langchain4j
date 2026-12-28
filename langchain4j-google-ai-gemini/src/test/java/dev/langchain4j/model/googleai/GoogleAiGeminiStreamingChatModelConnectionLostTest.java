package dev.langchain4j.model.googleai;

import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.http.client.MockHttpClient;
import dev.langchain4j.http.client.MockHttpClientBuilder;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import java.io.IOException;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;

class GoogleAiGeminiStreamingChatModelConnectionLostTest {

    private static final String FIRST_CHUNK =
            "data: {\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"Hello\"}],\"role\":\"model\"}}]}\n\n";

    private static final String WORLD_CHUNK =
            "data: {\"candidates\":[{\"content\":{\"parts\":[{\"text\":\" world\"}],\"role\":\"model\"}}]}\n\n";

    @Test
    void should_only_report_the_error_when_the_connection_is_lost_during_the_stream() {
        IOException connectionLost = new IOException("Connection reset");

        RecordingHandler handler = chat(MockHttpClient.thatLosesConnectionAfter(FIRST_CHUNK, connectionLost));

        assertThat(handler.partialResponses).containsExactly("Hello");
        assertThat(handler.errors).hasSize(1);
        assertThat(handler.errors.get(0)).hasRootCause(connectionLost);
        assertThat(handler.completeResponses).isEmpty();
    }

    @Test
    void should_only_report_the_error_when_a_chunk_cannot_be_parsed() {
        IOException connectionLost = new IOException("Connection reset");

        RecordingHandler handler = chat(MockHttpClient.thatLosesConnectionAfter(
                FIRST_CHUNK + "data: {not json\n\n" + WORLD_CHUNK, connectionLost));

        assertThat(handler.partialResponses).containsExactly("Hello");
        assertThat(handler.errors).hasSize(1);
        assertThat(handler.completeResponses).isEmpty();
    }

    private static RecordingHandler chat(MockHttpClient httpClient) {
        GoogleAiGeminiStreamingChatModel model = GoogleAiGeminiStreamingChatModel.builder()
                .httpClientBuilder(new MockHttpClientBuilder(httpClient))
                .baseUrl("http://localhost")
                .apiKey("does not matter")
                .modelName("gemini-2.5-flash")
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
