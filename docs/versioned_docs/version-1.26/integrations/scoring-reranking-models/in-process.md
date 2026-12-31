---
sidebar_position: 1
---

# In-process (ONNX)

LangChain4j provides local scoring (reranking) models,
powered by [ONNX runtime](https://onnxruntime.ai/docs/get-started/with-java.html), running in the same Java process.

Many models (e.g., from [Hugging Face](https://huggingface.co/)) can be used,
as long as they are in the ONNX format.

Information on how to convert models into ONNX format can be found [here](https://huggingface.co/docs/optimum/exporters/onnx/usage_guides/export_a_model).

Many models already converted to ONNX format are available [here](https://huggingface.co/Xenova).

:::warning
**Load only model files you trust.**
An ONNX model file is not just data: ONNX runtime parses it with native code,
and a crafted model file can exploit flaws in the runtime, for example to read other files on your machine or to crash the JVM.
Use models from sources you trust, or models you converted yourself.
:::

### Usage

By default, scoring (reranking) model uses the CPU. 
```xml
<dependency>
    <groupId>dev.langchain4j</groupId>
    <artifactId>langchain4j-onnx-scoring</artifactId>
    <version>1.26.0-beta36</version>
</dependency>
```
```java
try (OnnxScoringModel scoringModel = OnnxScoringModel.builder()
        .pathToModel("/home/langchain4j/model.onnx")
        .pathToTokenizer("/home/langchain4j/tokenizer.json")
        .build()) {

    Response<Double> response = scoringModel.score("passage", "query");
    Double score = response.content();
}
```

The builder also has these options:

- `modelMaxLength(...)`: the maximum input length of the model, in tokens. The query and the passage are truncated
  together to at most this value minus 2 tokens. Default: 510. The value your model supports is `model_max_length` in its
  `tokenizer_config.json`.
- `normalize(...)`: `true` returns scores from 0 to 1 (with the sigmoid function). Default: `false`, the raw scores of
  the model. The score is the first output value of the model for each query and passage, so use a model that gives
  its relevance score there (a cross-encoder with one output).
- `sessionOptions(...)`: the ONNX runtime session options, for example to use the GPU (see below).
- `listeners(...)`: the `ScoringModelListener`s notified before each scoring request, after each response and on
  errors.

`OnnxScoringModel` implements `AutoCloseable`; close it when it is no longer needed to release its native resources.
Loading a model takes time, so an application usually creates it once, reuses it, and closes it at shutdown.

:::note Windows
ONNX runtime needs version 14.40 or newer of the Microsoft Visual C++ runtime library `msvcp140.dll`.
Many JDKs ship their own copy of this file in their `bin` folder, and Windows uses that copy first.
If your JDK ships an older copy, the model fails to load, and the root cause of the error is
`java.lang.UnsatisfiedLinkError: ...\onnxruntime.dll: A dynamic link library (DLL) initialization routine failed`.
To fix it, update your JDK to a recent build that ships `msvcp140.dll` version 14.40 or newer.
:::

If you want to use the GPU, `onnxruntime_gpu` version can be found
[here](https://onnxruntime.ai/docs/execution-providers/CUDA-ExecutionProvider.html).
```xml
<dependency>
    <groupId>dev.langchain4j</groupId>
    <artifactId>langchain4j-onnx-scoring</artifactId>
    <version>1.26.0-beta36</version>
    <exclusions>
        <exclusion>
            <groupId>com.microsoft.onnxruntime</groupId>
            <artifactId>onnxruntime</artifactId>
        </exclusion>
    </exclusions>
</dependency>

<!-- use the same version as the onnxruntime dependency of langchain4j-onnx-scoring; 1.23.2 needs CUDA 12.x (12.8 or newer) and cuDNN 9 -->
<dependency>
    <groupId>com.microsoft.onnxruntime</groupId>
    <artifactId>onnxruntime_gpu</artifactId>
    <version>1.23.2</version>
</dependency>
```

```java
String pathToModel = "/home/langchain4j/model.onnx";
String pathToTokenizer = "/home/langchain4j/tokenizer.json";

OrtSession.SessionOptions options = new OrtSession.SessionOptions();
options.addCUDA(0); // throws the checked OrtException

try (OnnxScoringModel scoringModel = OnnxScoringModel.builder()
        .pathToModel(pathToModel)
        .pathToTokenizer(pathToTokenizer)
        .sessionOptions(options)
        .build()) {

    Response<Double> response = scoringModel.score("passage", "query");
    Double score = response.content();
}
```

`build()` closes the session options when it loads the model, also when loading fails, so create new
`SessionOptions` for each model and for each new attempt.
