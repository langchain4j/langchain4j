package dev.langchain4j.model.openaiofficial;

import static dev.langchain4j.internal.CustomHeadersUtils.perRequestHeaders;
import static dev.langchain4j.internal.CustomHeadersUtils.customHeadersOf;
import static dev.langchain4j.internal.Exceptions.illegalArgument;
import static dev.langchain4j.internal.JsonSchemaElementUtils.toMap;
import static dev.langchain4j.internal.ToolSpecificationUtils.isEffectivelyStrict;
import static dev.langchain4j.internal.Utils.isNotNullOrBlank;
import static dev.langchain4j.internal.ValidationUtils.ensureNotBlank;
import static dev.langchain4j.model.chat.request.ResponseFormat.JSON;
import static dev.langchain4j.model.chat.request.ResponseFormatType.TEXT;
import static java.util.stream.Collectors.toList;

import com.openai.core.JsonValue;
import com.openai.models.FunctionDefinition;
import com.openai.models.FunctionParameters;
import com.openai.models.ReasoningEffort;
import com.openai.models.ResponseFormatJsonObject;
import com.openai.models.chat.completions.ChatCompletion;
import com.openai.models.chat.completions.ChatCompletionAssistantMessageParam;
import com.openai.models.chat.completions.ChatCompletionChunk;
import com.openai.models.chat.completions.ChatCompletionContentPart;
import com.openai.models.chat.completions.ChatCompletionContentPartImage;
import com.openai.models.chat.completions.ChatCompletionContentPartInputAudio;
import com.openai.models.chat.completions.ChatCompletionContentPartText;
import com.openai.models.chat.completions.ChatCompletionCreateParams;
import com.openai.models.chat.completions.ChatCompletionFunctionTool;
import com.openai.models.chat.completions.ChatCompletionMessage;
import com.openai.models.chat.completions.ChatCompletionMessageFunctionToolCall;
import com.openai.models.chat.completions.ChatCompletionMessageParam;
import com.openai.models.chat.completions.ChatCompletionMessageToolCall;
import com.openai.models.chat.completions.ChatCompletionSystemMessageParam;
import com.openai.models.chat.completions.ChatCompletionTool;
import com.openai.models.chat.completions.ChatCompletionToolChoiceOption;
import com.openai.models.chat.completions.ChatCompletionToolMessageParam;
import com.openai.models.chat.completions.ChatCompletionUserMessageParam;
import com.openai.models.completions.CompletionUsage;
import com.openai.models.embeddings.CreateEmbeddingResponse;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.AudioContent;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.Content;
import dev.langchain4j.data.message.ImageContent;
import dev.langchain4j.data.message.PdfFileContent;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.exception.ContentFilteredException;
import dev.langchain4j.exception.UnsupportedFeatureException;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.request.ChatRequestParameters;
import dev.langchain4j.model.chat.request.ResponseFormat;
import dev.langchain4j.model.chat.request.ToolChoice;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import dev.langchain4j.model.chat.request.json.JsonRawSchema;
import dev.langchain4j.model.chat.request.json.JsonSchema;
import dev.langchain4j.model.output.FinishReason;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import com.openai.core.ClientOptions;

class InternalOpenAiOfficialHelper {

    private static final String USER_AGENT = "User-Agent";

    static List<ChatCompletionMessageParam> toOpenAiMessages(List<ChatMessage> messages) {
        return messages.stream()
                .map(InternalOpenAiOfficialHelper::toOpenAiMessage)
                .collect(toList());
    }

