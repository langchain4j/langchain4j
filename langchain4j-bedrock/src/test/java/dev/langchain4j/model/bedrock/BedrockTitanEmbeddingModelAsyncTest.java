package dev.langchain4j.model.bedrock;

import static dev.langchain4j.internal.Exceptions.unwrapCompletionException;
import static java.util.concurrent.CompletableFuture.completedFuture;
import static java.util.concurrent.CompletableFuture.failedFuture;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import dev.langchain4j.data.message.ImageContent;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.exception.AsyncNotSupportedException;
import dev.langchain4j.exception.InvalidRequestException;
import dev.langchain4j.exception.UnsupportedFeatureException;
import dev.langchain4j.model.embedding.request.EmbeddingRequest;
import dev.langchain4j.model.embedding.response.EmbeddingResponse;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.core.exception.SdkServiceException;
import software.amazon.awssdk.services.bedrockruntime.BedrockRuntimeAsyncClient;
import software.amazon.awssdk.services.bedrockruntime.BedrockRuntimeClient;
import software.amazon.awssdk.services.bedrockruntime.model.InvokeModelRequest;
import software.amazon.awssdk.services.bedrockruntime.model.InvokeModelResponse;

class BedrockTitanEmbeddingModelAsyncTest {

    private static final String TEXT_V1 = "amazon.titan-embed-text-v1";
    private static final String TEXT_V2 = "amazon.titan-embed-text-v2:0";
    private static final String IMAGE_V1 = "amazon.titan-embed-image-v1";

    private final BedrockRuntimeAsyncClient asyncClient = mock(BedrockRuntimeAsyncClient.class);
    private final BedrockRuntimeClient syncClient = mock(BedrockRuntimeClient.class);

    @Test
    void embeds_one_input_at_a_time_and_preserves_sync_results_and_token_usage() throws Exception {
        var model = BedrockTitanEmbeddingModel.builder()
                .model(TEXT_V2)
                .dimensions(256)
                .normalize(false)
                .client(syncClient)
                .asyncClient(asyncClient)
                .build();
        var request = EmbeddingRequest.builder().inputs("first", "second").build();
        var first = response(1, 3);
        var second = response(2, 4);
        var pending = new CompletableFuture<InvokeModelResponse>().orTimeout(10, SECONDS);
        when(asyncClient.invokeModel(any(InvokeModelRequest.class)))
                .thenReturn(pending)
                .thenReturn(completedFuture(second));

        CompletableFuture<EmbeddingResponse> result = model.embedAsync(request);

        assertThat(result).isNotDone();
        verify(asyncClient).invokeModel(any(InvokeModelRequest.class));
        pending.complete(first);
        EmbeddingResponse response = result.get(5, SECONDS);
        verifyNoInteractions(syncClient);
        assertThat(response.modelName()).isEqualTo(TEXT_V2);
        assertThat(response.tokenUsage().inputTokenCount()).isEqualTo(7);
        assertThat(requestBodies(TEXT_V2, 2))
                .containsExactly(
                        Map.of("inputText", "first", "dimensions", 256, "normalize", false),
                        Map.of("inputText", "second", "dimensions", 256, "normalize", false));

        when(syncClient.invokeModel(any(InvokeModelRequest.class))).thenReturn(first, second);
        assertThat(response).isEqualTo(model.embed(request));
    }

    @Test
    void embeds_fused_and_image_only_inputs() throws Exception {
        var model = BedrockTitanEmbeddingModel.builder()
                .model(IMAGE_V1)
                .dimensions(256)
                .asyncClient(asyncClient)
                .build();
        when(asyncClient.invokeModel(any(InvokeModelRequest.class))).thenReturn(completedFuture(response(1, 2)));
        var request = EmbeddingRequest.builder()
                .input(TextContent.from("a cat"), ImageContent.from("Y2F0", "image/png"))
                .input(ImageContent.from("ZG9n", "image/jpeg"))
                .build();

        var result = model.embedAsync(request).get(5, SECONDS);

        assertThat(result.embeddings()).hasSize(2);
        var config = Map.of("outputEmbeddingLength", 256);
        assertThat(requestBodies(IMAGE_V1, 2))
                .containsExactly(
                        Map.of("inputText", "a cat", "inputImage", "Y2F0", "embeddingConfig", config),
                        Map.of("inputImage", "ZG9n", "embeddingConfig", config));
    }

