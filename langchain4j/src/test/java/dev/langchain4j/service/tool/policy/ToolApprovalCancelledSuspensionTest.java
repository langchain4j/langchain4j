package dev.langchain4j.service.tool.policy;

import static dev.langchain4j.service.tool.policy.ToolApprovalHarness.TIMEOUT;
import static dev.langchain4j.test.mock.MockChatModel.toolCall;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.invocation.InvocationParameters;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.service.AiServiceStreamingEvent;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.Result;
import dev.langchain4j.service.tool.policy.ToolApprovalHarness.AsyncAssistant;
import dev.langchain4j.service.tool.policy.ToolApprovalHarness.ReactiveAssistant;
import dev.langchain4j.store.memory.chat.InMemoryChatMemoryStore;
import dev.langchain4j.test.mock.MockChatModel;
import dev.langchain4j.test.mock.MockStreamingChatModel;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * An invocation that is cancelled while the LLM response with the calls that wait for approval is stored: nobody gets
 * the request of the suspension, so the calls get a result that says that they were not completed, and the
 * conversation does not wait for approval.
 */
class ToolApprovalCancelledSuspensionTest {

    static final String NOT_COMPLETED = "The call was not completed: the invocation failed or was cancelled";

    static class Bank {

        final List<String> calls = new CopyOnWriteArrayList<>();

        @Tool
        String transfer(@P(name = "to") String to) {
            calls.add("transfer " + to);
            return "transferred";
        }
    }

    /**
     * Holds the first write of an LLM response with tool calls until the test releases it.
     */
    static final class HoldingStore extends InMemoryChatMemoryStore {

        final CompletableFuture<Void> writeHeld = new CompletableFuture<>();
        final CompletableFuture<Void> release = new CompletableFuture<>();

        @Override
        public CompletableFuture<Void> updateMessagesAsync(Object memoryId, List<ChatMessage> messages) {
            ChatMessage last = messages.get(messages.size() - 1);
            if (last instanceof AiMessage aiMessage && aiMessage.hasToolExecutionRequests() && writeHeld.complete(null)) {
                return release.thenCompose(ignored -> super.updateMessagesAsync(memoryId, messages));
            }
            return super.updateMessagesAsync(memoryId, messages);
        }
    }

    final Bank bank = new Bank();
    final HoldingStore store = new HoldingStore();

    <T> T assistant(Class<T> type, Object model) {
        AiServices<T> builder = AiServices.builder(type);
        if (model instanceof MockChatModel chatModel) {
            builder.chatModel(chatModel);
        } else {
            builder.streamingChatModel((MockStreamingChatModel) model);
        }
        return builder.chatMemoryProvider(memoryId -> MessageWindowChatMemory.builder()
                        .id(memoryId)
                        .maxMessages(100)
                        .chatMemoryStore(store)
                        .build())
                .tools(bank)
                .toolCallPolicy(ToolCallPolicy.requireApprovalForAll())
                .build();
    }

    @Test
    void an_async_invocation_cancelled_while_its_suspension_is_stored_leaves_nothing_waiting_for_approval()
            throws Exception {
        MockChatModel model = MockChatModel.thatResponds(AiMessage.from(toolCall("transfer", Map.of("to", "Bob"))));
        AsyncAssistant assistant = assistant(AsyncAssistant.class, model);
        CompletableFuture<Result<String>> invocation = assistant.chat("default", "Pay Bob", new InvocationParameters());
        store.writeHeld.get(TIMEOUT.toMillis(), MILLISECONDS);

        invocation.cancel(true);
        store.release.complete(null);

        assertThat(invocation).isCancelled();
        assertTheCallsGetAResultAndNothingWaits();
    }

    @Test
    void a_reactive_invocation_cancelled_while_its_suspension_is_stored_leaves_nothing_waiting_for_approval()
            throws Exception {
        MockStreamingChatModel model =
                MockStreamingChatModel.thatResponds(AiMessage.from(toolCall("transfer", Map.of("to", "Bob"))));
        ReactiveAssistant assistant = assistant(ReactiveAssistant.class, model);
        AtomicReference<Flow.Subscription> subscription = new AtomicReference<>();
        List<AiServiceStreamingEvent> events = new CopyOnWriteArrayList<>();
        assistant.chat("default", "Pay Bob", new InvocationParameters()).subscribe(new Flow.Subscriber<>() {

            @Override
            public void onSubscribe(Flow.Subscription s) {
                subscription.set(s);
                s.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(AiServiceStreamingEvent item) {
                events.add(item);
            }

            @Override
            public void onError(Throwable throwable) {}

            @Override
            public void onComplete() {}
        });
        store.writeHeld.get(TIMEOUT.toMillis(), MILLISECONDS);

        subscription.get().cancel();
        store.release.complete(null);

        assertTheCallsGetAResultAndNothingWaits();
        assertThat(events).noneMatch(AiServiceStreamingEvent.ToolApprovalRequestedEvent.class::isInstance);
    }

    private void assertTheCallsGetAResultAndNothingWaits() throws InterruptedException {
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        while (!(last(store.getMessages("default")) instanceof ToolExecutionResultMessage)
                && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        List<ChatMessage> memory = store.getMessages("default");
        assertThat(last(memory))
                .isInstanceOfSatisfying(
                        ToolExecutionResultMessage.class, result -> assertThat(result.text())
                                .isEqualTo(NOT_COMPLETED));
        assertThat(ToolApprovalMarker.suspendedRound(memory)).isEmpty();
        assertThat(bank.calls).isEmpty();
    }

    private static ChatMessage last(List<ChatMessage> messages) {
        return messages.isEmpty() ? null : messages.get(messages.size() - 1);
    }
}
