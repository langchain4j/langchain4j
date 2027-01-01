package dev.langchain4j.service;

import static dev.langchain4j.internal.ValidationUtils.ensureNoNullElements;
import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;
import static dev.langchain4j.service.IllegalConfigurationException.illegalConfiguration;
import static dev.langchain4j.spi.ServiceHelper.loadFactory;
import static java.util.Arrays.asList;
import static java.util.stream.Collectors.toList;

import dev.langchain4j.Experimental;
import dev.langchain4j.Internal;
import dev.langchain4j.agent.tool.CompensateFor;
import dev.langchain4j.agent.tool.ReturnBehavior;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.exception.ToolArgumentsException;
import dev.langchain4j.exception.ToolExecutionException;
import dev.langchain4j.guardrail.InputGuardrail;
import dev.langchain4j.guardrail.OutputGuardrail;
import dev.langchain4j.guardrail.ToolInputGuardrail;
import dev.langchain4j.guardrail.ToolOutputGuardrail;
import dev.langchain4j.guardrail.config.InputGuardrailsConfig;
import dev.langchain4j.guardrail.config.OutputGuardrailsConfig;
import dev.langchain4j.guardrail.config.ToolInputGuardrailsConfig;
import dev.langchain4j.guardrail.config.ToolOutputGuardrailsConfig;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.memory.ChatMemory;
import dev.langchain4j.memory.chat.ChatMemoryProvider;
import dev.langchain4j.model.ModelProvider;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.request.ChatRequestParameters;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.CompleteToolCall;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import dev.langchain4j.model.input.structured.StructuredPrompt;
import dev.langchain4j.model.moderation.Moderation;
import dev.langchain4j.model.moderation.ModerationModel;
import dev.langchain4j.model.output.TokenUsage;
import dev.langchain4j.observability.api.event.AiServiceEvent;
import dev.langchain4j.observability.api.listener.AiServiceListener;
import dev.langchain4j.rag.DefaultRetrievalAugmentor;
import dev.langchain4j.rag.RetrievalAugmentor;
import dev.langchain4j.rag.content.Content;
import dev.langchain4j.rag.content.retriever.ContentRetriever;
import dev.langchain4j.rag.content.retriever.EmbeddingStoreContentRetriever;
import dev.langchain4j.service.guardrail.InputGuardrails;
import dev.langchain4j.service.guardrail.OutputGuardrails;
import dev.langchain4j.service.guardrail.ToolInputGuardrails;
import dev.langchain4j.service.guardrail.ToolOutputGuardrails;
import dev.langchain4j.service.tool.AiServiceTool;
import dev.langchain4j.service.tool.BeforeToolExecution;
import dev.langchain4j.service.tool.DefaultToolExecutor;
import dev.langchain4j.service.tool.ToolArgumentsErrorHandler;
import dev.langchain4j.service.tool.ToolCompensatingAction;
import dev.langchain4j.service.tool.ToolErrorHandlerResult;
import dev.langchain4j.service.tool.ToolExecution;
import dev.langchain4j.service.tool.ToolExecutionErrorHandler;
import dev.langchain4j.service.tool.ToolExecutor;
import dev.langchain4j.service.tool.ToolProvider;
import dev.langchain4j.service.tool.policy.ToolApprovalResponse;
import dev.langchain4j.service.tool.policy.ToolCallApprover;
import dev.langchain4j.service.tool.policy.ToolCallPolicy;
import dev.langchain4j.service.tool.search.ToolSearchStrategy;
import dev.langchain4j.spi.services.AiServicesFactory;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.UnaryOperator;
import org.jspecify.annotations.Nullable;

/**
 * AI Services is a high-level API of LangChain4j to interact with {@link ChatModel} and {@link StreamingChatModel}.
 * <p>
 * You can define your own API (a Java interface with one or more methods),
 * and {@code AiServices} will provide an implementation for it, hiding all the complexity from you.
 * <p>
 * You can find more details <a href="https://docs.langchain4j.dev/tutorials/ai-services">here</a>.
 * <p>
 * Please note that AI Service should not be called concurrently for the same @{@link MemoryId},
 * as it can lead to corrupted {@link ChatMemory}. Currently, AI Service does not implement any mechanism
 * to prevent concurrent calls for the same @{@link MemoryId}.
 * <p>
 * Currently, AI Services support:
 * <pre>
 * - Static system message templates, configured via @{@link SystemMessage} annotation
 *   on top of the method or on the AI Service interface
 * - Dynamic system message templates, configured via {@link #systemMessageProvider(Function)}
 * - Static user message templates, configured via @{@link UserMessage} annotation on top of the method
 * - Dynamic user message templates, configured via method parameter annotated with @{@link UserMessage}
 * - Single (shared) {@link ChatMemory}, configured via {@link #chatMemory(ChatMemory)}
 * - Separate (per-user) {@code ChatMemory}, configured via {@link #chatMemoryProvider(ChatMemoryProvider)} and a method parameter annotated with @{@link MemoryId}
 * - RAG, configured via {@link #contentRetriever(ContentRetriever)} or {@link #retrievalAugmentor(RetrievalAugmentor)}
 * - Tools, configured via {@link #tools(Collection)}, {@link #tools(Object...)}, {@link #tools(Map)} or {@link #toolProvider(ToolProvider)} and methods annotated with @{@link Tool}
 * - Various method return types (output parsers), see more details below
 * - Streaming (use {@link TokenStream} as a return type)
 * - Non-blocking invocation (use {@link java.util.concurrent.CompletableFuture} or
 *   {@link java.util.concurrent.Flow.Publisher} as a return type; experimental)
 * - Structured prompts as method arguments (see @{@link StructuredPrompt})
 * - Auto-moderation, configured via @{@link Moderate} annotation
 * </pre>
 * <p>
 * Here is the simplest example of an AI Service:
 *
 * <pre>
 * interface Assistant {
 *
 *     String chat(String userMessage);
 * }
 *
 * Assistant assistant = AiServices.create(Assistant.class, model);
 *
 * String answer = assistant.chat("hello");
 * System.out.println(answer); // Hello, how can I help you today?
 * </pre>
 *
 * <pre>
 * The return type of methods in your AI Service can be any of the following:
 * - a {@link String}, an {@link AiMessage} or a {@link ChatResponse}, if you want to get the answer from the LLM as-is
 * - a {@code List<String>} or {@code Set<String>}, if you want to receive the answer as a collection of items or bullet points
 * - any {@link Enum} or a {@code boolean}, if you want to use the LLM for classification
 * - a primitive or boxed Java type: {@code int}, {@code Double}, etc., if you want to use the LLM for data extraction
 * - many default Java types: {@code Date}, {@code LocalDateTime}, {@code BigDecimal}, etc., if you want to use the LLM for data extraction
 * - any custom POJO, if you want to use the LLM for data extraction.
 * - Result&lt;T&gt; if you want to access {@link TokenUsage} or sources ({@link Content}s retrieved during RAG), aside from T, which can be of any type listed above. For example: Result&lt;String&gt;, Result&lt;MyCustomPojo&gt;
 * - {@link TokenStream}, if you want to receive the answer token by token via callbacks
 * - {@link java.util.concurrent.CompletableFuture}&lt;T&gt; or {@link java.util.concurrent.CompletionStage}&lt;T&gt;, if you want one answer without blocking the calling thread (experimental)
 * - {@link java.util.concurrent.Flow.Publisher}&lt;{@link AiServiceStreamingEvent}&gt; or {@link java.util.concurrent.Flow.Publisher}&lt;{@link String}&gt;, if you want the interaction streamed without blocking the calling thread (experimental)
 * For POJOs, it is advisable to use the "json mode" feature if the LLM provider supports it. For OpenAI, this can be enabled by calling {@code responseFormat("json_object")} during model construction.
 *
 * </pre>
 * <p>
 * Let's see how we can classify the sentiment of a text:
 * <pre>
 * enum Sentiment {
 *     POSITIVE, NEUTRAL, NEGATIVE
 * }
 *
 * interface SentimentAnalyzer {
 *
 *     {@code @UserMessage}("Analyze sentiment of {{it}}")
 *     Sentiment analyzeSentimentOf(String text);
 * }
 *
 * SentimentAnalyzer assistant = AiServices.create(SentimentAnalyzer.class, model);
 *
 * Sentiment sentiment = analyzeSentimentOf.chat("I love you");
 * System.out.println(sentiment); // POSITIVE
 * </pre>
 * <p>
 * As demonstrated, you can put @{@link UserMessage} and @{@link SystemMessage} annotations above a method to define
 * templates for user and system messages, respectively.
 * In this example, the special {@code {{it}}} prompt template variable is used because there's only one method parameter.
 * However, you can use more parameters as demonstrated in the following example:
 * <pre>
 * interface Translator {
 *
 *     {@code @SystemMessage}("You are a professional translator into {{language}}")
 *     {@code @UserMessage}("Translate the following text: {{text}}")
 *     String translate(@V("text") String text, @V("language") String language);
 * }
 * </pre>
 * <p>
 * See more examples <a href="https://github.com/langchain4j/langchain4j-examples/tree/main/other-examples/src/main/java">here</a>.
 * <p>
 * <b>Asynchronous and reactive return types are experimental.</b> Alongside the synchronous return types and
 * {@link TokenStream}, an AI Service method can return a {@link java.util.concurrent.CompletableFuture} (one
 * response, produced without blocking the calling thread) or a {@link java.util.concurrent.Flow.Publisher}
 * (a stream of {@link AiServiceStreamingEvent}s, or of {@link String} text chunks). These two modes, and the
 * asynchronous counterparts they build on across the stack - chat models, chat memory, guardrails, tools and
 * RAG - are annotated {@link dev.langchain4j.Experimental}: their APIs and behavior may still change in a
 * future release. The synchronous and {@link TokenStream} APIs are unaffected.
 *
 * @param <T> The interface for which AiServices will provide an implementation.
 */
public abstract class AiServices<T> {

    protected final AiServiceContext context;

    private boolean contentRetrieverSet = false;
    private boolean retrievalAugmentorSet = false;

    protected AiServices(AiServiceContext context) {
        this.context = context;
    }

    /**
     * Creates an AI Service (an implementation of the provided interface), that is backed by the provided chat model.
     * This convenience method can be used to create simple AI Services.
     * For more complex cases, please use {@link #builder}.
     *
     * @param aiService The class of the interface to be implemented.
     * @param chatModel The chat model to be used under the hood.
     * @return An instance of the provided interface, implementing all its defined methods.
     */
    public static <T> T create(Class<T> aiService, ChatModel chatModel) {
        return builder(aiService).chatModel(chatModel).build();
    }

