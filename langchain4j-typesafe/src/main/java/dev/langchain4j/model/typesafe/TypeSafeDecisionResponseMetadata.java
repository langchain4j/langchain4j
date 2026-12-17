package dev.langchain4j.model.typesafe;

import dev.langchain4j.Experimental;
import dev.langchain4j.http.client.SuccessfulHttpResponse;
import dev.langchain4j.model.decision.response.DecisionResponse;
import dev.langchain4j.model.decision.response.DecisionResponseMetadata;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * The metadata of a {@link DecisionResponse} returned by {@link TypeSafeDecisionModel}: in addition to the model name
 * and the token usage, the {@link #requestId()} that the server assigned to the request, and the
 * {@link #rawHttpResponse()}.
 * <pre>{@code
 * DecisionResponse response = decisionModel.decide(request);
 * TypeSafeDecisionResponseMetadata metadata = (TypeSafeDecisionResponseMetadata) response.metadata();
 * String requestId = metadata.requestId(); // for example "req_01a15becf30a7f96b09e3a688369632e"
 * }</pre>
 *
 * @since 1.26.0
 */
@Experimental
public class TypeSafeDecisionResponseMetadata extends DecisionResponseMetadata {

    private final @Nullable String requestId;
    private final @Nullable SuccessfulHttpResponse rawHttpResponse;

    private TypeSafeDecisionResponseMetadata(Builder builder) {
        super(builder);
        this.requestId = builder.requestId;
        this.rawHttpResponse = builder.rawHttpResponse;
    }

    /**
     * The ID that the server assigned to the request (the {@code x-typesafe-request-id} response header), which
     * identifies the request when contacting TypeSafe support. {@code null} if the server did not send it, for
     * example another server that implements the System One API.
     */
    public @Nullable String requestId() {
        return requestId;
    }

    /**
     * The raw HTTP response, including its headers, for example to read a header or a field that this class does not
     * expose. {@code null} only if this metadata was built without it.
     */
    public @Nullable SuccessfulHttpResponse rawHttpResponse() {
        return rawHttpResponse;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (o == null || getClass() != o.getClass()) return false;
        if (!super.equals(o)) return false;
        TypeSafeDecisionResponseMetadata that = (TypeSafeDecisionResponseMetadata) o;
        return Objects.equals(requestId, that.requestId) && Objects.equals(rawHttpResponse, that.rawHttpResponse);
    }

    @Override
    public int hashCode() {
        return Objects.hash(super.hashCode(), requestId, rawHttpResponse);
    }

    @Override
    public String toString() {
        return "TypeSafeDecisionResponseMetadata{modelName=" + modelName() + ", tokenUsage=" + tokenUsage()
                + ", requestId=" + requestId + ", rawHttpResponse=" + rawHttpResponse + '}';
    }

    public static Builder builder() {
        return new Builder();
    }

    public static class Builder extends DecisionResponseMetadata.Builder<Builder> {

        private @Nullable String requestId;
        private @Nullable SuccessfulHttpResponse rawHttpResponse;

        public Builder requestId(@Nullable String requestId) {
            this.requestId = requestId;
            return this;
        }

        public Builder rawHttpResponse(@Nullable SuccessfulHttpResponse rawHttpResponse) {
            this.rawHttpResponse = rawHttpResponse;
            return this;
        }

        @Override
        public TypeSafeDecisionResponseMetadata build() {
            return new TypeSafeDecisionResponseMetadata(this);
        }
    }
}
