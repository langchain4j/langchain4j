package dev.langchain4j.model.anthropic;

import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;

import dev.langchain4j.Experimental;
import dev.langchain4j.model.catalog.ModelDescription;
import java.util.Objects;

/**
 * A single Anthropic model, as described by {@link AnthropicModelCatalog#describeModel(String)}:
 * the provider-neutral {@link ModelDescription} together with the {@link AnthropicModelCapabilities}
 * that Anthropic reports for the model.
 */
@Experimental
public class AnthropicModelDescription {

    private final ModelDescription modelDescription;
    private final AnthropicModelCapabilities capabilities;

    public AnthropicModelDescription(ModelDescription modelDescription, AnthropicModelCapabilities capabilities) {
        this.modelDescription = ensureNotNull(modelDescription, "modelDescription");
        this.capabilities = capabilities;
    }

    /**
     * Returns the model id, display name, creation date and token limits of the model.
     *
     * @return the provider-neutral description of the model
     */
    public ModelDescription modelDescription() {
        return modelDescription;
    }

    /**
     * Returns the capabilities Anthropic reports for the model.
     *
     * @return the capabilities, or {@code null} if the API does not report any
     * (for example, an Anthropic-compatible endpoint that does not serve them)
     */
    public AnthropicModelCapabilities capabilities() {
        return capabilities;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof AnthropicModelDescription that)) return false;
        return Objects.equals(modelDescription, that.modelDescription)
                && Objects.equals(capabilities, that.capabilities);
    }

    @Override
    public int hashCode() {
        return Objects.hash(modelDescription, capabilities);
    }

    @Override
    public String toString() {
        return "AnthropicModelDescription{modelDescription=" + modelDescription + ", capabilities=" + capabilities
                + '}';
    }
}
