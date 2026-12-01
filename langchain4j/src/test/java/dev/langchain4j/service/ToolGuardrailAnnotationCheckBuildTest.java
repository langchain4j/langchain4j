package dev.langchain4j.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.service.guardrail.ToolInputGuardrails;
import dev.langchain4j.test.mock.MockChatModel;
import org.junit.jupiter.api.Test;

/**
 * That building an AI service fails when its tool guardrail annotations guard no tool. Which places are reported is
 * covered by {@link ToolGuardrailAnnotationCheckTest}.
 */
class ToolGuardrailAnnotationCheckBuildTest {

    @ToolInputGuardrails(ToolGuardrailAnnotationCheckTest.InputCheck.class)
    interface AnnotatedAssistant {
        String chat(String message);
    }

    interface PlainAssistant {
        String chat(String message);
    }

    @ToolInputGuardrails(ToolGuardrailAnnotationCheckTest.InputCheck.class)
    interface AssistantUsedAsATool {
        @Tool("Answers a question")
        String answer(String question);
    }

    @Test
    void building_an_ai_service_whose_tool_guardrail_annotations_guard_no_tool_fails() {
        assertThatThrownBy(() -> AiServices.builder(AnnotatedAssistant.class)
                        .chatModel(MockChatModel.thatResponds("done"))
                        .build())
                .isInstanceOf(IllegalConfigurationException.class)
                .hasMessageContaining(AnnotatedAssistant.class.getName())
                .hasMessageContaining("guard no tool")
                .hasMessageContaining("@ToolInputGuardrails on " + AnnotatedAssistant.class.getName());
    }

    @Test
    void an_ai_service_without_tool_guardrail_annotations_is_built() {
        assertThat(AiServices.builder(PlainAssistant.class)
                        .chatModel(MockChatModel.thatResponds("done"))
                        .build())
                .isNotNull();
    }

    @Test
    void an_ai_service_used_as_a_tool_keeps_its_tool_guardrail_annotations() {
        assertThat(AiServices.builder(AssistantUsedAsATool.class)
                        .chatModel(MockChatModel.thatResponds("done"))
                        .build())
                .isNotNull();
    }
}
