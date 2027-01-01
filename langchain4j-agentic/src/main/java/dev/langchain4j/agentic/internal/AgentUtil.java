package dev.langchain4j.agentic.internal;

import static dev.langchain4j.agentic.AgenticServices.createBuiltInAgentExecutor;
import static dev.langchain4j.agentic.declarative.DeclarativeUtil.activationCondition;
import static dev.langchain4j.agentic.declarative.DeclarativeUtil.agentListener;
import static dev.langchain4j.agentic.declarative.DeclarativeUtil.checkNoAgenticScopeStoreSupplier;
import static dev.langchain4j.agentic.declarative.DeclarativeUtil.checkNoDecisionSuppliers;
import static dev.langchain4j.agentic.scope.DefaultAgenticScope.isSerializable;
import static dev.langchain4j.internal.Utils.getAnnotatedMethod;
import static dev.langchain4j.internal.Utils.isNullOrBlank;
import static dev.langchain4j.service.TypeUtils.isImageType;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agentic.Agent;
import dev.langchain4j.agentic.AgenticServices;
import dev.langchain4j.agentic.AgenticServices.AgenticScopeFunction;
import dev.langchain4j.agentic.UntypedAgent;
import dev.langchain4j.agentic.agent.AgentInvocationException;
import dev.langchain4j.agentic.agent.MissingArgumentException;
import dev.langchain4j.agentic.declarative.HumanInTheLoop;
import dev.langchain4j.agentic.declarative.K;
import dev.langchain4j.agentic.declarative.LoopCounter;
import dev.langchain4j.agentic.declarative.SupplierParameterResolver;
import dev.langchain4j.agentic.declarative.TypedKey;
import dev.langchain4j.agentic.observability.AgentListener;
import dev.langchain4j.agentic.planner.AgentArgument;
import dev.langchain4j.agentic.planner.AgentCondition;
import dev.langchain4j.agentic.planner.AgentInstance;
import dev.langchain4j.agentic.planner.AgenticSystemConfigurationException;
import dev.langchain4j.agentic.scope.AgenticScope;
import dev.langchain4j.agentic.scope.DefaultAgenticScope;
import dev.langchain4j.agentic.scope.AgenticScopeAccess;
import dev.langchain4j.agentic.scope.AgenticSystemSuspendedException;
import dev.langchain4j.agentic.scope.ResultWithAgenticScope;
import dev.langchain4j.data.image.Image;
import dev.langchain4j.data.message.ImageContent;
import dev.langchain4j.internal.Json;
import dev.langchain4j.invocation.InvocationParameters;
import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.ParameterNameResolver;
import dev.langchain4j.service.TokenStream;
import java.lang.annotation.Annotation;
import java.lang.invoke.MethodType;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Proxy;
import java.lang.reflect.Type;
import java.lang.reflect.WildcardType;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import java.util.stream.Stream;

public class AgentUtil {

    public static final String MEMORY_ID_ARG_NAME = UntypedAgent.MEMORY_ID_KEY;
    public static final String AGENTIC_SCOPE_ARG_NAME = "@AgenticScope";
    public static final String LOOP_COUNTER_ARG_NAME = "@LoopCounter";
    public static final String INVOCATION_PARAMETERS_ARG_NAME = "@InvocationParameters";

    private static final Map<Class<? extends TypedKey<?>>, TypedKey<?>> STATE_INSTANCES = new ConcurrentHashMap<>();

    private AgentUtil() {}

    private static <T> TypedKey<T> stateInstance(Class<? extends TypedKey<? extends T>> key) {
        return (TypedKey<T>) STATE_INSTANCES.computeIfAbsent(key, k -> {
            try {
                return key.getDeclaredConstructor().newInstance();
            } catch (NoSuchMethodException e) {
                throw new AgenticSystemConfigurationException(
                        "TypedKey '" + key.getName() + "' doesn't have a no-args constructor", e);
            } catch (IllegalAccessException e) {
                throw new AgenticSystemConfigurationException("TypedKey '" + key.getName() + "' is not accessible", e);
            } catch (InstantiationException | InvocationTargetException e) {
                throw new RuntimeException(e);
            }
        });
    }

    public static String outputKey(String outputKey, Class<? extends TypedKey<?>> typedOutputKey) {
        if (isNullOrBlank(outputKey)) {
            return typedOutputKey != Agent.NoTypedKey.class ? keyName(typedOutputKey) : null;
        }
        if (typedOutputKey != Agent.NoTypedKey.class) {
            throw new AgenticSystemConfigurationException(
                    "Both outputKey and typedOutputKey are set. Please set only one of them.");
        }
        return outputKey;
    }

