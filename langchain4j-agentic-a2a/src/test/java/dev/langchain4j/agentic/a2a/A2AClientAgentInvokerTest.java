package dev.langchain4j.agentic.a2a;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import dev.langchain4j.agentic.UntypedAgent;
import dev.langchain4j.agentic.agent.MissingArgumentException;
import dev.langchain4j.agentic.internal.AgentInvocationArguments;
import dev.langchain4j.agentic.scope.DefaultAgenticScope;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import org.a2aproject.sdk.spec.AgentCapabilities;
import org.a2aproject.sdk.spec.AgentCard;
import org.junit.jupiter.api.Test;

class A2AClientAgentInvokerTest {

    private static A2AClientAgentInvoker untypedInvoker() throws NoSuchMethodException {
        AgentCard agentCard = AgentCard.builder()
                .name("generate")
                .description("Generate content")
                .version("1.0.0")
                .url("http://localhost")
                .capabilities(new AgentCapabilities(false, false, false, List.of()))
                .defaultInputModes(List.of("text"))
                .defaultOutputModes(List.of("text"))
                .skills(List.of())
                .supportedInterfaces(List.of())
                .build();

        A2AClientInstance clientInstance = mock(A2AClientInstance.class);
        when(clientInstance.name()).thenReturn(agentCard.name());
        when(clientInstance.inputKeys()).thenReturn(new String[] {"topic"});

        Method invoke = UntypedAgent.class.getMethod("invoke", Map.class);
        return new A2AClientAgentInvoker(clientInstance, invoke);
    }

    @Test
    void untyped_invocation_arguments_are_a_snapshot_of_the_state() throws NoSuchMethodException {
        DefaultAgenticScope agenticScope = DefaultAgenticScope.ephemeralAgenticScope();
        agenticScope.writeState("topic", "dragons");

        AgentInvocationArguments args = untypedInvoker().toInvocationArguments(agenticScope);

        // The arguments must be the state as it was at invocation time, not a live view of it.
        assertThat(args.namedArgs()).isNotSameAs(agenticScope.state());
        assertThat(args.namedArgs()).isEqualTo(Map.of("topic", "dragons"));
        assertThat(args.positionalArgs()).containsExactly(args.namedArgs());

        agenticScope.writeState("story", "A story about dragons");
        assertThat(args.namedArgs()).isEqualTo(Map.of("topic", "dragons"));
    }

    @Test
    void untyped_invocation_arguments_do_not_contain_non_serializable_state_values() throws NoSuchMethodException {
        DefaultAgenticScope agenticScope = DefaultAgenticScope.ephemeralAgenticScope();
        agenticScope.writeState("topic", "dragons");
        agenticScope.writeState("pendingResult", new CompletableFuture<>());

        AgentInvocationArguments args = untypedInvoker().toInvocationArguments(agenticScope);

        assertThat(agenticScope.state()).containsKey("pendingResult");
        assertThat(args.namedArgs()).isEqualTo(Map.of("topic", "dragons"));
    }

    @Test
    void untyped_invocation_arguments_reject_a_missing_input() throws NoSuchMethodException {
        DefaultAgenticScope agenticScope = DefaultAgenticScope.ephemeralAgenticScope();

        assertThatThrownBy(() -> untypedInvoker().toInvocationArguments(agenticScope))
                .isInstanceOf(MissingArgumentException.class)
                .hasMessageContaining("topic");
    }

    @Test
    void typed_agent_invoked_again_receives_the_recorded_arguments() throws NoSuchMethodException {
        A2AClientInstance clientInstance = mock(A2AClientInstance.class);
        when(clientInstance.name()).thenReturn("generate");
        Method generateStory = Agents.DeclarativeA2ACreativeWriter.class.getMethod("generateStory", String.class);
        A2AClientAgentInvoker invoker = new A2AClientAgentInvoker(clientInstance, generateStory);
        DefaultAgenticScope agenticScope = DefaultAgenticScope.ephemeralAgenticScope();
        agenticScope.writeState("topic", "what the scope holds now");

        AgentInvocationArguments args =
                invoker.toInvocationArguments(agenticScope, Map.of("topic", "the item of a mapped copy"));

        assertThat(invoker.replaysRecordedArguments()).isTrue();
        assertThat(args.namedArgs()).containsEntry("topic", "the item of a mapped copy");
    }

    @Test
    void untyped_agent_invoked_again_reads_the_scope() throws NoSuchMethodException {
        A2AClientAgentInvoker invoker = untypedInvoker();
        DefaultAgenticScope agenticScope = DefaultAgenticScope.ephemeralAgenticScope();
        agenticScope.writeState("topic", "dragons");

        assertThat(invoker.replaysRecordedArguments()).isFalse();
        assertThat(invoker.toInvocationArguments(agenticScope, Map.of("topic", "recorded")).namedArgs())
                .isEqualTo(Map.of("topic", "dragons"));
    }
}
