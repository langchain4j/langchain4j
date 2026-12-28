package dev.langchain4j.model.bedrock;

import static dev.langchain4j.internal.InternalFlowUtils.failPublisherOnThrow;
import static dev.langchain4j.internal.CustomHeadersUtils.customHeadersOf;
import static dev.langchain4j.internal.InternalStreamingChatResponseHandlerUtils.onCompleteResponse;
import static dev.langchain4j.internal.InternalStreamingChatResponseHandlerUtils.onCompleteToolCall;
import static dev.langchain4j.internal.InternalStreamingChatResponseHandlerUtils.onPartialResponse;
import static dev.langchain4j.internal.InternalStreamingChatResponseHandlerUtils.onPartialThinking;
import static dev.langchain4j.internal.InternalStreamingChatResponseHandlerUtils.onUnmappedRawEvent;
import static dev.langchain4j.internal.InternalStreamingChatResponseHandlerUtils.withLoggingExceptions;
import static dev.langchain4j.internal.Utils.getOrDefault;
import static dev.langchain4j.internal.Utils.isNotNullOrEmpty;
import static dev.langchain4j.internal.ValidationUtils.ensureGreaterThanZero;
import static dev.langchain4j.model.ModelProvider.AMAZON_BEDROCK;
import static java.util.Objects.isNull;

import dev.langchain4j.Experimental;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.internal.MappingTrackingStreamingChatResponseHandler;
import dev.langchain4j.internal.ToolCallBuilder;
import dev.langchain4j.reactive.streaming.ReactiveStreamingDefaults;
import dev.langchain4j.reactive.streaming.TubeBackedStreamingChatResponseHandler;
import dev.langchain4j.model.ModelProvider;
import dev.langchain4j.model.chat.Capability;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.listener.ChatModelListener;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import dev.langchain4j.model.chat.response.ChatModelStreamingEvent;
import dev.langchain4j.model.chat.response.StreamingHandle;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Flow.Publisher;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import mutiny.zero.BackpressureStrategy;
import mutiny.zero.TubeConfiguration;
import mutiny.zero.ZeroPublisher;
import org.reactivestreams.Subscriber;
import org.reactivestreams.Subscription;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import software.amazon.awssdk.auth.credentials.DefaultCredentialsProvider;
import software.amazon.awssdk.services.bedrockruntime.BedrockRuntimeAsyncClient;
import software.amazon.awssdk.services.bedrockruntime.model.CacheTTL;
import software.amazon.awssdk.services.bedrockruntime.model.ContentBlockDelta;
import software.amazon.awssdk.services.bedrockruntime.model.ContentBlockDeltaEvent;
import software.amazon.awssdk.services.bedrockruntime.model.ContentBlockStart;
import software.amazon.awssdk.services.bedrockruntime.model.ContentBlockStartEvent;
import software.amazon.awssdk.services.bedrockruntime.model.ContentBlockStopEvent;
import software.amazon.awssdk.services.bedrockruntime.model.ConverseResponse;
import software.amazon.awssdk.services.bedrockruntime.model.ConverseStreamMetadataEvent;
import software.amazon.awssdk.services.bedrockruntime.model.ConverseStreamOutput;
import software.amazon.awssdk.services.bedrockruntime.model.ConverseStreamRequest;
import software.amazon.awssdk.services.bedrockruntime.model.ConverseStreamResponseHandler;
import software.amazon.awssdk.services.bedrockruntime.model.MessageStartEvent;
import software.amazon.awssdk.services.bedrockruntime.model.MessageStopEvent;
import software.amazon.awssdk.services.bedrockruntime.model.ReasoningContentBlockDelta;

/**
 * BedrockStreamingChatModel uses the Bedrock ConverseAPI.
 *
 * @see <a href="https://docs.aws.amazon.com/bedrock/latest/userguide/conversation-inference.html">https://docs.aws.amazon.com/bedrock/latest/userguide/conversation-inference.html</a>
 */
public class BedrockStreamingChatModel extends AbstractBedrockChatModel implements StreamingChatModel {

    private static final Logger log = LoggerFactory.getLogger(BedrockStreamingChatModel.class);


    private final BedrockRuntimeAsyncClient client;
    private final boolean logResponses;
    private final int streamingBufferSize;

    public BedrockStreamingChatModel(String modelId) {
        this(builder().modelId(modelId));
    }

