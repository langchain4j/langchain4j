package dev.langchain4j.model.elasticsearch;

import co.elastic.clients.elasticsearch.inference.DecisionResponse;
import dev.langchain4j.Experimental;
import dev.langchain4j.model.decision.response.DecisionResponseMetadata;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * The metadata of a decision response returned by {@link ElasticsearchDecisionModel}: in addition to the model name
 * and the token usage, which the decision task of Elasticsearch does not report, the {@link #rawResponse()}.
 * <pre>{@code
 * var response = decisionModel.decide(request);
 * ElasticsearchDecisionResponseMetadata metadata = (ElasticsearchDecisionResponseMetadata) response.metadata();
 * var rawResponse = metadata.rawResponse(); // the response of the Elasticsearch client
 * }</pre>
 *
 * @since 1.26.0
 */
@Experimental
public class ElasticsearchDecisionResponseMetadata extends DecisionResponseMetadata {

    private final @Nullable DecisionResponse rawResponse;

    private ElasticsearchDecisionResponseMetadata(Builder builder) {
        super(builder);
        this.rawResponse = builder.rawResponse;
    }

    /**
     * The response of the Elasticsearch client, for example to read a field that this class does not expose.
     * {@code null} only if this metadata was built without it.
     */
    public @Nullable DecisionResponse rawResponse() {
        return rawResponse;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (o == null || getClass() != o.getClass()) return false;
        if (!super.equals(o)) return false;
        ElasticsearchDecisionResponseMetadata that = (ElasticsearchDecisionResponseMetadata) o;
        return Objects.equals(rawResponse, that.rawResponse);
    }

    @Override
    public int hashCode() {
        return Objects.hash(super.hashCode(), rawResponse);
    }

    @Override
    public String toString() {
        return "ElasticsearchDecisionResponseMetadata{modelName=" + modelName() + ", tokenUsage=" + tokenUsage()
                + ", rawResponse=" + rawResponse + '}';
    }

    public static Builder builder() {
        return new Builder();
    }

    public static class Builder extends DecisionResponseMetadata.Builder<Builder> {

        private @Nullable DecisionResponse rawResponse;

        public Builder rawResponse(@Nullable DecisionResponse rawResponse) {
            this.rawResponse = rawResponse;
            return this;
        }

        @Override
        public ElasticsearchDecisionResponseMetadata build() {
            return new ElasticsearchDecisionResponseMetadata(this);
        }
    }
}
