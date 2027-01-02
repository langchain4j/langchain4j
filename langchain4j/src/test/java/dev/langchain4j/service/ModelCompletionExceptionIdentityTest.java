package dev.langchain4j.service;

import static dev.langchain4j.test.mock.MockChatModel.toolCall;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import java.util.Map;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * A model that throws an explicit {@link CompletionException} reaches a blocking caller as that same instance, on the
 * first request and on the requests that follow a tool call.
 */
@Timeout(value = 10, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class ModelCompletionExceptionIdentityTest {
    private static final AiMessage CALL = AiMessage.from(toolCall("lookup", Map.of()));

    interface Assistant {
        String chat(String message);
    }

    static class Tools {
        @Tool
        String lookup() {
            return "found";
        }
    }

    private final CompletionException failure = new CompletionException(new IllegalStateException("model failed"));
    private final AtomicInteger calls = new AtomicInteger();

    private ChatModel failingOnRequest(int failingRequest) {
        return new ChatModel() {
            @Override
            public ChatResponse doChat(ChatRequest request) {
                if (calls.incrementAndGet() == failingRequest) {
                    throw failure;
                }
                return ChatResponse.builder().aiMessage(CALL).build();
            }
        };
    }

    private Assistant assistant(int failingRequest) {
        return AiServices.builder(Assistant.class)
                .chatModel(failingOnRequest(failingRequest))
                .tools(new Tools())
                .build();
    }

    @Test
    void a_blocking_call_rethrows_the_exception_of_the_first_request_unchanged() {
        assertThatThrownBy(() -> assistant(1).chat("hi")).isSameAs(failure);
    }

    @Test
    void a_blocking_call_rethrows_the_exception_of_a_later_request_unchanged() {
        assertThatThrownBy(() -> assistant(2).chat("hi")).isSameAs(failure);

        assertThat(calls).hasValue(2);
    }

    @Test
    void a_blocking_call_rethrows_an_ordinary_model_exception_of_a_later_request_unchanged() {
        var ordinary = new IllegalStateException("model failed");
        var assistant = AiServices.builder(Assistant.class)
                .chatModel(new ChatModel() {
                    @Override
                    public ChatResponse doChat(ChatRequest request) {
                        if (calls.incrementAndGet() == 2) {
                            throw ordinary;
                        }
                        return ChatResponse.builder().aiMessage(CALL).build();
                    }
                })
                .tools(new Tools())
                .build();

        assertThatThrownBy(() -> assistant.chat("hi")).isSameAs(ordinary);
    }
}
