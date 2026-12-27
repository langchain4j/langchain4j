package dev.langchain4j.service.decision.internal;

import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;

import dev.langchain4j.Internal;
import dev.langchain4j.model.decision.DecisionModel;
import dev.langchain4j.service.decision.ThresholdProvider;
import org.jspecify.annotations.Nullable;

/**
 * The configuration of a decision service, shared by all its methods: the service interface, the decision model, the
 * optional {@link ThresholdProvider} and the optional instructions. New options are added here, so that the signatures
 * of {@link DecisionMethod#invoke(DecisionServiceConfig, Object[])} and
 * {@link DecisionMethod#invokeAsync(DecisionServiceConfig, Object[])} stay stable for frameworks.
 */
@Internal
public final class DecisionServiceConfig {

    private final Class<?> serviceInterface;
    private final DecisionModel decisionModel;
    private final ThresholdProvider thresholdProvider;
    private final @Nullable String instructions;

    private DecisionServiceConfig(Builder builder) {
        this.serviceInterface = ensureNotNull(builder.serviceInterface, "serviceInterface");
        this.decisionModel = ensureNotNull(builder.decisionModel, "decisionModel");
        this.thresholdProvider = builder.thresholdProvider;
        if (builder.instructions != null && builder.instructions.isBlank()) {
            throw new IllegalArgumentException("instructions must not be blank; set them to null for no instructions");
        }
        this.instructions = builder.instructions;
    }

    public Class<?> serviceInterface() {
        return serviceInterface;
    }

    public DecisionModel decisionModel() {
        return decisionModel;
    }

    /**
     * The threshold provider, or {@code null} if the default threshold of 0.5 applies.
     */
    public ThresholdProvider thresholdProvider() {
        return thresholdProvider;
    }

    /**
     * The instructions of the service, or {@code null} when none are set. They are sent with every request of the
     * service that has no instructions of its own: instructions set on a request by a framework replace them.
     *
     * @since 1.26.0
     */
    public @Nullable String instructions() {
        return instructions;
    }

    public static Builder builder() {
        return new Builder();
    }

    public static final class Builder {

        private Class<?> serviceInterface;
        private DecisionModel decisionModel;
        private ThresholdProvider thresholdProvider;
        private @Nullable String instructions;

        public Builder serviceInterface(Class<?> serviceInterface) {
            this.serviceInterface = serviceInterface;
            return this;
        }

        public Builder decisionModel(DecisionModel decisionModel) {
            this.decisionModel = decisionModel;
            return this;
        }

        public Builder thresholdProvider(ThresholdProvider thresholdProvider) {
            this.thresholdProvider = thresholdProvider;
            return this;
        }

        /**
         * Sets the instructions of the service, see {@link DecisionServiceConfig#instructions()}.
         *
         * @param instructions the instructions, or {@code null} for none. Must not be blank: {@link #build()} throws an
         *                     {@link IllegalArgumentException} for empty or blank instructions.
         * @since 1.26.0
         */
        public Builder instructions(@Nullable String instructions) {
            this.instructions = instructions;
            return this;
        }

        public DecisionServiceConfig build() {
            return new DecisionServiceConfig(this);
        }
    }
}
