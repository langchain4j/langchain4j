package dev.langchain4j.service;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import dev.langchain4j.model.output.TokenUsage;
import dev.langchain4j.rag.content.Content;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class EmptyRetrievalPolicyTest {

    interface Assistant {
        TokenStream chat(String question);
    }

    private final List<ChatRequest> requests = new ArrayList<>();
    private final List<String> partials = new ArrayList<>();

    private AiServices<Assistant> builder() {
        return AiServices.builder(Assistant.class).streamingChatModel(new StreamingChatModel() {
            @Override
            public void doChat(ChatRequest request, StreamingChatResponseHandler handler) {
                requests.add(request);
                handler.onPartialResponse("answer");
                handler.onCompleteResponse(ChatResponse.builder()
                        .aiMessage(AiMessage.from("answer"))
                        .build());
            }
        });
    }

    private ChatResponse ask(Assistant assistant) throws Exception {
        CompletableFuture<ChatResponse> result = new CompletableFuture<>();
        assistant.chat("question")
                .onPartialResponse(partials::add)
                .onCompleteResponse(result::complete)
                .onError(result::completeExceptionally)
                .start();
        return result.get(5, SECONDS);
    }

    private String prompt() {
        assertThat(requests).hasSize(1);
        return ((UserMessage) requests.get(0).messages().get(0)).singleText();
    }

    @Test
    void preserves_existing_behavior_by_default() throws Exception {
        ask(builder().contentRetriever(query -> List.of()).build());
        assertThat(prompt()).isEqualTo("question");
    }

    @Test
    void instructs_model_when_nothing_was_found() throws Exception {
        ask(builder().contentRetriever(query -> List.of())
                .emptyRetrievalPolicy(EmptyRetrievalPolicy.INFORM_AND_CONTINUE)
                .build());
        assertThat(prompt()).startsWith("question").contains("No relevant information", "general knowledge");
    }

    @Test
    void skips_model_and_stores_the_completed_reply_in_memory() throws Exception {
        var memory = MessageWindowChatMemory.withMaxMessages(10);
        Assistant assistant = builder().contentRetriever(query -> List.of())
                .chatMemory(memory)
                .emptyRetrievalPolicy(EmptyRetrievalPolicy.SKIP_GENERATION)
                .build();
        ChatResponse response = ask(assistant);
        assertThat(requests).isEmpty();
        assertThat(partials).isEmpty();
        assertThat(response.aiMessage().text()).contains("No relevant information", "Generation skipped");
        assertThat(response.tokenUsage()).isEqualTo(new TokenUsage(0, 0));
        assertThat(memory.messages()).containsExactly(UserMessage.from("question"), response.aiMessage());
    }

    @Test
    void evaluates_retrieval_for_each_request_on_the_same_assistant() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        Assistant assistant = builder().contentRetriever(
                        query -> calls.getAndIncrement() == 0 ? List.of() : List.of(Content.from("evidence")))
                .emptyRetrievalPolicy(EmptyRetrievalPolicy.SKIP_GENERATION)
                .emptyRetrievalResponse("未找到相关资料，已跳过生成。")
                .build();
        assertThat(ask(assistant).aiMessage().text()).isEqualTo("未找到相关资料，已跳过生成。");
        assertThat(requests).isEmpty();
        assertThat(ask(assistant).aiMessage().text()).isEqualTo("answer");
        assertThat(prompt()).contains("evidence");
        assertThat(calls.get()).isEqualTo(2);
    }

    @Test
    void still_generates_when_content_was_found() throws Exception {
        ask(builder().contentRetriever(query -> List.of(Content.from("evidence")))
                .emptyRetrievalPolicy(EmptyRetrievalPolicy.SKIP_GENERATION)
                .build());
        assertThat(prompt()).contains("evidence");
        assertThat(partials).containsExactly("answer");
    }

    @Test
    void does_not_skip_when_rag_is_disabled() throws Exception {
        ask(builder().emptyRetrievalPolicy(EmptyRetrievalPolicy.SKIP_GENERATION).build());
        assertThat(prompt()).isEqualTo("question");
    }
}
