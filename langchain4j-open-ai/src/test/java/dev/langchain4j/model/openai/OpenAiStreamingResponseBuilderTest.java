package dev.langchain4j.model.openai;

import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.http.client.sse.ServerSentEvent;
import dev.langchain4j.internal.Json;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.openai.internal.ParsedAndRawResponse;
import dev.langchain4j.model.openai.internal.chat.*;
import java.util.List;
import org.junit.jupiter.api.Test;

class OpenAiStreamingResponseBuilderTest {

    @Test
    void should_handle_null_tool_call_index() {
        // Given: a tool call with null index (as Gemini's OpenAI-compatible API returns)
        OpenAiStreamingResponseBuilder builder = new OpenAiStreamingResponseBuilder();

        ToolCall toolCall = ToolCall.builder()
                .id("call_123")
                .index(null)
                .type(ToolType.FUNCTION)
                .function(FunctionCall.builder()
                        .name("getWeather")
                        .arguments("{\"city\": \"Berlin\"}")
                        .build())
                .build();

        ChatCompletionResponse response = chatCompletionResponse(toolCall);

        // When: appending the response (should not throw NPE)
        builder.append(response);

        // Then: the tool execution request is built correctly
        ChatResponse chatResponse = builder.build();
        assertThat(chatResponse.aiMessage().toolExecutionRequests()).hasSize(1);
        assertThat(chatResponse.aiMessage().toolExecutionRequests().get(0).name())
                .isEqualTo("getWeather");
        assertThat(chatResponse.aiMessage().toolExecutionRequests().get(0).arguments())
                .isEqualTo("{\"city\": \"Berlin\"}");
        assertThat(chatResponse.aiMessage().toolExecutionRequests().get(0).id()).isEqualTo("call_123");
    }

    @Test
    void should_handle_multiple_tool_calls_with_null_index() {
        // Given: two distinct tool calls, both with null index (Gemini parallel tool calls)
        OpenAiStreamingResponseBuilder builder = new OpenAiStreamingResponseBuilder();

        // First tool call streaming chunks
        ToolCall firstToolCall = ToolCall.builder()
                .id("call_aaa")
                .index(null)
                .type(ToolType.FUNCTION)
                .function(FunctionCall.builder()
                        .name("getWeather")
                        .arguments("{\"city\": \"Berlin\"}")
                        .build())
                .build();
        builder.append(chatCompletionResponse(firstToolCall));

        // Second tool call streaming chunks — different id, still null index
        ToolCall secondToolCall = ToolCall.builder()
                .id("call_bbb")
                .index(null)
                .type(ToolType.FUNCTION)
                .function(FunctionCall.builder()
                        .name("getTemperature")
                        .arguments("{\"city\": \"Paris\"}")
                        .build())
                .build();
        builder.append(chatCompletionResponse(secondToolCall));

        // Then: both tool execution requests should be built separately
        ChatResponse chatResponse = builder.build();
        assertThat(chatResponse.aiMessage().toolExecutionRequests()).hasSize(2);
        assertThat(chatResponse.aiMessage().toolExecutionRequests().get(0).name())
                .isEqualTo("getWeather");
        assertThat(chatResponse.aiMessage().toolExecutionRequests().get(0).id()).isEqualTo("call_aaa");
        assertThat(chatResponse.aiMessage().toolExecutionRequests().get(1).name())
                .isEqualTo("getTemperature");
        assertThat(chatResponse.aiMessage().toolExecutionRequests().get(1).id()).isEqualTo("call_bbb");
    }

    @Test
    void should_handle_non_null_tool_call_index() {
        // Given: a standard tool call with non-null index
        OpenAiStreamingResponseBuilder builder = new OpenAiStreamingResponseBuilder();

        ToolCall toolCall = ToolCall.builder()
                .id("call_456")
                .index(0)
                .type(ToolType.FUNCTION)
                .function(FunctionCall.builder()
                        .name("getTemperature")
                        .arguments("{\"city\": \"Paris\"}")
                        .build())
                .build();

        builder.append(chatCompletionResponse(toolCall));

        // Then
        ChatResponse chatResponse = builder.build();
        assertThat(chatResponse.aiMessage().toolExecutionRequests()).hasSize(1);
        assertThat(chatResponse.aiMessage().toolExecutionRequests().get(0).name())
                .isEqualTo("getTemperature");
    }