    /**
     * Creates an AI Service (an implementation of the provided interface), that is backed by the provided streaming chat model.
     * This convenience method can be used to create simple AI Services.
     * For more complex cases, please use {@link #builder}.
     *
     * @param aiService          The class of the interface to be implemented.
     * @param streamingChatModel The streaming chat model to be used under the hood.
     *                           The return type of all methods should be {@link TokenStream}.
     * @return An instance of the provided interface, implementing all its defined methods.
     */
    public static <T> T create(Class<T> aiService, StreamingChatModel streamingChatModel) {
        return builder(aiService).streamingChatModel(streamingChatModel).build();
    }

    /**
     * Begins the construction of an AI Service.
     *
     * @param aiService The class of the interface to be implemented.
     * @return builder
     */
    public static <T> AiServices<T> builder(Class<T> aiService) {
        AiServiceContext context = AiServiceContext.create(aiService);
        return builder(context);
    }

    private static class FactoryHolder {
        private static final AiServicesFactory aiServicesFactory = loadFactory(AiServicesFactory.class);
    }

    @Internal
    public static <T> AiServices<T> builder(AiServiceContext context) {
        return FactoryHolder.aiServicesFactory != null
                ? FactoryHolder.aiServicesFactory.create(context)
                : new DefaultAiServices<>(context);
    }

    /**
     * Configures chat model that will be used under the hood of the AI Service.
     * <p>
     * Either {@link ChatModel} or {@link StreamingChatModel} should be configured,
     * but not both at the same time.
     *
     * @param chatModel Chat model that will be used under the hood of the AI Service.
     * @return builder
     */
    public AiServices<T> chatModel(ChatModel chatModel) {
        context.chatModel = chatModel;
        return this;
    }

    /**
     * Configures streaming chat model that will be used under the hood of the AI Service.
     * The methods of the AI Service must return a {@link TokenStream} type.
     * <p>
     * Either {@link ChatModel} or {@link StreamingChatModel} should be configured,
     * but not both at the same time.
     *
     * @param streamingChatModel Streaming chat model that will be used under the hood of the AI Service.
     * @return builder
     */
    public AiServices<T> streamingChatModel(StreamingChatModel streamingChatModel) {
        context.streamingChatModel = streamingChatModel;
        return this;
    }

    /**
     * Configures the system message to be used each time an AI service is invoked.
     * It can be either a complete system message or a system message template containing unresolved template
     * variables (e.g. "{{name}}"), which will be resolved using the values of method parameters annotated with @{@link V}.
     * <br>
     * When both {@code @SystemMessage} and the system message provider are configured,
     * {@code @SystemMessage} takes precedence.
     *
     * @param systemMessage The system message to be used.
     * @return builder
     */
    public AiServices<T> systemMessage(String systemMessage) {
        return systemMessageProvider(ignore -> systemMessage);
    }

    /**
     * Configures the system message provider, which provides a system message to be used each time an AI service is invoked.
     * <br>
     * When both {@code @SystemMessage} and the system message provider are configured,
     * {@code @SystemMessage} takes precedence.
     *
     * @param systemMessageProvider A {@link Function} that accepts a chat memory ID
     *                              (a value of a method parameter annotated with @{@link MemoryId})
     *                              and returns a system message to be used.
     *                              If there is no parameter annotated with {@code @MemoryId},
     *                              the value of memory ID is "default".
     *                              The returned {@link String} can be either a complete system message
     *                              or a system message template containing unresolved template variables (e.g. "{{name}}"),
     *                              which will be resolved using the values of method parameters annotated with @{@link V}.
     * @return builder
     */
    public AiServices<T> systemMessageProvider(Function<Object, String> systemMessageProvider) {
        context.systemMessageProvider = systemMessageProvider.andThen(Optional::ofNullable);
        return this;
    }

    /**
     * Configures a system message provider that provides a system message each time an AI service is invoked.
     * <p>
     * This is similar to {@link #systemMessageProvider(Function)}, but the provider receives the full
     * {@link InvocationContext}, which exposes the {@link ChatRequestParameters} and {@link ModelProvider}
     * of the {@link ChatModel} or {@link StreamingChatModel} configured for this AI service,
     * allowing the system message to vary based on the model used.
     * <p>
     * When both {@code @SystemMessage} and this provider are configured,
     * {@code @SystemMessage} takes precedence.
     *
     * @param systemMessageProvider A {@link Function} that accepts an {@link InvocationContext}
     *                              and returns a system message to be used.
     *                              The returned {@link String} can be either a complete system message
     *                              or a system message template containing unresolved template variables (e.g. "{{name}}"),
     *                              which will be resolved using the values of method parameters annotated with @{@link V}.
     * @return builder
     */
    public AiServices<T> systemMessageProviderWithContext(Function<InvocationContext, String> systemMessageProvider) {
        context.systemMessageProviderWithContext = systemMessageProvider;
        return this;
    }

    /**
     * Configures a transformer that will be applied to the system message on each AI service invocation,
     * after all other system message configuration (i.e., {@code @SystemMessage} annotation and
     * {@link #systemMessageProvider(Function)}) has been applied, but before the
     * {@link #chatRequestTransformer(UnaryOperator)} is invoked.
     * <p>
     * This can be used to dynamically modify the content of the system message,
     * for example to append or prepend additional instructions.
     * The transformer receives the current system message text (or {@code null} if no system message
     * has been configured) and must return the new system message text.
     *
     * @param systemMessageTransformer A {@link UnaryOperator} that accepts the current system message
     *                                 text and returns the transformed text.
     * @return builder
     * @see #systemMessageTransformer(BiFunction)
     * @since 1.12.0
     */
    public AiServices<T> systemMessageTransformer(UnaryOperator<String> systemMessageTransformer) {
        context.systemMessageTransformer = (msg, ctx) -> systemMessageTransformer.apply(msg);
        return this;
    }

    /**
     * Configures a transformer that will be applied to the system message on each AI service invocation,
     * after all other system message configuration (i.e., {@code @SystemMessage} annotation and
     * {@link #systemMessageProvider(Function)}) has been applied, but before the
     * {@link #chatRequestTransformer(UnaryOperator)} is invoked.
     * <p>
     * This can be used to dynamically modify the content of the system message,
     * for example to append or prepend additional instructions.
     * The transformer receives the current system message text (or {@code null} if no system message
     * has been configured) and the {@link InvocationContext} of the current invocation,
     * and must return the new system message text.
     *
     * @param systemMessageTransformer A {@link BiFunction} that accepts the current system message text
     *                                 and the {@link InvocationContext}, and returns the transformed text.
     * @return builder
     * @see #systemMessageTransformer(UnaryOperator)
     * @since 1.12.0
     */
    public AiServices<T> systemMessageTransformer(
            BiFunction<String, InvocationContext, String> systemMessageTransformer) {
        context.systemMessageTransformer = systemMessageTransformer;
        return this;
    }

    /**
     * Configures the user message to be used each time an AI service is invoked.
     * It can be either a complete user message or a user message template containing unresolved template
     * variables (e.g. "{{name}}"), which will be resolved using the values of method parameters annotated with @{@link V}.
     * <br>
     * When both {@code @UserMessage} and the user message provider are configured,
     * {@code @UserMessage} takes precedence.
     *
     * @param userMessage The user message to be used.
     * @return builder
     */
    public AiServices<T> userMessage(String userMessage) {
        return userMessageProvider(ignore -> userMessage);
    }

    /**
     * Configures the user message provider, which provides a user message to be used each time an AI service is invoked.
     * <br>
     * When both {@code @UserMessage} and the user message provider are configured,
     * {@code @UserMessage} takes precedence.
     *
     * @param userMessageProvider A {@link Function} that accepts a chat memory ID
     *                              (a value of a method parameter annotated with @{@link MemoryId})
     *                              and returns a user message to be used.
     *                              If there is no parameter annotated with {@code @MemoryId},
     *                              the value of memory ID is "default".
     *                              The returned {@link String} can be either a complete user message
     *                              or a user message template containing unresolved template variables (e.g. "{{name}}"),
     *                              which will be resolved using the values of method parameters annotated with @{@link V}.
     * @return builder
     */
    public AiServices<T> userMessageProvider(Function<Object, String> userMessageProvider) {
        context.userMessageProvider = userMessageProvider.andThen(Optional::ofNullable);
        return this;
    }

    /**
     * Configures the chat memory that will be used to preserve conversation history between method calls.
     * <p>
     * Unless a {@link ChatMemory} or {@link ChatMemoryProvider} is configured, all method calls will be independent of each other.
     * In other words, the LLM will not remember the conversation from the previous method calls.
     * <p>
     * The same {@link ChatMemory} instance will be used for every method call.
     * <p>
     * If you want to have a separate {@link ChatMemory} for each user/conversation, configure {@link #chatMemoryProvider} instead.
     * <p>
     * Either a {@link ChatMemory} or a {@link ChatMemoryProvider} can be configured, but not both simultaneously.
     *
     * @param chatMemory An instance of chat memory to be used by the AI Service.
     * @return builder
     */
    public AiServices<T> chatMemory(ChatMemory chatMemory) {
        if (chatMemory != null) {
            context.initChatMemories(chatMemory);
        }
        return this;
    }

    /**
     * Configures the chat memory provider, which provides a dedicated instance of {@link ChatMemory} for each user/conversation.
     * To distinguish between users/conversations, one of the method's arguments should be a memory ID (of any data type)
     * annotated with {@link MemoryId}.
     * For each new (previously unseen) memoryId, an instance of {@link ChatMemory} will be automatically obtained
     * by invoking {@link ChatMemoryProvider#get(Object id)}.
     * Example:
     * <pre>
     * interface Assistant {
     *
     *     String chat(@MemoryId int memoryId, @UserMessage String message);
     * }
     * </pre>
     * If you prefer to use the same (shared) {@link ChatMemory} for all users/conversations, configure a {@link #chatMemory} instead.
     * <p>
     * Either a {@link ChatMemory} or a {@link ChatMemoryProvider} can be configured, but not both simultaneously.
     *
     * @param chatMemoryProvider The provider of a {@link ChatMemory} for each new user/conversation.
     * @return builder
     */
    public AiServices<T> chatMemoryProvider(ChatMemoryProvider chatMemoryProvider) {
        if (chatMemoryProvider != null) {
            context.initChatMemories(chatMemoryProvider);
        }
        return this;
    }

