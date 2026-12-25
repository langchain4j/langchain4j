package dev.langchain4j.model.chat.common;

import static dev.langchain4j.MockitoUtils.ignoreInteractions;
import static dev.langchain4j.model.chat.request.ToolChoice.REQUIRED;
import static dev.langchain4j.model.output.FinishReason.LENGTH;
import static dev.langchain4j.model.output.FinishReason.STOP;
import static dev.langchain4j.model.output.FinishReason.TOOL_EXECUTION;
import static dev.langchain4j.internal.Utils.isNotNullOrBlank;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.TestInstance.Lifecycle.PER_CLASS;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.verifyNoMoreInteractions;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ImageContent;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.exception.UnsupportedFeatureException;
import dev.langchain4j.http.HttpParameters;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.request.ChatRequestParameters;
import dev.langchain4j.model.chat.request.DefaultChatRequestParameters;
import dev.langchain4j.model.chat.request.ResponseFormat;
import dev.langchain4j.model.chat.request.ResponseFormatType;
import dev.langchain4j.model.chat.request.ToolChoice;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import dev.langchain4j.model.chat.request.json.JsonRawSchema;
import dev.langchain4j.model.chat.request.json.JsonSchema;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.ChatResponseMetadata;
import dev.langchain4j.model.chat.response.CompleteToolCall;
import dev.langchain4j.model.chat.response.PartialToolCall;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import dev.langchain4j.model.output.FinishReason;
import dev.langchain4j.model.output.TokenUsage;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import org.assertj.core.api.AbstractThrowableAssert;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.DisabledIf;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.InOrder;

/**
 * Contains all the common tests that every {@link ChatModel}
 * and {@link StreamingChatModel} must successfully pass.
 * This ensures that {@link ChatModel} implementations are interchangeable among themselves,
 * as are {@link StreamingChatModel} implementations.
 *
 * @param <M> The type of the model: either {@link ChatModel} or {@link StreamingChatModel}
 */
@TestInstance(PER_CLASS)
@ExtendWith(LastChatExchange.class)
public abstract class AbstractBaseChatModelIT<M> {

    // TODO https://github.com/langchain4j/langchain4j/issues/2219
    // TODO https://github.com/langchain4j/langchain4j/issues/2220

    static final String WHAT_IS_THE_CAPITAL_OF_GERMANY = "What is the capital of Germany?";
    static final String WHAT_IS_THE_CAPITAL_OF_GERMANY_AND_MATH_QUESTION = "What is the capital of Germany? How much is 2 + 2?";

    static final Map<String, String> CUSTOM_HTTP_HEADERS =
            Map.of("X-Correlation-Id", "langchain4j-it", "User-Agent", "langchain4j-it/1.0");

    static final String CAT_IMAGE_RESOURCE = "/images/cat.jpg";
    static final String DICE_IMAGE_RESOURCE = "/images/dice.jpg";

    static final String CAT_IMAGE_URL = "https://raw.githubusercontent.com/langchain4j/langchain4j/main/"
            + "langchain4j-core/src/test/resources/images/cat.jpg";
    static final String DICE_IMAGE_URL = "https://raw.githubusercontent.com/langchain4j/langchain4j/main/"
            + "langchain4j-core/src/test/resources/images/dice.jpg";

    static final ToolSpecification WEATHER_TOOL = ToolSpecification.builder()
            .name("getWeather")
            .parameters(JsonObjectSchema.builder().addStringProperty("city").build())
            .build();

    private static final String CITY_MUNICH_ARGUMENTS = "{\"city\":\"Munich\"}";

    // The city has no description, so models may qualify it, e.g. {"city":"Munich, Germany"}
    private static final Pattern CITY_MUNICH_ARGUMENTS_PATTERN =
            Pattern.compile("\\{\\s*\"city\"\\s*:\\s*\"Munich[^\"]*\"\\s*\\}");

    static final ResponseFormat RESPONSE_FORMAT = ResponseFormat.builder()
            .type(ResponseFormatType.JSON)
            .jsonSchema(JsonSchema.builder()
                    .name("Answer")
                    .rootElement(JsonObjectSchema.builder()
                            .addStringProperty("city")
                            .required("city")
                            .build())
                    .build())
            .build();

    protected abstract List<M> models();

    protected List<M> modelsSupportingTools() {
        return models();
    }

    protected List<M> modelsSupportingStructuredOutputs() { // TODO distinguish between JSON mode and JSON schema?
        return models();
    }

    protected List<M> modelsSupportingImageInputs() {
        return models();
    }

    protected String catImageUrl() {
        return CAT_IMAGE_URL;
    }

    protected ImageContent catImageContentUrl() {
        return ImageContent.from(catImageUrl());
    }

    protected ImageContent catImageContentBase64() {
        return imageContentFrom(CAT_IMAGE_RESOURCE);
    }

    protected String diceImageUrl() {
        return DICE_IMAGE_URL;
    }

    protected ImageContent diceImageContentUrl() {
        return ImageContent.from(diceImageUrl());
    }

    protected ImageContent diceImageContentBase64() {
        return imageContentFrom(DICE_IMAGE_RESOURCE);
    }

