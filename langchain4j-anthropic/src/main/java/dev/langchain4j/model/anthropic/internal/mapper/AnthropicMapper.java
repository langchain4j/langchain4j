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
import static dev.langchain4j.model.anthropic.internal.client.Json.toJson;
import static dev.langchain4j.model.output.FinishReason.LENGTH;
import static dev.langchain4j.model.output.FinishReason.OTHER;
import static dev.langchain4j.model.output.FinishReason.STOP;
import static dev.langchain4j.model.output.FinishReason.TOOL_EXECUTION;
import static java.util.Collections.emptyList;
import static java.util.Collections.emptyMap;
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
import java.util.Optional;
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
     * Attribute key under which the order of the response blocks is kept, so that each thinking block can be sent
     * back unchanged, with its own signature, at its original position.
     * The value is a list of plain maps: thinking and redacted thinking blocks are stored in full,
     * text and tool use blocks only as markers ({@code {"type": "text"}}, {@code {"type": "tool_use", "id": "..."}}),
     * because their content is taken from {@link AiMessage#text()} and {@link AiMessage#toolExecutionRequests()}.
     */
    public static final String CONTENT_BLOCKS_KEY =
            "content_blocks"; // do not change, will break backward compatibility!

    public static final String CACHE_CONTROL = "cache_control";

    private static final Object TEXT_BLOCK = new Object();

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
                    anthropicMessages.add(
                            new AnthropicMessage(SYSTEM, List.of(new AnthropicTextContent(systemMessage.text()))));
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
        boolean hasText = isNotNullOrBlank(message.text());
        List<ToolExecutionRequest> remainingToolExecutionRequests = new ArrayList<>(message.toolExecutionRequests());

        // ordered blocks: thinking contents, TEXT_BLOCK and ToolExecutionRequests
        List<Object> blocks = new ArrayList<>();

        List<?> contentBlocks = message.attribute(CONTENT_BLOCKS_KEY, List.class);
        if (sendThinking && contentBlocks != null) {
            for (Object contentBlock : contentBlocks) {
                if (!(contentBlock instanceof Map<?, ?> block)) {
                    continue;
                }
                Object type = block.get("type");
                if ("thinking".equals(type)) {
                    addThinkingBlock(blocks, (String) block.get("thinking"), (String) block.get("signature"));
                } else if (REDACTED_THINKING_KEY.equals(type)) {
                    blocks.add(new AnthropicRedactedThinkingContent((String) block.get("data")));
                } else if ("text".equals(type) && hasText && !blocks.contains(TEXT_BLOCK)) {
                    blocks.add(TEXT_BLOCK);
                } else if ("tool_use".equals(type)) {
                    removeById(remainingToolExecutionRequests, block.get("id")).ifPresent(blocks::add);
                }
            }
        } else if (sendThinking) {
            addThinkingBlock(blocks, message.thinking(), message.attribute(THINKING_SIGNATURE_KEY, String.class));
            if (message.attributes().containsKey(REDACTED_THINKING_KEY)) {
                List<String> redactedThinkings = message.attribute(REDACTED_THINKING_KEY, List.class);
                for (String redactedThinking : redactedThinkings) {
                    blocks.add(new AnthropicRedactedThinkingContent(redactedThinking));
                }
            }
        }

        if (hasText && !blocks.contains(TEXT_BLOCK)) {
            blocks.add(TEXT_BLOCK);
        }
        blocks.addAll(remainingToolExecutionRequests);

        boolean shouldCache = isMarkedForCaching(message.attributes());
        int lastCacheableIndex = -1;
        for (int i = 0; i < blocks.size(); i++) {
            if (blocks.get(i) == TEXT_BLOCK || blocks.get(i) instanceof ToolExecutionRequest) {
                lastCacheableIndex = i;
            }
        }

        List<AnthropicMessageContent> contents = new ArrayList<>();
        for (int i = 0; i < blocks.size(); i++) {
            Object block = blocks.get(i);
            boolean applyCache = shouldCache && i == lastCacheableIndex;
            if (block == TEXT_BLOCK) {
                contents.add(
                        applyCache
                                ? new AnthropicTextContent(
                                        message.text(), AnthropicCacheType.EPHEMERAL.cacheControl(cacheTtl))
                                : new AnthropicTextContent(message.text()));
            } else if (block instanceof ToolExecutionRequest toolExecutionRequest) {
                AnthropicToolUseContent.Builder toolUseContentBuilder = AnthropicToolUseContent.builder()
                        .id(toolExecutionRequest.id())
                        .name(toolExecutionRequest.name())
                        .input(toAnthropicInput(toolExecutionRequest));
                if (applyCache) {
                    toolUseContentBuilder.cacheControl(AnthropicCacheType.EPHEMERAL.cacheControl(cacheTtl));
                }
                contents.add(toolUseContentBuilder.build());
            } else {
                contents.add((AnthropicMessageContent) block);
            }
        }

        return contents;
    }

    private static void addThinkingBlock(List<Object> blocks, String thinking, String signature) {
        if (isNullOrBlank(signature)) {
            // the API rejects a thinking block without a signature,
            // for example one that comes from another provider or was built by hand
            return;
        }
        // "thinking" is required by the API, so an empty string is sent when the model returned no text
        blocks.add(new AnthropicThinkingContent(getOrDefault(thinking, ""), signature));
    }

    private static Optional<ToolExecutionRequest> removeById(List<ToolExecutionRequest> requests, Object id) {
        for (int i = 0; i < requests.size(); i++) {
            if (Objects.equals(requests.get(i).id(), id)) {
                return Optional.of(requests.remove(i));
            }
        }
        return Optional.empty();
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
            thinking = contents.stream()
                    .filter(content -> "thinking".equals(content.type))
                    .map(content -> content.thinking)
                    .collect(joining("\n"));

            String signature = contents.stream()
                    .filter(content -> "thinking".equals(content.type))
                    .map(content -> content.signature)
                    .collect(joining("\n"));
            if (isNotNullOrEmpty(signature)) {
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
     * Returns the value for {@link #CONTENT_BLOCKS_KEY}: the order of the response blocks,
     * or an empty list when the response has no thinking blocks.
     */
    public static List<Map<String, Object>> toContentBlocks(List<AnthropicContent> contents) {
        List<Map<String, Object>> contentBlocks = new ArrayList<>();
        boolean hasThinking = false;
        for (AnthropicContent content : contents) {
            Map<String, Object> contentBlock = new LinkedHashMap<>();
            if ("thinking".equals(content.type)) {
                contentBlock.put("type", "thinking");
                contentBlock.put("thinking", getOrDefault(content.thinking, ""));
                if (content.signature != null) {
                    contentBlock.put("signature", content.signature);
                }
                hasThinking = true;
            } else if (REDACTED_THINKING_KEY.equals(content.type)) {
                contentBlock.put("type", REDACTED_THINKING_KEY);
                contentBlock.put("data", content.data);
                hasThinking = true;
            } else if ("text".equals(content.type) && isNotNullOrEmpty(content.text)) {
                contentBlock.put("type", "text");
            } else if ("tool_use".equals(content.type)) {
                contentBlock.put("type", "tool_use");
                contentBlock.put("id", content.id);
            } else {
                continue;
            }
            contentBlocks.add(contentBlock);
        }
        return hasThinking ? contentBlocks : emptyList();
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
