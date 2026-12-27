package dev.langchain4j.model.googleai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.audio.Audio;
import dev.langchain4j.data.image.Image;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.AudioContent;
import dev.langchain4j.data.message.ImageContent;
import dev.langchain4j.data.message.PdfFileContent;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.data.message.VideoContent;
import dev.langchain4j.data.pdf.PdfFile;
import dev.langchain4j.data.video.Video;
import dev.langchain4j.model.googleai.GeminiContent.GeminiPart.GeminiBlob;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class PartsAndContentsMapperTest {

    @Test
    void fromGPartsToAiMessage_handlesNullParts() {

        // Given
        List<GeminiContent.GeminiPart> parts = null;

        // When
        AiMessage result = PartsAndContentsMapper.fromGPartsToAiMessage(parts, false, null);

        // Then
        assertThat(result).isNotNull();
        assertThat(result.text()).isNull();
        assertThat(result.thinking()).isNull();
        assertThat(result.toolExecutionRequests()).isEmpty();
        assertThat(result.attributes()).isEmpty();
    }

    @Test
    void fromGPartsToAiMessage_handlesEmptyPartsList() {
        // Given
        List<GeminiContent.GeminiPart> parts = List.of();

        // When
        AiMessage result = PartsAndContentsMapper.fromGPartsToAiMessage(parts, false, null);

        // Then
        assertThat(result).isNotNull();
        assertThat(result.text()).isNull();
        assertThat(result.thinking()).isNull();
        assertThat(result.toolExecutionRequests()).isEmpty();
        assertThat(result.attributes()).isEmpty();
    }

    @Test
    void fromGPartsToAiMessage_handlesPartWithAllFieldsNull() {
        // Given
        GeminiContent.GeminiPart part = GeminiContent.GeminiPart.builder().build();
        List<GeminiContent.GeminiPart> parts = List.of(part);

        // When
        AiMessage result = PartsAndContentsMapper.fromGPartsToAiMessage(parts, false, null);

        // Then
        assertThat(result).isNotNull();
        assertThat(result.text()).isNull();
        assertThat(result.thinking()).isNull();
        assertThat(result.toolExecutionRequests()).isEmpty();
        assertThat(result.attributes()).isEmpty();
    }

    @Test
    void fromGPartsToAiMessage_handlesPartWithEmptyText() {
        // Given
        GeminiContent.GeminiPart part =
                GeminiContent.GeminiPart.builder().text("").build();
        List<GeminiContent.GeminiPart> parts = List.of(part);

        // When
        AiMessage result = PartsAndContentsMapper.fromGPartsToAiMessage(parts, false, null);

        // Then
        assertThat(result).isNotNull();
        assertThat(result.text()).isNull();
        assertThat(result.thinking()).isNull();
        assertThat(result.toolExecutionRequests()).isEmpty();
        assertThat(result.attributes()).isEmpty();
    }

    @Test
    void fromGPartsToAiMessage_handlesNonNullParts() {

        // Given
        GeminiContent.GeminiPart part =
                GeminiContent.GeminiPart.builder().text("Hello world").build();
        List<GeminiContent.GeminiPart> parts = List.of(part);

        // When
        AiMessage result = PartsAndContentsMapper.fromGPartsToAiMessage(parts, false, null);

        // Then
        assertThat(result).isNotNull();
        assertThat(result.text()).isEqualTo("Hello world");
        assertThat(result.thinking()).isNull();
        assertThat(result.toolExecutionRequests()).isEmpty();
        assertThat(result.attributes()).isEmpty();
    }

    @Test
    void fromGPartsToAiMessage_preservesFunctionCallId() {
        // Given
        String json = """
                {
                  "candidates": [
                    {
                      "content": {
                        "role": "model",
                        "parts": [
                          {
                            "functionCall": {
                              "id": "call-1",
                              "name": "stringLength",
                              "args": {
                                "s": "hello"
                              }
                            }
                          }
                        ]
                      }
                    }
                  ]
                }
                """;
        GeminiGenerateContentResponse response = Json.fromJson(json, GeminiGenerateContentResponse.class);
        List<GeminiContent.GeminiPart> parts =
                response.candidates().get(0).content().parts();

        // When
        AiMessage result = PartsAndContentsMapper.fromGPartsToAiMessage(parts, false, null);

        // Then
        assertThat(result.toolExecutionRequests()).hasSize(1);
        ToolExecutionRequest toolExecutionRequest =
                result.toolExecutionRequests().get(0);
        assertThat(toolExecutionRequest.id()).isEqualTo("call-1");
        assertThat(toolExecutionRequest.name()).isEqualTo("stringLength");
        assertThat(toolExecutionRequest.arguments()).isEqualTo("{\"s\":\"hello\"}");
    }

    @Test
    void fromGPartsToAiMessage_doesNotGenerateFunctionCallIdWhenMissing() {
        // Given
        String json = """
                {
                  "candidates": [
                    {
                      "content": {
                        "role": "model",
                        "parts": [
                          {
                            "functionCall": {
                              "name": "stringLength",
                              "args": {
                                "s": "hello"
                              }
                            }
                          }
                        ]
                      }
                    }
                  ]
                }
                """;
        GeminiGenerateContentResponse response = Json.fromJson(json, GeminiGenerateContentResponse.class);
        List<GeminiContent.GeminiPart> parts =
                response.candidates().get(0).content().parts();

        // When
        AiMessage result = PartsAndContentsMapper.fromGPartsToAiMessage(parts, false, null);

        // Then
        assertThat(result.toolExecutionRequests()).hasSize(1);
        ToolExecutionRequest toolExecutionRequest =
                result.toolExecutionRequests().get(0);
        assertThat(toolExecutionRequest.id()).isNull();
        assertThat(toolExecutionRequest.name()).isEqualTo("stringLength");
        assertThat(toolExecutionRequest.arguments()).isEqualTo("{\"s\":\"hello\"}");
    }

    @Test
    void fromMessageToGContent_preservesToolExecutionRequestId() {
        // Given
        ToolExecutionRequest toolExecutionRequest = ToolExecutionRequest.builder()
                .id("call-1")
                .name("stringLength")
                .arguments("{\"s\":\"hello\"}")
                .build();
        AiMessage aiMessage = AiMessage.from(toolExecutionRequest);

        // When
        List<GeminiContent> result = PartsAndContentsMapper.fromMessageToGContent(List.of(aiMessage), null, false);

        // Then
        assertThat(result).hasSize(1);
        assertThat(result.get(0).parts()).hasSize(1);
        assertThat(result.get(0).parts().get(0).functionCall().id()).isEqualTo("call-1");
        assertThat(result.get(0).parts().get(0).functionCall().name()).isEqualTo("stringLength");
    }

    @Test
    void fromMessageToGContent_omitsToolExecutionRequestIdWhenNull() {
        // Given
        ToolExecutionRequest toolExecutionRequest = ToolExecutionRequest.builder()
                .name("stringLength")
                .arguments("{\"s\":\"hello\"}")
                .build();
        AiMessage aiMessage = AiMessage.from(toolExecutionRequest);

        // When
        List<GeminiContent> result = PartsAndContentsMapper.fromMessageToGContent(List.of(aiMessage), null, false);

        // Then
        assertThat(result).hasSize(1);
        assertThat(result.get(0).parts()).hasSize(1);
        assertThat(result.get(0).parts().get(0).functionCall().id()).isNull();
        assertThat(Json.toJson(result.get(0))).doesNotContain("\"id\"");
    }

    @Test
    void fromMessageToGContent_preservesToolExecutionResultId() {
        // Given
        ToolExecutionResultMessage toolExecutionResultMessage =
                ToolExecutionResultMessage.from("call-1", "stringLength", "5");

        // When
        List<GeminiContent> result =
                PartsAndContentsMapper.fromMessageToGContent(List.of(toolExecutionResultMessage), null, false);

        // Then
        assertThat(result).hasSize(1);
        assertThat(result.get(0).parts()).hasSize(1);
        assertThat(result.get(0).parts().get(0).functionResponse().id()).isEqualTo("call-1");
        assertThat(result.get(0).parts().get(0).functionResponse().name()).isEqualTo("stringLength");
    }

    @Test
    void fromMessageToGContent_omitsToolExecutionResultIdWhenNull() {
        // Given
        ToolExecutionResultMessage toolExecutionResultMessage = ToolExecutionResultMessage.builder()
                .toolName("stringLength")
                .text("5")
                .build();

        // When
        List<GeminiContent> result =
                PartsAndContentsMapper.fromMessageToGContent(List.of(toolExecutionResultMessage), null, false);

        // Then
        assertThat(result).hasSize(1);
        assertThat(result.get(0).parts()).hasSize(1);
        assertThat(result.get(0).parts().get(0).functionResponse().id()).isNull();
        assertThat(Json.toJson(result.get(0))).doesNotContain("\"id\"");
    }

    @Test
    void fromMessageToGContent_preservesToolExecutionResultIdWithMultipleContents() {
        // Given
        ToolExecutionResultMessage toolExecutionResultMessage = ToolExecutionResultMessage.builder()
                .id("call-1")
                .toolName("stringLength")
                .contents(TextContent.from("5"), TextContent.from("6"))
                .build();

        // When
        List<GeminiContent> result =
                PartsAndContentsMapper.fromMessageToGContent(List.of(toolExecutionResultMessage), null, false);

        // Then
        assertThat(result).hasSize(1);
        assertThat(result.get(0).parts()).hasSize(1);
        assertThat(result.get(0).parts().get(0).functionResponse().id()).isEqualTo("call-1");
        assertThat(result.get(0).parts().get(0).functionResponse().name()).isEqualTo("stringLength");
    }

    @Test
    void fromMessageToGContent_recoversEmptyFunctionResponseNameByToolCallId() {
        ToolExecutionRequest toolRequest = ToolExecutionRequest.builder()
                .id("call-1")
                .name("get_current_time")
                .arguments("{\"timezone\":\"Asia/Shanghai\"}")
                .build();
        ToolExecutionRequest other = ToolExecutionRequest.builder()
                .id("call-2")
                .name("convert_time")
                .arguments("{}")
                .build();
        AiMessage aiMessage = AiMessage.from(other, toolRequest);
        ToolExecutionResultMessage toolResult = ToolExecutionResultMessage.builder()
                .id("call-1")
                .toolName("")
                .contents(TextContent.from("now"), TextContent.from("later"))
                .build();

        List<GeminiContent> result =
                PartsAndContentsMapper.fromMessageToGContent(List.of(aiMessage, toolResult), null, false);

        assertThat(result).hasSize(2);
        assertThat(result.get(0).parts().get(1).functionCall().name()).isEqualTo("get_current_time");
        assertThat(result.get(1).parts().get(0).functionResponse().name()).isEqualTo("get_current_time");
        assertThat(result.get(1).parts().get(0).functionResponse().id()).isEqualTo("call-1");
    }

    @Test
    void fromMessageToGContent_recoversEmptyFunctionResponseNameByOrderWhenIdsMissing() {
        // Gemini often omits function call ids; recover name by position among tool results.
        ToolExecutionRequest first = ToolExecutionRequest.builder()
                .name("get_current_time")
                .arguments("{\"timezone\":\"Asia/Shanghai\"}")
                .build();
        ToolExecutionRequest second = ToolExecutionRequest.builder()
                .name("convert_time")
                .arguments("{\"time\":\"12:00\"}")
                .build();
        AiMessage aiMessage = AiMessage.from(first, second);
        ToolExecutionResultMessage firstResult = ToolExecutionResultMessage.from(null, "", "now");
        ToolExecutionResultMessage secondResult = ToolExecutionResultMessage.from(null, "", "later");

        List<GeminiContent> result = PartsAndContentsMapper.fromMessageToGContent(
                List.of(aiMessage, firstResult, secondResult), null, false);

        assertThat(result).hasSize(3);
        assertThat(result.get(1).parts().get(0).functionResponse().name()).isEqualTo("get_current_time");
        assertThat(result.get(2).parts().get(0).functionResponse().name()).isEqualTo("convert_time");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "provided"})
    void fromMessageToGContent_reservesCallsWithMatchingIdsBeforeUsingPosition(String name) {
        ToolExecutionRequest first = ToolExecutionRequest.builder()
                .id("a")
                .name("first")
                .arguments("{}")
                .build();
        ToolExecutionRequest second = ToolExecutionRequest.builder()
                .id("b")
                .name("second")
                .arguments("{}")
                .build();
        AiMessage ai = AiMessage.from(first, second);
        ToolExecutionResultMessage missingId = ToolExecutionResultMessage.from(null, "", "ok");

        List<GeminiContent> earlier = PartsAndContentsMapper.fromMessageToGContent(
                List.of(ai, ToolExecutionResultMessage.from("b", name, "ok"), missingId), null, false);
        List<GeminiContent> later = PartsAndContentsMapper.fromMessageToGContent(
                List.of(ai, missingId, ToolExecutionResultMessage.from("a", name, "ok")), null, false);

        assertThat(earlier.get(2).parts().get(0).functionResponse().name()).isEmpty();
        assertThat(later.get(1).parts().get(0).functionResponse().name()).isEmpty();
    }

    @Test
    void fromMessageToGContent_keepsExplicitFunctionResponseNameWhenPresent() {
        ToolExecutionRequest toolRequest = ToolExecutionRequest.builder()
                .id("call-1")
                .name("get_current_time")
                .arguments("{}")
                .build();
        AiMessage aiMessage = AiMessage.from(toolRequest);
        ToolExecutionResultMessage toolResult = ToolExecutionResultMessage.from("call-1", "explicit_name", "ok");

        List<GeminiContent> result =
                PartsAndContentsMapper.fromMessageToGContent(List.of(aiMessage, toolResult), null, false);

        assertThat(result.get(1).parts().get(0).functionResponse().name()).isEqualTo("explicit_name");
    }

    @Test
    void fromMessageToGContent_doesNotUseToolNameFromAnEarlierTurn() {
        ToolExecutionRequest request = ToolExecutionRequest.builder()
                .name("get_current_time")
                .arguments("{}")
                .build();
        ToolExecutionResultMessage result = ToolExecutionResultMessage.from(null, "", "now");

        List<GeminiContent> contents = PartsAndContentsMapper.fromMessageToGContent(
                List.of(AiMessage.from(request), UserMessage.from("next turn"), result), null, false);

        assertThat(contents.get(2).parts().get(0).functionResponse().name()).isEmpty();
    }

    @Test
    void fromMessageToGContent_doesNotUseToolNameFromADifferentCallId() {
        ToolExecutionRequest request = ToolExecutionRequest.builder()
                .id("call-1")
                .name("get_current_time")
                .arguments("{}")
                .build();
        ToolExecutionResultMessage result = ToolExecutionResultMessage.from("call-2", "", "now");

        List<GeminiContent> contents =
                PartsAndContentsMapper.fromMessageToGContent(List.of(AiMessage.from(request), result), null, false);

        assertThat(contents.get(1).parts().get(0).functionResponse().name()).isEmpty();
    }

    @Test
    void fromMessageToGContent_systemMessageWithText() {
        SystemMessage msg = new SystemMessage("system text");
        List<GeminiContent> result = PartsAndContentsMapper.fromMessageToGContent(List.of(msg), null, false);
        assertThat(result).hasSize(1);
        assertThat(result.get(0).role()).isEqualTo("model");
        assertThat(result.get(0).parts().get(0).text()).isEqualTo("system text");
    }

    @Test
    void fromMessageToGContent_userMessageWithTextContent() {
        UserMessage msg = new UserMessage(List.of(new dev.langchain4j.data.message.TextContent("user text")));
        List<GeminiContent> result = PartsAndContentsMapper.fromMessageToGContent(List.of(msg), null, false);
        assertThat(result).hasSize(1);
        assertThat(result.get(0).role()).isEqualTo("user");
        assertThat(result.get(0).parts().get(0).text()).isEqualTo("user text");
    }

    @Test
    void fromMessageToGContent_userMessageWithTextAndImageContent() {
        String base64Image =
                "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8/5+hHgAHggJ/PchI7wAAAABJRU5ErkJggg==";
        UserMessage msg = new UserMessage(List.of(
                new dev.langchain4j.data.message.TextContent("describe this image"),
                ImageContent.from(base64Image, "image/png", ImageContent.DetailLevel.AUTO)));

        List<GeminiContent> result = PartsAndContentsMapper.fromMessageToGContent(List.of(msg), null, false);

        assertThat(result).hasSize(1);
        assertThat(result.get(0).role()).isEqualTo("user");
        assertThat(result.get(0).parts()).hasSize(2);
        assertThat(result.get(0).parts().get(0).text()).isEqualTo("describe this image");
        assertThat(result.get(0).parts().get(1).inlineData().mimeType()).isEqualTo("image/png");
    }

    @Test
    void fromMessageToGContent_emptyMessageListReturnsEmpty() {
        List<GeminiContent> result = PartsAndContentsMapper.fromMessageToGContent(List.of(), null, false);
        assertThat(result).isEmpty();
    }

    @Test
    void fromGPartsToAiMessage_handlesGeneratedImages() {
        // Given
        GeminiBlob imageBlob = new GeminiBlob(
                "image/png",
                "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8/5+hHgAHggJ/PchI7wAAAABJRU5ErkJggg==");

        GeminiContent.GeminiPart textPart = GeminiContent.GeminiPart.builder()
                .text("Here's your generated image:")
                .build();
        GeminiContent.GeminiPart imagePart =
                GeminiContent.GeminiPart.builder().inlineData(imageBlob).build();
        List<GeminiContent.GeminiPart> parts = List.of(textPart, imagePart);

        // When
        AiMessage result = PartsAndContentsMapper.fromGPartsToAiMessage(parts, false, null);

        // Then
        assertThat(result).isNotNull();
        assertThat(result.text()).isEqualTo("Here's your generated image:");
        assertThat(result.toolExecutionRequests()).isEmpty();

        // Verify generated images are stored in attributes
        List<Image> generatedImages = result.images();
        assertThat(generatedImages).hasSize(1);
        assertThat(generatedImages.get(0).base64Data()).isEqualTo(imageBlob.data());
        assertThat(generatedImages.get(0).mimeType()).isEqualTo("image/png");
    }

    @Test
    void fromGPartsToAiMessage_rendersExecutableCodeAsFencedBlock() {
        // Given
        GeminiContent.GeminiPart.GeminiExecutableCode executableCode =
                new GeminiContent.GeminiPart.GeminiExecutableCode(
                        GeminiContent.GeminiPart.GeminiExecutableCode.GeminiLanguage.PYTHON, "print(1)");
        GeminiContent.GeminiPart part = GeminiContent.GeminiPart.builder()
                .executableCode(executableCode)
                .build();
        List<GeminiContent.GeminiPart> parts = List.of(part);

        // When
        AiMessage result = PartsAndContentsMapper.fromGPartsToAiMessage(parts, true, null);

        // Then
        assertThat(result).isNotNull();
        assertThat(result.text()).isEqualTo("Code executed:\n```python\nprint(1)\n```\n");
    }

    @Test
    void fromGPartsToAiMessage_rendersCodeExecutionResultParsedFromResponse() {
        // Given
        String json = """
                {
                  "candidates": [{
                    "content": {
                      "role": "model",
                      "parts": [{"codeExecutionResult": {"outcome": "OUTCOME_OK", "output": "1"}}]
                    }
                  }]
                }
                """;
        GeminiGenerateContentResponse response = Json.fromJson(json, GeminiGenerateContentResponse.class);
        List<GeminiContent.GeminiPart> parts =
                response.candidates().get(0).content().parts();

        // When
        AiMessage result = PartsAndContentsMapper.fromGPartsToAiMessage(parts, true, null);

        // Then
        assertThat(result.text()).isEqualTo("Output:\n```\n1```\n");
    }

    @Test
    void fromGPartsToAiMessage_ignoresNonImageInlineData() {
        // Given
        GeminiBlob audioBlob = new GeminiBlob("audio/mp3", "base64audiodata");
        GeminiContent.GeminiPart audioPart =
                GeminiContent.GeminiPart.builder().inlineData(audioBlob).build();
        List<GeminiContent.GeminiPart> parts = List.of(audioPart);

        // When
        AiMessage result = PartsAndContentsMapper.fromGPartsToAiMessage(parts, false, null);

        // Then
        assertThat(result).isNotNull();
        List<Image> generatedImages = result.images();
        assertThat(generatedImages).isEmpty(); // Should ignore non-image data
    }

    @Test
    void fromContentToGPart_guessesMimeTypeOfFileUriFromItsNameOnly(@TempDir Path tempDir) throws Exception {
        // Given: a file with PNG bytes but no file extension, and one with a .png name
        byte[] png = Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJ");
        Path withoutExtension = Files.write(tempDir.resolve("picture"), png);
        Path withExtension = Files.write(tempDir.resolve("picture.png"), png);

        // When
        List<GeminiContent.GeminiPart> parts = List.of(
                PartsAndContentsMapper.fromContentToGPart(ImageContent.from(withoutExtension.toUri())),
                PartsAndContentsMapper.fromContentToGPart(AudioContent.from(
                        Audio.builder().url(withoutExtension.toUri()).build())),
                PartsAndContentsMapper.fromContentToGPart(VideoContent.from(
                        Video.builder().url(withoutExtension.toUri()).build())),
                PartsAndContentsMapper.fromContentToGPart(PdfFileContent.from(
                        PdfFile.builder().url(withoutExtension.toUri()).build())),
                PartsAndContentsMapper.fromContentToGPart(ImageContent.from(withExtension.toUri())));

        // Then
        assertThat(parts)
                .extracting(part -> part.fileData().fileUri())
                .containsExactly(
                        withoutExtension.toUri().toString(),
                        withoutExtension.toUri().toString(),
                        withoutExtension.toUri().toString(),
                        withoutExtension.toUri().toString(),
                        withExtension.toUri().toString());
        assertThat(parts)
                .extracting(part -> part.fileData().mimeType())
                .containsExactly(null, null, null, null, "image/png");
    }

    @ParameterizedTest
    @ValueSource(strings = {"https://example.com/photos/cat.png", "http://example.com/photos/cat.png"})
    void fromContentToGPart_passesImageUrlsOnToGemini(String url) {
        // When
        GeminiContent.GeminiPart part =
                PartsAndContentsMapper.fromContentToGPart(ImageContent.from(url, ImageContent.DetailLevel.HIGH), true);

        // Then
        assertThat(part.inlineData()).isNull();
        assertThat(part.fileData().fileUri()).isEqualTo(url);
        assertThat(part.fileData().mimeType()).isEqualTo("image/png");
        assertThat(part.mediaResolution().level()).isEqualTo(GeminiMediaResolutionLevel.MEDIA_RESOLUTION_HIGH);
    }

    @Test
    void fromContentToGPart_passesImageUrlsOnToGeminiWithTheGivenMimeType() {
        // Given
        Image image = Image.builder()
                .url("https://example.com/photos?id=42")
                .mimeType("image/webp")
                .build();

        // When
        GeminiContent.GeminiPart part = PartsAndContentsMapper.fromContentToGPart(ImageContent.from(image));

        // Then
        assertThat(part.inlineData()).isNull();
        assertThat(part.fileData().fileUri()).isEqualTo("https://example.com/photos?id=42");
        assertThat(part.fileData().mimeType()).isEqualTo("image/webp");
    }

    @Test
    void fromContentToGPart_handlesDataUriImage() {
        // Given - Create a simple base64 encoded 1x1 red pixel PNG
        String base64Image =
                "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8DwHwAFBQIAX8jx0gAAAABJRU5ErkJggg==";
        String dataUri = "data:image/png;base64," + base64Image;

        // Create ImageContent with data URI (this is how images are typically sent from
        // web clients)
        ImageContent imageContent = ImageContent.from(dataUri);

        // When - This should not throw NullPointerException
        GeminiContent.GeminiPart result = PartsAndContentsMapper.fromContentToGPart(imageContent);

        // Then
        assertThat(result).isNotNull();
        assertThat(result.inlineData()).isNotNull();
        assertThat(result.inlineData().mimeType()).isEqualTo("image/png");
        assertThat(result.inlineData().data()).isEqualTo(base64Image);
    }

    @Test
    void fromContentToGPart_handlesDataUriAudio() {
        // Given
        String base64Audio = "SGVsbG8gV29ybGQ="; // "Hello World" in base64
        String dataUri = "data:audio/mp3;base64," + base64Audio;

        Audio audio = Audio.builder().url(dataUri).build();
        AudioContent audioContent = new AudioContent(audio);

        // When
        GeminiContent.GeminiPart result = PartsAndContentsMapper.fromContentToGPart(audioContent);

        // Then
        assertThat(result).isNotNull();
        assertThat(result.inlineData()).isNotNull();
        assertThat(result.inlineData().mimeType()).isEqualTo("audio/mp3");
        assertThat(result.inlineData().data()).isEqualTo(base64Audio);
    }

    @Test
    void fromContentToGPart_handlesDataUriVideo() {
        // Given
        String base64Video = "VmlkZW9EYXRh"; // "VideoData" in base64
        String dataUri = "data:video/mp4;base64," + base64Video;

        Video video = Video.builder().url(dataUri).build();
        VideoContent videoContent = new VideoContent(video);

        // When
        GeminiContent.GeminiPart result = PartsAndContentsMapper.fromContentToGPart(videoContent);

        // Then
        assertThat(result).isNotNull();
        assertThat(result.inlineData()).isNotNull();
        assertThat(result.inlineData().mimeType()).isEqualTo("video/mp4");
        assertThat(result.inlineData().data()).isEqualTo(base64Video);
    }

    @Test
    void fromContentToGPart_handlesDataUriPdf() {
        // Given
        String base64Pdf = "UERGRGF0YQ=="; // "PDFData" in base64
        String dataUri = "data:application/pdf;base64," + base64Pdf;

        PdfFile pdfFile = PdfFile.builder().url(dataUri).build();
        PdfFileContent pdfFileContent = new PdfFileContent(pdfFile);

        // When
        GeminiContent.GeminiPart result = PartsAndContentsMapper.fromContentToGPart(pdfFileContent);

        // Then
        assertThat(result).isNotNull();
        assertThat(result.inlineData()).isNotNull();
        assertThat(result.inlineData().mimeType()).isEqualTo("application/pdf");
        assertThat(result.inlineData().data()).isEqualTo(base64Pdf);
    }

    @Test
    void fromContentToGPart_handlesDataUriWithoutBase64Marker() {
        // Given - Data URI without ";base64" marker
        String base64Image =
                "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8DwHwAFBQIAX8jx0gAAAABJRU5ErkJggg==";
        String dataUri = "data:image/png," + base64Image;

        ImageContent imageContent = ImageContent.from(dataUri);

        // When
        GeminiContent.GeminiPart result = PartsAndContentsMapper.fromContentToGPart(imageContent);

        // Then
        assertThat(result).isNotNull();
        assertThat(result.inlineData()).isNotNull();
        assertThat(result.inlineData().mimeType()).isEqualTo("image/png");
        assertThat(result.inlineData().data()).isEqualTo(base64Image);
    }

    @Test
    void fromContentToGPart_handlesDataUriImageWithoutBase64Marker() {
        // Given - Data URI without ";base64" marker
        String base64Image =
                "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8DwHwAFBQIAX8jx0gAAAABJRU5ErkJggg==";
        String dataUri = "data:image/jpeg," + base64Image;

        ImageContent imageContent = ImageContent.from(dataUri);

        // When
        GeminiContent.GeminiPart result = PartsAndContentsMapper.fromContentToGPart(imageContent);

        // Then
        assertThat(result).isNotNull();
        assertThat(result.inlineData()).isNotNull();
        assertThat(result.inlineData().mimeType()).isEqualTo("image/jpeg");
        assertThat(result.inlineData().data()).isEqualTo(base64Image);
    }

    @Test
    void fromContentToGPart_handlesDataUriAudioWithoutBase64Marker() {
        // Given - Data URI without ";base64" marker
        String base64Audio = "QXVkaW9EYXRh";
        String dataUri = "data:audio/wav," + base64Audio;

        Audio audio = Audio.builder().url(dataUri).build();
        AudioContent audioContent = new AudioContent(audio);

        // When
        GeminiContent.GeminiPart result = PartsAndContentsMapper.fromContentToGPart(audioContent);

        // Then
        assertThat(result).isNotNull();
        assertThat(result.inlineData()).isNotNull();
        assertThat(result.inlineData().mimeType()).isEqualTo("audio/wav");
        assertThat(result.inlineData().data()).isEqualTo(base64Audio);
    }

    @Test
    void fromContentToGPart_handlesDataUriVideoWithoutBase64Marker() {
        // Given - Data URI without ";base64" marker
        String base64Video = "VmlkZW9EYXRh";
        String dataUri = "data:video/webm," + base64Video;

        Video video = Video.builder().url(dataUri).build();
        VideoContent videoContent = new VideoContent(video);

        // When
        GeminiContent.GeminiPart result = PartsAndContentsMapper.fromContentToGPart(videoContent);

        // Then
        assertThat(result).isNotNull();
        assertThat(result.inlineData()).isNotNull();
        assertThat(result.inlineData().mimeType()).isEqualTo("video/webm");
        assertThat(result.inlineData().data()).isEqualTo(base64Video);
    }

    @Test
    void fromContentToGPart_handlesDataUriPdfWithoutBase64Marker() {
        // Given - Data URI without ";base64" marker
        String base64Pdf = "UERGRGF0YQ==";
        String dataUri = "data:application/pdf," + base64Pdf;

        PdfFile pdfFile = PdfFile.builder().url(dataUri).build();
        PdfFileContent pdfFileContent = new PdfFileContent(pdfFile);

        // When
        GeminiContent.GeminiPart result = PartsAndContentsMapper.fromContentToGPart(pdfFileContent);

        // Then
        assertThat(result).isNotNull();
        assertThat(result.inlineData()).isNotNull();
        assertThat(result.inlineData().mimeType()).isEqualTo("application/pdf");
        assertThat(result.inlineData().data()).isEqualTo(base64Pdf);
    }

    @Test
    void fromContentToGPart_throwsExceptionForInvalidDataUriImage() {
        // Given - Invalid data URI without comma
        String invalidDataUri = "data:image/png;base64";

        ImageContent imageContent = ImageContent.from(invalidDataUri);

        // When/Then
        assertThatThrownBy(() -> PartsAndContentsMapper.fromContentToGPart(imageContent))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Invalid data URI format");
    }

    @Test
    void fromContentToGPart_throwsExceptionForInvalidDataUriAudio() {
        // Given - Invalid data URI without comma
        String invalidDataUri = "data:audio/mp3";

        Audio audio = Audio.builder().url(invalidDataUri).build();
        AudioContent audioContent = new AudioContent(audio);

        // When/Then
        assertThatThrownBy(() -> PartsAndContentsMapper.fromContentToGPart(audioContent))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Invalid data URI format");
    }

    @Test
    void fromContentToGPart_throwsExceptionForInvalidDataUriVideo() {
        // Given - Invalid data URI without comma
        String invalidDataUri = "data:video/mp4";

        Video video = Video.builder().url(invalidDataUri).build();
        VideoContent videoContent = new VideoContent(video);

        // When/Then
        assertThatThrownBy(() -> PartsAndContentsMapper.fromContentToGPart(videoContent))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Invalid data URI format");
    }

    @Test
    void fromContentToGPart_throwsExceptionForInvalidDataUriPdf() {
        // Given - Invalid data URI without comma
        String invalidDataUri = "data:application/pdf";

        PdfFile pdfFile = PdfFile.builder().url(invalidDataUri).build();
        PdfFileContent pdfFileContent = new PdfFileContent(pdfFile);

        // When/Then
        assertThatThrownBy(() -> PartsAndContentsMapper.fromContentToGPart(pdfFileContent))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Invalid data URI format");
    }

    @Test
    void fromContentToGPart_handlesDataUriImageWithDifferentMimeTypes() {
        // Test various image MIME types
        String base64Data = "R0lGODlhAQABAAAAACw=";

        // GIF
        ImageContent gifContent = ImageContent.from("data:image/gif;base64," + base64Data);
        GeminiContent.GeminiPart gifResult = PartsAndContentsMapper.fromContentToGPart(gifContent);
        assertThat(gifResult.inlineData().mimeType()).isEqualTo("image/gif");

        // WebP
        ImageContent webpContent = ImageContent.from("data:image/webp;base64," + base64Data);
        GeminiContent.GeminiPart webpResult = PartsAndContentsMapper.fromContentToGPart(webpContent);
        assertThat(webpResult.inlineData().mimeType()).isEqualTo("image/webp");

        // SVG
        ImageContent svgContent = ImageContent.from("data:image/svg+xml;base64," + base64Data);
        GeminiContent.GeminiPart svgResult = PartsAndContentsMapper.fromContentToGPart(svgContent);
        assertThat(svgResult.inlineData().mimeType()).isEqualTo("image/svg+xml");
    }

    @Test
    void fromContentToGPart_handlesDataUriAudioWithDifferentMimeTypes() {
        // Test various audio MIME types
        String base64Data = "QXVkaW9EYXRh";

        // WAV
        Audio wavAudio =
                Audio.builder().url("data:audio/wav;base64," + base64Data).build();
        GeminiContent.GeminiPart wavResult = PartsAndContentsMapper.fromContentToGPart(new AudioContent(wavAudio));
        assertThat(wavResult.inlineData().mimeType()).isEqualTo("audio/wav");

        // OGG
        Audio oggAudio =
                Audio.builder().url("data:audio/ogg;base64," + base64Data).build();
        GeminiContent.GeminiPart oggResult = PartsAndContentsMapper.fromContentToGPart(new AudioContent(oggAudio));
        assertThat(oggResult.inlineData().mimeType()).isEqualTo("audio/ogg");

        // FLAC
        Audio flacAudio =
                Audio.builder().url("data:audio/flac;base64," + base64Data).build();
        GeminiContent.GeminiPart flacResult = PartsAndContentsMapper.fromContentToGPart(new AudioContent(flacAudio));
        assertThat(flacResult.inlineData().mimeType()).isEqualTo("audio/flac");
    }

    @Test
    void fromContentToGPart_handlesDataUriVideoWithDifferentMimeTypes() {
        // Test various video MIME types
        String base64Data = "VmlkZW9EYXRh";

        // MP4
        Video mp4Video =
                Video.builder().url("data:video/mp4;base64," + base64Data).build();
        GeminiContent.GeminiPart mp4Result = PartsAndContentsMapper.fromContentToGPart(new VideoContent(mp4Video));
        assertThat(mp4Result.inlineData().mimeType()).isEqualTo("video/mp4");

        // WebM
        Video webmVideo =
                Video.builder().url("data:video/webm;base64," + base64Data).build();
        GeminiContent.GeminiPart webmResult = PartsAndContentsMapper.fromContentToGPart(new VideoContent(webmVideo));
        assertThat(webmResult.inlineData().mimeType()).isEqualTo("video/webm");

        // MPEG
        Video mpegVideo =
                Video.builder().url("data:video/mpeg;base64," + base64Data).build();
        GeminiContent.GeminiPart mpegResult = PartsAndContentsMapper.fromContentToGPart(new VideoContent(mpegVideo));
        assertThat(mpegResult.inlineData().mimeType()).isEqualTo("video/mpeg");
    }

    @Test
    void fromContentToGPart_mapsDetailLevelToMediaResolution_whenPerPartEnabled() {
        // Given
        String base64Image =
                "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8DwHwAFBQIAX8jx0gAAAABJRU5ErkJggg==";

        // Test LOW -> MEDIA_RESOLUTION_LOW
        ImageContent lowContent = ImageContent.from(base64Image, "image/png", ImageContent.DetailLevel.LOW);
        GeminiContent.GeminiPart lowResult = PartsAndContentsMapper.fromContentToGPart(lowContent, true);
        assertThat(lowResult.mediaResolution()).isNotNull();
        assertThat(lowResult.mediaResolution().level()).isEqualTo(GeminiMediaResolutionLevel.MEDIA_RESOLUTION_LOW);

        // Test MEDIUM -> MEDIA_RESOLUTION_MEDIUM
        ImageContent mediumContent = ImageContent.from(base64Image, "image/png", ImageContent.DetailLevel.MEDIUM);
        GeminiContent.GeminiPart mediumResult = PartsAndContentsMapper.fromContentToGPart(mediumContent, true);
        assertThat(mediumResult.mediaResolution()).isNotNull();
        assertThat(mediumResult.mediaResolution().level())
                .isEqualTo(GeminiMediaResolutionLevel.MEDIA_RESOLUTION_MEDIUM);

        // Test HIGH -> MEDIA_RESOLUTION_HIGH
        ImageContent highContent = ImageContent.from(base64Image, "image/png", ImageContent.DetailLevel.HIGH);
        GeminiContent.GeminiPart highResult = PartsAndContentsMapper.fromContentToGPart(highContent, true);
        assertThat(highResult.mediaResolution()).isNotNull();
        assertThat(highResult.mediaResolution().level()).isEqualTo(GeminiMediaResolutionLevel.MEDIA_RESOLUTION_HIGH);

        // Test ULTRA_HIGH -> MEDIA_RESOLUTION_ULTRA_HIGH
        ImageContent ultraHighContent =
                ImageContent.from(base64Image, "image/png", ImageContent.DetailLevel.ULTRA_HIGH);
        GeminiContent.GeminiPart ultraHighResult = PartsAndContentsMapper.fromContentToGPart(ultraHighContent, true);
        assertThat(ultraHighResult.mediaResolution()).isNotNull();
        assertThat(ultraHighResult.mediaResolution().level())
                .isEqualTo(GeminiMediaResolutionLevel.MEDIA_RESOLUTION_ULTRA_HIGH);

        // Test AUTO -> MEDIA_RESOLUTION_UNSPECIFIED
        ImageContent autoContent = ImageContent.from(base64Image, "image/png", ImageContent.DetailLevel.AUTO);
        GeminiContent.GeminiPart autoResult = PartsAndContentsMapper.fromContentToGPart(autoContent, true);
        assertThat(autoResult.mediaResolution()).isNotNull();
        assertThat(autoResult.mediaResolution().level())
                .isEqualTo(GeminiMediaResolutionLevel.MEDIA_RESOLUTION_UNSPECIFIED);
    }

    @Test
    void fromContentToGPart_doesNotMapMediaResolution_whenPerPartDisabled() {
        // Given
        String base64Image =
                "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8DwHwAFBQIAX8jx0gAAAABJRU5ErkJggg==";
        ImageContent highContent = ImageContent.from(base64Image, "image/png", ImageContent.DetailLevel.HIGH);

        // When - mediaResolutionPerPartEnabled is false (default)
        GeminiContent.GeminiPart result = PartsAndContentsMapper.fromContentToGPart(highContent, false);

        // Then
        assertThat(result.mediaResolution()).isNull();
    }

    @Test
    void fromContentToGPart_preservesMediaResolution_forDataUriWithDetailLevel() {
        // Given
        String base64Image =
                "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8DwHwAFBQIAX8jx0gAAAABJRU5ErkJggg==";
        String dataUri = "data:image/png;base64," + base64Image;
        ImageContent imageContent = new ImageContent(dataUri, ImageContent.DetailLevel.ULTRA_HIGH);

        // When
        GeminiContent.GeminiPart result = PartsAndContentsMapper.fromContentToGPart(imageContent, true);

        // Then
        assertThat(result.inlineData()).isNotNull();
        assertThat(result.mediaResolution()).isNotNull();
        assertThat(result.mediaResolution().level()).isEqualTo(GeminiMediaResolutionLevel.MEDIA_RESOLUTION_ULTRA_HIGH);
    }

    @Test
    void fromMessageToGContent_propagatesMediaResolutionPerPartEnabled() {
        // Given
        String base64Image =
                "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8DwHwAFBQIAX8jx0gAAAABJRU5ErkJggg==";
        ImageContent imageContent = ImageContent.from(base64Image, "image/png", ImageContent.DetailLevel.HIGH);
        UserMessage userMessage = UserMessage.from(imageContent);

        // When
        List<GeminiContent> result =
                PartsAndContentsMapper.fromMessageToGContent(List.of(userMessage), null, false, true);

        // Then
        assertThat(result).hasSize(1);
        assertThat(result.get(0).parts()).hasSize(1);
        assertThat(result.get(0).parts().get(0).mediaResolution()).isNotNull();
        assertThat(result.get(0).parts().get(0).mediaResolution().level())
                .isEqualTo(GeminiMediaResolutionLevel.MEDIA_RESOLUTION_HIGH);
    }
}
