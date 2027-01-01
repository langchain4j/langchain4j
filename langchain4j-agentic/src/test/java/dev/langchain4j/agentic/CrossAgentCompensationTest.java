package dev.langchain4j.agentic;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertThrows;

import dev.langchain4j.agent.tool.CompensateFor;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.agentic.AgenticServices.AgentConfigurator;
import dev.langchain4j.agentic.agent.AgentBuilder;
import dev.langchain4j.agentic.agent.AgentInvocationException;
import dev.langchain4j.agentic.agent.ErrorRecoveryResult;
import dev.langchain4j.agentic.declarative.ChatModelSupplier;
import dev.langchain4j.agentic.declarative.SequenceAgent;
import dev.langchain4j.agentic.internal.SuspendedResponse;
import dev.langchain4j.agentic.scope.AgenticScope;
import dev.langchain4j.agentic.scope.AgenticScopeAccess;
import dev.langchain4j.agentic.scope.AgenticScopeCheckpoint;
import dev.langchain4j.agentic.scope.AgenticSystemSuspendedException;
import dev.langchain4j.agentic.scope.InMemoryAgenticScopeStore;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.guardrail.ToolOutputGuardrail;
import dev.langchain4j.guardrail.ToolOutputGuardrailResult;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.ChatResponseMetadata;
import dev.langchain4j.service.IllegalConfigurationException;
import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.UserMessage;
import dev.langchain4j.service.V;
import dev.langchain4j.service.tool.AiServiceTool;
import dev.langchain4j.service.tool.ToolProviderResult;
import dev.langchain4j.service.tool.ToolExecutionErrorHandler;
import dev.langchain4j.test.mock.MockChatModel;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

public class CrossAgentCompensationTest {

    static final List<String> compensationLog = Collections.synchronizedList(new ArrayList<>());

    static ChatModel modelThatCallsTool(String toolName, String toolArgs) {
        Queue<AiMessage> responses = new ConcurrentLinkedQueue<>();
        responses.add(AiMessage.from(ToolExecutionRequest.builder()
                .id("call-1")
                .name(toolName)
                .arguments(toolArgs)
                .build()));
        responses.add(AiMessage.from("done"));
        return new ChatModel() {
            @Override
            public ChatResponse chat(ChatRequest request) {
                return ChatResponse.builder()
                        .aiMessage(responses.isEmpty() ? AiMessage.from("done") : responses.poll())
                        .metadata(ChatResponseMetadata.builder().build())
                        .build();
            }
        };
    }

    static ChatModel throwingModel() {
        return new ChatModel() {
            @Override
            public ChatResponse chat(ChatRequest request) {
                throw new RuntimeException("Agent failed");
            }
        };
    }

    // ----- Tool classes -----

    static class CreditService {
        boolean credited = false;
        boolean compensated = false;

        @Tool("credits an account")
        String credit(@P(name = "amount") int amount) {
            credited = true;
            compensationLog.add("credit:" + amount);
            return "credited " + amount;
        }

        @CompensateFor("credit")
        void uncredit(int amount) {
            compensated = true;
            compensationLog.add("uncredit:" + amount);
        }
    }

    static class DebitService {
        boolean debited = false;
        boolean compensated = false;

        @Tool("debits an account")
        String debit(@P(name = "amount") int amount) {
            debited = true;
            compensationLog.add("debit:" + amount);
            return "debited " + amount;
        }

        @CompensateFor("debit")
        void undebit(int amount) {
            compensated = true;
            compensationLog.add("undebit:" + amount);
        }
    }

    static class ThrowingCompensationService {
        boolean compensated = false;

        @Tool("does something")
        String doSomething(@P(name = "input") String input) {
            compensationLog.add("doSomething:" + input);
            return "done " + input;
        }

        @CompensateFor("doSomething")
        void undoSomething(String input) {
            compensationLog.add("undoSomething:" + input);
            compensated = true;
            throw new RuntimeException("Compensation failed");
        }
    }

    static class NoCompensationToolService {
        @Tool("tool without compensation")
        String noCompensation(@P(name = "input") String input) {
            compensationLog.add("noCompensation:" + input);
            return "done";
        }
    }

    // ----- Agent interfaces -----

    public interface CreditAgentService {
        @Agent(description = "Credits an account", outputKey = "creditResult")
        @UserMessage("Credit the account for request: {{request}}")
        String execute(@V("request") String request);
    }

    public interface DebitAgentService {
        @Agent(description = "Debits an account", outputKey = "debitResult")
        @UserMessage("Debit the account for request: {{request}}")
        String execute(@V("request") String request);
    }

    public interface FailingAgentService {
        @Agent(description = "An agent that fails", outputKey = "failResult")
        @UserMessage("Do something with {{request}}")
        String execute(@V("request") String request);
    }

    public interface SimpleAgentService {
        @Agent(description = "A simple agent", outputKey = "simpleResult")
        @UserMessage("Process {{request}}")
        String execute(@V("request") String request);
    }

    public interface NoCompAgentService {
        @Agent(description = "Agent without compensation tools", outputKey = "noCompResult")
        @UserMessage("Process {{request}}")
        String execute(@V("request") String request);
    }

    // ----- Tests -----

