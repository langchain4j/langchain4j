package dev.langchain4j.agentic.resume;

import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.agentic.Agent;
import dev.langchain4j.agentic.AgenticServices;
import dev.langchain4j.agentic.scope.AgenticScope;
import dev.langchain4j.agentic.scope.ResultWithAgenticScope;
import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.V;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * An untyped agent receives the state of the scope as its input, without what the framework keeps there for itself.
 */
class UntypedAgentInputTest {

    private static final String EXECUTION_STATE_PREFIX = "__planner_state_";

    public interface Workflow {

        @Agent
        ResultWithAgenticScope<String> run(@MemoryId String memoryId, @V("input") String input);
    }

    @Test
    void untyped_agent_does_not_receive_the_execution_state_of_the_planners() {
        AtomicReference<Set<String>> stateKeysDuringTheUntypedAgent = new AtomicReference<>();
        Workflow workflow = AgenticServices.sequenceBuilder(Workflow.class)
                .subAgents(
                        AgenticServices.agentAction(scope -> scope.writeState("a", "a-done")),
                        AgenticServices.sequenceBuilder()
                                .name("untyped")
                                .subAgents(AgenticServices.agentAction(scope -> {
                                    stateKeysDuringTheUntypedAgent.set(
                                            Set.copyOf(scope.state().keySet()));
                                    scope.writeState("out", "done");
                                }))
                                .outputKey("out")
                                .build())
                .outputKey("out")
                .build();

        AgenticScope scope = workflow.run("untyped-input", "in").agenticScope();

        // the position of the sequence is in the scope while the untyped workflow runs, as a resume needs it there
        assertThat(stateKeysDuringTheUntypedAgent.get()).anyMatch(key -> key.startsWith(EXECUTION_STATE_PREFIX));

        // but it is no input of the untyped workflow, whose recorded invocation would otherwise keep it in the scope
        Map<String, Object> input = scope.agentInvocations("untyped").get(0).input();
        assertThat(input).containsEntry("input", "in").containsEntry("a", "a-done");
        assertThat(input.keySet()).noneMatch(key -> key.startsWith(EXECUTION_STATE_PREFIX));
    }
}
