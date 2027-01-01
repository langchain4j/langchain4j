package dev.langchain4j.model.googleai;

import static dev.langchain4j.data.message.AiMessage.GENERATED_IMAGES_KEY;
import static dev.langchain4j.internal.Utils.getOrDefault;
import static dev.langchain4j.internal.Utils.isNotNullOrEmpty;
import static dev.langchain4j.internal.Utils.isNullOrBlank;
import static dev.langchain4j.internal.Utils.isNullOrEmpty;
import static dev.langchain4j.model.googleai.FunctionMapper.toToolExecutionRequests;
import static dev.langchain4j.model.googleai.Json.fromJson;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.Collections.unmodifiableList;
import static java.util.Collections.unmodifiableMap;
import static java.util.stream.Collectors.joining;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.image.Image;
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
import dev.langchain4j.data.message.VideoContent;
import dev.langchain4j.data.pdf.PdfFile;
import dev.langchain4j.exception.UnsupportedFeatureException;
import dev.langchain4j.internal.CustomMimeTypesFileTypeDetector;
import dev.langchain4j.model.googleai.GeminiContent.GeminiPart.GeminiBlob;
import dev.langchain4j.model.googleai.GeminiContent.GeminiPart.GeminiCodeExecutionResult;
import dev.langchain4j.model.googleai.GeminiContent.GeminiPart.GeminiCodeExecutionResult.GeminiOutcome;
import dev.langchain4j.model.googleai.GeminiContent.GeminiPart.GeminiExecutableCode;
import dev.langchain4j.model.googleai.GeminiContent.GeminiPart.GeminiFileData;
import dev.langchain4j.model.googleai.GeminiContent.GeminiPart.GeminiFunctionCall;
import dev.langchain4j.model.googleai.GeminiContent.GeminiPart.GeminiFunctionResponse;
import java.net.URI;
import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.jspecify.annotations.Nullable;

final class PartsAndContentsMapper {

    private PartsAndContentsMapper() {}

    static final String THINKING_SIGNATURE_KEY =
            "thinking_signature"; // do not change, will break backward compatibility!

    /**
     * Every part of the response, in order, exactly as returned by Gemini (as plain maps with the field names of the
     * API). Gemini needs each thought signature back in the part that carried it, so these parts are sent back as
     * they are, as long as the text, thinking and tool calls of the message were not changed.
     */
    static final String CONTENT_PARTS_KEY = "content_parts"; // do not change, will break backward compatibility!

    /**
     * A fingerprint (a SHA-256 hash) of the text and thinking of the message as it was returned, stored next to
     * {@link #CONTENT_PARTS_KEY}. The stored parts are sent back only when the text and thinking of the message still
     * give the same fingerprint, so that any change to them is respected.
     */
    static final String CONTENT_PARTS_FINGERPRINT_KEY =
            "content_parts_fingerprint"; // do not change, will break backward compatibility!

    private static final CustomMimeTypesFileTypeDetector mimeTypeDetector = new CustomMimeTypesFileTypeDetector();

    // Pattern to parse data URIs: data:[<mediatype>][;base64],<data>
    private static final Pattern DATA_URI_PATTERN = Pattern.compile("^data:([^;,]+)(?:;[^,]*)?,(.*)$");

    static GeminiContent.GeminiPart fromContentToGPart(Content content) {
        return fromContentToGPart(content, false);
    }

