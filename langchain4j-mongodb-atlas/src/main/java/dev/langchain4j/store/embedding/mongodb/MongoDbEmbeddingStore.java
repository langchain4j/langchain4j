package dev.langchain4j.store.embedding.mongodb;

import static com.mongodb.client.model.Aggregates.*;
import static com.mongodb.client.model.Projections.*;
import static com.mongodb.client.model.search.SearchPath.fieldPath;
import static com.mongodb.client.model.search.VectorSearchOptions.approximateVectorSearchOptions;
import static dev.langchain4j.internal.Utils.*;
import static dev.langchain4j.internal.Utils.isNullOrEmpty;
import static dev.langchain4j.internal.ValidationUtils.*;
import static dev.langchain4j.store.embedding.mongodb.IndexMapping.defaultIndexMapping;
import static dev.langchain4j.store.embedding.mongodb.MappingUtils.*;
import static dev.langchain4j.store.embedding.mongodb.MappingUtils.fromIndexMapping;
import static dev.langchain4j.store.embedding.mongodb.MappingUtils.toMongoDbDocument;
import static dev.langchain4j.store.embedding.mongodb.MongoDbMetadataFilterMapper.map;
import static dev.langchain4j.store.embedding.mongodb.MongoDbMetadataFilterMapper.mapVectorSearchFilter;
import static java.util.Collections.singletonList;
import static java.util.stream.Collectors.toList;
import static org.bson.codecs.configuration.CodecRegistries.fromProviders;
import static org.bson.codecs.configuration.CodecRegistries.fromRegistries;

