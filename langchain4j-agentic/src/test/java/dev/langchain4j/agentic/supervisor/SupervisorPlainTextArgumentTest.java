package dev.langchain4j.agentic.supervisor;

import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.agentic.Agent;
import dev.langchain4j.agentic.AgenticServices;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.service.V;
import dev.langchain4j.test.mock.MockChatModel;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class SupervisorPlainTextArgumentTest {

    public static class OrderAgent {

        @Agent(description = "Cancels the order with the given id", outputKey = "cancelled")
        public String cancel(@V("orderId") UUID orderId) {
            return "cancelled " + orderId;
        }
    }

    @Test
    void supervisor_passes_a_uuid_argument_as_a_plain_text() {
        MockChatModel plannerModel = MockChatModel.thatResponds(AiMessage.from("""
                {"agentName": "cancel", "arguments": {"orderId": "123e4567-e89b-12d3-a456-426614174000"}}
                """), AiMessage.from("""
                {"agentName": "done", "arguments": {"response": "cancelled"}}
                """));

        SupervisorAgent supervisor = AgenticServices.supervisorBuilder()
                .chatModel(plannerModel)
                .responseStrategy(SupervisorResponseStrategy.LAST)
                .subAgents(new OrderAgent())
                .build();

        assertThat(supervisor.invoke("Cancel my order 123e4567-e89b-12d3-a456-426614174000"))
                .isEqualTo("cancelled 123e4567-e89b-12d3-a456-426614174000");
    }
}
