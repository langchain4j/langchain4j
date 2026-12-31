package dev.langchain4j.agentic.checkpoints;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.agentic.Agent;
import dev.langchain4j.agentic.AgenticServices;
import dev.langchain4j.agentic.UntypedAgent;
import dev.langchain4j.agentic.agent.ErrorRecoveryResult;
import dev.langchain4j.agentic.observability.AgentMonitor;
import dev.langchain4j.agentic.scope.AgenticScope;
import dev.langchain4j.agentic.scope.AgenticScopeAccess;
import dev.langchain4j.agentic.scope.AgenticScopeCheckpoint;
import dev.langchain4j.agentic.scope.AgenticScopeCheckpoint.Event;
import dev.langchain4j.agentic.scope.AgenticScopeConflictException;
import dev.langchain4j.agentic.scope.AgenticScopeKey;
import dev.langchain4j.agentic.scope.AgenticScopeRegistry;
import dev.langchain4j.agentic.scope.DefaultAgenticScope;
import dev.langchain4j.agentic.scope.InMemoryAgenticScopeStore;
import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.V;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

/**
 * A store can keep checkpoints and check versions, see {@code AgenticScopeCheckpointStore} and
 * {@code AgenticScopeStore.checksVersion()}: each checkpoint is then saved with the next version of its scope, and
 * an instance that lost the scope to another one stops without adding to its history.
 */
class AgenticScopeCheckpointVersionTest {

    public interface Workflow extends AgenticScopeAccess {

        @Agent
        String run(@MemoryId String memoryId, @V("input") String input);
    }

    /** Keeps checkpoints, and saves a scope only when the copy it holds still has the version the scope expects. */
    static class VersionedCheckpointStore extends InMemoryAgenticScopeStore {

        /** The saves that did not go through a version check. */
        final List<String> unchecked = new CopyOnWriteArrayList<>();

        private boolean checking;

        @Override
        public boolean checksVersion() {
            return true;
        }

        @Override
        public synchronized boolean save(AgenticScopeKey key, DefaultAgenticScope scope) {
            unchecked.add("save " + key.memoryId());
            return super.save(key, scope);
        }

        @Override
        public synchronized void saveCheckpoint(
                AgenticScopeKey key, AgenticScopeCheckpoint checkpoint, DefaultAgenticScope scope) {
            if (!checking) {
                unchecked.add("saveCheckpoint " + key.memoryId() + " " + checkpoint.id());
            }
            super.saveCheckpoint(key, checkpoint, scope);
        }

        @Override
        public synchronized boolean saveCheckpoint(
                AgenticScopeKey key, AgenticScopeCheckpoint checkpoint, DefaultAgenticScope scope, long expectedVersion) {
            long version = load(key).map(DefaultAgenticScope::version).orElse(0L);
            if (version != expectedVersion) {
                return false;
            }
            checking = true;
            try {
                saveCheckpoint(key, checkpoint, scope);
            } finally {
                checking = false;
            }
            return true;
        }
    }

    /** The agents that ran, in order, with the memory id of the scope they ran on. */
    private final List<String> runs = new CopyOnWriteArrayList<>();

    private final VersionedCheckpointStore store = new VersionedCheckpointStore();

    /** An agent that writes, under its name, its name applied to the value it reads. */
    private Object step(String name, String reads) {
        return AgenticServices.<Object>nonAiAgentBuilder(scope -> {
                    runs.add(name + "@" + scope.memoryId());
                    return name + "(" + scope.readState(reads) + ")";
                })
                .name(name)
                .outputKey(name)
                .build();
    }

    /** An instance of the application: each one has its own scopes in memory, and they share the store. */
    private Workflow instance() {
        return AgenticServices.sequenceBuilder(Workflow.class)
                .subAgents(step("draft", "input"), step("edit", "draft"))
                .outputKey("edit")
                .agenticScopeStore(store)
                .build();
    }

    private static AgenticScopeKey key(Object memoryId) {
        return new AgenticScopeKey(Workflow.class.getName(), memoryId);
    }

    private static long version(AgenticScope scope) {
        return ((DefaultAgenticScope) scope).version();
    }

    private static long checkpointAfter(AgenticScope scope, String agentName) {
        return scope.history().stream()
                .filter(checkpoint -> agentName.equals(checkpoint.agentName()))
                .findFirst()
                .orElseThrow()
                .id();
    }

    private static List<String> described(AgenticScope scope) {
        return scope.history().stream()
                .map(checkpoint ->
                        checkpoint.event() + (checkpoint.agentName() == null ? "" : " " + checkpoint.agentName()))
                .toList();
    }

