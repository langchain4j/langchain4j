package dev.langchain4j.agentic.supervisor;

import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.agentic.Agent;
import dev.langchain4j.agentic.AgenticServices;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.service.V;
import dev.langchain4j.test.mock.MockChatModel;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class SupervisorTextArgumentTest {

    public static class Writer {

        @Agent(description = "Writes about a topic", outputKey = "text")
        public String write(@V("topic") String topic) {
            return "about " + topic;
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"true", "[\"cats\",\"dogs\"]", "{\"title\":\"cats\",\"pages\":3}"})
    void supervisor_passes_a_json_value_that_is_not_a_text_to_a_text_argument(String topic) {
        MockChatModel plannerModel =
                MockChatModel.thatResponds(AiMessage.from("""
                {"agentName": "write", "arguments": {"topic": %s}}
                """.formatted(topic)), AiMessage.from("""
                {"agentName": "done", "arguments": {"response": "written"}}
                """));

        SupervisorAgent supervisor = AgenticServices.supervisorBuilder()
                .chatModel(plannerModel)
                .responseStrategy(SupervisorResponseStrategy.LAST)
                .subAgents(new Writer())
                .build();

        assertThat(supervisor.invoke("write it")).isEqualTo("about " + topic);
    }
}