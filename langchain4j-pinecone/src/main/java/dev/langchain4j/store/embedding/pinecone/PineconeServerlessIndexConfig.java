package dev.langchain4j.store.embedding.pinecone;

import io.pinecone.clients.Pinecone;

import java.util.Locale;

import static dev.langchain4j.internal.Utils.getOrDefault;
import static dev.langchain4j.internal.ValidationUtils.ensureNotBlank;
import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;

public class PineconeServerlessIndexConfig implements PineconeIndexConfig {

    private final Integer dimension;
    private final String cloud;
    private final String region;
    private final String deletionProtection;

    PineconeServerlessIndexConfig(Integer dimension,
                                  String cloud,
                                  String region,
                                  String deletionProtection) {
        this.dimension = ensureNotNull(dimension, "dimension");
        this.cloud = ensureNotBlank(cloud, "cloud").toLowerCase(Locale.ROOT); // the API lists clouds in lower case: "aws", "gcp", "azure"
        this.region = ensureNotBlank(region, "region");
        this.deletionProtection = getOrDefault(deletionProtection, "enabled");
    }

    /**
     * @deprecated please use {@link #PineconeServerlessIndexConfig(Integer, String, String, String)} instead
     */
    @Deprecated(since = "1.0.0-beta1", forRemoval = true)
    PineconeServerlessIndexConfig(Integer dimension,
                                  String cloud,
                                  String region) {
        this(dimension, cloud, region, null);
    }

    @Override
    public void createIndex(Pinecone pinecone, String index) {
        ensureNotNull(pinecone, "pinecone");
        ensureNotNull(index, "index");
        pinecone.createServerlessIndex(index, "cosine", dimension, cloud, region, deletionProtection, null);
    }

    public static Builder builder() {
        return new Builder();
    }

    public static class Builder {

        private Integer dimension;
        private String cloud;
        private String region;
        private String deletionProtection;

        public Builder dimension(Integer dimension) {
            this.dimension = dimension;
            return this;
        }

        public Builder cloud(String cloud) {
            this.cloud = cloud;
            return this;
        }

        public Builder region(String region) {
            this.region = region;
            return this;
        }

        /**
         * Sets the deletion protection of the index that is created when it does not exist yet.
         * It does not change an index that already exists.
         *
         * @param deletionProtection (Optional) {@code "enabled"} to prevent the index from being deleted
         *                           until deletion protection is disabled, or {@code "disabled"} to allow deleting it.
         *                           If not provided or {@code null}, {@code "enabled"} will be used.
         */
        public Builder deletionProtection(String deletionProtection) {
            this.deletionProtection = deletionProtection;
            return this;
        }

        public PineconeServerlessIndexConfig build() {
            return new PineconeServerlessIndexConfig(dimension, cloud, region, deletionProtection);
        }
    }
}
