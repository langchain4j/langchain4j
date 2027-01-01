package dev.langchain4j.service;

import static dev.langchain4j.data.message.SystemMessage.systemMessage;
import static dev.langchain4j.data.message.UserMessage.userMessage;
import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * The resource is UTF-8 encoded; it must be read the same way whatever the default charset of the JVM is
 * (on Java 17, it depends on the platform, e.g. windows-1252 on Windows).
 */
class AiServicesMessageFromResourceEncodingTest {

    private static final String NON_ASCII_TEXT =
            "R\u00e9ponds en fran\u00e7ais \uD83D\uDE42 \u7528\u4e2d\u6587\u56de\u7b54"; // the resource content

    interface SystemMessageFromResource {

        @SystemMessage(fromResource = "prompt-with-non-ascii-characters.txt")
        String chat(String userMessage);
    }

    interface UserMessageFromResource {

        @UserMessage(fromResource = "prompt-with-non-ascii-characters.txt")
        String chat();
    }

    @Test
    void should_read_a_system_message_resource_as_UTF_8() {
        AtomicReference<ChatRequest> request = new AtomicReference<>();
        SystemMessageFromResource aiService = AiServices.create(SystemMessageFromResource.class, model(request));

        aiService.chat("Hi");

        assertThat(request.get().messages()).containsExactly(systemMessage(NON_ASCII_TEXT), userMessage("Hi"));
    }

    @Test
    void should_read_a_user_message_resource_as_UTF_8() {
        AtomicReference<ChatRequest> request = new AtomicReference<>();
        UserMessageFromResource aiService = AiServices.create(UserMessageFromResource.class, model(request));

        aiService.chat();

        assertThat(request.get().messages()).containsExactly(userMessage(NON_ASCII_TEXT));
    }

    private static ChatModel model(AtomicReference<ChatRequest> request) {
        return new ChatModel() {
            @Override
            public ChatResponse doChat(ChatRequest chatRequest) {
                request.set(chatRequest);
                return ChatResponse.builder().aiMessage(AiMessage.from("OK")).build();
            }
        };
    }
}