import com.mongodb.MongoClientSettings;
import com.mongodb.MongoCommandException;
import com.mongodb.MongoDriverInformation;
import com.mongodb.client.AggregateIterable;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.CreateCollectionOptions;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.SearchIndexModel;
import com.mongodb.client.model.SearchIndexType;
import com.mongodb.client.model.search.VectorSearchOptions;
import com.mongodb.client.result.InsertManyResult;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.store.embedding.EmbeddingMatch;
import dev.langchain4j.store.embedding.EmbeddingSearchRequest;
import dev.langchain4j.store.embedding.EmbeddingSearchResult;
import dev.langchain4j.store.embedding.EmbeddingStore;
import dev.langchain4j.store.embedding.filter.Filter;
import dev.langchain4j.store.embedding.filter.comparison.ContainsString;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.StreamSupport;
import org.bson.Document;
import org.bson.codecs.configuration.CodecRegistry;
import org.bson.codecs.pojo.PojoCodecProvider;
import org.bson.conversions.Bson;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Represents a <a href="https://www.mongodb.com/">MongoDB</a> indexed collection as an embedding store.
 * <p>
 * More <a href="https://www.mongodb.com/docs/atlas/atlas-vector-search/vector-search-overview/">info</a>
 * on using MongoDb vector search.
 * <p>
 * <a href="https://www.mongodb.com/developer/products/atlas/semantic-search-mongodb-atlas-vector-search/">tutorial</a>
 * how to use vector search with MongoDB Atlas (great starting point).
 * <p>
 * To deploy a local instance of Atlas, see
 * <a href="https://www.mongodb.com/docs/atlas/cli/current/atlas-cli-deploy-local/">this guide</a>.
 * <p>
 * If you are using a free tier, {@code #createIndex = true} might not be supported,
 * so you will need to create an index manually.
 * In your Atlas web console go to: DEPLOYMENT -&gt; Database -&gt; {your cluster} -&gt; Atlas Search tab
 * -&gt; Create Index Search -&gt; "JSON Editor" under "Atlas Vector Search" (not "Atlas Search") -&gt; Next
 * -&gt; Select your database in the left pane -&gt; Insert the following JSON into the right pane
 * (set "numDimensions" and additional metadata fields to desired values)
 * <pre>
 * {
 *   "fields" : [ {
 *     "type" : "vector",
 *     "path" : "embedding",
 *     "numDimensions" : 384,
 *     "similarity" : "cosine"
 *   }, {
 *     "type" : "filter",
 *     "path" : "metadata.test-key"
 *   } ]
 * }
 * </pre>
 * -&gt; Next -&gt; Create Search Index
 * <p>
 * The {@link Filter} of an {@link EmbeddingSearchRequest} is applied inside the vector search
 * (as a <a href="https://www.mongodb.com/docs/atlas/atlas-vector-search/vector-search-stage/#atlas-vector-search-pre-filter">pre-filter</a>),
 * so the approximate vector search returns up to {@code maxResults} documents, all of them matching the filter
 * (and {@link EmbeddingSearchRequest#minScore()}).
 * Every metadata key used in a filter must be indexed as a {@code filter} field of the vector search index,
 * otherwise the search fails: list it in {@link IndexMapping#getMetadataFieldNames()} when this store creates the index,
 * or add it to an existing index in Atlas.
 * {@link ContainsString} is not supported in search filters.
 */
public class MongoDbEmbeddingStore implements EmbeddingStore<TextSegment> {

    /**
     * Reflective reference to MongoClient.appendMetadata method (available since driver version 5.6.0).
     */
    private static Method APPEND_METADATA;

    static {
        try {
            APPEND_METADATA = MongoClient.class.getMethod("appendMetadata", MongoDriverInformation.class);
        } catch (NoSuchMethodException e) {
            // Method doesn't exist (older driver version)
        }
    }

    private static final int SECONDS_TO_WAIT_FOR_INDEX = 20;

    private static final Logger log = LoggerFactory.getLogger(MongoDbEmbeddingStore.class);

    private final MongoCollection<MongoDbDocument> collection;

    private final String indexName;
    private final long maxResultRatio;
    private final Bson globalPrefilter;

    public MongoDbEmbeddingStore(
            MongoClient mongoClient,
            String databaseName,
            String collectionName,
            String indexName,
            Long maxResultRatio,
            CreateCollectionOptions createCollectionOptions,
            Bson filter,
            IndexMapping indexMapping,
            Boolean createIndex) {
        mongoClient = ensureNotNull(mongoClient, "mongoClient");
        databaseName = ensureNotNull(databaseName, "databaseName");
        collectionName = ensureNotNull(collectionName, "collectionName");
        createIndex = getOrDefault(createIndex, false);
        this.indexName = ensureNotNull(indexName, "indexName");
        this.maxResultRatio = getOrDefault(maxResultRatio, 10L);

        CodecRegistry pojoCodecRegistry = fromProviders(PojoCodecProvider.builder()
                .register(MongoDbDocument.class, MongoDbMatchedDocument.class)
                .build());
        CodecRegistry codecRegistry = fromRegistries(MongoClientSettings.getDefaultCodecRegistry(), pojoCodecRegistry);
        appendMongoClientMetadata(mongoClient);

        // create collection if not exist
        MongoDatabase database = mongoClient.getDatabase(databaseName);
        if (!isCollectionExist(database, collectionName)) {
            createCollection(
                    database, collectionName, getOrDefault(createCollectionOptions, new CreateCollectionOptions()));
        }

        this.collection =
                database.getCollection(collectionName, MongoDbDocument.class).withCodecRegistry(codecRegistry);
        this.globalPrefilter = filter;

        if (!indexExists(this.indexName)) {
            if (createIndex) {
                createIndex(this.indexName, getOrDefault(indexMapping, defaultIndexMapping()));
            } else {
                throw new RuntimeException(String.format(
                        "Search Index '%s' not found and must be created via createIndex(true), or manually as a vector search index (not a regular index), via the createSearchIndexes command",
                        this.indexName));
            }
        }
    }

    public static Builder builder() {
        return new Builder();
    }

    public static class Builder {

        private MongoClient mongoClient;
        private String databaseName;
        private String collectionName;
        private String indexName;
        private Long maxResultRatio;
        private CreateCollectionOptions createCollectionOptions;
        private Bson filter;
        private IndexMapping indexMapping;
        /**
         * Whether MongoDB Atlas is deployed in cloud
         *
         * <p>if true, you need to create index in <a href="https://cloud.mongodb.com/">MongoDB Atlas</a></p>
         * <p>if false, {@link MongoDbEmbeddingStore} will create collection and index automatically</p>
         */
        private Boolean createIndex;

        /**
         * Sets the {@link MongoClient} used to connect to MongoDB. Please close the client to release
         * resources after usage.
         *
         * @param mongoClient the Mongo client
         * @return {@code this}
         */
        public Builder fromClient(MongoClient mongoClient) {
            this.mongoClient = mongoClient;
            return this;
        }

        /**
         * Sets the MongoDB database name.
         *
         * @param databaseName the database name
         * @return {@code this}
         */
        public Builder databaseName(String databaseName) {
            this.databaseName = databaseName;
            return this;
        }

        /**
         * Sets the MongoDB collection name used to store embeddings.
         *
         * @param collectionName the collection name
         * @return {@code this}
         */
        public Builder collectionName(String collectionName) {
            this.collectionName = collectionName;
            return this;
        }

        /**
         * Sets the name of the Atlas Vector Search index used for similarity search.
         *
         * @param indexName the search index name
         * @return {@code this}
         */
        public Builder indexName(String indexName) {
            this.indexName = indexName;
            return this;
        }

        /**
         * Sets the multiplier applied to the requested result count to determine the number of
         * candidates considered during vector search. Defaults to {@code 10}.
         *
         * @param maxResultRatio the result candidate multiplier
         * @return {@code this}
         */
        public Builder maxResultRatio(Long maxResultRatio) {
            this.maxResultRatio = maxResultRatio;
            return this;
        }

        /**
         * Sets the {@link CreateCollectionOptions} used when the collection does not yet exist and must be created.
         *
         * @param createCollectionOptions the collection creation options
         * @return {@code this}
         */
        public Builder createCollectionOptions(CreateCollectionOptions createCollectionOptions) {
            this.createCollectionOptions = createCollectionOptions;
            return this;
        }

        /**
         * Sets a filter that is applied to every search of this store, inside the vector search
         * (as a pre-filter). When an {@link EmbeddingSearchRequest} has a {@link Filter} too,
         * the results match both filters.
         * Every field used in this filter must be indexed as a {@code filter} field of the vector search index
         * (see {@link IndexMapping#getMetadataFieldNames()}). Metadata keys are stored under {@code metadata.}.
         *
         * <p>For example:</p>
         *
         * <ul>
         *     <li>AND filter: Filters.and(Filters.in("metadata.type", asList("TXT", "md")), Filters.eq("metadata.test-key", "test-value"))</li>
         *     <li>OR filter: Filters.or(Filters.in("metadata.type", asList("TXT", "md")), Filters.eq("metadata.test-key", "test-value"))</li>
         * </ul>
         *
         * @param filter document query filter
         * @return builder
         */
        public Builder filter(Bson filter) {
            this.filter = filter;
            return this;
        }

        /**
         * Sets the fields of the vector search index that is created when {@link Builder#createIndex} is true
         * and the index does not exist yet. It is not used otherwise.
         *
         * <p>Every metadata key used in a search {@link Filter} must be listed in
         * {@link IndexMapping#getMetadataFieldNames()}, so that it is indexed as a {@code filter} field.
         * An existing index is not changed: add the missing {@code filter} fields to it in Atlas,
         * or drop it so that it is created again.</p>
         *
         * @param indexMapping MongoDB search index fields mapping
         * @return builder
         */
        public Builder indexMapping(IndexMapping indexMapping) {
            this.indexMapping = indexMapping;
            return this;
        }

        /**
         * Set whether in production mode, production mode will not create index automatically
         *
         * <p>default value is false</p>
         *
         * @param createIndex whether in production mode
         * @return builder
         */
        public Builder createIndex(Boolean createIndex) {
            this.createIndex = createIndex;
            return this;
        }

        public MongoDbEmbeddingStore build() {
            return new MongoDbEmbeddingStore(
                    mongoClient,
                    databaseName,
                    collectionName,
                    indexName,
                    maxResultRatio,
                    createCollectionOptions,
                    filter,
                    indexMapping,
                    createIndex);
        }
    }

    @Override
    public String add(Embedding embedding) {
        String id = randomUUID();
        add(id, embedding);
        return id;
    }

    @Override
    public void add(String id, Embedding embedding) {
        addInternal(id, embedding, null);
    }

    @Override
    public String add(Embedding embedding, TextSegment textSegment) {
        String id = randomUUID();
        addInternal(id, embedding, textSegment);
        return id;
    }

    @Override
    public List<String> addAll(List<Embedding> embeddings) {
        List<String> ids = embeddings.stream().map(ignored -> randomUUID()).collect(toList());
        addAll(ids, embeddings, null);
        return ids;
    }

    @Override
    public void removeAll() {
        collection.deleteMany(Filters.empty());
    }

    @Override
    public void removeAll(Collection<String> ids) {
        if (isNullOrEmpty(ids)) {
            return;
        }
        collection.deleteMany(Filters.in("_id", ids));
    }

    @Override
    public void removeAll(Filter filter) {
        ensureNotNull(filter, "filter");
        collection.deleteMany(map(filter));
    }

    @Override
    public EmbeddingSearchResult<TextSegment> search(EmbeddingSearchRequest request) {
        List<Double> queryVector = request.queryEmbedding().vectorAsList().stream()
                .map(Float::doubleValue)
                .collect(toList());
        long numCandidates = request.maxResults() * maxResultRatio;

        Bson preFilter = this.globalPrefilter;
        if (request.filter() != null) {
            Bson requestFilter = mapVectorSearchFilter(request.filter());
            preFilter = preFilter == null ? requestFilter : Filters.and(preFilter, requestFilter);
        }

        VectorSearchOptions vectorSearchOptions = preFilter == null
                ? approximateVectorSearchOptions(numCandidates)
                : approximateVectorSearchOptions(numCandidates).filter(preFilter);

        ArrayList<Bson> pipeline = new ArrayList<>();
        pipeline.add(vectorSearch(
                fieldPath("embedding"), queryVector, indexName, request.maxResults(), vectorSearchOptions));
        if (preFilter != null) {
            // the vector search index is updated asynchronously, so the returned documents are checked again
            pipeline.add(match(preFilter));
        }
        pipeline.add(project(fields(metaVectorSearchScore("score"), include("embedding", "metadata", "text"))));
        if (request.minScore() > 0) {
            pipeline.add(match(Filters.gte("score", request.minScore())));
        }

        try {
            AggregateIterable<MongoDbMatchedDocument> results =
                    collection.aggregate(pipeline, MongoDbMatchedDocument.class);
            List<EmbeddingMatch<TextSegment>> result = StreamSupport.stream(results.spliterator(), false)
                    .map(MappingUtils::toEmbeddingMatch)
                    .collect(toList());
            return new EmbeddingSearchResult<>(result);
        } catch (MongoCommandException e) {
            log.error("Error in MongoDBEmbeddingStore.search", e);
            throw new RuntimeException(e);
        }
    }

    private void addInternal(String id, Embedding embedding, TextSegment embedded) {
        addAll(singletonList(id), singletonList(embedding), embedded == null ? null : singletonList(embedded));
    }

    @Override
    public void addAll(List<String> ids, List<Embedding> embeddings, List<TextSegment> embedded) {
        ensureConsistentSizes(ids, embeddings, embedded);
        if (isNullOrEmpty(embeddings)) {
            return;
        }

        List<MongoDbDocument> documents = new ArrayList<>(ids.size());
        for (int i = 0; i < ids.size(); i++) {
            String id = ids.get(i);
            MongoDbDocument document =
                    toMongoDbDocument(id, embeddings.get(i), embedded == null ? null : embedded.get(i));
            documents.add(document);
        }

        InsertManyResult result = collection.insertMany(documents);
        if (!result.wasAcknowledged()) {
            String errMsg = String.format("[MongoDbEmbeddingStore] Add document failed, Document=%s", documents);
            log.error(errMsg);
            throw new RuntimeException(errMsg);
        }
    }

    private boolean isCollectionExist(MongoDatabase database, String collectionName) {
        return StreamSupport.stream(database.listCollectionNames().spliterator(), false)
                .anyMatch(collectionName::equals);
    }

    private void createCollection(
            MongoDatabase database, String collectionName, CreateCollectionOptions createCollectionOptions) {
        database.createCollection(collectionName, createCollectionOptions);
    }

    private boolean indexExists(String indexName) {
        Document indexRecord = indexRecord(collection, indexName);
        return indexRecord != null && !indexRecord.getString("status").equals("DOES_NOT_EXIST");
    }

    private static Document indexRecord(MongoCollection<MongoDbDocument> collection, String indexName) {
        return StreamSupport.stream(collection.listSearchIndexes().spliterator(), false)
                .filter(index -> indexName.equals(index.getString("name")))
                .findAny()
                .orElse(null);
    }

    private void createIndex(String indexName, IndexMapping indexMapping) {
        collection.createSearchIndexes(List.of(
                new SearchIndexModel(indexName, fromIndexMapping(indexMapping), SearchIndexType.vectorSearch())));

        waitForIndex(collection, indexName);
    }

    static void waitForIndex(MongoCollection<MongoDbDocument> collection, String indexName) {
        long startTime = System.nanoTime();
        long timeoutNanos = TimeUnit.SECONDS.toNanos(SECONDS_TO_WAIT_FOR_INDEX);
        while (System.nanoTime() - startTime < timeoutNanos) {
            Document indexRecord = indexRecord(collection, indexName);
            if (indexRecord != null) {
                if ("FAILED".equals(indexRecord.getString("status"))) {
                    throw new RuntimeException("Search index has failed status.");
                }
                if (indexRecord.getBoolean("queryable")) {
                    return;
                }
            }
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new RuntimeException(e);
            }
        }
        log.warn(
                "Index {} was not created or did not exit INITIAL_SYNC within {} seconds",
                indexName,
                SECONDS_TO_WAIT_FOR_INDEX);
    }

    private static void appendMongoClientMetadata(final MongoClient mongoClient) {
        // append metadata to mongo client
        // in case when driver version is lower than 5.6.0, appendMetadata method does not exist
        if (APPEND_METADATA != null) {
            try {
                APPEND_METADATA.invoke(
                        mongoClient,
                        MongoDriverInformation.builder()
                                .driverName("langchain4j-mongodb")
                                .build());
            } catch (IllegalAccessException | InvocationTargetException e) {
                // ignore exception, failed to append metadata should not block normal usage
                log.warn("langchain4j-mongodb metadata could not be added to MongoClient");
            }
        }
    }
}
