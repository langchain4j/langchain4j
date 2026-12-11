package dev.langchain4j.model.bedrock.common;

import dev.langchain4j.model.bedrock.BedrockChatModel;
import dev.langchain4j.model.bedrock.BedrockChatResponseMetadata;
import dev.langchain4j.model.bedrock.BedrockTokenUsage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.common.AbstractChatModelIT;
import dev.langchain4j.model.chat.request.ChatRequestParameters;
import dev.langchain4j.model.chat.response.ChatResponseMetadata;
import dev.langchain4j.model.output.TokenUsage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.util.List;

import static dev.langchain4j.model.bedrock.TestedModels.thinkingDisabled;
import static dev.langchain4j.model.bedrock.common.BedrockAiServicesIT.sleepIfNeeded;
import static dev.langchain4j.model.chat.Capability.RESPONSE_FORMAT_JSON_SCHEMA;

@EnabledIfEnvironmentVariable(named = "AWS_SECRET_ACCESS_KEY", matches = ".+")
class BedrockChatModelWithVisionIT extends AbstractChatModelIT {

    static ChatModel model = BedrockChatModel.builder()
            .modelId("global.anthropic.claude-haiku-5-5")
            .defaultRequestParameters(thinkingDisabled().build())
            .logRequests(false) // images are huge in logs
            .logResponses(true)
            .build();

    @Override
    protected List<ChatModel> models() {
        return List.of(model);
    }

    @Override
    protected String customModelName() {
        return "us.amazon.nova-micro-v1:0";
    }

    @Override
    protected ChatRequestParameters createIntegrationSpecificParameters(int maxOutputTokens) {
        return ChatRequestParameters.builder().maxOutputTokens(maxOutputTokens).build();
    }

    @Override
    protected ChatModel createModelWith(ChatRequestParameters parameters) {
        BedrockChatModel.Builder builder = BedrockChatModel.builder().defaultRequestParameters(parameters);
        if (parameters.modelName() == null) {
            // Claude excludes the stop sequence from the response, as should_respect_stopSequences_* expects
            builder.modelId("global.anthropic.claude-haiku-5-5")
                    .defaultRequestParameters(thinkingDisabled().overrideWith(parameters).build());
        }
        return builder.build();
    }

    @Override
    protected Class<? extends TokenUsage> tokenUsageType(ChatModel model) {
        return BedrockTokenUsage.class;
    }

    @Override
    protected boolean supportsChatAsync() {
        return true;
    }

    @Override
    protected boolean supportsJsonResponseFormat() {
        return false; // JSON response format *without schema* is not supported
    }

    @Override
    protected boolean supportsSingleImageInputAsPublicURL() {
        return false; // Bedrock needs the image content
    }

    @Override
    protected Class<? extends ChatResponseMetadata> chatResponseMetadataType(final ChatModel model) {
        return BedrockChatResponseMetadata.class;
    }

    @AfterEach
    void afterEach() {
        sleepIfNeeded();
    }
}