    static ChatCompletionMessageParam toOpenAiMessage(ChatMessage message) {
        if (message instanceof SystemMessage systemMessage) {
            ChatCompletionSystemMessageParam.Builder builder = ChatCompletionSystemMessageParam.builder();
            if (OpenAiOfficialPromptCacheBreakpoint.isMarked(systemMessage.attributes())) {
                // the string form of "content" cannot carry a "prompt_cache_breakpoint",
                // so the block form is used
                builder.contentOfArrayOfContentParts(List.of(ChatCompletionContentPartText.builder()
                        .text(systemMessage.text())
                        .promptCacheBreakpoint(PROMPT_CACHE_BREAKPOINT_TEXT)
                        .build()));
            } else {
                builder.content(systemMessage.text());
            }
            return ChatCompletionMessageParam.ofSystem(builder.build());
        }

        if (message instanceof UserMessage userMessage) {
            final ChatCompletionUserMessageParam.Builder builder = ChatCompletionUserMessageParam.builder();
            boolean promptCacheBreakpoint = OpenAiOfficialPromptCacheBreakpoint.isMarked(userMessage.attributes());
            if (userMessage.hasSingleText() && !promptCacheBreakpoint) {
                builder.content(userMessage.singleText());
            } else {
                List<ChatCompletionContentPart> parts = toOpenAiContent(userMessage.contents());
                builder.contentOfArrayOfContentParts(
                        promptCacheBreakpoint ? withPromptCacheBreakpointOnLast(parts) : parts);
            }
            if (userMessage.name() != null) {
                builder.name(userMessage.name());
            }
            return ChatCompletionMessageParam.ofUser(builder.build());
        }

        if (message instanceof AiMessage aiMessage) {

            if (OpenAiOfficialPromptCacheBreakpoint.isMarked(aiMessage.attributes())) {
                throw new UnsupportedFeatureException("OpenAI does not support a \""
                        + OpenAiOfficialPromptCacheBreakpoint.ATTRIBUTE_KEY
                        + "\" on an AiMessage. Mark a SystemMessage, a UserMessage "
                        + "or a ToolExecutionResultMessage instead.");
            }

            if (!aiMessage.hasToolExecutionRequests()) {
                return ChatCompletionMessageParam.ofAssistant(ChatCompletionAssistantMessageParam.builder()
                        .content(aiMessage.text() != null ? aiMessage.text() : "")
                        .build());
            }

            List<ChatCompletionMessageToolCall> toolCalls = aiMessage.toolExecutionRequests().stream()
                    .map(it -> ChatCompletionMessageToolCall.ofFunction(ChatCompletionMessageFunctionToolCall.builder()
                            .id(it.id())
                            .function(ChatCompletionMessageFunctionToolCall.Function.builder()
                                    .name(it.name())
                                    .arguments(it.arguments())
                                    .build())
                            .build()))
                    .collect(toList());

            return ChatCompletionMessageParam.ofAssistant(ChatCompletionAssistantMessageParam.builder()
                    .content(aiMessage.text() != null ? aiMessage.text() : "")
                    .toolCalls(toolCalls)
                    .build());
        }

        if (message instanceof ToolExecutionResultMessage toolExecutionResultMessage) {
            if (!toolExecutionResultMessage.hasSingleText()) {
                throw new UnsupportedFeatureException(
                        "OpenAI Chat Completions API does not support non-text content in tool results. "
                                + "Only text content is supported.");
            }
            ChatCompletionToolMessageParam.Builder builder =
                    ChatCompletionToolMessageParam.builder().toolCallId(toolExecutionResultMessage.id());
            if (OpenAiOfficialPromptCacheBreakpoint.isMarked(toolExecutionResultMessage.attributes())) {
                // the string form of "content" cannot carry a "prompt_cache_breakpoint",
                // so the block form is used
                builder.contentOfArrayOfContentParts(List.of(ChatCompletionContentPartText.builder()
                        .text(toolExecutionResultMessage.text())
                        .promptCacheBreakpoint(PROMPT_CACHE_BREAKPOINT_TEXT)
                        .build()));
            } else {
                builder.content(toolExecutionResultMessage.text());
            }
            return ChatCompletionMessageParam.ofTool(builder.build());
        }

        throw illegalArgument("Unknown message type: " + message.type());
    }

