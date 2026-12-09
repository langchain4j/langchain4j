package dev.langchain4j.store.embedding.azure.search;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.azure.core.credential.AzureKeyCredential;
import com.azure.search.documents.SearchClient;
import com.azure.search.documents.indexes.models.SearchIndex;
import com.azure.search.documents.models.IndexAction;
import com.azure.search.documents.models.IndexDocumentsBatch;
import com.azure.search.documents.models.SearchOptions;
import com.azure.search.documents.models.SearchPagedIterable;
import com.azure.search.documents.models.SearchResult;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.output.Response;
import dev.langchain4j.rag.content.Content;
import dev.langchain4j.rag.content.ContentMetadata;
import dev.langchain4j.rag.content.retriever.azure.search.AzureAiSearchContentRetriever;
import dev.langchain4j.rag.content.retriever.azure.search.AzureAiSearchFilterMapper;
import dev.langchain4j.rag.content.retriever.azure.search.AzureAiSearchQueryType;
import dev.langchain4j.rag.content.retriever.azure.search.DefaultAzureAiSearchFilterMapper;
import dev.langchain4j.rag.query.Query;
import dev.langchain4j.store.embedding.EmbeddingMatch;
import dev.langchain4j.store.embedding.EmbeddingSearchRequest;
import dev.langchain4j.store.embedding.filter.Filter;
import dev.langchain4j.store.embedding.filter.comparison.IsEqualTo;
import dev.langchain4j.store.embedding.filter.comparison.IsGreaterThan;
import dev.langchain4j.store.embedding.filter.comparison.IsGreaterThanOrEqualTo;
import dev.langchain4j.store.embedding.filter.comparison.IsIn;
import dev.langchain4j.store.embedding.filter.comparison.IsLessThan;
import dev.langchain4j.store.embedding.filter.comparison.IsLessThanOrEqualTo;
import dev.langchain4j.store.embedding.filter.comparison.IsNotEqualTo;
import dev.langchain4j.store.embedding.filter.comparison.IsNotIn;
import dev.langchain4j.store.embedding.filter.logical.And;
import dev.langchain4j.store.embedding.filter.logical.Not;
import dev.langchain4j.store.embedding.filter.logical.Or;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.ArgumentCaptor;

class AzureAiSearchNumberFilterRecheckTest {

    private static final String ENDPOINT = "http://localhost";
    private static final AzureKeyCredential CREDENTIAL = new AzureKeyCredential("TEST");
    private static final Embedding QUERY = Embedding.from(new float[] {1f, 0f, 0f});

    private final SearchClient searchClient = mock(SearchClient.class);

    private AzureAiSearchEmbeddingStore store() {
        AzureAiSearchEmbeddingStore store =
                new AzureAiSearchEmbeddingStore(ENDPOINT, CREDENTIAL, false, 3, null, null);
        store.searchClient = searchClient;
        return store;
    }

    private void azureReturns(SearchResult... results) {
        List<SearchResult> list = List.of(results);
        SearchPagedIterable paged = mock(SearchPagedIterable.class);
        when(paged.iterator()).thenAnswer(invocation -> list.iterator());
        when(paged.stream()).thenAnswer(invocation -> list.stream());
        when(searchClient.search(any(SearchOptions.class))).thenReturn(paged);
    }

    private static SearchResult document(String id, String key, String value) {
        return document(id, Map.of(key, value));
    }

    private static SearchResult document(String id, Map<String, String> attributes) {
        List<Map<String, Object>> attributeList = new ArrayList<>();
        attributes.forEach((key, value) -> attributeList.add(Map.of("key", key, "value", value)));
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("id", id);
        properties.put("content", "content of " + id);
        properties.put("metadata", Map.of("attributes", attributeList));
        SearchResult result = mock(SearchResult.class);
        when(result.getAdditionalProperties()).thenReturn(properties);
        when(result.getScore()).thenReturn(1.0);
        return result;
    }

    private List<String> searchIds(AzureAiSearchEmbeddingStore store, Filter filter) {
        return store
                .search(EmbeddingSearchRequest.builder()
                        .queryEmbedding(QUERY)
                        .maxResults(10)
                        .filter(filter)
                        .build())
                .matches()
                .stream()
                .map(EmbeddingMatch::embeddingId)
                .toList();
    }

