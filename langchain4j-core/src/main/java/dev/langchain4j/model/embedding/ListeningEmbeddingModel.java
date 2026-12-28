package dev.langchain4j.model.embedding;

import static dev.langchain4j.internal.CompletableFutureUtils.failOnThrow;
import static dev.langchain4j.internal.CompletableFutureUtils.propagateCancellation;
import static dev.langchain4j.internal.Exceptions.unwrapCompletionException;
import static dev.langchain4j.internal.Utils.copy;
import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;
import static dev.langchain4j.model.embedding.EmbeddingModelListenerUtils.onError;
import static dev.langchain4j.model.embedding.EmbeddingModelListenerUtils.onRequest;
import static dev.langchain4j.model.embedding.EmbeddingModelListenerUtils.onResponse;

import dev.langchain4j.Internal;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.message.ContentType;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.internal.CurrentInvocation;
import dev.langchain4j.model.ModelProvider;
import dev.langchain4j.model.embedding.listener.EmbeddingModelErrorContext;
import dev.langchain4j.model.embedding.listener.EmbeddingModelListener;
import dev.langchain4j.model.embedding.listener.EmbeddingModelRequestContext;
import dev.langchain4j.model.embedding.listener.EmbeddingModelResponseContext;
import dev.langchain4j.model.embedding.request.EmbeddingInput;
import dev.langchain4j.model.embedding.request.EmbeddingParameter;
import dev.langchain4j.model.embedding.request.EmbeddingRequest;
import dev.langchain4j.model.embedding.request.EmbeddingRequestParameters;
import dev.langchain4j.model.embedding.response.EmbeddingResponse;
import dev.langchain4j.model.embedding.response.EmbeddingResponseMetadata;
import dev.langchain4j.model.output.Response;
import dev.langchain4j.model.output.TokenUsage;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

@Internal
final class ListeningEmbeddingModel implements EmbeddingModel {

    private final EmbeddingModel delegate;
    private final List<EmbeddingModelListener> listeners;

    ListeningEmbeddingModel(EmbeddingModel delegate, List<EmbeddingModelListener> listeners) {
        this.delegate = ensureNotNull(delegate, "delegate");
        this.listeners = copy(listeners);
    }

    EmbeddingModel withAdditionalListeners(List<EmbeddingModelListener> additionalListeners) {
        if (additionalListeners == null || additionalListeners.isEmpty()) {
            return this;
        }
        List<EmbeddingModelListener> merged = new ArrayList<>(listeners);
        merged.addAll(additionalListeners);
        return new ListeningEmbeddingModel(delegate, merged);
    }

    @Override
    public Response<Embedding> embed(String text) {
        Map<Object, Object> attributes = new ConcurrentHashMap<>();
        UUID invocationId = CurrentInvocation.invocationId();
        List<TextSegment> textSegmentsForContext;
        try {
            textSegmentsForContext = List.of(TextSegment.from(text));
        } catch (Exception ignored) {
            // keep behavior of delegate.embed(text) while still notifying listeners
            textSegmentsForContext = List.of();
        }

        EmbeddingRequest reconstructedRequest = requestFrom(textSegmentsForContext);
        EmbeddingModelRequestContext requestContext = EmbeddingModelRequestContext.builder()
                .textSegments(textSegmentsForContext)
                .embeddingRequest(reconstructedRequest)
                .embeddingModel(this)
                .attributes(attributes)
                .invocationId(invocationId)
                .build();
        onRequest(requestContext, listeners);
        try {
            Response<Embedding> response = delegate.embed(text);

            Response<List<Embedding>> responseForListeners = Response.from(
                    Collections.singletonList(response.content()), response.tokenUsage(), response.finishReason());

            onResponse(
                    EmbeddingModelResponseContext.builder()
                            .embeddingRequest(reconstructedRequest)
                            .embeddingResponse(responseFrom(responseForListeners.content(), response.tokenUsage()))
                            .response(responseForListeners)
                            .textSegments(textSegmentsForContext)
                            .embeddingModel(this)
                            .attributes(attributes)
                            .invocationId(invocationId)
                            .build(),
                    listeners);
            return response;
        } catch (Exception error) {
            onError(
                    EmbeddingModelErrorContext.builder()
                            .error(error)
                            .textSegments(textSegmentsForContext)
                            .embeddingRequest(reconstructedRequest)
                            .embeddingModel(this)
                            .attributes(attributes)
                            .invocationId(invocationId)
                            .build(),
                    listeners);
            throw error;
        }
    }

