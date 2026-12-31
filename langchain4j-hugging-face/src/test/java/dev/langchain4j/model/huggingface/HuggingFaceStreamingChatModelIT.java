package dev.langchain4j.model.huggingface;

import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.TestStreamingChatResponseHandler;
import dev.langchain4j.model.openai.OpenAiStreamingChatModel;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import static org.assertj.core.api.Assertions.assertThat;

@EnabledIfEnvironmentVariable(
        named = "LC4J_RUN_WEEKLY_ITS",
        matches = "true",
        disabledReason = "Expensive: CI runs it once a week in the nightly build and in the release check. To run it locally, set LC4J_RUN_WEEKLY_ITS=true")
@EnabledIfEnvironmentVariable(named = "HF_API_KEY", matches = ".+")
class HuggingFaceStreamingChatModelIT {

    @Test
    void should_send_messages_and_receive_response() {

        // given
        StreamingChatModel model = OpenAiStreamingChatModel.builder()
                .apiKey(System.getenv("HF_API_KEY"))
                .baseUrl("https://router.huggingface.co/v1")
                .modelName("Qwen/Qwen3.5-9B")
                .build();

        // when
        TestStreamingChatResponseHandler handler = new TestStreamingChatResponseHandler();
        model.chat("What is the capital of Germany?", handler);

        // then
        assertThat(handler.get().aiMessage().text()).containsIgnoringCase("Berlin");
    }
}
