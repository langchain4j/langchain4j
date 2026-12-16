package dev.langchain4j.agentic;

import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agentic.agent.AgentBuilder;
import dev.langchain4j.agentic.internal.InternalAgent;
import dev.langchain4j.agentic.observability.AfterAgentToolExecution;
import dev.langchain4j.agentic.observability.AgentInvocation;
import dev.langchain4j.agentic.observability.AgentListener;
import dev.langchain4j.agentic.observability.AgentMonitor;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.service.UserMessage;
import dev.langchain4j.service.V;
import dev.langchain4j.service.tool.ToolExecution;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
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

    /** The id of each copy of the subagent, with the results of the tools that the monitor recorded for it. */
    private static List<String> recordedToolResults(AgentMonitor monitor) {
        return monitor.successfulExecutions().get(0).topLevelInvocations().nestedInvocations().stream()
                .map(invocation -> invocation.agent().agentId() + " "
                        + invocation.toolExecutions().stream()
                                .map(ToolExecution::result)
                                .toList())
                .toList();
    }

    private static void mapTwoTopics(Searcher searcher, AgentMonitor monitor) {
        AgenticServices.parallelMapperBuilder()
                .subAgents(searcher)
                .itemsProvider("topics")
                .outputKey("results")
                .listener(monitor)
                .build()
                .invoke(Map.of("topics", List.of("first topic", "second topic")));
    }

    /**
     * Creates an agent as an integration generating its class does, like the Quarkus one: an object that forwards
     * its methods to the agent it was created for, and is not a proxy that this agent handles.
     */
    private static Object generatedByAnIntegration(InternalAgent agent) {
        InvocationHandler forwarding = (proxy, method, args) -> ((InvocationHandler) agent).invoke(proxy, method, args);
        return Proxy.newProxyInstance(
                Searcher.class.getClassLoader(), AgentBuilder.interfacesToImplement(Searcher.class), forwarding);
    }

    @Test
    void agent_monitor_records_the_tool_executions_of_an_agent_created_by_an_integration() {
        AgentMonitor monitor = new AgentMonitor();
        Searcher searcher = AgenticServices.agentBuilder(Searcher.class)
                .chatModel(modelCallingLookupBeforeAnswering())
                .tools(new SearchTools())
                .agentInstanceFactory(ParallelMapperAgentMonitorTest::generatedByAnIntegration)
                .build();

        mapTwoTopics(searcher, monitor);

        assertThat(recordedToolResults(monitor))
                .containsExactlyInAnyOrder(
                        "searcher$0_0 [results for first topic]", "searcher$0_1 [results for second topic]");
    }

    @Test
    void agent_monitor_records_the_tool_executions_of_an_agent_built_for_each_scope() {
        AgentMonitor monitor = new AgentMonitor();
        Searcher searcher = AgenticServices.agentBuilder(Searcher.class)
                .chatModel(modelCallingLookupBeforeAnswering())
                .tools(new SearchTools())
                .context(scope -> "")
                .build();

        mapTwoTopics(searcher, monitor);

        assertThat(recordedToolResults(monitor))
                .containsExactlyInAnyOrder(
                        "searcher$0_0 [results for first topic]", "searcher$0_1 [results for second topic]");
    }

    /** A tool that invokes another agent by itself, outside the agentic system this agent belongs to. */
    public static class DelegatingTools {

        private final Searcher delegate;

        DelegatingTools(Searcher delegate) {
            this.delegate = delegate;
        }

        @Tool("Searches for a topic")
        public String lookup(@P(name = "topic") String topic) {
            return delegate.search(topic);
        }
    }

    @Test
    void tool_execution_of_another_agent_with_the_same_id_is_not_the_one_of_the_mapped_invocation() {
        List<String> reported = new CopyOnWriteArrayList<>();
        Searcher other = AgenticServices.agentBuilder(Searcher.class)
                .chatModel(modelCallingLookupBeforeAnswering())
                .tools(new SearchTools())
                .build();
        // the first subagent of its own system, so its id is the one of the subagent of the mapper too
        AgenticServices.sequenceBuilder()
                .subAgents(other)
                .listener(new AgentListener() {
                    @Override
                    public void afterAgentToolExecution(AfterAgentToolExecution afterAgentToolExecution) {
                        reported.add(afterAgentToolExecution.agentInstance().agentId());
                    }

                    @Override
                    public boolean inheritedBySubagents() {
                        return true;
                    }
                })
                .build();
        AgentMonitor monitor = new AgentMonitor();
        Searcher searcher = AgenticServices.agentBuilder(Searcher.class)
                .chatModel(modelCallingLookupBeforeAnswering())
                .tools(new DelegatingTools(other))
                .build();

        mapTwoTopics(searcher, monitor);

        assertThat(reported).containsExactly("searcher$0", "searcher$0");
        assertThat(recordedToolResults(monitor)).containsExactlyInAnyOrder("searcher$0_0 [done]", "searcher$0_1 [done]");
    }
}
