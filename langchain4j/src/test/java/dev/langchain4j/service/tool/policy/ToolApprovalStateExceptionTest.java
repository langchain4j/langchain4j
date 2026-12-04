package dev.langchain4j.service.tool.policy;

import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.exception.LangChain4jException;
import java.util.List;
import org.junit.jupiter.api.Test;

class ToolApprovalStateExceptionTest {

    @Test
    void is_a_langchain4j_exception_with_the_given_message() {
        ToolApprovalStateException exception = new ToolApprovalStateException("Nothing waits for approval");

        assertThat(exception).isInstanceOf(LangChain4jException.class).hasMessage("Nothing waits for approval");
        assertThat(exception.toolApprovalRequest()).isNull();
    }

    @Test
    void carries_the_suspended_calls() {
        ToolApprovalRequest suspended = ToolApprovalRequest.builder()
                .suspendedMethodKey("com.example.Assistant#chat(java.lang.String)")
                .toolCalls(List.of(PendingToolCall.builder()
                        .toolExecutionRequest(ToolExecutionRequest.builder()
                                .id("1")
                                .name("transfer")
                                .arguments("{}")
                                .build())
                        .outcome(PendingToolCall.Outcome.APPROVAL_REQUIRED)
                        .build()))
                .build();

        ToolApprovalStateException exception = new ToolApprovalStateException("Calls wait for approval", suspended);

        assertThat(exception.toolApprovalRequest()).isSameAs(suspended);
    }
}
