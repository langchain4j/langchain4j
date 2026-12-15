package dev.langchain4j.agentic;

import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agentic.observability.AgentInvocation;
import dev.langchain4j.agentic.observability.AgentMonitor;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.service.UserMessage;
import dev.langchain4j.service.V;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The tool executions of an agent running inside a parallel mapper are recorded by the {@link AgentMonitor}
 * under the mapped invocation that made them ({@code <name>_0}, {@code <name>_1}, ...), not dropped because the
 * tool events carry the plain agent id of the shared subagent.
 */
class ParallelMapperAgentMonitorTest {

    public interface Searcher {

        @UserMessage("Search {{topic}}")
        @Agent(name = "searcher", outputKey = "result")
        String search(@V("topic") String topic);
    }

    public static class SearchTools {

        @Tool("Searches for a topic")
        public String lookup(@P(name = "topic") String topic) {
            return "results for " + topic;
        }
    }

    private static ChatModel modelCallingLookupBeforeAnswering() {
        return new ChatModel() {
            @Override
            public ChatResponse doChat(ChatRequest chatRequest) {
                boolean toolAlreadyCalled = chatRequest.messages().stream()
                        .anyMatch(message -> message instanceof ToolExecutionResultMessage);
                if (toolAlreadyCalled) {
                    return ChatResponse.builder()
                            .aiMessage(AiMessage.from("done"))
                            .build();
                }
                dev.langchain4j.data.message.UserMessage userMessage = (dev.langchain4j.data.message.UserMessage)
                        chatRequest.messages().get(chatRequest.messages().size() - 1);
                String topic = userMessage.singleText().substring("Search ".length());
                return ChatResponse.builder()
                        .aiMessage(AiMessage.from(ToolExecutionRequest.builder()
                                .id("1")
                                .name("lookup")
                                .arguments("{\"topic\": \"" + topic + "\"}")
                                .build()))
                        .build();
            }
        };
    }

    @Test
    void agent_monitor_records_the_tool_executions_of_each_mapped_invocation() {
        AgentMonitor monitor = new AgentMonitor();

        Searcher searcher = AgenticServices.agentBuilder(Searcher.class)
                .chatModel(modelCallingLookupBeforeAnswering())
                .tools(new SearchTools())
                .build();

        UntypedAgent mapper = AgenticServices.parallelMapperBuilder()
                .subAgents(searcher)
                .itemsProvider("topics")
                .outputKey("results")
                .listener(monitor)
                .build();

        mapper.invoke(Map.of("topics", List.of("first topic", "second topic")));

        List<AgentInvocation> mappedInvocations =
                monitor.successfulExecutions().get(0).topLevelInvocations().nestedInvocations();
        assertThat(mappedInvocations).hasSize(2);
        assertThat(mappedInvocations)
                .extracting(invocation -> invocation.agent().agentId())
                .containsExactlyInAnyOrder("searcher$0_0", "searcher$0_1");
        for (AgentInvocation mappedInvocation : mappedInvocations) {
            assertThat(mappedInvocation.toolExecutions()).hasSize(1);
            assertThat(mappedInvocation.toolExecutions().get(0).request().name())
                    .isEqualTo("lookup");
            String topic = (String) mappedInvocation.inputs().get("topic");
            assertThat(mappedInvocation.toolExecutions().get(0).result()).isEqualTo("results for " + topic);
        }
    }
}