    /**
     * Configures a transformer that will be applied to the {@link ChatRequest} before it is sent to the LLM.
     * <p>
     * This can be used to modify the request, e.g., by adding additional messages or modifying existing ones.
     *
     * @param chatRequestTransformer A {@link UnaryOperator} that transforms the {@link ChatRequest}.
     * @return builder
     */
    public AiServices<T> chatRequestTransformer(UnaryOperator<ChatRequest> chatRequestTransformer) {
        context.chatRequestTransformer = (req, memId) -> chatRequestTransformer.apply(req);
        return this;
    }

    /**
     * Configures a transformer that will be applied to the {@link ChatRequest} before it is sent to the LLM.
     * <p>
     * This can be used to modify the request, e.g., by adding additional messages or modifying existing ones.
     * <p>
     * The transformer receives the {@link ChatRequest} and the memory ID (the value of a method parameter annotated with @{@link MemoryId}),
     * which can be used to retrieve additional information from the chat memory.
     *
     * @param chatRequestTransformer A {@link BiFunction} that transforms the {@link ChatRequest} and memory ID.
     * @return builder
     */
    public AiServices<T> chatRequestTransformer(BiFunction<ChatRequest, Object, ChatRequest> chatRequestTransformer) {
        context.chatRequestTransformer = chatRequestTransformer;
        return this;
    }

    /**
     * Configures a moderation model to be used for automatic content moderation.
     * If a method in the AI Service is annotated with {@link Moderate}, the moderation model will be invoked
     * to check the user content for any inappropriate or harmful material.
     *
     * @param moderationModel The moderation model to be used for content moderation.
     * @return builder
     * @see Moderate
     */
    public AiServices<T> moderationModel(ModerationModel moderationModel) {
        context.moderationModel = moderationModel;
        return this;
    }

    /**
     * Configures the tools that the LLM can use.
     *
     * @param objectsWithTools One or more objects whose methods are annotated with {@link Tool}.
     *                         All these tools (methods annotated with {@link Tool}) will be accessible to the LLM.
     *                         Note that inherited methods are ignored.
     * @return builder
     * @see Tool
     */
    public AiServices<T> tools(Object... objectsWithTools) {
        return tools(asList(objectsWithTools));
    }

    /**
     * Configures the tools that the LLM can use.
     *
     * @param objectsWithTools A list of objects whose methods are annotated with {@link Tool}.
     *                         All these tools (methods annotated with {@link Tool}) are accessible to the LLM.
     *                         Note that inherited methods are ignored.
     * @return builder
     * @see Tool
     */
    public AiServices<T> tools(Collection<Object> objectsWithTools) {
        context.toolService.tools(objectsWithTools);
        return this;
    }

    /**
     * Configures a tool provider that dynamically supplies tools for each LLM request.
     * <p>
     * Unlike {@link #tools(Object...)}, which registers a fixed set of tools upfront,
     * a {@link ToolProvider} is invoked on every AI service call and can return a
     * different set of tools based on the current request context (e.g. the user message,
     * memory ID, or invocation parameters).
     *
     * @param toolProvider the tool provider to use
     * @return this builder
     * @see #toolProviders(Collection)
     * @see #toolProviders(ToolProvider...)
     * @see ToolProvider
     */
    public AiServices<T> toolProvider(ToolProvider toolProvider) {
        context.toolService.toolProvider(toolProvider);
        return this;
    }

    /**
     * Configures multiple tool providers that dynamically supply tools for each LLM request.
     * <p>
     * All registered providers are invoked on every AI service call. Tools returned by each
     * provider are merged and included in the request to the LLM. In case of a conflict
     * (e.g. duplicate tool names), an exception will be thrown and AI Service invocation will fail.
     *
     * @param toolProviders the tool providers to use
     * @return this builder
     * @see #toolProvider(ToolProvider)
     * @see #toolProviders(ToolProvider...)
     * @see ToolProvider
     */
    public AiServices<T> toolProviders(Collection<ToolProvider> toolProviders) {
        context.toolService.toolProviders(toolProviders);
        return this;
    }

    /**
     * Configures multiple tool providers that dynamically supply tools for each LLM request.
     * <p>
     * All registered providers are invoked on every AI service call. Tools returned by each
     * provider are merged and included in the request to the LLM. In case of a conflict
     * (e.g. duplicate tool names), an exception will be thrown and AI Service invocation will fail.
     *
     * @param toolProviders the tool providers to use
     * @return this builder
     * @see #toolProvider(ToolProvider)
     * @see #toolProviders(Collection)
     * @see ToolProvider
     */
    public AiServices<T> toolProviders(ToolProvider... toolProviders) {
        if (toolProviders != null && toolProviders.length > 0) {
            context.toolService.toolProviders(asList(toolProviders));
        }
        return this;
    }

    /**
     * Configures the tools that the LLM can use.
     * <p>
     * Each {@link AiServiceTool} carries its own {@link ToolSpecification}, {@link ToolExecutor},
     * and {@link ReturnBehavior}.
     *
     * @param tools list of {@link AiServiceTool}s to expose to the LLM.
     * @return builder
     * @since 1.14.0
     */
    public AiServices<T> tools(List<AiServiceTool> tools) {
        context.toolService.tools(tools);
        return this;
    }

    /**
     * Configures the tools that the LLM can use.
     *
     * @param tools A map of {@link ToolSpecification} to {@link ToolExecutor} entries.
     *              This method of configuring tools is useful when tools must be configured programmatically.
     *              Otherwise, it is recommended to use the {@link Tool}-annotated java methods
     *              and configure tools with the {@link #tools(Object...)} and {@link #tools(Collection)} methods.
     * @return builder
     */
    public AiServices<T> tools(Map<ToolSpecification, ToolExecutor> tools) {
        context.toolService.tools(tools);
        return this;
    }

    /**
     * Configures the tools that the LLM can use.
     *
     * @param tools A map of {@link ToolSpecification} to {@link ToolExecutor} entries.
     * @param immediateReturnToolNames A set of Tool names {@link ToolSpecification#name()}
     *               This method of configuring tools is useful when tools must be configured programmatically.
     *               Otherwise, it is recommended to use the {@link Tool}-annotated java methods
     *               and configure tools with the {@link #tools(Object...)} and {@link #tools(Collection)} methods.
     *               Specifically, this method allows you to specify a set of tool that should not automatically
     *               perform a llm call with the tool results provided by a {@link ToolExecutor}.
     *               This is similar to using the {@link ReturnBehavior#IMMEDIATE} when using the {@link Tool}-annotated java methods
     * @return builder
     * @deprecated use {@link #tools(List)} instead in order to specify {@link ReturnBehavior}
     */
    @Deprecated(since = "1.14.0")
    public AiServices<T> tools(Map<ToolSpecification, ToolExecutor> tools, Set<String> immediateReturnToolNames) {
        context.toolService.tools(tools, immediateReturnToolNames);
        return this;
    }

    /**
     * By default, when the LLM calls multiple tools, the synchronous and {@link TokenStream} modes execute them
     * sequentially. (The asynchronous and reactive modes always run tools on an {@link Executor} and therefore
     * execute them concurrently by default; pass a single-threaded {@link Executor} to
     * {@link #executeToolsConcurrently(Executor)} to serialize them there.)
     * If you enable this option, tools will be executed concurrently (with one exception - see below),
     * using the default {@link Executor}.
     * You can also specify your own {@link Executor}, see {@link #executeToolsConcurrently(Executor)}.
     * <ul>
     *     <li>When using {@link ChatModel}:
     *         <ul>
     *             <li>When the LLM calls multiple tools, they are executed concurrently in separate threads
     *                 using the {@link Executor}.</li>
     *             <li>When the LLM calls a single tool, it is executed in the same (caller) thread,
     *                 the {@link Executor} is not used to avoid wasting resources.</li>
     *         </ul>
     *     </li>
     *     <li>When using {@link StreamingChatModel}:
     *         <ul>
     *             <li>When the LLM calls multiple tools, they are executed concurrently in separate threads
     *                 using the {@link Executor}.
     *                 Each tool is executed without waiting for other tools or for the response streaming to complete:
     *                 once {@link StreamingChatResponseHandler#onCompleteToolCall(CompleteToolCall)} is called
     *                 for the next tool call, or, for the last tool call, once the response is complete.
     *                 The last tool call waits for the complete response because the output token limit
     *                 can still cut it off.</li>
     *             <li>When the LLM calls a single tool, it is executed in a separate thread using the {@link Executor}.
     *                 We cannot execute it in the same thread because, at that point,
     *                 we do not yet know how many tools the LLM will call.</li>
     *         </ul>
     *     </li>
     * </ul>
     *
     * @return builder
     * @see #executeToolsConcurrently(Executor)
     * @since 1.4.0
     */
    public AiServices<T> executeToolsConcurrently() {
        context.toolService.executeToolsConcurrently();
        return this;
    }

    /**
     * See {@link #executeToolsConcurrently()}'s Javadoc for more info.
     * <p>
     * If {@code null} is specified, the default {@link Executor} will be used.
     * <p>
     * <b>Running tools sequentially.</b> The asynchronous AI Service modes (methods returning a
     * {@link java.util.concurrent.CompletableFuture} or a reactive {@link java.util.concurrent.Flow.Publisher})
     * execute tools concurrently by default. To run them one at a time instead — e.g. for tools that are not
     * thread-safe, that must preserve the order of their side effects, or that need to be rate-limited — pass a
     * single-threaded executor such as {@link java.util.concurrent.Executors#newSingleThreadExecutor()}. Tools
     * are then submitted in request order and executed serially, while still being kept off the
     * model-response thread. (The synchronous and {@link TokenStream} modes already execute tools sequentially
     * by default.)
     * <p>
     * <b>Rejected tool calls.</b> When the {@code executor} rejects a tool call (it throws a
     * {@link RejectedExecutionException}), the rejected tool call counts as a tool call that failed: the other tool
     * calls of the same response still run, also the ones requested after the rejected one, the AI Service waits for
     * all of them, and then fails with the rejection (or with the error of a tool call requested before the rejected
     * one, when that error ends the call). With {@link #compensateOnToolErrors(boolean)} enabled, the tool calls that
     * succeeded, also the ones that ran after the rejected one, are rolled back first.
     *
     * @param executor The {@link Executor} to be used to execute tools.
     * @return builder
     * @see #executeToolsConcurrently()
     * @since 1.4.0
     */
    public AiServices<T> executeToolsConcurrently(Executor executor) {
        context.toolService.executeToolsConcurrently(executor);
        return this;
    }

