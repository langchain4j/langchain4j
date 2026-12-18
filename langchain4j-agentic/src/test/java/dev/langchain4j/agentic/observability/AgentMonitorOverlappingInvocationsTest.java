package dev.langchain4j.agentic.observability;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import dev.langchain4j.agentic.Agent;
import dev.langchain4j.agentic.AgenticServices;
import dev.langchain4j.agentic.UntypedAgent;
import dev.langchain4j.service.V;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * Two invocations of the same agent, with the same agent id, can be in progress at the same time in one scope
 * without a parallel workflow or a parallel mapper: an asynchronous agent inside a loop, whose output nothing in the
 * loop reads, is submitted again by the next iteration while the previous submission is still running. The monitor
 * records one node per invocation, under the iteration that submitted it, instead of merging them.
 */
class AgentMonitorOverlappingInvocationsTest {

    public static class Plan {
        private final AtomicInteger iteration = new AtomicInteger();

        @Agent(outputKey = "plan")
        public String plan(@V("input") String input) {
            return input + "-" + iteration.incrementAndGet();
        }
    }

    /** Holds every invocation until both are running, so they overlap. */
    public static class Notify {
        private final CountDownLatch bothRunning = new CountDownLatch(2);

        @Agent(async = true, outputKey = "notified")
        public String notify(@V("plan") String plan) throws InterruptedException {
            bothRunning.countDown();
            if (!bothRunning.await(5, SECONDS)) {
                throw new IllegalStateException("the two invocations of notify did not overlap");
            }
            return "notified " + plan;
        }
    }

    /** Collects the failures of the monitor, which the agentic system only logs. */
    static class RecordingMonitor extends AgentMonitor {
        final List<Throwable> failures = new CopyOnWriteArrayList<>();

        @Override
        public void beforeAgentInvocation(AgentRequest agentRequest) {
            try {
                super.beforeAgentInvocation(agentRequest);
            } catch (RuntimeException e) {
                failures.add(e);
                throw e;
            }
        }

        @Override
        public void afterAgentInvocation(AgentResponse agentResponse) {
            try {
                super.afterAgentInvocation(agentResponse);
            } catch (RuntimeException e) {
                failures.add(e);
                throw e;
            }
        }
    }

    @Test
    void overlapping_invocations_of_an_async_agent_in_a_loop_are_recorded_separately() {
        RecordingMonitor monitor = new RecordingMonitor();
        UntypedAgent step = AgenticServices.sequenceBuilder()
                .name("step")
                .subAgents(new Plan(), new Notify())
                .build();
        UntypedAgent root = AgenticServices.loopBuilder()
                .name("root")
                .subAgents(step)
                .maxIterations(2)
                .listener(monitor)
                .build();

        root.invoke(Map.of("input", "release"));

        await().atMost(10, SECONDS)
                .until(() -> !monitor.successfulExecutions().isEmpty()
                        || !monitor.failedExecutions().isEmpty()
                        || !monitor.failures.isEmpty());

        assertThat(monitor.failures).isEmpty();
        assertThat(monitor.successfulExecutions()).hasSize(1);
        List<AgentInvocation> iterations =
                monitor.successfulExecutions().get(0).topLevelInvocations().nestedInvocations();
        assertThat(iterations).hasSize(2);
        for (int i = 0; i < 2; i++) {
            List<AgentInvocation> agents = iterations.get(i).nestedInvocations();
            assertThat(agents)
                    .extracting(invocation -> invocation.agent().name())
                    .containsExactly("plan", "notify");
            assertThat(agents.get(1).output()).isEqualTo("notified release-" + (i + 1));
        }
    }
}