    @Test
    void each_checkpoint_is_saved_with_the_next_version_of_the_scope() {
        Workflow workflow = instance();

        assertThat(workflow.run("id", "in")).isEqualTo("edit(draft(in))");

        AgenticScope scope = workflow.getAgenticScope("id");
        assertThat(described(scope))
                .containsExactly(
                        "CREATED", "CALL_STARTED", "AGENT_COMPLETED draft", "AGENT_COMPLETED edit", "CALL_ENDED");
        for (AgenticScopeCheckpoint checkpoint : scope.history()) {
            assertThat(store.loadCheckpoint(key("id"), checkpoint.id()).orElseThrow().version())
                    .as("version of the copy kept as checkpoint %s", checkpoint.id())
                    .isEqualTo(checkpoint.id());
        }
        assertThat(version(scope)).isEqualTo(5);
        assertThat(store.load(key("id")).orElseThrow().version()).isEqualTo(5);
        assertThat(store.unchecked).isEmpty();
    }

    @Test
    void store_checking_versions_that_only_implements_the_versioned_save_is_refused_instead_of_saving_unchecked() {
        // it checks versions for the scopes without a history, and forgot the checkpoints
        InMemoryAgenticScopeStore forgetful = new InMemoryAgenticScopeStore() {
            @Override
            public boolean checksVersion() {
                return true;
            }

            @Override
            public boolean save(AgenticScopeKey key, DefaultAgenticScope scope, long expectedVersion) {
                return load(key).map(DefaultAgenticScope::version).orElse(0L) == expectedVersion && save(key, scope);
            }
        };
        Workflow workflow = AgenticServices.sequenceBuilder(Workflow.class)
                .subAgents(step("draft", "input"), step("edit", "draft"))
                .outputKey("edit")
                .agenticScopeStore(forgetful)
                .build();

        assertThatThrownBy(() -> workflow.run("id", "in"))
                .isInstanceOf(UnsupportedOperationException.class)
                .hasMessageContaining(forgetful.getClass().getName())
                .hasMessageContaining("checksVersion()")
                .hasMessageContaining(
                        "saveCheckpoint(AgenticScopeKey, AgenticScopeCheckpoint, DefaultAgenticScope, long)");

        assertThat(runs).isEmpty();
        assertThat(forgetful.getAllKeys()).isEmpty();
    }

    @Test
    void the_second_instance_saving_the_same_version_keeps_no_checkpoint() {
        new AgenticScopeRegistry("agent", store).create("id");
        AgenticScopeRegistry first = new AgenticScopeRegistry("agent", store);
        AgenticScopeRegistry second = new AgenticScopeRegistry("agent", store);
        DefaultAgenticScope firstScope = first.get("id");
        DefaultAgenticScope secondScope = second.get("id");

        firstScope.save(Event.AGENT_COMPLETED, "one", "one");
        assertThatThrownBy(() -> secondScope.save(Event.AGENT_COMPLETED, "two", "two"))
                .isInstanceOf(AgenticScopeConflictException.class)
                .hasMessageContaining("the store no longer holds version 1");

        assertThat(second.getInMemory("id")).isNull();
        assertThat(secondScope.version()).isEqualTo(1);
        assertThat(firstScope.version()).isEqualTo(2);
        assertThat(described(firstScope)).containsExactly("CREATED", "AGENT_COMPLETED one");
        // the scope that this instance no longer uses has no history to go back to
        assertThatThrownBy(() -> secondScope.rollback(1)).isInstanceOf(IllegalStateException.class);
        assertThat(described(firstScope)).containsExactly("CREATED", "AGENT_COMPLETED one");
        assertThat(store.unchecked).isEmpty();
    }

    @Test
    void a_call_on_a_copy_that_another_instance_saved_since_fails_and_adds_nothing_to_the_history() {
        Workflow first = instance();
        Workflow second = instance();
        first.run("id", "in");
        // the second instance holds the scope as the first call left it, and the first one runs another call
        assertThat(version(second.getAgenticScope("id"))).isEqualTo(5);
        first.run("id", "again");
        List<String> history = described(first.getAgenticScope("id"));
        assertThat(history).hasSize(9);
        runs.clear();

        assertThatThrownBy(() -> second.run("id", "late")).isInstanceOf(AgenticScopeConflictException.class);

        // the call is saved when it starts, so it stopped there, before its first agent
        assertThat(runs).isEmpty();
        assertThat(described(first.getAgenticScope("id"))).isEqualTo(history);
        assertThat(store.load(key("id")).orElseThrow().readState("edit")).isEqualTo("edit(draft(again))");
        // the next call of the second instance loads the copy of the first one, and goes on from it
        assertThat(second.run("id", "after")).isEqualTo("edit(draft(after))");
        assertThat(version(second.getAgenticScope("id"))).isEqualTo(13);
    }