    private static ChatCompletionCreateParams.PromptCacheOptions toOpenAiPromptCacheOptions(
            OpenAiOfficialPromptCacheOptions promptCacheOptions) {
        ChatCompletionCreateParams.PromptCacheOptions.Builder builder =
                ChatCompletionCreateParams.PromptCacheOptions.builder();
        if (promptCacheOptions.mode() != null) {
            builder.mode(ChatCompletionCreateParams.PromptCacheOptions.Mode.of(promptCacheOptions.mode()));
        }
        if (promptCacheOptions.ttl() != null) {
            builder.ttl(ChatCompletionCreateParams.PromptCacheOptions.Ttl.of(promptCacheOptions.ttl()));
        }
        return builder.build();
    }

    private static final ChatCompletionContentPartText.PromptCacheBreakpoint PROMPT_CACHE_BREAKPOINT_TEXT =
            ChatCompletionContentPartText.PromptCacheBreakpoint.builder()
                    .mode(JsonValue.from(OpenAiOfficialPromptCacheBreakpoint.MODE_EXPLICIT))
                    .build();

    /**
     * Prompt caching is prefix-based, so the breakpoint goes on the last content block of the marked
     * message: that makes the whole message part of the cached prefix.
     */
    private static List<ChatCompletionContentPart> withPromptCacheBreakpointOnLast(
            List<ChatCompletionContentPart> parts) {
        List<ChatCompletionContentPart> result = new ArrayList<>(parts);
        int lastIndex = result.size() - 1;
        result.set(lastIndex, withPromptCacheBreakpoint(result.get(lastIndex)));
        return result;
    }

    private static ChatCompletionContentPart withPromptCacheBreakpoint(ChatCompletionContentPart part) {
        if (part.isText()) {
            return ChatCompletionContentPart.ofText(part.asText().toBuilder()
                    .promptCacheBreakpoint(PROMPT_CACHE_BREAKPOINT_TEXT)
                    .build());
        }
        if (part.isImageUrl()) {
            return ChatCompletionContentPart.ofImageUrl(part.asImageUrl().toBuilder()
                    .promptCacheBreakpoint(ChatCompletionContentPartImage.PromptCacheBreakpoint.builder()
                            .mode(JsonValue.from(OpenAiOfficialPromptCacheBreakpoint.MODE_EXPLICIT))
                            .build())
                    .build());
        }
        if (part.isInputAudio()) {
            return ChatCompletionContentPart.ofInputAudio(part.asInputAudio().toBuilder()
                    .promptCacheBreakpoint(ChatCompletionContentPartInputAudio.PromptCacheBreakpoint.builder()
                            .mode(JsonValue.from(OpenAiOfficialPromptCacheBreakpoint.MODE_EXPLICIT))
                            .build())
                    .build());
        }
        if (part.isFile()) {
            return ChatCompletionContentPart.ofFile(part.asFile().toBuilder()
                    .promptCacheBreakpoint(ChatCompletionContentPart.File.PromptCacheBreakpoint.builder()
                            .mode(JsonValue.from(OpenAiOfficialPromptCacheBreakpoint.MODE_EXPLICIT))
                            .build())
                    .build());
        }
        throw new UnsupportedFeatureException("OpenAI does not support a \""
                + OpenAiOfficialPromptCacheBreakpoint.ATTRIBUTE_KEY
                + "\" on this content block. Supported content blocks: text, image_url, input_audio and file.");
    }