    @Test
    void cancelling_the_batch_cancels_the_current_sdk_call_and_skips_remaining_inputs() {
        var pending = new CompletableFuture<InvokeModelResponse>().orTimeout(10, SECONDS);
        when(asyncClient.invokeModel(any(InvokeModelRequest.class)))
                .thenReturn(completedFuture(response(1, 2)))
                .thenReturn(pending);

        var result = textModel()
                .embedAsync(EmbeddingRequest.builder().inputs("a", "b", "c").build());
        result.cancel(true);

        assertThat(pending).isCancelled();
        verify(asyncClient, times(2)).invokeModel(any(InvokeModelRequest.class));
    }

    @Test
    void sdk_cancellation_terminates_the_batch_without_retrying() throws Exception {
        var pending = new CompletableFuture<InvokeModelResponse>().orTimeout(10, SECONDS);
        when(asyncClient.invokeModel(any(InvokeModelRequest.class))).thenReturn(pending);
        var result = textModel()
                .embedAsync(EmbeddingRequest.builder().inputs("a", "b").build());

        pending.cancel(true);

        var failure = result.handle((value, error) -> unwrapCompletionException(error));
        assertThat(failure.get(5, SECONDS)).isInstanceOf(CancellationException.class);
        verify(asyncClient).invokeModel(any(InvokeModelRequest.class));
    }

    @Test
    void retries_only_the_failed_input() throws Exception {
        when(asyncClient.invokeModel(any(InvokeModelRequest.class)))
                .thenReturn(completedFuture(response(1, 2)))
                .thenReturn(failedFuture(SdkServiceException.builder()
                        .statusCode(429)
                        .message("throttled")
                        .build()))
                .thenReturn(completedFuture(response(2, 3)));

        var result = textModel()
                .embedAsync(EmbeddingRequest.builder().inputs("a", "b").build())
                .get(10, SECONDS);

        assertThat(requestBodies(TEXT_V1, 3))
                .containsExactly(Map.of("inputText", "a"), Map.of("inputText", "b"), Map.of("inputText", "b"));
        assertThat(result.tokenUsage().inputTokenCount()).isEqualTo(5);
    }

    @Test
    void maps_a_bad_request_and_stops_without_retrying() {
        when(asyncClient.invokeModel(any(InvokeModelRequest.class)))
                .thenThrow(SdkServiceException.builder()
                        .statusCode(400)
                        .message("bad request")
                        .build());

        var result = textModel()
                .doEmbedAsync(EmbeddingRequest.builder().inputs("a", "b").build());

        assertThat(result)
                .failsWithin(5, SECONDS)
                .withThrowableThat()
                .havingCause()
                .isInstanceOf(InvalidRequestException.class);
        verify(asyncClient).invokeModel(any(InvokeModelRequest.class));
    }

    @Test
    void invalid_image_fails_the_future_before_dispatch() {
        var model = BedrockTitanEmbeddingModel.builder()
                .model(IMAGE_V1)
                .asyncClient(asyncClient)
                .build();
        var request = EmbeddingRequest.builder()
                .input("valid first input")
                .input(ImageContent.from("https://example.com/cat.png"))
                .build();

        var result = model.doEmbedAsync(request);

        assertThat(result)
                .failsWithin(5, SECONDS)
                .withThrowableThat()
                .havingCause()
                .isInstanceOf(UnsupportedFeatureException.class);
        verifyNoInteractions(asyncClient);
    }

    @Test
    void custom_sync_client_alone_does_not_fall_back_to_default_aws_settings() {
        var model = BedrockTitanEmbeddingModel.builder()
                .model(TEXT_V1)
                .client(syncClient)
                .build();

        var result = model.embedAsync(EmbeddingRequest.builder().input("text").build());

        assertThat(result)
                .failsWithin(5, SECONDS)
                .withThrowableThat()
                .havingCause()
                .isInstanceOf(AsyncNotSupportedException.class);
        verifyNoInteractions(syncClient);
    }

    private BedrockTitanEmbeddingModel textModel() {
        return BedrockTitanEmbeddingModel.builder()
                .model(TEXT_V1)
                .asyncClient(asyncClient)
                .maxRetries(1)
                .build();
    }

    private List<Map<?, ?>> requestBodies(String modelId, int count) {
        var calls = ArgumentCaptor.forClass(InvokeModelRequest.class);
        verify(asyncClient, times(count)).invokeModel(calls.capture());
        assertThat(calls.getAllValues()).extracting(InvokeModelRequest::modelId).containsOnly(modelId);
        return calls.getAllValues().stream()
                .<Map<?, ?>>map(request -> Json.fromJson(request.body().asUtf8String(), Map.class))
                .toList();
    }

    private static InvokeModelResponse response(int value, int tokens) {
        String body = "{\"embedding\":[%d],\"inputTextTokenCount\":%d}".formatted(value, tokens);
        return InvokeModelResponse.builder().body(SdkBytes.fromUtf8String(body)).build();
    }
}
