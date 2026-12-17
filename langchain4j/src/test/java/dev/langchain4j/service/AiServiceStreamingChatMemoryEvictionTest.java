package dev.langchain4j.service;

import static dev.langchain4j.data.message.UserMessage.userMessage;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.memory.ChatMemory;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.service.memory.ChatMemoryAccess;
import dev.langchain4j.test.mock.MockStreamingChatModel;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * A streaming invocation resolves its chat memory once, like a synchronous one: evicting the memory while the
 * invocation runs does not make it resolve another memory and split its messages across two memories.
 */
class AiServiceStreamingChatMemoryEvictionTest {

    interface Assistant extends ChatMemoryAccess {

        TokenStream chat(@MemoryId String memoryId, @UserMessage String message);

        Flow.Publisher<String> chatReactive(@MemoryId String memoryId, @UserMessage String message);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void should_keep_using_same_chat_memory_when_evicted_during_streaming_invocation(boolean reactive)
            throws Exception {
        AtomicReference<Assistant> assistantRef = new AtomicReference<>();
        List<ChatMemory> providedMemories = new CopyOnWriteArrayList<>();

        ToolExecutionRequest toolRequest = ToolExecutionRequest.builder()
                .id("1")
                .name("evictMemory")
                .arguments("{}")
                .build();
        MockStreamingChatModel model =
                MockStreamingChatModel.thatResponds(AiMessage.from(toolRequest), AiMessage.from("final answer"));

        class EvictingTool {

            @Tool
            String evictMemory() {
                assertThat(assistantRef.get().evictChatMemory("user-1")).isTrue();
                return "evicted";
            }
        }

        Assistant assistant = AiServices.builder(Assistant.class)
                .streamingChatModel(model)
                .chatMemoryProvider(memoryId -> {
                    ChatMemory memory = MessageWindowChatMemory.withMaxMessages(10);
                    providedMemories.add(memory);
                    return memory;
                })
                .tools(new EvictingTool())
                .build();
        assistantRef.set(assistant);

        String answer = reactive ? chatReactive(assistant, "Hello") : chat(assistant.chat("user-1", "Hello"));

        assertThat(answer).isEqualTo("final answer");
        assertThat(providedMemories).hasSize(1);
        assertThat(assistant.getChatMemory("user-1")).isNull();
        assertThat(model.requests()).hasSize(2);
        assertThat(model.requests().get(1).messages())
                .satisfiesExactly(
                        msg -> assertThat(msg).isEqualTo(userMessage("Hello")),
                        msg -> assertThat(msg).isEqualTo(AiMessage.from(toolRequest)),
                        msg -> assertThat(msg).isInstanceOf(ToolExecutionResultMessage.class));
        assertThat(providedMemories.get(0).messages())
                .satisfiesExactly(
                        msg -> assertThat(msg).isEqualTo(userMessage("Hello")),
                        msg -> assertThat(msg).isEqualTo(AiMessage.from(toolRequest)),
                        msg -> assertThat(msg).isInstanceOf(ToolExecutionResultMessage.class),
                        msg -> assertThat(msg).isEqualTo(AiMessage.from("final answer")));
    }

    @Test
    void should_resolve_chat_memory_again_when_token_stream_is_started_again() throws Exception {
        List<ChatMemory> providedMemories = new CopyOnWriteArrayList<>();
        MockStreamingChatModel model =
                MockStreamingChatModel.thatResponds(AiMessage.from("first answer"), AiMessage.from("second answer"));

        Assistant assistant = AiServices.builder(Assistant.class)
                .streamingChatModel(model)
                .chatMemoryProvider(memoryId -> {
                    ChatMemory memory = MessageWindowChatMemory.withMaxMessages(10);
                    providedMemories.add(memory);
                    return memory;
                })
                .build();

        AtomicReference<CompletableFuture<String>> answer = new AtomicReference<>(new CompletableFuture<>());
        TokenStream tokenStream = assistant
                .chat("user-1", "Hello")
                .onPartialResponse(token -> {})
                .onCompleteResponse(
                        response -> answer.get().complete(response.aiMessage().text()))
                .onError(error -> answer.get().completeExceptionally(error));

        tokenStream.start();
        assertThat(answer.get().get(10, SECONDS)).isEqualTo("first answer");
        assertThat(assistant.evictChatMemory("user-1")).isTrue();

        // a second start is a new invocation: it does not keep using the memory of the first one, which was evicted
        answer.set(new CompletableFuture<>());
        tokenStream.start();
        assertThat(answer.get().get(10, SECONDS)).isEqualTo("second answer");

        assertThat(providedMemories).hasSize(2);
        assertThat(assistant.getChatMemory("user-1")).isSameAs(providedMemories.get(1));
        assertThat(providedMemories.get(0).messages())
                .containsExactly(userMessage("Hello"), AiMessage.from("first answer"));
        assertThat(providedMemories.get(1).messages()).endsWith(AiMessage.from("second answer"));
    }

    private static String chat(TokenStream tokenStream) throws Exception {
        CompletableFuture<String> answer = new CompletableFuture<>();
        tokenStream
                .onPartialResponse(token -> {})
                .onCompleteResponse(
                        response -> answer.complete(response.aiMessage().text()))
                .onError(answer::completeExceptionally)
                .start();
        return answer.get(10, SECONDS);
    }

    private static String chatReactive(Assistant assistant, String message) throws Exception {
        CompletableFuture<String> answer = new CompletableFuture<>();
        StringBuilder text = new StringBuilder();
        assistant.chatReactive("user-1", message).subscribe(new Flow.Subscriber<>() {

            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                subscription.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(String item) {
                text.append(item);
            }

            @Override
            public void onError(Throwable throwable) {
                answer.completeExceptionally(throwable);
            }

            @Override
            public void onComplete() {
                answer.complete(text.toString());
            }
        });
        return answer.get(10, SECONDS);
    }
}
