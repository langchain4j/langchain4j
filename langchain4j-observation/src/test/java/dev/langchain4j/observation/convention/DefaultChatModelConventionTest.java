package dev.langchain4j.observation.convention;

import static dev.langchain4j.observation.convention.ChatModelDocumentation.HighCardinalityValues.OUTPUT_TOKENS;
import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.ModelProvider;
import dev.langchain4j.model.chat.listener.ChatModelRequestContext;
import dev.langchain4j.model.chat.listener.ChatModelResponseContext;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.output.TokenUsage;
import dev.langchain4j.observation.context.ChatModelObservationContext;
import io.micrometer.common.KeyValue;
import java.util.HashMap;
import org.junit.jupiter.api.Test;

class DefaultChatModelConventionTest {

    private final DefaultChatModelConvention convention = new DefaultChatModelConvention();

    @Test
    void getContextualName_should_separate_operation_and_model_with_a_space() {
        ChatRequest chatRequest = ChatRequest.builder()
                .messages(UserMessage.from("hello"))
                .modelName("gpt-4o-mini")
                .build();
        ChatModelObservationContext context = observationContext(chatRequest);

        assertThat(convention.getContextualName(context)).isEqualTo("chat gpt-4o-mini");
    }

    @Test
    void getContextualName_should_fall_back_to_unknown_when_model_name_is_missing() {
        ChatRequest chatRequest =
                ChatRequest.builder().messages(UserMessage.from("hello")).build();
        ChatModelObservationContext context = observationContext(chatRequest);

        assertThat(convention.getContextualName(context)).isEqualTo("chat unknown");
    }

    @Test
    void getHighCardinalityKeyValues_should_report_output_tokens_including_thinking() {
        ChatRequest chatRequest =
                ChatRequest.builder().messages(UserMessage.from("hello")).build();
        ChatModelObservationContext context = observationContext(chatRequest);
        TokenUsage tokenUsageWithSeparateThinking = new TokenUsage(120, 20, 220) {
            @Override
            public Integer outputTokenCountIncludingThinking() {
                return 100;
            }
        };
        ChatResponse chatResponse = ChatResponse.builder()
                .aiMessage(AiMessage.from("hi"))
                .tokenUsage(tokenUsageWithSeparateThinking)
                .build();
        context.setResponseContext(ChatModelResponseContext.builder()
                .chatResponse(chatResponse)
                .chatRequest(chatRequest)
                .modelProvider(ModelProvider.GOOGLE_AI_GEMINI)
                .attributes(new HashMap<>())
                .build());

        assertThat(convention.getHighCardinalityKeyValues(context))
                .contains(KeyValue.of(OUTPUT_TOKENS.asString(), "100"));
    }

    private static ChatModelObservationContext observationContext(ChatRequest chatRequest) {
        ChatModelRequestContext requestContext = ChatModelRequestContext.builder()
                .chatRequest(chatRequest)
                .modelProvider(ModelProvider.OPEN_AI)
                .attributes(new HashMap<>())
                .build();
        return new ChatModelObservationContext(requestContext, null, null);
    }
}
