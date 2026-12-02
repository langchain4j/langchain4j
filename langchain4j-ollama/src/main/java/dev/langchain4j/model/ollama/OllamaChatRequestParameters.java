package dev.langchain4j.model.ollama;

import static dev.langchain4j.internal.Utils.getOrDefault;
import static dev.langchain4j.internal.Utils.quoted;

import dev.langchain4j.model.chat.request.ChatRequestParameters;
import dev.langchain4j.model.chat.request.DefaultChatRequestParameters;
import java.util.Objects;

public class OllamaChatRequestParameters extends DefaultChatRequestParameters {

    public static final OllamaChatRequestParameters EMPTY =
            OllamaChatRequestParameters.builder().build();

    private final Integer mirostat;
    private final Double mirostatEta;
    private final Double mirostatTau;
    private final Integer numCtx;
    private final Integer numThread;
    private final Integer repeatLastN;
    private final Double repeatPenalty;
    private final Integer seed;
    private final Double minP;
    private final Integer keepAlive;
    private final Boolean think;
    private final String thinkingLevel;
    private final Boolean truncate;
    private final Integer numKeep;
    private final Double typicalP;
    private final Integer numBatch;
    private final Integer numGPU;
    private final Integer mainGPU;
    private final Boolean useMmap;

    private OllamaChatRequestParameters(Builder builder) {
        super(builder);
        this.mirostat = builder.mirostat;
        this.mirostatEta = builder.mirostatEta;
        this.mirostatTau = builder.mirostatTau;
        this.numCtx = builder.numCtx;
        this.numThread = builder.numThread;
        this.repeatLastN = builder.repeatLastN;
        this.repeatPenalty = builder.repeatPenalty;
        this.seed = builder.seed;
        this.minP = builder.minP;
        this.keepAlive = builder.keepAlive;
        this.think = builder.think;
        this.thinkingLevel = builder.thinkingLevel;
        this.truncate = builder.truncate;
        this.numKeep = builder.numKeep;
        this.typicalP = builder.typicalP;
        this.numBatch = builder.numBatch;
        this.numGPU = builder.numGPU;
        this.mainGPU = builder.mainGPU;
        this.useMmap = builder.useMmap;
    }

    public Integer mirostat() {
        return mirostat;
    }

    public Double mirostatEta() {
        return mirostatEta;
    }

    public Double mirostatTau() {
        return mirostatTau;
    }

    public Integer numCtx() {
        return numCtx;
    }

    public Integer numThread() {
        return numThread;
    }

    public Boolean useMmap() {
        return useMmap;
    }

    public Integer mainGPU() {
        return mainGPU;
    }

    public Integer numGPU() {
        return numGPU;
    }

    public Integer numBatch() {
        return numBatch;
    }

    public Double typicalP() {
        return typicalP;
    }

    public Integer numKeep() {
        return numKeep;
    }

    public Integer repeatLastN() {
        return repeatLastN;
    }

    public Double repeatPenalty() {
        return repeatPenalty;
    }

    public Integer seed() {
        return seed;
    }

    public Double minP() {
        return minP;
    }

    public Integer keepAlive() {
        return keepAlive;
    }

    public Boolean think() {
        return think;
    }

    public String thinkingLevel() {
        return thinkingLevel;
    }

    public Boolean truncate() {
        return truncate;
    }

    @Override
    public boolean equals(final Object o) {
        if (o == null || getClass() != o.getClass()) return false;
        if (!super.equals(o)) return false;
        OllamaChatRequestParameters that = (OllamaChatRequestParameters) o;
        return Objects.equals(mirostat, that.mirostat)
                && Objects.equals(mirostatEta, that.mirostatEta)
                && Objects.equals(mirostatTau, that.mirostatTau)
                && Objects.equals(numCtx, that.numCtx)
                && Objects.equals(numThread, that.numThread)
                && Objects.equals(numKeep, that.numKeep)
                && Objects.equals(typicalP, that.typicalP)
                && Objects.equals(numBatch, that.numBatch)
                && Objects.equals(numGPU, that.numGPU)
                && Objects.equals(mainGPU, that.mainGPU)
                && Objects.equals(useMmap, that.useMmap)
                && Objects.equals(repeatLastN, that.repeatLastN)
                && Objects.equals(repeatPenalty, that.repeatPenalty)
                && Objects.equals(seed, that.seed)
                && Objects.equals(minP, that.minP)
                && Objects.equals(keepAlive, that.keepAlive)
                && Objects.equals(think, that.think)
                && Objects.equals(thinkingLevel, that.thinkingLevel)
                && Objects.equals(truncate, that.truncate);
    }

    @Override
    public int hashCode() {
        return Objects.hash(
                super.hashCode(),
                mirostat,
                mirostatEta,
                mirostatTau,
                numCtx,
                numThread,
                numKeep,
                typicalP,
                numBatch,
                numGPU,
                mainGPU,
                useMmap,
                repeatLastN,
                repeatPenalty,
                seed,
                minP,
                keepAlive,
                think,
                thinkingLevel,
                truncate);
    }

