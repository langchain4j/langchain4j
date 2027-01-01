package dev.langchain4j.model.mistralai.internal.api;

import static com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.Objects;

@JsonInclude(NON_NULL)
@JsonIgnoreProperties(ignoreUnknown = true)
public class MistralAiImageBase64Content extends MistralAiMessageContent {

    public String imageUrl;

    private static final String DEFAULT_MIME_TYPE = "image/jpeg";

    public MistralAiImageBase64Content(String imageUrl) {
        this(imageUrl, DEFAULT_MIME_TYPE);
    }

    /**
     * @param imageUrl the Base64-encoded image data
     * @param mimeType the MIME type of the image, for example {@code image/png}; {@code image/jpeg} if {@code null}
     */
    public MistralAiImageBase64Content(String imageUrl, String mimeType) {
        super("image_url");
        this.imageUrl = "data:" + (mimeType != null ? mimeType : DEFAULT_MIME_TYPE) + ";base64," + imageUrl;
    }

    @Override
    public boolean equals(Object o) {
        if (o == null || getClass() != o.getClass()) return false;
        if (!super.equals(o)) return false;
        MistralAiImageBase64Content that = (MistralAiImageBase64Content) o;
        return Objects.equals(imageUrl, that.imageUrl);
    }

    @Override
    public int hashCode() {
        return Objects.hash(super.hashCode(), imageUrl);
    }

    @Override
    public String toString() {
        return "MistralAiImageBase64Content{" + "imageUrl=" + imageUrl + ", type='" + type + '\'' + '}';
    }
}
