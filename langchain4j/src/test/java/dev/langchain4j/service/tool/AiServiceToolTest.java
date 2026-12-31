package dev.langchain4j.service.tool;

import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.agent.tool.ToolSpecification;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;

class AiServiceToolTest {

    @Test
    void compensating_action_is_part_of_the_tool_metadata() {
        ToolCompensatingAction action = new ToolCompensatingAction() {
            @Override
            public CompletableFuture<Void> compensate(ToolExecution execution) {
                return CompletableFuture.completedFuture(null);
            }

            @Override
            public String toString() {
                return "private action state";
            }
        };
        AiServiceTool withoutAction = AiServiceTool.builder()
                .toolSpecification(ToolSpecification.builder().name("credit").build())
                .toolExecutor((request, memoryId) -> "credited")
                .build();
        AiServiceTool withAction = withoutAction.toBuilder().compensatingAction(action).build();
        AiServiceTool copy = withAction.toBuilder().build();

        assertThat(withoutAction.compensatingAction()).isNull();
        assertThat(withAction.compensatingAction()).isSameAs(action);
        assertThat(copy.compensatingAction()).isSameAs(action);
        assertThat(copy).isEqualTo(withAction).hasSameHashCodeAs(withAction);
        assertThat(withAction).isNotEqualTo(withoutAction);
        assertThat(withAction.toBuilder().compensatingAction(null).build()).isEqualTo(withoutAction);
        assertThat(withAction.toString())
                .contains("compensatingAction=" + action.getClass().getName())
                .doesNotContain("private action state");
        assertThat(withoutAction.toString()).contains("compensatingAction=null");
    }
}
