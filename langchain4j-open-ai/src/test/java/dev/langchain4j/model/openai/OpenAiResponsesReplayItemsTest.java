package dev.langchain4j.model.openai;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.http.client.MockHttpClient;
import dev.langchain4j.http.client.MockHttpClientBuilder;
import dev.langchain4j.http.client.SuccessfulHttpResponse;
import dev.langchain4j.http.client.sse.ServerSentEvent;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/**
 * Interleaved reasoning and function-call items must round-trip through an {@link AiMessage}
 * in their original order so a stateless ({@code store(false)}) conversation can be persisted
 * (for example while a tool waits for human approval) and resumed on another worker.
 */
class OpenAiResponsesReplayItemsTest {

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    private static final String OUTPUT = """
            [
              {"type":"reasoning","id":"rs_a","summary":[],"encrypted_content":"ciphertext-A"},
              {"type":"function_call","id":"fc_a","call_id":"call_a","name":"lookup","arguments":"{}"},
              {"type":"reasoning","id":"rs_b","summary":[],"encrypted_content":"ciphertext-B"},
              {"type":"function_call","id":"fc_b","call_id":"call_b","name":"ask","arguments":"{}"}
            ]
            """;

    private static final String RESPONSE = """
            {
              "id": "resp_test",
              "model": "gpt-5.4-mini",
              "object": "response",
              "status": "completed",
              "output": %s
            }
            """.formatted(OUTPUT);

    @Test
    void should_replay_interleaved_items_in_order__synchronous() throws Exception {
        MockHttpClient mockHttpClient = MockHttpClient.thatAlwaysResponds(
                SuccessfulHttpResponse.builder().statusCode(200).body(RESPONSE).build());
        OpenAiResponsesChatModel model = OpenAiResponsesChatModel.builder()
                .apiKey("test-key")
                .baseUrl("http://localhost")
                .httpClientBuilder(new MockHttpClientBuilder(mockHttpClient))
                .modelName("gpt-5.4-mini")
                .build();

        AiMessage aiMessage = model.chat(ChatRequest.builder()
                        .messages(UserMessage.from("Hi"))
                        .build())
                .aiMessage();

        assertThat(aiMessage.attribute("encrypted_reasoning", String.class)).isEqualTo("ciphertext-A");
        assertThat(aiMessage.toString()).doesNotContain("ciphertext-A", "ciphertext-B");

        model.chat(nextRequest(aiMessage));

        assertReplayOrder(OBJECT_MAPPER.readTree(mockHttpClient.requests().get(1).body()));
    }

    @Test
    void should_replay_interleaved_items_in_order__streaming() throws Exception {
        MockHttpClient streamingClient = MockHttpClient.thatAlwaysResponds(List.of(
                event("""
                        {"type":"response.output_item.done","output_index":1,"item":{"type":"function_call","id":"fc_a","call_id":"call_a","name":"lookup","arguments":"{}"}}"""),
                event("""
                        {"type":"response.output_item.done","output_index":3,"item":{"type":"function_call","id":"fc_b","call_id":"call_b","name":"ask","arguments":"{}"}}"""),
                event("""
                        {"type":"response.completed","response":{"id":"resp_test","model":"gpt-5.4-mini","status":"completed","output":%s}}"""
                        .formatted(OUTPUT))));

        CompletableFuture<ChatResponse> future = new CompletableFuture<>();
        OpenAiResponsesStreamingChatModel.builder()
                .apiKey("test-key")
                .baseUrl("http://localhost")
                .httpClientBuilder(new MockHttpClientBuilder(streamingClient))
                .modelName("gpt-5.4-mini")
                .build()
                .chat("Hi", new StreamingChatResponseHandler() {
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
        AiMessage aiMessage = future.get(5, TimeUnit.SECONDS).aiMessage();

        MockHttpClient mockHttpClient = MockHttpClient.thatAlwaysResponds(
                SuccessfulHttpResponse.builder().statusCode(200).body(RESPONSE).build());
        OpenAiResponsesChatModel model = OpenAiResponsesChatModel.builder()
                .apiKey("test-key")
                .baseUrl("http://localhost")
                .httpClientBuilder(new MockHttpClientBuilder(mockHttpClient))
                .modelName("gpt-5.4-mini")
                .build();
        model.chat(nextRequest(aiMessage));

        assertReplayOrder(OBJECT_MAPPER.readTree(mockHttpClient.request().body()));
    }

    private static ServerSentEvent event(String json) {
        return new ServerSentEvent(null, json);
    }

    private static ChatRequest nextRequest(AiMessage aiMessage) {
        return ChatRequest.builder()
                .messages(
                        UserMessage.from("Hi"),
                        aiMessage,
                        ToolExecutionResultMessage.from("call_a", "lookup", "result a"),
                        ToolExecutionResultMessage.from("call_b", "ask", "result b"))
                .build();
    }

    private static void assertReplayOrder(JsonNode requestBody) {
        JsonNode input = requestBody.get("input");
        // user message, then A -> call_a -> B -> call_b, then both tool results
        assertThat(input).hasSize(7);
        assertThat(input.get(1).get("type").asText()).isEqualTo("reasoning");
        assertThat(input.get(1).get("id").asText()).isEqualTo("rs_a");
        assertThat(input.get(1).get("encrypted_content").asText()).isEqualTo("ciphertext-A");
        assertThat(input.get(2).get("type").asText()).isEqualTo("function_call");
        assertThat(input.get(2).get("call_id").asText()).isEqualTo("call_a");
        assertThat(input.get(3).get("type").asText()).isEqualTo("reasoning");
        assertThat(input.get(3).get("id").asText()).isEqualTo("rs_b");
        assertThat(input.get(3).get("encrypted_content").asText()).isEqualTo("ciphertext-B");
        assertThat(input.get(4).get("type").asText()).isEqualTo("function_call");
        assertThat(input.get(4).get("call_id").asText()).isEqualTo("call_b");
        assertThat(input.get(5).get("type").asText()).isEqualTo("function_call_output");
        assertThat(input.get(5).get("call_id").asText()).isEqualTo("call_a");
        assertThat(input.get(6).get("type").asText()).isEqualTo("function_call_output");
        assertThat(input.get(6).get("call_id").asText()).isEqualTo("call_b");
    }
}
