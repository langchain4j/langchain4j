package dev.langchain4j.agentic.checkpoints;

import static dev.langchain4j.agentic.Models.baseModel;
import static dev.langchain4j.agentic.checkpoints.CheckpointITSupport.agentsOf;
import static dev.langchain4j.agentic.checkpoints.CheckpointITSupport.checkpointAfter;
import static dev.langchain4j.agentic.checkpoints.CheckpointITSupport.described;
import static dev.langchain4j.agentic.checkpoints.CheckpointITSupport.tokensOf;
import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.agentic.Agent;
import dev.langchain4j.agentic.AgenticServices;
import dev.langchain4j.agentic.Agents.CreativeWriter;
import dev.langchain4j.agentic.Agents.StyleEditor;
import dev.langchain4j.agentic.Agents.StyleScorer;
import dev.langchain4j.agentic.UntypedAgent;
import dev.langchain4j.agentic.observability.AgentMonitor;
import dev.langchain4j.agentic.observability.MonitoredExecution;
import dev.langchain4j.agentic.scope.AgenticScope;
import dev.langchain4j.agentic.scope.AgenticScopeAccess;
import dev.langchain4j.agentic.scope.AgenticScopeCheckpoint;
import dev.langchain4j.agentic.scope.AgenticScopeCheckpoint.Event;
import dev.langchain4j.agentic.scope.InMemoryAgenticScopeStore;
import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.V;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/**
 * Time travel: a story is written and reviewed, then the caller goes back to the checkpoint taken after the draft,
 * replaces the draft with one written by hand, or the style it is reviewed against, and has only the review run
 * again.
 */
@EnabledIfEnvironmentVariable(named = "OPENAI_API_KEY", matches = ".+")
class TimeTravelIT {

    public interface StyledWriter extends AgenticScopeAccess {

        @Agent
        String writeStoryWithStyle(@MemoryId String memoryId, @V("topic") String topic, @V("style") String style);
    }

    private static StyledWriter styledWriter(AgentMonitor monitor) {
        CreativeWriter writer = AgenticServices.agentBuilder(CreativeWriter.class)
                .chatModel(baseModel())
                .name("writer")
                .outputKey("story")
                .build();
        StyleScorer scorer = AgenticServices.agentBuilder(StyleScorer.class)
                .chatModel(baseModel())
                .name("scorer")
                .outputKey("score")
                .build();
        StyleEditor editor = AgenticServices.agentBuilder(StyleEditor.class)
                .chatModel(baseModel())
                .name("editor")
                .outputKey("story")
                .build();
        UntypedAgent review = AgenticServices.loopBuilder()
                .subAgents(scorer, editor)
                .maxIterations(3)
                .exitCondition(scope -> scope.readState("score", 0.0) >= 0.8)
                .build();

        return AgenticServices.sequenceBuilder(StyledWriter.class)
                .subAgents(writer, review)
                .outputKey("story")
                .agenticScopeStore(new InMemoryAgenticScopeStore())
                .listener(monitor)
                .build();
    }

    /**
     * The scope is resumed in place of calling the agent again: the style, which is an argument of the root agent,
     * is the one written to the scope, and the draft is reviewed against it.
     */
    @Test
    void go_back_to_the_draft_and_have_it_reviewed_in_another_style() {
        AgentMonitor monitor = new AgentMonitor();
        StyledWriter styledWriter = styledWriter(monitor);

        String story = styledWriter.writeStoryWithStyle("story-2", "dragons and wizards", "comedy");
        System.out.println("Comedy: " + story);

        AgenticScope scope = styledWriter.getAgenticScope("story-2");
        scope.rollback(checkpointAfter(scope, "writer").id());
        scope.writeState("style", "noir");

        String reviewed = scope.resume(String.class);
        System.out.println("Noir: " + reviewed);

        assertThat(reviewed).isNotBlank();
        assertThat(scope.readState("style")).isEqualTo("noir");
        List<MonitoredExecution> executions = monitor.successfulExecutionsFor("story-2");
        assertThat(executions).hasSize(2);
        assertThat(agentsOf(executions.get(1))).contains("scorer").doesNotContain("writer");
        assertThat(executions.get(1).topLevelInvocations().inputs())
                .containsEntry("style", "noir")
                .containsEntry("topic", "dragons and wizards");
        System.out.println("Tokens of the first execution: " + tokensOf(executions.get(0))
                + ", of the one resumed from the scope: " + tokensOf(executions.get(1)));
    }

    @Test
    void edit_the_draft_and_run_the_review_again() {
        AgentMonitor monitor = new AgentMonitor();
        StyledWriter styledWriter = styledWriter(monitor);

        String story = styledWriter.writeStoryWithStyle("story-1", "dragons and wizards", "comedy");
        System.out.println("First story: " + story);

        // go back to the draft, and write another one by hand
        AgenticScope scope = styledWriter.getAgenticScope("story-1");
        AgenticScopeCheckpoint afterTheDraft = checkpointAfter(scope, "writer");
        scope.rollback(afterTheDraft.id());
        scope.writeState(
                "story",
                "Ember the dragon filed a formal complaint with the wizards' guild: the wizard next door kept"
                        + " borrowing her fire to toast marshmallows, and never once offered her one.");

        // the same call goes on from the checkpoint: the writer is not asked again
        String reviewed = styledWriter.writeStoryWithStyle("story-1", "dragons and wizards", "comedy");
        System.out.println("Story after the review of the edited draft: " + reviewed);

        assertThat(reviewed).containsIgnoringCase("Ember");
        List<MonitoredExecution> executions = monitor.successfulExecutionsFor("story-1");
        assertThat(executions).hasSize(2);
        assertThat(agentsOf(executions.get(0))).contains("writer", "scorer");
        assertThat(agentsOf(executions.get(1))).contains("scorer").doesNotContain("writer");
        System.out.println("Tokens of the first execution: " + tokensOf(executions.get(0))
                + ", of the one after the rollback: " + tokensOf(executions.get(1)));

        // the history keeps what was discarded, then the rollback and the steps that followed it
        List<AgenticScopeCheckpoint> history = scope.history();
        System.out.println("History: " + described(history));
        AgenticScopeCheckpoint rollback = history.stream()
                .filter(checkpoint -> checkpoint.event() == Event.ROLLED_BACK)
                .findFirst()
                .orElseThrow();
        assertThat(rollback.source()).isEqualTo(AgenticScopeCheckpoint.Source.from("story-1", afterTheDraft.id()));
        List<AgenticScopeCheckpoint> afterTheRollback = history.subList(history.indexOf(rollback) + 1, history.size());
        assertThat(afterTheRollback).extracting(AgenticScopeCheckpoint::agentName).contains("scorer").doesNotContain("writer");
        assertThat(afterTheRollback).last().extracting(AgenticScopeCheckpoint::event).isEqualTo(Event.CALL_ENDED);

        // the checkpoints are the ones that led to the reviewed story, from the last: nothing of what was discarded
        System.out.println("Checkpoints: " + described(scope.checkpoints()));
        assertThat(scope.checkpoints()).first().isEqualTo(history.get(history.size() - 1));
        assertThat(scope.checkpoints())
                .contains(rollback, afterTheDraft)
                .containsAll(afterTheRollback)
                .doesNotContainAnyElementsOf(
                        history.subList(history.indexOf(afterTheDraft) + 1, history.indexOf(rollback)));
    }
}
