package dev.langchain4j.service.tool.policy;

import static dev.langchain4j.service.tool.policy.ToolApprovalHarness.TIMEOUT;
import static dev.langchain4j.test.mock.MockChatModel.toolCall;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.guardrail.ToolInputGuardrail;
import dev.langchain4j.guardrail.ToolInputGuardrailRequest;
import dev.langchain4j.guardrail.ToolInputGuardrailResult;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.model.chat.response.StreamingHandle;
import dev.langchain4j.service.AiServiceStreamingEvent;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.Result;
import dev.langchain4j.service.TokenStream;
import dev.langchain4j.test.mock.MockChatModel;
import dev.langchain4j.test.mock.MockStreamingChatModel;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * Cancelling an invocation while the tool call policy or the tool call approver decides cancels their pending
 * decision, so that they can stop their work, for example a call to a model.
 */
class ToolApprovalDecisionCancelTest {

    interface AsyncAssistant {

        CompletableFuture<Result<String>> chat(String message);

        CompletableFuture<Result<String>> resume(ToolApprovalResponse response);
    }

    interface StreamingAssistant {

        TokenStream chat(String message);

        TokenStream resume(ToolApprovalResponse response);
    }

    interface ReactiveAssistant {

        Flow.Publisher<AiServiceStreamingEvent> chat(String message);

        Flow.Publisher<AiServiceStreamingEvent> resume(ToolApprovalResponse response);
    }

    static class Bank {

        final List<String> calls = new CopyOnWriteArrayList<>();

        @Tool
        String transfer(@P(name = "to") String to) {
            calls.add("transfer " + to);
            return "transferred";
        }
    }

    /**
     * A policy whose decision stays pending.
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
    }

    /**
     * An approver whose decision stays pending.
     */
    static final class PendingApprover implements ToolCallApprover {

        final CompletableFuture<ToolCallApproverRequest> asked = new CompletableFuture<>();
        final CompletableFuture<ToolCallApproverResult> decision = new CompletableFuture<>();

        @Override
        public ToolCallApproverResult decide(ToolCallApproverRequest request) {
            throw new UnsupportedOperationException("decides without blocking only");
        }

        @Override
        public CompletableFuture<ToolCallApproverResult> decideAsync(ToolCallApproverRequest request) {
            asked.complete(request);
            return decision;
        }
    }

    final Bank bank = new Bank();

    <T> AiServices<T> builder(Class<T> type) {
        return AiServices.builder(type)
                .chatMemory(MessageWindowChatMemory.withMaxMessages(100))
                .tools(bank);
    }

    static AiMessage transferToBob() {
        return AiMessage.from(toolCall("transfer", Map.of("to", "Bob")));
    }

    @Test
    void cancelling_an_async_invocation_cancels_the_pending_decision_of_the_policy() throws Exception {
        PendingPolicy policy = new PendingPolicy();
        AsyncAssistant assistant = builder(AsyncAssistant.class)
                .chatModel(MockChatModel.thatResponds(transferToBob()))
                .toolCallPolicy(policy)
                .build();
        CompletableFuture<Result<String>> invocation = assistant.chat("Pay Bob");
        policy.asked.get(TIMEOUT.toMillis(), MILLISECONDS);

        invocation.cancel(true);

        // a cancel that comes while the decision is being asked for reaches it on the asking thread
        assertThat(policy.decision).failsWithin(TIMEOUT).withThrowableOfType(CancellationException.class);
        assertThat(policy.decision).isCancelled();
        assertThat(bank.calls).isEmpty();
    }

    @Test
    void cancelling_an_async_invocation_cancels_the_pending_decision_of_the_approver() throws Exception {
        PendingApprover approver = new PendingApprover();
        AsyncAssistant assistant = builder(AsyncAssistant.class)
                .chatModel(MockChatModel.thatResponds(transferToBob()))
                .toolCallPolicy(ToolCallPolicy.requireApprovalForAll())
                .toolCallApprover(approver)
                .build();
        CompletableFuture<Result<String>> invocation = assistant.chat("Pay Bob");
        approver.asked.get(TIMEOUT.toMillis(), MILLISECONDS);

        invocation.cancel(true);

        // a cancel that comes while the decision is being asked for reaches it on the asking thread
        assertThat(approver.decision).failsWithin(TIMEOUT).withThrowableOfType(CancellationException.class);
        assertThat(approver.decision).isCancelled();
        assertThat(bank.calls).isEmpty();
    }

    @Test
    void cancelling_a_token_stream_cancels_the_pending_decision_of_the_policy() throws Exception {
        PendingPolicy policy = new PendingPolicy();
        StreamingAssistant assistant = builder(StreamingAssistant.class)
                .streamingChatModel(MockStreamingChatModel.thatResponds(transferToBob()))
                .toolCallPolicy(policy)
                .build();
        AtomicReference<StreamingHandle> handle = new AtomicReference<>();
        assistant
                .chat("Pay Bob")
                .onPartialResponse(ignored -> {})
                .onPartialToolCallWithContext((call, context) -> handle.set(context.streamingHandle()))
                .onCompleteResponse(ignored -> {})
                .onToolApprovalRequested(ignored -> {})
                .onError(ignored -> {})
                .start();
        policy.asked.get(TIMEOUT.toMillis(), MILLISECONDS);

        handle.get().cancel();

        // a cancel that comes while the decision is being asked for reaches it on the asking thread
        assertThat(policy.decision).failsWithin(TIMEOUT).withThrowableOfType(CancellationException.class);
        assertThat(policy.decision).isCancelled();
        assertThat(bank.calls).isEmpty();
    }