    public static <T> T keyDefaultValue(Class<? extends TypedKey<T>> key) {
        return stateInstance(key).defaultValue();
    }

    public static String keyName(Class<? extends TypedKey<?>> key) {
        return stateInstance(key).name();
    }

    public static List<AgentExecutor> agentsToExecutors(Collection<?> agents) {
        return agents.stream().map(AgentUtil::agentToExecutor).toList();
    }

    public static AgentExecutor agentToExecutor(Object agent) {
        return agentToExecutor(agent, List::of);
    }

    /**
     * Creates the executor of the given agent, as {@link #agentToExecutor(Object)} does. The given supplier provides
     * the helper objects of the declared type of the agent in a declarative agentic system. It is called only when
     * the agent is an instance of a class with an agent method, a non-AI agent or a human-in-the-loop object, whose
     * helper objects are then the agent itself followed by the supplied ones, and not for any other kind of agent,
     * like one created by a builder.
     */
    public static AgentExecutor agentToExecutor(Object agent, Supplier<List<Object>> helperObjectsOfDeclaredType) {
        if (agent instanceof AgentExecutor executor) {
            return executor;
        }
        if (agent instanceof Class c) {
            AgentExecutor builtInAgent = createBuiltInAgentExecutor(c);
            if (builtInAgent != null) {
                return builtInAgent;
            }
            agent = AgenticServices.agentBuilder(c).build();
        }
        if (agent instanceof AgenticScopeFunction<?> function) {
            return agenticScopeFunctionToExecutor(function);
        }
        if (agent instanceof InternalAgent internalAgent) {
            return agentToExecutor(internalAgent);
        }
        if (agent instanceof AgentSpecsProvider) {
            // a human-in-the-loop agent created by its builder, which sets its listener and activation condition
            return nonAiAgentToExecutor(agent, validateAgentClass(agent.getClass()));
        }
        // an agent passed as an instance is its own helper object: its activation condition and listener can be
        // instance methods, and the parameters of its agent method can be provided by a SupplierParameterResolver
        List<Object> helperObjects = new ArrayList<>();
        helperObjects.add(agent);
        helperObjects.addAll(helperObjectsOfDeclaredType.get());
        AgentHelpers helpers = AgentHelpers.of(agent.getClass(), helperObjects);
        Method agentMethod = validateAgentClass(agent.getClass(), true, HumanInTheLoop.class);
        if (agentMethod.isAnnotationPresent(HumanInTheLoop.class)) {
            return humanInTheLoopExecutor(agentMethod, agent, helpers);
        }
        checkNoDecisionSuppliers(helpers);
        checkNoAgenticScopeStoreSupplier(helpers);
        return nonAiAgentToExecutor(agent, agentMethod, helpers);
    }

    /**
     * Creates the executor of the human-in-the-loop agent implemented by the given method, a static method or an
     * instance method of the given target, that is also one of the helper objects of the agent.
     */
    public static AgentExecutor humanInTheLoopExecutor(Method method, Object target, AgentHelpers helpers) {
        checkNoDecisionSuppliers(helpers);
        checkNoAgenticScopeStoreSupplier(helpers);
        var humanInTheLoop = method.getAnnotation(HumanInTheLoop.class);

        HelperMethod helper = new HelperMethod(method, target);
        ResolvedParameters parameters = ResolvedParameters.of(helpers.agentType(), helper);
        List<AgentArgument> methodArguments = parameters.frameworkArguments().stream()
                .filter(arg -> !arg.name().startsWith("@"))
                .toList();
        var humanInTheLoopBuilder = AgenticServices.humanInTheLoopBuilder()
                .description(humanInTheLoop.description())
                .outputKey(humanInTheLoop.outputKey())
                .async(humanInTheLoop.async())
                .inputs(methodArguments.isEmpty() ? null : methodArguments)
                .responseProvider(scope -> helper.invoke(
                        parameters.invocationArguments(scope, Map.of(), true).positionalArgs()));

        AgentListener listener = agentListener(helpers);
        if (listener != null) {
            humanInTheLoopBuilder.listener(listener);
        }

        String name = isNullOrBlank(humanInTheLoop.name()) ? method.getName() : humanInTheLoop.name();
        AgentInvoker agentInvoker = nonAiAgentInvoker(
                parameters,
                name,
                humanInTheLoop.description(),
                humanInTheLoop.outputKey(),
                humanInTheLoop.async(),
                false,
                activationCondition(helpers),
                listener);
        // the invoker calls the method on the agent of the executor, which is the target of an instance method
        return new AgentExecutor(agentInvoker, target != null ? target : humanInTheLoopBuilder.build());
    }

