package dev.langchain4j.service;

import static dev.langchain4j.service.DefaultAiServices.isResumeMethod;
import static dev.langchain4j.service.DefaultAiServices.suspensionContentType;
import static dev.langchain4j.service.TypeUtils.resolveFirstGenericParameterType;
import static dev.langchain4j.service.TypeUtils.typeHasRawClass;
import static dev.langchain4j.service.IllegalConfigurationException.illegalConfiguration;
import static dev.langchain4j.service.output.ServiceOutputParser.isReturnedAsIs;
import static java.lang.reflect.Modifier.isStatic;
import static java.util.stream.Collectors.joining;

import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.service.tool.ToolService;
import dev.langchain4j.service.tool.policy.ToolCallPolicy;
import dev.langchain4j.service.tool.policy.ToolCallPolicyUtils;
import java.util.TreeSet;
import java.util.concurrent.Flow;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import dev.langchain4j.service.tool.policy.ToolApprovalResponse;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.invocation.InvocationParameters;
import dev.langchain4j.invocation.LangChain4jManaged;
import dev.langchain4j.model.chat.request.ChatRequestParameters;
import dev.langchain4j.model.output.Response;
import dev.langchain4j.service.memory.ChatMemoryAccess;
import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.stream.Stream;

class AiServiceValidation {

    /**
     * Methods whose parameters have already been validated. A weak-key map so the cache does not pin the
     * method's class loader after the class is unloaded. Access is synchronized in {@link #validateParameters}.
     */
    static final WeakHashMap<Method, Boolean> VALID_METHODS = new WeakHashMap<>();

    /**
     * LangChain4j types that are supported as the content of a {@link Result}, e.g. {@code Result<AiMessage>}.
     */
    private static final Set<Class<?>> SUPPORTED_RESULT_CONTENT_TYPES = Set.of(AiMessage.class, Response.class);

    /**
     * Packages containing LangChain4j types. Types from these packages are not valid content types.
     */
    private static final Set<String> LANGCHAIN4J_PACKAGES =
            Set.of("dev.langchain4j.agent.", "dev.langchain4j.data.", "dev.langchain4j.model.", "dev.langchain4j.rag.");

    /**
     * LangChain4j types that are not valid content types,
     * but live in a package that is also used by application code (e.g. in tests).
     */
    private static final Set<Class<?>> LANGCHAIN4J_TYPES = Set.of(Result.class, TokenStream.class);

    private AiServiceValidation() {}

    static void validate(AiServiceContext context) {
        Class<?> serviceClass = context.aiServiceClass;
        validateContextMemory(serviceClass, context.hasChatMemory());
        validateClass(serviceClass);
        Stream.of(serviceClass.getMethods())
                .filter(AiServiceValidation::isImplementedByModel)
                .forEach(m -> validateMethod(serviceClass, m, context.hasChatMemory(), context.hasModerationModel()));
    }

    /**
     * Whether the AI Service implements this method by calling the model.
     * Static and default methods run as written, {@link Object} and {@link ChatMemoryAccess} methods
     * are handled by the proxy itself.
     */
    static boolean isImplementedByModel(Method method) {
        return !isStatic(method.getModifiers())
                && !method.isDefault()
                && method.getDeclaringClass() != Object.class
                && method.getDeclaringClass() != ChatMemoryAccess.class;
    }

    private static void validateContextMemory(Class<?> serviceClass, boolean hasChatMemory) {
        if (!hasChatMemory && ChatMemoryAccess.class.isAssignableFrom(serviceClass)) {
            throw illegalConfiguration(
                    "In order to have a service implementing ChatMemoryAccess, please configure the ChatMemoryProvider on the '%s'.",
                    serviceClass.getName());
        }
    }

    private static void validateClass(Class<?> serviceClass) {
        if (!serviceClass.isInterface()) {
            throw illegalConfiguration(
                    "The type implemented by the AI Service must be an interface, found '%s'", serviceClass.getName());
        }
    }