    @Override
    public String toString() {
        return "OllamaChatRequestParameters{"
                + "modelName=" + quoted(modelName())
                + ", temperature=" + temperature()
                + ", topP=" + topP()
                + ", topK=" + topK()
                + ", frequencyPenalty=" + frequencyPenalty()
                + ", presencePenalty=" + presencePenalty()
                + ", maxOutputTokens=" + maxOutputTokens()
                + ", stopSequences=" + stopSequences()
                + ", toolSpecifications=" + toolSpecifications()
                + ", toolChoice=" + toolChoice()
                + ", responseFormat=" + responseFormat()
                + ", mirostat=" + mirostat
                + ", mirostatEta=" + mirostatEta
                + ", mirostatTau=" + mirostatTau
                + ", numCtx=" + numCtx
                + ", numThread=" + numThread
                + ", numKeep=" + numKeep
                + ", typicalP=" + typicalP
                + ", numBatch=" + numBatch
                + ", numGPU=" + numGPU
                + ", mainGPU=" + mainGPU
                + ", useMmap=" + useMmap
                + ", repeatLastN=" + repeatLastN
                + ", repeatPenalty=" + repeatPenalty
                + ", seed=" + seed
                + ", minP=" + minP
                + ", keepAlive=" + keepAlive
                + ", think=" + think
                + ", thinkingLevel=" + quoted(thinkingLevel)
                + ", truncate=" + truncate
                + '}';
    }

    @Override
    public OllamaChatRequestParameters overrideWith(ChatRequestParameters that) {
        return OllamaChatRequestParameters.builder()
                .overrideWith(this)
                .overrideWith(that)
                .build();
    }

    @Override
    public OllamaChatRequestParameters defaultedBy(ChatRequestParameters that) {
        return OllamaChatRequestParameters.builder()
                .overrideWith(that)
                .overrideWith(this)
                .build();
    }

    public static Builder builder() {
        return new Builder();
    }

    public static class Builder extends DefaultChatRequestParameters.Builder<Builder> {

        private Integer mirostat;
        private Double mirostatEta;
        private Double mirostatTau;
        private Integer numCtx;
        private Integer numThread;
        private Integer repeatLastN;
        private Double repeatPenalty;
        private Integer seed;
        private Double minP;
        private Integer keepAlive;
        private Boolean think;
        private String thinkingLevel;
        private Boolean truncate;
        private Integer numKeep;
        private Double typicalP;
        private Integer numBatch;
        private Integer numGPU;
        private Integer mainGPU;
        private Boolean useMmap;

        @Override
        public Builder overrideWith(ChatRequestParameters parameters) {
            super.overrideWith(parameters);
            if (parameters instanceof OllamaChatRequestParameters ollamaChatRequestParameters) {
                mirostat(getOrDefault(ollamaChatRequestParameters.mirostat, mirostat));
                mirostatEta(getOrDefault(ollamaChatRequestParameters.mirostatEta, mirostatEta));
                mirostatTau(getOrDefault(ollamaChatRequestParameters.mirostatTau, mirostatTau));
                numCtx(getOrDefault(ollamaChatRequestParameters.numCtx, numCtx));
                numThread(getOrDefault(ollamaChatRequestParameters.numThread, numThread));
                numKeep(getOrDefault(ollamaChatRequestParameters.numKeep, numKeep));
                typicalP(getOrDefault(ollamaChatRequestParameters.typicalP, typicalP));
                numBatch(getOrDefault(ollamaChatRequestParameters.numBatch, numBatch));
                numGPU(getOrDefault(ollamaChatRequestParameters.numGPU, numGPU));
                mainGPU(getOrDefault(ollamaChatRequestParameters.mainGPU, mainGPU));
                useMmap(getOrDefault(ollamaChatRequestParameters.useMmap, useMmap));
                repeatLastN(getOrDefault(ollamaChatRequestParameters.repeatLastN, repeatLastN));
                repeatPenalty(getOrDefault(ollamaChatRequestParameters.repeatPenalty, repeatPenalty));
                seed(getOrDefault(ollamaChatRequestParameters.seed, seed));
                minP(getOrDefault(ollamaChatRequestParameters.minP, minP));
                keepAlive(getOrDefault(ollamaChatRequestParameters.keepAlive, keepAlive));
                think(getOrDefault(ollamaChatRequestParameters.think, think));
                thinkingLevel(getOrDefault(ollamaChatRequestParameters.thinkingLevel, thinkingLevel));
                truncate(getOrDefault(ollamaChatRequestParameters.truncate, truncate));
            }
            return this;
        }

        /**
         * Enable Mirostat sampling for controlling perplexity.
         * <p>Default: 0, 0 = disabled, 1 = Mirostat, 2 = Mirostat 2.0</p>
         *
         * @return builder
         */
        public Builder mirostat(Integer mirostat) {
            this.mirostat = mirostat;
            return this;
        }

