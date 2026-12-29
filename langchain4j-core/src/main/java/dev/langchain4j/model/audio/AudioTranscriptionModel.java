package dev.langchain4j.model.audio;

import dev.langchain4j.data.audio.Audio;
import dev.langchain4j.model.ModelProvider;

import static dev.langchain4j.model.ModelProvider.OTHER;

/**
 * A model that can transcribe audio into text.
 */
public interface AudioTranscriptionModel {

    /**
     * Given an audio transcription request, generates a transcription.
     *
     * @param request The transcription request containing the audio file and optional parameters
     * @return The generated transcription response
     */
    AudioTranscriptionResponse transcribe(AudioTranscriptionRequest request);

    /**
     * Convenience method for simple transcription needs.
     * Given an audio file, generates a transcription.
     *
     * @param audio The audio file to generate a transcription from
     * @return The generated transcription as a plain string, or {@code null} if the model returned no text
     */
    default String transcribeToText(Audio audio) {
        AudioTranscriptionRequest request =
                AudioTranscriptionRequest.builder(audio).build();
        AudioTranscriptionResponse response = transcribe(request);
        return response.text();
    }

    default ModelProvider provider() {
        return OTHER;
    }
}