    /**
     * Sets the maximum number of tool calling round trips (i.e. LLM responses containing tool calls).
     * If this limit is exceeded, an exception is thrown and the AI service invocation is terminated.
     *
     * <p>
     * NOTE: This value does not represent the total number of individual tool calls.
     * Each LLM response that contains one or more tool calls counts as a single round trip
     * and reduces this limit by one.
     *
     * <p>
     * The default value is 100.
     *
     * @param maxToolCallingRoundTrips the maximum number of LLM responses containing tool calls
     * @return the builder instance
     */
    public AiServices<T> maxToolCallingRoundTrips(int maxToolCallingRoundTrips) {
        context.toolService.maxToolCallingRoundTrips(maxToolCallingRoundTrips);
        return this;
    }

    /**
     * Sets the size of the bounded back-pressure buffer used by the reactive ({@code Flow.Publisher}) streaming
     * path. Events are relayed to the subscriber through this buffer; if the subscriber consumes slower than the
     * model produces and the buffer overflows, the stream terminates with an {@link IllegalStateException}.
     * <p>
     * The default is {@value AiServiceStreamingEventPublisher#DEFAULT_BUFFER_SIZE}. Raise it for a slow-but-correct
     * consumer on long responses, or set it to {@link Integer#MAX_VALUE} for an effectively unbounded buffer
     * (accepting the {@link OutOfMemoryError} risk). Has no effect on the synchronous, {@code CompletableFuture}
     * or {@code TokenStream} return types.
     *
     * @param streamingBufferSize the buffer size; must be greater than zero
     * @return the builder instance
     * @since 1.20.0
     */
    @Experimental
    public AiServices<T> streamingBufferSize(int streamingBufferSize) {
        context.streamingBufferSize = streamingBufferSize;
        return this;
    }

    /**
     * @deprecated Use {@link #maxToolCallingRoundTrips(int)} instead.
     */
    @Deprecated(since = "1.15.0")
    public AiServices<T> maxSequentialToolsInvocations(int maxSequentialToolsInvocations) {
        return maxToolCallingRoundTrips(maxSequentialToolsInvocations);
    }

    /**
     * Configures a callback to be invoked before each tool execution.
     * <p>
     * It is invoked before the tool input guardrails run, so it sees the arguments exactly as the LLM generated them.
     * A guardrail can still rewrite the arguments. It can also reject the call, and then the tool is not executed.
     * When tools are executed concurrently, the callback can be invoked from several threads at the same time.
     *
     * @param beforeToolExecution A {@link Consumer} that accepts a {@link BeforeToolExecution}
     *                            representing the tool execution request.
     * @return builder
     * @since 1.11.0
     */
    public AiServices<T> beforeToolExecution(Consumer<BeforeToolExecution> beforeToolExecution) {
        context.toolService.beforeToolExecution(beforeToolExecution);
        return this;
    }

    /**
     * Configures a callback to be invoked after each tool execution.
     *
     * @param afterToolExecution A {@link Consumer} that accepts a {@link ToolExecution}
     *                           containing the tool execution request that was executed and its result.
     * @return builder
     * @since 1.11.0
     */
    public AiServices<T> afterToolExecution(Consumer<ToolExecution> afterToolExecution) {
        context.toolService.afterToolExecution(afterToolExecution);
        return this;
    }

    /**
     * Configures the strategy to be used when the LLM hallucinates a tool name (i.e., attempts to call a nonexistent tool).
     *
     * @param hallucinatedToolNameStrategy A Function from {@link ToolExecutionRequest} to {@link ToolExecutionResultMessage} defining
     *                                     the response provided to the LLM when it hallucinates a tool name.
     * @return builder
     * @see #toolArgumentsErrorHandler(ToolArgumentsErrorHandler)
     * @see #toolExecutionErrorHandler(ToolExecutionErrorHandler)
     */
    public AiServices<T> hallucinatedToolNameStrategy(
            Function<ToolExecutionRequest, ToolExecutionResultMessage> hallucinatedToolNameStrategy) {
        context.toolService.hallucinatedToolNameStrategy(hallucinatedToolNameStrategy);
        return this;
    }

    /**
     * Configures the handler to be invoked when errors related to tool arguments occur,
     * such as JSON parsing failures, missing required parameters, or mismatched argument types.
     * <p>
     * Within this handler, you can either:
     * <p>
     * 1. Throw an exception: this will stop the AI Service flow. This is the default behavior if no handler is configured.
     * When the AI Service has a chat memory, the tool call then gets a result there that only says that the tool
     * failed, so that later calls of the same conversation still work.
     * <p>
     * 2. Return a text message (e.g., an error description) that will be sent back to the LLM,
     * allowing it to respond appropriately (for example, by correcting the error and retrying).
     * <p>
     * <b>Recommendation:</b> the current default (throw) is rarely what you want.
     * Argument errors usually originate from the LLM (malformed JSON, missing fields, wrong types),
     * and LLMs can typically self-correct when given a clear error message. Configuring a handler
     * that returns the error text via {@link ToolErrorHandlerResult#text(String)} lets the LLM retry,
     * which is more in line with how agentic systems are expected to behave.
     * The default will change to {@link ToolArgumentsErrorHandler#sendExceptionMessageToLlm()}
     * in an upcoming release.
     * <p>
     * Example:
     * <pre>{@code
     * .toolArgumentsErrorHandler((error, ctx) -> ToolErrorHandlerResult.text(error.getMessage()))
     * }</pre>
     * <p>
     * NOTE: If you create a {@link DefaultToolExecutor} manually or use a custom {@link ToolExecutor},
     * ensure that a {@link ToolArgumentsException} is thrown by {@link ToolExecutor} in such cases.
     * For {@link DefaultToolExecutor}, you can enable this by setting
     * {@link DefaultToolExecutor.Builder#wrapToolArgumentsExceptions(Boolean)} to {@code true}.
     *
     * <p>
     * <b>Defaults differ by mode.</b> Without an explicit handler, the synchronous and {@link TokenStream}
     * modes fail the invocation on a tool argument-parse error, while the asynchronous and reactive modes
     * ({@link java.util.concurrent.CompletableFuture}, {@link java.util.concurrent.Flow.Publisher}) send the error to the LLM so it can retry with corrected arguments.
     * A handler set here is used by every mode.
     *
     * @param handler The handler responsible for processing tool argument errors
     * @return builder
     * @see ToolArgumentsErrorHandler#sendExceptionMessageToLlm()
     * @see ToolArgumentsErrorHandler#failInvocation()
     * @see #hallucinatedToolNameStrategy(Function)
     * @see #toolExecutionErrorHandler(ToolExecutionErrorHandler)
     */
    public AiServices<T> toolArgumentsErrorHandler(ToolArgumentsErrorHandler handler) {
        context.toolService.argumentsErrorHandler(handler);
        return this;
    }

    /**
     * Configures the handler to be invoked when errors occur during tool execution.
     * <p>
     * Within this handler, you can either:
     * <p>
     * 1. Throw an exception: this will stop the AI Service flow.
     * When the AI Service has a chat memory, the tool call then gets a result there that only says that the tool
     * failed, so that later calls of the same conversation still work.
     * <p>
     * 2. Return a text message (e.g., an error description) that will be sent back to the LLM,
     * allowing it to respond appropriately (for example, by correcting the error and retrying).
     * This is the default behavior if no handler is configured.
     * The {@link Throwable#getMessage()} is sent to the LLM by default.
     * <p>
     * <b>Recommendation:</b> the current default sends the raw exception message to the LLM,
     * which can leak internal application data — stack traces, file paths, downstream API responses,
     * credentials and/or PII embedded in error strings, etc.
     * Once fed to the LLM, this content can flow into responses, chat history, observability pipelines,
     * and the LLM provider's logs. For production use, configure a handler that returns either a
     * generic message or a sanitized/curated description of the failure, and rely on logs/events for
     * the underlying detail.
     * The default will change to {@link ToolExecutionErrorHandler#failInvocationUnlessVisibleToLlm()}
     * in an upcoming release: the invocation fails, unless the exception itself says what
     * the LLM may be told (see {@link dev.langchain4j.exception.ToolErrorVisibleToLlm}).
     * <p>
     * Example:
     * <pre>{@code
     * .toolExecutionErrorHandler((error, ctx) -> ToolErrorHandlerResult.text("Tool execution failed."))
     * }</pre>
     * <p>
     * NOTE: If you create a {@link DefaultToolExecutor} manually or use a custom {@link ToolExecutor},
     * ensure that a {@link ToolExecutionException} is thrown by {@link ToolExecutor} in such cases.
     * For {@link DefaultToolExecutor}, you can enable this by setting
     * {@link DefaultToolExecutor.Builder#propagateToolExecutionExceptions(Boolean)} to {@code true}.
     *
     * <p>
     * <b>Defaults differ by mode.</b> Without an explicit handler, the synchronous and {@link TokenStream}
     * modes send a tool execution error to the LLM, while the asynchronous and reactive modes
     * ({@link java.util.concurrent.CompletableFuture}, {@link java.util.concurrent.Flow.Publisher}) fail the invocation, rather than hiding the error from you.
     * A handler set here is used by every mode.
     *
     * @param handler The handler responsible for processing tool execution errors
     * @return builder
     * @see ToolExecutionErrorHandler#failInvocationUnlessVisibleToLlm()
     * @see ToolExecutionErrorHandler#failInvocation()
     * @see ToolExecutionErrorHandler#sendExceptionMessageToLlm()
     * @see dev.langchain4j.exception.ToolErrorVisibleToLlm
     * @see #hallucinatedToolNameStrategy(Function)
     * @see #toolArgumentsErrorHandler(ToolArgumentsErrorHandler)
     */
    public AiServices<T> toolExecutionErrorHandler(ToolExecutionErrorHandler handler) {
        context.toolService.executionErrorHandler(handler);
        return this;
    }

    /**
     * Configures a tool search strategy that can be used to reduce token usage.
     * <p>
     * When configured, the LLM initially "sees" only a single special tool, which it can call
     * to discover additional tools. Once tools are found, they are included in subsequent
     * requests to the LLM.
     * <p>
     * Previously found tools are accumulated until the {@link ToolExecutionResultMessage}
     * containing the tool search results is evicted from the {@link ChatMemory}.
     * <p>
     * You can use one of the out-of-the-box implementations, such as
     * {@link dev.langchain4j.service.tool.search.simple.SimpleToolSearchStrategy}
     * or {@link dev.langchain4j.service.tool.search.vector.VectorToolSearchStrategy}, or implement your own.
     *
     * @param toolSearchStrategy the tool search strategy to use
     * @return builder
     * @since 1.12.0
     */
    public AiServices<T> toolSearchStrategy(ToolSearchStrategy toolSearchStrategy) {
        context.toolService.toolSearchStrategy(toolSearchStrategy);
        return this;
    }