    @Test
    void rollback_is_saved_with_the_version_after_the_last_one_not_with_the_one_of_the_checkpoint() {
        Workflow workflow = instance();
        workflow.run("id", "in");
        AgenticScope scope = workflow.getAgenticScope("id");

        scope.rollback(checkpointAfter(scope, "draft"));

        assertThat(version(scope)).isEqualTo(6);
        assertThat(store.load(key("id")).orElseThrow().version()).isEqualTo(6);
        runs.clear();
        assertThat(workflow.run("id", "in")).isEqualTo("edit(draft(in))");
        assertThat(runs).containsExactly("edit@id");
        assertThat(described(scope))
                .containsExactly(
                        "CREATED",
                        "CALL_STARTED",
                        "AGENT_COMPLETED draft",
                        "AGENT_COMPLETED edit",
                        "CALL_ENDED",
                        "ROLLED_BACK",
                        "AGENT_COMPLETED edit",
                        "CALL_ENDED");
        assertThat(version(scope)).isEqualTo(8);
        assertThat(store.unchecked).isEmpty();
    }

    @Test
    void fork_starts_the_versions_of_its_own_scope() {
        Workflow workflow = instance();
        workflow.run("id", "in");
        AgenticScope scope = workflow.getAgenticScope("id");

        AgenticScope fork = scope.fork(checkpointAfter(scope, "draft"), "fork");

        assertThat(version(fork)).isEqualTo(1);
        assertThat(store.load(key("fork")).orElseThrow().version()).isEqualTo(1);
        runs.clear();
        assertThat(workflow.run("fork", "in")).isEqualTo("edit(draft(in))");
        assertThat(runs).containsExactly("edit@fork");
        assertThat(described(fork)).containsExactly("FORKED", "AGENT_COMPLETED edit", "CALL_ENDED");
        assertThat(version(fork)).isEqualTo(3);
        assertThat(version(scope)).isEqualTo(5);
        assertThat(store.unchecked).isEmpty();
    }

    @Test
    void a_conflict_inside_a_nested_system_stops_the_call_whatever_the_error_handler_and_the_listeners_are_told() {
        AtomicBoolean anotherInstanceSaves = new AtomicBoolean(true);
        UntypedAgent nested = AgenticServices.sequenceBuilder()
                .name("nested")
                .subAgents(
                        AgenticServices.agentAction(scope -> {
                            runs.add("b");
                            if (anotherInstanceSaves.getAndSet(false)) {
                                // another instance loads the scope and saves it, while this one is in the nested system
                                new AgenticScopeRegistry(Workflow.class.getName(), store)
                                        .get("id")
                                        .save(Event.AGENT_COMPLETED, null, null);
                            }
                        }),
                        AgenticServices.agentAction(scope -> runs.add("c")))
                .build();
        AgentMonitor monitor = new AgentMonitor();
        Workflow workflow = AgenticServices.sequenceBuilder(Workflow.class)
                .agenticScopeStore(store)
                .subAgents(
                        AgenticServices.agentAction(scope -> runs.add("a")),
                        nested,
                        AgenticServices.agentAction(scope -> runs.add("d")))
                .errorHandler(context -> ErrorRecoveryResult.result("recovered"))
                .listener(monitor)
                .output(scope -> "done")
                .build();

        // the step of the nested system is not saved, and that is no failure of an agent to recover from
        assertThatThrownBy(() -> workflow.run("id", "in")).isInstanceOf(AgenticScopeConflictException.class);
        assertThat(runs).containsExactly("a", "b");

        // the execution is over for the monitor too, so the next call is another one
        assertThat(monitor.ongoingExecutionFor("id")).isNull();
        assertThat(monitor.failedExecutionsFor("id")).hasSize(1);
        assertThat(workflow.run("id", "in")).isEqualTo("done");
        assertThat(monitor.successfulExecutionsFor("id")).hasSize(1);
        assertThat(monitor.ongoingExecutionFor("id")).isNull();
    }

    @Test
    void two_calls_loading_the_same_scope_at_once_get_the_same_instance() throws Exception {
        new AgenticScopeRegistry("agent", store).create("id");
        CyclicBarrier bothLoading = new CyclicBarrier(2);
        AgenticScopeRegistry registry = new AgenticScopeRegistry("agent", new InMemoryAgenticScopeStore() {
            @Override
            public Optional<DefaultAgenticScope> load(AgenticScopeKey key) {
                Optional<DefaultAgenticScope> loaded = store.load(key);
                try {
                    bothLoading.await(10, SECONDS);
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
                return loaded;
            }
        });

        CompletableFuture<DefaultAgenticScope> first = CompletableFuture.supplyAsync(() -> registry.get("id"));
        CompletableFuture<DefaultAgenticScope> second = CompletableFuture.supplyAsync(() -> registry.get("id"));

        assertThat(first.get(10, SECONDS)).isSameAs(second.get(10, SECONDS));
    }
}