    public BedrockStreamingChatModel(Builder builder) {
        super(builder);
        this.client = isNull(builder.client)
                ? createClient(
                        getOrDefault(builder.logRequests, false),
                        getOrDefault(builder.logResponses, false),
                        builder.logger)
                : builder.client;
        this.logResponses = getOrDefault(builder.logResponses, false);
        this.streamingBufferSize = ensureGreaterThanZero(
                getOrDefault(builder.streamingBufferSize, ReactiveStreamingDefaults.DEFAULT_BUFFER_SIZE),
                "streamingBufferSize");
    }

    @Override
    public void doChat(ChatRequest chatRequest, StreamingChatResponseHandler handler) {
        validate(chatRequest.parameters());
        ConverseStreamRequest converseStreamRequest = buildConverseStreamRequest(chatRequest);
        streamTo(converseStreamRequest, handler);
    }

    @Override
    public Publisher<ChatModelStreamingEvent> doChat(ChatRequest chatRequest) {
        return failPublisherOnThrow(() -> {
            validate(chatRequest.parameters());
            ConverseStreamRequest converseStreamRequest = buildConverseStreamRequest(chatRequest);

            TubeConfiguration config = new TubeConfiguration()
                    .withBackpressureStrategy(BackpressureStrategy.BUFFER)
                    .withBufferSize(streamingBufferSize);

            return ZeroPublisher.create(config, tube -> {
                TubeBackedStreamingChatResponseHandler bridge = new TubeBackedStreamingChatResponseHandler(tube);
                tube.whenTerminates(bridge::cancelUpstream);
                streamTo(converseStreamRequest, bridge);
            });
        });
    }

