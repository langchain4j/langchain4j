package dev.langchain4j.model.vertexai.anthropic.internal.mapper;

import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.model.output.FinishReason;
import dev.langchain4j.model.vertexai.anthropic.internal.api.AnthropicResponse;
import dev.langchain4j.model.vertexai.anthropic.internal.client.VertexAiAnthropicJsonUtils;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class AnthropicResponseMapperTest {

    @ParameterizedTest
    @CsvSource({
        "end_turn, STOP",
        "stop_sequence, STOP",
        "max_tokens, LENGTH",
        "tool_use, TOOL_EXECUTION",
        "schema_enforcement_failed, SCHEMA_ENFORCEMENT_FAILED",
        "pause_turn, OTHER"
    })
    void should_map_stop_reason_to_finish_reason(String stopReason, FinishReason expected) {
        AnthropicResponse response = VertexAiAnthropicJsonUtils.fromJson(
                "{\"id\":\"msg_1\",\"type\":\"message\",\"role\":\"assistant\",\"model\":\"claude-sonnet-5-6\","
                        + "\"content\":[{\"type\":\"text\",\"text\":\"{\\\"next\\\"\"}],"
                        + "\"stop_reason\":\"" + stopReason + "\","
                        + "\"usage\":{\"input_tokens\":5,\"output_tokens\":2}}",
                AnthropicResponse.class);

        assertThat(AnthropicResponseMapper.toChatResponse(response).finishReason())
                .isEqualTo(expected);
    }
}
