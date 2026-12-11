package dev.langchain4j.memory.chat;

import static dev.langchain4j.data.message.UserMessage.userMessage;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.memory.ChatMemory;
import java.util.Collections;
import org.junit.jupiter.api.Test;

class MessageWindowChatMemorySetValidationTest {

    @Test
    void set_with_empty_list_should_reject_and_keep_existing_messages() {
        ChatMemory chatMemory = MessageWindowChatMemory.withMaxMessages(10);
        chatMemory.add(userMessage("keep-me"));

        assertThatThrownBy(() -> chatMemory.set(Collections.emptyList()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("empty");

        assertThat(chatMemory.messages()).containsExactly(userMessage("keep-me"));
    }

    @Test
    void set_with_null_iterable_should_throw_illegal_argument_exception() {
        ChatMemory chatMemory = MessageWindowChatMemory.withMaxMessages(10);
        chatMemory.add(userMessage("keep-me"));

        assertThatThrownBy(() -> chatMemory.set((Iterable<ChatMessage>) null))
                .isInstanceOf(IllegalArgumentException.class);

        assertThat(chatMemory.messages()).containsExactly(userMessage("keep-me"));
    }
}
