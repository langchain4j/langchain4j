package dev.langchain4j.model.workersai;

import static dev.langchain4j.spi.ServiceHelper.loadFactories;

import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.http.client.HttpClientBuilder;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.embedding.EmbeddingModelListenerUtils;
import dev.langchain4j.model.output.FinishReason;
import dev.langchain4j.model.output.Response;
import dev.langchain4j.model.workersai.client.AbstractWorkersAIModel;
import dev.langchain4j.model.workersai.client.WorkersAiEmbeddingResponse;
import dev.langchain4j.model.workersai.spi.WorkersAiEmbeddingModelBuilderFactory;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;

/**
 * WorkerAI Embedding model.
 * <a href="https://developers.cloudflare.com/api/operations/workers-ai-post-run-model">...</a>
 */
public class WorkersAiEmbeddingModel extends AbstractWorkersAIModel implements EmbeddingModel {

    private static final Logger log = org.slf4j.LoggerFactory.getLogger(WorkersAiEmbeddingModel.class);

    /**
     * Constructor with Builder.
     *
     * @param builder builder.
     */
    public WorkersAiEmbeddingModel(Builder builder) {
        super(builder.accountId, builder.modelName, builder.apiToken, builder.httpClientBuilder);
    }

    /**
     * Constructor with Builder.
     *
     * @param accountId account identifier
     * @param modelName model name
     * @param apiToken  api token
     */
    public WorkersAiEmbeddingModel(String accountId, String modelName, String apiToken) {
        super(accountId, modelName, apiToken);
    }

    /**
     * Builder access.
     *
     * @return builder instance
     */
    public static Builder builder() {
        for (WorkersAiEmbeddingModelBuilderFactory factory :
                loadFactories(WorkersAiEmbeddingModelBuilderFactory.class)) {
            return factory.get();
        }
        return new WorkersAiEmbeddingModel.Builder();
    }

    /**
     * Internal Builder.
     */
    public static class Builder {

        /**
         * Account identifier, provided by the WorkerAI platform.
         */
        public String accountId;
        /**
         * ModelName, preferred as enum for extensibility.
         */
        public String apiToken;
        /**
         * ModelName, preferred as enum for extensibility.
         */
        public String modelName;
        /**
         * The HTTP client builder used to create the underlying HTTP client.
         */
        public HttpClientBuilder httpClientBuilder;

        /**
         * Simple constructor.
         */
        public Builder() {}

        /**
         * Simple constructor.
         *
         * @param accountId account identifier.
         * @return self reference
         */
        public Builder accountId(String accountId) {
            this.accountId = accountId;
            return this;
        }

        /**
         * Sets the apiToken for the Worker AI model builder.
         *
         * @param apiToken The apiToken to set.
         * @return The current instance of {@link WorkersAiChatModel.Builder}.
         */
        public Builder apiToken(String apiToken) {
            this.apiToken = apiToken;
            return this;
        }

        /**
         * Sets the model name for the Worker AI model builder.
         *
         * @param modelName The name of the model to set.
         * @return The current instance of {@link WorkersAiChatModel.Builder}.
         */
        public Builder modelName(String modelName) {
            this.modelName = modelName;
            return this;
        }

        /**
         * Sets the {@link HttpClientBuilder} used to create the underlying HTTP client.
         *
         * @param httpClientBuilder The HTTP client builder to set.
         * @return The current instance of {@link Builder}.
         */
        public Builder httpClientBuilder(HttpClientBuilder httpClientBuilder) {
            this.httpClientBuilder = httpClientBuilder;
            return this;
        }

        /**
         * Builds a new instance of Worker AI Chat Model.
         *
         * @return A new instance of {@link WorkersAiChatModel}.
         */
        public WorkersAiEmbeddingModel build() {
            return new WorkersAiEmbeddingModel(this);
        }
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public Response<Embedding> embed(String text) {
        return EmbeddingModelListenerUtils.withListeners(this, TextSegment.from(text), () -> embedText(text));
    }

