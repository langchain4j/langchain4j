package dev.langchain4j.service.tool.policy;

import static dev.langchain4j.service.tool.policy.ToolApprovalHarness.TIMEOUT;
import static dev.langchain4j.test.mock.MockChatModel.toolCall;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.InstanceOfAssertFactories.type;
import static org.awaitility.Awaitility.await;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.invocation.InvocationParameters;
import dev.langchain4j.observability.api.listener.AiServiceCancelledListener;
import dev.langchain4j.observability.api.listener.AiServiceCompletedListener;
import dev.langchain4j.observability.api.listener.AiServiceErrorListener;
import dev.langchain4j.observability.api.listener.AiServiceStartedListener;
import dev.langchain4j.observability.api.listener.ToolCallDecidedListener;
import dev.langchain4j.service.AiServiceStreamingEvent;
import dev.langchain4j.service.AiServiceStreamingEvent.ToolApprovalRequestedEvent;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.tool.policy.ToolApprovalChatMemoryReadTest.ChatMemoryWithReplaceableRead;
import dev.langchain4j.service.tool.policy.ToolApprovalHarness.AsyncAssistant;
import dev.langchain4j.service.tool.policy.ToolApprovalHarness.End;
import dev.langchain4j.service.tool.policy.ToolApprovalHarness.ReactiveAssistant;
import dev.langchain4j.service.tool.policy.ToolApprovalHarness.StreamingAssistant;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.service.Result;
import dev.langchain4j.service.TokenStream;
import dev.langchain4j.store.memory.chat.InMemoryChatMemoryStore;
import dev.langchain4j.test.mock.MockChatModel;
import dev.langchain4j.test.mock.MockStreamingChatModel;
import dev.langchain4j.service.tool.policy.ToolApprovalStateException.Kind;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * Cancelling an invocation that is deciding about a round, or a resume whose approved calls run, in the asynchronous,
 * reactive and {@code TokenStream} modes: no further tool and no further LLM call starts, nothing is left waiting for an approval nobody
 * was asked for, and the calls that ran do not run again.
 */
class ToolApprovalCancellationTest {

    static class Bank {

        final List<String> calls = new CopyOnWriteArrayList<>();
        final CountDownLatch transferStarted = new CountDownLatch(1);
        final CountDownLatch transferMayEnd = new CountDownLatch(1);
        final CountDownLatch transferEnded = new CountDownLatch(1);

        @Tool
        String balance() {
            calls.add("balance");
            return "100 EUR";
        }

        @Tool(requiresApproval = true)
        String transfer(@P(name = "to") String to) throws InterruptedException {
            calls.add("transfer " + to);
            transferStarted.countDown();
            transferMayEnd.await(TIMEOUT.toMillis(), MILLISECONDS);
            transferEnded.countDown();
            return "transferred";
        }
    }

    /**
     * A policy whose decision the test gives, once it was asked.
     */
    static final class PendingPolicy implements ToolCallPolicy {

        final CompletableFuture<ToolCallPolicyRequest> asked = new CompletableFuture<>();
        final CompletableFuture<ToolCallPolicyResult> decision = new CompletableFuture<>();

        @Override
        public ToolCallPolicyResult decide(ToolCallPolicyRequest request) {
            throw new UnsupportedOperationException("decides without blocking only");
        }

        @Override
        public CompletableFuture<ToolCallPolicyResult> decideAsync(ToolCallPolicyRequest request) {
            asked.complete(request);
            return decision;
        }

        void requireApprovalForAll() throws Exception {
            ToolCallPolicyRequest request = asked.get(TIMEOUT.toMillis(), MILLISECONDS);
            decision.complete(ToolCallPolicyResult.from(request.toolCalls().stream()
                    .map(call -> ToolCallPolicyDecision.requireApproval())
                    .toList()));
        }
    }

    final Bank bank = new Bank();
    /**
     * A chat memory store that holds one of its next reads, chosen with {@link #holdRead(int)}, until the test releases
     * it.
     */
    static final class HoldingStore extends InMemoryChatMemoryStore {

        private final AtomicInteger readsBeforeHold = new AtomicInteger(-1);
        private volatile CompletableFuture<Void> release;
        final CountDownLatch readHeld = new CountDownLatch(1);

