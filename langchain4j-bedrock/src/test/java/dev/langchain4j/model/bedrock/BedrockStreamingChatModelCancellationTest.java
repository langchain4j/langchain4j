package dev.langchain4j.model.bedrock;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.PartialResponse;
import dev.langchain4j.model.chat.response.PartialResponseContext;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.reactivestreams.Subscriber;
import org.reactivestreams.Subscription;
import software.amazon.awssdk.core.async.SdkPublisher;
import software.amazon.awssdk.services.bedrockruntime.BedrockRuntimeAsyncClient;
import software.amazon.awssdk.services.bedrockruntime.model.ContentBlockDelta;
import software.amazon.awssdk.services.bedrockruntime.model.ContentBlockDeltaEvent;
import software.amazon.awssdk.services.bedrockruntime.model.ContentBlockStopEvent;
import software.amazon.awssdk.services.bedrockruntime.model.ConversationRole;
import software.amazon.awssdk.services.bedrockruntime.model.ConverseStreamMetadataEvent;
import software.amazon.awssdk.services.bedrockruntime.model.ConverseStreamMetrics;
import software.amazon.awssdk.services.bedrockruntime.model.ConverseStreamOutput;
import software.amazon.awssdk.services.bedrockruntime.model.ConverseStreamRequest;
import software.amazon.awssdk.services.bedrockruntime.model.ConverseStreamResponseHandler;
import software.amazon.awssdk.services.bedrockruntime.model.MessageStartEvent;
import software.amazon.awssdk.services.bedrockruntime.model.MessageStopEvent;
import software.amazon.awssdk.services.bedrockruntime.model.StopReason;
import software.amazon.awssdk.services.bedrockruntime.model.TokenUsage;

class BedrockStreamingChatModelCancellationTest {

    private static final int PARTIAL_RESPONSES_BEFORE_CANCELLATION = 3;

    @Test
    void should_not_invoke_handler_after_cancellation_even_if_events_keep_arriving() {

        // the SDK can still deliver events that were already decoded when the subscription was cancelled,
        // and it can report the reset stream as an error, both through the subscriber and through the future
        EventsIgnoringCancellation publisher = new EventsIgnoringCancellation(events());
        StreamingChatModel model = BedrockStreamingChatModel.builder()
                .client(mockStreamingClient(
                        publisher, CompletableFuture.failedFuture(new RuntimeException("stream was reset"))))
                .modelId("test-model")
                .build();

        CancellingHandler handler = new CancellingHandler();

        // when
        model.chat("Tell me a long story", handler);

        // then
        assertThat(handler.partialResponses).containsExactly("1", "2", "3");
        assertThat(handler.callbacksAfterCancellation).isEmpty();
        assertThat(publisher.cancelled).isTrue();
        assertThat(publisher.requestsAfterCancellation).hasValue(0);
    }

    private static List<ConverseStreamOutput> events() {
        List<ConverseStreamOutput> events = new ArrayList<>();
        events.add(MessageStartEvent.builder().role(ConversationRole.ASSISTANT).build());
        for (int i = 1; i <= 10; i++) {
            events.add(ContentBlockDeltaEvent.builder()
                    .delta(ContentBlockDelta.fromText(String.valueOf(i)))
                    .build());
        }
        events.add(ContentBlockStopEvent.builder().build());
        events.add(MessageStopEvent.builder().stopReason(StopReason.END_TURN).build());
        events.add(ConverseStreamMetadataEvent.builder()
                .usage(TokenUsage.builder()
                        .inputTokens(10)
                        .outputTokens(20)
                        .totalTokens(30)
                        .build())
                .metrics(ConverseStreamMetrics.builder().latencyMs(100L).build())
                .build());
        return events;
    }

    private static BedrockRuntimeAsyncClient mockStreamingClient(
            SdkPublisher<ConverseStreamOutput> publisher, CompletableFuture<Void> result) {
        BedrockRuntimeAsyncClient client = mock(BedrockRuntimeAsyncClient.class);
        when(client.converseStream(any(ConverseStreamRequest.class), any(ConverseStreamResponseHandler.class)))
                .thenAnswer(invocation -> {
                    ConverseStreamResponseHandler responseHandler = invocation.getArgument(1);
                    responseHandler.onEventStream(publisher);
                    return result;
                });
        return client;
    }

    /**
     * Emits all events regardless of demand and cancellation, then signals an error.
     */
    static class EventsIgnoringCancellation implements SdkPublisher<ConverseStreamOutput> {

        private final List<ConverseStreamOutput> events;
        volatile boolean cancelled;
        final AtomicInteger requestsAfterCancellation = new AtomicInteger();

        EventsIgnoringCancellation(List<ConverseStreamOutput> events) {
            this.events = events;
        }

        @Override
        public void subscribe(Subscriber<? super ConverseStreamOutput> subscriber) {
            subscriber.onSubscribe(new Subscription() {

                @Override
                public void request(long n) {
                    if (cancelled) {
                        requestsAfterCancellation.incrementAndGet();
                    }
                }

                @Override
                public void cancel() {
                    cancelled = true;
                }
            });
            events.forEach(subscriber::onNext);
            subscriber.onError(new RuntimeException("stream was reset"));
        }
    }

    static class CancellingHandler implements StreamingChatResponseHandler {

        final List<String> partialResponses = new ArrayList<>();
        final List<String> callbacksAfterCancellation = new ArrayList<>();
        private final AtomicBoolean cancelled = new AtomicBoolean();

        @Override
        public void onPartialResponse(PartialResponse partialResponse, PartialResponseContext context) {
            if (cancelled.get()) {
                callbacksAfterCancellation.add("onPartialResponse: " + partialResponse.text());
                return;
            }
            partialResponses.add(partialResponse.text());
            if (partialResponses.size() == PARTIAL_RESPONSES_BEFORE_CANCELLATION) {
                cancelled.set(true);
                context.streamingHandle().cancel();
            }
        }

        @Override
        public void onUnmappedRawEvent(Object rawEvent) {
            if (cancelled.get()) {
                callbacksAfterCancellation.add("onUnmappedRawEvent: " + rawEvent);
            }
        }

        @Override
        public void onCompleteResponse(ChatResponse completeResponse) {
            callbacksAfterCancellation.add("onCompleteResponse");
        }

        @Override
        public void onError(Throwable error) {
            callbacksAfterCancellation.add("onError: " + error);
        }
    }
}
