package dev.langchain4j.service.tool.policy;

import static dev.langchain4j.test.mock.MockChatModel.toolCall;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.service.AiServiceStreamingEvent;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.FutureBox;
import dev.langchain4j.service.ReactiveBox;
import dev.langchain4j.service.Result;
import dev.langchain4j.test.mock.MockChatModel;
import dev.langchain4j.test.mock.MockStreamingChatModel;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import org.junit.jupiter.api.Test;

/**
 * Return types that adapters turn into a future or a publisher (for example Reactor's {@code Mono} and {@code Flux},
 * or Mutiny's {@code Uni} and {@code Multi}) can suspend and resume like {@code CompletableFuture} and
 * {@code Flow.Publisher}. {@link FutureBox} and {@link ReactiveBox} stand for them, with the adapters of the tests.
 */
class ToolApprovalAdaptedTypesTest {

    interface FutureBoxAssistant {

        FutureBox<Result<String>> chat(String message);

        FutureBox<Result<String>> resume(ToolApprovalResponse response);
    }

    interface ReactiveBoxAssistant {

        ReactiveBox<AiServiceStreamingEvent> chat(String message);

        ReactiveBox<AiServiceStreamingEvent> resume(ToolApprovalResponse response);
    }

    static class Bank {

        final List<String> calls = new CopyOnWriteArrayList<>();

        @Tool(requiresApproval = true)
        String transfer(@P(name = "to") String to) {
            calls.add("transfer " + to);
            return "transferred";
        }
    }

    final Bank bank = new Bank();

    @Test
    void a_single_value_adapted_type_suspends_and_resumes() throws Exception {
        FutureBoxAssistant assistant = AiServices.builder(FutureBoxAssistant.class)
                .chatModel(MockChatModel.thatResponds(AiMessage.from(toolCall("transfer", Map.of("to", "Bob"))))
                        .thenResponds("Sent."))
                .chatMemory(MessageWindowChatMemory.withMaxMessages(20))
                .tools(bank)
                .build();

        ToolApprovalRequest suspended =
                assistant.chat("Pay Bob").future().get(5, SECONDS).toolApprovalRequest();
        CompletableFuture<Result<String>> newMessage = assistant.chat("Hello?").future();
        Result<String> resumed = assistant.resume(suspended.approveAll()).future().get(5, SECONDS);

        assertThat(newMessage)
                .failsWithin(5, SECONDS)
                .withThrowableOfType(ExecutionException.class)
                .withCauseExactlyInstanceOf(ToolApprovalStateException.class);
        assertThat(resumed.content()).isEqualTo("Sent.");
        assertThat(bank.calls).containsExactly("transfer Bob");
    }

    @Test
    void a_publisher_adapted_type_suspends_and_resumes() throws Exception {
        ReactiveBoxAssistant assistant = AiServices.builder(ReactiveBoxAssistant.class)
                .streamingChatModel(MockStreamingChatModel.thatResponds(
                                AiMessage.from(toolCall("transfer", Map.of("to", "Bob"))))
                        .thenResponds("Sent."))
                .chatMemory(MessageWindowChatMemory.withMaxMessages(20))
                .tools(bank)
                .build();

        List<AiServiceStreamingEvent> suspended = collect(assistant.chat("Pay Bob").publisher()).get(5, SECONDS);
        ToolApprovalRequest request =
                ((AiServiceStreamingEvent.ToolApprovalRequestedEvent) suspended.get(suspended.size() - 1))
                        .toolApprovalRequest();
        CompletableFuture<List<AiServiceStreamingEvent>> newMessage = collect(assistant.chat("Hello?").publisher());
        List<AiServiceStreamingEvent> resumed =
                collect(assistant.resume(request.approveAll()).publisher()).get(5, SECONDS);

        assertThat(newMessage)
                .failsWithin(5, SECONDS)
                .withThrowableOfType(ExecutionException.class)
                .withCauseExactlyInstanceOf(ToolApprovalStateException.class);
        assertThat(resumed.get(resumed.size() - 1)).isInstanceOf(AiServiceStreamingEvent.FinalResponseEvent.class);
        assertThat(bank.calls).containsExactly("transfer Bob");
    }

    private static CompletableFuture<List<AiServiceStreamingEvent>> collect(
            Flow.Publisher<AiServiceStreamingEvent> publisher) {
        CompletableFuture<List<AiServiceStreamingEvent>> end = new CompletableFuture<>();
        List<AiServiceStreamingEvent> events = new CopyOnWriteArrayList<>();
        publisher.subscribe(new Flow.Subscriber<>() {

            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                subscription.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(AiServiceStreamingEvent event) {
                events.add(event);
            }

            @Override
            public void onError(Throwable error) {
                end.completeExceptionally(error);
            }

            @Override
            public void onComplete() {
                end.complete(events);
            }
        });
        return end;
    }
}