    private static void validateMethod(
            Class<?> serviceClass, Method method, boolean hasChatMemory, boolean hasModerationModel) {
        if (!hasModerationModel && method.isAnnotationPresent(Moderate.class)) {
            throw illegalConfiguration("The @Moderate annotation is present, but the moderationModel is not set up. "
                    + "Please ensure a valid moderationModel is configured before using the @Moderate annotation.");
        }

        Class<?> returnType = method.getReturnType();
        if (returnType == Result.class
                || returnType == List.class
                || returnType == Set.class
                || returnType == CompletableFuture.class
                || returnType == CompletionStage.class) {
            TypeUtils.validateReturnTypesAreProperlyParametrized(method.getName(), method.getGenericReturnType());
        }
        validateReturnType(method.getName(), method.getGenericReturnType());

        if (!hasChatMemory) {
            for (Parameter parameter : method.getParameters()) {
                if (parameter.isAnnotationPresent(MemoryId.class)) {
                    throw illegalConfiguration(
                            "In order to use @MemoryId, please configure the ChatMemoryProvider on the '%s'.",
                            serviceClass.getName());
                }
            }
        }
    }

    private static void validateReturnType(String methodName, Type returnType) {
        if (!isResolvable(returnType)) {
            return;
        }

        Class<?> rawReturnType = TypeUtils.getRawClass(returnType);
        if (isReturnedAsIs(rawReturnType) || isImage(returnType)) {
            return;
        }

        if (rawReturnType == Result.class) {
            Type contentType = TypeUtils.resolveFirstGenericParameterType(returnType);
            if (isResolvable(contentType)
                    && SUPPORTED_RESULT_CONTENT_TYPES.contains(TypeUtils.getRawClass(contentType))) {
                return;
            }
            validateContentType(methodName, returnType, contentType);
        } else {
            validateContentType(methodName, returnType, returnType);
        }
    }

    private static void validateContentType(String methodName, Type returnType, Type contentType) {
        if (!isResolvable(contentType)) {
            return;
        }

        Class<?> rawContentType = TypeUtils.getRawClass(contentType);
        if (Collection.class.isAssignableFrom(rawContentType)) {
            validateContentType(methodName, returnType, TypeUtils.resolveFirstGenericParameterType(contentType));
            return;
        }

        if (isLangChain4jType(rawContentType)) {
            throw illegalConfiguration(
                    "The return type '%s' of the method '%s' is invalid: '%s' is a LangChain4j type, "
                            + "so it cannot be parsed from the LLM output. Please return a type the LLM can produce "
                            + "(e.g. String, an enum or a POJO). Metadata about the invocation "
                            + "(token usage, sources, tool executions, the final ChatResponse) is available via 'Result<T>'.",
                    typeName(returnType), methodName, rawContentType.getSimpleName());
        }
    }

    /**
     * Mirrors the image detection in {@code DefaultAiServices}: images are returned as-is, not parsed from text.
     */
    private static boolean isImage(Type type) {
        Class<?> rawClass = TypeUtils.getRawClass(type);
        if (TypeUtils.isImageType(rawClass)) {
            return true;
        }
        if (Collection.class.isAssignableFrom(rawClass)) {
            Class<?> genericParameter = TypeUtils.resolveFirstGenericParameterClass(type);
            return genericParameter != null && TypeUtils.isImageType(genericParameter);
        }
        return false;
    }

    private static boolean isLangChain4jType(Class<?> type) {
        return LANGCHAIN4J_TYPES.contains(type)
                || LANGCHAIN4J_PACKAGES.stream().anyMatch(p -> type.getName().startsWith(p));
    }

    private static boolean isResolvable(Type type) {
        return type instanceof Class<?> || type instanceof ParameterizedType;
    }

    private static String typeName(Type type) {
        if (type instanceof ParameterizedType parameterizedType) {
            return TypeUtils.getRawClass(parameterizedType).getSimpleName()
                    + Stream.of(parameterizedType.getActualTypeArguments())
                            .map(AiServiceValidation::typeName)
                            .collect(joining(", ", "<", ">"));
        }
        return type instanceof Class<?> clazz ? clazz.getSimpleName() : type.getTypeName();
    }

