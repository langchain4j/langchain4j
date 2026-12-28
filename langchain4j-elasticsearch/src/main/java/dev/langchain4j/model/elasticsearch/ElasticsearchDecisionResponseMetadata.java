package dev.langchain4j.model.elasticsearch;

import dev.langchain4j.Experimental;
import dev.langchain4j.model.decision.response.DecisionResponseMetadata;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * The metadata of a decision response returned by {@link ElasticsearchDecisionModel}. The decision task of
 * Elasticsearch reports neither the model name nor the token usage.
 *
 * @since 1.26.0
 */
@Experimental
public class ElasticsearchDecisionResponseMetadata extends DecisionResponseMetadata {

    // TODO elastic-decision-011: public accessor for the raw response
    private final @Nullable String rawResponseBody;

    private ElasticsearchDecisionResponseMetadata(Builder builder) {
        super(builder);
        this.rawResponseBody = builder.rawResponseBody;
    }

    @Nullable
    String rawResponseBody() {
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

        Builder rawResponseBody(@Nullable String rawResponseBody) {
            this.rawResponseBody = rawResponseBody;
            return this;
        }

        @Override
        public ElasticsearchDecisionResponseMetadata build() {
            return new ElasticsearchDecisionResponseMetadata(this);
        }
    }
}