    static GeminiContent.GeminiPart fromContentToGPart(Content content, boolean mediaResolutionPerPartEnabled) {
        if (content instanceof TextContent textContent) {
            return GeminiContent.GeminiPart.builder().text(textContent.text()).build();
        } else if (content instanceof ImageContent imageContent) {
            Image image = imageContent.image();
            GeminiMediaResolution mediaResolution =
                    mediaResolutionPerPartEnabled ? toGeminiMediaResolution(imageContent.detailLevel()) : null;

            if (!isNullOrBlank(image.base64Data())) {
                return GeminiContent.GeminiPart.builder()
                        .inlineData(new GeminiBlob(image.mimeType(), image.base64Data()))
                        .mediaResolution(mediaResolution)
                        .build();
            } else if (image.url() != null) {
                URI url = image.url();
                // Handle data URIs (e.g., "data:image/png;base64,iVBORw0KG...")
                if (url.getScheme() != null && url.getScheme().equals("data")) {
                    return GeminiContent.GeminiPart.builder()
                            .inlineData(parseDataUri(url))
                            .mediaResolution(mediaResolution)
                            .build();
                } else {
                    return GeminiContent.GeminiPart.builder()
                            .fileData(new GeminiFileData(
                                    getOrDefault(image.mimeType(), mimeTypeDetector.probeContentTypeFromName(url)),
                                    url.toString()))
                            .mediaResolution(mediaResolution)
                            .build();
                }
            } else {
                throw new IllegalArgumentException("Image should contain either base64 data or url");
            }
        } else if (content instanceof AudioContent audioContent) {
            URI uri = audioContent.audio().url();
            if (uri != null) {
                // Handle data URIs for audio
                if (uri.getScheme() != null && uri.getScheme().equals("data")) {
                    return GeminiContent.GeminiPart.builder()
                            .inlineData(parseDataUri(uri))
                            .build();
                }
                return GeminiContent.GeminiPart.builder()
                        .fileData(new GeminiFileData(mimeTypeDetector.probeContentTypeFromName(uri), uri.toString()))
                        .build();
            } else {
                return GeminiContent.GeminiPart.builder()
                        .inlineData(new GeminiBlob(
                                audioContent.audio().mimeType(),
                                audioContent.audio().base64Data()))
                        .build();
            }
        } else if (content instanceof VideoContent videoContent) {
            URI uri = videoContent.video().url();
            if (uri != null) {
                // Handle data URIs for video
                if (uri.getScheme() != null && uri.getScheme().equals("data")) {
                    return GeminiContent.GeminiPart.builder()
                            .inlineData(parseDataUri(uri))
                            .build();
                }
                return GeminiContent.GeminiPart.builder()
                        .fileData(new GeminiFileData(mimeTypeDetector.probeContentTypeFromName(uri), uri.toString()))
                        .build();
            } else {
                return GeminiContent.GeminiPart.builder()
                        .inlineData(new GeminiBlob(
                                videoContent.video().mimeType(),
                                videoContent.video().base64Data()))
                        .build();
            }
        } else if (content instanceof PdfFileContent pdfFileContent) {
            PdfFile pdfFile = pdfFileContent.pdfFile();

            URI uri = pdfFile.url();
            if (uri != null) {
                // Handle data URIs for PDF
                if (uri.getScheme() != null && uri.getScheme().equals("data")) {
                    return GeminiContent.GeminiPart.builder()
                            .inlineData(parseDataUri(uri))
                            .build();
                }
                return GeminiContent.GeminiPart.builder()
                        .fileData(new GeminiFileData(mimeTypeDetector.probeContentTypeFromName(uri), uri.toString()))
                        .build();
            } else {
                return GeminiContent.GeminiPart.builder()
                        .inlineData(new GeminiBlob(pdfFile.mimeType(), pdfFile.base64Data()))
                        .build();
            }
        } else {
            throw new UnsupportedFeatureException("Unsupported content type: " + content.type());
        }
    }

    /**
     * Maps DetailLevel from ImageContent to GeminiMediaResolution.
     *
     * @param detailLevel the detail level from ImageContent
     * @return the corresponding GeminiMediaResolution, or null if detailLevel is null
     */
    private static GeminiMediaResolution toGeminiMediaResolution(ImageContent.DetailLevel detailLevel) {
        if (detailLevel == null) {
            return null;
        }
        return switch (detailLevel) {
            case LOW -> GeminiMediaResolution.of(GeminiMediaResolutionLevel.MEDIA_RESOLUTION_LOW);
            case MEDIUM -> GeminiMediaResolution.of(GeminiMediaResolutionLevel.MEDIA_RESOLUTION_MEDIUM);
            case HIGH -> GeminiMediaResolution.of(GeminiMediaResolutionLevel.MEDIA_RESOLUTION_HIGH);
            case ULTRA_HIGH -> GeminiMediaResolution.of(GeminiMediaResolutionLevel.MEDIA_RESOLUTION_ULTRA_HIGH);
            case AUTO -> GeminiMediaResolution.of(GeminiMediaResolutionLevel.MEDIA_RESOLUTION_UNSPECIFIED);
        };
    }

