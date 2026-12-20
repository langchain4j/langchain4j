package dev.langchain4j.agentic.observability;

import static dev.langchain4j.agentic.Models.baseModel;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import dev.langchain4j.agentic.Agent;
import dev.langchain4j.agentic.AgenticServices;
import dev.langchain4j.agentic.Agents.CreativeWriter;
import dev.langchain4j.agentic.Agents.StyleEditor;
import dev.langchain4j.agentic.UntypedAgent;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.service.UserMessage;
import dev.langchain4j.service.V;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import org.junit.jupiter.api.Test;

/**
 * A review loop edits a story and, in each iteration, translates the edited draft with an asynchronous agent whose
 * output nothing in the loop reads. When a translation takes longer than the next editing round, the next iteration
 * submits the translator again while the previous translation is still running: two invocations of the same agent,
 * with the same agent id, are in progress at the same time in one agentic scope. The monitor must record each of
 * them in its own iteration.
 */
class AsyncAgentInLoopMonitorIT {

    public interface StoryTranslator {

        @UserMessage("""
                You are a professional translator.
                Translate the following story into {{language}}.
                Return only the translation and nothing else.
                The story is "{{story}}".
                """)
        @Agent(description = "Translate a story into a given language", outputKey = "translation", async = true)
        String translate(@V("story") String story, @V("language") String language);
    }

    /**
     * A translation model slower than the editing round: each translation waits until the translation of the next
     * draft started, so that the two translations overlap whatever the latency of the model.
     */
    static class SlowTranslationModel implements ChatModel {

        private final ChatModel delegate;
        private final CountDownLatch bothStarted = new CountDownLatch(2);

        SlowTranslationModel(ChatModel delegate) {
            this.delegate = delegate;
        }

        @Override
        public ChatResponse doChat(ChatRequest chatRequest) {
            bothStarted.countDown();
            try {
                bothStarted.await(60, SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new RuntimeException(e);
            }
            return delegate.chat(chatRequest);
        }
    }

    /** Collects the failures of the monitor, which the agentic system only logs. */
    static class RecordingMonitor extends AgentMonitor {

        final List<Throwable> failures = new CopyOnWriteArrayList<>();

        @Override
        public void beforeAgentInvocation(AgentRequest agentRequest) {
            try {
                super.beforeAgentInvocation(agentRequest);
            } catch (RuntimeException e) {
                failures.add(e);
                throw e;
            }
        }

        @Override
        public void afterAgentInvocation(AgentResponse agentResponse) {
            try {
                super.afterAgentInvocation(agentResponse);
            } catch (RuntimeException e) {
                failures.add(e);
                throw e;
            }
        }
    }

    @Test
    void each_translation_of_an_async_agent_in_a_loop_is_recorded_in_its_iteration() {
        CreativeWriter creativeWriter = AgenticServices.agentBuilder(CreativeWriter.class)
                .chatModel(baseModel())
                .outputKey("story")
                .build();
        StyleEditor styleEditor = AgenticServices.agentBuilder(StyleEditor.class)
                .chatModel(baseModel())
                .outputKey("story")
                .build();
        StoryTranslator storyTranslator = AgenticServices.agentBuilder(StoryTranslator.class)
                .chatModel(new SlowTranslationModel(baseModel()))
                .build();

        UntypedAgent reviewLoop = AgenticServices.loopBuilder()
                .name("reviewLoop")
                .subAgents(styleEditor, storyTranslator)
                .maxIterations(2)
                .build();

        RecordingMonitor monitor = new RecordingMonitor();
        UntypedAgent styledWriter = AgenticServices.sequenceBuilder()
                .name("styledWriter")
                .subAgents(creativeWriter, reviewLoop)
                .listener(monitor)
                .outputKey("story")
                .build();

        styledWriter.invoke(Map.of("topic", "dragons and wizards", "style", "comedy", "language", "Italian"));

        await().atMost(120, SECONDS)
                .until(() -> !monitor.successfulExecutions().isEmpty()
                        || !monitor.failedExecutions().isEmpty()
                        || !monitor.failures.isEmpty());

        assertThat(monitor.failures).isEmpty();
        assertThat(monitor.failedExecutions()).isEmpty();
        assertThat(monitor.successfulExecutions()).hasSize(1);

        MonitoredExecution execution = monitor.successfulExecutions().get(0);
        assertThat(execution.ongoingInvocations()).isEmpty();

        List<AgentInvocation> rootAgents = execution.topLevelInvocations().nestedInvocations();
        assertThat(rootAgents)
                .extracting(invocation -> invocation.agent().name())
                .containsExactly("generateStory", "reviewLoop");

        List<AgentInvocation> loopAgents = rootAgents.get(1).nestedInvocations();
        assertThat(loopAgents)
                .extracting(invocation -> invocation.agent().name())
                .containsExactly("editStory", "translate", "editStory", "translate");
        assertThat(loopAgents).extracting(AgentInvocation::iterationIndex).containsExactly(0, 0, 1, 1);
        assertThat(loopAgents).allMatch(AgentInvocation::done);

        for (int iteration = 0; iteration < 2; iteration++) {
            AgentInvocation edit = loopAgents.get(2 * iteration);
            AgentInvocation translation = loopAgents.get(2 * iteration + 1);
            // each translation is recorded with the draft of its own iteration and its own result
            assertThat(translation.inputs()).containsEntry("story", edit.output());
            assertThat(translation.output()).asString().isNotBlank();
        }
        assertThat(loopAgents.get(1).output()).isNotEqualTo(loopAgents.get(3).output());
    }
}