    private static AgentExecutor agenticScopeFunctionToExecutor(AgenticScopeFunction<?> function) {
        Method agenticMethod = validateAgentClass(AgenticScopeFunction.class);
        String name = isNullOrBlank(function.name()) ? agenticMethod.getName() : function.name();
        NonAiAgentInstance agentInstance = new NonAiAgentInstance(
                AgenticScopeFunction.class,
                name,
                function.description(),
                function.outputType(),
                function.outputKey(),
                function.async(),
                function.inputs(),
                function.listener(),
                function.activationCondition());
        return new AgentExecutor(new AgenticScopeFunctionInvoker(agenticMethod, agentInstance), function);
    }

    public static AgentExecutor nonAiAgentToExecutor(Object agent, Method agenticMethod) {
        // a class with a static agent method is wrapped in an AgenticScopeFunction, its helpers are on the class;
        // an agent passed as an instance is its own helper object
        AgentHelpers helpers = agent instanceof AgenticScopeFunction<?>
                ? AgentHelpers.staticOnly(agenticMethod.getDeclaringClass())
                : AgentHelpers.of(agent.getClass(), List.of(agent));
        return nonAiAgentToExecutor(agent, agenticMethod, helpers);
    }

    /**
     * Creates the executor of the non-AI agent implemented by the given method of the given object, with the given
     * helpers: the activation condition and the listener of the agent can be static methods of the agent type or
     * instance methods of its helper objects, and the parameters of the agent method can be provided by a
     * {@link SupplierParameterResolver}.
     */
    public static AgentExecutor nonAiAgentToExecutor(Object agent, Method agenticMethod, AgentHelpers helpers) {
        Agent annotation = agenticMethod.getAnnotation(Agent.class);
        String name = isNullOrBlank(annotation.name()) ? agenticMethod.getName() : annotation.name();
        String description = isNullOrBlank(annotation.description()) ? annotation.value() : annotation.description();
        String outputKey = AgentUtil.outputKey(annotation.outputKey(), annotation.typedOutputKey());
        return new AgentExecutor(
                nonAiAgentInvoker(
                        agent,
                        agenticMethod,
                        name,
                        description,
                        outputKey,
                        annotation.async(),
                        annotation.optional(),
                        helpers),
                agent);
    }

    private static AgentInvoker nonAiAgentInvoker(
            Object agent,
            Method agenticMethod,
            String name,
            String description,
            String outputKey,
            boolean async,
            boolean optional,
            AgentHelpers helpers) {
        if (agent instanceof AgentSpecsProvider spec) {
            return AgentInvoker.fromSpec(spec, agenticMethod, name);
        }
        return nonAiAgentInvoker(
                ResolvedParameters.of(helpers.agentType(), agenticMethod),
                name,
                description,
                outputKey,
                async,
                optional,
                activationCondition(helpers),
                agentListener(helpers));
    }

    /**
     * Creates the invoker of a non-AI agent method: its parameters provided by a
     * {@link SupplierParameterResolver} are not agent arguments, and are resolved at each invocation. The given
     * listener, {@code null} when the agent has none, is notified of its invocations.
     */
    public static AgentInvoker nonAiAgentInvoker(
            ResolvedParameters parameters,
            String name,
            String description,
            String outputKey,
            boolean async,
            boolean optional,
            AgentCondition activationCondition,
            AgentListener listener) {
        Method agenticMethod = parameters.method();
        NonAiAgentInstance agentInstance = new NonAiAgentInstance(
                agenticMethod.getDeclaringClass(),
                name,
                description,
                agenticMethod.getGenericReturnType(),
                outputKey,
                async,
                optional,
                parameters.frameworkArguments(),
                listener,
                activationCondition);
        return parameters.frameworkParameterCount() == agenticMethod.getParameterCount()
                ? AgentInvoker.fromMethod(agentInstance, agenticMethod)
                : new ResolvedParametersAgentInvoker(agentInstance, parameters);
    }

    public static AgentExecutor agentToExecutor(InternalAgent agent) {
        for (Method method : agent.type().getMethods()) {
            Optional<AgentExecutor> executor = McpService.get().methodToAgentExecutor(agent, method);
            if (executor.isPresent()) {
                return executor.get();
            }
            executor = A2AService.get().methodToAgentExecutor(agent, method);
            if (executor.isPresent()) {
                return executor.get();
            }
            executor = methodToAgentExecutor(agent, method);
            if (executor.isPresent()) {
                return executor.get();
            }
        }
        throw new IllegalArgumentException("Agent executor not found");
    }

    public static Optional<Method> getAnnotatedMethodOnClass(Class<?> clazz, Class<? extends Annotation> annotation) {
        return Arrays.stream(clazz.getMethods())
                .filter(m -> m.isAnnotationPresent(annotation))
                .findFirst();
    }

