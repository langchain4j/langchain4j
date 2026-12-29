package dev.langchain4j.model.anthropic.internal.client;

import static dev.langchain4j.model.anthropic.internal.api.AnthropicRole.USER;
import static dev.langchain4j.model.anthropic.internal.mapper.AnthropicMapper.CONTENT_BLOCKS_KEY;
import static dev.langchain4j.model.anthropic.internal.mapper.AnthropicMapper.REDACTED_THINKING_KEY;
import static dev.langchain4j.model.anthropic.internal.mapper.AnthropicMapper.THINKING_SIGNATURE_KEY;
import static dev.langchain4j.model.anthropic.internal.mapper.AnthropicMapper.toAnthropicMessages;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.http.client.HttpMethod;
import dev.langchain4j.http.client.HttpRequest;
import dev.langchain4j.http.client.MockHttpClient;
import dev.langchain4j.http.client.MockHttpClientBuilder;
import dev.langchain4j.http.client.SuccessfulHttpResponse;
import dev.langchain4j.http.client.sse.ServerSentEvent;
import dev.langchain4j.model.anthropic.AnthropicChatResponseMetadata;
import dev.langchain4j.model.anthropic.internal.api.AnthropicCacheMissReason;
import dev.langchain4j.model.anthropic.internal.api.AnthropicContent;
import dev.langchain4j.model.anthropic.internal.api.AnthropicCountTokensRequest;
import dev.langchain4j.model.anthropic.internal.api.AnthropicCreateMessageRequest;
import dev.langchain4j.model.anthropic.internal.api.AnthropicCreateMessageResponse;
import dev.langchain4j.model.anthropic.internal.api.AnthropicDiagnostics;
import dev.langchain4j.model.anthropic.internal.api.AnthropicDiagnosticsParameters;
import dev.langchain4j.model.anthropic.internal.api.AnthropicMessage;
import dev.langchain4j.model.anthropic.internal.api.AnthropicModelsListResponse;
import dev.langchain4j.model.anthropic.internal.api.AnthropicStreamingException;
import dev.langchain4j.model.anthropic.internal.api.AnthropicTextContent;
import dev.langchain4j.model.anthropic.internal.api.AnthropicUsage;
import dev.langchain4j.model.anthropic.internal.api.MessageTokenCountResponse;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.CompleteToolCall;
import dev.langchain4j.model.chat.response.PartialToolCall;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class DefaultAnthropicClientTest {
    private static final String TEST_API_KEY = "test-api-key";
    private static final String TEST_BASE_URL = "https://api.anthropic.com";
    private static final String TEST_VERSION = "2023-06-01";
    private static final String TEST_MODEL_NAME = "claude-3-sonnet-20240229";

    @Nested
    class BuilderValidationTest {

        @Test
        void shouldThrowWhenApiKeyIsMissing() {
            var builder =
                    DefaultAnthropicClient.builder().baseUrl(TEST_BASE_URL).version(TEST_VERSION);

            assertThatThrownBy(builder::build)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("apiKey");
        }

        @Test
        void shouldThrowWhenBaseUrlIsMissing() {
            var builder = DefaultAnthropicClient.builder().apiKey(TEST_API_KEY).version(TEST_VERSION);

            assertThatThrownBy(builder::build)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("baseUrl");
        }

        @Test
        void shouldThrowWhenVersionIsMissing() {
            var builder = DefaultAnthropicClient.builder().apiKey(TEST_API_KEY).baseUrl(TEST_BASE_URL);

            assertThatThrownBy(builder::build)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("version");
        }
    }

    @Nested
    class CreateMessageTest {

        @Test
        void shouldSendCreateMessageRequest() {
            // Given
            AnthropicCreateMessageResponse expectedResponse = createMessageResponse("Hello, world!");
            SuccessfulHttpResponse httpResponse = SuccessfulHttpResponse.builder()
                    .statusCode(200)
                    .body(Json.toJson(expectedResponse))
                    .build();
            MockHttpClient mockHttpClient = MockHttpClient.thatAlwaysResponds(httpResponse);
            DefaultAnthropicClient subject = createClient(mockHttpClient);

            AnthropicCreateMessageRequest request = createMessageRequest();

            // When
            AnthropicCreateMessageResponse actualResponse = subject.createMessage(request);

            // Then
            assertThat(actualResponse).isEqualTo(expectedResponse);
        }

        @Test
        void shouldSendCorrectHttpRequest() {
            // Given
            AnthropicCreateMessageResponse expectedResponse = createMessageResponse("Test");
            SuccessfulHttpResponse httpResponse = SuccessfulHttpResponse.builder()
                    .statusCode(200)
                    .body(Json.toJson(expectedResponse))
                    .build();
            MockHttpClient mockHttpClient = MockHttpClient.thatAlwaysResponds(httpResponse);
            DefaultAnthropicClient subject = createClient(mockHttpClient);

            AnthropicCreateMessageRequest request = createMessageRequest();

            // When
            subject.createMessage(request);

            // Then
            HttpRequest sentRequest = mockHttpClient.request();
            assertThat(sentRequest.method()).isEqualTo(HttpMethod.POST);
            assertThat(sentRequest.url()).isEqualTo(TEST_BASE_URL + "/messages");
            assertThat(sentRequest.headers().get("Content-Type")).containsExactly("application/json");
            assertThat(sentRequest.headers().get("x-api-key")).containsExactly(TEST_API_KEY);
            assertThat(sentRequest.headers().get("anthropic-version")).containsExactly(TEST_VERSION);
            assertThat(sentRequest.body()).isEqualTo(Json.toJson(request));
        }

        @Test
        void shouldFlattenCustomParametersWithoutSerializingCustomParametersField() {
            // Given
            AnthropicCreateMessageResponse expectedResponse = createMessageResponse("Test");
            SuccessfulHttpResponse httpResponse = SuccessfulHttpResponse.builder()
                    .statusCode(200)
                    .body(Json.toJson(expectedResponse))
                    .build();
            MockHttpClient mockHttpClient = MockHttpClient.thatAlwaysResponds(httpResponse);
            DefaultAnthropicClient subject = createClient(mockHttpClient);

            AnthropicCreateMessageRequest request = createMessageRequest().toBuilder()
                    .customParameters(Map.of("output_config", Map.of("effort", "low")))
                    .build();

            // When
            subject.createMessage(request);

            // Then
            HttpRequest sentRequest = mockHttpClient.request();
            assertThat(sentRequest.body()).contains("\"output_config\"");
            assertThat(sentRequest.body()).contains("\"effort\" : \"low\"");
            assertThat(sentRequest.body()).doesNotContain("\"custom_parameters\"");
        }

        @Test
        void shouldIncludeBetaHeaderWhenSet() {
            // Given
            String beta = "context-management-2025-06-27";
            AnthropicCreateMessageResponse expectedResponse = createMessageResponse("Test");
            SuccessfulHttpResponse httpResponse = SuccessfulHttpResponse.builder()
                    .statusCode(200)
                    .body(Json.toJson(expectedResponse))
                    .build();
            MockHttpClient mockHttpClient = MockHttpClient.thatAlwaysResponds(httpResponse);
            DefaultAnthropicClient subject = createClient(mockHttpClient, beta);

            AnthropicCreateMessageRequest request = createMessageRequest();

            // When
            subject.createMessage(request);

            // Then
            HttpRequest sentRequest = mockHttpClient.request();
            assertThat(sentRequest.headers().get("anthropic-beta")).containsExactly(beta);
        }

        @Test
        void shouldOmitDiagnosticsFieldWhenNotSet() {
            // Given
            AnthropicCreateMessageResponse expectedResponse = createMessageResponse("Test");
            SuccessfulHttpResponse httpResponse = SuccessfulHttpResponse.builder()
                    .statusCode(200)
                    .body(Json.toJson(expectedResponse))
                    .build();
            MockHttpClient mockHttpClient = MockHttpClient.thatAlwaysResponds(httpResponse);
            DefaultAnthropicClient subject = createClient(mockHttpClient);

            AnthropicCreateMessageRequest request = createMessageRequest();

            // When
            subject.createMessage(request);

            // Then
            assertThat(mockHttpClient.request().body()).doesNotContain("\"diagnostics\"");
        }

        @Test
        void shouldSendDiagnosticsWithNullPreviousMessageIdOnFirstTurn() {
            // Given
            AnthropicCreateMessageResponse expectedResponse = createMessageResponse("Test");
            SuccessfulHttpResponse httpResponse = SuccessfulHttpResponse.builder()
                    .statusCode(200)
                    .body(Json.toJson(expectedResponse))
                    .build();
            MockHttpClient mockHttpClient = MockHttpClient.thatAlwaysResponds(httpResponse);
            DefaultAnthropicClient subject = createClient(mockHttpClient);

            AnthropicCreateMessageRequest request = createMessageRequest().toBuilder()
                    .diagnostics(new AnthropicDiagnosticsParameters(null))
                    .build();

            // When
            subject.createMessage(request);

            // Then
            String body = mockHttpClient.request().body();
            assertThat(body).contains("\"diagnostics\"");
            assertThat(body).contains("\"previous_message_id\" : null");
        }

        @Test
        void shouldSendDiagnosticsWithPreviousMessageIdOnSubsequentTurn() {
            // Given
            AnthropicCreateMessageResponse expectedResponse = createMessageResponse("Test");
            SuccessfulHttpResponse httpResponse = SuccessfulHttpResponse.builder()
                    .statusCode(200)
                    .body(Json.toJson(expectedResponse))
                    .build();
            MockHttpClient mockHttpClient = MockHttpClient.thatAlwaysResponds(httpResponse);
            DefaultAnthropicClient subject = createClient(mockHttpClient);

            AnthropicCreateMessageRequest request = createMessageRequest().toBuilder()
                    .diagnostics(new AnthropicDiagnosticsParameters("msg_123"))
                    .build();

            // When
            subject.createMessage(request);

            // Then
            assertThat(mockHttpClient.request().body()).contains("\"previous_message_id\" : \"msg_123\"");
        }

        @Test
        void shouldParseCacheMissReasonFromResponse() {
            // Given
            AnthropicCacheMissReason reason = new AnthropicCacheMissReason();
            reason.type = "system_changed";
            reason.cacheMissedInputTokens = 41850;
            AnthropicDiagnostics diagnostics = new AnthropicDiagnostics();
            diagnostics.cacheMissReason = reason;
            AnthropicCreateMessageResponse expectedResponse = createMessageResponse("Test");
            expectedResponse.diagnostics = diagnostics;
            SuccessfulHttpResponse httpResponse = SuccessfulHttpResponse.builder()
                    .statusCode(200)
                    .body(Json.toJson(expectedResponse))
                    .build();
            MockHttpClient mockHttpClient = MockHttpClient.thatAlwaysResponds(httpResponse);
            DefaultAnthropicClient subject = createClient(mockHttpClient);

            // When
            AnthropicCreateMessageResponse actualResponse = subject.createMessage(createMessageRequest());

            // Then
            assertThat(actualResponse.diagnostics).isNotNull();
            assertThat(actualResponse.diagnostics.cacheMissReason.type).isEqualTo("system_changed");
            assertThat(actualResponse.diagnostics.cacheMissReason.cacheMissedInputTokens)
                    .isEqualTo(41850);
        }

        @Test
        void shouldReturnRawResponseWithCreateMessageWithRawResponse() {
            // Given
            AnthropicCreateMessageResponse expectedResponse = createMessageResponse("Test");
            SuccessfulHttpResponse httpResponse = SuccessfulHttpResponse.builder()
                    .statusCode(200)
                    .body(Json.toJson(expectedResponse))
                    .build();
            MockHttpClient mockHttpClient = MockHttpClient.thatAlwaysResponds(httpResponse);

            DefaultAnthropicClient subject = createClient(mockHttpClient);

            AnthropicCreateMessageRequest request = createMessageRequest();

            // When
            var result = subject.createMessageWithRawResponse(request);

            // Then
            assertThat(result.parsedResponse()).isEqualTo(expectedResponse);
            assertThat(result.rawResponse()).isNotNull();
            assertThat(result.rawResponse().statusCode()).isEqualTo(200);
        }
    }

    @Nested
    class CountTokensTest {

        @Test
        void shouldSendCountTokensRequest() {
            // Given
            var expectedResponse = createMessageTokenCountResponse();
            SuccessfulHttpResponse httpResponse = SuccessfulHttpResponse.builder()
                    .statusCode(200)
                    .body(Json.toJson(expectedResponse))
                    .build();
            MockHttpClient mockHttpClient = MockHttpClient.thatAlwaysResponds(httpResponse);

            DefaultAnthropicClient subject = createClient(mockHttpClient);

            AnthropicCountTokensRequest request = AnthropicCountTokensRequest.builder()
                    .model(TEST_MODEL_NAME)
                    .messages(List.of(new AnthropicMessage(USER, List.of(new AnthropicTextContent("Count these")))))
                    .build();

            // When
            var actualResponse = subject.countTokens(request);

            // Then
            assertThat(actualResponse).isEqualTo(expectedResponse);
        }

        @Test
        void shouldSendCorrectCountTokensHttpRequest() {
            // Given
            var expectedResponse = createMessageTokenCountResponse();
            SuccessfulHttpResponse httpResponse = SuccessfulHttpResponse.builder()
                    .statusCode(200)
                    .body(Json.toJson(expectedResponse))
                    .build();
            MockHttpClient mockHttpClient = MockHttpClient.thatAlwaysResponds(httpResponse);

            DefaultAnthropicClient subject = createClient(mockHttpClient);

            AnthropicCountTokensRequest request = AnthropicCountTokensRequest.builder()
                    .model(TEST_MODEL_NAME)
                    .messages(List.of(new AnthropicMessage(USER, List.of(new AnthropicTextContent("Test")))))
                    .build();

            // When
            subject.countTokens(request);

            // Then
            HttpRequest sentRequest = mockHttpClient.request();
            assertThat(sentRequest.method()).isEqualTo(HttpMethod.POST);
            assertThat(sentRequest.url()).isEqualTo(TEST_BASE_URL + "/messages/count_tokens");
            assertThat(sentRequest.headers().get("x-api-key")).containsExactly(TEST_API_KEY);
            assertThat(sentRequest.headers().get("anthropic-version")).containsExactly(TEST_VERSION);
        }
    }

    @Nested
    class ListModelsTest {

        @Test
        void shouldSendListModelsRequest() {
            // Given
            var expectedResponse = createEmptyModelsListResponse();
            var httpResponse = SuccessfulHttpResponse.builder()
                    .statusCode(200)
                    .body(Json.toJson(expectedResponse))
                    .build();
            var mockHttpClient = MockHttpClient.thatAlwaysResponds(httpResponse);

            var subject = createClient(mockHttpClient);

            // When
            var actualResponse = subject.listModels();

            // Then
            assertThat(actualResponse).isEqualTo(expectedResponse);
        }

        @Test
        void shouldSendCorrectListModelsHttpRequest() {
            // Given
            var expectedResponse = createEmptyModelsListResponse();
            SuccessfulHttpResponse httpResponse = SuccessfulHttpResponse.builder()
                    .statusCode(200)
                    .body(Json.toJson(expectedResponse))
                    .build();
            MockHttpClient mockHttpClient = MockHttpClient.thatAlwaysResponds(httpResponse);

            DefaultAnthropicClient subject = createClient(mockHttpClient);

            // When
            subject.listModels();

            // Then
            HttpRequest sentRequest = mockHttpClient.request();
            assertThat(sentRequest.method()).isEqualTo(HttpMethod.GET);
            assertThat(sentRequest.url()).isEqualTo(TEST_BASE_URL + "/models");
            assertThat(sentRequest.headers().get("x-api-key")).containsExactly(TEST_API_KEY);
            assertThat(sentRequest.headers().get("anthropic-version")).containsExactly(TEST_VERSION);
        }
    }

    @Nested
    class StreamingTest {

        @Test
        void shouldStreamCreateMessageResponse() throws Exception {
            // Given
            List<ServerSentEvent> events = List.of(
                    createMessageStartEvent(),
                    createContentBlockStartEvent(),
                    createContentBlockDeltaEvent(),
                    createContentBlockStopEvent(),
                    createMessageDeltaEvent(),
                    createMessageStopEvent());
            MockHttpClient mockHttpClient = MockHttpClient.thatAlwaysResponds(events);

            DefaultAnthropicClient subject = createClient(mockHttpClient);

            AnthropicCreateMessageRequest request = createMessageRequest();

            CompletableFuture<ChatResponse> futureResponse = new CompletableFuture<>();
            StringBuilder partialResponses = new StringBuilder();

            // When
            subject.createMessage(request, new StreamingChatResponseHandler() {
                @Override
                public void onPartialResponse(String partialResponse) {
                    partialResponses.append(partialResponse);
                }

                @Override
                public void onCompleteResponse(ChatResponse completeResponse) {
                    futureResponse.complete(completeResponse);
                }

                @Override
                public void onError(Throwable error) {
                    futureResponse.completeExceptionally(error);
                }
            });

            ChatResponse response = futureResponse.get(5, TimeUnit.SECONDS);

            // Then
            assertThat(response).isNotNull();
            assertThat(partialResponses.toString()).contains("Hello", " world");
        }

        @Test
        void shouldForwardOnlyRawEventsNotExposedViaTypedCallbacks() throws Exception {
            // Given
            ServerSentEvent messageStart = createMessageStartEvent();
            ServerSentEvent contentBlockStart = createContentBlockStartEvent(); // text -> onPartialResponse
            ServerSentEvent contentBlockDelta = createContentBlockDeltaEvent(); // text -> onPartialResponse
            ServerSentEvent contentBlockStop = createContentBlockStopEvent(); // text stop -> no typed callback
            ServerSentEvent messageDelta = createMessageDeltaEvent(); // stop reason/usage -> no typed callback
            ServerSentEvent messageStop = createMessageStopEvent(); // -> onCompleteResponse
            List<ServerSentEvent> events = List.of(
                    messageStart, contentBlockStart, contentBlockDelta, contentBlockStop, messageDelta, messageStop);
            MockHttpClient mockHttpClient = MockHttpClient.thatAlwaysResponds(events);

            DefaultAnthropicClient subject = createClient(mockHttpClient);

            AnthropicCreateMessageRequest request = createMessageRequest();

            CompletableFuture<ChatResponse> futureResponse = new CompletableFuture<>();
            StringBuilder partialResponses = new StringBuilder();
            List<Object> rawEvents = new ArrayList<>();

            // When
            subject.createMessage(request, new StreamingChatResponseHandler() {
                @Override
                public void onPartialResponse(String partialResponse) {
                    partialResponses.append(partialResponse);
                }

                @Override
                public void onUnmappedRawEvent(Object rawEvent) {
                    rawEvents.add(rawEvent);
                }

                @Override
                public void onCompleteResponse(ChatResponse completeResponse) {
                    futureResponse.complete(completeResponse);
                }

                @Override
                public void onError(Throwable error) {
                    futureResponse.completeExceptionally(error);
                }
            });

            futureResponse.get(5, TimeUnit.SECONDS);

            // Then: text frames were delivered via onPartialResponse and are NOT repeated as raw events;
            // only the frames with no typed callback are surfaced via onUnmappedRawEvent.
            assertThat(partialResponses.toString()).isEqualTo("Hello world");
            assertThat(rawEvents).containsExactly(messageStart, contentBlockStop, messageDelta);
        }

        @Test
        void shouldIncludeCacheDiagnosticsFromMessageStartEvent() throws Exception {
            // Given
            List<ServerSentEvent> events = List.of(createMessageStartEventWithDiagnostics(), createMessageStopEvent());
            MockHttpClient mockHttpClient = MockHttpClient.thatAlwaysResponds(events);

            DefaultAnthropicClient subject = createClient(mockHttpClient);

            AnthropicCreateMessageRequest request = createMessageRequest().toBuilder()
                    .diagnostics(new AnthropicDiagnosticsParameters("msg_122"))
                    .build();

            CompletableFuture<ChatResponse> futureResponse = new CompletableFuture<>();

            // When
            subject.createMessage(request, new StreamingChatResponseHandler() {
                @Override
                public void onPartialResponse(String partialResponse) {}

                @Override
                public void onCompleteResponse(ChatResponse completeResponse) {
                    futureResponse.complete(completeResponse);
                }

                @Override
                public void onError(Throwable error) {
                    futureResponse.completeExceptionally(error);
                }
            });

            ChatResponse response = futureResponse.get(5, TimeUnit.SECONDS);

            // Then
            var metadata = (AnthropicChatResponseMetadata) response.metadata();
            assertThat(metadata.cacheDiagnostics()).isNotNull();
            assertThat(metadata.cacheDiagnostics().cacheMissReasonType()).isEqualTo("system_changed");
            assertThat(metadata.cacheDiagnostics().cacheMissedInputTokens()).isEqualTo(41850);
        }

        @Test
        void shouldSendCorrectStreamingHttpRequest() throws Exception {
            // Given
            List<ServerSentEvent> events = List.of(createMessageStartEvent(), createMessageStopEvent());
            MockHttpClient mockHttpClient = MockHttpClient.thatAlwaysResponds(events);

            DefaultAnthropicClient subject = createClient(mockHttpClient);

            AnthropicCreateMessageRequest request = createMessageRequest();

            CompletableFuture<Void> futureComplete = new CompletableFuture<>();

            // When
            subject.createMessage(request, new StreamingChatResponseHandler() {
                @Override
                public void onCompleteResponse(ChatResponse completeResponse) {
                    futureComplete.complete(null);
                }

                @Override
                public void onError(Throwable error) {
                    futureComplete.completeExceptionally(error);
                }
            });

            futureComplete.get(5, TimeUnit.SECONDS);

            // Then
            HttpRequest sentRequest = mockHttpClient.request();
            assertThat(sentRequest.method()).isEqualTo(HttpMethod.POST);
            assertThat(sentRequest.url()).isEqualTo(TEST_BASE_URL + "/messages");
            assertThat(sentRequest.headers().get("Content-Type")).containsExactly("application/json");
            assertThat(sentRequest.headers().get("x-api-key")).containsExactly(TEST_API_KEY);
            assertThat(sentRequest.headers().get("anthropic-version")).containsExactly(TEST_VERSION);
        }

        @Test
        void shouldHandleStreamingError() throws Exception {
            // Given
            List<ServerSentEvent> events = List.of(
                    new ServerSentEvent(
                            "error",
                            "{\"type\":\"error\",\"error\":{\"type\":\"rate_limit_error\",\"message\":\"Rate limit exceeded\"}}"));
            MockHttpClient mockHttpClient = MockHttpClient.thatAlwaysResponds(events);

            DefaultAnthropicClient subject = createClient(mockHttpClient);

            AnthropicCreateMessageRequest request = createMessageRequest();

            CompletableFuture<Throwable> futureError = new CompletableFuture<>();

            // When
            subject.createMessage(request, new StreamingChatResponseHandler() {
                @Override
                public void onCompleteResponse(ChatResponse completeResponse) {
                    futureError.completeExceptionally(new AssertionError("Expected error"));
                }

                @Override
                public void onError(Throwable error) {
                    futureError.complete(error);
                }
            });

            Throwable error = futureError.get(5, TimeUnit.SECONDS);

            // Then
            assertThat(error).isInstanceOf(AnthropicStreamingException.class);
            assertThat(error.getMessage()).isEqualTo("Rate limit exceeded");
            assertThat(((AnthropicStreamingException) error).type()).isEqualTo("rate_limit_error");
        }

        @Test
        void shouldIgnoreDoneSentinelAndUnknownEventFrames() throws Exception {
            // Given: a normal stream followed by a trailing "data: [DONE]" sentinel
            // (emitted by OpenAI-compatible proxies in front of Claude) and a frame
            // with no event name. Both must be skipped without throwing.
            List<ServerSentEvent> events = List.of(
                    createMessageStartEvent(),
                    createContentBlockStartEvent(),
                    createContentBlockDeltaEvent(),
                    createContentBlockStopEvent(),
                    createMessageDeltaEvent(),
                    createMessageStopEvent(),
                    new ServerSentEvent(null, "[DONE]"),
                    new ServerSentEvent("ping", "{}"));
            MockHttpClient mockHttpClient = MockHttpClient.thatAlwaysResponds(events);

            DefaultAnthropicClient subject = createClient(mockHttpClient);

            AnthropicCreateMessageRequest request = createMessageRequest();

            CompletableFuture<ChatResponse> futureResponse = new CompletableFuture<>();
            StringBuilder partialResponses = new StringBuilder();

            // When
            subject.createMessage(request, new StreamingChatResponseHandler() {
                @Override
                public void onPartialResponse(String partialResponse) {
                    partialResponses.append(partialResponse);
                }

                @Override
                public void onCompleteResponse(ChatResponse completeResponse) {
                    futureResponse.complete(completeResponse);
                }

                @Override
                public void onError(Throwable error) {
                    futureResponse.completeExceptionally(error);
                }
            });

            ChatResponse response = futureResponse.get(5, TimeUnit.SECONDS);

            // Then: the stream completes normally and the [DONE] / unknown frames do not
            // corrupt the aggregated text or trigger an error.
            assertThat(response).isNotNull();
            assertThat(partialResponses.toString()).contains("Hello", " world");
        }

        @Test
        void shouldHandleInterleavedParallelToolCalls() throws Exception {
            // Given: SSE events where two tool calls are interleaved
            // (content_block_start for index=2 arrives before content_block_stop for index=1)
            List<ServerSentEvent> events = List.of(
                    createMessageStartEvent(),
                    // Tool call 1 starts (content block index=1)
                    new ServerSentEvent(
                            "content_block_start",
                            "{\"type\":\"content_block_start\",\"index\":1,\"content_block\":{\"type\":\"tool_use\",\"id\":\"tool_1\",\"name\":\"get_weather\"}}"),
                    new ServerSentEvent(
                            "content_block_delta",
                            "{\"type\":\"content_block_delta\",\"index\":1,\"delta\":{\"type\":\"input_json_delta\",\"partial_json\":\"{\\\"city\\\"\"}}"),
                    // Tool call 2 starts BEFORE tool call 1 stops (content block index=2)
                    new ServerSentEvent(
                            "content_block_start",
                            "{\"type\":\"content_block_start\",\"index\":2,\"content_block\":{\"type\":\"tool_use\",\"id\":\"tool_2\",\"name\":\"get_time\"}}"),
                    new ServerSentEvent(
                            "content_block_delta",
                            "{\"type\":\"content_block_delta\",\"index\":2,\"delta\":{\"type\":\"input_json_delta\",\"partial_json\":\"{\\\"zone\\\"\"}}"),
                    // More deltas for both
                    new ServerSentEvent(
                            "content_block_delta",
                            "{\"type\":\"content_block_delta\",\"index\":1,\"delta\":{\"type\":\"input_json_delta\",\"partial_json\":\": \\\"Paris\\\"}\"}}"),
                    new ServerSentEvent(
                            "content_block_delta",
                            "{\"type\":\"content_block_delta\",\"index\":2,\"delta\":{\"type\":\"input_json_delta\",\"partial_json\":\": \\\"UTC\\\"}\"}}"),
                    // Tool call 1 stops
                    new ServerSentEvent("content_block_stop", "{\"type\":\"content_block_stop\",\"index\":1}"),
                    // Tool call 2 stops
                    new ServerSentEvent("content_block_stop", "{\"type\":\"content_block_stop\",\"index\":2}"),
                    createMessageDeltaWithToolUse(),
                    createMessageStopEvent());
            MockHttpClient mockHttpClient = MockHttpClient.thatAlwaysResponds(events);

            DefaultAnthropicClient subject = createClient(mockHttpClient);

            AnthropicCreateMessageRequest request = createMessageRequest();

            CompletableFuture<ChatResponse> futureResponse = new CompletableFuture<>();
            List<PartialToolCall> partialToolCalls = new ArrayList<>();
            List<CompleteToolCall> completeToolCalls = new ArrayList<>();

            // When
            subject.createMessage(request, new StreamingChatResponseHandler() {
                @Override
                public void onPartialToolCall(PartialToolCall partialToolCall) {
                    partialToolCalls.add(partialToolCall);
                }

                @Override
                public void onCompleteToolCall(CompleteToolCall completeToolCall) {
                    completeToolCalls.add(completeToolCall);
                }

                @Override
                public void onCompleteResponse(ChatResponse completeResponse) {
                    futureResponse.complete(completeResponse);
                }

                @Override
                public void onError(Throwable error) {
                    futureResponse.completeExceptionally(error);
                }
            });

            ChatResponse response = futureResponse.get(5, TimeUnit.SECONDS);

            // Then: both tool calls should be parsed correctly without mixing
            assertThat(completeToolCalls).hasSize(2);

            CompleteToolCall firstComplete = completeToolCalls.get(0);
            assertThat(firstComplete.toolExecutionRequest().id()).isEqualTo("tool_1");
            assertThat(firstComplete.toolExecutionRequest().name()).isEqualTo("get_weather");
            assertThat(firstComplete.toolExecutionRequest().arguments()).isEqualTo("{\"city\": \"Paris\"}");

            CompleteToolCall secondComplete = completeToolCalls.get(1);
            assertThat(secondComplete.toolExecutionRequest().id()).isEqualTo("tool_2");
            assertThat(secondComplete.toolExecutionRequest().name()).isEqualTo("get_time");
            assertThat(secondComplete.toolExecutionRequest().arguments()).isEqualTo("{\"zone\": \"UTC\"}");

            // Verify the final response also contains both tool execution requests
            List<ToolExecutionRequest> toolRequests = response.aiMessage().toolExecutionRequests();
            assertThat(toolRequests).hasSize(2);
            assertThat(toolRequests.get(0).name()).isEqualTo("get_weather");
            assertThat(toolRequests.get(1).name()).isEqualTo("get_time");
        }

        @Test
        void shouldKeepOrderOfThinkingBlocksAndJoinAdjacentTextBlocks() throws Exception {
            // given: thinking, two adjacent text blocks, thinking, tool use
            List<ServerSentEvent> events = List.of(
                    createMessageStartEvent(),
                    new ServerSentEvent(
                            "content_block_start",
                            "{\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"thinking\",\"thinking\":\"\"}}"),
                    new ServerSentEvent(
                            "content_block_delta",
                            "{\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"thinking_delta\",\"thinking\":\"Plan\"}}"),
                    new ServerSentEvent(
                            "content_block_delta",
                            "{\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"signature_delta\",\"signature\":\"sig-1\"}}"),
                    new ServerSentEvent("content_block_stop", "{\"type\":\"content_block_stop\",\"index\":0}"),
                    new ServerSentEvent(
                            "content_block_start",
                            "{\"type\":\"content_block_start\",\"index\":1,\"content_block\":{\"type\":\"text\",\"text\":\"\"}}"),
                    new ServerSentEvent(
                            "content_block_delta",
                            "{\"type\":\"content_block_delta\",\"index\":1,\"delta\":{\"type\":\"text_delta\",\"text\":\"The grass is \"}}"),
                    new ServerSentEvent("content_block_stop", "{\"type\":\"content_block_stop\",\"index\":1}"),
                    new ServerSentEvent(
                            "content_block_start",
                            "{\"type\":\"content_block_start\",\"index\":2,\"content_block\":{\"type\":\"text\",\"text\":\"\"}}"),
                    new ServerSentEvent(
                            "content_block_delta",
                            "{\"type\":\"content_block_delta\",\"index\":2,\"delta\":{\"type\":\"text_delta\",\"text\":\"green.\"}}"),
                    new ServerSentEvent("content_block_stop", "{\"type\":\"content_block_stop\",\"index\":2}"),
                    new ServerSentEvent(
                            "content_block_start",
                            "{\"type\":\"content_block_start\",\"index\":3,\"content_block\":{\"type\":\"thinking\",\"thinking\":\"\"}}"),
                    new ServerSentEvent(
                            "content_block_delta",
                            "{\"type\":\"content_block_delta\",\"index\":3,\"delta\":{\"type\":\"thinking_delta\",\"thinking\":\"Call the tool\"}}"),
                    new ServerSentEvent(
                            "content_block_delta",
                            "{\"type\":\"content_block_delta\",\"index\":3,\"delta\":{\"type\":\"signature_delta\",\"signature\":\"sig-2\"}}"),
                    new ServerSentEvent("content_block_stop", "{\"type\":\"content_block_stop\",\"index\":3}"),
                    new ServerSentEvent(
                            "content_block_start",
                            "{\"type\":\"content_block_start\",\"index\":4,\"content_block\":{\"type\":\"tool_use\",\"id\":\"tool_1\",\"name\":\"get_weather\"}}"),
                    new ServerSentEvent(
                            "content_block_delta",
                            "{\"type\":\"content_block_delta\",\"index\":4,\"delta\":{\"type\":\"input_json_delta\",\"partial_json\":\"{}\"}}"),
                    new ServerSentEvent("content_block_stop", "{\"type\":\"content_block_stop\",\"index\":4}"),
                    createMessageDeltaWithToolUse(),
                    createMessageStopEvent());

            // when
            ChatResponse returningThinking = stream(events, true);
            ChatResponse notReturningThinking = stream(events, false);

            // then
            AiMessage aiMessage = returningThinking.aiMessage();
            assertThat(aiMessage.text()).isEqualTo("The grass is green.");
            assertThat(aiMessage.thinking()).isEqualTo("Plan\nCall the tool");
            assertThat(aiMessage.attribute(THINKING_SIGNATURE_KEY, String.class))
                    .isEqualTo("sig-1\nsig-2");
            assertThat(aiMessage.attribute(CONTENT_BLOCKS_KEY, List.class))
                    .containsExactly(
                            Map.of("type", "thinking", "thinking", "Plan", "signature", "sig-1"),
                            Map.of("type", "text", "text", "The grass is "),
                            Map.of("type", "text", "text", "green."),
                            Map.of("type", "thinking", "thinking", "Call the tool", "signature", "sig-2"),
                            Map.of("type", "tool_use", "id", "tool_1", "name", "get_weather", "input", Map.of()));

            AiMessage withoutThinking = notReturningThinking.aiMessage();
            assertThat(withoutThinking.text()).isEqualTo("The grass is green.");
            assertThat(withoutThinking.thinking()).isNull();
            assertThat(withoutThinking.attributes()).doesNotContainKey(CONTENT_BLOCKS_KEY);
        }

        @Test
        void shouldKeepBlockOrderWhenBlocksFinishInAnotherOrder() throws Exception {
            // given: thinking, tool use 1 and tool use 2 overlap, and tool use 1 finishes last
            List<ServerSentEvent> events = List.of(
                    createMessageStartEvent(),
                    blockStart(0, "{\"type\":\"thinking\",\"thinking\":\"\"}"),
                    blockDelta(0, "{\"type\":\"thinking_delta\",\"thinking\":\"Plan\"}"),
                    blockDelta(0, "{\"type\":\"signature_delta\",\"signature\":\"sig-1\"}"),
                    blockStart(1, "{\"type\":\"tool_use\",\"id\":\"tool_1\",\"name\":\"get_weather\"}"),
                    blockStart(2, "{\"type\":\"thinking\",\"thinking\":\"\"}"),
                    blockDelta(2, "{\"type\":\"thinking_delta\",\"thinking\":\"Then\"}"),
                    blockDelta(2, "{\"type\":\"signature_delta\",\"signature\":\"sig-2\"}"),
                    blockStart(3, "{\"type\":\"tool_use\",\"id\":\"tool_2\",\"name\":\"get_time\"}"),
                    blockDelta(1, "{\"type\":\"input_json_delta\",\"partial_json\":\"{}\"}"),
                    blockDelta(3, "{\"type\":\"input_json_delta\",\"partial_json\":\"{}\"}"),
                    blockStop(3),
                    blockStop(2),
                    blockStop(0),
                    blockStop(1),
                    createMessageDeltaWithToolUse(),
                    createMessageStopEvent());

            // when
            AiMessage aiMessage = stream(events, true).aiMessage();

            // then
            assertThat(aiMessage.thinking()).isEqualTo("Plan\nThen");
            assertThat(aiMessage.attribute(THINKING_SIGNATURE_KEY, String.class))
                    .isEqualTo("sig-1\nsig-2");
            assertThat(aiMessage.attribute(CONTENT_BLOCKS_KEY, List.class))
                    .containsExactly(
                            Map.of("type", "thinking", "thinking", "Plan", "signature", "sig-1"),
                            Map.of("type", "tool_use", "id", "tool_1", "name", "get_weather", "input", Map.of()),
                            Map.of("type", "thinking", "thinking", "Then", "signature", "sig-2"),
                            Map.of("type", "tool_use", "id", "tool_2", "name", "get_time", "input", Map.of()));
            assertThat(aiMessage.toolExecutionRequests())
                    .extracting(ToolExecutionRequest::id)
                    .containsExactly("tool_1", "tool_2");
            assertThat(objectMapper.readTree(Json.toJson(
                            toAnthropicMessages(List.of(aiMessage), true).get(0).content)))
                    .isEqualTo(objectMapper.readTree(Json.toJson(aiMessage.attribute(CONTENT_BLOCKS_KEY, List.class))));
        }

        @ParameterizedTest
        @ValueSource(booleans = {true, false})
        void shouldCompleteResponseWhenToolArgumentsAreIncomplete(boolean returnThinking) throws Exception {
            // given: the response was cut off by "max_tokens" in the middle of the tool arguments
            List<ServerSentEvent> events = List.of(
                    createMessageStartEvent(),
                    blockStart(0, "{\"type\":\"thinking\",\"thinking\":\"\",\"signature\":\"sig-1\"}"),
                    blockStop(0),
                    blockStart(1, "{\"type\":\"tool_use\",\"id\":\"tool_1\",\"name\":\"get_weather\",\"input\":{}}"),
                    blockDelta(1, "{\"type\":\"input_json_delta\",\"partial_json\":\"{\\\"city\\\": \\\"Lju\"}"),
                    blockStop(1),
                    createMessageDeltaWithToolUse(),
                    createMessageStopEvent());

            // when
            AiMessage aiMessage = stream(events, returnThinking).aiMessage();

            // then
            assertThat(aiMessage.toolExecutionRequests().get(0).arguments()).isEqualTo("{\"city\": \"Lju");
            if (returnThinking) {
                // no input is stored, so the stored block differs from the tool call and is not sent back
                assertThat(aiMessage.attribute(CONTENT_BLOCKS_KEY, List.class))
                        .containsExactly(
                                Map.of("type", "thinking", "thinking", "", "signature", "sig-1"),
                                Map.of("type", "tool_use", "id", "tool_1", "name", "get_weather"));
            }
        }

        @ParameterizedTest
        @ValueSource(booleans = {true, false})
        void shouldEmitEmptyToolArgumentsOnce(boolean withDelta) throws Exception {
            // given
            List<ServerSentEvent> events = new ArrayList<>();
            events.add(createMessageStartEvent());
            events.add(blockStart(0, "{\"type\":\"tool_use\",\"id\":\"tool_1\",\"name\":\"get_time\",\"input\":{}}"));
            if (withDelta) {
                events.add(blockDelta(0, "{\"type\":\"input_json_delta\",\"partial_json\":\"{}\"}"));
            }
            events.add(blockStop(0));
            events.add(createMessageDeltaWithToolUse());
            events.add(createMessageStopEvent());

            // when
            stream(events, false);

            // then
            assertThat(partialToolArguments).containsExactly("{}");
            assertThat(completeToolArguments).containsExactly("{}");
        }

        @Test
        void shouldTakeToolArgumentsFromBlockStartWhenNoDeltasFollow() throws Exception {
            // given: the complete arguments come in "content_block_start", without "input_json_delta" events
            List<ServerSentEvent> events = List.of(
                    createMessageStartEvent(),
                    blockStart(0, "{\"type\":\"thinking\",\"thinking\":\"\",\"signature\":\"sig-1\"}"),
                    blockStop(0),
                    blockStart(
                            1,
                            "{\"type\":\"tool_use\",\"id\":\"tool_1\",\"name\":\"get_weather\","
                                    + "\"input\":{\"city\":\"Ljubljana\"}}"),
                    blockStop(1),
                    createMessageDeltaWithToolUse(),
                    createMessageStopEvent());

            // when
            AiMessage aiMessage = stream(events, true).aiMessage();

            // then
            String arguments = aiMessage.toolExecutionRequests().get(0).arguments();
            assertThat(objectMapper.readTree(arguments)).isEqualTo(objectMapper.readTree("{\"city\":\"Ljubljana\"}"));
            assertThat(partialToolArguments).containsExactly(arguments);
            assertThat(completeToolArguments).containsExactly(arguments);
            assertThat(objectMapper.readTree(Json.toJson(
                            toAnthropicMessages(List.of(aiMessage), true).get(0).content)))
                    .isEqualTo(objectMapper.readTree("""
                            [
                              {"type": "thinking", "thinking": "", "signature": "sig-1"},
                              {"type": "tool_use", "id": "tool_1", "name": "get_weather", "input": {"city": "Ljubljana"}}
                            ]
                            """));
        }

        @Test
        void shouldStoreStreamedCompactionSummary() throws Exception {
            // given: a compaction block gets its summary in a single "compaction_delta" event
            List<ServerSentEvent> events = List.of(
                    createMessageStartEvent(),
                    blockStart(0, "{\"type\":\"compaction\",\"content\":null}"),
                    blockDelta(0, "{\"type\":\"compaction_delta\",\"content\":\"Summary of the conversation\"}"),
                    blockStop(0),
                    blockStart(1, "{\"type\":\"thinking\",\"thinking\":\"\",\"signature\":\"sig-1\"}"),
                    blockStop(1),
                    blockStart(2, "{\"type\":\"text\",\"text\":\"Hello\"}"),
                    blockStop(2),
                    createMessageDeltaEvent(),
                    createMessageStopEvent());

            // when
            AiMessage aiMessage = stream(events, true).aiMessage();

            // then
            assertThat(aiMessage.attribute(CONTENT_BLOCKS_KEY, List.class))
                    .containsExactly(
                            Map.of("type", "compaction", "content", "Summary of the conversation"),
                            Map.of("type", "thinking", "thinking", "", "signature", "sig-1"),
                            Map.of("type", "text", "text", "Hello"));
        }

        @Test
        void shouldSeparateTextBlocksAroundRedactedThinking() throws Exception {
            // given: text, redacted thinking, redacted thinking, text, adjacent text
            List<ServerSentEvent> events = List.of(
                    createMessageStartEvent(),
                    blockStart(0, "{\"type\":\"text\",\"text\":\"A\"}"),
                    blockStop(0),
                    blockStart(1, "{\"type\":\"redacted_thinking\",\"data\":\"redacted-1\"}"),
                    blockStop(1),
                    blockStart(2, "{\"type\":\"redacted_thinking\",\"data\":\"redacted-2\"}"),
                    blockStop(2),
                    blockStart(3, "{\"type\":\"text\",\"text\":\"\"}"),
                    blockDelta(3, "{\"type\":\"text_delta\",\"text\":\"B\"}"),
                    blockStop(3),
                    blockStart(4, "{\"type\":\"text\",\"text\":\"C\"}"),
                    blockStop(4),
                    createMessageDeltaEvent(),
                    createMessageStopEvent());

            // when
            AiMessage returningThinking = stream(events, true).aiMessage();
            AiMessage notReturningThinking = stream(events, false).aiMessage();

            // then
            assertThat(returningThinking.text()).isEqualTo("A\nBC");
            assertThat(returningThinking.attribute(REDACTED_THINKING_KEY, List.class))
                    .containsExactly("redacted-1", "redacted-2");
            assertThat(returningThinking.attribute(CONTENT_BLOCKS_KEY, List.class))
                    .containsExactly(
                            Map.of("type", "text", "text", "A"),
                            Map.of("type", "redacted_thinking", "data", "redacted-1"),
                            Map.of("type", "redacted_thinking", "data", "redacted-2"),
                            Map.of("type", "text", "text", "B"),
                            Map.of("type", "text", "text", "C"));

            assertThat(notReturningThinking.text()).isEqualTo("A\nBC");
            assertThat(notReturningThinking.attributes()).isEmpty();
        }

        @Test
        void shouldStoreStreamedBlocksLikeTheBlocksOfANonStreamingResponse() throws Exception {
            // given: thinking, a web search with its result, and text with a citation
            List<ServerSentEvent> events = List.of(
                    createMessageStartEvent(),
                    blockStart(0, "{\"type\":\"thinking\",\"thinking\":\"\",\"signature\":\"\"}"),
                    blockDelta(0, "{\"type\":\"signature_delta\",\"signature\":\"sig-1\"}"),
                    blockStop(0),
                    blockStart(
                            1,
                            "{\"type\":\"server_tool_use\",\"id\":\"srvtoolu_1\",\"name\":\"web_search\","
                                    + "\"input\":{},\"caller\":{\"type\":\"direct\"}}"),
                    blockDelta(1, "{\"type\":\"input_json_delta\",\"partial_json\":\"{\\\"query\\\": \"}"),
                    blockDelta(1, "{\"type\":\"input_json_delta\",\"partial_json\":\"\\\"Ljubljana\\\"}\"}"),
                    blockStop(1),
                    blockStart(
                            2,
                            "{\"type\":\"web_search_tool_result\",\"tool_use_id\":\"srvtoolu_1\","
                                    + "\"content\":[{\"type\":\"web_search_result\",\"url\":\"https://example.com\","
                                    + "\"encrypted_content\":\"enc-1\",\"page_age\":null}]}"),
                    blockStop(2),
                    blockStart(3, "{\"type\":\"thinking\",\"thinking\":\"\",\"signature\":\"\"}"),
                    blockDelta(3, "{\"type\":\"signature_delta\",\"signature\":\"sig-2\"}"),
                    blockStop(3),
                    blockStart(4, "{\"type\":\"text\",\"text\":\"\",\"citations\":[]}"),
                    blockDelta(
                            4,
                            "{\"type\":\"citations_delta\",\"citation\":{\"type\":\"web_search_result_location\","
                                    + "\"url\":\"https://example.com\",\"encrypted_index\":\"idx-1\",\"cited_text\":\"298,000\"}}"),
                    blockDelta(4, "{\"type\":\"text_delta\",\"text\":\"About 298,000.\"}"),
                    blockStop(4),
                    createMessageDeltaEvent(),
                    createMessageStopEvent());
            String nonStreamingContent = """
                    [
                      {"type": "thinking", "thinking": "", "signature": "sig-1"},
                      {"type": "server_tool_use", "id": "srvtoolu_1", "name": "web_search",
                       "input": {"query": "Ljubljana"}, "caller": {"type": "direct"}},
                      {"type": "web_search_tool_result", "tool_use_id": "srvtoolu_1",
                       "content": [{"type": "web_search_result", "url": "https://example.com",
                                    "encrypted_content": "enc-1", "page_age": null}]},
                      {"type": "thinking", "thinking": "", "signature": "sig-2"},
                      {"type": "text", "text": "About 298,000.",
                       "citations": [{"type": "web_search_result_location", "url": "https://example.com",
                                      "encrypted_index": "idx-1", "cited_text": "298,000"}]}
                    ]
                    """;

            // when
            AiMessage aiMessage = stream(events, true).aiMessage();

            // then
            assertThat(objectMapper.readTree(Json.toJson(aiMessage.attribute(CONTENT_BLOCKS_KEY, List.class))))
                    .isEqualTo(objectMapper.readTree(nonStreamingContent));
            assertThat(aiMessage.text()).isEqualTo("About 298,000.");
        }

        private final ObjectMapper objectMapper = new ObjectMapper();
        private final List<String> partialToolArguments = new ArrayList<>();
        private final List<String> completeToolArguments = new ArrayList<>();

        private static ServerSentEvent blockStart(int index, String contentBlock) {
            return new ServerSentEvent(
                    "content_block_start",
                    "{\"type\":\"content_block_start\",\"index\":" + index + ",\"content_block\":" + contentBlock
                            + "}");
        }

        private static ServerSentEvent blockDelta(int index, String delta) {
            return new ServerSentEvent(
                    "content_block_delta",
                    "{\"type\":\"content_block_delta\",\"index\":" + index + ",\"delta\":" + delta + "}");
        }

        private static ServerSentEvent blockStop(int index) {
            return new ServerSentEvent(
                    "content_block_stop", "{\"type\":\"content_block_stop\",\"index\":" + index + "}");
        }

        private ChatResponse stream(List<ServerSentEvent> events, boolean returnThinking) throws Exception {
            DefaultAnthropicClient subject = createClient(MockHttpClient.thatAlwaysResponds(events));
            CompletableFuture<ChatResponse> futureResponse = new CompletableFuture<>();
            subject.createMessage(
                    createMessageRequest(),
                    new AnthropicCreateMessageOptions(returnThinking),
                    new StreamingChatResponseHandler() {
                        @Override
                        public void onPartialToolCall(PartialToolCall partialToolCall) {
                            partialToolArguments.add(partialToolCall.partialArguments());
                        }

                        @Override
                        public void onCompleteToolCall(CompleteToolCall completeToolCall) {
                            completeToolArguments.add(
                                    completeToolCall.toolExecutionRequest().arguments());
                        }

                        @Override
                        public void onCompleteResponse(ChatResponse completeResponse) {
                            futureResponse.complete(completeResponse);
                        }

                        @Override
                        public void onError(Throwable error) {
                            futureResponse.completeExceptionally(error);
                        }
                    });
            return futureResponse.get(5, TimeUnit.SECONDS);
        }
    }

    @Nested
    class TimeoutTest {

        @Test
        void shouldUseCustomTimeout() {
            // Given
            AnthropicCreateMessageResponse expectedResponse = createMessageResponse("Test");
            SuccessfulHttpResponse httpResponse = SuccessfulHttpResponse.builder()
                    .statusCode(200)
                    .body(Json.toJson(expectedResponse))
                    .build();
            MockHttpClient mockHttpClient = MockHttpClient.thatAlwaysResponds(httpResponse);

            Duration customTimeout = Duration.ofSeconds(30);
            DefaultAnthropicClient subject = createClient(mockHttpClient, null, customTimeout);

            AnthropicCreateMessageRequest request = createMessageRequest();

            // When
            AnthropicCreateMessageResponse actualResponse = subject.createMessage(request);

            // Then
            assertThat(actualResponse).isEqualTo(expectedResponse);
        }
    }

    // Helper methods

    private static DefaultAnthropicClient createClient(MockHttpClient mockHttpClient) {
        return createClient(mockHttpClient, null, null);
    }

    private static DefaultAnthropicClient createClient(MockHttpClient mockHttpClient, String beta) {
        return createClient(mockHttpClient, beta, null);
    }

    private static DefaultAnthropicClient createClient(MockHttpClient mockHttpClient, String beta, Duration timeout) {
        var builder = DefaultAnthropicClient.builder()
                .httpClientBuilder(new MockHttpClientBuilder(mockHttpClient))
                .apiKey(TEST_API_KEY)
                .baseUrl(TEST_BASE_URL)
                .version(TEST_VERSION);

        if (beta != null) {
            builder.beta(beta);
        }
        if (timeout != null) {
            builder.timeout(timeout);
        }

        return builder.build();
    }

    private static AnthropicCreateMessageRequest createMessageRequest() {
        return AnthropicCreateMessageRequest.builder()
                .model(TEST_MODEL_NAME)
                .messages(List.of(new AnthropicMessage(USER, List.of(new AnthropicTextContent("Hi")))))
                .maxTokens(1024)
                .build();
    }

    private static AnthropicCreateMessageResponse createMessageResponse(String text) {
        return AnthropicCreateMessageResponse.builder()
                .id("msg_123")
                .type("message")
                .role("assistant")
                .content(List.of(createTextContent(text)))
                .model(TEST_MODEL_NAME)
                .stopReason("end_turn")
                .stopSequence(null)
                .usage(createUsage())
                .build();
    }

    private static ServerSentEvent createMessageStartEvent() {
        String data = String.format(
                "{\"type\":\"message_start\",\"message\":{\"id\":\"%s\",\"type\":\"message\",\"role\":\"assistant\",\"model\":\"%s\",\"usage\":{\"input_tokens\":10,\"output_tokens\":0}}}",
                "msg_123", DefaultAnthropicClientTest.TEST_MODEL_NAME);
        return new ServerSentEvent("message_start", data);
    }

    private static ServerSentEvent createMessageStartEventWithDiagnostics() {
        String data = String.format(
                "{\"type\":\"message_start\",\"message\":{\"id\":\"%s\",\"type\":\"message\",\"role\":\"assistant\",\"model\":\"%s\",\"usage\":{\"input_tokens\":10,\"output_tokens\":0},"
                        + "\"diagnostics\":{\"cache_miss_reason\":{\"type\":\"system_changed\",\"cache_missed_input_tokens\":41850}}}}",
                "msg_123", DefaultAnthropicClientTest.TEST_MODEL_NAME);
        return new ServerSentEvent("message_start", data);
    }

    private static ServerSentEvent createContentBlockStartEvent() {
        String data = String.format(
                "{\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"%s\",\"text\":\"%s\"}}",
                "text", "Hello");
        return new ServerSentEvent("content_block_start", data);
    }

    private static ServerSentEvent createContentBlockDeltaEvent() {
        String data = String.format(
                "{\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"%s\"}}",
                " world");
        return new ServerSentEvent("content_block_delta", data);
    }

    private static ServerSentEvent createContentBlockStopEvent() {
        return new ServerSentEvent("content_block_stop", "{\"type\":\"content_block_stop\",\"index\":0}");
    }

    private static ServerSentEvent createMessageDeltaEvent() {
        String data = String.format(
                "{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"%s\"},\"usage\":{\"output_tokens\":20}}",
                "end_turn");
        return new ServerSentEvent("message_delta", data);
    }

    private static ServerSentEvent createMessageDeltaWithToolUse() {
        return new ServerSentEvent(
                "message_delta",
                "{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"tool_use\"},\"usage\":{\"output_tokens\":50}}");
    }

    private static ServerSentEvent createMessageStopEvent() {
        return new ServerSentEvent("message_stop", "{\"type\":\"message_stop\"}");
    }

    private static MessageTokenCountResponse createMessageTokenCountResponse() {
        // inputTokens is private, so we need to use JSON deserialization or add a setter
        // Option 1: Use reflection or JSON
        return Json.fromJson("{\"input_tokens\":42}", MessageTokenCountResponse.class);
    }

    private static AnthropicModelsListResponse createEmptyModelsListResponse() {
        AnthropicModelsListResponse response = new AnthropicModelsListResponse();
        response.data = List.of();
        response.firstId = null;
        response.lastId = null;
        response.hasMore = false;
        return response;
    }

    private static AnthropicContent createTextContent(String text) {
        return AnthropicContent.builder().type("text").text(text).build();
    }

    private static AnthropicUsage createUsage() {
        AnthropicUsage usage = new AnthropicUsage();
        usage.inputTokens = 10;
        usage.outputTokens = 20;
        usage.cacheCreationInputTokens = null;
        usage.cacheReadInputTokens = null;
        return usage;
    }
}
