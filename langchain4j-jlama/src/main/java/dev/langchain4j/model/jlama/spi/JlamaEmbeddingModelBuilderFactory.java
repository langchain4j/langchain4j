package dev.langchain4j.model.jlama.spi;

import dev.langchain4j.model.jlama.JlamaEmbeddingModel;

import java.util.function.Supplier;

/**
 * A factory for building {@link JlamaEmbeddingModel.JlamaEmbeddingModelBuilder} instances.
 *
 * @deprecated {@link JlamaEmbeddingModel} is deprecated: Jlama has had no release since January 2025,
 * so this module will be removed in a future release, not before July 2027.
 * See {@link JlamaEmbeddingModel} for the replacements.
 */
@Deprecated(since = "1.26.0-beta36", forRemoval = true)
public interface JlamaEmbeddingModelBuilderFactory extends Supplier<JlamaEmbeddingModel.JlamaEmbeddingModelBuilder> {
}
