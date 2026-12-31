package dev.langchain4j.agentic.resume;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import dev.langchain4j.agentic.Agent;
import dev.langchain4j.agentic.AgenticServices;
import dev.langchain4j.agentic.observability.AgentListener;
import dev.langchain4j.agentic.observability.AgentRequest;
import dev.langchain4j.agentic.scope.AgenticScope;
import dev.langchain4j.agentic.scope.AgenticScopeKey;
import dev.langchain4j.agentic.scope.AgenticScopeStore;
import dev.langchain4j.agentic.scope.InMemoryAgenticScopeStore;
import dev.langchain4j.agentic.scope.ResultWithAgenticScope;
import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.V;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * An untyped agent receives the state of the scope as its input, without what the framework keeps there for itself.
 */
class UntypedAgentInputTest {

    private static final String EXECUTION_STATE_PREFIX = "__planner_state_";
    private static final String MEMORY_ID = "untyped-input";
    private static final AgenticScopeKey KEY = new AgenticScopeKey(Workflow.class.getName(), MEMORY_ID);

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

        AgenticScope scope = workflow.run(MEMORY_ID, "in").agenticScope();

        // the position of the sequence is in the scope while the untyped workflow runs, as a resume needs it there
        assertThat(stateKeysDuringTheUntypedAgent.get()).anyMatch(key -> key.startsWith(EXECUTION_STATE_PREFIX));

        // but it is no input of the untyped workflow, whose recorded invocation would otherwise keep it in the scope
        Map<String, Object> input = scope.agentInvocations("untyped").get(0).input();
        assertThat(input).containsEntry("input", "in").containsEntry("a", "a-done");
        assertThat(input.keySet()).noneMatch(key -> key.startsWith(EXECUTION_STATE_PREFIX));
    }

    /** Releases the asynchronous agent of a test. */
    private final CountDownLatch release = new CountDownLatch(1);

    @AfterEach
    void releaseTheAgentLeftRunning() {
        release.countDown();
    }

    /** An asynchronous agent, running until it is released, then a nested workflow that does not read its result. */
    private Workflow anAsyncAgentThenAnUntypedWorkflow(AgenticScopeStore store, AgentListener listener) {
        return AgenticServices.sequenceBuilder(Workflow.class)
                .subAgents(
                        AgenticServices.<Object>nonAiAgentBuilder(scope -> {
                                    try {
                                        release.await();
                                    } catch (InterruptedException e) {
                                        Thread.currentThread().interrupt();
                                    }
                                    return "late-done";
                                })
                                .name("late")
                                .outputKey("late")
                                .async(true)
                                .build(),
                        AgenticServices.sequenceBuilder()
                                .name("untyped")
                                .subAgents(AgenticServices.agentAction(scope -> scope.writeState("out", "done")))
                                .outputKey("out")
                                .build())
                .outputKey("out")
                .agenticScopeStore(store)
                .listener(listener)
                .build();
    }

    @Test
    void scope_is_loaded_again_when_an_untyped_agent_was_invoked_while_an_asynchronous_one_was_running() {
        InMemoryAgenticScopeStore store = new InMemoryAgenticScopeStore();
        AgenticScope scope = anAsyncAgentThenAnUntypedWorkflow(store, new AgentListener() {})
                .run(MEMORY_ID, "in")
                .agenticScope();

        // while that agent is still running
        assertThat(store.load(KEY).orElseThrow().readState("out")).isEqualTo("done");
        // what is not available yet is no input of the untyped agent
        assertThat(scope.agentInvocations("untyped").get(0).input())
                .containsEntry("input", "in")
                .doesNotContainKey("late");

        release.countDown();
        await().atMost(10, SECONDS).until(() -> "late-done".equals(scope.state().get("late")));

        // and once it completed, also by going back to a checkpoint
        await().atMost(10, SECONDS)
                .until(() -> "late-done".equals(store.load(KEY).orElseThrow().readState("late")));
        scope.rollback(scope.checkpoints().get(0).id());
        assertThat(scope.readState("late")).isEqualTo("late-done");
    }

    @Test
    void result_of_an_asynchronous_agent_completing_while_an_untyped_workflow_starts_is_saved() {
        InMemoryAgenticScopeStore store = new InMemoryAgenticScopeStore();
        AgentListener completingItBeforeTheUntypedWorkflow = new AgentListener() {
            @Override
            public void beforeAgentInvocation(AgentRequest request) {
                // its input was already taken from the scope
                if (request.agentName().equals("untyped")) {
                    release.countDown();
                    await().atMost(10, SECONDS)
                            .until(() -> "late-done"
                                    .equals(request.agenticScope().state().get("late")));
                }
            }

            @Override
            public boolean inheritedBySubagents() {
                return true;
            }
        };

        AgenticScope scope = anAsyncAgentThenAnUntypedWorkflow(store, completingItBeforeTheUntypedWorkflow)
                .run(MEMORY_ID, "in")
                .agenticScope();

        assertThat(scope.state()).containsEntry("late", "late-done");
        assertThat(store.load(KEY).orElseThrow().state()).containsEntry("late", "late-done");
    }
}
