package dev.langchain4j.model.google.genai;

import static dev.langchain4j.data.message.AiMessage.GENERATED_AUDIO_KEY;
import static dev.langchain4j.data.message.AiMessage.GENERATED_IMAGES_KEY;
import static dev.langchain4j.internal.Exceptions.illegalArgument;
import static dev.langchain4j.internal.Utils.getOrDefault;
import static dev.langchain4j.internal.Utils.isNullOrBlank;
import static dev.langchain4j.internal.Utils.isNullOrEmpty;
import static java.util.Collections.unmodifiableList;
import static java.util.Collections.unmodifiableMap;

import com.google.genai.types.Blob;
import com.google.genai.types.Candidate;
import com.google.genai.types.CodeExecutionResult;
import com.google.genai.types.Content;
import com.google.genai.types.ExecutableCode;
import com.google.genai.types.FunctionCall;
import com.google.genai.types.FunctionResponse;
import com.google.genai.types.GenerateContentResponse;
import com.google.genai.types.Outcome;
import com.google.genai.types.Part;
import com.google.genai.types.Transcription;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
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
import dev.langchain4j.data.message.VideoContent;
import dev.langchain4j.data.pdf.PdfFile;
import dev.langchain4j.data.video.Video;
import dev.langchain4j.exception.UnsupportedFeatureException;
import dev.langchain4j.internal.Json;
import dev.langchain4j.internal.ProviderJson;
import dev.langchain4j.internal.ProviderJsonSpec;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.output.FinishReason;
import java.net.URI;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.jspecify.annotations.Nullable;

class GoogleGenAiContentMapper {

    private static final Map<String, String> EXTENSION_TO_MIME_TYPE = new HashMap<>();

    static {
        // image requirements
        // https://cloud.google.com/vertex-ai/generative-ai/docs/multimodal/image-understanding#image-requirements
        EXTENSION_TO_MIME_TYPE.put("avif", "image/avif");
        EXTENSION_TO_MIME_TYPE.put("bmp", "image/bmp");
        EXTENSION_TO_MIME_TYPE.put("gif", "image/gif");
        EXTENSION_TO_MIME_TYPE.put("jpe", "image/jpeg");
        EXTENSION_TO_MIME_TYPE.put("jpeg", "image/jpeg");
        EXTENSION_TO_MIME_TYPE.put("jpg", "image/jpeg");
        EXTENSION_TO_MIME_TYPE.put("png", "image/png");
        EXTENSION_TO_MIME_TYPE.put("svg", "image/svg+xml");
        EXTENSION_TO_MIME_TYPE.put("tif", "image/tiff");
        EXTENSION_TO_MIME_TYPE.put("tiff", "image/tiff");
        EXTENSION_TO_MIME_TYPE.put("webp", "image/webp");

        // audio requirements
        // https://cloud.google.com/vertex-ai/generative-ai/docs/multimodal/audio-understanding
        EXTENSION_TO_MIME_TYPE.put("mp3", "audio/mp3");
        EXTENSION_TO_MIME_TYPE.put("wav", "audio/wav");
        EXTENSION_TO_MIME_TYPE.put("aac", "audio/aac");
        EXTENSION_TO_MIME_TYPE.put("flac", "audio/flac");
        EXTENSION_TO_MIME_TYPE.put("m4a", "audio/m4a");
        EXTENSION_TO_MIME_TYPE.put("mpga", "audio/mpga");
        EXTENSION_TO_MIME_TYPE.put("opus", "audio/opus");
        EXTENSION_TO_MIME_TYPE.put("pcm", "audio/pcm");

        // video requirements
        // https://cloud.google.com/vertex-ai/generative-ai/docs/multimodal/video-understanding
        EXTENSION_TO_MIME_TYPE.put("mp4", "video/mp4");
        EXTENSION_TO_MIME_TYPE.put("mpeg", "video/mpeg");
        EXTENSION_TO_MIME_TYPE.put("mpg", "video/mpg");
        EXTENSION_TO_MIME_TYPE.put("mpegps", "video/mpegps");
        EXTENSION_TO_MIME_TYPE.put("mov", "video/mov");
        EXTENSION_TO_MIME_TYPE.put("avi", "video/avi");
        EXTENSION_TO_MIME_TYPE.put("flv", "video/x-flv");
        EXTENSION_TO_MIME_TYPE.put("webm", "video/webm");
        EXTENSION_TO_MIME_TYPE.put("wmv", "video/wmv");
        EXTENSION_TO_MIME_TYPE.put("3gpp", "video/3gpp");

        // document understanding
        // https://cloud.google.com/vertex-ai/generative-ai/docs/multimodal/document-understanding
        EXTENSION_TO_MIME_TYPE.put("pdf", "application/pdf");
        EXTENSION_TO_MIME_TYPE.put("txt", "text/plain");
        EXTENSION_TO_MIME_TYPE.put("log", "text/plain");
        EXTENSION_TO_MIME_TYPE.put("csv", "text/plain");
        EXTENSION_TO_MIME_TYPE.put("tsv", "text/plain");
        EXTENSION_TO_MIME_TYPE.put("xml", "text/plain");
        EXTENSION_TO_MIME_TYPE.put("json", "text/plain");
    }

