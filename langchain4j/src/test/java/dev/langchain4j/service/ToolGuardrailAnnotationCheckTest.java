package dev.langchain4j.service;

import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.classloading.ReflectionBasedClassMetadataProviderFactory;
import dev.langchain4j.guardrail.ToolInputGuardrail;
import dev.langchain4j.guardrail.ToolInputGuardrailRequest;
import dev.langchain4j.guardrail.ToolInputGuardrailResult;
import dev.langchain4j.guardrail.ToolOutputGuardrail;
import dev.langchain4j.guardrail.ToolOutputGuardrailRequest;
import dev.langchain4j.guardrail.ToolOutputGuardrailResult;
import dev.langchain4j.service.guardrail.ToolInputGuardrails;
import dev.langchain4j.service.guardrail.ToolOutputGuardrails;
import org.junit.jupiter.api.Test;

/**
 * Where a tool guardrail annotation on an AI service cannot reach a tool. Failing the build for it is covered by
 * {@link ToolGuardrailAnnotationCheckBuildTest}.
 */
class ToolGuardrailAnnotationCheckTest {

    private static final ReflectionBasedClassMetadataProviderFactory FACTORY =
            new ReflectionBasedClassMetadataProviderFactory();

    public static class InputCheck implements ToolInputGuardrail {
        @Override
        public ToolInputGuardrailResult validate(ToolInputGuardrailRequest request) {
            return success();
        }
    }

    public static class OutputCheck implements ToolOutputGuardrail {
        @Override
        public ToolOutputGuardrailResult validate(ToolOutputGuardrailRequest request) {
            return success();
        }
    }

    @ToolInputGuardrails(InputCheck.class)
    interface AnnotatedAssistant {
        String chat(String message);
    }

    /** An AI service used as a tool of another AI service: the annotation guards its tool. */
    @ToolInputGuardrails(InputCheck.class)
    interface AssistantUsedAsATool {
        @Tool
        String answer(String question);
    }

    interface MethodAnnotatedAssistant {
        @ToolOutputGuardrails(OutputCheck.class)
        String chat(String message);

        @Tool
        @ToolOutputGuardrails(OutputCheck.class)
        String answer(String question);
    }

    @ToolOutputGuardrails(OutputCheck.class)
    interface AnnotatedParent {}

    interface ChildAssistant extends AnnotatedParent {
        String chat(String message);
    }

    @ToolInputGuardrails(InputCheck.class)
    @ToolOutputGuardrails(OutputCheck.class)
    interface AnnotatedEverywhere {
        @ToolInputGuardrails(InputCheck.class)
        String chat(String message);
    }

    interface PlainAssistant {
        String chat(String message);
    }

    @Test
    void a_class_annotation_on_an_interface_without_tools_is_reported() {
        assertThat(ToolGuardrailAnnotationCheck.unreachablePlaces(AnnotatedAssistant.class, FACTORY))
                .containsExactly("@ToolInputGuardrails on " + AnnotatedAssistant.class.getName());
    }

    @Test
    void a_class_annotation_on_an_ai_service_used_as_a_tool_is_not_reported() {
        assertThat(ToolGuardrailAnnotationCheck.unreachablePlaces(AssistantUsedAsATool.class, FACTORY))
                .isEmpty();
    }

    @Test
    void a_method_annotation_is_reported_on_a_method_that_is_not_a_tool_only() {
        assertThat(ToolGuardrailAnnotationCheck.unreachablePlaces(MethodAnnotatedAssistant.class, FACTORY))
                .containsExactly("@ToolOutputGuardrails on " + MethodAnnotatedAssistant.class.getName() + "#chat");
    }

    @Test
    void a_class_annotation_of_a_superinterface_is_reported() {
        assertThat(ToolGuardrailAnnotationCheck.unreachablePlaces(ChildAssistant.class, FACTORY))
                .containsExactly("@ToolOutputGuardrails on " + AnnotatedParent.class.getName());
    }

    @Test
    void every_place_is_reported() {
        assertThat(ToolGuardrailAnnotationCheck.unreachablePlaces(AnnotatedEverywhere.class, FACTORY))
                .containsExactly(
                        "@ToolInputGuardrails on " + AnnotatedEverywhere.class.getName(),
                        "@ToolOutputGuardrails on " + AnnotatedEverywhere.class.getName(),
                        "@ToolInputGuardrails on " + AnnotatedEverywhere.class.getName() + "#chat");
    }

    @Test
    void an_ai_service_without_tool_guardrail_annotations_is_not_reported() {
        assertThat(ToolGuardrailAnnotationCheck.unreachablePlaces(PlainAssistant.class, FACTORY))
                .isEmpty();
    }
}
