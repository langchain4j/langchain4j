package dev.langchain4j.model.scoring.onnx;

import static dev.langchain4j.internal.Utils.getOrDefault;
import static dev.langchain4j.internal.ValidationUtils.ensureNotBlank;

import ai.onnxruntime.OrtSession;
import org.jspecify.annotations.Nullable;

/**
 * A scoring (reranking) model that runs within your Java application's process
 * using <a href="https://onnxruntime.ai/">ONNX runtime</a>.
 * <br>
 * Many models (e.g., from <a href="https://huggingface.co/">HuggingFace</a>) can be used,
 * as long as they are in the ONNX format.
 * <p>
 * Load only model files you trust. ONNX runtime parses the model file with native code,
 * and a crafted model file can exploit flaws in the runtime,
 * for example to read other files on your machine or to crash the JVM.
 * <p>
 * Create it with {@link #builder()}:
 * <pre>{@code
 * OnnxScoringModel scoringModel = OnnxScoringModel.builder()
 *         .pathToModel("/path/to/model.onnx")
 *         .pathToTokenizer("/path/to/tokenizer.json")
 *         .build();
 * }</pre>
 */
public class OnnxScoringModel extends AbstractInProcessScoringModel {

    private static final int DEFAULT_MODEL_MAX_LENGTH = 510; // 512 - 2 (special tokens [CLS] and [SEP])

    private static final boolean DEFAULT_NORMALIZE = false;

    private final OnnxScoringBertCrossEncoder onnxBertBiEncoder;

    public OnnxScoringModel(String pathToModel, String pathToTokenizer) {
        this.onnxBertBiEncoder = loadFromFileSystem(
                pathToModel, newDefaultSessionOptions(), pathToTokenizer, DEFAULT_MODEL_MAX_LENGTH, DEFAULT_NORMALIZE);
    }

    public OnnxScoringModel(String pathToModel, OrtSession.SessionOptions options, String pathToTokenizer) {
        this.onnxBertBiEncoder =
                loadFromFileSystem(pathToModel, options, pathToTokenizer, DEFAULT_MODEL_MAX_LENGTH, DEFAULT_NORMALIZE);
    }

    public OnnxScoringModel(String pathToModel, String pathToTokenizer, int modelMaxLength) {
        this.onnxBertBiEncoder = loadFromFileSystem(
                pathToModel, newDefaultSessionOptions(), pathToTokenizer, modelMaxLength, DEFAULT_NORMALIZE);
    }

    public OnnxScoringModel(
            String pathToModel,
            OrtSession.SessionOptions options,
            String pathToTokenizer,
            int modelMaxLength,
            boolean normalize) {
        this.onnxBertBiEncoder = loadFromFileSystem(pathToModel, options, pathToTokenizer, modelMaxLength, normalize);
    }

    private OnnxScoringModel(Builder builder) {
        this(
                ensureNotBlank(builder.pathToModel, "pathToModel"),
                getOrDefault(builder.sessionOptions, OnnxScoringModel::newDefaultSessionOptions),
                ensureNotBlank(builder.pathToTokenizer, "pathToTokenizer"),
                getOrDefault(builder.modelMaxLength, DEFAULT_MODEL_MAX_LENGTH),
                getOrDefault(builder.normalize, DEFAULT_NORMALIZE));
    }

    /**
     * Creates a builder for an {@link OnnxScoringModel}.
     * {@link Builder#pathToModel(String)} and {@link Builder#pathToTokenizer(String)} are required.
     *
     * @return a new builder
     */
    public static Builder builder() {
        return new Builder();
    }

    protected OnnxScoringBertCrossEncoder model() {
        return this.onnxBertBiEncoder;
    }

    private static OrtSession.SessionOptions newDefaultSessionOptions() {
        try {
            return new OrtSession.SessionOptions();
        } catch (UnsatisfiedLinkError | NoClassDefFoundError | ExceptionInInitializerError e) {
            throw wrapNativeLibraryLoadFailure(e);
        }
    }

    static RuntimeException wrapNativeLibraryLoadFailure(Throwable cause) {
        return new RuntimeException(
                "Failed to initialize ONNX Runtime native library. "
                        + "On Windows, install the latest Microsoft Visual C++ Redistributable for Visual Studio 2015-2022 "
                        + "(see https://learn.microsoft.com/cpp/windows/latest-supported-vc-redist). "
                        + "Also ensure your JVM architecture (x64/ARM64) matches the ONNX Runtime native binary, "
                        + "and that no security software is blocking DLL loading from the temp directory. "
                        + "See https://onnxruntime.ai/docs/install/ for the full list of requirements.",
                cause);
    }

    public static class Builder {

        private String pathToModel;
        private OrtSession.SessionOptions sessionOptions;
        private String pathToTokenizer;
        private Integer modelMaxLength;
        private Boolean normalize;

        /**
         * Sets the path to the model file in the ONNX format. Required.
         *
         * @param pathToModel the path to the {@code .onnx} file
         * @return this builder
         */
        public Builder pathToModel(String pathToModel) {
            this.pathToModel = pathToModel;
            return this;
        }

        /**
         * Sets the path to the tokenizer file of the model (usually {@code tokenizer.json}). Required.
         *
         * @param pathToTokenizer the path to the tokenizer file
         * @return this builder
         */
        public Builder pathToTokenizer(String pathToTokenizer) {
            this.pathToTokenizer = pathToTokenizer;
            return this;
        }

        /**
         * Sets the ONNX Runtime session options, for example to run the model on a GPU or to limit the number of
         * threads. Default: {@code new OrtSession.SessionOptions()}.
         *
         * @param sessionOptions the session options, or {@code null} for the default
         * @return this builder
         */
        public Builder sessionOptions(OrtSession.@Nullable SessionOptions sessionOptions) {
            this.sessionOptions = sessionOptions;
            return this;
        }

        /**
         * Sets the maximum input length of the model, in tokens. Longer input is truncated.
         * The value the model supports is {@code model_max_length} in its {@code tokenizer_config.json}.
         * Default: 510.
         *
         * @param modelMaxLength the maximum number of tokens, or {@code null} for the default
         * @return this builder
         */
        public Builder modelMaxLength(@Nullable Integer modelMaxLength) {
            this.modelMaxLength = modelMaxLength;
            return this;
        }

        /**
         * Sets whether the scores are normalized to the range from 0 to 1 (with the sigmoid function).
         * Default: {@code false}, the model's raw scores are returned.
         *
         * @param normalize {@code true} to normalize the scores, or {@code null} for the default
         * @return this builder
         */
        public Builder normalize(@Nullable Boolean normalize) {
            this.normalize = normalize;
            return this;
        }

        /**
         * Loads the model and the tokenizer.
         *
         * @return the scoring model
         */
        public OnnxScoringModel build() {
            return new OnnxScoringModel(this);
        }
    }
}
