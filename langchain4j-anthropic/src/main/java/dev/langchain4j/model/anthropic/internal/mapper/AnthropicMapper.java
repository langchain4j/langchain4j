package dev.langchain4j.model.anthropic.internal.mapper;

import static dev.langchain4j.internal.Exceptions.illegalArgument;
import static dev.langchain4j.internal.JsonSchemaElementUtils.toMap;
import static dev.langchain4j.internal.ToolSpecificationUtils.isEffectivelyStrict;
import static dev.langchain4j.internal.Utils.getOrDefault;
import static dev.langchain4j.internal.Utils.isNotNullOrBlank;
import static dev.langchain4j.internal.Utils.isNotNullOrEmpty;
import static dev.langchain4j.internal.Utils.isNullOrBlank;
import static dev.langchain4j.internal.Utils.isNullOrEmpty;
import static dev.langchain4j.internal.ValidationUtils.ensureNotBlank;
import static dev.langchain4j.model.anthropic.internal.api.AnthropicRole.ASSISTANT;
import static dev.langchain4j.model.anthropic.internal.api.AnthropicRole.SYSTEM;
import static dev.langchain4j.model.anthropic.internal.api.AnthropicRole.USER;
import static dev.langchain4j.model.anthropic.internal.client.Json.fromJson;
import static dev.langchain4j.model.anthropic.internal.client.Json.toJson;
import static dev.langchain4j.model.output.FinishReason.LENGTH;
import static dev.langchain4j.model.output.FinishReason.OTHER;
import static dev.langchain4j.model.output.FinishReason.STOP;
import static dev.langchain4j.model.output.FinishReason.TOOL_EXECUTION;
import static java.util.Collections.emptyList;
import static java.util.Collections.emptyMap;
import static java.util.Collections.unmodifiableList;
import static java.util.Collections.unmodifiableMap;
import static java.util.stream.Collectors.joining;

import dev.langchain4j.Internal;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.image.Image;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ImageContent;
import dev.langchain4j.data.message.PdfFileContent;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.data.pdf.PdfFile;
import dev.langchain4j.model.anthropic.AnthropicCacheDiagnostics;
import dev.langchain4j.model.anthropic.AnthropicServerTool;
import dev.langchain4j.model.anthropic.AnthropicServerToolResult;
import dev.langchain4j.model.anthropic.AnthropicTokenUsage;
import dev.langchain4j.model.anthropic.internal.api.AnthropicCacheControl;
import dev.langchain4j.model.anthropic.internal.api.AnthropicCacheMissReason;
import dev.langchain4j.model.anthropic.internal.api.AnthropicCacheType;
import dev.langchain4j.model.anthropic.internal.api.AnthropicContent;
import dev.langchain4j.model.anthropic.internal.api.AnthropicDiagnostics;
import dev.langchain4j.model.anthropic.internal.api.AnthropicImageContent;
import dev.langchain4j.model.anthropic.internal.api.AnthropicMessage;
import dev.langchain4j.model.anthropic.internal.api.AnthropicMessageContent;
import dev.langchain4j.model.anthropic.internal.api.AnthropicPdfContent;
import dev.langchain4j.model.anthropic.internal.api.AnthropicRawContent;
import dev.langchain4j.model.anthropic.internal.api.AnthropicRedactedThinkingContent;
import dev.langchain4j.model.anthropic.internal.api.AnthropicTextContent;
import dev.langchain4j.model.anthropic.internal.api.AnthropicThinkingContent;
import dev.langchain4j.model.anthropic.internal.api.AnthropicTool;
import dev.langchain4j.model.anthropic.internal.api.AnthropicToolChoice;
import dev.langchain4j.model.anthropic.internal.api.AnthropicToolChoiceType;
import dev.langchain4j.model.anthropic.internal.api.AnthropicToolResultContent;
import dev.langchain4j.model.anthropic.internal.api.AnthropicToolSchema;
import dev.langchain4j.model.anthropic.internal.api.AnthropicToolUseContent;
import dev.langchain4j.model.anthropic.internal.api.AnthropicUsage;
import dev.langchain4j.model.chat.request.ToolChoice;
import dev.langchain4j.model.chat.request.json.JsonAnyOfSchema;
import dev.langchain4j.model.chat.request.json.JsonArraySchema;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import dev.langchain4j.model.chat.request.json.JsonSchemaElement;
import dev.langchain4j.model.output.FinishReason;
import dev.langchain4j.model.output.TokenUsage;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.IntStream;

@Internal
public class AnthropicMapper {