    private void streamTo(ConverseStreamRequest converseStreamRequest, StreamingChatResponseHandler targetHandler) {
        ConverseResponseFromStreamBuilder responseBuilder = new ConverseResponseFromStreamBuilder(returnThinking);
        ToolCallBuilder toolCallBuilder = new ToolCallBuilder(-1);
        AtomicBoolean insideToolUseBlock = new AtomicBoolean();
        AtomicReference<StreamingHandle> streamingHandle = new AtomicReference<>();

        ConverseStreamResponseHandler converseStreamResponseHandler = ConverseStreamResponseHandler.builder()
                .onEventStream(publisher -> publisher.subscribe(new Subscriber<ConverseStreamOutput>() {

                    final MappingTrackingStreamingChatResponseHandler handler =
                            new MappingTrackingStreamingChatResponseHandler(targetHandler);

                    volatile Subscription subscription;

                    @Override
                    public void onSubscribe(Subscription subscription) {
                        this.subscription = subscription;
                        streamingHandle.set(new BedrockStreamingHandle(subscription));
                        subscription.request(1);
                    }

                    @Override
                    public void onNext(ConverseStreamOutput output) {
                        if (isCancelled(streamingHandle)) {
                            return;
                        }
                        handler.resetMappingTracking();
                        try {
                        if (output instanceof MessageStartEvent event) {
                            if (logResponses) {
                                log.debug("onMessageStart: {}", event);
                            }
                            responseBuilder.append(event);
                        } else if (output instanceof ContentBlockStartEvent event) {
                            if (logResponses) {
                                log.debug("onContentBlockStart: {}", event);
                            }
                            if (event.start().type() == ContentBlockStart.Type.TOOL_USE) {
                                insideToolUseBlock.set(true);
                                toolCallBuilder.updateIndex(toolCallBuilder.index() + 1);
                                toolCallBuilder.updateId(event.start().toolUse().toolUseId());
                                toolCallBuilder.updateName(
                                        event.start().toolUse().name());
                            }
                            responseBuilder.append(event);
                        } else if (output instanceof ContentBlockDeltaEvent event) {
                            if (logResponses) {
                                log.debug("onContentBlockDelta: {}", event);
                            }
                            ContentBlockDelta delta = event.delta();
                            if (delta.type() == ContentBlockDelta.Type.TEXT) {
                                onPartialResponse(handler, delta.text(), streamingHandle.get());
                            } else if (delta.type() == ContentBlockDelta.Type.REASONING_CONTENT) {
                                ReasoningContentBlockDelta reasoningContent = delta.reasoningContent();
                                String thinking = reasoningContent.text();
                                if (returnThinking && isNotNullOrEmpty(thinking)) {
                                    onPartialThinking(handler, thinking, streamingHandle.get());
                                }
                            } else if (delta.type() == ContentBlockDelta.Type.TOOL_USE) {
                                String input = delta.toolUse().input();
                                if (isNotNullOrEmpty(input)) {
                                    toolCallBuilder.appendArguments(input);
                                }
                            }
                            responseBuilder.append(delta);
                        } else if (output instanceof ContentBlockStopEvent event) {
                            if (logResponses) {
                                log.debug("onContentBlockStop: {}", event);
                            }
                            if (insideToolUseBlock.getAndSet(false)) {
                                onCompleteToolCall(handler, toolCallBuilder.buildAndReset());
                            }
                            responseBuilder.append(event);
                        } else if (output instanceof MessageStopEvent event) {
                            if (logResponses) {
                                log.debug("onMessageStop: {}", event);
                            }
                            responseBuilder.append(event);
                        } else if (output instanceof ConverseStreamMetadataEvent event) {
                            if (logResponses) {
                                log.debug("onMetadata: {}", event);
                            }
                            responseBuilder.append(event);
                            ChatResponse response = responseFrom(
                                    responseBuilder.build(),
                                    converseStreamRequest.modelId(),
                                    toolCallBuilder.allRequests());
                            onCompleteResponse(handler, response);
                        }

                        if (isCancelled(streamingHandle)) {
                            return;
                        }

                        if (!handler.wasMapped()) {
                            onUnmappedRawEvent(handler, output);
                        }
                        } catch (Exception e) {
                            if (isCancelled(streamingHandle)) {
                                return;
                            }
                            RuntimeException mappedError = BedrockExceptionMapper.INSTANCE.mapException(e);
                            withLoggingExceptions(() -> handler.onError(mappedError));
                            subscription.cancel();
                            return;
                        }

                        subscription.request(1);
                    }

                    @Override
                    public void onError(Throwable error) {
                        if (isCancelled(streamingHandle)) {
                            return;
                        }
                        RuntimeException mappedError = BedrockExceptionMapper.INSTANCE.mapException(error);
                        withLoggingExceptions(() -> handler.onError(mappedError));
                    }

                    @Override
                    public void onComplete() {}
                }))
                .build();

        this.client
                .converseStream(converseStreamRequest, converseStreamResponseHandler)
                .exceptionally(ex -> {
                    if (isCancelled(streamingHandle)) {
                        return null;
                    }
                    RuntimeException mappedError = BedrockExceptionMapper.INSTANCE.mapException(ex);
                    withLoggingExceptions(() -> targetHandler.onError(mappedError));
                    return null;
                });
    }

    private static boolean isCancelled(AtomicReference<StreamingHandle> streamingHandle) {
        StreamingHandle handle = streamingHandle.get();
        return handle != null && handle.isCancelled();
    }

    @Override
    public BedrockChatRequestParameters defaultRequestParameters() {
        return defaultRequestParameters;
    }

    private ConverseStreamRequest buildConverseStreamRequest(ChatRequest chatRequest) {
        BedrockChatRequestParameters parameters = (BedrockChatRequestParameters) chatRequest.parameters();

        BedrockCachePointPlacement cachePointPlacement = parameters.cachePointPlacement();
        CacheTTL cacheTtl = parameters.cacheTtl();
        BedrockGuardrailConfiguration bedrockGuardrailConfiguration = parameters.bedrockGuardrailConfiguration();
        BedrockGuardContentPlacement guardContentPlacement =
                bedrockGuardrailConfiguration == null ? null : bedrockGuardrailConfiguration.guardContentPlacement();
        BedrockServiceTier bedrockServiceTier = parameters.serviceTier();

        // Validate total cache points don't exceed AWS limit
        boolean hasTools = chatRequest.toolSpecifications() != null
                && !chatRequest.toolSpecifications().isEmpty();
        validateTotalCachePoints(chatRequest.messages(), cachePointPlacement, hasTools);

        ConverseStreamRequest.Builder requestBuilder = ConverseStreamRequest.builder();
        Map<String, String> customHeaders = customHeadersOf(parameters);
        if (!customHeaders.isEmpty()) {
            requestBuilder.overrideConfiguration(config -> addPerRequestHeaders(config, customHeaders));
        }

        return requestBuilder
                .modelId(chatRequest.modelName())
                .inferenceConfig(inferenceConfigFrom(chatRequest.parameters()))
                .system(extractSystemMessages(chatRequest.messages(), cachePointPlacement, cacheTtl))
                .messages(extractRegularMessages(
                        chatRequest.messages(), cachePointPlacement, cacheTtl, guardContentPlacement))
                .toolConfig(extractToolConfigurationFrom(chatRequest, cachePointPlacement, cacheTtl))
                .additionalModelRequestFields(additionalRequestModelFieldsFrom(chatRequest.parameters()))
                .guardrailConfig(guardrailStreamConfigFrom(bedrockGuardrailConfiguration))
                .outputConfig(outputConfigFrom(chatRequest.responseFormat()))
                .serviceTier(serviceTierFor(bedrockServiceTier))
                .requestMetadata(requestMetadataFrom(parameters))
                .build();
    }