    /**
     * Configures a tool call policy, which decides for each tool call the LLM makes whether it runs, is denied, or
     * must be approved first, for example by a person.
     * <p>
     * The policy decides about all calls of one LLM response at once, after the tool input guardrails ran and before
     * any of the calls runs. A call that must be approved goes first to the automatic tool call approver, if the AI
     * Service has one (see {@link #toolCallApprover(ToolCallApprover)}). When a call still waits for approval by your
     * application, no call of that response runs: the invocation suspends and ends with a {@link Result} whose
     * {@link Result#toolApprovalRequest()} holds the pending calls. Your application approves or rejects them and
     * continues the conversation with a resume method of the AI Service: a method with a {@link ToolApprovalResponse}
     * parameter. A denied or rejected call does not run, and the LLM gets the reason as the tool result.
     * <p>
     * Tools annotated with {@code @Tool(requiresApproval = true)} always require approval: the policy can deny their
     * calls, but allowing them is not enough. To approve calls on behalf of a person, without suspending, configure a
     * {@link #toolCallApprover(ToolCallApprover)}.
     * <p>
     * With a policy that can require approval (see {@link ToolCallPolicy#canRequireApproval()}; a call limit cannot),
     * or with a tool that requires approval, an invocation can suspend. Building the AI Service then fails unless:
     * <ul>
     *     <li>it has a {@link ChatMemory}, which keeps the suspended LLM response until it is resumed;</li>
     *     <li>every method returns a type that can carry a suspension: {@code Result<T>},
     *     {@code CompletableFuture<Result<T>>}, {@link TokenStream}, or a publisher of
     *     {@link AiServiceStreamingEvent}s;</li>
     *     <li>it has a resume method: a method that takes a {@code ToolApprovalResponse}.</li>
     * </ul>
     * <p>
     * This is enforced by AI Services built with {@code AiServices}. A framework that builds AI Services with its own
     * tool loop may not apply the policy yet: check its documentation.
     *
     * @param toolCallPolicy the tool call policy; {@code null} for none
     * @return builder
     * @see ToolCallPolicy#requireApprovalFor(String...)
     * @since 1.25.0
     */
    @Experimental
    public AiServices<T> toolCallPolicy(@Nullable ToolCallPolicy toolCallPolicy) {
        context.toolService.toolCallPolicy(toolCallPolicy);
        return this;
    }

    /**
     * Configures a tool call approver: an automatic approver, where your code or a model approves or rejects the tool
     * calls that must be approved, without a person and without suspending the invocation, or escalates them to your
     * application. Only a call that it escalates goes to your application, and then the invocation suspends.
     * <p>
     * It decides only about the calls that the {@link #toolCallPolicy(ToolCallPolicy) tool call policy} requires
     * approval for, and the calls of tools that require approval ({@code @Tool(requiresApproval = true)}), except the
     * calls that the policy leaves to your application alone
     * ({@link ToolCallPolicy#requireApplicationApprovalFor(String...)}). It also sees the other calls of the LLM
     * response, with what was decided about them (allowed, denied, blocked by a tool input guardrail, or left to your
     * application alone). To let it decide every call, set {@link ToolCallPolicy#requireApprovalForAll()} as the tool
     * call policy.
     * <p>
     * The order is always: tool input guardrails, then the tool call policy, then the automatic tool call approver,
     * then your application.
     * <p>
     * Building the AI Service fails if no call can ever reach the approver: when there is no tool provider (which could
     * bring tools that require approval), and neither the tool call policy nor a tool that requires approval can leave
     * a call to the approver. A policy that only leaves calls to your application alone, or that leaves to your
     * application alone every tool that requires approval, cannot.
     * <p>
     * An asynchronous, streaming or reactive AI Service calls {@link ToolCallApprover#decideAsync} of the approver. An
     * approver that does not implement it, such as a lambda, fails with an {@code AsyncNotSupportedException} only on
     * the first call that must be approved, which can be rare: building the AI Service does not detect it. Use
     * {@link ToolCallApprover#forEachToolCall(BiFunction)}, or implement {@code decideAsync}.
     *
     * @param toolCallApprover the tool call approver; {@code null} for none
     * @return builder
     * @see ToolCallApprover#forEachToolCall(BiFunction)
     * @since 1.25.0
     */
    @Experimental
    public AiServices<T> toolCallApprover(@Nullable ToolCallApprover toolCallApprover) {
        context.toolService.toolCallApprover(toolCallApprover);
        return this;
    }

    /**
     * Configures a content retriever to be invoked on every method call for retrieving relevant content
     * related to the user's message from an underlying data source
     * (e.g., an embedding store in the case of an {@link EmbeddingStoreContentRetriever}).
     * The retrieved relevant content is then automatically incorporated into the message sent to the LLM.
     * <br>
     * This method provides a straightforward approach for those who do not require
     * a customized {@link RetrievalAugmentor}.
     * It configures a {@link DefaultRetrievalAugmentor} with the provided {@link ContentRetriever}.
     * <br>
     * On the asynchronous/reactive return types, if the retriever is not genuinely non-blocking the pipeline fails
     * loudly. To offload a blocking retriever instead, build the augmentor explicitly and pass it via
     * {@link #retrievalAugmentor(RetrievalAugmentor)}:
     * {@code DefaultRetrievalAugmentor.builder().contentRetriever(r).offloadBlocking(true).build()}.
     *
     * @param contentRetriever The content retriever to be used by the AI Service.
     * @return builder
     */
    public AiServices<T> contentRetriever(ContentRetriever contentRetriever) {
        if (retrievalAugmentorSet) {
            throw illegalConfiguration("Only one out of [retriever, contentRetriever, retrievalAugmentor] can be set");
        }
        contentRetrieverSet = true;
        context.retrievalAugmentor = DefaultRetrievalAugmentor.builder()
                .contentRetriever(ensureNotNull(contentRetriever, "contentRetriever"))
                .build();
        return this;
    }

    /**
     * Configures a retrieval augmentor to be invoked on every method call.
     *
     * @param retrievalAugmentor The retrieval augmentor to be used by the AI Service.
     * @return builder
     */
    public AiServices<T> retrievalAugmentor(RetrievalAugmentor retrievalAugmentor) {
        if (contentRetrieverSet) {
            throw illegalConfiguration("Only one out of [retriever, contentRetriever, retrievalAugmentor] can be set");
        }
        retrievalAugmentorSet = true;
        context.retrievalAugmentor = ensureNotNull(retrievalAugmentor, "retrievalAugmentor");
        return this;
    }

    /**
     * Registers an {@link AiServiceListener} listener for AI service events for this AI Service.
     *
     * @param listener the listener to be registered, must not be {@code null}
     * @return builder
     */
    public <I extends AiServiceEvent> AiServices<T> registerListener(AiServiceListener<I> listener) {
        context.eventListenerRegistrar.register(ensureNotNull(listener, "listener"));
        return this;
    }

    /**
     * Registers one or more invocation event listeners to the AI service.
     * This enables tracking and handling of invocation events through the provided listeners.
     *
     * @param listeners the invocation event listeners to be registered; can be null or empty
     * @return builder
     */
    public AiServices<T> registerListeners(AiServiceListener<?>... listeners) {
        context.eventListenerRegistrar.register(listeners);
        return this;
    }

    /**
     * Registers one or more invocation event listeners to the AI service.
     * This enables tracking and handling of invocation events through the provided listeners.
     *
     * @param listeners the invocation event listeners to be registered; can be null or empty
     * @return builder
     */
    public AiServices<T> registerListeners(Collection<? extends AiServiceListener<?>> listeners) {
        context.eventListenerRegistrar.register(listeners);
        return this;
    }

    /**
     * Unregisters an {@link AiServiceListener} listener for AI service events for this AI Service.
     *
     * @param listener the listener to be registered, must not be {@code null}
     * @return builder
     */
    public <I extends AiServiceEvent> AiServices<T> unregisterListener(AiServiceListener<I> listener) {
        context.eventListenerRegistrar.unregister(ensureNotNull(listener, "listener"));
        return this;
    }

    /**
     * Unregisters one or more invocation event listeners from the AI service.
     *
     * @param listeners the invocation event listeners to be unregistered.
     *                  Can be null, in which case no action will be performed.
     * @return builder
     */
    public AiServices<T> unregisterListeners(AiServiceListener<?>... listeners) {
        context.eventListenerRegistrar.unregister(listeners);
        return this;
    }

    /**
     * Unregisters one or more invocation event listeners to the AI service.
     * This enables tracking and handling of invocation events through the provided listeners.
     *
     * @param listeners the invocation event listeners to be unregistered; can be null or empty
     * @return builder
     */
    public AiServices<T> unregisterListeners(Collection<? extends AiServiceListener<?>> listeners) {
        context.eventListenerRegistrar.unregister(listeners);
        return this;
    }

    /**
     * Configures the input guardrails for the AI service context by setting the provided InputGuardrailsConfig.
     * <p>
     *     The configuration set this way applies to every method of the AI service, including methods whose input
     *     guardrails are declared in an {@link InputGuardrails} annotation.
     * </p>
     *
     * @param inputGuardrailsConfig the configuration object that defines input guardrails for the AI service
     * @return the current instance of {@link AiServices} to allow method chaining
     * @throws IllegalStateException if the guardrail service has already been built: create a new builder instead
     */
    public AiServices<T> inputGuardrailsConfig(InputGuardrailsConfig inputGuardrailsConfig) {
        ensureGuardrailsCanChange();
        context.guardrailServiceBuilder.inputGuardrailsConfig(inputGuardrailsConfig);
        return this;
    }

    /**
     * Configures the output guardrails for AI services.
     * <p>
     *     The configuration set this way applies to every method of the AI service and takes precedence over the
     *     configuration declared in any {@link OutputGuardrails} annotation on the AI service methods or class, such
     *     as its {@link OutputGuardrails#maxRetries() maxRetries}.
     * </p>
     *
     * @param outputGuardrailsConfig the configuration object specifying the output guardrails
     * @return the current instance of {@link AiServices} to allow for method chaining
     * @throws IllegalStateException if the guardrail service has already been built: create a new builder instead
     */
    public AiServices<T> outputGuardrailsConfig(OutputGuardrailsConfig outputGuardrailsConfig) {
        ensureGuardrailsCanChange();
        context.guardrailServiceBuilder.outputGuardrailsConfig(outputGuardrailsConfig);
        return this;
    }

