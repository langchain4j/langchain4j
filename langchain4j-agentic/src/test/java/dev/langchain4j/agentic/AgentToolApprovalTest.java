package dev.langchain4j.agentic;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.service.IllegalConfigurationException;
import dev.langchain4j.service.UserMessage;
import dev.langchain4j.service.V;
import dev.langchain4j.test.mock.MockChatModel;
import org.junit.jupiter.api.Test;

class AgentToolApprovalTest {

    public interface PaymentAgent {

        @Agent(description = "Pays a person", outputKey = "payment")
        @UserMessage("Pay {{person}}")
        String pay(@V("person") String person);
    }

    static class Bank {

        @Tool(description = "transfers money", requiresApproval = true)
        String transfer(@P(name = "to") String to) {
            return "transferred";
        }
    }

    @Test
    void an_agent_with_a_tool_that_requires_approval_fails_when_built() {
        assertThatThrownBy(() -> AgenticServices.agentBuilder(PaymentAgent.class)
                        .chatModel(MockChatModel.thatResponds("paid"))
                        .tools(new Bank())
                        .build())
                .isInstanceOf(IllegalConfigurationException.class)
                .hasMessageContaining("transfer");
    }
}
