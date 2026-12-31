package dev.langchain4j.model.huggingface;

import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.openai.OpenAiChatModel;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import static org.assertj.core.api.Assertions.assertThat;

@EnabledIfEnvironmentVariable(
        named = "LC4J_RUN_WEEKLY_ITS",
        matches = "true",
        disabledReason = "Expensive: CI runs it once a week in the nightly build and in the release check. To run it locally, set LC4J_RUN_WEEKLY_ITS=true")
@EnabledIfEnvironmentVariable(named = "HF_API_KEY", matches = ".+")
class HuggingFaceChatModelIT {

    @Test
    void should_send_messages_and_receive_response() {

        // given
        ChatModel model = OpenAiChatModel.builder()
                .apiKey(System.getenv("HF_API_KEY"))
                .baseUrl("https://router.huggingface.co/v1")
                .modelName("Qwen/Qwen3.5-9B")
                .build();

        // when
        String answer = model.chat("What is the capital of Germany?");

        // then
        assertThat(answer).containsIgnoringCase("Berlin");
    }
}