    private ChatResponse responseFrom(
            ConverseResponse converseResponse, String modelId, List<ToolExecutionRequest> streamedToolRequests) {
        return ChatResponse.builder()
                .aiMessage(aiMessageFrom(converseResponse, streamedToolRequests))
                .metadata(BedrockChatResponseMetadata.builder()
                        .id(UUID.randomUUID().toString())
                        .finishReason(finishReasonFrom(converseResponse.stopReason()))
                        .tokenUsage(tokenUsageFrom(converseResponse.usage()))
                        .modelName(modelId)
                        .guardrailAssessmentSummary(guardrailAssessmentSummaryFrom(converseResponse.trace()))
                        .build())
                .build();
    }

    private AiMessage aiMessageFrom(ConverseResponse converseResponse, List<ToolExecutionRequest> streamedToolRequests) {
        AiMessage aiMessage = aiMessageFrom(converseResponse);
        if (streamedToolRequests.isEmpty()) {
            return aiMessage;
        }
        // the streamed requests carry the arguments JSON exactly as the model produced it, while the aggregated
        // ConverseResponse carries it re-serialized (different key order and spacing), which would make the same
        // tool call look different depending on where it is observed
        return aiMessage.toBuilder().toolExecutionRequests(streamedToolRequests).build();
    }

    @Override
    public List<ChatModelListener> listeners() {
        return listeners;
    }

    @Override
    public Set<Capability> supportedCapabilities() {
        return supportedCapabilities;
    }

    @Override
    public ModelProvider provider() {
        return AMAZON_BEDROCK;
    }

    public static Builder builder() {
        return new Builder();
    }

    private BedrockRuntimeAsyncClient createClient(boolean logRequests, boolean logResponses, Logger logger) {
        return BedrockRuntimeAsyncClient.builder()
                .region(this.region)
                .credentialsProvider(DefaultCredentialsProvider.create())
                .overrideConfiguration(config -> {
                    config.apiCallTimeout(this.timeout);
                    if (logRequests || logResponses)
                        config.addExecutionInterceptor(new AwsLoggingInterceptor(logRequests, logResponses, logger));
                    if (customHeadersSupplier != null)
                        config.addExecutionInterceptor(new BedrockCustomHeadersInterceptor(customHeadersSupplier));
                })
                .build();
    }

    public static class Builder extends AbstractBuilder<Builder> {

        private BedrockRuntimeAsyncClient client;
        private Integer streamingBufferSize;

        public Builder client(BedrockRuntimeAsyncClient client) {
            this.client = client;
            return this;
        }

        /**
         * Sets the size of the bounded back-pressure buffer for the reactive ({@code Flow.Publisher}) streaming
         * path. Events from the model are relayed through this buffer; if a subscriber consumes slower than the
         * model produces and the buffer overflows, the stream terminates with an {@link IllegalStateException}.
         * Defaults to {@value dev.langchain4j.reactive.streaming.ReactiveStreamingDefaults#DEFAULT_BUFFER_SIZE}.
         *
         * @param streamingBufferSize the buffer size (must be greater than zero)
         * @return {@code this}
         * @since 1.20.0
         */
        @Experimental
        public Builder streamingBufferSize(Integer streamingBufferSize) {
            this.streamingBufferSize = streamingBufferSize;
            return this;
        }

        public BedrockStreamingChatModel build() {
            return new BedrockStreamingChatModel(this);
        }
    }
}
