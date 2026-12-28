package dev.langchain4j.model.google.genai;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.genai.types.GenerateContentConfig;
import com.google.genai.types.HttpOptions;
import java.util.Map;
import org.junit.jupiter.api.Test;

class GoogleGenAiHttpHeadersTest {

    @Test
    void per_request_tracking_headers_should_be_appended_to_the_ones_the_config_already_has() {

        // given
        GenerateContentConfig config = GenerateContentConfig.builder()
                .httpOptions(HttpOptions.builder()
                        .headers(Map.of(
                                "x-goog-api-client", "my-framework/3.0",
                                "user-agent", "my-framework/3.0",
                                "X-Tenant-Id", "tenant-1"))
                        .build())
                .build();

        Map<String, String> requestHeaders = Map.of(
                "X-Goog-Api-Client", "my-app/1.0",
                "User-Agent", "my-app/1.0",
                "x-tenant-id", "tenant-2");

        // when
        GenerateContentConfig result = GoogleGenAiHttpHeaders.withPerRequestHeaders(config, requestHeaders, Map.of());

        // then
        assertThat(result.httpOptions().orElseThrow().headers().orElseThrow())
                .containsOnly(
                        Map.entry("x-goog-api-client", "my-framework/3.0 my-app/1.0"),
                        Map.entry("user-agent", "my-framework/3.0 my-app/1.0"),
                        Map.entry("X-Tenant-Id", "tenant-2"));
    }

    @Test
    void per_request_server_timeout_header_should_use_the_spelling_of_the_sdk() {

        // given
        GenerateContentConfig config = GenerateContentConfig.builder().build();

        // when
        GenerateContentConfig result =
                GoogleGenAiHttpHeaders.withPerRequestHeaders(config, Map.of("x-server-timeout", "30"), Map.of());

        // then
        assertThat(result.httpOptions().orElseThrow().headers().orElseThrow())
                .containsOnly(Map.entry("X-Server-Timeout", "30"));
    }
}