    private static List<ChatCompletionContentPart> toOpenAiContent(List<Content> contents) {
        List<ChatCompletionContentPart> parts = new ArrayList<>();
        for (Content content : contents) {
            if (content instanceof TextContent textContent) {
                parts.add(ChatCompletionContentPart.ofText(ChatCompletionContentPartText.builder()
                        .text(textContent.text())
                        .build()));
            } else if (content instanceof ImageContent imageContent) {
                ChatCompletionContentPartImage.ImageUrl.Builder imageUrlBuilder =
                        ChatCompletionContentPartImage.ImageUrl.builder();
                if (imageContent.image().url() != null) {
                    imageUrlBuilder.url(imageContent.image().url().toString());
                    imageUrlBuilder.detail(toImageDetail(imageContent.detailLevel()));
                    parts.add(ChatCompletionContentPart.ofImageUrl(ChatCompletionContentPartImage.builder()
                            .imageUrl(imageUrlBuilder.build())
                            .build()));
                } else if (imageContent.image().base64Data() != null) {
                    // The URL field can contain either a URL of the image or the base64 encoded image, as documented in
                    // https://github.com/openai/openai-java/blob/e5b8e55762ecde475fa2de081b770d28537c9cd3/openai-java-core/src/main/kotlin/com/openai/models/ChatCompletionContentPartImage.kt#L130
                    imageUrlBuilder.url("data:" + imageContent.image().mimeType() + ";base64,"
                            + imageContent.image().base64Data());
                    imageUrlBuilder.detail(toImageDetail(imageContent.detailLevel()));
                    parts.add(ChatCompletionContentPart.ofImageUrl(ChatCompletionContentPartImage.builder()
                            .imageUrl(imageUrlBuilder.build())
                            .build()));
                } else {
                    throw new UnsupportedFeatureException("Image URL is not present.");
                }
            } else if (content instanceof AudioContent audioContent) {
                parts.add(ChatCompletionContentPart.ofInputAudio(ChatCompletionContentPartInputAudio.builder()
                        .inputAudio(ChatCompletionContentPartInputAudio.builder()
                                .inputAudio(ChatCompletionContentPartInputAudio.InputAudio.builder()
                                        .data(ensureNotBlank(
                                                audioContent.audio().base64Data(), "audio.base64Data"))
                                        .format(ChatCompletionContentPartInputAudio.InputAudio.Format.of(ensureNotBlank(
                                                        audioContent.audio().mimeType(), "audio.mimeType")
                                                .split("/")[1]))
                                        .build())
                                .build()
                                .inputAudio())
                        .build()));
            } else if (content instanceof PdfFileContent pdfFileContent) {
                if (pdfFileContent.pdfFile().url() != null) {
                    throw new UnsupportedFeatureException(
                            "OpenAI Official Chat Completions API does not support URL-based PDF inputs. "
                                    + "Provide PDF content as base64 data instead.");
                }

                String fileData = String.format(
                        "data:%s;base64,%s",
                        pdfFileContent.pdfFile().mimeType(),
                        pdfFileContent.pdfFile().base64Data());

                parts.add(ChatCompletionContentPart.ofFile(ChatCompletionContentPart.File.builder()
                        .file(ChatCompletionContentPart.File.FileObject.builder()
                                .fileData(fileData)
                                .filename("document.pdf")
                                .build())
                        .build()));
            } else {
                throw illegalArgument("Unknown content type: " + content);
            }
        }
        return parts;
    }

    private static ChatCompletionContentPartImage.ImageUrl.Detail toImageDetail(ImageContent.DetailLevel detailLevel) {
        return switch (detailLevel) {
            case LOW -> ChatCompletionContentPartImage.ImageUrl.Detail.LOW;
            case HIGH -> ChatCompletionContentPartImage.ImageUrl.Detail.HIGH;
            case AUTO -> ChatCompletionContentPartImage.ImageUrl.Detail.AUTO;
            case MEDIUM, ULTRA_HIGH ->
                throw new UnsupportedFeatureException("DetailLevel " + detailLevel
                        + " is not supported by OpenAI Chat Completions API. Supported values: LOW, HIGH, AUTO");
        };
    }

    static List<ChatCompletionTool> toTools(Collection<ToolSpecification> toolSpecifications, boolean strict) {
        return toolSpecifications.stream()
                .map((ToolSpecification toolSpecification) -> toTool(toolSpecification, strict))
                .collect(toList());
    }