    @Test
    void should_ignore_trailing_sentinel_chunk_from_deepseek_v4_flash() {
        // Given: deepseek-v4-flash (OpenAI-compatible) emits a trailing sentinel chunk after all
        // tool_calls have streamed:
        //   {"index": 0, "id": "", "type": "function", "function": {"arguments": null}}
        // It carries an empty string id, no function.name, and null arguments. The accumulator
        // must treat this as an end-of-stream marker and not produce a ghost ToolExecutionRequest.
        OpenAiStreamingResponseBuilder builder = new OpenAiStreamingResponseBuilder();

        // Header chunk: id + name, empty arguments
        builder.append(chatCompletionResponse(ToolCall.builder()
                .id("call_abc")
                .index(0)
                .type(ToolType.FUNCTION)
                .function(
                        FunctionCall.builder().name("getWeather").arguments("").build())
                .build()));

        // Argument fragments: empty id/name, partial arguments
        builder.append(chatCompletionResponse(ToolCall.builder()
                .id("")
                .index(0)
                .type(ToolType.FUNCTION)
                .function(
                        FunctionCall.builder().name("").arguments("{\"city\":").build())
                .build()));
        builder.append(chatCompletionResponse(ToolCall.builder()
                .id("")
                .index(0)
                .type(ToolType.FUNCTION)
                .function(FunctionCall.builder()
                        .name("")
                        .arguments(" \"Berlin\"}")
                        .build())
                .build()));

        // Trailing sentinel: empty id, no function.name, null arguments
        builder.append(chatCompletionResponse(ToolCall.builder()
                .id("")
                .index(0)
                .type(ToolType.FUNCTION)
                .function(FunctionCall.builder().arguments(null).build())
                .build()));

        ChatResponse response = builder.build();
        List<ToolExecutionRequest> requests = response.aiMessage().toolExecutionRequests();
        assertThat(requests).hasSize(1);
        assertThat(requests.get(0).id()).isEqualTo("call_abc");
        assertThat(requests.get(0).name()).isEqualTo("getWeather");
        assertThat(requests.get(0).arguments()).isEqualTo("{\"city\": \"Berlin\"}");
    }

    @Test
    void should_not_produce_ghost_for_orphan_sentinel_chunk() {
        // Given: a sentinel-style chunk arrives at an index that has no prior data
        // (defensive — the deepseek sentinel carries index=0 in observed logs, but other
        // OpenAI-compatible providers may send a sentinel with no matching index).
        OpenAiStreamingResponseBuilder builder = new OpenAiStreamingResponseBuilder();

        // Real tool call streamed at index 0
        builder.append(chatCompletionResponse(ToolCall.builder()
                .id("call_xyz")
                .index(0)
                .type(ToolType.FUNCTION)
                .function(FunctionCall.builder().name("getTime").arguments("{}").build())
                .build()));

        // Orphan sentinel at an unrelated index — id empty, no function.name, null arguments
        builder.append(chatCompletionResponse(ToolCall.builder()
                .id("")
                .index(99)
                .type(ToolType.FUNCTION)
                .function(FunctionCall.builder().arguments(null).build())
                .build()));

        ChatResponse response = builder.build();
        List<ToolExecutionRequest> requests = response.aiMessage().toolExecutionRequests();
        assertThat(requests).hasSize(1);
        assertThat(requests.get(0).id()).isEqualTo("call_xyz");
        assertThat(requests.get(0).name()).isEqualTo("getTime");
    }

    @Test
    void should_not_throw_npe_when_tool_call_has_no_function() {
        // Given: an OpenAI-compatible gateway (e.g. LiteLLM, vLLM) emits a header chunk that carries
        // an id but no "function" object at all: {"index":0,"id":"call_x","type":"function"}
        OpenAiStreamingResponseBuilder builder = new OpenAiStreamingResponseBuilder();

        ToolCall headerChunk = ToolCall.builder()
                .id("call_x")
                .index(0)
                .type(ToolType.FUNCTION)
                .function(null)
                .build();

        // When: appending the response (should not throw NPE)
        builder.append(chatCompletionResponse(headerChunk));

        // Then: a subsequent chunk carrying the function (and no id, as real gateways stream it once)
        // completes the tool call normally
        ToolCall functionChunk = ToolCall.builder()
                .index(0)
                .type(ToolType.FUNCTION)
                .function(FunctionCall.builder()
                        .name("getWeather")
                        .arguments("{\"city\": \"Berlin\"}")
                        .build())
                .build();
        builder.append(chatCompletionResponse(functionChunk));

        ChatResponse chatResponse = builder.build();
        List<ToolExecutionRequest> requests = chatResponse.aiMessage().toolExecutionRequests();
        assertThat(requests).hasSize(1);
        assertThat(requests.get(0).id()).isEqualTo("call_x");
        assertThat(requests.get(0).name()).isEqualTo("getWeather");
        assertThat(requests.get(0).arguments()).isEqualTo("{\"city\": \"Berlin\"}");
    }

