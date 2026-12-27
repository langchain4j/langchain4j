package dev.langchain4j.service.tool.policy;

import static dev.langchain4j.service.tool.policy.ToolApprovalHarness.TIMEOUT;
import static dev.langchain4j.test.mock.MockChatModel.toolCall;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.memory.ChatMemory;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.service.AiServiceStreamingEvent;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.Result;
import dev.langchain4j.test.mock.MockChatModel;
import dev.langchain4j.test.mock.MockStreamingChatModel;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Flow;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;

/**
 * How an AI Service with tool approval behaves when the asynchronous read of its chat memory throws or does not
 * complete: a failure goes to the returned future or the subscriber, and a cancel reaches the read.
 */
class ToolApprovalChatMemoryReadTest {

    interface Assistant {

        Result<String> chat(String message);

        Result<String> resume(ToolApprovalResponse response);
    }

    interface AsyncAssistant {

        CompletableFuture<Result<String>> chat(String message);

        CompletableFuture<Result<String>> resume(ToolApprovalResponse response);
    }

    interface ReactiveAssistant {

        Flow.Publisher<AiServiceStreamingEvent> chat(String message);

        Flow.Publisher<AiServiceStreamingEvent> resume(ToolApprovalResponse response);
    }

    static class Bank {

        final List<String> calls = new CopyOnWriteArrayList<>();

        @Tool(requiresApproval = true)
        String transfer(@P(name = "to") String to) {
            calls.add("transfer " + to);
            return "transferred";
        }
    }

    /**
     * A chat memory whose asynchronous read can be replaced, to make it throw or never complete.
     */
    static final class ChatMemoryWithReplaceableRead implements ChatMemory {

        final ChatMemory delegate = MessageWindowChatMemory.withMaxMessages(100);
        volatile Supplier<CompletableFuture<List<ChatMessage>>> asyncRead = delegate::messagesAsync;

        @Override
        public Object id() {
            return delegate.id();
        }

        @Override
        public void add(ChatMessage message) {
            delegate.add(message);
        }

        @Override
        public void set(Iterable<ChatMessage> messages) {
            delegate.set(messages);
        }

        @Override
        public List<ChatMessage> messages() {
            return delegate.messages();
        }

        @Override
        public CompletableFuture<Void> addAsync(List<ChatMessage> messages) {
            return delegate.addAsync(messages);
        }

        @Override
        public CompletableFuture<Void> setAsync(List<ChatMessage> messages) {
            return delegate.setAsync(messages);
        }

        @Override
        public CompletableFuture<List<ChatMessage>> messagesAsync() {
            return asyncRead.get();
        }

        @Override
        public void clear() {
            delegate.clear();
        }
    }

    final Bank bank = new Bank();
    final ChatMemoryWithReplaceableRead memory = new ChatMemoryWithReplaceableRead();

    static AiMessage transferToBob() {
        return AiMessage.from(toolCall("transfer", Map.of("to", "Bob")));
    }

    @Test
    void a_chat_memory_whose_async_read_throws_fails_the_future_of_an_async_invocation() {
        RuntimeException readFailure = new RuntimeException("the store is down");
        memory.asyncRead = () -> {
            throw readFailure;
        };
        AsyncAssistant assistant = AiServices.builder(AsyncAssistant.class)
                .chatModel(MockChatModel.thatResponds(transferToBob()))
                .chatMemory(memory)
                .tools(bank)
                .build();

        CompletableFuture<Result<String>> invocation = assistant.chat("Pay Bob");

        assertThat(invocation)
                .failsWithin(TIMEOUT)
                .withThrowableThat()
                .havingRootCause()
                .isSameAs(readFailure);
        assertThat(bank.calls).isEmpty();
    }

    @Test
    void a_chat_memory_whose_async_read_throws_fails_a_reactive_invocation_through_on_error() throws Exception {
        RuntimeException readFailure = new RuntimeException("the store is down");
        memory.asyncRead = () -> {
            throw readFailure;
        };
        ReactiveAssistant assistant = AiServices.builder(ReactiveAssistant.class)
                .streamingChatModel(MockStreamingChatModel.thatResponds(transferToBob()))
                .chatMemory(memory)
                .tools(bank)
                .build();
        CompletableFuture<Throwable> error = new CompletableFuture<>();

        assistant.chat("Pay Bob").subscribe(new Flow.Subscriber<>() {

            @Override
            public void onSubscribe(Flow.Subscription s) {
                s.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(AiServiceStreamingEvent item) {}

            @Override
            public void onError(Throwable throwable) {
                error.complete(throwable);
            }

            @Override
            public void onComplete() {}
        });

        assertThat(error.get(TIMEOUT.toMillis(), MILLISECONDS)).isSameAs(readFailure);
        assertThat(bank.calls).isEmpty();
    }

    @Test
    void cancelling_an_async_invocation_cancels_the_pending_read_of_the_chat_memory() {
        CompletableFuture<List<ChatMessage>> pendingRead = new CompletableFuture<>();
        memory.asyncRead = () -> pendingRead;
        AsyncAssistant assistant = AiServices.builder(AsyncAssistant.class)
                .chatModel(MockChatModel.thatResponds(transferToBob()))
                .chatMemory(memory)
                .tools(bank)
                .build();
        CompletableFuture<Result<String>> invocation = assistant.chat("Pay Bob");

        invocation.cancel(true);

        assertThat(pendingRead).isCancelled();
        assertThat(bank.calls).isEmpty();
    }

    @Test
    void a_reactive_resume_can_be_cancelled_while_it_reads_the_chat_memory() throws Exception {
        ToolApprovalRequest suspended = AiServices.builder(Assistant.class)
                .chatModel(MockChatModel.thatResponds(transferToBob()))
                .chatMemory(memory)
                .tools(bank)
                .build()
                .chat("Pay Bob")
                .toolApprovalRequest();
        assertThat(suspended).isNotNull();
        CompletableFuture<List<ChatMessage>> pendingRead = new CompletableFuture<>();
        memory.asyncRead = () -> pendingRead;
        ReactiveAssistant assistant = AiServices.builder(ReactiveAssistant.class)
                .streamingChatModel(MockStreamingChatModel.thatResponds(AiMessage.from("Bob is paid.")))
                .chatMemory(memory)
                .tools(bank)
                .build();
        CompletableFuture<Flow.Subscription> subscription = new CompletableFuture<>();
        List<Object> signals = new CopyOnWriteArrayList<>();

        assistant.resume(suspended.approveAll()).subscribe(new Flow.Subscriber<>() {

            @Override
            public void onSubscribe(Flow.Subscription s) {
                subscription.complete(s);
                s.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(AiServiceStreamingEvent item) {
                signals.add(item);
            }

            @Override
            public void onError(Throwable throwable) {
                signals.add(throwable);
            }

            @Override
            public void onComplete() {
                signals.add("complete");
            }
        });

        subscription.get(TIMEOUT.toMillis(), MILLISECONDS).cancel();

        assertThat(pendingRead).isCancelled();
        assertThat(signals).isEmpty();
        assertThat(bank.calls).isEmpty();
    }
}