    private static ChatCompletionTool toTool(ToolSpecification toolSpecification, boolean strict) {
        boolean effectiveStrict = isEffectivelyStrict(toolSpecification, strict);

        FunctionDefinition.Builder functionDefinitionBuilder = FunctionDefinition.builder()
                .name(toolSpecification.name())
                .description(toolSpecification.description() != null ? toolSpecification.description() : "")
                .parameters(toOpenAiParameters(toolSpecification, effectiveStrict));

        if (effectiveStrict) {
            functionDefinitionBuilder.strict(true);
        }

        return ChatCompletionTool.ofFunction(ChatCompletionFunctionTool.builder()
                .function(functionDefinitionBuilder.build())
                .build());
    }

    private static FunctionParameters toOpenAiParameters(ToolSpecification toolSpecification, boolean strict) {

        FunctionParameters.Builder parametersBuilder = FunctionParameters.builder();

        JsonObjectSchema parameters = toolSpecification.parameters();
        parametersBuilder.putAdditionalProperty("type", JsonValue.from("object"));

        if (parameters != null) {
            parametersBuilder.putAdditionalProperty(
                    "properties", JsonValue.from(toMap(parameters.properties(), strict)));

            if (strict) {
                // when strict, all fields must be required:
                // https://platform.openai.com/docs/guides/structured-outputs/all-fields-must-be-required
                parametersBuilder.putAdditionalProperty(
                        "required",
                        JsonValue.from(new ArrayList<>(parameters.properties().keySet())));
                // when strict, additionalProperties must be false:
                // https://platform.openai.com/docs/guides/structured-outputs/additionalproperties-false-must-always-be-set-in-objects
                parametersBuilder.putAdditionalProperty("additionalProperties", JsonValue.from(false));
            } else {
                parametersBuilder.putAdditionalProperty("required", JsonValue.from(parameters.required()));
            }
            if (!parameters.definitions().isEmpty()) {
                parametersBuilder.putAdditionalProperty(
                        "$defs", JsonValue.from(toMap(parameters.definitions(), strict)));
            }
            return parametersBuilder.build();
        } else {
            parametersBuilder.putAdditionalProperty("properties", JsonValue.from(toMap(new HashMap<>(), strict)));
            if (strict) {
                parametersBuilder.putAdditionalProperty("additionalProperties", JsonValue.from(false));
            }
            return parametersBuilder.build();
        }
    }

    static AiMessage aiMessageFrom(ChatCompletion chatCompletion) {
        ChatCompletionMessage assistantMessage = chatCompletion.choices().get(0).message();

        String refusal = assistantMessage.refusal().orElse(null);
        if (isNotNullOrBlank(refusal)) {
            throw new ContentFilteredException(refusal);
        }

        Optional<String> text = assistantMessage.content();

        Optional<List<ChatCompletionMessageToolCall>> toolCalls = assistantMessage.toolCalls();
        if (toolCalls.isPresent()) {
            List<ToolExecutionRequest> toolExecutionRequests = toolCalls.get().stream()
                    .map(InternalOpenAiOfficialHelper::toToolExecutionRequest)
                    .filter(java.util.Objects::nonNull)
                    .collect(toList());

            if (text.isEmpty()) {
                return AiMessage.from(toolExecutionRequests);
            } else if (toolExecutionRequests.isEmpty()) {
                return AiMessage.from(text.get());
            } else {
                return AiMessage.from(text.get(), toolExecutionRequests);
            }
        }

        return AiMessage.from(text.orElse(""));
    }

    private static ToolExecutionRequest toToolExecutionRequest(ChatCompletionMessageToolCall toolCall) {
        if (!toolCall.isFunction() || toolCall.function().isEmpty()) {
            return null;
        }
        ChatCompletionMessageFunctionToolCall functionToolCall =
                toolCall.function().get();
        return ToolExecutionRequest.builder()
                .id(functionToolCall.id())
                .name(functionToolCall.function().name())
                .arguments(functionToolCall.function().arguments())
                .build();
    }

    static OpenAiOfficialTokenUsage tokenUsageFrom(CreateEmbeddingResponse.Usage openAiUsage) {
        return OpenAiOfficialTokenUsage.builder()
                .inputTokenCount(openAiUsage.promptTokens())
                .totalTokenCount(openAiUsage.totalTokens())
                .build();
    }