    public static final String THINKING_SIGNATURE_KEY =
            "thinking_signature"; // do not change, will break backward compatibility!
    public static final String REDACTED_THINKING_KEY =
            "redacted_thinking"; // do not change, will break backward compatibility!
    public static final String SERVER_TOOL_RESULTS_KEY =
            "server_tool_results"; // do not change, will break backward compatibility!
    /**
     * Attribute key under which all blocks of a response with thinking are kept, in order and as the API returned
     * them (thinking, redacted thinking, text with citations, tool use, server tool use and server tool results).
     * The API accepts a thinking block that is sent back only when everything before it is unchanged, so the blocks
     * are sent back exactly as stored, unless the text, thinking or tool calls of the message were changed.
     * The value is a list of plain maps, with the same fields as the JSON of the API.
     */
    public static final String CONTENT_BLOCKS_KEY =
            "content_blocks"; // do not change, will break backward compatibility!

    public static final String CACHE_CONTROL = "cache_control";

    private static boolean isMarkedForCaching(Map<String, Object> attributes) {
        return attributes != null && "ephemeral".equals(attributes.get(CACHE_CONTROL));
    }

    public static List<AnthropicMessage> toAnthropicMessages(List<ChatMessage> messages) {
        return toAnthropicMessages(messages, false, false);
    }

    public static List<AnthropicMessage> toAnthropicMessages(List<ChatMessage> messages, boolean sendThinking) {
        return toAnthropicMessages(messages, sendThinking, false);
    }

    public static List<AnthropicMessage> toAnthropicMessages(
            List<ChatMessage> messages, boolean sendThinking, boolean midConversationSystemMessages) {
        return toAnthropicMessages(messages, sendThinking, midConversationSystemMessages, null);
    }

    public static List<AnthropicMessage> toAnthropicMessages(
            List<ChatMessage> messages,
            boolean sendThinking,
            boolean midConversationSystemMessages,
            String cacheTtl) {

        List<AnthropicMessage> anthropicMessages = new ArrayList<>();
        List<AnthropicMessageContent> toolContents = new ArrayList<>();
        boolean conversationStarted = false;

        for (ChatMessage message : messages) {

            if (message instanceof ToolExecutionResultMessage toolExecutionResultMessage) {
                conversationStarted = true;
                toolContents.add(toAnthropicToolResultContent(toolExecutionResultMessage, cacheTtl));
            } else if (message instanceof SystemMessage systemMessage) {
                // a leading system message is handled in "toAnthropicSystemPrompt"; a mid-conversation one
                // is emitted inline as a role:"system" message only when midConversationSystemMessages is enabled
                if (midConversationSystemMessages && conversationStarted) {
                    if (!toolContents.isEmpty()) {
                        anthropicMessages.add(new AnthropicMessage(USER, toolContents));
                        toolContents = new ArrayList<>();
                    }
                    AnthropicCacheControl cacheControl = isMarkedForCaching(systemMessage.attributes())
                            ? AnthropicCacheType.EPHEMERAL.cacheControl(cacheTtl)
                            : null;
                    anthropicMessages.add(new AnthropicMessage(
                            SYSTEM, List.of(new AnthropicTextContent(systemMessage.text(), cacheControl))));
                }
            } else {
                conversationStarted = true;
                if (!toolContents.isEmpty()) {
                    anthropicMessages.add(new AnthropicMessage(USER, toolContents));
                    toolContents = new ArrayList<>();
                }

                if (message instanceof UserMessage userMessage) {
                    List<AnthropicMessageContent> contents = toAnthropicMessageContents(userMessage, cacheTtl);
                    anthropicMessages.add(new AnthropicMessage(USER, contents));
                } else if (message instanceof AiMessage aiMessage) {
                    List<AnthropicMessageContent> contents =
                            toAnthropicMessageContents(aiMessage, sendThinking, cacheTtl);
                    anthropicMessages.add(new AnthropicMessage(ASSISTANT, contents));
                }
            }
        }

        if (!toolContents.isEmpty()) {
            anthropicMessages.add(new AnthropicMessage(USER, toolContents));
        }

        return anthropicMessages;
    }

