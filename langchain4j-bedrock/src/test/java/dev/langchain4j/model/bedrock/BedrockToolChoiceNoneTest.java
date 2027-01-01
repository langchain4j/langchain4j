package dev.langchain4j.model.bedrock;

import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.exception.UnsupportedFeatureException;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.request.ChatRequestParameters;
import dev.langchain4j.model.chat.request.ToolChoice;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.bedrockruntime.BedrockRuntimeAsyncClient;
import software.amazon.awssdk.services.bedrockruntime.BedrockRuntimeClient;

/**
 * The Converse API has no tool choice that stops the model from calling the tools it is given, so
 * {@link ToolChoice#NONE} is rejected instead of being silently treated as {@link ToolChoice#AUTO}.
 */
class BedrockToolChoiceNoneTest {

    private static final String MODEL_ID = "us.amazon.nova-lite-v1:0";

    private static ChatRequest requestWithToolChoiceNone() {
        return ChatRequest.builder()
                .messages(UserMessage.from("What is the weather in Munich?"))
                .toolSpecifications(
                        ToolSpecification.builder().name("getWeather").build())
                .toolChoice(ToolChoice.NONE)
                .build();
    }

    @Test
    void chat_model_should_reject_tool_choice_none_without_calling_bedrock() {
        BedrockRuntimeClient client = mock(BedrockRuntimeClient.class);
        BedrockChatModel model =
                BedrockChatModel.builder().modelId(MODEL_ID).client(client).build();

        assertThatExceptionOfType(UnsupportedFeatureException.class)
                .isThrownBy(() -> model.chat(requestWithToolChoiceNone()))
                .withMessage("ToolChoice.NONE is not supported yet by this model provider");
        verifyNoInteractions(client);
    }

    @Test
    void chat_model_should_reject_default_tool_choice_none() {
        BedrockRuntimeClient client = mock(BedrockRuntimeClient.class);

        assertThatExceptionOfType(UnsupportedFeatureException.class)
                .isThrownBy(() -> BedrockChatModel.builder()
                        .modelId(MODEL_ID)
                        .client(client)
                        .defaultRequestParameters(ChatRequestParameters.builder()
                                .toolChoice(ToolChoice.NONE)
                                .build())
                        .build())
                .withMessage("ToolChoice.NONE is not supported yet by this model provider");
    }

    @Test
    void streaming_chat_model_should_report_tool_choice_none_without_calling_bedrock() throws Exception {
        BedrockRuntimeAsyncClient client = mock(BedrockRuntimeAsyncClient.class);
        BedrockStreamingChatModel model = BedrockStreamingChatModel.builder()
                .modelId(MODEL_ID)
                .client(client)
                .build();
        CompletableFuture<Throwable> error = new CompletableFuture<>();

        try {
            model.chat(requestWithToolChoiceNone(), new StreamingChatResponseHandler() {

                @Override
                public void onCompleteResponse(ChatResponse completeResponse) {
                    error.completeExceptionally(new AssertionError("unexpected response: " + completeResponse));
                }

                @Override
                public void onError(Throwable e) {
                    error.complete(e);
                }
            });
        } catch (UnsupportedFeatureException e) {
            error.complete(e);
        }

        assertThatExceptionOfType(UnsupportedFeatureException.class)
                .isThrownBy(() -> {
                    throw error.get(10, TimeUnit.SECONDS);
                })
                .withMessage("ToolChoice.NONE is not supported yet by this model provider");
        verifyNoInteractions(client);
    }
}
