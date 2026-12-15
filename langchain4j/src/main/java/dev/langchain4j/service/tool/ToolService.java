package dev.langchain4j.service.tool;

import static dev.langchain4j.agent.tool.ReturnBehavior.IMMEDIATE;
import static dev.langchain4j.agent.tool.ReturnBehavior.IMMEDIATE_IF_LAST;
import static dev.langchain4j.agent.tool.ToolSpecifications.toolSpecificationFrom;
import static dev.langchain4j.internal.CompletableFutureUtils.failOnThrow;
import static dev.langchain4j.internal.CompletableFutureUtils.propagateCancellation;
import static dev.langchain4j.internal.Exceptions.restoreInterruptIfInterrupted;
import static dev.langchain4j.internal.Exceptions.runtime;
import static dev.langchain4j.internal.Exceptions.unwrapCompletionException;
import static dev.langchain4j.internal.Utils.allConcreteMethods;
import static dev.langchain4j.internal.Utils.copy;
import static dev.langchain4j.internal.Utils.getAnnotatedMethod;
import static dev.langchain4j.internal.Utils.getOrDefault;
import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;
import static dev.langchain4j.service.IllegalConfigurationException.illegalConfiguration;

import dev.langchain4j.service.tool.policy.DecidedToolCall;
import dev.langchain4j.service.tool.policy.ToolCallWithStatus;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.lang.reflect.Type;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.UnaryOperator;
import dev.langchain4j.Internal;
import dev.langchain4j.agent.tool.CompensateFor;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.ReturnBehavior;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolMemoryId;
import dev.langchain4j.agent.tool.ToolSource;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.Content;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.exception.AsyncNotSupportedException;
import dev.langchain4j.exception.ResponseTruncatedException;
import dev.langchain4j.exception.ToolArgumentsException;
import dev.langchain4j.exception.ToolExecutionException;
import dev.langchain4j.exception.UnsupportedFeatureException;
import dev.langchain4j.guardrail.GuardrailRequestParams;
import dev.langchain4j.internal.CurrentInvocation;
import dev.langchain4j.internal.DefaultExecutorProvider;
import dev.langchain4j.invocation.CapturedContextSupport;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.invocation.InvocationParameters;
import dev.langchain4j.invocation.LangChain4jManaged;
import dev.langchain4j.memory.ChatMemory;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.request.ChatRequestParameters;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.output.FinishReason;
import dev.langchain4j.model.output.TokenUsage;
import dev.langchain4j.observability.api.AiServiceListenerRegistrar;
import dev.langchain4j.observability.api.event.AiServiceRequestIssuedEvent;
import dev.langchain4j.observability.api.event.AiServiceResponseReceivedEvent;
import dev.langchain4j.observability.api.event.CompensationReason;
import dev.langchain4j.observability.api.event.ToolCompensatedEvent;
import dev.langchain4j.observability.api.event.ToolExecutedEvent;
import dev.langchain4j.service.AiServiceContext;
import dev.langchain4j.service.AiServiceStreamingEvent;
import dev.langchain4j.service.IllegalConfigurationException;
import dev.langchain4j.service.guardrail.GuardedToolExecution;
import dev.langchain4j.observability.api.event.ToolCallDecidedEvent;
import dev.langchain4j.observability.api.event.ToolCallEscalatedEvent;
import dev.langchain4j.service.guardrail.ToolGuardrailStage;
import dev.langchain4j.service.guardrail.GuardedToolInput;
import dev.langchain4j.service.tool.policy.PendingToolCall;
import dev.langchain4j.service.tool.policy.ToolApprovalMarker;
import dev.langchain4j.service.tool.policy.ToolApprovalRequest;
import dev.langchain4j.service.tool.policy.ToolApprovalStateException;
import dev.langchain4j.service.tool.policy.ToolApprovalResponse;
import dev.langchain4j.service.tool.policy.ToolCallApprover;
import dev.langchain4j.service.tool.policy.ToolCallApproverRequest;
import dev.langchain4j.service.tool.policy.ToolCallPolicy;
import dev.langchain4j.service.tool.policy.ToolCallPolicyRequest;
import dev.langchain4j.service.tool.policy.ToolCallPolicyResult;
import dev.langchain4j.service.tool.policy.ToolRoundDecider;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import dev.langchain4j.service.guardrail.ToolGuardrailService;
import dev.langchain4j.service.guardrail.ToolGuardrailService.ToolKey;
import dev.langchain4j.service.tool.search.ToolSearchService;
import dev.langchain4j.service.tool.search.ToolSearchStrategy;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

@Internal
public class ToolService {

    private static final Logger log = LoggerFactory.getLogger(ToolService.class);

    private static final ToolArgumentsErrorHandler RETHROW_ARGUMENTS_ERROR = ToolArgumentsErrorHandler.failInvocation();
    private static final ToolArgumentsErrorHandler ARGUMENTS_ERROR_TO_LLM = ToolArgumentsErrorHandler.sendExceptionMessageToLlm();
    private static final ToolExecutionErrorHandler EXECUTION_ERROR_TO_LLM = (error, context) -> {
        // the same handler users are told to configure to keep this behavior, so that the two cannot drift,
        // and so that an exception that says what the LLM may be told is honored here too
        ToolErrorHandlerResult result = ToolExecutionErrorHandler.sendExceptionMessageToLlm().handle(error, context);
        log.warn(
                "Tool '{}' execution failed. The error message is being returned to the LLM. "
                        + "To customize this behavior (and silence this log), configure a custom "
                        + "ToolExecutionErrorHandler via AiServices.toolExecutionErrorHandler(...). Error: {}",
                context.toolExecutionRequest().name(),
                result.text(),
                error);
        return result;
    };

    // Default tool-error handling differs by AI Service mode:
    //  - Legacy (sync, TokenStream): argument errors fail the invocation; execution errors go to the LLM.
    //  - New async modes (CompletableFuture, reactive Flow.Publisher): reversed — argument errors (the LLM's
    //    fault, recoverable) go to the LLM so it can retry; execution errors (a real failure) fail the
    //    invocation, surfacing the problem instead of hiding it from the developer.
    private static final ToolArgumentsErrorHandler DEFAULT_TOOL_ARGUMENTS_ERROR_HANDLER = RETHROW_ARGUMENTS_ERROR;
    private static final ToolExecutionErrorHandler DEFAULT_TOOL_EXECUTION_ERROR_HANDLER = EXECUTION_ERROR_TO_LLM;
    private static final ToolArgumentsErrorHandler DEFAULT_ASYNC_TOOL_ARGUMENTS_ERROR_HANDLER = ARGUMENTS_ERROR_TO_LLM;
    private static final ToolExecutionErrorHandler DEFAULT_ASYNC_TOOL_EXECUTION_ERROR_HANDLER =
            ToolExecutionErrorHandler.failInvocationUnlessVisibleToLlm();

    static String errorText(Throwable error) {
        return ToolErrors.errorText(error);
    }

    private final List<ToolSpecification> toolSpecifications = new ArrayList<>();
    private final Map<String, ToolExecutor> toolExecutors = new HashMap<>();
    private final Map<String, ReturnBehavior> returnBehaviors = new HashMap<>();
    /**
     * The tools registered with this service, kept so that they can be bound again when the guardrail service changes.
     */
    private final Map<String, AiServiceTool> guardedTools = new HashMap<>();
    private final Map<String, ToolKey> toolGuardrailKeys = new HashMap<>();
    private ToolGuardrailService toolGuardrailService;
    private final Map<String, BiFunction<ToolExecution, InvocationContext, CompletableFuture<Void>>>
            compensatingExecutors = new HashMap<>();
    private IllegalConfigurationException compensatingToolMisconfiguration;
    private final Set<ToolProvider> toolProviders = new LinkedHashSet<>();
    private boolean compensateOnToolErrors;
    private Executor executor;
    private int maxToolCallingRoundTrips = 100;
    private ToolArgumentsErrorHandler argumentsErrorHandler;
    private ToolExecutionErrorHandler executionErrorHandler;
    private Function<ToolExecutionRequest, ToolExecutionResultMessage> toolHallucinationStrategy =
            HallucinatedToolNameStrategy.THROW_EXCEPTION;
    private ToolSearchService toolSearchService;

    private Consumer<BeforeToolExecution> beforeToolExecution = null;
    private Consumer<ToolExecution> afterToolExecution = null;
    private BiConsumer<ToolExecution, ToolCompensatingAction> onCompensableToolExecution;
    private Consumer<CompensatedToolExecution> onToolCompensated;
    private Consumer<InvocationContext> onToolExecutionError = null;
    private ToolCallPolicy toolCallPolicy;
    private ToolCallApprover toolCallApprover;
    private boolean toolApprovalEnabled;

    public void hallucinatedToolNameStrategy(
            Function<ToolExecutionRequest, ToolExecutionResultMessage> toolHallucinationStrategy) {
        this.toolHallucinationStrategy = toolHallucinationStrategy;
    }

    public void toolProvider(ToolProvider toolProvider) {
        if (toolProvider != null) {
            this.toolProviders.add(toolProvider);
        }
    }

    /**
     * @since 1.12.0
     */
    public void toolProviders(Collection<ToolProvider> toolProviders) {
        if (toolProviders != null) {
            this.toolProviders.addAll(toolProviders);
        }
    }

    public void tools(Map<ToolSpecification, ToolExecutor> tools) {
        tools.forEach((toolSpecification, toolExecutor) -> {
            toolSpecifications.add(toolSpecification);
            toolExecutors.put(toolSpecification.name(), toolExecutor);
            registerGuardedTool(AiServiceTool.builder()
                    .toolSpecification(toolSpecification)
                    .toolExecutor(toolExecutor)
                    .build());
        });
    }

    public void tools(Map<ToolSpecification, ToolExecutor> tools, Set<String> immediateReturnToolNames) {
        this.tools(tools);
        immediateReturnToolNames.forEach(name -> {
            returnBehaviors.put(name, IMMEDIATE);
            AiServiceTool guardedTool = guardedTools.get(name);
            if (guardedTool != null && guardedTool.returnBehavior() != IMMEDIATE) {
                guardedTools.put(name, guardedTool.toBuilder().returnBehavior(IMMEDIATE).build());
            }
        });
    }

    public void tools(Collection<Object> objectsWithTools) {
        for (Object objectWithTools : objectsWithTools) {
            List<AiServiceTool> tools = findTools(objectWithTools);
            addTools(tools, this.toolExecutors, this.toolSpecifications, this.returnBehaviors);
            tools.forEach(this::registerGuardedTool);
            this.compensatingExecutors.putAll(findCompensatingActions(objectWithTools));
        }
    }

    /**
     * @since 1.14.0
     */
    public void tools(List<AiServiceTool> tools) {
        addTools(tools, this.toolExecutors, this.toolSpecifications, this.returnBehaviors);
        tools.forEach(this::registerGuardedTool);
    }

    /**
     * Sets the service that executes the tool guardrails, and binds every tool registered so far to it (the tools
     * registered later are bound when they are registered, and the tools of {@link ToolProvider}s when they are
     * provided). {@code null}, the default, means that tool guardrails are not executed. Setting the service that is
     * already set changes nothing: the tools keep their keys.
     *
     * @since 1.25.0
     */
    public void toolGuardrailService(ToolGuardrailService toolGuardrailService) {
        if (toolGuardrailService == this.toolGuardrailService) {
            // every build() of an AiServices builder sets it again, while an AI service built before may be running
            return;
        }
        // the service and its keys are set together once every tool is bound, so a failed bind (a misconfigured tool)
        // leaves the previous ones, and a build() that retries binds every tool again
        Map<String, ToolKey> keys = new HashMap<>();
        this.guardedTools.values().forEach(tool -> bindTool(toolGuardrailService, tool, keys));
        this.toolGuardrailService = toolGuardrailService;
        this.toolGuardrailKeys.clear();
        this.toolGuardrailKeys.putAll(keys);
    }

    /**
     * The service that executes the tool guardrails, if one was set.
     *
     * @since 1.25.0
     */
    public Optional<ToolGuardrailService> toolGuardrailService() {
        return Optional.ofNullable(this.toolGuardrailService);
    }

    private void registerGuardedTool(AiServiceTool tool) {
        this.guardedTools.put(tool.name(), tool);
        bindGuardedTool(tool);
    }

    private void bindGuardedTool(AiServiceTool tool) {
        bindTool(this.toolGuardrailService, tool, this.toolGuardrailKeys);
    }

    private static void bindTool(
            ToolGuardrailService toolGuardrailService, AiServiceTool tool, Map<String, ToolKey> keys) {
        Optional.ofNullable(toolGuardrailService)
                .map(service -> ensureKey(service.bind(tool), service, tool.name()))
                .ifPresent(key -> keys.put(tool.name(), key));
    }

    static ToolKey ensureKey(@Nullable ToolKey key, ToolGuardrailService service, String toolName) {
        if (key == null) {
            throw new IllegalStateException("%s.bind(AiServiceTool) returned no key for the tool '%s'"
                    .formatted(service.getClass().getName(), toolName));
        }
        return key;
    }

    private static void validateToolParameters(Method toolMethod) {
        for (Parameter parameter : toolMethod.getParameters()) {
            P pAnnotation = parameter.getAnnotation(P.class);
            if (pAnnotation == null) {
                continue;
            }
            Class<?> type = parameter.getType();
            boolean hasDefault = !P.NO_DEFAULT.equals(pAnnotation.defaultValue());

            if (type.isPrimitive() && !pAnnotation.required() && !hasDefault) {
                throw illegalConfiguration(
                        "Parameter '%s' of tool '%s.%s' is a primitive (%s) and cannot be marked as @P(required = false). "
                                + "Use a boxed type (e.g. Integer instead of int), Optional<T>, or @P(defaultValue = ...).",
                        parameter.getName(),
                        toolMethod.getDeclaringClass().getName(),
                        toolMethod.getName(),
                        type.getName());
            }

            if (!hasDefault) {
                continue;
            }

            if (type == Optional.class) {
                throw illegalConfiguration(
                        "Parameter '%s' of tool '%s.%s' has @P(defaultValue = ...) and is Optional<T>. "
                                + "Optional<T> already represents \"absent\"; use one mechanism or the other.",
                        parameter.getName(), toolMethod.getDeclaringClass().getName(), toolMethod.getName());
            }

            if (parameter.isAnnotationPresent(ToolMemoryId.class)
                    || InvocationParameters.class.isAssignableFrom(type)
                    || type == InvocationContext.class
                    || LangChain4jManaged.class.isAssignableFrom(type)) {
                throw illegalConfiguration(
                        "Parameter '%s' of tool '%s.%s' has @P(defaultValue = ...) but is a framework-injected parameter; "
                                + "default values are not supported on framework-injected parameters.",
                        parameter.getName(), toolMethod.getDeclaringClass().getName(), toolMethod.getName());
            }

            try {
                DefaultToolExecutor.parseDefaultValue(
                        pAnnotation.defaultValue(), parameter.getName(), type, parameter.getParameterizedType());
            } catch (Exception e) {
                throw illegalConfiguration(
                        "Cannot parse @P(defaultValue = \"%s\") for parameter '%s' of tool '%s.%s' (type %s): %s",
                        pAnnotation.defaultValue(),
                        parameter.getName(),
                        toolMethod.getDeclaringClass().getName(),
                        toolMethod.getName(),
                        type.getName(),
                        e.getMessage());
            }
        }
    }

    private static ToolExecutor createToolExecutor(Object object, Method method) {
        return DefaultToolExecutor.builder()
                .object(object)
                .originalMethod(method)
                .methodToInvoke(method)
                .wrapToolArgumentsExceptions(true)
                .propagateToolExecutionExceptions(true)
                .build();
    }

    /**
     * Scans the given object for {@link Tool @Tool}-annotated methods and returns
     * a list of {@link AiServiceTool}s.
     *
     * @param objectWithTools an object containing {@link Tool @Tool}-annotated methods
     * @return list of resolved tools
     * @throws IllegalConfigurationException if the object has no {@link Tool @Tool}-annotated methods
     * @since 1.13.0
     */
    public static List<AiServiceTool> findTools(Object objectWithTools) {
        if (objectWithTools instanceof Class) {
            throw illegalConfiguration("Tool '%s' must be an object, not a class", objectWithTools);
        }
        if (objectWithTools instanceof Iterable) {
            throw illegalConfiguration(
                    "Tool '%s' is an Iterable (likely a nested collection). "
                            + "Please pass tool objects directly, not wrapped in collections.",
                    objectWithTools.getClass().getName());
        }

        List<AiServiceTool> result = new ArrayList<>();
        for (Method method : allConcreteMethods(objectWithTools.getClass())) {
            Optional<Method> annotatedMethod = getAnnotatedMethod(method, Tool.class);
            if (annotatedMethod.isPresent()) {
                Method toolMethod = annotatedMethod.get();
                validateToolParameters(toolMethod);
                result.add(AiServiceTool.builder()
                        .toolSpecification(toolSpecificationFrom(toolMethod))
                        .toolExecutor(createToolExecutor(objectWithTools, toolMethod))
                        .toolSource(ToolSource.local(toolMethod))
                        .returnBehavior(toolMethod.getAnnotation(Tool.class).returnBehavior())
                        .build());
            }
        }
        if (result.isEmpty()) {
            throw illegalConfiguration(
                    "Object '%s' does not have any methods annotated with @Tool",
                    objectWithTools.getClass().getName());
        }
        return result;
    }

    /**
     * Sets the tool call policy of the AI service, which decides for each tool call whether it runs, is denied, or
     * must be approved first.
     *
     * @param toolCallPolicy the policy; {@code null} for none
     * @since 1.25.0
     */
    public void toolCallPolicy(ToolCallPolicy toolCallPolicy) {
        this.toolCallPolicy = toolCallPolicy;
    }

    /**
     * The tool call policy set on the AI Service with {@link #toolCallPolicy(ToolCallPolicy)}, also one that only
     * denies or limits calls. The policy that decides the calls of a round, which also applies the tools that require
     * approval, is {@link #toolCallPolicy(ToolServiceContext)}.
     *
     * @return the policy, or empty when none is set
     * @since 1.25.0
     */
    public Optional<ToolCallPolicy> toolCallPolicy() {
        return Optional.ofNullable(toolCallPolicy);
    }

    /**
     * Sets the tool call approver of the AI service, which approves or rejects, on behalf of a person, the calls that
     * must be approved, before the invocation suspends for them.
     *
     * @param toolCallApprover the approver; {@code null} for none
     * @since 1.25.0
     */
    public void toolCallApprover(ToolCallApprover toolCallApprover) {
        this.toolCallApprover = toolCallApprover;
    }

    /**
     * The tool call approver set on the AI Service with {@link #toolCallApprover(ToolCallApprover)}.
     *
     * @return the approver, or empty when none is set
     * @since 1.25.0
     */
    public Optional<ToolCallApprover> toolCallApprover() {
        return Optional.ofNullable(toolCallApprover);
    }

    /**
     * The names of the tools of the AI Service that require approval (not the ones of tool providers).
     *
     * @since 1.25.0
     */
    public List<String> toolsRequiringApproval() {
        return guardedTools.values().stream()
                .filter(AiServiceTool::requiresApproval)
                .map(AiServiceTool::name)
                .sorted()
                .toList();
    }

    /**
     * Turns tool approval on, so that an invocation can suspend, for a framework that runs its own tool loop with tools
     * that are not registered on this service (for example tools given per method in a {@link ToolServiceContext}
     * that the framework builds itself). Tool approval is on anyway when the service has a tool call policy that can
     * require approval, or one of its registered tools requires approval.
     * <p>
     * By turning it on, the caller states that it checked what LangChain4j checks when it builds an AI Service with
     * tool approval: every method that can suspend returns a type that can carry the suspension, there is a way to
     * resume, and the invocations have a chat memory. Without it, a call of a tool that requires approval from a tool
     * that is not registered here fails the round instead of suspending the invocation.
     *
     * @param toolApprovalEnabled whether invocations can suspend for tool approval
     * @since 1.25.0
     */
    public void toolApprovalEnabled(boolean toolApprovalEnabled) {
        this.toolApprovalEnabled = toolApprovalEnabled;
    }

    /**
     * Whether tool approval is on for this AI service, so that an invocation can suspend: it was turned on with
     * {@link #toolApprovalEnabled(boolean)}, the service has a tool call policy that can require approval or a tool
     * call approver (it can escalate calls to a person), or one of its tools requires approval
     * ({@link AiServiceTool#requiresApproval()}).
     *
     * @since 1.25.0
     */
    public boolean isToolApprovalEnabled() {
        return toolApprovalEnabled
                || (toolCallPolicy != null && toolCallPolicy.canRequireApproval())
                || toolCallApprover != null
                || guardedTools.values().stream().anyMatch(AiServiceTool::requiresApproval);
    }

    /**
     * Fails fast when a tool provider gives a tool that requires approval to an AI service that was not built for
     * tool approval (no tool call policy, and none of its own tools requires approval): its methods were not checked
     * for returning a suspended invocation, so the invocation could not suspend.
     */
    private void ensureToolApprovalIsPossible(ToolServiceContext toolServiceContext) {
        if (isToolApprovalEnabled()) {
            return;
        }
        toolServiceContext.tools().values().stream()
                .filter(AiServiceTool::requiresApproval)
                .findFirst()
                .ifPresent(tool -> {
                    throw cannotSuspendFor(tool.name());
                });
    }

    /**
     * Fails a deprecated method that runs one tool call without asking the tool call policy, when the AI Service has a
     * policy or tools that require approval: a policy must never be skipped silently.
     */
    private void ensureNoToolCallPolicyToSkip(String method, @Nullable ToolExecutor toolExecutor) {
        if (toolCallPolicy != null
                || isToolApprovalEnabled()
                || (toolExecutor != null && AiServiceTool.annotatedAsRequiringApproval(toolExecutor))) {
            throw new UnsupportedFeatureException(("ToolService.%s(...) runs a tool call without asking for approval,"
                            + " but the AI Service has a tool call policy, or this call's tool or another of its tools"
                            + " requires approval. Use startRound(...) with decideRound(...) or decideRoundAsync(...)"
                            + " instead")
                    .formatted(method));
        }
    }

    private static RuntimeException cannotSuspendFor(String toolName) {
        return illegalConfiguration(
                "The tool '%s' requires approval, but the AI Service has no tool call policy that can require"
                        + " approval, so it was not built for suspended invocations: set such a tool call policy on the AI"
                        + " Service, for example ToolCallPolicy.requireApprovalFor(\"%s\")",
                toolName,
                toolName);
    }

    /**
     * Fails a tool context whose executors have no {@link AiServiceTool}, as a framework can build one: the policy
     * would not know these tools, nor whether they require approval, so their calls could run without approval.
     */
    private void ensureToolsAreKnown(ToolServiceContext toolServiceContext) {
        toolServiceContext.toolExecutors().forEach((name, executor) -> {
            boolean toolSearch = toolSearchService != null && toolSearchService.isToolSearchExecutor(executor);
            if (!toolSearch && !toolServiceContext.tools().containsKey(name)) {
                throw new UnsupportedFeatureException(("The tool '%s' has an executor but no AiServiceTool in the tool"
                                + " context, so the tool call policy cannot judge its calls: set the tools of the"
                                + " context with ToolServiceContext.Builder.tools(..)")
                        .formatted(name));
            }
        });
    }

    /**
     * Fails a tool context without a method key, as a framework can build one: an invocation with it could not
     * suspend, and would fail only when a call first requires approval.
     */
    private static void ensureMethodKey(ToolServiceContext toolServiceContext) {
        if (!(toolServiceContext instanceof ToolServiceContext.Empty) && toolServiceContext.methodKey() == null) {
            throw new UnsupportedFeatureException("Tool approval is on, but the tool context has no method key to"
                    + " suspend the invocation with: set the key of the AI Service method with"
                    + " ToolServiceContext.Builder.methodKey(..)");
        }
    }

    /**
     * A policy that fails every decision, so that the round fails like with any failing policy: no call runs, and
     * nothing waits for approval.
     */
    private record FailingPolicy(RuntimeException failure) implements ToolCallPolicy {

        @Override
        public ToolCallPolicyResult decide(ToolCallPolicyRequest request) {
            throw failure;
        }

        @Override
        public CompletableFuture<ToolCallPolicyResult> decideAsync(ToolCallPolicyRequest request) {
            return CompletableFuture.failedFuture(failure);
        }
    }

    /**
     * The policy that decides about the calls of a round with the tools of {@code toolServiceContext}: the tool call
     * policy of the AI service and the tools that require approval ({@link AiServiceTool#requiresApproval()}). A call
     * of such a tool must be approved when the policy allows it, or there is no policy; a deny or a required approval
     * stays as it is. Empty when there is nothing to decide. The tool call approver is not part of it:
     * {@link #decideRound(ToolExecutionRound, ToolCallPolicy, AiMessage, List, ToolServiceContext, InvocationContext,
     * AiServiceListenerRegistrar)} asks it after the policy.
     *
     * @throws UnsupportedFeatureException if a tool of the context has an executor but no {@link AiServiceTool}
     *                                     ({@link ToolServiceContext.Builder#tools(Map)}), or if tool approval is on
     *                                     and the context has no method key
     *                                     ({@link ToolServiceContext.Builder#methodKey(String)})
     * @since 1.25.0
     */
    public Optional<ToolCallPolicy> toolCallPolicy(ToolServiceContext toolServiceContext) {
        if (toolCallPolicy != null || isToolApprovalEnabled()) {
            ensureToolsAreKnown(toolServiceContext);
        }
        if (isToolApprovalEnabled()) {
            ensureMethodKey(toolServiceContext);
        }
        Set<String> toolsRequiringApproval = toolServiceContext.tools().values().stream()
                .filter(AiServiceTool::requiresApproval)
                .map(AiServiceTool::name)
                .collect(Collectors.toSet());
        if (toolCallPolicy == null && toolsRequiringApproval.isEmpty()) {
            return Optional.empty();
        }
        if (!isToolApprovalEnabled() && !toolsRequiringApproval.isEmpty()) {
            // a dynamic tool provider added a tool that requires approval to an AI Service not built to suspend
            return Optional.of(new FailingPolicy(cannotSuspendFor(toolsRequiringApproval.iterator().next())));
        }
        ToolCallPolicy required = toolsRequiringApproval.isEmpty()
                ? null
                : ToolCallPolicy.requireApprovalFor(toolsRequiringApproval.toArray(String[]::new));
        ToolCallPolicy policy;
        if (toolCallPolicy == null) {
            policy = required;
        } else {
            // strictest(...) also checks what the policy returns, for a single policy too
            policy = (required == null)
                    ? ToolCallPolicy.strictest(toolCallPolicy)
                    : ToolCallPolicy.strictest(toolCallPolicy, required);
        }
        return Optional.of(policy);
    }

