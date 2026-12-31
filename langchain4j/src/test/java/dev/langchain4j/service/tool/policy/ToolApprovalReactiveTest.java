package dev.langchain4j.service.tool.policy;

import static dev.langchain4j.test.mock.MockChatModel.toolCall;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.service.AiServiceStreamingEvent;
import dev.langchain4j.service.AiServiceStreamingEvent.FinalResponseEvent;
import dev.langchain4j.service.AiServiceStreamingEvent.ToolApprovalRequestedEvent;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.test.mock.MockStreamingChatModel;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import org.junit.jupiter.api.Test;

class ToolApprovalReactiveTest {

    interface Assistant {

        Flow.Publisher<AiServiceStreamingEvent> chat(String message);

        Flow.Publisher<AiServiceStreamingEvent> resume(ToolApprovalResponse response);
    }

    static class Bank {

        final List<String> calls = new CopyOnWriteArrayList<>();

        @Tool
        String balance() {
            calls.add("balance");
            return "100 EUR";
        }

        @Tool(requiresApproval = true)
        String transfer(@P(name = "to") String to, @P(name = "amount") int amount) {
            calls.add("transfer " + to + " " + amount);
            return "transferred";
        }
    }

    final Bank bank = new Bank();
    final MessageWindowChatMemory memory = MessageWindowChatMemory.withMaxMessages(50);

    Assistant assistant(MockStreamingChatModel model) {
        return AiServices.builder(Assistant.class)
                .streamingChatModel(model)
                .chatMemory(memory)
                .tools(bank)
                .build();
    }

    static MockStreamingChatModel balanceAndTransferThen(String answer) {
        return MockStreamingChatModel.thatResponds(AiMessage.from(
                        toolCall("balance", Map.of()), toolCall("transfer", Map.of("to", "Bob", "amount", 5))))
                .thenResponds(answer);
    }

    /**
     * All events of a stream that completed normally; a stream that failed throws its failure.
     */
    static List<AiServiceStreamingEvent> events(Flow.Publisher<AiServiceStreamingEvent> publisher) throws Exception {
        List<AiServiceStreamingEvent> events = new CopyOnWriteArrayList<>();
        CompletableFuture<List<AiServiceStreamingEvent>> done = new CompletableFuture<>();
        publisher.subscribe(new Flow.Subscriber<>() {
            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                subscription.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(AiServiceStreamingEvent item) {
                events.add(item);
            }

            @Override
            public void onError(Throwable throwable) {
                done.completeExceptionally(throwable);
            }

            @Override
            public void onComplete() {
                done.complete(events);
            }
        });
        try {
            return done.get(10, SECONDS);
        } catch (ExecutionException e) {
            throw (Exception) e.getCause();
        }
    }

    @Test
    void ends_with_ToolApprovalRequestedEvent_then_resumes_with_a_publisher() throws Exception {
        MockStreamingChatModel model = balanceAndTransferThen("Done.");
        Assistant assistant = assistant(model);

        List<AiServiceStreamingEvent> suspended = events(assistant.chat("Pay Bob 5 EUR"));

        assertThat(suspended).last().isInstanceOf(ToolApprovalRequestedEvent.class);
        assertThat(suspended).noneMatch(FinalResponseEvent.class::isInstance);
        assertThat(bank.calls).isEmpty();
        ToolApprovalRequest request = ((ToolApprovalRequestedEvent) suspended.get(suspended.size() - 1)).toolApprovalRequest();

        List<AiServiceStreamingEvent> resumed = events(assistant.resume(request.approveAll()));

        assertThat(resumed).last().isInstanceOf(FinalResponseEvent.class);
        assertThat(((FinalResponseEvent) resumed.get(resumed.size() - 1))
                        .chatResponse()
                        .aiMessage()
                        .text())
                .isEqualTo("Done.");
        assertThat(bank.calls).containsExactlyInAnyOrder("balance", "transfer Bob 5");
    }

    @Test
    void a_rejected_call_does_not_run() throws Exception {
        Assistant assistant = assistant(balanceAndTransferThen("Not sent."));
        List<AiServiceStreamingEvent> suspended = events(assistant.chat("Pay Bob 5 EUR"));
        ToolApprovalRequest request = ((ToolApprovalRequestedEvent) suspended.get(suspended.size() - 1)).toolApprovalRequest();

        List<AiServiceStreamingEvent> resumed = events(assistant.resume(request.rejectAll("No.")));

        assertThat(resumed).last().isInstanceOf(FinalResponseEvent.class);
        assertThat(bank.calls).containsExactly("balance");
    }

    @Test
    void a_new_message_while_calls_wait_for_approval_fails_the_stream() throws Exception {
        Assistant assistant = assistant(balanceAndTransferThen("unused"));
        events(assistant.chat("Pay Bob 5 EUR"));

        CompletableFuture<Throwable> failure = new CompletableFuture<>();
        try {
            events(assistant.chat("Hello?"));
        } catch (Exception e) {
            failure.complete(e);
        }

        assertThat(failure).isCompletedWithValueMatching(ToolApprovalStateException.class::isInstance);
        assertThat(bank.calls).isEmpty();
    }
}
