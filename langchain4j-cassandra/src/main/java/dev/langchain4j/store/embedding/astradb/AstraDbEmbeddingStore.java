package dev.langchain4j.store.embedding.astradb;

import com.dtsx.astra.sdk.AstraDBCollection;
import dev.langchain4j.data.document.Metadata;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.store.embedding.EmbeddingMatch;
import dev.langchain4j.store.embedding.EmbeddingSearchRequest;
import dev.langchain4j.store.embedding.EmbeddingSearchResult;
import dev.langchain4j.store.embedding.EmbeddingStore;
import io.stargate.sdk.data.domain.JsonDocument;
import io.stargate.sdk.data.domain.JsonDocumentMutationResult;
import io.stargate.sdk.data.domain.JsonDocumentResult;
import io.stargate.sdk.data.domain.odm.Document;
import io.stargate.sdk.data.domain.query.Filter;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

import static dev.langchain4j.internal.Utils.getOrDefault;
import static dev.langchain4j.internal.Utils.randomUUID;
import static dev.langchain4j.internal.Utils.toStringValueMap;
import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;

/**
 * Implementation of {@link EmbeddingStore} using AstraDB.
 * <p>
 * Create it with {@link #builder()}:
 * <pre>{@code
 * AstraDbEmbeddingStore embeddingStore = AstraDbEmbeddingStore.builder()
 *         .astraDBCollection(astraDBCollection)
 *         .build();
 * }</pre>
 *
 * @see EmbeddingStore
 */
public class AstraDbEmbeddingStore implements EmbeddingStore<TextSegment> {

    /**
     * Saving the text chunk as an attribut.
     */
    public static final String KEY_ATTRIBUTES_BLOB = "body_blob";

    /**
     * Metadata used for similarity.
     */
    public static final String KEY_SIMILARITY = "$similarity";

    private static final int DEFAULT_ITEMS_PER_CHUNK = 20;

    private static final int DEFAULT_CONCURRENT_THREADS = 8;

    /**
     * Client to work with an Astra Collection
     */
    private final AstraDBCollection astraDBCollection;

    /**
     * Bulk loading are processed in chunks, size of 1 chunk in between 1 and 20
     */
    private final int itemsPerChunk;

    /**
     * Bulk loading is distributed,the is the number threads
     */
    private final int concurrentThreads;

    /**
     * Initialization of the store with an EXISTING collection.
     *
     * @param client astra db collection client
     */
    public AstraDbEmbeddingStore(@NonNull AstraDBCollection client) {
        this(client, DEFAULT_ITEMS_PER_CHUNK, DEFAULT_CONCURRENT_THREADS);
    }

    /**
     * Initialization of the store with an EXISTING collection.
     *
     * @param client        astra db collection client
     * @param itemsPerChunk size of 1 chunk in between 1 and 20
     */
    public AstraDbEmbeddingStore(@NonNull AstraDBCollection client, int itemsPerChunk, int concurrentThreads) {
        Objects.requireNonNull(client, "'client' must not be null");
        if (itemsPerChunk > 20 || itemsPerChunk < 1) {
            throw new IllegalArgumentException("'itemsPerChunk' should be in between 1 and 20");
        }
        if (concurrentThreads < 1) {
            throw new IllegalArgumentException("'concurrentThreads' should be at least 1");
        }
        this.astraDBCollection = client;
        this.itemsPerChunk = itemsPerChunk;
        this.concurrentThreads = concurrentThreads;
    }

    private AstraDbEmbeddingStore(Builder builder) {
        this(
                ensureNotNull(builder.astraDBCollection, "astraDBCollection"),
                getOrDefault(builder.itemsPerChunk, DEFAULT_ITEMS_PER_CHUNK),
                getOrDefault(builder.concurrentThreads, DEFAULT_CONCURRENT_THREADS));
    }

