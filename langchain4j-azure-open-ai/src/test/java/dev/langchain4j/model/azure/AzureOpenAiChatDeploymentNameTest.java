package dev.langchain4j.model.azure;

import static dev.langchain4j.model.azure.AzureOpenAiChatModelName.GPT_3_5_TURBO;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.mockito.Mockito.mock;

import com.azure.ai.openai.OpenAIAsyncClient;
import com.azure.ai.openai.OpenAIClient;
import org.junit.jupiter.api.Test;

class AzureOpenAiChatDeploymentNameTest {

    @Test
    void should_use_the_azure_name_not_the_tokenizer_model_type() {
        var model = AzureOpenAiChatModel.builder()
                .openAIClient(mock(OpenAIClient.class))
                .deploymentName("old-name")
                .deploymentNameFromModel(GPT_3_5_TURBO)
                .build();
        var streamingModel = AzureOpenAiStreamingChatModel.builder()
                .openAIAsyncClient(mock(OpenAIAsyncClient.class))
                .deploymentNameFromModel(GPT_3_5_TURBO)
                .build();

        assertThat(model.defaultRequestParameters().modelName()).isEqualTo("gpt-35-turbo");
        assertThat(streamingModel.defaultRequestParameters().modelName()).isEqualTo("gpt-35-turbo");
    }

    @Test
    void should_still_allow_a_custom_deployment_name() {
        var model = AzureOpenAiChatModel.builder()
                .openAIClient(mock(OpenAIClient.class))
                .deploymentNameFromModel(GPT_3_5_TURBO)
                .deploymentName("production")
                .build();

        assertThat(model.defaultRequestParameters().modelName()).isEqualTo("production");
    }

    @Test
    void should_reject_a_null_model() {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> AzureOpenAiChatModel.builder().deploymentNameFromModel(null))
                .withMessageContaining("model");
        assertThatIllegalArgumentException()
                .isThrownBy(() -> AzureOpenAiStreamingChatModel.builder().deploymentNameFromModel(null))
                .withMessageContaining("model");
    }
}