    private static final Set<String> URL_SCHEMES_PASSED_ON = Set.of("gs", "http", "https");

    static final String URL_NOT_SUPPORTED = "Google GenAI does not support media given by this kind of URL"
            + " (only gs://, http:// and https:// URLs are passed on to Gemini). Create the content from a file or"
            + " from its bytes, for example ImageContent.from(Path, String), PdfFileContent.from(Path),"
            + " AudioContent.from(Path, String) or VideoContent.from(Path, String)";

    private static final Json.JsonCodec PROVIDER_JSON = ProviderJson.codec(ProviderJsonSpec.builder().build());

    private static final String SYSTEM_ROLE = "system";
    private static final String USER_ROLE = "user";
    private static final String MODEL_ROLE = "model";
    private static final String FUNCTION_ROLE = "function";

    // Signature of a part carrying a function call, keyed by the id of that function call.
    private static final String THOUGHT_SIGNATURE_KEY_PREFIX =
            "thought_signature_"; // do not change, will break backward compatibility!

    // Signature of the last part of a response that carries no function call.
    private static final String THOUGHT_SIGNATURE_KEY =
            "thought_signature"; // do not change, will break backward compatibility!

    // Built-in tool calls and responses, executed code and its result, as JSON in the order they were received.
    static final String SERVER_SIDE_TOOL_PARTS_KEY =
            "server_side_tool_parts"; // do not change, will break backward compatibility!

    /**
     * Every part of the response, in order, exactly as returned by Gemini (as plain maps with the field names of the
     * API). Gemini needs each thought signature back in the part that carried it, so these parts are sent back as
     * they are, as long as the text, thinking and tool calls of the message were not changed. The same attribute, in
     * the same format, is used by {@code langchain4j-google-ai-gemini}.
     */
    static final String CONTENT_PARTS_KEY = "content_parts"; // do not change, will break backward compatibility!

    static Content toSystemInstruction(List<ChatMessage> messages) {
        String systemInstructions = messages.stream()
                .filter(m -> m instanceof SystemMessage)
                .map(m -> ((SystemMessage) m).text())
                .collect(Collectors.joining("\n"));

        if (systemInstructions.isEmpty()) {
            return null;
        }

        return Content.builder()
                .role(SYSTEM_ROLE)
                .parts(Part.builder().text(systemInstructions).build())
                .build();
    }

    static List<Content> toContents(List<ChatMessage> messages) {
        return toContents(messages, false);
    }

    static List<Content> toContents(List<ChatMessage> messages, boolean sendThinking) {
        List<Content> contents = new ArrayList<>();
        List<Part> currentFunctionParts = new ArrayList<>();

        for (ChatMessage message : messages) {
            if (message instanceof SystemMessage) {
                continue;
            }

            if (message instanceof ToolExecutionResultMessage toolMsg) {
                List<Part> extraParts = new ArrayList<>();
                Map<String, Object> responseMap = new HashMap<>();

                if (toolMsg.hasSingleText()) {
                    responseMap.put("result", toolMsg.text());
                } else {
                    List<String> texts = new ArrayList<>();
                    for (dev.langchain4j.data.message.Content content : toolMsg.contents()) {
                        if (content instanceof TextContent textContent) {
                            texts.add(textContent.text());
                        } else if (content instanceof ImageContent imageContent) {
                            extraParts.add(map(imageContent));
                        } else {
                            throw new UnsupportedFeatureException(
                                    "Google Gen AI currently does not support non-text content type '" + content.type()
                                            + "' in tool execution results");
                        }
                    }
                    responseMap.put("result", String.join("\n", texts));
                }

                FunctionResponse.Builder funcRespBuilder =
                        FunctionResponse.builder().name(toolMsg.toolName()).response(responseMap);

                if (toolMsg.id() != null) {
                    funcRespBuilder.id(toolMsg.id());
                }

                currentFunctionParts.add(
                        Part.builder().functionResponse(funcRespBuilder.build()).build());
                currentFunctionParts.addAll(extraParts);
            } else {
                if (!currentFunctionParts.isEmpty()) {
                    contents.add(Content.builder()
                            .role(USER_ROLE)
                            .parts(currentFunctionParts)
                            .build());
                    currentFunctionParts = new ArrayList<>();
                }
                contents.add(toContent(message, sendThinking));
            }
        }

        if (!currentFunctionParts.isEmpty()) {
            contents.add(Content.builder()
                    .role(USER_ROLE)
                    .parts(currentFunctionParts)
                    .build());
        }

        return contents;
    }