    private static Optional<AgentExecutor> methodToAgentExecutor(InternalAgent agent, Method method) {
        return getAnnotatedMethod(method, Agent.class)
                .map(agentMethod -> new AgentExecutor(AgentInvoker.fromMethod(agent, agentMethod), agent));
    }

    public static List<AgentArgument> argumentsFromMethod(Method method) {
        return argumentsFromMethod(method, Map.of());
    }

    public static List<AgentArgument> argumentsFromMethod(Method method, Set<String> optionalArgs) {
        return argumentsFromMethod(method, Map.of(), optionalArgs);
    }

    public static List<AgentArgument> argumentsFromMethod(Method method, Map<String, Object> defaultValues) {
        return argumentsFromMethod(method, defaultValues, Set.of());
    }

    public static List<AgentArgument> argumentsFromMethod(
            Method method, Map<String, Object> defaultValues, Set<String> optionalArgs) {
        if (method.getDeclaringClass() == UntypedAgent.class) {
            return List.of();
        }
        return Stream.of(method.getParameters())
                .map(p -> argumentFromParameter(p, defaultValues, optionalArgs))
                .toList();
    }

    public static AgentArgument argumentFromParameter(Parameter parameter) {
        return argumentFromParameter(parameter, Map.of(), Set.of());
    }

    private static AgentArgument argumentFromParameter(
            Parameter parameter, Map<String, Object> defaultValues, Set<String> optionalArgs) {
        String argName = parameterName(parameter);
        Object defaultValue = defaultValues.getOrDefault(argName, parameterDefaultValue(parameter));
        P p = parameter.getAnnotation(P.class);
        String description = p == null ? null : (isNullOrBlank(p.description()) ? p.value() : p.description());
        return new AgentArgument(
                parameter.getParameterizedType(), argName, defaultValue, optionalArgs.contains(argName), description);
    }

    private static String parameterName(Parameter p) {
        P annotation = p.getAnnotation(P.class);
        if (annotation != null && !annotation.name().isBlank()) {
            return annotation.name();
        }
        if (p.getAnnotation(MemoryId.class) != null) {
            return MEMORY_ID_ARG_NAME;
        }
        if (p.getAnnotation(LoopCounter.class) != null) {
            return LOOP_COUNTER_ARG_NAME;
        }
        if (AgenticScope.class.isAssignableFrom(p.getType())) {
            return AGENTIC_SCOPE_ARG_NAME;
        }
        if (InvocationParameters.class.isAssignableFrom(p.getType())) {
            return INVOCATION_PARAMETERS_ARG_NAME;
        }
        return AgentInvoker.parameterName(p);
    }

    private static Object parameterDefaultValue(Parameter p) {
        K k = p.getAnnotation(K.class);
        return k != null ? stateInstance(k.value()).defaultValue() : null;
    }

    /**
     * Whether the scope holds a response that is not completed yet and suspends the agentic system, for example an
     * answer that a human has still to give. While this is true, a planner does not test a condition given by its
     * user, since the condition could read that response, which throws an
     * {@link AgenticSystemSuspendedException}:
     * the planner returns {@code suspend()} instead, and tests the condition when the system is resumed. Such a
     * response can still arrive after this check, from an agent running in parallel or asynchronously, so a planner
     * also takes that exception, thrown by its condition, as this method returning {@code true}.
     */
    public static boolean hasSuspendedResponses(AgenticScope agenticScope) {
        return agenticScope.state().values().stream()
                .anyMatch(value -> value instanceof DelayedResponse<?> response && response.suspendsTheSystem());
    }

    /**
     * @return the arguments of an invocation of the given method by the names of its parameters, which are the
     *         entries of its input for a method taking a single map
     */
    public static Map<String, Object> argToMap(Method method, Object[] args) {
        Parameter[] parameters = method.getParameters();
        if (parameters.length == 1 && Map.class.isAssignableFrom(parameters[0].getType())) {
            return (Map<String, Object>) args[0];
        }
        if (args == null || args.length == 0) {
            return Map.of();
        }
        Map<String, Object> namedArgs = new HashMap<>();
        for (int i = 0; i < args.length; i++) {
            namedArgs.put(ParameterNameResolver.name(parameters[i]), args[i]);
        }
        return namedArgs;
    }

    /**
     * @return the number that the saved execution state of a planner holds under the given key, as an int, or the
     *         given default when it has none
     */
    public static int intState(Map<String, Object> state, String key, int defaultValue) {
        return state.get(key) instanceof Number number ? number.intValue() : defaultValue;
    }

