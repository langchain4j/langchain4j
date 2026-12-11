package dev.langchain4j.store.embedding.azure.search;

import static dev.langchain4j.internal.Utils.*;
import static dev.langchain4j.internal.Utils.isNullOrEmpty;
import static dev.langchain4j.internal.ValidationUtils.*;
import static java.util.Collections.singletonList;
import static java.util.stream.Collectors.toList;

import com.azure.core.credential.AzureKeyCredential;
import com.azure.core.credential.TokenCredential;
import com.azure.core.http.HttpClient;
import com.azure.search.documents.SearchClient;
import com.azure.search.documents.SearchClientBuilder;
import com.azure.search.documents.indexes.SearchIndexClient;
import com.azure.search.documents.indexes.SearchIndexClientBuilder;
import com.azure.search.documents.indexes.models.*;
import com.azure.search.documents.models.*;
import dev.langchain4j.data.document.Metadata;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.rag.content.retriever.azure.search.AzureAiSearchFilterMapper;
import dev.langchain4j.rag.content.retriever.azure.search.AzureAiSearchQueryType;
import dev.langchain4j.rag.content.retriever.azure.search.DefaultAzureAiSearchFilterMapper;
import dev.langchain4j.store.embedding.*;
import dev.langchain4j.store.embedding.filter.Filter;
import java.util.*;
import java.util.stream.Collectors;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public abstract class AbstractAzureAiSearchEmbeddingStore implements EmbeddingStore<TextSegment> {

    private static final Logger log = LoggerFactory.getLogger(AbstractAzureAiSearchEmbeddingStore.class);

    public static final String DEFAULT_INDEX_NAME = "vectorsearch";

    static final String DEFAULT_FIELD_ID = "id";

    protected static final String DEFAULT_FIELD_CONTENT = "content";

    protected final String DEFAULT_FIELD_CONTENT_VECTOR = "content_vector";

    protected static final String DEFAULT_FIELD_METADATA = "metadata";

    protected static final String DEFAULT_FIELD_METADATA_SOURCE = "source";

    protected static final String DEFAULT_FIELD_METADATA_ATTRS = "attributes";

    protected static final String SEMANTIC_SEARCH_CONFIG_NAME = "semantic-search-config";

    protected static final String VECTOR_ALGORITHM_NAME = "vector-search-algorithm";

    protected static final String VECTOR_SEARCH_PROFILE_NAME = "vector-search-profile";

    private boolean createOrUpdateIndex;

    private SearchIndexClient searchIndexClient;

    protected SearchClient searchClient;

    private String indexName;

    protected AzureAiSearchFilterMapper filterMapper;

    protected List<String> metadataFieldNames = List.of();

    protected HttpClient httpClient;

    private boolean defaultIndex;

    protected void initialize(
            String endpoint,
            AzureKeyCredential keyCredential,
            TokenCredential tokenCredential,
            boolean createOrUpdateIndex,
            int dimensions,
            SearchIndex index,
            String indexName,
            AzureAiSearchFilterMapper filterMapper) {
        initialize(
                endpoint,
                keyCredential,
                tokenCredential,
                createOrUpdateIndex,
                dimensions,
                index,
                indexName,
                filterMapper,
                null);
    }

    protected void initialize(
            String endpoint,
            AzureKeyCredential keyCredential,
            TokenCredential tokenCredential,
            boolean createOrUpdateIndex,
            int dimensions,
            SearchIndex index,
            String indexName,
            AzureAiSearchFilterMapper filterMapper,
            HttpClient httpClient) {
        ensureNotNull(endpoint, "endpoint");

        if (filterMapper == null) {
            this.filterMapper = new DefaultAzureAiSearchFilterMapper();
        } else {
            this.filterMapper = filterMapper;
        }
        this.defaultIndex = index == null;
        if (index != null && isNotNullOrBlank(indexName)) {
            // if an index is provided, it has its own name already configured
            // if the indexName is provided, it will be used when creating the default index
            throw new IllegalArgumentException("index and indexName cannot be both defined");
        }
        if (index != null) {
            this.indexName = index.getName();
        } else {
            this.indexName = getOrDefault(indexName, DEFAULT_INDEX_NAME);
        }
        this.createOrUpdateIndex = createOrUpdateIndex;
        this.httpClient = httpClient;
        if (createOrUpdateIndex) {
            SearchIndexClientBuilder indexClientBuilder = new SearchIndexClientBuilder().endpoint(endpoint);
            if (keyCredential != null) {
                indexClientBuilder.credential(keyCredential);
            } else {
                indexClientBuilder.credential(tokenCredential);
            }
            if (httpClient != null) {
                indexClientBuilder.httpClient(httpClient);
            }
            searchIndexClient = indexClientBuilder.buildClient();
        }

        SearchClientBuilder searchClientBuilder =
                new SearchClientBuilder().endpoint(endpoint).indexName(this.indexName);
        if (keyCredential != null) {
            searchClientBuilder.credential(keyCredential);
        } else {
            searchClientBuilder.credential(tokenCredential);
        }
        if (httpClient != null) {
            searchClientBuilder.httpClient(httpClient);
        }
        searchClient = searchClientBuilder.buildClient();

        if (createOrUpdateIndex) {
            if (index == null) {
                createOrUpdateIndex(dimensions);
            } else {
                createOrUpdateIndex(index);
            }
        }
    }

    /**
     * Creates or updates the index using a ready-made index.
     *
     * @param dimensions The number of dimensions of the embeddings.
     */
    public void createOrUpdateIndex(int dimensions) {
        if (!createOrUpdateIndex) {
            throw new IllegalArgumentException(
                    "createOrUpdateIndex is false, so the index cannot be created or updated");
        }
        if (dimensions == 0) {
            log.info("Dimensions is 0, so the index will only be created for full text search");
        }

        List<SearchField> fields = new ArrayList<>();
        fields.add(new SearchField(DEFAULT_FIELD_ID, SearchFieldDataType.STRING)
                .setKey(true)
                .setFilterable(true));
        fields.add(new SearchField(DEFAULT_FIELD_CONTENT, SearchFieldDataType.STRING)
                .setSearchable(true)
                .setFilterable(true));

        if (dimensions > 0) {
            fields.add(new SearchField(
                            DEFAULT_FIELD_CONTENT_VECTOR, SearchFieldDataType.collection(SearchFieldDataType.SINGLE))
                    .setSearchable(true)
                    .setVectorSearchDimensions(dimensions)
                    .setVectorSearchProfileName(VECTOR_SEARCH_PROFILE_NAME));
        }

        fields.add((new SearchField(DEFAULT_FIELD_METADATA, SearchFieldDataType.COMPLEX))
                .setFields(Arrays.asList(
                        new SearchField(DEFAULT_FIELD_METADATA_SOURCE, SearchFieldDataType.STRING).setFilterable(true),
                        (new SearchField(
                                        DEFAULT_FIELD_METADATA_ATTRS,
                                        SearchFieldDataType.collection(SearchFieldDataType.COMPLEX)))
                                .setFields(Arrays.asList(
                                        new SearchField("key", SearchFieldDataType.STRING).setFilterable(true),
                                        new SearchField("value", SearchFieldDataType.STRING).setFilterable(true))))));

        SearchIndex index = null;
        if (dimensions > 0) {
            VectorSearch vectorSearch = new VectorSearch()
                    .setAlgorithms(Collections.singletonList(new HnswAlgorithmConfiguration(VECTOR_ALGORITHM_NAME)
                            .setParameters(new HnswParameters()
                                    .setMetric(VectorSearchAlgorithmMetric.COSINE)
                                    .setM(4)
                                    .setEfSearch(500)
                                    .setEfConstruction(400))))
                    .setProfiles(Collections.singletonList(
                            new VectorSearchProfile(VECTOR_SEARCH_PROFILE_NAME, VECTOR_ALGORITHM_NAME)));

            SemanticSearch semanticSearch = new SemanticSearch()
                    .setDefaultConfigurationName(SEMANTIC_SEARCH_CONFIG_NAME)
                    .setConfigurations(singletonList(new SemanticConfiguration(
                            SEMANTIC_SEARCH_CONFIG_NAME,
                            new SemanticPrioritizedFields()
                                    .setContentFields(new SemanticField(DEFAULT_FIELD_CONTENT))
                                    .setKeywordsFields(new SemanticField(DEFAULT_FIELD_CONTENT)))));

            index = new SearchIndex(this.indexName, fields)
                    .setVectorSearch(vectorSearch)
                    .setSemanticSearch(semanticSearch);
        } else {
            index = new SearchIndex(this.indexName, fields);
        }

        searchIndexClient.createOrUpdateIndex(index);
    }

    /**
     * Creates or updates the index, with full control on its configuration.
     *
     * @param index The index to be created or updated.
     */
    void createOrUpdateIndex(SearchIndex index) {
        if (!createOrUpdateIndex) {
            throw new IllegalArgumentException(
                    "createOrUpdateIndex is false, so the index cannot be created or updated");
        }
        searchIndexClient.createOrUpdateIndex(index);
    }

    public void deleteIndex() {
        if (!createOrUpdateIndex) {
            throw new IllegalArgumentException("createOrUpdateIndex is false, so the index cannot be deleted");
        }
        searchIndexClient.deleteIndex(this.indexName);
    }

    /**
     * Add an embedding to the store.
     */
    @Override
    public String add(Embedding embedding) {
        String id = randomUUID();
        addInternal(id, embedding, null);
        return id;
    }

    /**
     * Add an embedding to the store.
     */
    @Override
    public void add(String id, Embedding embedding) {
        addInternal(id, embedding, null);
    }

    /**
     * Add an embedding and the related content to the store.
     */
    @Override
    public String add(Embedding embedding, TextSegment textSegment) {
        String id = randomUUID();
        addInternal(id, embedding, textSegment);
        return id;
    }

    /**
     * Add a list of embeddings to the store.
     */
    @Override
    public List<String> addAll(List<Embedding> embeddings) {
        List<String> ids = embeddings.stream().map(ignored -> randomUUID()).collect(toList());
        addAll(ids, embeddings, null);
        return ids;
    }

    @Override
    public void remove(String id) {
        ensureNotBlank(id, "id");
        this.removeAll(singletonList(id));
    }

    @Override
    public void removeAll(Collection<String> ids) {
        if (isNullOrEmpty(ids)) {
            return;
        }
        List<IndexAction> actions = new ArrayList<>();
        for (String id : ids) {
            ensureNotBlank(id, "id");
            Map<String, Object> document = new HashMap<>();
            document.put(DEFAULT_FIELD_ID, id);
            actions.add(new IndexAction().setActionType(IndexActionType.DELETE).setAdditionalProperties(document));
        }
        searchClient.indexDocuments(new IndexDocumentsBatch(actions));
    }

    @Override
    public void removeAll() {
        SearchOptions searchOptions = new SearchOptions().setSearchText("*").setSelect(DEFAULT_FIELD_ID);
        SearchPagedIterable searchResults = searchClient.search(searchOptions);
        List<String> ids = searchResults.stream()
                .map(SearchResult::getAdditionalProperties)
                .map(doc -> (String) doc.get(DEFAULT_FIELD_ID))
                .collect(Collectors.toList());
        removeAll(ids);
    }

    @Override
    public void removeAll(Filter filter) {
        ensureNotNull(filter, "filter");
        NumberFilterRecheck recheck = numberFilterRecheck(filter);
        SearchOptions searchOptions = new SearchOptions()
                .setSearchText("*")
                .setSelect(
                        recheck == null
                                ? new String[] {DEFAULT_FIELD_ID}
                                : new String[] {DEFAULT_FIELD_ID, DEFAULT_FIELD_METADATA})
                .setFilter(filterMapper.map(filter));
        SearchPagedIterable searchResults = searchClient.search(searchOptions);
        List<String> ids = searchResults.stream()
                .map(SearchResult::getAdditionalProperties)
                .filter(doc -> recheck == null || recheck.matches(metadataFrom(doc.get(DEFAULT_FIELD_METADATA))))
                .map(doc -> (String) doc.get(DEFAULT_FIELD_ID))
                .collect(Collectors.toList());
        removeAll(ids);
    }

    @Override
    public EmbeddingSearchResult<TextSegment> search(EmbeddingSearchRequest request) {

        List<Float> vector = request.queryEmbedding().vectorAsList();
        VectorizedQuery vectorizedQuery = new VectorizedQuery(vector)
                .setFields(DEFAULT_FIELD_CONTENT_VECTOR)
                .setKNearestNeighbors(request.maxResults());

        SearchPagedIterable searchResults = searchClient.search(new SearchOptions()
                .setFilter(filterMapper.map(request.filter()))
                .setVectorQueries(vectorizedQuery));

        return new EmbeddingSearchResult<>(getEmbeddingMatches(
                searchResults, request.minScore(), AzureAiSearchQueryType.VECTOR, request.filter()));
    }

    /**
     * Converts the results of a search into embedding matches, in the order Azure AI Search returned them.
     * This method never checks the results against a filter.
     *
     * @deprecated Use {@link #getEmbeddingMatches(SearchPagedIterable, Double, AzureAiSearchQueryType, Filter)}.
     * It is called by this class and by {@code AzureAiSearchContentRetriever} for every search, and it calls this
     * method only when the results need no check against the filter. So an override of this method is not called
     * for a search whose filter compares numbers.
     */
    @Deprecated(since = "1.25.0")
    protected List<EmbeddingMatch<TextSegment>> getEmbeddingMatches(
            SearchPagedIterable searchResults, Double minScore, AzureAiSearchQueryType azureAiSearchQueryType) {
        return toEmbeddingMatches(searchResults, minScore, azureAiSearchQueryType, null);
    }

    /**
     * Converts the results of a search into embedding matches, in the order Azure AI Search returned them.
     * <p>
     * With the default index and the default filter mapper, all metadata values are stored as text, so Azure AI
     * Search compares numbers as text. When the filter compares numbers, each result is checked again against the
     * filter with the number semantics of {@link Filter#test(Object)}, and a result that does not satisfy it is
     * dropped. So fewer matches than requested can be returned.
     * In all other cases, this method calls
     * {@link #getEmbeddingMatches(SearchPagedIterable, Double, AzureAiSearchQueryType)}.
     *
     * @param searchResults          The results of the search.
     * @param minScore               The minimum relevance score of a returned match.
     * @param azureAiSearchQueryType The type of the query that was made.
     * @param filter                 The filter the search was made with; {@code null} means the search had no
     *                               filter.
     * @return The embedding matches.
     */
    @SuppressWarnings("deprecation")
    protected List<EmbeddingMatch<TextSegment>> getEmbeddingMatches(
            SearchPagedIterable searchResults,
            Double minScore,
            AzureAiSearchQueryType azureAiSearchQueryType,
            @Nullable Filter filter) {
        NumberFilterRecheck recheck = numberFilterRecheck(filter);
        if (recheck == null) {
            return getEmbeddingMatches(searchResults, minScore, azureAiSearchQueryType);
        }
        return toEmbeddingMatches(searchResults, minScore, azureAiSearchQueryType, recheck);
    }

    private List<EmbeddingMatch<TextSegment>> toEmbeddingMatches(
            SearchPagedIterable searchResults,
            Double minScore,
            AzureAiSearchQueryType azureAiSearchQueryType,
            @Nullable NumberFilterRecheck recheck) {
        List<EmbeddingMatch<TextSegment>> result = new ArrayList<>();
        for (SearchResult searchResult : searchResults) {
            Double score = fromAzureScoreToRelevanceScore(searchResult, azureAiSearchQueryType);
            if (score < minScore) {
                continue;
            }
            Map<String, Object> searchDocument = searchResult.getAdditionalProperties();
            if (recheck != null && !recheck.matches(metadataFrom(searchDocument.get(DEFAULT_FIELD_METADATA)))) {
                continue;
            }
            String embeddingId = (String) searchDocument.get(DEFAULT_FIELD_ID);
            List<Double> embeddingList = (List<Double>) searchDocument.get(DEFAULT_FIELD_CONTENT_VECTOR);
            Embedding embedding = null;
            if (embeddingList != null) {
                float[] embeddingArray = doublesListToFloatArray(embeddingList);
                embedding = Embedding.from(embeddingArray);
            }
            String embeddedContent = (String) searchDocument.get(DEFAULT_FIELD_CONTENT);
            EmbeddingMatch<TextSegment> embeddingMatch;
            if (isNotNullOrBlank(embeddedContent)) {
                Metadata langChainMetadata = metadataFrom(searchDocument, metadataFieldNames);
                TextSegment embedded = TextSegment.textSegment(embeddedContent, langChainMetadata);
                embeddingMatch = new EmbeddingMatch<>(score, embeddingId, embedding, embedded);
            } else {
                embeddingMatch = new EmbeddingMatch<>(score, embeddingId, embedding, null);
            }
            result.add(embeddingMatch);
        }
        return result;
    }

    private @Nullable NumberFilterRecheck numberFilterRecheck(@Nullable Filter filter) {
        boolean defaultFilterLayout = defaultIndex && filterMapper.getClass() == DefaultAzureAiSearchFilterMapper.class;
        return defaultFilterLayout ? NumberFilterRecheck.from(filter) : null;
    }

    static Metadata metadataFrom(Map<String, Object> searchDocument, Collection<String> metadataFieldNames) {
        Map<String, Object> metadata = new HashMap<>(
                metadataFrom(searchDocument.get(DEFAULT_FIELD_METADATA)).toMap());
        for (String fieldName : metadataFieldNames) {
            if (isNullOrBlank(fieldName)) {
                continue;
            }
            Object value = searchDocument.get(fieldName);
            if (isSupportedMetadataValue(value)) {
                metadata.put(fieldName, value);
            }
        }
        return Metadata.from(metadata);
    }

    static Metadata metadataFrom(Object rawMetadata) {
        if (!(rawMetadata instanceof Map<?, ?> metadata)) {
            return Metadata.from(Collections.emptyMap());
        }
        if (!(metadata.get(DEFAULT_FIELD_METADATA_ATTRS) instanceof List<?> attributes)) {
            return Metadata.from(Collections.emptyMap());
        }
        Map<String, String> attributesMap = new HashMap<>();
        for (Object attribute : attributes) {
            if (attribute instanceof Map<?, ?> keyValue) {
                Object key = keyValue.get("key");
                Object value = keyValue.get("value");
                if (key != null && value != null) {
                    String keyString = key.toString();
                    if (isNullOrBlank(keyString)) {
                        continue;
                    }
                    attributesMap.put(keyString, value.toString());
                }
            }
        }
        return Metadata.from(attributesMap);
    }

    private static boolean isSupportedMetadataValue(Object value) {
        return value instanceof String
                || value instanceof Integer
                || value instanceof Long
                || value instanceof Float
                || value instanceof Double
                || value instanceof UUID;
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

        List<Document> documents = new ArrayList<>();
        for (int i = 0; i < ids.size(); ++i) {
            Document document = new Document();
            document.setId(ids.get(i));
            document.setContentVector(embeddings.get(i).vectorAsList());
            if (embedded != null) {
                document.setContent(embedded.get(i).text());
                Document.Metadata metadata = new Document.Metadata();
                List<Document.Metadata.Attribute> attributes = new ArrayList<>();
                for (Map.Entry<String, Object> entry :
                        embedded.get(i).metadata().toMap().entrySet()) {
                    Document.Metadata.Attribute attribute = new Document.Metadata.Attribute();
                    attribute.setKey(entry.getKey());
                    attribute.setValue(String.valueOf(entry.getValue()));
                    attributes.add(attribute);
                }
                metadata.setAttributes(attributes);
                document.setMetadata(metadata);
            }
            documents.add(document);
        }
        List<IndexingResult> indexingResults =
                searchClient.indexDocuments(toUploadBatch(documents)).getResults();
        for (IndexingResult indexingResult : indexingResults) {
            if (!indexingResult.isSucceeded()) {
                throw new AzureAiSearchRuntimeException("Failed to add embedding: " + indexingResult.getErrorMessage());
            } else {
                log.debug("Added embedding: {}", indexingResult.getKey());
            }
        }
    }

    /**
     * Builds an {@link IndexDocumentsBatch} of upload actions from the given documents.
     * <p>
     * Since azure-search-documents 12.0.0, documents are uploaded through {@link IndexAction}s whose fields are
     * carried as untyped additional properties, so each {@link Document} is converted to a {@link Map}.
     */
    protected static IndexDocumentsBatch toUploadBatch(List<Document> documents) {
        List<IndexAction> actions = new ArrayList<>();
        for (Document document : documents) {
            actions.add(new IndexAction()
                    .setActionType(IndexActionType.UPLOAD)
                    .setAdditionalProperties(toSearchDocument(document)));
        }
        return new IndexDocumentsBatch(actions);
    }

    private static Map<String, Object> toSearchDocument(Document document) {
        Map<String, Object> searchDocument = new HashMap<>();
        searchDocument.put(DEFAULT_FIELD_ID, document.getId());
        if (document.getContent() != null) {
            searchDocument.put(DEFAULT_FIELD_CONTENT, document.getContent());
        }
        if (document.getContentVector() != null) {
            searchDocument.put("content_vector", document.getContentVector());
        }
        if (document.getMetadata() != null) {
            Map<String, Object> metadata = new HashMap<>();
            if (document.getMetadata().getSource() != null) {
                metadata.put(
                        DEFAULT_FIELD_METADATA_SOURCE, document.getMetadata().getSource());
            }
            if (document.getMetadata().getAttributes() != null) {
                List<Map<String, Object>> attributes = new ArrayList<>();
                for (Document.Metadata.Attribute attribute :
                        document.getMetadata().getAttributes()) {
                    Map<String, Object> attributeMap = new HashMap<>();
                    attributeMap.put("key", attribute.getKey());
                    attributeMap.put("value", attribute.getValue());
                    attributes.add(attributeMap);
                }
                metadata.put(DEFAULT_FIELD_METADATA_ATTRS, attributes);
            }
            searchDocument.put(DEFAULT_FIELD_METADATA, metadata);
        }
        return searchDocument;
    }

    float[] doublesListToFloatArray(List<Double> doubles) {
        float[] array = new float[doubles.size()];
        for (int i = 0; i < doubles.size(); ++i) {
            array[i] = doubles.get(i).floatValue();
        }
        return array;
    }

    /**
     * Calculates LangChain4j's RelevanceScore from Azure AI Search's score.
     * <p>
     * Score in Azure AI Search is transformed into a cosine similarity as described here:
     * https://learn.microsoft.com/en-us/azure/search/vector-search-ranking#scores-in-a-vector-search-results
     * <p>
     * RelevanceScore in LangChain4j is a derivative of cosine similarity,
     * but it compresses it into 0..1 range (instead of -1..1) for ease of use.
     */
    protected static double fromAzureScoreToRelevanceScore(double score) {
        double cosineDistance = (1 - score) / score;
        double cosineSimilarity = -cosineDistance + 1;
        return RelevanceScore.fromCosineSimilarity(cosineSimilarity);
    }

    /**
     * Calculates LangChain4j's RelevanceScore from Azure AI Search's score, for the 4 types of search.
     */
    public static double fromAzureScoreToRelevanceScore(
            SearchResult searchResult, AzureAiSearchQueryType azureAiSearchQueryType) {
        if (azureAiSearchQueryType == AzureAiSearchQueryType.VECTOR) {
            // Calculates LangChain4j's RelevanceScore from Azure AI Search's score.

            //  Score in Azure AI Search is transformed into a cosine similarity as described here:
            // https://learn.microsoft.com/en-us/azure/search/vector-search-ranking#scores-in-a-vector-search-results

            // RelevanceScore in LangChain4j is a derivative of cosine similarity,
            // but it compresses it into 0..1 range (instead of -1..1) for ease of use.
            double score = searchResult.getScore();
            return AbstractAzureAiSearchEmbeddingStore.fromAzureScoreToRelevanceScore(score);
        } else if (azureAiSearchQueryType == AzureAiSearchQueryType.FULL_TEXT) {
            // Search score is into 0..1 range already
            return searchResult.getScore();
        } else if (azureAiSearchQueryType == AzureAiSearchQueryType.HYBRID) {
            // Search score is into 0..1 range already
            return searchResult.getScore();
        } else if (azureAiSearchQueryType == AzureAiSearchQueryType.HYBRID_WITH_RERANKING) {
            // Re-ranker score is into 0..4 range, so we need to divide the re-reranker score by 4 to fit in the 0..1
            // range.
            // The re-ranker score is a separate result from the original search score.
            // Since azure-search-documents 12.0.0 the reranker score is exposed directly on SearchResult.
            return searchResult.getRerankerScore() / 4.0;
        } else {
            throw new AzureAiSearchRuntimeException("Unknown Azure AI Search Query Type: " + azureAiSearchQueryType);
        }
    }
}
