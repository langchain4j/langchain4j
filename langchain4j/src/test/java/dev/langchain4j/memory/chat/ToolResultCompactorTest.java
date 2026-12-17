package dev.langchain4j.memory.chat;

import static dev.langchain4j.data.message.AiMessage.aiMessage;
import static dev.langchain4j.data.message.SystemMessage.systemMessage;
import static dev.langchain4j.data.message.ToolExecutionResultMessage.toolExecutionResultMessage;
import static dev.langchain4j.data.message.UserMessage.userMessage;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

class ToolResultCompactorTest {

    @Test
    void should_compact_old_tool_results_keeping_last_n() {
        ToolResultCompactor compactor = ToolResultCompactor.builder()
                .keepLastResults(2)
                .build();

        List<ChatMessage> messages = new ArrayList<>(List.of(
                userMessage("hi"),
                aiMessage(ToolExecutionRequest.builder().id("1").name("search").build()),
                toolExecutionResultMessage("1", "search", "result1 with lots of data"),
                aiMessage(ToolExecutionRequest.builder().id("2").name("search").build()),
                toolExecutionResultMessage("2", "search", "result2 with lots of data"),
                aiMessage(ToolExecutionRequest.builder().id("3").name("search").build()),
                toolExecutionResultMessage("3", "search", "result3 with lots of data"),
                aiMessage(ToolExecutionRequest.builder().id("4").name("search").build()),
                toolExecutionResultMessage("4", "search", "result4 with lots of data")
        ));

        int compacted = compactor.compact(messages);

        assertThat(compacted).isEqualTo(2);

        ToolExecutionResultMessage first = (ToolExecutionResultMessage) messages.get(2);
        assertThat(first.text()).isEqualTo(ToolResultCompactor.DEFAULT_PLACEHOLDER);
        assertThat(first.id()).isEqualTo("1");
        assertThat(first.toolName()).isEqualTo("search");

        ToolExecutionResultMessage second = (ToolExecutionResultMessage) messages.get(4);
        assertThat(second.text()).isEqualTo(ToolResultCompactor.DEFAULT_PLACEHOLDER);

        ToolExecutionResultMessage third = (ToolExecutionResultMessage) messages.get(6);
        assertThat(third.text()).isEqualTo("result3 with lots of data");

        ToolExecutionResultMessage fourth = (ToolExecutionResultMessage) messages.get(8);
        assertThat(fourth.text()).isEqualTo("result4 with lots of data");
    }

    @Test
    void should_not_compact_when_fewer_results_than_keepLastResults() {
        ToolResultCompactor compactor = ToolResultCompactor.builder()
                .keepLastResults(5)
                .build();

        List<ChatMessage> messages = new ArrayList<>(List.of(
                userMessage("hi"),
                aiMessage(ToolExecutionRequest.builder().id("1").name("search").build()),
                toolExecutionResultMessage("1", "search", "result1")
        ));

        int compacted = compactor.compact(messages);

        assertThat(compacted).isEqualTo(0);
        ToolExecutionResultMessage msg = (ToolExecutionResultMessage) messages.get(2);
        assertThat(msg.text()).isEqualTo("result1");
    }

    @Test
    void should_use_custom_placeholder() {
        ToolResultCompactor compactor = ToolResultCompactor.builder()
                .keepLastResults(0)
                .placeholder("[cleared]")
                .build();

        List<ChatMessage> messages = new ArrayList<>(List.of(
                aiMessage(ToolExecutionRequest.builder().id("1").name("tool").build()),
                toolExecutionResultMessage("1", "tool", "data")
        ));

        compactor.compact(messages);

        ToolExecutionResultMessage msg = (ToolExecutionResultMessage) messages.get(1);
        assertThat(msg.text()).isEqualTo("[cleared]");
    }

    @Test
    void should_exclude_specific_tool_names() {
        ToolResultCompactor compactor = ToolResultCompactor.builder()
                .keepLastResults(0)
                .excludeToolNames("get_user_profile")
                .build();

        List<ChatMessage> messages = new ArrayList<>(List.of(
                aiMessage(ToolExecutionRequest.builder().id("1").name("search").build()),
                toolExecutionResultMessage("1", "search", "search data"),
                aiMessage(ToolExecutionRequest.builder().id("2").name("get_user_profile").build()),
                toolExecutionResultMessage("2", "get_user_profile", "user profile data"),
                aiMessage(ToolExecutionRequest.builder().id("3").name("search").build()),
                toolExecutionResultMessage("3", "search", "more search data")
        ));

        int compacted = compactor.compact(messages);

        assertThat(compacted).isEqualTo(2);
        ToolExecutionResultMessage search1 = (ToolExecutionResultMessage) messages.get(1);
        assertThat(search1.text()).isEqualTo(ToolResultCompactor.DEFAULT_PLACEHOLDER);

        ToolExecutionResultMessage profile = (ToolExecutionResultMessage) messages.get(3);
        assertThat(profile.text()).isEqualTo("user profile data");

        ToolExecutionResultMessage search2 = (ToolExecutionResultMessage) messages.get(5);
        assertThat(search2.text()).isEqualTo(ToolResultCompactor.DEFAULT_PLACEHOLDER);
    }

