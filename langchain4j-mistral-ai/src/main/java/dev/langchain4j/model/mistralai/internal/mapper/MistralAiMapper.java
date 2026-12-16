package dev.langchain4j.model.mistralai.internal.mapper;

import static dev.langchain4j.internal.Exceptions.illegalArgument;
import static dev.langchain4j.internal.JsonSchemaElementUtils.toMap;
import static dev.langchain4j.internal.Utils.isNotNullOrBlank;
import static dev.langchain4j.internal.Utils.isNotNullOrEmpty;
import static dev.langchain4j.model.output.FinishReason.CONTENT_FILTER;
import static dev.langchain4j.model.output.FinishReason.LENGTH;
import static dev.langchain4j.model.output.FinishReason.OTHER;
import static dev.langchain4j.model.output.FinishReason.STOP;
import static dev.langchain4j.model.output.FinishReason.TOOL_EXECUTION;
import static java.util.Collections.singletonList;
import static java.util.stream.Collectors.joining;
import static java.util.stream.Collectors.toList;

import dev.langchain4j.Internal;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.audio.Audio;
import dev.langchain4j.data.image.Image;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.AudioContent;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ImageContent;
import dev.langchain4j.data.message.PdfFileContent;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.data.pdf.PdfFile;
import dev.langchain4j.exception.UnsupportedFeatureException;
import dev.langchain4j.model.chat.request.ResponseFormat;
import dev.langchain4j.model.chat.request.ToolChoice;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import dev.langchain4j.model.mistralai.MistralAiTokenUsage;
import dev.langchain4j.model.mistralai.internal.api.MistralAiAudioBase64Content;
import dev.langchain4j.model.mistralai.internal.api.MistralAiAudioUrlContent;
import dev.langchain4j.model.mistralai.internal.api.MistralAiChatCompletionResponse;
import dev.langchain4j.model.mistralai.internal.api.MistralAiChatMessage;
import dev.langchain4j.model.mistralai.internal.api.MistralAiDocumentBase64Content;
import dev.langchain4j.model.mistralai.internal.api.MistralAiDocumentUrlContent;
import dev.langchain4j.model.mistralai.internal.api.MistralAiFunction;
import dev.langchain4j.model.mistralai.internal.api.MistralAiFunctionCall;
import dev.langchain4j.model.mistralai.internal.api.MistralAiImageBase64Content;
import dev.langchain4j.model.mistralai.internal.api.MistralAiImageUrlContent;
import dev.langchain4j.model.mistralai.internal.api.MistralAiMessageContent;
import dev.langchain4j.model.mistralai.internal.api.MistralAiParameters;
import dev.langchain4j.model.mistralai.internal.api.MistralAiPromptTokensDetails;
import dev.langchain4j.model.mistralai.internal.api.MistralAiResponseFormat;
import dev.langchain4j.model.mistralai.internal.api.MistralAiResponseFormatType;
import dev.langchain4j.model.mistralai.internal.api.MistralAiRole;
import dev.langchain4j.model.mistralai.internal.api.MistralAiTextContent;
import dev.langchain4j.model.mistralai.internal.api.MistralAiThinkingContent;
import dev.langchain4j.model.mistralai.internal.api.MistralAiTool;
import dev.langchain4j.model.mistralai.internal.api.MistralAiToolCall;
import dev.langchain4j.model.mistralai.internal.api.MistralAiToolChoiceName;
import dev.langchain4j.model.mistralai.internal.api.MistralAiToolType;
import dev.langchain4j.model.mistralai.internal.api.MistralAiUsage;
import dev.langchain4j.model.output.FinishReason;
import dev.langchain4j.model.output.TokenUsage;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

@Internal
public class MistralAiMapper {

    public static List<MistralAiChatMessage> toMistralAiMessages(List<ChatMessage> messages, boolean sendThinking) {
        return messages.stream()
                .map(message -> toMistralAiMessage(message, sendThinking))
                .toList();
    }

