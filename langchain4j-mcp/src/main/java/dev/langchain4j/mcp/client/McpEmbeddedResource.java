package dev.langchain4j.mcp.client;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import dev.langchain4j.data.message.AudioContent;
import dev.langchain4j.data.message.Content;
import dev.langchain4j.data.message.ImageContent;
import dev.langchain4j.data.message.PdfFileContent;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.data.message.VideoContent;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Locale;
import java.util.Objects;

/**
 * The 'EmbeddedResource' object from the MCP protocol schema.
 */
public final class McpEmbeddedResource implements McpPromptContent {

    private final McpResourceContents resource;

    @JsonCreator
    public McpEmbeddedResource(@JsonProperty("resource") McpResourceContents resource) {
        this.resource = resource;
    }

    @Override
    public Type type() {
        return Type.RESOURCE;
    }

    @Override
    public Content toContent() {
        if (resource.type().equals(McpResourceContents.Type.TEXT)) {
            return TextContent.from(((McpTextResourceContents) resource).text());
        }
        McpBlobResourceContents blobResource = (McpBlobResourceContents) resource;
        String mimeType = normalizeMimeType(blobResource.mimeType());
        if (mimeType != null) {
            if (mimeType.startsWith("image/")) {
                return ImageContent.from(blobResource.blob(), mimeType);
            }
            if (mimeType.startsWith("audio/")) {
                return AudioContent.from(blobResource.blob(), mimeType);
            }
            if (mimeType.startsWith("video/")) {
                return VideoContent.from(blobResource.blob(), mimeType);
            }
            if (mimeType.equals("application/pdf")) {
                return PdfFileContent.from(blobResource.blob(), mimeType);
            }
            if (mimeType.startsWith("text/")) {
                String text =
                        new String(Base64.getDecoder().decode(blobResource.blob()), StandardCharsets.UTF_8);
                return TextContent.from(text);
            }
        }
        throw new UnsupportedOperationException(
                "Representing blob embedded resource '" + blobResource.uri() + "' with MIME type '"
                        + blobResource.mimeType() + "' as Content is currently not supported");
    }

    private static String normalizeMimeType(String mimeType) {
        if (mimeType == null) {
            return null;
        }
        String normalized = mimeType.split(";", 2)[0].trim().toLowerCase(Locale.ROOT);
        return normalized.isEmpty() ? null : normalized;
    }

    public McpResourceContents resource() {
        return resource;
    }

    @Override
    public boolean equals(Object obj) {
        if (obj == this) {
            return true;
        }
        if (obj == null || obj.getClass() != this.getClass()) {
            return false;
        }
        var that = (McpEmbeddedResource) obj;
        return Objects.equals(this.resource, that.resource);
    }

    @Override
    public int hashCode() {
        return Objects.hash(resource);
    }

    @Override
    public String toString() {
        return "McpEmbeddedResource[resource=" + resource + ']';
    }
}