    static OpenAiOfficialTokenUsage tokenUsageFrom(CompletionUsage openAiUsage) {

        Optional<CompletionUsage.PromptTokensDetails> promptTokensDetails = openAiUsage.promptTokensDetails();
        OpenAiOfficialTokenUsage.InputTokensDetails inputTokensDetails = null;
        if (promptTokensDetails.isPresent()
                && (promptTokensDetails.get().cachedTokens().isPresent()
                        || promptTokensDetails.get().cacheWriteTokens().isPresent())) {
            inputTokensDetails = OpenAiOfficialTokenUsage.InputTokensDetails.builder()
                    .cachedTokens(promptTokensDetails.get().cachedTokens().orElse(null))
                    .cacheWriteTokens(
                            promptTokensDetails.get().cacheWriteTokens().orElse(null))
                    .build();
        }

        Optional<CompletionUsage.CompletionTokensDetails> completionTokensDetails =
                openAiUsage.completionTokensDetails();
        OpenAiOfficialTokenUsage.OutputTokensDetails outputTokensDetails = null;
        if (completionTokensDetails.isPresent()
                && completionTokensDetails.get().reasoningTokens().isPresent()) {
            outputTokensDetails = OpenAiOfficialTokenUsage.OutputTokensDetails.builder()
                    .reasoningTokens(
                            completionTokensDetails.get().reasoningTokens().get())
                    .build();
        }

        return OpenAiOfficialTokenUsage.builder()
                .inputTokenCount(openAiUsage.promptTokens())
                .inputTokensDetails(inputTokensDetails)
                .outputTokenCount(openAiUsage.completionTokens())
                .outputTokensDetails(outputTokensDetails)
                .totalTokenCount(openAiUsage.totalTokens())
                .build();
    }

    static FinishReason finishReasonFrom(ChatCompletion.Choice.FinishReason openAiFinishReason) {
        if (openAiFinishReason == null) {
            return null;
        }
        if (openAiFinishReason.equals(ChatCompletion.Choice.FinishReason.STOP)) {
            return FinishReason.STOP;
        } else if (openAiFinishReason.equals(ChatCompletion.Choice.FinishReason.LENGTH)) {
            return FinishReason.LENGTH;
        } else if (openAiFinishReason.equals(ChatCompletion.Choice.FinishReason.TOOL_CALLS)) {
            return FinishReason.TOOL_EXECUTION;
        } else if (openAiFinishReason.equals(ChatCompletion.Choice.FinishReason.FUNCTION_CALL)) {
            return FinishReason.TOOL_EXECUTION;
        } else if (openAiFinishReason.equals(ChatCompletion.Choice.FinishReason.CONTENT_FILTER)) {
            return FinishReason.CONTENT_FILTER;
        } else {
            return null;
        }
    }

    static FinishReason finishReasonFrom(ChatCompletionChunk.Choice.FinishReason openAiFinishReason) {
        if (openAiFinishReason == null) {
            return null;
        }
        if (openAiFinishReason.equals(ChatCompletionChunk.Choice.FinishReason.STOP)) {
            return FinishReason.STOP;
        } else if (openAiFinishReason.equals(ChatCompletionChunk.Choice.FinishReason.LENGTH)) {
            return FinishReason.LENGTH;
        } else if (openAiFinishReason.equals(ChatCompletionChunk.Choice.FinishReason.TOOL_CALLS)) {
            return FinishReason.TOOL_EXECUTION;
        } else if (openAiFinishReason.equals(ChatCompletionChunk.Choice.FinishReason.FUNCTION_CALL)) {
            return FinishReason.TOOL_EXECUTION;
        } else if (openAiFinishReason.equals(ChatCompletionChunk.Choice.FinishReason.CONTENT_FILTER)) {
            return FinishReason.CONTENT_FILTER;
        } else {
            return null;
        }
    }