    @Test
    void should_compensate_all_tools_in_sequence_when_last_agent_fails() {
        compensationLog.clear();
        CreditService creditService = new CreditService();
        DebitService debitService = new DebitService();

        var creditAgent = AgenticServices.agentBuilder(CreditAgentService.class)
                .chatModel(modelThatCallsTool("credit", "{\"amount\": 100}"))
                .tools(creditService)
                .name("creditAgent")
                .build();

        var debitAgent = AgenticServices.agentBuilder(DebitAgentService.class)
                .chatModel(modelThatCallsTool("debit", "{\"amount\": 100}"))
                .tools(debitService)
                .name("debitAgent")
                .build();

        var failAgent = AgenticServices.agentBuilder(FailingAgentService.class)
                .chatModel(throwingModel())
                .name("failAgent")
                .build();

        interface TestAgent {
            String run(@V("request") String request);
        }

        TestAgent sequenceAgent = AgenticServices.<TestAgent>sequenceBuilder(TestAgent.class)
                .subAgents(creditAgent, debitAgent, failAgent)
                .compensateOnError(true)
                .name("sequenceAgent")
                .build();

        assertThrows(AgentInvocationException.class, () -> sequenceAgent.run("test"));

        assertThat(creditService.credited).isTrue();
        assertThat(debitService.debited).isTrue();
        assertThat(creditService.compensated).isTrue();
        assertThat(debitService.compensated).isTrue();

        int uncreditIdx = compensationLog.indexOf("uncredit:100");
        int undebitIdx = compensationLog.indexOf("undebit:100");
        assertThat(undebitIdx).isLessThan(uncreditIdx);
    }

    @Test
    void should_compensate_the_whole_hierarchy_including_the_tool_whose_output_a_guardrail_rejected() {
        compensationLog.clear();
        CreditService creditService = new CreditService();
        DebitService debitService = new DebitService();

        var creditModel = MockChatModel.thatCallsTool("credit", Map.of("amount", 100)).thenResponds("done");
        var creditAgent = AgenticServices.agentBuilder(CreditAgentService.class)
                .chatModel(creditModel)
                .tools(creditService)
                .name("creditAgent")
                .build();

        // the debit tool runs, then the output guardrail turns its successful result into an error result
        var debitModel = MockChatModel.thatCallsTool("debit", Map.of("amount", 100)).thenResponds("done");
        var debitAgent = AgenticServices.agentBuilder(DebitAgentService.class)
                .chatModel(debitModel)
                .tools(debitService)
                .toolOutputGuardrails((ToolOutputGuardrail)
                        request -> ToolOutputGuardrailResult.successWith(List.of(TextContent.from("blocked")), true))
                .name("debitAgent")
                .build();

        interface TestAgent {
            String run(@V("request") String request);
        }

        TestAgent sequenceAgent = AgenticServices.<TestAgent>sequenceBuilder(TestAgent.class)
                .subAgents(creditAgent, debitAgent)
                .compensateOnError(true)
                .name("sequenceAgent")
                .build();

        // the rejected result is an error result the LLM answers on, so the invocation itself does not fail
        sequenceAgent.run("test");

        assertThat(creditService.credited).isTrue();
        assertThat(debitService.debited).isTrue();
        // the tool of the rejected result ran, so it is rolled back with the tools other agents ran before it
        assertThat(debitService.compensated).isTrue();
        assertThat(creditService.compensated).isTrue();
        assertThat(compensationLog).contains("undebit:100", "uncredit:100");
        // each agent called the model once for the tool call and once for its answer, and no more
        assertThat(creditModel.requests()).hasSize(2);
        assertThat(debitModel.requests()).hasSize(2);
    }

    @Test
    void should_not_compensate_when_flag_is_not_set() {
        compensationLog.clear();
        CreditService creditService = new CreditService();

        var creditAgent = AgenticServices.agentBuilder(CreditAgentService.class)
                .chatModel(modelThatCallsTool("credit", "{\"amount\": 100}"))
                .tools(creditService)
                .name("creditAgent")
                .build();

        var failAgent = AgenticServices.agentBuilder(FailingAgentService.class)
                .chatModel(throwingModel())
                .name("failAgent")
                .build();

        interface TestAgent {
            String run(@V("request") String request);
        }

        TestAgent sequenceAgent = AgenticServices.<TestAgent>sequenceBuilder(TestAgent.class)
                .subAgents(creditAgent, failAgent)
                .name("sequenceAgent")
                .build();

        assertThrows(AgentInvocationException.class, () -> sequenceAgent.run("test"));

        assertThat(creditService.credited).isTrue();
        assertThat(creditService.compensated).isFalse();
    }

    @Test
    void should_only_compensate_tools_with_compensateFor_annotation() {
        compensationLog.clear();
        CreditService creditService = new CreditService();
        NoCompensationToolService noCompService = new NoCompensationToolService();

        var creditAgent = AgenticServices.agentBuilder(CreditAgentService.class)
                .chatModel(modelThatCallsTool("credit", "{\"amount\": 100}"))
                .tools(creditService)
                .name("creditAgent")
                .build();

        var noCompAgent = AgenticServices.agentBuilder(NoCompAgentService.class)
                .chatModel(modelThatCallsTool("noCompensation", "{\"input\": \"test\"}"))
                .tools(noCompService)
                .name("noCompAgent")
                .build();

        var failAgent = AgenticServices.agentBuilder(FailingAgentService.class)
                .chatModel(throwingModel())
                .name("failAgent")
                .build();

        interface TestAgent {
            String run(@V("request") String request);
        }

        TestAgent sequenceAgent = AgenticServices.<TestAgent>sequenceBuilder(TestAgent.class)
                .subAgents(creditAgent, noCompAgent, failAgent)
                .compensateOnError(true)
                .name("sequenceAgent")
                .build();

        assertThrows(AgentInvocationException.class, () -> sequenceAgent.run("test"));

        assertThat(creditService.compensated).isTrue();
        assertThat(compensationLog).containsExactly("credit:100", "noCompensation:test", "uncredit:100");
    }

