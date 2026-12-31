package dev.langchain4j.model.audio;


/**
 * Response containing the transcription of an audio file.
 */
public class AudioTranscriptionResponse {

    private final String text;

    /**
     * Creates a new response with the given text.
     *
     * @param text The transcribed text, or {@code null} if the model returned no text
     */
    public AudioTranscriptionResponse(String text) {
        this.text = text;
    }

    /**
     * @return The transcribed text, or {@code null} if the model returned no text
     */
    public String text() {
        return text;
    }

    /**
     * Creates a new response with the given text.
     *
     * @param text The transcribed text, or {@code null} if the model returned no text
     * @return A new response
     */
    public static AudioTranscriptionResponse from(String text) {
        return new AudioTranscriptionResponse(text);
    }
}