    private static AnthropicToolResultContent toAnthropicToolResultContent(
            ToolExecutionResultMessage message, String cacheTtl) {
        AnthropicCacheControl cacheControl =
                isMarkedForCaching(message.attributes()) ? AnthropicCacheType.EPHEMERAL.cacheControl(cacheTtl) : null;
        Boolean isError = Boolean.TRUE.equals(message.isError()) ? true : null;

        if (message.hasSingleText()) {
            return new AnthropicToolResultContent(message.id(), message.text(), isError, cacheControl);
        }

        List<AnthropicMessageContent> contentBlocks = new ArrayList<>();
        for (dev.langchain4j.data.message.Content content : message.contents()) {
            if (content instanceof TextContent textContent) {
                contentBlocks.add(new AnthropicTextContent(textContent.text()));
            } else if (content instanceof ImageContent imageContent) {
                Image image = imageContent.image();
                if (image.url() != null) {
                    contentBlocks.add(AnthropicImageContent.fromUrl(image.url().toString()));
                } else {
                    contentBlocks.add(AnthropicImageContent.fromBase64(
                            ensureNotBlank(image.mimeType(), "mimeType"),
                            ensureNotBlank(image.base64Data(), "base64Data")));
                }
            } else {
                throw illegalArgument("Unsupported content type in tool result: " + content.type());
            }
        }
        return new AnthropicToolResultContent(message.id(), contentBlocks, isError, cacheControl);
    }

    private static List<AnthropicMessageContent> toAnthropicMessageContents(UserMessage message, String cacheTtl) {
        boolean shouldCache = isMarkedForCaching(message.attributes());

        List<dev.langchain4j.data.message.Content> contents = message.contents();
        List<AnthropicMessageContent> anthropicContents = new ArrayList<>();

        for (int i = 0; i < contents.size(); i++) {
            dev.langchain4j.data.message.Content content = contents.get(i);
            // Anthropic Prompt Caching is prefix-based. When a user marks a UserMessage for caching,
            // we apply the cache_control to the last content item to ensure the cache checkpoint
            // includes the entire message content up to that point.

            boolean isLastItem = (i == contents.size() - 1);
            boolean applyCache = shouldCache && isLastItem;

            if (content instanceof TextContent textContent) {
                if (applyCache) {
                    anthropicContents.add(
                            new AnthropicTextContent(textContent.text(), AnthropicCacheType.EPHEMERAL.cacheControl(cacheTtl)));
                } else {
                    anthropicContents.add(new AnthropicTextContent(textContent.text()));
                }
            } else if (content instanceof ImageContent imageContent) {
                Image image = imageContent.image();
                AnthropicCacheControl cacheControl = applyCache ? AnthropicCacheType.EPHEMERAL.cacheControl(cacheTtl) : null;
                if (image.url() != null) {
                    anthropicContents.add(
                            AnthropicImageContent.fromUrl(image.url().toString(), cacheControl));
                } else {
                    anthropicContents.add(AnthropicImageContent.fromBase64(
                            ensureNotBlank(image.mimeType(), "mimeType"),
                            ensureNotBlank(image.base64Data(), "base64Data"),
                            cacheControl));
                }
            } else if (content instanceof PdfFileContent pdfFileContent) {
                PdfFile pdfFile = pdfFileContent.pdfFile();
                AnthropicCacheControl cacheControl = applyCache ? AnthropicCacheType.EPHEMERAL.cacheControl(cacheTtl) : null;
                if (pdfFile.url() != null) {
                    anthropicContents.add(
                            AnthropicPdfContent.fromUrl(pdfFile.url().toString(), cacheControl));
                } else {
                    anthropicContents.add(AnthropicPdfContent.fromBase64(
                            pdfFile.mimeType(), ensureNotBlank(pdfFile.base64Data(), "base64Data"), cacheControl));
                }
            } else {
                throw illegalArgument("Unknown content type: " + content);
            }
        }
        return anthropicContents;
    }