    @Test
    void should_compensate_a_tool_with_a_programmatic_compensating_action() {
        compensationLog.clear();
        AiServiceTool credit = AiServiceTool.builder()
                .toolSpecification(ToolSpecification.builder().name("credit").build())
                .toolExecutor((request, memoryId) -> {
                    compensationLog.add("credit");
                    return "credited";
                })
                .compensatingAction(toolExecution -> {
                    compensationLog.add("uncredit:" + toolExecution.result());
                    return CompletableFuture.completedFuture(null);
                })
                .build();

        var creditAgent = AgenticServices.agentBuilder(CreditAgentService.class)
                .chatModel(modelThatCallsTool("credit", "{\"amount\": 100}"))
                .toolProvider(request -> ToolProviderResult.builder().add(credit).build())
                .name("creditAgent")
                .build();

        var failAgent = AgenticServices.agentBuilder(FailingAgentService.class)
                .chatModel(throwingModel())
                .name("failAgent")
                .build();

        interface TestAgent {
            String run(@V("request") String request);
        }

        TestAgent sequenceAgent = AgenticServices.<TestAgent>sequenceBuilder(TestAgent.class)
                .subAgents(creditAgent, failAgent)
                .compensateOnError(true)
                .name("sequenceAgent")
                .build();

        assertThrows(AgentInvocationException.class, () -> sequenceAgent.run("test"));

        assertThat(compensationLog).containsExactly("credit", "uncredit:credited");
    }

    @Test
    void should_continue_compensating_when_one_compensation_fails() {
        compensationLog.clear();
        ThrowingCompensationService throwingCompService = new ThrowingCompensationService();
        CreditService creditService = new CreditService();

        var throwingCompAgent = AgenticServices.agentBuilder(SimpleAgentService.class)
                .chatModel(modelThatCallsTool("doSomething", "{\"input\": \"test\"}"))
                .tools(throwingCompService)
                .name("throwingCompAgent")
                .build();

        var creditAgent = AgenticServices.agentBuilder(CreditAgentService.class)
                .chatModel(modelThatCallsTool("credit", "{\"amount\": 50}"))
                .tools(creditService)
                .name("creditAgent")
                .build();

        var failAgent = AgenticServices.agentBuilder(FailingAgentService.class)
                .chatModel(throwingModel())
                .name("failAgent")
                .build();

        interface TestAgent {
            String run(@V("request") String request);
        }

        TestAgent sequenceAgent = AgenticServices.<TestAgent>sequenceBuilder(TestAgent.class)
                .subAgents(throwingCompAgent, creditAgent, failAgent)
                .compensateOnError(true)
                .name("sequenceAgent")
                .build();

        assertThrows(AgentInvocationException.class, () -> sequenceAgent.run("test"));

        // Both compensations attempted even though the first throws
        assertThat(throwingCompService.compensated).isTrue();
        assertThat(creditService.compensated).isTrue();
    }

    @Test
    void should_compensate_in_reverse_chronological_order() {
        compensationLog.clear();
        CreditService creditService = new CreditService();
        DebitService debitService = new DebitService();

        var creditAgent = AgenticServices.agentBuilder(CreditAgentService.class)
                .chatModel(modelThatCallsTool("credit", "{\"amount\": 200}"))
                .tools(creditService)
                .name("creditAgent")
                .build();

        var debitAgent = AgenticServices.agentBuilder(DebitAgentService.class)
                .chatModel(modelThatCallsTool("debit", "{\"amount\": 300}"))
                .tools(debitService)
                .name("debitAgent")
                .build();

        var failAgent = AgenticServices.agentBuilder(FailingAgentService.class)
                .chatModel(throwingModel())
                .name("failAgent")
                .build();

        interface TestAgent {
            String run(@V("request") String request);
        }

        TestAgent sequenceAgent = AgenticServices.<TestAgent>sequenceBuilder(TestAgent.class)
                .subAgents(creditAgent, debitAgent, failAgent)
                .compensateOnError(true)
                .name("sequenceAgent")
                .build();

        assertThrows(AgentInvocationException.class, () -> sequenceAgent.run("test"));

        assertThat(compensationLog).containsExactly("credit:200", "debit:300", "undebit:300", "uncredit:200");
    }

    static class MisconfiguredCompensationService {
        @Tool("credits an account")
        String credit(@P(name = "amount") int amount) {
            return "credited " + amount;
        }

        @CompensateFor("credt") // typo
        void uncredit(int amount) {}
    }

    @Test
    void should_fail_fast_on_misconfigured_compensateFor() {
        var leafAgent = AgenticServices.agentBuilder(CreditAgentService.class)
                .chatModel(modelThatCallsTool("credit", "{\"amount\": 100}"))
                .tools(new MisconfiguredCompensationService())
                .name("misconfiguredAgent")
                .build();

        interface TestAgent {
            String run(@V("request") String request);
        }

        assertThatThrownBy(() -> AgenticServices.<TestAgent>sequenceBuilder(TestAgent.class)
                        .subAgents(leafAgent)
                        .compensateOnError(true)
                        .name("sequenceAgent")
                        .build())
                .isInstanceOf(IllegalConfigurationException.class)
                .hasMessageContaining("credt");
    }

    static class CreditAndFailService {
        boolean credited = false;
        boolean compensated = false;

        @Tool("credits an account")
        String credit(@P(name = "amount") int amount) {
            credited = true;
            compensationLog.add("credit:" + amount);
            return "credited " + amount;
        }

        @CompensateFor("credit")
        void uncredit(int amount) {
            compensated = true;
            compensationLog.add("uncredit:" + amount);
        }

        @Tool("fails always")
        String failingTool(@P(name = "input") String input) {
            throw new RuntimeException("tool failure");
        }
    }

    static ChatModel modelThatCallsToolsSequentially(String tool1, String args1, String tool2, String args2) {
        Queue<AiMessage> responses = new ConcurrentLinkedQueue<>();
        responses.add(AiMessage.from(ToolExecutionRequest.builder()
                .id("call-1")
                .name(tool1)
                .arguments(args1)
                .build()));
        responses.add(AiMessage.from(ToolExecutionRequest.builder()
                .id("call-2")
                .name(tool2)
                .arguments(args2)
                .build()));
        responses.add(AiMessage.from("done"));
        return new ChatModel() {
            @Override
            public ChatResponse chat(ChatRequest request) {
                return ChatResponse.builder()
                        .aiMessage(responses.isEmpty() ? AiMessage.from("done") : responses.poll())
                        .metadata(ChatResponseMetadata.builder().build())
                        .build();
            }
        };
    }

