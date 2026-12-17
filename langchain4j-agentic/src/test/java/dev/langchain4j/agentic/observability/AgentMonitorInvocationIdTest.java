package dev.langchain4j.agentic.observability;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNoException;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import dev.langchain4j.agentic.Agent;
import dev.langchain4j.agentic.AgenticServices;
import dev.langchain4j.agentic.UntypedAgent;
import dev.langchain4j.agentic.agent.ErrorRecoveryResult;
import dev.langchain4j.agentic.planner.AgentInstance;
import dev.langchain4j.agentic.planner.AgenticSystemTopology;
import dev.langchain4j.agentic.scope.AgenticScope;
import dev.langchain4j.service.V;
import dev.langchain4j.spi.ExecutorProvider;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * The monitor pairs the events of an invocation and nests it under its parent by invocation id, so that concurrent
 * invocations of the same agent are not merged, and a late invocation is nested under the parent invocation that
 * triggered it.
 */
class AgentMonitorInvocationIdTest {

    // ---- parallel mapper ----

    public static class Upper {
        @Agent(outputKey = "upper")
        public String upper(@V("item") String item) {
            return item.toUpperCase();
        }
    }

    @Test
    void parallel_mapper_same_agent_gets_one_node_per_item() {
        AgentMonitor monitor = new AgentMonitor();
        UntypedAgent mapper = AgenticServices.parallelMapperBuilder()
                .name("mapper")
                .subAgents(new Upper())
                .itemsProvider("items")
                .outputKey("uppers")
                .build();
        UntypedAgent root = AgenticServices.sequenceBuilder()
                .name("root")
                .subAgents(mapper)
                .outputKey("uppers")
                .listener(monitor)
                .build();

        assertThat(root.invoke(Map.of("items", List.of("x", "y", "z")))).isEqualTo(List.of("X", "Y", "Z"));

        assertThat(monitor.successfulExecutions()).hasSize(1);
        AgentInvocation top = monitor.successfulExecutions().get(0).topLevelInvocations();
        assertThat(top.nestedInvocations()).hasSize(1);
        AgentInvocation mapperInvocation = top.nestedInvocations().get(0);
        assertThat(mapperInvocation.agent().name()).isEqualTo("mapper");
        assertThat(mapperInvocation.nestedInvocations()).hasSize(3);
        assertThat(mapperInvocation.nestedInvocations())
                .allSatisfy(item -> assertThat(item.done()).isTrue());
        assertThat(mapperInvocation.nestedInvocations())
                .extracting(AgentInvocation::output)
                .containsExactlyInAnyOrder("X", "Y", "Z");
    }

    // ---- concurrent invocations of the very same agent ----

    @Test
    void concurrent_invocations_of_the_same_agent_are_not_merged() {
        AgentMonitor monitor = new AgentMonitor();
        AgenticScope scope = stubScope("same-agent");
        AgentInstance root = stubAgent("root", null);
        AgentInstance worker = stubAgent("worker", root);

        AgentInvocationContext rootCtx = AgentInvocationContext.root();
        AgentInvocationContext first = AgentInvocationContext.childOf(rootCtx);
        AgentInvocationContext second = AgentInvocationContext.childOf(rootCtx);

        monitor.beforeAgentInvocation(new AgentRequest(rootCtx, scope, root, Map.of()));
        monitor.beforeAgentInvocation(new AgentRequest(first, scope, worker, Map.of("n", 1)));
        monitor.beforeAgentInvocation(new AgentRequest(second, scope, worker, Map.of("n", 2)));
        // the first one started ends last
        monitor.afterAgentInvocation(new AgentResponse(second, scope, worker, Map.of("n", 2), "two"));
        monitor.afterAgentInvocation(new AgentResponse(first, scope, worker, Map.of("n", 1), "one"));
        monitor.afterAgentInvocation(new AgentResponse(rootCtx, scope, root, Map.of(), "done"));

        assertThat(monitor.successfulExecutions()).hasSize(1);
        List<AgentInvocation> workers =
                monitor.successfulExecutions().get(0).topLevelInvocations().nestedInvocations();
        assertThat(workers).hasSize(2);
        assertThat(workers)
                .extracting(invocation -> invocation.inputs().get("n"))
                .containsExactly(1, 2);
        assertThat(workers).extracting(AgentInvocation::output).containsExactly("one", "two");
    }