    static void validateParameters(Class<?> serviceClass, Method method) {
        synchronized (VALID_METHODS) {
            if (VALID_METHODS.put(method, Boolean.TRUE) != null) {
                return;
            }
        }

        Parameter[] parameters = method.getParameters();
        if (parameters == null || parameters.length < 2) {
            return;
        }

        boolean invocationParametersExist = false;
        boolean chatRequestParametersExist = false;
        boolean toolApprovalResponseExists = false;

        for (Parameter p : parameters) {
            if (checkParamTypeUniqueness(
                    InvocationParameters.class, p, serviceClass, method, invocationParametersExist)) {
                invocationParametersExist = true;
                continue;
            }
            if (checkParamTypeUniqueness(
                    ToolApprovalResponse.class, p, serviceClass, method, toolApprovalResponseExists)) {
                toolApprovalResponseExists = true;
                continue;
            }
            if (checkParamTypeUniqueness(
                    ChatRequestParameters.class, p, serviceClass, method, chatRequestParametersExist)) {
                chatRequestParametersExist = true;
                continue;
            }

            if (LangChain4jManaged.class.isAssignableFrom(p.getType())) {
                continue;
            }

            if (!ParameterNameResolver.hasName(p)
                    && p.getAnnotation(UserMessage.class) == null
                    && p.getAnnotation(MemoryId.class) == null
                    && p.getAnnotation(UserName.class) == null) {
                throw illegalConfiguration(
                        "The parameter '%s' in the method '%s' of the class %s must be annotated with either "
                                + "%s, %s, %s, or %s, or it should be of type %s or %s",
                        p.getName(),
                        method.getName(),
                        serviceClass.getName(),
                        dev.langchain4j.service.UserMessage.class.getName(),
                        V.class.getName(),
                        MemoryId.class.getName(),
                        UserName.class.getName(),
                        InvocationParameters.class.getName(),
                        ChatRequestParameters.class.getName());
            }
        }
    }

    private static boolean checkParamTypeUniqueness(
            Class<?> paramType, Parameter p, Class<?> serviceClass, Method method, boolean paramExists) {
        if (paramType.isAssignableFrom(p.getType())) {
            if (paramExists) {
                throw illegalConfiguration(
                        "The method '%s' of the class %s has more than one parameter of type %s",
                        method.getName(), serviceClass.getName(), paramType.getName());
            }
            return true;
        }
        return false;
    }

