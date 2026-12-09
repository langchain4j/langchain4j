package dev.langchain4j.store.embedding.azure.search;

import static dev.langchain4j.internal.RetryUtils.withRetry;
import static dev.langchain4j.store.embedding.azure.search.AbstractAzureAiSearchEmbeddingStore.DEFAULT_FIELD_ID;
import static dev.langchain4j.store.embedding.azure.search.AbstractAzureAiSearchEmbeddingStore.DEFAULT_INDEX_NAME;
import static dev.langchain4j.store.embedding.azure.search.AzureAiSearchFilterTestCases.withoutTextComparisonMisses;
import static dev.langchain4j.store.embedding.filter.MetadataFilterBuilder.metadataKey;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

import com.azure.core.credential.AzureKeyCredential;
import com.azure.search.documents.indexes.SearchIndexClient;
import com.azure.search.documents.indexes.SearchIndexClientBuilder;
import com.azure.search.documents.indexes.models.SearchField;
import com.azure.search.documents.indexes.models.SearchFieldDataType;
import com.azure.search.documents.indexes.models.SearchIndex;
import dev.langchain4j.data.document.Metadata;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.embedding.onnx.allminilml6v2q.AllMiniLmL6V2QuantizedEmbeddingModel;
import dev.langchain4j.store.embedding.EmbeddingStore;
import dev.langchain4j.store.embedding.EmbeddingStoreWithFilteringIT;
import dev.langchain4j.store.embedding.filter.Filter;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

@EnabledIfEnvironmentVariable(named = "AZURE_SEARCH_ENDPOINT", matches = ".+")
class AzureAiSearchEmbeddingStoreIT extends EmbeddingStoreWithFilteringIT {

    private static final Logger log = LoggerFactory.getLogger(AzureAiSearchEmbeddingStoreIT.class);

    private static final String AZURE_SEARCH_ENDPOINT = System.getenv("AZURE_SEARCH_ENDPOINT");
    private static final String AZURE_SEARCH_KEY = System.getenv("AZURE_SEARCH_KEY");

    private final EmbeddingModel embeddingModel = new AllMiniLmL6V2QuantizedEmbeddingModel();

    private final AzureAiSearchEmbeddingStore embeddingStore = AzureAiSearchEmbeddingStore.builder()
            .endpoint(AZURE_SEARCH_ENDPOINT)
            .apiKey(AZURE_SEARCH_KEY)
            .indexName(DEFAULT_INDEX_NAME)
            .dimensions(embeddingModel.dimension())
            .build();

    @Override
    protected EmbeddingStore<TextSegment> embeddingStore() {
        return embeddingStore;
    }

    @Override
    protected EmbeddingModel embeddingModel() {
        return embeddingModel;
    }

    @AfterEach
    void afterEach() throws InterruptedException {
        deleteIndex();
        sleep();
    }

    private void deleteIndex() {
        try {
            withRetry(embeddingStore::deleteIndex, 5);
        } catch (RuntimeException e) {
            log.error("Failed to delete the index. You should look at deleting it manually.", e);
        }
    }

    private static void sleep() throws InterruptedException {
        String ciDelaySeconds = System.getenv("CI_DELAY_SECONDS_AZURE_AI_SEARCH");
        if (ciDelaySeconds != null) {
            Thread.sleep(Integer.parseInt(ciDelaySeconds) * 1000L);
        }
    }

    @Override
    @ParameterizedTest
    @MethodSource("should_filter_by_metadata_azure_ai_search")
    protected void should_filter_by_metadata(
            Filter metadataFilter, List<Metadata> matchingMetadatas, List<Metadata> notMatchingMetadatas) {
        super.should_filter_by_metadata(metadataFilter, matchingMetadatas, notMatchingMetadatas);
    }

    protected static Stream<Arguments> should_filter_by_metadata_azure_ai_search() {
        return withoutTextComparisonMisses(EmbeddingStoreWithFilteringIT.should_filter_by_metadata());
    }

    @Test
    void should_filter_by_is_in_with_values_that_contain_spaces_commas_and_pipes() {
        should_filter_by_metadata(
                metadataKey("city").isIn("New York", "Paris, France", "a|b"),
                List.of(
                        new Metadata().put("city", "New York"),
                        new Metadata().put("city", "Paris, France"),
                        new Metadata().put("city", "a|b")),
                List.of(
                        new Metadata().put("city", "New"),
                        new Metadata().put("city", "Paris"),
                        new Metadata().put("city", "a")));
    }

    @Test
    void should_filter_by_is_not_in_with_values_that_contain_spaces_commas_and_pipes() {
        should_filter_by_metadata(
                metadataKey("city").isNotIn("New York", "Paris, France", "a|b"),
                List.of(
                        new Metadata().put("city", "New"),
                        new Metadata().put("city", "Paris"),
                        new Metadata().put("city", "a")),
                List.of(
                        new Metadata().put("city", "New York"),
                        new Metadata().put("city", "Paris, France"),
                        new Metadata().put("city", "a|b")));
    }

    @Test
    void should_filter_numbers_with_number_semantics() {
        should_filter_by_metadata(
                metadataKey("price").isGreaterThan(10),
                List.of(new Metadata().put("price", 11), new Metadata().put("price", 100)),
                List.of(new Metadata().put("price", 9), new Metadata().put("price", 2)));
    }

    @Override
    protected boolean assertEmbedding() {
        return false; // TODO remove this hack after https://github.com/langchain4j/langchain4j/issues/1617 is closed
    }

    @Test
    void when_an_index_is_provided_its_name_should_be_used() {
        String providedIndexName = "provided-index";
        // Clear the index before running tests
        SearchIndexClient searchIndexClient = new SearchIndexClientBuilder()
                .endpoint(AZURE_SEARCH_ENDPOINT)
                .credential(new AzureKeyCredential(AZURE_SEARCH_KEY))
                .buildClient();
        try {
            searchIndexClient.deleteIndex(providedIndexName);
        } catch (Exception e) {
            // The index didn't exist, so we can ignore the exception
        }

        // Run the tests
        List<SearchField> fields = new ArrayList<>();
        fields.add(new SearchField(DEFAULT_FIELD_ID, SearchFieldDataType.STRING)
                .setKey(true)
                .setFilterable(true));
        SearchIndex providedIndex = new SearchIndex(providedIndexName, fields);
        AzureAiSearchEmbeddingStore store = new AzureAiSearchEmbeddingStore(
                AZURE_SEARCH_ENDPOINT, new AzureKeyCredential(AZURE_SEARCH_KEY), true, providedIndex, null, null);

        assertThat(store.searchClient.getIndexName()).isEqualTo(providedIndexName);

        try {
            new AzureAiSearchEmbeddingStore(
                    AZURE_SEARCH_ENDPOINT,
                    new AzureKeyCredential(AZURE_SEARCH_KEY),
                    true,
                    providedIndex,
                    "ANOTHER_INDEX_NAME",
                    null);

            fail("Expected IllegalArgumentException to be thrown");
        } catch (IllegalArgumentException e) {
            assertThat(e.getMessage()).isEqualTo("index and indexName cannot be both defined");
        }

        // Clear index
        searchIndexClient.deleteIndex(providedIndexName);
    }

    @Test
    void when_an_index_is_not_provided_the_default_name_is_used() {

        AzureAiSearchEmbeddingStore store = new AzureAiSearchEmbeddingStore(
                AZURE_SEARCH_ENDPOINT, new AzureKeyCredential(AZURE_SEARCH_KEY), false, null, null, null);

        assertThat(store.searchClient.getIndexName()).isEqualTo(DEFAULT_INDEX_NAME);
    }
}
