package dev.langchain4j.service.tool.policy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.exception.LangChain4jException;
import dev.langchain4j.service.tool.policy.ToolApprovalStateException.Kind;
import java.util.List;
import org.junit.jupiter.api.Test;

class ToolApprovalStateExceptionTest {

    @Test
    void is_a_langchain4j_exception_with_the_given_kind_and_message() {
        ToolApprovalStateException exception =
                new ToolApprovalStateException(Kind.NOTHING_TO_RESUME, "Nothing waits for approval", null);

        assertThat(exception).isInstanceOf(LangChain4jException.class).hasMessage("Nothing waits for approval");
        assertThat(exception.kind()).isEqualTo(Kind.NOTHING_TO_RESUME);
        assertThat(exception.toolApprovalRequest()).isNull();
    }

    @Test
    void requires_a_kind() {
        assertThatThrownBy(() -> new ToolApprovalStateException(null, "Nothing waits for approval", null))
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("kind");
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
                        .build()))
                .build();

        ToolApprovalStateException exception =
                new ToolApprovalStateException(Kind.CALLS_WAIT_FOR_APPROVAL, "Calls wait for approval", suspended);

        assertThat(exception.toolApprovalRequest()).isSameAs(suspended);
    }
}
