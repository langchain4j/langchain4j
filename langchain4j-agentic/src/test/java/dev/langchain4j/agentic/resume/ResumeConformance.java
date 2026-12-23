package dev.langchain4j.agentic.resume;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

import dev.langchain4j.agentic.scope.AgenticScopeCheckpoint;
import dev.langchain4j.agentic.scope.AgenticScopeCheckpointStore;
import dev.langchain4j.agentic.scope.AgenticScopeKey;
import dev.langchain4j.agentic.scope.AgenticScopePersister;
import dev.langchain4j.agentic.scope.AgenticScopeSerializer;
import dev.langchain4j.agentic.scope.AgenticScopeStore;
import dev.langchain4j.agentic.scope.DefaultAgenticScope;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;

/**
 * Checks that an agentic system resumes soundly from every copy of its {@code AgenticScope} that it saves while it
 * runs, as it has to after a crash.
 * <p>
 * The scenario builds a new instance of the system and invokes it once, with a memory id, so that its scope is saved.
 * It is first run to its end, with a store recording every save. Then, for each saved copy, a new instance is invoked
 * again on a store holding that copy, and has to:
 * <ul>
 *     <li>return, within a time limit;</li>
 *     <li>return the result of the first run;</li>
 *     <li>not run again an agent that had completed when the copy was saved, and run the others as many times as the
 *     first run still had to.</li>
 * </ul>
 * All of it is checked twice: with a store that keeps only the latest copy, which is given one after each agent of the
 * root system, and with a store that keeps checkpoints, which is also given one after each agent of the nested ones.
 * <p>
 * The copies saved once the run is over, which hold no state of a run in progress, are not resumed: a call on them
 * is a new call. What a new call on the same memory id does depends on the system, so it is only required to return
 * without failing.
 * <p>
 * The agents of the scenario must be deterministic, must report each of their executions with
 * {@link AgentRuns#completed(String)} as their last statement, and, when they run in parallel, must complete in a
 * fixed order in the first run, for instance by sleeping when {@link AgentRuns#firstRun()} is {@code true}: an agent
 * that has written its output and not yet notified its planner when another one triggers a save is legitimately run
 * again.
 */
public final class ResumeConformance {

    private static final String EXECUTION_STATE_PREFIX = "__planner_state_";

    private static final Duration DEFAULT_TIME_LIMIT = Duration.ofSeconds(10);

    private ResumeConformance() {}

    /**
     * The executions of the agents of the system under test in one call.
     */
    public static final class AgentRuns {

        private final List<String> completed = new CopyOnWriteArrayList<>();
        private final boolean firstRun;

        private AgentRuns(boolean firstRun) {
            this.firstRun = firstRun;
        }

        /**
         * Reports that the agent with the given name completed one execution.
         */
        public void completed(String agentName) {
            completed.add(agentName);
        }

        /**
         * @return whether this is the first run of the scenario, and not a run resumed from a saved copy
         */
        public boolean firstRun() {
            return firstRun;
        }

        private Map<String, Integer> counts() {
            Map<String, Integer> counts = new TreeMap<>();
            completed.forEach(agentName -> counts.merge(agentName, 1, Integer::sum));
            return counts;
        }
    }

    /**
     * Builds a new instance of the system under test, whose agents report to the given runs, and invokes it once,
     * always with the same memory id and the same arguments.
     */
    @FunctionalInterface
    public interface Scenario {

        Object run(AgentRuns runs) throws Exception;
    }

    public static void assertSoundResume(Scenario scenario) {
        assertSoundResume(scenario, DEFAULT_TIME_LIMIT);
    }

    public static void assertSoundResume(Scenario scenario, Duration timeLimit) {
        assertSoundResume(scenario, timeLimit, RecordingStore::new);
        assertSoundResume(scenario, timeLimit, RecordingCheckpointStore::new);
    }