    @Test
    void error_of_an_invocation_never_started_is_tolerated() {
        AgentMonitor monitor = new AgentMonitor();
        AgenticScope scope = stubScope("orphan-error");
        AgentInstance root = stubAgent("root", null);
        AgentInstance guarded = stubAgent("guarded", root);
        RuntimeException conditionFailure = new RuntimeException("condition failed");

        AgentInvocationContext rootCtx = AgentInvocationContext.root();
        monitor.beforeAgentInvocation(new AgentRequest(rootCtx, scope, root, Map.of()));
        // an activation condition failure is reported as an invocation of its own, without a before
        assertThatNoException()
                .isThrownBy(() -> monitor.onAgentInvocationError(new AgentInvocationError(
                        AgentInvocationContext.childOf(rootCtx), scope, guarded, Map.of(), conditionFailure)));
        monitor.onAgentInvocationError(
                new AgentInvocationError(rootCtx, scope, root, Map.of(), new RuntimeException("propagated")));

        assertThat(monitor.failedExecutionsFor("orphan-error")).singleElement().satisfies(execution -> {
            assertThat(execution.error().error()).isSameAs(conditionFailure);
            assertThat(execution.ongoingInvocations()).isEmpty();
        });
    }

    // ---- async retry after its parent completed ----

    public static class Analysis {
        @Agent(outputKey = "decision")
        public String analyze(@V("input") String input) {
            return "promote " + input;
        }
    }

    public static class FailingOnceRemediation {
        private final AtomicInteger attempts = new AtomicInteger();

        @Agent(async = true, outputKey = "fix")
        public String remediate(@V("decision") String decision) {
            if (attempts.getAndIncrement() == 0) {
                throw new IllegalStateException("sandbox unavailable");
            }
            return "fixed after " + decision;
        }
    }

    /** Records the ids of the requests and errors it sees, alongside the monitor. */
    static class Recorder extends AgentMonitor {
        final List<AgentRequest> requests = new CopyOnWriteArrayList<>();
        final List<AgentInvocationError> errors = new CopyOnWriteArrayList<>();

        @Override
        public void beforeAgentInvocation(AgentRequest agentRequest) {
            requests.add(agentRequest);
            super.beforeAgentInvocation(agentRequest);
        }

        @Override
        public void onAgentInvocationError(AgentInvocationError agentInvocationError) {
            errors.add(agentInvocationError);
            super.onAgentInvocationError(agentInvocationError);
        }
    }

    private final ExecutorService singleThread = Executors.newSingleThreadExecutor();
    private final CountDownLatch rootReturned = new CountDownLatch(1);
    // an asynchronous agent runs on the executor of the global ExecutorProvider, which neither the agent nor the
    // workflow builders let a test replace: the provider registered before each test is restored after it
    private final ExecutorProvider previousExecutorProvider = ExecutorProvider.get();

    @AfterEach
    void releaseTheExecutor() {
        try {
            rootReturned.countDown();
            singleThread.shutdownNow();
        } finally {
            ExecutorProvider.set(previousExecutorProvider);
        }
    }

    @Test
    void async_retry_after_parent_completed_nested_under_parent() {
        // the executor starts nothing before the root call returned, so the remediation of the first iteration,
        // and its retry, run after both invocations of its parent completed
        ExecutorProvider.set(() -> singleThread);
        singleThread.submit(() -> awaitLatch(rootReturned));

        Recorder monitor = new Recorder();
        UntypedAgent analysis = AgenticServices.sequenceBuilder()
                .name("analysis")
                .subAgents(new Analysis(), new FailingOnceRemediation())
                .outputKey("decision")
                .build();
        UntypedAgent root = AgenticServices.loopBuilder()
                .name("root")
                .subAgents(analysis)
                .maxIterations(2)
                .outputKey("decision")
                .listener(monitor)
                .errorHandler(errorContext -> ErrorRecoveryResult.retry())
                .build();

        assertThat(root.invoke(Map.of("input", "canary"))).isEqualTo("promote canary");
        MonitoredExecution execution =
                monitor.ongoingExecutions().values().iterator().next();
        List<AgentInvocation> analyses = execution.topLevelInvocations().nestedInvocations();
        assertThat(analyses)
                .hasSize(2)
                .allSatisfy(invocation -> assertThat(invocation.done()).isTrue());
        assertThat(execution.ongoingInvocations())
                .extracting(invocation -> invocation.agent().name())
                .containsExactly("remediate", "remediate");

        rootReturned.countDown();
        await().atMost(10, SECONDS).until(() -> monitor.ongoingExecutions().isEmpty());

        assertThat(monitor.failedExecutions()).isEmpty();
        assertThat(monitor.successfulExecutions()).hasSize(1);

        List<AgentRequest> analysisRequests = monitor.requests.stream()
                .filter(r -> r.agentName().equals("analysis"))
                .toList();
        List<AgentRequest> remediations = monitor.requests.stream()
                .filter(r -> r.agentName().equals("remediate"))
                .toList();
        assertThat(analysisRequests).hasSize(2);
        assertThat(remediations).hasSize(3);
        AgentInvocationError failure = monitor.errors.stream()
                .filter(e -> e.agentName().equals("remediate"))
                .findFirst()
                .orElseThrow();
        // the retry is a new invocation that keeps the parent of the failed attempt: the first iteration of the
        // analysis, whose invocation had completed when the executor started it
        assertThat(failure.parentInvocationId())
                .isEqualTo(analysisRequests.get(0).invocationId());
        assertThat(remediations)
                .filteredOn(r -> !r.invocationId().equals(failure.invocationId()))
                .extracting(AgentRequest::parentInvocationId)
                .containsExactlyInAnyOrder(
                        analysisRequests.get(0).invocationId(),
                        analysisRequests.get(1).invocationId());

        // and the monitor nests it there, not under the latest invocation of the analysis
        assertThat(analyses.get(0).nestedInvocations())
                .extracting(invocation -> invocation.agent().name())
                .containsExactly("analyze", "remediate", "remediate");
        assertThat(analyses.get(1).nestedInvocations())
                .extracting(invocation -> invocation.agent().name())
                .containsExactly("analyze", "remediate");
        assertThat(analyses.get(0).nestedInvocations().get(2).output()).isEqualTo("fixed after promote canary");
    }

