package dev.langchain4j.model.openai;

import static dev.langchain4j.internal.Utils.copy;
import static dev.langchain4j.internal.Utils.getOrDefault;

import dev.langchain4j.model.chat.request.ChatRequestParameters;
import dev.langchain4j.model.chat.request.DefaultChatRequestParameters;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

public class OpenAiResponsesChatRequestParameters extends DefaultChatRequestParameters {

    public static final OpenAiResponsesChatRequestParameters EMPTY =
            OpenAiResponsesChatRequestParameters.builder().build();

    private final String previousResponseId;
    private final Integer maxToolCalls;
    private final Boolean parallelToolCalls;
    private final Integer topLogprobs;
    private final String truncation;
    private final List<String> include;
    private final String serviceTier;
    private final String safetyIdentifier;
    private final String promptCacheKey;
    private final String promptCacheRetention;
    private final OpenAiPromptCacheOptions promptCacheOptions;
    private final String reasoningEffort;
    private final String reasoningSummary;
    private final String textVerbosity;
    private final Boolean streamIncludeObfuscation;
    private final Boolean store;
    private final Boolean strictTools;
    private final Boolean strictJsonSchema;
    private final List<Map<String, Object>> serverTools;
    private final Map<String, Object> customParameters;

    private OpenAiResponsesChatRequestParameters(Builder builder) {
        super(builder);
        this.previousResponseId = builder.previousResponseId;
        this.maxToolCalls = builder.maxToolCalls;
        this.parallelToolCalls = builder.parallelToolCalls;
        this.topLogprobs = builder.topLogprobs;
        this.truncation = builder.truncation;
        this.include = copy(builder.include);
        this.serviceTier = builder.serviceTier;
        this.safetyIdentifier = builder.safetyIdentifier;
        this.promptCacheKey = builder.promptCacheKey;
        this.promptCacheRetention = builder.promptCacheRetention;
        this.promptCacheOptions = builder.promptCacheOptions;
        this.reasoningEffort = builder.reasoningEffort;
        this.reasoningSummary = builder.reasoningSummary;
        this.textVerbosity = builder.textVerbosity;
        this.streamIncludeObfuscation = builder.streamIncludeObfuscation;
        this.store = builder.store;
        this.strictTools = builder.strictTools;
        this.strictJsonSchema = builder.strictJsonSchema;
        this.serverTools = copy(builder.serverTools);
        this.customParameters = snapshotJsonObject(builder.customParameters);
    }

    private static Map<String, Object> snapshotJsonObject(Map<?, ?> object) {
        if (object == null || object.isEmpty()) {
            return Map.of();
        }

        Map<String, Object> snapshot = new LinkedHashMap<>();
        object.forEach((key, value) -> {
            if (!(key instanceof String name)) {
                throw new IllegalArgumentException("Custom Responses parameter keys must be strings");
            }
            snapshot.put(name, snapshotJsonValue(value));
        });
        return Collections.unmodifiableMap(snapshot);
    }

    private static Object snapshotJsonValue(Object value) {
        if (value instanceof Map<?, ?> object) {
            return snapshotJsonObject(object);
        }
        if (value instanceof List<?> list) {
            List<Object> snapshot = new ArrayList<>(list.size());
            list.forEach(item -> snapshot.add(snapshotJsonValue(item)));
            return Collections.unmodifiableList(snapshot);
        }
        if (value == null
                || value instanceof String
                || value instanceof Boolean
                || value instanceof Byte
                || value instanceof Short
                || value instanceof Integer
                || value instanceof Long
                || value.getClass() == BigInteger.class
                || value.getClass() == BigDecimal.class
                || (value instanceof Float floatValue && Float.isFinite(floatValue))
                || (value instanceof Double doubleValue && Double.isFinite(doubleValue))) {
            return value;
        }
        throw new IllegalArgumentException("Custom Responses parameters must be JSON values, but found "
                + value.getClass().getName());
    }

    public String previousResponseId() {
        return previousResponseId;
    }

    public Integer maxToolCalls() {
        return maxToolCalls;
    }

    public Boolean parallelToolCalls() {
        return parallelToolCalls;
    }

    public Integer topLogprobs() {
        return topLogprobs;
    }

    public String truncation() {
        return truncation;
    }

    public List<String> include() {
        return include;
    }

    public String serviceTier() {
        return serviceTier;
    }

    public String safetyIdentifier() {
        return safetyIdentifier;
    }

    public String promptCacheKey() {
        return promptCacheKey;
    }

    /**
     * Returns {@code prompt_cache_retention}, which applies to models older than {@code gpt-5.6}.
     * On {@code gpt-5.6} and later use {@link #promptCacheOptions()} instead; OpenAI rejects a request
     * that carries both.
     */
    public String promptCacheRetention() {
        return promptCacheRetention;
    }

