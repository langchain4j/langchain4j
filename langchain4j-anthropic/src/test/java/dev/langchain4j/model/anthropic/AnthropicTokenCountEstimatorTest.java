package dev.langchain4j.model.anthropic;

import static dev.langchain4j.model.anthropic.internal.mapper.AnthropicMapper.CONTENT_BLOCKS_KEY;
import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.http.client.MockHttpClient;
import dev.langchain4j.http.client.MockHttpClientBuilder;
import dev.langchain4j.http.client.SuccessfulHttpResponse;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class AnthropicTokenCountEstimatorTest {

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    @Test
    void should_count_stored_blocks_of_a_message_with_thinking() throws Exception {
        // given a message with thinking and a web search, as the chat models send it back
        MockHttpClient httpClient = MockHttpClient.thatAlwaysResponds(SuccessfulHttpResponse.builder()
                .statusCode(200)
                .body("{\"input_tokens\": 42}")
                .build());
        AnthropicTokenCountEstimator estimator = AnthropicTokenCountEstimator.builder()
                .httpClientBuilder(new MockHttpClientBuilder(httpClient))
                .apiKey("test-key")
                .modelName("test-model")
                .build();
        AiMessage aiMessage = AiMessage.builder()
                .text("About 298,000.")
                .attributes(Map.of(
                        CONTENT_BLOCKS_KEY,
                        List.of(
                                Map.of("type", "thinking", "thinking", "", "signature", "sig-1"),
                                Map.of(
                                        "type",
                                        "server_tool_use",
                                        "id",
                                        "srvtoolu_1",
                                        "name",
                                        "web_search",
                                        "input",
                                        Map.of("query", "Ljubljana")),
                                Map.of(
                                        "type",
                                        "web_search_tool_result",
                                        "tool_use_id",
                                        "srvtoolu_1",
                                        "content",
                                        List.of(Map.of("type", "web_search_result", "encrypted_content", "enc-1"))),
                                Map.of("type", "text", "text", "About 298,000."))))
                .build();

        // when
        int tokenCount = estimator.estimateTokenCountInMessages(
                List.of(UserMessage.from("Population of Ljubljana?"), aiMessage, UserMessage.from("Thanks.")));

        // then
        assertThat(tokenCount).isEqualTo(42);
        assertThat(OBJECT_MAPPER.readTree(httpClient.request().body()).get("messages"))
                .isEqualTo(OBJECT_MAPPER.readTree("""
                        [
                          {"role": "user", "content": [{"type": "text", "text": "Population of Ljubljana?"}]},
                          {"role": "assistant", "content": [
                            {"type": "thinking", "thinking": "", "signature": "sig-1"},
                            {"type": "server_tool_use", "id": "srvtoolu_1", "name": "web_search",
                             "input": {"query": "Ljubljana"}},
                            {"type": "web_search_tool_result", "tool_use_id": "srvtoolu_1",
                             "content": [{"type": "web_search_result", "encrypted_content": "enc-1"}]},
                            {"type": "text", "text": "About 298,000."}
                          ]},
                          {"role": "user", "content": [{"type": "text", "text": "Thanks."}]}
                        ]
                        """));
    }
}