    static Content toContent(ChatMessage message) {
        return toContent(message, false);
    }

    static Content toContent(ChatMessage message, boolean sendThinking) {
        if (message instanceof UserMessage userMessage) {
            return Content.builder().role(USER_ROLE).parts(toParts(userMessage)).build();

        } else if (message instanceof AiMessage aiMsg) {
            List<Part> contentParts = unchangedContentParts(aiMsg, sendThinking);
            if (contentParts != null) {
                return Content.builder().role(MODEL_ROLE).parts(contentParts).build();
            }
            List<Part> parts = new ArrayList<>();
            if (sendThinking && !isNullOrEmpty(aiMsg.thinking())) {
                parts.add(Part.builder().text(aiMsg.thinking()).thought(true).build());
            }
            List<?> serverSideToolParts = aiMsg.attribute(SERVER_SIDE_TOOL_PARTS_KEY, List.class);
            if (serverSideToolParts != null) {
                for (Object serverSideToolPart : serverSideToolParts) {
                    if (serverSideToolPart instanceof String jsonPart) {
                        parts.add(Part.fromJson(jsonPart));
                    }
                }
            }
            if (aiMsg.text() != null) {
                Part.Builder textPartBuilder = Part.builder().text(aiMsg.text());
                if (sendThinking) {
                    String textSignature = aiMsg.attribute(THOUGHT_SIGNATURE_KEY, String.class);
                    if (textSignature != null) {
                        textPartBuilder.thoughtSignature(Base64.getDecoder().decode(textSignature));
                    }
                }
                parts.add(textPartBuilder.build());
            }
            if (aiMsg.toolExecutionRequests() != null) {
                for (ToolExecutionRequest req : aiMsg.toolExecutionRequests()) {
                    Map<String, Object> args = new HashMap<>();
                    if (req.arguments() != null && !req.arguments().isEmpty()) {
                        args = Json.fromJson(req.arguments(), Map.class);
                    }
                    FunctionCall.Builder fcBuilder =
                            FunctionCall.builder().name(req.name()).args(args);

                    if (req.id() != null) {
                        fcBuilder.id(req.id());
                    }

                    Part.Builder partBuilder = Part.builder().functionCall(fcBuilder.build());

                    if (req.id() != null) {
                        String sigBase64 = aiMsg.attribute(THOUGHT_SIGNATURE_KEY_PREFIX + req.id(), String.class);
                        if (sigBase64 != null) {
                            partBuilder.thoughtSignature(Base64.getDecoder().decode(sigBase64));
                        }
                    }

                    parts.add(partBuilder.build());
                }
            }
            return Content.builder().role(MODEL_ROLE).parts(parts).build();
        }
        throw new IllegalArgumentException("Unknown message type: " + message.type());
    }

    static ChatResponse toChatResponse(GenerateContentResponse response, String modelName) {
        return toChatResponse(response, modelName, false);
    }

    private static GoogleGenAiTokenUsage toTokenUsage(GenerateContentResponse response) {
        return response.usageMetadata()
                .map(meta -> {
                    int promptTokenCount = meta.promptTokenCount().orElse(0);
                    int candidatesTokenCount = meta.candidatesTokenCount().orElse(0);
                    Integer toolUsePromptTokenCount =
                            meta.toolUsePromptTokenCount().orElse(null);
                    Integer thoughtsTokenCount = meta.thoughtsTokenCount().orElse(null);
                    return GoogleGenAiTokenUsage.builder()
                            .inputTokenCount(promptTokenCount)
                            .outputTokenCount(candidatesTokenCount)
                            .totalTokenCount(meta.totalTokenCount()
                                    .orElse(promptTokenCount
                                            + candidatesTokenCount
                                            + getOrDefault(toolUsePromptTokenCount, 0)
                                            + getOrDefault(thoughtsTokenCount, 0)))
                            .cachedContentTokenCount(
                                    meta.cachedContentTokenCount().orElse(null))
                            .thoughtsTokenCount(thoughtsTokenCount)
                            .toolUsePromptTokenCount(toolUsePromptTokenCount)
                            .initialPromptTokenCount(
                                    meta.initialPromptTokenCount().orElse(null))
                            .build();
                })
                .orElse(GoogleGenAiTokenUsage.builder()
                        .inputTokenCount(0)
                        .outputTokenCount(0)
                        .totalTokenCount(0)
                        .build());
    }

    static ChatResponse toChatResponse(GenerateContentResponse response, String modelName, boolean returnThinking) {
        return toChatResponse(response, modelName, returnThinking, false);
    }

    static ChatResponse toChatResponse(
            GenerateContentResponse response,
            String modelName,
            boolean returnThinking,
            boolean includeCodeExecutionOutput) {
        return toChatResponse(response, modelName, returnThinking, includeCodeExecutionOutput, "");
    }