    @Test
    void should_compensate_on_standalone_leaf_agent() {
        compensationLog.clear();
        CreditAndFailService service = new CreditAndFailService();

        CreditAgentService agent = AgenticServices.agentBuilder(CreditAgentService.class)
                .chatModel(modelThatCallsToolsSequentially(
                        "credit", "{\"amount\": 50}",
                        "failingTool", "{\"input\": \"test\"}"))
                .tools(service)
                .compensateOnError(true)
                .name("standaloneAgent")
                .build();

        agent.execute("test");

        assertThat(service.credited).isTrue();
        assertThat(service.compensated).isTrue();
        assertThat(compensationLog).containsExactly("credit:50", "uncredit:50");
    }

    @Test
    void should_compensate_tools_of_a_round_that_a_rethrown_tool_error_fails() {
        compensationLog.clear();
        CreditAndFailService service = new CreditAndFailService();

        // the credit succeeds in the same round in which the failing tool fails the agent
        var creditAgent = AgenticServices.agentBuilder(CreditAgentService.class)
                .chatModel(MockChatModel.thatResponds(
                        AiMessage.from(
                                ToolExecutionRequest.builder()
                                        .id("call-1")
                                        .name("credit")
                                        .arguments("{\"amount\": 50}")
                                        .build(),
                                ToolExecutionRequest.builder()
                                        .id("call-2")
                                        .name("failingTool")
                                        .arguments("{\"input\": \"test\"}")
                                        .build()),
                        AiMessage.from("done")))
                .tools(service)
                .toolExecutionErrorHandler(ToolExecutionErrorHandler.failInvocation())
                .name("creditAgent")
                .build();

        interface TestAgent {
            String run(@V("request") String request);
        }

        TestAgent sequenceAgent = AgenticServices.<TestAgent>sequenceBuilder(TestAgent.class)
                .subAgents(creditAgent)
                .compensateOnError(true)
                .name("sequenceAgent")
                .build();

        assertThrows(AgentInvocationException.class, () -> sequenceAgent.run("test"));

        assertThat(compensationLog).containsExactly("credit:50", "uncredit:50");
    }

    static ToolExecutionRequest toolCall(String id, String name, String arguments) {
        return ToolExecutionRequest.builder().id(id).name(name).arguments(arguments).build();
    }

    @Test
    void should_compensate_at_once_when_a_tool_error_of_a_standalone_agent_is_rethrown() {
        compensationLog.clear();
        CreditAndFailService service = new CreditAndFailService();

        CreditAgentService agent = AgenticServices.agentBuilder(CreditAgentService.class)
                .chatModel(MockChatModel.thatResponds(
                        AiMessage.from(toolCall("call-1", "credit", "{\"amount\": 50}")),
                        AiMessage.from(toolCall("call-2", "failingTool", "{\"input\": \"test\"}")),
                        AiMessage.from("done")))
                .tools(service)
                .toolExecutionErrorHandler(ToolExecutionErrorHandler.failInvocation())
                .compensateOnError(true)
                .name("standaloneAgent")
                .build();

        assertThatThrownBy(() -> agent.execute("test")).hasRootCauseMessage("tool failure");

        assertThat(compensationLog).containsExactly("credit:50", "uncredit:50");
    }

    @Test
    void should_compensate_a_tool_of_the_same_round_when_a_tool_error_of_a_standalone_agent_is_rethrown() {
        compensationLog.clear();
        CreditAndFailService service = new CreditAndFailService();

        CreditAgentService agent = AgenticServices.agentBuilder(CreditAgentService.class)
                .chatModel(MockChatModel.thatResponds(
                        AiMessage.from(
                                toolCall("call-1", "credit", "{\"amount\": 50}"),
                                toolCall("call-2", "failingTool", "{\"input\": \"test\"}")),
                        AiMessage.from("done")))
                .tools(service)
                .toolExecutionErrorHandler(ToolExecutionErrorHandler.failInvocation())
                .compensateOnError(true)
                .name("standaloneAgent")
                .build();

        assertThatThrownBy(() -> agent.execute("test")).hasRootCauseMessage("tool failure");

        // the credit is reported to cross-agent compensation before it is told that a tool failed
        assertThat(compensationLog).containsExactly("credit:50", "uncredit:50");
    }

    @Test
    void should_compensate_at_once_when_a_tool_error_is_rethrown_even_if_the_error_handler_recovers() {
        compensationLog.clear();
        CreditService creditService = new CreditService();

        var creditAgent = AgenticServices.agentBuilder(CreditAgentService.class)
                .chatModel(MockChatModel.thatResponds(
                        AiMessage.from(toolCall("call-1", "credit", "{\"amount\": 100}")), AiMessage.from("done")))
                .tools(creditService)
                .name("creditAgent")
                .build();

        var failingAgent = AgenticServices.agentBuilder(FailingAgentService.class)
                .chatModel(MockChatModel.thatResponds(
                        AiMessage.from(toolCall("call-1", "failingTool", "{\"input\": \"test\"}")),
                        AiMessage.from("done")))
                .tools(new CreditAndFailService())
                .toolExecutionErrorHandler(ToolExecutionErrorHandler.failInvocation())
                .name("failingAgent")
                .build();

        interface TestAgent {
            String run(@V("request") String request);
        }

        AtomicBoolean compensatedWhenTheErrorHandlerRuns = new AtomicBoolean();
        TestAgent sequenceAgent = AgenticServices.<TestAgent>sequenceBuilder(TestAgent.class)
                .subAgents(creditAgent, failingAgent)
                .compensateOnError(true)
                .errorHandler(errorContext -> {
                    compensatedWhenTheErrorHandlerRuns.set(creditService.compensated);
                    return ErrorRecoveryResult.result("recovered");
                })
                .name("sequenceAgent")
                .build();

        sequenceAgent.run("test");

        // like any other tool error, the failed tool rolls back the compensable tools of the agentic system right
        // away, before the error handler decides how the agentic system goes on
        assertThat(compensatedWhenTheErrorHandlerRuns).isTrue();
        assertThat(creditService.credited).isTrue();
        assertThat(creditService.compensated).isTrue();
        assertThat(compensationLog).containsExactly("credit:100", "uncredit:100");
    }