    /**
     * Returns {@code prompt_cache_options}, supported by {@code gpt-5.6} and later.
     *
     * @since 1.21.0
     */
    public OpenAiPromptCacheOptions promptCacheOptions() {
        return promptCacheOptions;
    }

    public String reasoningEffort() {
        return reasoningEffort;
    }

    public String reasoningSummary() {
        return reasoningSummary;
    }

    public String textVerbosity() {
        return textVerbosity;
    }

    public Boolean streamIncludeObfuscation() {
        return streamIncludeObfuscation;
    }

    public Boolean store() {
        return store;
    }

    public Boolean strictTools() {
        return strictTools;
    }

    public Boolean strictJsonSchema() {
        return strictJsonSchema;
    }

    public List<Map<String, Object>> serverTools() {
        return serverTools;
    }

    /**
     * Additional top-level JSON fields for the Responses request. Fields owned by the model
     * or its transport (such as {@code store} and {@code stream}) are ignored here.
     * Nested maps and lists are unmodifiable.
     */
    public Map<String, Object> customParameters() {
        return customParameters;
    }

    @Override
    public OpenAiResponsesChatRequestParameters overrideWith(ChatRequestParameters that) {
        return OpenAiResponsesChatRequestParameters.builder()
                .overrideWith(this)
                .overrideWith(that)
                .build();
    }

    @Override
    public OpenAiResponsesChatRequestParameters defaultedBy(ChatRequestParameters that) {
        return OpenAiResponsesChatRequestParameters.builder()
                .overrideWith(that)
                .overrideWith(this)
                .build();
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (o == null || getClass() != o.getClass()) return false;
        if (!super.equals(o)) return false;
        OpenAiResponsesChatRequestParameters that = (OpenAiResponsesChatRequestParameters) o;
        return Objects.equals(previousResponseId, that.previousResponseId)
                && Objects.equals(maxToolCalls, that.maxToolCalls)
                && Objects.equals(parallelToolCalls, that.parallelToolCalls)
                && Objects.equals(topLogprobs, that.topLogprobs)
                && Objects.equals(truncation, that.truncation)
                && Objects.equals(include, that.include)
                && Objects.equals(serviceTier, that.serviceTier)
                && Objects.equals(safetyIdentifier, that.safetyIdentifier)
                && Objects.equals(promptCacheKey, that.promptCacheKey)
                && Objects.equals(promptCacheRetention, that.promptCacheRetention)
                && Objects.equals(promptCacheOptions, that.promptCacheOptions)
                && Objects.equals(reasoningEffort, that.reasoningEffort)
                && Objects.equals(reasoningSummary, that.reasoningSummary)
                && Objects.equals(textVerbosity, that.textVerbosity)
                && Objects.equals(streamIncludeObfuscation, that.streamIncludeObfuscation)
                && Objects.equals(store, that.store)
                && Objects.equals(strictTools, that.strictTools)
                && Objects.equals(strictJsonSchema, that.strictJsonSchema)
                && Objects.equals(serverTools, that.serverTools)
                && Objects.equals(customParameters, that.customParameters);
    }

    @Override
    public int hashCode() {
        return Objects.hash(
                super.hashCode(),
                previousResponseId,
                maxToolCalls,
                parallelToolCalls,
                topLogprobs,
                truncation,
                include,
                serviceTier,
                safetyIdentifier,
                promptCacheKey,
                promptCacheRetention,
                promptCacheOptions,
                reasoningEffort,
                reasoningSummary,
                textVerbosity,
                streamIncludeObfuscation,
                store,
                strictTools,
                strictJsonSchema,
                serverTools,
                customParameters);
    }

    public static Builder builder() {
        return new Builder();
    }

    public static class Builder extends DefaultChatRequestParameters.Builder<Builder> {

        private String previousResponseId;
        private Integer maxToolCalls;
        private Boolean parallelToolCalls;
        private Integer topLogprobs;
        private String truncation;
        private List<String> include;
        private String serviceTier;
        private String safetyIdentifier;
        private String promptCacheKey;
        private String promptCacheRetention;
        private OpenAiPromptCacheOptions promptCacheOptions;
        private String reasoningEffort;
        private String reasoningSummary;
        private String textVerbosity;
        private Boolean streamIncludeObfuscation;
        private Boolean store;
        private Boolean strictTools;
        private Boolean strictJsonSchema;
        private List<Map<String, Object>> serverTools;
        private Map<String, Object> customParameters;

