package dev.langchain4j.service.tool;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolCallId;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.agent.tool.ToolSpecifications;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.guardrail.ToolOutputGuardrail;
import dev.langchain4j.guardrail.ToolOutputGuardrailRequest;
import dev.langchain4j.guardrail.ToolOutputGuardrailResult;
import dev.langchain4j.guardrail.config.ToolOutputGuardrailsConfig;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.IllegalConfigurationException;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * {@link Tool#idempotent()} and {@link ToolCallId} through an AI service.
 */
class IdempotentToolRetryTest {

    interface Assistant {
        String chat(String message);
    }

    /** Calls {@code fetch} once, then answers with the text of the tool result it got. */
    private static final class ScriptedModel implements ChatModel {

        final List<List<ChatMessage>> requests = new ArrayList<>();

        @Override
        public ChatResponse doChat(ChatRequest request) {
            requests.add(request.messages());
            if (requests.size() == 1) {
                return ChatResponse.builder()
                        .aiMessage(AiMessage.from(ToolExecutionRequest.builder()
                                .id("call-42")
                                .name("fetch")
                                .arguments("{}")
                                .build()))
                        .build();
            }
            ToolExecutionResultMessage result = (ToolExecutionResultMessage)
                    request.messages().get(request.messages().size() - 1);
            return ChatResponse.builder()
                    .aiMessage(AiMessage.from(result.text()))
                    .build();
        }
    }

    static class FlakyTools {

        final List<String> callIds = new ArrayList<>();

        @Tool(idempotent = true)
        String fetch(@ToolCallId String callId) {
            callIds.add(callId);
            return callIds.size() < 2 ? "partial" : "complete";
        }
    }

    static class NonIdempotentTools {

        final List<String> callIds = new ArrayList<>();

        @Tool
        String fetch(@ToolCallId String callId) {
            callIds.add(callId);
            return callIds.size() < 2 ? "partial" : "complete";
        }
    }

    static class BadToolCallIdType {

        @Tool
        String fetch(@ToolCallId Integer callId) {
            return "x";
        }
    }

    /** Rejects a partial result. */
    static class RejectPartial implements ToolOutputGuardrail {
        @Override
        public ToolOutputGuardrailResult validate(ToolOutputGuardrailRequest request) {
            return "partial".equals(request.text()) ? failure("partial result") : success();
        }
    }

    private static Assistant assistant(ScriptedModel model, Object tools, int maxAttempts) {
        return AiServices.builder(Assistant.class)
                .chatModel(model)
                .tools(tools)
                .toolOutputGuardrails(new RejectPartial())
                .toolOutputGuardrailsConfig(ToolOutputGuardrailsConfig.builder()
                        .maxAttempts(maxAttempts)
                        .build())
                .build();
    }

    @Test
    void idempotent_tool_runs_again_with_the_same_call_id_and_the_llm_gets_only_the_accepted_result() {
        var model = new ScriptedModel();
        var tools = new FlakyTools();

        String answer = assistant(model, tools, 3).chat("go");

        assertThat(answer).isEqualTo("complete");
        assertThat(tools.callIds).containsExactly("call-42", "call-42");
        assertThat(model.requests).hasSize(2);
    }

    @Test
    void tool_that_is_not_idempotent_is_not_retried() {
        var model = new ScriptedModel();
        var tools = new NonIdempotentTools();

        String answer = assistant(model, tools, 3).chat("go");

        assertThat(answer).isEqualTo("partial result");
        assertThat(tools.callIds).containsExactly("call-42");
    }

    @Test
    void tool_call_id_is_injected_and_not_part_of_the_schema() throws Exception {
        ToolSpecification specification =
                ToolSpecifications.toolSpecificationFrom(FlakyTools.class.getDeclaredMethod("fetch", String.class));

        assertThat(specification.parameters()).isNull();
        assertThat(specification.metadata()).containsEntry(ToolSpecification.METADATA_IDEMPOTENT, true);
    }

    @Test
    void tool_without_idempotent_has_no_idempotent_metadata() throws Exception {
        ToolSpecification specification = ToolSpecifications.toolSpecificationFrom(
                NonIdempotentTools.class.getDeclaredMethod("fetch", String.class));

        assertThat(specification.metadata()).doesNotContainKey(ToolSpecification.METADATA_IDEMPOTENT);
    }

    @Test
    void tool_call_id_on_a_parameter_that_is_not_a_string_is_rejected() {
        assertThatThrownBy(() -> AiServices.builder(Assistant.class)
                        .chatModel(new ScriptedModel())
                        .tools(new BadToolCallIdType())
                        .build())
                .isInstanceOf(IllegalConfigurationException.class)
                .hasMessageContaining("@ToolCallId");
    }
}