    /**
     * Decides about the calls of an LLM response before any of them runs (and before the LLM response is stored): runs
     * the input guardrails of every call, in the order of the LLM (once: the calls run later without them), asks
     * {@code policy} about the calls that passed them (calls of a tool search tool skip it: they only search for
     * tools), then the tool call approver of the AI Service, if any, about the calls the policy requires approval
     * for (it sees every call of the LLM response, with what was decided so far), and sets in {@code round} how each
     * call runs. Fires a {@link ToolCallDecidedEvent} for each call the policy
     * allowed or denied, and for each call the approver approved or rejected, and a {@link ToolCallEscalatedEvent} for
     * each call the policy requires approval for, and for each call the approver escalates. A fatal guardrail failure, a failure of
     * the policy or the approver and an invalid answer of them are thrown, and the round records a failure of a call,
     * so that the caller fails the round as it would without a policy.
     *
     * @param messages the conversation before the LLM response
     * @return every call of the LLM response, in the order of the LLM, with what was decided; when a call requires
     *         approval, no call of the round may run in this invocation: the invocation suspends
     * @since 1.25.0
     */
    public List<ToolCallWithStatus> decideRound(
            ToolExecutionRound round,
            ToolCallPolicy policy,
            AiMessage aiMessage,
            List<ChatMessage> messages,
            ToolServiceContext toolServiceContext,
            InvocationContext invocationContext,
            AiServiceListenerRegistrar listenerRegistrar) {
        List<ToolExecutionRequest> calls = aiMessage.toolExecutionRequests();
        List<GuardedToolInput> inputs = new ArrayList<>(calls.size());
        for (int i = 0; i < calls.size(); i++) {
            ToolExecutionRequest call = calls.get(i);
            inputs.add(round.guardInput(
                    i,
                    call,
                    argumentsError -> toolErrorResult(
                            argumentsError,
                            call,
                            invocationContext,
                            argumentsErrorHandler(),
                            executionErrorHandler())));
        }
        return decider(policy, toolServiceContext, invocationContext, listenerRegistrar)
                .decide(aiMessage, messages, inputs, (position, decided) -> round.decide(
                        position, calls.get(position), roundCall(decided, inputs.get(position).failure())));
    }

    private ToolRoundDecider decider(
            ToolCallPolicy policy,
            ToolServiceContext toolServiceContext,
            InvocationContext invocationContext,
            AiServiceListenerRegistrar listenerRegistrar) {
        return new ToolRoundDecider(
                policy,
                toolCallApprover,
                isToolApprovalEnabled(),
                toolCallPolicy,
                call -> (toolSearchService != null)
                        && toolSearchService.isToolSearchExecutor(
                                toolServiceContext.toolExecutors().get(call.name())),
                toolServiceContext,
                invocationContext,
                listenerRegistrar);
    }

    /**
     * How a call that was decided runs in the round.
     *
     * @param blocked what the input guardrails reported for a call they blocked; {@code null} to report the result
     *                text of the call
     */
    private static ToolExecutionRound.DecidedCall roundCall(DecidedToolCall call, @Nullable GuardedToolExecution blocked) {
        ToolExecutionRequest request = call.toolExecutionRequest();
        return switch (call.status()) {
            case ALLOWED, APPROVED -> ToolExecutionRound.DecidedCall.run(request);
            case DENIED, REJECTED -> ToolExecutionRound.DecidedCall.notRun(request, call.toolResultText());
            case BLOCKED_BY_GUARDRAIL -> ToolExecutionRound.DecidedCall.blocked(
                    (blocked != null)
                            ? blocked
                            : GuardedToolExecution.builder()
                                    .toolExecutionRequest(request)
                                    .result(ToolExecutionResult.builder()
                                            .isError(true)
                                            .resultText(call.toolResultText())
                                            .build())
                                    .failedStage(ToolGuardrailStage.INPUT)
                                    .build());
            case APPROVAL_REQUIRED -> throw new IllegalStateException("A call that waits for approval cannot run");
        };
    }

    /**
     * Adds calls the LLM made in the current turn to {@link ToolServiceContext#callsOfTheTurn()}, so that a tool call
     * policy can count them even when the chat memory no longer holds them all. A resume adds the calls of the turn
     * that the chat memory holds when it starts, before the round it resumes runs.
     *
     * @since 1.25.0
     */
    public static void recordCallsOfTheTurn(ToolServiceContext toolServiceContext, List<ToolExecutionRequest> calls) {
        if (!(toolServiceContext instanceof ToolServiceContext.Empty)) {
            toolServiceContext.callsOfTheTurn().addAll(calls);
        }
    }

    /**
     * Removes the suspension from the chat memory, and can succeed only once per suspension (a second resume fails with
     * a {@link ToolApprovalStateException}); no tool runs in this step. It is the first step of the resume of a
     * suspended invocation, for a framework with its own tool loop: it claims the suspension, reads
     * the conversation, checks that it ends with the suspended round that {@code response} answers and that its calls
     * can still run as decided ({@link #ensureResumable(ToolApprovalResponse, ToolServiceContext)}), then removes the
     * suspension from the chat memory. Then the framework runs the round with
     * {@link #applyApprovals(ToolExecutionRound, List, ToolApprovalResponse, InvocationContext,
     * AiServiceListenerRegistrar)} and goes on as after a response of the model.
     * <p>
     * A suspension is resumed at most once: within this JVM, only one resume of it at a time gets past the claim, and
     * the suspension is removed from the chat memory before any call runs, so a second resume (at the same time, or
     * later) fails with a {@link ToolApprovalStateException}. When a step fails before the suspension is removed, the
     * suspension stays, so the invocation can still be resumed. With several instances of an application, two resumes
     * at the same time are not told apart (see the documentation of tool approval).
     * <p>
     * The chat memory must read the current messages of its store and write to the store at once. A chat memory that
     * works on a copy and writes it later, for example at the end of a request, lets a second resume find the
     * suspension that the first one took off.
     *
     * @param response           the decisions for the suspended calls
     * @param memoryId           the memory id of the invocation, for error messages
     * @param chatMemory         the chat memory of the invocation
     * @param toolServiceContext gives the tools of the resumed invocation, from the conversation as read after the
     *                           claim (the suspension still in it)
     * @return the suspended LLM response and the conversation, both without the suspension, and the tool context
     * @throws ToolApprovalStateException if another resume of the suspension is running, if there is nothing to resume,
     *                                    if {@code response} answers another round, or if a call cannot run as
     *                                    approved
     * @since 1.25.0
     */
    public ResumeStart startResume(
            ToolApprovalResponse response,
            Object memoryId,
            ChatMemory chatMemory,
            Function<List<ChatMessage>, ToolServiceContext> toolServiceContext) {
        ensureNotNull(response, "response");
        ensureNotNull(chatMemory, "chatMemory");
        ensureNotNull(toolServiceContext, "toolServiceContext");
        return ToolRoundDecider.whileClaimed(response, () -> {
            ResumeStart start = resumeStart(response, memoryId, chatMemory.messages(), toolServiceContext);
            // the suspension comes off before any call runs, so that it can be resumed only once
            chatMemory.set(start.messages());
            return start;
        });
    }

    /**
     * Removes the suspension from the chat memory, and can succeed only once per suspension within one JVM (a second
     * resume fails with a {@link ToolApprovalStateException}; with several instances of an application, resume one
     * conversation on one instance at a time); no tool runs in this step. It is the non-blocking counterpart of
     * {@link #startResume(ToolApprovalResponse, Object, ChatMemory, Function)}, with the same guarantees: nothing is
     * thrown, every failure (also another resume of the suspension that is running) fails the returned future.
     *
     * @since 1.25.0
     */
    public CompletableFuture<ResumeStart> startResumeAsync(
            ToolApprovalResponse response,
            Object memoryId,
            ChatMemory chatMemory,
            Function<List<ChatMessage>, ToolServiceContext> toolServiceContext) {
        return failOnThrow(() -> {
            ensureNotNull(response, "response");
            ensureNotNull(chatMemory, "chatMemory");
            ensureNotNull(toolServiceContext, "toolServiceContext");
            return ToolRoundDecider.whileClaimedAsync(
                    response, () -> chatMemory.messagesAsync().thenCompose(messages -> {
                        ResumeStart start = resumeStart(response, memoryId, messages, toolServiceContext);
                        // the suspension comes off before any call runs, so that it can be resumed only once
                        return chatMemory.setAsync(start.messages()).thenApply(ignored -> start);
                    }));
        });
    }

    private ResumeStart resumeStart(
            ToolApprovalResponse response,
            Object memoryId,
            List<ChatMessage> messages,
            Function<List<ChatMessage>, ToolServiceContext> toolServiceContext) {
        ToolApprovalMarker.suspendedReplyAnsweredBy(response, messages, memoryId);
        ToolServiceContext context = ensureNotNull(toolServiceContext.apply(messages), "toolServiceContext");
        ensureResumable(response, context);
        List<ChatMessage> unmarked = ToolApprovalMarker.withoutMark(messages);
        return new ResumeStart((AiMessage) unmarked.get(unmarked.size() - 1), unmarked, context);
    }

    /**
     * What {@link #startResume(ToolApprovalResponse, Object, ChatMemory, Function)} gives the tool loop of a framework.
     *
     * @since 1.25.0
     */
    public static final class ResumeStart {

        private final AiMessage suspendedAiMessage;
        private final List<ChatMessage> messages;
        private final ToolServiceContext toolServiceContext;

        ResumeStart(AiMessage suspendedAiMessage, List<ChatMessage> messages, ToolServiceContext toolServiceContext) {
            this.suspendedAiMessage = ensureNotNull(suspendedAiMessage, "suspendedAiMessage");
            this.messages = copy(messages);
            this.toolServiceContext = ensureNotNull(toolServiceContext, "toolServiceContext");
        }

        /**
         * Returns the suspended LLM response, without the suspension: its calls are the round to resume.
         */
        public AiMessage suspendedAiMessage() {
            return suspendedAiMessage;
        }

        /**
         * Returns the conversation, as stored in the chat memory without the suspension.
         */
        public List<ChatMessage> messages() {
            return messages;
        }

