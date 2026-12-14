package dev.langchain4j.agentic.resume;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.agentic.Agent;
import dev.langchain4j.agentic.AgenticServices;
import dev.langchain4j.agentic.UntypedAgent;
import dev.langchain4j.agentic.agent.ErrorRecoveryResult;
import dev.langchain4j.agentic.scope.AgenticScopeCheckpoint;
import dev.langchain4j.agentic.scope.AgenticScopeConflictException;
import dev.langchain4j.agentic.scope.AgenticScopeKey;
import dev.langchain4j.agentic.scope.AgenticScopeRegistry;
import dev.langchain4j.agentic.scope.AgenticScopeSerializer;
import dev.langchain4j.agentic.scope.AgenticScopeStore;
import dev.langchain4j.agentic.scope.DefaultAgenticScope;
import dev.langchain4j.exception.LangChain4jException;
import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.V;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * Two instances of the same agentic system share one store and resume the same saved call at once, for example
 * after a redelivered message: the first one to save the scope goes on, the other one stops.
 */
class ConcurrentResumeTest {

    public interface Workflow {
        @Agent
        String run(@MemoryId String memoryId, @V("input") String input);
    }

    /** Saves a scope only when the copy it holds still has the version the scope was loaded from. */
    static class VersionedStore implements AgenticScopeStore {
        final Map<AgenticScopeKey, String> json = new ConcurrentHashMap<>();

        @Override
        public boolean checksVersion() {
            return true;
        }

        @Override
        public boolean save(AgenticScopeKey key, DefaultAgenticScope scope) {
            json.put(key, AgenticScopeSerializer.toJson(scope));
            return true;
        }

        @Override
        public boolean save(AgenticScopeKey key, DefaultAgenticScope scope, long expectedVersion) {
            AtomicBoolean saved = new AtomicBoolean();
            json.compute(key, (k, current) -> {
                long currentVersion = current == null
                        ? 0
                        : AgenticScopeSerializer.fromJson(current).version();
                if (currentVersion != expectedVersion) {
                    return current;
                }
                saved.set(true);
                return AgenticScopeSerializer.toJson(scope);
            });
            return saved.get();
        }

        @Override
        public Optional<DefaultAgenticScope> load(AgenticScopeKey key) {
            return Optional.ofNullable(json.get(key)).map(AgenticScopeSerializer::fromJson);
        }

        @Override
        public boolean delete(AgenticScopeKey key) {
            return json.remove(key) != null;
        }

        @Override
        public Set<AgenticScopeKey> getAllKeys() {
            return json.keySet();
        }
    }

    /** Saves the scope through the registry it was created in or loaded from, as a step of an agentic system does. */
    private static void save(DefaultAgenticScope scope) {
        scope.save(AgenticScopeCheckpoint.Event.AGENT_COMPLETED, null, null);
    }

    @Test
    void only_one_of_two_instances_resuming_the_same_call_goes_on() throws Exception {
        VersionedStore store = new VersionedStore();

        // a first instance runs the call to its end, and the store keeps the copy saved right after "validate", as
        // if that instance died during "charge"
        VersionedStore recording = new VersionedStore() {
            @Override
            public boolean save(AgenticScopeKey key, DefaultAgenticScope scope, long expectedVersion) {
                String copy = AgenticScopeSerializer.toJson(scope);
                if (!store.json.containsKey(key) && copy.contains("validated") && copy.contains("__planner_state_")) {
                    store.json.put(key, copy);
                }
                return super.save(key, scope, expectedVersion);
            }
        };
        AgenticServices.sequenceBuilder(Workflow.class)
                .agenticScopeStore(recording)
                .subAgents(
                        AgenticServices.agentAction(s -> s.writeState("validated", true)),
                        AgenticServices.agentAction(s -> s.writeState("charged", true)),
                        AgenticServices.agentAction(s -> s.writeState("shipped", true)))
                .output(s -> "done")
                .build()
                .run("order-1", "in");
        assertThat(store.json).as("copy saved after validate").hasSize(1);
        long savedVersion =
                store.load(store.json.keySet().iterator().next()).orElseThrow().version();
        assertThat(savedVersion).isPositive();

        // two new instances resume the same call at the same time: both load the copy and run "charge", which was
        // running when the first instance died (at-least-once), but only the first one saving goes on to "ship"
        CountDownLatch bothCharging = new CountDownLatch(2);
        AtomicInteger charged = new AtomicInteger();
        AtomicInteger shipped = new AtomicInteger();
        Runnable instance = () -> AgenticServices.sequenceBuilder(Workflow.class)
                .agenticScopeStore(store)
                .subAgents(
                        AgenticServices.agentAction(s -> s.writeState("validated", true)),
                        AgenticServices.agentAction(s -> {
                            charged.incrementAndGet();
                            bothCharging.countDown();
                            try {
                                bothCharging.await(5, TimeUnit.SECONDS);
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                            }
                        }),
                        AgenticServices.agentAction(s -> shipped.incrementAndGet()))
                .output(s -> "done")
                .build()
                .run("order-1", "in");

        List<CompletableFuture<Void>> instances =
                List.of(CompletableFuture.runAsync(instance), CompletableFuture.runAsync(instance));
        List<Throwable> failures = instances.stream()
                .map(f -> f.handle((ok, e) -> e).join())
                .filter(e -> e != null)
                .toList();

        assertThat(charged.get()).as("charge runs").isEqualTo(2);
        assertThat(shipped.get()).as("ship runs").isEqualTo(1);
        assertThat(failures).hasSize(1);
        assertThat(failures.get(0)).hasRootCauseInstanceOf(AgenticScopeConflictException.class);
    }