    static ResponseFormatJsonObject toOpenAiResponseFormat(ResponseFormat responseFormat, Boolean strict) {
        if (responseFormat == null || responseFormat.type() == TEXT) {
            return null;
        }

        JsonSchema jsonSchema = responseFormat.jsonSchema();
        if (jsonSchema == null) {
            return ResponseFormatJsonObject.builder()
                    .type(JsonValue.from("json_object"))
                    .build();
        } else {
            if (!(jsonSchema.rootElement() instanceof JsonObjectSchema
                    || jsonSchema.rootElement() instanceof JsonRawSchema)) {
                throw new IllegalArgumentException(
                        "For OpenAI, the root element of the JSON Schema must be either a JsonObjectSchema or a JsonRawSchema, but it was: "
                                + jsonSchema.rootElement().getClass());
            }
            Map<String, JsonValue> properties = new HashMap<>();
            properties.put("name", JsonValue.from(jsonSchema.name()));
            properties.put("strict", strict ? JsonValue.from(true) : JsonValue.from(false));
            properties.put("schema", JsonValue.from(toMap(jsonSchema.rootElement(), strict)));

            return ResponseFormatJsonObject.builder()
                    .type(JsonValue.from("json_schema"))
                    .putAllAdditionalProperties(Map.of("json_schema", JsonValue.from(properties)))
                    .build();
        }
    }

    static ChatCompletionToolChoiceOption toOpenAiToolChoice(ToolChoice toolChoice) {
        if (toolChoice == null) {
            return null;
        }

        return switch (toolChoice) {
            case AUTO -> ChatCompletionToolChoiceOption.ofAuto(ChatCompletionToolChoiceOption.Auto.AUTO);
            case REQUIRED -> ChatCompletionToolChoiceOption.ofAuto(ChatCompletionToolChoiceOption.Auto.REQUIRED);
            case NONE -> ChatCompletionToolChoiceOption.ofAuto(ChatCompletionToolChoiceOption.Auto.NONE);
        };
    }

    static void validate(ChatRequestParameters parameters) {
        if (parameters.topK() != null) {
            throw new UnsupportedFeatureException("'topK' parameter is not supported by OpenAI");
        }
    }

    static ResponseFormat fromOpenAiResponseFormat(String responseFormat) {
        if ("json_object".equals(responseFormat)) {
            return JSON;
        } else {
            return null;
        }
    }

