package dev.langchain4j.agentic;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agentic.AgenticServices.AgentConfigurator;
import dev.langchain4j.agentic.declarative.HallucinatedToolNameStrategySupplier;
import dev.langchain4j.agentic.declarative.SequenceAgent;
import dev.langchain4j.agentic.declarative.SupervisorAgent;
import dev.langchain4j.agentic.declarative.ToolsSupplier;
import dev.langchain4j.agentic.planner.AgenticSystemConfigurationException;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.service.UserMessage;
import dev.langchain4j.service.V;
import dev.langchain4j.test.mock.MockChatModel;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class DeclarativeHallucinatedToolNameStrategySupplierTest {

    static class Calculator {

        @Tool
        int add(int a, int b) {
            return a + b;
        }
    }

    public interface RecoveringAssistant {

        @UserMessage("{{request}}")
        @Agent(outputKey = "draft")
        String assist(@V("request") String request);

        @ToolsSupplier
        static Object tools() {
            return new Calculator();
        }

        @HallucinatedToolNameStrategySupplier
        static ToolExecutionResultMessage onUnknownTool(ToolExecutionRequest request) {
            return ToolExecutionResultMessage.from(request, "unknown tool: " + request.name());
        }
    }

    public interface PlainAssistant {

        @UserMessage("{{draft}}")
        @Agent(outputKey = "answer")
        String review(@V("draft") String draft);

        @ToolsSupplier
        static Object tools() {
            return new Calculator();
        }
    }

    public interface AssistantSequence {

        @SequenceAgent(
                outputKey = "answer",
                subAgents = {RecoveringAssistant.class, PlainAssistant.class})
        String run(@V("request") String request);
    }

    public interface SupervisorWithStrategy {

        @SupervisorAgent(subAgents = {PlainAssistant.class})
        String run(@V("request") String request);

        @HallucinatedToolNameStrategySupplier
        static ToolExecutionResultMessage onUnknownTool(ToolExecutionRequest request) {
            return ToolExecutionResultMessage.from(request, "supervisor");
        }
    }

    public interface SequenceWithStrategy {

        @SequenceAgent(
                outputKey = "answer",
                subAgents = {PlainAssistant.class})
        String run(@V("draft") String draft);

        @HallucinatedToolNameStrategySupplier
        static ToolExecutionResultMessage onUnknownTool(ToolExecutionRequest request) {
            return ToolExecutionResultMessage.from(request, "sequence");
        }
    }

    public static class UnknownToolHelper {

        @HallucinatedToolNameStrategySupplier
        ToolExecutionResultMessage answer(ToolExecutionRequest request) {
            return ToolExecutionResultMessage.from(request, "helper: " + request.name());
        }
    }

    public interface TwoStrategies {

        @UserMessage("{{request}}")
        @Agent
        String assist(@V("request") String request);

        @HallucinatedToolNameStrategySupplier
        static ToolExecutionResultMessage first(ToolExecutionRequest request) {
            return ToolExecutionResultMessage.from(request, "first");
        }

        @HallucinatedToolNameStrategySupplier
        static ToolExecutionResultMessage second(ToolExecutionRequest request) {
            return ToolExecutionResultMessage.from(request, "second");
        }
    }

    public interface WrongReturnType {

        @UserMessage("{{request}}")
        @Agent
        String assist(@V("request") String request);

        @HallucinatedToolNameStrategySupplier
        static String onUnknownTool(ToolExecutionRequest request) {
            return request.name();
        }
    }

    public interface WrongParameterType {

        @UserMessage("{{request}}")
        @Agent
        String assist(@V("request") String request);

        @HallucinatedToolNameStrategySupplier
        static ToolExecutionResultMessage onUnknownTool(String toolName) {
            return null;
        }
    }

    public interface NonStaticStrategy {

        @UserMessage("{{request}}")
        @Agent
        String assist(@V("request") String request);

        @HallucinatedToolNameStrategySupplier
        default ToolExecutionResultMessage onUnknownTool(ToolExecutionRequest request) {
            return ToolExecutionResultMessage.from(request, "default");
        }
    }

    @Test
    void answers_a_call_to_a_tool_that_does_not_exist() {
        MockChatModel model = hallucinatingModel();

        RecoveringAssistant assistant = AgenticServices.createAgenticSystem(RecoveringAssistant.class, model);

        assertThat(assistant.assist("hello")).isEqualTo("done");
        assertThat(lastToolResult(model, 1)).isEqualTo("unknown tool: does_not_exist");
    }

    @Test
    void applies_only_to_the_agent_declaring_it() {
        MockChatModel model = hallucinatingModel().thenCallsTool("does_not_exist", Map.of());

        AssistantSequence sequence = AgenticServices.createAgenticSystem(AssistantSequence.class, model);

        assertThatThrownBy(() -> sequence.run("hello")).hasStackTraceContaining("no such tool exists");
        assertThat(lastToolResult(model, 1)).isEqualTo("unknown tool: does_not_exist");
    }

    @Test
    void can_be_declared_by_a_helper_object() {
        MockChatModel model = hallucinatingModel();

        PlainAssistant assistant = AgenticServices.createAgenticSystem(
                PlainAssistant.class, model, helperObject(PlainAssistant.class, new UnknownToolHelper()));

        assertThat(assistant.review("hello")).isEqualTo("done");
        assertThat(lastToolResult(model, 1)).isEqualTo("helper: does_not_exist");
    }

    @Test
    void rejects_two_static_strategies() {
        assertThatThrownBy(() -> AgenticServices.createAgenticSystem(TwoStrategies.class, hallucinatingModel()))
                .isInstanceOf(AgenticSystemConfigurationException.class)
                .hasMessageContaining("two @HallucinatedToolNameStrategySupplier helpers");
    }

    @Test
    void rejects_a_static_strategy_together_with_a_helper_object_one() {
        assertThatThrownBy(() -> AgenticServices.createAgenticSystem(
                        RecoveringAssistant.class,
                        hallucinatingModel(),
                        helperObject(RecoveringAssistant.class, new UnknownToolHelper())))
                .isInstanceOf(AgenticSystemConfigurationException.class)
                .hasMessageContaining("two @HallucinatedToolNameStrategySupplier helpers");
    }

    @Test
    void rejects_a_strategy_not_returning_a_tool_result() {
        assertThatThrownBy(() -> AgenticServices.createAgenticSystem(WrongReturnType.class, hallucinatingModel()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("must return " + ToolExecutionResultMessage.class.getName());
    }

    @Test
    void rejects_a_strategy_not_taking_a_tool_request() {
        assertThatThrownBy(() -> AgenticServices.createAgenticSystem(WrongParameterType.class, hallucinatingModel()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("must be of type " + ToolExecutionRequest.class.getName());
    }

    @Test
    void rejects_a_non_static_strategy_without_a_helper_object() {
        assertThatThrownBy(() -> AgenticServices.createAgenticSystem(NonStaticStrategy.class, hallucinatingModel()))
                .isInstanceOf(AgenticSystemConfigurationException.class)
                .hasMessageContaining("@HallucinatedToolNameStrategySupplier but it is not static");
    }

    @Test
    void rejects_a_strategy_on_a_supervisor() {
        assertThatThrownBy(
                        () -> AgenticServices.createAgenticSystem(SupervisorWithStrategy.class, hallucinatingModel()))
                .isInstanceOf(AgenticSystemConfigurationException.class)
                .hasMessageContaining(SupervisorWithStrategy.class.getName())
                .hasMessageContaining("@HallucinatedToolNameStrategySupplier, which applies only to an AI agent");
    }

    @Test
    void rejects_a_strategy_on_a_workflow() {
        assertThatThrownBy(() -> AgenticServices.createAgenticSystem(SequenceWithStrategy.class, hallucinatingModel()))
                .isInstanceOf(AgenticSystemConfigurationException.class)
                .hasMessageContaining(SequenceWithStrategy.class.getName())
                .hasMessageContaining("@HallucinatedToolNameStrategySupplier, which applies only to an AI agent");
    }

    @Test
    void rejects_a_strategy_of_the_helper_object_of_a_workflow() {
        assertThatThrownBy(() -> AgenticServices.createAgenticSystem(
                        AssistantSequence.class,
                        hallucinatingModel(),
                        helperObject(AssistantSequence.class, new UnknownToolHelper())))
                .isInstanceOf(AgenticSystemConfigurationException.class)
                .hasMessageContaining(AssistantSequence.class.getName())
                .hasMessageContaining("@HallucinatedToolNameStrategySupplier, which applies only to an AI agent");
    }

    private static MockChatModel hallucinatingModel() {
        return MockChatModel.thatCallsTool("does_not_exist", Map.of()).thenResponds("done");
    }

    private static AgentConfigurator helperObject(Class<?> agentType, Object helper) {
        return AgentConfigurator.builder()
                .helperObjectsResolver(type -> type == agentType ? List.of(helper) : List.of())
                .build();
    }

    private static String lastToolResult(MockChatModel model, int requestIndex) {
        List<ChatMessage> messages = model.requests().get(requestIndex).messages();
        return ((ToolExecutionResultMessage) messages.get(messages.size() - 1)).text();
    }
}
