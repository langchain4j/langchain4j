package dev.langchain4j.rag.query.router;

import static dev.langchain4j.internal.CompletableFutureUtils.failOnThrow;
import static dev.langchain4j.internal.CompletableFutureUtils.propagateCancellation;
import static dev.langchain4j.internal.Exceptions.unwrapCompletionException;
import static dev.langchain4j.internal.Utils.getOrDefault;
import static dev.langchain4j.internal.ValidationUtils.ensureNotBlank;
import static dev.langchain4j.internal.ValidationUtils.ensureNotEmpty;
import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;
import static dev.langchain4j.rag.query.router.LanguageModelQueryRouter.FallbackStrategy.DO_NOT_ROUTE;
import static java.util.Arrays.stream;
import static java.util.Collections.emptyList;
import static java.util.stream.Collectors.toList;

import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.exception.AsyncNotSupportedException;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.input.Prompt;
import dev.langchain4j.model.input.PromptTemplate;
import dev.langchain4j.rag.content.retriever.ContentRetriever;
import dev.langchain4j.rag.query.Query;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

/**
 * A {@link QueryRouter} that utilizes a {@link ChatModel} to make a routing decision.
 * <br>
 * Each {@link ContentRetriever} provided in the constructor should be accompanied by a description which
 * should help the LLM to decide where to route a {@link Query}.
 * Repeated source IDs are routed only once, in order of first occurrence.
 * <br>
 * Refer to {@link #DEFAULT_PROMPT_TEMPLATE} and implementation for more details.
 * <br>
 * <br>
 * Configurable parameters (optional):
 * <br>
 * - {@link #promptTemplate}: The prompt template used to ask the LLM for routing decisions.
 * <br>
 * - {@link #fallbackStrategy}: The strategy applied if the call to the LLM fails of if LLM does not return a valid response.
 * Please check {@link FallbackStrategy} for more details. Default value: {@link FallbackStrategy#DO_NOT_ROUTE}
 * <br>
 * <br>
 * On the asynchronous path ({@link #routeAsync(Query)}), a chat model without native asynchronous support makes
 * routing fail with an {@link AsyncNotSupportedException} instead of applying the fallback strategy. To use such a
 * chat model there, set {@code offloadBlocking(true)} on the {@code DefaultRetrievalAugmentor}: it then routes with
 * {@link #route(Query)} on another thread.
 *
 * @see DefaultQueryRouter
 */
public class LanguageModelQueryRouter implements QueryRouter {

    public static final PromptTemplate DEFAULT_PROMPT_TEMPLATE = PromptTemplate.from("""
                    Based on the user query, determine the most suitable data source(s) \
                    to retrieve relevant information from the following options:
                    {{options}}
                    It is very important that your answer consists of either a single number \
                    or multiple numbers separated by commas and nothing else!
                    User query: {{query}}""");

    protected final ChatModel chatModel;
    protected final PromptTemplate promptTemplate;
    protected final String options;
    protected final Map<Integer, ContentRetriever> idToRetriever;
    protected final FallbackStrategy fallbackStrategy;

    public LanguageModelQueryRouter(ChatModel chatModel, Map<ContentRetriever, String> retrieverToDescription) {
        this(chatModel, retrieverToDescription, DEFAULT_PROMPT_TEMPLATE, DO_NOT_ROUTE);
    }

    public LanguageModelQueryRouter(
            ChatModel chatModel,
            Map<ContentRetriever, String> retrieverToDescription,
            PromptTemplate promptTemplate,
            FallbackStrategy fallbackStrategy) {
        this.chatModel = ensureNotNull(chatModel, "chatModel");
        ensureNotEmpty(retrieverToDescription, "retrieverToDescription");
        this.promptTemplate = getOrDefault(promptTemplate, DEFAULT_PROMPT_TEMPLATE);

        Map<Integer, ContentRetriever> idToRetriever = new HashMap<>();
        StringBuilder optionsBuilder = new StringBuilder();
        int id = 1;
        for (Map.Entry<ContentRetriever, String> entry : retrieverToDescription.entrySet()) {
            idToRetriever.put(id, ensureNotNull(entry.getKey(), "ContentRetriever"));

            if (id > 1) {
                optionsBuilder.append("\n");
            }
            optionsBuilder.append(id);
            optionsBuilder.append(": ");
            optionsBuilder.append(ensureNotBlank(entry.getValue(), "ContentRetriever description"));

            id++;
        }
        this.idToRetriever = idToRetriever;
        this.options = optionsBuilder.toString();
        this.fallbackStrategy = getOrDefault(fallbackStrategy, DO_NOT_ROUTE);
    }

    public static LanguageModelQueryRouterBuilder builder() {
        return new LanguageModelQueryRouterBuilder();
    }

    @Override
    public Collection<ContentRetriever> route(Query query) {
        Prompt prompt = createPrompt(query);
        try {
            String response = chatModel.chat(prompt.text());
            return parse(response);
        } catch (Exception e) {
            return fallback(query, e);
        }
    }

