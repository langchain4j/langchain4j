package dev.langchain4j.service.guardrail;

import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;

import dev.langchain4j.classloading.ClassMetadataProvider;
import dev.langchain4j.guardrail.Guardrail;
import dev.langchain4j.guardrail.ToolInputGuardrail;
import dev.langchain4j.guardrail.ToolOutputGuardrail;
import dev.langchain4j.guardrail.config.ToolInputGuardrailsConfig;
import dev.langchain4j.guardrail.config.ToolOutputGuardrailsConfig;
import dev.langchain4j.service.guardrail.ToolGuardrailService.Builder;
import dev.langchain4j.spi.classloading.ClassInstanceFactory;
import java.util.List;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;

final class ToolGuardrailServiceBuilder implements Builder {

    private final GuardrailBuilderSettings<ToolInputGuardrail, ToolInputGuardrailsConfig> input =
            new GuardrailBuilderSettings<>();
    private final GuardrailBuilderSettings<ToolOutputGuardrail, ToolOutputGuardrailsConfig> output =
            new GuardrailBuilderSettings<>();

    private ClassInstanceFactory classInstanceFactory;

    ToolGuardrailServiceBuilder(Class<?> aiServiceClass) {
        ensureNotNull(aiServiceClass, "aiServiceClass");
    }

    @Override
    public Builder classInstanceFactory(@Nullable ClassInstanceFactory classInstanceFactory) {
        this.classInstanceFactory = classInstanceFactory;
        this.input.classInstanceFactory(classInstanceFactory);
        this.output.classInstanceFactory(classInstanceFactory);
        return this;
    }

    @Override
    public Builder inputGuardrailsConfig(ToolInputGuardrailsConfig config) {
        this.input.config(config);
        return this;
    }

    @Override
    public Builder outputGuardrailsConfig(ToolOutputGuardrailsConfig config) {
        this.output.config(config);
        return this;
    }

    @Override
    public <I extends ToolInputGuardrail> Builder inputGuardrailClasses(List<Class<? extends I>> guardrailClasses) {
        this.input.guardrailClasses(guardrailClasses);
        return this;
    }

    @Override
    public <O extends ToolOutputGuardrail> Builder outputGuardrailClasses(List<Class<? extends O>> guardrailClasses) {
        this.output.guardrailClasses(guardrailClasses);
        return this;
    }

    @Override
    public <I extends ToolInputGuardrail> Builder inputGuardrails(List<I> guardrails) {
        this.input.guardrails(guardrails);
        return this;
    }

    @Override
    public <O extends ToolOutputGuardrail> Builder outputGuardrails(List<O> guardrails) {
        this.output.guardrails(guardrails);
        return this;
    }

    @Override
    public ToolGuardrailService build() {
        return new DefaultToolGuardrailService(new ToolGuardrailChainResolver(
                globalGuardrails(this.input),
                globalGuardrails(this.output),
                this.input.config().orElse(null),
                this.output.config().orElse(null),
                ClassMetadataProvider.getClassMetadataProviderFactory(),
                this.classInstanceFactory));
    }

    /**
     * The guardrails of the builder in the order they run: the instances, then the guardrails created from the
     * classes, like the AI service guardrails.
     */
    private static <G extends Guardrail<?, ?>> List<GuardrailEntry<G>> globalGuardrails(
            GuardrailBuilderSettings<G, ?> settings) {
        return Stream.concat(
                        settings.guardrailInstances().stream().map(GuardrailEntry::fromInstance),
                        settings.guardrailClasses().stream()
                                .map(guardrailClass ->
                                        GuardrailEntry.<G>fromClass(guardrailClass, settings.create(guardrailClass))))
                .toList();
    }
}