    /**
     * With a tool call policy, or a tool that requires approval, an invocation can suspend: the chat memory keeps the
     * suspended LLM response until it is resumed, a resumed invocation continues from what the chat memory holds, and
     * every method must be able to return a suspension.
     */
    static void validateToolApproval(
            AiServiceContext context,
            Predicate<Type> hasCompletableFutureAdapter,
            Predicate<Type> hasPublisherAdapter) {
        Class<?> serviceClass = context.aiServiceClass;
        if (!context.toolService.isToolApprovalEnabled()) {
            if (!context.toolService.toolProviders().isEmpty()) {
                return; // a tool provider can bring tools that require approval, checked when they are provided
            }
            Stream.of(serviceClass.getMethods())
                    .filter(DefaultAiServices::isResumeMethod)
                    .findFirst()
                    .ifPresent(method -> {
                        throw illegalConfiguration(
                                "The AI Service method '%s' resumes a suspended invocation, but no invocation of the AI"
                                        + " Service '%s' can suspend: it has neither a tool call policy nor a tool that"
                                        + " requires approval",
                                method.getName(),
                                serviceClass.getName());
                    });
            return;
        }
        if (approverIsNeverAsked(context)) {
            throw illegalConfiguration(
                    "The AI Service '%s' has a tool call approver, but no tool call can require approval that the"
                            + " approver decides, so the approver is never asked: it only decides the calls that must be approved, except the"
                            + " calls that only the application decides (ToolCallPolicy.requireApplicationApprovalFor)."
                            + " Set a tool call policy that can require approval, for example"
                            + " ToolCallPolicy.requireApprovalForAll() to let the approver decide every call, or"
                            + " mark tools with @Tool(requiresApproval = true)",
                    serviceClass.getName());
        }
        String cause = approvalCause(context);
        if (!context.hasChatMemory()) {
            throw illegalConfiguration(
                    "The AI Service '%s' has %s, so an invocation can suspend: configure a chat memory, which keeps the"
                            + " suspended invocation until it is resumed",
                    serviceClass.getName(),
                    cause);
        }
        if (!context.storeRetrievedContentInChatMemory) {
            throw illegalConfiguration(
                    "The AI Service '%s' has %s, so an invocation can suspend, and a resumed invocation continues from"
                            + " the chat memory, which would then miss the retrieved content: remove"
                            + " storeRetrievedContentInChatMemory(false)",
                    serviceClass.getName(),
                    cause);
        }
        List<Method> methods = Stream.of(serviceClass.getMethods())
                .filter(AiServiceValidation::isImplementedByModel)
                .toList();
        methods.stream()
                .filter(method -> !canReturnSuspension(
                        method.getGenericReturnType(), hasCompletableFutureAdapter, hasPublisherAdapter))
                .findFirst()
                .ifPresent(method -> {
                    throw illegalConfiguration(
                            "The AI Service method '%s' returns %s, which cannot return a suspended invocation. The AI"
                                    + " Service '%s' has %s, so every method must return Result<T>,"
                                    + " CompletableFuture<Result<T>>, TokenStream or a publisher of"
                                    + " AiServiceStreamingEvent",
                            method.getName(),
                            method.getGenericReturnType().getTypeName(),
                            serviceClass.getName(),
                            cause);
                });
        List<Method> suspending = methods.stream().filter(method -> !isResumeMethod(method)).toList();
        if (methods.stream().noneMatch(DefaultAiServices::isResumeMethod)) {
            throw illegalConfiguration(
                    "The AI Service '%s' has %s, so an invocation can suspend, but it has no method to resume a suspended"
                            + " invocation: add a method that takes a ToolApprovalResponse, for example"
                            + " Result<String> resume(ToolApprovalResponse response)",
                    serviceClass.getName(),
                    cause);
        }
        boolean everySuspendingMethodHasMemoryId = !suspending.isEmpty()
                && suspending.stream().allMatch(AiServiceValidation::hasMemoryIdParameter);
        for (Method resumeMethod : methods.stream().filter(DefaultAiServices::isResumeMethod).toList()) {
            ensureResumeParameters(resumeMethod);
            Type content = suspensionContentType(resumeMethod.getGenericReturnType());
            if (suspending.stream().noneMatch(method -> suspensionContentType(method.getGenericReturnType()).equals(content))) {
                throw illegalConfiguration(
                        "The AI Service method '%s' resumes a suspended invocation, but no method of the AI Service that"
                                + " can suspend returns %s: a resume method returns the same type as the method it"
                                + " resumes, in any mode",
                        resumeMethod.getName(),
                        content.getTypeName());
            }
            if (everySuspendingMethodHasMemoryId && !hasMemoryIdParameter(resumeMethod)) {
                throw illegalConfiguration(
                        "The AI Service method '%s' resumes a suspended invocation without a @MemoryId parameter, but"
                                + " every method of the AI Service that can suspend takes one: add a @MemoryId parameter,"
                                + " so that the resume finds the suspended conversation",
                        resumeMethod.getName());
            }
            ensureModelForResume(context, resumeMethod, hasPublisherAdapter);
        }
        List<Method> resumeMethods = methods.stream().filter(DefaultAiServices::isResumeMethod).toList();
        for (Method suspendingMethod : suspending) {
            Type content = suspensionContentType(suspendingMethod.getGenericReturnType());
            boolean memoryId = hasMemoryIdParameter(suspendingMethod);
            boolean resumable = resumeMethods.stream()
                    .anyMatch(resumeMethod -> suspensionContentType(resumeMethod.getGenericReturnType()).equals(content)
                            && (!memoryId || hasMemoryIdParameter(resumeMethod)));
            if (!resumable) {
                throw illegalConfiguration(
                        "The AI Service method '%s' can suspend, but no method of the AI Service can resume it: add a"
                                + " method that takes a ToolApprovalResponse%s and returns %s, in any mode (for"
                                + " example Result<%s>)",
                        suspendingMethod.getName(),
                        memoryId ? " and a @MemoryId" : "",
                        content.getTypeName(),
                        content.getTypeName());
            }
        }
    }