    @Override
    public CompletableFuture<Collection<ContentRetriever>> routeAsync(Query query) {
        return failOnThrow(() -> {
            Prompt prompt = createPrompt(query);
            CompletableFuture<ChatResponse> chatFuture = failOnThrow(
                    chatModel,
                    "chatAsync(ChatRequest)",
                    () -> chatModel.chatAsync(ChatRequest.builder()
                            .messages(prompt.toUserMessage())
                            .build()));
            CompletableFuture<Collection<ContentRetriever>> result = chatFuture
                    .thenApply(response -> parse(response.aiMessage().text()))
                    // Mirror route()'s `catch (Exception)`: a failed LLM call or an unparseable response applies the
                    // fallback strategy (which may re-throw for FAIL). But a cancellation is not a routing failure -
                    // propagate it - and an Error (like sync's `catch (Exception)`) is not caught either.
                    .exceptionally(error -> {
                        Throwable cause = unwrapCompletionException(error);
                        // AsyncNotSupportedException is propagated, so that the caller can call route() instead
                        if (cause instanceof Exception e
                                && !(cause instanceof CancellationException)
                                && !(cause instanceof AsyncNotSupportedException)) {
                            return fallback(query, e);
                        }
                        throw cause instanceof RuntimeException re ? re : new CompletionException(cause);
                    });
            // Link the caller-facing derived stage back to the raw chat call so cancellation reaches the in-flight I/O.
            propagateCancellation(result, chatFuture);
            return result;
        });
    }

    protected Collection<ContentRetriever> fallback(Query query, Exception e) {
        return switch (fallbackStrategy) {
            case DO_NOT_ROUTE -> {
                yield emptyList();
            }
            case ROUTE_TO_ALL -> {
                yield new ArrayList<>(idToRetriever.values());
            }
            default -> throw new RuntimeException(e);
        };
    }

    protected Prompt createPrompt(Query query) {
        Map<String, Object> variables = new HashMap<>();
        variables.put("query", query.text());
        variables.put("options", options);
        return promptTemplate.apply(variables);
    }

    protected Collection<ContentRetriever> parse(String choices) {
        return stream(choices.split(","))
                .map(String::trim)
                .map(Integer::parseInt)
                .distinct()
                .map(this::retrieverById)
                .collect(toList());
    }

    private ContentRetriever retrieverById(int id) {
        ContentRetriever retriever = idToRetriever.get(id);
        if (retriever == null) {
            // The LLM returned an id that does not correspond to any known retriever (e.g. a
            // hallucinated number outside the available range). Throwing here lets route() apply
            // the configured fallbackStrategy instead of propagating a null retriever downstream.
            throw new IllegalArgumentException("LLM returned an unknown content retriever id: " + id
                    + ". Available ids: " + idToRetriever.keySet());
        }
        return retriever;
    }

    /**
     * Strategy applied if the call to the LLM fails of if LLM does not return a valid response.
     * It could be because it was formatted improperly, or it is unclear where to route.
     * <p>
     * It is not applied when {@link #routeAsync(Query)} fails because the chat model has no native asynchronous
     * support: see {@link LanguageModelQueryRouter}.
     */
    public enum FallbackStrategy {

        /**
         * In this case, the {@link Query} will not be routed to any {@link ContentRetriever},
         * thus skipping the RAG flow. No content will be appended to the original {@link UserMessage}.
         */
        DO_NOT_ROUTE,

        /**
         * In this case, the {@link Query} will be routed to all {@link ContentRetriever}s.
         */
        ROUTE_TO_ALL,

        /**
         * In this case, an original exception will be re-thrown, and the RAG flow will fail.
         */
        FAIL
    }

    public static class LanguageModelQueryRouterBuilder {
        private ChatModel chatModel;
        private Map<ContentRetriever, String> retrieverToDescription;
        private PromptTemplate promptTemplate;
        private FallbackStrategy fallbackStrategy;

        LanguageModelQueryRouterBuilder() {}

        public LanguageModelQueryRouterBuilder chatModel(ChatModel chatModel) {
            this.chatModel = chatModel;
            return this;
        }

        public LanguageModelQueryRouterBuilder retrieverToDescription(
                Map<ContentRetriever, String> retrieverToDescription) {
            this.retrieverToDescription = retrieverToDescription;
            return this;
        }

        public LanguageModelQueryRouterBuilder promptTemplate(PromptTemplate promptTemplate) {
            this.promptTemplate = promptTemplate;
            return this;
        }

        public LanguageModelQueryRouterBuilder fallbackStrategy(FallbackStrategy fallbackStrategy) {
            this.fallbackStrategy = fallbackStrategy;
            return this;
        }

        public LanguageModelQueryRouter build() {
            return new LanguageModelQueryRouter(
                    this.chatModel, this.retrieverToDescription, this.promptTemplate, this.fallbackStrategy);
        }
    }
}