    private List<String> deletedIds() {
        ArgumentCaptor<IndexDocumentsBatch> batch = ArgumentCaptor.forClass(IndexDocumentsBatch.class);
        verify(searchClient).indexDocuments(batch.capture());
        return batch.getValue().getActions().stream()
                .map(IndexAction::getAdditionalProperties)
                .map(properties -> (String) properties.get("id"))
                .toList();
    }

    private void azureReturnsNumbers(String key, String... values) {
        SearchResult[] results = new SearchResult[values.length];
        for (int i = 0; i < values.length; i++) {
            results[i] = document("id-" + values[i], key, values[i]);
        }
        azureReturns(results);
    }

    static List<Arguments> comparisons() {
        return List.of(
                Arguments.of(new IsGreaterThan("clearance", 10), List.of("id-11", "id-100")),
                Arguments.of(new IsGreaterThanOrEqualTo("clearance", 10), List.of("id-10", "id-11", "id-100")),
                Arguments.of(new IsLessThan("clearance", 10), List.of("id-2", "id-9")),
                Arguments.of(new IsLessThanOrEqualTo("clearance", 10), List.of("id-2", "id-9", "id-10")),
                Arguments.of(new IsEqualTo("clearance", 10), List.of("id-10")),
                Arguments.of(new IsNotEqualTo("clearance", 10), List.of("id-2", "id-9", "id-11", "id-100")),
                Arguments.of(new IsIn("clearance", List.of(2, 11)), List.of("id-2", "id-11")),
                Arguments.of(new IsNotIn("clearance", List.of(2, 11)), List.of("id-9", "id-10", "id-100")));
    }

    @ParameterizedTest
    @MethodSource("comparisons")
    void search_keeps_only_results_that_satisfy_the_number_comparison(Filter filter, List<String> expectedIds) {
        // Azure compares the stored text, so it returns documents that do not satisfy the number comparison
        azureReturnsNumbers("clearance", "2", "9", "10", "11", "100");

        assertThat(searchIds(store(), filter)).containsExactlyElementsOf(expectedIds);
    }

    @Test
    void search_drops_text_that_sorts_after_the_number() {
        azureReturnsNumbers("clearance", "2", "9", "11");

        assertThat(searchIds(store(), new IsGreaterThan("clearance", 10))).containsExactly("id-11");
    }

    @Test
    void remove_all_by_filter_deletes_only_documents_that_satisfy_the_number_comparison() {
        azureReturnsNumbers("version", "1", "11", "100", "0");

        store().removeAll(new IsLessThan("version", 2));

        assertThat(deletedIds()).containsExactly("id-1", "id-0");
    }

    @Test
    void remove_all_by_filter_selects_the_metadata_when_it_re_checks() {
        azureReturnsNumbers("version", "1");

        store().removeAll(new IsLessThan("version", 2));

        ArgumentCaptor<SearchOptions> options = ArgumentCaptor.forClass(SearchOptions.class);
        verify(searchClient).search(options.capture());
        assertThat(options.getValue().getSelect()).containsExactly("id", "metadata");
        assertThat(options.getValue().getFilter())
                .isEqualTo("metadata/attributes/any(k: k/key eq 'version' and k/value lt '2')");
    }

    @Test
    void remove_all_by_filter_selects_only_the_id_when_it_does_not_re_check() {
        azureReturns(document("a", "name", "x"));

        store().removeAll(new IsEqualTo("name", "x"));

        ArgumentCaptor<SearchOptions> options = ArgumentCaptor.forClass(SearchOptions.class);
        verify(searchClient).search(options.capture());
        assertThat(options.getValue().getSelect()).containsExactly("id");
    }

    @Test
    void query_sent_to_azure_is_not_changed() {
        azureReturnsNumbers("clearance", "11");

        searchIds(store(), new IsGreaterThan("clearance", 10));

        ArgumentCaptor<SearchOptions> options = ArgumentCaptor.forClass(SearchOptions.class);
        verify(searchClient).search(options.capture());
        assertThat(options.getValue().getFilter())
                .isEqualTo("metadata/attributes/any(k: k/key eq 'clearance' and k/value gt '10')");
    }