    /**
     * Fails a resume method whose mode needs a model the AI Service does not have: the resume would take off the suspension
     * and then fail.
     */
    private static void ensureModelForResume(
            AiServiceContext context, Method resumeMethod, Predicate<Type> hasPublisherAdapter) {
        Type returnType = resumeMethod.getGenericReturnType();
        boolean streaming = returnType == TokenStream.class
                || typeHasRawClass(returnType, Flow.Publisher.class)
                || hasPublisherAdapter.test(returnType);
        if (streaming && context.streamingChatModel == null) {
            throw illegalConfiguration(
                    "The AI Service method '%s' resumes a suspended invocation in a streaming mode, which needs a"
                            + " streaming chat model: configure one with streamingChatModel(...)",
                    resumeMethod.getName());
        }
        if (!streaming && context.chatModel == null) {
            throw illegalConfiguration(
                    "The AI Service method '%s' resumes a suspended invocation in a blocking or asynchronous mode, which"
                            + " needs a chat model: configure one with chatModel(...), or return a streaming type",
                    resumeMethod.getName());
        }
    }

    /**
     * Fails when a built-in policy, such as {@link ToolCallPolicy#requireApprovalFor(String...)},
     * {@link ToolCallPolicy#requireApplicationApprovalFor(String...)} or
     * {@link ToolCallPolicy#limitCalls(String, int)}, names a tool the AI Service does not have, for example because of
     * a typo: the policy would never apply to it. Not checked with a tool provider, whose tools are known only when an
     * invocation runs.
     */
    static void validateToolNamesOfToolCallPolicy(AiServiceContext context) {
        ToolService toolService = context.toolService;
        if (toolService.toolCallPolicy().isEmpty() || !toolService.toolProviders().isEmpty()) {
            return;
        }
        ToolCallPolicy policy = toolService.toolCallPolicy().get();
        Set<String> knownTools = toolService.toolSpecifications().stream()
                .map(ToolSpecification::name)
                .collect(Collectors.toCollection(TreeSet::new));
        for (String toolName : ToolCallPolicyUtils.namedTools(policy)) {
            if (!knownTools.contains(toolName)) {
                throw illegalConfiguration(
                        "The tool call policy %s of the AI Service '%s' names the tool '%s', but the AI Service has no"
                                + " tool with this name, so the policy would never apply to it. The tools of the AI"
                                + " Service: %s",
                        policy,
                        context.aiServiceClass.getName(),
                        toolName,
                        knownTools);
            }
        }
    }

    private static boolean hasMemoryIdParameter(Method method) {
        return Stream.of(method.getParameters()).anyMatch(parameter -> parameter.isAnnotationPresent(MemoryId.class));
    }

    /**
     * Why invocations of the AI Service can suspend, for error messages: its tool call policy, or its tools that require
     * approval, by name.
     */
    private static String approvalCause(AiServiceContext context) {
        List<String> tools = context.toolService.toolsRequiringApproval();
        String toolsText = tools.isEmpty()
                ? null
                : "tools that require approval (" + String.join(", ", tools) + ")";
        if (context.toolService.toolCallPolicy().filter(ToolCallPolicy::canRequireApproval).isPresent()) {
            return toolsText == null ? "a tool call policy" : "a tool call policy and " + toolsText;
        }
        if (context.toolService.toolCallApprover().isPresent()) {
            return toolsText == null ? "a tool call approver" : "a tool call approver and " + toolsText;
        }
        return toolsText;
    }

