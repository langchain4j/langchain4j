package dev.langchain4j.agentic.patterns.goap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import dev.langchain4j.agentic.Agent;
import dev.langchain4j.agentic.AgenticServices;
import dev.langchain4j.agentic.patterns.goap.DependencyGraphSearch.Node;
import dev.langchain4j.agentic.planner.AgentArgument;
import dev.langchain4j.agentic.planner.AgentInstance;
import dev.langchain4j.agentic.planner.AgenticSystemTopology;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.service.UserMessage;
import dev.langchain4j.service.V;
import java.lang.reflect.Type;
import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class DependencyGraphSearchTest {

    private static final ChatModel STUB_MODEL = new ChatModel() {
        @Override
        public ChatResponse chat(ChatRequest request) {
            return ChatResponse.builder().aiMessage(AiMessage.from("ok")).build();
        }
    };

    public interface DraftAgent {
        @Agent(description = "Creates an initial draft", outputKey = "draft")
        @UserMessage("Draft about {{topic}}")
        String draft(@V("topic") String topic);
    }

    public interface RefineAgent {
        @Agent(description = "Refines an existing draft", outputKey = "draft")
        @UserMessage("Refine {{draft}}")
        String refine(@V("draft") String draft);
    }

    public interface PublishAgent {
        @Agent(description = "Publishes a draft", outputKey = "published")
        @UserMessage("Publish {{draft}}")
        String publish(@V("draft") String draft);
    }

    public interface PublishingWorkflow {
        @Agent(description = "Publishes an article from a topic", outputKey = "published")
        @UserMessage("Publish about {{topic}}")
        String publish(@V("topic") String topic);
    }

    public interface SummaryAgent {
        @Agent(description = "Summarizes a topic", outputKey = "summary")
        @UserMessage("Summarize {{topic}}")
        String summarize(@V("topic") String topic);
    }

    public interface UnmatchedWorkflow {
        @Agent(description = "Summarizes unrelated input", outputKey = "summary")
        @UserMessage("Summarize {{unrelated}}")
        String summarize(@V("unrelated") String unrelated);
    }

    @Test
    void should_return_null_promptly_for_unactivated_self_loop() {
        Node topic = new Node("topic");
        Node draft = new Node("draft");
        Node published = new Node("published");
        topic.addOutput(draft);
        draft.addOutput(draft);
        draft.addOutput(published);

        List<Node> path =
                assertTimeoutPreemptively(Duration.ofSeconds(5), () -> DependencyGraphSearch.search(published, topic));
        assertThat(path).isNull();
    }

    @Test
    void should_fail_with_illegal_state_in_planner_for_unactivated_self_loop() {
        DraftAgent draftAgent = AgenticServices.agentBuilder(DraftAgent.class)
                .chatModel(STUB_MODEL)
                .build();
        RefineAgent refineAgent = AgenticServices.agentBuilder(RefineAgent.class)
                .chatModel(STUB_MODEL)
                .build();
        PublishAgent publishAgent = AgenticServices.agentBuilder(PublishAgent.class)
                .chatModel(STUB_MODEL)
                .build();

        PublishingWorkflow workflow = AgenticServices.plannerBuilder(PublishingWorkflow.class)
                .subAgents(draftAgent, refineAgent, publishAgent)
                .planner(GoalOrientedPlanner::new)
                .build();

        assertTimeoutPreemptively(
                Duration.ofSeconds(5),
                () -> assertThatThrownBy(() -> workflow.publish("ai"))
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessageContaining("No path found for goal: published"));
    }

    @Test
    void should_return_null_promptly_for_unactivated_mutual_cycle() {
        Node topic = new Node("topic");
        Node draft = new Node("draft");
        Node review = new Node("review");
        Node published = new Node("published");
        topic.addOutput(draft);
        draft.addOutput(review);
        review.addOutput(draft);
        review.addOutput(published);

        List<Node> path =
                assertTimeoutPreemptively(Duration.ofSeconds(5), () -> DependencyGraphSearch.search(published, topic));
        assertThat(path).isNull();
    }

    @Test
    void should_find_path_when_cycle_entry_node_is_already_precondition() {
        Node en = new Node("en");
        Node fr = new Node("fr");
        Node summary = new Node("summary");
        en.addOutput(fr);
        fr.addOutput(en);
        fr.addOutput(summary);

        List<Node> path =
                assertTimeoutPreemptively(Duration.ofSeconds(5), () -> DependencyGraphSearch.search(summary, en));
        assertThat(path).containsExactly(en, fr, summary);
    }

    @Test
    void should_handle_deep_acyclic_diamond_dag_without_exponential_blowup() {
        Node start = new Node("start");
        Node prevA = start;
        Node prevB = start;
        for (int i = 0; i < 30; i++) {
            Node a = new Node("a" + i);
            Node b = new Node("b" + i);
            prevA.addOutput(a);
            prevB.addOutput(a);
            prevA.addOutput(b);
            prevB.addOutput(b);
            prevA = a;
            prevB = b;
        }
        Node goal = new Node("goal");
        prevA.addOutput(goal);
        prevB.addOutput(goal);

        List<Node> path =
                assertTimeoutPreemptively(Duration.ofSeconds(5), () -> DependencyGraphSearch.search(goal, start));
        assertThat(path).isNotNull().startsWith(start).endsWith(goal);
        assertThat(path).hasSize(62);
        // Verify every node appears after all of its input dependencies.
        for (int i = 0; i < path.size(); i++) {
            List<Node> earlier = path.subList(0, i);
            assertThat(earlier).containsAll(path.get(i).getInputNodes());
        }
    }

    @Test
    void should_return_empty_path_for_unmatched_preconditions() {
        AgentInstance summarizer = stubAgentInstance("summarizer", "summary", List.of("topic"));
        GoalOrientedSearchGraph graph = new GoalOrientedSearchGraph(List.of(summarizer));

        assertThat(graph.search(List.of("unrelated"), "summary")).isEmpty();

        SummaryAgent summaryAgent = AgenticServices.agentBuilder(SummaryAgent.class)
                .chatModel(STUB_MODEL)
                .build();
        UnmatchedWorkflow workflow = AgenticServices.plannerBuilder(UnmatchedWorkflow.class)
                .subAgents(summaryAgent)
                .planner(GoalOrientedPlanner::new)
                .build();

        assertThatThrownBy(() -> workflow.summarize("hello"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("No path found for goal: summary");
    }

    @Test
    void should_return_goal_path_when_multiple_start_nodes_already_contain_goal() {
        Node other = new Node("other");
        Node goal = new Node("goal");
        other.addOutput(goal);

        Set<Node> otherFirst = new LinkedHashSet<>();
        otherFirst.add(other);
        otherFirst.add(goal);

        Set<Node> goalFirst = new LinkedHashSet<>();
        goalFirst.add(goal);
        goalFirst.add(other);

        assertThat(DependencyGraphSearch.search(goal, otherFirst)).isNotNull().containsExactlyInAnyOrder(other, goal);
        assertThat(DependencyGraphSearch.search(goal, goalFirst)).isNotNull().containsExactlyInAnyOrder(other, goal);
    }

    @Test
    void should_find_shortest_valid_path_for_multi_input_and_dependencies() {
        Node a = new Node("a");
        Node b = new Node("b");
        Node c = new Node("c");
        Node d = new Node("d");
        Node goal = new Node("goal");
        a.addOutput(b);
        a.addOutput(c);
        b.addOutput(d);
        c.addOutput(d);
        d.addOutput(goal);

        List<Node> path = DependencyGraphSearch.search(goal, a);
        assertThat(path).isNotNull().startsWith(a).endsWith(goal).hasSize(5);
        assertThat(path.subList(1, 3)).containsExactlyInAnyOrder(b, c);
        assertThat(path.get(3)).isEqualTo(d);
    }

    private static AgentInstance stubAgentInstance(String name, String outputKey, List<String> argumentNames) {
        List<AgentArgument> args = argumentNames.stream()
                .map(n -> new AgentArgument(String.class, n))
                .toList();
        return new AgentInstance() {
            @Override
            public Class<?> type() {
                return Object.class;
            }

            @Override
            public Class<? extends dev.langchain4j.agentic.planner.Planner> plannerType() {
                return null;
            }

            @Override
            public String name() {
                return name;
            }

            @Override
            public String agentId() {
                return name;
            }

            @Override
            public String description() {
                return name;
            }

            @Override
            public Type outputType() {
                return String.class;
            }

            @Override
            public String outputKey() {
                return outputKey;
            }

            @Override
            public List<AgentArgument> arguments() {
                return args;
            }

            @Override
            public List<AgentInstance> subagents() {
                return List.of();
            }

            @Override
            public AgenticSystemTopology topology() {
                return AgenticSystemTopology.AI_AGENT;
            }

            @Override
            public AgentInstance parent() {
                return null;
            }

            @Override
            public boolean async() {
                return false;
            }
        };
    }
}