    @Test
    void should_exclude_via_predicate() {
        ToolResultCompactor compactor = ToolResultCompactor.builder()
                .keepLastResults(0)
                .excludeToolName(name -> name.startsWith("get_"))
                .build();

        List<ChatMessage> messages = new ArrayList<>(List.of(
                aiMessage(ToolExecutionRequest.builder().id("1").name("search").build()),
                toolExecutionResultMessage("1", "search", "data"),
                aiMessage(ToolExecutionRequest.builder().id("2").name("get_config").build()),
                toolExecutionResultMessage("2", "get_config", "config data")
        ));

        compactor.compact(messages);

        ToolExecutionResultMessage search = (ToolExecutionResultMessage) messages.get(1);
        assertThat(search.text()).isEqualTo(ToolResultCompactor.DEFAULT_PLACEHOLDER);

        ToolExecutionResultMessage config = (ToolExecutionResultMessage) messages.get(3);
        assertThat(config.text()).isEqualTo("config data");
    }

    @Test
    void should_not_compact_already_compacted_results() {
        ToolResultCompactor compactor = ToolResultCompactor.builder()
                .keepLastResults(0)
                .build();

        List<ChatMessage> messages = new ArrayList<>(List.of(
                aiMessage(ToolExecutionRequest.builder().id("1").name("search").build()),
                toolExecutionResultMessage("1", "search", "original data"),
                aiMessage(ToolExecutionRequest.builder().id("2").name("search").build()),
                toolExecutionResultMessage("2", "search", "more data")
        ));

        int first = compactor.compact(messages);
        assertThat(first).isEqualTo(2);

        int second = compactor.compact(messages);
        assertThat(second).isEqualTo(0);
    }

    @Test
    void should_preserve_message_order_and_non_tool_messages() {
        ToolResultCompactor compactor = ToolResultCompactor.builder()
                .keepLastResults(1)
                .build();

        List<ChatMessage> messages = new ArrayList<>(List.of(
                systemMessage("You are helpful"),
                userMessage("find info"),
                aiMessage(ToolExecutionRequest.builder().id("1").name("search").build()),
                toolExecutionResultMessage("1", "search", "result1"),
                aiMessage("based on result1, here's more"),
                userMessage("continue"),
                aiMessage(ToolExecutionRequest.builder().id("2").name("search").build()),
                toolExecutionResultMessage("2", "search", "result2")
        ));

        compactor.compact(messages);

        assertThat(messages).hasSize(8);
        assertThat(messages.get(0)).isInstanceOf(dev.langchain4j.data.message.SystemMessage.class);
        assertThat(messages.get(1)).isInstanceOf(dev.langchain4j.data.message.UserMessage.class);

        ToolExecutionResultMessage compacted = (ToolExecutionResultMessage) messages.get(3);
        assertThat(compacted.text()).isEqualTo(ToolResultCompactor.DEFAULT_PLACEHOLDER);

        ToolExecutionResultMessage kept = (ToolExecutionResultMessage) messages.get(7);
        assertThat(kept.text()).isEqualTo("result2");
    }

    @Test
    void should_preserve_tool_result_metadata() {
        ToolResultCompactor compactor = ToolResultCompactor.builder()
                .keepLastResults(0)
                .build();

        ToolExecutionResultMessage original = ToolExecutionResultMessage.builder()
                .id("tool-1")
                .toolName("search")
                .text("large result")
                .isError(false)
                .build();

        List<ChatMessage> messages = new ArrayList<>(List.of(original));

        compactor.compact(messages);

        ToolExecutionResultMessage result = (ToolExecutionResultMessage) messages.get(0);
        assertThat(result.id()).isEqualTo("tool-1");
        assertThat(result.toolName()).isEqualTo("search");
        assertThat(result.isError()).isFalse();
        assertThat(result.text()).isEqualTo(ToolResultCompactor.DEFAULT_PLACEHOLDER);
    }

    @Test
    void should_handle_empty_message_list() {
        ToolResultCompactor compactor = ToolResultCompactor.builder().build();

        List<ChatMessage> messages = new ArrayList<>();
        int compacted = compactor.compact(messages);

        assertThat(compacted).isEqualTo(0);
        assertThat(messages).isEmpty();
    }

