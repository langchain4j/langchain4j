package dev.langchain4j.model.googleai;

import static dev.langchain4j.internal.Utils.getOrDefault;
import static dev.langchain4j.model.googleai.GeminiResponseModality.IMAGE;
import static dev.langchain4j.model.googleai.GeminiService.BatchOperationType.BATCH_GENERATE_CONTENT;

import dev.langchain4j.Experimental;
import dev.langchain4j.data.image.Image;
import dev.langchain4j.http.client.HttpClientBuilder;
import dev.langchain4j.internal.Types;
import dev.langchain4j.model.batch.BatchError;
import dev.langchain4j.model.batch.BatchItemResult;
import dev.langchain4j.model.batch.BatchPage;
import dev.langchain4j.model.batch.BatchPagination;
import dev.langchain4j.model.batch.BatchRequest;
import dev.langchain4j.model.batch.BatchResponse;
import dev.langchain4j.model.googleai.BatchRequestResponse.BatchCreateResponse;
import dev.langchain4j.model.googleai.BatchRequestResponse.BatchFileRequest;
import dev.langchain4j.model.googleai.GeminiContent.GeminiPart;
import dev.langchain4j.model.googleai.GeminiFiles.GeminiFile;
import dev.langchain4j.model.googleai.GeminiGenerationConfig.GeminiImageConfig;
import dev.langchain4j.model.googleai.GoogleAiGeminiImageModel.GeminiImageGenerationException;
import dev.langchain4j.model.googleai.jsonl.JsonLinesWriter;
import dev.langchain4j.model.image.BatchImageModel;
import dev.langchain4j.model.output.Response;
import java.io.IOException;
import java.lang.reflect.Type;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

/**
 * Provides an interface for batch image generation using the Gemini Batch API.
 *
 * <p>This is an asynchronous service designed for processing large volumes of image generation
 * requests at a reduced cost (50% of standard pricing). It is ideal for non-urgent, large-scale
 * tasks with a Service Level Objective (SLO) of 24-hour turnaround, though completion is often
 * much quicker.</p>
 *
 * <h2>Key Features</h2>
 * <ul>
 *   <li><strong>Cost Savings:</strong> 50% reduction compared to real-time image generation</li>
 *   <li><strong>High Throughput:</strong> Process many image generation requests in a single batch</li>
 *   <li><strong>Flexible Input:</strong> Submit requests inline (up to 20MB) or via uploaded files (up to 2GB) using the {@link GeminiFiles} api</li>
 *   <li><strong>Configurable:</strong> Supports aspect ratio, image size, and safety settings</li>
 * </ul>
 *
 * <h2>Workflow</h2>
 * <ol>
 *   <li>Create a batch using {@link BatchImageModel#submit(BatchRequest)} or {@link #submit}</li>
 *   <li>Poll for completion using {@link #retrieve}</li>
 *   <li>Process the generated images from the successful {@link BatchResponse}</li>
 *   <li>Optionally cancel or delete the batch job</li>
 * </ol>
 *
 * <h2>Example Usage</h2>
 * <pre>{@code
 * GoogleAiGeminiBatchImageModel model = GoogleAiGeminiBatchImageModel.builder()
 *     .apiKey(System.getenv("GOOGLE_AI_GEMINI_API_KEY"))
 *     .modelName("gemini-2.5-flash-image")
 *     .aspectRatio("16:9")
 *     .build();
 *
 * // Submit batch of image generation prompts
 * List<String> prompts = List.of(
 *     "A serene mountain landscape at sunset",
 *     "A futuristic cityscape at night"
 * );
 *
 * BatchResponse<Response<Image>> response = model.submit(new BatchRequest<>(prompts));
 *
 * // Poll for completion
 * String batchId = response.batchId();
 * BatchResponse<Response<Image>> result;
 * do {
 *     Thread.sleep(5000);
 *     result = model.retrieve(batchId);
 * } while (!result.state().isTerminal());
 *
 * // Process results
 * if (result.state() == BatchState.SUCCEEDED) {
 *     for (Response<Image> imageResponse : result.responses()) {
 *         Image image = imageResponse.content();
 *         // Save or process the generated image
 *     }
 * }
 * }</pre>
 *
 * <p>Implements {@link BatchImageModel} for unified batch processing of image generation requests.</p>
 *
 * @see <a href="https://ai.google.dev/gemini-api/docs/batch-api">Gemini Batch API Documentation</a>
 * @see <a href="https://ai.google.dev/gemini-api/docs/image-generation">Gemini Image Generation Documentation</a>
 * @see GoogleAiGeminiImageModel
 * @see BatchImageModel
 */
