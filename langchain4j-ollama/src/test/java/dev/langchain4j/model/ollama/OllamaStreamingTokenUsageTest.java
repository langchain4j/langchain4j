package dev.langchain4j.model.ollama;

import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.http.client.MockHttpClient;
import dev.langchain4j.http.client.MockHttpClientBuilder;
import dev.langchain4j.http.client.sse.ServerSentEvent;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class OllamaStreamingTokenUsageTest {

    @Test
    void should_keep_output_tokens_when_final_chunk_omits_prompt_eval_count() throws Exception {
        // Ollama drops zero-valued prompt_eval_count (omitempty), e.g. when the whole prompt was served from cache
        ServerSentEvent contentEvent = new ServerSentEvent(
                null, "{\"model\":\"llama3\",\"message\":{\"role\":\"assistant\",\"content\":\"Hi\"},\"done\":false}");
        ServerSentEvent doneEvent = new ServerSentEvent(
                null,
                "{\"model\":\"llama3\",\"message\":{\"role\":\"assistant\",\"content\":\"\"},\"done\":true,\"done_reason\":\"stop\",\"total_duration\":181553584,\"eval_count\":8,\"eval_duration\":42000000}");

        MockHttpClient mockHttpClient = MockHttpClient.thatAlwaysResponds(List.of(contentEvent, doneEvent));
        OllamaStreamingChatModel model = OllamaStreamingChatModel.builder()
                .httpClientBuilder(new MockHttpClientBuilder(mockHttpClient))
                .baseUrl("http://localhost:11434")
                .modelName("llama3")
                .build();

        CompletableFuture<ChatResponse> future = new CompletableFuture<>();
        model.chat("hello", new StreamingChatResponseHandler() {
            @Override
            public void onPartialResponse(String partialResponse) {}

            @Override
            public void onCompleteResponse(ChatResponse completeResponse) {
                future.complete(completeResponse);
            }

            @Override
            public void onError(Throwable error) {
                future.completeExceptionally(error);
            }
        });

        ChatResponse response = future.get(5, TimeUnit.SECONDS);

        assertThat(response.tokenUsage()).isNotNull();
        assertThat(response.tokenUsage().inputTokenCount()).isNull();
        assertThat(response.tokenUsage().outputTokenCount()).isEqualTo(8);
    }
}