    static AiMessage fromGContentToAiMessage(
            @Nullable GeminiContent content, boolean includeCodeExecutionOutput, Boolean returnThinking) {
        if (content == null) {
            return fromGPartsToAiMessage(List.of(), includeCodeExecutionOutput, returnThinking);
        }
        AiMessage aiMessage = fromGPartsToAiMessage(content.parts(), includeCodeExecutionOutput, returnThinking);
        return withContentParts(aiMessage, content.rawParts(), returnThinking);
    }

    /**
     * Adds the parts of the response to the message (see {@link #CONTENT_PARTS_KEY}) when at least one of them carries
     * a thought signature, which Gemini needs back. The text of thought parts is left out when
     * {@code returnThinking} is {@code false}.
     */
    static AiMessage withContentParts(
            AiMessage aiMessage, @Nullable List<Map<String, Object>> rawParts, @Nullable Boolean returnThinking) {
        if (rawParts == null || rawParts.stream().noneMatch(PartsAndContentsMapper::hasThoughtSignature)) {
            return aiMessage;
        }
        boolean keepThoughtText = !Boolean.FALSE.equals(returnThinking);
        List<Map<String, Object>> storedParts = withoutThoughtText(rawParts, keepThoughtText);
        Map<String, Object> attributes = new HashMap<>(aiMessage.attributes());
        attributes.put(CONTENT_PARTS_KEY, toUnmodifiable(storedParts));
        attributes.put(CONTENT_PARTS_FINGERPRINT_KEY, fingerprint(aiMessage));
        return aiMessage.toBuilder().attributes(attributes).build();
    }

    private static boolean hasThoughtSignature(@Nullable Map<String, Object> part) {
        return part != null && part.get("thoughtSignature") != null;
    }