    @Override
    public Response<Embedding> embed(TextSegment textSegment) {
        Map<Object, Object> attributes = new ConcurrentHashMap<>();
        UUID invocationId = CurrentInvocation.invocationId();
        List<TextSegment> textSegmentsForContext = (textSegment == null) ? List.of() : List.of(textSegment);

        EmbeddingRequest reconstructedRequest = requestFrom(textSegmentsForContext);
        EmbeddingModelRequestContext requestContext = EmbeddingModelRequestContext.builder()
                .textSegments(textSegmentsForContext)
                .embeddingRequest(reconstructedRequest)
                .embeddingModel(this)
                .attributes(attributes)
                .invocationId(invocationId)
                .build();
        onRequest(requestContext, listeners);
        try {
            Response<Embedding> response = delegate.embed(textSegment);

            Response<List<Embedding>> responseForListeners = Response.from(
                    Collections.singletonList(response.content()), response.tokenUsage(), response.finishReason());

            onResponse(
                    EmbeddingModelResponseContext.builder()
                            .embeddingRequest(reconstructedRequest)
                            .embeddingResponse(responseFrom(responseForListeners.content(), response.tokenUsage()))
                            .response(responseForListeners)
                            .textSegments(textSegmentsForContext)
                            .embeddingModel(this)
                            .attributes(attributes)
                            .invocationId(invocationId)
                            .build(),
                    listeners);
            return response;
        } catch (Exception error) {
            onError(
                    EmbeddingModelErrorContext.builder()
                            .error(error)
                            .textSegments(textSegmentsForContext)
                            .embeddingRequest(reconstructedRequest)
                            .embeddingModel(this)
                            .attributes(attributes)
                            .invocationId(invocationId)
                            .build(),
                    listeners);
            throw error;
        }
    }

    @Override
    public Response<List<Embedding>> embedAll(List<TextSegment> textSegments) {
        Map<Object, Object> attributes = new ConcurrentHashMap<>();
        UUID invocationId = CurrentInvocation.invocationId();
        EmbeddingRequest reconstructedRequest = requestFrom(textSegments);
        EmbeddingModelRequestContext requestContext = EmbeddingModelRequestContext.builder()
                .textSegments(textSegments)
                .embeddingRequest(reconstructedRequest)
                .embeddingModel(this)
                .attributes(attributes)
                .invocationId(invocationId)
                .build();
        onRequest(requestContext, listeners);
        try {
            Response<List<Embedding>> response = delegate.embedAll(textSegments);
            onResponse(
                    EmbeddingModelResponseContext.builder()
                            .embeddingRequest(reconstructedRequest)
                            .embeddingResponse(responseFrom(response.content(), response.tokenUsage()))
                            .response(response)
                            .textSegments(textSegments)
                            .embeddingModel(this)
                            .attributes(attributes)
                            .invocationId(invocationId)
                            .build(),
                    listeners);
            return response;
        } catch (Exception error) {
            onError(
                    EmbeddingModelErrorContext.builder()
                            .error(error)
                            .textSegments(textSegments)
                            .embeddingRequest(reconstructedRequest)
                            .embeddingModel(this)
                            .attributes(attributes)
                            .invocationId(invocationId)
                            .build(),
                    listeners);
            throw error;
        }
    }

