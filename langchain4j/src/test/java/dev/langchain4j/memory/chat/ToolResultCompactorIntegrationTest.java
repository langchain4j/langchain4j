package dev.langchain4j.memory.chat;

import static dev.langchain4j.data.message.AiMessage.aiMessage;
import static dev.langchain4j.data.message.ToolExecutionResultMessage.toolExecutionResultMessage;
import static dev.langchain4j.data.message.UserMessage.userMessage;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.memory.ChatMemory;
import dev.langchain4j.model.TokenCountEstimator;
import java.util.List;
import org.junit.jupiter.api.Test;

class ToolResultCompactorIntegrationTest {

    @Test
    void should_compact_tool_results_in_message_window_memory() {
        ToolResultCompactor compactor =
                ToolResultCompactor.builder().keepLastResults(1).build();

        ChatMemory memory = MessageWindowChatMemory.builder()
                .maxMessages(100)
                .toolResultCompactor(compactor)
                .build();

        memory.add(userMessage("find data"));
        memory.add(
                aiMessage(ToolExecutionRequest.builder().id("1").name("search").build()));
        memory.add(toolExecutionResultMessage("1", "search", "big result 1"));
        memory.add(
                aiMessage(ToolExecutionRequest.builder().id("2").name("search").build()));
        memory.add(toolExecutionResultMessage("2", "search", "big result 2"));
        memory.add(
                aiMessage(ToolExecutionRequest.builder().id("3").name("search").build()));
        memory.add(toolExecutionResultMessage("3", "search", "big result 3"));

        List<ChatMessage> messages = memory.messages();

        assertThat(messages).hasSize(7);

        ToolExecutionResultMessage first = (ToolExecutionResultMessage) messages.get(2);
        assertThat(first.text()).isEqualTo(ToolResultCompactor.DEFAULT_PLACEHOLDER);

        ToolExecutionResultMessage second = (ToolExecutionResultMessage) messages.get(4);
        assertThat(second.text()).isEqualTo(ToolResultCompactor.DEFAULT_PLACEHOLDER);

        ToolExecutionResultMessage third = (ToolExecutionResultMessage) messages.get(6);
        assertThat(third.text()).isEqualTo("big result 3");
    }

    @Test
    void should_compact_tool_results_in_token_window_memory() {
        TokenCountEstimator estimator = mock(TokenCountEstimator.class);
        when(estimator.estimateTokenCountInMessages(any())).thenReturn(100);
        when(estimator.estimateTokenCountInMessage(any())).thenReturn(10);

        ToolResultCompactor compactor =
                ToolResultCompactor.builder().keepLastResults(1).build();

        ChatMemory memory = TokenWindowChatMemory.builder()
                .maxTokens(10000, estimator)
                .toolResultCompactor(compactor)
                .build();

        memory.add(userMessage("find data"));
        memory.add(
                aiMessage(ToolExecutionRequest.builder().id("1").name("search").build()));
        memory.add(toolExecutionResultMessage("1", "search", "very large result data 1"));
        memory.add(
                aiMessage(ToolExecutionRequest.builder().id("2").name("search").build()));
        memory.add(toolExecutionResultMessage("2", "search", "very large result data 2"));

        List<ChatMessage> messages = memory.messages();

        assertThat(messages).hasSize(5);

        ToolExecutionResultMessage first = (ToolExecutionResultMessage) messages.get(2);
        assertThat(first.text()).isEqualTo(ToolResultCompactor.DEFAULT_PLACEHOLDER);

        ToolExecutionResultMessage second = (ToolExecutionResultMessage) messages.get(4);
        assertThat(second.text()).isEqualTo("very large result data 2");
    }

    @Test
    void compaction_should_reduce_token_usage_preventing_eviction() {
        TokenCountEstimator estimator = mock(TokenCountEstimator.class);

        ToolResultCompactor compactor = ToolResultCompactor.builder()
                .keepLastResults(1)
                .placeholder("[c]")
                .build();

        ChatMemory memory = TokenWindowChatMemory.builder()
                .maxTokens(50, estimator)
                .toolResultCompactor(compactor)
                .build();

        when(estimator.estimateTokenCountInMessages(any())).thenAnswer(inv -> {
            List<ChatMessage> msgs = inv.getArgument(0);
            int tokens = 0;
            for (ChatMessage m : msgs) {
                if (m instanceof ToolExecutionResultMessage tr) {
                    tokens += tr.text().length();
                } else {
                    tokens += 5;
                }
            }
            return tokens;
        });
        when(estimator.estimateTokenCountInMessage(any())).thenReturn(5);

        memory.add(userMessage("find data"));
        memory.add(aiMessage(ToolExecutionRequest.builder().id("1").name("s").build()));
        memory.add(toolExecutionResultMessage("1", "s", "a]long result text here"));
        memory.add(aiMessage(ToolExecutionRequest.builder().id("2").name("s").build()));
        memory.add(toolExecutionResultMessage("2", "s", "another long result"));

        List<ChatMessage> messages = memory.messages();
        assertThat(messages.get(0)).isInstanceOf(dev.langchain4j.data.message.UserMessage.class);
    }

    @Test
    void without_compactor_memory_behaves_normally() {
        ChatMemory memory = MessageWindowChatMemory.builder().maxMessages(5).build();

        memory.add(userMessage("hi"));
        memory.add(aiMessage(ToolExecutionRequest.builder().id("1").name("tool").build()));
        memory.add(toolExecutionResultMessage("1", "tool", "result data"));
        memory.add(aiMessage("response"));
        memory.add(userMessage("ok"));
        memory.add(aiMessage("done"));

        List<ChatMessage> messages = memory.messages();
        assertThat(messages).hasSize(5);
    }
}
