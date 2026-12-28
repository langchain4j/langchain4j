package dev.langchain4j.agentic.supervisor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.mockito.Mockito.mock;

import dev.langchain4j.agentic.Agent;
import dev.langchain4j.agentic.AgenticServices;
import dev.langchain4j.agentic.agent.MissingArgumentException;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.invocation.LangChain4jManaged;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.service.IllegalConfigurationException;
import dev.langchain4j.service.V;
import dev.langchain4j.test.mock.MockChatModel;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

class SupervisorPlannerTest {

    @Test
    void summarization_strategies_should_require_a_context_summarizer() {
        assertThatExceptionOfType(IllegalConfigurationException.class)
                .isThrownBy(() -> new SupervisorPlanner(
                        mock(ChatModel.class),
                        null,
                        5,
                        SupervisorContextStrategy.SUMMARIZATION,
                        SupervisorResponseStrategy.SUMMARY,
                        null,
                        "output",
                        null,
                        null,
                        new AtomicBoolean(),
                        () -> "supervisor"))
                .withMessage("A ContextSummarizer is required for the SUMMARIZATION context strategy.");
    }

    @Test
    void chat_memory_strategy_should_not_require_a_context_summarizer() {
        SupervisorPlanner planner = new SupervisorPlanner(
                mock(ChatModel.class),
                null,
                5,
                SupervisorContextStrategy.CHAT_MEMORY,
                SupervisorResponseStrategy.SUMMARY,
                null,
                "output",
                null,
                null,
                new AtomicBoolean(),
                () -> "supervisor");

        assertThat(planner).isNotNull();
    }

    public static class Writer {

        @Agent(description = "Writes a document", outputKey = "document")
        public String write(@V("topic") String topic) {
            return "a document about " + topic;
        }
    }

    public static class Summarizer {

        @Agent(description = "Summarizes a document", outputKey = "summary")
        public String summarize(@V("document") String document) {
            return "summary of " + document;
        }
    }

    public static class Counter {

        @Agent(description = "Counts the items", outputKey = "count")
        public int count() {
            return 3;
        }
    }

    public static class CountReader {

        @Agent(description = "Formats the count", outputKey = "formatted")
        public String format(@V("count") int count) {
            return "count=" + count;
        }
    }

    @Test
    void null_planner_argument_preserves_the_document_written_by_another_agent() {
        assertThat(documentSupervisor("null").invoke("write about cats and summarize it"))
                .isEqualTo("summary of a document about cats");
    }

    @Test
    void non_null_planner_argument_can_still_replace_a_compatible_scope_value() {
        assertThat(documentSupervisor("\"a replacement\"").invoke("write about cats and summarize it"))
                .isEqualTo("summary of a replacement");
    }

    @Test
    void null_planner_argument_preserves_an_existing_primitive_argument() {
        MockChatModel plannerModel =
                MockChatModel.thatResponds(AiMessage.from("""
                        {"agentName": "count", "arguments": {}}
                        """), AiMessage.from("""
                        {"agentName": "format", "arguments": {"count": null}}
                        """), AiMessage.from("""
                        {"agentName": "done", "arguments": {"response": "formatted"}}
                        """));
        SupervisorAgent supervisor = AgenticServices.supervisorBuilder()
                .chatModel(plannerModel)
                .responseStrategy(SupervisorResponseStrategy.LAST)
                .subAgents(new Counter(), new CountReader())
                .build();
        assertThat(supervisor.invoke("count the items and format the count")).isEqualTo("count=3");
    }

    @Test
    void null_planner_argument_without_a_scope_value_remains_missing() {
        MockChatModel plannerModel = MockChatModel.thatResponds(AiMessage.from("""
                {"agentName": "format", "arguments": {"count": null}}
                """));
        SupervisorAgent supervisor = AgenticServices.supervisorBuilder()
                .chatModel(plannerModel)
                .responseStrategy(SupervisorResponseStrategy.LAST)
                .subAgents(new CountReader())
                .build();
        assertThatExceptionOfType(MissingArgumentException.class)
                .isThrownBy(() -> supervisor.invoke("format the count"))
                .withMessage("Missing argument: count");
    }

    private static SupervisorAgent documentSupervisor(String argument) {
        MockChatModel plannerModel = MockChatModel.thatResponds(
                AiMessage.from("""
                        {"agentName": "write", "arguments": {"topic": "cats"}}
                        """), AiMessage.from("""
                        {"agentName": "summarize", "arguments": {"document": %s}}
                        """.formatted(argument)), AiMessage.from("""
                        {"agentName": "done", "arguments": {"response": "summarized"}}
                        """));
        return AgenticServices.supervisorBuilder()
                .chatModel(plannerModel)
                .responseStrategy(SupervisorResponseStrategy.LAST)
                .subAgents(new Writer(), new Summarizer())
                .build();
    }

    /** A managed parameter of the code invoking the supervisor. */
    private static class CallerParameter implements LangChain4jManaged {}

    /** A supervisor whose model ends the invocation at its first planning call, without invoking any subagent. */
    private static SupervisorAgent supervisorEndingAtOnce() {
        return AgenticServices.supervisorBuilder()
                .chatModel(MockChatModel.thatResponds("""
                                {"agentName": "done", "arguments": {"response": "nothing to do"}}
                                """).thenRepeats())
                .responseStrategy(SupervisorResponseStrategy.SUMMARY)
                .subAgents(AgenticServices.nonAiAgentBuilder(scope -> "noon")
                        .name("clock")
                        .description("Tells the time")
                        .outputKey("time")
                        .build())
                .build();
    }

    @Test
    void model_call_of_the_supervisor_restores_the_managed_parameters_of_its_caller() {
        // as when the supervisor is invoked from inside another AI service call, for instance by one of its tools
        Map<Class<? extends LangChain4jManaged>, LangChain4jManaged> callerParameters =
                Map.of(CallerParameter.class, new CallerParameter());
        LangChain4jManaged.setCurrent(callerParameters);
        try {
            assertThat(supervisorEndingAtOnce().invoke("What time is it?")).isEqualTo("nothing to do");

            assertThat(LangChain4jManaged.current()).isSameAs(callerParameters);
        } finally {
            LangChain4jManaged.removeCurrent();
        }
    }

    @Test
    void model_call_of_the_supervisor_leaves_no_managed_parameters_when_its_caller_had_none() {
        LangChain4jManaged.removeCurrent();

        assertThat(supervisorEndingAtOnce().invoke("What time is it?")).isEqualTo("nothing to do");

        assertThat(LangChain4jManaged.current()).isNull();
    }
}