    @Override
    public EmbeddingResponse embed(EmbeddingRequest request) {
        EmbeddingModelRequestContext context = requestContext(request);
        onRequest(context, listeners);
        try {
            EmbeddingResponse response = delegate.embed(request);
            onEmbeddingResponse(context, response);
            return response;
        } catch (Exception error) {
            onEmbeddingError(context, error);
            throw error;
        }
    }

    @Override
    public CompletableFuture<EmbeddingResponse> embedAsync(EmbeddingRequest request) {
        return failOnThrow(() -> {
            ensureNotNull(request, "request");
            EmbeddingModelRequestContext context = requestContext(request);
            onRequest(context, listeners);
            CompletableFuture<EmbeddingResponse> inFlight =
                    failOnThrow(delegate, "embedAsync(EmbeddingRequest)", () -> delegate.embedAsync(request));
            CompletableFuture<EmbeddingResponse> result = inFlight.whenComplete((response, error) -> {
                if (error == null) {
                    onEmbeddingResponse(context, response);
                } else {
                    Throwable cause = unwrapCompletionException(error);
                    if (!(cause instanceof CancellationException)) {
                        onEmbeddingError(context, cause);
                    }
                }
            });
            propagateCancellation(result, inFlight);
            return result;
        });
    }

    private EmbeddingModelRequestContext requestContext(EmbeddingRequest request) {
        // An image-only input has no text segment. The full input remains available via embeddingRequest().
        List<TextSegment> textSegments = request.inputs().stream()
                .map(EmbeddingInput::text)
                .filter(text -> !text.isBlank())
                .map(TextSegment::from)
                .toList();
        return EmbeddingModelRequestContext.builder()
                .textSegments(textSegments)
                .embeddingRequest(request)
                .embeddingModel(this)
                .attributes(new ConcurrentHashMap<>())
                .invocationId(CurrentInvocation.invocationId())
                .build();
    }

    private void onEmbeddingResponse(EmbeddingModelRequestContext context, EmbeddingResponse response) {
        Response<List<Embedding>> legacyResponse =
                Response.from(response.embeddings(), response.metadata().tokenUsage());
        onResponse(
                EmbeddingModelResponseContext.builder()
                        .embeddingRequest(context.embeddingRequest())
                        .embeddingResponse(response)
                        .embeddingModel(this)
                        .attributes(context.attributes())
                        .invocationId(context.invocationId())
                        .response(legacyResponse)
                        .textSegments(context.textSegments())
                        .build(),
                listeners);
    }

    private void onEmbeddingError(EmbeddingModelRequestContext context, Throwable error) {
        onError(
                EmbeddingModelErrorContext.builder()
                        .error(error)
                        .textSegments(context.textSegments())
                        .embeddingRequest(context.embeddingRequest())
                        .embeddingModel(this)
                        .attributes(context.attributes())
                        .invocationId(context.invocationId())
                        .build(),
                listeners);
    }

    @Override
    public ModelProvider provider() {
        return delegate.provider();
    }

    @Override
    public Set<EmbeddingParameter<?>> supportedParameters() {
        return delegate.supportedParameters();
    }

    @Override
    public Set<ContentType> supportedContentTypes() {
        return delegate.supportedContentTypes();
    }

    @Override
    public EmbeddingRequestParameters defaultRequestParameters() {
        return delegate.defaultRequestParameters();
    }

    @Override
    public String modelName() {
        return delegate.modelName();
    }

    @Override
    public int dimension() {
        return delegate.dimension();
    }

    private static EmbeddingRequest requestFrom(List<TextSegment> textSegments) {
        return (textSegments == null || textSegments.isEmpty())
                ? null
                : EmbeddingRequest.builder().textSegments(textSegments).build();
    }

    private static EmbeddingResponse responseFrom(List<Embedding> embeddings, TokenUsage tokenUsage) {
        return EmbeddingResponse.builder()
                .embeddings(embeddings)
                .metadata(EmbeddingResponseMetadata.builder()
                        .tokenUsage(tokenUsage)
                        .build())
                .build();
    }
}
