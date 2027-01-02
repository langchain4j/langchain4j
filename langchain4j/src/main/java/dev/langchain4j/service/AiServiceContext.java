package dev.langchain4j.service;

import static dev.langchain4j.spi.ServiceHelper.loadFactory;

import dev.langchain4j.Experimental;
import dev.langchain4j.Internal;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.memory.ChatMemory;
import dev.langchain4j.memory.chat.ChatMemoryProvider;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.moderation.ModerationModel;
import dev.langchain4j.observability.api.AiServiceListenerRegistrar;
import dev.langchain4j.rag.RetrievalAugmentor;
import dev.langchain4j.service.guardrail.GuardrailService;
import dev.langchain4j.service.guardrail.ToolGuardrailService;
import dev.langchain4j.service.memory.ChatMemoryService;
import dev.langchain4j.service.tool.ToolService;
import dev.langchain4j.service.tool.loop.ToolLoopConfig;
import dev.langchain4j.service.tool.loop.ToolLoopRunner;
import dev.langchain4j.spi.services.AiServiceContextFactory;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import java.util.function.Function;
import org.jspecify.annotations.Nullable;

@Internal
public class AiServiceContext {

    private static final Function<Object, Optional<String>> DEFAULT_USER_MESSAGE_PROVIDER = x -> Optional.empty();
    private static final Function<Object, Optional<String>> DEFAULT_SYSTEM_MESSAGE_PROVIDER = x -> Optional.empty();

    public final Class<?> aiServiceClass;
    public AiServiceListenerRegistrar eventListenerRegistrar = AiServiceListenerRegistrar.newInstance();

    public Class<?> returnType;

    public ChatModel chatModel;
    public StreamingChatModel streamingChatModel;

    public ChatMemoryService chatMemoryService;

    public ToolService toolService = new ToolService();

    /**
     * Runs the AI Service's tool loops. The service reads this field on every call.
     * This field must not be {@code null}. Install a decorator before the first invocation.
     * While the deprecated {@code ToolService} loop methods remain, blocking and future requests
     * carry the tools the service prepared. A decorator can change the configuration, model invoker,
     * parameters and messages, or post-process the result. Use {@code request.toBuilder(config)}
     * to retain the prepared tools, approval claim and streaming options. A decorator cannot replace
     * the prepared tool source.
     * The service's model invoker follows the invocation's cancellation. A decorator that replaces
     * the cancellation must also replace the model invoker.
     * Use {@code toBuilder()} on the result to preserve its tools. For a result built from scratch,
     * streaming guardrails prepare the initial tools only on a reprompt if the decorator bypassed
     * {@link ToolLoopRunner#run}.
     *
     * @since 1.27.0
     */
    public ToolLoopRunner toolLoopRunner = ToolLoopRunner.instance();

    /**
     * Shared settings for every AI Service tool loop and its output guardrail reprompts.
     * At {@code build()}, the service captures the round-trip limit, argument and execution error handlers,
     * unknown-tool handling, {@code compensateOnToolErrors}, tool executor, policy, approver, approval enablement
     * and chat request transformer. These settings apply from the first request,
     * including approval preparation when providers return no tools.
     * Tools, providers, the four callbacks of the tool service ({@code beforeToolExecution},
     * {@code afterToolExecution}, {@code onCompensableToolExecution} and {@code onToolExecutionError}) and
     * {@link #eventListenerRegistrar} remain live: a registrar that a framework installs after {@code build()}
     * receives the events of the tool loop.
     * Streaming calls also capture the tool search strategy and tool guardrail service at build time.
     * While the deprecated {@code ToolService} loop methods remain, blocking and future calls also get tool search
     * and the tool guardrail service from the tools {@code ToolService} prepares on each call.
     * For blocking and future calls, change these two settings on {@code ToolService}.
     * Each {@code build()} sets this field, including for services already built from the same context.
     * To change a captured setting, rebuild the service or replace the configuration
     * after {@code build()}. A replacement must keep the same tool guardrail service instance as {@code ToolService}.
     * When this field is {@code null}, {@link TokenStream} and {@link java.util.concurrent.Flow.Publisher}
     * calls and deprecated loop methods build a configuration per invocation.
     * This supports frameworks that call them without calling {@code build()}.
     *
     * @since 1.27.0
     */
    public ToolLoopConfig toolLoopConfig;

