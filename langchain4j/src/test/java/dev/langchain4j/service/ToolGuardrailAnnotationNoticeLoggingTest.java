package dev.langchain4j.service;

import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.service.guardrail.ToolInputGuardrails;
import dev.langchain4j.test.mock.MockChatModel;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.api.parallel.Isolated;

/**
 * That the notice about tool guardrail annotations that guard no tool reaches the log when an AI service is built,
 * once per AI service class. Which places it reports is covered by {@link ToolGuardrailAnnotationNoticeTest}.
 * <p>
 * These tests capture {@link System#err} (the default tinylog destination for WARN), so this class runs
 * {@link Isolated} and single-threaded.
 */
@Isolated
@Execution(ExecutionMode.SAME_THREAD)
class ToolGuardrailAnnotationNoticeLoggingTest {

    @ToolInputGuardrails(ToolGuardrailAnnotationNoticeTest.InputCheck.class)
    interface AnnotatedAssistant {
        String chat(String message);
    }

    interface PlainAssistant {
        String chat(String message);
    }

    @Test
    void the_notice_is_logged_once_per_ai_service_class() {
        var first = captureStdErr(() -> AiServices.builder(AnnotatedAssistant.class)
                .chatModel(MockChatModel.thatResponds("done"))
                .build());
        var second = captureStdErr(() -> AiServices.builder(AnnotatedAssistant.class)
                .chatModel(MockChatModel.thatResponds("done"))
                .build());

        assertThat(first)
                .contains("WARN")
                .contains(AnnotatedAssistant.class.getName())
                .contains("guard no tool");
        assertThat(second).doesNotContain(AnnotatedAssistant.class.getName());
    }

    @Test
    void nothing_is_logged_without_tool_guardrail_annotations() {
        var output = captureStdErr(() -> AiServices.builder(PlainAssistant.class)
                .chatModel(MockChatModel.thatResponds("done"))
                .build());

        assertThat(output).doesNotContain("guard no tool");
    }

    private static String captureStdErr(Runnable action) {
        var originalErr = System.err;
        var captured = new ByteArrayOutputStream();
        System.setErr(new PrintStream(captured, true, StandardCharsets.UTF_8));
        try {
            action.run();
        } finally {
            System.setErr(originalErr);
        }
        return captured.toString(StandardCharsets.UTF_8);
    }
}