    // ---- nesting by id only, for the events carrying an invocation context ----

    @Test
    void unknown_parent_id_is_nested_under_the_top_level_invocation_not_guessed_by_agent_id() {
        AgentMonitor monitor = new AgentMonitor();
        AgenticScope scope = stubScope("unknown-parent");
        AgentInstance root = stubAgent("root", null);
        AgentInstance workflow = stubAgent("workflow", root);
        AgentInstance step = stubAgent("step", workflow);

        AgentInvocationContext rootCtx = AgentInvocationContext.root();
        AgentInvocationContext workflowCtx = AgentInvocationContext.childOf(rootCtx);
        // the parent id is not one this execution recorded: the ongoing workflow is not assumed to be its parent
        AgentInvocationContext stepCtx = AgentInvocationContext.childOf(AgentInvocationContext.root());

        monitor.beforeAgentInvocation(new AgentRequest(rootCtx, scope, root, Map.of()));
        monitor.beforeAgentInvocation(new AgentRequest(workflowCtx, scope, workflow, Map.of()));
        monitor.beforeAgentInvocation(new AgentRequest(stepCtx, scope, step, Map.of()));
        monitor.afterAgentInvocation(new AgentResponse(stepCtx, scope, step, Map.of(), "step"));
        monitor.afterAgentInvocation(new AgentResponse(workflowCtx, scope, workflow, Map.of(), "workflow"));
        monitor.afterAgentInvocation(new AgentResponse(rootCtx, scope, root, Map.of(), "done"));

        AgentInvocation top = monitor.successfulExecutions().get(0).topLevelInvocations();
        assertThat(top.nestedInvocations())
                .extracting(invocation -> invocation.agent().agentId())
                .containsExactly("workflow", "step");
        assertThat(top.nestedInvocations().get(0).nestedInvocations()).isEmpty();
    }

    @Test
    void resumed_children_are_nested_through_the_new_id_of_their_resumed_parent() {
        AgentMonitor monitor = new AgentMonitor();
        AgenticScope scope = stubScope("resume-by-id");
        AgentInstance root = stubAgent("root", null);
        AgentInstance workflow = stubAgent("workflow", root);
        AgentInstance step = stubAgent("step", workflow);

        AgentInvocationContext rootCtx = AgentInvocationContext.root();
        AgentInvocationContext workflowCtx = AgentInvocationContext.childOf(rootCtx);
        monitor.beforeAgentInvocation(new AgentRequest(rootCtx, scope, root, Map.of()));
        monitor.beforeAgentInvocation(new AgentRequest(workflowCtx, scope, workflow, Map.of()));
        monitor.onAgenticSystemSuspended(scope);

        // the resume invokes the root and the workflow again, with new ids
        AgentInvocationContext resumedRootCtx = AgentInvocationContext.root();
        AgentInvocationContext resumedWorkflowCtx = AgentInvocationContext.childOf(resumedRootCtx);
        AgentInvocationContext stepCtx = AgentInvocationContext.childOf(resumedWorkflowCtx);
        monitor.beforeAgentInvocation(new AgentRequest(resumedRootCtx, scope, root, Map.of()));
        monitor.beforeAgentInvocation(new AgentRequest(resumedWorkflowCtx, scope, workflow, Map.of()));
        monitor.beforeAgentInvocation(new AgentRequest(stepCtx, scope, step, Map.of()));
        monitor.afterAgentInvocation(new AgentResponse(stepCtx, scope, step, Map.of(), "step"));
        monitor.afterAgentInvocation(new AgentResponse(resumedWorkflowCtx, scope, workflow, Map.of(), "workflow"));
        monitor.afterAgentInvocation(new AgentResponse(resumedRootCtx, scope, root, Map.of(), "done"));

        assertThat(monitor.successfulExecutions()).hasSize(1);
        AgentInvocation top = monitor.successfulExecutions().get(0).topLevelInvocations();
        assertThat(top.nestedInvocations()).singleElement().satisfies(workflowInvocation -> {
            assertThat(workflowInvocation.agent().agentId()).isEqualTo("workflow");
            assertThat(workflowInvocation.done()).isTrue();
            assertThat(workflowInvocation.nestedInvocations())
                    .extracting(invocation -> invocation.agent().agentId())
                    .containsExactly("step");
        });
    }