    public final GuardrailService.Builder guardrailServiceBuilder;
    private final AtomicReference<GuardrailService> guardrailService = new AtomicReference<>();

    /**
     * Configures the tool guardrails that apply to every tool of the AI service.
     *
     * @since 1.25.0
     */
    public final ToolGuardrailService.Builder toolGuardrailServiceBuilder;

    private final AtomicReference<ToolGuardrailService> toolGuardrailService = new AtomicReference<>();

    public ModerationModel moderationModel;

    public RetrievalAugmentor retrievalAugmentor;

    public boolean storeRetrievedContentInChatMemory = true;

    /**
     * Bounded back-pressure buffer size for the reactive ({@code Flow.Publisher}) streaming path. {@code null}
     * means "unset" — {@link AiServiceStreamingEventPublisher#DEFAULT_BUFFER_SIZE} is applied (and the value
     * validated) in {@link AiServiceStreamingEventPublisher}'s constructor.
     */
    public Integer streamingBufferSize;

    public Function<Object, Optional<String>> userMessageProvider = DEFAULT_USER_MESSAGE_PROVIDER;
    public Function<Object, Optional<String>> systemMessageProvider = DEFAULT_SYSTEM_MESSAGE_PROVIDER;
    public Function<InvocationContext, String> systemMessageProviderWithContext = null;

    public BiFunction<String, InvocationContext, String> systemMessageTransformer = null;

    public BiFunction<ChatRequest, Object, ChatRequest> chatRequestTransformer = (req, memId) -> req;

    /**
     * Resolves the chat memory id of an invocation from its arguments, when the invoked method has no parameter
     * annotated with {@link MemoryId}. It is given the arguments of the invocation, {@code null} for a method without
     * parameters. The invocation uses the default chat memory id when this is {@code null} or returns {@code null}.
     */
    public @Nullable Function<Object[], Object> memoryIdResolver;

    protected AiServiceContext(Class<?> aiServiceClass) {
        this.aiServiceClass = aiServiceClass;
        this.guardrailServiceBuilder = GuardrailService.builder(aiServiceClass);
        this.toolGuardrailServiceBuilder = ToolGuardrailService.builder(aiServiceClass);
    }

    private static class FactoryHolder {
        private static final AiServiceContextFactory contextFactory = loadFactory(AiServiceContextFactory.class);
    }

    public static AiServiceContext create(Class<?> aiServiceClass) {
        return FactoryHolder.contextFactory != null
                ? FactoryHolder.contextFactory.create(aiServiceClass)
                : new AiServiceContext(aiServiceClass);
    }

    /**
     * The settings of the tool loop: the ones captured by {@code build()}, or, for a context that was not built
     * through {@link AiServices}, the ones that the tool service creates now. Use this instead of reading
     * {@link #toolLoopConfig} so that all callers agree on what to do when it is {@code null}.
     */
    ToolLoopConfig effectiveToolLoopConfig() {
        var config = toolLoopConfig;
        return (config != null) ? config : toolService.createToolLoopConfig(this);
    }

    boolean isToolApprovalEnabled() {
        // Called while the AI Service method runs, before any subscription or start. It must not create a
        // configuration, which can fail: that failure belongs to the run, where it reaches the caller's error handling.
        return (toolLoopConfig != null) ? toolLoopConfig.isToolApprovalEnabled() : toolService.isToolApprovalEnabled();
    }

    public boolean hasChatMemory() {
        return chatMemoryService != null;
    }

    public void initChatMemories(ChatMemory chatMemory) {
        chatMemoryService = new ChatMemoryService(chatMemory);
    }

    public void initChatMemories(ChatMemoryProvider chatMemoryProvider) {
        chatMemoryService = new ChatMemoryService(chatMemoryProvider);
    }

    public boolean hasModerationModel() {
        return moderationModel != null;
    }

    public GuardrailService guardrailService() {
        return this.guardrailService.updateAndGet(
                service -> (service != null) ? service : guardrailServiceBuilder.build());
    }

    /**
     * The service that executes the tool guardrails, built from {@link #toolGuardrailServiceBuilder} on first use.
     *
     * @since 1.25.0
     */
    @Experimental
    public ToolGuardrailService toolGuardrailService() {
        return this.toolGuardrailService.updateAndGet(
                service -> (service != null) ? service : toolGuardrailServiceBuilder.build());
    }

    boolean isToolGuardrailServiceBuilt() {
        return this.toolGuardrailService.get() != null;
    }
}