    private static List<AnthropicMessageContent> toAnthropicMessageContents(
            AiMessage message, boolean sendThinking, String cacheTtl) {
        List<AnthropicMessageContent> contents = new ArrayList<>();

        List<?> contentBlocks = message.attributes().get(CONTENT_BLOCKS_KEY) instanceof List<?> list
                ? (List<?>) toUnmodifiable(list) // a snapshot, so that the checked blocks are the sent blocks
                : null;
        boolean sendStoredContentBlocks = sendThinking && contentBlocks != null && isUnchanged(message, contentBlocks);
        if (sendStoredContentBlocks) {
            for (Object contentBlock : contentBlocks) {
                contents.add(new AnthropicRawContent((Map<String, ?>) contentBlock));
            }
        } else if (sendThinking && contentBlocks == null) {
            addThinkingContent(contents, message.thinking(), message.attribute(THINKING_SIGNATURE_KEY, String.class));
            if (message.attributes().containsKey(REDACTED_THINKING_KEY)) {
                List<String> redactedThinkings = message.attribute(REDACTED_THINKING_KEY, List.class);
                for (String redactedThinking : redactedThinkings) {
                    contents.add(new AnthropicRedactedThinkingContent(redactedThinking));
                }
            }
        }

        // a message that was changed after it was received is sent without its stored blocks and thinking,
        // because its thinking blocks are only valid together with the original content
        if (!sendStoredContentBlocks) {
            if (isNotNullOrBlank(message.text())) {
                contents.add(new AnthropicTextContent(message.text()));
            }
            for (ToolExecutionRequest toolExecutionRequest : message.toolExecutionRequests()) {
                contents.add(toAnthropicToolUseContent(toolExecutionRequest));
            }
        }

        if (isMarkedForCaching(message.attributes())) {
            for (int i = contents.size() - 1; i >= 0; i--) {
                AnthropicMessageContent content = contents.get(i);
                if ("text".equals(content.type) || "tool_use".equals(content.type)) {
                    content.cacheControl = AnthropicCacheType.EPHEMERAL.cacheControl(cacheTtl);
                    break;
                }
            }
        }

        return contents;
    }

    /**
     * Checks that the stored blocks still give the text, thinking and tool calls of the message,
     * that is, the message was not changed after it was received.
     */
    private static boolean isUnchanged(AiMessage message, List<?> contentBlocks) {
        List<AnthropicContent> contents = new ArrayList<>();
        boolean hasThinking = false;
        for (Object block : contentBlocks) {
            if (!(block instanceof Map<?, ?> map)
                    || !(map.get("type") instanceof String type)
                    || hasNonStringValue(map, "text", "thinking", "id", "name")) {
                return false;
            }
            hasThinking |= "thinking".equals(type) || REDACTED_THINKING_KEY.equals(type);
            AnthropicContent content = AnthropicContent.builder()
                    .type(type)
                    .text(map.get("text") instanceof String text ? text : null)
                    .thinking(map.get("thinking") instanceof String thinking ? thinking : null)
                    .id(map.get("id") instanceof String id ? id : null)
                    .name(map.get("name") instanceof String name ? name : null)
                    .build();
            if ("thinking".equals(type) && !(map.get("signature") instanceof String signature && !signature.isBlank())) {
                return false;
            }
            if ("tool_use".equals(type)) {
                content.input = map.get("input") instanceof Map<?, ?> input ? (Map<String, Object>) input : Map.of();
            }
            contents.add(content);
        }
        // the attribute is written only for responses with thinking, so other values are not ours
        return hasThinking
                && Objects.equals(emptyToNull(toText(contents)), emptyToNull(message.text()))
                && Objects.equals(toThinking(contents), emptyToNull(message.thinking()))
                && haveSameToolExecutionRequests(contents, message.toolExecutionRequests());
    }

    private static boolean hasNonStringValue(Map<?, ?> map, String... keys) {
        for (String key : keys) {
            if (map.get(key) != null && !(map.get(key) instanceof String)) {
                return true;
            }
        }
        return false;
    }

    private static boolean haveSameToolExecutionRequests(
            List<AnthropicContent> contents, List<ToolExecutionRequest> toolExecutionRequests) {
        List<AnthropicContent> toolUses = contents.stream()
                .filter(content -> "tool_use".equals(content.type))
                .toList();
        if (toolUses.size() != toolExecutionRequests.size()) {
            return false;
        }
        for (int i = 0; i < toolUses.size(); i++) {
            AnthropicContent toolUse = toolUses.get(i);
            ToolExecutionRequest toolExecutionRequest = toolExecutionRequests.get(i);
            if (!Objects.equals(toolUse.id, toolExecutionRequest.id())
                    || !Objects.equals(toolUse.name, toolExecutionRequest.name())
                    || !haveSameJson(toJson(toolUse.input), toAnthropicInput(toolExecutionRequest))) {
                return false;
            }
        }
        return true;
    }

