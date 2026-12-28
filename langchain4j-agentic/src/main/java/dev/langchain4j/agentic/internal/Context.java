package dev.langchain4j.agentic.internal;

import static dev.langchain4j.internal.Utils.isNullOrBlank;
import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;

import dev.langchain4j.agentic.scope.AgenticScope;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import dev.langchain4j.service.IllegalConfigurationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;

public class Context {

    private static final String SUMMARIZER_PROMPT = """
            Create a short summary of the following conversation between one or more AI agents and a user.
            Mention all the agents involved in the conversation.
            Do not provide any additional information, just the summary.
            The user conversation is: '%s'.
            """;

    public interface ContextSummarizer {

        String summarize(String conversation);
    }

    /**
     * Creates a new stateless summarizer that sends the summarization prompt to the given {@link ChatModel}
     * and returns the text of its answer.
     *
     * @throws IllegalConfigurationException if {@code chatModel} is {@code null}
     */
    public static ContextSummarizer createSummarizer(ChatModel chatModel) {
        if (chatModel == null) {
            throw new IllegalConfigurationException("A ChatModel is required to summarize agentic context.");
        }
        return conversation -> chatModel.chat(summarizationPrompt(conversation));
    }

    /**
     * Creates a new stateless summarizer that sends the summarization prompt to the given {@link ChatModel}, passes
     * the response of the model to the given consumer, for instance to report its token usage, and returns the text
     * of its answer.
     *
     * @throws IllegalConfigurationException if {@code chatModel} is {@code null}
     */
    public static ContextSummarizer createSummarizer(ChatModel chatModel, Consumer<ChatResponse> responseConsumer) {
        if (chatModel == null) {
            throw new IllegalConfigurationException("A ChatModel is required to summarize agentic context.");
        }
        ensureNotNull(responseConsumer, "responseConsumer");
        return conversation -> {
            ChatResponse response = chatModel.chat(UserMessage.from(summarizationPrompt(conversation)));
            responseConsumer.accept(response);
            return response.aiMessage().text();
        };
    }

    /**
     * Creates a new stateless summarizer that sends the summarization prompt to the given {@link StreamingChatModel}
     * and returns the text of its answer. The returned summarizer blocks until the streamed answer is complete.
     *
     * @throws IllegalConfigurationException if {@code streamingChatModel} is {@code null}
     */
    public static ContextSummarizer createStreamingSummarizer(StreamingChatModel streamingChatModel) {
        if (streamingChatModel == null) {
            throw new IllegalConfigurationException("A StreamingChatModel is required to summarize agentic context.");
        }
        return conversation -> {
            CompletableFuture<ChatResponse> futureResponse = new CompletableFuture<>();
            streamingChatModel.chat(summarizationPrompt(conversation), new StreamingChatResponseHandler() {
                @Override
                public void onCompleteResponse(ChatResponse completeResponse) {
                    futureResponse.complete(completeResponse);
                }

                @Override
                public void onError(Throwable error) {
                    futureResponse.completeExceptionally(error);
                }
            });
            return DelayedResponse.join(futureResponse).aiMessage().text();
        };
    }

    private static String summarizationPrompt(String conversation) {
        return SUMMARIZER_PROMPT.formatted(conversation);
    }

    public static class AgenticScopeContextGenerator implements UserMessageTransformer {
        private final AgenticScope agenticScope;
        private final Function<AgenticScope, String> contextProvider;

        public AgenticScopeContextGenerator(AgenticScope agenticScope, Function<AgenticScope, String> contextProvider) {
            this.agenticScope = agenticScope;
            this.contextProvider = contextProvider;
        }

        @Override
        public String transformUserMessage(String userMessage, Object memoryId) {
            if (agenticScope == null) {
                return userMessage;
            }
            String agenticScopeContext = contextProvider.apply(agenticScope);
            if (isNullOrBlank(agenticScopeContext)) {
                return userMessage;
            }
            return "Considering this context \"" + agenticScopeContext + "\"\n" + userMessage;
        }
    }

