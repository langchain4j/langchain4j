package dev.langchain4j.service;

import static dev.langchain4j.test.mock.MockChatModel.toolCall;
import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.observability.api.AiServiceListenerRegistrar;
import dev.langchain4j.observability.api.event.AiServiceCompletedEvent;
import dev.langchain4j.observability.api.event.AiServiceEvent;
import dev.langchain4j.observability.api.event.AiServiceRequestIssuedEvent;
import dev.langchain4j.observability.api.event.ToolExecutedEvent;
import dev.langchain4j.observability.api.listener.AiServiceCompletedListener;
import dev.langchain4j.observability.api.listener.AiServiceRequestIssuedListener;
import dev.langchain4j.observability.api.listener.ToolExecutedEventListener;
import dev.langchain4j.test.mock.MockChatModel;
import dev.langchain4j.test.mock.MockStreamingChatModel;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Flow;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Frameworks such as the agentic module replace {@link AiServiceContext#eventListenerRegistrar} after
 * {@code AiServices.build()}. Every event of the tool loop must still reach the replacement.
 */
@Timeout(value = 10, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class AiServiceListenerRegistrarSwapTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(5);
    private static final AiMessage CALL = AiMessage.from(toolCall("lookup", Map.of()));
    private static final AiMessage ANSWER = AiMessage.from("done");

    interface Assistant {
        String chat(String message);

        CompletableFuture<String> chatAsync(String message);

        TokenStream stream(String message);

        Flow.Publisher<AiServiceStreamingEvent> publish(String message);
    }

    static class Tools {
        @Tool
        String lookup() {
            return "found";
        }
    }

    private final List<AiServiceEvent> replacementEvents = new CopyOnWriteArrayList<>();
    private final List<AiServiceEvent> originalEvents = new CopyOnWriteArrayList<>();

    private AiServices<Assistant> builder() {
        return AiServices.builder(Assistant.class).tools(new Tools());
    }

    private AiServiceListenerRegistrar listening(List<AiServiceEvent> events) {
        var registrar = AiServiceListenerRegistrar.newInstance();
        registrar.register((ToolExecutedEventListener) events::add);
        registrar.register((AiServiceRequestIssuedListener) events::add);
        registrar.register((AiServiceCompletedListener) events::add);
        return registrar;
    }

    private Assistant build(AiServices<Assistant> builder) {
        builder.context.eventListenerRegistrar = listening(originalEvents);
        var assistant = builder.build();
        // The agentic module does this after building the AI Service.
        builder.context.eventListenerRegistrar = listening(replacementEvents);
        return assistant;
    }

    private void assertLoopEventsReachedTheReplacement() {
        assertThat(originalEvents).isEmpty();
        assertThat(replacementEvents)
                .filteredOn(ToolExecutedEvent.class::isInstance)
                .hasSize(1);
        assertThat(replacementEvents)
                .filteredOn(AiServiceRequestIssuedEvent.class::isInstance)
                .hasSize(2);
        assertThat(replacementEvents)
                .filteredOn(AiServiceCompletedEvent.class::isInstance)
                .hasSize(1);
    }

    @Test
    void a_blocking_call_fires_loop_events_on_the_replaced_registrar() {
        var assistant = build(builder().chatModel(MockChatModel.thatResponds(CALL, ANSWER)));

        assertThat(assistant.chat("hi")).isEqualTo("done");

        assertLoopEventsReachedTheReplacement();
    }

    @Test
    void a_future_call_fires_loop_events_on_the_replaced_registrar() {
        var assistant = build(builder().chatModel(MockChatModel.thatResponds(CALL, ANSWER)));

        assertThat(assistant.chatAsync("hi")).succeedsWithin(TIMEOUT).isEqualTo("done");

        assertLoopEventsReachedTheReplacement();
    }

    @Test
    void a_token_stream_fires_loop_events_on_the_replaced_registrar() {
        var assistant = build(builder().streamingChatModel(MockStreamingChatModel.thatResponds(CALL, ANSWER)));
        var completed = new CompletableFuture<Void>();

        assistant
                .stream("hi")
                .onPartialResponse(ignored -> {})
                .onCompleteResponse(ignored -> completed.complete(null))
                .onError(completed::completeExceptionally)
                .start();

        assertThat(completed).succeedsWithin(TIMEOUT);
        assertLoopEventsReachedTheReplacement();
    }

    @Test
    void a_publisher_fires_loop_events_on_the_replaced_registrar() {
        var assistant = build(builder().streamingChatModel(MockStreamingChatModel.thatResponds(CALL, ANSWER)));
        var done = new CompletableFuture<Void>();

        assistant.publish("hi").subscribe(new Flow.Subscriber<>() {
            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                subscription.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(AiServiceStreamingEvent event) {}

            @Override
            public void onError(Throwable error) {
                done.completeExceptionally(error);
            }

            @Override
            public void onComplete() {
                done.complete(null);
            }
        });

        assertThat(done).succeedsWithin(TIMEOUT);
        assertLoopEventsReachedTheReplacement();
    }
}
