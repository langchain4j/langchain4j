package dev.langchain4j.agentic.scope;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.agentic.JsonInMemoryAgenticScopeStore;
import dev.langchain4j.agentic.internal.AsyncResponse;
import dev.langchain4j.agentic.internal.PendingResponse;
import dev.langchain4j.agentic.internal.SuspendedResponse;
import dev.langchain4j.agentic.observability.AgentListener;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;

class DefaultAgenticScopeRootCallEndedTest {

    @Test
    void suspension_is_local_to_the_reading_thread_and_does_not_change_pending_responses() throws Exception {
        DefaultAgenticScope scope = new DefaultAgenticScope(DefaultAgenticScope.Kind.REGISTERED);
        CountDownLatch reading = new CountDownLatch(1);
        SuspendedResponse<String> question = new SuspendedResponse<>("approval") {
            @Override
            public String blockingGet() {
                reading.countDown();
                return super.blockingGet();
            }
        };
        scope.writeState("question", question);
        scope.rootCallStarted();
        try {
            CompletableFuture<Object> reader = CompletableFuture.supplyAsync(() -> scope.readState("question"));
            assertThat(reading.await(5, TimeUnit.SECONDS)).isTrue();
            assertThatThrownBy(() -> scope.withSuspensionOnRead(() -> scope.readState("question")))
                    .isInstanceOf(AgenticSystemSuspendedException.class);
            assertThat(scope.completePendingResponse("approval", "yes")).isTrue();
            assertThat(reader.get(5, TimeUnit.SECONDS)).isEqualTo("yes");

            CountDownLatch waiting = new CountDownLatch(1);
            PendingResponse<String> pending = new PendingResponse<>("short-wait") {
                @Override
                public String blockingGet() {
                    waiting.countDown();
                    return super.blockingGet();
                }
            };
            scope.writeState("pending", pending);
            CompletableFuture<Object> result =
                    CompletableFuture.supplyAsync(() -> scope.withSuspensionOnRead(() -> scope.readState("pending")));
            try {
                assertThat(waiting.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(scope.completePendingResponse("short-wait", "ok")).isTrue();
                assertThat(result.get(5, TimeUnit.SECONDS)).isEqualTo("ok");
            } finally {
                pending.complete("cleanup");
            }
        } finally {
            question.complete("cleanup");
            scope.rootCallOver();
        }
    }

    @Test
    void resolves_async_state_returning_null_without_throwing() {
        DefaultAgenticScope scope = new DefaultAgenticScope(DefaultAgenticScope.Kind.REGISTERED);
        scope.writeState("nullOutput", new AsyncResponse<>(() -> null));
        scope.writeState("realOutput", new AsyncResponse<>(() -> "value"));
        scope.writeState("plainOutput", "kept");

        assertThatCode(() -> scope.rootCallEnded(null, false)).doesNotThrowAnyException();

        assertThat(scope.readState("nullOutput")).isNull();
        assertThat(scope.readState("realOutput")).isEqualTo("value");
        assertThat(scope.readState("plainOutput")).isEqualTo("kept");
    }

    @Test
    void ephemeral_scope_is_evicted_at_root_end_without_waiting_for_a_pending_async_agent() {
        AgenticScopeRegistry registry = new AgenticScopeRegistry("root");
        DefaultAgenticScope scope = registry.createEphemeralAgenticScope();
        List<String> destroyed = new CopyOnWriteArrayList<>();
        AgentListener listener = new AgentListener() {
            @Override
            public void beforeAgenticScopeDestroyed(AgenticScope agenticScope) {
                destroyed.add(String.valueOf(agenticScope.memoryId()));
            }
        };
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch ended = new CountDownLatch(1);
        AsyncResponse<String> response = new AsyncResponse<>(() -> {
            await(release);
            return "late";
        });
        scope.writeState("late", response);
        response.onComplete(completed -> {
            scope.asyncEnded(pending("lateAgent", "late"), completed);
            ended.countDown();
        });

        scope.rootCallEnded(listener, false);

        // the root call ended without waiting, and the scope was evicted with the response still pending
        assertThat(destroyed).containsExactly(String.valueOf(scope.memoryId()));
        assertThat(registry.get(scope.memoryId())).isNull();
        assertThat(scope.state().get("late")).isSameAs(response);

        release.countDown();
        await(ended);

        // the result still reaches the scope, for a caller holding it
        assertThat(scope.state().get("late")).isEqualTo("late");
    }

    @Test
    void overwritten_async_result_is_not_settled() {
        DefaultAgenticScope scope = new DefaultAgenticScope(DefaultAgenticScope.Kind.REGISTERED);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch ended = new CountDownLatch(1);
        AsyncResponse<String> response = new AsyncResponse<>(() -> {
            await(release);
            return "stale";
        });
        response.onComplete(completed -> {
            scope.asyncEnded(pending("keyAgent", "key"), completed);
            ended.countDown();
        });
        scope.writeState("key", "fresh");

        release.countDown();
        await(ended);

        assertThat(scope.state().get("key")).isEqualTo("fresh");
    }

    @Test
    void root_call_still_waits_for_the_other_delayed_responses() {
        DefaultAgenticScope scope = new DefaultAgenticScope(DefaultAgenticScope.Kind.REGISTERED);
        scope.writeState("deferred", new PendingResponseCompletedBy("human", "approved"));

        scope.rootCallEnded(null, false);

        assertThat(scope.state().get("deferred")).isEqualTo("approved");
    }

    @Test
    void pending_async_response_is_not_serialized() {
        DefaultAgenticScope scope = new DefaultAgenticScope(DefaultAgenticScope.Kind.PERSISTENT);
        CountDownLatch release = new CountDownLatch(1);
        scope.writeState("pending", new AsyncResponse<>(() -> {
            await(release);
            return "value";
        }));
        scope.writeState("plain", "kept");

        DefaultAgenticScope copy = scope.serializableCopy();

        assertThat(copy.state()).containsOnlyKeys("plain");
        release.countDown();
    }

    @Test
    void failed_async_response_is_rendered_and_persisted_as_failed_and_reported_once() {
        DefaultAgenticScope scope = new DefaultAgenticScope(DefaultAgenticScope.Kind.PERSISTENT);
        AsyncResponse<String> response = new AsyncResponse<>(() -> {
            throw new IllegalStateException("sandbox unavailable");
        });
        assertThatThrownBy(response::blockingGet).isInstanceOf(IllegalStateException.class);
        scope.writeState("fix", response);
        scope.registerAgentInvocation(new AgentInvocation(Object.class, "remediate", "remediate", Map.of(), response));

        assertThat(scope.toString()).contains("<failed>");
        assertThat(scope.serializableCopy().agentInvocations())
                .extracting(AgentInvocation::output)
                .containsExactly("<failed>");
        assertThat(response.reportFailureOnce()).isTrue();
        assertThat(response.reportFailureOnce()).isFalse();
    }

    @Test
    void evicted_persistent_scope_is_not_saved_again_when_an_async_agent_completes() {
        JsonInMemoryAgenticScopeStore store = new JsonInMemoryAgenticScopeStore();
        AgenticScopePersister.setStore(store);
        try {
            AgenticScopeRegistry registry = new AgenticScopeRegistry("root");
            DefaultAgenticScope scope = registry.create("session-1");
            AgenticScopeKey key = new AgenticScopeKey("root", "session-1");
            CountDownLatch release = new CountDownLatch(1);
            AsyncResponse<String> response = new AsyncResponse<>(() -> {
                await(release);
                return "late";
            });
            scope.writeState("late", response);
            scope.rootCallEnded(null, false);
            assertThat(store.getJson(key)).isNotNull();

            registry.evict("session-1", null);
            release.countDown();
            response.blockingGet();
            scope.asyncEnded(pending("lateAgent", "late"), response);

            assertThat(store.getJson(key)).isNull();
        } finally {
            AgenticScopePersister.setStore(null);
        }
    }

    @Test
    void mapper_waits_for_the_collected_item_to_leave_the_pending_invocations_before_removing_its_output()
            throws Exception {
        CountDownLatch submitted = new CountDownLatch(1);
        CountDownLatch settling = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        DefaultAgenticScope scope = new DefaultAgenticScope(DefaultAgenticScope.Kind.REGISTERED) {
            @Override
            void asyncEnded(PendingAsyncInvocation invocation, AsyncResponse<?> response) {
                settling.countDown();
                await(release);
                super.asyncEnded(invocation, response);
            }
        };
        AsyncResponse<String> item = new AsyncResponse<>(() -> {
            await(submitted);
            return "mapped";
        });
        scope.writeState("item", item);
        scope.asyncPending(pending("mapper", "item"), item);
        submitted.countDown();
        Thread collector = new Thread(() -> {
            scope.awaitAsyncOutputSettlement(List.of("item"));
            scope.writeState("item", null);
        });
        collector.setDaemon(true);
        try {
            await(settling);
            assertThat(scope.readState("item")).isEqualTo("mapped");
            collector.start();
            Awaitility.await().atMost(5, TimeUnit.SECONDS).until(() -> collector.getState() == Thread.State.WAITING);
            assertThat(scope.hasState("item")).isTrue();
        } finally {
            release.countDown();
        }
        collector.join(5_000);
        assertThat(collector.isAlive()).isFalse();
        assertThat(scope.hasState("item")).isFalse();
        assertThat(scope.lostAsyncInvocations()).isEmpty();
    }

    @Test
    void root_call_start_waits_for_the_async_agents_of_the_previous_call_and_drops_their_compensations() {
        DefaultAgenticScope scope = new DefaultAgenticScope(DefaultAgenticScope.Kind.REGISTERED);
        CountDownLatch release = new CountDownLatch(1);
        List<String> compensated = new CopyOnWriteArrayList<>();
        AsyncResponse<String> response = new AsyncResponse<>(() -> {
            await(release);
            scope.registerCompensableExecution(null, execution -> compensated.add("late"));
            return "late";
        });
        scope.writeState("late", response);
        scope.asyncPending(pending("lateAgent", "late"), response);
        scope.rootCallEnded(null, false);

        CompletableFuture<Void> nextCall = CompletableFuture.runAsync(() -> scope.rootCallStarted());
        assertThat(nextCall).isNotDone();

        release.countDown();
        nextCall.join();

        // the result was settled before the next root call started, and its compensation is not the next call's
        assertThat(scope.state().get("late")).isEqualTo("late");
        scope.compensateAll();
        assertThat(compensated).isEmpty();
    }

    /**
     * Nothing prevents an agent from being submitted while the next root call waits for the ones still running, as an
     * agentic system that outlives its call does. Its output key holds its own response, and not what somebody else
     * wrote since it was submitted: it is still pending.
     */
    @Test
    void async_agent_submitted_while_the_next_root_call_waits_is_still_recorded_as_pending() throws Exception {
        AgenticScopeRegistry registry = new AgenticScopeRegistry("root", new JsonInMemoryAgenticScopeStore());
        DefaultAgenticScope scope = registry.create("session-1");
        CountDownLatch releaseFirst = new CountDownLatch(1);
        CountDownLatch releaseSecond = new CountDownLatch(1);
        AsyncResponse<String> first = new AsyncResponse<>(() -> {
            await(releaseFirst);
            return "first";
        });
        scope.rootCallStarted();
        scope.writeState("first", first);
        scope.asyncPending(pending("firstAgent", "first"), first);
        scope.rootCallEnded(null, false);

        Thread nextCall = new Thread(scope::rootCallStarted);
        nextCall.setDaemon(true);
        nextCall.start();
        try {
            Awaitility.await()
                    .atMost(5, TimeUnit.SECONDS)
                    .until(() -> nextCall.getState() == Thread.State.WAITING
                            && Arrays.stream(nextCall.getStackTrace())
                                    .anyMatch(frame -> frame.getMethodName().equals("awaitRunningAsyncAgents")));
            AsyncResponse<String> second = new AsyncResponse<>(() -> {
                await(releaseSecond);
                return "second";
            });
            scope.writeState("second", second);
            scope.asyncPending(pending("secondAgent", "second"), second);
            releaseFirst.countDown();
            nextCall.join(5_000);
            assertThat(nextCall.isAlive()).isFalse();

            // a copy saved now, and loaded after a crash, has the agent to invoke again
            DefaultAgenticScope loaded = AgenticScopeSerializer.fromJson(AgenticScopeSerializer.toJson(scope));
            assertThat(loaded.lostAsyncInvocations())
                    .extracting(PendingAsyncInvocation::agentName)
                    .containsExactly("secondAgent");
        } finally {
            releaseFirst.countDown();
            releaseSecond.countDown();
        }
    }

    @Test
    void failed_async_response_is_dropped_at_the_start_of_the_next_root_call() {
        DefaultAgenticScope scope = new DefaultAgenticScope(DefaultAgenticScope.Kind.REGISTERED);
        AsyncResponse<String> response = new AsyncResponse<>(() -> {
            throw new IllegalStateException("sandbox unavailable");
        });
        scope.writeState("fix", response);
        scope.asyncPending(pending("remediate", "fix"), response);
        scope.rootCallEnded(null, false);

        // kept during the call that produced it, so that a reader of the result fails
        assertThatThrownBy(() -> scope.readState("fix")).isInstanceOf(IllegalStateException.class);

        scope.rootCallStarted();

        // dropped at the next root call, as the saved copy of a persistent scope would have dropped it
        assertThat(scope.hasState("fix")).isFalse();
    }

    @Test
    void async_agent_that_completed_before_it_is_tracked_while_the_scope_cannot_be_saved_does_not_block_its_tracker() {
        JsonInMemoryAgenticScopeStore store = new JsonInMemoryAgenticScopeStore();
        AgenticScopeRegistry registry = new AgenticScopeRegistry("root", store);
        DefaultAgenticScope scope = registry.create("session-1");
        scope.rootCallStarted();
        scope.rootCallEnded(null, false);
        AsyncResponse<String> response = new AsyncResponse<>(() -> "late");
        response.blockingGet();
        scope.writeState("late", response);

        // what the loop of an agentic system still running after its root call does: it tracks the agent together
        // with the state of its planner, while the scope cannot be saved, and then saves the scope
        CompletableFuture<Void> tracker = CompletableFuture.runAsync(() -> {
            scope.withoutBeingSaved(() -> scope.asyncPending(pending("lateAgent", "late"), response));
            scope.save(AgenticScopeCheckpoint.Event.AGENT_COMPLETED, "lateAgent", "lateAgent");
        });

        assertThatCode(() -> tracker.get(10, TimeUnit.SECONDS)).doesNotThrowAnyException();
        assertThat(scope.state().get("late")).isEqualTo("late");
        assertThat(store.getJson(new AgenticScopeKey("root", "session-1")))
                .contains("\"late\":\"late\"")
                .doesNotContain("pendingAsyncInvocations");
    }

    @Test
    void suspended_root_call_leaves_the_scope_as_a_returned_one() {
        JsonInMemoryAgenticScopeStore store = new JsonInMemoryAgenticScopeStore();
        AgenticScopePersister.setStore(store);
        try {
            AgenticScopeRegistry registry = new AgenticScopeRegistry("root");
            DefaultAgenticScope scope = registry.create("session-1");
            AgenticScopeKey key = new AgenticScopeKey("root", "session-1");
            CountDownLatch release = new CountDownLatch(1);
            AsyncResponse<String> response = new AsyncResponse<>(() -> {
                await(release);
                return "late";
            });
            scope.rootCallStarted();
            scope.writeState("late", response);
            scope.asyncPending(pending("lateAgent", "late"), response);

            scope.rootCallSuspended(null);

            // the root call returned, suspended: the result of the agent completing afterwards is saved as after a
            // completed root call
            release.countDown();
            Awaitility.await().atMost(10, TimeUnit.SECONDS).until(() -> {
                String json = store.getJson(key);
                return json != null && json.contains("\"late\":\"late\"");
            });
        } finally {
            AgenticScopePersister.setStore(null);
        }
    }

    @Test
    void root_call_end_does_not_wait_for_a_suspended_response() throws Exception {
        DefaultAgenticScope scope = new DefaultAgenticScope(DefaultAgenticScope.Kind.REGISTERED);
        SuspendedResponse<String> suspended = new SuspendedResponse<>("approval");
        scope.writeState("a2a.response.remediate", suspended);

        // a suspended response is meant to suspend the system, never to be awaited: left in place for the next call
        CompletableFuture<Void> rootEnd = CompletableFuture.runAsync(() -> scope.rootCallEnded(null, false));
        rootEnd.get(2, TimeUnit.SECONDS);

        assertThat(scope.state().get("a2a.response.remediate")).isSameAs(suspended);
        assertThat(scope.pendingResponseIds()).containsExactly("approval");
    }

    @Test
    void suspension_of_an_async_agent_landing_at_root_end_is_notified() {
        DefaultAgenticScope scope = new DefaultAgenticScope(DefaultAgenticScope.Kind.REGISTERED);
        AtomicInteger suspensions = new AtomicInteger();
        AsyncResponse<String> response = suspending(scope, "remediate:task-1", null);
        assertThatThrownBy(response::blockingGet).isInstanceOf(AgenticSystemSuspendedException.class);
        scope.writeState("fix", response);

        // the root call ended without noticing the suspension, landed after its last check: the listener is told at
        // root end, once, so that the next call does not suspend without warning
        scope.rootCallEnded(suspensionCounter(suspensions), false);
        assertThat(suspensions).hasValue(1);
        scope.rootCallEnded(suspensionCounter(suspensions), false);
        assertThat(suspensions).hasValue(1);
    }

    @Test
    void suspended_root_call_reports_the_later_suspensions_of_its_async_agents_but_not_the_one_it_noticed() {
        DefaultAgenticScope scope = new DefaultAgenticScope(DefaultAgenticScope.Kind.REGISTERED);
        AtomicInteger suspensions = new AtomicInteger();
        AsyncResponse<String> noticed = suspending(scope, "noticed:task-1", null);
        assertThatThrownBy(noticed::blockingGet).isInstanceOf(AgenticSystemSuspendedException.class);
        scope.writeState("noticed", noticed);
        CountDownLatch release = new CountDownLatch(1);
        AsyncResponse<String> late = suspending(scope, "late:task-1", release);
        scope.writeState("late", late);

        // the suspension of the completed agent is among the pending responses the root call notifies
        scope.rootCallSuspended(suspensionCounter(suspensions));
        assertThat(suspensions).hasValue(1);

        // the one of the agent still running is notified when it happens
        release.countDown();
        Awaitility.await().atMost(10, TimeUnit.SECONDS).until(() -> suspensions.get() == 2);
    }

    @Test
    void suspended_root_call_does_not_report_again_the_suspension_of_an_agent_completing_after_it_noticed_it() {
        DefaultAgenticScope scope = new DefaultAgenticScope(DefaultAgenticScope.Kind.REGISTERED);
        AtomicInteger suspensions = new AtomicInteger();
        CountDownLatch release = new CountDownLatch(1);
        AsyncResponse<String> response = new AsyncResponse<>(() -> {
            scope.writeState("a2a.response.remediate", new SuspendedResponse<>("remediate:task-1"));
            await(release);
            throw new AgenticSystemSuspendedException(scope);
        });
        scope.writeState("fix", response);
        Awaitility.await()
                .atMost(10, TimeUnit.SECONDS)
                .until(() -> !scope.pendingResponseIds().isEmpty());

        // the agent left its pending response just before completing, in time for the root call to suspend on it
        scope.rootCallSuspended(suspensionCounter(suspensions));
        release.countDown();

        assertThatThrownBy(response::blockingGet).isInstanceOf(AgenticSystemSuspendedException.class);
        Awaitility.await()
                .during(300, TimeUnit.MILLISECONDS)
                .atMost(2, TimeUnit.SECONDS)
                .until(() -> suspensions.get() == 1);
    }

    @Test
    void suspended_root_call_reports_again_a_pending_response_left_while_it_notifies_its_suspension() {
        DefaultAgenticScope scope = new DefaultAgenticScope(DefaultAgenticScope.Kind.REGISTERED);
        AtomicInteger suspensions = new AtomicInteger();
        scope.writeState("a2a.response.approve", new SuspendedResponse<>("approve:task-1"));
        CountDownLatch release = new CountDownLatch(1);
        AsyncResponse<String> late = suspending(scope, "remediate:task-1", release);
        scope.writeState("fix", late);
        AgentListener listener = new AgentListener() {
            @Override
            public void onAgenticSystemSuspended(AgenticScope agenticScope) {
                if (suspensions.incrementAndGet() == 1) {
                    // a detached agent leaves its pending response while the listener of the root call runs
                    release.countDown();
                    Awaitility.await()
                            .atMost(10, TimeUnit.SECONDS)
                            .until(() -> scope.pendingResponseIds().contains("remediate:task-1"));
                }
            }
        };

        scope.rootCallSuspended(listener);

        // the listener may have read the pending responses before it was left: it is notified again rather than never
        Awaitility.await().atMost(10, TimeUnit.SECONDS).until(() -> suspensions.get() == 2);
    }

    /** Counts the suspensions notified to the listener. */
    private static AgentListener suspensionCounter(AtomicInteger suspensions) {
        return new AgentListener() {
            @Override
            public void onAgenticSystemSuspended(AgenticScope agenticScope) {
                suspensions.incrementAndGet();
            }
        };
    }

    /**
     * The response of an agent suspending the system, once released when a latch is given: as an A2A client agent, it
     * leaves a pending response in the scope before suspending.
     */
    private static AsyncResponse<String> suspending(
            DefaultAgenticScope scope, String responseId, CountDownLatch release) {
        return new AsyncResponse<>(() -> {
            if (release != null) {
                await(release);
            }
            scope.writeState("a2a.response." + responseId, new SuspendedResponse<>(responseId));
            throw new AgenticSystemSuspendedException(scope);
        });
    }

    /** A deferred response completed as soon as it is awaited, like a human answering at once. */
    private static class PendingResponseCompletedBy extends PendingResponse<String> {
        private final String answer;

        PendingResponseCompletedBy(String responseId, String answer) {
            super(responseId);
            this.answer = answer;
        }

        @Override
        public String blockingGet() {
            complete(answer);
            return super.blockingGet();
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            assertThat(latch.await(10, TimeUnit.SECONDS)).as("latch released").isTrue();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException(e);
        }
    }

    private static PendingAsyncInvocation pending(String agentName, String outputKey) {
        return new PendingAsyncInvocation(agentName, agentName, agentName, agentName, outputKey, Map.of(), false, 1);
    }
}