    // ----- Agents shared by several workflows -----

    /** Calls the tool each time the agent is invoked, and answers once it gets the result of the tool. */
    static ChatModel modelThatCallsToolAtEachInvocation(String toolName, String toolArgs) {
        return MockChatModel.thatResponds(request -> {
                    List<ChatMessage> messages = request.messages();
                    return messages.get(messages.size() - 1) instanceof ToolExecutionResultMessage
                            ? AiMessage.from("done")
                            : AiMessage.from(toolCall("call-1", toolName, toolArgs));
                })
                .thenRepeats();
    }

    static AgentBuilder<CreditAgentService, ?> creditAgentBuilder() {
        return AgenticServices.agentBuilder(CreditAgentService.class)
                .chatModel(modelThatCallsToolAtEachInvocation("credit", "{\"amount\": 100}"))
                .tools(new CreditService())
                .name("creditAgent");
    }

    /** Its tool fails, and the error is sent to the LLM, so the agent does not fail. */
    static FailingAgentService agentWithFailingTool() {
        return AgenticServices.agentBuilder(FailingAgentService.class)
                .chatModel(modelThatCallsToolAtEachInvocation("failingTool", "{\"input\": \"test\"}"))
                .tools(new CreditAndFailService())
                .name("failingToolAgent")
                .build();
    }

    static FailingAgentService failingAgent() {
        return AgenticServices.agentBuilder(FailingAgentService.class)
                .chatModel(throwingModel())
                .name("failAgent")
                .build();
    }

    interface SharingAgent {
        String run(@V("request") String request);
    }

    static SharingAgent sharingAgent(boolean compensateOnError, Object... subAgents) {
        return AgenticServices.<SharingAgent>sequenceBuilder(SharingAgent.class)
                .subAgents(subAgents)
                .compensateOnError(compensateOnError)
                .name(compensateOnError ? "compensatingAgent" : "plainAgent")
                .build();
    }

    @Test
    void should_compensate_shared_agents_only_in_the_workflow_with_the_flag_when_a_tool_fails() {
        compensationLog.clear();
        var creditAgent = creditAgentBuilder().build();
        var failingToolAgent = agentWithFailingTool();

        SharingAgent compensatingAgent = sharingAgent(true, creditAgent, failingToolAgent);
        SharingAgent plainAgent = sharingAgent(false, creditAgent, failingToolAgent);

        plainAgent.run("test");
        assertThat(compensationLog).containsExactly("credit:100");

        compensationLog.clear();
        compensatingAgent.run("test");
        assertThat(compensationLog).containsExactly("credit:100", "uncredit:100");
    }

    @Test
    void should_compensate_shared_agents_only_in_the_workflow_with_the_flag_when_an_agent_fails() {
        compensationLog.clear();
        var creditAgent = creditAgentBuilder().build();
        var failAgent = failingAgent();

        SharingAgent compensatingAgent = sharingAgent(true, creditAgent, failAgent);
        SharingAgent plainAgent = sharingAgent(false, creditAgent, failAgent);

        assertThrows(AgentInvocationException.class, () -> plainAgent.run("test"));
        assertThat(compensationLog).containsExactly("credit:100");

        compensationLog.clear();
        assertThrows(AgentInvocationException.class, () -> compensatingAgent.run("test"));
        assertThat(compensationLog).containsExactly("credit:100", "uncredit:100");
    }

    @Test
    void should_not_compensate_when_the_failing_tool_is_of_an_agent_that_only_another_workflow_compensates() {
        compensationLog.clear();
        var failingToolAgent = agentWithFailingTool();
        // another workflow compensates the agent whose tool fails
        sharingAgent(true, failingToolAgent);

        UntypedAgent compensatingAgent = AgenticServices.sequenceBuilder()
                .subAgents(creditAgentBuilder().build())
                .compensateOnError(true)
                .name("compensatingAgent")
                .build();
        SharingAgent plainAgent = sharingAgent(false, compensatingAgent, failingToolAgent);

        plainAgent.run("test");

        // the nested workflow completed, and the workflow of the agent whose tool failed after it does not compensate
        assertThat(compensationLog).containsExactly("credit:100");
    }

    @Test
    void should_keep_compensating_an_agent_built_with_the_flag_when_its_builder_is_reused_without_it() {
        compensationLog.clear();
        // the agent credits, then one of its tools fails, which is what its own flag compensates
        var creditAgentBuilder = AgenticServices.agentBuilder(CreditAgentService.class)
                .chatModel(modelThatCallsToolsSequentially(
                        "credit", "{\"amount\": 100}",
                        "failingTool", "{\"input\": \"test\"}"))
                .tools(new CreditAndFailService())
                .name("creditAgent")
                .compensateOnError(true);
        var creditAgent = creditAgentBuilder.build();
        creditAgentBuilder.compensateOnError(false).build();

        SharingAgent plainAgent = sharingAgent(false, creditAgent);

        plainAgent.run("test");
        assertThat(compensationLog).containsExactly("credit:100", "uncredit:100");
    }

    public interface CreditAllAgent {
        @Agent(description = "Credits the accounts of the requests", outputKey = "credits")
        List<String> creditAll(@V("requests") List<String> requests);
    }

