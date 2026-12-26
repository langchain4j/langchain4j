package dev.langchain4j.store.embedding.elasticsearch;

import static dev.langchain4j.internal.ValidationUtils.ensureNotBlank;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.ElasticsearchException;
import co.elastic.clients.elasticsearch._types.KnnQuery;
import co.elastic.clients.elasticsearch._types.KnnSearch;
import co.elastic.clients.elasticsearch.core.SearchResponse;
import co.elastic.clients.elasticsearch.core.search.Hit;
import co.elastic.clients.elasticsearch.core.search.SourceConfig;
import dev.langchain4j.store.embedding.EmbeddingSearchRequest;
import java.io.IOException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Represents an <a href="https://www.elastic.co/">Elasticsearch</a> index as an embedding store
 * using the approximate kNN query implementation.
 *
 * @see <a href="https://www.elastic.co/guide/en/elasticsearch/reference/current/query-dsl-knn-query.html#knn-query-top-level-parameters">kNN query</a>
 */
public class ElasticsearchConfigurationKnn implements ElasticsearchConfiguration {
    private static final Logger log = LoggerFactory.getLogger(ElasticsearchConfigurationKnn.class);
    private final Integer numCandidates;
    private final boolean includeVectorResponse;
    private final String nestedPath;

    public static class Builder {
        private Integer numCandidates;
        private boolean includeVectorResponse = false;
        private String nestedPath;

        public ElasticsearchConfigurationKnn build() {
            return new ElasticsearchConfigurationKnn(numCandidates, includeVectorResponse, nestedPath);
        }

        /**
         * Searches an existing nested field containing vector, text and optional metadata fields.
         * Returns the best matching nested object per parent, with the parent's ID.
         * Metadata filters apply to the parent. Index creation and writes remain flat.
         *
         * @param nestedPath the nested object path, for example {@code paragraph}
         * @return this builder
         */
        public Builder nestedPath(String nestedPath) {
            this.nestedPath = ensureNotBlank(nestedPath, "nestedPath");
            return this;
        }

        /**
         * The number of nearest neighbor candidates to consider per shard while doing knn search.
         * Cannot exceed 10,000. Increasing num_candidates tends to improve the accuracy of the final
         * results.
         *
         * @param numCandidates The number of nearest neighbor candidates to consider per shard
         * @return the builder instance
         */
        public Builder numCandidates(Integer numCandidates) {
            this.numCandidates = numCandidates;
            return this;
        }

        /**
         * Whether to include vector fields in the search response (from Elasticsearch 9.2).
         *
         * @param includeVectorResponse true to include vector fields, false otherwise
         * @return the builder instance
         */
        public Builder includeVectorResponse(boolean includeVectorResponse) {
            this.includeVectorResponse = includeVectorResponse;
            return this;
        }
    }

    public static ElasticsearchConfigurationKnn.Builder builder() {
        return new Builder();
    }

    @Override
    public boolean isIncludeVectorResponse() {
        return includeVectorResponse;
    }

    private ElasticsearchConfigurationKnn(Integer numCandidates, boolean includeVectorResponse, String nestedPath) {
        this.numCandidates = numCandidates;
        this.includeVectorResponse = includeVectorResponse;
        this.nestedPath = nestedPath;
    }

    Document matchedDocument(Hit<Document> hit) {
        if (nestedPath == null) {
            return hit.source();
        }
        var inner = hit.innerHits().get(nestedPath);
        if (inner == null
                || inner.hits().hits().isEmpty()
                || inner.hits().hits().get(0).source() == null) {
            throw new ElasticsearchRequestFailedException(
                    "Missing nested source for " + nestedPath + " in " + hit.id());
        }
        return inner.hits().hits().get(0).source().to(Document.class);
    }

    @Override
    public SearchResponse<Document> vectorSearch(
            ElasticsearchClient client, String indexName, EmbeddingSearchRequest embeddingSearchRequest)
            throws ElasticsearchException, IOException {
        if (nestedPath != null) {
            return nestedSearch(client, indexName, embeddingSearchRequest);
        }
        KnnQuery.Builder krb = new KnnQuery.Builder()
                .field(VECTOR_FIELD)
                .queryVector(embeddingSearchRequest.queryEmbedding().vectorAsList());

        if (embeddingSearchRequest.filter() != null) {
            krb.filter(ElasticsearchMetadataFilterMapper.map(embeddingSearchRequest.filter()));
        }

        if (numCandidates != null) {
            krb.numCandidates(numCandidates);
        }

        KnnQuery knn = krb.build();

        log.trace("Searching for embeddings in index [{}] with query [{}].", indexName, knn);

        return client.search(
                s -> s.source(sr -> {
                            if (includeVectorResponse) {
                                return sr.filter(f -> f.excludeVectors(false));
                            }
                            return new SourceConfig.Builder().filter(f -> f);
                        })
                        .index(indexName)
                        .size(embeddingSearchRequest.maxResults())
                        .query(q -> q.knn(knn))
                        .minScore(embeddingSearchRequest.minScore()),
                Document.class);
    }

    private SearchResponse<Document> nestedSearch(
            ElasticsearchClient client, String indexName, EmbeddingSearchRequest request) throws IOException {
        KnnSearch.Builder knn = new KnnSearch.Builder()
                .field(nestedPath + "." + VECTOR_FIELD)
                .queryVector(request.queryEmbedding().vectorAsList())
                .k(request.maxResults())
                .innerHits(h -> {
                    h.name(nestedPath).size(1);
                    if (includeVectorResponse) {
                        h.source(s -> s.filter(f -> f.excludeVectors(false)));
                    }
                    return h;
                });
        if (numCandidates != null) {
            knn.numCandidates(numCandidates);
        }
        if (request.filter() != null) {
            knn.filter(ElasticsearchMetadataFilterMapper.map(request.filter()));
        }
        return client.search(
                s -> s.index(indexName)
                        // Elasticsearch rehydrates vectors for inner hits only when the root fetch also includes them.
                        .source(source -> includeVectorResponse
                                ? source.filter(f -> f.excludeVectors(false).excludes("*"))
                                : source.fetch(false))
                        .knn(knn.build())
                        .size(request.maxResults())
                        .minScore(request.minScore()),
                Document.class);
    }
}
