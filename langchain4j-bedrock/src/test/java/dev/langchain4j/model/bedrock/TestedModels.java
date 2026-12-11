package dev.langchain4j.model.bedrock;

import dev.langchain4j.LoggingChatModelListener;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.StreamingChatModel;
import java.util.Map;

public final class TestedModels {

    public static final ChatModel AWS_NOVA_MICRO =
            BedrockChatModel.builder().modelId("us.amazon.nova-micro-v1:0").build();
    public static final StreamingChatModel STREAMING_AWS_NOVA_MICRO = BedrockStreamingChatModel.builder()
            .modelId("us.amazon.nova-micro-v1:0")
            .build();

    public static final ChatModel AWS_NOVA_LITE =
            BedrockChatModel.builder().modelId("us.amazon.nova-lite-v1:0").build();
    public static final StreamingChatModel STREAMING_AWS_NOVA_LITE = BedrockStreamingChatModel.builder()
            .modelId("us.amazon.nova-lite-v1:0")
            .build();

    public static final ChatModel AWS_NOVA_2_LITE = BedrockChatModel.builder()
            .modelId("global.amazon.nova-2-lite-v1:0")
            .listeners(new LoggingChatModelListener())
            .build();

    public static final ChatModel AWS_NOVA_PRO =
            BedrockChatModel.builder().modelId("us.amazon.nova-pro-v1:0").build();
    public static final StreamingChatModel STREAMING_AWS_NOVA_PRO = BedrockStreamingChatModel.builder()
            .modelId("us.amazon.nova-pro-v1:0")
            .build();

    public static final ChatModel MISTRAL_LARGE = BedrockChatModel.builder()
            .modelId("mistral.mistral-large-2402-v1:0")
            .build();
    public static final StreamingChatModel STREAMING_MISTRAL_LARGE = BedrockStreamingChatModel.builder()
            .modelId("mistral.mistral-large-2402-v1:0")
            .build();

    public static final ChatModel LLAMA_3_2_90B = BedrockChatModel.builder()
            .modelId("meta.llama3-2-90b-instruct-v1:0")
            .build();

    public static final ChatModel CLAUDE_HAIKU_5_5 = BedrockChatModel.builder()
            .modelId("global.anthropic.claude-haiku-5-5")
            .defaultRequestParameters(thinkingDisabled().build())
            .build();
    public static final StreamingChatModel STREAMING_CLAUDE_HAIKU_5_5 = BedrockStreamingChatModel.builder()
            .modelId("global.anthropic.claude-haiku-5-5")
            .defaultRequestParameters(thinkingDisabled().build())
            .build();

    public static final ChatModel AI_JAMBA_1_5_MINI =
            BedrockChatModel.builder().modelId("ai21.jamba-1-5-mini-v1:0").build();
    public static final StreamingChatModel STREAMING_AI_JAMBA_1_5_MINI = BedrockStreamingChatModel.builder()
            .modelId("ai21.jamba-1-5-mini-v1:0")
            .build();

    /**
     * Claude Haiku 5.5 thinks by default. Thinking is turned off in tests,
     * so that it does not use up small maxOutputTokens limits and does not add output tokens.
     */
    public static BedrockChatRequestParameters.Builder thinkingDisabled() {
        return BedrockChatRequestParameters.builder()
                .additionalModelRequestField("thinking", Map.of("type", "disabled"));
    }
}