        /**
         * Influences how quickly the algorithm responds to feedback from the generated text.
         * <p>A lower learning rate will result in slower adjustments,
         * while a higher learning rate will make the algorithm more responsive.</p>
         * <p>Default: 0.1</p>
         *
         * @return builder
         */
        public Builder mirostatEta(Double mirostatEta) {
            this.mirostatEta = mirostatEta;
            return this;
        }

        /**
         * Controls the balance between coherence and diversity of the output.
         * <p>A lower value will result in more focused and coherent text.</p>
         * <p>Default: 5.0</p>
         *
         * @return builder
         */
        public Builder mirostatTau(Double mirostatTau) {
            this.mirostatTau = mirostatTau;
            return this;
        }

        public Builder numCtx(Integer numCtx) {
            this.numCtx = numCtx;
            return this;
        }

        /**
         * Sets the number of threads to use during computation.
         * <p>Useful for CPU-only machines to control CPU utilization.</p>
         * <p>Default: detected automatically</p>
         *
         * @return builder
         */
        public Builder numThread(Integer numThread) {
            this.numThread = numThread;
            return this;
        }

        public Builder numKeep(Integer numKeep) {
            this.numKeep = numKeep;
            return this;
        }

        public Builder typicalP(Double typicalP) {
            this.typicalP = typicalP;
            return this;
        }

        public Builder numBatch(Integer numBatch) {
            this.numBatch = numBatch;
            return this;
        }

        public Builder numGPU(Integer numGPU) {
            this.numGPU = numGPU;
            return this;
        }

        public Builder mainGPU(Integer mainGPU) {
            this.mainGPU = mainGPU;
            return this;
        }

        public Builder useMmap(Boolean useMmap) {
            this.useMmap = useMmap;
            return this;
        }

        public Builder repeatLastN(Integer repeatLastN) {
            this.repeatLastN = repeatLastN;
            return this;
        }

        public Builder repeatPenalty(Double repeatPenalty) {
            this.repeatPenalty = repeatPenalty;
            return this;
        }

        public Builder seed(Integer seed) {
            this.seed = seed;
            return this;
        }

        /**
         * Alternative to the {@code topP}, and aims to ensure a balance of quality and variety.
         * The parameter p represents the minimum probability for a token to be considered,
         * relative to the probability of the most likely token.
         * <p>For example, with p=0.05 and the most likely token having a probability of 0.9,
         * logits with a value less than 0.045 are filtered out.</p>
         * <p>Default: 0.0</p>
         *
         * @return builder
         */
        public Builder minP(Double minP) {
            this.minP = minP;
            return this;
        }

        /**
         * Controls how long the model will stay loaded into memory following the request
         * <p>Default: 5m</p>
         *
         * @return builder
         */
        public Builder keepAlive(Integer keepAlive) {
            this.keepAlive = keepAlive;
            return this;
        }

        /**
         * Controls <a href="https://ollama.com/blog/thinking">thinking</a>.
         * <pre>
         * <code>true</code>: the LLM thinks and returns thoughts in a separate <code>thinking</code> field
         * <code>false</code>: the LLM does not think
         * <code>null</code> (not set): reasoning LLMs (e.g., DeepSeek R1) will prepend thoughts, delimited by <code>&lt;think&gt;</code> and <code>&lt;/think&gt;</code>, to the actual response
         * </pre>
         *
         * @see #thinkingLevel(String)
         * @see OllamaChatModel.Builder#returnThinking(Boolean)
         */
        public Builder think(Boolean think) {
            this.think = think;
            return this;
        }

        /**
         * Sets how much the LLM <a href="https://docs.ollama.com/api/chat">thinks</a>,
         * for models that support thinking levels, e.g. {@code "low"}, {@code "medium"} or {@code "high"}.
         * The supported levels depend on the model.
         * <p>The level is sent in Ollama's {@code think} field instead of {@code true}.
         * If {@link #think(Boolean)} is set to {@code false}, thinking stays disabled and the level is not sent.</p>
         *
         * @see #think(Boolean)
         * @see OllamaChatModel.Builder#returnThinking(Boolean)
         */
        public Builder thinkingLevel(String thinkingLevel) {
            this.thinkingLevel = thinkingLevel;
            return this;
        }

        /**
         * Controls what Ollama does with a prompt that does not fit the context window.
         * <pre>
         * <code>true</code>: the server drops the part of the prompt that does not fit and answers from the rest
         * <code>false</code>: the server rejects the request with HTTP 400, reporting the prompt size and the context size
         * <code>null</code> (not set): the server default applies, which is <code>true</code>
         * </pre>
         * <p>Set this to {@code false} when a silently shortened prompt is worse than a failed
         * request, as in a multi-turn agent loop where the conversation grows with every tool result.</p>
         *
         * @return builder
         * @see OllamaChatModel.Builder#truncate(Boolean)
         */
        public Builder truncate(Boolean truncate) {
            this.truncate = truncate;
            return this;
        }

        @Override
        public OllamaChatRequestParameters build() {
            return new OllamaChatRequestParameters(this);
        }
    }
}
