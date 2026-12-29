package dev.langchain4j.model.scoring.onnx;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ai.onnxruntime.OrtSession;
import org.junit.jupiter.api.Test;

class OnnxScoringModelTest {

    @Test
    void wrapNativeLibraryLoadFailure_should_preserve_cause_and_provide_actionable_message() {
        UnsatisfiedLinkError cause = new UnsatisfiedLinkError(
                "C:\\Users\\Administrator\\AppData\\Local\\Temp\\onnxruntime-java\\onnxruntime.dll: "
                        + "Dynamic Link Library (DLL) initialization routine failed");

        RuntimeException wrapped = OnnxScoringModel.wrapNativeLibraryLoadFailure(cause);

        assertThat(wrapped.getCause()).isSameAs(cause);
        assertThat(wrapped.getMessage()).contains("ONNX Runtime").contains("Visual C++ Redistributable");
    }

    @Test
    void wrapNativeLibraryLoadFailure_should_handle_no_class_def_found_error() {
        NoClassDefFoundError cause = new NoClassDefFoundError("ai/onnxruntime/OrtSession$SessionOptions");

        RuntimeException wrapped = OnnxScoringModel.wrapNativeLibraryLoadFailure(cause);

        assertThat(wrapped.getCause()).isSameAs(cause);
        assertThat(wrapped.getMessage()).contains("ONNX Runtime");
    }

    @Test
    void builder_should_fail_without_path_to_model() {
        assertThatThrownBy(() -> OnnxScoringModel.builder()
                        .pathToTokenizer("tokenizer.json")
                        .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("pathToModel cannot be null or blank");
    }

    @Test
    void builder_should_fail_without_path_to_tokenizer() {
        assertThatThrownBy(() -> OnnxScoringModel.builder().pathToModel("model.onnx").build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("pathToTokenizer cannot be null or blank");
    }

    @Test
    void builder_should_fail_fast_when_the_same_session_options_are_used_twice() {
        OnnxScoringModel.Builder builder = OnnxScoringModel.builder()
                .pathToModel("does-not-exist.onnx")
                .pathToTokenizer("does-not-exist.json")
                .sessionOptions(new OrtSession.SessionOptions());

        // the first build() fails to load the model, and closes the session options anyway
        assertThatThrownBy(builder::build).isNotInstanceOf(IllegalStateException.class);

        assertThatThrownBy(builder::build)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("closed by the first build()");
    }

    @Test
    void builder_should_accept_new_session_options_after_a_build() {
        OnnxScoringModel.Builder builder = OnnxScoringModel.builder()
                .pathToModel("does-not-exist.onnx")
                .pathToTokenizer("does-not-exist.json")
                .sessionOptions(new OrtSession.SessionOptions());
        assertThatThrownBy(builder::build).isNotInstanceOf(IllegalStateException.class);

        builder.sessionOptions(new OrtSession.SessionOptions());

        assertThatThrownBy(builder::build).isNotInstanceOf(IllegalStateException.class);
    }

    @Test
    void builder_should_validate_paths_before_using_the_session_options() {
        OnnxScoringModel.Builder builder = OnnxScoringModel.builder()
                .pathToModel("does-not-exist.onnx")
                .sessionOptions(new OrtSession.SessionOptions());

        assertThatThrownBy(builder::build)
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("pathToTokenizer cannot be null or blank");

        // the session options were not used, so a complete configuration still gets past the reuse check
        builder.pathToTokenizer("does-not-exist.json");
        assertThatThrownBy(builder::build).isNotInstanceOf(IllegalStateException.class);
    }
}
