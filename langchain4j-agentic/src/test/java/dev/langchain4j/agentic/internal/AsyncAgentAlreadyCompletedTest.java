package dev.langchain4j.agentic.internal;

import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.agentic.AgenticServices;
import dev.langchain4j.agentic.scope.AgentInvocation;
import dev.langchain4j.agentic.scope.DefaultAgenticScope;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import org.junit.jupiter.api.Test;

/**
 * An asynchronous agent can complete before the planner is told that it was submitted: the planner then finds in the
 * scope what a synchronous agent would have left.
 */
class AsyncAgentAlreadyCompletedTest {

    private final CountDownLatch completed = new CountDownLatch(1);

    /** The executor of an asynchronous agent whose response is handled only once the agent completed. */
    private AgentExecutor completingBeforeItsPlannerIsNotified(Object result) {
        Object agent = AgenticServices.<Object>nonAiAgentBuilder(scope -> {
                    completed.countDown();
                    return result;
                })
                .name("agent")
                .outputKey("goal")
                .async(true)
                .build();
        AgentExecutor executor = AgentUtil.agentToExecutor(agent);
        AgentInvoker waiting = (AgentInvoker) Proxy.newProxyInstance(
                AgentInvoker.class.getClassLoader(), new Class<?>[] {AgentInvoker.class}, (proxy, method, args) -> {
                    if (method.getName().equals("outputKey")) {
                        assertThat(completed.await(10, TimeUnit.SECONDS)).isTrue();
                        // the response completes right after the agent returned
                        LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(100));
                    }
                    try {
                        return method.invoke(executor.agentInvoker(), args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
        return new AgentExecutor(waiting, executor.agent());
    }

    /** What the planner finds under the output key of the agent when it is told that the agent was submitted. */
    private Object foundByThePlanner(Object result) {
        DefaultAgenticScope scope = DefaultAgenticScope.ephemeralAgenticScope();
        AtomicReference<Object> found = new AtomicReference<>("not notified");
        completingBeforeItsPlannerIsNotified(result)
                .execute(
                        scope,
                        new PlannerExecutor() {
                            @Override
                            public void onAsyncSubagentSubmitted(AgentInvocation invocation, Runnable trackInvocation) {
                                found.set(scope.hasState("goal") ? scope.state().get("goal") : null);
                                trackInvocation.run();
                            }

                            @Override
                            public void onSubagentInvoked(AgentInvocation agentInvocation) {}

                            @Override
                            public boolean propagateStreaming() {
                                return false;
                            }
                        },
                        false);
        return found.get();
    }

    @Test
    void null_result_leaves_no_key() {
        assertThat(foundByThePlanner(null)).isNull();
    }

    @Test
    void result_is_already_in_the_place_of_the_response() {
        assertThat(foundByThePlanner("result")).isEqualTo("result");
    }
}