    @Test
    void concurrent_resumes_of_the_same_agent_continue_its_suspended_invocation_only_once() throws Exception {
        for (int round = 0; round < 5; round++) {
            AgentMonitor monitor = new AgentMonitor();
            AgenticScope scope = stubScope("concurrent-resumes-" + round);
            AgentInstance root = stubAgent("root", null);
            AgentInstance worker = stubAgent("worker", root);

            AgentInvocationContext rootCtx = AgentInvocationContext.root();
            AgentInvocationContext workerCtx = AgentInvocationContext.childOf(rootCtx);
            monitor.beforeAgentInvocation(new AgentRequest(rootCtx, scope, root, Map.of()));
            monitor.beforeAgentInvocation(new AgentRequest(workerCtx, scope, worker, Map.of()));
            monitor.onAgenticSystemSuspended(scope);

            // both resumes read the id of their agent at the same time, before looking for its suspended invocation:
            // with an unsynchronized match both find it, while a serialized match times the barrier out
            CyclicBarrier bothResuming = new CyclicBarrier(2);
            AgentInvocationContext firstCtx = AgentInvocationContext.childOf(rootCtx);
            AgentInvocationContext secondCtx = AgentInvocationContext.childOf(rootCtx);
            AgentInstance firstWorker = rendezvousAgent("worker", root, bothResuming);
            AgentInstance secondWorker = rendezvousAgent("worker", root, bothResuming);
            ExecutorService resumers = Executors.newFixedThreadPool(2);
            try {
                Future<?> first = resumers.submit(
                        () -> monitor.beforeAgentInvocation(new AgentRequest(firstCtx, scope, firstWorker, Map.of())));
                Future<?> second = resumers.submit(() ->
                        monitor.beforeAgentInvocation(new AgentRequest(secondCtx, scope, secondWorker, Map.of())));
                first.get(10, SECONDS);
                second.get(10, SECONDS);
            } finally {
                resumers.shutdownNow();
            }

            MonitoredExecution execution = monitor.ongoingExecutionFor("concurrent-resumes-" + round);
            // the root, the continued worker and a new invocation of the worker, each known by a single id
            assertThat(execution.ongoingInvocations()).hasSize(3).doesNotHaveDuplicates();

            monitor.afterAgentInvocation(new AgentResponse(firstCtx, scope, worker, Map.of(), "first"));
            monitor.afterAgentInvocation(new AgentResponse(secondCtx, scope, worker, Map.of(), "second"));
            monitor.afterAgentInvocation(new AgentResponse(rootCtx, scope, root, Map.of(), "done"));

            AgentInvocation top = monitor.successfulExecutions().get(0).topLevelInvocations();
            assertThat(top.nestedInvocations())
                    .hasSize(2)
                    .extracting(AgentInvocation::output)
                    .containsExactlyInAnyOrder("first", "second");
        }
    }

