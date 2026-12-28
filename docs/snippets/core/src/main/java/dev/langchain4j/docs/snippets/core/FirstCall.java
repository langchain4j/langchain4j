package dev.langchain4j.docs.snippets.core;

import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.test.mock.MockChatModel;

public class FirstCall {

    public static String firstCall() {
        // tag::call[]
        ChatModel model = MockChatModel.thatResponds("Hello! How can I help you today?");

        String answer = model.chat("Hello!");
        // end::call[]
        return answer;
    }
}
