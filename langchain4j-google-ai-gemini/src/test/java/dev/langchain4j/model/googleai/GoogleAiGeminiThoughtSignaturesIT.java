package dev.langchain4j.model.googleai;

import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.TestStreamingChatResponseHandler;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import dev.langchain4j.model.chat.response.ChatResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

@EnabledIfEnvironmentVariable(named = "GOOGLE_AI_GEMINI_API_KEY", matches = ".+")
class GoogleAiGeminiThoughtSignaturesIT {

    private static final String GOOGLE_AI_GEMINI_API_KEY = System.getenv("GOOGLE_AI_GEMINI_API_KEY");
    private static final String MODEL_NAME = "gemini-3.8-flash";

    private static final ToolSpecification GET_CAPITAL = ToolSpecification.builder()
            .name("get_capital")
            .description("Returns the capital of the given country")
            .parameters(JsonObjectSchema.builder()
                    .addStringProperty("country")
                    .required("country")
                    .build())
            .build();

    private static final ToolSpecification GET_WEATHER = ToolSpecification.builder()
            .name("get_weather")
            .description("Returns the current weather in the given city")
            .parameters(JsonObjectSchema.builder()
                    .addStringProperty("city")
                    .required("city")
                    .build())
            .build();

    @Test
    void should_call_tools_in_several_steps_with_default_thinking_settings() {

        // given
        ChatModel model = GoogleAiGeminiChatModel.builder()
                .apiKey(GOOGLE_AI_GEMINI_API_KEY)
                .modelName(MODEL_NAME)
                .logRequests(true)
                .logResponses(true)
                .build();

        // when-then
        runToolLoop(model::chat);
    }

    @Test
    void should_call_tools_in_several_steps_with_default_thinking_settings_when_streaming() {

        // given
        StreamingChatModel model = GoogleAiGeminiStreamingChatModel.builder()
                .apiKey(GOOGLE_AI_GEMINI_API_KEY)
                .modelName(MODEL_NAME)
                .logRequests(true)
                .logResponses(true)
                .build();

        // when-then
        runToolLoop(chatRequest -> {
            TestStreamingChatResponseHandler handler = new TestStreamingChatResponseHandler();
            model.chat(chatRequest, handler);
            return handler.get();
        });
    }

    private static void runToolLoop(Function<ChatRequest, ChatResponse> chat) {
        List<ChatMessage> messages = new ArrayList<>();
        messages.add(UserMessage.from(
                "What is the weather in the capital of France? First find the capital, then the weather there."));

        AiMessage aiMessage = null;
        for (int step = 0; step < 5; step++) {
            aiMessage = chat.apply(ChatRequest.builder()
                            .messages(messages)
                            .toolSpecifications(GET_CAPITAL, GET_WEATHER)
                            .build())
                    .aiMessage();
            messages.add(aiMessage);
            if (!aiMessage.hasToolExecutionRequests()) {
                break;
            }
            for (ToolExecutionRequest toolExecutionRequest : aiMessage.toolExecutionRequests()) {
                String result = toolExecutionRequest.name().equals("get_capital") ? "Paris" : "sunny, 25 °C";
                messages.add(ToolExecutionResultMessage.from(toolExecutionRequest, result));
            }
        }

        assertThat(aiMessage.hasToolExecutionRequests()).isFalse();
        assertThat(aiMessage.text()).containsIgnoringCase("sunny");
        // the weather needs the capital first, so the tools are called in at least two steps
        assertThat(messages.stream()
                        .filter(message -> message instanceof AiMessage ai && ai.hasToolExecutionRequests())
                        .count())
                .isGreaterThanOrEqualTo(2);
    }
}
