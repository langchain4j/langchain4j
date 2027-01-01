package dev.langchain4j.model.mistralai;

import static dev.langchain4j.model.ModelProvider.MISTRAL_AI;
import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.http.client.MockHttpClient;
import dev.langchain4j.http.client.MockHttpClientBuilder;
import dev.langchain4j.http.client.SuccessfulHttpResponse;
import dev.langchain4j.model.catalog.ModelDescription;
import dev.langchain4j.model.catalog.ModelType;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

class MistralAiModelCatalogTest {

    @Test
    void should_map_model_details() {
        // given
        MistralAiModelCatalog catalog = catalogResponding("""
                {
                  "object": "list",
                  "data": [
                    {
                      "id": "mistral-small-latest",
                      "object": "model",
                      "created": 1734048000,
                      "owned_by": "mistralai",
                      "capabilities": {
                        "completion_chat": true,
                        "completion_fim": false,
                        "function_calling": true,
                        "fine_tuning": true,
                        "vision": true,
                        "classification": false
                      },
                      "name": "mistral-small-2506",
                      "description": "Our latest enterprise-grade small model.",
                      "max_context_length": 131072,
                      "aliases": ["mistral-small-2506"],
                      "deprecation": null,
                      "default_model_temperature": 0.3,
                      "type": "base"
                    }
                  ]
                }
                """);

        // when
        List<ModelDescription> models = catalog.listModels();

        // then
        assertThat(models).singleElement().satisfies(model -> {
            assertThat(model.name()).isEqualTo("mistral-small-latest");
            assertThat(model.displayName()).isEqualTo("mistral-small-2506");
            assertThat(model.description()).isEqualTo("Our latest enterprise-grade small model.");
            assertThat(model.provider()).isEqualTo(MISTRAL_AI);
            assertThat(model.type()).isEqualTo(ModelType.CHAT);
            assertThat(model.maxInputTokens()).isEqualTo(131072);
            assertThat(model.maxOutputTokens()).isNull();
            assertThat(model.createdAt()).isEqualTo(Instant.ofEpochSecond(1734048000));
            assertThat(model.owner()).isEqualTo("mistralai");
        });
    }

    @Test
    void should_leave_type_open_for_model_that_does_not_chat() {
        // given
        MistralAiModelCatalog catalog = catalogResponding("""
                {
                  "object": "list",
                  "data": [
                    {
                      "id": "mistral-embed",
                      "object": "model",
                      "created": 1734048000,
                      "owned_by": "mistralai",
                      "capabilities": {
                        "completion_chat": false,
                        "completion_fim": false,
                        "function_calling": false,
                        "fine_tuning": false,
                        "vision": false
                      },
                      "name": "mistral-embed",
                      "description": "Official mistral-embed Mistral AI model",
                      "max_context_length": 8192,
                      "type": "base"
                    }
                  ]
                }
                """);

        // when
        List<ModelDescription> models = catalog.listModels();

        // then
        assertThat(models).singleElement().satisfies(model -> {
            assertThat(model.name()).isEqualTo("mistral-embed");
            assertThat(model.type()).isNull();
            assertThat(model.maxInputTokens()).isEqualTo(8192);
        });
    }

    @Test
    void should_map_model_without_details() {
        // given
        MistralAiModelCatalog catalog = catalogResponding("""
                {
                  "object": "list",
                  "data": [
                    {
                      "id": "open-mistral-7b",
                      "object": "model",
                      "created": 1734048000,
                      "owned_by": "mistralai"
                    }
                  ]
                }
                """);

        // when
        List<ModelDescription> models = catalog.listModels();

        // then
        assertThat(models).singleElement().satisfies(model -> {
            assertThat(model.name()).isEqualTo("open-mistral-7b");
            assertThat(model.displayName()).isEqualTo("open-mistral-7b");
            assertThat(model.description()).isNull();
            assertThat(model.type()).isNull();
            assertThat(model.maxInputTokens()).isNull();
        });
    }

    private static MistralAiModelCatalog catalogResponding(String body) {
        MockHttpClient mockHttpClient = MockHttpClient.thatAlwaysResponds(
                SuccessfulHttpResponse.builder().statusCode(200).body(body).build());
        return MistralAiModelCatalog.builder()
                .httpClientBuilder(new MockHttpClientBuilder(mockHttpClient))
                .apiKey("test-api-key")
                .build();
    }
}