    @Test
    void search_keeps_the_order_and_scores_of_azure() {
        SearchResult first = document("first", "clearance", "50");
        SearchResult dropped = document("dropped", "clearance", "5");
        SearchResult last = document("last", "clearance", "20");
        when(first.getScore()).thenReturn(0.9);
        when(dropped.getScore()).thenReturn(0.8);
        when(last.getScore()).thenReturn(0.7);
        azureReturns(first, dropped, last);

        List<EmbeddingMatch<?>> matches = new ArrayList<>(store().search(EmbeddingSearchRequest.builder()
                        .queryEmbedding(QUERY)
                        .filter(new IsGreaterThan("clearance", 10))
                        .build())
                .matches());

        assertThat(matches).extracting(EmbeddingMatch::embeddingId).containsExactly("first", "last");
        assertThat(matches.get(0).score()).isGreaterThan(matches.get(1).score());
    }

    @Test
    void long_float_and_double_comparison_values() {
        azureReturnsNumbers("n", "9007199254740993", "9007199254740992", "2.5", "-1.5", "1.0E10", "7");

        assertThat(searchIds(store(), new IsGreaterThan("n", 9007199254740992L)))
                .containsExactly("id-9007199254740993");
        assertThat(searchIds(store(), new IsGreaterThan("n", 2.25f)))
                .containsExactly("id-9007199254740993", "id-9007199254740992", "id-2.5", "id-1.0E10", "id-7");
        assertThat(searchIds(store(), new IsLessThanOrEqualTo("n", 2.5d))).containsExactly("id-2.5", "id--1.5");
        assertThat(searchIds(store(), new IsEqualTo("n", 10_000_000_000L))).containsExactly("id-1.0E10");
    }

    @Test
    void small_decimals_and_big_decimal_comparison_values() {
        azureReturnsNumbers("n", "1.0E-5", "0.5", "2");

        assertThat(searchIds(store(), new IsLessThan("n", new BigDecimal("0.001")))).containsExactly("id-1.0E-5");
        assertThat(searchIds(store(), new IsGreaterThan("n", new BigDecimal("0.5")))).containsExactly("id-2");
    }

    @Test
    void nan_and_infinity_are_kept_as_returned_by_azure() {
        azureReturnsNumbers("n", "NaN", "Infinity", "-Infinity", "5");

        assertThat(searchIds(store(), new IsGreaterThan("n", 0)))
                .containsExactly("id-NaN", "id-Infinity", "id--Infinity", "id-5");
        assertThat(searchIds(store(), new IsNotEqualTo("n", 5))).containsExactly("id-NaN", "id-Infinity", "id--Infinity");
    }

    @Test
    void value_that_is_not_a_number_does_not_satisfy_a_number_comparison() {
        azureReturnsNumbers("clearance", "abc", "", "12abc", "1e3", " 12", "99999999999999999999", "20");

        assertThat(searchIds(store(), new IsGreaterThan("clearance", 10))).containsExactly("id-20");
        assertThat(searchIds(store(), new IsLessThan("clearance", 10))).isEmpty();
        assertThat(searchIds(store(), new IsEqualTo("clearance", 20))).containsExactly("id-20");
    }

    @Test
    void value_that_is_not_a_number_is_not_equal_to_a_number() {
        azureReturnsNumbers("clearance", "abc", "10", "11");

        assertThat(searchIds(store(), new IsNotEqualTo("clearance", 10))).containsExactly("id-abc", "id-11");
        assertThat(searchIds(store(), new IsNotIn("clearance", List.of(10, 12)))).containsExactly("id-abc", "id-11");
        assertThat(searchIds(store(), new Not(new IsEqualTo("clearance", 10)))).containsExactly("id-abc", "id-11");
    }

    @Test
    void absent_key_is_handled_like_filter_test() {
        azureReturns(document("with", "clearance", "11"), document("without", "other", "x"));

        assertThat(searchIds(store(), new IsGreaterThan("clearance", 10))).containsExactly("with");
        assertThat(searchIds(store(), new IsNotEqualTo("clearance", 10))).containsExactly("with", "without");
        assertThat(searchIds(store(), new IsNotIn("clearance", List.of(10)))).containsExactly("with", "without");
        assertThat(searchIds(store(), new Not(new IsGreaterThan("clearance", 10)))).containsExactly("without");
    }