    @Test
    void should_compensate_the_shared_agent_of_a_parallel_mapper_in_the_workflow_with_the_flag() {
        compensationLog.clear();
        var creditAgent = creditAgentBuilder().build();
        CreditAllAgent creditAllAgent = AgenticServices.parallelMapperBuilder(CreditAllAgent.class)
                .subAgents(creditAgent)
                .build();

        interface TestAgent {
            String run(@V("requests") List<String> requests, @V("request") String request);
        }

        TestAgent compensatingAgent = AgenticServices.<TestAgent>sequenceBuilder(TestAgent.class)
                .subAgents(creditAllAgent, failingAgent())
                .compensateOnError(true)
                .name("compensatingAgent")
                .build();
        // the last workflow that gets the agent does not compensate
        sharingAgent(false, creditAgent);

        assertThrows(AgentInvocationException.class, () -> compensatingAgent.run(List.of("first", "second"), "test"));

        assertThat(compensationLog)
                .containsExactlyInAnyOrder("credit:100", "credit:100", "uncredit:100", "uncredit:100");
    }

    @Test
    void should_not_compensate_the_shared_agent_of_a_parallel_mapper_in_the_workflow_without_the_flag() {
        compensationLog.clear();
        var creditAgent = creditAgentBuilder().build();
        CreditAllAgent creditAllAgent = AgenticServices.parallelMapperBuilder(CreditAllAgent.class)
                .subAgents(creditAgent)
                .build();

        interface TestAgent {
            String run(@V("requests") List<String> requests, @V("request") String request);
        }

        TestAgent plainAgent = AgenticServices.<TestAgent>sequenceBuilder(TestAgent.class)
                .subAgents(creditAllAgent, failingAgent())
                .name("plainAgent")
                .build();
        // the last workflow that gets the agent compensates
        sharingAgent(true, creditAgent);

        assertThrows(AgentInvocationException.class, () -> plainAgent.run(List.of("first", "second"), "test"));

        assertThat(compensationLog).containsExactly("credit:100", "credit:100");
    }

    @Test
    void should_compensate_a_shared_agent_built_for_each_agentic_scope_only_in_the_workflow_with_the_flag() {
        compensationLog.clear();
        // an agent reading its context from the agentic scope is built again for each scope
        var creditAgent =
                creditAgentBuilder().context(agenticScope -> "context").build();
        var failAgent = failingAgent();

        SharingAgent compensatingAgent = sharingAgent(true, creditAgent, failAgent);
        SharingAgent plainAgent = sharingAgent(false, creditAgent, failAgent);

        assertThrows(AgentInvocationException.class, () -> plainAgent.run("test"));
        assertThat(compensationLog).containsExactly("credit:100");

        compensationLog.clear();
        assertThrows(AgentInvocationException.class, () -> compensatingAgent.run("test"));
        assertThat(compensationLog).containsExactly("credit:100", "uncredit:100");
    }

    // ----- Workflows shared by several workflows -----

    /** A workflow built without the flag: it compensates when the workflow that invokes it does. */
    static UntypedAgent nestedWorkflow(Object... subAgents) {
        return AgenticServices.sequenceBuilder()
                .subAgents(subAgents)
                .name("nestedAgent")
                .build();
    }

    @Test
    void should_compensate_a_shared_nested_workflow_only_in_the_workflow_with_the_flag_when_it_got_it_first() {
        compensationLog.clear();
        UntypedAgent nestedAgent = nestedWorkflow(creditAgentBuilder().build());

        SharingAgent compensatingAgent = sharingAgent(true, nestedAgent, failingAgent());
        // the last workflow that gets the nested workflow does not compensate
        SharingAgent plainAgent = sharingAgent(false, nestedAgent, failingAgent());

        assertThrows(AgentInvocationException.class, () -> compensatingAgent.run("test"));
        assertThat(compensationLog).containsExactly("credit:100", "uncredit:100");

        compensationLog.clear();
        assertThrows(AgentInvocationException.class, () -> plainAgent.run("test"));
        assertThat(compensationLog).containsExactly("credit:100");
    }

    @Test
    void should_compensate_a_shared_nested_workflow_only_in_the_workflow_with_the_flag_when_it_got_it_last() {
        compensationLog.clear();
        UntypedAgent nestedAgent = nestedWorkflow(creditAgentBuilder().build());

        SharingAgent plainAgent = sharingAgent(false, nestedAgent, failingAgent());
        // the last workflow that gets the nested workflow compensates
        SharingAgent compensatingAgent = sharingAgent(true, nestedAgent, failingAgent());

        assertThrows(AgentInvocationException.class, () -> plainAgent.run("test"));
        assertThat(compensationLog).containsExactly("credit:100");

        compensationLog.clear();
        assertThrows(AgentInvocationException.class, () -> compensatingAgent.run("test"));
        assertThat(compensationLog).containsExactly("credit:100", "uncredit:100");
    }

    @Test
    void should_compensate_a_workflow_nested_twice_only_in_the_workflow_with_the_flag() {
        compensationLog.clear();
        // neither nested workflow has the flag: the decision of the invocation goes down through both of them
        UntypedAgent nestedAgent = nestedWorkflow(nestedWorkflow(creditAgentBuilder().build()));

        SharingAgent compensatingAgent = sharingAgent(true, nestedAgent, failingAgent());
        SharingAgent plainAgent = sharingAgent(false, nestedAgent, failingAgent());

        assertThrows(AgentInvocationException.class, () -> compensatingAgent.run("test"));
        assertThat(compensationLog).containsExactly("credit:100", "uncredit:100");

        compensationLog.clear();
        assertThrows(AgentInvocationException.class, () -> plainAgent.run("test"));
        assertThat(compensationLog).containsExactly("credit:100");
    }