    static ChatResponse toChatResponse(
            GenerateContentResponse response,
            String modelName,
            boolean returnThinking,
            boolean includeCodeExecutionOutput,
            CharSequence precedingText) {
        List<Candidate> candidates = response.candidates().orElse(List.of());
        GoogleGenAiTokenUsage usage = toTokenUsage(response);

        if (candidates.isEmpty()) {
            return ChatResponse.builder()
                    .aiMessage(AiMessage.from("Empty response"))
                    .metadata(GoogleGenAiChatResponseMetadata.builder()
                            .modelName(modelName)
                            .tokenUsage(usage)
                            .finishReason(FinishReason.OTHER)
                            .build())
                    .build();
        }

        Candidate candidate = candidates.get(0);
        Content content = candidate.content().orElse(null);

        StringBuilder textBuilder = new StringBuilder();
        StringBuilder thinkingBuilder = new StringBuilder();
        List<ToolExecutionRequest> toolRequests = new ArrayList<>();
        Map<String, Object> attributes = new HashMap<>();
        List<Image> generatedImages = new ArrayList<>();
        List<Audio> generatedAudio = new ArrayList<>();
        List<String> serverSideToolParts = new ArrayList<>();

        if (content != null) {
            List<Part> parts = content.parts().orElse(List.of());
            for (Part part : parts) {
                if (isServerSideToolPart(part) && !(includeCodeExecutionOutput && isCodeExecutionPart(part))) {
                    serverSideToolParts.add(part.toJson());
                }

                if (part.text().isPresent()) {
                    if (part.thought().orElse(false)) {
                        if (returnThinking) {
                            thinkingBuilder.append(part.text().get());
                        }
                    } else {
                        textBuilder.append(part.text().get());
                    }
                } else if (part.audioTranscription().isPresent()) {
                    appendTranscription(textBuilder, part.audioTranscription().get());
                }

                if (includeCodeExecutionOutput) {
                    part.executableCode().ifPresent(code -> appendExecutableCode(textBuilder, precedingText, code));
                    part.codeExecutionResult()
                            .ifPresent(result -> appendCodeExecutionResult(textBuilder, precedingText, result));
                }

                if (part.functionCall().isPresent()) {
                    FunctionCall fc = part.functionCall().get();
                    String fnName = fc.name().orElseThrow();
                    Map<String, Object> args = fc.args().orElse(Map.of());
                    String jsonArgs;
                    jsonArgs = Json.toJson(args);
                    String id = fc.id().orElseGet(() -> UUID.randomUUID().toString());

                    if (part.thoughtSignature().isPresent()) {
                        byte[] sig = part.thoughtSignature().get();
                        attributes.put(
                                THOUGHT_SIGNATURE_KEY_PREFIX + id,
                                Base64.getEncoder().encodeToString(sig));
                    }

                    toolRequests.add(ToolExecutionRequest.builder()
                            .id(id)
                            .name(fnName)
                            .arguments(jsonArgs)
                            .build());
                }

                toGeneratedImage(part).ifPresent(generatedImages::add);
                toGeneratedAudio(part).ifPresent(generatedAudio::add);
            }

            if (!parts.isEmpty()) {
                Part lastPart = parts.get(parts.size() - 1);
                if (lastPart.functionCall().isEmpty()
                        && !isServerSideToolPart(lastPart)
                        && lastPart.thoughtSignature().isPresent()) {
                    attributes.put(
                            THOUGHT_SIGNATURE_KEY,
                            Base64.getEncoder()
                                    .encodeToString(lastPart.thoughtSignature().get()));
                }
            }

            if (!generatedImages.isEmpty()) {
                attributes.put(GENERATED_IMAGES_KEY, generatedImages);
            }
            if (!generatedAudio.isEmpty()) {
                attributes.put(GENERATED_AUDIO_KEY, generatedAudio);
            }
            if (!serverSideToolParts.isEmpty()) {
                attributes.put(SERVER_SIDE_TOOL_PARTS_KEY, serverSideToolParts);
            }
        }

        String text = textBuilder.toString();
        AiMessage.Builder aiMessageBuilder = AiMessage.builder();

        if (!toolRequests.isEmpty() && !isNullOrEmpty(text)) {
            aiMessageBuilder.text(text);
            aiMessageBuilder.toolExecutionRequests(toolRequests);
        } else if (!toolRequests.isEmpty()) {
            aiMessageBuilder.toolExecutionRequests(toolRequests);
        } else {
            aiMessageBuilder.text(text);
        }

        if (thinkingBuilder.length() > 0) {
            aiMessageBuilder.thinking(thinkingBuilder.toString());
        }

        if (!attributes.isEmpty()) {
            aiMessageBuilder.attributes(attributes);
        }
        AiMessage aiMessage = withContentParts(aiMessageBuilder.build(), partsOf(content), returnThinking);

        FinishReason finishReason = !toolRequests.isEmpty()
                ? FinishReason.TOOL_EXECUTION
                : candidate
                        .finishReason()
                        .map(GoogleGenAiContentMapper::mapFinishReason)
                        .orElse(FinishReason.STOP);

        GoogleGenAiChatResponseMetadata metadata = GoogleGenAiChatResponseMetadata.builder()
                .modelName(modelName)
                .tokenUsage(usage)
                .finishReason(finishReason)
                .rawResponse(response)
                .build();

        return ChatResponse.builder().aiMessage(aiMessage).metadata(metadata).build();
    }

