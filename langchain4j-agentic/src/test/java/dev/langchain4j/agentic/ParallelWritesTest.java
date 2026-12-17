package dev.langchain4j.agentic;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import dev.langchain4j.agentic.declarative.K;
import dev.langchain4j.agentic.declarative.TypedKey;
import dev.langchain4j.agentic.internal.AgentUtil;
import dev.langchain4j.agentic.internal.AsyncResponse;
import dev.langchain4j.agentic.observability.AgentListener;
import dev.langchain4j.agentic.observability.AgentRequest;
import dev.langchain4j.agentic.planner.AgentArgument;
import dev.langchain4j.agentic.scope.DefaultAgenticScope;
import dev.langchain4j.service.V;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * What an agent writes to the scope is not overwritten by an older value, which an agent running in parallel had read
 * before: the input of a nested agentic system, the result of an asynchronous agent, a value converted to the type of
 * an argument.
 */
class ParallelWritesTest {

    public interface TypedWorkflow {

        @Agent(name = "nested", outputKey = "seen")
        Object run(@V("x") String x);
    }

    public static class X implements TypedKey<String> {

        @Override
        public String name() {
            return "x";
        }

        @Override
        public String defaultValue() {
            return "default";
        }
    }

    public interface WorkflowWithDefault {

        @Agent(name = "nested", outputKey = "seen")
        Object run(@K(X.class) String x);
    }

    public record Person(String name) {}

    private static Object readingX() {
        return AgenticServices.agentAction(scope -> scope.writeState("seen", scope.readState("x")));
    }

    /** Runs the nested system in parallel with an agent that writes x after the nested system was given its input. */
    private static Map<String, Object> inParallelWithAnAgentWritingX(Object nested, Map<String, Object> input) {
        CountDownLatch inputRead = new CountDownLatch(1);
        CountDownLatch written = new CountDownLatch(1);
        AgentListener pausingTheNestedSystem = new AgentListener() {
            @Override
            public void beforeAgentInvocation(AgentRequest request) {
                if (request.agentName().equals("nested")) {
                    inputRead.countDown();
                    awaitLatch(written);
                }
            }

            @Override
            public boolean inheritedBySubagents() {
                return true;
            }
        };
        UntypedAgent parallel = AgenticServices.parallelBuilder()
                .subAgents(nested, AgenticServices.agentAction(scope -> {
                    awaitLatch(inputRead);
                    scope.writeState("x", "new");
                    written.countDown();
                }))
                .listener(pausingTheNestedSystem)
                .output(scope -> Map.of("x", scope.readState("x"), "seen", scope.readState("seen")))
                .build();
        return (Map<String, Object>) parallel.invoke(input);
    }

    private static void awaitLatch(CountDownLatch latch) {
        try {
            assertThat(latch.await(10, SECONDS)).isTrue();
        } catch (InterruptedException e) {
            throw new RuntimeException(e);
        }
    }

    @Test
    void nested_untyped_workflow_does_not_overwrite_what_a_parallel_agent_wrote() {
        Object nested = AgenticServices.sequenceBuilder()
                .name("nested")
                .subAgents(readingX())
                .outputKey("seen")
                .build();

        assertThat(inParallelWithAnAgentWritingX(nested, Map.of("x", "old")))
                .containsEntry("x", "new")
                .containsEntry("seen", "new");
    }

    @Test
    void nested_typed_workflow_does_not_overwrite_what_a_parallel_agent_wrote() {
        Object nested = AgenticServices.sequenceBuilder(TypedWorkflow.class)
                .subAgents(readingX())
                .build();

        assertThat(inParallelWithAnAgentWritingX(nested, Map.of("x", "old")))
                .containsEntry("x", "new")
                .containsEntry("seen", "new");
    }

    @Test
    void default_argument_of_a_nested_workflow_does_not_overwrite_what_a_parallel_agent_wrote() {
        Object nested = AgenticServices.sequenceBuilder(WorkflowWithDefault.class)
                .subAgents(readingX())
                .build();

        assertThat(inParallelWithAnAgentWritingX(nested, Map.of()))
                .containsEntry("x", "new")
                .containsEntry("seen", "new");
    }

    @Test
    void agents_of_a_nested_workflow_read_the_default_value_of_its_argument() {
        UntypedAgent workflow = AgenticServices.sequenceBuilder()
                .subAgents(AgenticServices.sequenceBuilder(WorkflowWithDefault.class)
                        .subAgents(readingX())
                        .build())
                .outputKey("seen")
                .build();

        assertThat(workflow.invoke(Map.of())).isEqualTo("default");
    }

    @Test
    void agents_of_a_mapped_workflow_read_its_item_and_not_the_value_already_in_the_scope() {
        UntypedAgent mapper = AgenticServices.parallelMapperBuilder()
                .subAgents(AgenticServices.sequenceBuilder(TypedWorkflow.class)
                        .subAgents(readingX())
                        .build())
                .itemsProvider("items")
                .outputKey("results")
                .build();

        assertThat(mapper.invoke(Map.of("items", List.of("item"), "x", "old"))).isEqualTo(List.of("item"));
    }

    @Test
    void agent_waiting_for_an_asynchronous_result_does_not_overwrite_what_a_parallel_agent_wrote() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        DefaultAgenticScope scope = DefaultAgenticScope.ephemeralAgenticScope();
        scope.writeState("x", new AsyncResponse<>(() -> {
            awaitLatch(release);
            return "result";
        }));
        AtomicReference<Object> read = new AtomicReference<>();
        Thread reader = new Thread(() -> read.set(scope.readState("x")));
        reader.start();
        await().atMost(10, SECONDS).until(() -> reader.getState() == Thread.State.WAITING);

        scope.writeState("x", "new");
        release.countDown();
        reader.join(10_000);

        assertThat(read.get()).isEqualTo("result");
        assertThat(scope.readState("x")).isEqualTo("new");
    }

    @Test
    void converted_argument_does_not_overwrite_what_a_parallel_agent_wrote() {
        DefaultAgenticScope scope = DefaultAgenticScope.ephemeralAgenticScope();
        Map<String, Object> writtenAgainWhileConverted = new HashMap<>(Map.of("name", "old")) {
            @Override
            public Set<Map.Entry<String, Object>> entrySet() {
                scope.writeState("person", new Person("new"));
                return super.entrySet();
            }
        };
        scope.writeState("person", writtenAgainWhileConverted);

        Object[] arguments = AgentUtil.agentInvocationArguments(
                        scope, List.of(new AgentArgument(Person.class, "person")))
                .positionalArgs();

        assertThat(arguments).containsExactly(new Person("old"));
        assertThat(scope.readState("person")).isEqualTo(new Person("new"));
    }
}