    @Test
    void should_compensate_a_shared_parallel_workflow_only_in_the_workflow_with_the_flag() {
        compensationLog.clear();
        // its agents run on the threads of its executor, where nothing tells which workflow invoked it
        UntypedAgent parallelAgent = AgenticServices.parallelBuilder()
                .subAgents(
                        creditAgentBuilder().build(),
                        AgenticServices.agentBuilder(DebitAgentService.class)
                                .chatModel(modelThatCallsToolAtEachInvocation("debit", "{\"amount\": 50}"))
                                .tools(new DebitService())
                                .name("debitAgent")
                                .build())
                .name("parallelAgent")
                .build();

        SharingAgent compensatingAgent = sharingAgent(true, parallelAgent, failingAgent());
        SharingAgent plainAgent = sharingAgent(false, parallelAgent, failingAgent());

        assertThrows(AgentInvocationException.class, () -> compensatingAgent.run("test"));
        assertThat(compensationLog)
                .containsExactlyInAnyOrder("credit:100", "debit:50", "uncredit:100", "undebit:50");

        compensationLog.clear();
        assertThrows(AgentInvocationException.class, () -> plainAgent.run("test"));
        assertThat(compensationLog).containsExactlyInAnyOrder("credit:100", "debit:50");
    }

    @Test
    void should_not_compensate_a_workflow_invoked_on_its_own_when_only_a_workflow_that_got_it_compensates() {
        compensationLog.clear();
        UntypedAgent nestedAgent = nestedWorkflow(creditAgentBuilder().build(), failingAgent());
        sharingAgent(true, nestedAgent);

        assertThrows(AgentInvocationException.class, () -> nestedAgent.invoke(Map.of("request", "test")));

        assertThat(compensationLog).containsExactly("credit:100");
    }

    // ----- Which failure rolls back -----

    @Test
    void should_not_compensate_a_completed_nested_workflow_with_the_flag_when_an_agent_of_a_workflow_without_it_fails() {
        compensationLog.clear();
        UntypedAgent compensatingAgent = AgenticServices.sequenceBuilder()
                .subAgents(creditAgentBuilder().build())
                .compensateOnError(true)
                .name("compensatingAgent")
                .build();
        SharingAgent plainAgent = sharingAgent(false, compensatingAgent, failingAgent());

        assertThrows(AgentInvocationException.class, () -> plainAgent.run("test"));

        // the nested workflow completed, and the workflow of the agent that failed after it does not compensate: as
        // when a tool of that agent fails
        assertThat(compensationLog).containsExactly("credit:100");
    }

    @Test
    void should_not_compensate_an_agent_built_with_the_flag_when_another_agent_of_a_workflow_without_it_fails() {
        // the flag of an agent compensates when one of its own tools fails: a failure of another agent, or of a tool
        // of another agent, only rolls back when the invocation it happens in compensates
        compensationLog.clear();
        SharingAgent failingTool =
                sharingAgent(false, creditAgentBuilder().compensateOnError(true).build(), agentWithFailingTool());

        failingTool.run("test");
        assertThat(compensationLog).containsExactly("credit:100");

        compensationLog.clear();
        SharingAgent failingAgent =
                sharingAgent(false, creditAgentBuilder().compensateOnError(true).build(), failingAgent());

        assertThrows(AgentInvocationException.class, () -> failingAgent.run("test"));
        assertThat(compensationLog).containsExactly("credit:100");
    }

    @Test
    void should_compensate_a_nested_workflow_with_the_flag_that_fails_in_a_workflow_without_it() {
        compensationLog.clear();
        UntypedAgent compensatingAgent = AgenticServices.sequenceBuilder()
                .subAgents(creditAgentBuilder().build(), failingAgent())
                .compensateOnError(true)
                .name("compensatingAgent")
                .build();
        SharingAgent plainAgent = sharingAgent(false, compensatingAgent);

        assertThrows(AgentInvocationException.class, () -> plainAgent.run("test"));

        assertThat(compensationLog).containsExactly("credit:100", "uncredit:100");
    }

    // ----- Checkpoints of a call that compensated -----

    interface CheckpointedAgent extends AgenticScopeAccess {
        String run(@MemoryId String memoryId, @V("request") String request);
    }

