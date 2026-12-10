package dev.langchain4j.agentic.supervisor;

import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.agentic.Agent;
import dev.langchain4j.agentic.AgenticServices;
import dev.langchain4j.agentic.agent.AgentInvocationException;
import dev.langchain4j.agentic.agent.ErrorRecoveryResult;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.service.V;
import dev.langchain4j.test.mock.MockChatModel;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicReference;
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

    public record Tag(String name) {}

    public static class RecordSetTagger {

        @Agent(description = "Tags a request", outputKey = "tagged")
        public String tag(@V("tags") Set<Tag> tags) {
            return "tagged " + new TreeSet<>(tags.stream().map(Tag::name).toList());
        }
    }

    public static class RecordListTagger {

        @Agent(description = "Tags a request", outputKey = "tagged")
        public String tag(@V("tags") List<Tag> tags) {
            return "tagged " + tags.stream().map(Tag::name).toList();
        }
    }

    public static class RecordMapTagger {

        @Agent(description = "Tags a request", outputKey = "tagged")
        public String tag(@V("tags") Map<String, Tag> tags) {
            return "tagged " + new TreeMap<>(tags).values().stream().map(Tag::name).toList();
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

    @Test
    void supervisor_passes_a_json_array_of_objects_to_a_set_of_records_argument() {
        String tags = """
                [{"name": "urgent"}, {"name": "legal"}]""";
        assertThat(supervisor(new RecordSetTagger(), tags).invoke("tag it")).isEqualTo("tagged [legal, urgent]");
    }

    @Test
    void supervisor_passes_a_json_array_of_objects_to_a_list_of_records_argument() {
        String tags = """
                [{"name": "urgent"}, {"name": "legal"}]""";
        assertThat(supervisor(new RecordListTagger(), tags).invoke("tag it")).isEqualTo("tagged [urgent, legal]");
    }

    @Test
    void supervisor_passes_a_json_object_of_objects_to_a_map_of_records_argument() {
        String tags = """
                {"first": {"name": "urgent"}, "second": {"name": "legal"}}""";
        assertThat(supervisor(new RecordMapTagger(), tags).invoke("tag it")).isEqualTo("tagged [urgent, legal]");
    }

    @Test
    void the_error_handler_of_a_supervisor_recovers_a_set_element_that_the_planner_got_wrong() {
        AtomicReference<AgentInvocationException> failure = new AtomicReference<>();
        // the name of a tag is a text, not an object
        String tags = """
                [{"name": {"first": "urgent"}}]""";
        SupervisorAgent supervisor = supervisorBuilder(new RecordSetTagger(), tags)
                .errorHandler(errorContext -> {
                    failure.set(errorContext.exception());
                    return ErrorRecoveryResult.result("not tagged");
                })
                .build();

        assertThat(supervisor.invoke("tag it")).isEqualTo("not tagged");
        assertThat(failure.get()).hasMessageContaining("Cannot read agent argument 'tags'");
    }

    private static SupervisorAgent supervisor(Object tagger) {
        return supervisor(tagger, """
                ["urgent", "legal"]""");
    }

    private static SupervisorAgent supervisor(Object tagger, String tags) {
        return supervisorBuilder(tagger, tags).build();
    }

    private static SupervisorAgentService<SupervisorAgent> supervisorBuilder(Object tagger, String tags) {
        MockChatModel plannerModel = MockChatModel.thatResponds(AiMessage.from("""
                {"agentName": "tag", "arguments": {"tags": %s}}
                """.formatted(tags)), AiMessage.from("""
                {"agentName": "done", "arguments": {"response": "tagged"}}
                """));

        return AgenticServices.supervisorBuilder()
                .chatModel(plannerModel)
                .responseStrategy(SupervisorResponseStrategy.LAST)
                .subAgents(tagger);
    }
}
