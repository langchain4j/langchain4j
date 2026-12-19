package dev.langchain4j.memory.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.memory.ChatMemory;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class ToolResultClearingChatMemoryTest {

    @Test
    void should_not_clear_when_results_within_keep_limit() {
        ChatMemory delegate = MessageWindowChatMemory.withMaxMessages(100);

        ChatMemory memory = ToolResultClearingChatMemory.builder()
                .delegate(delegate)
                .keepLastResults(3)
                .build();

        memory.add(UserMessage.from("hello"));
        memory.add(aiWithToolCall("call1"));
        memory.add(ToolExecutionResultMessage.from("call1", "search", "result 1"));
        memory.add(aiWithToolCall("call2"));
        memory.add(ToolExecutionResultMessage.from("call2", "search", "result 2"));

        List<ChatMessage> messages = memory.messages();

        assertThat(messages).hasSize(5);
        assertThat(((ToolExecutionResultMessage) messages.get(2)).text()).isEqualTo("result 1");
        assertThat(((ToolExecutionResultMessage) messages.get(4)).text()).isEqualTo("result 2");
    }

    @Test
    void should_clear_older_results_when_exceeding_keep_limit() {
        ChatMemory delegate = MessageWindowChatMemory.withMaxMessages(100);

        ChatMemory memory = ToolResultClearingChatMemory.builder()
                .delegate(delegate)
                .keepLastResults(2)
                .build();

        memory.add(UserMessage.from("find me something"));

        memory.add(aiWithToolCall("c1"));
        memory.add(ToolExecutionResultMessage.from("c1", "search", "long search result 1 with lots of data"));

        memory.add(aiWithToolCall("c2"));
        memory.add(ToolExecutionResultMessage.from("c2", "search", "long search result 2 with lots of data"));

        memory.add(aiWithToolCall("c3"));
        memory.add(ToolExecutionResultMessage.from("c3", "search", "long search result 3 with lots of data"));

        memory.add(aiWithToolCall("c4"));
        memory.add(ToolExecutionResultMessage.from("c4", "search", "long search result 4 with lots of data"));

        List<ChatMessage> messages = memory.messages();

        assertThat(messages).hasSize(9);

        ToolExecutionResultMessage first = (ToolExecutionResultMessage) messages.get(2);
        assertThat(first.text()).isEqualTo(ToolResultClearingChatMemory.DEFAULT_PLACEHOLDER);
        assertThat(first.id()).isEqualTo("c1");
        assertThat(first.toolName()).isEqualTo("search");

        ToolExecutionResultMessage second = (ToolExecutionResultMessage) messages.get(4);
        assertThat(second.text()).isEqualTo(ToolResultClearingChatMemory.DEFAULT_PLACEHOLDER);

        ToolExecutionResultMessage third = (ToolExecutionResultMessage) messages.get(6);
        assertThat(third.text()).isEqualTo("long search result 3 with lots of data");

        ToolExecutionResultMessage fourth = (ToolExecutionResultMessage) messages.get(8);
        assertThat(fourth.text()).isEqualTo("long search result 4 with lots of data");
    }

    @Test
    void should_use_custom_placeholder() {
        ChatMemory delegate = MessageWindowChatMemory.withMaxMessages(100);

        ChatMemory memory = ToolResultClearingChatMemory.builder()
                .delegate(delegate)
                .keepLastResults(1)
                .placeholder("<cleared>")
                .build();

        memory.add(UserMessage.from("hi"));
        memory.add(aiWithToolCall("c1"));
        memory.add(ToolExecutionResultMessage.from("c1", "search", "old result"));
        memory.add(aiWithToolCall("c2"));
        memory.add(ToolExecutionResultMessage.from("c2", "search", "new result"));

        List<ChatMessage> messages = memory.messages();

        assertThat(((ToolExecutionResultMessage) messages.get(2)).text()).isEqualTo("<cleared>");
        assertThat(((ToolExecutionResultMessage) messages.get(4)).text()).isEqualTo("new result");
    }

    @Test
    void should_exclude_specified_tools_from_clearing() {
        ChatMemory delegate = MessageWindowChatMemory.withMaxMessages(100);

        ChatMemory memory = ToolResultClearingChatMemory.builder()
                .delegate(delegate)
                .keepLastResults(1)
                .excludeTools(Set.of("important_tool"))
                .build();

        memory.add(UserMessage.from("hi"));

        memory.add(aiWithToolCall("c1"));
        memory.add(ToolExecutionResultMessage.from("c1", "important_tool", "must keep this"));

        memory.add(aiWithToolCall("c2"));
        memory.add(ToolExecutionResultMessage.from("c2", "search", "old search result"));

        memory.add(aiWithToolCall("c3"));
        memory.add(ToolExecutionResultMessage.from("c3", "search", "new search result"));

        List<ChatMessage> messages = memory.messages();

        assertThat(((ToolExecutionResultMessage) messages.get(2)).text()).isEqualTo("must keep this");
        assertThat(((ToolExecutionResultMessage) messages.get(4)).text())
                .isEqualTo(ToolResultClearingChatMemory.DEFAULT_PLACEHOLDER);
        assertThat(((ToolExecutionResultMessage) messages.get(6)).text()).isEqualTo("new search result");
    }

    @Test
    void should_preserve_tool_result_id_and_name_when_clearing() {
        ChatMemory delegate = MessageWindowChatMemory.withMaxMessages(100);

        ChatMemory memory = ToolResultClearingChatMemory.builder()
                .delegate(delegate)
                .keepLastResults(1)
                .build();

        memory.add(UserMessage.from("hi"));
        memory.add(aiWithToolCall("call_abc123"));
        memory.add(ToolExecutionResultMessage.from("call_abc123", "web_search", "original content"));
        memory.add(aiWithToolCall("call_def456"));
        memory.add(ToolExecutionResultMessage.from("call_def456", "web_search", "latest"));

        List<ChatMessage> messages = memory.messages();

        ToolExecutionResultMessage cleared = (ToolExecutionResultMessage) messages.get(2);
        assertThat(cleared.id()).isEqualTo("call_abc123");
        assertThat(cleared.toolName()).isEqualTo("web_search");
        assertThat(cleared.text()).isEqualTo(ToolResultClearingChatMemory.DEFAULT_PLACEHOLDER);
    }

    @Test
    void should_delegate_id() {
        ChatMemory delegate = MessageWindowChatMemory.builder()
                .id("test-id")
                .maxMessages(100)
                .build();

        ChatMemory memory = ToolResultClearingChatMemory.builder()
                .delegate(delegate)
                .build();

        assertThat(memory.id()).isEqualTo("test-id");
    }

    @Test
    void should_delegate_clear() {
        ChatMemory delegate = MessageWindowChatMemory.withMaxMessages(100);

        ChatMemory memory = ToolResultClearingChatMemory.builder()
                .delegate(delegate)
                .build();

        memory.add(UserMessage.from("hello"));
        assertThat(memory.messages()).hasSize(1);

        memory.clear();
        assertThat(memory.messages()).isEmpty();
    }

    @Test
    void should_require_delegate() {
        assertThatThrownBy(() -> ToolResultClearingChatMemory.builder().build())
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static AiMessage aiWithToolCall(String id) {
        return AiMessage.from(
                ToolExecutionRequest.builder()
                        .id(id)
                        .name("search")
                        .arguments("{}")
                        .build());
    }
}
