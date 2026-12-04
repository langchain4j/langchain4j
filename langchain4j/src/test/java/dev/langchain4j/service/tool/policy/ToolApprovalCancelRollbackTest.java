package dev.langchain4j.service.tool.policy;

import static dev.langchain4j.test.mock.MockChatModel.toolCall;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.agent.tool.CompensateFor;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.model.chat.response.StreamingHandle;
import dev.langchain4j.service.AiServiceStreamingEvent;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.TokenStream;
import dev.langchain4j.service.tool.ToolExecution;
import dev.langchain4j.test.mock.MockStreamingChatModel;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * Streaming invocations with a tool call policy that are cancelled while a round is decided or starts: the compensable
 * tools that ran are rolled back, as after a cancel at any other point.
 */
class ToolApprovalCancelRollbackTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(10);

    interface Assistant {

        TokenStream chat(String message);
    }

    interface ReactiveAssistant {

        Flow.Publisher<AiServiceStreamingEvent> chat(String message);
    }

    public static class Bank {

        final List<String> log = new CopyOnWriteArrayList<>();
        final CompletableFuture<Void> uncredited = new CompletableFuture<>();

        @Tool
        String credit(@P(name = "amount") int amount) {
            log.add("credit " + amount);
            return "credited";
        }

        @CompensateFor("credit")
        void uncredit(ToolExecution execution) {
            log.add("uncredit " + execution.request().arguments());
            uncredited.complete(null);
        }

        @Tool
        String withdraw() {
            log.add("withdraw");
            return "withdrawn";
        }
    }

    /**
     * Allows the calls of the first round at once, and holds its decision about the second round until the test gives
     * it.
     */
    static final class SecondRoundPendingPolicy implements ToolCallPolicy {

        final CompletableFuture<ToolCallPolicyRequest> secondRoundAsked = new CompletableFuture<>();
        final CompletableFuture<ToolCallPolicyResult> secondRound = new CompletableFuture<>();
        private final AtomicInteger rounds = new AtomicInteger();

        @Override
        public ToolCallPolicyResult decide(ToolCallPolicyRequest request) {
            throw new UnsupportedOperationException("decides without blocking only");
        }

        @Override
        public CompletableFuture<ToolCallPolicyResult> decideAsync(ToolCallPolicyRequest request) {
            if (rounds.incrementAndGet() == 1) {
                return CompletableFuture.completedFuture(allowAll(request));
            }
            secondRoundAsked.complete(request);
            return secondRound;
        }

        @Override
        public boolean canRequireApproval() {
            return false;
        }

        static ToolCallPolicyResult allowAll(ToolCallPolicyRequest request) {
            return ToolCallPolicyResult.from(request.toolCalls().stream()
                    .map(call -> ToolCallPolicyDecision.allow())
                    .toList());
        }
    }

    @Test
    void cancelling_while_the_policy_decides_rolls_back_the_calls_of_the_earlier_rounds() throws Exception {
        Bank bank = new Bank();
        MockStreamingChatModel model = MockStreamingChatModel.thatResponds(
                AiMessage.from(toolCall("credit", Map.of("amount", 10))),
                AiMessage.from(toolCall("withdraw", Map.of())),
                AiMessage.from("Not reached."));
        SecondRoundPendingPolicy policy = new SecondRoundPendingPolicy();
        Assistant assistant = AiServices.builder(Assistant.class)
                .streamingChatModel(model)
                .chatMemory(MessageWindowChatMemory.withMaxMessages(100))
                .tools(bank)
                .toolCallPolicy(policy)
                .compensateOnToolErrors(true)
                .build();
        AtomicReference<StreamingHandle> handle = new AtomicReference<>();

        assistant
                .chat("Credit, then withdraw")
                .onPartialResponse(ignored -> {})
                .onPartialToolCallWithContext((call, context) -> handle.set(context.streamingHandle()))
                .onCompleteResponse(ignored -> {})
                .onError(ignored -> {})
                .start();
        policy.secondRoundAsked.get(TIMEOUT.toMillis(), MILLISECONDS);
        handle.get().cancel();
        policy.secondRound.complete(SecondRoundPendingPolicy.allowAll(policy.secondRoundAsked.get()));
        bank.uncredited.get(TIMEOUT.toMillis(), MILLISECONDS); // the rollback runs on the response executor

        assertThat(bank.log).containsExactly("credit 10", "uncredit {\"amount\":10}");
        assertThat(model.requests()).hasSize(2);
    }

    /**
     * The tool executor runs the decided call on the calling thread, then cancels the subscription before the round
     * of the call is complete.
     */
    @Test
    void a_reactive_invocation_cancelled_when_a_decided_call_starts_rolls_the_call_back() throws Exception {
        Bank bank = new Bank();
        MockStreamingChatModel model = MockStreamingChatModel.thatResponds(
                AiMessage.from(toolCall("credit", Map.of("amount", 10))), AiMessage.from("Not reached."));
        AtomicReference<Flow.Subscription> subscription = new AtomicReference<>();
        Executor cancellingExecutor = command -> {
            command.run();
            subscription.get().cancel();
        };
        ReactiveAssistant assistant = AiServices.builder(ReactiveAssistant.class)
                .streamingChatModel(model)
                .chatMemory(MessageWindowChatMemory.withMaxMessages(100))
                .tools(bank)
                .toolCallPolicy(new SecondRoundPendingPolicy())
                .compensateOnToolErrors(true)
                .executeToolsConcurrently(cancellingExecutor)
                .build();

        assistant.chat("Credit").subscribe(new Flow.Subscriber<>() {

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

        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        while (bank.log.size() < 2 && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertThat(bank.log).containsExactly("credit 10", "uncredit {\"amount\":10}");
        assertThat(model.requests()).hasSize(1);
    }
}