        @Override
        public Builder overrideWith(ChatRequestParameters parameters) {
            super.overrideWith(parameters);
            if (parameters instanceof OpenAiResponsesChatRequestParameters p) {
                previousResponseId(getOrDefault(p.previousResponseId(), previousResponseId));
                maxToolCalls(getOrDefault(p.maxToolCalls(), maxToolCalls));
                parallelToolCalls(getOrDefault(p.parallelToolCalls(), parallelToolCalls));
                topLogprobs(getOrDefault(p.topLogprobs(), topLogprobs));
                truncation(getOrDefault(p.truncation(), truncation));
                include(getOrDefault(p.include(), include));
                serviceTier(getOrDefault(p.serviceTier(), serviceTier));
                safetyIdentifier(getOrDefault(p.safetyIdentifier(), safetyIdentifier));
                promptCacheKey(getOrDefault(p.promptCacheKey(), promptCacheKey));
                promptCacheRetention(getOrDefault(p.promptCacheRetention(), promptCacheRetention));
                promptCacheOptions(getOrDefault(p.promptCacheOptions(), promptCacheOptions));
                reasoningEffort(getOrDefault(p.reasoningEffort(), reasoningEffort));
                reasoningSummary(getOrDefault(p.reasoningSummary(), reasoningSummary));
                textVerbosity(getOrDefault(p.textVerbosity(), textVerbosity));
                streamIncludeObfuscation(getOrDefault(p.streamIncludeObfuscation(), streamIncludeObfuscation));
                store(getOrDefault(p.store(), store));
                strictTools(getOrDefault(p.strictTools(), strictTools));
                strictJsonSchema(getOrDefault(p.strictJsonSchema(), strictJsonSchema));
                serverTools(getOrDefault(p.serverTools(), serverTools));
                customParameters(getOrDefault(p.customParameters(), customParameters));
            }
            return this;
        }

        public Builder previousResponseId(String previousResponseId) {
            this.previousResponseId = previousResponseId;
            return this;
        }

        public Builder maxToolCalls(Integer maxToolCalls) {
            this.maxToolCalls = maxToolCalls;
            return this;
        }

        public Builder parallelToolCalls(Boolean parallelToolCalls) {
            this.parallelToolCalls = parallelToolCalls;
            return this;
        }

        public Builder topLogprobs(Integer topLogprobs) {
            this.topLogprobs = topLogprobs;
            return this;
        }

        public Builder truncation(String truncation) {
            this.truncation = truncation;
            return this;
        }

        public Builder include(List<String> include) {
            this.include = include;
            return this;
        }

        public Builder serviceTier(String serviceTier) {
            this.serviceTier = serviceTier;
            return this;
        }

        public Builder safetyIdentifier(String safetyIdentifier) {
            this.safetyIdentifier = safetyIdentifier;
            return this;
        }

        public Builder promptCacheKey(String promptCacheKey) {
            this.promptCacheKey = promptCacheKey;
            return this;
        }

        public Builder promptCacheRetention(String promptCacheRetention) {
            this.promptCacheRetention = promptCacheRetention;
            return this;
        }

        /**
         * @since 1.21.0
         */
        public Builder promptCacheOptions(OpenAiPromptCacheOptions promptCacheOptions) {
            this.promptCacheOptions = promptCacheOptions;
            return this;
        }

        public Builder reasoningEffort(String reasoningEffort) {
            this.reasoningEffort = reasoningEffort;
            return this;
        }

        public Builder reasoningSummary(String reasoningSummary) {
            this.reasoningSummary = reasoningSummary;
            return this;
        }

        public Builder textVerbosity(String textVerbosity) {
            this.textVerbosity = textVerbosity;
            return this;
        }

        public Builder streamIncludeObfuscation(Boolean streamIncludeObfuscation) {
            this.streamIncludeObfuscation = streamIncludeObfuscation;
            return this;
        }

        public Builder store(Boolean store) {
            this.store = store;
            return this;
        }

        public Builder strictTools(Boolean strictTools) {
            this.strictTools = strictTools;
            return this;
        }

        public Builder strictJsonSchema(Boolean strictJsonSchema) {
            this.strictJsonSchema = strictJsonSchema;
            return this;
        }

        public Builder serverTools(List<Map<String, Object>> serverTools) {
            this.serverTools = serverTools;
            return this;
        }

        /**
         * Sets additional top-level JSON fields. A non-empty map on a request replaces the
         * model's default custom fields. Use typed settings for fields already supported by the model.
         * Values must be JSON scalars, string-keyed maps or lists. Nested containers are copied when built.
         */
        public Builder customParameters(Map<String, Object> customParameters) {
            this.customParameters = customParameters;
            return this;
        }

        @Override
        public OpenAiResponsesChatRequestParameters build() {
            return new OpenAiResponsesChatRequestParameters(this);
        }
    }
}
