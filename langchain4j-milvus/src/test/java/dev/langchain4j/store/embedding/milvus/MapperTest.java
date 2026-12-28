package dev.langchain4j.store.embedding.milvus;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.google.gson.JsonObject;
import dev.langchain4j.data.document.Metadata;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.store.embedding.RelevanceScore;
import io.milvus.common.clientenum.ConsistencyLevelEnum;
import io.milvus.param.MetricType;
import io.milvus.response.QueryResultsWrapper.RowRecord;
import io.milvus.response.SearchResultsWrapper;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class MapperTest {

    @Test
    void should_read_the_same_metadata_from_json_and_varchar_fields() {
        JsonObject metadata = new JsonObject();
        metadata.addProperty("code", "0010");
        metadata.addProperty("year", 2025);
        metadata.addProperty("weight", 0.25);
        TextSegment expected =
                TextSegment.from("text", Metadata.from(Map.of("code", "0010", "year", 2025L, "weight", 0.25)));

        assertThat(segmentWithMetadata(metadata)).isEqualTo(expected);
        assertThat(segmentWithMetadata(metadata.toString())).isEqualTo(expected);
    }

    @Test
    void should_read_an_empty_json_object_in_a_varchar_field() {
        assertThat(segmentWithMetadata("{}")).isEqualTo(TextSegment.from("text"));
    }

    @Test
    void should_read_text_without_metadata() {
        RowRecord row = new RowRecord();
        row.put("content", "text");
        assertThat(segment(row)).isEqualTo(TextSegment.from("text"));

        row.put("attributes", null);
        assertThat(segment(row)).isEqualTo(TextSegment.from("text"));
    }

    @Test
    void should_skip_metadata_when_text_is_blank() {
        RowRecord row = new RowRecord();
        row.put("content", " ");
        row.put("attributes", "not JSON");
        assertThat(segment(row)).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "null", "[]", "plain text", "{", "{year:2025}", "{} {}"})
    void should_reject_varchar_metadata_that_is_not_a_json_object(String metadata) {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> segmentWithMetadata(metadata))
                .withMessageContaining("attributes")
                .withMessageContaining("JSON object");
    }

    private static TextSegment segmentWithMetadata(Object metadata) {
        RowRecord row = new RowRecord();
        row.put("content", "text");
        row.put("attributes", metadata);
        return segment(row);
    }

    private static TextSegment segment(RowRecord row) {
        SearchResultsWrapper results = mock(SearchResultsWrapper.class);
        when(results.getRowRecords()).thenReturn(List.of(row));
        when(results.getIDScore(0)).thenReturn(List.of(new SearchResultsWrapper.IDScore("id", "id-1", 0, 1f)));

        FieldDefinition fields = new FieldDefinition("id", "content", "attributes", "vector");
        return Mapper.toEmbeddingMatches(
                        null, results, "test", fields, ConsistencyLevelEnum.STRONG, false, MetricType.COSINE)
                .get(0)
                .embedded();
    }

    @Test
    void l2_distance_is_converted_to_relevance_score() {
        assertThat(Mapper.toRelevanceScore(0.0, MetricType.L2)).isEqualTo(1.0);
        assertThat(Mapper.toRelevanceScore(1.0, MetricType.L2)).isEqualTo(0.5);
        assertThat(Mapper.toRelevanceScore(3.0, MetricType.L2)).isEqualTo(0.25);
    }

    @Test
    void non_l2_score_uses_cosine_similarity_conversion() {
        assertThat(Mapper.toRelevanceScore(0.6, MetricType.COSINE)).isEqualTo(RelevanceScore.fromCosineSimilarity(0.6));
        assertThat(Mapper.toRelevanceScore(0.6, MetricType.IP)).isEqualTo(RelevanceScore.fromCosineSimilarity(0.6));
    }
}
