package dev.langchain4j.model.jina;

import dev.langchain4j.Experimental;
import dev.langchain4j.http.client.SuccessfulHttpResponse;
import dev.langchain4j.model.decision.response.DecisionResponse;
import dev.langchain4j.model.decision.response.DecisionResponseMetadata;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * The metadata of a {@link DecisionResponse} returned by {@link JinaDecisionModel}: in addition to the model name and
 * the token usage, the {@link #rawHttpResponse()}.
 * <pre>{@code
 * DecisionResponse response = decisionModel.decide(request);
 * JinaDecisionResponseMetadata metadata = (JinaDecisionResponseMetadata) response.metadata();
 * Map<String, List<String>> headers = metadata.rawHttpResponse().headers();
 * }</pre>
 *
 * @since 1.26.0
 */
@Experimental
public class JinaDecisionResponseMetadata extends DecisionResponseMetadata {

    private final @Nullable SuccessfulHttpResponse rawHttpResponse;

    private JinaDecisionResponseMetadata(Builder builder) {
        super(builder);
        this.rawHttpResponse = builder.rawHttpResponse;
    }

    /**
     * The raw HTTP response, including its headers and its body, for example to read a header or a field that this
     * class does not expose. {@code null} only if this metadata was built without it.
     */
    public @Nullable SuccessfulHttpResponse rawHttpResponse() {
        return rawHttpResponse;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (o == null || getClass() != o.getClass()) return false;
        if (!super.equals(o)) return false;
        JinaDecisionResponseMetadata that = (JinaDecisionResponseMetadata) o;
        return Objects.equals(rawHttpResponse, that.rawHttpResponse);
    }

    @Override
    public int hashCode() {
        return Objects.hash(super.hashCode(), rawHttpResponse);
    }

    @Override
    public String toString() {
        return "JinaDecisionResponseMetadata{modelName=" + modelName() + ", tokenUsage=" + tokenUsage()
                + ", rawHttpResponse=" + rawHttpResponse + '}';
    }

    public static Builder builder() {
        return new Builder();
    }

    public static class Builder extends DecisionResponseMetadata.Builder<Builder> {

        private @Nullable SuccessfulHttpResponse rawHttpResponse;

        public Builder rawHttpResponse(@Nullable SuccessfulHttpResponse rawHttpResponse) {
            this.rawHttpResponse = rawHttpResponse;
            return this;
        }

        @Override
        public JinaDecisionResponseMetadata build() {
            return new JinaDecisionResponseMetadata(this);
        }
    }
}