@Experimental
public final class GoogleAiGeminiBatchImageModel implements BatchImageModel {

    private final GeminiBatchProcessor<
                    String, Response<@NonNull Image>, GeminiGenerateContentRequest, GeminiGenerateContentResponse>
            batchProcessor;
    private final String modelName;
    private final GeminiImageConfig imageConfig;
    private final List<GeminiResponseModality> responseModalities;
    private final List<GeminiSafetySetting> safetySettings;
    private final ImageRequestPreparer preparer;

    GoogleAiGeminiBatchImageModel(GoogleAiGeminiBatchImageModelBuilder builder) {
        this(builder, buildGeminiService(builder));
    }

    GoogleAiGeminiBatchImageModel(GoogleAiGeminiBatchImageModelBuilder builder, GeminiService geminiService) {
        this.modelName = getOrDefault(builder.modelName, "gemini-2.5-flash-preview-image-generation");
        this.responseModalities = List.of(IMAGE);
        this.safetySettings = builder.safetySettings;

        // Build imageConfig if aspectRatio or imageSize is set
        if (builder.aspectRatio != null || builder.imageSize != null) {
            this.imageConfig = GeminiImageConfig.builder()
                    .aspectRatio(builder.aspectRatio)
                    .imageSize(builder.imageSize)
                    .build();
        } else {
            this.imageConfig = null;
        }

        this.preparer = new ImageRequestPreparer();
        this.batchProcessor = new GeminiBatchProcessor<>(geminiService, preparer);
    }

    private static GeminiService buildGeminiService(GoogleAiGeminiBatchImageModelBuilder builder) {
        return new GeminiService(
                builder.httpClientBuilder,
                builder.apiKey,
                builder.baseUrl,
                getOrDefault(builder.logRequestsAndResponses, false),
                getOrDefault(builder.logRequests, false),
                getOrDefault(builder.logResponses, false),
                builder.logger,
                builder.timeout,
                null);
    }

    /**
     * {@inheritDoc}
     *
     * <p>Creates and enqueues a batch of image generation requests using default display name and
     * priority. To set a custom display name or priority, pass a {@link GeminiBatchRequest} (it will
     * resolve to {@link #submit(GeminiBatchRequest)}).</p>
     *
     * @param request the list of text prompts describing images to generate
     * @return a {@link BatchResponse} representing the initial state of the batch operation
     */
    @Override
    public BatchResponse<Response<Image>> submit(BatchRequest<String> request) {
        return batchProcessor.createBatch(null, null, request.requests(), modelName, BATCH_GENERATE_CONTENT);
    }

    /**
     * Creates and enqueues a batch of image generation requests, with Gemini-specific options such
     * as display name and priority.
     *
     * @param request a {@link GeminiBatchRequest} carrying the prompts and optional metadata
     * @return a {@link BatchResponse} representing the initial state of the batch operation
     */
    public BatchResponse<Response<@NonNull Image>> submit(GeminiBatchRequest<String> request) {
        return batchProcessor.createBatch(
                request.displayName(), request.priority(), request.requests(), modelName, BATCH_GENERATE_CONTENT);
    }

    /**
     * Creates a batch of image generation requests from an uploaded file.
     *
     * <p>This method allows you to create a batch job using a JSONL file that has been previously
     * uploaded to the Gemini Files API. This is useful for larger batches that exceed the 20MB
     * inline request limit, supporting up to 2GB per file.</p>
     *
     * <p>The file must contain batch requests in JSONL format, where each line is a JSON object
     * with a "key" and "request" field. Use {@link #writeBatchToFile} to create properly
     * formatted JSONL files.</p>
     *
     * @param displayName a user-defined name for the batch, used for identification
     * @param file        the GeminiFile object representing the uploaded file containing batch requests
     */
    public BatchResponse<Response<@NonNull Image>> submit(String displayName, GeminiFile file) {
        return batchProcessor.createBatchFromFile(displayName, file, modelName, BATCH_GENERATE_CONTENT);
    }

