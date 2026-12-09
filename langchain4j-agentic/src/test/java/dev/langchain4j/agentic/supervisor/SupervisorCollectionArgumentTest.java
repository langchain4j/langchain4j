package dev.langchain4j.agentic.supervisor;

import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.agentic.Agent;
import dev.langchain4j.agentic.AgenticServices;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.service.V;
import dev.langchain4j.test.mock.MockChatModel;
import java.util.Arrays;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;

class SupervisorCollectionArgumentTest {

    public static class ArrayTagger {

        @Agent(description = "Tags a request", outputKey = "tagged")
        public String tag(@V("tags") String[] tags) {
            return "tagged " + Arrays.toString(tags);
        }
    }

    public static class SetTagger {

        @Agent(description = "Tags a request", outputKey = "tagged")
        public String tag(@V("tags") Set<String> tags) {
            return "tagged " + new TreeSet<>(tags);
        }
    }

    @Test
    void supervisor_passes_a_json_array_to_an_array_argument() {
        assertThat(supervisor(new ArrayTagger()).invoke("tag it")).isEqualTo("tagged [urgent, legal]");
    }

    @Test
    void supervisor_passes_a_json_array_to_a_set_argument() {
        assertThat(supervisor(new SetTagger()).invoke("tag it")).isEqualTo("tagged [legal, urgent]");
    }

    private static SupervisorAgent supervisor(Object tagger) {
        MockChatModel plannerModel = MockChatModel.thatResponds(AiMessage.from("""
                {"agentName": "tag", "arguments": {"tags": ["urgent", "legal"]}}
                """), AiMessage.from("""
                {"agentName": "done", "arguments": {"response": "tagged"}}
                """));

        return AgenticServices.supervisorBuilder()
                .chatModel(plannerModel)
                .responseStrategy(SupervisorResponseStrategy.LAST)
                .subAgents(tagger)
                .build();
    }
}
