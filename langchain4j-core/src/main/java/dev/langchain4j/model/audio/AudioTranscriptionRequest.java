package dev.langchain4j.model.audio;

import dev.langchain4j.data.audio.Audio;

/**
 * Request to transcribe audio.
 */
public class AudioTranscriptionRequest {

    private final Audio audio;
    private final String prompt;
    private final String language;
    private final Double temperature;

    private AudioTranscriptionRequest(Builder builder) {
        this.audio = builder.audio;
        this.prompt = builder.prompt;
        this.language = builder.language;
        this.temperature = builder.temperature;
    }

    /**
     * @return Audio data to transcribe
     */
    public Audio audio() {
        return audio;
    }

    /**
     * @return The prompt to guide the model's transcription, or {@code null} if it was not set
     */
    public String prompt() {
        return prompt;
    }

    /**
     * @return The language code to use for the transcription, or {@code null} if it was not set
     */
    public String language() {
        return language;
    }

    /**
     * @return The temperature for the transcription (0.0-1.0), or {@code null} if it was not set
     */
    public Double temperature() {
        return temperature;
    }

    public static Builder builder() {
        return new Builder();
    }

    public static Builder builder(Audio audio) {
        return new Builder().audio(audio);
    }

    public static class Builder {
        private Audio audio;
        private String prompt;
        private String language;
        private Double temperature;

        /**
         * Sets the audio data to transcribe.
         *
         * @param audio The audio data
         * @return builder
         */
        public Builder audio(Audio audio) {
            this.audio = audio;
            return this;
        }

        /**
         * Sets an optional text prompt to guide the model's transcription.
         *
         * @param prompt The text prompt
         * @return builder
         */
        public Builder prompt(String prompt) {
            this.prompt = prompt;
            return this;
        }

        /**
         * Sets the language of the audio for more accurate transcription.
         *
         * @param language The language code (e.g., "en", "fr", "es")
         * @return builder
         */
        public Builder language(String language) {
            this.language = language;
            return this;
        }

        /**
         * Sets the temperature parameter for controlling randomness in the transcription.
         *
         * @param temperature A value between 0.0 and 1.0
         * @return builder
         */
        public Builder temperature(Double temperature) {
            this.temperature = temperature;
            return this;
        }

        public AudioTranscriptionRequest build() {
            if (audio == null) {
                throw new IllegalStateException("Audio must be provided");
            }
            return new AudioTranscriptionRequest(this);
        }
    }
}