    /**
     * Writes a batch of image generation prompts to a JSONL file for later upload and processing.
     *
     * <p>This method serializes image generation prompts into JSONL (JSON Lines) format, where
     * each line contains a single request wrapped in a {@link BatchFileRequest} with a unique key.
     * The resulting file can be uploaded using the Gemini Files API and then used to create a
     * batch job via {@link #submit}.</p>
     *
     * <p><strong>Example usage:</strong></p>
     * <pre>{@code
     * Path batchFile = Files.createTempFile("image-batch", ".jsonl");
     * try (JsonLinesWriter writer = JsonLinesWriters.streaming(batchFile)) {
     *     List<BatchFileRequest<String>> requests = List.of(
     *         new BatchFileRequest<>("img-1", "A sunset over mountains"),
     *         new BatchFileRequest<>("img-2", "A cat wearing a hat")
     *     );
     *     batchModel.writeBatchToFile(writer, requests);
     * }
     * }</pre>
     *
     * @param writer   the JsonLinesWriter to which the batch requests will be written
     * @param requests an iterable collection of BatchFileRequest objects containing
     *                 prompt strings, each with a unique key identifier
     * @throws IOException if an I/O error occurs while writing to the writer
     * @see #submit
     * @see JsonLinesWriter
     */
    public void writeBatchToFile(JsonLinesWriter writer, Iterable<BatchFileRequest<String>> requests)
            throws IOException {
        batchProcessor.writeBatch(writer, requests);
    }

    /**
     * {@inheritDoc}
     *
     * <p>Polls the Gemini API to get the latest state of a previously created batch.
     * Clients should poll this method at intervals to check the operation status until completion.</p>
     *
     * @param batchId the batch id/name obtained from {@link BatchImageModel#submit(BatchRequest)} or {@link #submit}
     * @return a {@link BatchResponse} representing the current state of the batch operation
     */
    @Override
    public BatchResponse<Response<@NonNull Image>> retrieve(String batchId) {
        return batchProcessor.retrieveBatchResults(batchId);
    }

    /**
     * {@inheritDoc}
     *
     * <p>Cancellation is only possible for batches that are in PENDING or RUNNING state.
     * Batches that have already completed, failed, or been cancelled cannot be cancelled.</p>
     *
     * @param batchId the batch id/name to cancel
     * @throws dev.langchain4j.exception.HttpException if the batch cannot be cancelled
     *                                                 (e.g., already completed, already cancelled, or does not exist)
     */
    @Override
    public void cancel(String batchId) {
        batchProcessor.cancelBatchJob(batchId);
    }

