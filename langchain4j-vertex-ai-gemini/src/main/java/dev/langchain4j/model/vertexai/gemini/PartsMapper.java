package dev.langchain4j.model.vertexai.gemini;

import static com.google.cloud.vertexai.generativeai.PartMaker.fromMimeTypeAndData;
import static dev.langchain4j.internal.Exceptions.illegalArgument;
import static dev.langchain4j.internal.Utils.getOrDefault;
import static java.util.Collections.singletonList;

import com.google.cloud.vertexai.api.FunctionResponse;
import com.google.cloud.vertexai.api.Part;
import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import com.google.gson.Strictness;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.Struct;
import com.google.protobuf.Value;
import com.google.protobuf.util.JsonFormat;
import dev.langchain4j.data.audio.Audio;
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
import dev.langchain4j.data.video.Video;
import dev.langchain4j.exception.UnsupportedFeatureException;
import java.io.StringReader;
import java.net.URI;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

class PartsMapper {

    private static final Map<String, String> EXTENSION_TO_MIME_TYPE = new HashMap<>();

    private static final Set<String> URL_SCHEMES_PASSED_ON = Set.of("gs", "http", "https");

    static final String URL_NOT_SUPPORTED = "Vertex AI Gemini does not support media given by this kind of URL"
            + " (only gs://, http:// and https:// URLs are passed on to Vertex AI). Create the content from a file or"
            + " from its bytes, for example ImageContent.from(Path, String), PdfFileContent.from(Path),"
            + " AudioContent.from(Path, String) or VideoContent.from(Path, String)";

    static {
        // see image requirements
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

        // see audio requirements
        // https://cloud.google.com/vertex-ai/generative-ai/docs/multimodal/audio-understanding
        EXTENSION_TO_MIME_TYPE.put("mp3", "audio/mp3");
        EXTENSION_TO_MIME_TYPE.put("wav", "audio/wav");
        EXTENSION_TO_MIME_TYPE.put("aac", "audio/aac");
        EXTENSION_TO_MIME_TYPE.put("flac", "audio/flac");
        EXTENSION_TO_MIME_TYPE.put("m4a", "audio/m4a");
        EXTENSION_TO_MIME_TYPE.put("mpga", "audio/mpga");
        EXTENSION_TO_MIME_TYPE.put("opus", "audio/opus");
        EXTENSION_TO_MIME_TYPE.put("pcm", "audio/pcm");

        // see video requirements:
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

        // see document understanding:
        // https://cloud.google.com/vertex-ai/generative-ai/docs/multimodal/document-understanding
        EXTENSION_TO_MIME_TYPE.put("pdf", "application/pdf");
    }

    static List<Part> map(ChatMessage message) {
        if (message instanceof AiMessage aiMessage) {

            List<Part> parts = new ArrayList<>();

            if (aiMessage.text() != null && !aiMessage.text().isEmpty()) {
                parts.add(Part.newBuilder().setText(aiMessage.text()).build());
            }

            if (aiMessage.hasToolExecutionRequests()) {
                List<Part> fnCallReqParts = aiMessage.toolExecutionRequests().stream()
                        .map(FunctionCallHelper::fromToolExecutionRequest)
                        .map(fnCall -> Part.newBuilder().setFunctionCall(fnCall).build())
                        .toList();

                parts.addAll(fnCallReqParts);
            }

            return parts;
        } else if (message instanceof UserMessage userMessage) {
            return userMessage.contents().stream().map(PartsMapper::map).toList();
        } else if (message instanceof SystemMessage systemMessage) {
            return singletonList(
                    Part.newBuilder().setText((systemMessage).text()).build());
        } else if (message instanceof ToolExecutionResultMessage toolExecutionResultMessage) {
            if (!toolExecutionResultMessage.hasSingleText()) {
                throw new UnsupportedFeatureException(
                        "Vertex AI Gemini does not support non-text content in tool results. "
                                + "Only text content is supported.");
            }
            String functionResponseText = toolExecutionResultMessage.text();
            Struct responseStruct = parseFunctionResponseToStruct(functionResponseText);

            return singletonList(Part.newBuilder()
                    .setFunctionResponse(FunctionResponse.newBuilder()
                            .setName(toolExecutionResultMessage.toolName())
                            .setResponse(responseStruct)
                            .build())
                    .build());
        } else {
            throw illegalArgument(message.type() + " message is not supported by Gemini");
        }
    }

    private static Part map(Content content) {
        if (content instanceof TextContent text) {
            return map(text);
        } else if (content instanceof ImageContent image) {
            return map(image);
        } else if (content instanceof AudioContent audio) {
            return map(audio);
        } else if (content instanceof VideoContent video) {
            return map(video);
        } else if (content instanceof PdfFileContent pdf) {
            return map(pdf);
        } else {
            throw illegalArgument("Unknown content type: " + content);
        }
    }

    private static Part map(TextContent content) {
        return Part.newBuilder().setText(content.text()).build();
    }

    static Part map(ImageContent content) {
        Image image = content.image();
        return getPart(image.url(), image.mimeType(), image.base64Data());
    }

    static Part map(AudioContent content) {
        Audio audio = content.audio();
        return getPart(audio.url(), audio.mimeType(), audio.base64Data());
    }

    static Part map(VideoContent content) {
        Video video = content.video();
        return getPart(video.url(), video.mimeType(), video.base64Data());
    }

    static Part map(PdfFileContent content) {
        PdfFile pdfFile = content.pdfFile();
        return getPart(pdfFile.url(), pdfFile.mimeType(), pdfFile.base64Data());
    }

    private static Part getPart(URI url, String mimeType, String base64data) {
        if (base64data == null && url != null) {
            if (url.getScheme() == null
                    || !URL_SCHEMES_PASSED_ON.contains(url.getScheme().toLowerCase(Locale.ROOT))) {
                throw new UnsupportedFeatureException(URL_NOT_SUPPORTED);
            }
            return fromMimeTypeAndData(getOrDefault(mimeType, () -> detectMimeType(url)), url);
        }
        String effectiveMimeType = url == null ? mimeType : getOrDefault(mimeType, () -> detectMimeType(url));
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

    private static Struct parseFunctionResponseToStruct(String functionResponseText) {
        JsonElement json = parseJsonStrictly(functionResponseText);
        if (json != null) {
            try {
                Struct.Builder structBuilder = Struct.newBuilder();
                String jsonToMerge = json.isJsonObject() ? json.toString() : "{\"result\":" + json + "}";
                JsonFormat.parser().merge(jsonToMerge, structBuilder);
                return structBuilder.build();
            } catch (InvalidProtocolBufferException e) {
                // Not representable as a protobuf Struct; preserve the original text.
            }
        }

        return Struct.newBuilder()
                .putFields(
                        "result",
                        Value.newBuilder().setStringValue(functionResponseText).build())
                .build();
    }

    private static JsonElement parseJsonStrictly(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        try (JsonReader reader = new JsonReader(new StringReader(text))) {
            reader.setStrictness(Strictness.STRICT);
            JsonElement element = JsonParser.parseReader(reader);
            if (reader.peek() != JsonToken.END_DOCUMENT) {
                return null;
            }
            return element;
        } catch (Exception e) {
            return null;
        }
    }
}