    public static class Summarizer extends AgenticScopeContextGenerator {

        /**
         * Creates a summarizer that sends the summarization prompt to the given {@link ChatModel}.
         *
         * @throws IllegalConfigurationException if {@code chatModel} is {@code null}
         */
        public Summarizer(AgenticScope agenticScope, ChatModel chatModel, String... agentNames) {
            this(agenticScope, createSummarizer(chatModel), agentNames);
        }

        /**
         * Creates a summarizer backed by a pre-built {@link ContextSummarizer}, typically one shared
         * by the caller across agents or invocations using the same model.
         */
        public static Summarizer withSummarizer(
                AgenticScope agenticScope, ContextSummarizer summarizer, String... agentNames) {
            return new Summarizer(agenticScope, summarizer, agentNames);
        }

        /**
         * Creates a summarizer whose {@link ChatModel} is resolved through the given provider at
         * summarization time, so it follows model changes across scopes or invocations.
         */
        public static Summarizer withChatModelProvider(
                AgenticScope agenticScope, Function<AgenticScope, ChatModel> chatModelProvider, String... agentNames) {
            return new Summarizer(
                    agenticScope, providedModel(chatModelProvider, "chat model"), Context::createSummarizer, agentNames);
        }

        /**
         * Creates a summarizer whose {@link StreamingChatModel} is resolved through the given provider at
         * summarization time, so it follows model changes across scopes or invocations.
         */
        public static Summarizer withStreamingChatModelProvider(
                AgenticScope agenticScope,
                Function<AgenticScope, StreamingChatModel> streamingChatModelProvider,
                String... agentNames) {
            return new Summarizer(
                    agenticScope,
                    providedModel(streamingChatModelProvider, "streaming chat model"),
                    Context::createStreamingSummarizer,
                    agentNames);
        }

        private Summarizer(AgenticScope agenticScope, ContextSummarizer summarizer, String... agentNames) {
            this(agenticScope, scope -> summarizer, Function.identity(), agentNames);
        }

        private <M> Summarizer(
                AgenticScope agenticScope,
                Function<AgenticScope, M> model,
                Function<M, ContextSummarizer> summarizerFactory,
                String... agentNames) {
            super(agenticScope, summarizedContext(model, summarizerFactory, agentNames));
        }

        /**
         * The context of the given agents, summarized by what the given function returns when the summary is needed:
         * a model, or the summarizer itself. The last summary is kept and returned again for as long as the context
         * and what summarizes it are the same, unless it is blank. The request of an agent is transformed at each round of its tool loop,
         * so an agent calling tools would otherwise have the same conversation summarized once for each of them.
         */
        private static <M> Function<AgenticScope, String> summarizedContext(
                Function<AgenticScope, M> model, Function<M, ContextSummarizer> summarizerFactory, String... agentNames) {
            AtomicReference<Summary> last = new AtomicReference<>();
            return agenticScope -> {
                String conversation = agenticScope.contextAsConversation(agentNames);
                if (conversation.isBlank()) {
                    return conversation;
                }
                M summarizedBy = model.apply(agenticScope);
                Summary summary = last.get();
                if (summary == null
                        || summary.summarizedBy() != summarizedBy
                        || !summary.conversation().equals(conversation)) {
                    summary = new Summary(
                            summarizedBy,
                            conversation,
                            summarizerFactory.apply(summarizedBy).summarize(conversation));
                    if (summary.text() != null && !summary.text().isBlank()) {
                        last.set(summary);
                    }
                }
                return summary.text();
            };
        }

        private record Summary(Object summarizedBy, String conversation, String text) {}

        private static <M> Function<AgenticScope, M> providedModel(
                Function<AgenticScope, M> modelProvider, String modelType) {
            return agenticScope -> {
                M model = modelProvider.apply(agenticScope);
                if (model == null) {
                    throw new IllegalConfigurationException(
                            "The " + modelType + " provider returned null while summarizing agentic context.");
                }
                return model;
            };
        }
    }
}