    /**
     * Configures the input guardrail classes for the AI services.
     * <p>
     *     Input guardrails set this way replace the ones declared in {@link InputGuardrails} annotations, for every
     *     method of the AI service. See {@link InputGuardrails} for the exact rules.
     * </p>
     * <p>
     *     An input guardrail is a rule that is applied to the input of the model (essentially the user message) to ensure
     *     that the input is safe and meets the expectations of the model. It does not replace a moderation model, but it can
     *     be used to add additional checks (i.e. prompt injection, etc).
     * </p>
     * <p>
     *     Unlike for output guardrails, the input guardrails do not support retry or reprompt. The failure is passed directly
     *     to the caller, wrapped into a {@link dev.langchain4j.guardrail.GuardrailException GuardrailException}.
     * </p>
     * <p>
     *     When several guardrails are applied, the order of the guardrails is important, as the guardrails are applied in the order
     *     they are listed.
     * </p>
     *
     * @param guardrailClasses A list of {@link InputGuardrail} classes, which will be used for input validation.
     *                         Can be {@code null}.
     * @param <I> The type of {@link InputGuardrail}
     * @return The instance of {@link AiServices} to allow method chaining.
     * @throws IllegalStateException if the guardrail service has already been built: create a new builder instead
     */
    public <I extends InputGuardrail> AiServices<T> inputGuardrailClasses(List<Class<? extends I>> guardrailClasses) {
        ensureGuardrailsCanChange();
        context.guardrailServiceBuilder.inputGuardrailClasses(guardrailClasses);
        return this;
    }

    /**
     * Configures input guardrail classes for the AI service.
     * <p>
     *     Input guardrails set this way replace the ones declared in {@link InputGuardrails} annotations, for every
     *     method of the AI service. See {@link InputGuardrails} for the exact rules.
     * </p>
     * <p>
     *     An input guardrail is a rule that is applied to the input of the model (essentially the user message) to ensure
     *     that the input is safe and meets the expectations of the model. It does not replace a moderation model, but it can
     *     be used to add additional checks (i.e. prompt injection, etc).
     * </p>
     * <p>
     *     Unlike for output guardrails, the input guardrails do not support retry or reprompt. The failure is passed directly
     *     to the caller, wrapped into a {@link dev.langchain4j.guardrail.GuardrailException GuardrailException}.
     * </p>
     * <p>
     *     When several guardrails are applied, the order of the guardrails is important, as the guardrails are applied in the order
     *     they are listed.
     * </p>
     *
     * @param guardrailClasses The {@link InputGuardrail} classes, which will be used for input validation.
     *                         Can be {@code null}.
     * @param <I> The type of {@link InputGuardrail}
     * @return the current instance of {@link AiServices} for chaining further configurations.
     * @throws IllegalStateException if the guardrail service has already been built: create a new builder instead
     */
    public <I extends InputGuardrail> AiServices<T> inputGuardrailClasses(Class<? extends I>... guardrailClasses) {
        ensureGuardrailsCanChange();
        context.guardrailServiceBuilder.inputGuardrailClasses(guardrailClasses);
        return this;
    }

    /**
     * Sets the input guardrails to be used by the guardrail service builder in the current context.
     * <p>
     *     Input guardrails set this way replace the ones declared in {@link InputGuardrails} annotations, for every
     *     method of the AI service. See {@link InputGuardrails} for the exact rules.
     * </p>
     * <p>
     *     An input guardrail is a rule that is applied to the input of the model (essentially the user message) to ensure
     *     that the input is safe and meets the expectations of the model. It does not replace a moderation model, but it can
     *     be used to add additional checks (i.e. prompt injection, etc).
     * </p>
     * <p>
     *     Unlike for output guardrails, the input guardrails do not support retry or reprompt. The failure is passed directly
     *     to the caller, wrapped into a {@link dev.langchain4j.guardrail.GuardrailException GuardrailException}.
     * </p>
     * <p>
     *     When several guardrails are applied, the order of the guardrails is important, as the guardrails are applied in the order
     *     they are listed.
     * </p>
     *
     * @param guardrails a list of input guardrails, or null if no guardrails are to be set
     * @return the current instance of {@link AiServices} for method chaining
     * @throws IllegalStateException if the guardrail service has already been built: create a new builder instead
     */
    public <I extends InputGuardrail> AiServices<T> inputGuardrails(List<I> guardrails) {
        ensureGuardrailsCanChange();
        context.guardrailServiceBuilder.inputGuardrails(guardrails);
        return this;
    }

    /**
     * Sets the specified input guardrails on the context's guardrail service builder.
     * <p>
     *     Input guardrails set this way replace the ones declared in {@link InputGuardrails} annotations, for every
     *     method of the AI service. See {@link InputGuardrails} for the exact rules.
     * </p>
     * <p>
     *     An input guardrail is a rule that is applied to the input of the model (essentially the user message) to ensure
     *     that the input is safe and meets the expectations of the model. It does not replace a moderation model, but it can
     *     be used to add additional checks (i.e. prompt injection, etc).
     * </p>
     * <p>
     *     Unlike for output guardrails, the input guardrails do not support retry or reprompt. The failure is passed directly
     *     to the caller, wrapped into a {@link dev.langchain4j.guardrail.GuardrailException GuardrailException}.
     * </p>
     * <p>
     *     When several guardrails are applied, the order of the guardrails is important, as the guardrails are applied in the order
     *     they are listed.
     * </p>
     *
     * @param guardrails an array of input guardrails to set, may be null
     * @return the current instance of {@link AiServices} for chaining
     * @throws IllegalStateException if the guardrail service has already been built: create a new builder instead
     */
    public <I extends InputGuardrail> AiServices<T> inputGuardrails(I... guardrails) {
        ensureGuardrailsCanChange();
        context.guardrailServiceBuilder.inputGuardrails(guardrails);
        return this;
    }

    /**
     * Configures the output guardrail classes for the AI services.
     * <p>
     *     Output guardrails set this way replace the ones declared in {@link OutputGuardrails} annotations, for every
     *     method of the AI service. See {@link OutputGuardrails} for the exact rules, including which
     *     {@code maxRetries} applies.
     * </p>
     * <p>
     *     An output guardrail is a rule that is applied to the output of the model to ensure that the output is safe and meets
     *     certain expectations.
     * </p>
     * <p>
     *     When a validation fails, the result can indicate whether the request should be retried as-is, or to provide a
     *     {@code reprompt} message to append to the prompt.
     * </p>
     * <p>
     *     In the case of re-prompting, the reprompt message is added to the LLM context and the request is then retried.
     * </p>
     * <p>
     *     When several guardrails are applied, the order of the guardrails is important, as the guardrails are applied in
     *     the order they are listed.
     * </p>
     * <p>
     *     When several {@link OutputGuardrail}s are applied, if any guardrail forces a retry or reprompt, then all of the
     *     guardrails will be re-applied to the new response.
     * </p>
     *
     * @param guardrailClasses a list of {@link OutputGuardrail} classes. These classes
     *                         define the output guardrails to be applied. Can be null.
     * @param <O> The type of {@link OutputGuardrail}
     * @return the current instance of {@link AiServices}.
     * @throws IllegalStateException if the guardrail service has already been built: create a new builder instead
     */
    public <O extends OutputGuardrail> AiServices<T> outputGuardrailClasses(List<Class<? extends O>> guardrailClasses) {
        ensureGuardrailsCanChange();
        context.guardrailServiceBuilder.outputGuardrailClasses(guardrailClasses);
        return this;
    }

    /**
     * Sets the output guardrail classes to be used in the guardrail service.
     * <p>
     *     Output guardrails set this way replace the ones declared in {@link OutputGuardrails} annotations, for every
     *     method of the AI service. See {@link OutputGuardrails} for the exact rules, including which
     *     {@code maxRetries} applies.
     * </p>
     * <p>
     *     An output guardrail is a rule that is applied to the output of the model to ensure that the output is safe and meets
     *     certain expectations.
     * </p>
     * <p>
     *     When a validation fails, the result can indicate whether the request should be retried as-is, or to provide a
     *     {@code reprompt} message to append to the prompt.
     * </p>
     * <p>
     *     In the case of re-prompting, the reprompt message is added to the LLM context and the request is then retried.
     * </p>
     * <p>
     *     When several guardrails are applied, the order of the guardrails is important, as the guardrails are applied in
     *     the order they are listed.
     * </p>
     * <p>
     *     When several {@link OutputGuardrail}s are applied, if any guardrail forces a retry or reprompt, then all of the
     *     guardrails will be re-applied to the new response.
     * </p>
     *
     * @param guardrailClasses A list of {@link OutputGuardrail} classes.
     *                         These classes define the guardrails for output behavior.
     *                         Nullable, meaning guardrails can be omitted.
     * @param <O> The type of {@link OutputGuardrail}
     * @return The current instance of {@link AiServices}, enabling method chaining.
     * @throws IllegalStateException if the guardrail service has already been built: create a new builder instead
     */
    public <O extends OutputGuardrail> AiServices<T> outputGuardrailClasses(Class<? extends O>... guardrailClasses) {
        ensureGuardrailsCanChange();
        context.guardrailServiceBuilder.outputGuardrailClasses(guardrailClasses);
        return this;
    }

    /**
     * Configures the output guardrails for the AI service.
     * <p>
     *     Output guardrails set this way replace the ones declared in {@link OutputGuardrails} annotations, for every
     *     method of the AI service. See {@link OutputGuardrails} for the exact rules, including which
     *     {@code maxRetries} applies.
     * </p>
     * <p>
     *     An output guardrail is a rule that is applied to the output of the model to ensure that the output is safe and meets
     *     certain expectations.
     * </p>
     * <p>
     *     When a validation fails, the result can indicate whether the request should be retried as-is, or to provide a
     *     {@code reprompt} message to append to the prompt.
     * </p>
     * <p>
     *     In the case of re-prompting, the reprompt message is added to the LLM context and the request is then retried.
     * </p>
     * <p>
     *     When several guardrails are applied, the order of the guardrails is important, as the guardrails are applied in
     *     the order they are listed.
     * </p>
     * <p>
     *     When several {@link OutputGuardrail}s are applied, if any guardrail forces a retry or reprompt, then all of the
     *     guardrails will be re-applied to the new response.
     * </p>
     *
     * @param guardrails a list of output guardrails to be applied; can be {@code null}
     * @return the current instance of {@link AiServices} for method chaining
     * @throws IllegalStateException if the guardrail service has already been built: create a new builder instead
     */
    public <O extends OutputGuardrail> AiServices<T> outputGuardrails(List<O> guardrails) {
        ensureGuardrailsCanChange();
        context.guardrailServiceBuilder.outputGuardrails(guardrails);
        return this;
    }