    @Test
    void and_or_not_combinations() {
        azureReturns(
                document("a", Map.of("clearance", "9", "team", "red")),
                document("b", Map.of("clearance", "11", "team", "red")),
                document("c", Map.of("clearance", "12", "team", "blue")),
                document("d", Map.of("clearance", "2", "team", "blue")));

        Filter highClearance = new IsGreaterThan("clearance", 10);
        Filter red = new IsEqualTo("team", "red");

        assertThat(searchIds(store(), new And(highClearance, red))).containsExactly("b");
        assertThat(searchIds(store(), new Or(highClearance, red))).containsExactly("a", "b", "c");
        assertThat(searchIds(store(), new Not(new And(highClearance, red)))).containsExactly("a", "c", "d");
        assertThat(searchIds(store(), new And(new Not(highClearance), new IsNotEqualTo("team", "red"))))
                .containsExactly("d");
        assertThat(searchIds(store(), new Or(new Not(red), new IsLessThan("clearance", 10))))
                .containsExactly("a", "c", "d");
    }

    @Test
    void string_comparisons_are_not_re_checked() {
        azureReturns(document("a", "name", "apple"), document("b", "name", "10"), document("c", "name", "Zed"));

        assertThat(searchIds(store(), new IsGreaterThan("name", "b"))).containsExactly("a", "b", "c");
        assertThat(searchIds(store(), new IsIn("name", List.of("apple", "10")))).containsExactly("a", "b", "c");
    }

    @Test
    void string_comparisons_next_to_number_comparisons_use_the_stored_text() {
        azureReturns(
                document("a", Map.of("name", "Paris, France", "year", "2020")),
                document("b", Map.of("name", "Paris, France", "year", "9")),
                document("c", Map.of("name", "Rome", "year", "2021")));

        Filter filter = new And(new IsIn("name", List.of("Paris, France")), new IsGreaterThan("year", 2000));

        assertThat(searchIds(store(), filter)).containsExactly("a");
    }

    @Test
    void uuid_comparisons_next_to_number_comparisons() {
        UUID uuid = UUID.randomUUID();
        azureReturns(
                document("a", Map.of("ref", uuid.toString(), "year", "2020")),
                document("b", Map.of("ref", uuid.toString(), "year", "9")),
                document("c", Map.of("ref", "not-a-uuid", "year", "2020")));

        assertThat(searchIds(store(), new And(new IsEqualTo("ref", uuid), new IsGreaterThan("year", 2000))))
                .containsExactly("a");
        assertThat(searchIds(store(), new And(new IsIn("ref", List.of(uuid)), new IsGreaterThan("year", 2000))))
                .containsExactly("a");
        assertThat(searchIds(store(), new And(new IsNotIn("ref", List.of(uuid)), new IsGreaterThan("year", 2000))))
                .containsExactly("c");
    }

    @Test
    void comparison_with_a_type_that_cannot_be_re_checked_does_not_hide_a_failed_number_comparison() {
        azureReturns(
                document("old", Map.of("flag", "true", "year", "9")),
                document("new", Map.of("flag", "true", "year", "2024")));

        Filter filter = new And(new IsEqualTo("flag", true), new IsGreaterThan("year", 2000));

        assertThat(searchIds(store(), filter)).containsExactly("new");
    }

    @Test
    void comparison_with_a_type_that_cannot_be_re_checked_keeps_the_document_when_the_result_depends_on_it() {
        azureReturns(
                document("old", Map.of("flag", "true", "year", "9")),
                document("new", Map.of("flag", "true", "year", "2024")));

        Filter or = new Or(new IsEqualTo("flag", true), new IsGreaterThan("year", 2000));
        Filter notAnd = new Not(new And(new IsEqualTo("flag", true), new IsGreaterThan("year", 2000)));

        assertThat(searchIds(store(), or)).containsExactly("old", "new");
        assertThat(searchIds(store(), notAnd)).containsExactly("old", "new");
    }

