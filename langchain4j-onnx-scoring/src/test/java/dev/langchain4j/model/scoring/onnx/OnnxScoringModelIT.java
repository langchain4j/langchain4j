package dev.langchain4j.model.scoring.onnx;

import ai.onnxruntime.OrtSession;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.output.Response;
import dev.langchain4j.model.scoring.ScoringModel;
import dev.langchain4j.model.scoring.listener.ScoringModelListener;
import dev.langchain4j.model.scoring.listener.ScoringModelRequestContext;
import dev.langchain4j.model.scoring.listener.ScoringModelResponseContext;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNoException;
import static org.assertj.core.data.Percentage.withPercentage;

class OnnxScoringModelIT {

    @TempDir
    private static Path tempDir;

    private static ScoringModel model;

    private static Path modelPath;
    private static Path tokenizerPath;

    @BeforeAll
    static void initModel() throws IOException {

        // I set up a local proxy to download the model
        // System.setProperty("https.proxyHost","127.0.0.1" );
        // System.setProperty("https.proxyPort","7890" );

        URL modelUrl = new URL("https://huggingface.co/Xenova/ms-marco-MiniLM-L-6-v2/resolve/main/onnx/model_quantized.onnx?download=true");
        modelPath = tempDir.resolve("model_quantized.onnx");
        Files.copy(modelUrl.openStream(), modelPath, REPLACE_EXISTING);

        URL tokenizerUrl = new URL("https://huggingface.co/Xenova/ms-marco-MiniLM-L-6-v2/resolve/main/tokenizer.json?download=true");
        tokenizerPath = tempDir.resolve("tokenizer.json");
        Files.copy(tokenizerUrl.openStream(), tokenizerPath, REPLACE_EXISTING);

        // To check the modelMaxLength parameter, refer to the model configuration file at  https://huggingface.co/Xenova/ms-marco-MiniLM-L-6-v2/resolve/main/tokenizer_config.json
        model = new OnnxScoringModel(modelPath.toString(), new OrtSession.SessionOptions(), tokenizerPath.toString(), 512, false);
    }

    private OnnxScoringModel createModel() {
        return new OnnxScoringModel(modelPath.toString(), new OrtSession.SessionOptions(), tokenizerPath.toString(), 512, false);
    }

    @Test
    void should_score_multiple_segments_with_all_parameters() {
        List<TextSegment> segments = new ArrayList<>();
        segments.add(TextSegment.from("Berlin has a population of 3,520,031 registered inhabitants in an area of 891.82 square kilometers."));
        segments.add(TextSegment.from("New York City is famous for the Metropolitan Museum of Art."));

        String query = "How many people live in Berlin?";

        // when
        Response<List<Double>> response = model.scoreAll(segments, query);

        // then
        List<Double> scores = response.content();
        assertThat(scores).hasSize(2);

        // python output results on https://huggingface.co/Xenova/ms-marco-MiniLM-L-6-v2: [ 8.663132667541504, -11.245542526245117 ]
        assertThat(scores.get(0)).isCloseTo(8.663132667541504, withPercentage(0.1));
        assertThat(scores.get(1)).isCloseTo(-11.245542526245117, withPercentage(0.1));

        assertThat(response.tokenUsage().totalTokenCount()).isGreaterThan(0);

        assertThat(response.finishReason()).isNull();
    }

    @Test
    void should_implement_autocloseable() {
        assertThat(model).isInstanceOf(AutoCloseable.class);
    }

    @Test
    void should_close_without_exception() {
        OnnxScoringModel closeable = createModel();
        assertThatNoException().isThrownBy(closeable::close);
    }