        /**
         * Returns the tools of the resumed invocation.
         */
        public ToolServiceContext toolServiceContext() {
            return toolServiceContext;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof ResumeStart that)) return false;
            return suspendedAiMessage.equals(that.suspendedAiMessage)
                    && messages.equals(that.messages)
                    && toolServiceContext.equals(that.toolServiceContext);
        }

        @Override
        public int hashCode() {
            return Objects.hash(suspendedAiMessage, messages, toolServiceContext);
        }

        @Override
        public String toString() {
            return "ResumeStart{suspendedAiMessage=" + suspendedAiMessage + ", messages=" + messages
                    + ", toolServiceContext=" + toolServiceContext + "}";
        }
    }

    /**
     * Fails a resume that would run a call that the application approved with a tool from another source than when
     * the invocation was suspended (for example another MCP server under the same tool name, or a tool that did not
     * exist then). Called before the suspension is taken off, so that the suspended invocation can still be resumed
     * with that call rejected. A call that the policy allowed or the approver approved and that cannot run as decided
     * does not fail the resume: it does not run (see
     * {@link #applyApprovals(ToolExecutionRound, List, ToolApprovalResponse, InvocationContext,
     * AiServiceListenerRegistrar)}).
     *
     * @throws ToolApprovalStateException if such a call exists, with the suspended round as its
     *                                    {@link ToolApprovalStateException#toolApprovalRequest()}
     * @since 1.25.0
     */
    public void ensureResumable(ToolApprovalResponse response, ToolServiceContext toolServiceContext) {
        ToolRoundDecider.ensureResumable(response, toolServiceContext.tools());
    }

    /**
     * Sets in {@code round} how each call of a suspended round runs, now that the calls that required approval were
     * approved or rejected, and fires a {@link ToolCallDecidedEvent} for each of them. The calls run with the
     * arguments the input guardrails left them in the suspended invocation: the guardrails do not run again.
     * <p>
     * A call that the policy allowed or the approver approved does not run when its tool changed since (see
     * {@link #ensureResumable(ToolApprovalResponse, ToolServiceContext)}): the LLM gets a text saying so as its result,
     * and a {@link ToolCallDecidedEvent} with {@link ToolCallDecidedEvent.Outcome#DENIED} by
     * {@link ToolCallDecidedEvent.DecidedBy#POLICY} reports it.
     *
     * @param calls     the calls of the suspended LLM response, as the LLM made them, in its order
     * @param response  the suspended round and the decisions for its calls that required approval
     * @since 1.25.0
     */
    public void applyApprovals(
            ToolExecutionRound round,
            List<ToolExecutionRequest> calls,
            ToolApprovalResponse response,
            InvocationContext invocationContext,
            AiServiceListenerRegistrar listenerRegistrar) {
        ToolRoundDecider.applyApprovals(
                calls,
                response,
                round.tools(),
                invocationContext,
                listenerRegistrar,
                (position, decided) -> round.decide(position, calls.get(position), roundCall(decided, null)));
    }

    /**
     * The suspension of a round whose calls were decided: present when a call requires approval.
     *
     * @since 1.25.0
     */
    public static Optional<ToolApprovalRequest> toolApprovalRequest(
            List<ToolCallWithStatus> decidedCalls, ToolServiceContext toolServiceContext) {
        if (decidedCalls.stream().noneMatch(PendingToolCall.class::isInstance)) {
            return Optional.empty();
        }
        if (toolServiceContext.methodKey() == null) {
            throw new IllegalStateException("A tool call requires approval, but the tool service context has no method"
                    + " key to suspend the invocation with: create it with ToolServiceContext.Builder.methodKey(...)");
        }
        return Optional.of(ToolApprovalRequest.builder()
                .suspendedMethodKey(toolServiceContext.methodKey())
                .toolCalls(decidedCalls)
                .build());
    }

    /**
     * Adds a message to the chat memory, or, without one, to a copy of {@code messages}, which is returned.
     */
    private static List<ChatMessage> addToHistory(
            ChatMessage message, ChatMemory chatMemory, List<ChatMessage> messages) {
        if (chatMemory != null) {
            chatMemory.add(message);
            return messages;
        }
        List<ChatMessage> history = new ArrayList<>(messages);
        history.add(message);
        return history;
    }

    private static ToolServiceResult suspendedToolServiceResult(
            ChatResponse chatResponse,
            List<ChatResponse> intermediateResponses,
            List<ToolExecution> toolExecutions,
            TokenUsage aggregateTokenUsage,
            ToolApprovalRequest toolApprovalRequest,
            List<ChatMessage> messages,
            ChatRequest lastChatRequest,
            ToolServiceContext toolServiceContext) {
        return ToolServiceResult.builder()
                .intermediateResponses(intermediateResponses)
                .finalResponse(chatResponse)
                .toolExecutions(toolExecutions)
                .aggregateTokenUsage(aggregateTokenUsage)
                .messages(messages)
                .lastChatRequest(lastChatRequest)
                .toolApprovalRequest(toolApprovalRequest)
                .toolServiceContext(toolServiceContext)
                .build();
    }

    public void compensateOnToolErrors(boolean compensateOnToolErrors) {
        this.compensateOnToolErrors = compensateOnToolErrors;
        if (compensateOnToolErrors && compensatingToolMisconfiguration != null) {
            throw compensatingToolMisconfiguration;
        }
    }

    private Map<String, BiFunction<ToolExecution, InvocationContext, CompletableFuture<Void>>>
            findCompensatingActions(Object objectWithTools) {
        Map<String, BiFunction<ToolExecution, InvocationContext, CompletableFuture<Void>>> compensatingActions =
                new HashMap<>();
        if (compensatingToolMisconfiguration != null) {
            return compensatingActions;
        }

        for (Method candidateMethod : allConcreteMethods(objectWithTools.getClass())) {
            Method method = getAnnotatedMethod(candidateMethod, CompensateFor.class).orElse(null);
            if (method != null) {
                CompensateFor compensateFor = method.getAnnotation(CompensateFor.class);
                String toolName = compensateFor.value();
                ToolExecutor toolExecutor = toolExecutors.get(toolName);
                if (toolExecutor == null) {
                    compensatingToolMisconfiguration = illegalConfiguration(
                            "@CompensateFor(\"%s\") on method '%s.%s' references tool '%s' which does not exist",
                            toolName, objectWithTools.getClass().getName(), method.getName(), toolName);
                    if (compensateOnToolErrors) {
                        throw compensatingToolMisconfiguration;
                    }
                    break;
                }
                if (!(toolExecutor instanceof DefaultToolExecutor)) {
                    compensatingToolMisconfiguration = illegalConfiguration(
                            "@CompensateFor(\"%s\") on method '%s.%s' references tool '%s' which is not a @Tool-annotated method."
                                    + " @CompensateFor only applies to @Tool-annotated methods: the compensating action"
                                    + " of another tool is set with"
                                    + " AiServiceTool.Builder.compensatingAction(ToolCompensatingAction)",
                            toolName, objectWithTools.getClass().getName(), method.getName(), toolName);
                    if (compensateOnToolErrors) {
                        throw compensatingToolMisconfiguration;
                    }
                    break;
                }
                Method toolMethod = ((DefaultToolExecutor) toolExecutor).originalMethod();
                Class<?>[] compensatingParams = method.getParameterTypes();
                boolean acceptsToolExecution =
                        compensatingParams.length == 1 && compensatingParams[0] == ToolExecution.class;
                if (!acceptsToolExecution && !Arrays.equals(toolMethod.getParameterTypes(), compensatingParams)) {
                    compensatingToolMisconfiguration = illegalConfiguration(
                            "@CompensateFor(\"%s\") on method '%s.%s' must have the same parameter types as tool '%s'"
                                    + " or a single %s parameter",
                            toolName,
                            objectWithTools.getClass().getName(),
                            method.getName(),
                            toolName,
                            ToolExecution.class.getSimpleName());
                    if (compensateOnToolErrors) {
                        throw compensatingToolMisconfiguration;
                    }
                    break;
                }
                if (acceptsToolExecution) {
                    method.setAccessible(true);
                    Method compensatingMethod = method;
                    compensatingActions.put(toolName, (toolExecution, ctx) -> CurrentInvocation.callWith(ctx, () -> {
                        try {
                            return toVoidFuture(
                                    compensatingMethod.invoke(objectWithTools, toolExecution),
                                    compensatingMethod.getGenericReturnType());
                        } catch (InvocationTargetException e) {
                            return CompletableFuture.failedFuture(e.getCause());
                        } catch (Exception e) {
                            return CompletableFuture.failedFuture(e);
                        }
                    }));
                } else {
                    DefaultToolExecutor executor = DefaultToolExecutor.builder()
                            .object(objectWithTools)
                            .originalMethod(toolMethod)
                            .methodToInvoke(method)
                            .propagateToolExecutionExceptions(true)
                            .build();
                    compensatingActions.put(
                            toolName,
                            (toolExecution, ctx) -> CurrentInvocation.callWith(
                                            ctx, () -> executor.executeAsync(toolExecution.request(), ctx))
                                    .handle((result, error) -> error == null
                                            ? CompletableFuture.<Void>completedFuture(null)
                                            : CompletableFuture.<Void>failedFuture(withoutExecutorWrapper(error)))
                                    .thenCompose(future -> future));
                }
            }
        }
        return compensatingActions;
    }

    /**
     * @since 1.4.0
     */
    public void executeToolsConcurrently() {
        this.executor = defaultExecutor();
    }

    /**
     * @since 1.4.0
     */
    public void executeToolsConcurrently(Executor executor) {
        this.executor = getOrDefault(executor, ToolService::defaultExecutor);
    }

    /**
     * Resolves the {@link Executor} that the asynchronous AI Service modes run tools on: the one set via
     * {@link #executeToolsConcurrently(Executor)} / {@link #executeToolsConcurrently()}, or the default
     * virtual-thread executor when none was set. Never {@code null}, so async tools are always offloaded and
     * never block the model-response thread. Pass a single-threaded executor to run them serially.
     *
     * @since 1.20.0
     */
    public Executor effectiveToolExecutor() {
        return getOrDefault(executor, ToolService::defaultExecutor);
    }

    private static Executor defaultExecutor() {
        return DefaultExecutorProvider.getDefaultExecutor();
    }

    public void maxToolCallingRoundTrips(int maxToolCallingRoundTrips) {
        this.maxToolCallingRoundTrips = maxToolCallingRoundTrips;
    }

    public int maxToolCallingRoundTrips() {
        return maxToolCallingRoundTrips;
    }

    /** @deprecated Use {@link #maxToolCallingRoundTrips(int)} instead. */
    @Deprecated(since = "1.15.0")
    public void maxSequentialToolsInvocations(int maxSequentialToolsInvocations) {
        this.maxToolCallingRoundTrips = maxSequentialToolsInvocations;
    }

    /** @deprecated Use {@link #maxToolCallingRoundTrips()} instead. */
    @Deprecated(since = "1.15.0")
    public int maxSequentialToolsInvocations() {
        return maxToolCallingRoundTrips;
    }

    /**
     * @since 1.11.0
     */
    public void beforeToolExecution(Consumer<BeforeToolExecution> beforeToolExecution) {
        this.beforeToolExecution = beforeToolExecution;
    }

    /**
     * @since 1.17.0
     */
    public Consumer<BeforeToolExecution> beforeToolExecution() {
        return beforeToolExecution;
    }

    /**
     * @since 1.11.0
     */
    public void afterToolExecution(Consumer<ToolExecution> afterToolExecution) {
        this.afterToolExecution = afterToolExecution;
    }

    /**
     * @since 1.17.0
     */
    public Consumer<ToolExecution> afterToolExecution() {
        return afterToolExecution;
    }

    public void onCompensableToolExecution(BiConsumer<ToolExecution, Consumer<ToolExecution>> onCompensableToolExecution) {
        onCompensableToolExecutionWithAction((onCompensableToolExecution == null)
                ? null
                : (execution, action) -> onCompensableToolExecution.accept(
                        execution, tool -> action.compensate(tool).join()));
    }

    /**
     * Registers a callback that receives each successful compensable execution and its undo action.
     * The callback can retain the action and await its future when the workflow rolls back.
     *
     * @since 1.26.0
     */
    @Internal
    public void onCompensableToolExecutionWithAction(
            @Nullable BiConsumer<ToolExecution, ToolCompensatingAction> callback) {
        if (compensatingToolMisconfiguration != null) {
            throw compensatingToolMisconfiguration;
        }
        this.onCompensableToolExecution = callback;
    }

    /**
     * Registers a callback for each completed rollback attempt, including a failed attempt.
     *
     * @since 1.26.0
     */
    @Internal
    public void onToolCompensated(Consumer<CompensatedToolExecution> callback) {
        this.onToolCompensated = callback;
    }

    public void onToolExecutionError(Consumer<InvocationContext> onToolExecutionError) {
        this.onToolExecutionError = onToolExecutionError;
    }

    /**
     * @since 1.4.0
     */
    public void argumentsErrorHandler(ToolArgumentsErrorHandler handler) {
        this.argumentsErrorHandler = handler;
    }

    /**
     * @since 1.4.0
     */
    public ToolArgumentsErrorHandler argumentsErrorHandler() {
        return getOrDefault(argumentsErrorHandler, DEFAULT_TOOL_ARGUMENTS_ERROR_HANDLER);
    }

    /**
     * Lets code that builds AI Services, such as a framework integration, tell whether the default
     * {@link ToolArgumentsErrorHandler} is used, for example to warn about it.
     *
     * @return {@code true} if a {@link ToolArgumentsErrorHandler} was configured explicitly,
     * {@code false} if the default one is used.
     * @since 1.21.0
     */
    public boolean hasExplicitArgumentsErrorHandler() {
        return argumentsErrorHandler != null;
    }

    /**
     * @since 1.4.0
     */
    public void executionErrorHandler(ToolExecutionErrorHandler handler) {
        this.executionErrorHandler = handler;
    }

    /**
     * @since 1.4.0
     */
    public ToolExecutionErrorHandler executionErrorHandler() {
        return getOrDefault(executionErrorHandler, DEFAULT_TOOL_EXECUTION_ERROR_HANDLER);
    }

    /**
     * Lets code that builds AI Services, such as a framework integration, tell whether the default
     * {@link ToolExecutionErrorHandler} is used, for example to warn about it.
     *
     * @return {@code true} if a {@link ToolExecutionErrorHandler} was configured explicitly,
     * {@code false} if the default one is used.
     * @since 1.21.0
     */
    public boolean hasExplicitExecutionErrorHandler() {
        return executionErrorHandler != null;
    }

    /**
     * The {@link ToolArgumentsErrorHandler} for the asynchronous AI Service modes ({@code CompletableFuture},
     * reactive {@code Flow.Publisher}): a user-configured handler if present, otherwise the async default,
     * which sends the parsing error to the LLM so it can retry with corrected arguments.
     *
     * @since 1.20.0
     */
    public ToolArgumentsErrorHandler asyncArgumentsErrorHandler() {
        return getOrDefault(argumentsErrorHandler, DEFAULT_ASYNC_TOOL_ARGUMENTS_ERROR_HANDLER);
    }

    /**
     * The {@link ToolExecutionErrorHandler} for the asynchronous AI Service modes ({@code CompletableFuture},
     * reactive {@code Flow.Publisher}): a user-configured handler if present, otherwise the async default,
     * which fails the AI Service invocation (rather than hiding the error from the developer by sending it to
     * the LLM).
     *
     * @since 1.20.0
     */
    public ToolExecutionErrorHandler asyncExecutionErrorHandler() {
        return getOrDefault(executionErrorHandler, DEFAULT_ASYNC_TOOL_EXECUTION_ERROR_HANDLER);
    }

    /**
     * @since 1.12.0
     */
    public void toolSearchStrategy(ToolSearchStrategy toolSearchStrategy) {
        this.toolSearchService = new ToolSearchService(toolSearchStrategy);
    }

    /**
     * Uses the search service that owns the search executors so policy checks recognize
     * their calls even when a reprompt reuses tools from a previous run.
     *
     * @since 1.26.0
     */
    @Internal
    public void toolSearchService(ToolSearchService toolSearchService) {
        this.toolSearchService = toolSearchService;
    }

    public ToolServiceContext createContext(
            InvocationContext invocationContext, UserMessage userMessage, List<ChatMessage> messages) {
        return CurrentInvocation.callWith(invocationContext, () -> {
            ToolServiceContext context =
                    createContextFromStaticToolsAndProviders(invocationContext, userMessage, messages);
            return prepareInitialTools(context, messages, invocationContext);
        });
    }

    /**
     * Binds the tools resolved for this invocation and prepares the first set of effective tools.
     * Approval support comes from the service configuration. Resolved tools cannot enable it.
     *
     * @since 1.26.0
     */
    @Internal
    public ToolServiceContext createContextForLoop(
            List<AiServiceTool> resolvedTools,
            List<ToolProvider> dynamicProviders,
            List<ChatMessage> messages,
            InvocationContext invocationContext) {
        var hasNoTools = resolvedTools.isEmpty() && dynamicProviders.isEmpty() && (toolSearchService == null);
        var context = hasNoTools
                ? ToolServiceContext.Empty.INSTANCE
                : bindResolvedTools(resolvedTools, dynamicProviders);
        return prepareInitialTools(context, messages, invocationContext);
    }

    private ToolServiceContext bindResolvedTools(List<AiServiceTool> resolvedTools, List<ToolProvider> dynamicProviders) {
        var specifications = new ArrayList<ToolSpecification>();
        var executors = new HashMap<String, ToolExecutor>();
        var behaviors = new HashMap<String, ReturnBehavior>();
        addTools(resolvedTools, executors, specifications, behaviors);
        var keys = new HashMap<String, ToolKey>();
        var tools = new HashMap<String, AiServiceTool>();
        for (var tool : resolvedTools) {
            bindTool(toolGuardrailService, tool, keys);
            tools.put(tool.name(), tool);
        }
        return ToolServiceContext.builder()
                .effectiveTools(specifications)
                .availableTools(specifications)
                .toolExecutors(executors)
                .returnBehaviors(behaviors)
                .toolGuardrailKeys(keys)
                .toolGuardrailService(toolGuardrailService)
                .dynamicToolProviders(dynamicProviders)
                .tools(tools)
                .build();
    }

    private ToolServiceContext prepareInitialTools(
            ToolServiceContext context, List<ChatMessage> messages, InvocationContext invocationContext) {
        if (toolSearchService != null) {
            context = toolSearchService.adjust(context, messages, invocationContext);
        }
        context = refreshDynamicProviders(context, messages, invocationContext);
        ensureToolApprovalIsPossible(context);
        return context;
    }

    /**
     * Creates the context of an AI service invocation, carrying the invocation's {@link GuardrailRequestParams}, which
     * the tool guardrails receive in their requests. A context without tools (so, without tool guardrails) is
     * returned as is.
     *
     * @since 1.25.0
     */
    public ToolServiceContext createContext(
            InvocationContext invocationContext,
            UserMessage userMessage,
            List<ChatMessage> messages,
            GuardrailRequestParams guardrailRequestParams) {
        var context = createContext(invocationContext, userMessage, messages);
        return (context instanceof ToolServiceContext.Empty)
                ? context
                : context.toBuilder()
                        .guardrailRequestParams(guardrailRequestParams)
                        .build();
    }

    private ToolServiceContext createContextFromStaticToolsAndProviders(
            InvocationContext invocationContext, UserMessage userMessage, List<ChatMessage> messages) {
        if (this.toolProviders.isEmpty()) {
            // with a tool search strategy, the context gets the tool search tool, which is bound on demand
            if (this.toolSpecifications.isEmpty() && (this.toolSearchService == null)) {
                return ToolServiceContext.Empty.INSTANCE;
            }

            return ToolServiceContext.builder()
                    .effectiveTools(this.toolSpecifications)
                    .availableTools(this.toolSpecifications)
                    .toolExecutors(this.toolExecutors)
                    .returnBehaviors(this.returnBehaviors)
                    .toolGuardrailKeys(this.toolGuardrailKeys)
                    .toolGuardrailService(this.toolGuardrailService)
                    .tools(this.guardedTools)
                    .build();
        }

        List<ToolSpecification> toolSpecifications = new ArrayList<>(this.toolSpecifications);
        Map<String, AiServiceTool> tools = new HashMap<>(this.guardedTools);
        Map<String, ToolExecutor> toolExecutors = new HashMap<>(this.toolExecutors);
        Map<String, ReturnBehavior> returnBehaviors = new HashMap<>(this.returnBehaviors);
        Map<String, ToolKey> toolGuardrailKeys = new HashMap<>(this.toolGuardrailKeys);
        List<ToolProvider> dynamicToolProviders = new ArrayList<>();

        ToolProviderRequest toolProviderRequest = ToolProviderRequest.builder()
                .invocationContext(invocationContext)
                .userMessage(userMessage)
                .messages(messages)
                .build();
        toolProviders.forEach(toolProvider -> {
            if (toolProvider.isDynamic()) {
                dynamicToolProviders.add(toolProvider);
                return;
            }
            ToolProviderResult toolProviderResult = toolProvider.provideTools(toolProviderRequest);
            if (toolProviderResult != null) {
                addTools(toolProviderResult.aiServiceTools(), toolExecutors, toolSpecifications, returnBehaviors);
                toolProviderResult.aiServiceTools().forEach(tool -> {
                    bindTool(this.toolGuardrailService, tool, toolGuardrailKeys);
                    tools.put(tool.name(), tool);
                });
            }
        });

        return ToolServiceContext.builder()
                .effectiveTools(toolSpecifications)
                .availableTools(toolSpecifications)
                .toolExecutors(toolExecutors)
                .returnBehaviors(returnBehaviors)
                .toolGuardrailKeys(toolGuardrailKeys)
                .toolGuardrailService(this.toolGuardrailService)
                .dynamicToolProviders(dynamicToolProviders)
                .tools(tools)
                .build();
    }

    private static void addTools(
            List<AiServiceTool> tools,
            Map<String, ToolExecutor> toolExecutors,
            List<ToolSpecification> toolSpecifications,
            Map<String, ReturnBehavior> returnBehaviors) {
        for (AiServiceTool tool : tools) {
            if (toolExecutors.putIfAbsent(tool.name(), tool.toolExecutor()) != null) {
                throw new IllegalConfigurationException("Duplicated definition for tool: " + tool.name());
            }
            toolSpecifications.add(tool.toolSpecification());
            returnBehaviors.put(tool.name(), tool.returnBehavior());
        }
    }

    /**
     * Runs the tools the LLM called and calls the LLM again with their results, until the LLM gives a final response.
     * <p>
     * With tool approval on (a tool call policy or a tool that requires approval), the loop can also end with a
     * suspension: then {@link ToolServiceResult#toolApprovalRequest()} is not {@code null}, no call of the last LLM
     * response ran, and the caller must deliver the suspension to the application instead of a final response. A
     * framework with its own invocation code must check it.
     */
    public ToolServiceResult executeInferenceAndToolsLoop(
            AiServiceContext context,
            Object memoryId,
            ChatResponse chatResponse,
            ChatRequestParameters parameters,
            List<ChatMessage> messages,
            ChatMemory chatMemory,
            InvocationContext invocationContext,
            ToolServiceContext toolServiceContext,
            boolean isReturnTypeResult) {
        return executeInferenceAndToolsLoop(
                context,
                memoryId,
                chatResponse,
                parameters,
                messages,
                chatMemory,
                invocationContext,
                toolServiceContext,
                context.chatModel::chat);
    }

    /**
     * Like {@link #executeInferenceAndToolsLoop(AiServiceContext, Object, ChatResponse, ChatRequestParameters, List,
     * ChatMemory, InvocationContext, ToolServiceContext, boolean)}, calling the LLM with {@code chatModelInvoker}. It can
     * also end with a suspension: check {@link ToolServiceResult#toolApprovalRequest()}.
     */
    public ToolServiceResult executeInferenceAndToolsLoop(
            AiServiceContext context,
            Object memoryId,
            ChatResponse chatResponse,
            ChatRequestParameters parameters,
            List<ChatMessage> messages,
            ChatMemory chatMemory,
            InvocationContext invocationContext,
            ToolServiceContext toolServiceContext,
            Function<ChatRequest, ChatResponse> chatModelInvoker) {
        return toolsLoop(
                context,
                memoryId,
                chatResponse,
                parameters,
                messages,
                chatMemory,
                invocationContext,
                toolServiceContext,
                chatModelInvoker,
                null);
    }

    /**
     * Resumes a suspended invocation: runs the suspended round as it was decided and approved, without its input guardrails
     * (they ran when the round was suspended), then continues the tool loop as
     * {@link #executeInferenceAndToolsLoop(AiServiceContext, Object, ChatResponse, ChatRequestParameters, List,
     * ChatMemory, InvocationContext, ToolServiceContext, Function)} does, until a final answer, or another suspension. The
     * suspended LLM response is already in the history; the response that held it is reported as the first intermediate
     * response, without metadata.
     *
     * @param suspendedAiMessage the suspended LLM response, as it is in the history
     * @param response        the decisions for the calls of the suspended LLM response that required approval
     * @since 1.25.0
     */
    public ToolServiceResult resumeInferenceAndToolsLoop(
            AiServiceContext context,
            Object memoryId,
            AiMessage suspendedAiMessage,
            ToolApprovalResponse response,
            ChatRequestParameters parameters,
            List<ChatMessage> messages,
            ChatMemory chatMemory,
            InvocationContext invocationContext,
            ToolServiceContext toolServiceContext,
            Function<ChatRequest, ChatResponse> chatModelInvoker) {
        ToolExecutionRound round = startRound(toolServiceContext, invocationContext, context.eventListenerRegistrar);
        applyApprovals(
                round,
                suspendedAiMessage.toolExecutionRequests(),
                response,
                invocationContext,
                context.eventListenerRegistrar);
        return toolsLoop(
                context,
                memoryId,
                ChatResponse.builder().aiMessage(suspendedAiMessage).build(),
                parameters,
                messages,
                chatMemory,
                invocationContext,
                toolServiceContext,
                chatModelInvoker,
                round);
    }

    private ToolServiceResult toolsLoop(
            AiServiceContext context,
            Object memoryId,
            ChatResponse chatResponse,
            ChatRequestParameters parameters,
            List<ChatMessage> messages,
            ChatMemory chatMemory,
            InvocationContext invocationContext,
            ToolServiceContext toolServiceContext,
            Function<ChatRequest, ChatResponse> chatModelInvoker,
            ToolExecutionRound resumedRound) {
        ToolExecutionRound roundToResume = resumedRound;
        TokenUsage aggregateTokenUsage = chatResponse.metadata().tokenUsage();
        List<ToolExecution> toolExecutions = new ArrayList<>();
        List<ChatResponse> intermediateResponses = new ArrayList<>();
        List<CompensableToolExecution> compensableExecutions = compensateOnToolErrors ? new ArrayList<>() : null;

        int roundTripsLeft = maxToolCallingRoundTrips;
        ChatRequest lastChatRequest = null;
        while (true) {

            AiMessage aiMessage = chatResponse.aiMessage();

            // a response that requests tools consumes one round, whatever the number of its calls; a final answer
            // consumes none
            if (aiMessage.hasToolExecutionRequests() && (roundTripsLeft-- == 0)) {
                throw runtime(
                        "Something is wrong, exceeded %s tool calling round trips (maxToolCallingRoundTrips)",
                        maxToolCallingRoundTrips);
            }

            if (roundToResume == null) {
                ResponseTruncatedException truncatedToolCalls = truncatedToolCallsError(chatResponse, false);
                if (truncatedToolCalls != null) {
                    throw truncatedToolCalls;
                }
            }

            // with a tool call policy, the calls are decided before the LLM response is stored, so that a suspended LLM
            // response is stored with its mark
            // a resumed round was decided, and its LLM response is already in the history; the suspended invocation
            // reported that response, so the resume does not report it again
            boolean resuming = roundToResume != null;
            ToolExecutionRound decidedRound = roundToResume;
            Optional<ToolCallPolicy> policy = ((roundToResume == null) && aiMessage.hasToolExecutionRequests())
                    ? toolCallPolicy(toolServiceContext)
                    : Optional.empty();
            if (policy.isPresent()) {
                decidedRound = startRound(toolServiceContext, invocationContext, context.eventListenerRegistrar);
                List<ToolCallWithStatus> decidedCalls;
                try {
                    decidedCalls = decideRound(
                            decidedRound,
                            policy.get(),
                            aiMessage,
                            (chatMemory != null) ? chatMemory.messages() : messages,
                            toolServiceContext,
                            invocationContext,
                            context.eventListenerRegistrar);
                } catch (VirtualMachineError e) {
                    throw e;
                } catch (RuntimeException | Error e) {
                    // the undecided LLM response is not stored: its calls would have no results
                    decidedRound.failBeforeRethrow(List.of(), e, compensableExecutions, chatMemory, messages);
                    throw e;
                }
                Optional<ToolApprovalRequest> suspension = toolApprovalRequest(decidedCalls, toolServiceContext);
                if (suspension.isPresent()) {
                    messages = addToHistory(ToolApprovalMarker.mark(aiMessage, suspension.get()), chatMemory, messages);
                    return suspendedToolServiceResult(
                            chatResponse,
                            intermediateResponses,
                            toolExecutions,
                            aggregateTokenUsage,
                            suspension.get(),
                            chatMemory == null ? messages : List.of(),
                            lastChatRequest,
                            toolServiceContext);
                }
            }

            if (roundToResume == null) {
                messages = addToHistory(aiMessage, chatMemory, messages);
            }
            roundToResume = null;

            if (!aiMessage.hasToolExecutionRequests()) {
                break;
            }

            if (!resuming) {
                intermediateResponses.add(chatResponse);
            }

            ToolExecutionRound.Outcome round = executeTools(
                    aiMessage,
                    toolServiceContext,
                    compensableExecutions,
                    chatMemory,
                    messages,
                    invocationContext,
                    context.eventListenerRegistrar,
                    decidedRound);

            List<ToolExecutionRoundCall> calls = ToolExecutionRound.callsOf(round);
            int executionsBeforeRound = toolExecutions.size();
            ToolResultsOutcome outcome =
                    processToolResults(context, calls, toolExecutions, invocationContext, toolServiceContext);

            List<ToolExecutionResultMessage> resultMessages = outcome.resultMessages();

            rollBackIfNeeded(
                    calls,
                    resultMessages,
                    compensableExecutions,
                    outcome.anyToolErrored(),
                    chatMemory,
                    messages,
                    invocationContext,
                    context.eventListenerRegistrar,
                    null);

            List<ChatMessage> nextMessages = persistToolResultsAndResolveMessagesSync(
                    context, chatMemory, messages, resultMessages, invocationContext);

            if (shouldReturnImmediately(outcome.anyToolErrored(), outcome.returnBehaviors())) {
                if (resuming) {
                    // the suspended LLM response, rebuilt from the history, is the response the tools returned for
                    intermediateResponses.add(chatResponse);
                }
                return immediateToolServiceResult(
                        intermediateResponses,
                        toolExecutions,
                        toolExecutions.subList(executionsBeforeRound, toolExecutions.size()),
                        aggregateTokenUsage,
                        lastChatRequest,
                        toolServiceContext);
            }

            NextChatRequest next = prepareNextChatRequest(
                    context,
                    memoryId,
                    nextMessages,
                    invocationContext,
                    toolServiceContext,
                    resultsOf(round),
                    parameters);
            messages = next.messages();
            toolServiceContext = next.toolServiceContext();
            parameters = next.parameters();

            lastChatRequest = next.chatRequest();
            chatResponse = CurrentInvocation.callWith(
                    invocationContext, () -> chatModelInvoker.apply(next.chatRequest()));
            fireResponseReceivedEvent(
                    next.chatRequest(), chatResponse, invocationContext, context.eventListenerRegistrar);
            aggregateTokenUsage =
                    TokenUsage.sum(aggregateTokenUsage, chatResponse.metadata().tokenUsage());
        }

        return finalToolServiceResult(
                chatResponse,
                intermediateResponses,
                toolExecutions,
                aggregateTokenUsage,
                chatMemory == null ? messages : List.of(),
                lastChatRequest,
                toolServiceContext);
    }

    /**
     * Non-blocking counterpart of
     * {@link #executeInferenceAndToolsLoop(AiServiceContext, Object, ChatResponse, ChatRequestParameters, List, ChatMemory, InvocationContext, ToolServiceContext, boolean)}.
     * <p>
     * Re-invokes the model via {@link dev.langchain4j.model.chat.ChatModel#chatAsync(ChatRequest)} and composes
     * tool executions without blocking: no thread waits while a model response is in flight.
     * When tools are configured to execute concurrently, their results are composed (not joined) as well.
     * When no tool executor is configured, tools run on the thread that delivered the model response.
     * <p>
     * The {@code cancellation} future lets the caller stop the loop: once it is cancelled, no further model
     * call or tool execution is initiated, and any in-flight model call is cancelled. A tool execution that
     * has <b>already started</b> is <b>not</b> interrupted — it runs to completion and its result is simply
     * discarded (Java cannot safely interrupt arbitrary tool code; this is a deliberate best-effort contract).
     *
     * @since 1.20.0
     */
    public CompletableFuture<ToolServiceResult> executeInferenceAndToolsLoopAsync(
            AiServiceContext context,
            Object memoryId,
            ChatResponse chatResponse,
            ChatRequestParameters parameters,
            List<ChatMessage> messages,
            ChatMemory chatMemory,
            InvocationContext invocationContext,
            ToolServiceContext toolServiceContext,
            CompletableFuture<?> cancellation) {
        return executeInferenceAndToolsLoopAsync(
                context,
                memoryId,
                chatResponse,
                parameters,
                messages,
                chatMemory,
                invocationContext,
                toolServiceContext,
                cancellation,
                context.chatModel::chatAsync);
    }

    /**
     * As {@link #executeInferenceAndToolsLoopAsync(AiServiceContext, Object, ChatResponse, ChatRequestParameters,
     * List, ChatMemory, InvocationContext, ToolServiceContext, CompletableFuture)}, but with a caller-supplied
     * asynchronous model invoker. Lets a streaming-only AI Service drive the same loop by bridging its
     * {@code StreamingChatModel} to a {@code CompletableFuture<ChatResponse>}, instead of requiring a
     * {@code ChatModel}.
     *
     * @since 1.20.0
     */
    public CompletableFuture<ToolServiceResult> executeInferenceAndToolsLoopAsync(
            AiServiceContext context,
            Object memoryId,
            ChatResponse chatResponse,
            ChatRequestParameters parameters,
            List<ChatMessage> messages,
            ChatMemory chatMemory,
            InvocationContext invocationContext,
            ToolServiceContext toolServiceContext,
            CompletableFuture<?> cancellation,
            Function<ChatRequest, CompletableFuture<ChatResponse>> chatModelInvoker) {
        return failOnThrow(() -> {
            AsyncToolLoop loop =
                    new AsyncToolLoop(context, memoryId, chatMemory, invocationContext, cancellation, chatModelInvoker);
            return loop.withCancellationCompensation(loop.run(
                    chatResponse,
                    parameters,
                    messages,
                    toolServiceContext,
                    chatResponse.metadata().tokenUsage(),
                    maxToolCallingRoundTrips,
                    null));
        });
    }

    /**
     * Non-blocking counterpart of {@link #resumeInferenceAndToolsLoop(AiServiceContext, Object, AiMessage,
     * ToolApprovalResponse, ChatRequestParameters, List, ChatMemory, InvocationContext, ToolServiceContext,
     * Function)}.
     *
     * @since 1.25.0
     */
    public CompletableFuture<ToolServiceResult> resumeInferenceAndToolsLoopAsync(
            AiServiceContext context,
            Object memoryId,
            AiMessage suspendedAiMessage,
            ToolApprovalResponse response,
            ChatRequestParameters parameters,
            List<ChatMessage> messages,
            ChatMemory chatMemory,
            InvocationContext invocationContext,
            ToolServiceContext toolServiceContext,
            CompletableFuture<?> cancellation) {
        return failOnThrow(() -> {
            AsyncToolLoop loop = new AsyncToolLoop(
                    context, memoryId, chatMemory, invocationContext, cancellation, context.chatModel::chatAsync);
            ToolExecutionRound round =
                    startRound(toolServiceContext, invocationContext, context.eventListenerRegistrar, cancellation);
            applyApprovals(
                    round,
                    suspendedAiMessage.toolExecutionRequests(),
                    response,
                    invocationContext,
                    context.eventListenerRegistrar);
            return loop.withCancellationCompensation(loop.run(
                    ChatResponse.builder().aiMessage(suspendedAiMessage).build(),
                    parameters,
                    messages,
                    toolServiceContext,
                    null,
                    maxToolCallingRoundTrips,
                    round));
        });
    }

    /**
     * Non-blocking counterpart of {@link #decideRound(ToolExecutionRound, ToolCallPolicy, AiMessage, List,
     * ToolServiceContext, InvocationContext, AiServiceListenerRegistrar)}: the input guardrails of the calls run at the
     * same time, then the policy decides with {@link ToolCallPolicy#decideAsync(ToolCallPolicyRequest)}, then the
     * tool call approver, if any, with {@link ToolCallApprover#decideAsync(ToolCallApproverRequest)}. Nothing is
     * thrown: every failure fails the returned future, with the failure of the first call that failed, in the order of
     * the LLM, when the input guardrails of several calls failed. Cancelling the returned future cancels the input
     * guardrails, the policy and the approver that still run.
     *
     * @since 1.25.0
     */
    public CompletableFuture<List<ToolCallWithStatus>> decideRoundAsync(
            ToolExecutionRound round,
            ToolCallPolicy policy,
            AiMessage aiMessage,
            List<ChatMessage> messages,
            ToolServiceContext toolServiceContext,
            InvocationContext invocationContext,
            AiServiceListenerRegistrar listenerRegistrar) {
        return failOnThrow(() -> {
            CompletableFuture<List<ToolCallWithStatus>> decided = new CompletableFuture<>();
            List<ToolExecutionRequest> calls = aiMessage.toolExecutionRequests();
            Executor toolExecutor = CapturedContextSupport.restoringIn(effectiveToolExecutor(), invocationContext);
            List<CompletableFuture<GuardedToolInput>> inputFutures = IntStream.range(0, calls.size())
                    .mapToObj(i -> round.guardInputAsync(
                            i,
                            calls.get(i),
                            argumentsError -> handleToolError(
                                    argumentsError,
                                    calls.get(i),
                                    invocationContext,
                                    asyncArgumentsErrorHandler(),
                                    asyncExecutionErrorHandler()),
                            toolExecutor))
                    .toList();
            inputFutures.forEach(input -> propagateCancellation(decided, input));
            CompletableFuture.allOf(inputFutures.toArray(CompletableFuture[]::new))
                    .handle((ignored, ignoredError) -> ignored)
                    .thenCompose(ignored -> {
                        if (decided.isDone()) {
                            return CompletableFuture.<List<ToolCallWithStatus>>failedFuture(new CancellationException());
                        }
                        for (CompletableFuture<GuardedToolInput> input : inputFutures) {
                            if (input.isCompletedExceptionally()) {
                                return CompletableFuture.<List<ToolCallWithStatus>>failedFuture(extractError(input));
                            }
                        }
                        List<GuardedToolInput> inputs =
                                inputFutures.stream().map(CompletableFuture::join).toList();
                        CompletableFuture<List<ToolCallWithStatus>> decidedCalls = decider(
                                        policy, toolServiceContext, invocationContext, listenerRegistrar)
                                .decideAsync(aiMessage, messages, inputs, (position, call) -> round.decide(
                                        position, calls.get(position), roundCall(call, inputs.get(position).failure())));
                        propagateCancellation(decided, decidedCalls);
                        return decidedCalls;
                    })
                    .whenComplete((decidedCalls, error) -> {
                        if (error != null) {
                            decided.completeExceptionally(error);
                        } else {
                            decided.complete(decidedCalls);
                        }
                    });
            return decided;
        });
    }

    /**
     * Drives the non-blocking tool-calling loop for the {@code CompletableFuture} and reactive AI Service modes.
     * <p>
     * The invariants that never change across tool-calling rounds (the model invoker, memory, context, cancellation)
     * and the accumulators shared across rounds (tool executions, intermediate responses, compensable executions) are
     * held as fields, so each step takes only the per-round state as arguments. This keeps the loop a linear sequence
     * of composed steps ({@link #run} -> {@link #afterToolsExecuted} -> {@link #callModelAndContinue} -> {@link #run})
     * instead of a single deeply nested lambda.
     */
    private final class AsyncToolLoop {

        private final AiServiceContext context;
        private final Object memoryId;
        private final ChatMemory chatMemory;
        private final InvocationContext invocationContext;
        private final CompletableFuture<?> cancellation;
        private final Function<ChatRequest, CompletableFuture<ChatResponse>> chatModelInvoker;

        private final List<ToolExecution> toolExecutions = new ArrayList<>();
        private final List<ChatResponse> intermediateResponses = new ArrayList<>();
        private final List<CompensableToolExecution> compensableExecutions = newCompensableExecutionsAccumulator();

        private final AtomicReference<CompletableFuture<ChatResponse>> inFlightModelCall = new AtomicReference<>();
        private volatile ChatRequest lastChatRequest;
        // the suspended response a resume starts with, rebuilt from the history: reported only when its tools end the loop
        private volatile ChatResponse resumedResponse;
        // the requests of a round cancelled before its results were saved to the chat memory
        private volatile List<ToolExecutionRequest> unsavedRoundRequests;

        AsyncToolLoop(
                AiServiceContext context,
                Object memoryId,
                ChatMemory chatMemory,
                InvocationContext invocationContext,
                CompletableFuture<?> cancellation,
                Function<ChatRequest, CompletableFuture<ChatResponse>> chatModelInvoker) {
            this.context = context;
            this.memoryId = memoryId;
            this.chatMemory = chatMemory;
            this.invocationContext = invocationContext;
            this.cancellation = cancellation;
            this.chatModelInvoker = chatModelInvoker;
            if (cancellation != null) {
                cancellation.whenComplete((ignored, error) -> {
                    if (cancellation.isCancelled()) {
                        CompletableFuture<ChatResponse> current = inFlightModelCall.get();
                        if (current != null) {
                            current.cancel(true);
                        }
                    }
                });
            }
        }

        /**
         * Runs one round: adds the model's message to memory, and either finishes (no tool calls) or executes the
         * requested tools and hands off to {@link #afterToolsExecuted}. Recurses for the next round.
         */
        CompletableFuture<ToolServiceResult> run(
                ChatResponse chatResponse,
                ChatRequestParameters parameters,
                List<ChatMessage> messages,
                ToolServiceContext toolServiceContext,
                TokenUsage aggregateTokenUsage,
                int roundTripsLeft,
                ToolExecutionRound resumedRound) {

            if (isCancelled(cancellation)) {
                return CompletableFuture.failedFuture(new CancellationException());
            }

            AiMessage aiMessage = chatResponse.aiMessage();

            // a response that requests tools consumes one round, whatever the number of its calls; a final answer
            // consumes none
            if (aiMessage.hasToolExecutionRequests() && (roundTripsLeft == 0)) {
                return CompletableFuture.failedFuture(runtime(
                        "Something is wrong, exceeded %s tool calling round trips (maxToolCallingRoundTrips)",
                        maxToolCallingRoundTrips));
            }

            if (resumedRound != null) {
                // the suspended LLM response is already in the history, and its calls were decided; the suspended
                // invocation reported that response, so the resume does not report it again
                resumedResponse = chatResponse;
                return executeCalls(
                        chatResponse,
                        resumedRound,
                        parameters,
                        toolServiceContext,
                        aggregateTokenUsage,
                        roundTripsLeft,
                        messages);
            }

            ResponseTruncatedException truncatedToolCalls = truncatedToolCallsError(chatResponse, false);
            if (truncatedToolCalls != null) {
                return CompletableFuture.failedFuture(truncatedToolCalls);
            }

            Optional<ToolCallPolicy> policy = aiMessage.hasToolExecutionRequests()
                    ? toolCallPolicy(toolServiceContext)
                    : Optional.empty();
            if (policy.isPresent()) {
                // the calls are decided before the LLM response is stored, so that a suspended LLM response is stored
                // with its mark
                ToolExecutionRound round =
                        startRound(toolServiceContext, invocationContext, context.eventListenerRegistrar, cancellation);
                CompletableFuture<List<ToolCallWithStatus>> decision = decideRoundAsync(
                        round,
                        policy.get(),
                        aiMessage,
                        messages,
                        toolServiceContext,
                        invocationContext,
                        context.eventListenerRegistrar);
                propagateCancellation(cancellation, decision);
                return decision
                        .exceptionallyCompose(error -> isCancelled(cancellation)
                                ? CompletableFuture.failedFuture(new CancellationException())
                                : failUndecidedRound(round, aiMessage, messages, unwrapCompletionException(error)))
                        .thenCompose(decidedCalls -> {
                            if (isCancelled(cancellation)) {
                                // nobody gets a request any more: nothing may wait for approval
                                return CompletableFuture.failedFuture(new CancellationException());
                            }
                            Optional<ToolApprovalRequest> suspension = toolApprovalRequest(decidedCalls, toolServiceContext);
                            AiMessage stored =
                                    suspension.map(suspended -> ToolApprovalMarker.mark(aiMessage, suspended)).orElse(aiMessage);
                            return addToHistoryAsync(stored, messages).thenCompose(accumulator -> {
                                if (suspension.isPresent() && isCancelled(cancellation) && chatMemory != null) {
                                    // cancelled while the suspension was stored: nobody gets its request, so the calls
                                    // get a result that says so, and nothing waits for approval
                                    return ToolApprovalMarker.storeMissingResultsAsync(chatMemory, stored)
                                            .handle((ignored, storeError) -> {
                                                if (storeError != null) {
                                                    log.warn(
                                                            "Failed to store the results of the calls of a cancelled"
                                                                    + " invocation",
                                                            unwrapCompletionException(storeError));
                                                }
                                                return null;
                                            })
                                            .thenCompose(ignored ->
                                                    CompletableFuture.failedFuture(new CancellationException()));
                                }
                                return suspension.isPresent()
                                    ? CompletableFuture.completedFuture(suspendedToolServiceResult(
                                            chatResponse,
                                            intermediateResponses,
                                            toolExecutions,
                                            aggregateTokenUsage,
                                            suspension.get(),
                                            chatMemory == null ? accumulator : List.of(),
                                            lastChatRequest,
                                            toolServiceContext))
                                    : executeCalls(
                                            chatResponse,
                                            round,
                                            parameters,
                                            toolServiceContext,
                                            aggregateTokenUsage,
                                            roundTripsLeft,
                                            accumulator);
                            });
                        });
            }

            final List<ChatMessage> accumulator;
            final CompletionStage<Void> aiMessageAdded;
            if (chatMemory != null) {
                aiMessageAdded = chatMemory.addAsync(List.of(aiMessage));
                accumulator = messages;
            } else {
                List<ChatMessage> updated = new ArrayList<>(messages);
                updated.add(aiMessage);
                accumulator = updated;
                aiMessageAdded = CompletableFuture.completedFuture(null);
            }

            return aiMessageAdded
                    .thenCompose(ignored -> {
                        if (!aiMessage.hasToolExecutionRequests()) {
                            return CompletableFuture.completedFuture(finalToolServiceResult(
                                    chatResponse,
                                    intermediateResponses,
                                    toolExecutions,
                                    aggregateTokenUsage,
                                    chatMemory == null ? accumulator : List.of(),
                                    lastChatRequest,
                                    toolServiceContext));
                        }

                        return executeCalls(
                                chatResponse,
                                null,
                                parameters,
                                toolServiceContext,
                                aggregateTokenUsage,
                                roundTripsLeft,
                                accumulator);
                    })
                    .toCompletableFuture();
        }

        /**
         * Executes the calls of an LLM response that is in the history, then continues the loop.
         *
         * @param decidedRound the round whose calls a tool call policy decided, or {@code null} without a policy
         */
        private CompletableFuture<ToolServiceResult> executeCalls(
                ChatResponse chatResponse,
                ToolExecutionRound decidedRound,
                ChatRequestParameters parameters,
                ToolServiceContext toolServiceContext,
                TokenUsage aggregateTokenUsage,
                int roundTripsLeft,
                List<ChatMessage> accumulator) {
            if (chatResponse != resumedResponse) {
                intermediateResponses.add(chatResponse);
            }

            List<ToolExecutionRequest> calls = chatResponse.aiMessage().toolExecutionRequests();
            ToolExecutionRound round = startTools(calls, toolServiceContext, decidedRound);
            return round.completeAsync(calls)
                    .thenCompose(outcome -> afterToolsExecuted(
                            parameters, toolServiceContext, aggregateTokenUsage, roundTripsLeft, accumulator, outcome));
        }

        private CompletableFuture<List<ChatMessage>> addToHistoryAsync(AiMessage aiMessage, List<ChatMessage> messages) {
            if (chatMemory != null) {
                return chatMemory.addAsync(List.of(aiMessage)).thenApply(ignored -> messages);
            }
            List<ChatMessage> updated = new ArrayList<>(messages);
            updated.add(aiMessage);
            return CompletableFuture.completedFuture(updated);
        }

        /**
         * Fails a round whose calls could not be decided (a fatal input guardrail failure, a failure of the policy):
         * the LLM response is not stored, since its calls would have no results, the call that failed is reported, and
         * the compensable tools of the earlier rounds are rolled back. No call of the round ran.
         */
        private CompletableFuture<List<ToolCallWithStatus>> failUndecidedRound(
                ToolExecutionRound round, AiMessage aiMessage, List<ChatMessage> messages, Throwable error) {
            return CompletableFuture.completedFuture(messages)
                    .thenApply(accumulator -> {
                        fireEventsOfFailedRound(invocationContext, round, context.eventListenerRegistrar);
                        return accumulator;
                    })
                    .thenCompose(accumulator -> rollBackIfNeededAsync(
                                    List.of(),
                                    List.of(),
                                    compensableExecutions,
                                    true,
                                    chatMemory,
                                    accumulator,
                                    invocationContext,
                                    context.eventListenerRegistrar,
                                    null,
                                    false,
                                    error)
                            .handle((ignored, compensationError) -> {
                                if (compensationError != null) {
                                    error.addSuppressed(unwrapCompletionException(compensationError));
                                }
                                return null;
                            }))
                    .thenCompose(ignored -> CompletableFuture.failedFuture(error));
        }

        /**
         * Starts every tool of a round on the {@linkplain #effectiveToolExecutor() effective executor}, so the
         * model-delivery thread is never blocked. A canceled invocation starts no tool any more.
         */
        private ToolExecutionRound startTools(
                List<ToolExecutionRequest> calls,
                ToolServiceContext toolServiceContext,
                ToolExecutionRound decidedRound) {
            ToolExecutionRound round = (decidedRound != null)
                    ? decidedRound
                    : startRound(toolServiceContext, invocationContext, context.eventListenerRegistrar, cancellation);
            Executor toolExecutor = CapturedContextSupport.restoringIn(effectiveToolExecutor(), invocationContext);
            for (int i = 0; i < calls.size(); i++) {
                round.startTool(i, calls.get(i), null, null, toolExecutor);
            }
            return round;
        }

        /**
         * After the round's tools have executed: records their results, compensates if a tool errored, persists the
         * results, and then either returns immediately (per {@link ReturnBehavior}) or continues via
         * {@link #callModelAndContinue}. When a tool error fails the invocation, the results are saved too (see
         * {@link #saveResultsOfFailedRoundAsync}), before the invocation fails.
         */
        private CompletableFuture<ToolServiceResult> afterToolsExecuted(
                ChatRequestParameters parameters,
                ToolServiceContext toolServiceContext,
                TokenUsage aggregateTokenUsage,
                int roundTripsLeft,
                List<ChatMessage> accumulator,
                ToolExecutionRound.Outcome round) {

            List<ToolExecutionRoundCall> calls = ToolExecutionRound.callsOf(round);
            Throwable firstError = round.firstError().orElse(null);
            // set only for the first round of a resume
            ChatResponse resumedRoundResponse = resumedResponse;
            resumedResponse = null;

            if (isCancelled(cancellation)) {
                synchronized (compensableExecutions) {
                    collectCompensable(calls, resultMessages(calls), compensableExecutions, invocationContext);
                }
                unsavedRoundRequests = round.requests();
                return CompletableFuture.failedFuture(
                        firstError instanceof CancellationException ? firstError : new CancellationException());
            }

            int executionsBeforeRound = toolExecutions.size();
            ToolResultsOutcome outcome = (firstError == null)
                    ? processToolResults(context, calls, toolExecutions, invocationContext, toolServiceContext)
                    : processToolResultsOfFailedRound(
                            context, round, toolExecutions, invocationContext, toolServiceContext, firstError);

            return rollBackIfNeededAsync(
                            calls,
                            outcome.resultMessages(),
                            compensableExecutions,
                            outcome.anyToolErrored(),
                            chatMemory,
                            accumulator,
                            invocationContext,
                            context.eventListenerRegistrar,
                            null,
                            false,
                            firstError)
                    .handle((ignored, compensationError) -> compensationError)
                    .thenCompose(compensationError -> {
                        if (firstError != null) {
                            if (compensationError != null) {
                                addSuppressedUnlessSame(firstError, unwrapCompletionException(compensationError));
                            }
                            return saveResultsOfFailedRoundAsync(
                                            chatMemory,
                                            round,
                                            outcome.resultMessages(),
                                            toolServiceContext.toolExecutors(),
                                            firstError)
                                    .thenCompose(ignored -> CompletableFuture.<ToolServiceResult>failedFuture(firstError));
                        }
                        if (compensationError != null) {
                            return CompletableFuture.<ToolServiceResult>failedFuture(
                                    unwrapCompletionException(compensationError));
                        }

                        if (isCancelled(cancellation)) {
                            unsavedRoundRequests = round.requests();
                            return CompletableFuture.failedFuture(new CancellationException());
                        }

                        return persistToolResultsAndResolveMessages(
                                        context, chatMemory, accumulator, outcome.resultMessages(), invocationContext)
                                .thenCompose(nextMessages -> {
                                    if (isCancelled(cancellation)) {
                                        return CompletableFuture.failedFuture(
                                                new CancellationException());
                                    }
                                    if (shouldReturnImmediately(outcome.anyToolErrored(), outcome.returnBehaviors())) {
                                        if (resumedRoundResponse != null) {
                                            // the suspended LLM response, rebuilt from the history, is the response the
                                            // tools returned for
                                            intermediateResponses.add(resumedRoundResponse);
                                        }
                                        return CompletableFuture.completedFuture(immediateToolServiceResult(
                                                intermediateResponses,
                                                toolExecutions,
                                                toolExecutions.subList(executionsBeforeRound, toolExecutions.size()),
                                                aggregateTokenUsage,
                                                lastChatRequest,
                                                toolServiceContext));
                                    }
                                    return callModelAndContinue(
                                            parameters,
                                            toolServiceContext,
                                            aggregateTokenUsage,
                                            roundTripsLeft,
                                            resultsOf(round),
                                            nextMessages);
                                })
                                .toCompletableFuture();
                    });
        }

        /**
         * Wraps the loop so that a cancellation rolls back every compensable tool that had already executed
         * successfully (across all rounds) before the {@link CancellationException} is surfaced - the "drain the
         * round, then roll back" contract. Individual rounds only accumulate their compensable tools; this single
         * handler runs their compensating actions, whether the cancellation arrived mid-round or between rounds. A
         * failure of the rollback is logged, as the invocation was cancelled and there is nobody to report it to.
         */
        CompletableFuture<ToolServiceResult> withCancellationCompensation(CompletableFuture<ToolServiceResult> result) {
            return result.exceptionallyCompose(error -> {
                Throwable cause = unwrapCompletionException(error);
                if (compensateOnToolErrors
                        && cause instanceof CancellationException
                        && compensableExecutions != null
                        && !compensableExecutions.isEmpty()) {
                    return compensateOnCancellationAsync(
                                    null,
                                    unsavedRoundRequests,
                                    compensableExecutions,
                                    chatMemory,
                                    null,
                                    invocationContext,
                                    context.eventListenerRegistrar)
                            .handle((ignored, rollbackError) -> {
                                if (rollbackError != null) {
                                    log.warn(
                                            "Failed to roll back the tools after the invocation was cancelled",
                                            unwrapCompletionException(rollbackError));
                                }
                                return null;
                            })
                            .thenCompose(ignored -> CompletableFuture.failedFuture(cause));
                }
                return CompletableFuture.failedFuture(error);
            });
        }

        /**
         * Builds the next chat request, re-invokes the model without blocking, and recurses into {@link #run} for the
         * next round.
         */
        private CompletableFuture<ToolServiceResult> callModelAndContinue(
                ChatRequestParameters parameters,
                ToolServiceContext toolServiceContext,
                TokenUsage aggregateTokenUsage,
                int roundTripsLeft,
                Collection<ToolExecutionResult> toolResults,
                List<ChatMessage> nextMessages) {

            NextChatRequest next = prepareNextChatRequest(
                    context, memoryId, nextMessages, invocationContext, toolServiceContext, toolResults, parameters);

            lastChatRequest = next.chatRequest();
            CompletableFuture<ChatResponse> nextModelCall = CurrentInvocation.callWith(
                    invocationContext, () -> chatModelInvoker.apply(next.chatRequest()));
            inFlightModelCall.set(nextModelCall);
            if (isCancelled(cancellation)) {
                nextModelCall.cancel(true);
            }
            return nextModelCall.thenCompose(nextChatResponse -> {
                fireResponseReceivedEvent(
                        next.chatRequest(), nextChatResponse, invocationContext, context.eventListenerRegistrar);
                return run(
                        nextChatResponse,
                        next.parameters(),
                        next.messages(),
                        next.toolServiceContext(),
                        TokenUsage.sum(aggregateTokenUsage, nextChatResponse.metadata().tokenUsage()),
                        roundTripsLeft - 1,
                        null);
            });
        }
    }

    private static boolean isCancelled(CompletableFuture<?> cancellation) {
        return cancellation != null && cancellation.isCancelled();
    }

    /**
     * Per-round bookkeeping shared by every AI Service mode (sync, {@code CompletableFuture}, {@code TokenStream},
     * reactive {@code Flow.Publisher}): for each executed tool it records a {@link ToolExecution}, fires the
     * {@link ToolExecutedEvent}, collects the tool-result message (in request order), and accumulates
     * {@code anyToolErrored} + the per-tool {@link ReturnBehavior}s. This bookkeeping is intentionally free of
     * memory I/O — persisting the collected result messages (synchronously or composed) is left to each mode via
     * {@link #persistToolResultsAndResolveMessages} / {@link #persistToolResultsAndResolveMessagesSync}, so memory
     * work happens on the appropriate thread. The tool <i>execution</i> itself and the delivery of intermediate
     * responses are likewise left to each mode.
     * <p>
     * The calls are known by their requests and results only. A tool is compensable here when it has a
     * {@code @CompensateFor} method, or when its {@link AiServiceTool} in {@code toolServiceContext} has a
     * compensating action ({@link AiServiceTool#compensatingAction()}).
     *
     * @since 1.20.0
     * @deprecated Of calls executed with equal requests, which a model that sends no tool call ids can make,
     *             {@code toolResults} holds only one result, so every copy is answered with that result. Use
     *             {@link #processToolResults(AiServiceContext, ToolExecutionRound.Outcome, List, InvocationContext,
     *             ToolServiceContext)}, which handles the calls by position.
     */
    @Deprecated(since = "1.25.0")
    public ToolResultsOutcome processToolResults(
            AiServiceContext context,
            List<ToolExecutionRequest> toolExecutionRequests,
            Map<ToolExecutionRequest, ToolExecutionResult> toolResults,
            List<ToolExecution> toolExecutions,
            InvocationContext invocationContext,
            ToolServiceContext toolServiceContext) {
        return processToolResults(
                context,
                unguardedCalls(
                        toolExecutionRequests,
                        toolResults,
                        (toolServiceContext == null) ? null : toolServiceContext.tools()),
                toolExecutions,
                invocationContext,
                toolServiceContext);
    }

    /**
     * As {@link #processToolResults(AiServiceContext, List, Map, List, InvocationContext, ToolServiceContext)}, for a
     * completed {@link ToolExecutionRound}, whose calls may have gone through tool guardrails: a compensable tool is
     * exposed for cross-agent compensation when it ran successfully, whatever its output guardrails made of the result,
     * and with the result it ran with.
     *
     * @param round the completed round: its calls as they were executed, and their results
     * @since 1.25.0
     */
    public ToolResultsOutcome processToolResults(
            AiServiceContext context,
            ToolExecutionRound.Outcome round,
            List<ToolExecution> toolExecutions,
            InvocationContext invocationContext,
            ToolServiceContext toolServiceContext) {
        return processToolResults(
                context, ToolExecutionRound.callsOf(round), toolExecutions, invocationContext, toolServiceContext);
    }

    /**
     * {@link #processToolResults(AiServiceContext, ToolExecutionRound.Outcome, List, InvocationContext, ToolServiceContext)}
     * for a round whose tool error fails the invocation with {@code error}, in the {@code CompletableFuture} and
     * reactive modes, so that the results of the round can still be saved before the invocation fails (see
     * {@link #saveResultsOfFailedRoundAsync}): a call whose result cannot be converted to a message (for example when
     * serializing the value its tool returned fails) gets a result that says that its tool failed, and a failure while
     * processing the results (for example of a listener) does not stop the processing. Such failures are added as
     * suppressed to {@code error}, which stays the error that fails the invocation.
     *
     * @param round the completed round: its calls as they were executed, and their results
     * @param error the error the invocation fails with
     * @since 1.25.0
     */
    @Internal
    public ToolResultsOutcome processToolResultsOfFailedRound(
            AiServiceContext context,
            ToolExecutionRound.Outcome round,
            List<ToolExecution> toolExecutions,
            InvocationContext invocationContext,
            ToolServiceContext toolServiceContext,
            Throwable error) {
        List<ToolExecutionRoundCall> calls = convertibleCalls(ToolExecutionRound.callsOf(round), error);
        try {
            return processToolResults(context, calls, toolExecutions, invocationContext, toolServiceContext);
        } catch (RuntimeException processingError) {
            addSuppressedUnlessSame(error, processingError);
            List<ToolExecutionResultMessage> resultMessages = new ArrayList<>(calls.size());
            for (ToolExecutionRoundCall call : calls) {
                resultMessages.add(convertibleResultMessage(call, error));
            }
            return new ToolResultsOutcome(true, List.of(), resultMessages);
        }
    }

    /**
     * The calls of a failed round, each of whose results can be converted to a message: the result of a call whose
     * contents cannot be produced (for example when serializing the value its tool returned fails) is replaced by a
     * result that says that its tool failed, and the conversion error is added as suppressed to {@code error}.
     */
    private static List<ToolExecutionRoundCall> convertibleCalls(List<ToolExecutionRoundCall> calls, Throwable error) {
        List<ToolExecutionRoundCall> convertibleCalls = new ArrayList<>(calls.size());
        for (ToolExecutionRoundCall call : calls) {
            try {
                call.result().resultContents();
                convertibleCalls.add(call);
            } catch (RuntimeException conversionError) {
                addSuppressedUnlessSame(error, conversionError);
                ToolExecutionResult failedResult = ToolExecutionResult.builder()
                        .isError(true)
                        .resultText(failedToolResultText(call.request(), true))
                        .build();
                convertibleCalls.add(call.withResult(failedResult));
            }
        }
        return convertibleCalls;
    }

    private ToolResultsOutcome processToolResults(
            AiServiceContext context,
            List<ToolExecutionRoundCall> calls,
            List<ToolExecution> toolExecutions,
            InvocationContext invocationContext,
            ToolServiceContext toolServiceContext) {
        return processToolResults(
                calls, toolExecutions, invocationContext, toolServiceContext, context.eventListenerRegistrar);
    }

    /**
     * Collects executions and result messages in model order and reports them to the run's listeners.
     *
     * @since 1.26.0
     */
    @Internal
    public ToolResultsOutcome processToolResults(
            ToolExecutionRound.Outcome round,
            List<ToolExecution> toolExecutions,
            InvocationContext invocationContext,
            ToolServiceContext toolServiceContext,
            AiServiceListenerRegistrar registrar) {
        return processToolResults(
                ToolExecutionRound.callsOf(round), toolExecutions, invocationContext, toolServiceContext, registrar);
    }

    private ToolResultsOutcome processToolResults(
            List<ToolExecutionRoundCall> calls,
            List<ToolExecution> toolExecutions,
            InvocationContext invocationContext,
            ToolServiceContext toolServiceContext,
            AiServiceListenerRegistrar registrar) {

        boolean anyToolErrored = false;
        List<ReturnBehavior> returnBehaviors = new ArrayList<>(calls.size());
        List<ToolExecutionResultMessage> resultMessages = new ArrayList<>(calls.size());

        for (ToolExecutionRoundCall call : calls) {
            ToolExecutionRequest request = call.request();
            ToolExecutionResult result = call.result();
            resultMessages.add(toResultMessage(call));

            if (call.notRun()) {
                // denied or rejected: the LLM gets the text as the result of the call, nothing ran
                returnBehaviors.add(ReturnBehavior.TO_LLM);
                continue;
            }

            var execution = buildToolExecution(call, invocationContext);
            toolExecutions.add(execution);
            reportExecutedCall(call, execution, invocationContext, registrar);

            anyToolErrored = anyToolErrored || result.isError();
            returnBehaviors.add(toolServiceContext.returnBehavior(request.name()));
        }

        if (anyToolErrored && onToolExecutionError != null) {
            onToolExecutionError.accept(invocationContext);
        }

        return new ToolResultsOutcome(anyToolErrored, returnBehaviors, resultMessages);
    }

    /**
     * Records eager calls after a model or gatekeeper failure. Each tool still reports its own outcome
     * and successful calls still register their compensating actions. The failure that ended the run
     * does not signal a tool error to the workflow, even when a tool also failed.
     *
     * @since 1.26.0
     */
    @Internal
    public void recordEagerToolResultsWithoutErrorSignal(
            ToolExecutionRound.Outcome outcome,
            InvocationContext invocationContext,
            AiServiceListenerRegistrar registrar) {
        for (var call : ToolExecutionRound.callsOf(outcome)) {
            if (!call.notRun()) {
                var execution = buildToolExecution(call, invocationContext);
                reportExecutedCall(call, execution, invocationContext, registrar);
            }
        }
    }

    private static ToolExecution buildToolExecution(ToolExecutionRoundCall call, InvocationContext invocationContext) {
        return ToolExecution.builder()
                .request(call.request())
                .result(call.result())
                .invocationContext(invocationContext)
                .resultReplaced(call.isResultReplaced())
                .build();
    }

    private void reportExecutedCall(
            ToolExecutionRoundCall call,
            ToolExecution execution,
            InvocationContext invocationContext,
            AiServiceListenerRegistrar registrar) {
        fireToolExecutedEvent(invocationContext, call.request(), execution, registrar);
        reportCompensableToolExecution(call, invocationContext);
    }

    /**
     * Registers the original execution and its action for a later cross-agent rollback.
     * A tool that succeeded remains compensable even if an output guardrail rewrote or rejected
     * its result. The undo action receives the result the tool actually returned.
     * The legacy consumer registered through {@link #onCompensableToolExecution(BiConsumer)}
     * waits for the action. The service observer receives the action with its future intact.
     */
    private void reportCompensableToolExecution(ToolExecutionRoundCall call, InvocationContext invocationContext) {
        BiFunction<ToolExecution, InvocationContext, CompletableFuture<Void>> compensatingAction =
                call.compensatingAction();
        if (onCompensableToolExecution != null && compensatingAction != null) {
            onCompensableToolExecution.accept(
                    call.compensationExecution(invocationContext),
                    te -> failOnThrow(() -> compensatingAction.apply(te, te.invocationContext())));
        }
    }

    /**
     * Resolves the action of a successful call, or returns {@code null} when its tool has none.
     * The annotated method takes precedence; a null tool means only annotated methods are available.
     */
    @Nullable BiFunction<ToolExecution, InvocationContext, CompletableFuture<Void>> compensatingActionOf(
            String toolName, @Nullable AiServiceTool tool) {
        BiFunction<ToolExecution, InvocationContext, CompletableFuture<Void>> ofCompensatingMethod =
                compensatingExecutors.get(toolName);
        if (ofCompensatingMethod != null) {
            return ofCompensatingMethod;
        }
        ToolCompensatingAction action = tool == null ? null : tool.compensatingAction();
        if (action == null) {
            return null;
        }
        return (toolExecution, ctx) -> failOnThrow(
                action,
                "compensate(ToolExecution)",
                () -> CurrentInvocation.callWith(ctx, () -> action.compensate(toolExecution)));
    }

    private List<ToolExecutionRoundCall> unguardedCalls(
            List<ToolExecutionRequest> requests,
            Map<ToolExecutionRequest, ToolExecutionResult> results,
            @Nullable Map<String, AiServiceTool> tools) {
        return ToolExecutionRoundCall.unguarded(requests, results).stream()
                .map(call -> call.hasRunSuccessfully()
                        ? call.withCompensatingAction(compensatingActionOf(call, tools))
                        : call)
                .toList();
    }

    private @Nullable BiFunction<ToolExecution, InvocationContext, CompletableFuture<Void>> compensatingActionOf(
            ToolExecutionRoundCall call, @Nullable Map<String, AiServiceTool> tools) {
        String toolName = call.request().name();
        AiServiceTool tool = (tools == null || toolName == null) ? null : tools.get(toolName);
        return compensatingActionOf(toolName, tool);
    }

    /**
     * Persists the tool-result messages and resolves the messages to send in the next request — the memory-touching
     * counterpart to {@link #processToolResults}, kept out of that shared bookkeeping so that each AI Service mode
     * can perform the memory I/O on the appropriate thread (synchronously for the sync/{@code TokenStream} modes,
     * composed for the {@code CompletableFuture}/reactive modes).
     * <p>
     * When {@code chatMemory} is {@code null}, the result messages are appended to {@code accumulator} and that
     * list is returned. When present, each result message is added to memory (sequentially, never concurrently, so
     * the underlying read-modify-write stays ordered) and the resolved memory view is returned.
     *
     * @since 1.20.0
     */
    public CompletionStage<List<ChatMessage>> persistToolResultsAndResolveMessages(
            AiServiceContext context,
            ChatMemory chatMemory,
            List<ChatMessage> accumulator,
            List<ToolExecutionResultMessage> resultMessages,
            InvocationContext invocationContext) {
        return persistToolResultsAndResolveMessages(
                context, chatMemory, accumulator, resultMessages, invocationContext, () -> {});
    }

    /**
     * Like {@link #persistToolResultsAndResolveMessages(AiServiceContext, ChatMemory, List, List, InvocationContext)},
     * and runs {@code onSaved} as soon as the result messages are saved, before the messages are read back, so that a
     * caller knows that they are saved even when reading the messages back fails.
     *
     * @param chatMemory the chat memory, or {@code null} when the AI Service has none
     * @param onSaved    run once the result messages are saved; not run when saving them fails
     * @since 1.25.0
     */
    @Internal
    public CompletionStage<List<ChatMessage>> persistToolResultsAndResolveMessages(
            AiServiceContext context,
            @Nullable ChatMemory chatMemory,
            List<ChatMessage> accumulator,
            List<ToolExecutionResultMessage> resultMessages,
            InvocationContext invocationContext,
            Runnable onSaved) {

        try {
            if (chatMemory == null) {
                accumulator.addAll(resultMessages);
                onSaved.run();
                return CompletableFuture.completedFuture(accumulator);
            }

            List<ChatMessage> messagesToAdd = new ArrayList<>(resultMessages);
            return chatMemory
                    .addAsync(messagesToAdd)
                    .thenCompose(ignored -> {
                        onSaved.run();
                        return chatMemory.messagesAsync();
                    })
                    .thenApply(
                            memoryMessages -> resolveMessagesForNextRequest(memoryMessages, context, invocationContext))
                    .exceptionallyCompose(ToolService::translateBlockingChatMemory);
        } catch (Throwable t) {
            restoreInterruptIfInterrupted(t);
            return translateBlockingChatMemory(t);
        }
    }

    private static CompletionStage<List<ChatMessage>> translateBlockingChatMemory(Throwable error) {
        Throwable cause = unwrapCompletionException(error);
        if (cause instanceof AsyncNotSupportedException) {
            return CompletableFuture.failedFuture(new UnsupportedFeatureException(cause.getMessage()
                    + " The asynchronous/reactive AI Service requires the chat memory's ChatMemoryStore to implement"
                    + " its async methods (getMessagesAsync/updateMessagesAsync/deleteMessagesAsync)."));
        }
        return CompletableFuture.failedFuture(error);
    }

    /**
     * Blocking counterpart of {@link #persistToolResultsAndResolveMessages} for the synchronous and
     * {@code TokenStream} AI Service modes, which use the synchronous {@link ChatMemory} methods (so a memory
     * backed by a blocking store that only implements the synchronous methods keeps working).
     *
     * @since 1.20.0
     */
    public List<ChatMessage> persistToolResultsAndResolveMessagesSync(
            AiServiceContext context,
            ChatMemory chatMemory,
            List<ChatMessage> accumulator,
            List<ToolExecutionResultMessage> resultMessages,
            InvocationContext invocationContext) {

        if (chatMemory == null) {
            accumulator.addAll(resultMessages);
            return accumulator;
        }

        resultMessages.forEach(chatMemory::add);
        return resolveMessagesForNextRequest(chatMemory.messages(), context, invocationContext);
    }

    /**
     * Resolves the messages to send in the next request from the current memory view, honoring
     * {@code storeRetrievedContentInChatMemory}. When it is {@code false}, the request uses the augmented
     * user message in place of the last user message in memory. Memory keeps the original message.
     *
     * @since 1.20.0
     */
    public static List<ChatMessage> resolveMessagesForNextRequest(
            List<ChatMessage> memoryMessages, AiServiceContext context, InvocationContext invocationContext) {
        if (context.storeRetrievedContentInChatMemory) {
            return memoryMessages;
        }
        return UserMessage.replaceLast(memoryMessages, invocationContext.userMessage());
    }

    /**
     * Builds the next round's {@link ChatRequest}, shared by every AI Service mode: given the already-resolved
     * {@code messages} to send (see {@link #resolveMessagesForNextRequest}), it refreshes dynamic tool providers,
     * folds in any tools found by tool search, overrides the tool specifications on the carried-forward
     * {@code parameters}, which default to the {@link ToolServiceContext#requestParametersAfterTools()} of the
     * context, applies the chat-request transformer, and fires the {@link AiServiceRequestIssuedEvent}.
     * Reading the messages from memory is left to each mode (synchronously or composed) so this method performs no
     * memory I/O. Each mode supplies how the returned request is actually dispatched.
     *
     * @since 1.20.0
     * @deprecated Of calls executed with equal requests, which a model that sends no tool call ids can make,
     *             {@code toolResults} holds only one result, so tool search does not see the results of the others.
     *             Use {@link #prepareNextChatRequest(AiServiceContext, Object, List, InvocationContext,
     *             ToolServiceContext, Collection, ChatRequestParameters)}, which takes the results of every call.
     */
    @Deprecated(since = "1.25.0")
    public NextChatRequest prepareNextChatRequest(
            AiServiceContext context,
            Object memoryId,
            List<ChatMessage> messages,
            InvocationContext invocationContext,
            ToolServiceContext toolServiceContext,
            Map<ToolExecutionRequest, ToolExecutionResult> toolResults,
            ChatRequestParameters parameters) {
        return prepareNextChatRequest(
                context,
                memoryId,
                messages,
                invocationContext,
                toolServiceContext,
                toolResults.values(),
                parameters);
    }

    /**
     * The result of every call of a round, in the order of the LLM, for
     * {@link #prepareNextChatRequest(AiServiceContext, Object, List, InvocationContext, ToolServiceContext,
     * Collection, ChatRequestParameters)}: calls executed with equal requests, which a model that sends no tool call
     * ids can make, each keep their result.
     *
     * @since 1.25.0
     */
    public static List<ToolExecutionResult> resultsOf(ToolExecutionRound.Outcome round) {
        return ToolExecutionRound.callsOf(round).stream()
                .map(ToolExecutionRoundCall::result)
                .filter(Objects::nonNull)
                .toList();
    }

    /**
     * Builds the next round's {@link ChatRequest}, as
     * {@link #prepareNextChatRequest(AiServiceContext, Object, List, InvocationContext, ToolServiceContext, Map,
     * ChatRequestParameters)} does, with the result of every call of the round, in its order.
     *
     * @since 1.25.0
     */
    public NextChatRequest prepareNextChatRequest(
            AiServiceContext context,
            Object memoryId,
            List<ChatMessage> messages,
            InvocationContext invocationContext,
            ToolServiceContext toolServiceContext,
            Collection<ToolExecutionResult> toolResults,
            ChatRequestParameters parameters) {

        ToolServiceContext initialToolServiceContext = toolServiceContext;
        toolServiceContext = CurrentInvocation.callWith(
                invocationContext,
                () -> refreshDynamicProviders(initialToolServiceContext, messages, invocationContext));
        if (toolSearchService != null) {
            toolServiceContext = ToolSearchService.addFoundTools(toolServiceContext, toolResults);
        }
        ChatRequestParameters parametersAfterTools = toolServiceContext.requestParametersAfterTools();
        if (parametersAfterTools != null) {
            // under the parameters of the invocation, which win
            parameters = parameters.defaultedBy(parametersAfterTools);
        }
        parameters = parameters.overrideWith(ChatRequestParameters.builder()
                .toolSpecifications(toolServiceContext.effectiveTools())
                .build());

        ChatRequest untransformedRequest =
                ChatRequest.builder().messages(messages).parameters(parameters).build();
        ChatRequest chatRequest = CurrentInvocation.callWith(
                invocationContext, () -> context.chatRequestTransformer.apply(untransformedRequest, memoryId));

        fireRequestIssuedEvent(chatRequest, invocationContext, context.eventListenerRegistrar);

        return new NextChatRequest(chatRequest, messages, toolServiceContext, parameters);
    }

    /**
     * @param lastRoundToolExecutions the tool executions of the LLM response that ended the loop
     * @param toolServiceContext      the context of the tools when the loop ended
     */
    private static ToolServiceResult immediateToolServiceResult(
            List<ChatResponse> intermediateResponses,
            List<ToolExecution> toolExecutions,
            List<ToolExecution> lastRoundToolExecutions,
            TokenUsage aggregateTokenUsage,
            ChatRequest lastChatRequest,
            ToolServiceContext toolServiceContext) {
        ChatResponse finalResponse = intermediateResponses.remove(intermediateResponses.size() - 1);
        return ToolServiceResult.builder()
                .intermediateResponses(intermediateResponses)
                .finalResponse(finalResponse)
                .toolExecutions(toolExecutions)
                .lastRoundToolExecutions(lastRoundToolExecutions)
                .aggregateTokenUsage(aggregateTokenUsage)
                .immediateToolReturn(true)
                .lastChatRequest(lastChatRequest)
                .toolServiceContext(toolServiceContext)
                .build();
    }

    /**
     * @param messages the conversation the loop ended with, final response included, when there is no chat memory
     *                 to hold it (empty otherwise). Output guardrails need it to retry or reprompt.
     */
    private static ToolServiceResult finalToolServiceResult(
            ChatResponse finalResponse,
            List<ChatResponse> intermediateResponses,
            List<ToolExecution> toolExecutions,
            TokenUsage aggregateTokenUsage,
            List<ChatMessage> messages,
            ChatRequest lastChatRequest,
            ToolServiceContext toolServiceContext) {
        return ToolServiceResult.builder()
                .intermediateResponses(intermediateResponses)
                .finalResponse(finalResponse)
                .toolExecutions(toolExecutions)
                .aggregateTokenUsage(aggregateTokenUsage)
                .messages(messages)
                .lastChatRequest(lastChatRequest)
                .toolServiceContext(toolServiceContext)
                .build();
    }

    public record ToolResultsOutcome(
            boolean anyToolErrored,
            List<ReturnBehavior> returnBehaviors,
            List<ToolExecutionResultMessage> resultMessages) {}

    public record NextChatRequest(
            ChatRequest chatRequest,
            List<ChatMessage> messages,
            ToolServiceContext toolServiceContext,
            ChatRequestParameters parameters) {}

    /**
     * Synchronous tool compensation, used by the synchronous / {@code TokenStream} modes. Collects this round's
     * successful compensable tools (accumulated across rounds) and, if any tool in this round errored, rolls them
     * all back — running their compensating actions, then rewriting the chat memory (synchronously) and this
     * round's {@code resultMessages} in place — before the result messages are persisted. A compensating action
     * that returns a {@link CompletableFuture} is awaited. A compensating action that fails is logged, and the result
     * of its tool says that the rollback failed. A {@link ToolCompensatedEvent} is fired for each rolled-back tool once
     * the chat memory is rewritten, also when rewriting it fails, and that failure is then thrown. Returns immediately
     * when compensation is disabled.
     * <p>
     * The calls are known by their requests and results only, so a tool is compensable here when it has a
     * {@code @CompensateFor} method: the compensating action of an {@link AiServiceTool}
     * ({@link AiServiceTool#compensatingAction()}) needs the overload that takes the
     * {@link ToolExecutionRound.Outcome}.
     *
     * @since 1.20.0
     * @deprecated Of calls executed with equal requests, which a model that sends no tool call ids can make,
     *             {@code toolResults} holds only one result, so every copy is rolled back with that result. Use
     *             {@link #compensateIfNeeded(ToolExecutionRound.Outcome, List, List, boolean, ChatMemory, List,
     *             InvocationContext, AiServiceListenerRegistrar)}, which handles the calls by position.
     */
    @Deprecated(since = "1.25.0")
    public void compensateIfNeeded(
            List<ToolExecutionRequest> toolExecutionRequests,
            Map<ToolExecutionRequest, ToolExecutionResult> toolResults,
            List<ToolExecutionResultMessage> resultMessages,
            List<CompensableToolExecution> compensableExecutions,
            boolean anyToolErrored,
            ChatMemory chatMemory,
            List<ChatMessage> messages,
            InvocationContext invocationContext,
            AiServiceListenerRegistrar listenerRegistrar) {
        rollBackIfNeeded(
                unguardedCalls(toolExecutionRequests, toolResults, null),
                resultMessages,
                compensableExecutions,
                anyToolErrored,
                chatMemory,
                messages,
                invocationContext,
                listenerRegistrar,
                null);
    }

    /**
     * As {@link #compensateIfNeeded(List, Map, List, List, boolean, ChatMemory, List, InvocationContext,
     * AiServiceListenerRegistrar)}, for a completed {@link ToolExecutionRound}, whose calls may have gone through tool
     * guardrails: whether a tool is compensable, and the result its compensating action gets, are the ones of the tool
     * as it ran, and the reason of the {@link ToolCompensatedEvent}s tells whether a tool guardrail made the step fail.
     *
     * @param round the completed round
     * @since 1.25.0
     */
    @Internal
    public void compensateIfNeeded(
            ToolExecutionRound.Outcome round,
            List<ToolExecutionResultMessage> resultMessages,
            @Nullable List<CompensableToolExecution> compensableExecutions,
            boolean anyToolErrored,
            @Nullable ChatMemory chatMemory,
            @Nullable List<ChatMessage> messages,
            InvocationContext invocationContext,
            AiServiceListenerRegistrar listenerRegistrar) {
        rollBackIfNeeded(
                ToolExecutionRound.callsOf(round),
                resultMessages,
                compensableExecutions,
                anyToolErrored,
                chatMemory,
                messages,
                invocationContext,
                listenerRegistrar,
                null);
    }

    /**
     * {@link #compensateIfNeeded} for the calls of a round, which may have gone through tool guardrails. When a
     * compensating action fails, its error is added as suppressed to {@code invocationError} right after the
     * compensating actions ran, so that a failure while rewriting the chat memory or in a listener cannot hide it.
     *
     * @param invocationError the error that fails the invocation after the rollback, or {@code null} when the
     *                        invocation goes on (the tool error is sent to the LLM)
     */
    private void rollBackIfNeeded(
            List<ToolExecutionRoundCall> calls,
            List<ToolExecutionResultMessage> resultMessages,
            @Nullable List<CompensableToolExecution> compensableExecutions,
            boolean anyToolErrored,
            @Nullable ChatMemory chatMemory,
            @Nullable List<ChatMessage> messages,
            InvocationContext invocationContext,
            AiServiceListenerRegistrar listenerRegistrar,
            @Nullable Throwable invocationError) {

        if (compensateOnToolErrors) {
            collectCompensable(calls, resultMessages, compensableExecutions, invocationContext);
            Optional<FailedCall> failedStep = firstFailedCall(calls);
            if (anyToolErrored && !compensableExecutions.isEmpty()) {
                List<RolledBackTool> rolledBack = compensateToolsActions(compensableExecutions, invocationContext)
                        .join();
                compensableExecutions.clear();
                if (invocationError != null) {
                    addCompensationErrorsAsSuppressed(rolledBack, invocationError);
                }
                String failedToolName = failedStep.map(FailedCall::toolName).orElse(null);
                CompensationReason reason =
                        failedStep.map(FailedCall::reason).orElse(CompensationReason.TOOL_EXECUTION_FAILED);
                List<RolledBackTool> ofEarlierRounds =
                        rewriteCurrentResults(calls, resultMessages, rolledBack, reason, failedToolName);
                try {
                    rewriteChatMemoryForCompensatedTools(messages, chatMemory, ofEarlierRounds, reason, failedToolName);
                } catch (RuntimeException rewriteFailure) {
                    fireCompensatedEventsAfterRewrite(
                            rewriteFailure, rolledBack, reason, invocationContext, listenerRegistrar, null);
                    throw rewriteFailure;
                }
                fireCompensatedEvents(rolledBack, reason, invocationContext, listenerRegistrar, null);
            }
        }
    }

    /**
     * Collects a completed round and waits for any asynchronous rollback, memory rewrite and notifications.
     *
     * @since 1.26.0
     */
    @Internal
    public CompletableFuture<Void> compensateIfNeededAsync(
            ToolExecutionRound.Outcome round,
            ToolResultsOutcome results,
            @Nullable List<CompensableToolExecution> compensableExecutions,
            @Nullable ChatMemory chatMemory,
            List<ChatMessage> messages,
            InvocationContext invocationContext,
            AiServiceListenerRegistrar listenerRegistrar) {
        return failOnThrow(() -> rollBackIfNeededAsync(
                ToolExecutionRound.callsOf(round),
                results.resultMessages(),
                compensableExecutions,
                results.anyToolErrored(),
                chatMemory,
                messages,
                invocationContext,
                listenerRegistrar,
                null,
                false,
                null));
    }

    /**
     * Non-blocking counterpart of {@link #compensateIfNeeded}, used by the {@code CompletableFuture} and reactive
     * modes, for a completed {@link ToolExecutionRound} whose compensable tools were already collected with {@link
     * #collectCompensableRound(ToolExecutionRound.Outcome, List, InvocationContext)}. The compensating actions and the
     * chat-memory rewrite run without blocking the model-delivery thread: a compensating action that performs blocking
     * I/O should return a {@link CompletableFuture}, and the rewrite uses {@link ChatMemory#setAsync(List)}. This
     * round's {@code resultMessages} are rewritten once the compensating actions have run, so they must be read after
     * the returned future completes. A compensating action that fails is logged, and the result of its tool says that
     * the rollback failed; its error is also added as suppressed to {@code invocationError}, and the events relayed
     * into the event stream carry it ({@link AiServiceStreamingEvent.ToolCompensatedEvent#compensationError()}). The
     * events are fired once the chat memory is rewritten, also when rewriting it fails; the returned future then fails
     * with that failure.
     * <p>
     * Whether a tool is compensable, and the result its compensating action gets, are the ones of the tool as it
     * ran, and the reason of the {@link ToolCompensatedEvent}s tells whether a tool guardrail made the step fail.
     *
     * @param round               the completed round
     * @param chatMemory                 the chat memory, or {@code null} when the AI Service has none
     * @param messages                   the messages of the invocation, rewritten when {@code chatMemory} is
     *                                   {@code null}; may be {@code null} when there is a chat memory
     * @param streamEventEmitter         receives an event per rolled-back tool to relay into the event stream, or
     *                                   {@code null} when there is no event stream
     * @param invocationError     the error that fails the invocation after the rollback, or {@code null} when the
     *                            invocation goes on (the tool error is sent to the LLM)
     * @since 1.25.0
     */
    @Internal
    public CompletableFuture<Void> compensateCollectedRoundAsync(
            ToolExecutionRound.Outcome round,
            List<ToolExecutionResultMessage> resultMessages,
            List<CompensableToolExecution> compensableExecutions,
            boolean anyToolErrored,
            @Nullable ChatMemory chatMemory,
            @Nullable List<ChatMessage> messages,
            InvocationContext invocationContext,
            AiServiceListenerRegistrar listenerRegistrar,
            @Nullable Consumer<AiServiceStreamingEvent.ToolCompensatedEvent> streamEventEmitter,
            @Nullable Throwable invocationError) {
        return failOnThrow(() -> rollBackIfNeededAsync(
                ToolExecutionRound.callsOf(round),
                resultMessages,
                compensableExecutions,
                anyToolErrored,
                chatMemory,
                messages,
                invocationContext,
                listenerRegistrar,
                streamEventEmitter,
                true,
                invocationError));
    }

    /**
     * {@link #compensateCollectedRoundAsync} for the calls of a round, which may have gone through tool guardrails.
     */
    private CompletableFuture<Void> rollBackIfNeededAsync(
            List<ToolExecutionRoundCall> calls,
            List<ToolExecutionResultMessage> resultMessages,
            @Nullable List<CompensableToolExecution> compensableExecutions,
            boolean anyToolErrored,
            @Nullable ChatMemory chatMemory,
            @Nullable List<ChatMessage> messages,
            InvocationContext invocationContext,
            AiServiceListenerRegistrar listenerRegistrar,
            @Nullable Consumer<AiServiceStreamingEvent.ToolCompensatedEvent> streamEventEmitter,
            boolean alreadyCollected,
            @Nullable Throwable invocationError) {

        CompletableFuture<Void> compensated = CompletableFuture.completedFuture(null);
        if (compensateOnToolErrors) {
            compensated = failOnThrow(() -> {
                CompletableFuture<Void> rollback = CompletableFuture.completedFuture(null);
                List<CompensableToolExecution> toCompensate = List.of();
                Optional<FailedCall> failedStep = firstFailedCall(calls);
                synchronized (compensableExecutions) {
                    if (!alreadyCollected) {
                        collectCompensable(calls, resultMessages, compensableExecutions, invocationContext);
                    }
                    if (anyToolErrored && !compensableExecutions.isEmpty()) {
                        toCompensate = List.copyOf(compensableExecutions);
                        compensableExecutions.clear();
                    }
                }
                if (!toCompensate.isEmpty()) {
                    String failedToolName = failedStep.map(FailedCall::toolName).orElse(null);
                    CompensationReason reason =
                            failedStep.map(FailedCall::reason).orElse(CompensationReason.TOOL_EXECUTION_FAILED);
                    rollback = compensateToolsActions(toCompensate, invocationContext)
                            .thenCompose(rolledBack -> {
                                if (invocationError != null) {
                                    addCompensationErrorsAsSuppressed(rolledBack, invocationError);
                                }
                                List<RolledBackTool> ofEarlierRounds = rewriteCurrentResults(
                                        calls, resultMessages, rolledBack, reason, failedToolName);
                                return rewriteChatMemoryForCompensatedToolsAsync(
                                                messages, chatMemory, ofEarlierRounds, reason, failedToolName)
                                        .whenComplete((ignored, rewriteFailure) -> fireCompensatedEventsAfterRewrite(
                                                rewriteFailure,
                                                rolledBack,
                                                reason,
                                                invocationContext,
                                                listenerRegistrar,
                                                streamEventEmitter));
                            });
                }
                return rollback;
            });
        }
        return compensated;
    }

    /**
     * The exception the compensating method failed with, without the {@link ToolExecutionException} that
     * {@link DefaultToolExecutor} wraps it in.
     */
    private static Throwable withoutExecutorWrapper(Throwable error) {
        Throwable cause = unwrapCompletionException(error);
        if (cause instanceof ToolExecutionException && cause.getCause() != null) {
            return cause.getCause();
        }
        return cause;
    }

    private static void addCompensationErrorsAsSuppressed(List<RolledBackTool> rolledBack, Throwable error) {
        for (RolledBackTool tool : rolledBack) {
            if (tool.compensationError() != null && tool.compensationError() != error) {
                error.addSuppressed(tool.compensationError());
            }
        }
    }

    /**
     * Fires the events of the rolled-back tools (see {@link #fireCompensatedEvents}) once the chat memory has been
     * rewritten, also when the rewrite failed with {@code rewriteFailure}: the compensating actions ran either way. When
     * the rewrite failed, a failure while firing the events is added as suppressed to {@code rewriteFailure}, which
     * the caller reports.
     *
     * @param rewriteFailure the failure of the rewrite, or {@code null} when the rewrite worked
     */
    private void fireCompensatedEventsAfterRewrite(
            @Nullable Throwable rewriteFailure,
            List<RolledBackTool> rolledBack,
            CompensationReason reason,
            InvocationContext invocationContext,
            AiServiceListenerRegistrar listenerRegistrar,
            @Nullable Consumer<AiServiceStreamingEvent.ToolCompensatedEvent> streamEventEmitter) {
        if (rewriteFailure == null) {
            fireCompensatedEvents(rolledBack, reason, invocationContext, listenerRegistrar, streamEventEmitter);
            return;
        }
        try {
            fireCompensatedEvents(rolledBack, reason, invocationContext, listenerRegistrar, streamEventEmitter);
        } catch (RuntimeException eventFailure) {
            Throwable failure = unwrapCompletionException(rewriteFailure);
            if (eventFailure != failure) {
                failure.addSuppressed(eventFailure);
            }
        }
    }

    /**
     * Fires a {@link ToolCompensatedEvent} to the observability listeners for each rolled-back tool, and (when a
     * {@code streamEventEmitter} is provided, i.e. on the reactive streaming path) relays the same into the event
     * stream. Both carry the error of the compensating action when it failed.
     */
    private void fireCompensatedEvents(
            List<RolledBackTool> rolledBack,
            CompensationReason reason,
            InvocationContext invocationContext,
            AiServiceListenerRegistrar listenerRegistrar,
            @Nullable Consumer<AiServiceStreamingEvent.ToolCompensatedEvent> streamEventEmitter) {
        for (RolledBackTool tool : rolledBack) {
            // the guarded result from before the rollback replaced it, like the ToolExecutedEvent of the call
            ToolExecution toolExecution = tool.compensable().guardedExecution();
            if (listenerRegistrar != null) {
                listenerRegistrar.fireEvent(ToolCompensatedEvent.builder()
                        .invocationContext(invocationContext)
                        .request(toolExecution.request())
                        .resultContents(toolExecution.resultContents())
                        .reason(reason)
                        .compensationError(tool.compensationError())
                        .build());
            }
            if (onToolCompensated != null) {
                onToolCompensated.accept(CompensatedToolExecution.builder()
                        .toolExecution(toolExecution)
                        .reason(reason)
                        .compensationError(tool.compensationError())
                        .build());
            }
            if (streamEventEmitter != null) {
                streamEventEmitter.accept(new AiServiceStreamingEvent.ToolCompensatedEvent(
                        toolExecution, reason, tool.compensationError(), invocationContext));
            }
        }
    }

    /**
     * Rolls back, on cancellation, every compensable tool that had already executed successfully - across all
     * rounds - implementing the "drain the round, then roll back" contract for the asynchronous and reactive modes.
     * If the current (drained) round is supplied, its successful compensable tools are recorded
     * first so they roll back together with those accumulated from earlier rounds; pass {@code null} as the current
     * round when it was already collected, so that a round is never collected twice. Runs the compensating actions,
     * rewrites the results of the rolled-back tools in the chat memory, except those of {@code unsavedRequests},
     * clears the accumulator, and then fires a {@link ToolCompensatedEvent} per rolled-back tool (reason
     * {@link CompensationReason#INVOCATION_CANCELLED}), also when rewriting the chat memory fails. Nothing is relayed
     * into the event stream of the reactive mode, as it delivers nothing after a cancellation. A no-op when compensation
     * is disabled or nothing is pending.
     * <p>
     * The calls of the round may have gone through tool guardrails: a tool that ran successfully is rolled back
     * whatever its output guardrails made of the result.
     *
     * @param currentRound          the drained round, or {@code null} when there is none or it was already collected
     * @param unsavedRequests       the requests of the round whose results are not in the chat memory, or {@code null}
     *                              when all results are saved there
     * @param compensableExecutions the compensable tools collected across rounds, or {@code null} when compensation
     *                              is disabled
     * @param chatMemory            the chat memory, or {@code null} when the AI Service has none
     * @param messages              the messages of the invocation, rewritten when {@code chatMemory} is {@code null};
     *                              may be {@code null} when there is a chat memory
     * @since 1.25.0
     */
    @Internal
    public CompletableFuture<Void> compensateOnCancellationAsync(
            ToolExecutionRound.@Nullable Outcome currentRound,
            @Nullable List<ToolExecutionRequest> unsavedRequests,
            @Nullable List<CompensableToolExecution> compensableExecutions,
            @Nullable ChatMemory chatMemory,
            @Nullable List<ChatMessage> messages,
            InvocationContext invocationContext,
            AiServiceListenerRegistrar listenerRegistrar) {
        return rollBackOnCancellationAsync(
                (currentRound != null) ? endedCalls(currentRound) : null,
                unsavedRequests,
                compensableExecutions,
                chatMemory,
                messages,
                invocationContext,
                listenerRegistrar);
    }

    /**
     * {@link #compensateOnCancellationAsync} for the calls of the drained round, if any.
     *
     * @param currentRound the calls of the drained round, or {@code null} if there is none
     */
    private CompletableFuture<Void> rollBackOnCancellationAsync(
            @Nullable List<ToolExecutionRoundCall> currentRound,
            @Nullable List<ToolExecutionRequest> unsavedRequests,
            @Nullable List<CompensableToolExecution> compensableExecutions,
            @Nullable ChatMemory chatMemory,
            @Nullable List<ChatMessage> messages,
            InvocationContext invocationContext,
            AiServiceListenerRegistrar listenerRegistrar) {

        return failOnThrow(() -> {
            List<CompensableToolExecution> toCompensate =
                    takeCompensableOnCancellation(currentRound, compensableExecutions, invocationContext);
            if (toCompensate.isEmpty()) {
                return CompletableFuture.completedFuture(null);
            }
            CompensationReason reason = CompensationReason.INVOCATION_CANCELLED;
            return compensateToolsActions(toCompensate, invocationContext)
                    .thenCompose(rolledBack -> rewriteChatMemoryForCompensatedToolsAsync(
                                    messages, chatMemory, withoutToolsOf(rolledBack, unsavedRequests), reason, null)
                            .whenComplete((ignored, rewriteFailure) -> fireCompensatedEventsAfterRewrite(
                                    rewriteFailure, rolledBack, reason, invocationContext, listenerRegistrar, null)));
        });
    }

    /**
     * Blocking counterpart of {@link #compensateOnCancellationAsync(ToolExecutionRound.Outcome, List, List, ChatMemory,
     * List, InvocationContext, AiServiceListenerRegistrar)}, used by the {@code TokenStream} mode, which uses the chat
     * memory synchronously: rolls back, on cancellation, every compensable tool that had already executed successfully,
     * across all rounds, on the calling thread. The compensating actions run in reverse order (one that returns a
     * {@link CompletableFuture} is waited for), the results of the rolled-back tools are rewritten in the chat memory
     * with its blocking methods, except those of {@code unsavedRequests}, and then a {@link ToolCompensatedEvent} is
     * fired per rolled-back tool (reason {@link CompensationReason#INVOCATION_CANCELLED}), also when rewriting the chat
     * memory fails, and that failure is then thrown. A no-op when compensation is disabled or nothing is pending.
     *
     * @param currentRound          the drained round, or {@code null} when there is none or it was already collected
     * @param unsavedRequests       the requests of the cancelled round whose results are not in the chat memory, or
     *                              {@code null} when all its results are saved there
     * @param compensableExecutions the compensable tools collected across rounds, or {@code null} when compensation
     *                              is disabled
     * @param chatMemory            the chat memory, or {@code null} when the AI Service has none
     * @since 1.25.0
     */
    @Internal
    public void compensateOnCancellation(
            ToolExecutionRound.Outcome currentRound,
            @Nullable List<ToolExecutionRequest> unsavedRequests,
            @Nullable List<CompensableToolExecution> compensableExecutions,
            @Nullable ChatMemory chatMemory,
            InvocationContext invocationContext,
            AiServiceListenerRegistrar listenerRegistrar) {
        List<CompensableToolExecution> toCompensate = takeCompensableOnCancellation(
                (currentRound != null) ? endedCalls(currentRound) : null, compensableExecutions, invocationContext);
        if (!toCompensate.isEmpty()) {
            List<RolledBackTool> rolledBack =
                    compensateToolsActions(toCompensate, invocationContext).join();
            CompensationReason reason = CompensationReason.INVOCATION_CANCELLED;
            try {
                rewriteChatMemoryForCompensatedTools(
                        null, chatMemory, withoutToolsOf(rolledBack, unsavedRequests), reason, null);
            } catch (RuntimeException rewriteFailure) {
                fireCompensatedEventsAfterRewrite(
                        rewriteFailure, rolledBack, reason, invocationContext, listenerRegistrar, null);
                throw rewriteFailure;
            }
            fireCompensatedEvents(rolledBack, reason, invocationContext, listenerRegistrar, null);
        }
    }

    /**
     * Records the successful compensable tools of the current (drained) round, if given (callers pass it only when it
     * was not recorded yet), then takes every compensable tool collected so far out of {@code compensableExecutions},
     * atomically, so that each tool is rolled back once. Returns an empty list when compensation is disabled or nothing
     * is pending.
     */
    private List<CompensableToolExecution> takeCompensableOnCancellation(
            @Nullable List<ToolExecutionRoundCall> currentRound,
            @Nullable List<CompensableToolExecution> compensableExecutions,
            InvocationContext invocationContext) {
        List<CompensableToolExecution> toCompensate = List.of();
        if (compensateOnToolErrors && (compensableExecutions != null)) {
            // Same accumulator serialization as rollBackIfNeededAsync: collect the drained round
            // and snapshot+clear atomically so the async rollback runs on an immutable copy and each tool rolls back
            // once.
            synchronized (compensableExecutions) {
                if (currentRound != null) {
                    collectCompensable(
                            currentRound, resultMessages(currentRound), compensableExecutions, invocationContext);
                }
                toCompensate = List.copyOf(compensableExecutions);
                compensableExecutions.clear();
            }
        }
        return toCompensate;
    }

    /**
     * Fails a blocking round (sync and {@code TokenStream} modes) whose calls have all ended, right before the caller
     * rethrows {@code errorToRethrow}, the way the non-blocking modes fail a round before they fail the invocation (the
     * {@link ToolExecutedEvent}s of the round are fired by {@link ToolExecutionRound#failBeforeRethrow}):
     * <ol>
     *     <li>when cross-agent compensation is enabled, reports the calls of the round that ran successfully and have a
     *     compensating action to it, and then tells it that a call failed, so it rolls back the compensable tools of
     *     the agentic system right away, as for any other tool error;</li>
     *     <li>when compensation on tool errors is enabled, rolls back the tools with a compensating action that ran
     *     successfully in this round and in the earlier rounds: their compensating actions run, their results in the
     *     chat memory are rewritten, and a {@link ToolCompensatedEvent} is fired for each of them, with the reason of
     *     the failed step (a fatal tool guardrail failure has the reason of its guardrail stage);</li>
     *     <li>saves, in the chat memory, a result for every call of the round, so that no tool call in the chat memory
     *     is left without a result (most providers reject such a history on the next request): the result of each
     *     call that ended normally (or a result that says that it was rolled back), a result that says that a tool
     *     failed (or does not exist) for each call that failed with an exception (the exception itself is not
     *     included, so that nothing from it reaches the LLM), and a result that says that a tool was not executed for
     *     each call that did not run.</li>
     * </ol>
     * A call whose result cannot be converted to a message (for example when serializing the value its tool returned
     * fails) gets a result that says that the tool failed, and the conversion error is added as suppressed to
     * {@code errorToRethrow}. A failure of cross-agent compensation, or while rolling back (for example while
     * rewriting the chat memory), or while saving the results, is added as suppressed to {@code errorToRethrow}. A
     * compensating action that fails does not stop the others: it is logged, the result of its tool says that the
     * rollback failed, and its error is added as suppressed to {@code errorToRethrow}.
     *
     * @param round             the round that fails
     * @param outcome           the calls of the round, in the order of the LLM, the ones that did not run without a
     *                          result
     * @param responseInHistory whether the LLM response of the round is in the history; when it is not, no result is
     *                          saved
     */
    void failRoundBeforeRethrow(
            ToolExecutionRound round,
            ToolExecutionRound.Outcome outcome,
            boolean responseInHistory,
            Throwable errorToRethrow,
            @Nullable List<CompensableToolExecution> compensableExecutions,
            @Nullable ChatMemory chatMemory,
            @Nullable List<ChatMessage> messages) {
        List<ToolExecutionRoundCall> calls = endedCalls(outcome);
        List<ToolExecutionResultMessage> resultMessages =
                resultMessagesOfFailedRound(calls, round.toolExecutors(), errorToRethrow);
        if ((onCompensableToolExecution != null) || (onToolExecutionError != null) || compensateOnToolErrors) {
            InvocationContext invocationContext = round.invocationContext();
            try {
                reportFailedRound(calls, invocationContext);
                rollBackIfNeeded(
                        calls,
                        resultMessages,
                        compensableExecutions,
                        true,
                        chatMemory,
                        messages,
                        invocationContext,
                        round.listenerRegistrar(),
                        errorToRethrow);
            } catch (RuntimeException compensationError) {
                addSuppressedUnlessSame(errorToRethrow, compensationError);
            }
        }
        if (responseInHistory && (chatMemory != null)) {
            try {
                resultsOfFailedRound(ToolExecutionRound.callsOf(outcome), resultMessages, round.toolExecutors())
                        .forEach(chatMemory::add);
            } catch (VirtualMachineError e) {
                throw e;
            } catch (RuntimeException | Error saveError) {
                addSuppressedUnlessSame(errorToRethrow, saveError);
            }
        }
    }

    private void reportFailedRound(List<ToolExecutionRoundCall> calls, InvocationContext invocationContext) {
        for (var call : calls) {
            reportCompensableToolExecution(call, invocationContext);
        }
        if (onToolExecutionError != null) {
            onToolExecutionError.accept(invocationContext);
        }
    }

    CompletableFuture<Void> failRoundBeforeRethrowAsync(
            ToolExecutionRound round,
            ToolExecutionRound.Outcome outcome,
            boolean responseInHistory,
            Throwable error,
            @Nullable List<CompensableToolExecution> compensableExecutions,
            @Nullable ChatMemory chatMemory,
            List<ChatMessage> messages) {
        var calls = endedCalls(outcome);
        var results = resultMessagesOfFailedRound(calls, round.toolExecutors(), error);
        var rollback = failOnThrow(() -> {
            reportFailedRound(calls, round.invocationContext());
            return rollBackIfNeededAsync(
                    calls,
                    results,
                    compensableExecutions,
                    true,
                    chatMemory,
                    messages,
                    round.invocationContext(),
                    round.listenerRegistrar(),
                    null,
                    false,
                    error);
        });
        return rollback.handle((ignored, failure) -> {
                    if (failure != null) {
                        addSuppressedUnlessSame(error, unwrapCompletionException(failure));
                    }
                    return null;
                })
                .thenCompose(ignored -> responseInHistory
                        ? saveResultsOfFailedRoundAsync(chatMemory, outcome, results, round.toolExecutors(), error)
                        : CompletableFuture.completedFuture(null));
    }

    /**
     * The result message of each call of a failed round that ended, in the order of {@code calls}: a result that says
     * that the tool failed (or does not exist) for a call that failed with an exception, and the result of each other
     * call (see {@link #convertibleResultMessage}). The list can be changed, for the rollback of the round.
     */
    private List<ToolExecutionResultMessage> resultMessagesOfFailedRound(
            List<ToolExecutionRoundCall> calls, Map<String, ToolExecutor> toolExecutors, Throwable error) {
        List<ToolExecutionResultMessage> resultMessages = new ArrayList<>(calls.size());
        for (ToolExecutionRoundCall call : calls) {
            resultMessages.add(
                    call.failed()
                            ? failedToolResultMessage(call.request(), toolExecutors)
                            : convertibleResultMessage(call, error));
        }
        return resultMessages;
    }

    /**
     * The result message of a call of a failed round, or, when its result cannot be converted to a message (for example
     * when serializing the value its tool returned fails), a result that says that the tool failed; the conversion
     * error is then added as suppressed to {@code error}.
     */
    private ToolExecutionResultMessage convertibleResultMessage(ToolExecutionRoundCall call, Throwable error) {
        try {
            return toResultMessage(call);
        } catch (RuntimeException conversionError) {
            addSuppressedUnlessSame(error, conversionError);
            return failedToolResultMessage(call.request(), true);
        }
    }

    /**
     * A result for every call of a failed round, in the order of {@code calls}: for each call that ended, its result
     * from {@code endedResultMessages} (in the same order), or a result that says that its tool failed (or does not
     * exist) when it failed with an exception. A skipped call gets the reason it did not run, including when
     * an observer stopped the round before any tool ran.
     */
    private static List<ChatMessage> resultsOfFailedRound(
            List<ToolExecutionRoundCall> calls,
            List<ToolExecutionResultMessage> endedResultMessages,
            Map<String, ToolExecutor> toolExecutors) {
        List<ChatMessage> results = new ArrayList<>(calls.size());
        Iterator<ToolExecutionResultMessage> endedResults = endedResultMessages.iterator();
        // An intermediate response callback can fail before any tool runs.
        var cause = calls.stream()
                .filter(ToolExecutionRoundCall::failed)
                .map(ToolExecutionRoundCall::request)
                .findFirst()
                .map(failed -> "tool '%s' %s".formatted(
                        failed.name(), toolExecutors.containsKey(failed.name()) ? "failed" : "does not exist"))
                .orElse("the request was stopped");
        for (ToolExecutionRoundCall call : calls) {
            if (call.result() == null) {
                results.add(buildSkippedToolResultMessage(call.request(), cause));
            } else {
                ToolExecutionResultMessage endedResult = endedResults.next();
                results.add(call.failed() ? failedToolResultMessage(call.request(), toolExecutors) : endedResult);
            }
        }
        return results;
    }

    private static ToolExecutionResultMessage failedToolResultMessage(
            ToolExecutionRequest request, Map<String, ToolExecutor> toolExecutors) {
        return failedToolResultMessage(request, toolExecutors.containsKey(request.name()));
    }

    private static ToolExecutionResultMessage failedToolResultMessage(ToolExecutionRequest request, boolean toolExists) {
        return ToolExecutionResultMessage.builder()
                .id(request.id())
                .toolName(request.name())
                .text(failedToolResultText(request, toolExists))
                .isError(true)
                .build();
    }

    private static String failedToolResultText(ToolExecutionRequest request, boolean toolExists) {
        return "Tool '" + request.name() + "' " + (toolExists ? "failed" : "does not exist")
                + ", so the request was stopped";
    }

    private static ToolExecutionResultMessage buildSkippedToolResultMessage(
            ToolExecutionRequest request, String cause) {
        return ToolExecutionResultMessage.builder()
                .id(request.id())
                .toolName(request.name())
                .text("Tool '%s' was not executed because %s".formatted(request.name(), cause))
                .isError(true)
                .build();
    }

    private static void addSuppressedUnlessSame(Throwable error, Throwable suppressed) {
        if (suppressed != error) {
            error.addSuppressed(suppressed);
        }
    }

    /**
     * Saves, in the chat memory, a result for every call of a completed round whose tool error fails the invocation in
     * the {@code CompletableFuture} and reactive modes, right before the invocation fails with {@code error}, so that no
     * tool call in the chat memory is left without a result (most providers reject such a history on the next
     * request). A call that failed with an exception gets a result that says that its tool failed (or does not exist);
     * the exception itself is not included, so that nothing from it reaches the LLM. The other calls get their result
     * from {@code resultMessages}. A failure while saving is added as suppressed to {@code error}: the returned future
     * always completes normally, and this method never throws.
     *
     * @param chatMemory     the chat memory, or {@code null} when the AI Service has none (then nothing is saved)
     * @param round          the completed round
     * @param resultMessages the result of each call of the round, in its order, as returned by
     *                       {@link #processToolResultsOfFailedRound} (and rewritten by the rollback of the round)
     * @param toolExecutors  the executors of the tools of the invocation, by tool name: a call that failed because its
     *                       tool has no executor (the LLM called a tool that does not exist) gets a result that says
     *                       that the tool does not exist
     * @param error          the error the invocation fails with
     * @since 1.25.0
     */
    @Internal
    public CompletableFuture<Void> saveResultsOfFailedRoundAsync(
            @Nullable ChatMemory chatMemory,
            ToolExecutionRound.Outcome round,
            List<ToolExecutionResultMessage> resultMessages,
            Map<String, ToolExecutor> toolExecutors,
            Throwable error) {
        if (chatMemory == null) {
            return CompletableFuture.completedFuture(null);
        }
        return failOnThrow(() -> chatMemory.addAsync(
                        resultsOfFailedRound(ToolExecutionRound.callsOf(round), resultMessages, toolExecutors)))
                .handle((ignored, saveError) -> {
                    if (saveError != null) {
                        addSuppressedUnlessSame(error, unwrapCompletionException(saveError));
                    }
                    return null;
                });
    }

    /**
     * The calls of a round that ended, with a result or a failure, in the order of the LLM: a blocking round stops at
     * the first call that fails, and a call that never ran has no result.
     */
    private static List<ToolExecutionRoundCall> endedCalls(ToolExecutionRound.Outcome outcome) {
        return ToolExecutionRound.callsOf(outcome).stream()
                .filter(call -> call.result() != null)
                .toList();
    }

    /**
     * Records one completed round's successful compensable tool executions into the shared {@code accumulator} and
     * returns the first errored tool's name (or {@code null}). The caller MUST hold the monitor of {@code accumulator}
     * across this call together with whatever "round is complete" handoff it performs (e.g. clearing the inflight
     * round), so that a concurrent cancellation - which reads that handoff and snapshots the accumulator under the same
     * monitor - observes this round's tools as present once it sees the round released. Used by the reactive streaming
     * path; the result messages are derived the same way as the cancellation path ({@link #toResultMessage}).
     * <p>
     * The calls are known by their requests and results only, so a tool is compensable here when it has a
     * {@code @CompensateFor} method: the compensating action of an {@link AiServiceTool}
     * ({@link AiServiceTool#compensatingAction()}) needs the overload that takes the
     * {@link ToolExecutionRound.Outcome}.
     *
     * @since 1.20.0
     * @deprecated Of calls executed with equal requests, which a model that sends no tool call ids can make,
     *             {@code toolResults} holds only one result, so every copy is collected with that result. Use
     *             {@link #collectCompensableRound(ToolExecutionRound.Outcome, List, InvocationContext)}, which
     *             handles the calls by position.
     */
    @Deprecated(since = "1.25.0")
    public String collectCompensableRound(
            List<ToolExecutionRequest> toolExecutionRequests,
            Map<ToolExecutionRequest, ToolExecutionResult> toolResults,
            List<CompensableToolExecution> compensableExecutions,
            InvocationContext invocationContext) {
        var calls = unguardedCalls(toolExecutionRequests, toolResults, null);
        collectCompensableRound(calls, compensableExecutions, invocationContext);
        return firstFailedCall(calls).map(FailedCall::toolName).orElse(null);
    }

    /**
     * As {@link #collectCompensableRound(List, Map, List, InvocationContext)}, for a completed {@link
     * ToolExecutionRound} whose calls may have gone through tool guardrails, before it is passed to {@link
     * #compensateCollectedRoundAsync(ToolExecutionRound.Outcome, List, List, boolean, ChatMemory, List,
     * InvocationContext, AiServiceListenerRegistrar, Consumer, Throwable)}.
     *
     * @param round the completed round
     * @since 1.25.0
     */
    public void collectCompensableRound(
            ToolExecutionRound.Outcome round,
            List<CompensableToolExecution> compensableExecutions,
            InvocationContext invocationContext) {
        collectCompensableRound(ToolExecutionRound.callsOf(round), compensableExecutions, invocationContext);
    }

    private void collectCompensableRound(
            List<ToolExecutionRoundCall> calls,
            List<CompensableToolExecution> compensableExecutions,
            InvocationContext invocationContext) {
        List<ToolExecutionResultMessage> resultMessages = calls.stream()
                .map(this::resultMessageOrFailed)
                .toList();
        collectCompensable(calls, resultMessages, compensableExecutions, invocationContext);
    }

    // the conversion error is reported where the results are processed, not here
    private ToolExecutionResultMessage resultMessageOrFailed(ToolExecutionRoundCall call) {
        try {
            return toResultMessage(call);
        } catch (RuntimeException conversionError) {
            return failedToolResultMessage(call.request(), true);
        }
    }

    private List<ToolExecutionResultMessage> resultMessages(List<ToolExecutionRoundCall> calls) {
        return calls.stream()
                .map(this::toResultMessage)
                .toList();
    }

    /**
     * The first call of a round that ended as an error result the LLM sees, and why it rolls the other tools back.
     */
    private static Optional<FailedCall> firstFailedCall(List<ToolExecutionRoundCall> calls) {
        return calls.stream()
                .filter(call -> call.result().isError())
                .findFirst()
                .map(call -> new FailedCall(call.request().name(), call.compensationReason()));
    }

    private record FailedCall(String toolName, CompensationReason reason) {}

    private void collectCompensable(
            List<ToolExecutionRoundCall> calls,
            List<ToolExecutionResultMessage> resultMessages,
            List<CompensableToolExecution> compensableExecutions,
            InvocationContext invocationContext) {

        for (int i = 0; i < calls.size(); i++) {
            ToolExecutionRoundCall call = calls.get(i);
            ToolExecutionRequest request = call.request();
            ToolExecutionResult result = call.result();
            // a tool is compensable if it ran successfully, whatever its output guardrails made of the result: its
            // compensating action gets the result it ran with, and its compensation events the guarded result
            BiFunction<ToolExecution, InvocationContext, CompletableFuture<Void>> compensatingAction =
                    call.compensatingAction();
            if (compensatingAction != null) {
                ToolExecution toolExecution = call.compensationExecution(invocationContext);
                ToolExecution guardedExecution = ToolExecution.builder()
                        .request(request)
                        .result(result)
                        .invocationContext(invocationContext)
                        .resultReplaced(call.isResultReplaced())
                        .build();
                compensableExecutions.add(new CompensableToolExecution(
                        toolExecution,
                        guardedExecution,
                        resultMessages.get(i),
                        call::resultContentsForLlm,
                        compensatingAction));
            }
        }
    }

    private static CompletableFuture<Void> toVoidFuture(@Nullable Object result, Type declaredType) {
        CompletableFuture<?> future = DefaultToolExecutor.toCompletableFuture(result, declaredType);
        if (future == null) {
            return CompletableFuture.completedFuture(null);
        }
        return future.thenApply(ignored -> null);
    }

    /**
     * Creates the accumulator the {@code compensableExecutions} are collected into across tool-calling rounds, or
     * {@code null} when compensation is disabled.
     *
     * @since 1.20.0
     */
    public List<CompensableToolExecution> newCompensableExecutionsAccumulator() {
        return compensateOnToolErrors ? new ArrayList<>() : null;
    }

    /**
     * Replaces, in this round's {@code resultMessages}, the results of the tools of this round that were rolled back,
     * and returns the other rolled-back tools: those of the earlier rounds, whose results are in the chat memory. The
     * results of this round are not in the chat memory yet. The tools of this round were collected last, in the order
     * of their positions, so a rolled-back tool is matched, from the last one, to the last compensable call not matched
     * yet that was executed with the same request, by identity: two calls with equal requests, or with the same request
     * instance, keep their own results. A result that is already an error, the message of the tool guardrail that
     * rejected the result of a tool that ran, is kept as it is (with the note after an input rewrite) instead of the
     * rolled-back text.
     */
    private List<RolledBackTool> rewriteCurrentResults(
            List<ToolExecutionRoundCall> calls,
            List<ToolExecutionResultMessage> resultMessages,
            List<RolledBackTool> rolledBack,
            CompensationReason reason,
            @Nullable String failedToolName) {
        List<RolledBackTool> ofEarlierRounds = new ArrayList<>();
        boolean[] matched = new boolean[calls.size()];
        for (int i = rolledBack.size() - 1; i >= 0; i--) {
            RolledBackTool tool = rolledBack.get(i);
            int index = lastIndexOfUnmatchedCompensable(
                    calls, matched, tool.compensable().guardedExecution().request());
            if (index >= 0) {
                matched[index] = true;
                if (!calls.get(index).result().isError()) {
                    resultMessages.set(
                            index, rolledBackResultMessage(resultMessages.get(index), tool, reason, failedToolName));
                }
            } else {
                ofEarlierRounds.add(0, tool);
            }
        }
        return ofEarlierRounds;
    }

    // by identity: the same tool call can be requested again, with the same id or without an id
    private int lastIndexOfUnmatchedCompensable(
            List<ToolExecutionRoundCall> calls, boolean[] matched, ToolExecutionRequest request) {
        for (int i = calls.size() - 1; i >= 0; i--) {
            ToolExecutionRoundCall call = calls.get(i);
            if (!matched[i] && (call.request() == request) && (call.compensatingAction() != null)) {
                return i;
            }
        }
        return -1;
    }

    // by identity: the same tool call can be requested again, with the same id or without an id
    private static int indexOf(List<ToolExecutionRequest> requests, ToolExecutionRequest request) {
        for (int i = 0; i < requests.size(); i++) {
            if (requests.get(i) == request) {
                return i;
            }
        }
        return -1;
    }

    private static List<RolledBackTool> withoutToolsOf(
            List<RolledBackTool> rolledBack, @Nullable Collection<ToolExecutionRequest> requests) {
        if (requests == null || requests.isEmpty()) {
            return rolledBack;
        }
        List<ToolExecutionRequest> excluded = List.copyOf(requests);
        return rolledBack.stream()
                .filter(tool -> indexOf(excluded, tool.compensable().guardedExecution().request()) < 0)
                .toList();
    }

    private void rewriteChatMemoryForCompensatedTools(
            @Nullable List<ChatMessage> messages,
            @Nullable ChatMemory chatMemory,
            List<RolledBackTool> rolledBack,
            CompensationReason reason,
            @Nullable String failedToolName) {
        if (rolledBack.isEmpty() || (chatMemory == null && messages == null)) {
            return;
        }
        List<ChatMessage> memoryMessages = chatMemory != null ? new ArrayList<>(chatMemory.messages()) : messages;
        replaceCompensatedMessages(memoryMessages, rolledBack, reason, failedToolName);
        if (chatMemory != null) {
            chatMemory.set(memoryMessages);
        }
    }

    private CompletableFuture<Void> rewriteChatMemoryForCompensatedToolsAsync(
            @Nullable List<ChatMessage> messages,
            @Nullable ChatMemory chatMemory,
            List<RolledBackTool> rolledBack,
            CompensationReason reason,
            @Nullable String failedToolName) {
        return failOnThrow(() -> {
            if (rolledBack.isEmpty() || (chatMemory == null && messages == null)) {
                return CompletableFuture.completedFuture(null);
            }
            if (chatMemory == null) {
                replaceCompensatedMessages(messages, rolledBack, reason, failedToolName);
                return CompletableFuture.completedFuture(null);
            }
            return chatMemory.messagesAsync().thenCompose(memoryMessages -> {
                List<ChatMessage> rewritten = new ArrayList<>(memoryMessages);
                replaceCompensatedMessages(rewritten, rolledBack, reason, failedToolName);
                return chatMemory.setAsync(rewritten);
            });
        });
    }

    /**
     * Replaces the results of the rolled-back tools in {@code memoryMessages}. A tool call id can repeat (also within
     * an invocation) or be missing, so a result is matched by id, tool name and contents, and the tools are matched
     * newest first, each one below the result matched for the tool after it, so that each tool gets its own result. A
     * result that is not found (for example because the chat memory evicted or changed it) is left as it is, and this
     * is logged at DEBUG level. A result that is already an error, the message of the tool guardrail that rejected the
     * result of a tool that ran, is kept as it is (with the note after an input rewrite) instead of the rolled-back
     * text, so it is not looked for.
     */
    private void replaceCompensatedMessages(
            List<ChatMessage> memoryMessages,
            List<RolledBackTool> rolledBack,
            CompensationReason reason,
            @Nullable String failedToolName) {
        int searchBefore = memoryMessages.size();
        for (int i = rolledBack.size() - 1; i >= 0; i--) {
            RolledBackTool tool = rolledBack.get(i);
            ToolExecutionResultMessage original = tool.compensable().resultMessage();
            if (Boolean.TRUE.equals(original.isError())) {
                continue;
            }
            int index = lastIndexOfResult(memoryMessages, original, searchBefore);
            if (index < 0) {
                log.debug(
                        "Tool '{}' (tool call id: {}) was rolled back, but its result was not found in the chat"
                                + " memory, so it was not rewritten there",
                        original.toolName(),
                        original.id());
                continue;
            }
            memoryMessages.set(index, rolledBackResultMessage(original, tool, reason, failedToolName));
            searchBefore = index;
        }
    }

    private static int lastIndexOfResult(
            List<ChatMessage> memoryMessages, ToolExecutionResultMessage original, int searchBefore) {
        for (int i = searchBefore - 1; i >= 0; i--) {
            if (memoryMessages.get(i) instanceof ToolExecutionResultMessage candidate
                    && isResultOfSameToolCall(candidate, original)) {
                return i;
            }
        }
        return -1;
    }

    private static boolean isResultOfSameToolCall(
            ToolExecutionResultMessage candidate, ToolExecutionResultMessage original) {
        return Objects.equals(candidate.id(), original.id())
                && Objects.equals(candidate.toolName(), original.toolName())
                && Objects.equals(candidate.contents(), original.contents())
                && !Boolean.TRUE.equals(candidate.isError());
    }

    /**
     * Builds the result that replaces {@code original}, the result of a tool that was rolled back: it tells the LLM
     * that the tool was executed successfully, why it was rolled back, and whether the rollback failed. The exception
     * of a failed compensating action is not included, so that nothing internal reaches the LLM.
     */
    private ToolExecutionResultMessage rolledBackResultMessage(
            ToolExecutionResultMessage original,
            RolledBackTool rolledBack,
            CompensationReason reason,
            @Nullable String failedToolName) {
        String toolName = rolledBack.compensable().toolExecution().request().name();
        String cause;
        if (reason == CompensationReason.INVOCATION_CANCELLED) {
            cause = "the invocation was cancelled";
        } else if (failedToolName != null) {
            cause = "tool '" + failedToolName + "' failed";
        } else {
            cause = "another tool failed";
        }
        String text = rolledBack.compensationError() == null
                ? "Tool '" + toolName + "' was executed successfully but was rolled back because " + cause
                : "Tool '" + toolName + "' was executed successfully. It had to be rolled back because " + cause
                        + ", but the rollback failed, so its effects may still be in place";
        return original.toBuilder()
                .contents(rolledBack.compensable().resultContentsForLlm().apply(List.of(TextContent.from(text))))
                .isError(true)
                .build();
    }

    /**
     * A tool that was rolled back, with the error of its compensating action, or {@code null} when the compensating
     * action succeeded.
     */
    private record RolledBackTool(CompensableToolExecution compensable, @Nullable Throwable compensationError) {}

    /**
     * A compensable tool that ran: the execution its compensating action gets, with the result of the tool as it ran
     * (before its output guardrails, which may have redacted what the undo needs), and the execution its compensation
     * events carry, with the guarded result (after the output guardrails, as in the {@link ToolExecutedEvent}, and
     * without the note of an input rewrite).
     * Without tool guardrails, both carry the same result.
     * <p>
     * Public only so the streaming publisher (a different package) can hold the compensable-execution accumulator and
     * pass it back to compensateOnCancellationAsync(...); not part of the user-facing API.
     *
     * @param toolExecution    the execution for the compensating action, with the request the tool was executed with
     * @param guardedExecution the execution for the compensation events, with the request the call is reported with
     *                         (the call of the final response when the call was started before it, and the arguments
     *                         an input guardrail rewrote), and the result the LLM sees
     * @param resultMessage    the result message of the call in the history, which the rollback replaces
     * @param resultContentsForLlm the contents the LLM gets for contents of a result of the call, applied to the text
     *                             that replaces the result (see
     *                             {@link GuardedToolExecution#resultContentsForLlm(List)})
     * @param compensatingAction   the compensating action resolved after the tool executed: the
     *                             {@code @CompensateFor} method of its tool, or the action of its
     *                             {@link AiServiceTool} (see {@link AiServiceTool#compensatingAction()})
     */
    @Internal
    public record CompensableToolExecution(
            ToolExecution toolExecution,
            ToolExecution guardedExecution,
            ToolExecutionResultMessage resultMessage,
            UnaryOperator<List<Content>> resultContentsForLlm,
            BiFunction<ToolExecution, InvocationContext, CompletableFuture<Void>> compensatingAction) {}

    /**
     * Runs the compensating actions in reverse order, composed into a single future. Each action runs after the
     * previous one completes (compensation order matters); a failing action is logged and does not abort the rest.
     * A {@code void} compensating method completes immediately; a {@code CompletableFuture}-returning one runs
     * without blocking. The synchronous mode awaits the result. The future completes with the tools in the order of
     * {@code compensableExecutions}, each with the error of its compensating action, if it failed.
     */
    private CompletableFuture<List<RolledBackTool>> compensateToolsActions(
            List<CompensableToolExecution> compensableExecutions, InvocationContext invocationContext) {
        List<CompensableToolExecution> toCompensate = List.copyOf(compensableExecutions);
        Throwable[] compensationErrors = new Throwable[toCompensate.size()];
        CompletableFuture<Void> chain = CompletableFuture.completedFuture(null);
        for (int i = toCompensate.size() - 1; i >= 0; i--) {
            int index = i;
            ToolExecution toolExecution = toCompensate.get(i).toolExecution();
            String toolName = toolExecution.request().name();
            BiFunction<ToolExecution, InvocationContext, CompletableFuture<Void>> compensatingAction =
                    toCompensate.get(i).compensatingAction();
            chain = chain.thenCompose(ignored -> {
                CompletableFuture<Void> action =
                        failOnThrow(() -> compensatingAction.apply(toolExecution, invocationContext));
                return action.exceptionally(error -> {
                    Throwable cause = unwrapCompletionException(error);
                    log.warn("Compensating action failed for tool '{}': {}", toolName, cause.getMessage(), cause);
                    compensationErrors[index] = cause;
                    return null;
                });
            });
        }
        return chain.thenApply(ignored -> {
            List<RolledBackTool> rolledBack = new ArrayList<>(toCompensate.size());
            for (int i = 0; i < toCompensate.size(); i++) {
                rolledBack.add(new RolledBackTool(toCompensate.get(i), compensationErrors[i]));
            }
            return rolledBack;
        });
    }

    /**
     * Checks whether the tools requested by a model response may be executed.
     * <p>
     * A response that was cut off by the output token limit ({@link FinishReason#LENGTH}) can contain tool calls with
     * missing or incomplete arguments, or lack tool calls the model meant to make. Executing them would run application
     * code on input the model never completed, so the tool calls of such a response are refused.
     * <p>
     * Call this before the model's message is added to the chat memory, so that no tool call is left without a result.
     *
     * @param chatResponse     the response of the model
     * @param someToolsStarted whether tools of this response were already started while it was streaming
     * @return the exception to fail with instead of executing the tools, or {@code null} if the response may be acted on
     */
    public static @Nullable ResponseTruncatedException truncatedToolCallsError(
            ChatResponse chatResponse, boolean someToolsStarted) {
        if (chatResponse.finishReason() != FinishReason.LENGTH
                || !chatResponse.aiMessage().hasToolExecutionRequests()) {
            return null;
        }
        String message = "The model's response was cut off by the output token limit (finish reason: LENGTH) while it"
                + " was requesting tool calls, so its tool calls were refused. ";
        if (someToolsStarted) {
            message += "Tool calls that were complete were started while the response was streaming, before it was cut"
                    + " off, so they may have run. ";
        }
        return new ResponseTruncatedException(
                message + "Give the chat model a higher output token limit.", chatResponse);
    }

    /**
     * Settles the tools that started while a response was streaming, once they have all ended, when the response turns
     * out to be cut off by the output token limit, right before the invocation fails with {@code error} (see
     * {@link #truncatedToolCallsError(ChatResponse, boolean)}). The response is not in the history, so no result of the
     * round is saved. A {@link ToolExecutedEvent} is fired for each call that ran, and then:
     * <ul>
     *     <li>when a call of the round failed, or ended as an error result, the round fails the way a round with a
     *     tool error does: cross-agent compensation is told, and when compensation on tool errors is enabled, the tools
     *     with a compensating action that ran successfully in this round and in the earlier rounds are rolled back,
     *     with the reason of the failed call;</li>
     *     <li>otherwise, when compensation on tool errors is enabled, the tools with a compensating action that ran
     *     successfully in this round are rolled back, with the reason
     *     {@link CompensationReason#RESPONSE_TRUNCATED}; the tools of the earlier rounds are kept. When it is
     *     disabled, the calls are reported to cross-agent compensation, like any call that ran.</li>
     * </ul>
     * The failure of a call, and the failure of a compensating action, are added as suppressed to {@code error}. The
     * returned future fails when the rollback fails, for example while rewriting the chat memory.
     *
     * @param round              the round of the response
     * @param outcome            the calls of the round that started, once they have all ended
     * @param error              the exception the invocation fails with
     * @param compensableExecutions the compensable tools collected across rounds, or {@code null} when compensation is
     *                              disabled
     * @param chatMemory         the chat memory, or {@code null} when the AI Service has none
     * @param messages           the messages of the invocation, rewritten when {@code chatMemory} is {@code null}
     * @param streamEventEmitter receives an event per rolled-back tool to relay into the event stream, or {@code null}
     *                           when there is no event stream
     */
    @Internal
    public CompletableFuture<Void> settleTruncatedRoundAsync(
            ToolExecutionRound round,
            ToolExecutionRound.Outcome outcome,
            ResponseTruncatedException error,
            @Nullable List<CompensableToolExecution> compensableExecutions,
            @Nullable ChatMemory chatMemory,
            @Nullable List<ChatMessage> messages,
            @Nullable Consumer<AiServiceStreamingEvent.ToolCompensatedEvent> streamEventEmitter) {
        return failOnThrow(() -> {
            InvocationContext invocationContext = round.invocationContext();
            AiServiceListenerRegistrar listenerRegistrar = round.listenerRegistrar();
            fireEventsOfFailedRound(invocationContext, round, listenerRegistrar);
            outcome.firstError().ifPresent(failure -> addSuppressedUnlessSame(error, failure));

            List<ToolExecutionRoundCall> calls = endedCalls(outcome);
            List<ToolExecutionResultMessage> resultMessages =
                    calls.stream().map(this::resultMessageOrFailed).collect(Collectors.toCollection(ArrayList::new));
            boolean anyToolErrored = calls.stream().anyMatch(call -> call.result().isError());

            if (anyToolErrored || !compensateOnToolErrors) {
                calls.forEach(call -> reportCompensableToolExecution(call, invocationContext));
            }
            if (anyToolErrored && (onToolExecutionError != null)) {
                onToolExecutionError.accept(invocationContext);
            }
            if (!compensateOnToolErrors || (compensableExecutions == null)) {
                return CompletableFuture.completedFuture(null);
            }
            if (anyToolErrored) {
                return rollBackIfNeededAsync(
                        calls,
                        resultMessages,
                        compensableExecutions,
                        true,
                        chatMemory,
                        messages,
                        invocationContext,
                        listenerRegistrar,
                        streamEventEmitter,
                        false,
                        error);
            }
            List<CompensableToolExecution> ofThisRound = new ArrayList<>();
            collectCompensable(calls, resultMessages, ofThisRound, invocationContext);
            if (ofThisRound.isEmpty()) {
                return CompletableFuture.completedFuture(null);
            }
            return compensateToolsActions(ofThisRound, invocationContext).thenAccept(rolledBack -> {
                addCompensationErrorsAsSuppressed(rolledBack, error);
                fireCompensatedEvents(
                        rolledBack,
                        CompensationReason.RESPONSE_TRUNCATED,
                        invocationContext,
                        listenerRegistrar,
                        streamEventEmitter);
            });
        });
    }

    public static boolean shouldReturnImmediately(boolean anyToolErrored, List<ReturnBehavior> returnBehaviors) {
        if (anyToolErrored) {
            return false; // if any tool call failed, LLM should receive an error so that it can attempt to fix it
        }
        if (returnBehaviors.isEmpty()) {
            return false;
        }
        if (returnBehaviors.get(returnBehaviors.size() - 1) == IMMEDIATE_IF_LAST) {
            return true;
        }
        return returnBehaviors.stream().allMatch(rb -> rb == IMMEDIATE || rb == IMMEDIATE_IF_LAST);
    }

    /**
     * Re-evaluates {@linkplain ToolProvider#isDynamic() dynamic} tool providers and returns
     * an updated {@link ToolServiceContext} with any newly provided tool specifications and executors.
     * <p>
     * Non-dynamic providers are not re-called — their tools remain unchanged.
     * Tools returned by dynamic providers are only added, never removed: once a tool
     * is present in the context, it stays for the remainder of the AI service invocation.
     *
     * @since 1.13.0
     */
    public static ToolServiceContext refreshDynamicProviders(
            ToolServiceContext toolServiceContext, List<ChatMessage> messages, InvocationContext invocationContext) {
        if (toolServiceContext == null) {
            return null;
        }

        List<ToolProvider> dynamicProviders = toolServiceContext.dynamicToolProviders();
        if (dynamicProviders.isEmpty()) {
            return toolServiceContext;
        }

        UserMessage userMessage = invocationContext.userMessage();
        if (userMessage == null) {
            userMessage = UserMessage.findLast(messages).orElse(null);
        }
        if (userMessage == null) {
            return toolServiceContext;
        }

        ToolProviderRequest request = ToolProviderRequest.builder()
                .invocationContext(invocationContext)
                .userMessage(userMessage)
                .messages(messages)
                .build();

        List<ToolSpecification> newEffectiveTools = new ArrayList<>(toolServiceContext.effectiveTools());
        List<ToolSpecification> newAvailableTools = new ArrayList<>(toolServiceContext.availableTools());
        Map<String, ToolExecutor> newToolExecutors = new HashMap<>(toolServiceContext.toolExecutors());
        Map<String, ReturnBehavior> newReturnBehaviors = new HashMap<>(toolServiceContext.returnBehaviors());
        Map<String, ToolKey> newToolGuardrailKeys =
                new HashMap<>(toolServiceContext.toolGuardrailKeys());
        Map<String, AiServiceTool> newTools = new HashMap<>(toolServiceContext.tools());
        boolean changed = false;

        for (ToolProvider dynamicProvider : dynamicProviders) {
            ToolProviderResult result = dynamicProvider.provideTools(request);
            if (result != null) {
                for (AiServiceTool tool : result.aiServiceTools()) {
                    if (!newToolExecutors.containsKey(tool.name())) {
                        newEffectiveTools.add(tool.toolSpecification());
                        newAvailableTools.add(tool.toolSpecification());
                        newToolExecutors.put(tool.name(), tool.toolExecutor());
                        newReturnBehaviors.put(tool.name(), tool.returnBehavior());
                        bindTool(toolServiceContext.toolGuardrailService().orElse(null), tool, newToolGuardrailKeys);
                        newTools.put(tool.name(), tool);
                        changed = true;
                    }
                }
            }
        }

        if (!changed) {
            return toolServiceContext;
        }

        return toolServiceContext.toBuilder()
                .effectiveTools(newEffectiveTools)
                .availableTools(newAvailableTools)
                .toolExecutors(newToolExecutors)
                .returnBehaviors(newReturnBehaviors)
                .toolGuardrailKeys(newToolGuardrailKeys)
                .tools(newTools)
                .build();
    }

    private static void fireFailedToolExecutedEvent(
            InvocationContext invocationContext,
            ToolExecutionRequest request,
            Throwable error,
            AiServiceListenerRegistrar listenerRegistrar) {
        if (listenerRegistrar != null) {
            listenerRegistrar.fireEvent(ToolExecutedEvent.builder()
                    .invocationContext(invocationContext)
                    .request(request)
                    .resultText(errorText(error))
                    .isError(true)
                    .build());
        }
    }

    private void fireToolExecutedEvent(
            InvocationContext invocationContext,
            ToolExecutionRequest request,
            ToolExecution toolExecution,
            AiServiceListenerRegistrar listenerRegistrar) {
        listenerRegistrar.fireEvent(ToolExecutedEvent.builder()
                .invocationContext(invocationContext)
                .request(request)
                .resultContents(toolExecution.resultContents())
                .isError(toolExecution.hasFailed())
                .build());
    }

    private void fireRequestIssuedEvent(
            ChatRequest chatRequest,
            InvocationContext invocationContext,
            AiServiceListenerRegistrar listenerRegistrar) {
        listenerRegistrar.fireEvent(AiServiceRequestIssuedEvent.builder()
                .invocationContext(invocationContext)
                .request(chatRequest)
                .build());
    }

    private void fireResponseReceivedEvent(
            ChatRequest chatRequest,
            ChatResponse chatResponse,
            InvocationContext invocationContext,
            AiServiceListenerRegistrar listenerRegistrar) {

        listenerRegistrar.fireEvent(AiServiceResponseReceivedEvent.builder()
                .invocationContext(invocationContext)
                .request(chatRequest)
                .response(chatResponse)
                .build());
    }

    /**
     * Executes the tool calls of {@code aiMessage}, which is already in the history ({@code chatMemory}, or {@code
     * messages} without a memory), and reports the calls as they were executed, their results and the messages for the
     * rest of the round. When a call fails with an exception that ends the invocation, the round is failed first (see
     * {@link ToolExecutionRound#failBeforeRethrow}), so that the compensable tools are rolled back before the exception
     * is thrown.
     */
    private ToolExecutionRound.Outcome executeTools(
            AiMessage aiMessage,
            ToolServiceContext toolServiceContext,
            List<CompensableToolExecution> compensableExecutions,
            ChatMemory chatMemory,
            List<ChatMessage> messages,
            InvocationContext invocationContext,
            AiServiceListenerRegistrar listenerRegistrar,
            ToolExecutionRound decidedRound) {
        var round = (decidedRound != null)
                ? decidedRound
                : startRound(toolServiceContext, invocationContext, listenerRegistrar);
        return executeToolsOrThrow(
                round, aiMessage.toolExecutionRequests(), compensableExecutions, chatMemory, messages);
    }

    /**
     * Runs a complete round using synchronous tool contracts. A configured executor runs multiple calls
     * concurrently. A failed round reports its events and completes the history before the error propagates.
     *
     * @since 1.26.0
     */
    @Internal
    public ToolExecutionRound.Outcome executeToolsOrThrow(
            ToolExecutionRound round,
            List<ToolExecutionRequest> toolRequests,
            @Nullable List<CompensableToolExecution> compensableExecutions,
            @Nullable ChatMemory chatMemory,
            List<ChatMessage> messages) {
        // when there is only one tool to execute, it doesn't make sense to do it in a separate thread
        Optional<Throwable> errorToRethrow = ((executor != null) && (toolRequests.size() > 1))
                ? executeConcurrently(toolRequests, round, round.invocationContext())
                : executeSequentially(toolRequests, round);
        errorToRethrow.ifPresent(error -> {
            round.failBeforeRethrow(toolRequests, error, compensableExecutions, chatMemory, messages);
            throwUnchecked(error);
        });
        return round.complete();
    }

    /**
     * Runs the calls synchronously and leaves failure handling and compensation to the runner.
     * The caller checks cancellation before processing the outcome, including its first error.
     *
     * @since 1.26.0
     */
    @Internal
    public ToolExecutionRound.Outcome executeToolsAndCollectOutcome(
            ToolExecutionRound round, List<ToolExecutionRequest> calls) {
        if ((executor != null) && (calls.size() > 1)) {
            var worker = CapturedContextSupport.restoringIn(executor, round.invocationContext());
            var dispatched = IntStream.range(0, calls.size())
                    .mapToObj(i -> round.executeToolAsync(i, calls.get(i), null, null, worker))
                    .toList();
            // Joining each call keeps an earlier ordinary failure from hiding a later fatal error.
            for (var execution : dispatched) {
                try {
                    execution.join();
                } catch (CompletionException | CancellationException failure) {
                    if (unwrapCompletionException(failure) instanceof VirtualMachineError fatal) {
                        throw fatal;
                    }
                    // The round recorded this failure. Still wait for the other calls before cleanup.
                }
            }
        } else {
            executeSequentially(calls, round);
        }
        return round.buildSettledOutcome();
    }

    private static void throwUnchecked(Throwable error) {
        if (error instanceof Error e) {
            throw e;
        }
        throw (RuntimeException) error;
    }

    /**
     * Starts a round of tool execution: the tool calls of one model response. The round is the only way to execute them
     * through the tool guardrails: {@link ToolExecutionRound#executeTool} / {@link ToolExecutionRound#startTool}
     * execute a call, and {@link ToolExecutionRound#complete} / {@link ToolExecutionRound#completeAsync} report the
     * round.
     * <p>
     * The round applies the tool guardrails of the {@linkplain ToolServiceContext#toolGuardrailService() tool guardrail
     * service} of {@code toolServiceContext}: a tool that the context has a {@linkplain
     * ToolServiceContext#toolGuardrailKeys() key} for runs the guardrails of its key, and a tool without a key is bound
     * on demand, so it gets at least the guardrails that apply to every tool. A context without a tool guardrail service
     * gets the one of this service, if it has one: the tools registered on this service keep their keys, and the other
     * tools are bound on demand. Create the context with
     * {@link #createContext(InvocationContext, UserMessage, List, GuardrailRequestParams)}, which binds the tools of
     * this service and of its tool providers, and carries the parameters the tool guardrails get.
     *
     * @param toolServiceContext the context of the tools of the invocation; {@code null} for a round without tools
     * @param listenerRegistrar  the registrar of the invocation, for the events of the round; may be {@code null}
     */
    @Internal
    public ToolExecutionRound startRound(
            ToolServiceContext toolServiceContext,
            InvocationContext invocationContext,
            AiServiceListenerRegistrar listenerRegistrar) {
        return startRound(toolServiceContext, invocationContext, listenerRegistrar, null);
    }

    /**
     * As {@link #startRound(ToolServiceContext, InvocationContext, AiServiceListenerRegistrar)}, for a round that stops
     * when {@code cancellation} is canceled: no tool is started any more, and a call whose input guardrails are in
     * flight is canceled. A tool that has started is not interrupted: its call is canceled when the tool ends, so that
     * output guardrails in flight do not hold up the rollback.
     *
     * @param cancellation canceled when the invocation is canceled; may be {@code null}
     */
    @Internal
    public ToolExecutionRound startRound(
            ToolServiceContext toolServiceContext,
            InvocationContext invocationContext,
            AiServiceListenerRegistrar listenerRegistrar,
            CompletableFuture<?> cancellation) {
        return ToolExecutionRound.start(
                this, withOwnGuardrailService(toolServiceContext), invocationContext, listenerRegistrar, cancellation);
    }

    /**
     * A context without a tool guardrail service gets the one of this service, so that the tool guardrails of the AI
     * service run whoever built the context: the tools registered on this service keep their keys, and the other tools
     * are bound on demand. An executor that is not the one registered under its name is another tool, so it is bound on
     * demand too.
     */
    private ToolServiceContext withOwnGuardrailService(ToolServiceContext toolServiceContext) {
        if ((toolServiceContext == null)
                || (this.toolGuardrailService == null)
                || toolServiceContext.toolGuardrailService().isPresent()
                || toolServiceContext.toolExecutors().isEmpty()) {
            return toolServiceContext;
        }
        Map<String, ToolKey> keysOfRegisteredExecutors = new HashMap<>();
        this.toolGuardrailKeys.forEach((toolName, key) -> {
            if (toolServiceContext.toolExecutors().get(toolName) == this.toolExecutors.get(toolName)) {
                keysOfRegisteredExecutors.put(toolName, key);
            }
        });
        return toolServiceContext.toBuilder()
                .toolGuardrailKeys(keysOfRegisteredExecutors)
                .toolGuardrailService(this.toolGuardrailService)
                .build();
    }

    /**
     * Initiates a single tool execution on the given {@code executor}, returning a future of its result, so that
     * concurrent tools overlap each other and the tail of the model stream.
     *
     * <p>
     * It applies the tool guardrails of the tools registered on this service. A tool that is not registered, such as a
     * tool of a {@link ToolProvider}, gets the tool guardrails that apply to every tool (and the ones on its method,
     * for a {@link DefaultToolExecutor}), but not the ones set on its {@link AiServiceTool}, which are not known here.
     * The tool guardrails get no listener registrar, so their events are not delivered. When the {@code executor}
     * rejects the tool, the returned future fails with the rejection.
     *
     * @since 1.20.0
     * @deprecated It cannot apply the tool guardrails of every tool, and it does not ask the tool call policy: when
     *             the AI Service has a tool call policy or tools that require approval, the returned future fails with
     *             an {@link UnsupportedFeatureException}. Use {@link #startRound(ToolServiceContext,
     *             InvocationContext, AiServiceListenerRegistrar)} and {@link
     *             ToolExecutionRound#startTool(int, ToolExecutionRequest, Consumer, Consumer, Executor)} instead, which
     *             apply them, with {@code decideRound(...)} or {@code decideRoundAsync(...)} for the policy.
     */
    @Deprecated(since = "1.25.0")
    public CompletableFuture<ToolExecutionResult> startTool(
            ToolExecutionRequest toolRequest,
            Map<String, ToolExecutor> toolExecutors,
            InvocationContext invocationContext,
            Consumer<BeforeToolExecution> externalBeforeToolExecution,
            Consumer<ToolExecution> externalAfterToolExecution,
            Executor executor) {
        return failOnThrow(() -> {
            ensureNoToolCallPolicyToSkip("startTool", toolExecutors.get(toolRequest.name()));
            return registeredToolsRound(toolExecutors, invocationContext)
                    .startTool(0, toolRequest, externalBeforeToolExecution, externalAfterToolExecution, executor);
        });
    }

    /**
     * Initiates a call of a round on the given {@code executor}, through the tool guardrails of the round, returning
     * a future of its result. Nothing is thrown: every failure fails the future, also a rejection of the
     * {@code executor}. Callers go through {@link ToolExecutionRound#startTool}.
     */
    CompletableFuture<ToolExecutionResult> startTool(
            ToolExecutionRound round,
            ToolExecutionRound.Call call,
            Map<String, ToolExecutor> toolExecutors,
            InvocationContext invocationContext,
            Consumer<BeforeToolExecution> externalBeforeToolExecution,
            Consumer<ToolExecution> externalAfterToolExecution,
            Executor executor) {
        return failOnThrow(() -> CompletableFuture.supplyAsync(
                        () -> executeToolAsync(
                                invocationContext,
                                toolExecutors,
                                round,
                                call,
                                externalBeforeToolExecution,
                                externalAfterToolExecution,
                                executor),
                        executor)
                .thenCompose(toolResultFuture -> toolResultFuture));
    }

    /**
     * The results of a round of tool executions, keeping successful and failed tools together so the caller can
     * compensate the tools that <b>did</b> succeed before failing the invocation with the tool error.
     *
     * @param results    every tool's result in request order; a tool that threw is represented by an
     *                   {@linkplain ToolExecutionResult#isError() error} result carrying its error text, so
     *                   downstream bookkeeping and compensation see a complete, ordered map
     * @param firstError the first tool failure in request order, or {@code null} if every tool succeeded
     * @since 1.20.0
     */
    public record CombinedToolResults(
            Map<ToolExecutionRequest, ToolExecutionResult> results, Throwable firstError) {}

    /**
     * Combines a set of in-flight (possibly already-started) tool executions into a single future of their results,
     * keyed and ordered by request. Unlike a short-circuiting combine, it does <b>not</b> stop on the first tool
     * failure: it waits for
     * all tool executions to settle and returns every result (a failed tool becomes an error result), together with
     * the first failure in request order. This lets the asynchronous AI Service modes, whose default
     * {@link ToolExecutionErrorHandler} rethrows execution errors, still run the compensating actions of the tools
     * that succeeded before failing the invocation with the tool error. The given map's iteration order determines
     * the result order, so pass a {@link LinkedHashMap} in request order.
     *
     * @since 1.20.0
     * @deprecated Calls executed with equal requests, which a model that sends no tool call ids can make, cannot be
     *             told apart by the map it takes nor by the one it returns. Use
     *             {@link ToolExecutionRound#completeAsync()}, which waits for every call of a round and reports them
     *             by position.
     */
    @Deprecated(since = "1.25.0")
    public static CompletableFuture<CombinedToolResults> combineToolResultsCollectingErrors(
            Map<ToolExecutionRequest, CompletableFuture<ToolExecutionResult>> futures) {
        return CompletableFuture.allOf(futures.values().toArray(new CompletableFuture[0]))
                // wait for ALL futures to complete (normally or not), then collect below in request order
                .handle((ignored, ignoredError) -> ignored)
                .thenApply(ignored -> {
                    Map<ToolExecutionRequest, ToolExecutionResult> results = new LinkedHashMap<>();
                    Throwable firstError = null;
                    for (Map.Entry<ToolExecutionRequest, CompletableFuture<ToolExecutionResult>> entry :
                            futures.entrySet()) {
                        CompletableFuture<ToolExecutionResult> future = entry.getValue();
                        if (future.isCompletedExceptionally()) {
                            Throwable error = extractError(future);
                            if (firstError == null) {
                                firstError = error;
                            }
                            results.put(
                                    entry.getKey(),
                                    ToolExecutionResult.builder()
                                            .isError(true)
                                            .resultText(errorText(error))
                                            .build());
                        } else {
                            // getNow never blocks: all futures have already completed at this point
                            results.put(entry.getKey(), future.getNow(null));
                        }
                    }
                    return new CombinedToolResults(results, firstError);
                });
    }

    /**
     * Extracts the failure of an already-exceptionally-completed future without blocking, unwrapping the
     * {@link java.util.concurrent.CompletionException} that {@link CompletableFuture#getNow(Object)} wraps it in.
     */
    private static Throwable extractError(CompletableFuture<?> future) {
        try {
            future.getNow(null);
            return null; // unreachable: the future is completed exceptionally
        } catch (CancellationException e) {
            return e;
        } catch (Throwable e) {
            return unwrapCompletionException(e);
        }
    }

    CompletableFuture<ToolExecutionResult> executeToolAsync(
            InvocationContext invocationContext,
            Map<String, ToolExecutor> toolExecutors,
            ToolExecutionRound round,
            ToolExecutionRound.Call call,
            Consumer<BeforeToolExecution> externalBeforeToolExecution,
            Consumer<ToolExecution> externalAfterToolExecution,
            Executor executor) {
        return internalExecuteToolAsync(
                invocationContext,
                toolExecutors,
                round,
                call,
                nullSafeCombineConsumers(this.beforeToolExecution, externalBeforeToolExecution),
                nullSafeCombineConsumers(this.afterToolExecution, externalAfterToolExecution),
                executor);
    }

    /**
     * Non-blocking counterpart of {@link #internalExecuteTool(InvocationContext, Map, ToolExecutionRound, int,
     * ToolExecutionRequest, Consumer, Consumer)}. The {@code afterToolExecution} callback gets the call as the input
     * guardrails left it, and the guarded result.
     * <p>
     * A call that has not started when the invocation is canceled (it may have waited in the queue of the executor)
     * does not start: it gets neither callback, and the round fails it with a {@link CancellationException}.
     */
    private CompletableFuture<ToolExecutionResult> internalExecuteToolAsync(
            InvocationContext invocationContext,
            Map<String, ToolExecutor> toolExecutors,
            ToolExecutionRound round,
            ToolExecutionRound.Call call,
            Consumer<BeforeToolExecution> beforeToolExecution,
            Consumer<ToolExecution> afterToolExecution,
            Executor executor) {
        if (ToolExecutionRound.isNotRun(call)) {
            // denied or rejected: nothing of the call runs, not even the callbacks around a tool
            return CompletableFuture.completedFuture(round.recordNotRun(call).result());
        }
        var toolRequest = call.request();
        // checked before the callbacks: once the invocation is canceled, nothing of a call that has not started runs
        boolean isCanceledBeforeStart = round.isCancelled();
        if ((beforeToolExecution != null) && !isCanceledBeforeStart) {
            beforeToolExecution.accept(BeforeToolExecution.builder()
                    .request(toolRequest)
                    .invocationContext(invocationContext)
                    .build());
        }

        LocalDateTime startTime = LocalDateTime.now();

        ToolExecutor toolExecutor = toolExecutors.get(toolRequest.name());
        CompletableFuture<ToolExecutionResult> futureToolResult = isCanceledBeforeStart
                ? CompletableFuture.failedFuture(new CancellationException())
                : (toolExecutor == null)
                // a hallucinated tool name: there is no tool to guard
                ? round.recordAsync(
                        call,
                        () -> CurrentInvocation.callWith(
                                invocationContext, () -> applyToolHallucinationStrategy(toolRequest)))
                : round.executeAsync(
                        call,
                        request -> executeWithErrorHandlingAsync(
                                request,
                                toolExecutor,
                                invocationContext,
                                asyncArgumentsErrorHandler(),
                                asyncExecutionErrorHandler()),
                        argumentsError -> handleToolError(
                                argumentsError,
                                toolRequest,
                                invocationContext,
                                asyncArgumentsErrorHandler(),
                                asyncExecutionErrorHandler()),
                        executor);

        if ((afterToolExecution != null) && !isCanceledBeforeStart) {
            futureToolResult = futureToolResult.handle((toolResult, error) -> {
                // Emit the "after" notification for every terminated execution - success OR failure - so an
                // observer always sees a completed execution balancing the "before" one. A tool that threw (e.g.
                // under the default rethrow ToolExecutionErrorHandler) is reported with an error result
                // (hasFailed() == true); the future is kept failed so the invocation still aborts.
                ToolExecutionResult result = error == null
                        ? toolResult
                        : ToolExecutionResult.builder()
                                .isError(true)
                                .resultText(errorText(unwrapCompletionException(error)))
                                .build();
                afterToolExecution.accept(ToolExecution.builder()
                        .request(round.reportedRequest(call, error))
                        .result(result)
                        .startTime(startTime)
                        .finishTime(LocalDateTime.now())
                        .invocationContext(invocationContext)
                        .resultReplaced((error == null) && ToolExecutionRound.isResultReplaced(call))
                        .build());
                if (error != null) {
                    throw error instanceof CompletionException ce ? ce : new CompletionException(error);
                }
                return toolResult;
            });
        }
        return futureToolResult;
    }

    /**
     * Non-blocking counterpart of
     * {@link #executeWithErrorHandling(ToolExecutionRequest, ToolExecutor, InvocationContext, ToolArgumentsErrorHandler, ToolExecutionErrorHandler)}.
     * Applies the error handlers both to exceptions thrown synchronously from
     * {@link ToolExecutor#executeAsync(ToolExecutionRequest, InvocationContext)} and to failed futures.
     */
    private static CompletableFuture<ToolExecutionResult> executeWithErrorHandlingAsync(
            ToolExecutionRequest toolRequest,
            ToolExecutor toolExecutor,
            InvocationContext invocationContext,
            ToolArgumentsErrorHandler argumentsErrorHandler,
            ToolExecutionErrorHandler executionErrorHandler) {
        CompletableFuture<ToolExecutionResult> futureToolResult;
        try {
            futureToolResult = CurrentInvocation.callWith(
                    invocationContext, () -> toolExecutor.executeAsync(toolRequest, invocationContext));
        } catch (AsyncNotSupportedException e) {
            return CompletableFuture.failedFuture(e);
        } catch (Exception e) {
            return handleToolError(e, toolRequest, invocationContext, argumentsErrorHandler, executionErrorHandler);
        }
        return futureToolResult.exceptionallyCompose(error -> {
            Throwable cause = unwrapCompletionException(error);
            if (cause instanceof AsyncNotSupportedException) {
                return CompletableFuture.failedFuture(cause);
            }
            Exception exception = cause instanceof Exception e ? e : new RuntimeException(cause);
            return handleToolError(
                    exception, toolRequest, invocationContext, argumentsErrorHandler, executionErrorHandler);
        });
    }

    private static CompletableFuture<ToolExecutionResult> handleToolError(
            Exception e,
            ToolExecutionRequest toolRequest,
            InvocationContext invocationContext,
            ToolArgumentsErrorHandler argumentsErrorHandler,
            ToolExecutionErrorHandler executionErrorHandler) {
        try {
            return CompletableFuture.completedFuture(toolErrorResult(
                    e, toolRequest, invocationContext, argumentsErrorHandler, executionErrorHandler));
        } catch (Exception handlerException) {
            // also a checked exception that the handler did not declare, which fails the call as the blocking modes do
            return CompletableFuture.failedFuture(ToolErrors.asRuntimeException(handlerException));
        }
    }

    /**
     * Executes the calls of a round concurrently on the {@code executor} and waits for all of them, also when some
     * fail.
     *
     * @return the failure to rethrow: the first failure of a call, in the order of the LLM, wrapped in a
     *         {@link RuntimeException} when it is a checked exception; empty when no call failed
     */
    private Optional<Throwable> executeConcurrently(
            List<ToolExecutionRequest> toolRequests, ToolExecutionRound round, InvocationContext invocationContext) {
        Executor toolExecutor = CapturedContextSupport.restoringIn(executor, invocationContext);
        // a call that the executor rejects fails like a call that threw, and the other calls still run
        List<CompletableFuture<GuardedToolExecution>> futures = new ArrayList<>();
        for (int i = 0; i < toolRequests.size(); i++) {
            futures.add(round.executeToolAsync(i, toolRequests.get(i), null, null, toolExecutor));
        }

        // The round records the failure of every call (ToolExecutionRound#executeToolAsync), and reports each one with
        // its own ToolExecutedEvent (ToolExecutionRound#failBeforeRethrow). Only the first failure, in the order of the
        // LLM, is rethrown; the others are not attached to it.
        Throwable firstError = null;
        for (CompletableFuture<GuardedToolExecution> future : futures) {
            try {
                future.get();
            } catch (ExecutionException e) {
                if (e.getCause() instanceof VirtualMachineError vmError) {
                    throw vmError;
                }
                firstError = (firstError != null) ? firstError : e.getCause();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new RuntimeException(e);
            }
        }

        return Optional.ofNullable(firstError)
                .map(error -> (error instanceof RuntimeException) ? error : new RuntimeException(error));
    }

    /**
     * Executes the calls of a round one after the other, up to the first one that fails: the calls after it are not
     * executed.
     *
     * @return the failure of the call that failed, as it was thrown; empty when no call failed
     */
    private static Optional<Throwable> executeSequentially(
            List<ToolExecutionRequest> toolRequests, ToolExecutionRound round) {
        Throwable error = null;
        // Only the runner supplies a cancellation signal. Legacy blocking and resume rounds have none.
        for (int i = 0; (i < toolRequests.size()) && (error == null) && !round.isCancelled(); i++) {
            try {
                round.executeTool(i, toolRequests.get(i), null, null);
            } catch (VirtualMachineError e) {
                throw e;
            } catch (RuntimeException | Error e) {
                error = e;
            }
        }
        return Optional.ofNullable(error);
    }

    /**
     * Fires the events of a round that fails with an exception, reporting each call, by position, as the round knows
     * it (see {@link ToolExecutionRound#reportedRequest(ToolExecutionRound.Call)}). A call whose result cannot be
     * converted (for example when serializing the value its tool returned fails) is reported with a result that says
     * that its tool failed; the conversion error is reported where the results of the round are saved (see
     * {@link #failRoundBeforeRethrow}).
     */
    public static void fireEventsOfFailedRound(
            InvocationContext invocationContext,
            ToolExecutionRound round,
            AiServiceListenerRegistrar listenerRegistrar) {
        var calls = round.calls().stream()
                // a denied or rejected call did not run: no event
                .filter(call -> !ToolExecutionRound.isNotRun(call))
                .map(call -> {
                    ToolExecutionRequest request = round.reportedRequest(call);
                    return new FailedRoundCall(
                            request,
                            ToolExecutionRound.result(call)
                                    .map(result -> convertibleResult(request, result))
                                    .orElse(null),
                            ToolExecutionRound.error(call).orElse(null));
                })
                .toList();
        fireToolExecutedEventsOfFailedRound(invocationContext, calls, listenerRegistrar);
    }

    // the conversion error is reported where the results are saved, not here
    private static ToolExecutionResult convertibleResult(ToolExecutionRequest request, ToolExecutionResult result) {
        try {
            result.resultContents();
            return result;
        } catch (RuntimeException conversionError) {
            return ToolExecutionResult.builder()
                    .isError(true)
                    .resultText(failedToolResultText(request, true))
                    .build();
        }
    }

    /**
     * A call of a round that fails with an exception: the request it was executed with, its result if it returned, and
     * its exception if it threw, before or after it was executed. The exception wins.
     */
    private record FailedRoundCall(ToolExecutionRequest request, ToolExecutionResult result, Throwable error) {}

    /**
     * Fires a {@link ToolExecutedEvent} for each tool of a round that has terminated, in the order the tools were
     * requested, before a tool error that fails the invocation is rethrown: the tools that returned a result, and the
     * tools whose error is rethrown (with {@link ToolExecutedEvent#isError()} {@code true}). If a listener throws, the
     * remaining events are not fired and the listener's exception is added as suppressed to the first tool error, which
     * is the one the caller rethrows.
     * <p>
     * Of calls executed with equal requests, which a model that sends no tool call ids can make, {@code results} and
     * {@code errors} hold only one outcome, so every copy is reported with that outcome. A round reports each
     * of its calls on its own ({@link ToolExecutionRound#failBeforeRethrow}).
     */
    @Internal
    public static void fireToolExecutedEventsOfFailedRound(
            InvocationContext invocationContext,
            List<ToolExecutionRequest> toolRequests,
            Map<ToolExecutionRequest, ToolExecutionResult> results,
            Map<ToolExecutionRequest, Throwable> errors,
            AiServiceListenerRegistrar listenerRegistrar) {
        var calls = toolRequests.stream()
                .map(toolRequest -> new FailedRoundCall(toolRequest, results.get(toolRequest), errors.get(toolRequest)))
                .toList();
        fireToolExecutedEventsOfFailedRound(
                invocationContext, calls, errors.values().stream().findFirst(), listenerRegistrar);
    }

    private static void fireToolExecutedEventsOfFailedRound(
            InvocationContext invocationContext,
            List<FailedRoundCall> calls,
            AiServiceListenerRegistrar listenerRegistrar) {
        var firstError = calls.stream()
                .map(call -> Optional.ofNullable(call.error()))
                .flatMap(Optional::stream)
                .findFirst();
        fireToolExecutedEventsOfFailedRound(invocationContext, calls, firstError, listenerRegistrar);
    }

    /**
     * @param firstError the tool error the caller rethrows, to which a failure of a listener is added as suppressed
     */
    private static void fireToolExecutedEventsOfFailedRound(
            InvocationContext invocationContext,
            List<FailedRoundCall> calls,
            Optional<Throwable> firstError,
            AiServiceListenerRegistrar listenerRegistrar) {
        if (listenerRegistrar != null) {
            try {
                for (FailedRoundCall call : calls) {
                    // A call with both a result and an error failed after it was executed (an afterToolExecution
                    // callback that threw): it ended as a failure, as ToolExecutionRound reports it and rolls it back.
                    if (call.error() != null) {
                        fireFailedToolExecutedEvent(invocationContext, call.request(), call.error(), listenerRegistrar);
                    } else if (call.result() != null) {
                        listenerRegistrar.fireEvent(ToolExecutedEvent.builder()
                                .invocationContext(invocationContext)
                                .request(call.request())
                                .resultContents(call.result().resultContents())
                                .isError(call.result().isError())
                                .build());
                    }
                }
            } catch (RuntimeException listenerError) {
                firstError
                        .filter(toolError -> toolError != listenerError)
                        .ifPresent(toolError -> toolError.addSuppressed(listenerError));
            }
        }
    }

    /**
     * Executes a tool, blocking.
     * <p>
     * It applies the tool guardrails of the tools registered on this service. A tool that is not registered, such as a
     * tool of a {@link ToolProvider}, gets the tool guardrails that apply to every tool (and the ones on its method,
     * for a {@link DefaultToolExecutor}), but not the ones set on its {@link AiServiceTool}, which are not known here.
     * The tool guardrails get no listener registrar, so their events are not delivered.
     *
     * @deprecated It cannot apply the tool guardrails of every tool, and it does not ask the tool call policy: when
     *             the AI Service has a tool call policy or tools that require approval, it throws an
     *             {@link UnsupportedFeatureException}. Use {@link #startRound(ToolServiceContext, InvocationContext,
     *             AiServiceListenerRegistrar)} and {@link ToolExecutionRound#executeTool(int, ToolExecutionRequest,
     *             Consumer, Consumer)} instead, which apply them, with {@code decideRound(...)} for the policy.
     */
    @Deprecated(since = "1.25.0")
    public ToolExecutionResult executeTool(
            InvocationContext invocationContext,
            Map<String, ToolExecutor> toolExecutors,
            ToolExecutionRequest toolRequest,
            Consumer<BeforeToolExecution> externalBeforeToolExecution,
            Consumer<ToolExecution> externalAfterToolExecution) {
        ensureNoToolCallPolicyToSkip("executeTool", toolExecutors.get(toolRequest.name()));
        return registeredToolsRound(toolExecutors, invocationContext)
                .executeTool(0, toolRequest, externalBeforeToolExecution, externalAfterToolExecution)
                .result();
    }

    /**
     * A round for the deprecated methods that only have the executors: it applies the tool guardrails of this service
     * (see {@link #withOwnGuardrailService(ToolServiceContext)}).
     */
    private ToolExecutionRound registeredToolsRound(
            Map<String, ToolExecutor> toolExecutors, InvocationContext invocationContext) {
        var context = ToolServiceContext.builder().toolExecutors(toolExecutors).build();
        return startRound(context, invocationContext, null, null);
    }

    GuardedToolExecution executeTool(
            ToolExecutionRound round,
            InvocationContext invocationContext,
            Map<String, ToolExecutor> toolExecutors,
            ToolExecutionRound.Call call,
            Consumer<BeforeToolExecution> externalBeforeToolExecution,
            Consumer<ToolExecution> externalAfterToolExecution) {
        return internalExecuteTool(
                invocationContext,
                toolExecutors,
                round,
                call,
                nullSafeCombineConsumers(this.beforeToolExecution, externalBeforeToolExecution),
                nullSafeCombineConsumers(this.afterToolExecution, externalAfterToolExecution));
    }

    private static <T> Consumer<T> nullSafeCombineConsumers(Consumer<T> first, Consumer<T> second) {
        if (first != null && second != null) {
            return first.andThen(second);
        }
        return first != null ? first : second;
    }

    /**
     * Executes a call through the tool guardrails of {@code round}. The {@code afterToolExecution} callback gets the
     * call as the input guardrails left it, and the guarded result.
     */
    private GuardedToolExecution internalExecuteTool(
            InvocationContext invocationContext,
            Map<String, ToolExecutor> toolExecutors,
            ToolExecutionRound round,
            ToolExecutionRound.Call call,
            Consumer<BeforeToolExecution> beforeToolExecution,
            Consumer<ToolExecution> afterToolExecution) {
        if (ToolExecutionRound.isNotRun(call)) {
            // denied or rejected: nothing of the call runs, not even the callbacks around a tool
            return round.recordNotRun(call);
        }
        var toolRequest = call.request();
        if (beforeToolExecution != null) {
            beforeToolExecution.accept(BeforeToolExecution.builder()
                    .request(toolRequest)
                    .invocationContext(invocationContext)
                    .build());
        }

        LocalDateTime startTime = LocalDateTime.now();

        ToolExecutor executor = toolExecutors.get(toolRequest.name());
        GuardedToolExecution execution = (executor == null)
                // a hallucinated tool name: there is no tool to guard
                ? round.record(
                        call,
                        CurrentInvocation.callWith(
                                invocationContext, () -> applyToolHallucinationStrategy(toolRequest)))
                : round.execute(
                        call,
                        request -> executeWithErrorHandling(
                                request, executor, invocationContext, argumentsErrorHandler(), executionErrorHandler()),
                        argumentsError -> toolErrorResult(
                                argumentsError,
                                toolRequest,
                                invocationContext,
                                argumentsErrorHandler(),
                                executionErrorHandler()));

        if (afterToolExecution != null) {
            afterToolExecution.accept(ToolExecution.builder()
                    .request(execution.toolExecutionRequest())
                    .result(execution.result())
                    .startTime(startTime)
                    .finishTime(LocalDateTime.now())
                    .invocationContext(invocationContext)
                    .resultReplaced(execution.isResultReplaced())
                    .build());
        }
        return execution;
    }

    public static ToolExecutionResult executeWithErrorHandling(
            ToolExecutionRequest toolRequest,
            ToolExecutor toolExecutor,
            InvocationContext invocationContext,
            ToolArgumentsErrorHandler argumentsErrorHandler,
            ToolExecutionErrorHandler executionErrorHandler) {
        try {
            return CurrentInvocation.callWith(
                    invocationContext, () -> toolExecutor.executeWithContext(toolRequest, invocationContext));
        } catch (Exception e) {
            return toolErrorResult(e, toolRequest, invocationContext, argumentsErrorHandler, executionErrorHandler);
        }
    }

    /**
     * Routes a tool failure to the appropriate error handler ({@link ToolArgumentsErrorHandler} for an argument
     * problem, {@link ToolExecutionErrorHandler} otherwise) and turns the handler's response into an error
     * {@link ToolExecutionResult}. Shared by the synchronous and asynchronous execution paths.
     */
    private static ToolExecutionResult toolErrorResult(
            Exception e,
            ToolExecutionRequest toolRequest,
            InvocationContext invocationContext,
            ToolArgumentsErrorHandler argumentsErrorHandler,
            ToolExecutionErrorHandler executionErrorHandler) {

        ToolErrorContext errorContext = ToolErrorContext.builder()
                .toolExecutionRequest(toolRequest)
                .invocationContext(invocationContext)
                .rawError(e)
                .build();

        ToolErrorHandlerResult errorHandlerResult = CurrentInvocation.callWith(
                invocationContext,
                () -> e instanceof ToolArgumentsException
                        ? argumentsErrorHandler.handle(getCause(e), errorContext)
                        : executionErrorHandler.handle(getCause(e), errorContext));

        return ToolExecutionResult.builder()
                .isError(true)
                .resultText(errorHandlerResult.text())
                .build();
    }

    /**
     * Builds one result per stored call after cancellation, including the calls that never started.
     *
     * @since 1.26.0
     */
    @Internal
    public List<ToolExecutionResultMessage> buildResultMessagesAfterCancellation(ToolExecutionRound.Outcome outcome) {
        return ToolExecutionRound.callsOf(outcome).stream()
                .map(call -> {
                    if (call.result() != null) {
                        return toResultMessage(call);
                    } else if (call.failed()) {
                        return failedToolResultMessage(call.request(), true);
                    } else {
                        return cancelledResultMessage(call.request());
                    }
                })
                .toList();
    }

    /**
     * The result of a call that did not start because the invocation was cancelled, for a mode that writes the
     * results of a cancelled round to the chat memory, so that no tool call there is left without a result.
     *
     * @since 1.25.0
     */
    @Internal
    public static ToolExecutionResultMessage cancelledResultMessage(ToolExecutionRequest call) {
        return toResultMessage(
                call,
                ToolExecutionResult.builder()
                        .isError(true)
                        .resultText("The invocation was cancelled before this tool was executed")
                        .build());
    }

    static ToolExecutionResultMessage toResultMessage(ToolExecutionRequest request, ToolExecutionResult result) {
        return ToolExecutionResultMessage.builder()
                .id(request.id())
                .toolName(request.name())
                .contents(result.resultContents())
                .isError(result.isError())
                .attributes(result.attributes())
                .build();
    }

    private ToolExecutionResultMessage toResultMessage(ToolExecutionRoundCall call) {
        var message = toResultMessage(call.request(), call.result());
        return message.toBuilder()
                .contents(call.resultContentsForLlm(message.contents()))
                .build();
    }

    private static Throwable getCause(Exception e) {
        Throwable cause = e.getCause();
        return cause != null ? cause : e;
    }

    public ToolExecutionResult applyToolHallucinationStrategy(ToolExecutionRequest toolRequest) {
        ToolExecutionResultMessage toolResultMessage = toolHallucinationStrategy.apply(toolRequest);
        return ToolExecutionResult.builder()
                .isError(Boolean.TRUE.equals(toolResultMessage.isError()))
                .resultText(toolResultMessage.text())
                .build();
    }

    public List<ToolSpecification> toolSpecifications() {
        return toolSpecifications;
    }

    public Map<String, ToolExecutor> toolExecutors() {
        return toolExecutors;
    }

    /**
     * @since 1.4.0
     */
    public Executor executor() {
        return executor;
    }

    /**
     * @since 1.12.0
     */
    public Set<ToolProvider> toolProviders() {
        return copy(toolProviders);
    }

    /**
     * @deprecated use {@link #toolProviders()} instead
     */
    @Deprecated(since = "1.12.0")
    public ToolProvider toolProvider() {
        if (toolProviders.size() == 1) {
            return toolProviders.iterator().next();
        }
        if (toolProviders.isEmpty()) {
            return null;
        }
        throw new IllegalStateException("There are multiple ToolProvider configured, use toolProviders() instead");
    }

    /**
     * Returns the effective {@link ReturnBehavior} for the given tool, as configured on this service.
     * Unknown tools and tools without an explicit behavior default to {@link ReturnBehavior#TO_LLM}.
     *
     * @since 1.14.0
     */
    public ReturnBehavior returnBehavior(String toolName) {
        return returnBehaviors.getOrDefault(toolName, ReturnBehavior.TO_LLM);
    }

    /**
     * @deprecated use {@link #returnBehavior(String)} instead
     */
    @Deprecated(since = "1.14.0")
    public boolean isImmediateTool(String toolName) {
        return returnBehaviors.get(toolName) == IMMEDIATE;
    }
}