    /**
     * Creates a builder for an {@link AstraDbEmbeddingStore}.
     * {@link Builder#astraDBCollection(AstraDBCollection)} is required.
     *
     * @return a new builder
     */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * Delete all records from the table.
     */
    public void clear() {
        astraDBCollection.deleteAll();
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public String add(Embedding embedding) {
        return add(embedding, null);
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public String add(Embedding embedding, TextSegment textSegment) {
        return astraDBCollection
                .insertOne(mapRecord(randomUUID(), embedding, textSegment))
                .getDocument().getId();
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public void add(String id, Embedding embedding) {
        astraDBCollection.upsertOne(new JsonDocument().id(id).vector(embedding.vector()));
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public List<String> addAll(List<Embedding> embeddings) {
        if (embeddings == null) return null;

        // Map as a JsonDocument list.
        List<JsonDocument> recordList = embeddings
                .stream()
                .map(e -> mapRecord(randomUUID(), e, null))
                .collect(Collectors.toList());

        // No upsert needed as ids will be generated.
        return astraDBCollection
                .insertManyChunkedJsonDocuments(recordList, itemsPerChunk, concurrentThreads)
                .stream()
                .map(JsonDocumentMutationResult::getDocument)
                .map(Document::getId)
                .collect(Collectors.toList());
    }

    @Override
    public void addAll(List<String> ids, List<Embedding> embeddingList, List<TextSegment> textSegmentList) {
        if (embeddingList == null || textSegmentList == null || embeddingList.size() != textSegmentList.size()) {
            throw new IllegalArgumentException("embeddingList and textSegmentList must not be null and have the same size");
        }

        // Map as JsonDocument list
        List<JsonDocument> recordList = new ArrayList<>();
        for (int i = 0; i < embeddingList.size(); i++) {
            recordList.add(mapRecord(ids.get(i), embeddingList.get(i), textSegmentList.get(i)));
        }

        // No upsert needed (ids will be generated)
        astraDBCollection
                .insertManyChunkedJsonDocuments(recordList, itemsPerChunk, concurrentThreads);
    }

    @Override
    public EmbeddingSearchResult<TextSegment> search(EmbeddingSearchRequest request) {
        if (request.filter() != null) {
            throw new UnsupportedOperationException("EmbeddingSearchRequest.Filter is not supported yet.");
        }

        List<EmbeddingMatch<TextSegment>> matches =
                findRelevant(request.queryEmbedding(), request.maxResults(), request.minScore());
        return new EmbeddingSearchResult<>(matches);
    }

    public List<EmbeddingMatch<TextSegment>> findRelevant(Embedding referenceEmbedding, int maxResults, double minScore) {
        return findRelevant(referenceEmbedding, (Filter) null, maxResults, minScore);
    }

    /**
     * Semantic search with metadata filtering.
     *
     * @param referenceEmbedding vector
     * @param metaDatafilter     fileter for metadata
     * @param maxResults         limit
     * @param minScore           threshold
     * @return records
     */
    public List<EmbeddingMatch<TextSegment>> findRelevant(Embedding referenceEmbedding, Filter metaDatafilter, int maxResults, double minScore) {
        return astraDBCollection.findVector(referenceEmbedding.vector(), metaDatafilter, maxResults)
                .filter(r -> r.getSimilarity() >= minScore)
                .map(this::mapJsonResult)
                .collect(Collectors.toList());
    }

    /**
     * Mapping the output of the query to a {@link EmbeddingMatch}..
     *
     * @param jsonRes returned object as Json
     * @return embedding match as expected by langchain4j
     */
    private EmbeddingMatch<TextSegment> mapJsonResult(JsonDocumentResult jsonRes) {
        Double score = (double) jsonRes.getSimilarity();
        String embeddingId = jsonRes.getId();
        Embedding embedding = Embedding.from(jsonRes.getVector());
        TextSegment embedded = null;
        Map<String, Object> properties = jsonRes.getData();
        if (properties != null) {
            Object body = properties.get(KEY_ATTRIBUTES_BLOB);
            if (body != null) {
                Metadata metadata = new Metadata(properties.entrySet().stream()
                        .collect(Collectors.toMap(Map.Entry::getKey,
                                entry -> entry.getValue() == null ? "" : entry.getValue().toString()
                        )));
                metadata.remove(KEY_ATTRIBUTES_BLOB);
                metadata.remove(KEY_SIMILARITY);
                embedded = new TextSegment(body.toString(), metadata);
            }
        }
        return new EmbeddingMatch<TextSegment>(score, embeddingId, embedding, embedded);
    }

    /**
     * Map from LangChain4j record to AstraDB record.
     *
     * @param embedding   embedding (vector)
     * @param textSegment text segment (text to encode)
     * @return a json document
     */
    private JsonDocument mapRecord(String id, Embedding embedding, TextSegment textSegment) {
        JsonDocument record = new JsonDocument().id(id).vector(embedding.vector());
        if (textSegment != null) {
            record.put(KEY_ATTRIBUTES_BLOB, textSegment.text());
            toStringValueMap(textSegment.metadata().toMap()).forEach(record::put);
        }
        return record;
    }

    public AstraDBCollection astraDBCollection() {
        return this.astraDBCollection;
    }

    public int itemsPerChunk() {
        return this.itemsPerChunk;
    }

    public int concurrentThreads() {
        return this.concurrentThreads;
    }

    /**
     * Builder for {@link AstraDbEmbeddingStore}. Create it with {@link AstraDbEmbeddingStore#builder()}.
     * Only {@link #astraDBCollection(AstraDBCollection)} is required; every other value has a default.
     */
    public static class Builder {

        private AstraDBCollection astraDBCollection;
        private Integer itemsPerChunk;
        private Integer concurrentThreads;

        /**
         * Sets the client of the Astra DB collection that stores the embeddings. The collection must already exist.
         * Required.
         *
         * @param astraDBCollection the collection client
         * @return this builder
         */
        public Builder astraDBCollection(AstraDBCollection astraDBCollection) {
            this.astraDBCollection = astraDBCollection;
            return this;
        }

        /**
         * Sets how many embeddings are sent in one request when several are added at once.
         * Must be between 1 and 20. Default: 20.
         *
         * @param itemsPerChunk the number of embeddings per request, or {@code null} for the default
         * @return this builder
         */
        public Builder itemsPerChunk(@Nullable Integer itemsPerChunk) {
            this.itemsPerChunk = itemsPerChunk;
            return this;
        }

        /**
         * Sets how many threads send these requests in parallel when several embeddings are added at once.
         * Must be at least 1. Default: 8.
         *
         * @param concurrentThreads the number of threads, or {@code null} for the default
         * @return this builder
         */
        public Builder concurrentThreads(@Nullable Integer concurrentThreads) {
            this.concurrentThreads = concurrentThreads;
            return this;
        }

        /**
         * Creates the embedding store.
         *
         * @return the embedding store
         * @throws IllegalArgumentException if the collection is missing, if {@code itemsPerChunk} is not between
         *                                  1 and 20, or if {@code concurrentThreads} is less than 1
         */
        public AstraDbEmbeddingStore build() {
            return new AstraDbEmbeddingStore(this);
        }
    }
}