    static ChatCompletionCreateParams.Builder toOpenAiChatCompletionCreateParams(
            ChatRequest chatRequest,
            OpenAiOfficialChatRequestParameters parameters,
            Boolean strictTools,
            Boolean strictJsonSchema) {

        // OpenAI-specific parameters
        ChatCompletionCreateParams.Builder builder =
                ChatCompletionCreateParams.builder().model(parameters.modelName());

        if (parameters.maxOutputTokens() != null && parameters.maxCompletionTokens() == null) {
            builder.maxTokens(parameters.maxOutputTokens());
        }
        if (parameters.maxCompletionTokens() != null) {
            builder.maxCompletionTokens(parameters.maxCompletionTokens());
        }

        if (!parameters.logitBias().isEmpty()) {
            builder.logitBias(ChatCompletionCreateParams.LogitBias.builder()
                    .putAllAdditionalProperties(parameters.logitBias().entrySet().stream()
                            .collect(Collectors.toMap(Map.Entry::getKey, entry -> JsonValue.from(entry.getValue()))))
                    .build());
        }

        if ((parameters.parallelToolCalls() != null)) {
            builder.parallelToolCalls(parameters.parallelToolCalls());
        }

        if (parameters.seed() != null) {
            builder.seed(parameters.seed());
        }

        if (parameters.user() != null) {
            builder.user(parameters.user());
        }

        if (parameters.store() != null) {
            builder.store(parameters.store());
        }

        if (!parameters.metadata().isEmpty()) {
            builder.metadata(ChatCompletionCreateParams.Metadata.builder()
                    .putAllAdditionalProperties(parameters.metadata().entrySet().stream()
                            .collect(Collectors.toMap(Map.Entry::getKey, entry -> JsonValue.from(entry.getValue()))))
                    .build());
        }

        if (parameters.promptCacheKey() != null) {
            builder.promptCacheKey(parameters.promptCacheKey());
        }
        if (parameters.promptCacheOptions() != null) {
            builder.promptCacheOptions(toOpenAiPromptCacheOptions(parameters.promptCacheOptions()));
        }
        if (parameters.serviceTier() != null) {
            builder.serviceTier(ChatCompletionCreateParams.ServiceTier.of(parameters.serviceTier()));
        }

        if (parameters.reasoningEffort() != null) {
            builder.reasoningEffort(ReasoningEffort.of(parameters.reasoningEffort()));
        }

        // Request parameters
        builder.messages(toOpenAiMessages(chatRequest.messages()));

        if (parameters.temperature() != null) {
            builder.temperature(parameters.temperature());
        }

        if (parameters.topP() != null) {
            builder.topP(parameters.topP());
        }

        if (parameters.frequencyPenalty() != null) {
            builder.frequencyPenalty(parameters.frequencyPenalty());
        }

        if (parameters.presencePenalty() != null) {
            builder.presencePenalty(parameters.presencePenalty());
        }

        if (!parameters.stopSequences().isEmpty()) {
            builder.stop(ChatCompletionCreateParams.Stop.ofStrings(parameters.stopSequences()));
        }

        if (!parameters.toolSpecifications().isEmpty()) {
            builder.tools(toTools(parameters.toolSpecifications(), strictTools));
        }

        if (parameters.toolChoice() != null) {
            builder.toolChoice(toOpenAiToolChoice(parameters.toolChoice()));
        }

        if (parameters.responseFormat() != null) {
            builder.responseFormat(toOpenAiResponseFormat(parameters.responseFormat(), strictJsonSchema));
        }
        return builder;
    }

    /**
     * Returns the {@code User-Agent} that a client sends with every request, read with its {@code withOptions(...)}
     * method (pass {@code client::withOptions}), so that a per-request {@code User-Agent} can be appended to it.
     * Empty if the client's options set no {@code User-Agent} or cannot be read.
     * A client built without a {@code User-Agent} of its own sends a default one of the OpenAI SDK,
     * which is not part of its options: for such a client, the per-request {@code User-Agent} replaces that default.
     */
    static Map<String, String> userAgentHeaderOf(Function<Consumer<ClientOptions.Builder>, ?> withOptions) {
        AtomicReference<List<String>> userAgent = new AtomicReference<>(List.of());
        try {
            withOptions.apply(options -> userAgent.set(options.build().headers().values(USER_AGENT)));
        } catch (RuntimeException e) {
            return Map.of();
        }
        List<String> userAgentValues = userAgent.get();
        return userAgentValues.isEmpty() ? Map.of() : Map.of(USER_AGENT, String.join(" ", userAgentValues));
    }

    /**
     * Adds the per-request custom headers of {@code parameters} to a request: they replace the client's headers
     * with the same name, except {@code User-Agent}, which is appended to the client's one.
     * {@code clientUserAgentHeader} is called only when the request has a {@code User-Agent}.
     */
    static void addPerRequestHeaders(
            Supplier<Map<String, String>> clientUserAgentHeader,
            ChatRequestParameters parameters,
            BiConsumer<String, String> replaceAdditionalHeader) {
        Map<String, String> requestHeaders = customHeadersOf(parameters);
        if (requestHeaders.isEmpty()) {
            return;
        }
        boolean hasUserAgent = requestHeaders.keySet().stream().anyMatch(USER_AGENT::equalsIgnoreCase);
        Map<String, String> modelHeaders = hasUserAgent ? clientUserAgentHeader.get() : Map.of();
        perRequestHeaders(modelHeaders, requestHeaders).forEach(replaceAdditionalHeader);
    }
}