    @Test
    void should_refuse_a_rollback_to_the_result_of_an_agent_whose_tool_was_compensated() {
        compensationLog.clear();
        UntypedAgent compensating = AgenticServices.sequenceBuilder()
                .subAgents(creditAgentBuilder().build(), failingAgent())
                .compensateOnError(true)
                .build();
        CheckpointedAgent agent = AgenticServices.<CheckpointedAgent>sequenceBuilder(CheckpointedAgent.class)
                .subAgents(
                        AgenticServices.nonAiAgentBuilder(scope -> "checked")
                                .name("check")
                                .outputKey("check")
                                .build(),
                        compensating)
                .agenticScopeStore(new InMemoryAgenticScopeStore())
                .build();

        assertThrows(AgentInvocationException.class, () -> agent.run("memory", "test"));

        assertThat(compensationLog).containsExactly("credit:100", "uncredit:100");
        AgenticScope scope = agent.getAgenticScope("memory");
        assertThat(scope.history())
                .extracting(AgenticScopeCheckpoint::agentName)
                .containsExactly(null, null, "check", "creditAgent", null);
        AgenticScopeCheckpoint failure = scope.history().get(4);
        assertThat(failure.event()).isEqualTo(AgenticScopeCheckpoint.Event.CALL_FAILED);
        assertThat(failure.compensatedSince())
                .isEqualTo(scope.history().get(2).id());
        assertThatThrownBy(() -> scope.rollback(scope.history().get(3).id()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("were compensated");

        scope.rollback(failure.compensatedSince());
        assertThrows(AgentInvocationException.class, () -> agent.run("memory", "test"));
        assertThat(compensationLog)
                .as("the credit is made again")
                .containsExactly("credit:100", "uncredit:100", "credit:100", "uncredit:100");
    }

    /**
     * A tool that fails compensates the others at once, also when its error is sent to the LLM and the call ends with
     * a result: the checkpoints of that call hold the results of agents whose tools were undone, as the ones of a
     * call that failed do.
     */
    @Test
    void should_refuse_a_rollback_to_the_result_of_an_agent_whose_tool_was_compensated_by_a_call_that_ended_with_a_result() {
        compensationLog.clear();
        CheckpointedAgent agent = AgenticServices.<CheckpointedAgent>sequenceBuilder(CheckpointedAgent.class)
                .subAgents(
                        AgenticServices.nonAiAgentBuilder(scope -> "checked")
                                .name("check")
                                .outputKey("check")
                                .build(),
                        creditAgentBuilder().build(),
                        agentWithFailingTool())
                .compensateOnError(true)
                .agenticScopeStore(new InMemoryAgenticScopeStore())
                .build();

        agent.run("memory", "test");

        assertThat(compensationLog).containsExactly("credit:100", "uncredit:100");
        AgenticScope scope = agent.getAgenticScope("memory");
        assertThat(scope.history())
                .extracting(AgenticScopeCheckpoint::agentName)
                .containsExactly(null, null, "check", "creditAgent", "failingToolAgent", null);
        AgenticScopeCheckpoint end = scope.history().get(5);
        assertThat(end.event()).isEqualTo(AgenticScopeCheckpoint.Event.CALL_ENDED);
        assertThat(end.compensatedSince()).isEqualTo(scope.history().get(2).id());
        assertThatThrownBy(() -> scope.rollback(scope.history().get(3).id()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("were compensated");

        scope.rollback(end.compensatedSince());
        agent.run("memory", "test");
        assertThat(compensationLog)
                .as("the credit is made again")
                .containsExactly("credit:100", "uncredit:100", "credit:100", "uncredit:100");
    }

    // ----- Declarative annotation test -----

    public interface DeclarativeCreditAgent {
        @Agent(description = "Credits an account", outputKey = "creditResult")
        @UserMessage("Credit the account for request: {{request}}")
        String execute(@V("request") String request);

        @ChatModelSupplier
        static ChatModel chatModel() {
            return modelThatCallsTool("credit", "{\"amount\": 100}");
        }
    }

    public interface DeclarativeFailingAgent {
        @Agent(description = "A failing agent", outputKey = "failResult")
        @UserMessage("Do something with {{request}}")
        String execute(@V("request") String request);

        @ChatModelSupplier
        static ChatModel chatModel() {
            return throwingModel();
        }
    }

    public interface DeclarativeCompensatingSequence {
        @SequenceAgent(
                compensateOnError = true,
                outputKey = "result",
                subAgents = {DeclarativeCreditAgent.class, DeclarativeFailingAgent.class})
        String run(@V("request") String request);
    }

    @Test
    void should_compensate_with_declarative_annotation() {
        compensationLog.clear();
        CreditService creditService = new CreditService();

        DeclarativeCompensatingSequence agent = AgenticServices.createAgenticSystem(
                DeclarativeCompensatingSequence.class, new AgentConfigurator(ctx -> {
                    if (ctx.agentServiceClass() == DeclarativeCreditAgent.class) {
                        ctx.agentBuilder().tools(creditService);
                    }
                }));

        assertThrows(AgentInvocationException.class, () -> agent.run("test"));

        assertThat(creditService.credited).isTrue();
        assertThat(creditService.compensated).isTrue();
    }

    public interface ApprovalAgentService {
        @Agent(description = "Checks the approval", outputKey = "approvalResult")
        @UserMessage("Check the approval of the request: {{request}}")
        String execute(@V("request") String request);
    }

    static class ApprovalService {

        @Tool("returns the approval of the request")
        String approval(InvocationContext invocationContext) {
            AgenticScope scope = (AgenticScope) invocationContext.managedParameters().get(AgenticScope.class);
            return (String) scope.readState("approval");
        }
    }

    public interface SuspendableAgent extends AgenticScopeAccess {
        String run(@MemoryId String memoryId, @V("request") String request);
    }

    /**
     * A tool that reads an answer still to be given suspends the agentic system. That is no failure of the tool: what
     * the tools of the agents before it did is not undone, since those agents are not invoked again when the system
     * is resumed, while the agent of that tool is.
     */
    @Test
    void should_not_compensate_when_a_tool_suspends_the_system_by_reading_an_answer_still_to_be_given() {
        compensationLog.clear();
        var creditAgent = AgenticServices.agentBuilder(CreditAgentService.class)
                .chatModel(modelThatCallsTool("credit", "{\"amount\": 50}"))
                .tools(new CreditService())
                .name("creditAgent")
                .build();
        var approvalAgent = AgenticServices.agentBuilder(ApprovalAgentService.class)
                .chatModel(MockChatModel.thatResponds(request -> {
                            List<ChatMessage> messages = request.messages();
                            return messages.get(messages.size() - 1) instanceof ToolExecutionResultMessage result
                                    ? AiMessage.from("approval: " + result.text())
                                    : AiMessage.from(toolCall("call-1", "approval", "{}"));
                        })
                        .thenRepeats())
                .tools(new ApprovalService())
                .name("approvalAgent")
                .build();
        var askApproval = AgenticServices.humanInTheLoopBuilder()
                .description("Asks to approve the request")
                .outputKey("approval")
                .async(true)
                .responseProvider(scope -> {
                    try {
                        // the question is left while the agent that follows is running
                        Thread.sleep(100);
                    } catch (InterruptedException e) {
                        throw new IllegalStateException(e);
                    }
                    return new SuspendedResponse<>("approval");
                })
                .build();
        SuspendableAgent sequenceAgent = AgenticServices.sequenceBuilder(SuspendableAgent.class)
                .subAgents(creditAgent, askApproval, approvalAgent)
                .compensateOnError(true)
                .outputKey("approvalResult")
                .agenticScopeStore(new InMemoryAgenticScopeStore())
                .build();

        assertThatThrownBy(() -> sequenceAgent.run("memory", "test"))
                .isInstanceOf(AgenticSystemSuspendedException.class);
        assertThat(compensationLog).containsExactly("credit:50");

        sequenceAgent.getAgenticScope("memory").completePendingResponse("approval", "granted");

        assertThat(sequenceAgent.run("memory", "test")).isEqualTo("approval: granted");
        assertThat(compensationLog).containsExactly("credit:50");
    }
}
