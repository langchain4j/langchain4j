package dev.langchain4j.model.azure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.azure.ai.openai.OpenAIClient;
import com.azure.ai.openai.models.Embeddings;
import com.azure.ai.openai.models.EmbeddingsOptions;
import com.azure.json.JsonProviders;
import com.azure.json.JsonReader;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import java.io.IOException;
import java.util.List;
import org.junit.jupiter.api.Test;

class AzureOpenAiEmbeddingModelTest {

    @Test
    void should_return_embeddings_in_the_order_of_the_inputs_when_the_response_is_out_of_order() throws IOException {
        // given
        OpenAIClient client = mock(OpenAIClient.class);
        when(client.getEmbeddings(eq("deployment"), any(EmbeddingsOptions.class)))
                .thenReturn(embeddings("""
                        {
                          "data": [
                            {"object": "embedding", "index": 1, "embedding": [2.0, 2.0]},
                            {"object": "embedding", "index": 0, "embedding": [1.0, 1.0]}
                          ],
                          "usage": {"prompt_tokens": 2, "total_tokens": 2}
                        }
                        """));

        AzureOpenAiEmbeddingModel model = AzureOpenAiEmbeddingModel.builder()
                .openAIClient(client)
                .deploymentName("deployment")
                .build();

        // when
        List<Embedding> result = model.embedAll(List.of(TextSegment.from("first"), TextSegment.from("second")))
                .content();

        // then
        assertThat(result).extracting(Embedding::vector).containsExactly(new float[] {1f, 1f}, new float[] {2f, 2f});
    }

    private static Embeddings embeddings(String json) throws IOException {
        try (JsonReader reader = JsonProviders.createReader(json)) {
            return Embeddings.fromJson(reader);
        }
    }
}
