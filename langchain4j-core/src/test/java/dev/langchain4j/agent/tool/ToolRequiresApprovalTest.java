package dev.langchain4j.agent.tool;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class ToolRequiresApprovalTest {

    static class Tools {

        @Tool
        String getBalance() {
            return "100";
        }

        @Tool(requiresApproval = true)
        String transferMoney() {
            return "done";
        }
    }

    @Test
    void does_not_require_approval_by_default() throws NoSuchMethodException {
        Tool tool = Tools.class.getDeclaredMethod("getBalance").getAnnotation(Tool.class);

        assertThat(tool.requiresApproval()).isFalse();
    }

    @Test
    void requires_approval_when_marked() throws NoSuchMethodException {
        Tool tool = Tools.class.getDeclaredMethod("transferMoney").getAnnotation(Tool.class);

        assertThat(tool.requiresApproval()).isTrue();
    }
}