    private static ImageContent imageContentFrom(String resource) {
        try (InputStream inputStream = AbstractBaseChatModelIT.class.getResourceAsStream(resource)) {
            String base64Data = Base64.getEncoder().encodeToString(inputStream.readAllBytes());
            return ImageContent.from(base64Data, "image/jpeg");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    protected abstract ChatResponseAndStreamingMetadata chat(M model, ChatRequest chatRequest);

    // MESSAGES

    @ParameterizedTest
    @MethodSource("models")
    protected void should_respect_user_message(M model) {

        // given
        ChatRequest chatRequest = ChatRequest.builder()
                .messages(UserMessage.from(WHAT_IS_THE_CAPITAL_OF_GERMANY))
                .build();

        // when
        ChatResponseAndStreamingMetadata chatResponseAndStreamingMetadata = chat(model, chatRequest);
        ChatResponse chatResponse = chatResponseAndStreamingMetadata.chatResponse();

        // then
        AiMessage aiMessage = chatResponse.aiMessage();
        assertThat(aiMessage.text()).containsIgnoringCase("Berlin");
        assertThat(aiMessage.toolExecutionRequests()).isEmpty();

        ChatResponseMetadata chatResponseMetadata = chatResponse.metadata();
        if (assertChatResponseMetadataType()) {
            assertThat(chatResponseMetadata).isExactlyInstanceOf(chatResponseMetadataType(model));
        }
        if (assertResponseId()) {
            assertThat(chatResponseMetadata.id()).isNotBlank();
        }
        if (assertResponseModel()) {
            assertThat(chatResponseMetadata.modelName()).isNotBlank();
        }
        if (assertTokenUsage()) {
            assertTokenUsage(chatResponseMetadata, model);
        }
        if (assertFinishReason()) {
            assertThat(chatResponseMetadata.finishReason()).isEqualTo(STOP);
        }

        if (model instanceof StreamingChatModel) {
            StreamingMetadata streamingMetadata = chatResponseAndStreamingMetadata.streamingMetadata();
            assertThat(streamingMetadata.concatenatedPartialResponses()).isEqualTo(aiMessage.text());
            assertThat(streamingMetadata.timesOnPartialResponseWasCalled()).isGreaterThan(0);
            assertThat(streamingMetadata.partialToolCalls()).isEmpty();
            assertThat(streamingMetadata.completeToolCalls()).isEmpty();
            assertThat(streamingMetadata.timesOnCompleteResponseWasCalled()).isEqualTo(1);
            if (assertThreads()) {
                Set<Thread> threads = streamingMetadata.threads();
                assertThat(threads).hasSize(1);
                assertThat(threads.iterator().next()).isNotEqualTo(Thread.currentThread());
            }
        }
    }

    @ParameterizedTest
    @MethodSource("models")
    protected void should_respect_system_message(M model) {

        // given
        ChatRequest chatRequest = ChatRequest.builder()
                // TODO .addSystemMessage, .addUserMessage?
                .messages(
                        SystemMessage.from("Translate messages from user into German"),
                        UserMessage.from("Translate: 'I love you'"))
                .build();

        // when
        ChatResponse chatResponse = chat(model, chatRequest).chatResponse();

        // then
        assertThat(chatResponse.aiMessage().text()).containsIgnoringCase("liebe");
    }

    @ParameterizedTest
    @MethodSource("models")
    protected void should_respect_multiple_messages(M model) {

        // given
        ChatRequest chatRequest = ChatRequest.builder()
                .messages(
                        // the last question can only be answered using the previous answer, without asking about
                        // the conversation itself: Amazon Nova often refuses to repeat what the user said
                        // or what it answered before, citing privacy or a lack of memory
                        UserMessage.from(WHAT_IS_THE_CAPITAL_OF_GERMANY),
                        AiMessage.from("Berlin"),
                        UserMessage.from(
                                "Which river flows through that city? Answer in one sentence that names the city."))
                .build();

        // when
        ChatResponse chatResponse = chat(model, chatRequest).chatResponse();

        // then
        assertThat(chatResponse.aiMessage().text()).containsIgnoringCase("Berlin");
    }

    // CHAT PARAMETERS

    // TODO test integration-specific default params
    // TODO test override of default params
    // TODO test override of default integration-specific params
    // TODO all kinds of combinations

    @ParameterizedTest
    @MethodSource("models")
    @EnabledIf("supportsModelNameParameter")
    protected void should_respect_modelName_in_chat_request(M model) {

        // given
        String modelName = customModelName();
        ensureModelNameIsDifferentFromDefault(modelName, model);
        sleepIfNeeded();

        ChatRequestParameters parameters = ChatRequestParameters.builder()
                .modelName(modelName)
                .build();

        ChatRequest chatRequest = ChatRequest.builder()
                .messages(UserMessage.from(WHAT_IS_THE_CAPITAL_OF_GERMANY))
                .parameters(saveTokens(parameters))
                .build();

        // when
        ChatResponse chatResponse = chat(model, chatRequest).chatResponse();

        // then
        assertThat(chatResponse.metadata().modelName()).isEqualTo(modelName);
    }

    protected void sleepIfNeeded() {}

    protected String customModelName() {
        throw new RuntimeException("Please implement this method in a similar way to OpenAiChatModelIT");
    }

    private void ensureModelNameIsDifferentFromDefault(String modelName, M model) {

        ChatRequest chatRequest = ChatRequest.builder()
                .messages(UserMessage.from(WHAT_IS_THE_CAPITAL_OF_GERMANY))
                .parameters(saveTokens(DefaultChatRequestParameters.EMPTY))
                .build();

        ChatResponse chatResponse = chat(model, chatRequest).chatResponse();

        assertThat(chatResponse.metadata().modelName()).isNotEqualTo(modelName);
    }

    protected ChatRequestParameters saveTokens(ChatRequestParameters parameters) {
        // TODO slight optimization: check model.parameters().modelName() instead?
        if (supportsMaxOutputTokensParameter()) {
            return parameters.overrideWith(ChatRequestParameters.builder().maxOutputTokens(1).build());
        } else {
            return parameters;
        }
    }

    @Test
    @EnabledIf("supportsModelNameParameter")
    protected void should_respect_modelName_in_default_model_parameters() {

        // given
        String modelName = customModelName();
        ChatRequestParameters parameters = ChatRequestParameters.builder()
                .modelName(modelName)
                .build();
        List<M> models = createModelsWith(saveTokens(parameters));

        ChatRequest chatRequest = ChatRequest.builder()
                .messages(UserMessage.from(WHAT_IS_THE_CAPITAL_OF_GERMANY))
                .build();

        for (M model : models) {
            // when
            ChatResponse chatResponse = chat(model, chatRequest).chatResponse();

            // then
            assertThat(chatResponse.metadata().modelName()).isEqualTo(modelName);
        }
    }

    protected List<M> createModelsWith(ChatRequestParameters parameters) {
        return List.of(createModelWith(parameters));
    }

    protected M createModelWith(ChatRequestParameters parameters) {
        throw new RuntimeException("Please implement this method in a similar way to OpenAiChatModelIT");
    }

    @ParameterizedTest
    @MethodSource("models")
    @DisabledIf("supportsModelNameParameter")
    protected void should_fail_if_modelName_is_not_supported(M model) {

        // given
        String modelName = "dummy";
        ChatRequestParameters parameters =
                ChatRequestParameters.builder().modelName(modelName).build();

        ChatRequest chatRequest = ChatRequest.builder()
                .messages(UserMessage.from(WHAT_IS_THE_CAPITAL_OF_GERMANY))
                .parameters(parameters)
                .build();

        // when-then
        assertThatThrownBy(() -> chat(model, chatRequest))
                .isExactlyInstanceOf(UnsupportedFeatureException.class)
                .hasMessageContaining("modelName")
                .hasMessageContaining("not support");

        if (supportsDefaultRequestParameters()) {
            assertThatThrownBy(() -> createModelWith(parameters))
                    .isExactlyInstanceOf(UnsupportedFeatureException.class)
                    .hasMessageContaining("modelName")
                    .hasMessageContaining("not support");
        }
    }

    @ParameterizedTest
    @MethodSource("models")
    @EnabledIf("supportsMaxOutputTokensParameter")
    protected void should_respect_maxOutputTokens_in_chat_request(M model) {

        // given
        int maxOutputTokens = maxOutputTokens();
        ChatRequestParameters parameters = createParameters(maxOutputTokens);
        ChatRequest chatRequest = ChatRequest.builder()
                .messages(UserMessage.from(WHAT_IS_THE_CAPITAL_OF_GERMANY_AND_MATH_QUESTION))
                .parameters(parameters)
                .build();

        // when
        ChatResponseAndStreamingMetadata chatResponseAndStreamingMetadata = chat(model, chatRequest);
        ChatResponse chatResponse = chatResponseAndStreamingMetadata.chatResponse();

        // then
        AiMessage aiMessage = chatResponse.aiMessage();
        assertThat(aiMessage.text()).isNotBlank();
        assertThat(aiMessage.toolExecutionRequests()).isEmpty();

        if (assertTokenUsage()) {
            assertTokenUsage(chatResponse.metadata(), maxOutputTokens, model);
        }

        if (assertFinishReason()) {
            assertThat(chatResponse.metadata().finishReason()).isIn(finishReasonForMaxOutputTokens());
        }

        if (model instanceof StreamingChatModel) {
            StreamingMetadata streamingMetadata = chatResponseAndStreamingMetadata.streamingMetadata();
            assertThat(streamingMetadata.concatenatedPartialResponses()).isEqualTo(aiMessage.text());
            assertThat(streamingMetadata.timesOnPartialResponseWasCalled()).isLessThanOrEqualTo(maxOutputTokens);
            assertThat(streamingMetadata.partialToolCalls()).isEmpty();
            assertThat(streamingMetadata.completeToolCalls()).isEmpty();
            assertThat(streamingMetadata.timesOnCompleteResponseWasCalled()).isEqualTo(1);
            if (assertThreads()) {
                Set<Thread> threads = streamingMetadata.threads();
                assertThat(threads).hasSize(1);
                assertThat(threads.iterator().next()).isNotEqualTo(Thread.currentThread());
            }
        }
    }

    protected int maxOutputTokens() {
        return 5;
    }

    protected ChatRequestParameters createParameters(int maxOutputTokens) {
        return ChatRequestParameters.builder()
                .maxOutputTokens(maxOutputTokens)
                .build();
    }

    protected Set<FinishReason> finishReasonForMaxOutputTokens() {
        return Set.of(LENGTH);
    }

    @Test
    @EnabledIf("supportsMaxOutputTokensParameter")
    protected void should_respect_maxOutputTokens_in_default_model_parameters() {

        // given
        int maxOutputTokens = maxOutputTokens();
        ChatRequestParameters parameters = ChatRequestParameters.builder()
                .maxOutputTokens(maxOutputTokens)
                .build();
        List<M> models = createModelsWith(parameters);

        ChatRequest chatRequest = ChatRequest.builder()
                .messages(UserMessage.from(WHAT_IS_THE_CAPITAL_OF_GERMANY_AND_MATH_QUESTION))
                .build();

        for (M model : models) {
            // when
            ChatResponseAndStreamingMetadata chatResponseAndStreamingMetadata = chat(model, chatRequest);
            ChatResponse chatResponse = chatResponseAndStreamingMetadata.chatResponse();

            // then
            AiMessage aiMessage = chatResponse.aiMessage();
            assertThat(aiMessage.text()).isNotBlank();
            assertThat(aiMessage.toolExecutionRequests()).isEmpty();

            if (assertTokenUsage()) {
                assertTokenUsage(chatResponse.metadata(), maxOutputTokens, model);
            }

            if (assertFinishReason()) {
                assertThat(chatResponse.metadata().finishReason()).isIn(finishReasonForMaxOutputTokens());
            }

            if (model instanceof StreamingChatModel) {
                StreamingMetadata streamingMetadata = chatResponseAndStreamingMetadata.streamingMetadata();
                assertThat(streamingMetadata.concatenatedPartialResponses()).isEqualTo(aiMessage.text());
                assertThat(streamingMetadata.timesOnPartialResponseWasCalled()).isLessThanOrEqualTo(maxOutputTokens);
                assertThat(streamingMetadata.partialToolCalls()).isEmpty();
                assertThat(streamingMetadata.completeToolCalls()).isEmpty();
                assertThat(streamingMetadata.timesOnCompleteResponseWasCalled()).isEqualTo(1);
                if (assertThreads()) {
                    Set<Thread> threads = streamingMetadata.threads();
                    assertThat(threads).hasSize(1);
                    assertThat(threads.iterator().next()).isNotEqualTo(Thread.currentThread());
                }
            }
        }
    }

    @ParameterizedTest
    @MethodSource("models")
    @DisabledIf("supportsMaxOutputTokensParameter")
    protected void should_fail_if_maxOutputTokens_parameter_is_not_supported(M model) {

        // given
        int maxOutputTokens = maxOutputTokens();
        ChatRequestParameters parameters =
                ChatRequestParameters.builder().maxOutputTokens(maxOutputTokens).build();

        ChatRequest chatRequest = ChatRequest.builder()
                .messages(UserMessage.from("Tell me a long story"))
                .parameters(parameters)
                .build();

        // when-then
        assertThatThrownBy(() -> chat(model, chatRequest))
                .isExactlyInstanceOf(UnsupportedFeatureException.class)
                .hasMessageContaining("maxOutputTokens")
                .hasMessageContaining("not support");

        if (supportsDefaultRequestParameters()) {
            assertThatThrownBy(() -> createModelWith(parameters))
                    .isExactlyInstanceOf(UnsupportedFeatureException.class)
                    .hasMessageContaining("maxOutputTokens")
                    .hasMessageContaining("not support");
        }
    }

    @ParameterizedTest
    @MethodSource("models")
    @EnabledIf("supportsStopSequencesParameter")
    protected void should_respect_stopSequences_in_chat_request(M model) {

        // given
        List<String> stopSequences = List.of("World", " World");
        ChatRequestParameters parameters =
                ChatRequestParameters.builder().stopSequences(stopSequences).build();

        ChatRequest chatRequest = ChatRequest.builder()
                .messages(UserMessage.from("Say 'Hello World'"))
                .parameters(parameters)
                .build();

        // when
        ChatResponse chatResponse = chat(model, chatRequest).chatResponse();

        // then
        AiMessage aiMessage = chatResponse.aiMessage();
        assertThat(aiMessage.text()).containsIgnoringCase("Hello");
        assertThat(aiMessage.text()).doesNotContainIgnoringCase("World");
        assertThat(aiMessage.toolExecutionRequests()).isEmpty();

        if (assertTokenUsage()) {
            assertTokenUsage(chatResponse.metadata(), model);
        }

        if (assertFinishReason()) {
            assertThat(chatResponse.metadata().finishReason()).isEqualTo(STOP);
        }
    }

    @Test
    @EnabledIf("supportsStopSequencesParameter")
    protected void should_respect_stopSequences_in_default_model_parameters() {

        // given
        List<String> stopSequences = List.of("World", " World");
        ChatRequestParameters parameters =
                ChatRequestParameters.builder().stopSequences(stopSequences).build();
        List<M> models = createModelsWith(parameters);

        ChatRequest chatRequest = ChatRequest.builder()
                .messages(UserMessage.from("Say 'Hello World'"))
                .parameters(parameters)
                .build();

        for (M model : models) {
            // when
            ChatResponse chatResponse = chat(model, chatRequest).chatResponse();

            // then
            AiMessage aiMessage = chatResponse.aiMessage();
            assertThat(aiMessage.text()).containsIgnoringCase("Hello");
            assertThat(aiMessage.text()).doesNotContainIgnoringCase("World");
            assertThat(aiMessage.toolExecutionRequests()).isEmpty();

            if (assertTokenUsage()) {
                assertTokenUsage(chatResponse.metadata(), model);
            }

            if (assertFinishReason()) {
                assertThat(chatResponse.metadata().finishReason()).isEqualTo(STOP);
            }
        }
    }

    @ParameterizedTest
    @MethodSource("models")
    @DisabledIf("supportsStopSequencesParameter")
    protected void should_fail_if_stopSequences_parameter_is_not_supported(M model) {

        // given
        List<String> stopSequences = List.of("World");
        ChatRequestParameters parameters =
                ChatRequestParameters.builder().stopSequences(stopSequences).build();

        ChatRequest chatRequest = ChatRequest.builder()
                .messages(UserMessage.from("Say 'Hello World'"))
                .parameters(parameters)
                .build();

        // when-then
        assertThatThrownBy(() -> chat(model, chatRequest))
                .isExactlyInstanceOf(UnsupportedFeatureException.class)
                .hasMessageContaining("stopSequences")
                .hasMessageContaining("not support");

        if (supportsDefaultRequestParameters()) {
            assertThatThrownBy(() -> createModelWith(parameters))
                    .isExactlyInstanceOf(UnsupportedFeatureException.class)
                    .hasMessageContaining("stopSequences")
                    .hasMessageContaining("not support");
        }
    }

    @ParameterizedTest
    @MethodSource("models")
    @EnabledIf("supportsMaxOutputTokensParameter")
    protected void should_respect_common_parameters_wrapped_in_integration_specific_class_in_chat_request(M model) {

        // given
        // TODO test more/all common params?
        int maxOutputTokens = maxOutputTokens();
        ChatRequestParameters parameters = createIntegrationSpecificParameters(maxOutputTokens);
        // assertThat(parameters).doesNotHaveSameClassAs(DefaultChatRequestParameters.class); TODO

        ChatRequest chatRequest = ChatRequest.builder()
                .parameters(parameters)
                .messages(UserMessage.from(WHAT_IS_THE_CAPITAL_OF_GERMANY_AND_MATH_QUESTION))
                .build();

        // when
        ChatResponse chatResponse = chat(model, chatRequest).chatResponse();

        // then
        AiMessage aiMessage = chatResponse.aiMessage();
        assertThat(aiMessage.text()).isNotBlank();
        assertThat(aiMessage.toolExecutionRequests()).isEmpty();

        if (assertTokenUsage()) {
            assertTokenUsage(chatResponse.metadata(), maxOutputTokens, model);
        }

        if (assertFinishReason()) {
            assertThat(chatResponse.metadata().finishReason()).isIn(finishReasonForMaxOutputTokens());
        }
    }

    @Test
    @EnabledIf("supportsMaxOutputTokensParameter")
    protected void
    should_respect_common_parameters_wrapped_in_integration_specific_class_in_default_model_parameters() {

        // given
        // TODO test more/all common params?
        int maxOutputTokens = maxOutputTokens();
        ChatRequestParameters parameters = createIntegrationSpecificParameters(maxOutputTokens);
        // assertThat(parameters).doesNotHaveSameClassAs(DefaultChatRequestParameters.class); TODO

        List<M> models = createModelsWith(parameters);

        ChatRequest chatRequest = ChatRequest.builder()
                .parameters(parameters)
                .messages(UserMessage.from(WHAT_IS_THE_CAPITAL_OF_GERMANY_AND_MATH_QUESTION))
                .build();

        for (M model : models) {
            // when
            ChatResponse chatResponse = chat(model, chatRequest).chatResponse();

            // then
            if (assertTokenUsage()) {
                assertTokenUsage(chatResponse.metadata(), maxOutputTokens, model);
            }

            if (assertFinishReason()) {
                assertThat(chatResponse.metadata().finishReason()).isIn(finishReasonForMaxOutputTokens());
            }
        }
    }

    protected ChatRequestParameters createIntegrationSpecificParameters(int maxOutputTokens) {
        throw new RuntimeException("Please implement this method in a similar way to OpenAiChatModelIT");
    }

    // TOOLS

    // TODO test default tools

    @ParameterizedTest
    @MethodSource("modelsSupportingTools")
    @EnabledIf("supportsTools")
    protected void should_execute_a_tool_then_answer(M model) {

        // given
        UserMessage userMessage = UserMessage.from("What is the weather in Munich?");

        ChatRequest chatRequest = ChatRequest.builder()
                .messages(userMessage)
                .parameters(ChatRequestParameters.builder()
                        .toolSpecifications(WEATHER_TOOL)
                        .build())
                .build();

        // when
        ChatResponseAndStreamingMetadata chatResponseAndStreamingMetadata = chat(model, chatRequest);
        ChatResponse chatResponse = chatResponseAndStreamingMetadata.chatResponse();

        // then
        AiMessage aiMessage = chatResponse.aiMessage();
        assertThat(aiMessage.toolExecutionRequests()).hasSize(1);

        ToolExecutionRequest toolExecutionRequest =
                aiMessage.toolExecutionRequests().get(0);
        if (assertToolId(model)) {
            assertThat(toolExecutionRequest.id()).isNotBlank();
        }
        assertThat(toolExecutionRequest.name()).isEqualTo(WEATHER_TOOL.name());
        assertCityIsMunich(toolExecutionRequest.arguments());

        if (assertTokenUsage()) {
            assertTokenUsage(chatResponse.metadata(), model);
        }

        if (assertFinishReason()) {
            assertThat(chatResponse.metadata().finishReason()).isEqualTo(TOOL_EXECUTION);
        }

        if (model instanceof StreamingChatModel) {
            StreamingMetadata metadata = chatResponseAndStreamingMetadata.streamingMetadata();

            assertThat(metadata.concatenatedPartialResponses()).isEqualTo(aiMessage.text());
            if (metadata.timesOnPartialResponseWasCalled() == 0) {
                assertThat(aiMessage.text()).isNull();
            }

            if (supportsPartialToolStreaming((StreamingChatModel) model)) {
                assertThat(metadata.partialToolCalls()).isNotEmpty();

                StringBuilder arguments = new StringBuilder();
                PartialToolCall previousToolCall = null;
                for (PartialToolCall toolCall : metadata.partialToolCalls()) {
                    assertThat(toolCall.index()).isEqualTo(0);
                    assertThat(toolCall.id()).isEqualTo(toolExecutionRequest.id());
                    assertThat(toolCall.name()).isEqualTo(toolExecutionRequest.name());
                    assertThat(toolCall.partialArguments()).isNotBlank();
                    arguments.append(toolCall.partialArguments());
                    if (previousToolCall != null) {
                        assertThat(toolCall.id()).isEqualTo(previousToolCall.id());
                        assertThat(toolCall.name()).isEqualTo(previousToolCall.name());
                    }
                    previousToolCall = toolCall;
                }
                assertThat(arguments).hasToString(toolExecutionRequest.arguments());
            }

            assertThat(metadata.completeToolCalls()).hasSize(1);
            assertThat(metadata.completeToolCalls().get(0).index()).isEqualTo(0);
            assertThat(metadata.completeToolCalls().get(0).toolExecutionRequest())
                    .isEqualTo(toolExecutionRequest);

            if (metadata.mode() == StreamingMode.HANDLER) {
                StreamingChatResponseHandler handler = metadata.handler();
                InOrder inOrder = inOrder(handler);
                verifyToolCallbacks(handler, inOrder, toolExecutionRequest.id(), (StreamingChatModel) model);
                inOrder.verify(handler).onCompleteResponse(chatResponse);
                // onUnmappedRawEvent may be invoked for provider events not mapped to a typed callback
                ignoreInteractions(handler).onUnmappedRawEvent(any());
                inOrder.verifyNoMoreInteractions();
                verifyNoMoreInteractions(handler);
            } else if (metadata.mode() == StreamingMode.PUBLISHER) {
                verifyToolEvents(metadata, toolExecutionRequest.id());
            }

            assertThat(metadata.timesOnCompleteResponseWasCalled()).isEqualTo(1);

            if (assertThreads()) {
                Set<Thread> threads = metadata.threads();
                assertThat(threads).hasSize(1);
                assertThat(threads.iterator().next()).isNotEqualTo(Thread.currentThread());
            }
        }

        // given
        ChatRequest chatRequest2 = ChatRequest.builder()
                .messages(userMessage, aiMessage, ToolExecutionResultMessage.from(toolExecutionRequest, "sunny"))
                .parameters(ChatRequestParameters.builder()
                        .toolSpecifications(WEATHER_TOOL)
                        .build())
                .build();

        // when
        ChatResponseAndStreamingMetadata chatResponseAndStreamingMetadata2 = chat(model, chatRequest2);
        ChatResponse chatResponse2 = chatResponseAndStreamingMetadata2.chatResponse();

        // then
        AiMessage aiMessage2 = chatResponse2.aiMessage();
        assertThat(aiMessage2.toolExecutionRequests()).isEmpty();
        assertThat(aiMessage2.text()).containsIgnoringCase("sun");

        if (assertTokenUsage()) {
            assertTokenUsage(chatResponse2.metadata(), model);
        }

        if (assertFinishReason()) {
            assertThat(chatResponse2.metadata().finishReason()).isEqualTo(STOP);
        }

        if (model instanceof StreamingChatModel) {
            StreamingMetadata streamingMetadata2 = chatResponseAndStreamingMetadata2.streamingMetadata();
            assertThat(streamingMetadata2.concatenatedPartialResponses()).isEqualTo(aiMessage2.text());
            if (assertTimesOnPartialResponseWasCalled()) {
                assertThat(streamingMetadata2.timesOnPartialResponseWasCalled()).isGreaterThan(1);
            }
            assertThat(streamingMetadata2.partialToolCalls()).isEmpty();
            assertThat(streamingMetadata2.completeToolCalls()).isEmpty();
            assertThat(streamingMetadata2.timesOnCompleteResponseWasCalled()).isEqualTo(1);
            if (assertThreads()) {
                Set<Thread> threads = streamingMetadata2.threads();
                assertThat(threads).hasSize(1);
                assertThat(threads.iterator().next()).isNotEqualTo(Thread.currentThread());
            }
        }
    }

    protected void verifyToolCallbacks(
            StreamingChatResponseHandler handler, InOrder io, String id, StreamingChatModel model) {
        verifyToolCallbacks(handler, io, id);
    }

    /**
     * An expected tool call, shared by the two verification styles below ({@link #verifyToolCallbacks}
     * on the handler API and {@link #verifyToolEvents} on the collected publisher metadata).
     * {@code id == null} means "any non-blank id".
     */
    protected record ExpectedToolCall(int index, String id, String name, String arguments) {}

    protected ExpectedToolCall getWeather(String id) {
        return new ExpectedToolCall(0, id, "getWeather", CITY_MUNICH_ARGUMENTS);
    }

    protected ExpectedToolCall getTime(String id) {
        return new ExpectedToolCall(1, id, "getTime", "{\"country\":\"France\"}");
    }

    protected ExpectedToolCall getCurrentTime(String id) {
        return new ExpectedToolCall(0, id, "get_current_time", "{}");
    }

    protected void verifyToolCallbacks(StreamingChatResponseHandler handler, InOrder io, String id) {
        verifyToolCallbacks(handler, io, getWeather(id));
    }

    protected void verifyToolEvents(StreamingMetadata metadata, String id) {
        verifyToolEvents(metadata, getWeather(id));
    }

    /** Verifies the handler received the expected tool calls (handler API, via Mockito {@link InOrder}). */
    protected void verifyToolCallbacks(StreamingChatResponseHandler handler, InOrder io, ExpectedToolCall... expected) {
        for (ExpectedToolCall tool : expected) {
            io.verify(handler, atLeast(1)).onPartialToolCall(argThat(partial -> matches(partial, tool)), any());
            io.verify(handler).onCompleteToolCall(argThat(complete -> matches(complete, tool)));
        }
    }

    /** Verifies the collected streaming metadata contains the expected tool calls (publisher API). */
    protected void verifyToolEvents(StreamingMetadata metadata, ExpectedToolCall... expected) {
        if (supportsPartialToolStreaming(metadata.model())) {
            // Every partial chunk must belong to one of the expected tool calls (no strays)...
            assertThat(metadata.partialToolCalls())
                    .isNotEmpty()
                    .allSatisfy(partial -> assertThat(expected).anyMatch(tool -> matches(partial, tool)));
            // ...and each expected tool call must have at least one partial chunk.
            for (ExpectedToolCall tool : expected) {
                assertThat(metadata.partialToolCalls())
                        .as("no partial tool call matched %s", tool)
                        .anyMatch(partial -> matches(partial, tool));
            }
        } else {
            // Providers that don't stream partial tool calls (e.g. Bedrock) emit only complete tool calls.
            assertThat(metadata.partialToolCalls()).isEmpty();
        }

        assertThat(metadata.completeToolCalls()).hasSize(expected.length);
        for (int i = 0; i < expected.length; i++) {
            CompleteToolCall complete = metadata.completeToolCalls().get(i);
            assertThat(matches(complete, expected[i]))
                    .as("complete tool call #%d: expected %s but was %s", i, expected[i], complete.toolExecutionRequest())
                    .isTrue();
        }
    }

    private static boolean matches(PartialToolCall partial, ExpectedToolCall expected) {
        return partial.index() == expected.index()
                && Objects.equals(partial.id(), expected.id())
                && partial.name().equals(expected.name())
                && isNotNullOrBlank(partial.partialArguments());
    }

    private static boolean matches(CompleteToolCall complete, ExpectedToolCall expected) {
        ToolExecutionRequest request = complete.toolExecutionRequest();
        return complete.index() == expected.index()
                && Objects.equals(request.id(), expected.id())
                && request.name().equals(expected.name())
                && argumentsMatch(request.arguments(), expected.arguments());
    }

    private static boolean argumentsMatch(String actual, String expected) {
        if (expected.equals(CITY_MUNICH_ARGUMENTS)) {
            return isCityMunich(actual);
        }
        return actual.replace(" ", "").equals(expected);
    }

    private static void assertCityIsMunich(String arguments) {
        assertThat(arguments).matches(CITY_MUNICH_ARGUMENTS_PATTERN);
    }

    private static boolean isCityMunich(String arguments) {
        return CITY_MUNICH_ARGUMENTS_PATTERN.matcher(arguments).matches();
    }

    @ParameterizedTest
    @MethodSource("modelsSupportingTools")
    @EnabledIf("supportsTools")
    protected void should_execute_a_tool_without_arguments_then_answer(M model) {

        // given
        UserMessage userMessage = UserMessage.from("What is the time now? Use the get_current_time tool.");

        ToolSpecification timeTool =
                ToolSpecification.builder().name("get_current_time").build();

        ChatRequest chatRequest = ChatRequest.builder()
                .messages(userMessage)
                .parameters(ChatRequestParameters.builder()
                        .toolSpecifications(timeTool)
                        .build())
                .build();

        // when
        ChatResponseAndStreamingMetadata chatResponseAndStreamingMetadata = chat(model, chatRequest);
        ChatResponse chatResponse = chatResponseAndStreamingMetadata.chatResponse();

        // then
        AiMessage aiMessage = chatResponse.aiMessage();
        assertThat(aiMessage.toolExecutionRequests()).hasSize(1);

        ToolExecutionRequest toolExecutionRequest =
                aiMessage.toolExecutionRequests().get(0);
        if (assertToolId(model)) {
            assertThat(toolExecutionRequest.id()).isNotBlank();
        }
        assertThat(toolExecutionRequest.name()).isEqualTo(timeTool.name());
        assertThat(toolExecutionRequest.arguments()).isEqualToIgnoringWhitespace("{}");

        if (assertTokenUsage()) {
            assertTokenUsage(chatResponse.metadata(), model);
        }

        if (assertFinishReason()) {
            assertThat(chatResponse.metadata().finishReason()).isEqualTo(TOOL_EXECUTION);
        }

        if (model instanceof StreamingChatModel) {
            StreamingMetadata metadata = chatResponseAndStreamingMetadata.streamingMetadata();

            assertThat(metadata.concatenatedPartialResponses()).isEqualTo(aiMessage.text());
            if (metadata.timesOnPartialResponseWasCalled() == 0) {
                assertThat(aiMessage.text()).isNull();
            }

            if (supportsPartialToolStreaming((StreamingChatModel) model)) {
                assertThat(metadata.partialToolCalls()).hasSize(1);

                PartialToolCall partialRequest = metadata.partialToolCalls().get(0);
                assertThat(partialRequest.index()).isEqualTo(0);
                assertThat(partialRequest.id()).isEqualTo(toolExecutionRequest.id());
                assertThat(partialRequest.name()).isEqualTo(toolExecutionRequest.name());
                assertThat(partialRequest.partialArguments()).isEqualTo(toolExecutionRequest.arguments());
            }

            assertThat(metadata.completeToolCalls()).hasSize(1);
            assertThat(metadata.completeToolCalls().get(0).index()).isEqualTo(0);
            assertThat(metadata.completeToolCalls().get(0).toolExecutionRequest())
                    .isEqualTo(toolExecutionRequest);

            if (metadata.mode() == StreamingMode.HANDLER) {
                StreamingChatResponseHandler handler = metadata.handler();
                InOrder inOrder = inOrder(handler);
                verifyToolCallbacks(handler, inOrder, (StreamingChatModel) model);
                inOrder.verify(handler).onCompleteResponse(chatResponse);
                // onUnmappedRawEvent may be invoked for provider events not mapped to a typed callback
                ignoreInteractions(handler).onUnmappedRawEvent(any());
                inOrder.verifyNoMoreInteractions();
                verifyNoMoreInteractions(handler);
            } else if (metadata.mode() == StreamingMode.PUBLISHER) {
                verifyToolEvents(metadata, getCurrentTime(toolExecutionRequest.id()));
            }

            assertThat(metadata.timesOnCompleteResponseWasCalled()).isEqualTo(1);

            if (assertThreads()) {
                Set<Thread> threads = metadata.threads();
                assertThat(threads).hasSize(1);
                assertThat(threads.iterator().next()).isNotEqualTo(Thread.currentThread());
            }
        }

        // given
        ChatRequest chatRequest2 = ChatRequest.builder()
                .messages(userMessage, aiMessage, ToolExecutionResultMessage.from(toolExecutionRequest, "10:14"))
                .parameters(ChatRequestParameters.builder()
                        .toolSpecifications(timeTool)
                        .build())
                .build();

        // when
        ChatResponseAndStreamingMetadata chatResponseAndStreamingMetadata2 = chat(model, chatRequest2);
        ChatResponse chatResponse2 = chatResponseAndStreamingMetadata2.chatResponse();

        // then
        AiMessage aiMessage2 = chatResponse2.aiMessage();
        assertThat(aiMessage2.text()).contains("10", "14");
        assertThat(aiMessage2.toolExecutionRequests()).isEmpty();

        if (assertTokenUsage()) {
            assertTokenUsage(chatResponse2.metadata(), model);
        }

        if (assertFinishReason()) {
            assertThat(chatResponse2.metadata().finishReason()).isEqualTo(STOP);
        }

        if (model instanceof StreamingChatModel) {
            StreamingMetadata streamingMetadata2 = chatResponseAndStreamingMetadata2.streamingMetadata();
            assertThat(streamingMetadata2.concatenatedPartialResponses()).isEqualTo(aiMessage2.text());
            if (assertTimesOnPartialResponseWasCalled()) {
                assertThat(streamingMetadata2.timesOnPartialResponseWasCalled()).isGreaterThan(1);
            }
            assertThat(streamingMetadata2.partialToolCalls()).isEmpty();
            assertThat(streamingMetadata2.completeToolCalls()).isEmpty();
            assertThat(streamingMetadata2.timesOnCompleteResponseWasCalled()).isEqualTo(1);
            if (assertThreads()) {
                Set<Thread> threads = streamingMetadata2.threads();
                assertThat(threads).hasSize(1);
                assertThat(threads.iterator().next()).isNotEqualTo(Thread.currentThread());
            }
        }
    }

    protected void verifyToolCallbacks(StreamingChatResponseHandler handler, InOrder io, StreamingChatModel model) {
        // Some providers can talk before calling a tool. "atLeast(0)" is meant to ignore it.
        io.verify(handler, atLeast(0)).onPartialResponse(any());
        io.verify(handler, atLeast(0)).onPartialResponse(any(), any());

        if (supportsPartialToolStreaming(model)) {
            io.verify(handler).onPartialToolCall(any(), any());
        }
        io.verify(handler).onCompleteToolCall(any());
    }

    @ParameterizedTest
    @MethodSource("modelsSupportingTools")
    @EnabledIf("supportsTools")
    protected void should_execute_multiple_tools_in_parallel_then_answer(M model) {

        // given
        UserMessage userMessage = UserMessage.from(
                "What is the weather in Munich and time in France? " + "Call tools simultaneously (in parallel)");

        ToolSpecification timeTool = ToolSpecification.builder()
                .name("getTime")
                .parameters(
                        JsonObjectSchema.builder().addStringProperty("country").build())
                .build();

        ChatRequest chatRequest = ChatRequest.builder()
                .messages(userMessage)
                .parameters(ChatRequestParameters.builder()
                        .toolSpecifications(WEATHER_TOOL, timeTool)
                        .build())
                .build();

        // when
        ChatResponseAndStreamingMetadata chatResponseAndStreamingMetadata = chat(model, chatRequest);
        ChatResponse chatResponse = chatResponseAndStreamingMetadata.chatResponse();

        // then
        AiMessage aiMessage = chatResponse.aiMessage();
        List<ToolExecutionRequest> toolExecutionRequests = aiMessage.toolExecutionRequests();
        assertThat(toolExecutionRequests).hasSize(2);

        if (assertToolId(model)) {
            assertThat(toolExecutionRequests.get(0).id()).isNotBlank();
        }
        assertThat(toolExecutionRequests.get(0).name()).isEqualTo(WEATHER_TOOL.name());
        assertCityIsMunich(toolExecutionRequests.get(0).arguments());

        if (assertToolId(model)) {
            assertThat(toolExecutionRequests.get(1).id())
                    .isNotBlank()
                    .isNotEqualTo(toolExecutionRequests.get(0).id());
        }
        assertThat(toolExecutionRequests.get(1).name()).isEqualTo(timeTool.name());
        assertThat(toolExecutionRequests.get(1).arguments()).isEqualToIgnoringWhitespace("{\"country\":\"France\"}");

        if (assertTokenUsage()) {
            assertTokenUsage(chatResponse.metadata(), model);
        }

        if (assertFinishReason()) {
            assertThat(chatResponse.metadata().finishReason()).isEqualTo(TOOL_EXECUTION);
        }

        if (model instanceof StreamingChatModel) {
            StreamingMetadata metadata = chatResponseAndStreamingMetadata.streamingMetadata();

            assertThat(metadata.concatenatedPartialResponses()).isEqualTo(aiMessage.text());
            if (metadata.timesOnPartialResponseWasCalled() == 0) {
                assertThat(aiMessage.text()).isNull();
            }

            if (supportsPartialToolStreaming((StreamingChatModel) model)) {
                assertThat(metadata.partialToolCalls()).hasSizeGreaterThanOrEqualTo(2);

                assertThat(metadata.partialToolCalls().get(0).index()).isEqualTo(0);
                assertThat(metadata.partialToolCalls()
                        .get(metadata.partialToolCalls().size() - 1)
                        .index())
                        .isEqualTo(1);

                List<List<PartialToolCall>> partialToolCallPartitions = partitionByIndex(metadata.partialToolCalls());
                assertThat(partialToolCallPartitions).hasSize(2);

                for (int i = 0; i < partialToolCallPartitions.size(); i++) {
                    List<PartialToolCall> partialToolCallPartition = partialToolCallPartitions.get(i);
                    StringBuilder arguments = new StringBuilder();
                    PartialToolCall previousToolCall = null;
                    for (PartialToolCall toolCall : partialToolCallPartition) {
                        assertThat(toolCall.id())
                                .isEqualTo(toolExecutionRequests.get(i).id());
                        assertThat(toolCall.name())
                                .isEqualTo(toolExecutionRequests.get(i).name());
                        assertThat(toolCall.partialArguments()).isNotBlank();
                        arguments.append(toolCall.partialArguments());
                        if (previousToolCall != null) {
                            assertThat(toolCall.id()).isEqualTo(previousToolCall.id());
                            assertThat(toolCall.name()).isEqualTo(previousToolCall.name());
                        }
                        previousToolCall = toolCall;
                    }
                    assertThat(arguments)
                            .hasToString(toolExecutionRequests.get(i).arguments());
                }
            }

            assertThat(metadata.completeToolCalls()).hasSize(2);
            assertThat(metadata.completeToolCalls().get(0).index()).isEqualTo(0);
            assertThat(metadata.completeToolCalls().get(0).toolExecutionRequest())
                    .isEqualTo(toolExecutionRequests.get(0));
            assertThat(metadata.completeToolCalls().get(1).index()).isEqualTo(1);
            assertThat(metadata.completeToolCalls().get(1).toolExecutionRequest())
                    .isEqualTo(toolExecutionRequests.get(1));

            if (metadata.mode() == StreamingMode.HANDLER) {
                StreamingChatResponseHandler handler = metadata.handler();
                InOrder inOrder = inOrder(handler);
                verifyToolCallbacks(
                        handler,
                        inOrder,
                        toolExecutionRequests.get(0).id(),
                        toolExecutionRequests.get(1).id(),
                        (StreamingChatModel) model);
                inOrder.verify(handler).onCompleteResponse(chatResponse);
                // onUnmappedRawEvent may be invoked for provider events not mapped to a typed callback
                ignoreInteractions(handler).onUnmappedRawEvent(any());
                inOrder.verifyNoMoreInteractions();
                verifyNoMoreInteractions(handler);
            } else if (metadata.mode() == StreamingMode.PUBLISHER) {
                verifyToolEvents(
                        metadata,
                        toolExecutionRequests.get(0).id(),
                        toolExecutionRequests.get(1).id());
            }

            assertThat(metadata.timesOnCompleteResponseWasCalled()).isEqualTo(1);

            if (assertThreads()) {
                Set<Thread> threads = metadata.threads();
                assertThat(threads).hasSize(1);
                assertThat(threads.iterator().next()).isNotEqualTo(Thread.currentThread());
            }
        }

        sleepIfNeeded();

        // given
        ChatRequest chatRequest2 = ChatRequest.builder()
                .messages(
                        userMessage,
                        aiMessage,
                        ToolExecutionResultMessage.from(toolExecutionRequests.get(0), "sunny"),
                        ToolExecutionResultMessage.from(toolExecutionRequests.get(1), "14:35"))
                .parameters(ChatRequestParameters.builder()
                        .toolSpecifications(WEATHER_TOOL, timeTool)
                        .build())
                .build();

        // when
        ChatResponseAndStreamingMetadata chatResponseAndStreamingMetadata2 = chat(model, chatRequest2);
        ChatResponse chatResponse2 = chatResponseAndStreamingMetadata2.chatResponse();

        // then
        AiMessage aiMessage2 = chatResponse2.aiMessage();
        assertThat(aiMessage2.toolExecutionRequests()).isEmpty();
        assertThat(aiMessage2.text()).containsIgnoringCase("sun").contains("14", "35");

        if (assertTokenUsage()) {
            assertTokenUsage(chatResponse2.metadata(), model);
        }

        if (assertFinishReason()) {
            assertThat(chatResponse2.metadata().finishReason()).isEqualTo(STOP);
        }

        if (model instanceof StreamingChatModel) {
            StreamingMetadata streamingMetadata2 = chatResponseAndStreamingMetadata2.streamingMetadata();
            assertThat(streamingMetadata2.concatenatedPartialResponses()).isEqualTo(aiMessage2.text());
            if (assertTimesOnPartialResponseWasCalled()) {
                assertThat(streamingMetadata2.timesOnPartialResponseWasCalled()).isGreaterThan(1);
            }
            assertThat(streamingMetadata2.partialToolCalls()).isEmpty();
            assertThat(streamingMetadata2.completeToolCalls()).isEmpty();
            assertThat(streamingMetadata2.timesOnCompleteResponseWasCalled()).isEqualTo(1);
            if (assertThreads()) {
                Set<Thread> threads = streamingMetadata2.threads();
                assertThat(threads).hasSize(1);
                assertThat(threads.iterator().next()).isNotEqualTo(Thread.currentThread());
            }
        }
    }

    protected void verifyToolCallbacks(
            StreamingChatResponseHandler handler, InOrder io, String id1, String id2, StreamingChatModel model) {
        verifyToolCallbacks(handler, io, id1, id2);
    }

    protected void verifyToolEvents(StreamingMetadata metadata, String id1, String id2) {
        verifyToolEvents(metadata, getWeather(id1), getTime(id2));
    }

    protected void verifyToolCallbacks(StreamingChatResponseHandler handler, InOrder io, String id1, String id2) {
        verifyToolCallbacks(handler, io, getWeather(id1), getTime(id2));
    }

    protected static PartialToolCall partial(int index, String id, String name, String args) {
        return PartialToolCall.builder()
                .index(index)
                .id(id)
                .name(name)
                .partialArguments(args)
                .build();
    }

    protected static CompleteToolCall complete(int index, String id, String name, String args) {
        ToolExecutionRequest toolExecutionRequest =
                ToolExecutionRequest.builder().id(id).name(name).arguments(args).build();
        return new CompleteToolCall(index, toolExecutionRequest);
    }

    private static List<List<PartialToolCall>> partitionByIndex(List<PartialToolCall> partialToolCalls) {
        List<List<PartialToolCall>> result = new ArrayList<>();
        List<PartialToolCall> currentPartition = new ArrayList<>();
        int currentIndex = -1;

        for (PartialToolCall partialToolCall : partialToolCalls) {
            if (currentIndex == -1 || partialToolCall.index() != currentIndex) {
                if (!currentPartition.isEmpty()) {
                    result.add(currentPartition);
                    currentPartition = new ArrayList<>();
                }
                currentIndex = partialToolCall.index();
            }
            currentPartition.add(partialToolCall);
        }

        if (!currentPartition.isEmpty()) {
            result.add(currentPartition);
        }

        return result;
    }

    @ParameterizedTest
    @MethodSource("models")
    @DisabledIf("supportsTools")
    protected void should_fail_if_tools_are_not_supported(M model) {

        // given
        ChatRequest chatRequest = ChatRequest.builder()
                .messages(UserMessage.from("What is the weather in Munich?"))
                .parameters(ChatRequestParameters.builder()
                        .toolSpecifications(WEATHER_TOOL)
                        .build())
                .build();

        // when-then
        AbstractThrowableAssert<?, ?> throwableAssert = assertThatThrownBy(() -> chat(model, chatRequest));
        if (assertExceptionType()) {
            throwableAssert
                    .isExactlyInstanceOf(UnsupportedFeatureException.class)
                    .hasMessageContaining("tool")
                    .hasMessageContaining("not support");
        }
    }

    @ParameterizedTest
    @MethodSource("modelsSupportingTools")
    @EnabledIf("supportsToolChoiceRequiredWithMultipleTools")
    protected void should_force_LLM_to_execute_any_tool(M model) {

        // given
        ToolSpecification calculatorTool = ToolSpecification.builder()
                .name("add_two_numbers")
                .parameters(JsonObjectSchema.builder()
                        .addIntegerProperty("a")
                        .addIntegerProperty("b")
                        .build())
                .build();

        ChatRequest chatRequest = ChatRequest.builder()
                .messages(UserMessage.from("I live in Munich"))
                .parameters(ChatRequestParameters.builder()
                        .toolSpecifications(WEATHER_TOOL, calculatorTool)
                        .toolChoice(REQUIRED) // this will FORCE the LLM to execute one or multiple tool(s)
                        .build())
                .build();

        // when
        ChatResponse chatResponse = chat(model, chatRequest).chatResponse();

        // then
        AiMessage aiMessage = chatResponse.aiMessage();
        assertThat(aiMessage.toolExecutionRequests()).hasSize(1);

        ToolExecutionRequest toolExecutionRequest =
                aiMessage.toolExecutionRequests().get(0);
        assertThat(toolExecutionRequest.name()).isEqualTo(WEATHER_TOOL.name());
        assertCityIsMunich(toolExecutionRequest.arguments());

        if (assertTokenUsage()) {
            assertTokenUsage(chatResponse.metadata(), model);
        }

        if (assertFinishReason()) {
            assertThat(chatResponse.metadata().finishReason()).isEqualTo(TOOL_EXECUTION);
        }
    }

    @ParameterizedTest
    @MethodSource("modelsSupportingTools")
    @EnabledIf("supportsToolChoiceRequiredWithSingleTool")
    protected void should_force_LLM_to_execute_specific_tool(M model) {

        // given
        ChatRequest chatRequest = ChatRequest.builder()
                .messages(UserMessage.from("I live in Munich"))
                .parameters(ChatRequestParameters.builder()
                        .toolSpecifications(WEATHER_TOOL)
                        .toolChoice(REQUIRED) // this will FORCE the LLM to execute weatherTool
                        .build())
                .build();

        // when
        ChatResponse chatResponse = chat(model, chatRequest).chatResponse();

        // then
        AiMessage aiMessage = chatResponse.aiMessage();
        assertThat(aiMessage.toolExecutionRequests()).hasSize(1);

        ToolExecutionRequest toolExecutionRequest =
                aiMessage.toolExecutionRequests().get(0);
        assertThat(toolExecutionRequest.name()).isEqualTo(WEATHER_TOOL.name());
        assertCityIsMunich(toolExecutionRequest.arguments());

        if (assertTokenUsage()) {
            assertTokenUsage(chatResponse.metadata(), model);
        }

        if (assertFinishReason()) {
            assertThat(chatResponse.metadata().finishReason()).isEqualTo(TOOL_EXECUTION);
        }
    }

    @ParameterizedTest
    @MethodSource("modelsSupportingTools")
    @DisabledIf("supportsToolChoiceRequired")
    protected void should_fail_if_tool_choice_REQUIRED_is_not_supported(M model) {

        // given
        ToolChoice toolChoice = REQUIRED;
        ChatRequest chatRequest = ChatRequest.builder()
                .messages(UserMessage.from("I live in Munich"))
                .parameters(ChatRequestParameters.builder()
                        .toolSpecifications(WEATHER_TOOL)
                        .toolChoice(toolChoice)
                        .build())
                .build();

        // when-then
        AbstractThrowableAssert<?, ?> throwableAssert = assertThatThrownBy(() -> chat(model, chatRequest));
        if (assertExceptionType()) {
            throwableAssert
                    .isExactlyInstanceOf(UnsupportedFeatureException.class)
                    .hasMessageContaining("ToolChoice.REQUIRED")
                    .hasMessageContaining("not support");
        }
    }

    // RESPONSE FORMAT

    // TODO test default response format

    @ParameterizedTest
    @MethodSource("modelsSupportingStructuredOutputs")
    @EnabledIf("supportsJsonResponseFormat")
    protected void should_respect_JSON_response_format(M model) {

        // given
        ResponseFormat responseFormat = ResponseFormat.JSON;

        ChatRequest chatRequest = ChatRequest.builder()
                .messages(UserMessage.from("What is the capital of Germany? "
                        + "Answer with a JSON object containing a single 'city' field"))
                .parameters(ChatRequestParameters.builder()
                        .responseFormat(responseFormat)
                        .build())
                .build();

        // when
        ChatResponse chatResponse = chat(model, chatRequest).chatResponse();

        // then
        AiMessage aiMessage = chatResponse.aiMessage();
        assertThat(aiMessage.text()).isEqualToIgnoringWhitespace("{\"city\": \"Berlin\"}");
        assertThat(aiMessage.toolExecutionRequests()).isEmpty();

        if (assertTokenUsage()) {
            assertTokenUsage(chatResponse.metadata(), model);
        }

        if (assertFinishReason()) {
            assertThat(chatResponse.metadata().finishReason()).isEqualTo(STOP);
        }
    }

    @ParameterizedTest
    @MethodSource("models")
    @DisabledIf("supportsJsonResponseFormat")
    protected void should_fail_if_JSON_response_format_is_not_supported(M model) {

        // given
        ResponseFormat responseFormat = ResponseFormat.JSON;

        ChatRequest chatRequest = ChatRequest.builder()
                .messages(UserMessage.from("What is the capital of Germany? "
                        + "Answer with a JSON object containing a single 'city' field"))
                .parameters(ChatRequestParameters.builder()
                        .responseFormat(responseFormat)
                        .build())
                .build();

        // when-then
        AbstractThrowableAssert<?, ?> throwableAssert = assertThatThrownBy(() -> chat(model, chatRequest));
        if (assertExceptionType()) {
            throwableAssert
                    .isExactlyInstanceOf(UnsupportedFeatureException.class)
                    .hasMessageContaining("JSON response format")
                    .hasMessageContaining("not support");
        }
    }

    @ParameterizedTest
    @MethodSource("modelsSupportingStructuredOutputs")
    @EnabledIf("supportsJsonResponseFormatWithSchema")
    protected void should_respect_JSON_response_format_with_schema(M model) {

        // given
        ChatRequest chatRequest = ChatRequest.builder()
                .messages(UserMessage.from(WHAT_IS_THE_CAPITAL_OF_GERMANY))
                .parameters(ChatRequestParameters.builder()
                        .responseFormat(RESPONSE_FORMAT)
                        .build())
                .build();

        // when
        ChatResponse chatResponse = chat(model, chatRequest).chatResponse();

        // then
        AiMessage aiMessage = chatResponse.aiMessage();
        assertThat(aiMessage.text()).isEqualToIgnoringWhitespace("{\"city\": \"Berlin\"}");
        assertThat(aiMessage.toolExecutionRequests()).isEmpty();

        if (assertTokenUsage()) {
            assertTokenUsage(chatResponse.metadata(), model);
        }

        if (assertFinishReason()) {
            assertThat(chatResponse.metadata().finishReason()).isEqualTo(STOP);
        }
    }

    @ParameterizedTest
    @MethodSource("models")
    @EnabledIf("supportsJsonResponseFormatWithRawSchema")
    protected void should_respect_JsonRawSchema_responseFormat(M model) {
        var rawSchema =
                """
            {
                "$schema": "http://json-schema.org/draft-07/schema#",
                "type": "object",
                "properties": {
                    "city": {
                        "type": "string"
                    }
                },
                "required": ["city"],
                "additionalProperties": false
            }""";

        ResponseFormat schemaFormat = ResponseFormat.builder()
                .type(ResponseFormatType.JSON)
                .jsonSchema(JsonSchema.builder()
                        .name("Answer")
                        .rootElement(JsonRawSchema.from(rawSchema))
                        .build())
                .build();

        // given
        ChatRequest chatRequest = ChatRequest.builder()
                .messages(UserMessage.from(WHAT_IS_THE_CAPITAL_OF_GERMANY))
                .parameters(ChatRequestParameters.builder()
                        .responseFormat(schemaFormat)
                        .build())
                .build();

        // when
        ChatResponse chatResponse = chat(model, chatRequest).chatResponse();

        // then
        AiMessage aiMessage = chatResponse.aiMessage();
        assertThat(aiMessage.text()).isEqualToIgnoringWhitespace("{\"city\": \"Berlin\"}");
        assertThat(aiMessage.toolExecutionRequests()).isEmpty();

        if (assertTokenUsage()) {
            assertTokenUsage(chatResponse.metadata(), model);
        }

        if (assertFinishReason()) {
            assertThat(chatResponse.metadata().finishReason()).isEqualTo(STOP);
        }
    }

    @ParameterizedTest
    @MethodSource("models")
    @DisabledIf("supportsJsonResponseFormatWithSchema")
    protected void should_fail_if_JSON_response_format_with_schema_is_not_supported(M model) {

        // given
        ChatRequest chatRequest = ChatRequest.builder()
                .messages(UserMessage.from(WHAT_IS_THE_CAPITAL_OF_GERMANY))
                .parameters(ChatRequestParameters.builder()
                        .responseFormat(RESPONSE_FORMAT)
                        .build())
                .build();

        // when-then
        AbstractThrowableAssert<?, ?> throwableAssert = assertThatThrownBy(() -> chat(model, chatRequest));
        if (assertExceptionType()) {
            throwableAssert
                    .isExactlyInstanceOf(UnsupportedFeatureException.class)
                    .hasMessageContaining("JSON response format")
                    .hasMessageContaining("not support");
        }
    }

    // TOOLS + RESPONSE FORMAT

    @ParameterizedTest
    @MethodSource("modelsSupportingTools")
    @EnabledIf("supportsToolsAndJsonResponseFormatWithSchema")
    protected void should_execute_a_tool_then_answer_respecting_JSON_response_format_with_schema(M model) {

        // given
        UserMessage userMessage = UserMessage.from("What is the weather in Munich?");

        ResponseFormat responseFormat = ResponseFormat.builder()
                .type(ResponseFormatType.JSON)
                .jsonSchema(JsonSchema.builder()
                        .name("weather")
                        .rootElement(JsonObjectSchema.builder()
                                .addEnumProperty("weather", List.of("sunny", "rainy"))
                                .build())
                        .build())
                .build();

        ChatRequest chatRequest = ChatRequest.builder()
                .messages(userMessage)
                .parameters(ChatRequestParameters.builder()
                        .toolSpecifications(WEATHER_TOOL)
                        .responseFormat(responseFormat)
                        .build())
                .build();

        // when
        ChatResponseAndStreamingMetadata chatResponseAndStreamingMetadata = chat(model, chatRequest);
        ChatResponse chatResponse = chatResponseAndStreamingMetadata.chatResponse();

        // then
        AiMessage aiMessage = chatResponse.aiMessage();
        assertThat(aiMessage.toolExecutionRequests()).hasSize(1);

        ToolExecutionRequest toolExecutionRequest =
                aiMessage.toolExecutionRequests().get(0);
        assertThat(toolExecutionRequest.name()).isEqualTo(WEATHER_TOOL.name());
        assertCityIsMunich(toolExecutionRequest.arguments());

        if (assertTokenUsage()) {
            assertTokenUsage(chatResponse.metadata(), model);
        }

        if (assertFinishReason()) {
            assertThat(chatResponse.metadata().finishReason()).isEqualTo(TOOL_EXECUTION);
        }

        if (model instanceof StreamingChatModel) {
            StreamingMetadata streamingMetadata = chatResponseAndStreamingMetadata.streamingMetadata();
            assertThat(streamingMetadata.concatenatedPartialResponses()).isEqualTo(aiMessage.text());
            if (streamingMetadata.timesOnPartialResponseWasCalled() == 0) {
                assertThat(aiMessage.text()).isNull();
            }
            assertThat(streamingMetadata.timesOnCompleteResponseWasCalled()).isEqualTo(1);
            if (assertThreads()) {
                Set<Thread> threads = streamingMetadata.threads();
                assertThat(threads).hasSize(1);
                assertThat(threads.iterator().next()).isNotEqualTo(Thread.currentThread());
            }
        }

        // given
        ChatRequest chatRequest2 = ChatRequest.builder()
                .messages(userMessage, aiMessage, ToolExecutionResultMessage.from(toolExecutionRequest, "sunny"))
                .parameters(ChatRequestParameters.builder()
                        .toolSpecifications(WEATHER_TOOL)
                        .responseFormat(responseFormat)
                        .build())
                .build();

        // when
        ChatResponseAndStreamingMetadata chatResponseAndStreamingMetadata2 = chat(model, chatRequest2);
        ChatResponse chatResponse2 = chatResponseAndStreamingMetadata2.chatResponse();

        // then
        AiMessage aiMessage2 = chatResponse2.aiMessage();
        assertThat(aiMessage2.text()).isEqualToIgnoringWhitespace("{\"weather\":\"sunny\"}");
        assertThat(aiMessage2.toolExecutionRequests()).isEmpty();

        if (assertTokenUsage()) {
            assertTokenUsage(chatResponse2.metadata(), model);
        }

        if (assertFinishReason()) {
            assertThat(chatResponse2.metadata().finishReason()).isEqualTo(STOP);
        }

        if (model instanceof StreamingChatModel) {
            StreamingMetadata streamingMetadata2 = chatResponseAndStreamingMetadata2.streamingMetadata();
            assertThat(streamingMetadata2.concatenatedPartialResponses()).isEqualTo(aiMessage2.text());
            assertThat(streamingMetadata2.timesOnPartialResponseWasCalled()).isGreaterThan(1);
            assertThat(streamingMetadata2.timesOnCompleteResponseWasCalled()).isEqualTo(1);
            if (assertThreads()) {
                Set<Thread> threads = streamingMetadata2.threads();
                assertThat(threads).hasSize(1);
                assertThat(threads.iterator().next()).isNotEqualTo(Thread.currentThread());
            }
        }
    }

    // MULTI MODALITY: IMAGES: BASE64

    @ParameterizedTest
    @MethodSource("modelsSupportingImageInputs")
    @EnabledIf("supportsSingleImageInputAsBase64EncodedString")
    protected void should_accept_single_image_as_base64_encoded_string(M model) {

        // given
        UserMessage userMessage =
                UserMessage.from(TextContent.from("What do you see?"), catImageContentBase64());
        ChatRequest chatRequest = ChatRequest.builder().messages(userMessage).build();

        // when
        ChatResponse chatResponse = chat(model, chatRequest).chatResponse();

        // then
        AiMessage aiMessage = chatResponse.aiMessage();
        assertThat(aiMessage.text().toLowerCase()).containsAnyOf("cat", "kitten", "lynx", "feline", "animal");
        assertThat(aiMessage.toolExecutionRequests()).isEmpty();

        if (assertTokenUsage()) {
            assertTokenUsage(chatResponse.metadata(), model);
        }

        if (assertFinishReason()) {
            assertThat(chatResponse.metadata().finishReason()).isEqualTo(STOP);
        }
    }

    @ParameterizedTest
    @MethodSource("modelsSupportingImageInputs")
    @EnabledIf("supportsMultipleImageInputsAsBase64EncodedStrings")
    protected void should_accept_multiple_images_as_base64_encoded_strings(M model) {

        // given
        UserMessage userMessage = UserMessage.from(
                TextContent.from("What do you see on these images? Describe both images in english."),
                catImageContentBase64(),
                diceImageContentBase64()
        );

        ChatRequest chatRequest = ChatRequest.builder().messages(userMessage).build();

        // when
        ChatResponse chatResponse = chat(model, chatRequest).chatResponse();

        // then
        AiMessage aiMessage = chatResponse.aiMessage();
        assertThat(aiMessage.text().toLowerCase())
                .containsAnyOf("cat", "kitten", "lynx", "feline", "animal")
                .contains("dice");
        assertThat(aiMessage.toolExecutionRequests()).isEmpty();

        if (assertTokenUsage()) {
            assertTokenUsage(chatResponse.metadata(), model);
        }

        if (assertFinishReason()) {
            assertThat(chatResponse.metadata().finishReason()).isEqualTo(STOP);
        }
    }

    @ParameterizedTest
    @MethodSource("modelsSupportingImageInputs")
    @DisabledIf("supportsSingleImageInputAsBase64EncodedString")
    protected void should_fail_if_images_as_base64_encoded_strings_are_not_supported(M model) {

        // given
        UserMessage userMessage =
                UserMessage.from(TextContent.from("What do you see?"), catImageContentBase64());
        ChatRequest chatRequest = ChatRequest.builder().messages(userMessage).build();

        // when-then
        AbstractThrowableAssert<?, ?> throwableAssert = assertThatThrownBy(() -> chat(model, chatRequest));
        if (assertExceptionType()) {
            throwableAssert
                    .isExactlyInstanceOf(UnsupportedFeatureException.class)
                    .hasMessageContaining("image")
                    .hasMessageContaining("not support");
        }
    }

    // MULTI MODALITY: IMAGES: PUBLIC URL

    @ParameterizedTest
    @MethodSource("modelsSupportingImageInputs")
    @EnabledIf("supportsSingleImageInputAsPublicURL")
    protected void should_accept_single_image_as_public_URL(M model) {

        // given
        UserMessage userMessage =
                UserMessage.from(TextContent.from("What do you see?"), catImageContentUrl());
        ChatRequest chatRequest = ChatRequest.builder().messages(userMessage).build();

        // when
        ChatResponse chatResponse = chat(model, chatRequest).chatResponse();

        // then
        AiMessage aiMessage = chatResponse.aiMessage();
        assertThat(aiMessage.text().toLowerCase()).containsAnyOf("cat", "kitten", "lynx", "feline", "animal");
        assertThat(aiMessage.toolExecutionRequests()).isEmpty();

        if (assertTokenUsage()) {
            assertTokenUsage(chatResponse.metadata(), model);
        }

        if (assertFinishReason()) {
            assertThat(chatResponse.metadata().finishReason()).isEqualTo(STOP);
        }
    }

    @ParameterizedTest
    @MethodSource("modelsSupportingImageInputs")
    @EnabledIf("supportsMultipleImageInputsAsPublicURLs")
    protected void should_accept_multiple_images_as_public_URLs(M model) {

        // given
        UserMessage userMessage = UserMessage.from(
                TextContent.from("What do you see on these images? Describe both images."),
                catImageContentUrl(),
                diceImageContentUrl());
        ChatRequest chatRequest = ChatRequest.builder().messages(userMessage).build();

        // when
        ChatResponse chatResponse = chat(model, chatRequest).chatResponse();

        // then
        AiMessage aiMessage = chatResponse.aiMessage();
        assertThat(aiMessage.text().toLowerCase())
                .containsAnyOf("cat", "kitten", "lynx", "feline", "animal")
                .contains("dice");
        assertThat(aiMessage.toolExecutionRequests()).isEmpty();

        if (assertTokenUsage()) {
            assertTokenUsage(chatResponse.metadata(), model);
        }

        if (assertFinishReason()) {
            assertThat(chatResponse.metadata().finishReason()).isEqualTo(STOP);
        }
    }

    @ParameterizedTest
    @MethodSource("modelsSupportingImageInputs")
    @DisabledIf("supportsSingleImageInputAsPublicURL")
    protected void should_fail_if_images_as_public_URLs_are_not_supported(M model) {

        // given
        UserMessage userMessage =
                UserMessage.from(TextContent.from("What do you see?"), catImageContentUrl());
        ChatRequest chatRequest = ChatRequest.builder().messages(userMessage).build();

        // when-then
        AbstractThrowableAssert<?, ?> throwableAssert = assertThatThrownBy(() -> chat(model, chatRequest));
        if (assertExceptionType()) {
            throwableAssert
                    .isExactlyInstanceOf(UnsupportedFeatureException.class)
                    .hasMessageContaining("image")
                    .hasMessageContaining("not support");
        }
    }

    // CUSTOM HTTP HEADERS

    @ParameterizedTest
    @MethodSource("models")
    @EnabledIf("supportsCustomHttpHeaders")
    protected void should_accept_custom_http_headers(M model) {

        // given
        ChatRequest chatRequest = ChatRequest.builder()
                .messages(UserMessage.from(WHAT_IS_THE_CAPITAL_OF_GERMANY))
                .customHeaders(CUSTOM_HTTP_HEADERS)
                .build();

        // when
        ChatResponse chatResponse = chat(model, chatRequest).chatResponse();

        // then
        assertThat(chatResponse.aiMessage().text()).containsIgnoringCase("Berlin");
    }

    @ParameterizedTest
    @MethodSource("models")
    @DisabledIf("supportsCustomHttpHeaders")
    protected void should_fail_if_custom_http_headers_are_not_supported(M model) {

        // given
        ChatRequest chatRequest = ChatRequest.builder()
                .messages(UserMessage.from(WHAT_IS_THE_CAPITAL_OF_GERMANY))
                .customHeaders(CUSTOM_HTTP_HEADERS)
                .build();

        // when-then
        assertCustomHttpHeadersNotSupported(assertThatThrownBy(() -> chat(model, chatRequest)));

        if (supportsDefaultRequestParameters()) {
            ChatRequestParameters parameters = ChatRequestParameters.builder()
                    .httpParameters(HttpParameters.builder()
                            .customHeaders(CUSTOM_HTTP_HEADERS)
                            .build())
                    .build();
            ChatRequest chatRequestWithoutHeaders = ChatRequest.builder()
                    .messages(UserMessage.from(WHAT_IS_THE_CAPITAL_OF_GERMANY))
                    .build();

            // the model may fail when it is built or when it is called, but it must never ignore the headers
            assertCustomHttpHeadersNotSupported(
                    assertThatThrownBy(() -> chat(createModelWith(parameters), chatRequestWithoutHeaders)));
        }
    }

    private void assertCustomHttpHeadersNotSupported(AbstractThrowableAssert<?, ?> throwableAssert) {
        if (assertExceptionType()) {
            throwableAssert
                    .isExactlyInstanceOf(UnsupportedFeatureException.class)
                    .hasMessageContaining("header")
                    .hasMessageContaining("not support");
        }
    }

    protected boolean supportsDefaultRequestParameters() {
        return true;
    }

    protected boolean supportsCustomHttpHeaders() {
        return true;
    }

    protected boolean supportsModelNameParameter() {
        return true;
    }

    protected boolean supportsMaxOutputTokensParameter() {
        return true;
    }

    protected boolean supportsStopSequencesParameter() {
        return true;
    }

    protected boolean supportsTools() {
        return true;
    }

    protected boolean supportsPartialToolStreaming(StreamingChatModel model) {
        return true;
    }

    protected boolean supportsToolChoiceRequired() {
        return true;
    }

    protected boolean supportsToolChoiceRequiredWithSingleTool() {
        return supportsToolChoiceRequired();
    }

    protected boolean supportsToolChoiceRequiredWithMultipleTools() {
        return supportsToolChoiceRequired();
    }

    protected boolean supportsJsonResponseFormat() {
        return true;
    }

    protected boolean supportsJsonResponseFormatWithSchema() {
        return true;
    }

    protected boolean supportsToolsAndJsonResponseFormatWithSchema() {
        return supportsTools() && supportsJsonResponseFormatWithSchema();
    }

    protected boolean supportsJsonResponseFormatWithRawSchema() {
        return true;
    }

    protected boolean supportsSingleImageInputAsBase64EncodedString() {
        return true;
    }

    protected boolean supportsMultipleImageInputsAsBase64EncodedStrings() {
        return supportsSingleImageInputAsBase64EncodedString();
    }

    protected boolean supportsSingleImageInputAsPublicURL() {
        return true;
    }

    protected boolean supportsMultipleImageInputsAsPublicURLs() {
        return supportsSingleImageInputAsPublicURL();
    }

    protected boolean assertChatResponseMetadataType() {
        return true;
    }

    protected Class<? extends ChatResponseMetadata> chatResponseMetadataType(M model) {
        return ChatResponseMetadata.class;
    }

    protected boolean assertResponseId() {
        return true;
    }

    protected boolean assertResponseModel() {
        return true;
    }

    protected boolean assertFinishReason() {
        return true;
    }

    protected boolean assertToolId(M model) {
        return true;
    }

    protected boolean assertThreads() {
        return true;
    }

    protected boolean assertExceptionType() {
        return true;
    }

    protected boolean assertTimesOnPartialResponseWasCalled() {
        return true;
    }

    protected boolean assertTokenUsage() {
        return true;
    }

    void assertTokenUsage(ChatResponseMetadata chatResponseMetadata, M model) {
        assertTokenUsage(chatResponseMetadata, null, model);
    }

    void assertTokenUsage(ChatResponseMetadata chatResponseMetadata, Integer maxOutputTokens, M model) {
        TokenUsage tokenUsage = chatResponseMetadata.tokenUsage();
        assertThat(tokenUsage).isExactlyInstanceOf(tokenUsageType(model));
        assertThat(tokenUsage.inputTokenCount()).isPositive();
        if (maxOutputTokens != null) {
            assertOutputTokenCount(tokenUsage, maxOutputTokens);
        }
        assertTotalTokenCount(tokenUsage);
    }

    protected Class<? extends TokenUsage> tokenUsageType(M model) {
        return TokenUsage.class;
    }

    protected void assertOutputTokenCount(TokenUsage tokenUsage, Integer maxOutputTokens) {
        assertThat(tokenUsage.outputTokenCount()).isEqualTo(maxOutputTokens);
    }

    protected void assertTotalTokenCount(TokenUsage tokenUsage) {
        assertThat(tokenUsage.totalTokenCount())
                .isEqualTo(tokenUsage.inputTokenCount() + tokenUsage.outputTokenCount());
    }
}