    /**
     * Deletes a batch job from the system.
     *
     * <p>This removes the batch job record but does not cancel it if still running.
     * Use {@link #cancel} to cancel a running batch before deletion.</p>
     *
     * @param batchId the batch id/name to delete
     * @throws RuntimeException if the batch job cannot be deleted or does not exist
     */
    public void deleteBatchJob(String batchId) {
        batchProcessor.deleteBatchJob(batchId);
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public BatchPage<Response<@NonNull Image>> list(@Nullable BatchPagination batchPagination) {
        return batchProcessor.listBatchJobs(batchPagination);
    }

    /**
     * Returns a new builder for constructing GoogleAiGeminiBatchImageModel instances.
     *
     * @return a new builder instance
     */
    public static GoogleAiGeminiBatchImageModelBuilder builder() {
        return new GoogleAiGeminiBatchImageModelBuilder();
    }

    /**
     * Builder for constructing {@link GoogleAiGeminiBatchImageModel} instances.
     */
    public static class GoogleAiGeminiBatchImageModelBuilder {

        private HttpClientBuilder httpClientBuilder;
        private String apiKey;
        private String baseUrl;
        private String modelName;
        private String aspectRatio;
        private String imageSize;
        private Duration timeout;
        private Boolean logRequestsAndResponses;
        private Boolean logRequests;
        private Boolean logResponses;
        private Logger logger;
        private List<GeminiSafetySetting> safetySettings;

        private GoogleAiGeminiBatchImageModelBuilder() {}

        /**
         * Sets the HTTP client builder for custom HTTP configuration.
         *
         * @param httpClientBuilder the HTTP client builder
         * @return this builder
         */
        public GoogleAiGeminiBatchImageModelBuilder httpClientBuilder(HttpClientBuilder httpClientBuilder) {
            this.httpClientBuilder = httpClientBuilder;
            return this;
        }

        /**
         * Sets the API key for authenticating with the Gemini API.
         *
         * @param apiKey the Google AI API key (required)
         * @return this builder
         */
        public GoogleAiGeminiBatchImageModelBuilder apiKey(String apiKey) {
            this.apiKey = apiKey;
            return this;
        }

        /**
         * Sets a custom base URL for the Gemini API.
         *
         * @param baseUrl the base URL (optional, defaults to Google's API endpoint)
         * @return this builder
         */
        public GoogleAiGeminiBatchImageModelBuilder baseUrl(String baseUrl) {
            this.baseUrl = baseUrl;
            return this;
        }

        /**
         * Sets the model name to use for image generation.
         *
         * <p>Defaults to "gemini-2.5-flash-preview-image-generation" if not specified.</p>
         *
         * @param modelName the model name
         * @return this builder
         */
        public GoogleAiGeminiBatchImageModelBuilder modelName(String modelName) {
            this.modelName = modelName;
            return this;
        }

        /**
         * Sets the aspect ratio for generated images.
         *
         * <p>Supported aspect ratios: "1:1", "2:3", "3:2", "3:4", "4:3", "4:5", "5:4",
         * "9:16", "16:9", "21:9"</p>
         *
         * @param aspectRatio the aspect ratio (e.g., "16:9")
         * @return this builder
         */
        public GoogleAiGeminiBatchImageModelBuilder aspectRatio(String aspectRatio) {
            this.aspectRatio = aspectRatio;
            return this;
        }

        /**
         * Sets the image size/resolution for generated images.
         *
         * <p>Supported sizes (for gemini-3-pro-image-preview only): "1K", "2K", "4K"</p>
         *
         * <p>Note: You must use an uppercase 'K'. Lowercase parameters will be rejected.</p>
         *
         * @param imageSize the image size (e.g., "2K")
         * @return this builder
         */
        public GoogleAiGeminiBatchImageModelBuilder imageSize(String imageSize) {
            this.imageSize = imageSize;
            return this;
        }

        /**
         * Sets the timeout for API requests.
         *
         * @param timeout the timeout duration
         * @return this builder
         */
        public GoogleAiGeminiBatchImageModelBuilder timeout(Duration timeout) {
            this.timeout = timeout;
            return this;
        }

        /**
         * Enables or disables logging of both requests and responses.
         *
         * @param logRequestsAndResponses true to enable logging
         * @return this builder
         */
        public GoogleAiGeminiBatchImageModelBuilder logRequestsAndResponses(Boolean logRequestsAndResponses) {
            this.logRequestsAndResponses = logRequestsAndResponses;
            return this;
        }

        /**
         * Enables or disables logging of requests only.
         *
         * @param logRequests true to enable request logging
         * @return this builder
         */
        public GoogleAiGeminiBatchImageModelBuilder logRequests(Boolean logRequests) {
            this.logRequests = logRequests;
            return this;
        }

        /**
         * Enables or disables logging of responses only.
         *
         * @param logResponses true to enable responses logging
         * @return this builder
         */
        public GoogleAiGeminiBatchImageModelBuilder logResponses(Boolean logResponses) {
            this.logResponses = logResponses;
            return this;
        }

        /**
         * Sets a custom logger for request/responses logging.
         *
         * @param logger the SLF4J logger to use
         * @return this builder
         */
        public GoogleAiGeminiBatchImageModelBuilder logger(Logger logger) {
            this.logger = logger;
            return this;
        }

        /**
         * Sets safety settings to control content filtering.
         *
         * @param safetySettings the list of safety settings
         * @return this builder
         */
        public GoogleAiGeminiBatchImageModelBuilder safetySettings(List<GeminiSafetySetting> safetySettings) {
            this.safetySettings = safetySettings;
            return this;
        }

        /**
         * Builds a new {@link GoogleAiGeminiBatchImageModel} instance.
         *
         * @return the configured batch image model
         * @throws IllegalArgumentException if required parameters are missing
         */
        public GoogleAiGeminiBatchImageModel build() {
            return new GoogleAiGeminiBatchImageModel(this);
        }
    }

    private class ImageRequestPreparer
            implements GeminiBatchProcessor.RequestPreparer<
                    String, GeminiGenerateContentRequest, GeminiGenerateContentResponse, Response<@NonNull Image>> {
        private static final Type responseWrapperType = GeminiGenerateContentResponse.class;
        private static final Type inlinedResponseWrapperType = Types.parameterized(
                BatchCreateResponse.InlinedResponseWrapper.class, GeminiGenerateContentResponse.class);

        @Override
        public String prepareRequest(String prompt) {
            return prompt;
        }

        @Override
        public GeminiGenerateContentRequest createInlinedRequest(String prompt) {
            GeminiContent content = new GeminiContent(List.of(GeminiPart.ofText(prompt)), GeminiRole.USER.toString());

            return GeminiGenerateContentRequest.builder()
                    .contents(List.of(content))
                    .generationConfig(GeminiGenerationConfig.builder()
                            .responseModalities(responseModalities)
                            .imageConfig(imageConfig)
                            .build())
                    .safetySettings(safetySettings)
                    .build();
        }

        // google.rpc.Code.UNKNOWN: the response carries no status explaining why the image is missing
        private static final int UNKNOWN_ERROR_CODE = 2;

        @Override
        public List<BatchItemResult<Response<@NonNull Image>>> extractResults(
                @Nullable BatchCreateResponse<GeminiGenerateContentResponse> response) {
            if (response == null || response.inlinedResponses() == null) {
                return List.of();
            }

            List<BatchItemResult<Response<@NonNull Image>>> results = new ArrayList<>();

            for (Object wrapper : response.inlinedResponses().inlinedResponses()) {
                BatchCreateResponse.InlinedResponseWrapper<GeminiGenerateContentResponse> typed =
                        Json.convertValue(wrapper, inlinedResponseWrapperType);
                if (typed.response() != null) {
                    GeminiGenerateContentResponse geminiResponse =
                            Json.convertValue(typed.response(), responseWrapperType);
                    try {
                        results.add(BatchItemResult.success(extractImage(geminiResponse)));
                    } catch (GeminiImageGenerationException e) {
                        // A response without an image (e.g. a prompt blocked by safety filters) must only fail
                        // its own item, otherwise the images of all the other requests could never be retrieved.
                        results.add(BatchItemResult.failure(new BatchError(UNKNOWN_ERROR_CODE, e.getMessage(), null)));
                    }
                }
                var error = typed.error();
                if (error != null) {
                    results.add(BatchItemResult.failure(error.toGenericStatus()));
                }
            }

            return results;
        }

        private Response<@NonNull Image> extractImage(GeminiGenerateContentResponse geminiResponse) {
            if (geminiResponse.candidates() == null
                    || geminiResponse.candidates().isEmpty()) {
                throw new GeminiImageGenerationException("No image generated in responses");
            }

            var candidate = geminiResponse.candidates().get(0);
            if (candidate.content() == null || candidate.content().parts() == null) {
                throw new GeminiImageGenerationException("No content in responses candidate");
            }

            for (GeminiPart part : candidate.content().parts()) {
                if (part.inlineData() != null) {
                    Image image = Image.builder()
                            .base64Data(part.inlineData().data())
                            .mimeType(part.inlineData().mimeType())
                            .build();
                    return Response.from(image);
                }
            }

            throw new GeminiImageGenerationException("No image data found in responses");
        }
    }
}