    /**
     * Configures output guardrails for the AI services.
     * <p>
     *     Output guardrails set this way replace the ones declared in {@link OutputGuardrails} annotations, for every
     *     method of the AI service. See {@link OutputGuardrails} for the exact rules, including which
     *     {@code maxRetries} applies.
     * </p>
     * <p>
     *     An output guardrail is a rule that is applied to the output of the model to ensure that the output is safe and meets
     *     certain expectations.
     * </p>
     * <p>
     *     When a validation fails, the result can indicate whether the request should be retried as-is, or to provide a
     *     {@code reprompt} message to append to the prompt.
     * </p>
     * <p>
     *     In the case of re-prompting, the reprompt message is added to the LLM context and the request is then retried.
     * </p>
     * <p>
     *     When several guardrails are applied, the order of the guardrails is important, as the guardrails are applied in
     *     the order they are listed.
     * </p>
     * <p>
     *     When several {@link OutputGuardrail}s are applied, if any guardrail forces a retry or reprompt, then all of the
     *     guardrails will be re-applied to the new response.
     * </p>
     *
     * @param guardrails an array of output guardrails to be applied; can be {@code null}
     *                   or contain multiple instances of OutputGuardrail
     * @return the current instance of {@link AiServices} with the specified guardrails applied
     * @throws IllegalStateException if the guardrail service has already been built: create a new builder instead
     */
    public <O extends OutputGuardrail> AiServices<T> outputGuardrails(O... guardrails) {
        ensureGuardrailsCanChange();
        context.guardrailServiceBuilder.outputGuardrails(guardrails);
        return this;
    }

    /**
     * Configures the input guardrail executors of every tool by setting the provided
     * {@link ToolInputGuardrailsConfig}.
     * <p>
     *     The configuration set this way applies to every tool, including the ones whose guardrails are declared in a
     *     {@link ToolInputGuardrails} annotation or on an {@link AiServiceTool}.
     *     It sets the arguments rewrite note: when an input guardrail changes the arguments of a tool call, the tool
     *     result that the LLM gets carries a note that says so, since the chat memory keeps the call as the LLM made
     *     it. {@link ToolInputGuardrailsConfig#isArgumentsRewriteNoteEnabled()} turns the note on or off (it is on by
     *     default), and {@link ToolInputGuardrailsConfig#argumentsRewriteNoteTemplate()} is its text.
     * </p>
     *
     * @param config the configuration. Must not be null.
     * @return the current instance of {@link AiServices} to allow method chaining
     * @throws IllegalStateException if called after {@link #build()}: create a new builder instead
     * @since 1.25.0
     */
    @Experimental
    public AiServices<T> toolInputGuardrailsConfig(ToolInputGuardrailsConfig config) {
        ensureToolGuardrailsCanChange();
        context.toolGuardrailServiceBuilder.inputGuardrailsConfig(config);
        return this;
    }

    /**
     * Configures the output guardrail executors of every tool by setting the provided
     * {@link ToolOutputGuardrailsConfig}.
     * <p>
     *     The configuration set this way applies to every tool, including the ones whose guardrails are declared in a
     *     {@link ToolOutputGuardrails} annotation or on an {@link AiServiceTool}.
     *     The default configuration has no settings; a framework that provides its own implementation sets it here.
     * </p>
     *
     * @param config the configuration. Must not be null.
     * @return the current instance of {@link AiServices} to allow method chaining
     * @throws IllegalStateException if called after {@link #build()}: create a new builder instead
     * @since 1.25.0
     */
    @Experimental
    public AiServices<T> toolOutputGuardrailsConfig(ToolOutputGuardrailsConfig config) {
        ensureToolGuardrailsCanChange();
        context.toolGuardrailServiceBuilder.outputGuardrailsConfig(config);
        return this;
    }

    /**
     * Sets the {@link ToolInputGuardrail} instances that apply to every tool. Replaces the ones set previously; {@code null} clears them.
     * <p>
     *     These guardrails apply to <strong>every</strong> tool of the AI service, including tools without a method
     *     (MCP, {@link ToolProvider}) and the built-in tool search tool, and run <strong>first</strong>,
     *     followed by the guardrails of the class annotation, the method annotation and the
     *     {@link AiServiceTool} of each tool
     *     (see {@link ToolInputGuardrails} and {@link ToolOutputGuardrails}). This <strong>differs</strong> from
     *     {@link #inputGuardrails(List)} and {@link #outputGuardrails(List)}, where the guardrails set on the
     *     builder replace the ones of the annotations. A guardrail that must not apply to some tools can skip them by
     *     checking {@code toolName()} or {@code toolSource()} of its request.
     * </p>
     *
     * @param guardrails the tool input guardrails, or {@code null} to clear them
     * @param <I>        the type of the guardrails
     * @return the current instance of {@link AiServices} to allow method chaining
     * @throws IllegalStateException if called after {@link #build()}: create a new builder instead
     * @since 1.25.0
     */
    @Experimental
    public <I extends ToolInputGuardrail> AiServices<T> toolInputGuardrails(@Nullable List<I> guardrails) {
        ensureNoNullElements(guardrails, "toolInputGuardrails");
        ensureToolGuardrailsCanChange();
        context.toolGuardrailServiceBuilder.inputGuardrails(guardrails);
        return this;
    }

    /**
     * Sets the {@link ToolInputGuardrail} instances that apply to every tool. Replaces the ones set previously.
     * <p>
     *     These guardrails apply to <strong>every</strong> tool of the AI service, including tools without a method
     *     (MCP, {@link ToolProvider}) and the built-in tool search tool, and run <strong>first</strong>,
     *     followed by the guardrails of the class annotation, the method annotation and the
     *     {@link AiServiceTool} of each tool
     *     (see {@link ToolInputGuardrails} and {@link ToolOutputGuardrails}). This <strong>differs</strong> from
     *     {@link #inputGuardrails(List)} and {@link #outputGuardrails(List)}, where the guardrails set on the
     *     builder replace the ones of the annotations. A guardrail that must not apply to some tools can skip them by
     *     checking {@code toolName()} or {@code toolSource()} of its request.
     * </p>
     *
     * @param guardrails the tool input guardrails
     * @param <I>        the type of the guardrails
     * @return the current instance of {@link AiServices} to allow method chaining
     * @throws IllegalStateException if called after {@link #build()}: create a new builder instead
     * @since 1.25.0
     */
    @Experimental
    @SuppressWarnings("unchecked")
    public <I extends ToolInputGuardrail> AiServices<T> toolInputGuardrails(I... guardrails) {
        ensureNoNullElements(guardrails, "toolInputGuardrails");
        ensureToolGuardrailsCanChange();
        context.toolGuardrailServiceBuilder.inputGuardrails(guardrails);
        return this;
    }

    /**
     * Sets the classes of the {@link ToolInputGuardrail}s that apply to every tool. They are instantiated the way the
     * classes of {@link #inputGuardrailClasses(List)} are, and run after the instances set with
     * {@link #toolInputGuardrails(List)}.
     * <p>
     *     These guardrails apply to <strong>every</strong> tool of the AI service, including tools without a method
     *     (MCP, {@link ToolProvider}) and the built-in tool search tool, and run <strong>first</strong>,
     *     followed by the guardrails of the class annotation, the method annotation and the
     *     {@link AiServiceTool} of each tool
     *     (see {@link ToolInputGuardrails} and {@link ToolOutputGuardrails}). This <strong>differs</strong> from
     *     {@link #inputGuardrails(List)} and {@link #outputGuardrails(List)}, where the guardrails set on the
     *     builder replace the ones of the annotations. A guardrail that must not apply to some tools can skip them by
     *     checking {@code toolName()} or {@code toolSource()} of its request.
     * </p>
     *
     * @param guardrailClasses the classes of the tool input guardrails, or {@code null} to clear them
     * @param <I>              the type of the guardrails
     * @return the current instance of {@link AiServices} to allow method chaining
     * @throws IllegalStateException if called after {@link #build()}: create a new builder instead
     * @since 1.25.0
     */
    @Experimental
    public <I extends ToolInputGuardrail> AiServices<T> toolInputGuardrailClasses(
            @Nullable List<Class<? extends I>> guardrailClasses) {
        ensureNoNullElements(guardrailClasses, "toolInputGuardrailClasses");
        ensureToolGuardrailsCanChange();
        context.toolGuardrailServiceBuilder.inputGuardrailClasses(guardrailClasses);
        return this;
    }

    /**
     * Sets the classes of the {@link ToolInputGuardrail}s that apply to every tool.
     * <p>
     *     These guardrails apply to <strong>every</strong> tool of the AI service, including tools without a method
     *     (MCP, {@link ToolProvider}) and the built-in tool search tool, and run <strong>first</strong>,
     *     followed by the guardrails of the class annotation, the method annotation and the
     *     {@link AiServiceTool} of each tool
     *     (see {@link ToolInputGuardrails} and {@link ToolOutputGuardrails}). This <strong>differs</strong> from
     *     {@link #inputGuardrails(List)} and {@link #outputGuardrails(List)}, where the guardrails set on the
     *     builder replace the ones of the annotations. A guardrail that must not apply to some tools can skip them by
     *     checking {@code toolName()} or {@code toolSource()} of its request.
     * </p>
     *
     * @param guardrailClasses the classes of the tool input guardrails
     * @param <I>              the type of the guardrails
     * @return the current instance of {@link AiServices} to allow method chaining
     * @throws IllegalStateException if called after {@link #build()}: create a new builder instead
     * @since 1.25.0
     */
    @Experimental
    @SuppressWarnings("unchecked")
    public <I extends ToolInputGuardrail> AiServices<T> toolInputGuardrailClasses(
            Class<? extends I>... guardrailClasses) {
        ensureNoNullElements(guardrailClasses, "toolInputGuardrailClasses");
        ensureToolGuardrailsCanChange();
        context.toolGuardrailServiceBuilder.inputGuardrailClasses(guardrailClasses);
        return this;
    }

