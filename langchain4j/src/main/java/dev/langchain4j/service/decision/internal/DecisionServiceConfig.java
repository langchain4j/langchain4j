package dev.langchain4j.service.decision.internal;

import static dev.langchain4j.internal.ValidationUtils.ensureNotBlank;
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
        this.instructions = builder.instructions == null ? null : ensureNotBlank(builder.instructions, "instructions");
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
     * The instructions sent with every request of the service, or {@code null} when none are set.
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
