package dev.langchain4j.atif;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

/** A serialized invocation. No reference to the original messages or model is retained. */
public record AtifTrajectory(UUID invocationId, String json) {

    /** Writes UTF-8 without flushing or closing the caller's stream. */
    public void writeTo(OutputStream stream) throws IOException {
        stream.write(json.getBytes(StandardCharsets.UTF_8));
    }

    /** Writes UTF-8 to the given file, replacing any existing content. */
    public void writeTo(Path file) throws IOException {
        Files.writeString(file, json);
    }

    @Override
    public String toString() {
        return "AtifTrajectory[invocationId=" + invocationId + "]";
    }
}