    /**
     * Sets the {@link ToolOutputGuardrail} instances that apply to every tool. Replaces the ones set previously; {@code null} clears them.
     * <p>
     *     These guardrails apply to <strong>every</strong> tool of the AI service, including tools without a method
     *     (MCP, {@link ToolProvider}) and the built-in tool search tool, and run <strong>last</strong>,
     *     after the guardrails of the {@link AiServiceTool}, the method annotation and the class annotation of each
     *     tool, so that they check what the LLM gets
     *     (see {@link ToolInputGuardrails} and {@link ToolOutputGuardrails}). This <strong>differs</strong> from
     *     {@link #inputGuardrails(List)} and {@link #outputGuardrails(List)}, where the guardrails set on the
     *     builder replace the ones of the annotations. A guardrail that must not apply to some tools can skip them by
     *     checking {@code toolName()} or {@code toolSource()} of its request.
     * </p>
     *
     * @param guardrails the tool output guardrails, or {@code null} to clear them
     * @param <O>        the type of the guardrails
     * @return the current instance of {@link AiServices} to allow method chaining
     * @throws IllegalStateException if called after {@link #build()}: create a new builder instead
     * @since 1.25.0
     */
    @Experimental
    public <O extends ToolOutputGuardrail> AiServices<T> toolOutputGuardrails(@Nullable List<O> guardrails) {
        ensureNoNullElements(guardrails, "toolOutputGuardrails");
        ensureToolGuardrailsCanChange();
        context.toolGuardrailServiceBuilder.outputGuardrails(guardrails);
        return this;
    }

    /**
     * Sets the {@link ToolOutputGuardrail} instances that apply to every tool. Replaces the ones set previously.
     * <p>
     *     These guardrails apply to <strong>every</strong> tool of the AI service, including tools without a method
     *     (MCP, {@link ToolProvider}) and the built-in tool search tool, and run <strong>last</strong>,
     *     after the guardrails of the {@link AiServiceTool}, the method annotation and the class annotation of each
     *     tool, so that they check what the LLM gets
     *     (see {@link ToolInputGuardrails} and {@link ToolOutputGuardrails}). This <strong>differs</strong> from
     *     {@link #inputGuardrails(List)} and {@link #outputGuardrails(List)}, where the guardrails set on the
     *     builder replace the ones of the annotations. A guardrail that must not apply to some tools can skip them by
     *     checking {@code toolName()} or {@code toolSource()} of its request.
     * </p>
     *
     * @param guardrails the tool output guardrails
     * @param <O>        the type of the guardrails
     * @return the current instance of {@link AiServices} to allow method chaining
     * @throws IllegalStateException if called after {@link #build()}: create a new builder instead
     * @since 1.25.0
     */
    @Experimental
    @SuppressWarnings("unchecked")
    public <O extends ToolOutputGuardrail> AiServices<T> toolOutputGuardrails(O... guardrails) {
        ensureNoNullElements(guardrails, "toolOutputGuardrails");
        ensureToolGuardrailsCanChange();
        context.toolGuardrailServiceBuilder.outputGuardrails(guardrails);
        return this;
    }

    /**
     * Sets the classes of the {@link ToolOutputGuardrail}s that apply to every tool. They are instantiated the way the
     * classes of {@link #outputGuardrailClasses(List)} are, and run after the instances set with
     * {@link #toolOutputGuardrails(List)}.
     * <p>
     *     These guardrails apply to <strong>every</strong> tool of the AI service, including tools without a method
     *     (MCP, {@link ToolProvider}) and the built-in tool search tool, and run <strong>last</strong>,
     *     after the guardrails of the {@link AiServiceTool}, the method annotation and the class annotation of each
     *     tool, so that they check what the LLM gets
     *     (see {@link ToolInputGuardrails} and {@link ToolOutputGuardrails}). This <strong>differs</strong> from
     *     {@link #inputGuardrails(List)} and {@link #outputGuardrails(List)}, where the guardrails set on the
     *     builder replace the ones of the annotations. A guardrail that must not apply to some tools can skip them by
     *     checking {@code toolName()} or {@code toolSource()} of its request.
     * </p>
     *
     * @param guardrailClasses the classes of the tool output guardrails, or {@code null} to clear them
     * @param <O>              the type of the guardrails
     * @return the current instance of {@link AiServices} to allow method chaining
     * @throws IllegalStateException if called after {@link #build()}: create a new builder instead
     * @since 1.25.0
     */
    @Experimental
    public <O extends ToolOutputGuardrail> AiServices<T> toolOutputGuardrailClasses(
            @Nullable List<Class<? extends O>> guardrailClasses) {
        ensureNoNullElements(guardrailClasses, "toolOutputGuardrailClasses");
        ensureToolGuardrailsCanChange();
        context.toolGuardrailServiceBuilder.outputGuardrailClasses(guardrailClasses);
        return this;
    }

    /**
     * Sets the classes of the {@link ToolOutputGuardrail}s that apply to every tool.
     * <p>
     *     These guardrails apply to <strong>every</strong> tool of the AI service, including tools without a method
     *     (MCP, {@link ToolProvider}) and the built-in tool search tool, and run <strong>last</strong>,
     *     after the guardrails of the {@link AiServiceTool}, the method annotation and the class annotation of each
     *     tool, so that they check what the LLM gets
     *     (see {@link ToolInputGuardrails} and {@link ToolOutputGuardrails}). This <strong>differs</strong> from
     *     {@link #inputGuardrails(List)} and {@link #outputGuardrails(List)}, where the guardrails set on the
     *     builder replace the ones of the annotations. A guardrail that must not apply to some tools can skip them by
     *     checking {@code toolName()} or {@code toolSource()} of its request.
     * </p>
     *
     * @param guardrailClasses the classes of the tool output guardrails
     * @param <O>              the type of the guardrails
     * @return the current instance of {@link AiServices} to allow method chaining
     * @throws IllegalStateException if called after {@link #build()}: create a new builder instead
     * @since 1.25.0
     */
    @Experimental
    @SuppressWarnings("unchecked")
    public <O extends ToolOutputGuardrail> AiServices<T> toolOutputGuardrailClasses(
            Class<? extends O>... guardrailClasses) {
        ensureNoNullElements(guardrailClasses, "toolOutputGuardrailClasses");
        ensureToolGuardrailsCanChange();
        context.toolGuardrailServiceBuilder.outputGuardrailClasses(guardrailClasses);
        return this;
    }

    /**
     * The AI services built from this builder share one tool guardrail service, created by the first {@link #build()}:
     * a change after that would not reach them, nor the AI services built later.
     */
    private void ensureToolGuardrailsCanChange() {
        if (context.isToolGuardrailServiceBuilt()) {
            throw new IllegalStateException("The tool guardrails of an AiServices builder cannot be changed after"
                    + " build(): the AI services built from it already use them. Create a new builder instead.");
        }
    }

    /**
     * The AI services built from this builder share one guardrail service, created on the first invocation:
     * a change after that would not reach them, nor the AI services built later.
     */
    private void ensureGuardrailsCanChange() {
        if (context.isGuardrailServiceBuilt()) {
            throw new IllegalStateException("The guardrails of an AiServices builder cannot be changed after"
                    + " the guardrail service has been built: the AI services built from it already use them."
                    + " Create a new builder instead.");
        }
    }

    /**
     * Configures whether user messages that were augmented with retrieved content
     * (RAG) should be stored in {@link ChatMemory}.
     * <p>
     * By default, this is {@code true}, meaning that the final augmented user
     * message (after RAG augmentation) is stored in chat memory. This matches
     * the historical behaviour and ensures that the model sees the same
     * augmented content in subsequent turns.
     * <p>
     * If set to {@code false}, only the original user message (before RAG
     * augmentation) is stored in chat memory, while the augmented message is
     * still used for the LLM request. This helps to avoid storing retrieved
     * content in the conversation history and keeps the memory size smaller.
     *
     * @param storeRetrievedContentInChatMemory whether to store RAG-augmented user messages in chat memory
     * @return builder
     */
    public AiServices<T> storeRetrievedContentInChatMemory(boolean storeRetrievedContentInChatMemory) {
        context.storeRetrievedContentInChatMemory = storeRetrievedContentInChatMemory;
        return this;
    }

    /**
     * Enables or disables compensating actions on tool errors and on cancellation.
     * When enabled, if a tool fails or the invocation is cancelled, the compensating actions (declared with
     * {@link CompensateFor}, or set with {@link AiServiceTool.Builder#compensatingAction(ToolCompensatingAction)})
     * of the tool calls that succeeded in the same invocation are called in reverse order, to undo their effects.
     * A tool error starts the rollback also when it ends the invocation (for example when the
     * {@link ToolExecutionErrorHandler} or the {@link ToolArgumentsErrorHandler} rethrows it, or when the LLM calls a
     * tool that does not exist): the tool calls are rolled back before the error reaches the caller.
     * A tool guardrail that rejects a call or turns a result into an error result starts the rollback too.
     *
     * @param compensateOnToolErrors whether to run compensating actions when a tool fails or the invocation is
     *                               cancelled
     * @return builder
     */
    public AiServices<T> compensateOnToolErrors(boolean compensateOnToolErrors) {
        context.toolService.compensateOnToolErrors(compensateOnToolErrors);
        return this;
    }

    /**
     * Constructs and returns the AI Service.
     *
     * @return An instance of the AI Service implementing the specified interface.
     */
    public abstract T build();

    protected void performBasicValidation() {
        if (context.chatModel == null && context.streamingChatModel == null) {
            throw illegalConfiguration("Please specify either chatModel or streamingChatModel");
        }
    }

    public static List<ChatMessage> removeToolMessages(List<ChatMessage> messages) {
        return messages.stream()
                .filter(it -> !(it instanceof ToolExecutionResultMessage))
                .filter(it -> !(it instanceof AiMessage && ((AiMessage) it).hasToolExecutionRequests()))
                .collect(toList());
    }

    public static void verifyModerationIfNeeded(Future<Moderation> moderationFuture) {
        if (moderationFuture != null) {
            try {
                verifyModeration(moderationFuture.get());
            } catch (InterruptedException | ExecutionException e) {
                throw new RuntimeException(e);
            }
        }
    }

    static void verifyModeration(Moderation moderation) {
        if (moderation.flagged()) {
            throw new ModerationException(
                    String.format("Text \"%s\" violates content policy", moderation.flaggedText()), moderation);
        }
    }
}
