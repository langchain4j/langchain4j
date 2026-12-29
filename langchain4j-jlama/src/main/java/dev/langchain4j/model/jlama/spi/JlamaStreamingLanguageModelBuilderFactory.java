package dev.langchain4j.model.jlama.spi;

import dev.langchain4j.model.jlama.JlamaStreamingLanguageModel;

import java.util.function.Supplier;

/**
 * A factory for building {@link JlamaStreamingLanguageModel.JlamaStreamingLanguageModelBuilder} instances.
 *
 * @deprecated {@link JlamaStreamingLanguageModel} is deprecated: Jlama has had no release since January 2025,
 * so this module will be removed in a future release, not before July 2027.
 * See {@link JlamaStreamingLanguageModel} for the replacements.
 */
@Deprecated(since = "1.26.0-beta36", forRemoval = true)
public interface JlamaStreamingLanguageModelBuilderFactory extends Supplier<JlamaStreamingLanguageModel.JlamaStreamingLanguageModelBuilder> {
}
