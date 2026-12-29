package dev.langchain4j.model.google.genai;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.genai.types.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.function.Predicate;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

@EnabledIfEnvironmentVariable(named = "GOOGLE_AI_GEMINI_API_KEY", matches = ".+")
class GoogleGenAiFilesIT {

    private static final String GOOGLE_AI_GEMINI_API_KEY = System.getenv("GOOGLE_AI_GEMINI_API_KEY");
    private static final Duration LIST_FILES_TIMEOUT = Duration.ofSeconds(60);
    private static final Duration LIST_FILES_POLL_INTERVAL = Duration.ofSeconds(2);

    @Test
    void test_file_upload_get_list_delete() throws Exception {
        GoogleGenAiFiles files =
                GoogleGenAiFiles.builder().apiKey(GOOGLE_AI_GEMINI_API_KEY).build();

        Path tempFile = Files.createTempFile("test-gemini", ".txt");
        Files.writeString(tempFile, "Hello World Gemini File API");

        try {
            File file = files.uploadFile(tempFile, "My Test File");
            assertThat(file).isNotNull();
            assertThat(file.name().isPresent()).isTrue();

            String fileName = file.name().get();

            File metadata = files.getMetadata(fileName);
            assertThat(metadata.displayName().orElse("")).isEqualTo("My Test File");

            List<File> allFiles = listFilesUntil(files, containsFile(fileName));
            assertThat(allFiles).isNotEmpty();
            boolean found = allFiles.stream()
                    .anyMatch(f -> f.name().isPresent() && f.name().get().equals(fileName));
            assertThat(found).isTrue();

            files.deleteFile(fileName);
        } finally {
            Files.deleteIfExists(tempFile);
        }
    }

    private static List<File> listFilesUntil(GoogleGenAiFiles files, Predicate<List<File>> condition)
            throws InterruptedException {
        // the list endpoint is eventually consistent: a just uploaded file can take a few seconds to show
        Instant deadline = Instant.now().plus(LIST_FILES_TIMEOUT);
        List<File> listedFiles = files.listFiles();
        while (!condition.test(listedFiles) && Instant.now().isBefore(deadline)) {
            Thread.sleep(LIST_FILES_POLL_INTERVAL.toMillis());
            listedFiles = files.listFiles();
        }
        return listedFiles;
    }

    private static Predicate<List<File>> containsFile(String fileName) {
        return listedFiles -> listedFiles.stream()
                .anyMatch(f -> f.name().isPresent() && f.name().get().equals(fileName));
    }
}
