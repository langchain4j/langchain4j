package dev.langchain4j.memory.chat;

import static dev.langchain4j.data.message.UserMessage.userMessage;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.memory.ChatMemory;
import dev.langchain4j.model.TokenCountEstimator;
import java.util.List;
import java.util.Map;
import org.assertj.core.api.WithAssertions;
import org.junit.jupiter.api.Test;

class TokenWindowChatMemoryToolResultClearingTest implements WithAssertions {

    private static final String PLACEHOLDER = TokenWindowChatMemory.DEFAULT_CLEARED_TOOL_RESULT_PLACEHOLDER;

    /**
     * Counts one token per character of a message's text, so test sizes are easy to reason about.
     */
    private static final TokenCountEstimator CHAR_ESTIMATOR = new TokenCountEstimator() {

        @Override
        public int estimateTokenCountInText(String text) {
            return text.length();
        }

        @Override
        public int estimateTokenCountInMessage(ChatMessage message) {
            if (message instanceof UserMessage m) {
                return m.singleText().length();
            } else if (message instanceof SystemMessage m) {
                return m.text().length();
            } else if (message instanceof AiMessage m) {
                return 10;
            } else if (message instanceof ToolExecutionResultMessage m) {
                return m.text().length();
            }
            throw new IllegalArgumentException(message.toString());
        }

        @Override
        public int estimateTokenCountInMessages(Iterable<ChatMessage> messages) {
            int count = 0;
            for (ChatMessage message : messages) {
                count += estimateTokenCountInMessage(message);
            }
            return count;
        }
    };

    private static AiMessage toolCall(String id, String toolName) {
        return AiMessage.from(ToolExecutionRequest.builder()
                .id(id)
                .name(toolName)
                .arguments("{}")
                .build());
    }

    private static ToolExecutionResultMessage toolResult(String id, String toolName, int size) {
        return ToolExecutionResultMessage.from(id, toolName, "x".repeat(size));
    }

    @Test
    void should_clear_old_tool_results_instead_of_evicting_the_user_message() {

        // given
        ChatMemory memory = TokenWindowChatMemory.builder()
                .maxTokens(300, CHAR_ESTIMATOR)
                .clearOldToolResults(1)
                .build();

        UserMessage question = userMessage("What is the weather in Paris and Rome?"); // 38
        memory.add(question);
        memory.add(toolCall("1", "weather")); // 10
        memory.add(toolResult("1", "weather", 200));
        memory.add(toolCall("2", "weather")); // 10

        // when
        memory.add(toolResult("2", "weather", 200));

        // then
        assertThat(memory.messages())
                .containsExactly(
                        question,
                        toolCall("1", "weather"),
                        ToolExecutionResultMessage.from("1", "weather", PLACEHOLDER),
                        toolCall("2", "weather"),
                        toolResult("2", "weather", 200));
    }

    @Test
    void should_evict_messages_as_before_when_clearing_is_disabled() {

        // given
        ChatMemory memory =
                TokenWindowChatMemory.builder().maxTokens(300, CHAR_ESTIMATOR).build();

        memory.add(userMessage("What is the weather in Paris and Rome?"));
        memory.add(toolCall("1", "weather"));
        memory.add(toolResult("1", "weather", 200));
        memory.add(toolCall("2", "weather"));

        // when
        memory.add(toolResult("2", "weather", 200));

        // then the user message, the first tool call and its result are gone
        assertThat(memory.messages()).containsExactly(toolCall("2", "weather"), toolResult("2", "weather", 200));
    }

    @Test
    void should_clear_oldest_first_and_only_as_much_as_needed() {

        // given
        ChatMemory memory = TokenWindowChatMemory.builder()
                .maxTokens(320, CHAR_ESTIMATOR)
                .clearOldToolResults(0)
                .build();

        memory.add(toolCall("1", "search"));
        memory.add(toolResult("1", "search", 100));
        memory.add(toolCall("2", "search"));
        memory.add(toolResult("2", "search", 100));
        memory.add(toolCall("3", "search"));

        // when: 3 * 10 + 300 = 330 > 320, clearing result 1 is enough
        memory.add(toolResult("3", "search", 100));

        // then
        assertThat(memory.messages())
                .containsExactly(
                        toolCall("1", "search"),
                        ToolExecutionResultMessage.from("1", "search", PLACEHOLDER),
                        toolCall("2", "search"),
                        toolResult("2", "search", 100),
                        toolCall("3", "search"),
                        toolResult("3", "search", 100));
    }

