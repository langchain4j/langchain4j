package dev.langchain4j.store.embedding.mongodb;

import static dev.langchain4j.store.embedding.TestUtils.awaitUntilAsserted;
import static dev.langchain4j.store.embedding.filter.MetadataFilterBuilder.metadataKey;
import static dev.langchain4j.store.embedding.mongodb.MongoDbTestFixture.EMBEDDING_MODEL;
import static dev.langchain4j.store.embedding.mongodb.MongoDbTestFixture.createDefaultClient;
import static java.util.Arrays.asList;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;
import static org.assertj.core.data.Percentage.withPercentage;

import com.mongodb.client.MongoClient;
import com.mongodb.client.internal.MongoClientImpl;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.Updates;
import dev.langchain4j.data.document.Metadata;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.store.embedding.EmbeddingMatch;
import dev.langchain4j.store.embedding.EmbeddingSearchRequest;
import dev.langchain4j.store.embedding.EmbeddingStore;
import java.util.ArrayList;
import java.util.List;
import org.bson.BsonDocument;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class MongoDbEmbeddingStoreMiscIT {

    MongoDbTestFixture fixture;

    MongoClient createClient() {
        return createDefaultClient();
    }

    protected EmbeddingStore<TextSegment> embeddingStore() {
        return fixture.getEmbeddingStore();
    }

    protected EmbeddingModel embeddingModel() {
        return EMBEDDING_MODEL;
    }

    @AfterEach
    void afterEach() {
        if (fixture != null) {
            fixture.afterTests();
        }
    }

    @Test
    void should_append_langchain_metadata_to_cluster() {
        // given
        final MongoClient client = createClient();

        // when
        fixture = new MongoDbTestFixture(client)
                // initialization of EmbeddingStore happens here
                .initialize(builder -> builder.filter(Filters.and(Filters.eq("metadata.test-key", "test-value"))));

        // then
        assertThat(fixture.getEmbeddingStore()).isNotNull();
        final BsonDocument clientMetadata =
                ((MongoClientImpl) client).getCluster().getClientMetadata().getBsonDocument();
        assertThat(clientMetadata)
                .withFailMessage("ClientMetadata must be present in MongoClient")
                .isNotNull();

        final String allDriverNames =
                clientMetadata.getDocument("driver").getString("name").getValue();
        assertThat(allDriverNames)
                .withFailMessage(String.format("driver name %s must contain langchain4j", allDriverNames))
                .contains("langchain4j");
    }

    @Test
    void should_find_relevant_with_native_filter() {
        // given
        fixture = new MongoDbTestFixture(createClient())
                .initialize(builder -> builder.filter(Filters.and(Filters.eq("metadata.test-key", "test-value"))));

        TextSegment segment = TextSegment.from("this segment should be found", Metadata.from("test-key", "test-value"));
        Embedding embedding = embeddingModel().embed(segment.text()).content();

        TextSegment filterSegment =
                TextSegment.from("this segment should not be found", Metadata.from("test-key", "no-value"));
        Embedding filterEmbedding = embeddingModel().embed(filterSegment.text()).content();

        List<String> ids = embeddingStore().addAll(asList(embedding, filterEmbedding), asList(segment, filterSegment));
        assertThat(ids).hasSize(2);

        TextSegment refSegment = TextSegment.from("find a segment");
        Embedding refEmbedding = embeddingModel().embed(refSegment.text()).content();

        EmbeddingSearchRequest searchRequest = EmbeddingSearchRequest.builder()
                .queryEmbedding(refEmbedding)
                .maxResults(2)
                .build();

        awaitUntilAsserted(() -> {
            // when
            List<EmbeddingMatch<TextSegment>> relevant =
                    embeddingStore().search(searchRequest).matches();

            // then
            assertThat(relevant).hasSize(1);

            EmbeddingMatch<TextSegment> match = relevant.get(0);
            assertThat(match.score()).isCloseTo(0.88, withPercentage(1));
            assertThat(match.embeddingId()).isEqualTo(ids.get(0));
            assertThat(match.embedding()).isEqualTo(embedding);
            assertThat(match.embedded()).isEqualTo(segment);
        });
    }

    @Test
    void should_return_max_results_of_filtered_documents_when_other_documents_are_more_similar() {
        // given
        fixture = new MongoDbTestFixture(createClient()).initialize();

        String query = "What is the capital of France?";
        List<TextSegment> aliceSegments = List.of(
                TextSegment.from("Paris is a large city", Metadata.from("userId", "alice")),
                TextSegment.from("France is a country in Europe", Metadata.from("userId", "alice")),
                TextSegment.from("The Eiffel Tower is in Paris", Metadata.from("userId", "alice")),
                TextSegment.from("Lyon is a city in France", Metadata.from("userId", "alice")),
                TextSegment.from("French is spoken in France", Metadata.from("userId", "alice")),
                TextSegment.from("The Seine flows through Paris", Metadata.from("userId", "alice")));
        List<TextSegment> bobSegments = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            bobSegments.add(TextSegment.from(query, Metadata.from("userId", "bob")));
        }
        List<TextSegment> segments = new ArrayList<>(aliceSegments);
        segments.addAll(bobSegments);
        embeddingStore().addAll(embeddingModel().embedAll(segments).content(), segments);

        Embedding queryEmbedding = embeddingModel().embed(query).content();
        EmbeddingSearchRequest unfilteredRequest = EmbeddingSearchRequest.builder()
                .queryEmbedding(queryEmbedding)
                .maxResults(segments.size())
                .build();
        awaitUntilAsserted(() -> assertThat(embeddingStore().search(unfilteredRequest).matches())
                .hasSize(segments.size()));
        assertThat(embeddingStore().search(unfilteredRequest).matches().subList(0, 5))
                .allSatisfy(match -> assertThat(match.embedded().metadata().getString("userId"))
                        .isEqualTo("bob"));

        EmbeddingSearchRequest searchRequest = EmbeddingSearchRequest.builder()
                .queryEmbedding(queryEmbedding)
                .filter(metadataKey("userId").isEqualTo("alice"))
                .maxResults(5)
                .build();

        // when
        List<EmbeddingMatch<TextSegment>> matches =
                embeddingStore().search(searchRequest).matches();

        // then
        assertThat(matches).hasSize(5);
        assertThat(matches).allSatisfy(match -> assertThat(
                        match.embedded().metadata().getString("userId"))
                .isEqualTo("alice"));
    }

    @Test
    void should_not_return_document_whose_metadata_no_longer_matches_filter() {
        // given
        fixture = new MongoDbTestFixture(createClient()).initialize();

        TextSegment segment = TextSegment.from("Paris is a large city", Metadata.from("userId", "alice"));
        Embedding embedding = embeddingModel().embed(segment.text()).content();
        String id = embeddingStore().add(embedding, segment);

        EmbeddingSearchRequest searchRequest = EmbeddingSearchRequest.builder()
                .queryEmbedding(embedding)
                .filter(metadataKey("userId").isEqualTo("alice"))
                .maxResults(5)
                .build();
        awaitUntilAsserted(() -> assertThat(embeddingStore().search(searchRequest).matches())
                .extracting(EmbeddingMatch::embeddingId)
                .containsExactly(id));

        // the vector search index is updated asynchronously, so it still holds "alice" for a short time
        fixture.getDatabase()
                .getCollection(fixture.getCollectionName())
                .updateOne(Filters.eq("_id", id), Updates.set("metadata.userId", "bob"));

        // when
        List<EmbeddingMatch<TextSegment>> matches =
                embeddingStore().search(searchRequest).matches();

        // then
        assertThat(matches).isEmpty();
    }

    @Test
    void should_apply_both_builder_filter_and_request_filter() {
        // given
        fixture = new MongoDbTestFixture(createClient())
                .initialize(builder -> builder.filter(Filters.eq("metadata.test-key", "test-value")));

        String query = "What is the capital of France?";
        TextSegment matchingBoth =
                TextSegment.from("Lyon is a city", Metadata.from("test-key", "test-value").put("userId", "alice"));
        TextSegment matchingBuilderFilterOnly =
                TextSegment.from(query, Metadata.from("test-key", "test-value").put("userId", "bob"));
        TextSegment matchingRequestFilterOnly =
                TextSegment.from(query, Metadata.from("test-key", "other-value").put("userId", "alice"));
        List<TextSegment> segments = List.of(matchingBoth, matchingBuilderFilterOnly, matchingRequestFilterOnly);
        List<String> ids = embeddingStore().addAll(embeddingModel().embedAll(segments).content(), segments);

        EmbeddingSearchRequest searchRequest = EmbeddingSearchRequest.builder()
                .queryEmbedding(embeddingModel().embed(query).content())
                .filter(metadataKey("userId").isEqualTo("alice"))
                .maxResults(1)
                .build();

        awaitUntilAsserted(() -> {
            // when
            List<EmbeddingMatch<TextSegment>> matches =
                    embeddingStore().search(searchRequest).matches();

            // then
            assertThat(matches).extracting(EmbeddingMatch::embeddingId).containsExactly(ids.get(0));
        });
    }

    @Test
    void should_fail_when_index_absent() {
        fixture = new MongoDbTestFixture(createClient());
        try {
            fixture = fixture.initialize(builder -> builder.createIndex(false));
            fail("Expected exception");
        } catch (RuntimeException r) {
            assertThat(r.getMessage()).contains("Search Index 'test_index' not found");
        }
    }
}