    private static MistralAiChatMessage toMistralAiMessage(ChatMessage message, boolean sendThinking) {
        if (message instanceof SystemMessage systemMessage) {
            return MistralAiChatMessage.builder()
                    .role(MistralAiRole.SYSTEM)
                    .content(systemMessage.text())
                    .build();
        }

        if (message instanceof AiMessage aiMessage) {
            List<MistralAiMessageContent> contents = new ArrayList<>(2);
            if (sendThinking && aiMessage.thinking() != null) {
                var thinkingText = new MistralAiTextContent(aiMessage.thinking());
                contents.add(new MistralAiThinkingContent(singletonList(thinkingText)));
            }
            if (isNotNullOrBlank(aiMessage.text())) {
                contents.add(new MistralAiTextContent(aiMessage.text()));
            }

            List<MistralAiToolCall> toolCalls = null;
            if (aiMessage.hasToolExecutionRequests()) {
                toolCalls = aiMessage.toolExecutionRequests().stream()
                        .map(MistralAiMapper::toMistralAiToolCall)
                        .toList();
            }

            return MistralAiChatMessage.builder()
                    .role(MistralAiRole.ASSISTANT)
                    .content(contents.isEmpty() ? null : contents)
                    .toolCalls(toolCalls)
                    .build();
        }

        if (message instanceof UserMessage userMessage) {
            return MistralAiChatMessage.builder()
                    .role(MistralAiRole.USER)
                    .content(toMistralAiMessageContents(userMessage))
                    .build();
        }

        if (message instanceof ToolExecutionResultMessage toolExecutionResultMessage) {
            if (!toolExecutionResultMessage.hasSingleText()) {
                throw new UnsupportedFeatureException("Mistral AI does not support non-text content in tool results. "
                        + "Only text content is supported.");
            }
            return MistralAiChatMessage.builder()
                    .role(MistralAiRole.TOOL)
                    .toolCallId(toolExecutionResultMessage.id())
                    .name(toolExecutionResultMessage.toolName())
                    .content(toolExecutionResultMessage.text())
                    .build();
        }

        throw new IllegalArgumentException("Unknown message type: " + message.type());
    }

    static MistralAiToolCall toMistralAiToolCall(ToolExecutionRequest toolExecutionRequest) {
        return MistralAiToolCall.builder()
                .id(toolExecutionRequest.id())
                .function(MistralAiFunctionCall.builder()
                        .name(toolExecutionRequest.name())
                        .arguments(toolExecutionRequest.arguments())
                        .build())
                .build();
    }

    public static TokenUsage tokenUsageFrom(MistralAiUsage mistralAiUsage) {
        if (mistralAiUsage == null) {
            return null;
        }
        MistralAiPromptTokensDetails promptTokensDetails = mistralAiUsage.getPromptTokensDetails();
        Integer cachedTokens = promptTokensDetails == null
                ? mistralAiUsage.getNumCachedTokens()
                : promptTokensDetails.getCachedTokens();
        return MistralAiTokenUsage.builder()
                .inputTokenCount(mistralAiUsage.getPromptTokens())
                .outputTokenCount(mistralAiUsage.getCompletionTokens())
                .totalTokenCount(mistralAiUsage.getTotalTokens())
                .cachedTokens(cachedTokens)
                .build();
    }

    public static FinishReason finishReasonFrom(String mistralAiFinishReason) {
        if (mistralAiFinishReason == null) {
            return null;
        }

        return switch (mistralAiFinishReason) {
            case "stop" -> STOP;
            case "length" -> LENGTH;
            case "tool_calls" -> TOOL_EXECUTION;
            case "content_filter" -> CONTENT_FILTER;
            default -> OTHER;
        };
    }

    public static AiMessage aiMessageFrom(MistralAiChatCompletionResponse response, boolean returnThinking) {
        MistralAiChatMessage aiMistralMessage = response.getChoices().get(0).getMessage();

        List<MistralAiToolCall> toolCalls = aiMistralMessage.getToolCalls();
        List<ToolExecutionRequest> toolExecutionRequests = null;
        if (isNotNullOrEmpty(toolCalls)) {
            toolExecutionRequests = toToolExecutionRequests(toolCalls);
        }

        List<MistralAiMessageContent> contents = aiMistralMessage.getContent();
        if (contents == null) {
            contents = List.of();
        }

        String text = contents.stream()
                .filter(content -> "text".equals(content.getType()))
                .map(MistralAiTextContent.class::cast)
                .map(MistralAiTextContent::getText)
                .collect(joining("\n"));

        String thinking = null;
        if (returnThinking) {
            List<String> thinkingTexts = contents.stream()
                    .filter(content -> "thinking".equals(content.getType()))
                    .map(MistralAiThinkingContent.class::cast)
                    .map(MistralAiThinkingContent::getThinking)
                    .flatMap(Collection::stream)
                    .map(MistralAiTextContent::getText)
                    .toList();
            if (!thinkingTexts.isEmpty()) {
                thinking = String.join("\n", thinkingTexts);
            }
        }

        return AiMessage.builder()
                .text(text)
                .thinking(thinking)
                .toolExecutionRequests(toolExecutionRequests)
                .build();
    }

