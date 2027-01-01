package dev.langchain4j.model.azure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.azure.ai.openai.OpenAIClient;
import com.azure.ai.openai.models.Embeddings;
import com.azure.ai.openai.models.EmbeddingsOptions;
import com.azure.json.JsonProviders;
import com.azure.json.JsonReader;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.output.Response;
import java.io.IOException;
import java.util.Collections;
import java.util.List;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

class AzureOpenAiEmbeddingModelTest {

    private final OpenAIClient client = mock(OpenAIClient.class);
    private final AzureOpenAiEmbeddingModel.Builder builder =
            AzureOpenAiEmbeddingModel.builder().openAIClient(client).deploymentName("test");

    @Test
    void should_batch_by_16_by_default() throws IOException {
        when(client.getEmbeddings(eq("test"), any(EmbeddingsOptions.class)))
                .thenReturn(response(16, Collections.nCopies(16, 1f)), response(1, List.of(2f)));

        builder.build().embedAll(Collections.nCopies(17, TextSegment.from("text")));

        var options = ArgumentCaptor.forClass(EmbeddingsOptions.class);
        verify(client, times(2)).getEmbeddings(eq("test"), options.capture());
        assertThat(options.getAllValues()).extracting(o -> o.getInput().size()).containsExactly(16, 1);
    }

    @Test
    void should_send_one_request_when_a_larger_batch_fits_exactly() throws IOException {
        when(client.getEmbeddings(eq("test"), any(EmbeddingsOptions.class)))
                .thenReturn(response(17, Collections.nCopies(17, 1f)));

        builder.maxSegmentsPerBatch(17).build().embedAll(Collections.nCopies(17, TextSegment.from("text")));

        var options = ArgumentCaptor.forClass(EmbeddingsOptions.class);
        verify(client).getEmbeddings(eq("test"), options.capture());
        assertThat(options.getValue().getInput()).hasSize(17);
    }

    @Test
    void should_keep_order_and_sum_token_usage_across_custom_batches() throws IOException {
        when(client.getEmbeddings(eq("test"), any(EmbeddingsOptions.class)))
                .thenReturn(response(7, List.of(1f, 2f)), response(4, List.of(3f)));
        var model = builder.maxSegmentsPerBatch(2).build();

        Response<List<Embedding>> result =
                model.embedAll(List.of(TextSegment.from("a"), TextSegment.from("b"), TextSegment.from("c")));

        var options = ArgumentCaptor.forClass(EmbeddingsOptions.class);
        verify(client, times(2)).getEmbeddings(eq("test"), options.capture());
        assertThat(options.getAllValues())
                .extracting(EmbeddingsOptions::getInput)
                .containsExactly(List.of("a", "b"), List.of("c"));
        assertThat(result.content()).extracting(e -> e.vector()[0]).containsExactly(1f, 2f, 3f);
        assertThat(result.tokenUsage().inputTokenCount()).isEqualTo(11);
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -1})
    void should_reject_non_positive_batch_size(int size) {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> builder.maxSegmentsPerBatch(size).build())
                .withMessageContaining("maxSegmentsPerBatch");
    }

    private static Embeddings response(int tokens, List<Float> values) throws IOException {
        String data =
                values.stream().map(value -> "{\"embedding\":[" + value + "]}").collect(Collectors.joining(","));
        String json = """
                {"data":[%s],"usage":{"prompt_tokens":%d,"total_tokens":%d}}
                """.formatted(data, tokens, tokens);
        try (JsonReader reader = JsonProviders.createReader(json)) {
            return Embeddings.fromJson(reader);
        }
    }
}