    @Test
    void should_keep_all_tool_calls_from_same_delta() {

        // given
        OpenAiStreamingResponseBuilder builder = new OpenAiStreamingResponseBuilder();

        ToolCall tc1 = ToolCall.builder()
                .id("call_1")
                .index(0)
                .type(ToolType.FUNCTION)
                .function(
                        FunctionCall.builder().name("tool_name").arguments("{}").build())
                .build();

        ToolCall tc2 = ToolCall.builder()
                .id("call_2")
                .index(1)
                .type(ToolType.FUNCTION)
                .function(
                        FunctionCall.builder().name("tool_name").arguments("{}").build())
                .build();

        ChatCompletionResponse partial = ChatCompletionResponse.builder()
                .id("resp_1")
                .model("openai-compatible-model")
                .choices(List.of(ChatCompletionChoice.builder()
                        .index(0)
                        .delta(Delta.builder().toolCalls(List.of(tc1, tc2)).build())
                        .build()))
                .build();

        // when
        builder.append(partial);
        ChatResponse response = builder.build();

        // then
        List<ToolExecutionRequest> toolExecutionRequests = response.aiMessage().toolExecutionRequests();
        assertThat(toolExecutionRequests).hasSize(2);
        assertThat(toolExecutionRequests).extracting(ToolExecutionRequest::id).containsExactly("call_1", "call_2");
    }

    @Test
    void should_accumulate_logprobs_across_streaming_chunks() {
        // Given: streaming chunks, each carrying one token's logprobs.content (as OpenAI sends them)
        OpenAiStreamingResponseBuilder builder = new OpenAiStreamingResponseBuilder();

        builder.append(chatCompletionResponseWithLogProb(dev.langchain4j.model.openai.internal.chat.LogProb.builder()
                .token("Hello")
                .logprob(-0.1)
                .bytes(List.of(72, 101, 108, 108, 111))
                .build()));
        builder.append(chatCompletionResponseWithLogProb(dev.langchain4j.model.openai.internal.chat.LogProb.builder()
                .token("!")
                .logprob(-0.2)
                .bytes(List.of(33))
                .build()));

        // When
        ChatResponse chatResponse = builder.build();

        // Then: metadata exposes the accumulated logprobs in order
        OpenAiChatResponseMetadata metadata = (OpenAiChatResponseMetadata) chatResponse.metadata();
        assertThat(metadata.logProbs()).hasSize(2);
        assertThat(metadata.logProbs())
                .extracting(dev.langchain4j.model.openai.LogProb::token)
                .containsExactly("Hello", "!");
        assertThat(metadata.logProbs().get(0).logprob()).isEqualTo(-0.1);
    }

    @Test
    void should_keep_logprobs_null_when_not_requested() {
        // Given: a response without logprobs (logprobs not requested)
        OpenAiStreamingResponseBuilder builder = new OpenAiStreamingResponseBuilder();
        builder.append(ChatCompletionResponse.builder()
                .id("resp_1")
                .model("gpt-4o")
                .choices(List.of(ChatCompletionChoice.builder()
                        .index(0)
                        .delta(Delta.builder().content("Hello").build())
                        .build()))
                .build());

        // When
        ChatResponse chatResponse = builder.build();

        // Then: logProbs stays null (backward compatible)
        OpenAiChatResponseMetadata metadata = (OpenAiChatResponseMetadata) chatResponse.metadata();
        assertThat(metadata.logProbs()).isNull();
    }

    @Test
    void should_accumulate_refusal_across_streaming_chunks() {
        // Given: the model refuses and OpenAI streams the refusal text over several chunks,
        // like it does for regular content: https://github.com/langchain4j/langchain4j/issues/5813
        OpenAiStreamingResponseBuilder builder = new OpenAiStreamingResponseBuilder();
        builder.append(chatCompletionResponseWithRefusal("I'm sorry, "));
        builder.append(chatCompletionResponseWithRefusal("I cannot help with that request."));

        // When: the accumulated refusal is exposed
        String refusal = builder.refusal();

        // Then: the refusal chunks are accumulated in order; build() still returns a (non-error) response
        assertThat(refusal).isEqualTo("I'm sorry, I cannot help with that request.");
        ChatResponse chatResponse = builder.build();
        assertThat(chatResponse.aiMessage().text()).isNull();
    }

    @Test
    void should_keep_refusal_null_when_no_refusal_was_streamed() {
        // Given: a regular stream without a refusal
        OpenAiStreamingResponseBuilder builder = new OpenAiStreamingResponseBuilder();
        builder.append(chatCompletionResponseWithRefusal(null));
        builder.append(chatCompletionResponseWithContent("Hello"));

        // When
        String refusal = builder.refusal();
        ChatResponse chatResponse = builder.build();

        // Then: refusal stays null (backward compatible)
        assertThat(refusal).isNull();
        assertThat(chatResponse.aiMessage().text()).isEqualTo("Hello");
    }

