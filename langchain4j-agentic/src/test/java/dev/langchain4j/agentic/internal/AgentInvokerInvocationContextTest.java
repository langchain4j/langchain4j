package dev.langchain4j.agentic.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNoException;

import dev.langchain4j.agentic.observability.AgentInvocationContext;
import dev.langchain4j.agentic.observability.AgentListener;
import dev.langchain4j.agentic.observability.AgentRequest;
import dev.langchain4j.agentic.observability.AgentResponse;
import dev.langchain4j.agentic.planner.AgentArgument;
import dev.langchain4j.agentic.scope.AgentInvocation;
import dev.langchain4j.agentic.scope.DefaultAgenticScope;
import dev.langchain4j.invocation.LangChain4jManaged;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The compatibility paths of the invocation contexts: the deprecated {@link AgentInvoker#invoke} without context and
 * a {@link PlannerExecutor} that does not report its own context.
 */
class AgentInvokerInvocationContextTest {

    public static class Echo {
        static volatile AgentInvocationContext seen;

        public String echo(String text) {
            seen = AgentInvocationContext.current();
            return "echo " + text;
        }
    }

    static class Recorder implements AgentListener {
        final List<AgentRequest> requests = new CopyOnWriteArrayList<>();
        final List<AgentResponse> responses = new CopyOnWriteArrayList<>();

        @Override
        public void beforeAgentInvocation(AgentRequest agentRequest) {
            requests.add(agentRequest);
        }

        @Override
        public void afterAgentInvocation(AgentResponse agentResponse) {
            responses.add(agentResponse);
        }
    }

    private Map<Class<? extends LangChain4jManaged>, LangChain4jManaged> previous;

    @BeforeEach
    void saveManaged() {
        previous = LangChain4jManaged.current();
        Echo.seen = null;
    }

    @AfterEach
    void restoreManaged() {
        LangChain4jManaged.restore(previous);
    }

    private static AgentInvoker echoInvoker(AgentListener listener) throws NoSuchMethodException {
        Method method = Echo.class.getMethod("echo", String.class);
        NonAiAgentInstance agent = new NonAiAgentInstance(
                Echo.class,
                "echo",
                "echoes its input",
                String.class,
                "echoed",
                false,
                List.of(new AgentArgument(String.class, "text")),
                listener);
        return AgentInvoker.fromMethod(agent, method);
    }

    @Test
    @SuppressWarnings("deprecation")
    void deprecated_invoke_without_context_is_a_new_invocation_child_of_the_current_one() throws Exception {
        Recorder recorder = new Recorder();
        AgentInvoker invoker = echoInvoker(recorder);
        DefaultAgenticScope scope = DefaultAgenticScope.ephemeralAgenticScope();
        AgentInvocationContext outer = AgentInvocationContext.root();
        LangChain4jManaged.setCurrent(Map.of(AgentInvocationContext.class, outer));

        Object result = invoker.invoke(
                scope, new Echo(), new AgentInvocationArguments(Map.of("text", "hi"), new Object[] {"hi"}));

        assertThat(result).isEqualTo("echo hi");
        AgentRequest request = recorder.requests.get(0);
        assertThat(recorder.requests).hasSize(1);
        assertThat(request.invocationId()).isNotNull().isNotEqualTo(outer.invocationId());
        assertThat(request.parentInvocationId()).isEqualTo(outer.invocationId());
        assertThat(recorder.responses)
                .singleElement()
                .satisfies(response -> assertThat(response.invocationContext()).isEqualTo(request.invocationContext()));
        // the agent method runs with the context of its own invocation, and the caller gets its own back
        assertThat(Echo.seen).isEqualTo(request.invocationContext());
        assertThat(AgentInvocationContext.current()).isSameAs(outer);
    }

    /** A planner written before the invocation contexts, relying on the default {@code invocationContext()}. */
    static class LegacyPlannerExecutor implements PlannerExecutor {
        final List<AgentInvocation> invoked = new CopyOnWriteArrayList<>();

        @Override
        public void onSubagentInvoked(AgentInvocation agentInvocation) {
            invoked.add(agentInvocation);
        }

        @Override
        public boolean propagateStreaming() {
            return false;
        }
    }

    @Test
    void subagents_of_a_planner_without_context_are_reported_without_parent() throws Exception {
        Recorder recorder = new Recorder();
        AgentExecutor executor = new AgentExecutor(echoInvoker(recorder), new Echo());
        DefaultAgenticScope scope = DefaultAgenticScope.ephemeralAgenticScope();
        scope.writeState("text", "hi");
        LegacyPlannerExecutor planner = new LegacyPlannerExecutor();
        // the context running on the thread is not the one of the planner, so it is not taken as the parent
        LangChain4jManaged.setCurrent(Map.of(AgentInvocationContext.class, AgentInvocationContext.root()));

        assertThat(planner.invocationContext()).isNull();
        assertThatNoException().isThrownBy(() -> executor.execute(scope, planner, false));

        assertThat(planner.invoked).extracting(AgentInvocation::output).containsExactly("echo hi");
        assertThat(recorder.requests).singleElement().satisfies(request -> {
            assertThat(request.invocationId()).isNotNull();
            assertThat(request.parentInvocationId()).isNull();
        });
        assertThat(recorder.responses)
                .singleElement()
                .satisfies(response -> assertThat(response.parentInvocationId()).isNull());
    }
}
