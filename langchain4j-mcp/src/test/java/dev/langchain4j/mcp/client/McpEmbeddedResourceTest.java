package dev.langchain4j.mcp.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.data.message.AudioContent;
import dev.langchain4j.data.message.ImageContent;
import dev.langchain4j.data.message.PdfFileContent;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.data.message.VideoContent;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import org.junit.jupiter.api.Test;

class McpEmbeddedResourceTest {

    private static final String BLOB = Base64.getEncoder().encodeToString(new byte[] {1, 2, 3});

    private static McpEmbeddedResource blobResource(String uri, String blob, String mimeType) {
        return new McpEmbeddedResource(new McpBlobResourceContents(uri, blob, mimeType));
    }

    @Test
    void imageBlobBecomesImageContent() {
        var content = blobResource("file:///cat.png", BLOB, "image/png").toContent();

        assertThat(content).isInstanceOf(ImageContent.class);
        ImageContent image = (ImageContent) content;
        assertThat(image.image().base64Data()).isEqualTo(BLOB);
        assertThat(image.image().mimeType()).isEqualTo("image/png");
    }

    @Test
    void audioBlobBecomesAudioContent() {
        var content = blobResource("file:///sound.mp3", BLOB, "audio/mpeg").toContent();

        assertThat(content).isInstanceOf(AudioContent.class);
        AudioContent audio = (AudioContent) content;
        assertThat(audio.audio().base64Data()).isEqualTo(BLOB);
        assertThat(audio.audio().mimeType()).isEqualTo("audio/mpeg");
    }

    @Test
    void videoBlobBecomesVideoContent() {
        var content = blobResource("file:///clip.mp4", BLOB, "video/mp4").toContent();

        assertThat(content).isInstanceOf(VideoContent.class);
        VideoContent video = (VideoContent) content;
        assertThat(video.video().base64Data()).isEqualTo(BLOB);
        assertThat(video.video().mimeType()).isEqualTo("video/mp4");
    }

    @Test
    void pdfBlobBecomesPdfFileContent() {
        var content = blobResource("file:///doc.pdf", BLOB, "application/pdf").toContent();

        assertThat(content).isInstanceOf(PdfFileContent.class);
        PdfFileContent pdf = (PdfFileContent) content;
        assertThat(pdf.pdfFile().base64Data()).isEqualTo(BLOB);
        assertThat(pdf.pdfFile().mimeType()).isEqualTo("application/pdf");
    }

    @Test
    void textBlobIsDecodedAsUtf8TextContent() {
        String blob = Base64.getEncoder().encodeToString("héllo".getBytes(StandardCharsets.UTF_8));

        var content = blobResource("file:///notes.txt", blob, "text/plain; charset=UTF-8")
                .toContent();

        assertThat(content).isInstanceOf(TextContent.class);
        assertThat(((TextContent) content).text()).isEqualTo("héllo");
    }

    @Test
    void mimeTypeMatchingIsCaseInsensitive() {
        var content = blobResource("file:///cat.png", BLOB, "Image/PNG").toContent();

        assertThat(content).isInstanceOf(ImageContent.class);
        assertThat(((ImageContent) content).image().mimeType()).isEqualTo("image/png");
    }

    @Test
    void unsupportedMimeTypeFailsWithMimeTypeAndUri() {
        var resource = blobResource("file:///archive.zip", BLOB, "application/zip");

        assertThatThrownBy(resource::toContent)
                .isInstanceOf(UnsupportedOperationException.class)
                .hasMessageContaining("application/zip")
                .hasMessageContaining("file:///archive.zip");
    }

    @Test
    void missingMimeTypeFailsWithUri() {
        var resource = blobResource("file:///unknown", BLOB, null);

        assertThatThrownBy(resource::toContent)
                .isInstanceOf(UnsupportedOperationException.class)
                .hasMessageContaining("file:///unknown");
    }

    @Test
    void textResourceStillBecomesTextContent() {
        var resource = new McpEmbeddedResource(new McpTextResourceContents("file:///notes.txt", "hello", "text/plain"));

        var content = resource.toContent();

        assertThat(content).isInstanceOf(TextContent.class);
        assertThat(((TextContent) content).text()).isEqualTo("hello");
    }
}