        /**
         * Holds the read after the next {@code readsToSkip} reads.
         */
        CompletableFuture<Void> holdRead(int readsToSkip) {
            release = new CompletableFuture<>();
            readsBeforeHold.set(readsToSkip);
            return release;
        }

        @Override
        public CompletableFuture<List<ChatMessage>> getMessagesAsync(Object memoryId) {
            if (readsBeforeHold.getAndDecrement() != 0) {
                return super.getMessagesAsync(memoryId);
            }
            readHeld.countDown();
            return release.thenCompose(ignored -> super.getMessagesAsync(memoryId));
        }
    }

    private final List<String> lifecycle = new CopyOnWriteArrayList<>();
    final HoldingStore store = new HoldingStore();

    <T> T assistant(Class<T> type, Object model, ToolCallPolicy policy) {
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
                .registerListener((AiServiceStartedListener) event -> lifecycle.add("started"))
                .registerListener((AiServiceCompletedListener) event -> lifecycle.add("completed"))
                .registerListener((AiServiceCancelledListener) event -> lifecycle.add("canceled"))
                .registerListener((AiServiceErrorListener) event -> lifecycle.add("error"))
                .tools(bank)
                .toolCallPolicy(policy)
                .build();
    }

    @Test
    void cancelling_an_async_invocation_while_the_policy_decides_leaves_nothing_waiting_for_approval() throws Exception {
        MockChatModel model = MockChatModel.thatResponds(
                AiMessage.from(toolCall("balance", Map.of()), toolCall("transfer", Map.of("to", "Bob"))));
        PendingPolicy policy = new PendingPolicy();
        AsyncAssistant assistant = assistant(AsyncAssistant.class, model, policy);
        CompletableFuture<Result<String>> invocation = assistant.chat("default", "Pay Bob", new InvocationParameters());
        policy.asked.get(TIMEOUT.toMillis(), MILLISECONDS);

        invocation.cancel(true);
        policy.requireApprovalForAll();

        assertThat(invocation).isCancelled();
        assertThat(bank.calls).isEmpty();
        // nobody got the request of this suspension, so the conversation must not wait for an answer to it
        assertThat(ToolApprovalMarker.suspendedRound(store.getMessages("default"))).isEmpty();
    }