    @Test
    void should_never_clear_the_most_recent_tool_results() {

        // given
        ChatMemory memory = TokenWindowChatMemory.builder()
                .maxTokens(200, CHAR_ESTIMATOR)
                .clearOldToolResults(2)
                .build();

        memory.add(userMessage("hi"));
        memory.add(toolCall("1", "search"));
        memory.add(toolResult("1", "search", 100));
        memory.add(toolCall("2", "search"));

        // when: both results are protected, so a message must be evicted
        memory.add(toolResult("2", "search", 100));

        // then
        List<ChatMessage> messages = memory.messages();
        assertThat(messages).doesNotContain(ToolExecutionResultMessage.from("1", "search", PLACEHOLDER));
        assertThat(messages).doesNotContain(userMessage("hi"));
        assertThat(messages).endsWith(toolResult("2", "search", 100));
    }

    @Test
    void should_not_clear_results_of_excluded_tools() {

        // given
        ChatMemory memory = TokenWindowChatMemory.builder()
                .maxTokens(320, CHAR_ESTIMATOR)
                .clearOldToolResults(1)
                .toolsExcludedFromClearing(List.of("plan"))
                .build();

        memory.add(toolCall("1", "plan"));
        memory.add(toolResult("1", "plan", 100));
        memory.add(toolCall("2", "search"));
        memory.add(toolResult("2", "search", 100));
        memory.add(toolCall("3", "search"));

        // when
        memory.add(toolResult("3", "search", 100));

        // then
        assertThat(memory.messages())
                .containsExactly(
                        toolCall("1", "plan"),
                        toolResult("1", "plan", 100),
                        toolCall("2", "search"),
                        ToolExecutionResultMessage.from("2", "search", PLACEHOLDER),
                        toolCall("3", "search"),
                        toolResult("3", "search", 100));
    }

    @Test
    void should_fall_back_to_eviction_when_clearing_is_not_enough() {

        // given
        ChatMemory memory = TokenWindowChatMemory.builder()
                .maxTokens(150, CHAR_ESTIMATOR)
                .clearOldToolResults(1)
                .build();

        memory.add(userMessage("x".repeat(100)));
        memory.add(toolCall("1", "search"));
        memory.add(toolResult("1", "search", 100));
        memory.add(toolCall("2", "search"));

        // when
        memory.add(toolResult("2", "search", 100));

        // then the user message is evicted after clearing, and tool calls keep their results
        List<ChatMessage> messages = memory.messages();
        assertThat(CHAR_ESTIMATOR.estimateTokenCountInMessages(messages)).isLessThanOrEqualTo(150);
        assertThat(messages)
                .containsExactly(
                        toolCall("1", "search"),
                        ToolExecutionResultMessage.from("1", "search", PLACEHOLDER),
                        toolCall("2", "search"),
                        toolResult("2", "search", 100));
    }

    @Test
    void should_keep_id_tool_name_error_flag_and_attributes_of_a_cleared_result() {

        // given
        ChatMemory memory = TokenWindowChatMemory.builder()
                .maxTokens(150, CHAR_ESTIMATOR)
                .clearOldToolResults(1)
                .clearedToolResultPlaceholder("[cleared]")
                .build();

        ToolExecutionResultMessage failed = ToolExecutionResultMessage.builder()
                .id("1")
                .toolName("search")
                .text("y".repeat(100))
                .isError(true)
                .attributes(Map.of("k", "v"))
                .build();
        memory.add(toolCall("1", "search"));
        memory.add(failed);
        memory.add(toolCall("2", "search"));

        // when
        memory.add(toolResult("2", "search", 50));

        // then
        ToolExecutionResultMessage cleared =
                (ToolExecutionResultMessage) memory.messages().get(1);
        assertThat(cleared.id()).isEqualTo("1");
        assertThat(cleared.toolName()).isEqualTo("search");
        assertThat(cleared.text()).isEqualTo("[cleared]");
        assertThat(cleared.isError()).isTrue();
        assertThat(cleared.attributes()).containsEntry("k", "v");
    }

    @Test
    void should_persist_cleared_results_in_the_store() {

        // given
        SingleSlotChatMemoryStore store = new SingleSlotChatMemoryStore("default");
        ChatMemory memory = TokenWindowChatMemory.builder()
                .maxTokens(250, CHAR_ESTIMATOR)
                .clearOldToolResults(1)
                .chatMemoryStore(store)
                .build();

        memory.add(toolCall("1", "search"));
        memory.add(toolResult("1", "search", 100));
        memory.add(toolCall("2", "search"));

        // when
        memory.add(toolResult("2", "search", 200));

        // then
        assertThat(store.getMessages("default")).contains(ToolExecutionResultMessage.from("1", "search", PLACEHOLDER));
    }

    @Test
    void should_reject_negative_number_of_results_to_keep() {
        assertThatThrownBy(() -> TokenWindowChatMemory.builder()
                        .maxTokens(100, CHAR_ESTIMATOR)
                        .clearOldToolResults(-1)
                        .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("toolResultsToKeep");
    }
}
