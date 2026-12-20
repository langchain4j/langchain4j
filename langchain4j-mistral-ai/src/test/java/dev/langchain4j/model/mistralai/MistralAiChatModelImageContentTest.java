package dev.langchain4j.model.mistralai;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.data.image.Image;
import dev.langchain4j.data.message.ImageContent;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.http.client.MockHttpClient;
import dev.langchain4j.http.client.MockHttpClientBuilder;
import dev.langchain4j.http.client.SuccessfulHttpResponse;
import dev.langchain4j.model.chat.ChatModel;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class MistralAiChatModelImageContentTest {

    private static final String BASE64_DATA = "iVBORw0KGgo=";

    @ParameterizedTest
    @ValueSource(strings = {"image/png", "image/webp", "image/gif", "image/jpeg"})
    void should_send_base64_image_with_its_mime_type(String mimeType) throws Exception {
        // given
        MockHttpClient mockHttpClient = mockHttpClient();

        // when
        model(mockHttpClient).chat(UserMessage.from(ImageContent.from(BASE64_DATA, mimeType)));

        // then
        assertThat(imageUrl(mockHttpClient)).isEqualTo("data:" + mimeType + ";base64," + BASE64_DATA);
    }

    @Test
    void should_send_base64_image_without_mime_type_as_jpeg() throws Exception {
        // given
        MockHttpClient mockHttpClient = mockHttpClient();
        Image image = Image.builder().base64Data(BASE64_DATA).build();

        // when
        model(mockHttpClient).chat(UserMessage.from(ImageContent.from(image)));

        // then
        assertThat(imageUrl(mockHttpClient)).isEqualTo("data:image/jpeg;base64," + BASE64_DATA);
    }

    @Test
    void should_send_image_url_unchanged() throws Exception {
        // given
        MockHttpClient mockHttpClient = mockHttpClient();

        // when
        model(mockHttpClient).chat(UserMessage.from(ImageContent.from("https://example.com/cat.png")));

        // then
        assertThat(imageUrl(mockHttpClient)).isEqualTo("https://example.com/cat.png");
    }

    private static MockHttpClient mockHttpClient() {
        return MockHttpClient.thatAlwaysResponds(
                SuccessfulHttpResponse.builder().statusCode(200).body("""
                        {
                            "id": "1",
                            "model": "pixtral-12b-latest",
                            "choices": [{"index": 0, "message": {"role": "assistant", "content": "a cat"}, "finish_reason": "stop"}]
                        }
                        """).build());
    }

    private static ChatModel model(MockHttpClient mockHttpClient) {
        return MistralAiChatModel.builder()
                .httpClientBuilder(new MockHttpClientBuilder(mockHttpClient))
                .apiKey("test-api-key")
                .modelName("pixtral-12b-latest")
                .build();
    }

    private static String imageUrl(MockHttpClient mockHttpClient) throws Exception {
        JsonNode content =
                new ObjectMapper().readTree(mockHttpClient.request().body()).at("/messages/0/content/0");
        assertThat(content.at("/type").asText()).isEqualTo("image_url");
        return content.at("/image_url").asText();
    }
}