    /**
     * Whether the AI Service has a tool call approver that no call can ever reach: neither its tool call policy nor its
     * tools that require approval can leave a call to the approver (for example because
     * {@link ToolCallPolicy#requireApplicationApprovalFor(String...)} names all these tools), and it has no tool
     * provider that could bring such a tool.
     */
    private static boolean approverIsNeverAsked(AiServiceContext context) {
        ToolService toolService = context.toolService;
        if (toolService.toolCallApprover().isEmpty() || !toolService.toolProviders().isEmpty()) {
            return false;
        }
        List<String> toolsRequiringApproval = toolService.toolsRequiringApproval();
        ToolCallPolicy required = toolsRequiringApproval.isEmpty()
                ? null
                : ToolCallPolicy.requireApprovalFor(toolsRequiringApproval.toArray(String[]::new));
        ToolCallPolicy policy = toolService.toolCallPolicy().orElse(null);
        ToolCallPolicy effective;
        if (policy == null) {
            effective = required;
        } else {
            effective = required == null ? policy : ToolCallPolicy.strictest(policy, required);
        }
        return effective == null || !ToolCallPolicyUtils.canLeaveCallsToApprover(effective);
    }

    /**
     * Whether a method with this return type can return a suspended invocation: {@code Result<T>},
     * {@code CompletableFuture<Result<T>>} (or {@code CompletionStage}), {@link TokenStream}, or a publisher of
     * {@link AiServiceStreamingEvent}s ({@code Flow.Publisher}, or a type a publisher adapter supports).
     */
    private static boolean canReturnSuspension(
            Type returnType, Predicate<Type> hasCompletableFutureAdapter, Predicate<Type> hasPublisherAdapter) {
        if (typeHasRawClass(returnType, Result.class) || returnType == TokenStream.class) {
            return true;
        }
        if (typeHasRawClass(returnType, CompletableFuture.class)
                || typeHasRawClass(returnType, CompletionStage.class)
                || hasCompletableFutureAdapter.test(returnType)) {
            return typeHasRawClass(resolveFirstGenericParameterType(returnType), Result.class);
        }
        boolean publisher = typeHasRawClass(returnType, Flow.Publisher.class) || (hasPublisherAdapter.test(returnType));
        return publisher && resolveFirstGenericParameterType(returnType) == AiServiceStreamingEvent.class;
    }

    /**
     * Fails when a resume method takes other parameters than one {@link ToolApprovalResponse}, a {@link MemoryId}
     * and {@link InvocationParameters}.
     */
    static void ensureResumeParameters(Method method) {
        int responses = 0;
        Parameter[] parameters = method.getParameters();
        for (int position = 0; position < parameters.length; position++) {
            Parameter parameter = parameters[position];
            if (parameter.getType() == ToolApprovalResponse.class) {
                responses++;
            } else if (!parameter.isAnnotationPresent(MemoryId.class)
                    && !InvocationParameters.class.isAssignableFrom(parameter.getType())
                    && !ChatRequestParameters.class.isAssignableFrom(parameter.getType())) {
                throw illegalConfiguration(
                        "The AI Service method '%s' resumes a suspended invocation, so besides its %s parameter it can"
                                + " only take a @MemoryId, %s and %s: remove parameter %s (%s %s)",
                        method.getName(),
                        ToolApprovalResponse.class.getSimpleName(),
                        InvocationParameters.class.getSimpleName(),
                        ChatRequestParameters.class.getSimpleName(),
                        position + 1,
                        parameter.getType().getSimpleName(),
                        parameter.getName());
            }
        }
        if (responses > 1) {
            throw illegalConfiguration(
                    "The AI Service method '%s' can take only one %s parameter",
                    method.getName(), ToolApprovalResponse.class.getSimpleName());
        }
    }
}
