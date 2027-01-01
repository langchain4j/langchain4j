package dev.langchain4j.model.bedrock;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.Field;
import java.net.URI;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.bedrockruntime.BedrockRuntimeClient;

class BedrockBaseUrlTest {

    private static final String VPCE_URL =
            "https://vpce-0123456789abcdef0-example.bedrock-runtime.us-east-1.vpce.amazonaws.com";

    @Test
    void chat_model_passes_base_url_to_sdk_client_as_endpoint_override() throws Exception {
        BedrockChatModel model = BedrockChatModel.builder()
                .modelId("anthropic.claude-3-haiku-20240307-v1:0")
                .region(Region.US_EAST_1)
                .baseUrl(VPCE_URL)
                .build();

        BedrockRuntimeClient client = (BedrockRuntimeClient) field(model, "client");

        assertThat(client.serviceClientConfiguration().endpointOverride()).contains(URI.create(VPCE_URL));
    }

    @Test
    void chat_model_uses_default_endpoint_when_base_url_not_set() throws Exception {
        BedrockChatModel model = BedrockChatModel.builder()
                .modelId("anthropic.claude-3-haiku-20240307-v1:0")
                .region(Region.US_EAST_1)
                .build();

        BedrockRuntimeClient client = (BedrockRuntimeClient) field(model, "client");

        assertThat(client.serviceClientConfiguration().endpointOverride()).isEmpty();
    }

    private static Object field(Object target, String name) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(target);
    }
}