    @Test
    void remove_all_by_filter_with_a_type_that_cannot_be_re_checked() {
        azureReturns(
                document("old", Map.of("flag", "true", "year", "9")),
                document("new", Map.of("flag", "true", "year", "2024")));

        store().removeAll(new And(new IsEqualTo("flag", true), new IsGreaterThan("year", 2000)));

        assertThat(deletedIds()).containsExactly("new");
    }

    @Test
    void filter_mapper_set_after_construction_is_taken_into_account() {
        AzureAiSearchEmbeddingStore store = store();
        store.filterMapper = filter -> "custom";
        azureReturnsNumbers("clearance", "2", "11");

        assertThat(searchIds(store, new IsGreaterThan("clearance", 10))).containsExactly("id-2", "id-11");
    }

    @Test
    void override_of_the_deprecated_hook_is_called_when_no_re_check_is_needed() {
        List<String> calls = new ArrayList<>();
        AzureAiSearchEmbeddingStore store = new AzureAiSearchEmbeddingStore(ENDPOINT, CREDENTIAL, false, 3, null, null) {
            @Override
            @SuppressWarnings("deprecation")
            protected List<EmbeddingMatch<TextSegment>> getEmbeddingMatches(
                    SearchPagedIterable searchResults, Double minScore, AzureAiSearchQueryType queryType) {
                calls.add("called");
                return super.getEmbeddingMatches(searchResults, minScore, queryType);
            }
        };
        store.searchClient = searchClient;
        azureReturnsNumbers("clearance", "2", "11");

        assertThat(searchIds(store, null)).containsExactly("id-2", "id-11");
        assertThat(searchIds(store, new IsEqualTo("color", "red"))).containsExactly("id-2", "id-11");
        assertThat(calls).hasSize(2);

        assertThat(searchIds(store, new IsGreaterThan("clearance", 10))).containsExactly("id-11");
        assertThat(calls).hasSize(2);
    }

    @Test
    void override_of_the_hook_with_the_filter_is_called_for_every_search() {
        List<Filter> filters = new ArrayList<>();
        AzureAiSearchEmbeddingStore store = new AzureAiSearchEmbeddingStore(ENDPOINT, CREDENTIAL, false, 3, null, null) {
            @Override
            protected List<EmbeddingMatch<TextSegment>> getEmbeddingMatches(
                    SearchPagedIterable searchResults,
                    Double minScore,
                    AzureAiSearchQueryType queryType,
                    Filter filter) {
                filters.add(filter);
                return super.getEmbeddingMatches(searchResults, minScore, queryType, filter);
            }
        };
        store.searchClient = searchClient;
        azureReturnsNumbers("clearance", "2", "11");

        assertThat(searchIds(store, null)).containsExactly("id-2", "id-11");
        assertThat(searchIds(store, new IsGreaterThan("clearance", 10))).containsExactly("id-11");

        assertThat(filters).hasSize(2);
        assertThat(filters.get(0)).isNull();
        assertThat(filters.get(1)).isEqualTo(new IsGreaterThan("clearance", 10));
    }

    @Test
    void custom_filter_mapper_is_not_re_checked() {
        AzureAiSearchFilterMapper customMapper = filter -> "custom";
        AzureAiSearchEmbeddingStore store =
                new AzureAiSearchEmbeddingStore(ENDPOINT, CREDENTIAL, false, 3, null, customMapper);
        store.searchClient = searchClient;
        azureReturnsNumbers("clearance", "2", "11");

        assertThat(searchIds(store, new IsGreaterThan("clearance", 10))).containsExactly("id-2", "id-11");
    }

    @Test
    void subclass_of_the_default_filter_mapper_is_not_re_checked() {
        AzureAiSearchFilterMapper customMapper = new DefaultAzureAiSearchFilterMapper() {};
        AzureAiSearchEmbeddingStore store =
                new AzureAiSearchEmbeddingStore(ENDPOINT, CREDENTIAL, false, 3, null, customMapper);
        store.searchClient = searchClient;
        azureReturnsNumbers("clearance", "2", "11");

        assertThat(searchIds(store, new IsGreaterThan("clearance", 10))).containsExactly("id-2", "id-11");
    }