    @Test
    void cancelling_a_reactive_invocation_while_the_policy_decides_leaves_nothing_waiting_for_approval()
            throws Exception {
        MockStreamingChatModel model = MockStreamingChatModel.thatResponds(
                AiMessage.from(toolCall("balance", Map.of()), toolCall("transfer", Map.of("to", "Bob"))));
        PendingPolicy policy = new PendingPolicy();
        ReactiveAssistant assistant = assistant(ReactiveAssistant.class, model, policy);
        AtomicReference<Flow.Subscription> subscription = new AtomicReference<>();
        assistant.chat("default", "Pay Bob", new InvocationParameters()).subscribe(new Flow.Subscriber<>() {

            @Override
            public void onSubscribe(Flow.Subscription s) {
                subscription.set(s);
                s.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(AiServiceStreamingEvent item) {}

            @Override
            public void onError(Throwable throwable) {}

            @Override
            public void onComplete() {}
        });
        policy.asked.get(TIMEOUT.toMillis(), MILLISECONDS);

        subscription.get().cancel();
        policy.requireApprovalForAll();

        assertThat(bank.calls).isEmpty();
        assertThat(ToolApprovalMarker.suspendedRound(store.getMessages("default"))).isEmpty();
    }

    @Test
    void an_async_resume_cancelled_while_an_approved_call_runs_calls_the_llm_no_more_and_does_not_run_the_call_again()
            throws Exception {
        MockChatModel model = MockChatModel.thatResponds(
                AiMessage.from(toolCall("transfer", Map.of("to", "Bob"))), AiMessage.from("Done."));
        AsyncAssistant assistant = assistant(AsyncAssistant.class, model, null);
        ToolApprovalResponse approval = assistant.chat("default", "Pay Bob", new InvocationParameters())
                .get(TIMEOUT.toMillis(), MILLISECONDS)
                .toolApprovalRequest()
                .approveAll();

        CompletableFuture<Result<String>> resume = assistant.resume("default", approval, new InvocationParameters());
        assertThat(bank.transferStarted.await(TIMEOUT.toMillis(), MILLISECONDS)).isTrue();
        resume.cancel(true);
        resume.cancel(true);
        bank.transferMayEnd.countDown();
        assertThat(bank.transferEnded.await(TIMEOUT.toMillis(), MILLISECONDS)).isTrue();

        assertThat(resume).isCancelled();
        assertTheCallGetsAResult();
        assertThat(lifecycle).containsExactly("started", "completed", "started", "canceled");
        assertThat(model.requests()).hasSize(1);

        // the approved call ran once: a second resume with the same answer finds nothing to resume
        assertThat(assistant.resume("default", approval, new InvocationParameters()))
                .failsWithin(TIMEOUT)
                .withThrowableOfType(ExecutionException.class)
                .havingCause()
                .isExactlyInstanceOf(ToolApprovalStateException.class)
                .withMessageContaining("Nothing to resume");
        assertThat(bank.calls).containsExactly("transfer Bob");
        assertThat(model.requests()).hasSize(1);
    }

    @Test
    void a_reactive_resume_cancelled_while_an_approved_call_runs_calls_the_llm_no_more_and_does_not_run_the_call_again()
            throws Exception {
        MockStreamingChatModel model = MockStreamingChatModel.thatResponds(
                AiMessage.from(toolCall("transfer", Map.of("to", "Bob"))), AiMessage.from("Done."));
        ReactiveAssistant assistant = assistant(ReactiveAssistant.class, model, null);
        ToolApprovalResponse approval = lastEvent(assistant.chat("default", "Pay Bob", new InvocationParameters()), null)
                .get(TIMEOUT.toMillis(), MILLISECONDS)
                .toolApprovalRequest()
                .approveAll();

        AtomicReference<Flow.Subscription> subscription = new AtomicReference<>();
        var delivery = lastEvent(assistant.resume("default", approval, new InvocationParameters()), subscription);
        assertThat(bank.transferStarted.await(TIMEOUT.toMillis(), MILLISECONDS)).isTrue();
        subscription.get().cancel();
        subscription.get().cancel();
        bank.transferMayEnd.countDown();
        assertThat(bank.transferEnded.await(TIMEOUT.toMillis(), MILLISECONDS)).isTrue();

        assertTheCallGetsAResult();
        assertThat(delivery).isNotDone();
        assertThat(lifecycle).containsExactly("started", "completed", "started", "canceled");
        assertThat(model.requests()).hasSize(1);

        // the approved call ran once: a second resume with the same answer finds nothing to resume
        assertThat(lastEvent(assistant.resume("default", approval, new InvocationParameters()), null))
                .failsWithin(TIMEOUT)
                .withThrowableOfType(ExecutionException.class)
                .havingCause()
                .isExactlyInstanceOf(ToolApprovalStateException.class)
                .withMessageContaining("Nothing to resume");
        assertThat(bank.calls).containsExactly("transfer Bob");
        assertThat(model.requests()).hasSize(1);
    }

    @Test
    void canceling_an_async_resume_during_the_pre_check_leaves_the_read_and_suspension_available() throws Exception {
        var memory = new ChatMemoryWithReplaceableRead();
        var model = MockChatModel.thatResponds(
                AiMessage.from(toolCall("transfer", Map.of("to", "Bob"))), AiMessage.from("Done."));
        var assistant = AiServices.builder(AsyncAssistant.class)
                .chatModel(model)
                .chatMemoryProvider(id -> memory)
                .registerListener((AiServiceStartedListener) event -> lifecycle.add("started"))
                .registerListener((AiServiceCompletedListener) event -> lifecycle.add("completed"))
                .registerListener((AiServiceCancelledListener) event -> lifecycle.add("canceled"))
                .registerListener((AiServiceErrorListener) event -> lifecycle.add("error"))
                .tools(bank)
                .build();
        var approval = assistant.chat("default", "Pay Bob", new InvocationParameters())
                .get(TIMEOUT.toMillis(), MILLISECONDS)
                .toolApprovalRequest()
                .approveAll();
        var suspended = memory.messages();
        var sharedRead = new CompletableFuture<List<ChatMessage>>();
        var readStarted = new CompletableFuture<Void>();
        memory.asyncRead = () -> {
            readStarted.complete(null);
            return sharedRead;
        };

        var resume = assistant.resume("default", approval, new InvocationParameters());
        assertThat(readStarted).succeedsWithin(TIMEOUT);
        // The pre-check must leave the claim available even before cancellation.
        ToolRoundDecider.whileClaimed(approval, () -> resume.cancel(true));

        assertThat(resume).isCancelled();
        assertThat(sharedRead).isNotDone();
        assertThat(lifecycle).containsExactly("started", "completed");
        assertThat(bank.calls).isEmpty();
        memory.asyncRead = memory.delegate::messagesAsync;
        bank.transferMayEnd.countDown();
        var retry = ToolApprovalHarness.async(() -> assistant.resume("default", approval, new InvocationParameters()));
        assertThat(retry.answer()).isEqualTo("Done.");
        sharedRead.complete(suspended);
        assertThat(bank.calls).containsExactly("transfer Bob");
        assertThat(model.requests()).hasSize(2);
    }

    @Test
    void an_async_resume_cancelled_while_it_holds_the_suspension_lets_a_later_resume_run_the_calls() throws Exception {
        MockChatModel model = MockChatModel.thatResponds(
                AiMessage.from(toolCall("transfer", Map.of("to", "Bob"))), AiMessage.from("Done."));
        AsyncAssistant assistant = assistant(AsyncAssistant.class, model, null);
        ToolApprovalResponse approval = assistant.chat("default", "Pay Bob", new InvocationParameters())
                .get(TIMEOUT.toMillis(), MILLISECONDS)
                .toolApprovalRequest()
                .approveAll();
        bank.transferMayEnd.countDown();
        // The first read rejects stale approvals. The runner holds the claim during the second read.
        CompletableFuture<Void> release = store.holdRead(1);

        CompletableFuture<Result<String>> resume = assistant.resume("default", approval, new InvocationParameters());
        assertThat(store.readHeld.await(TIMEOUT.toMillis(), MILLISECONDS)).isTrue();
        assertThat(ToolApprovalHarness.async(() -> assistant.resume("default", approval, new InvocationParameters()))
                        .failure())
                .isExactlyInstanceOf(ToolApprovalStateException.class)
                .hasMessageContaining("Another resume")
                .asInstanceOf(type(ToolApprovalStateException.class))
                .extracting(ToolApprovalStateException::kind)
                .isEqualTo(Kind.RESUME_IN_PROGRESS);
        resume.cancel(true);
        release.complete(null);

        assertThat(resume).isCancelled();
        assertThat(bank.calls).isEmpty();
        End later = ToolApprovalHarness.async(() -> assistant.resume("default", approval, new InvocationParameters()));
        assertThat(later.answer()).isEqualTo("Done.");
        assertThat(bank.calls).containsExactly("transfer Bob");
    }

    @Test
    void canceling_before_the_publisher_resume_starts_skips_events_and_a_late_cancel_after_completion_is_ignored()
            throws Exception {
        var model = MockStreamingChatModel.thatResponds(
                AiMessage.from(toolCall("transfer", Map.of("to", "Bob"))), AiMessage.from("Done."));
        var assistant = assistant(ReactiveAssistant.class, model, null);
        var approval = lastEvent(assistant.chat("default", "Pay Bob", new InvocationParameters()), null)
                .get(TIMEOUT.toMillis(), MILLISECONDS)
                .toolApprovalRequest()
                .approveAll();
        var release = store.holdRead(0);
        var subscription = new AtomicReference<Flow.Subscription>();
        var canceled = lastEvent(assistant.resume("default", approval, new InvocationParameters()), subscription);
        assertThat(store.readHeld.await(TIMEOUT.toMillis(), MILLISECONDS)).isTrue();
        subscription.get().cancel();
        release.complete(null);
        assertThat(lifecycle).containsExactly("started", "completed");
        assertThat(canceled).isNotDone();
        assertThat(bank.calls).isEmpty();
        bank.transferMayEnd.countDown();
        var retry = collectLastEvent(assistant.resume("default", approval, new InvocationParameters()), subscription);
        assertThat(retry).succeedsWithin(TIMEOUT);
        subscription.get().cancel();
        assertThat(lifecycle).containsExactly("started", "completed", "started", "completed");
    }

    @Test
    void a_reactive_resume_cancelled_while_it_holds_the_suspension_lets_a_later_resume_run_the_calls() throws Exception {
        MockStreamingChatModel model = MockStreamingChatModel.thatResponds(
                AiMessage.from(toolCall("transfer", Map.of("to", "Bob"))), AiMessage.from("Done."));
        ReactiveAssistant assistant = assistant(ReactiveAssistant.class, model, null);
        ToolApprovalResponse approval = lastEvent(assistant.chat("default", "Pay Bob", new InvocationParameters()), null)
                .get(TIMEOUT.toMillis(), MILLISECONDS)
                .toolApprovalRequest()
                .approveAll();
        bank.transferMayEnd.countDown();
        // the first read checks the suspension before the stream starts, the second one is the resume's
        CompletableFuture<Void> release = store.holdRead(1);

        AtomicReference<Flow.Subscription> subscription = new AtomicReference<>();
        lastEvent(assistant.resume("default", approval, new InvocationParameters()), subscription);
        assertThat(store.readHeld.await(TIMEOUT.toMillis(), MILLISECONDS)).isTrue();
        assertThat(ToolApprovalHarness.reactive(
                                () -> assistant.resume("default", approval, new InvocationParameters()))
                        .failure())
                .isExactlyInstanceOf(ToolApprovalStateException.class)
                .hasMessageContaining("Another resume")
                .asInstanceOf(type(ToolApprovalStateException.class))
                .extracting(ToolApprovalStateException::kind)
                .isEqualTo(Kind.RESUME_IN_PROGRESS);
        subscription.get().cancel();
        release.complete(null);

        assertThat(bank.calls).isEmpty();
        End later =
                ToolApprovalHarness.reactive(() -> assistant.resume("default", approval, new InvocationParameters()));
        assertThat(later.answer()).isEqualTo("Done.");
        assertThat(bank.calls).containsExactly("transfer Bob");
    }

    @Test
    void cancelling_a_token_stream_while_the_policy_decides_leaves_nothing_waiting_for_approval() throws Exception {
        MockStreamingChatModel model = MockStreamingChatModel.thatResponds(
                AiMessage.from(toolCall("balance", Map.of()), toolCall("transfer", Map.of("to", "Bob"))));
        PendingPolicy policy = new PendingPolicy();
        StreamingAssistant assistant = assistant(StreamingAssistant.class, model, policy);
        List<Object> callbacks = new CopyOnWriteArrayList<>();
        TokenStream tokenStream = assistant
                .chat("default", "Pay Bob", new InvocationParameters())
                .onToolApprovalRequested(callbacks::add)
                .onCompleteResponse(callbacks::add)
                .onError(callbacks::add);
        tokenStream.start();
        policy.asked.get(TIMEOUT.toMillis(), MILLISECONDS);

        tokenStream.cancel();
        policy.requireApprovalForAll();

        assertThat(bank.calls).isEmpty();
        assertThat(callbacks).isEmpty();
        // nobody got the request of this suspension, so the conversation must not wait for an answer to it
        assertThat(ToolApprovalMarker.suspendedRound(store.getMessages("default"))).isEmpty();
    }

    @Test
    void a_token_stream_resume_cancelled_while_an_approved_call_runs_calls_the_llm_no_more_and_does_not_run_the_call_again()
            throws Exception {
        MockStreamingChatModel model = MockStreamingChatModel.thatResponds(
                AiMessage.from(toolCall("transfer", Map.of("to", "Bob"))), AiMessage.from("Done."));
        StreamingAssistant assistant = assistant(StreamingAssistant.class, model, null);
        ToolApprovalResponse approval = ToolApprovalHarness.tokenStream(
                        () -> assistant.chat("default", "Pay Bob", new InvocationParameters()))
                .suspension()
                .approveAll();
        List<Object> callbacks = new CopyOnWriteArrayList<>();
        TokenStream resume = assistant
                .resume("default", approval, new InvocationParameters())
                .onToolApprovalRequested(callbacks::add)
                .onCompleteResponse(callbacks::add)
                .onError(callbacks::add);

        // start() runs the approved call on the thread that calls it
        CompletableFuture<Void> started = CompletableFuture.runAsync(resume::start);
        assertThat(bank.transferStarted.await(TIMEOUT.toMillis(), MILLISECONDS)).isTrue();
        resume.cancel();
        bank.transferMayEnd.countDown();
        assertThat(started).succeedsWithin(TIMEOUT);

        assertTheCallGetsAResult();
        assertThat(model.requests()).hasSize(1);
        assertThat(callbacks).isEmpty();

        // the approved call ran once: a second resume with the same answer finds nothing to resume
        assertThat(ToolApprovalHarness.tokenStream(
                                () -> assistant.resume("default", approval, new InvocationParameters()))
                        .failure())
                .isExactlyInstanceOf(ToolApprovalStateException.class)
                .hasMessageContaining("Nothing to resume");
        assertThat(bank.calls).containsExactly("transfer Bob");
        assertThat(model.requests()).hasSize(1);
    }

    @Test
    void a_token_stream_resume_cancelled_before_its_approved_call_starts_does_not_run_it_and_gives_it_a_result() {
        MockStreamingChatModel model = MockStreamingChatModel.thatResponds(
                AiMessage.from(toolCall("transfer", Map.of("to", "Bob"))), AiMessage.from("Done."));
        AtomicReference<TokenStream> resumeToCancel = new AtomicReference<>();
        StreamingAssistant assistant = AiServices.builder(StreamingAssistant.class)
                .streamingChatModel(model)
                .chatMemoryProvider(memoryId -> MessageWindowChatMemory.builder()
                        .id(memoryId)
                        .maxMessages(100)
                        .chatMemoryStore(store)
                        .build())
                .tools(bank)
                // told that the call was approved once the resume took the suspension off, before the call runs
                .registerListener((ToolCallDecidedListener) event -> {
                    TokenStream resume = resumeToCancel.get();
                    if (resume != null) {
                        resume.cancel();
                    }
                })
                .build();
        ToolApprovalResponse approval = ToolApprovalHarness.tokenStream(
                        () -> assistant.chat("default", "Pay Bob", new InvocationParameters()))
                .suspension()
                .approveAll();
        List<Object> callbacks = new CopyOnWriteArrayList<>();
        TokenStream resume = assistant
                .resume("default", approval, new InvocationParameters())
                .onToolApprovalRequested(callbacks::add)
                .onCompleteResponse(callbacks::add)
                .onError(callbacks::add);
        resumeToCancel.set(resume);

        resume.start();

        assertTheCallGetsAResult();
        assertThat(bank.calls).isEmpty();
        assertThat(callbacks).isEmpty();
        assertThat(model.requests()).hasSize(1);
        List<ChatMessage> messages = store.getMessages("default");
        assertThat(ToolApprovalMarker.suspendedRound(messages)).isEmpty();
        assertThat(messages.get(messages.size() - 2)).isInstanceOf(AiMessage.class);
        assertThat(messages.get(messages.size() - 1))
                .asInstanceOf(type(ToolExecutionResultMessage.class))
                .extracting(ToolExecutionResultMessage::text)
                .isEqualTo("The call was not completed: the invocation failed or was cancelled");
    }

    /**
     * Waits until the chat memory no longer ends with the resumed reply, whose single call must then have a result:
     * once a cancelled resume ends, no call is left without one.
     */
    private void assertTheCallGetsAResult() {
        await().atMost(TIMEOUT).untilAsserted(() -> {
            List<ChatMessage> messages = store.getMessages("default");
            assertThat(messages.get(messages.size() - 1)).isInstanceOf(ToolExecutionResultMessage.class);
            assertThat(messages.get(messages.size() - 2)).isInstanceOf(AiMessage.class);
        });
    }

    /**
     * Subscribes to a reactive invocation; the future completes with its last event, which must be a suspension.
     */
    private static CompletableFuture<ToolApprovalRequestedEvent> lastEvent(
            Flow.Publisher<AiServiceStreamingEvent> publisher, AtomicReference<Flow.Subscription> subscription) {
        return collectLastEvent(publisher, subscription).thenApply(ToolApprovalRequestedEvent.class::cast);
    }

    private static CompletableFuture<AiServiceStreamingEvent> collectLastEvent(
            Flow.Publisher<AiServiceStreamingEvent> publisher, AtomicReference<Flow.Subscription> subscription) {
        var end = new CompletableFuture<AiServiceStreamingEvent>();
        publisher.subscribe(new Flow.Subscriber<>() {

            private AiServiceStreamingEvent last;

            @Override
            public void onSubscribe(Flow.Subscription s) {
                if (subscription != null) {
                    subscription.set(s);
                }
                s.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(AiServiceStreamingEvent item) {
                last = item;
            }

            @Override
            public void onError(Throwable throwable) {
                end.completeExceptionally(throwable);
            }

            @Override
            public void onComplete() {
                end.complete(last);
            }
        });
        return end;
    }
}