    static List<Part> partsOf(GenerateContentResponse response) {
        return partsOf(response.candidates()
                .flatMap(candidates -> candidates.stream().findFirst())
                .flatMap(Candidate::content)
                .orElse(null));
    }

    private static List<Part> partsOf(@Nullable Content content) {
        return content == null ? List.of() : content.parts().orElse(List.of());
    }

    /**
     * Adds the parts of the response to the message (see {@link #CONTENT_PARTS_KEY}) when at least one of them carries
     * a thought signature, which Gemini needs back. The text of thought parts is left out unless
     * {@code returnThinking} is {@code true}.
     */
    static AiMessage withContentParts(AiMessage aiMessage, List<Part> parts, boolean returnThinking) {
        if (parts.stream().noneMatch(part -> part.thoughtSignature().isPresent())) {
            return aiMessage;
        }
        List<Map<String, Object>> partMaps = new ArrayList<>();
        for (Part part : parts) {
            @SuppressWarnings("unchecked")
            Map<String, Object> partMap = PROVIDER_JSON.fromJson(part.toJson(), Map.class);
            partMaps.add(partMap);
        }
        Map<String, Object> attributes = new HashMap<>(aiMessage.attributes());
        attributes.put(CONTENT_PARTS_KEY, toUnmodifiable(withoutThoughtText(partMaps, returnThinking)));
        return aiMessage.toBuilder().attributes(attributes).build();
    }

    private static boolean hasThoughtSignature(@Nullable Map<String, Object> partMap) {
        return partMap != null && partMap.get("thoughtSignature") != null;
    }