    @Test
    void cancelling_a_reactive_invocation_cancels_the_pending_decision_of_the_policy() throws Exception {
        PendingPolicy policy = new PendingPolicy();
        ReactiveAssistant assistant = builder(ReactiveAssistant.class)
                .streamingChatModel(MockStreamingChatModel.thatResponds(transferToBob()))
                .toolCallPolicy(policy)
                .build();
        AtomicReference<Flow.Subscription> subscription = new AtomicReference<>();
        assistant.chat("Pay Bob").subscribe(new Flow.Subscriber<>() {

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

        // a cancel that comes while the decision is being asked for reaches it on the asking thread
        assertThat(policy.decision).failsWithin(TIMEOUT).withThrowableOfType(CancellationException.class);
        assertThat(policy.decision).isCancelled();
        assertThat(bank.calls).isEmpty();
    }

    @Test
    void cancelling_a_token_stream_cancels_the_pending_decision_of_the_approver() throws Exception {
        PendingApprover approver = new PendingApprover();
        StreamingAssistant assistant = builder(StreamingAssistant.class)
                .streamingChatModel(MockStreamingChatModel.thatResponds(transferToBob()))
                .toolCallPolicy(ToolCallPolicy.requireApprovalForAll())
                .toolCallApprover(approver)
                .build();
        AtomicReference<StreamingHandle> handle = new AtomicReference<>();
        assistant
                .chat("Pay Bob")
                .onPartialResponse(ignored -> {})
                .onPartialToolCallWithContext((call, context) -> handle.set(context.streamingHandle()))
                .onCompleteResponse(ignored -> {})
                .onToolApprovalRequested(ignored -> {})
                .onError(ignored -> {})
                .start();
        approver.asked.get(TIMEOUT.toMillis(), MILLISECONDS);

        handle.get().cancel();

        // a cancel that comes while the decision is being asked for reaches it on the asking thread
        assertThat(approver.decision).failsWithin(TIMEOUT).withThrowableOfType(CancellationException.class);
        assertThat(approver.decision).isCancelled();
        assertThat(bank.calls).isEmpty();
    }

    @Test
    void cancelling_a_reactive_invocation_cancels_the_pending_decision_of_the_approver() throws Exception {
        PendingApprover approver = new PendingApprover();
        ReactiveAssistant assistant = builder(ReactiveAssistant.class)
                .streamingChatModel(MockStreamingChatModel.thatResponds(transferToBob()))
                .toolCallPolicy(ToolCallPolicy.requireApprovalForAll())
                .toolCallApprover(approver)
                .build();
        AtomicReference<Flow.Subscription> subscription = new AtomicReference<>();
        assistant.chat("Pay Bob").subscribe(new Flow.Subscriber<>() {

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
        approver.asked.get(TIMEOUT.toMillis(), MILLISECONDS);

        subscription.get().cancel();

        // a cancel that comes while the decision is being asked for reaches it on the asking thread
        assertThat(approver.decision).failsWithin(TIMEOUT).withThrowableOfType(CancellationException.class);
        assertThat(approver.decision).isCancelled();
        assertThat(bank.calls).isEmpty();
    }

    @Test
    void cancelling_an_async_invocation_cancels_a_pending_input_guardrail_that_runs_before_the_policy() throws Exception {
        CompletableFuture<ToolInputGuardrailRequest> guardrailAsked = new CompletableFuture<>();
        CompletableFuture<ToolInputGuardrailResult> guardrailResult = new CompletableFuture<>();
        ToolInputGuardrail pendingGuardrail = new ToolInputGuardrail() {

            @Override
            public ToolInputGuardrailResult validate(ToolInputGuardrailRequest request) {
                throw new UnsupportedOperationException("validates without blocking only");
            }

            @Override
            public CompletableFuture<ToolInputGuardrailResult> validateAsync(ToolInputGuardrailRequest request) {
                guardrailAsked.complete(request);
                return guardrailResult;
            }
        };
        AsyncAssistant assistant = builder(AsyncAssistant.class)
                .chatModel(MockChatModel.thatResponds(transferToBob()))
                .toolCallPolicy(ToolCallPolicy.requireApprovalForAll())
                .toolInputGuardrails(pendingGuardrail)
                .build();
        CompletableFuture<Result<String>> invocation = assistant.chat("Pay Bob");
        guardrailAsked.get(TIMEOUT.toMillis(), MILLISECONDS);

        invocation.cancel(true);

        assertThat(guardrailResult).failsWithin(TIMEOUT).withThrowableOfType(CancellationException.class);
        assertThat(guardrailResult).isCancelled();
        assertThat(bank.calls).isEmpty();
    }
}