    private static void assertSoundResume(
            Scenario scenario, Duration timeLimit, Function<AgentRuns, RecordingStore> newStore) {
        try {
            AgentRuns firstRuns = new AgentRuns(true);
            RecordingStore firstStore = newStore.apply(firstRuns);
            AgenticScopePersister.setStore(firstStore);
            Object expectedResult;
            try {
                expectedResult = scenario.run(firstRuns);
            } catch (Exception e) {
                throw new AssertionError("The first run of the scenario failed", e);
            }
            Map<String, Integer> expectedRuns = firstRuns.counts();
            List<Save> saves = firstStore.saves();
            assertThat(saves)
                    .as("saves of the first run: the root agent of the scenario needs a memory id for its scope to be saved")
                    .isNotEmpty();
            assertThat(saves.stream().map(Save::key).distinct())
                    .as("the scenario must use one memory id")
                    .hasSize(1);

            // the copies saved after the last one holding a run in progress are the scope as it is between two calls:
            // a call on them is a new call, not a resumed one
            int lastCopyOfTheRun = -1;
            for (int i = 0; i < saves.size(); i++) {
                if (holdsRunInProgress(saves.get(i))) {
                    lastCopyOfTheRun = i;
                }
            }
            assertThat(lastCopyOfTheRun)
                    .as("copies of the scope holding a run in progress, saved under keys starting with '"
                            + EXECUTION_STATE_PREFIX + "': without them, no resume is checked")
                    .isNotNegative();

            List<String> failures = new ArrayList<>();
            String secondCallFailure = callAgain(scenario, firstStore, timeLimit);
            if (secondCallFailure != null) {
                failures.add("a second call on the same memory id: " + secondCallFailure);
            }
            for (int i = 0; i <= lastCopyOfTheRun; i++) {
                Save save = saves.get(i);
                String failure = resumeFrom(scenario, save, expectedResult, expectedRuns, timeLimit, newStore);
                if (failure != null) {
                    failures.add("save #" + i + " of " + saves.size() + ", taken after " + save.completedRuns() + ": "
                            + failure);
                }
            }
            if (!failures.isEmpty()) {
                fail("The system does not resume soundly: " + failures.size() + " problems with the " + saves.size()
                        + " copies of its scope saved in a " + firstStore.getClass().getSimpleName() + " by a run that executed " + expectedRuns + " and returned '"
                        + expectedResult + "':\n- " + String.join("\n- ", failures));
            }
        } finally {
            AgenticScopePersister.setStore(null);
        }
    }

    private static boolean holdsRunInProgress(Save save) {
        return AgenticScopeSerializer.fromJson(save.json()).state().keySet().stream()
                .anyMatch(key -> key.startsWith(EXECUTION_STATE_PREFIX));
    }

    /**
     * The outcome of a call: its result, or what went wrong.
     */
    private record Outcome(Object result, String failure) {}