    /**
     * Removes the text of thought parts, unless {@code keepThoughtText} is {@code true}. A thought text part that
     * carries a thought signature stays in its position with an empty text; other thought text parts are left out.
     * Parts without text (for example, a function call marked as a thought) are kept as they are.
     */
    private static List<Map<String, Object>> withoutThoughtText(
            List<Map<String, Object>> partMaps, boolean keepThoughtText) {
        if (keepThoughtText) {
            return partMaps;
        }
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> partMap : partMaps) {
            if (partMap == null || !Boolean.TRUE.equals(partMap.get("thought")) || !partMap.containsKey("text")) {
                result.add(partMap);
            } else if (hasThoughtSignature(partMap)) {
                Map<String, Object> withoutText = new LinkedHashMap<>(partMap);
                withoutText.put("text", "");
                result.add(withoutText);
            }
        }
        return result;
    }

    /**
     * Returns the stored parts of the message (see {@link #CONTENT_PARTS_KEY}) ready to be sent back, or {@code null}
     * when the message has no usable stored parts or was changed after it was received.
     */
    private static @Nullable List<Part> unchangedContentParts(AiMessage aiMessage, boolean sendThinking) {
        if (!(aiMessage.attributes().get(CONTENT_PARTS_KEY) instanceof List<?> list) || list.isEmpty()) {
            return null;
        }
        // a snapshot, so that the checked parts are the sent parts
        List<?> snapshot = (List<?>) toUnmodifiable(list);
        // the attribute is written only when a part carries a thought signature, so other values are not ours
        if (snapshot.stream().noneMatch(element -> element instanceof Map<?, ?> map && map.get("thoughtSignature") != null)) {
            return null;
        }
        List<Map<String, Object>> partMaps = new ArrayList<>();
        List<Part> parts = new ArrayList<>();
        try {
            for (Object element : snapshot) {
                if (!(element instanceof Map<?, ?> map) || !hasExpectedTypes(map)) {
                    return null;
                }
                @SuppressWarnings("unchecked")
                Map<String, Object> partMap = (Map<String, Object>) map;
                partMaps.add(partMap);
                parts.add(toPart(partMap));
            }
            if (!isUnchanged(aiMessage, parts)) {
                return null;
            }
            List<Part> result = new ArrayList<>();
            for (Map<String, Object> partMap :
                    withoutThoughtText(withToolCallIds(partMaps, aiMessage.toolExecutionRequests()), sendThinking)) {
                result.add(toPart(partMap));
            }
            return result;
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static Part toPart(Map<String, Object> partMap) {
        return Part.fromJson(PROVIDER_JSON.toJson(partMap));
    }

    private static boolean hasExpectedTypes(Map<?, ?> partMap) {
        for (Map.Entry<?, ?> entry : partMap.entrySet()) {
            if (!(entry.getKey() instanceof String key)) {
                return false;
            }
            Object value = entry.getValue();
            boolean expected =
                    switch (key) {
                        case "text", "thoughtSignature" -> value instanceof String;
                        case "thought" -> value instanceof Boolean;
                        case "functionCall" -> value instanceof Map<?, ?> functionCall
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
     * Gives each stored function call without an id the id of the matching tool request of the message (Gemini does
     * not always send ids, and an id is then generated), so that the call and its result carry the same id.
     */
    private static List<Map<String, Object>> withToolCallIds(
            List<Map<String, Object>> partMaps, List<ToolExecutionRequest> toolExecutionRequests) {
        List<Map<String, Object>> result = new ArrayList<>();
        int toolCallIndex = 0;
        for (Map<String, Object> partMap : partMaps) {
            if (partMap.get("functionCall") instanceof Map<?, ?> functionCall) {
                String id = toolExecutionRequests.get(toolCallIndex++).id();
                if (functionCall.get("id") == null && id != null) {
                    Map<Object, Object> withId = new LinkedHashMap<>(functionCall);
                    withId.put("id", id);
                    Map<String, Object> partWithId = new LinkedHashMap<>(partMap);
                    partWithId.put("functionCall", withId);
                    result.add(partWithId);
                    continue;
                }
            }
            result.add(partMap);
        }
        return result;
    }

    /**
     * Checks that the text, thinking and tool calls of the message are still what the stored parts give. The text
     * and thinking are compared with every way a response could have been mapped: with or without the code execution
     * output, with or without the thinking, and as {@code langchain4j-google-ai-gemini} maps them. Line breaks are
     * ignored, because they depend on how the parts were joined: in one response or in a stream, and by which module.
     */
    private static boolean isUnchanged(AiMessage aiMessage, List<Part> parts) {
        List<FunctionCall> functionCalls =
                parts.stream().flatMap(part -> part.functionCall().stream()).toList();
        if (!haveSameToolCalls(aiMessage.toolExecutionRequests(), functionCalls)) {
            return false;
        }
        GenerateContentResponse response = GenerateContentResponse.builder()
                .candidates(Candidate.builder()
                        .content(Content.builder().role(MODEL_ROLE).parts(parts).build())
                        .build())
                .build();
        for (boolean includeCodeExecutionOutput : new boolean[] {false, true}) {
            for (boolean returnThinking : new boolean[] {false, true}) {
                AiMessage fromResponse = toChatResponse(response, null, returnThinking, includeCodeExecutionOutput)
                        .aiMessage();
                if (hasSameTextAndThinking(aiMessage, fromResponse.text(), fromResponse.thinking())) {
                    return true;
                }
            }
        }
        return isUnchangedAsMappedByGoogleAiGemini(aiMessage, parts);
    }

    private static boolean isUnchangedAsMappedByGoogleAiGemini(AiMessage aiMessage, List<Part> parts) {
        List<String> texts = new ArrayList<>();
        List<String> thoughts = new ArrayList<>();
        List<String> textsAndThoughts = new ArrayList<>();
        for (Part part : parts) {
            String text = part.text().orElse("");
            if (text.isEmpty()) {
                continue;
            }
            (part.thought().orElse(false) ? thoughts : texts).add(text);
            textsAndThoughts.add(text);
        }
        String text = emptyToNull(String.join("\n\n", texts));
        String thinking = emptyToNull(String.join("\n\n", thoughts));
        return hasSameTextAndThinking(aiMessage, text, thinking)
                || hasSameTextAndThinking(aiMessage, text, null)
                || hasSameTextAndThinking(aiMessage, emptyToNull(String.join("\n\n", textsAndThoughts)), null);
    }

    private static boolean hasSameTextAndThinking(
            AiMessage aiMessage, @Nullable String text, @Nullable String thinking) {
        return Objects.equals(withoutLineBreaks(aiMessage.text()), withoutLineBreaks(text))
                && Objects.equals(withoutLineBreaks(aiMessage.thinking()), withoutLineBreaks(thinking));
    }

    private static @Nullable String withoutLineBreaks(@Nullable String text) {
        return emptyToNull(text == null ? null : text.replace("\n", ""));
    }

    private static @Nullable String emptyToNull(@Nullable String text) {
        return isNullOrEmpty(text) ? null : text;
    }

    private static boolean haveSameToolCalls(List<ToolExecutionRequest> requests, List<FunctionCall> functionCalls) {
        if (requests.size() != functionCalls.size()) {
            return false;
        }
        for (int i = 0; i < requests.size(); i++) {
            ToolExecutionRequest request = requests.get(i);
            FunctionCall functionCall = functionCalls.get(i);
            if ((functionCall.id().isPresent() && !functionCall.id().get().equals(request.id()))
                    || !Objects.equals(functionCall.name().orElse(null), request.name())
                    || !Objects.equals(
                            normalizedArguments(PROVIDER_JSON.toJson(functionCall.args().orElse(Map.of()))),
                            normalizedArguments(request.arguments()))) {
                return false;
            }
        }
        return true;
    }

    private static @Nullable Object normalizedArguments(@Nullable String arguments) {
        if (isNullOrBlank(arguments)) {
            return null;
        }
        try {
            Object normalized = withoutNullEntries(PROVIDER_JSON.fromJson(arguments, Object.class));
            return normalized instanceof Map<?, ?> map && map.isEmpty() ? null : normalized;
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

    private static boolean isServerSideToolPart(Part part) {
        return part.toolCall().isPresent() || part.toolResponse().isPresent() || isCodeExecutionPart(part);
    }

    private static boolean isCodeExecutionPart(Part part) {
        return part.executableCode().isPresent() || part.codeExecutionResult().isPresent();
    }

    /**
     * Reads an image the model generated into the given part. Only image blobs are picked up, which is
     * what {@code PartsAndContentsMapper} does in {@code langchain4j-google-ai-gemini}; any other inline
     * data is left alone.
     */
    private static Optional<Image> toGeneratedImage(Part part) {
        if (part.inlineData().isEmpty()) {
            return Optional.empty();
        }
        Blob blob = part.inlineData().get();
        if (blob.mimeType().isEmpty()
                || !blob.mimeType().get().startsWith("image/")
                || blob.data().isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(Image.builder()
                .base64Data(Base64.getEncoder().encodeToString(blob.data().get()))
                .mimeType(blob.mimeType().get())
                .build());
    }

    /**
     * Reads audio the model generated (e.g. text-to-speech output) from the given part.
     * Only {@code audio/*} blobs are picked up and stored under {@link AiMessage#GENERATED_AUDIO_KEY}.
     */
    private static Optional<Audio> toGeneratedAudio(Part part) {
        if (part.inlineData().isEmpty()) {
            return Optional.empty();
        }
        Blob blob = part.inlineData().get();
        if (blob.mimeType().isEmpty()
                || !blob.mimeType().get().startsWith("audio/")
                || blob.data().isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(Audio.builder()
                .base64Data(Base64.getEncoder().encodeToString(blob.data().get()))
                .mimeType(blob.mimeType().get())
                .build());
    }

    private static void appendExecutableCode(
            StringBuilder textBuilder, CharSequence precedingText, ExecutableCode executableCode) {
        String language = executableCode
                .language()
                .map(Object::toString)
                .filter(name -> !name.equals("LANGUAGE_UNSPECIFIED"))
                .map(name -> name.toLowerCase(Locale.ROOT))
                .orElse("python");
        separateFromPrecedingText(textBuilder, precedingText);
        textBuilder.append("Code executed:\n");
        appendCodeBlock(textBuilder, language, executableCode.code().orElse(""));
    }

    private static void appendCodeExecutionResult(
            StringBuilder textBuilder, CharSequence precedingText, CodeExecutionResult result) {
        Optional<Outcome> outcome = result.outcome();
        String output = result.output().orElse("");
        if (outcome.map(value -> value.knownEnum() == Outcome.Known.OUTCOME_OK).orElse(false)) {
            if (!output.isEmpty()) {
                separateFromPrecedingText(textBuilder, precedingText);
                textBuilder.append("Output:\n");
                appendCodeBlock(textBuilder, "", output);
            }
            return;
        }
        separateFromPrecedingText(textBuilder, precedingText);
        textBuilder
                .append("Code execution failed: **")
                .append(outcome.map(Object::toString).orElse("OUTCOME_UNSPECIFIED"))
                .append("**\n");
        if (!output.isEmpty()) {
            appendCodeBlock(textBuilder, "", output);
        } else {
            textBuilder.append('\n');
        }
    }

    private static void separateFromPrecedingText(StringBuilder textBuilder, CharSequence precedingText) {
        CharSequence preceding = textBuilder.length() > 0 ? textBuilder : precedingText;
        int length = preceding.length();
        if (length == 0
                || (length > 1 && preceding.charAt(length - 1) == '\n' && preceding.charAt(length - 2) == '\n')) {
            return;
        }
        textBuilder.append(preceding.charAt(length - 1) == '\n' ? "\n" : "\n\n");
    }

    private static void appendCodeBlock(StringBuilder textBuilder, String language, String content) {
        String fence = "`".repeat(Math.max(3, longestBacktickRun(content) + 1));
        textBuilder.append(fence).append(language).append('\n').append(content);
        if (!content.endsWith("\n")) {
            textBuilder.append('\n');
        }
        textBuilder.append(fence).append("\n\n");
    }

    private static int longestBacktickRun(String content) {
        int longest = 0;
        int current = 0;
        for (int i = 0; i < content.length(); i++) {
            current = content.charAt(i) == '`' ? current + 1 : 0;
            longest = Math.max(longest, current);
        }
        return longest;
    }

    private static void appendTranscription(StringBuilder textBuilder, Transcription transcription) {
        String text = transcription
                .text()
                .orElseGet(() -> transcription.words().orElse(List.of()).stream()
                        .map(word -> word.word().orElse(""))
                        .filter(word -> !word.isEmpty())
                        .collect(Collectors.joining(" ")));
        if (text.isEmpty()) {
            return;
        }
        boolean needsSeparator = textBuilder.length() > 0
                && !Character.isWhitespace(textBuilder.charAt(textBuilder.length() - 1))
                && !Character.isWhitespace(text.charAt(0));
        if (needsSeparator) {
            textBuilder.append(' ');
        }
        textBuilder.append(text);
    }

    private static List<Part> toParts(UserMessage userMessage) {
        return userMessage.contents().stream()
                .map(GoogleGenAiContentMapper::map)
                .collect(Collectors.toList());
    }

    private static Part map(dev.langchain4j.data.message.Content content) {
        if (content instanceof TextContent textContent) {
            return Part.builder().text(textContent.text()).build();
        } else if (content instanceof ImageContent imageContent) {
            Image image = imageContent.image();
            return getPart(image.url(), image.mimeType(), image.base64Data(), null);
        } else if (content instanceof AudioContent audioContent) {
            Audio audio = audioContent.audio();
            return getPart(audio.url(), audio.mimeType(), audio.base64Data(), audio.binaryData());
        } else if (content instanceof VideoContent videoContent) {
            Video video = videoContent.video();
            return getPart(video.url(), video.mimeType(), video.base64Data(), null);
        } else if (content instanceof PdfFileContent pdfFileContent) {
            PdfFile pdfFile = pdfFileContent.pdfFile();
            return getPart(pdfFile.url(), pdfFile.mimeType(), pdfFile.base64Data(), null);
        } else {
            throw illegalArgument("Unknown content type: " + content);
        }
    }

    private static Part getPart(URI url, String mimeType, String base64data, byte[] binaryData) {
        if (binaryData == null && base64data == null && url != null) {
            if (url.getScheme() == null || !URL_SCHEMES_PASSED_ON.contains(url.getScheme().toLowerCase(Locale.ROOT))) {
                throw new UnsupportedFeatureException(URL_NOT_SUPPORTED);
            }
            return fromMimeTypeAndData(getOrDefault(mimeType, () -> detectMimeType(url)), url);
        }
        String effectiveMimeType = url == null ? mimeType : getOrDefault(mimeType, () -> detectMimeType(url));
        if (binaryData != null) {
            return fromMimeTypeAndData(effectiveMimeType, binaryData);
        }
        return fromMimeTypeAndData(effectiveMimeType, Base64.getDecoder().decode(base64data));
    }

    static String detectMimeType(URI url) {
        String[] pathParts = url.getPath().split("\\.");
        if (pathParts.length > 1) {
            String extension = pathParts[pathParts.length - 1].toLowerCase(Locale.ROOT);
            String mimeType = EXTENSION_TO_MIME_TYPE.get(extension);
            if (mimeType != null) {
                return mimeType;
            }
        }
        throw illegalArgument("Unable to detect the MIME type of '%s'. Please provide it explicitly.", url);
    }

    static Part fromMimeTypeAndData(String mimeType, byte[] bytes) {
        return Part.fromBytes(bytes, mimeType);
    }

    static Part fromMimeTypeAndData(String mimeType, URI uri) {
        return Part.fromUri(uri.toString(), mimeType);
    }

    static FinishReason mapFinishReason(com.google.genai.types.FinishReason finishReason) {
        if (finishReason == null) {
            return FinishReason.OTHER;
        }

        com.google.genai.types.FinishReason.Known known = finishReason.knownEnum();
        if (known == null) {
            return FinishReason.OTHER;
        }

        switch (known) {
            case STOP:
                return FinishReason.STOP;
            case MAX_TOKENS:
                return FinishReason.LENGTH;
            case SAFETY:
            case RECITATION:
            case BLOCKLIST:
            case PROHIBITED_CONTENT:
            case SPII:
            case IMAGE_SAFETY:
            case IMAGE_PROHIBITED_CONTENT:
            case IMAGE_RECITATION:
            case ESCALATION:
            case MODEL_ARMOR:
                return FinishReason.CONTENT_FILTER;
            case TOO_MANY_TOOL_CALLS:
            default:
                return FinishReason.OTHER;
        }
    }

    private GoogleGenAiContentMapper() {}
}
