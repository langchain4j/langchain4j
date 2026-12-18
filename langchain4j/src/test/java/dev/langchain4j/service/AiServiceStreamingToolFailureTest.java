package dev.langchain4j.service;

import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import dev.langchain4j.service.tool.ToolExecutionErrorHandler;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class AiServiceStreamingToolFailureTest {

    interface Assistant {
        TokenStream chat(String message);
    }

    static class UnavailableTool {
        @Tool
        String lookup() {
            throw new IllegalStateException("lookup unavailable");
        }
    }

    @Test
    void should_deliver_tool_failure_when_the_provider_completes_on_another_thread() throws Exception {
        ExecutorService provider = Executors.newSingleThreadExecutor();
        try {
            var providerCallback = new CompletableFuture<Void>();
            var toolCall = ToolExecutionRequest.builder()
                    .name("lookup")
                    .arguments("{}")
                    .build();
            var modelResponse =
                    ChatResponse.builder().aiMessage(AiMessage.from(toolCall)).build();
            StreamingChatModel model = new StreamingChatModel() {
                @Override
                public void doChat(ChatRequest request, StreamingChatResponseHandler handler) {
                    provider.execute(() -> {
                        try {
                            handler.onCompleteResponse(modelResponse);
                            providerCallback.complete(null);
                        } catch (RuntimeException e) {
                            providerCallback.completeExceptionally(e);
                        }
                    });
                }
            };
            Assistant assistant = AiServices.builder(Assistant.class)
                    .streamingChatModel(model)
                    .tools(new UnavailableTool())
                    .toolExecutionErrorHandler(ToolExecutionErrorHandler.failInvocation())
                    .build();
            var response = new CompletableFuture<ChatResponse>();

            assistant
                    .chat("Find my record")
                    .onCompleteResponse(response::complete)
                    .onError(response::completeExceptionally)
                    .start();

            assertThat(providerCallback).succeedsWithin(5, TimeUnit.SECONDS);
            assertThat(response)
                    .failsWithin(5, TimeUnit.SECONDS)
                    .withThrowableOfType(ExecutionException.class)
                    .havingCause()
                    .isInstanceOf(IllegalStateException.class)
                    .withMessage("lookup unavailable");
        } finally {
            provider.shutdownNow();
        }
    }
}
