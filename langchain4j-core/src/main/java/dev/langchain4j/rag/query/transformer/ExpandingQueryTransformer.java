package dev.langchain4j.rag.query.transformer;

import static dev.langchain4j.internal.CompletableFutureUtils.failOnThrow;
import static dev.langchain4j.internal.CompletableFutureUtils.propagateCancellation;
import static dev.langchain4j.internal.Utils.getOrDefault;
import static dev.langchain4j.internal.ValidationUtils.ensureGreaterThanZero;
import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;
import static java.util.Arrays.stream;
import static java.util.stream.Collectors.joining;
import static java.util.stream.Collectors.toList;

import dev.langchain4j.internal.Utils;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.input.Prompt;
import dev.langchain4j.model.input.PromptTemplate;
import dev.langchain4j.rag.query.Query;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.regex.Pattern;

/**
 * A {@link QueryTransformer} that utilizes a {@link ChatModel} to expand a given {@link Query}.
 * <br>
 * Refer to {@link #DEFAULT_PROMPT_TEMPLATE} and implementation for more details.
 * <br>
 * <br>
 * Configurable parameters (optional):
 * <br>
 * - {@link #promptTemplate}: The prompt template used to instruct the LLM to expand the provided {@link Query}.
 * In addition to {@code {{query}}} and {@code {{n}}}, a custom template can use {@code {{chatMemory}}}
 * to resolve references and expand a follow-up question in one model call. The history is formatted as in
 * {@link CompressingQueryTransformer} and is empty when no previous messages are available.
 * <br>
 * - {@link #n}: The number of {@link Query}s to generate. Default value is 3.
 *
 * @see DefaultQueryTransformer
 * @see CompressingQueryTransformer
 */
public class ExpandingQueryTransformer implements QueryTransformer {

    private static final Pattern CHAT_MEMORY_VARIABLE = Pattern.compile("\\{\\{\\s*chatMemory\\s*}}");

    public static final PromptTemplate DEFAULT_PROMPT_TEMPLATE = PromptTemplate.from("""
        Generate {{n}} different versions of a provided user query. \
        Each version should be worded differently, using synonyms or alternative sentence structures, \
        but they should all retain the original meaning. \
        These versions will be used to retrieve relevant documents. \
        It is very important to provide each query version on a separate line, \
        without enumerations, hyphens, or any additional formatting!
        User query: {{query}}\
        """);
    public static final int DEFAULT_N = 3;

    protected final ChatModel chatModel;
    protected final PromptTemplate promptTemplate;
    protected final int n;
    private final boolean includeChatMemory;

    public ExpandingQueryTransformer(ChatModel chatModel) {
        this(chatModel, DEFAULT_PROMPT_TEMPLATE, DEFAULT_N);
    }

    public ExpandingQueryTransformer(ChatModel chatModel, int n) {
        this(chatModel, DEFAULT_PROMPT_TEMPLATE, n);
    }

    public ExpandingQueryTransformer(ChatModel chatModel, PromptTemplate promptTemplate) {
        this(chatModel, ensureNotNull(promptTemplate, "promptTemplate"), DEFAULT_N);
    }

    public ExpandingQueryTransformer(ChatModel chatModel, PromptTemplate promptTemplate, Integer n) {
        this.chatModel = ensureNotNull(chatModel, "chatModel");
        this.promptTemplate = getOrDefault(promptTemplate, DEFAULT_PROMPT_TEMPLATE);
        this.includeChatMemory =
                CHAT_MEMORY_VARIABLE.matcher(this.promptTemplate.template()).find();
        this.n = ensureGreaterThanZero(getOrDefault(n, DEFAULT_N), "n");
    }

    public static ExpandingQueryTransformerBuilder builder() {
        return new ExpandingQueryTransformerBuilder();
    }

    @Override
    public Collection<Query> transform(Query query) {
        Prompt prompt = createPrompt(query);
        String response = chatModel.chat(prompt.text());
        return toQueries(query, response);
    }

    @Override
    public CompletableFuture<Collection<Query>> transformAsync(Query query) {
        return failOnThrow(() -> {
            Prompt prompt = createPrompt(query);
            CompletableFuture<ChatResponse> chatFuture = failOnThrow(
                    chatModel,
                    "chatAsync(ChatRequest)",
                    () -> chatModel.chatAsync(ChatRequest.builder()
                            .messages(prompt.toUserMessage())
                            .build()));
            CompletableFuture<Collection<Query>> result = chatFuture.thenApply(
                    response -> toQueries(query, response.aiMessage().text()));
            // Link the caller-facing derived stage back to the raw chat call so cancellation reaches the in-flight I/O.
            propagateCancellation(result, chatFuture);
            return result;
        });
    }

    private Collection<Query> toQueries(Query query, String response) {
        return parse(response).stream()
                .map(queryText ->
                        query.metadata() == null ? Query.from(queryText) : Query.from(queryText, query.metadata()))
                .collect(toList());
    }

    protected Prompt createPrompt(Query query) {
        Map<String, Object> variables = new HashMap<>();
        variables.put("query", query.text());
        variables.put("n", n);
        if (includeChatMemory) {
            String history = query.metadata() == null
                    ? ""
                    : query.metadata().chatMemory().stream()
                            .map(CompressingQueryTransformer::formatMessage)
                            .filter(Objects::nonNull)
                            .collect(joining("\n"));
            variables.put("chatMemory", history);
        }
        return promptTemplate.apply(variables);
    }

    protected List<String> parse(String queries) {
        return stream(queries.split("\n")).filter(Utils::isNotNullOrBlank).collect(toList());
    }

    public static class ExpandingQueryTransformerBuilder {
        private ChatModel chatModel;
        private PromptTemplate promptTemplate;
        private Integer n;

        ExpandingQueryTransformerBuilder() {}

        public ExpandingQueryTransformerBuilder chatModel(ChatModel chatModel) {
            this.chatModel = chatModel;
            return this;
        }

        public ExpandingQueryTransformerBuilder promptTemplate(PromptTemplate promptTemplate) {
            this.promptTemplate = promptTemplate;
            return this;
        }

        public ExpandingQueryTransformerBuilder n(Integer n) {
            this.n = n;
            return this;
        }

        public ExpandingQueryTransformer build() {
            return new ExpandingQueryTransformer(this.chatModel, this.promptTemplate, this.n);
        }
    }
}