    @Test
    void custom_index_is_not_re_checked() {
        AzureAiSearchEmbeddingStore store =
                new AzureAiSearchEmbeddingStore(ENDPOINT, CREDENTIAL, false, new SearchIndex("custom"), null, null);
        store.searchClient = searchClient;
        azureReturnsNumbers("clearance", "2", "11");

        assertThat(searchIds(store, new IsGreaterThan("clearance", 10))).containsExactly("id-2", "id-11");
    }

    @Test
    void custom_index_is_not_re_checked_when_removing_by_filter() {
        AzureAiSearchEmbeddingStore store =
                new AzureAiSearchEmbeddingStore(ENDPOINT, CREDENTIAL, false, new SearchIndex("custom"), null, null);
        store.searchClient = searchClient;
        azureReturnsNumbers("version", "1", "11");

        store.removeAll(new IsLessThan("version", 2));

        assertThat(deletedIds()).containsExactly("id-1", "id-11");
    }

    @Test
    void search_without_filter_returns_everything() {
        azureReturnsNumbers("clearance", "2", "11");

        assertThat(searchIds(store(), null)).containsExactly("id-2", "id-11");
    }

    @Test
    void content_retriever_re_checks_full_text_hybrid_and_reranking_searches() {
        for (AzureAiSearchQueryType queryType : List.of(
                AzureAiSearchQueryType.FULL_TEXT,
                AzureAiSearchQueryType.HYBRID,
                AzureAiSearchQueryType.HYBRID_WITH_RERANKING)) {
            AzureAiSearchContentRetriever retriever = retriever(queryType, new IsGreaterThan("clearance", 10));
            SearchResult kept = document("kept", "clearance", "11");
            SearchResult dropped = document("dropped", "clearance", "9");
            when(kept.getRerankerScore()).thenReturn(4.0);
            when(dropped.getRerankerScore()).thenReturn(4.0);
            azureReturns(dropped, kept);

            List<Content> contents = retriever.retrieve(Query.from("question"));

            assertThat(contents)
                    .as(queryType.name())
                    .extracting(content -> content.metadata().get(ContentMetadata.EMBEDDING_ID))
                    .containsExactly("kept");
        }
    }

    @Test
    void content_retriever_re_checks_vector_search() {
        AzureAiSearchContentRetriever retriever =
                retriever(AzureAiSearchQueryType.VECTOR, new IsLessThan("clearance", 10));
        azureReturnsNumbers("clearance", "100", "9", "2");

        assertThat(retriever.retrieve(Query.from("question")))
                .extracting(content -> content.metadata().get(ContentMetadata.EMBEDDING_ID))
                .containsExactly("id-9", "id-2");
    }

    @Test
    void content_retriever_with_a_custom_filter_mapper_is_not_re_checked() {
        AzureAiSearchContentRetriever retriever = new AzureAiSearchContentRetriever(
                ENDPOINT,
                CREDENTIAL,
                null,
                false,
                0,
                null,
                null,
                null,
                10,
                0,
                AzureAiSearchQueryType.FULL_TEXT,
                filter -> "custom",
                new IsGreaterThan("clearance", 10));
        retriever.searchClient = searchClient;
        azureReturnsNumbers("clearance", "2", "11");

        assertThat(retriever.retrieve(Query.from("question"))).hasSize(2);
    }

    private AzureAiSearchContentRetriever retriever(AzureAiSearchQueryType queryType, Filter filter) {
        EmbeddingModel embeddingModel = mock(EmbeddingModel.class);
        when(embeddingModel.embed(anyString())).thenReturn(Response.from(Embedding.from(new float[] {1f, 0f, 0f})));
        AzureAiSearchContentRetriever retriever = new AzureAiSearchContentRetriever(
                ENDPOINT,
                CREDENTIAL,
                null,
                false,
                queryType == AzureAiSearchQueryType.FULL_TEXT ? 0 : 3,
                null,
                null,
                embeddingModel,
                10,
                0,
                queryType,
                null,
                filter);
        retriever.searchClient = searchClient;
        return retriever;
    }
}