    /**
     * @return the memory id that the input of an untyped agent gives it, under {@link UntypedAgent#MEMORY_ID_KEY}, or
     *         {@code null} when the input has no such entry
     * @throws IllegalArgumentException when the entry is there with a {@code null} value, as for a {@code null}
     *         argument of a {@code @MemoryId} parameter: a caller that lost the id of its user would otherwise work
     *         on the scope, or on the chat memory, of the invocations without a memory id
     */
    public static Object untypedAgentMemoryId(Map<?, ?> input) {
        Object memoryId = input.get(UntypedAgent.MEMORY_ID_KEY);
        if (memoryId == null && input.containsKey(UntypedAgent.MEMORY_ID_KEY)) {
            throw new IllegalArgumentException("The value of the '" + UntypedAgent.MEMORY_ID_KEY
                    + "' entry in the input of an untyped agent must not be null: leave the entry out to invoke the"
                    + " agent without a memory id");
        }
        return memoryId;
    }

    /**
     * Throws the suspension of the agentic system that the given failure is, or is caused by, if any, so that it is
     * not wrapped like other failures. An agent or a condition can read from the scope a response that is still to be
     * completed, which suspends the system, from inside a function that wraps what it throws, like the one of an
     * {@code agentAction} or a method invoked by reflection.
     */
    public static void rethrowSuspension(Throwable failure) {
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>()); // a cause chain can have a cycle
        for (Throwable cause = failure; cause != null && seen.add(cause); cause = cause.getCause()) {
            if (cause instanceof AgenticSystemSuspendedException suspended) {
                throw suspended;
            }
        }
    }

    /**
     * Builds the arguments for an untyped agent, which receives the whole {@link AgenticScope} state as a single
     * {@link Map}. The map is a filtered copy rather than the state itself: a copy so that the recorded
     * {@link dev.langchain4j.agentic.scope.AgentInvocation#input()} keeps the state as it was at invocation time
     * instead of following later writes, and filtered so that values which cannot be serialized never reach the
     * agent or the persisted invocation. One of them is the response of an asynchronous agent that is still running,
     * or that failed: an agent waits for the ones that it declares among its arguments, which are read before this,
     * and does not know of the others. The execution states of the planners, which the framework keeps in the
     * scope for itself, are left out too: they are no input of an agent, and they would otherwise be recorded again
     * with each invocation, and stay in the scope after the call that they belong to.
     * <p>
     * The entry of the map under {@link UntypedAgent#MEMORY_ID_KEY} is the memory id of the scope, when the scope
     * was created for one, and never what the state holds under that key, which any agent can write.
     */
    public static AgentInvocationArguments untypedAgentInvocationArguments(AgenticScope agenticScope) {
        Map<String, Object> args = new HashMap<>();
        for (var entry : agenticScope.state().entrySet()) {
            if (!entry.getKey().startsWith(PlannerBasedInvocationHandler.EXECUTION_STATE_PREFIX)
                    && !entry.getKey().equals(UntypedAgent.MEMORY_ID_KEY)
                    && !(entry.getValue() instanceof AsyncResponse)
                    && isSerializable(entry.getValue())) {
                args.put(entry.getKey(), entry.getValue());
            }
        }
        if (agenticScope instanceof DefaultAgenticScope scope && scope.hasMemoryId()) {
            args.put(UntypedAgent.MEMORY_ID_KEY, agenticScope.memoryId());
        }
        return new AgentInvocationArguments(args, new Object[] {args});
    }

    public static AgentInvocationArguments agentInvocationArguments(AgenticScope agenticScope, Method method)
            throws MissingArgumentException {
        return agentInvocationArguments(agenticScope, argumentsFromMethod(method), Map.of());
    }

    public static AgentInvocationArguments agentInvocationArguments(
            AgenticScope agenticScope, List<AgentArgument> agentArguments) throws MissingArgumentException {
        return agentInvocationArguments(agenticScope, agentArguments, Map.of());
    }

    public static AgentInvocationArguments agentInvocationArguments(
            AgenticScope agenticScope, List<AgentArgument> agentArguments, Map<String, Object> additionalArgs)
            throws MissingArgumentException {
        return agentInvocationArguments(agenticScope, agentArguments, additionalArgs, true);
    }

    /**
     * Resolves the arguments from the {@link AgenticScope}, converting each value to the type of its argument. When
     * {@code writeConvertedValues} is {@code false} the converted values are not written back to the scope, for
     * functions that must leave the scope unchanged, like activation conditions.
     */
    public static AgentInvocationArguments agentInvocationArguments(
            AgenticScope agenticScope,
            List<AgentArgument> agentArguments,
            Map<String, Object> additionalArgs,
            boolean writeConvertedValues)
            throws MissingArgumentException {
        Map<String, Object> namedArgs = new HashMap<>();
        Object[] positionalArgs = new Object[agentArguments.size()];

        int i = 0;
        for (AgentArgument arg : agentArguments) {
            String argName = arg.name();
            if (argName.equals(MEMORY_ID_ARG_NAME)) {
                positionalArgs[i++] = agenticScope.memoryId();
                continue;
            }
            if (argName.equals(AGENTIC_SCOPE_ARG_NAME)) {
                positionalArgs[i++] = agenticScope;
                continue;
            }
            if (argName.equals(INVOCATION_PARAMETERS_ARG_NAME)) {
                InvocationParameters params = agenticScope.executionContextAs(InvocationParameters.class);
                positionalArgs[i++] = params != null ? params : new InvocationParameters();
                continue;
            }
            if (additionalArgs.containsKey(argName)) {
                // converted like a value read from the scope, but not written to it
                Object argValue = adaptValueToType(additionalArgs.get(argName), arg.type(), argName);
                positionalArgs[i++] = argValue;
                namedArgs.put(argName, argValue);
                continue;
            }

            Object argValue = argumentFromAgenticScope(agenticScope, arg, writeConvertedValues);
            positionalArgs[i++] = argValue;
            namedArgs.put(argName, argValue);
        }
        return new AgentInvocationArguments(namedArgs, positionalArgs);
    }

    private static Object argumentFromAgenticScope(
            AgenticScope agenticScope, AgentArgument arg, boolean writeConvertedValue) {
        Object readValue = agenticScope.readState(arg.name());
        Object argValue = readValue;
        if (argValue == null) {
            argValue = arg.defaultValue();
            if (argValue == null) {
                if (arg.isOptional()) {
                    return null;
                }
                throw new MissingArgumentException(arg.name());
            }
        }
        Object parsedArgument = adaptValueToType(argValue, arg.type(), arg.name());
        if (writeConvertedValue && argValue != parsedArgument) {
            if (agenticScope instanceof DefaultAgenticScope scope) {
                scope.settleReadValue(arg.name(), readValue, parsedArgument);
            } else {
                agenticScope.writeState(arg.name(), parsedArgument);
            }
        }
        return parsedArgument;
    }

    /**
     * Converts the value to the declared type of the argument. A value that can't be converted fails with an
     * {@link AgentInvocationException}, like a missing argument and a failed invocation do, so that it reaches the
     * error handler of the agentic system, which can fix the value in the scope and retry, or provide a result.
     */
    private static Object adaptValueToType(Object value, Type declaredType, String argumentName) {
        try {
            return convertValueToType(value, declaredType, argumentName);
        } catch (AgentInvocationException e) {
            throw e;
        } catch (RuntimeException e) {
            // any other failure, like a text that is not a number for an int argument
            throw new AgentInvocationException(
                    "Cannot read agent argument '" + argumentName + "' as " + declaredType.getTypeName() + ".", e);
        }
    }

    private static Object convertValueToType(Object value, Type declaredType, String argumentName) {
        Class<?> type = rawType(declaredType);
        if (type.isInstance(value)) {
            // a planner reads a JSON array of objects as a List of maps, which is a List but not a List<Person>
            return hasElementsOfDeclaredType(value, declaredType)
                    ? value
                    : readArgument(Json.toJson(value), declaredType, argumentName);
        }
        if (value instanceof String s) {
            return switch (type.getName()) {
                case "java.lang.String", "java.lang.Object" -> s;
                case "int", "java.lang.Integer" -> Integer.parseInt(s);
                case "long", "java.lang.Long" -> Long.parseLong(s);
                case "double", "java.lang.Double" -> Double.parseDouble(s);
                case "float", "java.lang.Float" -> Float.parseFloat(s);
                case "boolean", "java.lang.Boolean" -> Boolean.parseBoolean(s);
                default ->
                    type.isEnum()
                            ? enumConstant(s, type, argumentName)
                            : readArgument(s, declaredType, argumentName);
            };
        }
        if (value instanceof Number n) {
            return switch (type.getName()) {
                case "java.lang.String" -> "" + n;
                case "int", "java.lang.Integer" -> n.intValue();
                case "long", "java.lang.Long" -> n.longValue();
                case "double", "java.lang.Double" -> n.doubleValue();
                case "float", "java.lang.Float" -> n.floatValue();
                case "short", "java.lang.Short" -> n.shortValue();
                case "byte", "java.lang.Byte" -> n.byteValue();
                // through the decimal string of the number, so that a double like 0.1 becomes 0.1 and not its
                // binary approximation, and a BigInteger or BigDecimal keeps all its digits
                case "java.math.BigDecimal" -> new BigDecimal(n.toString());
                case "java.math.BigInteger" -> new BigDecimal(n.toString()).toBigInteger();
                default -> value;
            };
        }
        if ("java.lang.String".equals(type.getName()) && !(value instanceof String)) {
            return Json.toJson(value);
        }
        if (value instanceof Map && !Map.class.isAssignableFrom(type)) {
            return readArgument(Json.toJson(value), declaredType, argumentName);
        }
        // a planner reads a JSON array as a List, so it is converted to the array or the collection that is declared
        if (value instanceof Collection<?> collection && (type.isArray() || Collection.class.isAssignableFrom(type))) {
            // elements that are already of the declared type are copied as they are, instead of read through JSON
            if (hasElementsOfDeclaredType(value, declaredType)) {
                if (type == Set.class) {
                    return new LinkedHashSet<>(collection);
                }
                if (type == List.class) {
                    return new ArrayList<>(collection);
                }
            }
            return readArgument(Json.toJson(value), declaredType, argumentName);
        }
        if (value instanceof Image image && type == ImageContent.class) {
            return ImageContent.from(image);
        }
        if (value instanceof ImageContent imageContent && type == Image.class) {
            return imageContent.image();
        }
        return value;
    }

    /**
     * Whether the elements of a collection, or the values of a map, are of the type declared for them, like the
     * {@code Person} of a {@code List<Person>}. A value that is an instance of the raw class of an argument can
     * still hold elements of another type: a planner reads a JSON array of objects as a {@code List} of maps, which
     * passes as a {@code List<Person>} until the agent reads one of its elements. Nested collections and maps are
     * checked too, the keys of a map are not, and what can't be checked, like a type variable, is taken as right.
     */
    private static boolean hasElementsOfDeclaredType(Object value, Type declaredType) {
        if (declaredType instanceof ParameterizedType parameterizedType) {
            Class<?> rawClass = (Class<?>) parameterizedType.getRawType();
            Type[] typeArguments = parameterizedType.getActualTypeArguments();
            if (value instanceof Collection<?> collection
                    && Collection.class.isAssignableFrom(rawClass)
                    && typeArguments.length == 1) {
                return collection.stream().allMatch(element -> isOfDeclaredType(element, typeArguments[0]));
            }
            if (value instanceof Map<?, ?> map && Map.class.isAssignableFrom(rawClass) && typeArguments.length == 2) {
                return map.values().stream().allMatch(mapValue -> isOfDeclaredType(mapValue, typeArguments[1]));
            }
        }
        return true;
    }

    private static boolean isOfDeclaredType(Object value, Type declaredType) {
        if (value == null) {
            return true;
        }
        if (declaredType instanceof WildcardType wildcardType) {
            return isOfDeclaredType(value, wildcardType.getUpperBounds()[0]);
        }
        if (declaredType instanceof Class<?> clazz) {
            return clazz.isInstance(value);
        }
        if (declaredType instanceof ParameterizedType parameterizedType) {
            return ((Class<?>) parameterizedType.getRawType()).isInstance(value)
                    && hasElementsOfDeclaredType(value, declaredType);
        }
        return true;
    }

    /**
     * A planner, or the caller of an untyped agent, passes an enum constant by its name, which is not JSON, so the
     * name is matched ignoring case, as for the output of an AI service. Anything else is read as JSON, like a quoted
     * name. If that fails too, the message lists the names of the constants, which come from the code, and leaves out
     * the value, which came from a model.
     */
    private static Object enumConstant(String value, Class<?> type, String argumentName) {
        String name = value.trim();
        for (Object constant : type.getEnumConstants()) {
            if (((Enum<?>) constant).name().equalsIgnoreCase(name)) {
                return constant;
            }
        }
        try {
            return Json.fromJson(value, type);
        } catch (Exception e) {
            List<String> names = Arrays.stream(type.getEnumConstants())
                    .map(constant -> ((Enum<?>) constant).name())
                    .toList();
            throw new AgentInvocationException(
                    "Cannot read agent argument '" + argumentName + "' as " + type.getName()
                            + ". It must be the name of one of its constants: " + String.join(", ", names) + ".",
                    e);
        }
    }

    /**
     * A planner describes an argument as JSON, so a type used as an agent argument has to be one a
     * JSON library can build: a record, a type with a no-arg constructor, or one whose constructor
     * carries {@code @JsonCreator}. Saying that is more use than the JSON library's own message,
     * which names neither the argument nor what to do about it. The value itself is left out: it
     * came from a model and can carry anything the prompt did. The JSON is read as the declared type
     * and not as its raw class, so that the elements of a {@code Set<Person>} are read as
     * {@code Person} and one that can't be built fails here, not later in the agent.
     */
    private static Object readArgument(String json, Type type, String argumentName) {
        try {
            return Json.fromJson(json, type);
        } catch (Exception e) {
            throw new AgentInvocationException(
                    "Cannot read agent argument '" + argumentName + "' as " + type.getTypeName()
                            + ". A type used as an agent argument must be a record, have a no-arg"
                            + " constructor, or have a constructor annotated with @JsonCreator.",
                    e);
        }
    }

    public static Method validateAgentClass(Class<?> agentServiceClass) {
        return validateAgentClass(agentServiceClass, true);
    }

    public static Method validateAgentClass(Class<?> agentServiceClass, boolean failOnMissingAnnotation) {
        return validateAgentClass(agentServiceClass, failOnMissingAnnotation, null);
    }

    /**
     * Validates that the given agent type declares a single agent method, and returns it: a method annotated with
     * {@link Agent @Agent} or with the given pattern annotation, declared by the type, its superclasses or its
     * interfaces. The method is found also when the type overrides it without the annotation, as a proxy generated
     * by a container does, and is then invoked through the override.
     */
    public static Method validateAgentClass(
            Class<?> agentServiceClass,
            boolean failOnMissingAnnotation,
            Class<? extends Annotation> patternAnnotation) {
        List<Class<? extends Annotation>> annotations =
                patternAnnotation == null ? List.of(Agent.class) : List.of(Agent.class, patternAnnotation);
        Method agentMethod = null;
        for (Method method : AgentHelpers.methodsAnnotatedWith(agentServiceClass, annotations)) {
            if (agentMethod != null) {
                throw new IllegalArgumentException(
                        "Multiple agent methods found in class: " + agentServiceClass.getName());
            }
            agentMethod = method;
        }
        if (agentMethod == null && failOnMissingAnnotation) {
            throw new IllegalArgumentException("No agent method found in class: " + agentServiceClass.getName());
        }
        return agentMethod;
    }

    public static <T> T buildAgent(Class<T> agentServiceClass, InvocationHandler invocationHandler) {
        return (T) Proxy.newProxyInstance(
                agentServiceClass.getClassLoader(),
                new Class<?>[] {
                    agentServiceClass,
                    InternalAgent.class,
                    AgenticScopeOwner.class,
                    AgenticScopeAccess.class
                },
                invocationHandler);
    }

    /**
     * @return the given agents and the agents that they are made of, at any depth, each of them before the ones that
     *         it is made of
     */
    public static Stream<AgentInstance> withDescendants(List<? extends AgentInstance> agents) {
        return agents.stream().flatMap(agent -> Stream.concat(Stream.of(agent), withDescendants(agent.subagents())));
    }

    public static Map<String, Class<?>> agenticSystemDataTypes(AgentInstance rootAgent) {
        Map<String, Class<?>> dataTypes = new HashMap<>();
        withDescendants(List.of(rootAgent)).forEach(agent -> {
            for (AgentArgument arg : agent.arguments()) {
                recordType(dataTypes, arg.name(), arg.type());
            }
            if (agent.outputKey() != null) {
                recordType(dataTypes, agent.outputKey(), agent.outputType());
            }
        });
        return dataTypes;
    }

    /**
     * @return the wrapper of a primitive type, and any other type as it is
     */
    @SuppressWarnings("unchecked")
    static <T> Class<T> boxed(Class<T> type) {
        return (Class<T>) MethodType.methodType(type).wrap().returnType();
    }

    private static void recordType(Map<String, Class<?>> dataTypes, String name, Type type) {
        Class<?> keyClass = rawType(type);
        if (TokenStream.class.isAssignableFrom(keyClass)) {
            keyClass = String.class;
        }
        // the values of the scope are boxed, so a boolean output is compatible with a Boolean or Object key
        keyClass = boxed(keyClass);
        if (!dataTypes.containsKey(name)) {
            dataTypes.put(name, keyClass);
        } else {
            Class<?> existingType = dataTypes.get(name);
            if (existingType.isAssignableFrom(keyClass)) {
                // do nothing, keep the existing type
            } else if (keyClass.isAssignableFrom(existingType)) {
                dataTypes.put(name, keyClass);
            } else if (isImageType(keyClass) && isImageType(existingType)) {
                // do nothing
            } else {
                throw new AgenticSystemConfigurationException("Conflicting types for key '" + name + "': "
                        + existingType.getName() + " and " + keyClass.getName());
            }
        }
    }

    public static Class<?> rawType(Type type) {
        if (type instanceof Class<?> clazz) {
            return clazz;
        }
        if (type instanceof ParameterizedType parameterizedType) {
            Class<?> clazz = (Class<?>) parameterizedType.getRawType();
            if (clazz == ResultWithAgenticScope.class) {
                return rawType(parameterizedType.getActualTypeArguments()[0]);
            }
            return clazz;
        }
        throw new IllegalArgumentException("Unsupported type: " + type);
    }
}