    private static boolean haveSameJson(String json1, String json2) {
        try {
            return Objects.equals(fromJson(json1, Map.class), fromJson(json2, Map.class));
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static String emptyToNull(String text) {
        return isNullOrEmpty(text) ? null : text;
    }

    private static void addThinkingContent(List<AnthropicMessageContent> contents, String thinking, String signature) {
        if (isNullOrBlank(signature)) {
            // the API rejects a thinking block without a signature,
            // for example one that comes from another provider or was built by hand
            return;
        }
        // "thinking" is required by the API, so an empty string is sent when the model returned no text
        contents.add(new AnthropicThinkingContent(getOrDefault(thinking, ""), signature));
    }

    private static AnthropicToolUseContent toAnthropicToolUseContent(ToolExecutionRequest toolExecutionRequest) {
        return AnthropicToolUseContent.builder()
                .id(toolExecutionRequest.id())
                .name(toolExecutionRequest.name())
                .input(toAnthropicInput(toolExecutionRequest))
                .build();
    }

    private static String toAnthropicInput(ToolExecutionRequest toolExecutionRequest) {
        String arguments = toolExecutionRequest.arguments();
        if (isNullOrBlank(arguments)) {
            return "{}";
        }

        return arguments;
    }

    public static List<AnthropicTextContent> toAnthropicSystemPrompt(
            List<ChatMessage> messages, AnthropicCacheType cacheType) {
        return toAnthropicSystemPrompt(messages, cacheType, false);
    }

    public static List<AnthropicTextContent> toAnthropicSystemPrompt(
            List<ChatMessage> messages, AnthropicCacheType cacheType, boolean midConversationSystemMessages) {
        return toAnthropicSystemPrompt(messages, cacheType, midConversationSystemMessages, null);
    }

    public static List<AnthropicTextContent> toAnthropicSystemPrompt(
            List<ChatMessage> messages,
            AnthropicCacheType cacheType,
            boolean midConversationSystemMessages,
            String cacheTtl) {
        List<SystemMessage> systemMessages = new ArrayList<>();
        boolean conversationStarted = false;
        for (ChatMessage message : messages) {
            if (message instanceof SystemMessage systemMessage) {
                // when midConversationSystemMessages is enabled, only leading system messages go to the top-level
                // "system" field; mid-conversation ones are emitted inline by "toAnthropicMessages"
                if (!midConversationSystemMessages || !conversationStarted) {
                    systemMessages.add(systemMessage);
                }
            } else {
                conversationStarted = true;
            }
        }

        int lastIndex = systemMessages.size() - 1;
        return IntStream.range(0, systemMessages.size())
                .mapToObj(i -> {
                    String text = systemMessages.get(i).text();
                    boolean isLastItem = i == lastIndex;
                    if (isLastItem && cacheType != AnthropicCacheType.NO_CACHE) {
                        return new AnthropicTextContent(text, cacheType.cacheControl(cacheTtl));
                    }
                    return new AnthropicTextContent(text);
                })
                .toList();
    }

    public static AiMessage toAiMessage(List<AnthropicContent> contents) {
        return toAiMessage(contents, false, false);
    }

    public static AiMessage toAiMessage(List<AnthropicContent> contents, boolean returnThinking) {
        return toAiMessage(contents, returnThinking, false);
    }

    public static AiMessage toAiMessage(
            List<AnthropicContent> contents, boolean returnThinking, boolean returnServerToolResults) {

        String text = toText(contents);

        String thinking = null;
        Map<String, Object> attributes = new HashMap<>();
        if (returnThinking) {
            thinking = toThinking(contents);
            attributes.putAll(toThinkingAttributes(contents));
        }

        if (returnServerToolResults) {
            List<AnthropicServerToolResult> serverToolResults = contents.stream()
                    .filter(content -> isServerToolResultType(content.type))
                    .map(content -> AnthropicServerToolResult.builder()
                            .type(content.type)
                            .toolUseId(content.toolUseId)
                            .content(content.content)
                            .build())
                    .toList();
            if (!serverToolResults.isEmpty()) {
                attributes.put(SERVER_TOOL_RESULTS_KEY, serverToolResults);
            }
        }

        List<ToolExecutionRequest> toolExecutionRequests = contents.stream()
                .filter(content -> "tool_use".equals(content.type))
                .map(content -> ToolExecutionRequest.builder()
                        .id(content.id)
                        .name(content.name)
                        .arguments(toJson(content.input))
                        .build())
                .toList();

        return AiMessage.builder()
                .text(isNullOrEmpty(text) ? null : text)
                .thinking(isNullOrEmpty(thinking) ? null : thinking)
                .toolExecutionRequests(toolExecutionRequests)
                .attributes(attributes)
                .build();
    }

    /**
     * Joins the text blocks of a response. Adjacent text blocks are parts of the same text
     * (for example, a sentence split around a citation), so they are joined as they are.
     * Text blocks separated by another block (thinking, tool use, server tool result) are joined with a line break.
     */
    public static String toText(List<AnthropicContent> contents) {
        StringBuilder text = new StringBuilder();
        boolean previousBlockIsText = false;
        for (AnthropicContent content : contents) {
            if (!"text".equals(content.type)) {
                previousBlockIsText = false;
                continue;
            }
            if (isNullOrEmpty(content.text)) {
                continue;
            }
            if (!text.isEmpty() && !previousBlockIsText) {
                text.append("\n");
            }
            text.append(content.text);
            previousBlockIsText = true;
        }
        return text.toString();
    }

    /**
     * Joins the texts of the thinking blocks of a response with a line break.
     * Returns {@code null} when no thinking block has text (for example, when the thinking display is "omitted").
     */
    public static String toThinking(List<AnthropicContent> contents) {
        String thinking = contents.stream()
                .filter(content -> "thinking".equals(content.type))
                .map(content -> content.thinking)
                .filter(text -> !isNullOrEmpty(text))
                .collect(joining("\n"));
        return thinking.isEmpty() ? null : thinking;
    }

    /**
     * Returns the attributes that keep the thinking blocks of a response, so that they can be sent back:
     * {@link #CONTENT_BLOCKS_KEY}, and {@link #THINKING_SIGNATURE_KEY} and {@link #REDACTED_THINKING_KEY}
     * for messages that are read by older versions.
     */
    public static Map<String, Object> toThinkingAttributes(List<AnthropicContent> contents) {
        Map<String, Object> attributes = new HashMap<>();

        String signature = contents.stream()
                .filter(content -> "thinking".equals(content.type))
                .map(content -> content.signature)
                .filter(text -> !isNullOrEmpty(text))
                .collect(joining("\n"));
        if (!signature.isEmpty()) {
            attributes.put(THINKING_SIGNATURE_KEY, signature);
        }

        List<String> redactedThinkings = contents.stream()
                .filter(content -> REDACTED_THINKING_KEY.equals(content.type))
                .map(content -> content.data)
                .toList();
        if (!redactedThinkings.isEmpty()) {
            attributes.put(REDACTED_THINKING_KEY, redactedThinkings);
        }

        List<Map<String, Object>> contentBlocks = toContentBlocks(contents);
        if (!contentBlocks.isEmpty()) {
            attributes.put(CONTENT_BLOCKS_KEY, contentBlocks);
        }

        return attributes;
    }

    private static List<Map<String, Object>> toContentBlocks(List<AnthropicContent> contents) {
        boolean hasThinking = contents.stream()
                .anyMatch(content -> "thinking".equals(content.type) || REDACTED_THINKING_KEY.equals(content.type));
        if (!hasThinking) {
            return emptyList();
        }
        List<Map<String, Object>> contentBlocks = new ArrayList<>();
        for (AnthropicContent content : contents) {
            contentBlocks.add(toContentBlock(content));
        }
        return unmodifiableList(contentBlocks);
    }

    private static Map<String, Object> toContentBlock(AnthropicContent content) {
        Map<String, Object> contentBlock = new LinkedHashMap<>();
        contentBlock.put("type", content.type);
        putIfNotNull(contentBlock, "id", content.id);
        putIfNotNull(contentBlock, "name", content.name);
        putIfNotNull(contentBlock, "input", content.input);
        putIfNotNull(contentBlock, "text", content.text);
        if ("thinking".equals(content.type)) {
            contentBlock.put("thinking", getOrDefault(content.thinking, ""));
        }
        putIfNotNull(contentBlock, "signature", content.signature);
        putIfNotNull(contentBlock, "data", content.data);
        putIfNotNull(contentBlock, "tool_use_id", content.toolUseId);
        putIfNotNull(contentBlock, "content", content.content);
        content.additionalProperties().forEach(contentBlock::putIfAbsent);
        return (Map<String, Object>) toUnmodifiable(contentBlock);
    }

    private static void putIfNotNull(Map<String, Object> map, String key, Object value) {
        if (value != null) {
            map.put(key, value);
        }
    }

    private static Object toUnmodifiable(Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<Object, Object> copy = new LinkedHashMap<>();
            map.forEach((key, element) -> copy.put(key, toUnmodifiable(element)));
            return unmodifiableMap(copy);
        }
        if (value instanceof List<?> list) {
            List<Object> copy = new ArrayList<>();
            list.forEach(element -> copy.add(toUnmodifiable(element)));
            return unmodifiableList(copy);
        }
        return value;
    }

    private static boolean isServerToolResultType(String type) {
        return type != null && type.endsWith("_tool_result");
    }

    public static TokenUsage toTokenUsage(AnthropicUsage anthropicUsage) {
        if (anthropicUsage == null) {
            return null;
        }
        return AnthropicTokenUsage.builder()
                .inputTokenCount(anthropicUsage.inputTokens)
                .outputTokenCount(anthropicUsage.outputTokens)
                .cacheCreationInputTokens(anthropicUsage.cacheCreationInputTokens)
                .cacheReadInputTokens(anthropicUsage.cacheReadInputTokens)
                .build();
    }

    public static AnthropicCacheDiagnostics toCacheDiagnostics(AnthropicDiagnostics anthropicDiagnostics) {
        if (anthropicDiagnostics == null) {
            return null;
        }
        AnthropicCacheMissReason cacheMissReason = anthropicDiagnostics.cacheMissReason;
        return AnthropicCacheDiagnostics.builder()
                .cacheMissReasonType(cacheMissReason == null ? null : cacheMissReason.type)
                .cacheMissedInputTokens(cacheMissReason == null ? null : cacheMissReason.cacheMissedInputTokens)
                .build();
    }

    public static FinishReason toFinishReason(String anthropicStopReason) {
        if (anthropicStopReason == null) {
            return null;
        }
        return switch (anthropicStopReason) {
            case "end_turn", "stop_sequence" -> STOP;
            case "max_tokens" -> LENGTH;
            case "tool_use" -> TOOL_EXECUTION;
            default -> OTHER;
        };
    }

    public static AnthropicToolChoice toAnthropicToolChoice(
            ToolChoice toolChoice, String toolChoiceName, Boolean disableParallelToolUse) {
        if (toolChoice == null) {
            return null;
        }

        AnthropicToolChoiceType toolChoiceType =
                switch (toolChoice) {
                    case AUTO -> AnthropicToolChoiceType.AUTO;
                    case REQUIRED -> AnthropicToolChoiceType.ANY;
                    case NONE -> AnthropicToolChoiceType.NONE;
                };

        if (toolChoiceName != null) {
            return AnthropicToolChoice.from(toolChoiceName, disableParallelToolUse);
        }

        return AnthropicToolChoice.from(toolChoiceType, disableParallelToolUse);
    }

    public static List<AnthropicTool> toAnthropicTools(
            List<ToolSpecification> toolSpecifications, AnthropicCacheType cacheToolsPrompt, Boolean strictTools) {
        return toAnthropicTools(toolSpecifications, cacheToolsPrompt, Set.of(), strictTools);
    }

    public static List<AnthropicTool> toAnthropicTools(
            List<ToolSpecification> toolSpecifications,
            AnthropicCacheType cacheToolsPrompt,
            Set<String> toolMetadataKeysToSend,
            Boolean strictTools) {
        return toAnthropicTools(toolSpecifications, cacheToolsPrompt, toolMetadataKeysToSend, strictTools, null);
    }

    public static List<AnthropicTool> toAnthropicTools(
            List<ToolSpecification> toolSpecifications,
            AnthropicCacheType cacheToolsPrompt,
            Set<String> toolMetadataKeysToSend,
            Boolean strictTools,
            String cacheTtl) {
        int lastIndex = toolSpecifications.size() - 1;
        List<AnthropicTool> tools = new ArrayList<>(toolSpecifications.size());

        for (int i = 0; i < toolSpecifications.size(); i++) {
            ToolSpecification toolSpecification = toolSpecifications.get(i);
            boolean isLastItem = i == lastIndex;
            if (isLastItem && cacheToolsPrompt != AnthropicCacheType.NO_CACHE) {
                tools.add(toAnthropicTool(
                        toolSpecification, cacheToolsPrompt, toolMetadataKeysToSend, strictTools, cacheTtl));
            } else {
                tools.add(toAnthropicTool(
                        toolSpecification, AnthropicCacheType.NO_CACHE, toolMetadataKeysToSend, strictTools));
            }
        }
        return tools;
    }

    public static AnthropicTool toAnthropicTool(
            ToolSpecification toolSpecification, AnthropicCacheType cacheToolsPrompt) {
        return toAnthropicTool(toolSpecification, cacheToolsPrompt, Set.of(), null);
    }

    public static AnthropicTool toAnthropicTool(
            ToolSpecification toolSpecification,
            AnthropicCacheType cacheToolsPrompt,
            Set<String> toolMetadataKeysToSend,
            Boolean strictTools) {
        return toAnthropicTool(toolSpecification, cacheToolsPrompt, toolMetadataKeysToSend, strictTools, null);
    }

    public static AnthropicTool toAnthropicTool(
            ToolSpecification toolSpecification,
            AnthropicCacheType cacheToolsPrompt,
            Set<String> toolMetadataKeysToSend,
            Boolean strictTools,
            String cacheTtl) {
        JsonObjectSchema parameters = toolSpecification.parameters();

        boolean strict = isEffectivelyStrict(toolSpecification, Boolean.TRUE.equals(strictTools));

        AnthropicToolSchema.Builder inputSchemaBuilder = AnthropicToolSchema.builder()
                .properties(parameters != null ? toMap(parameters.properties(), strict) : emptyMap())
                .required(parameters != null ? parameters.required() : emptyList())
                .additionalProperties(strict ? Boolean.FALSE : null);
        if (parameters != null && !parameters.definitions().isEmpty()) {
            inputSchemaBuilder.defs(mapDefs(parameters.definitions()));
        }

        AnthropicTool.Builder toolBuilder = AnthropicTool.builder()
                .name(toolSpecification.name())
                .description(toolSpecification.description())
                .strict(strict ? Boolean.TRUE : null)
                .inputSchema(inputSchemaBuilder.build());

        if (cacheToolsPrompt != AnthropicCacheType.NO_CACHE) {
            toolBuilder.cacheControl(cacheToolsPrompt.cacheControl(cacheTtl));
        }

        if (!toolMetadataKeysToSend.isEmpty()) {
            toolBuilder.customParameters(retainKeys(toolSpecification.metadata(), toolMetadataKeysToSend));
        }

        return toolBuilder.build();
    }

    public static Map<String, Object> retainKeys(Map<String, Object> map, Set<String> keys) {
        Map<String, Object> result = new HashMap<>();
        for (String key : keys) {
            if (map.containsKey(key)) {
                result.put(key, map.get(key));
            }
        }
        return result;
    }

    public static List<AnthropicTool> toAnthropicTools(List<AnthropicServerTool> serverTools) {
        return serverTools.stream().map(AnthropicMapper::toAnthropicTool).toList();
    }

    public static AnthropicTool toAnthropicTool(AnthropicServerTool serverTool) {
        Map<String, Object> customParameters = new LinkedHashMap<>();
        customParameters.put("type", serverTool.type());
        customParameters.putAll(serverTool.attributes());

        return AnthropicTool.builder()
                .name(serverTool.name())
                .customParameters(customParameters)
                .build();
    }

    public static Map<String, Object> toAnthropicSchema(JsonSchemaElement schemaElement) {
        if (schemaElement instanceof JsonObjectSchema objectSchema) {
            Map<String, Object> map = new LinkedHashMap<>();

            map.put("type", "object");

            if (objectSchema.description() != null) {
                map.put("description", objectSchema.description());
            }

            Map<String, Map<String, Object>> properties = new LinkedHashMap<>();
            objectSchema.properties().forEach((property, value) -> properties.put(property, toAnthropicSchema(value)));
            map.put("properties", properties);

            if (objectSchema.required() != null) {
                map.put("required", objectSchema.required());
            }

            // All Anthropic object schemas require setting additionalProperties=false
            // https://platform.claude.com/docs/en/build-with-claude/structured-outputs#json-schema-limitations
            map.put("additionalProperties", false);

            if (!objectSchema.definitions().isEmpty()) {
                map.put("$defs", mapDefs(objectSchema.definitions()));
            }

            return map;
        }
        if (schemaElement instanceof JsonArraySchema arraySchema) {
            Map<String, Object> map = new LinkedHashMap<>();

            map.put("type", "array");

            if (arraySchema.description() != null) {
                map.put("description", arraySchema.description());
            }

            if (arraySchema.items() != null) {
                map.put("items", toAnthropicSchema(arraySchema.items()));
            } else {
                map.put("items", Collections.emptyMap());
            }

            return map;
        }
        if (schemaElement instanceof JsonAnyOfSchema anyOfSchema) {
            Map<String, Object> map = new LinkedHashMap<>();

            if (anyOfSchema.description() != null) {
                map.put("description", anyOfSchema.description());
            }

            List<Map<String, Object>> anyOf = anyOfSchema.anyOf().stream()
                    .map(AnthropicMapper::toAnthropicSchema)
                    .toList();
            map.put("anyOf", anyOf);

            return map;
        }

        // Run with strict=false to avoid unsupported features, like union types in enum schemas
        // https://platform.claude.com/docs/en/build-with-claude/structured-outputs#json-schema-limitations
        return toMap(schemaElement, false);
    }

    private static Map<String, Map<String, Object>> mapDefs(Map<String, JsonSchemaElement> defs) {
        Map<String, Map<String, Object>> map = new LinkedHashMap<>();
        defs.forEach((property, schema) -> map.put(property, toAnthropicSchema(schema)));

        return map;
    }
}
