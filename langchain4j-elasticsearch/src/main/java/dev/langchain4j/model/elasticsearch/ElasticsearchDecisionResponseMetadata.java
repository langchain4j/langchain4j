package dev.langchain4j.model.elasticsearch;

import dev.langchain4j.Experimental;
import dev.langchain4j.model.decision.response.DecisionResponseMetadata;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * The metadata of a decision response returned by {@link ElasticsearchDecisionModel}. The decision task of
 * Elasticsearch reports neither the model name nor the token usage. The raw JSON body of the response is available
 * with {@link #rawResponseBody()}:
 * <pre>{@code
 * DecisionResponse response = model.decide(request);
 * ElasticsearchDecisionResponseMetadata metadata = (ElasticsearchDecisionResponseMetadata) response.metadata();
 * String rawResponseBody = metadata.rawResponseBody();
 * }</pre>
 *
 * @since 1.26.0
 */
@Experimental
public class ElasticsearchDecisionResponseMetadata extends DecisionResponseMetadata {

    private final @Nullable String rawResponseBody;

    private ElasticsearchDecisionResponseMetadata(Builder builder) {
        super(builder);
        this.rawResponseBody = builder.rawResponseBody;
    }

    /**
     * The raw JSON body of the response, as returned by Elasticsearch, for example to read a field that this class
     * does not map. {@link ElasticsearchDecisionModel} always sets it; it is {@code null} only when this metadata is
     * built without it.
     */
    public @Nullable String rawResponseBody() {
        return rawResponseBody;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (o == null || getClass() != o.getClass()) return false;
        if (!super.equals(o)) return false;
        ElasticsearchDecisionResponseMetadata that = (ElasticsearchDecisionResponseMetadata) o;
        return Objects.equals(rawResponseBody, that.rawResponseBody);
    }

    @Override
    public int hashCode() {
        return Objects.hash(super.hashCode(), rawResponseBody);
    }

    @Override
    public String toString() {
        return "ElasticsearchDecisionResponseMetadata{modelName=" + modelName() + ", tokenUsage=" + tokenUsage()
                + ", rawResponseBody=" + rawResponseBody + '}';
    }

    public static Builder builder() {
        return new Builder();
    }

    public static class Builder extends DecisionResponseMetadata.Builder<Builder> {

        private @Nullable String rawResponseBody;

        public Builder rawResponseBody(@Nullable String rawResponseBody) {
            this.rawResponseBody = rawResponseBody;
            return this;
        }

        @Override
        public ElasticsearchDecisionResponseMetadata build() {
            return new ElasticsearchDecisionResponseMetadata(this);
        }
    }
}
