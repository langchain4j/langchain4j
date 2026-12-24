package dev.langchain4j.service.tool.loop;

import static dev.langchain4j.service.tool.loop.ScriptedModel.ANSWER;
import static dev.langchain4j.service.tool.loop.ScriptedModel.NOT_COMPLETED;
import static dev.langchain4j.service.tool.loop.ScriptedModel.createMemoryWithUserMessage;
import static dev.langchain4j.service.tool.loop.ScriptedModel.responseWithToolCalls;
import static dev.langchain4j.service.tool.loop.ScriptedModel.scriptedTool;
import static dev.langchain4j.service.tool.loop.ScriptedModel.toolCall;
import static java.util.concurrent.CompletableFuture.completedFuture;
import static java.util.concurrent.CompletableFuture.failedFuture;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.internal.CurrentInvocation;
import dev.langchain4j.memory.ChatMemory;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.model.chat.request.ChatRequestParameters;
import dev.langchain4j.service.tool.policy.ToolApprovalMarker;
import dev.langchain4j.service.tool.policy.ToolApprovalResponse;
import dev.langchain4j.service.tool.policy.ToolApprovalStateException;
import dev.langchain4j.service.tool.policy.ToolCallPolicy;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

@Timeout(value = 15, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class ToolLoopResumeMemoryTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(5);
    private final ToolLoopRunner runner = ToolLoopRunner.instance();
    private final ToolLoopConfig config = ToolLoopConfig.builder()
            .toolCallPolicy(ToolCallPolicy.requireApprovalForAll())
            .build();
    private final ScriptedModel model = new ScriptedModel(ANSWER);
    private final MessageWindowChatMemory stored = createMemoryWithUserMessage();
    private final CompletableFuture<Void> cancellation = new CompletableFuture<>();
    private final AtomicInteger resolutions = new AtomicInteger();
    private final AtomicInteger executions = new AtomicInteger();

    private ToolApprovalResponse approval;

    @BeforeEach
    void suspendAndApproveWeatherCall() {
        var pending = responseWithToolCalls(toolCall("1", "weather"));
        var request = new ScriptedModel(pending)
                .requestBuilder(config, ToolLoopExecutionProfile.sync())
                .methodKey("forecast")
                .chatMemory(stored)
                .build();
        var result = (ToolLoopResult.Suspended) runner.run(request).join();
        approval = result.toolApprovalRequest().approveAll();
    }

    @ParameterizedTest
    @MethodSource("dev.langchain4j.service.tool.loop.ScriptedModel#synchronousMemoryProfiles")
    void resolution_and_memory_replacement_finish_on_the_caller_before_run_returns(ToolLoopExecutionProfile profile) {
        var memory = new ResumeMemory(profile);
        var caller = Thread.currentThread();

        var run = runner.run(buildResumeRequest(memory));

        assertThat(run).isDone().succeedsWithin(TIMEOUT).isInstanceOf(ToolLoopResult.Completed.class);
        assertThat(memory.replacing).succeedsWithin(TIMEOUT).isSameAs(caller);
        assertThat(resolutions).hasValue(1);
        assertThat(executions).hasValue(1);
        assertThat(stored.messages()).hasSize(4).endsWith(ANSWER.aiMessage());
    }

    @Test
    void async_resolves_on_the_caller_and_waits_for_the_read_and_replacement_off_the_caller() {
        var memory = new ResumeMemory(ToolLoopExecutionProfile.async());
        var caller = Thread.currentThread();

        var run = runner.run(buildResumeRequest(memory));

        assertThat(resolutions).hasValue(1);
        assertThat(run).isNotDone();
        assertThat(executions).hasValue(0);
        CompletableFuture.runAsync(() -> memory.allowRead.complete(null)).join();
        assertThat(memory.replacing).succeedsWithin(TIMEOUT).isNotSameAs(caller);
        assertThat(run).isNotDone();
        assertThat(executions).hasValue(0);
        memory.allowReplacement.complete(null);
        assertThat(run).succeedsWithin(TIMEOUT).isInstanceOf(ToolLoopResult.Completed.class);
        assertThat(resolutions).hasValue(1);
        assertThat(executions).hasValue(1);
        assertThat(stored.messages()).hasSize(4).endsWith(ANSWER.aiMessage());
    }

    @Test
    void cancellation_during_the_read_releases_the_claim_and_discards_the_late_read() {
        var memory = new ResumeMemory(ToolLoopExecutionProfile.async());
        var run = runner.run(buildResumeRequest(memory));
        assertThat(run).isNotDone();

        cancellation.cancel(false);

        assertThat(run).isCancelled();
        assertThat(ToolApprovalMarker.suspendedRound(stored.messages())).contains(approval.toolApprovalRequest());
        assertThat(executions).hasValue(0);
        var retryMemory = new ResumeMemory(ToolLoopExecutionProfile.async());
        retryMemory.allowRead.complete(null);
        retryMemory.allowReplacement.complete(null);
        var retry = buildResumeRequest(retryMemory).toBuilder()
                .cancellation(new CompletableFuture<>())
                .build();
        assertThat(runner.run(retry)).succeedsWithin(TIMEOUT).isInstanceOf(ToolLoopResult.Completed.class);
        assertThat(memory.allowRead).isNotDone();
        assertThat(retryMemory.replacing).isCompleted();
        assertThat(executions).hasValue(1);
        var retryHistory = stored.messages();
        assertThat(retryHistory).hasSize(4).endsWith(ANSWER.aiMessage());

        memory.allowRead.complete(null);

        assertThat(memory.replacing).isNotDone();
        assertThat(stored.messages()).containsExactlyElementsOf(retryHistory);
        assertThat(executions).hasValue(1);
    }

    @Test
    void cancellation_during_the_write_keeps_the_claim_until_the_mark_is_removed_and_answers_the_call() {
        var memory = new ResumeMemory(ToolLoopExecutionProfile.async());
        memory.allowRead.complete(null);
        var originalRequest = buildResumeRequest(memory);
        var run = runner.run(originalRequest);
        assertThat(memory.replacing).succeedsWithin(TIMEOUT);

        cancellation.cancel(false);

        assertThat(run).isCancelled();
        var retry = originalRequest.toBuilder()
                .cancellation(new CompletableFuture<>())
                .build();
        assertThat(runner.run(retry))
                .failsWithin(TIMEOUT)
                .withThrowableThat()
                .havingCause()
                .isInstanceOfSatisfying(
                        ToolApprovalStateException.class,
                        failure -> assertThat(failure.kind())
                                .isEqualTo(ToolApprovalStateException.Kind.RESUME_IN_PROGRESS));
        assertThat(resolutions).hasValue(1);
        assertThat(stored.messages()).hasSize(2);
        memory.allowReplacement.complete(null);
        await().atMost(TIMEOUT)
                .untilAsserted(() -> assertThat(stored.messages()).hasSize(3));
        assertMissingResultStored();
        assertThat(executions).hasValue(0);
        assertThat(model.requests).isEmpty();
    }

    @Test
    void a_failed_replacement_leaves_the_mark_and_releases_the_claim() {
        var memory = new ResumeMemory(ToolLoopExecutionProfile.async());
        memory.allowRead.complete(null);
        var error = new IllegalArgumentException("write failed");
        var run = runner.run(buildResumeRequest(memory));
        memory.allowReplacement.completeExceptionally(error);

        assertThat(run).failsWithin(TIMEOUT).withThrowableThat().havingCause().isSameAs(error);
        assertThat(executions).hasValue(0);
        assertThat(ToolApprovalMarker.suspendedRound(stored.messages())).contains(approval.toolApprovalRequest());
        var retry = buildResumeRequest(new ResumeMemory(ToolLoopExecutionProfile.sync()));
        assertThat(runner.run(retry)).succeedsWithin(TIMEOUT).isInstanceOf(ToolLoopResult.Completed.class);
    }

    @ParameterizedTest
    @MethodSource("dev.langchain4j.service.tool.loop.ScriptedModel#executionProfiles")
    void a_failed_result_write_after_mark_removal_fills_the_gap_before_reporting_failure(
            ToolLoopExecutionProfile profile) {
        var memory = new ResumeMemory(profile);
        memory.allowRead.complete(null);
        memory.allowReplacement.complete(null);
        var failure = new IllegalArgumentException("result write failed");
        memory.nextAddFailure.set(failure);

        var run = runner.run(buildResumeRequest(memory));

        assertThat(run).failsWithin(TIMEOUT).withThrowableThat().havingCause().isSameAs(failure);
        assertMissingResultStored();
        assertThat(executions).hasValue(1);
        assertThat(model.requests).isEmpty();
    }

    @ParameterizedTest
    @MethodSource("dev.langchain4j.service.tool.loop.ScriptedModel#executionProfiles")
    void a_lost_replacement_acknowledgment_answers_the_committed_calls_without_executing_them(
            ToolLoopExecutionProfile profile) {
        var memory = new ResumeMemory(profile);
        memory.allowRead.complete(null);
        memory.allowReplacement.complete(null);
        var failure = new IllegalArgumentException("acknowledgment lost");
        memory.afterReplacement = () -> {
            throw failure;
        };
        assertThat(runner.run(buildResumeRequest(memory)))
                .failsWithin(TIMEOUT)
                .withThrowableThat()
                .havingCause()
                .isSameAs(failure);
        assertMissingResultStored();
        assertThat(executions).hasValue(0);
        assertThat(model.requests).isEmpty();
    }

    @Test
    void cancellation_during_a_failed_replacement_repairs_a_consumed_approval() {
        var memory = new ResumeMemory(ToolLoopExecutionProfile.async());
        memory.allowRead.complete(null);
        memory.afterReplacement = () -> {
            throw new IllegalArgumentException("acknowledgment lost");
        };
        var result = runner.run(buildResumeRequest(memory));
        assertThat(memory.replacing).succeedsWithin(TIMEOUT);
        cancellation.cancel(false);
        memory.allowReplacement.complete(null);
        assertThat(result).isCancelled();
        await().atMost(TIMEOUT).untilAsserted(this::assertMissingResultStored);
        assertThat(executions).hasValue(0);
    }

    @Test
    void a_failed_replacement_does_not_answer_a_different_turn() {
        var memory = new ResumeMemory(ToolLoopExecutionProfile.sync());
        var failure = new IllegalArgumentException("write failed");
        var later = UserMessage.from("different prompt");
        memory.afterReplacement = () -> {
            stored.add(later);
            throw failure;
        };
        assertThat(runner.run(buildResumeRequest(memory)))
                .failsWithin(TIMEOUT)
                .withThrowableThat()
                .havingCause()
                .isSameAs(failure);
        assertThat(stored.messages()).hasSize(3).last().isSameAs(later);
        assertThat(executions).hasValue(0);
    }

    @Test
    void cancellation_during_a_rejected_replacement_preserves_the_suspension() {
        var memory = new ResumeMemory(ToolLoopExecutionProfile.async());
        memory.allowRead.complete(null);
        var result = runner.run(buildResumeRequest(memory));
        assertThat(memory.replacing).succeedsWithin(TIMEOUT);
        cancellation.cancel(false);
        memory.allowReplacement.completeExceptionally(new IllegalArgumentException("write failed"));
        assertThat(result).isCancelled();
        assertThat(ToolApprovalMarker.suspendedRound(stored.messages())).contains(approval.toolApprovalRequest());
        assertThat(executions).hasValue(0);
    }

    private void assertMissingResultStored() {
        assertThat(stored.messages())
                .filteredOn(ToolExecutionResultMessage.class::isInstance)
                .map(ToolExecutionResultMessage.class::cast)
                .singleElement()
                .returns("1", ToolExecutionResultMessage::id)
                .returns(NOT_COMPLETED, ToolExecutionResultMessage::text);
    }

    private ToolLoopRequest buildResumeRequest(ResumeMemory memory) {
        var caller = Thread.currentThread();
        var weather = scriptedTool("weather", (call, id) -> {
            assertThat(ToolApprovalMarker.suspendedRound(stored.messages())).isEmpty();
            executions.incrementAndGet();
            return "rain";
        });
        return ToolLoopRequest.builder(config)
                .invocationContext(model.invocation)
                .executionProfile(memory.profile)
                .methodKey("forecast")
                .modelInvoker(model)
                .staticToolResolver(() -> {
                    assertThat(Thread.currentThread()).isSameAs(caller);
                    assertThat(CurrentInvocation.invocationId()).isEqualTo(model.invocation.invocationId());
                    resolutions.incrementAndGet();
                    return List.of(weather);
                })
                .chatMemory(memory)
                .parameters(ChatRequestParameters.builder().build())
                .cancellation(cancellation)
                .resume(approval)
                .build();
    }

    private final class ResumeMemory implements ChatMemory {
        private final ToolLoopExecutionProfile profile;
        private Runnable afterReplacement = () -> {};
        private final AtomicReference<RuntimeException> nextAddFailure = new AtomicReference<>();
        private final CompletableFuture<Void> allowRead = new CompletableFuture<Void>().orTimeout(5, TimeUnit.SECONDS);
        private final CompletableFuture<Thread> replacing = new CompletableFuture<>();
        private final CompletableFuture<Void> allowReplacement =
                new CompletableFuture<Void>().orTimeout(5, TimeUnit.SECONDS);

        private ResumeMemory(ToolLoopExecutionProfile profile) {
            this.profile = profile;
        }

        private boolean isAsync() {
            return profile == ToolLoopExecutionProfile.async();
        }

        @Override
        public Object id() {
            return stored.id();
        }

        @Override
        public List<ChatMessage> messages() {
            assertThat(isAsync()).as("Unexpected messages").isFalse();
            assertThat(resolutions).hasValueGreaterThan(0);
            return stored.messages();
        }

        @Override
        public CompletableFuture<List<ChatMessage>> messagesAsync() {
            assertThat(isAsync()).as("Unexpected messagesAsync").isTrue();
            assertThat(resolutions).hasValueGreaterThan(0);
            // A delayed read can still return the suspension that a retry has since removed.
            var snapshot = stored.messages();
            return allowRead.thenApply(ignored -> snapshot);
        }

        @Override
        public void set(Iterable<ChatMessage> messages) {
            assertThat(isAsync()).as("Unexpected set").isFalse();
            replacing.complete(Thread.currentThread());
            stored.set(messages);
            afterReplacement.run();
        }

        @Override
        public CompletableFuture<Void> setAsync(List<ChatMessage> messages) {
            assertThat(isAsync()).as("Unexpected setAsync").isTrue();
            replacing.complete(Thread.currentThread());
            return allowReplacement.thenRun(() -> stored.set(messages)).thenRun(afterReplacement);
        }

        @Override
        public void add(ChatMessage message) {
            assertThat(isAsync()).as("Unexpected add").isFalse();
            var failure = nextAddFailure.getAndSet(null);
            if (failure != null) {
                throw failure;
            }
            stored.add(message);
        }

        @Override
        public CompletableFuture<Void> addAsync(List<ChatMessage> messages) {
            assertThat(isAsync()).as("Unexpected addAsync").isTrue();
            var failure = nextAddFailure.getAndSet(null);
            if (failure != null) {
                return failedFuture(failure);
            } else {
                stored.add(messages);
                return completedFuture(null);
            }
        }

        @Override
        public void clear() {
            throw new AssertionError("Unexpected clear");
        }
    }
}
