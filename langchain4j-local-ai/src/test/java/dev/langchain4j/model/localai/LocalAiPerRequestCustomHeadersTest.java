package dev.langchain4j.model.localai;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.exception.UnsupportedFeatureException;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;

class LocalAiPerRequestCustomHeadersTest {

    private static final ChatRequest CHAT_REQUEST = ChatRequest.builder()
            .messages(UserMessage.from("Hello"))
            .customHeaders(Map.of("X-Correlation-Id", "123"))
            .build();

    @Test
    void chat_model_should_reject_per_request_headers() {

        // given
        LocalAiChatModel model = LocalAiChatModel.builder()
                .baseUrl("http://localhost:1/v1")
                .modelName("test-model")
                .build();

        // when-then
        assertThatThrownBy(() -> model.chat(CHAT_REQUEST))
                .isExactlyInstanceOf(UnsupportedFeatureException.class)
                .hasMessageContaining("httpParameters");
    }

    @Test
    void streaming_chat_model_should_report_rejected_per_request_headers_through_on_error() {

        // given
        LocalAiStreamingChatModel model = LocalAiStreamingChatModel.builder()
                .baseUrl("http://localhost:1/v1")
                .modelName("test-model")
                .build();

        CompletableFuture<ChatResponse> futureResponse = new CompletableFuture<>();

        // when
        model.chat(CHAT_REQUEST, new StreamingChatResponseHandler() {

            @Override
            public void onCompleteResponse(ChatResponse completeResponse) {
                futureResponse.complete(completeResponse);
            }

            @Override
            public void onError(Throwable error) {
                futureResponse.completeExceptionally(error);
            }
        });

        // then
        assertThat(futureResponse)
                .failsWithin(5, SECONDS)
                .withThrowableThat()
                .havingCause()
                .isExactlyInstanceOf(UnsupportedFeatureException.class)
                .withMessageContaining("httpParameters");
    }
}