    private static ChatCompletionResponse chatCompletionResponseWithRefusal(String refusal) {
        return ChatCompletionResponse.builder()
                .id("resp_1")
                .model("gpt-4o")
                .choices(List.of(ChatCompletionChoice.builder()
                        .index(0)
                        .delta(Delta.builder().refusal(refusal).build())
                        .build()))
                .build();
    }

    private static ChatCompletionResponse chatCompletionResponseWithContent(String content) {
        return ChatCompletionResponse.builder()
                .id("resp_1")
                .model("gpt-4o")
                .choices(List.of(ChatCompletionChoice.builder()
                        .index(0)
                        .delta(Delta.builder().content(content).build())
                        .build()))
                .build();
    }

    private static ChatCompletionResponse chatCompletionResponseWithLogProb(
            dev.langchain4j.model.openai.internal.chat.LogProb logProb) {
        return ChatCompletionResponse.builder()
                .id("resp_1")
                .model("gpt-4o")
                .choices(List.of(ChatCompletionChoice.builder()
                        .index(0)
                        .delta(Delta.builder().content(logProb.token()).build())
                        .logprobs(LogProbs.builder().content(List.of(logProb)).build())
                        .build()))
                .build();
    }

    private static ChatCompletionResponse chatCompletionResponse(ToolCall toolCall) {
        return ChatCompletionResponse.builder()
                .id("resp_1")
                .model("gemini-2.0-flash")
                .choices(List.of(ChatCompletionChoice.builder()
                        .index(0)
                        .delta(Delta.builder().toolCalls(List.of(toolCall)).build())
                        .build()))
                .build();
    }

    @Test
    void should_detect_in_band_error_sent_as_bare_error_event() {
        // Given: vLLM/LiteLLM-style error chunk without choices
        OpenAiStreamingResponseBuilder builder = new OpenAiStreamingResponseBuilder();
        builder.append(sseEvent(
                "{\"choices\":[{\"index\":0,\"delta\":{\"content\":\"Half an ans\"}}]}"));
        builder.append(sseEvent(
                "{\"error\":{\"message\":\"Internal server error\",\"type\":\"InternalServerError\",\"param\":null,\"code\":500}}"));

        // Then: the provider error is surfaced
        assertThat(builder.errorMessage()).isEqualTo("Chat completion failed: Internal server error");
    }

    @Test
    void should_detect_in_band_error_chunk_carrying_choices_with_error_finish_reason() {
        // Given: OpenRouter-style chunk with a top-level "error" object AND choices
        // (finish_reason "error")
        OpenAiStreamingResponseBuilder builder = new OpenAiStreamingResponseBuilder();
        builder.append(sseEvent(
                "{\"choices\":[{\"index\":0,\"delta\":{\"content\":\"Half an ans\"}}]}"));
        builder.append(sseEvent(
                "{\"id\":\"cmpl-abc123\",\"object\":\"chat.completion.chunk\",\"created\":1,\"model\":\"x\","
                        + "\"error\":{\"code\":\"server_error\",\"message\":\"Provider disconnected unexpectedly\"},"
                        + "\"choices\":[{\"index\":0,\"delta\":{\"content\":\"\"},\"finish_reason\":\"error\"}]}"));

        // Then: the provider error is surfaced instead of completing the stream
        assertThat(builder.errorMessage())
                .isEqualTo("Chat completion failed: Provider disconnected unexpectedly");
    }

    @Test
    void should_not_treat_error_keyword_in_content_as_provider_error() {
        // Given: a normal chunk whose content merely mentions "error"
        OpenAiStreamingResponseBuilder builder = new OpenAiStreamingResponseBuilder();
        builder.append(sseEvent(
                "{\"choices\":[{\"index\":0,\"delta\":{\"content\":\"She said \\\"error\\\" loudly\"}}]}"));

        // Then: no provider error is reported
        assertThat(builder.errorMessage()).isNull();
    }

    private static ParsedAndRawResponse<ChatCompletionResponse> sseEvent(String data) {
        // Same deserialization as DefaultOpenAiClient.ChatCompletionEventSink.onEvent
        ChatCompletionResponse parsed = Json.fromJson(data, ChatCompletionResponse.class);
        return ParsedAndRawResponse.<ChatCompletionResponse>builder()
                .parsedResponse(parsed)
                .rawServerSentEvent(new ServerSentEvent(null, data))
                .build();
    }
}
