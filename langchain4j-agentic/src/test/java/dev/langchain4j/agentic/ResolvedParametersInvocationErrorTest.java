package dev.langchain4j.agentic;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.agentic.agent.AgentInvocationException;
import dev.langchain4j.agentic.declarative.AgentListenerSupplier;
import dev.langchain4j.agentic.declarative.DeclarativeUtil;
import dev.langchain4j.agentic.declarative.SequenceAgent;
import dev.langchain4j.agentic.declarative.SupplierParameterResolver;
import dev.langchain4j.agentic.observability.AgentInvocationError;
import dev.langchain4j.agentic.observability.AgentListener;
import dev.langchain4j.agentic.observability.AgentRequest;
import dev.langchain4j.service.V;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * A failure resolving a parameter of a non-AI agent provided by a {@link SupplierParameterResolver} is reported to
 * the listeners as a failed invocation of the agent, under the invocation of its planner.
 */
class ResolvedParametersInvocationErrorTest {

    /** Marks the parameters provided by the test resolver, as a dependency injection container would do. */
    @Retention(RetentionPolicy.RUNTIME)
    @Target(ElementType.PARAMETER)
    @interface Injected {}

    static class Formatter {
        String format(String text) {
            return text.toUpperCase();
        }
    }

    /** Records the ids of the invocations and failures of the agent it is registered on and of its subagents. */
    static class InvocationIdsListener implements AgentListener {
        final List<AgentRequest> requests = new CopyOnWriteArrayList<>();
        final List<AgentInvocationError> errors = new CopyOnWriteArrayList<>();

        @Override
        public void beforeAgentInvocation(AgentRequest agentRequest) {
            requests.add(agentRequest);
        }

        @Override
        public void onAgentInvocationError(AgentInvocationError agentInvocationError) {
            errors.add(agentInvocationError);
        }

        @Override
        public boolean inheritedBySubagents() {
            return true;
        }
    }

    static final InvocationIdsListener LISTENER = new InvocationIdsListener();
    static final IllegalStateException UNAVAILABLE = new IllegalStateException("formatter not available");

    public static class GreetingAgent {

        @Agent(outputKey = "greeting")
        public static String greet(@V("name") String name, @Injected Formatter formatter) {
            return formatter.format("Hello " + name);
        }
    }

    public interface ListenedGreetingSequence {

        @SequenceAgent(outputKey = "greeting", subAgents = GreetingAgent.class)
        String run(@V("name") String name);

        @AgentListenerSupplier
        static AgentListener listener() {
            return LISTENER;
        }
    }

    @AfterEach
    void clearResolvers() {
        DeclarativeUtil.getSupplierParameterResolvers().clear();
    }

    @Test
    void failing_resolution_of_a_non_ai_agent_parameter_is_reported_as_an_invocation_under_the_planner() {
        DeclarativeUtil.addSupplierParameterResolver(new SupplierParameterResolver() {
            @Override
            public boolean supports(Context context) {
                return context.parameter().isAnnotationPresent(Injected.class);
            }

            @Override
            public Object resolve(Context context) {
                throw UNAVAILABLE;
            }
        });

        ListenedGreetingSequence sequence = AgenticServices.createAgenticSystem(ListenedGreetingSequence.class);

        assertThatThrownBy(() -> sequence.run("Mario"))
                .isInstanceOf(AgentInvocationException.class)
                .hasMessage("Failed to resolve the parameters of agent 'greet'")
                .hasCause(UNAVAILABLE);

        // the agent is never invoked: the failed resolution is reported as an invocation of its own, under the planner
        assertThat(LISTENER.requests).extracting(AgentRequest::agentName).containsExactly("run");
        String sequenceId = LISTENER.requests.get(0).invocationId();
        assertThat(LISTENER.errors)
                .filteredOn(error -> error.agentName().equals("greet"))
                .singleElement()
                .satisfies(error -> {
                    assertThat(error.error()).hasCause(UNAVAILABLE);
                    assertThat(error.invocationId()).isNotNull().isNotEqualTo(sequenceId);
                    assertThat(error.parentInvocationId()).isEqualTo(sequenceId);
                });
    }
}