    @Test
    void should_handle_no_tool_results() {
        ToolResultCompactor compactor = ToolResultCompactor.builder()
                .keepLastResults(0)
                .build();

        List<ChatMessage> messages = new ArrayList<>(List.of(
                userMessage("hello"),
                aiMessage("hi there")
        ));

        int compacted = compactor.compact(messages);
        assertThat(compacted).isEqualTo(0);
    }

    @Test
    void should_handle_keep_zero() {
        ToolResultCompactor compactor = ToolResultCompactor.builder()
                .keepLastResults(0)
                .build();

        List<ChatMessage> messages = new ArrayList<>(List.of(
                aiMessage(ToolExecutionRequest.builder().id("1").name("tool").build()),
                toolExecutionResultMessage("1", "tool", "data1"),
                aiMessage(ToolExecutionRequest.builder().id("2").name("tool").build()),
                toolExecutionResultMessage("2", "tool", "data2")
        ));

        int compacted = compactor.compact(messages);
        assertThat(compacted).isEqualTo(2);

        for (ChatMessage msg : messages) {
            if (msg instanceof ToolExecutionResultMessage tr) {
                assertThat(tr.text()).isEqualTo(ToolResultCompactor.DEFAULT_PLACEHOLDER);
            }
        }
    }

    @Test
    void should_reject_negative_keepLastResults() {
        assertThatThrownBy(() -> ToolResultCompactor.builder().keepLastResults(-1))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("keepLastResults must be >= 0");
    }

    @Test
    void default_keepLastResults_is_three() {
        ToolResultCompactor compactor = ToolResultCompactor.builder().build();

        List<ChatMessage> messages = new ArrayList<>();
        for (int i = 1; i <= 5; i++) {
            messages.add(aiMessage(ToolExecutionRequest.builder().id(String.valueOf(i)).name("tool").build()));
            messages.add(toolExecutionResultMessage(String.valueOf(i), "tool", "data" + i));
        }

        int compacted = compactor.compact(messages);
        assertThat(compacted).isEqualTo(2);

        ToolExecutionResultMessage first = (ToolExecutionResultMessage) messages.get(1);
        assertThat(first.text()).isEqualTo(ToolResultCompactor.DEFAULT_PLACEHOLDER);

        ToolExecutionResultMessage second = (ToolExecutionResultMessage) messages.get(3);
        assertThat(second.text()).isEqualTo(ToolResultCompactor.DEFAULT_PLACEHOLDER);

        ToolExecutionResultMessage third = (ToolExecutionResultMessage) messages.get(5);
        assertThat(third.text()).isEqualTo("data3");

        ToolExecutionResultMessage fourth = (ToolExecutionResultMessage) messages.get(7);
        assertThat(fourth.text()).isEqualTo("data4");

        ToolExecutionResultMessage fifth = (ToolExecutionResultMessage) messages.get(9);
        assertThat(fifth.text()).isEqualTo("data5");
    }

    @Test
    void should_handle_null_tool_name_gracefully() {
        ToolResultCompactor compactor = ToolResultCompactor.builder()
                .keepLastResults(0)
                .excludeToolNames("search")
                .build();

        ToolExecutionResultMessage noName = ToolExecutionResultMessage.builder()
                .id("1")
                .toolName(null)
                .text("data")
                .build();

        List<ChatMessage> messages = new ArrayList<>(List.of(noName));

        int compacted = compactor.compact(messages);
        assertThat(compacted).isEqualTo(1);
    }

    @Test
    void should_work_with_multiple_tool_results_per_ai_message() {
        ToolResultCompactor compactor = ToolResultCompactor.builder()
                .keepLastResults(1)
                .build();

        List<ChatMessage> messages = new ArrayList<>(List.of(
                aiMessage(
                        ToolExecutionRequest.builder().id("1").name("search").build(),
                        ToolExecutionRequest.builder().id("2").name("fetch").build()
                ),
                toolExecutionResultMessage("1", "search", "search result"),
                toolExecutionResultMessage("2", "fetch", "fetch result"),
                aiMessage(ToolExecutionRequest.builder().id("3").name("search").build()),
                toolExecutionResultMessage("3", "search", "latest result")
        ));

        int compacted = compactor.compact(messages);
        assertThat(compacted).isEqualTo(2);

        ToolExecutionResultMessage search1 = (ToolExecutionResultMessage) messages.get(1);
        assertThat(search1.text()).isEqualTo(ToolResultCompactor.DEFAULT_PLACEHOLDER);

        ToolExecutionResultMessage fetch = (ToolExecutionResultMessage) messages.get(2);
        assertThat(fetch.text()).isEqualTo(ToolResultCompactor.DEFAULT_PLACEHOLDER);

        ToolExecutionResultMessage latest = (ToolExecutionResultMessage) messages.get(4);
        assertThat(latest.text()).isEqualTo("latest result");
    }
}