    @Test
    void a_conflict_inside_a_nested_system_stops_the_call_whatever_the_error_handler() {
        VersionedStore store = new VersionedStore();
        List<String> ran = new CopyOnWriteArrayList<>();
        UntypedAgent nested = AgenticServices.sequenceBuilder()
                .subAgents(
                        AgenticServices.agentAction(s -> {
                            ran.add("b");
                            // another instance loads the scope and saves it, while this one is in the nested system
                            save(new AgenticScopeRegistry(Workflow.class.getName(), store).get("order-1"));
                        }),
                        AgenticServices.agentAction(s -> ran.add("c")))
                .build();
        Workflow workflow = AgenticServices.sequenceBuilder(Workflow.class)
                .agenticScopeStore(store)
                .subAgents(
                        AgenticServices.agentAction(s -> ran.add("a")),
                        nested,
                        AgenticServices.agentAction(s -> ran.add("d")))
                .errorHandler(context -> ErrorRecoveryResult.result("recovered"))
                .output(s -> "done")
                .build();

        // the step of the nested system is not saved, and that is no failure of an agent to recover from
        assertThatThrownBy(() -> workflow.run("order-1", "in")).isInstanceOf(AgenticScopeConflictException.class);
        assertThat(ran).containsExactly("a", "b");
    }

    @Test
    void a_failed_save_keeps_the_version_so_the_next_save_is_no_conflict() {
        AtomicBoolean failNext = new AtomicBoolean();
        VersionedStore store = new VersionedStore() {
            @Override
            public boolean save(AgenticScopeKey key, DefaultAgenticScope scope, long expectedVersion) {
                if (failNext.getAndSet(false)) {
                    throw new IllegalStateException("store down");
                }
                return super.save(key, scope, expectedVersion);
            }
        };
        AgenticScopeRegistry registry = new AgenticScopeRegistry("agent", store);
        DefaultAgenticScope scope = registry.create("id");
        assertThat(scope.version()).isEqualTo(1);

        failNext.set(true);
        assertThatThrownBy(() -> save(scope)).hasMessage("store down");
        assertThat(scope.version()).isEqualTo(1);

        save(scope);
        assertThat(scope.version()).isEqualTo(2);
        assertThat(registry.getInMemory("id")).isSameAs(scope);
    }

    @Test
    void the_second_instance_saving_the_same_version_gets_a_conflict() {
        VersionedStore store = new VersionedStore();
        new AgenticScopeRegistry("agent", store).create("id");

        AgenticScopeRegistry first = new AgenticScopeRegistry("agent", store);
        AgenticScopeRegistry second = new AgenticScopeRegistry("agent", store);
        DefaultAgenticScope firstScope = first.get("id");
        DefaultAgenticScope secondScope = second.get("id");

        save(firstScope);
        assertThatThrownBy(() -> save(secondScope))
                .isInstanceOf(AgenticScopeConflictException.class)
                .isInstanceOf(LangChain4jException.class);
        assertThat(second.getInMemory("id")).isNull();
        assertThat(secondScope.version()).isEqualTo(1);
    }

    @Test
    void a_store_not_checking_versions_keeps_last_write_wins_and_saves_no_version() {
        Map<AgenticScopeKey, String> saved = new ConcurrentHashMap<>();
        AgenticScopeStore store = new VersionedStore() {
            @Override
            public boolean checksVersion() {
                return false;
            }

            @Override
            public boolean save(AgenticScopeKey key, DefaultAgenticScope scope) {
                saved.put(key, AgenticScopeSerializer.toJson(scope));
                return false;
            }
        };
        AgenticScopeRegistry registry = new AgenticScopeRegistry("agent", store);
        DefaultAgenticScope scope = registry.create("id");
        save(scope);

        assertThat(scope.version()).isZero();
        assertThat(registry.getInMemory("id")).isSameAs(scope);
        assertThat(saved.get(new AgenticScopeKey("agent", "id"))).doesNotContain("version");
    }

    @Test
    void a_saved_copy_with_an_unknown_field_still_loads() {
        DefaultAgenticScope scope = new AgenticScopeRegistry("agent", new VersionedStore()).create("id");
        scope.writeState("k", "v");
        String json =
                AgenticScopeSerializer.toJson(scope).replace("\"memoryId\"", "\"fieldOfALaterRelease\":1,\"memoryId\"");
        assertThat(json).contains("fieldOfALaterRelease");

        DefaultAgenticScope loaded = AgenticScopeSerializer.fromJson(json);
        assertThat(loaded.readState("k")).isEqualTo("v");
        assertThat(loaded.version()).isEqualTo(1);
    }
}
