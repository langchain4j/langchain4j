package dev.langchain4j.model.openaiofficial;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.openai.client.OpenAIClient;
import com.openai.models.embeddings.CreateEmbeddingResponse;
import com.openai.models.embeddings.EmbeddingCreateParams;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import java.util.List;
import org.junit.jupiter.api.Test;

class OpenAiOfficialEmbeddingModelTest {

    @Test
    void should_return_embeddings_in_the_order_of_the_inputs_when_the_response_is_out_of_order() {
        // given
        OpenAIClient client = mock(OpenAIClient.class, RETURNS_DEEP_STUBS);
        when(client.embeddings().create(any(EmbeddingCreateParams.class)))
                .thenReturn(CreateEmbeddingResponse.builder()
                        .data(List.of(embedding(1, 2f), embedding(0, 1f)))
                        .model("text-embedding-3-small")
                        .usage(CreateEmbeddingResponse.Usage.builder()
                                .promptTokens(2)
                                .totalTokens(2)
                                .build())
                        .build());

        OpenAiOfficialEmbeddingModel model = OpenAiOfficialEmbeddingModel.builder()
                .openAIClient(client)
                .modelName("text-embedding-3-small")
                .build();

        // when
        List<Embedding> result = model.embedAll(List.of(TextSegment.from("first"), TextSegment.from("second")))
                .content();

        // then
        assertThat(result).extracting(Embedding::vector).containsExactly(new float[] {1f, 1f}, new float[] {2f, 2f});
    }

    private static com.openai.models.embeddings.Embedding embedding(long index, float value) {
        return com.openai.models.embeddings.Embedding.builder()
                .index(index)
                .embedding(List.of(value, value))
                .build();
    }
}
