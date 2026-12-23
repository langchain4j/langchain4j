package dev.langchain4j.service;

import static dev.langchain4j.agent.tool.ReturnBehavior.IMMEDIATE;
import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.memory.ChatMemory;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.request.ChatRequestParameters;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.service.tool.ToolService;
import dev.langchain4j.service.tool.ToolServiceContext;
import dev.langchain4j.service.tool.ToolServiceResult;
import dev.langchain4j.test.mock.MockChatModel;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import org.junit.jupiter.api.Test;

/**
 * An integration can replace the {@link ToolService} of an AI Service and build the {@link ToolServiceResult} of its
 * own tool loop with the public builder. One that was written before the result told the tool executions of the LLM
 * response that ended the loop does not set them.
 */
class ImmediateReturnWithReplacedToolServiceTest {

    interface Assistant {

        String chat(String message);
    }

    static class Booking {

        @Tool(returnBehavior = IMMEDIATE)
        String book() {
            return "booked";
        }
    }

    /** Builds its result as an integration did before {@code lastRoundToolExecutions} and the context existed. */
    static class ToolServiceOfAnOlderIntegration extends ToolService {

        @Override
        public ToolServiceResult executeInferenceAndToolsLoop(
                AiServiceContext context,
                Object memoryId,
                ChatResponse chatResponse,
                ChatRequestParameters parameters,
                List<ChatMessage> messages,
                ChatMemory chatMemory,
                InvocationContext invocationContext,
                ToolServiceContext toolServiceContext,
                Function<ChatRequest, ChatResponse> chatModelInvoker) {
            ToolServiceResult result = super.executeInferenceAndToolsLoop(
                    context,
                    memoryId,
                    chatResponse,
                    parameters,
                    messages,
                    chatMemory,
                    invocationContext,
                    toolServiceContext,
                    chatModelInvoker);
            return ToolServiceResult.builder()
                    .intermediateResponses(result.intermediateResponses())
                    .finalResponse(result.finalResponse())
                    .toolExecutions(result.toolExecutions())
                    .aggregateTokenUsage(result.aggregateTokenUsage())
                    .immediateToolReturn(result.immediateToolReturn())
                    .messages(result.messages())
                    .lastChatRequest(result.lastChatRequest())
                    .build();
        }
    }

    @Test
    void should_return_the_value_of_the_immediate_tool_when_the_result_does_not_tell_the_executions_of_the_last_round() {
        AiServiceContext context = AiServiceContext.create(Assistant.class);
        context.chatModel = MockChatModel.thatCallsTool("book", Map.of());
        context.toolService = new ToolServiceOfAnOlderIntegration();
        context.toolService.tools(List.of(new Booking()));
        Assistant assistant = new DefaultAiServices<Assistant>(context).build();

        assertThat(assistant.chat("Book it")).isEqualTo("booked");
    }
}