    public static List<ToolExecutionRequest> toToolExecutionRequests(List<MistralAiToolCall> mistralAiToolCalls) {
        return mistralAiToolCalls.stream()
                .filter(toolCall -> toolCall.getType() == MistralAiToolType.FUNCTION)
                .map(MistralAiMapper::toToolExecutionRequest)
                .collect(toList());
    }

    public static ToolExecutionRequest toToolExecutionRequest(MistralAiToolCall mistralAiToolCall) {
        return ToolExecutionRequest.builder()
                .id(mistralAiToolCall.getId())
                .name(mistralAiToolCall.getFunction().getName())
                .arguments(mistralAiToolCall.getFunction().getArguments())
                .build();
    }

    public static List<MistralAiTool> toMistralAiTools(List<ToolSpecification> toolSpecifications) {
        return toolSpecifications.stream().map(MistralAiMapper::toMistralAiTool).collect(toList());
    }

    static MistralAiTool toMistralAiTool(ToolSpecification toolSpecification) {
        MistralAiFunction function = MistralAiFunction.builder()
                .name(toolSpecification.name())
                .description(toolSpecification.description())
                .parameters(toMistralAiParameters(toolSpecification))
                .build();
        return MistralAiTool.from(function);
    }

    public static MistralAiToolChoiceName toMistralAiToolChoiceName(ToolChoice toolChoice) {
        if (toolChoice == null) {
            return null;
        }

        return switch (toolChoice) {
            case AUTO -> MistralAiToolChoiceName.AUTO;
            case REQUIRED -> MistralAiToolChoiceName.ANY;
            case NONE -> MistralAiToolChoiceName.NONE;
        };
    }

    static MistralAiParameters toMistralAiParameters(ToolSpecification toolSpecification) {
        if (toolSpecification.parameters() != null) {
            JsonObjectSchema parameters = toolSpecification.parameters();
            return MistralAiParameters.builder()
                    .properties(toMap(parameters.properties()))
                    .required(parameters.required())
                    .build();
        } else {
            return MistralAiParameters.builder().build();
        }
    }

    public static MistralAiResponseFormat toMistralAiResponseFormat(
            ResponseFormat responseFormat, boolean strictJsonSchema) {
        if (responseFormat == null) {
            return null;
        }
        return switch (responseFormat.type()) {
            case TEXT -> MistralAiResponseFormat.fromType(MistralAiResponseFormatType.TEXT);
            case JSON ->
                responseFormat.jsonSchema() != null
                        ? MistralAiResponseFormat.fromSchema(responseFormat.jsonSchema(), strictJsonSchema)
                        : MistralAiResponseFormat.fromType(MistralAiResponseFormatType.JSON_OBJECT);
        };
    }

    private static List<MistralAiMessageContent> toMistralAiMessageContents(UserMessage message) {
        return message.contents().stream()
                .map(content -> {
                    if (content instanceof final TextContent textContent) {
                        return new MistralAiTextContent(textContent.text());
                    } else if (content instanceof ImageContent imageContent) {
                        Image image = imageContent.image();
                        return image.url() != null
                                ? new MistralAiImageUrlContent(image.url().toString())
                                : new MistralAiImageBase64Content(image.base64Data());
                    } else if (content instanceof AudioContent audioContent) {
                        Audio audio = audioContent.audio();
                        return audio.url() != null
                                ? new MistralAiAudioUrlContent(audio.url().toString())
                                : new MistralAiAudioBase64Content(audio.base64Data(), audio.mimeType());
                    } else if (content instanceof PdfFileContent pdfFileContent) {
                        PdfFile pdfFile = pdfFileContent.pdfFile();
                        return pdfFile.url() != null
                                ? new MistralAiDocumentUrlContent(pdfFile.url().toString())
                                : new MistralAiDocumentBase64Content(pdfFile.base64Data(), pdfFile.mimeType());
                    } else {
                        throw illegalArgument("Unknown content type: " + content);
                    }
                })
                .collect(toList());
    }
}