    private static Outcome call(Scenario scenario, AgentRuns runs, Duration timeLimit) {
        FutureTask<Object> call = new FutureTask<>(() -> scenario.run(runs));
        // a daemon thread, left behind if the call never returns: the loop of a system that hangs ignores interrupts
        Thread thread = new Thread(call, "resume-conformance");
        thread.setDaemon(true);
        thread.start();
        try {
            return new Outcome(call.get(timeLimit.toMillis(), TimeUnit.MILLISECONDS), null);
        } catch (TimeoutException e) {
            return new Outcome(null, "the call did not return within " + timeLimit.toMillis() + " ms, after running "
                    + runs.counts() + "; it is at " + topFrames(thread));
        } catch (ExecutionException e) {
            return new Outcome(null, "the call failed with " + e.getCause() + ", after running " + runs.counts());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

    /**
     * Invokes the system again once its first run is over, on the scope that the run left in the given store.
     *
     * @return what went wrong, or {@code null} if the call returned
     */
    private static String callAgain(Scenario scenario, RecordingStore store, Duration timeLimit) {
        AgenticScopePersister.setStore(store);
        return call(scenario, new AgentRuns(false), timeLimit).failure();
    }

    /**
     * @return what went wrong, or {@code null} if the system resumed soundly from the given copy
     */
    private static String resumeFrom(
            Scenario scenario,
            Save save,
            Object expectedResult,
            Map<String, Integer> expectedRuns,
            Duration timeLimit,
            Function<AgentRuns, RecordingStore> newStore) {
        AgentRuns runs = new AgentRuns(false);
        RecordingStore store = newStore.apply(runs);
        store.latest.put(save.key(), save.json());
        AgenticScopePersister.setStore(store);

        Outcome outcome = call(scenario, runs, timeLimit);
        if (outcome.failure() != null) {
            return outcome.failure();
        }
        Object result = outcome.result();

        Map<String, Integer> remainingRuns = new TreeMap<>(expectedRuns);
        save.completedRuns().forEach((agentName, count) -> remainingRuns.merge(agentName, -count, Integer::sum));
        remainingRuns.values().removeIf(count -> count == 0);

        List<String> problems = new ArrayList<>();
        if (!runs.counts().equals(remainingRuns)) {
            problems.add("the resumed call ran " + runs.counts() + " instead of " + remainingRuns);
        }
        if (!Objects.equals(result, expectedResult)) {
            problems.add("the resumed call returned '" + result + "'");
        }
        return problems.isEmpty() ? null : String.join(", and ", problems);
    }

    private static String topFrames(Thread thread) {
        StackTraceElement[] stackTrace = thread.getStackTrace();
        List<String> frames = new ArrayList<>();
        for (int i = 0; i < Math.min(3, stackTrace.length); i++) {
            frames.add(stackTrace[i].toString());
        }
        return String.join(" < ", frames);
    }

    /**
     * A copy of the scope saved by the first run, with the executions completed at that moment.
     */
    private record Save(AgenticScopeKey key, String json, Map<String, Integer> completedRuns) {}

    /** Keeps the latest copy of the scope, and records all the ones it was given for the test. */
    private static class RecordingStore implements AgenticScopeStore {

        private final AgentRuns runs;
        private final List<Save> saves = new CopyOnWriteArrayList<>();
        private final Map<AgenticScopeKey, String> latest = new ConcurrentHashMap<>();

        private RecordingStore(AgentRuns runs) {
            this.runs = runs;
        }

        private List<Save> saves() {
            return List.copyOf(saves);
        }

        @Override
        public boolean save(AgenticScopeKey key, DefaultAgenticScope agenticScope) {
            String json = AgenticScopeSerializer.toJson(agenticScope);
            saves.add(new Save(key, json, runs.counts()));
            latest.put(key, json);
            return true;
        }

        @Override
        public Optional<DefaultAgenticScope> load(AgenticScopeKey key) {
            return Optional.ofNullable(latest.get(key)).map(AgenticScopeSerializer::fromJson);
        }

        @Override
        public boolean delete(AgenticScopeKey key) {
            return latest.remove(key) != null;
        }

        @Override
        public Set<AgenticScopeKey> getAllKeys() {
            return latest.keySet();
        }
    }

    /** The same for a store that keeps checkpoints, which is given the copies saved at every depth. */
    private static final class RecordingCheckpointStore extends RecordingStore implements AgenticScopeCheckpointStore {

        private RecordingCheckpointStore(AgentRuns runs) {
            super(runs);
        }

        @Override
        public void saveCheckpoint(
                AgenticScopeKey key, AgenticScopeCheckpoint checkpoint, DefaultAgenticScope agenticScope) {
            save(key, agenticScope);
        }

        @Override
        public List<AgenticScopeCheckpoint> checkpoints(AgenticScopeKey key) {
            return List.of();
        }

        @Override
        public Optional<DefaultAgenticScope> loadCheckpoint(AgenticScopeKey key, long checkpointId) {
            return Optional.empty();
        }
    }
}