    /**
     * Removes the text of thought parts, unless {@code keepThoughtText} is {@code true}. A thought text part that
     * carries a thought signature stays in its position with an empty text; other thought text parts are left out.
     * Parts without text (for example, a function call marked as a thought) are kept as they are.
     */
    private static List<Map<String, Object>> withoutThoughtText(
            List<Map<String, Object>> parts, boolean keepThoughtText) {
        if (keepThoughtText) {
            return parts;
        }
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> part : parts) {
            if (part == null || !Boolean.TRUE.equals(part.get("thought")) || !part.containsKey("text")) {
                result.add(part);
            } else if (hasThoughtSignature(part)) {
                Map<String, Object> withoutText = new LinkedHashMap<>(part);
                withoutText.put("text", "");
                result.add(withoutText);
            }
        }
        return result;
    }

    static AiMessage fromGPartsToAiMessage(
            List<GeminiContent.GeminiPart> parts, boolean includeCodeExecutionOutput, Boolean returnThinking) {

        List<GeminiContent.GeminiPart> safeParts = Objects.requireNonNullElse(parts, List.of());
        StringBuilder fullText = new StringBuilder();
        List<String> thoughts = new ArrayList<>();
        List<String> thoughtSignatures = new ArrayList<>();
        List<GeminiFunctionCall> functionCalls = new ArrayList<>();
        List<Image> generatedImages = new ArrayList<>();

        for (GeminiContent.GeminiPart part : safeParts) {
            GeminiExecutableCode executableCode = part.executableCode();
            if (executableCode != null && includeCodeExecutionOutput) {
                fullText.append("Code executed:\n")
                        .append("```python\n")
                        .append(executableCode.code())
                        .append("\n```\n");
            }

            GeminiCodeExecutionResult codeExecutionResult = part.codeExecutionResult();
            if (codeExecutionResult != null && includeCodeExecutionOutput) {
                GeminiOutcome outcome = codeExecutionResult.outcome();

                if (outcome != GeminiOutcome.OUTCOME_OK) {
                    fullText.append("Code execution failed: **")
                            .append(outcome.name())
                            .append("**\n")
                            .append(part.text() != null ? part.text() : "");
                } else {
                    fullText.append("Output:\n")
                            .append("```\n")
                            .append(codeExecutionResult.output())
                            .append("```\n");
                }
            }

            String text = part.text();
            if (isNotNullOrEmpty(text)) {
                if (Boolean.TRUE.equals(part.isThought())) {
                    if (Boolean.TRUE.equals(returnThinking)) {
                        thoughts.add(text);
                    } else if (returnThinking == null) { // for backward compatibility
                        if (!fullText.isEmpty()) {
                            fullText.append("\n\n");
                        }
                        fullText.append(text);
                    }
                } else {
                    if (!fullText.isEmpty()) {
                        fullText.append("\n\n");
                    }
                    fullText.append(text);
                }
            }

            String thoughtSignature = part.thoughtSignature();
            if (Boolean.TRUE.equals(returnThinking) && isNotNullOrEmpty(thoughtSignature)) {
                thoughtSignatures.add(thoughtSignature);
            }

            if (part.functionCall() != null) {
                functionCalls.add(part.functionCall());
            }

            GeminiBlob inlineData = part.inlineData();
            if (inlineData != null
                    && inlineData.mimeType() != null
                    && inlineData.mimeType().startsWith("image/")
                    && inlineData.data() != null) {
                Image generatedImage = Image.builder()
                        .base64Data(inlineData.data())
                        .mimeType(inlineData.mimeType())
                        .build();
                generatedImages.add(generatedImage);
            }
        }

        String text = fullText.toString();
        String thinking = thoughts.stream().collect(joining("\n\n"));
        String thinkingSignature = thoughtSignatures.stream().collect(joining("\n\n"));

        Map<String, Object> attributes = new HashMap<>();
        if (isNotNullOrEmpty(thinkingSignature)) {
            attributes.put(THINKING_SIGNATURE_KEY, thinkingSignature);
        }
        if (!generatedImages.isEmpty()) {
            attributes.put(GENERATED_IMAGES_KEY, generatedImages);
        }

        return AiMessage.builder()
                .text(isNullOrEmpty(text) ? null : text)
                .thinking(isNullOrEmpty(thinking) ? null : thinking)
                .toolExecutionRequests(toToolExecutionRequests(functionCalls))
                .attributes(attributes.isEmpty() ? Map.of() : attributes)
                .build();
    }

    static List<GeminiContent> fromMessageToGContent(
            List<ChatMessage> messages, GeminiContent systemInstruction, boolean sendThinking) {
        return fromMessageToGContent(messages, systemInstruction, sendThinking, false);
    }

    static List<GeminiContent> fromMessageToGContent(
            List<ChatMessage> messages,
            GeminiContent systemInstruction,
            boolean sendThinking,
            boolean mediaResolutionPerPartEnabled) {
        return IntStream.range(0, messages.size())
                .mapToObj(index -> {
                    ChatMessage msg = messages.get(index);
                    switch (msg.type()) {
                        case SYSTEM:
                            SystemMessage systemMessage = (SystemMessage) msg;

                            if (systemInstruction != null) {
                                systemInstruction.addPart(GeminiContent.GeminiPart.builder()
                                        .text(systemMessage.text())
                                        .build());
                                return null;
                            }

                            if (isNotNullOrEmpty(systemMessage.text())) {
                                return new GeminiContent(
                                        List.of(GeminiContent.GeminiPart.builder()
                                                .text(systemMessage.text())
                                                .build()),
                                        GeminiRole.MODEL.toString());
                            }

                            return null;
                        case AI:
                            AiMessage aiMessage = (AiMessage) msg;

                            List<Map<String, Object>> contentParts = unchangedContentParts(aiMessage);
                            if (contentParts != null) {
                                return GeminiContent.fromRawParts(
                                        withoutThoughtText(
                                                withToolCallIds(contentParts, aiMessage.toolExecutionRequests()),
                                                sendThinking),
                                        GeminiRole.MODEL.toString());
                            }

                            List<GeminiContent.GeminiPart> parts = new ArrayList<>();

                            if (sendThinking && isNotNullOrEmpty(aiMessage.thinking())) {
                                parts.add(GeminiContent.GeminiPart.builder()
                                        .text(aiMessage.thinking())
                                        .thought(true)
                                        .build());
                            }

                            if (isNotNullOrEmpty(aiMessage.text())) {
                                parts.add(GeminiContent.GeminiPart.builder()
                                        .text(aiMessage.text())
                                        .build());
                            }

                            if (aiMessage.hasToolExecutionRequests()) {
                                String thoughtSignature = null;
                                if (sendThinking) {
                                    thoughtSignature = aiMessage.attribute(THINKING_SIGNATURE_KEY, String.class);
                                }
                                parts.addAll(toGeminiParts(aiMessage.toolExecutionRequests(), thoughtSignature));
                            }

                            return new GeminiContent(parts, GeminiRole.MODEL.toString());

                        case USER:
                            UserMessage userMessage = (UserMessage) msg;

                            return new GeminiContent(
                                    userMessage.contents().stream()
                                            .map(content -> fromContentToGPart(content, mediaResolutionPerPartEnabled))
                                            .collect(Collectors.toList()),
                                    GeminiRole.USER.toString());
                        case TOOL_EXECUTION_RESULT:
                            ToolExecutionResultMessage toolResultMessage = (ToolExecutionResultMessage) msg;
                            String functionName = resolveFunctionResponseName(messages, index, toolResultMessage);

                            if (!toolResultMessage.hasSingleText()) {
                                List<GeminiContent.GeminiPart> toolParts = new ArrayList<>();
                                Map<String, String> responseMap = new HashMap<>();
                                for (dev.langchain4j.data.message.Content content : toolResultMessage.contents()) {
                                    if (content instanceof TextContent textContent) {
                                        responseMap.put("response", textContent.text());
                                    } else if (content instanceof ImageContent imageContent) {
                                        toolParts.add(fromContentToGPart(imageContent, mediaResolutionPerPartEnabled));
                                    } else {
                                        throw new UnsupportedFeatureException(
                                                "Google AI Gemini does not support content type '" + content.type()
                                                        + "' in tool results.");
                                    }
                                }
                                if (responseMap.isEmpty()) {
                                    responseMap.put("response", "");
                                }
                                toolParts.add(
                                        0,
                                        GeminiContent.GeminiPart.builder()
                                                .functionResponse(new GeminiFunctionResponse(
                                                        toolResultMessage.id(), functionName, responseMap))
                                                .build());
                                return new GeminiContent(toolParts, GeminiRole.USER.toString());
                            }

                            return new GeminiContent(
                                    List.of(GeminiContent.GeminiPart.builder()
                                            .functionResponse(new GeminiFunctionResponse(
                                                    toolResultMessage.id(),
                                                    functionName,
                                                    Map.of("response", toolResultMessage.text())))
                                            .build()),
                                    GeminiRole.USER.toString());
                        default:
                            return null;
                    }
                })
                .filter(Objects::nonNull)
                .collect(Collectors.toList());
    }

    private static @Nullable String resolveFunctionResponseName(
            List<ChatMessage> messages, int index, ToolExecutionResultMessage result) {
        if (!isNullOrBlank(result.toolName())) {
            return result.toolName();
        }

        // Only consecutive tool results belong to the same model turn.
        int modelIndex = index - 1;
        while (modelIndex >= 0 && messages.get(modelIndex) instanceof ToolExecutionResultMessage) {
            modelIndex--;
        }
        if (modelIndex < 0 || !(messages.get(modelIndex) instanceof AiMessage aiMessage)) {
            return result.toolName();
        }

        List<ToolExecutionRequest> requests = aiMessage.toolExecutionRequests();
        if (!isNullOrBlank(result.id())) {
            for (ToolExecutionRequest request : requests) {
                if (result.id().equals(request.id()) && !isNullOrBlank(request.name())) {
                    return request.name();
                }
            }
        }

        int position = index - modelIndex - 1;
        if (position >= requests.size()) {
            return result.toolName();
        }
        ToolExecutionRequest request = requests.get(position);
        if (!isNullOrBlank(request.id())) {
            if (!isNullOrBlank(result.id())) {
                return result.toolName();
            }
            // An ID match elsewhere in this run takes precedence over position.
            for (int i = modelIndex + 1; i < messages.size(); i++) {
                if (!(messages.get(i) instanceof ToolExecutionResultMessage other)) {
                    break;
                }
                if (request.id().equals(other.id())) {
                    return result.toolName();
                }
            }
        }
        return isNullOrBlank(request.name()) ? result.toolName() : request.name();
    }

    /**
     * Returns the stored parts of the message (see {@link #CONTENT_PARTS_KEY}) if they can be sent back as they are,
     * or {@code null} when the message has no usable stored parts or was changed after it was received.
     */
    private static @Nullable List<Map<String, Object>> unchangedContentParts(AiMessage aiMessage) {
        if (!(aiMessage.attributes().get(CONTENT_PARTS_KEY) instanceof List<?> list)
                || list.isEmpty()
                || !fingerprint(aiMessage).equals(aiMessage.attributes().get(CONTENT_PARTS_FINGERPRINT_KEY))) {
            return null;
        }
        // a snapshot, so that the checked parts are the sent parts
        List<?> snapshot = (List<?>) toUnmodifiable(list);
        // the attribute is written only when a part carries a thought signature, so other values are not ours
        if (snapshot.stream()
                .noneMatch(element -> element instanceof Map<?, ?> map && map.get("thoughtSignature") != null)) {
            return null;
        }
        List<Map<String, Object>> contentParts = new ArrayList<>();
        List<GeminiContent.GeminiPart> parts = new ArrayList<>();
        try {
            for (Object element : snapshot) {
                if (!(element instanceof Map<?, ?> map) || !hasExpectedTypes(map)) {
                    return null;
                }
                @SuppressWarnings("unchecked")
                Map<String, Object> contentPart = (Map<String, Object>) map;
                contentParts.add(contentPart);
                parts.add(Json.toPart(contentPart));
            }
            return haveSameToolCalls(aiMessage, parts) ? contentParts : null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static boolean hasExpectedTypes(Map<?, ?> part) {
        for (Map.Entry<?, ?> entry : part.entrySet()) {
            if (!(entry.getKey() instanceof String key)) {
                return false;
            }
            Object value = entry.getValue();
            boolean expected =
                    switch (key) {
                        case "text", "thoughtSignature" -> value instanceof String;
                        case "thought" -> value instanceof Boolean;
                        case "functionCall" ->
                            value instanceof Map<?, ?> functionCall
                                    && functionCall.get("name") instanceof String
                                    && (functionCall.get("id") == null || functionCall.get("id") instanceof String)
                                    && (functionCall.get("args") == null || functionCall.get("args") instanceof Map);
                        default -> true;
                    };
            if (!expected) {
                return false;
            }
        }
        return true;
    }

    /**
     * The fingerprint of the text and thinking of the message (see {@link #CONTENT_PARTS_FINGERPRINT_KEY}). An empty
     * text or thinking counts as none. {@code langchain4j-google-genai} computes it in the same way, so that a
     * conversation can continue with either module.
     */
    static String fingerprint(AiMessage aiMessage) {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e); // every Java platform supports SHA-256
        }
        addToFingerprint(digest, aiMessage.text());
        addToFingerprint(digest, aiMessage.thinking());
        return HexFormat.of().formatHex(digest.digest());
    }

    private static void addToFingerprint(MessageDigest digest, @Nullable String value) {
        byte[] bytes = isNullOrEmpty(value) ? new byte[0] : value.getBytes(UTF_8);
        digest.update(ByteBuffer.allocate(Integer.BYTES).putInt(bytes.length).array());
        digest.update(bytes);
    }

    private static boolean haveSameToolCalls(AiMessage aiMessage, List<GeminiContent.GeminiPart> parts) {
        List<GeminiFunctionCall> functionCalls = parts.stream()
                .map(GeminiContent.GeminiPart::functionCall)
                .filter(Objects::nonNull)
                .toList();
        return haveSameToolCalls(aiMessage.toolExecutionRequests(), toToolExecutionRequests(functionCalls));
    }

    private static boolean haveSameToolCalls(List<ToolExecutionRequest> actual, List<ToolExecutionRequest> stored) {
        if (actual.size() != stored.size()) {
            return false;
        }
        for (int i = 0; i < actual.size(); i++) {
            ToolExecutionRequest a = actual.get(i);
            ToolExecutionRequest s = stored.get(i);
            if ((s.id() != null && !s.id().equals(a.id()))
                    || !Objects.equals(a.name(), s.name())
                    || !Objects.equals(normalizedArguments(a.arguments()), normalizedArguments(s.arguments()))) {
                return false;
            }
        }
        return true;
    }

    /**
     * Gives each stored function call without an id the id of the matching tool request of the message (for example
     * one generated by {@code langchain4j-google-genai} when Gemini sent no id), so that the call and its result carry
     * the same id.
     */
    private static List<Map<String, Object>> withToolCallIds(
            List<Map<String, Object>> parts, List<ToolExecutionRequest> toolExecutionRequests) {
        List<Map<String, Object>> result = new ArrayList<>();
        int toolCallIndex = 0;
        for (Map<String, Object> part : parts) {
            if (part != null && part.get("functionCall") instanceof Map<?, ?> functionCall) {
                String id = toolExecutionRequests.get(toolCallIndex++).id();
                if (functionCall.get("id") == null && id != null) {
                    Map<Object, Object> withId = new LinkedHashMap<>(functionCall);
                    withId.put("id", id);
                    Map<String, Object> partWithId = new LinkedHashMap<>(part);
                    partWithId.put("functionCall", withId);
                    result.add(partWithId);
                    continue;
                }
            }
            result.add(part);
        }
        return result;
    }

    private static @Nullable Object normalizedArguments(@Nullable String arguments) {
        if (isNullOrBlank(arguments)) {
            return null;
        }
        try {
            Object normalized = withoutNullEntries(fromJson(arguments, Map.class));
            return normalized == null || (normalized instanceof Map<?, ?> map && map.isEmpty()) ? null : normalized;
        } catch (RuntimeException e) {
            return arguments;
        }
    }

    /**
     * Removes map entries with a {@code null} value, at any depth: a tool argument set to {@code null} and a missing
     * one count as the same, because some JSON mappers leave out {@code null} values.
     */
    private static @Nullable Object withoutNullEntries(@Nullable Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<Object, Object> result = new LinkedHashMap<>();
            map.forEach((key, element) -> {
                if (element != null) {
                    result.put(key, withoutNullEntries(element));
                }
            });
            return result;
        }
        if (value instanceof List<?> list) {
            List<Object> result = new ArrayList<>();
            list.forEach(element -> result.add(withoutNullEntries(element)));
            return result;
        }
        return value;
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

    /**
     * Parses a data URI and returns a GeminiBlob with the extracted MIME type and base64 data.
     *
     * @param uri the data URI to parse (e.g., "data:image/png;base64,iVBORw0KG...")
     * @return a GeminiBlob containing the MIME type and base64 data
     * @throws IllegalArgumentException if the URI is not a valid data URI
     */
    private static GeminiBlob parseDataUri(URI uri) {
        String urlString = uri.toString();
        Matcher matcher = DATA_URI_PATTERN.matcher(urlString);

        if (matcher.matches()) {
            String mimeType = matcher.group(1);
            String base64Data = matcher.group(2);
            return new GeminiBlob(mimeType, base64Data);
        }

        throw new IllegalArgumentException("Invalid data URI format: " + urlString);
    }

    private static List<GeminiContent.GeminiPart> toGeminiParts(
            List<ToolExecutionRequest> toolExecutionRequests, String thoughtSignature) {
        List<GeminiContent.GeminiPart> geminiParts = new ArrayList<>();
        for (int i = 0; i < toolExecutionRequests.size(); i++) {
            ToolExecutionRequest toolExecutionRequest = toolExecutionRequests.get(i);
            boolean shouldAddThoughtSignature = i == 0 && isNotNullOrEmpty(thoughtSignature);
            GeminiContent.GeminiPart geminiPart = GeminiContent.GeminiPart.builder()
                    .functionCall(new GeminiFunctionCall(
                            toolExecutionRequest.id(),
                            toolExecutionRequest.name(),
                            fromJson(toolExecutionRequest.arguments(), Map.class)))
                    .thoughtSignature(shouldAddThoughtSignature ? thoughtSignature : null)
                    .build();
            geminiParts.add(geminiPart);
        }
        return geminiParts;
    }
}