    private Response<Embedding> embedText(String text) {
        dev.langchain4j.model.workersai.client.WorkersAiEmbeddingRequest req =
                new dev.langchain4j.model.workersai.client.WorkersAiEmbeddingRequest();
        req.getText().add(text);

        dev.langchain4j.model.workersai.client.WorkersAiEmbeddingResponse response =
                client.embed(req, accountId, modelName);

        if (response == null || response.getResult() == null) {
            throw new RuntimeException("Unexpected response: " + response);
        }
        dev.langchain4j.model.workersai.client.WorkersAiEmbeddingResponse.EmbeddingResult res = response.getResult();
        // Single Vector expected
        if (res.getShape().get(0) != 1) {
            throw new RuntimeException("Unexpected shape: " + res.getShape());
        }
        List<Float> embeddings = res.getData().get(0);
        float[] floatArray = new float[embeddings.size()];
        for (int i = 0; i < embeddings.size(); i++) {
            floatArray[i] = embeddings.get(i); // Unboxing Float to float
        }
        return new Response<>(new Embedding(floatArray), null, FinishReason.STOP);
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public Response<Embedding> embed(TextSegment textSegment) {
        // no metadata in worker ai
        return embed(textSegment.text());
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public Response<List<Embedding>> embedAll(List<TextSegment> textSegments) {
        return EmbeddingModelListenerUtils.withListeners(this, textSegments, () -> embedSegments(textSegments));
    }

    private Response<List<Embedding>> embedSegments(List<TextSegment> textSegments) {
        List<Future<List<Embedding>>> futures = new ArrayList<>();
        ExecutorService executor =
                Executors.newFixedThreadPool(Runtime.getRuntime().availableProcessors());
        try {
            final int chunkSize = 100;
            for (int i = 0; i < textSegments.size(); i += chunkSize) {
                List<TextSegment> chunk = textSegments.subList(i, Math.min(textSegments.size(), i + chunkSize));
                Future<List<Embedding>> future = executor.submit(() -> processChunk(chunk, accountId, modelName));
                futures.add(future);
            }
            // Wait for all futures to complete and collect results
            List<Embedding> result = new ArrayList<>();
            for (Future<List<Embedding>> future : futures) {
                result.addAll(future.get());
            }
            return new Response<>(result);
        } catch (InterruptedException | ExecutionException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            throw new RuntimeException(e);
        } finally {
            executor.shutdown();
            try {
                if (!executor.awaitTermination(800, TimeUnit.MILLISECONDS)) {
                    executor.shutdownNow();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                executor.shutdownNow();
            }
        }
    }

    @Override
    public String modelName() {
        return this.modelName;
    }

    /**
     * Process chunk of text segments.
     *
     * @param chunk             chunk of text segments.
     * @param accountIdentifier account identifier.
     * @param modelName         model name.
     * @return list of embeddings.
     */
    private List<Embedding> processChunk(List<TextSegment> chunk, String accountIdentifier, String modelName) {
        dev.langchain4j.model.workersai.client.WorkersAiEmbeddingRequest req =
                new dev.langchain4j.model.workersai.client.WorkersAiEmbeddingRequest();
        for (TextSegment textSegment : chunk) {
            req.getText().add(textSegment.text());
        }
        WorkersAiEmbeddingResponse response = client.embed(req, accountIdentifier, modelName);
        if (response == null || response.getResult() == null) {
            throw new RuntimeException("Unexpected response: " + response);
        }
        WorkersAiEmbeddingResponse.EmbeddingResult res = response.getResult();

        List<List<Float>> embeddings = res.getData();
        List<Embedding> embeddingsList = new ArrayList<>();
        for (List<Float> embedding : embeddings) {
            float[] floatArray = new float[embedding.size()];
            for (int i = 0; i < embedding.size(); i++) {
                floatArray[i] = embedding.get(i); // Unboxing Float to float
            }
            embeddingsList.add(new Embedding(floatArray));
        }
        return embeddingsList;
    }
}
