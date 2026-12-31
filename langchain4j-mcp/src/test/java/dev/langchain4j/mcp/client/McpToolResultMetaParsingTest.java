package dev.langchain4j.mcp.client;

import static dev.langchain4j.data.message.ImageContent.DetailLevel.AUTO;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.ImageContent;
import dev.langchain4j.exception.ToolErrorVisibleToLlm;
import dev.langchain4j.exception.ToolExecutionException;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.mcp.client.transport.McpTransport;
import dev.langchain4j.service.tool.ToolArgumentsErrorHandler;
import dev.langchain4j.service.tool.ToolExecutionErrorHandler;
import dev.langchain4j.service.tool.ToolExecutionResult;
import dev.langchain4j.service.tool.ToolService;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class McpToolResultMetaParsingTest {

    private final McpToolResultConverter extractor = new DefaultMcpToolResultConverter();

    @Test
    void should_map_meta_of_text_result_into_attributes() throws Exception {
        String response =
                // language=json
                """
                        {
                          "jsonrpc": "2.0",
                          "id": 1,
                          "result": {
                            "content": [
                              {
                                "type": "text",
                                "text": "Sunny, 22 degrees"
                              }
                            ],
                            "_meta": {
                              "example.org/widget": {
                                "temperature": 22,
                                "conditions": ["sunny", "windy"]
                              },
                              "example.org/traceId": "abc-123"
                            }
                          }
                        }
                        """;

        ToolExecutionResult result = ToolExecutionHelper.extractResult(response, false, extractor);

        assertThat(result.resultText()).isEqualTo("Sunny, 22 degrees");
        assertThat(result.attributes())
                .containsEntry("example.org/traceId", "abc-123")
                .containsEntry(
                        "example.org/widget", Map.of("temperature", 22, "conditions", List.of("sunny", "windy")));
    }

    @Test
    void should_map_meta_of_structured_content_result_into_attributes() throws Exception {
        String response =
                // language=json
                """
                        {
                          "jsonrpc": "2.0",
                          "id": 2,
                          "result": {
                            "structuredContent": {
                              "temperature": 22
                            },
                            "_meta": {
                              "example.org/traceId": "abc-123"
                            }
                          }
                        }
                        """;

        ToolExecutionResult result = ToolExecutionHelper.extractResult(response, false, extractor);

        assertThat(result.result()).isEqualTo(Map.of("temperature", 22));
        assertThat(result.attributes()).containsExactly(Map.entry("example.org/traceId", "abc-123"));
    }

    @Test
    void should_return_no_attributes_when_there_is_no_meta() throws Exception {
        String response =
                // language=json
                """
                        {
                          "jsonrpc": "2.0",
                          "id": 3,
                          "result": {
                            "content": [
                              {
                                "type": "text",
                                "text": "Sunny, 22 degrees"
                              }
                            ]
                          }
                        }
                        """;

        ToolExecutionResult result = ToolExecutionHelper.extractResult(response, false, extractor);

        assertThat(result.attributes()).isEmpty();
    }

    @Test
    void should_preserve_native_image_and_meta_in_an_ignored_application_error() {
        String response = """
                {
                  "jsonrpc": "2.0",
                  "id": 7,
                  "result": {
                    "isError": true,
                    "content": [{
                      "type": "image", "data": "AQID", "mimeType": "image/png"
                    }],
                    "_meta": {"example.org/traceId": "blob-123"}
                  }
                }
                """;

        ToolExecutionResult result = ToolExecutionHelper.extractResult(response, true, extractor);

        assertThat(result.resultContents()).containsExactly(ImageContent.from("AQID", "image/png", AUTO));
        assertThat(result.isError()).isTrue();
        assertThat(result.attributes()).containsExactly(Map.entry("example.org/traceId", "blob-123"));
    }

    @Test
    void should_prefer_structured_content_over_a_blob_resource() {
        String response = """
                {
                  "jsonrpc": "2.0",
                  "id": 8,
                  "result": {
                    "structuredContent": {"size": 3},
                    "content": [{
                      "type": "resource",
                      "resource": {"uri": "file:///diagnostic.bin", "blob": "AQID"}
                    }]
                  }
                }
                """;

        ToolExecutionResult result = ToolExecutionHelper.extractResult(response, false, extractor);

        assertThat(result.result()).isEqualTo(Map.of("size", 3));
        assertThat(result.resultText()).isEqualTo("{\"size\":3}");
        assertThat(result.isError()).isFalse();
    }

    @Test
    void should_keep_meta_of_error_result_when_application_level_errors_are_ignored() throws Exception {
        String response =
                // language=json
                """
                        {
                          "jsonrpc": "2.0",
                          "id": 4,
                          "result": {
                            "isError": true,
                            "content": [
                              {
                                "type": "text",
                                "text": "City not found"
                              }
                            ],
                            "_meta": {
                              "example.org/traceId": "abc-123"
                            }
                          }
                        }
                        """;

        ToolExecutionResult result = ToolExecutionHelper.extractResult(response, true, extractor);

        assertThat(result.isError()).isTrue();
        assertThat(result.resultText()).isEqualTo("City not found");
        assertThat(result.attributes()).containsExactly(Map.entry("example.org/traceId", "abc-123"));
    }

    @Test
    void should_keep_filtered_meta_of_a_thrown_content_error() {
        String response = """
                {
                  "jsonrpc": "2.0",
                  "id": 9,
                  "result": {
                    "isError": true,
                    "content": [{"type": "text", "text": "Item unavailable"}],
                    "_meta": {
                      "example.org/problem": {"code": "item.unavailable"},
                      "example.org/optional": null,
                      "io.modelcontextprotocol/serverInfo": "ignored",
                      "com.mcp.tools/something": "ignored"
                    }
                  }
                }
                """;

        McpApplicationErrorException error = catchThrowableOfType(
                McpApplicationErrorException.class,
                () -> ToolExecutionHelper.extractResult(response, false, extractor));

        assertThat(error.messageForLlm()).isEqualTo("Item unavailable");
        assertThat(error.getCause()).isNull();
        assertThat(error.errorCode()).isNull();
        assertThat(error.attributes())
                .containsOnlyKeys("example.org/problem", "example.org/optional")
                .containsEntry("example.org/problem", Map.of("code", "item.unavailable"))
                .containsEntry("example.org/optional", null);
        assertThat(error.attributes())
                .isEqualTo(ToolExecutionHelper.extractResult(response, true, extractor)
                        .attributes());
    }

    @Test
    void should_keep_filtered_meta_of_a_thrown_structured_error() {
        String response = """
                {
                  "jsonrpc": "2.0",
                  "id": 10,
                  "result": {
                    "isError": true,
                    "structuredContent": {"detail": "Item unavailable"},
                    "content": [{"type": "text", "text": "Fallback"}],
                    "_meta": {"example.org/traceId": "abc-123"}
                  }
                }
                """;

        McpApplicationErrorException error = catchThrowableOfType(
                McpApplicationErrorException.class,
                () -> ToolExecutionHelper.extractResult(response, false, extractor));

        assertThat(error.messageForLlm()).isEqualTo("{\"detail\":\"Item unavailable\"}");
        assertThat(error.attributes()).containsExactly(Map.entry("example.org/traceId", "abc-123"));
    }

    @Test
    void should_keep_meta_of_a_thrown_error_without_any_text() {
        String response = """
                {
                  "jsonrpc": "2.0",
                  "id": 11,
                  "result": {
                    "isError": true,
                    "content": [],
                    "_meta": {"example.org/traceId": "abc-123"}
                  }
                }
                """;

        ToolExecutionException error = catchThrowableOfType(
                ToolExecutionException.class, () -> ToolExecutionHelper.extractResult(response, false, extractor));

        assertThat(error).isExactlyInstanceOf(ToolExecutionException.class).hasMessage("");
        assertThat(error).isNotInstanceOf(ToolErrorVisibleToLlm.class);
        assertThat(error.getCause()).isExactlyInstanceOf(RuntimeException.class).hasMessage("");
        assertThat(error.errorCode()).isNull();
        assertThat(error.attributes()).containsExactly(Map.entry("example.org/traceId", "abc-123"));
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "\"content\":[{\"type\":\"text\",\"text\":\"Item unavailable\"}]",
                "\"structuredContent\":{\"detail\":\"Item unavailable\"}",
                "\"content\":[]"
            })
    void should_return_empty_attributes_for_a_thrown_error_without_meta(String content) {
        String response = """
                {"jsonrpc":"2.0","id":12,"result":{"isError":true,%s}}
                """.formatted(content);

        ToolExecutionException error = catchThrowableOfType(
                ToolExecutionException.class, () -> ToolExecutionHelper.extractResult(response, false, extractor));

        assertThat(error.attributes()).isNotNull().isEmpty();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void should_keep_converter_attributes_in_client_errors_without_sending_them_to_the_llm(boolean asynchronous)
            throws Exception {
        String response = """
                {
                  "jsonrpc": "2.0",
                  "id": 13,
                  "result": {
                    "isError": true,
                    "content": [{"type": "text", "text": "Item unavailable"}],
                    "_meta": {"source": "meta", "example.org/traceId": "abc-123"}
                  }
                }
                """;

        McpToolResultConverter converter = (content, isError) -> ToolExecutionResult.builder()
                .isError(isError)
                .resultText("converted")
                .attributes(Map.of("source", "converter", "converterKey", "value"))
                .build();

        McpTransport transport = mock(McpTransport.class);
        when(transport.requiresCancellationNotification()).thenReturn(true);
        when(transport.sendInitializeRequest(any())).thenReturn(CompletableFuture.completedFuture("{}"));
        when(transport.sendRequest(any(McpCallContext.class))).thenReturn(CompletableFuture.completedFuture(response));
        AtomicReference<ToolExecutionResult> listenerResult = new AtomicReference<>();
        McpClientListener listener = new McpClientListener() {
            @Override
            public void afterExecuteTool(McpCallContext context, ToolExecutionResult result, Map<String, Object> raw) {
                listenerResult.set(result);
            }
        };
        ToolExecutionRequest request =
                ToolExecutionRequest.builder().name("test").arguments("{}").build();
        McpApplicationErrorException error;
        try (DefaultMcpClient client = new DefaultMcpClient.Builder()
                .transport(transport)
                .listener(listener)
                .toolResultConverter(converter)
                .build()) {
            if (asynchronous) {
                CompletionException completion = catchThrowableOfType(
                        CompletionException.class,
                        () -> client.executeToolAsync(request, null).join());
                assertThat(completion.getCause()).isInstanceOf(McpApplicationErrorException.class);
                error = (McpApplicationErrorException) completion.getCause();
            } else {
                error = catchThrowableOfType(McpApplicationErrorException.class, () -> client.executeTool(request));
            }
        }

        assertThat(error.messageForLlm()).isEqualTo("converted");
        assertThat(error.attributes())
                .containsExactlyInAnyOrderEntriesOf(
                        Map.of("source", "converter", "example.org/traceId", "abc-123", "converterKey", "value"))
                .isEqualTo(listenerResult.get().attributes());
        assertThat(listenerResult.get().isError()).isTrue();

        ToolExecutionResult modelResult = ToolService.executeWithErrorHandling(
                request,
                (call, context) -> {
                    throw error;
                },
                InvocationContext.builder().build(),
                ToolArgumentsErrorHandler.failInvocation(),
                ToolExecutionErrorHandler.failInvocationUnlessVisibleToLlm());
        assertThat(modelResult.isError()).isTrue();
        assertThat(modelResult.resultText()).isEqualTo("converted");
    }

    @Test
    void should_give_precedence_to_attributes_set_by_the_extractor() throws Exception {
        String response =
                // language=json
                """
                        {
                          "jsonrpc": "2.0",
                          "id": 5,
                          "result": {
                            "content": [
                              {
                                "type": "text",
                                "text": "Sunny, 22 degrees"
                              }
                            ],
                            "_meta": {
                              "source": "meta",
                              "example.org/traceId": "abc-123"
                            }
                          }
                        }
                        """;

        McpToolResultConverter customExtractor = (content, isError) -> ToolExecutionResult.builder()
                .resultText("custom")
                .isError(isError)
                .attributes(Map.of("source", "extractor"))
                .build();

        ToolExecutionResult result = ToolExecutionHelper.extractResult(response, false, customExtractor);

        assertThat(result.resultText()).isEqualTo("custom");
        assertThat(result.attributes())
                .containsEntry("source", "extractor")
                .containsEntry("example.org/traceId", "abc-123");
    }

    @Test
    void should_skip_meta_keys_reserved_by_mcp() throws Exception {
        String response =
                // language=json
                """
                        {
                          "jsonrpc": "2.0",
                          "id": 6,
                          "result": {
                            "content": [
                              {
                                "type": "text",
                                "text": "Sunny, 22 degrees"
                              }
                            ],
                            "_meta": {
                              "io.modelcontextprotocol/serverInfo": {
                                "name": "weather-server",
                                "version": "1.0.0"
                              },
                              "org.modelcontextprotocol.api/hint": "reserved",
                              "com.mcp.tools/hint": "reserved",
                              "dev.mcp/hint": "reserved",
                              "com.example.mcp/traceId": "not-reserved",
                              "traceId": "not-reserved"
                            }
                          }
                        }
                        """;

        ToolExecutionResult result = ToolExecutionHelper.extractResult(response, false, extractor);

        assertThat(result.attributes()).containsOnlyKeys("com.example.mcp/traceId", "traceId");
    }

    @Test
    void a_text_item_without_text_should_not_yield_the_literal_string_null() {
        String response = """
                {"jsonrpc":"2.0","id":1,"result":{"content":[{"type":"text"}]}}""";

        assertThat(ToolExecutionHelper.extractResult(response, false, extractor).resultText())
                .isEmpty();
    }
}
