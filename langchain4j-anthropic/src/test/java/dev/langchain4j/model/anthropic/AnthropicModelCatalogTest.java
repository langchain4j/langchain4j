package dev.langchain4j.model.anthropic;

import static dev.langchain4j.model.ModelProvider.ANTHROPIC;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.http.client.HttpMethod;
import dev.langchain4j.http.client.HttpRequest;
import dev.langchain4j.http.client.MockHttpClient;
import dev.langchain4j.http.client.MockHttpClientBuilder;
import dev.langchain4j.http.client.SuccessfulHttpResponse;
import dev.langchain4j.model.catalog.ModelDescription;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class AnthropicModelCatalogTest {

    // language=json
    private static final String MODEL_WITH_CAPABILITIES = """
            {
              "type": "model",
              "id": "claude-sonnet-4-6",
              "display_name": "Claude Sonnet 4.6",
              "created_at": "2026-02-17T00:00:00Z",
              "max_input_tokens": 1000000,
              "max_tokens": 64000,
              "capabilities": {
                "batch": {"supported": true},
                "citations": {"supported": true},
                "context_management": {
                  "clear_tool_uses_20250919": {"supported": true},
                  "compact_20260112": null,
                  "supported": true
                },
                "effort": {
                  "high": {"supported": true},
                  "low": {"supported": true},
                  "max": {"supported": true},
                  "medium": {"supported": true},
                  "supported": true,
                  "xhigh": {"supported": false}
                },
                "image_input": {"supported": true},
                "thinking": {
                  "supported": true,
                  "types": {
                    "adaptive": {"supported": true},
                    "between_tools": {"supported": false},
                    "disabled": {"supported": true},
                    "enabled": {"supported": true}
                  }
                }
              }
            }
            """;

    // language=json
    private static final String MODEL_WITHOUT_THINKING_AND_EFFORT = """
            {
              "type": "model",
              "id": "claude-3-haiku-20240307",
              "display_name": "Claude Haiku 3",
              "capabilities": {
                "effort": {
                  "high": {"supported": false},
                  "low": {"supported": false},
                  "max": {"supported": false},
                  "medium": {"supported": false},
                  "supported": false,
                  "xhigh": null
                },
                "thinking": {
                  "supported": false,
                  "types": {
                    "adaptive": {"supported": false},
                    "disabled": {"supported": true},
                    "enabled": {"supported": false}
                  }
                }
              }
            }
            """;

    // language=json
    private static final String MODEL_WITHOUT_CAPABILITIES = """
            {
              "type": "model",
              "id": "claude-sonnet-4-6",
              "display_name": "Claude Sonnet 4.6",
              "max_tokens": 64000
            }
            """;

    @Test
    void should_request_a_single_model() {
        MockHttpClient httpClient = respondingWith(MODEL_WITH_CAPABILITIES);

        catalog(httpClient).describeModel("claude-sonnet-4-6");

        HttpRequest request = httpClient.request();
        assertThat(request.method()).isEqualTo(HttpMethod.GET);
        assertThat(request.url()).isEqualTo("https://api.anthropic.com/v1/models/claude-sonnet-4-6");
        assertThat(request.headers().get("x-api-key")).containsExactly("test-key");
        assertThat(request.headers()).containsKey("anthropic-version");
    }

    @Test
    void should_describe_model() {
        AnthropicModelDescription description =
                catalog(respondingWith(MODEL_WITH_CAPABILITIES)).describeModel("claude-sonnet-4-6");

        ModelDescription modelDescription = description.modelDescription();
        assertThat(modelDescription.name()).isEqualTo("claude-sonnet-4-6");
        assertThat(modelDescription.displayName()).isEqualTo("Claude Sonnet 4.6");
        assertThat(modelDescription.provider()).isEqualTo(ANTHROPIC);
        assertThat(modelDescription.createdAt()).isEqualTo(Instant.parse("2026-02-17T00:00:00Z"));
        assertThat(modelDescription.maxInputTokens()).isEqualTo(1000000);
        assertThat(modelDescription.maxOutputTokens()).isEqualTo(64000);
    }

    @Test
    void should_report_capabilities() {
        AnthropicModelCapabilities capabilities = catalog(respondingWith(MODEL_WITH_CAPABILITIES))
                .describeModel("claude-sonnet-4-6")
                .capabilities();

        assertThat(capabilities.supportedThinkingTypes()).containsExactly("adaptive", "disabled", "enabled");
        assertThat(capabilities.supportedEffortLevels()).containsExactly("high", "low", "max", "medium");

        assertThat(capabilities.isSupported("batch")).isTrue();
        assertThat(capabilities.isSupported("thinking", "types", "adaptive")).isTrue();
        assertThat(capabilities.isSupported("thinking", "types", "between_tools"))
                .isFalse();
        assertThat(capabilities.isSupported("effort", "xhigh")).isFalse();
        assertThat(capabilities.isSupported("context_management", "clear_tool_uses_20250919"))
                .isTrue();
        assertThat(capabilities.isSupported("context_management", "compact_20260112"))
                .isFalse();
    }

    @Test
    void should_not_report_unknown_capabilities_as_supported() {
        AnthropicModelCapabilities capabilities = catalog(respondingWith(MODEL_WITH_CAPABILITIES))
                .describeModel("claude-sonnet-4-6")
                .capabilities();

        assertThat(capabilities.isSupported("pdf_input")).isFalse();
        assertThat(capabilities.isSupported("thinking", "types", "adaptive", "something"))
                .isFalse();
        assertThat(capabilities.isSupported("effort", "supported")).isFalse();
    }

    @Test
    void should_report_no_effort_levels_when_effort_is_not_supported() {
        AnthropicModelCapabilities capabilities = catalog(respondingWith(MODEL_WITHOUT_THINKING_AND_EFFORT))
                .describeModel("claude-3-haiku-20240307")
                .capabilities();

        assertThat(capabilities.supportedEffortLevels()).isEmpty();
        assertThat(capabilities.supportedThinkingTypes()).containsExactly("disabled");
        assertThat(capabilities.isSupported("thinking")).isFalse();
    }

    @Test
    void should_return_null_capabilities_when_not_reported() {
        AnthropicModelDescription description =
                catalog(respondingWith(MODEL_WITHOUT_CAPABILITIES)).describeModel("claude-sonnet-4-6");

        assertThat(description.capabilities()).isNull();
        assertThat(description.modelDescription().maxOutputTokens()).isEqualTo(64000);
    }

    @Test
    void should_report_capabilities_built_from_a_map() {
        AnthropicModelCapabilities capabilities = new AnthropicModelCapabilities(Map.of(
                "effort",
                Map.of("supported", true, "low", Map.of("supported", true), "max", Map.of("supported", false))));

        assertThat(capabilities.supportedEffortLevels()).containsExactly("low");
        assertThat(capabilities.supportedThinkingTypes()).isEmpty();
        assertThat(new AnthropicModelCapabilities(null).isSupported("effort")).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " "})
    void should_reject_blank_model_id(String modelId) {
        MockHttpClient httpClient = respondingWith(MODEL_WITH_CAPABILITIES);

        assertThatThrownBy(() -> catalog(httpClient).describeModel(modelId))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("modelId");
        assertThat(httpClient.requests()).isEmpty();
    }

    private static AnthropicModelCatalog catalog(MockHttpClient httpClient) {
        return AnthropicModelCatalog.builder()
                .httpClientBuilder(new MockHttpClientBuilder(httpClient))
                .apiKey("test-key")
                .build();
    }

    private static MockHttpClient respondingWith(String body) {
        return new MockHttpClient(SuccessfulHttpResponse.builder()
                .statusCode(200)
                .headers(Map.of("content-type", List.of("application/json")))
                .body(body)
                .build());
    }
}