    @Test
    void loop_iteration_indexes_stay_unique_under_concurrent_invocations() throws Exception {
        int threads = 8;
        for (int round = 0; round < 20; round++) {
            AgentMonitor monitor = new AgentMonitor();
            AgenticScope scope = stubScope("loop-indexes-" + round);
            AgentInstance loop = stubAgent("loop", null);
            when(loop.topology()).thenReturn(AgenticSystemTopology.LOOP);
            AgentInstance step = stubAgent("step", loop);
            AgentInvocationContext loopCtx = AgentInvocationContext.root();
            monitor.beforeAgentInvocation(new AgentRequest(loopCtx, scope, loop, Map.of()));

            CyclicBarrier start = new CyclicBarrier(threads);
            ExecutorService pool = Executors.newFixedThreadPool(threads);
            try {
                List<Future<?>> futures = new java.util.ArrayList<>();
                for (int i = 0; i < threads; i++) {
                    futures.add(pool.submit(() -> {
                        start.await(10, SECONDS);
                        monitor.beforeAgentInvocation(
                                new AgentRequest(AgentInvocationContext.childOf(loopCtx), scope, step, Map.of()));
                        return null;
                    }));
                }
                for (Future<?> future : futures) {
                    future.get(10, SECONDS);
                }
            } finally {
                pool.shutdownNow();
            }

            List<AgentInvocation> steps =
                    monitor.ongoingExecutionFor(scope).topLevelInvocations().nestedInvocations();
            assertThat(steps)
                    .extracting(AgentInvocation::iterationIndex)
                    .containsExactlyInAnyOrderElementsOf(
                            java.util.stream.IntStream.range(0, threads).boxed().toList());
        }
    }

    @Test
    void invocation_ids_are_released_when_the_execution_ends_but_kept_while_it_is_suspended() {
        AgentMonitor monitor = new AgentMonitor();
        AgenticScope scope = stubScope("released-ids");
        AgentInstance root = stubAgent("root", null);
        AgentInstance step = stubAgent("step", root);
        when(root.subagents()).thenReturn(List.of(step));
        monitor.setRootAgent(root);

        AgentInvocationContext rootCtx = AgentInvocationContext.root();
        AgentInvocationContext stepCtx = AgentInvocationContext.childOf(rootCtx);
        monitor.beforeAgentInvocation(new AgentRequest(rootCtx, scope, root, Map.of()));
        monitor.beforeAgentInvocation(new AgentRequest(stepCtx, scope, step, Map.of()));
        monitor.afterAgentInvocation(new AgentResponse(stepCtx, scope, step, Map.of(), "step"));
        monitor.onAgenticSystemSuspended(scope);

        MonitoredExecution execution = monitor.ongoingExecutionFor("released-ids");
        assertThat(execution.suspended()).isTrue();
        assertThat(execution.knownInvocationIds()).isEqualTo(2);

        AgentInvocationContext resumedRootCtx = AgentInvocationContext.root();
        AgentInvocationContext resumedStepCtx = AgentInvocationContext.childOf(resumedRootCtx);
        monitor.beforeAgentInvocation(new AgentRequest(resumedRootCtx, scope, root, Map.of()));
        monitor.beforeAgentInvocation(new AgentRequest(resumedStepCtx, scope, step, Map.of()));
        monitor.afterAgentInvocation(new AgentResponse(resumedStepCtx, scope, step, Map.of(), "resumed step"));
        monitor.afterAgentInvocation(new AgentResponse(resumedRootCtx, scope, root, Map.of(), "done"));

        assertThat(monitor.successfulExecutions()).singleElement().isSameAs(execution);
        assertThat(execution.knownInvocationIds()).isZero();
        // the retained tree does not need the ids
        assertThat(execution.topLevelInvocations().nestedInvocations())
                .extracting(AgentInvocation::output)
                .containsExactly("step", "resumed step");
        assertThat(HtmlReportGenerator.generateReport(monitor)).contains("resumed step");
    }

    private static AgentInstance rendezvousAgent(String agentId, AgentInstance parent, CyclicBarrier barrier) {
        AgentInstance agent = stubAgent(agentId, parent);
        java.util.concurrent.atomic.AtomicBoolean waited = new java.util.concurrent.atomic.AtomicBoolean();
        when(agent.agentId()).thenAnswer(invocation -> {
            if (waited.compareAndSet(false, true)) {
                try {
                    barrier.await(500, java.util.concurrent.TimeUnit.MILLISECONDS);
                } catch (Exception e) {
                    // the other resume is not there yet: it waits for this one to complete
                }
            }
            return agentId;
        });
        return agent;
    }

    private static AgentInstance stubAgent(String agentId, AgentInstance parent) {
        AgentInstance agent = mock(AgentInstance.class);
        when(agent.agentId()).thenReturn(agentId);
        when(agent.name()).thenReturn(agentId);
        when(agent.parent()).thenReturn(parent);
        when(agent.topology()).thenReturn(AgenticSystemTopology.SEQUENCE);
        return agent;
    }

    private static AgenticScope stubScope(Object memoryId) {
        AgenticScope scope = mock(AgenticScope.class);
        when(scope.memoryId()).thenReturn(memoryId);
        return scope;
    }

    private static void awaitLatch(CountDownLatch latch) {
        try {
            latch.await(10, SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
