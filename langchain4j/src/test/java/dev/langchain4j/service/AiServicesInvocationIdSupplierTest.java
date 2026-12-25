package dev.langchain4j.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * {@link AiServices#invocationIdSupplier} and {@link AiServices#invocationTimestampSupplier}.
 */
class AiServicesInvocationIdSupplierTest {

    private static final Instant FIXED = Instant.parse("2026-01-01T00:00:00Z");

    interface Assistant {
        String chat(String message);
    }

    interface StreamingAssistant {
        TokenStream chat(String message);
    }

    /** Records the invocation context each tool call sees. */
    static class Tools {

        final List<InvocationContext> contexts = new ArrayList<>();

        @Tool
        String ping(InvocationContext context) {
            contexts.add(context);
            return "pong";
        }
    }

    private static AiMessage toolCall() {
        return AiMessage.from(ToolExecutionRequest.builder()
                .id("1")
                .name("ping")
                .arguments("{}")
                .build());
    }

    /** Calls {@code ping} on the first request of every invocation, then answers "done". */
    private static ChatModel modelCallingPing() {
        return new ChatModel() {
            @Override
            public ChatResponse doChat(ChatRequest request) {
                boolean toolResultPresent = request.messages().stream()
                        .anyMatch(m -> m instanceof dev.langchain4j.data.message.ToolExecutionResultMessage);
                return ChatResponse.builder()
                        .aiMessage(toolResultPresent ? AiMessage.from("done") : toolCall())
                        .build();
            }
        };
    }

    private static Iterable<UUID> ids(String... values) {
        List<UUID> ids = new ArrayList<>();
        for (String value : values) {
            ids.add(UUID.fromString(value));
        }
        return ids;
    }

    @Test
    void invocation_id_and_timestamp_come_from_the_suppliers() {
        var ids = ids("00000000-0000-0000-0000-000000000001", "00000000-0000-0000-0000-000000000002")
                .iterator();
        var tools = new Tools();
        Assistant assistant = AiServices.builder(Assistant.class)
                .chatModel(modelCallingPing())
                .tools(tools)
                .invocationIdSupplier(ids::next)
                .invocationTimestampSupplier(() -> FIXED)
                .build();

        assistant.chat("first");
        assistant.chat("second");

        assertThat(tools.contexts).hasSize(2);
        assertThat(tools.contexts.get(0).invocationId())
                .isEqualTo(UUID.fromString("00000000-0000-0000-0000-000000000001"));
        assertThat(tools.contexts.get(1).invocationId())
                .isEqualTo(UUID.fromString("00000000-0000-0000-0000-000000000002"));
        assertThat(tools.contexts)
                .allSatisfy(context -> assertThat(context.timestamp()).isEqualTo(FIXED));
    }

    @Test
    void defaults_are_random_ids_and_the_current_time() {
        var tools = new Tools();
        Assistant assistant = AiServices.builder(Assistant.class)
                .chatModel(modelCallingPing())
                .tools(tools)
                .build();
        Instant before = Instant.now();

        assistant.chat("first");
        assistant.chat("second");

        assertThat(tools.contexts.get(0).invocationId())
                .isNotNull()
                .isNotEqualTo(tools.contexts.get(1).invocationId());
        assertThat(tools.contexts.get(0).timestamp()).isAfterOrEqualTo(before);
    }

    @Test
    void streaming_invocation_uses_the_suppliers() throws Exception {
        var calls = new AtomicInteger();
        var tools = new Tools();
        StreamingChatModel model = new StreamingChatModel() {
            @Override
            public void doChat(ChatRequest request, StreamingChatResponseHandler handler) {
                AiMessage message = calls.getAndIncrement() == 0 ? toolCall() : AiMessage.from("done");
                handler.onCompleteResponse(
                        ChatResponse.builder().aiMessage(message).build());
            }
        };
        UUID id = UUID.fromString("00000000-0000-0000-0000-000000000007");
        StreamingAssistant assistant = AiServices.builder(StreamingAssistant.class)
                .streamingChatModel(model)
                .tools(tools)
                .invocationIdSupplier(() -> id)
                .invocationTimestampSupplier(() -> FIXED)
                .build();

        var done = new CompletableFuture<ChatResponse>();
        assistant
                .chat("hi")
                .onPartialResponse(ignored -> {})
                .onCompleteResponse(done::complete)
                .onError(done::completeExceptionally)
                .start();
        done.get(10, TimeUnit.SECONDS);

        assertThat(tools.contexts).hasSize(1);
        assertThat(tools.contexts.get(0).invocationId()).isEqualTo(id);
        assertThat(tools.contexts.get(0).timestamp()).isEqualTo(FIXED);
    }

    @Test
    void null_suppliers_are_rejected() {
        assertThatThrownBy(() -> AiServices.builder(Assistant.class).invocationIdSupplier(null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AiServices.builder(Assistant.class).invocationTimestampSupplier(null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void a_supplier_returning_null_fails_the_invocation() {
        Assistant assistant = AiServices.builder(Assistant.class)
                .chatModel(modelCallingPing())
                .tools(new Tools())
                .invocationIdSupplier(() -> null)
                .build();

        assertThatThrownBy(() -> assistant.chat("hi"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("invocationIdSupplier");
    }
}
