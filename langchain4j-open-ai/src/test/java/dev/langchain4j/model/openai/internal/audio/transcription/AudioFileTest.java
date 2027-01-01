package dev.langchain4j.model.openai.internal.audio.transcription;

import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.data.audio.Audio;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class AudioFileTest {

    private static AudioFile audioFile(String mimeType) {
        return AudioFile.from(
                Audio.builder().binaryData(new byte[] {1}).mimeType(mimeType).build());
    }

    @ParameterizedTest
    @CsvSource({
        "audio/flac, audio_file.flac",
        "audio/mpeg, audio_file.mp3",
        "audio/mp4, audio_file.mp4",
        "audio/m4a, audio_file.m4a",
        "audio/ogg, audio_file.ogg",
        "audio/wav, audio_file.wav",
        "audio/webm, audio_file.webm"
    })
    void should_use_the_extension_of_a_known_mime_type(String mimeType, String expectedFileName) {
        assertThat(audioFile(mimeType).fileName()).isEqualTo(expectedFileName);
    }

    @ParameterizedTest
    @CsvSource(
            delimiter = '|',
            value = {
                // MediaRecorder in browsers
                "audio/webm;codecs=opus | audio_file.webm",
                "audio/ogg; codecs=opus | audio_file.ogg",
                "audio/mp4;codecs=mp4a.40.2 | audio_file.mp4",
                // case-insensitive
                "Audio/MPEG | audio_file.mp3",
                "' audio/wav ' | audio_file.wav",
                // common aliases
                "audio/mp3 | audio_file.mp3",
                "audio/x-m4a | audio_file.m4a",
                "audio/x-flac | audio_file.flac",
                "audio/vnd.wave | audio_file.wav"
            })
    void should_use_the_extension_of_a_mime_type_with_parameters_other_case_or_alias(
            String mimeType, String expectedFileName) {
        assertThat(audioFile(mimeType).fileName()).isEqualTo(expectedFileName);
    }

    @Test
    void should_send_the_mime_type_as_given() {
        assertThat(audioFile("audio/webm;codecs=opus").mimeType()).isEqualTo("audio/webm;codecs=opus");
    }

    @Test
    void should_use_no_extension_for_an_unknown_or_missing_mime_type() {
        assertThat(audioFile("application/octet-stream").fileName()).isEqualTo("audio_file");
        assertThat(audioFile(null).fileName()).isEqualTo("audio_file");
    }
}