    @Test
    void should_be_usable_with_try_with_resources() {
        List<TextSegment> segments = new ArrayList<>();
        segments.add(TextSegment.from("Berlin has a population of 3,520,031 registered inhabitants in an area of 891.82 square kilometers."));

        try (OnnxScoringModel m = createModel()) {
            Response<List<Double>> response = m.scoreAll(segments, "How many people live in Berlin?");

            assertThat(response.content()).hasSize(1);
            assertThat(response.content().get(0)).isCloseTo(8.663132667541504, withPercentage(1));
        }
    }

    @Test
    void should_allow_calling_close_multiple_times() {
        OnnxScoringModel closeable = createModel();
        assertThatNoException().isThrownBy(() -> {
            closeable.close();
            closeable.close();
        });
    }

    @Test
    void builder_with_defaults_should_score_like_the_constructor_with_defaults() {
        List<TextSegment> segments = List.of(
                TextSegment.from("Berlin has a population of 3,520,031 registered inhabitants in an area of 891.82 square kilometers."),
                TextSegment.from("New York City is famous for the Metropolitan Museum of Art."));
        String query = "How many people live in Berlin?";

        try (OnnxScoringModel built = OnnxScoringModel.builder()
                        .pathToModel(modelPath.toString())
                        .pathToTokenizer(tokenizerPath.toString())
                        .build();
                OnnxScoringModel constructed = new OnnxScoringModel(modelPath.toString(), tokenizerPath.toString())) {

            assertThat(built.scoreAll(segments, query).content())
                    .isEqualTo(constructed.scoreAll(segments, query).content());
        }
    }

    @Test
    void builder_should_apply_all_values() {
        List<TextSegment> segments = List.of(TextSegment.from(
                "Berlin has a population of 3,520,031 registered inhabitants in an area of 891.82 square kilometers."));
        String query = "How many people live in Berlin?";
        List<Object> notified = new CopyOnWriteArrayList<>();
        ScoringModelListener listener = new ScoringModelListener() {

            @Override
            public void onRequest(ScoringModelRequestContext requestContext) {
                notified.add(requestContext);
            }

            @Override
            public void onResponse(ScoringModelResponseContext responseContext) {
                notified.add(responseContext);
            }
        };

        try (OnnxScoringModel built = OnnxScoringModel.builder()
                        .pathToModel(modelPath.toString())
                        .sessionOptions(new OrtSession.SessionOptions())
                        .pathToTokenizer(tokenizerPath.toString())
                        .modelMaxLength(512)
                        .normalize(true)
                        .listeners(listener)
                        .build()) {

            Double score = built.scoreAll(segments, query).content().get(0);

            // normalized: sigmoid(8.66) is close to 1
            assertThat(score).isBetween(0.99, 1.0);
            assertThat(notified)
                    .hasExactlyElementsOfTypes(ScoringModelRequestContext.class, ScoringModelResponseContext.class);
        }
    }

    @Test
    void builder_should_apply_model_max_length() {
        // the answer is at the end of a long passage, so a short limit truncates it away
        String filler = "The weather in many European cities changes quickly during the spring months. ".repeat(20);
        List<TextSegment> segments = List.of(TextSegment.from(
                filler + "Berlin has a population of 3,520,031 registered inhabitants."));
        String query = "How many people live in Berlin?";

        try (OnnxScoringModel withDefault = OnnxScoringModel.builder()
                        .pathToModel(modelPath.toString())
                        .pathToTokenizer(tokenizerPath.toString())
                        .build();
                OnnxScoringModel withShortLimit = OnnxScoringModel.builder()
                        .pathToModel(modelPath.toString())
                        .pathToTokenizer(tokenizerPath.toString())
                        .modelMaxLength(32)
                        .build()) {

            Response<List<Double>> full = withDefault.scoreAll(segments, query);
            Response<List<Double>> truncated = withShortLimit.scoreAll(segments, query);

            assertThat(truncated.content().get(0)).isLessThan(full.content().get(0));
            assertThat(truncated.tokenUsage().inputTokenCount()).isLessThan(full.tokenUsage().inputTokenCount());
        }
    }
}
