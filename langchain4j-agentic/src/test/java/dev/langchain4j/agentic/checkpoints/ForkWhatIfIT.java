package dev.langchain4j.agentic.checkpoints;

import static dev.langchain4j.agentic.Models.baseModel;
import static dev.langchain4j.agentic.checkpoints.CheckpointITSupport.agentsOf;
import static dev.langchain4j.agentic.checkpoints.CheckpointITSupport.checkpointAfter;
import static dev.langchain4j.agentic.checkpoints.CheckpointITSupport.described;
import static dev.langchain4j.agentic.checkpoints.CheckpointITSupport.tokensOf;
import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.agentic.Agent;
import dev.langchain4j.agentic.AgenticServices;
import dev.langchain4j.agentic.Agents.AudienceEditor;
import dev.langchain4j.agentic.Agents.CreativeWriter;
import dev.langchain4j.agentic.Agents.StyleEditor;
import dev.langchain4j.agentic.observability.AgentMonitor;
import dev.langchain4j.agentic.observability.MonitoredExecution;
import dev.langchain4j.agentic.scope.AgenticScope;
import dev.langchain4j.agentic.scope.AgenticScopeAccess;
import dev.langchain4j.agentic.scope.AgenticScopeCheckpoint;
import dev.langchain4j.agentic.scope.AgenticScopeCheckpoint.Event;
import dev.langchain4j.agentic.scope.InMemoryAgenticScopeStore;
import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.V;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/**
 * What if: one draft is written once, then edited in three other styles at the same time, each in a fork of the
 * scope taken at the checkpoint after the draft.
 */
@EnabledIfEnvironmentVariable(named = "OPENAI_API_KEY", matches = ".+")
class ForkWhatIfIT {

    public interface StoryWriter extends AgenticScopeAccess {

        @Agent
        String write(
                @MemoryId String memoryId,
                @V("topic") String topic,
                @V("audience") String audience,
                @V("style") String style);
    }

    @Test
    void one_draft_three_styles() {
        AgentMonitor monitor = new AgentMonitor();

        CreativeWriter writer = AgenticServices.agentBuilder(CreativeWriter.class)
                .chatModel(baseModel())
                .name("writer")
                .outputKey("story")
                .build();
        AudienceEditor audienceEditor = AgenticServices.agentBuilder(AudienceEditor.class)
                .chatModel(baseModel())
                .name("audienceEditor")
                .outputKey("story")
                .build();
        StyleEditor styleEditor = AgenticServices.agentBuilder(StyleEditor.class)
                .chatModel(baseModel())
                .name("styleEditor")
                .outputKey("story")
                .build();

        StoryWriter storyWriter = AgenticServices.sequenceBuilder(StoryWriter.class)
                .subAgents(writer, audienceEditor, styleEditor)
                .outputKey("story")
                .agenticScopeStore(new InMemoryAgenticScopeStore())
                .listener(monitor)
                .build();

        String comedy = storyWriter.write("comedy", "dragons and wizards", "young adults", "comedy");
        System.out.println("comedy: " + comedy);

        AgenticScope origin = storyWriter.getAgenticScope("comedy");
        AgenticScopeCheckpoint afterTheDraft = checkpointAfter(origin, "writer");
        Map<String, Object> stateOfTheOrigin = Map.copyOf(origin.state());
        List<AgenticScopeCheckpoint> historyOfTheOrigin = origin.history();

        // three forks of the checkpoint after the draft, each going on in its own style
        List<String> styles = List.of("horror", "noir", "fairy tale");
        Map<String, String> stories = new ConcurrentHashMap<>();
        CompletableFuture.allOf(styles.stream()
                        .map(style -> CompletableFuture.runAsync(() -> {
                            // resumed from the scope, with the style written to it in place of an argument
                            AgenticScope fork = origin.fork(afterTheDraft.id(), style);
                            fork.writeState("style", style);
                            stories.put(style, fork.resume(String.class));
                        }))
                        .toArray(CompletableFuture[]::new))
                .join();
        stories.forEach((style, story) -> System.out.println(style + ": " + story));

        // four stories, and the draft was written once
        Set<String> allStories = new HashSet<>(stories.values());
        allStories.add(comedy);
        assertThat(allStories).hasSize(4);
        assertThat(agentsOf(monitor.successfulExecutionsFor("comedy").get(0)))
                .contains("writer", "audienceEditor", "styleEditor");
        int tokensOfTheOrigin = tokensOf(monitor.successfulExecutionsFor("comedy").get(0));
        for (String style : styles) {
            List<MonitoredExecution> executions = monitor.successfulExecutionsFor(style);
            assertThat(executions).hasSize(1);
            assertThat(agentsOf(executions.get(0)))
                    .contains("audienceEditor", "styleEditor")
                    .doesNotContain("writer");
            System.out.println("Tokens of the fork " + style + ": " + tokensOf(executions.get(0)) + ", of the origin: "
                    + tokensOfTheOrigin);

            // each fork has the draft of the origin, and a history of its own that starts from the fork
            AgenticScope fork = storyWriter.getAgenticScope(style);
            assertThat(fork.readState("style")).isEqualTo(style);
            List<AgenticScopeCheckpoint> history = fork.history();
            assertThat(history.get(0).event()).isEqualTo(Event.FORKED);
            assertThat(history.get(0).source())
                    .isEqualTo(AgenticScopeCheckpoint.Source.from("comedy", afterTheDraft.id()));
            assertThat(described(history))
                    .containsExactly(
                            "1 FORKED", "2 AGENT_COMPLETED audienceEditor", "3 AGENT_COMPLETED styleEditor", "4 CALL_ENDED");
        }

        // the origin is what it was
        assertThat(origin.state()).isEqualTo(stateOfTheOrigin);
        assertThat(origin.history()).isEqualTo(historyOfTheOrigin);
    }
}
