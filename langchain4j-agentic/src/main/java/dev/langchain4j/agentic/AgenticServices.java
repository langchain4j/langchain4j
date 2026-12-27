package dev.langchain4j.agentic;

import static dev.langchain4j.agentic.declarative.DeclarativeUtil.activationCondition;
import static dev.langchain4j.agentic.declarative.DeclarativeUtil.agenticScopePredicate;
import static dev.langchain4j.agentic.declarative.DeclarativeUtil.buildListener;
import static dev.langchain4j.agentic.declarative.DeclarativeUtil.checkNoAgenticScopeStoreSupplier;
import static dev.langchain4j.agentic.declarative.DeclarativeUtil.checkNoDecisionSuppliers;
import static dev.langchain4j.agentic.declarative.DeclarativeUtil.checkReturnType;
import static dev.langchain4j.agentic.declarative.DeclarativeUtil.configureAgent;
import static dev.langchain4j.agentic.declarative.DeclarativeUtil.configureDecisionAgent;
import static dev.langchain4j.agentic.declarative.DeclarativeUtil.frameworkParameterCount;
import static dev.langchain4j.agentic.declarative.DeclarativeUtil.invokeStatic;
import static dev.langchain4j.agentic.declarative.DeclarativeUtil.invokeSupplierWithResolvers;
import static dev.langchain4j.agentic.declarative.DeclarativeUtil.isDecisionAgent;
import static dev.langchain4j.agentic.declarative.DeclarativeUtil.predicateHelper;
import static dev.langchain4j.agentic.internal.AgentUtil.agentToExecutor;
import static dev.langchain4j.agentic.internal.AgentUtil.getAnnotatedMethodOnClass;
import static dev.langchain4j.agentic.internal.AgentUtil.humanInTheLoopExecutor;
import static dev.langchain4j.agentic.internal.AgentUtil.keyName;
import static dev.langchain4j.agentic.internal.AgentUtil.nonAiAgentToExecutor;
import static dev.langchain4j.internal.Utils.isNullOrBlank;

import dev.langchain4j.Experimental;
import dev.langchain4j.Internal;
import dev.langchain4j.agentic.agent.AgentBuilder;
import dev.langchain4j.agentic.agent.DecisionAgentBuilder;
import dev.langchain4j.agentic.agent.UntypedAgentBuilder;
import dev.langchain4j.agentic.declarative.A2AAgentCardHeaders;
import dev.langchain4j.agentic.declarative.A2AClientAgent;
import dev.langchain4j.agentic.declarative.A2AClientCustomizer;
import dev.langchain4j.agentic.declarative.A2AServerUrlSupplier;
import dev.langchain4j.agentic.declarative.ActivationCondition;
import dev.langchain4j.agentic.declarative.AgenticScopeStoreSupplier;
import dev.langchain4j.agentic.declarative.ChatModelSupplier;
import dev.langchain4j.agentic.declarative.ConditionalAgent;
import dev.langchain4j.agentic.declarative.LoopAgent;
import dev.langchain4j.agentic.declarative.McpClientAgent;
import dev.langchain4j.agentic.declarative.McpClientSupplier;
import dev.langchain4j.agentic.declarative.ParallelAgent;
import dev.langchain4j.agentic.declarative.ParallelMapperAgent;
import dev.langchain4j.agentic.declarative.PlannerAgent;
import dev.langchain4j.agentic.declarative.RegistryAgent;
import dev.langchain4j.agentic.declarative.SequenceAgent;
import dev.langchain4j.agentic.declarative.TypedKey;
import dev.langchain4j.agentic.internal.A2AClientBuilder;
import dev.langchain4j.agentic.internal.A2AService;
import dev.langchain4j.agentic.internal.AbstractServiceBuilder;
import dev.langchain4j.agentic.internal.AgentExecutor;
import dev.langchain4j.agentic.internal.AgentHelpers;
import dev.langchain4j.agentic.internal.AgentInvoker;
import dev.langchain4j.agentic.internal.AgentUtil;
import dev.langchain4j.agentic.internal.HelperMethod;
import dev.langchain4j.agentic.internal.InternalAgent;
import dev.langchain4j.agentic.internal.McpClientBuilder;
import dev.langchain4j.agentic.internal.McpService;
import dev.langchain4j.agentic.internal.ResolvedParameters;
import dev.langchain4j.agentic.observability.AgentListener;
import dev.langchain4j.agentic.observability.ComposedAgentListener;
import dev.langchain4j.agentic.planner.AgentArgument;
import dev.langchain4j.agentic.planner.AgentCondition;
import dev.langchain4j.agentic.planner.AgentInstance;
import dev.langchain4j.agentic.planner.AgenticService;
import dev.langchain4j.agentic.planner.AgenticSystemConfigurationException;
import dev.langchain4j.agentic.planner.AgentsRegistry;
import dev.langchain4j.agentic.planner.PlannerBasedService;
import dev.langchain4j.agentic.planner.PlannerBasedServiceImpl;
import dev.langchain4j.agentic.scope.AgenticScope;
import dev.langchain4j.agentic.supervisor.SupervisorAgent;
import dev.langchain4j.agentic.supervisor.SupervisorAgentService;
import dev.langchain4j.agentic.supervisor.SupervisorAgentServiceImpl;
import dev.langchain4j.agentic.workflow.ConditionalAgentService;
import dev.langchain4j.agentic.workflow.HumanInTheLoop;
import dev.langchain4j.agentic.workflow.LoopAgentService;
import dev.langchain4j.agentic.workflow.ParallelAgentService;
import dev.langchain4j.agentic.workflow.ParallelMapperService;
import dev.langchain4j.agentic.workflow.SequentialAgentService;
import dev.langchain4j.agentic.workflow.WorkflowAgentsBuilder;
import dev.langchain4j.agentic.workflow.impl.WorkflowAgentsBuilderImpl;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.decision.DecisionModel;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Type;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.ServiceLoader;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Stream;

/**
 * Provides static factory methods to create and configure various types of agent services.
 */
public class AgenticServices {

    private AgenticServices() {}

    private enum WorkflowBuilderProvider {
        INSTANCE;

        private WorkflowAgentsBuilder workflowAgentsBuilder;

        WorkflowBuilderProvider() {
            internalSetWorkflowAgentsBuilder(loadWorkflowAgentsBuilder());
        }

        private static WorkflowAgentsBuilder loadWorkflowAgentsBuilder() {
            ServiceLoader<WorkflowAgentsBuilder> loader = ServiceLoader.load(WorkflowAgentsBuilder.class);

            for (WorkflowAgentsBuilder builder : loader) {
                return builder; // Return the first builder found
            }
            return WorkflowAgentsBuilderImpl.INSTANCE; // Use default implementation
        }

        private void internalSetWorkflowAgentsBuilder(final WorkflowAgentsBuilder workflowAgentsBuilder) {
            this.workflowAgentsBuilder = workflowAgentsBuilder;
        }
    }

    /**
     * Explicitly set a WorkflowAgentsBuilder.
     */
    public static void setWorkflowAgentsBuilder(WorkflowAgentsBuilder workflowAgentsBuilder) {
        WorkflowBuilderProvider.INSTANCE.internalSetWorkflowAgentsBuilder(workflowAgentsBuilder);
    }

    private static WorkflowAgentsBuilder workflowAgentsBuilder() {
        return WorkflowBuilderProvider.INSTANCE.workflowAgentsBuilder;
    }

    /**
     * Creates an agent builder for untyped agents.
     *
     * @return a new UntypedAgentBuilder instance
     */
    public static UntypedAgentBuilder agentBuilder() {
        return new UntypedAgentBuilder();
    }

    /**
     * Creates an agent builder for the given agent service class.
     *
     * @param agentServiceClass the class of the agent service
     * @return a new AgentBuilder instance
     */
    public static <T> AgentBuilder<T, AgentBuilder<T, ?>> agentBuilder(Class<T> agentServiceClass) {
        return new AgentBuilder<>(agentServiceClass);
    }

    /**
     * Creates a builder for a decision agent: an agent whose implementation is a single call to a
     * {@link DecisionModel} instead of a chat model. The agent is defined by a
     * Decision Service interface whose method also carries {@link Agent @Agent}: its arguments are read from the
     * {@link AgenticScope} and sent to the decision model as the input,
     * its return type defines the question(s), and the typed answer is written to the output key. See
     * {@link DecisionAgentBuilder} for the details.
     *
     * @param agentServiceClass the decision agent interface
     * @return a new DecisionAgentBuilder instance
     * @since 1.23.0
     */
    @Experimental
    public static <T> DecisionAgentBuilder<T> decisionAgentBuilder(Class<T> agentServiceClass) {
        return new DecisionAgentBuilder<>(agentServiceClass);
    }

    /**
     * Creates a builder for an agent implementing the human-in-the-loop pattern.
     */
    public static HumanInTheLoop.HumanInTheLoopBuilder humanInTheLoopBuilder() {
        return new HumanInTheLoop.HumanInTheLoopBuilder();
    }

    /**
     * Creates a builder for an untyped agent implementing a workflow sequence of its subagents.
     */
    public static SequentialAgentService<UntypedAgent> sequenceBuilder() {
        return workflowAgentsBuilder().sequenceBuilder();
    }

    /**
     * Creates a builder for an agent implementing a workflow sequence of its subagents
     * that can be invoked in a strongly typed way through the provided agent service interface.
     *
     * @param agentServiceClass the class of the agent service
     */
    public static <T> SequentialAgentService<T> sequenceBuilder(Class<T> agentServiceClass) {
        return workflowAgentsBuilder().sequenceBuilder(agentServiceClass);
    }

    /**
     * Creates a builder for an untyped agent implementing a parallel workflow of its subagents.
     */
    public static ParallelAgentService<UntypedAgent> parallelBuilder() {
        return workflowAgentsBuilder().parallelBuilder();
    }

    /**
     * Creates a builder for an agent implementing a parallel workflow of its subagents
     * that can be invoked in a strongly typed way through the provided agent service interface.
     *
     * @param agentServiceClass the class of the agent service
     */
    public static <T> ParallelAgentService<T> parallelBuilder(Class<T> agentServiceClass) {
        return workflowAgentsBuilder().parallelBuilder(agentServiceClass);
    }

    /**
     * Creates a builder for an untyped agent implementing a parallel mapper workflow
     * that creates multiple instances of the same sub-agent, one per item in a collection.
     */
    public static ParallelMapperService<UntypedAgent> parallelMapperBuilder() {
        return workflowAgentsBuilder().parallelMapperBuilder();
    }

    /**
     * Creates a builder for an agent implementing a parallel mapper workflow
     * that creates multiple instances of the same sub-agent, one per item in a collection,
     * and can be invoked in a strongly typed way through the provided agent service interface.
     *
     * @param agentServiceClass the class of the agent service
     */
    public static <T> ParallelMapperService<T> parallelMapperBuilder(Class<T> agentServiceClass) {
        return workflowAgentsBuilder().parallelMapperBuilder(agentServiceClass);
    }

    /**
     * Creates a builder for an untyped agent implementing a loop workflow of its subagents.
     */
    public static LoopAgentService<UntypedAgent> loopBuilder() {
        return workflowAgentsBuilder().loopBuilder();
    }

    /**
     * Creates a builder for an agent implementing a loop workflow of its subagents
     * that can be invoked in a strongly typed way through the provided agent service interface.
     *
     * @param agentServiceClass the class of the agent service
     */
    public static <T> LoopAgentService<T> loopBuilder(Class<T> agentServiceClass) {
        return workflowAgentsBuilder().loopBuilder(agentServiceClass);
    }

    /**
     * Creates a builder for an untyped agent implementing a conditional workflow of its subagents.
     */
    public static ConditionalAgentService<UntypedAgent> conditionalBuilder() {
        return workflowAgentsBuilder().conditionalBuilder();
    }

    /**
     * Creates a builder for an agent implementing a conditional workflow of its subagents
     * that can be invoked in a strongly typed way through the provided agent service interface.
     *
     * @param agentServiceClass the class of the agent service
     */
    public static <T> ConditionalAgentService<T> conditionalBuilder(Class<T> agentServiceClass) {
        return workflowAgentsBuilder().conditionalBuilder(agentServiceClass);
    }

    /**
     * Creates a builder for a supervisor agent service that can be used to manage and supervise other agents.
     * This is useful for building complex agentic systems where one agent oversees the execution of others.
     */
    public static SupervisorAgentService<SupervisorAgent> supervisorBuilder() {
        return SupervisorAgentServiceImpl.builder();
    }

    /**
     * Creates a builder for a supervisor agent service that can be used to manage and supervise other agents.
     * This is useful for building complex agentic systems where one agent oversees the execution of others.
     *
     * @param agentServiceClass the class of the agent service
     */
    public static <T> SupervisorAgentService<T> supervisorBuilder(Class<T> agentServiceClass) {
        return SupervisorAgentServiceImpl.builder(agentServiceClass);
    }

    /**
     * Creates a builder for a customizable planner agent service.
     */
    public static PlannerBasedService<UntypedAgent> plannerBuilder() {
        return PlannerBasedServiceImpl.builder(UntypedAgent.class);
    }

    /**
     * Creates a builder for a customizable planner agent service.
     *
     * @param agentServiceClass the class of the agent service
     */
    public static <T> PlannerBasedService<T> plannerBuilder(Class<T> agentServiceClass) {
        return PlannerBasedServiceImpl.builder(agentServiceClass);
    }

    /**
     * Creates a builder for an A2A client that can be used to interact with agents over the A2A protocol.
     * This is useful for building agentic systems that communicate with remote agents.
     *
     * @param a2aServerUrl the URL of the A2A server
     * @return a new A2AClientBuilder instance
     */
    public static A2AClientBuilder<UntypedAgent> a2aBuilder(String a2aServerUrl) {
        return a2aBuilder(a2aServerUrl, (String) null);
    }
    /**
     * Creates a builder for an A2A client that can be used to interact with agents over the A2A protocol.This is useful for building agentic systems that communicate with remote agents.
     *
     * @param a2aServerUrl the URL of the A2A server
     * @param tenant the A2A agent tenant
     * @return a new A2AClientBuilder instance
     */
    public static A2AClientBuilder<UntypedAgent> a2aBuilder(String a2aServerUrl, String tenant) {
        return a2aBuilder(a2aServerUrl, tenant, UntypedAgent.class);
    }

    /**
     * Creates a builder for an A2A client that can be used to interact with agents over the A2A protocol.
     * This is useful for building agentic systems that communicate with remote agents.
     *
     * @param a2aServerUrl the URL of the A2A server
     * @param agentServiceClass the class of the agent service
     * @return a new A2AClientBuilder instance
     */
    public static <T> A2AClientBuilder<T> a2aBuilder(String a2aServerUrl, Class<T> agentServiceClass) {
        return A2AService.get().a2aBuilder(a2aServerUrl, null, agentServiceClass);
    }

    /**
     * Creates a builder for an A2A client that can be used to interact with agents over the A2A protocol.
     * This is useful for building agentic systems that communicate with remote agents.
     *
     * @param a2aServerUrl the URL of the A2A server
     * @param tenant the A2A agent tenant
     * @param agentServiceClass the class of the agent service
     * @return a new A2AClientBuilder instance
     */
    public static <T> A2AClientBuilder<T> a2aBuilder(String a2aServerUrl, String tenant, Class<T> agentServiceClass) {
        return A2AService.get().a2aBuilder(a2aServerUrl, tenant, agentServiceClass);
    }

    public interface DeclarativeAgentCreationContext<T> {
        Class<T> agentServiceClass();

        /**
         * The builder of the AI agent being created, or {@code null} when it is another kind of agent.
         */
        AgentBuilder<T, ?> agentBuilder();

        /**
         * The builder of the decision agent being created, or {@code null} when it is another kind of agent.
         */
        default DecisionAgentBuilder<T> decisionAgentBuilder() {
            return null;
        }

        /**
         * The builder of the agent being created when it orchestrates subagents through a planner, like a sequence
         * or any other workflow, a supervisor or a planner agent, or {@code null} when it is another kind of agent.
         */
        default AgenticService<?, T> agenticService() {
            return null;
        }
    }

    public record DefaultDeclarativeAgentCreationContext<T>(Class<T> agentServiceClass, AgentBuilder<T, ?> agentBuilder)
            implements DeclarativeAgentCreationContext<T> {}

    /**
     * The creation context of an agent orchestrating subagents through a planner.
     */
    private record AgenticServiceCreationContext<T>(Class<T> agentServiceClass, AgenticService<?, T> agenticService)
            implements DeclarativeAgentCreationContext<T> {

        @Override
        public AgentBuilder<T, ?> agentBuilder() {
            return null;
        }
    }

    @Internal
    public static final class DefaultDeclarativeDecisionAgentCreationContext<T>
            implements DeclarativeAgentCreationContext<T> {

        private final Class<T> agentServiceClass;
        private final DecisionAgentBuilder<T> decisionAgentBuilder;

        public DefaultDeclarativeDecisionAgentCreationContext(
                Class<T> agentServiceClass, DecisionAgentBuilder<T> decisionAgentBuilder) {
            this.agentServiceClass = agentServiceClass;
            this.decisionAgentBuilder = decisionAgentBuilder;
        }

        @Override
        public Class<T> agentServiceClass() {
            return agentServiceClass;
        }

        @Override
        public AgentBuilder<T, ?> agentBuilder() {
            return null;
        }

        @Override
        public DecisionAgentBuilder<T> decisionAgentBuilder() {
            return decisionAgentBuilder;
        }
    }

    /**
     * The hooks through which an integration takes part in the creation of a declarative agentic system.
     * <p>
     * The {@code configurator} is called for every AI agent and decision agent of the system, and for every agent
     * orchestrating subagents through a planner: a sequence, a loop, a conditional, a parallel or a parallel mapper
     * agent, a supervisor and a planner agent. It is called with a {@link DeclarativeAgentCreationContext}, after the
     * declarative configuration of the agent has been applied and before the agent is built. The context provides
     * the builder of the agent through one of three methods, and the other two return {@code null}:
     * {@code agentBuilder()} for an AI agent, {@code decisionAgentBuilder()} for a decision agent and
     * {@code agenticService()} for an agent orchestrating subagents. So a configurator must check which builder it
     * received before using it, and do nothing with a context providing none of the builders it knows, since other
     * kinds of agents can be added to these. The {@code agentInstanceFactory} is applied to the same agents, and to
     * an A2A or MCP client agent whose type is a class, which cannot be created without it, while one whose type is
     * an interface is always a JDK proxy. What the factory must return for such an agent is described on
     * {@link A2AClientBuilder#agentInstanceFactory(Function)} and
     * {@link McpClientBuilder#agentInstanceFactory(Function)}.
     * <p>
     * It is how an integration registers something on every such agent, like an {@code AgentListener}: a listener
     * is notified of the events of the agent it is registered on, and of the agents below it when it is inherited,
     * but never of the events of the agents containing it, like the model calls that a supervisor makes to choose
     * its subagents.
     * <p>
     * The {@code helperObjectsResolver} is called with the type of every agent that the system builds, the root agent
     * and each nested agent, and returns its <em>helper objects</em>: the objects whose instance methods, annotated
     * with the declarative annotations like {@code @ExitCondition} or {@code @ChatModelSupplier}, configure the agent
     * instead of, or next to, the static methods of the agent type. It can return {@code null} or an empty list for
     * an agent without helper objects. It is how a dependency injection container provides the helpers of an agent
     * as methods of a managed bean, typically an instance of the agent type itself.
     * <p>
     * The {@code helperObjectsResolver} is called once for each agent, when the agentic system is built.
     * The returned objects are then shared by all the invocations of the agent, also by the ones running at the same time, so they must be
     * thread-safe, or be proxies finding the current instance at each call, like the client proxies of the
     * normal-scoped beans of a CDI container. Their annotated methods are found and invoked through reflection, on the
     * class of each object, its superclasses and its interfaces. They can have any visibility but private, and cannot
     * be final unless their class is final too: a container invokes them through the proxy of its bean, which cannot
     * override such methods, so they would run on the proxy, without its injected fields, while no proxy subclasses a
     * final class. A helper method declared by the agent type itself that is
     * not static needs one of the helper objects to be invoked on, an instance of its declaring class, typically the
     * agent bean: the agentic system fails to build otherwise, instead of skipping the helper silently.
     * <p>
     * The {@code subAgentResolver} is called with each type listed among the subagents of a declarative agent, and
     * returns the subagent to use for it, or {@code null} to let the system build it from that type. When it returns
     * an instance of a class with an {@code @Agent} or {@code @HumanInTheLoop} method, a non-AI agent or a
     * human-in-the-loop object, the helper objects of the subagent are that instance followed by the ones that the
     * {@code helperObjectsResolver} returns for the listed type, not for the class of the instance, which can be the
     * proxy of a container bean. Helper objects are compared by identity: an object returned by both resolvers, like
     * the bean of a container, counts once, while another instance of the same class is a second helper object, whose
     * helpers conflict with the ones of the first. When the {@code subAgentResolver} returns an agent that is built
     * already, like one created by an agent builder or by {@code AgenticServices.humanInTheLoopBuilder()}, the
     * {@code helperObjectsResolver} is not called for it: its helpers belong to whoever built it.
     * <p>
     * Create a configurator with {@link #builder()}, setting only the hooks needed: the constructors are kept, but
     * each hook added to the record adds a positional component to them.
     */
    public record AgentConfigurator(
            Consumer<DeclarativeAgentCreationContext<?>> configurator,
            Function<Class<?>, Object> subAgentResolver,
            Function<InternalAgent, Object> agentInstanceFactory,
            Supplier<Object> defaultMemoryIdSupplier,
            Function<Class<?>, List<?>> helperObjectsResolver) {

        private static final AgentConfigurator EMPTY = new AgentConfigurator(ctx -> {});

        public AgentConfigurator(Consumer<DeclarativeAgentCreationContext<?>> configurator) {
            this(configurator, null, null, null, null);
        }

        public AgentConfigurator(
                Consumer<DeclarativeAgentCreationContext<?>> configurator,
                Function<Class<?>, Object> subAgentResolver,
                Function<InternalAgent, Object> agentInstanceFactory) {
            this(configurator, subAgentResolver, agentInstanceFactory, null, null);
        }

        public AgentConfigurator(
                Consumer<DeclarativeAgentCreationContext<?>> configurator,
                Function<Class<?>, Object> subAgentResolver,
                Function<InternalAgent, Object> agentInstanceFactory,
                Supplier<Object> defaultMemoryIdSupplier) {
            this(configurator, subAgentResolver, agentInstanceFactory, defaultMemoryIdSupplier, null);
        }

        public static AgentConfigurator empty() {
            return EMPTY;
        }

        /**
         * A builder of a configurator: every hook is optional, and the {@code configurator} does nothing by default.
         */
        public static Builder builder() {
            return new Builder();
        }

        /**
         * The helper objects of the given agent type returned by the {@code helperObjectsResolver}, or an empty list
         * when there is no resolver or it returns nothing.
         */
        public List<Object> helperObjects(Class<?> agentType) {
            if (helperObjectsResolver == null) {
                return List.of();
            }
            List<?> helperObjects = helperObjectsResolver.apply(agentType);
            if (helperObjects == null) {
                return List.of();
            }
            if (helperObjects.stream().anyMatch(Objects::isNull)) {
                throw new IllegalArgumentException(
                        "The helperObjectsResolver returned a null helper object for the agent " + agentType.getName());
            }
            return new ArrayList<>(helperObjects);
        }

        public static final class Builder {

            private Consumer<DeclarativeAgentCreationContext<?>> configurator = ctx -> {};
            private Function<Class<?>, Object> subAgentResolver;
            private Function<InternalAgent, Object> agentInstanceFactory;
            private Supplier<Object> defaultMemoryIdSupplier;
            private Function<Class<?>, List<?>> helperObjectsResolver;

            private Builder() {}

            public Builder configurator(Consumer<DeclarativeAgentCreationContext<?>> configurator) {
                this.configurator = configurator;
                return this;
            }

            public Builder subAgentResolver(Function<Class<?>, Object> subAgentResolver) {
                this.subAgentResolver = subAgentResolver;
                return this;
            }

            public Builder agentInstanceFactory(Function<InternalAgent, Object> agentInstanceFactory) {
                this.agentInstanceFactory = agentInstanceFactory;
                return this;
            }

            public Builder defaultMemoryIdSupplier(Supplier<Object> defaultMemoryIdSupplier) {
                this.defaultMemoryIdSupplier = defaultMemoryIdSupplier;
                return this;
            }

            public Builder helperObjectsResolver(Function<Class<?>, List<?>> helperObjectsResolver) {
                this.helperObjectsResolver = helperObjectsResolver;
                return this;
            }

            public AgentConfigurator build() {
                return new AgentConfigurator(
                        configurator,
                        subAgentResolver,
                        agentInstanceFactory,
                        defaultMemoryIdSupplier,
                        helperObjectsResolver);
            }
        }

        /**
         * A configurator returning the given helper objects for the root agent, already resolved, instead of asking
         * the resolver for them again: the resolver is called once for each agent.
         */
        private AgentConfigurator withRootHelperObjects(Class<?> rootAgentType, List<Object> rootHelperObjects) {
            if (helperObjectsResolver == null) {
                return this;
            }
            return new AgentConfigurator(
                    configurator,
                    subAgentResolver,
                    agentInstanceFactory,
                    defaultMemoryIdSupplier,
                    agentType -> agentType == rootAgentType ? rootHelperObjects : helperObjects(agentType));
        }
    }

    /**
     * Creates an instance of an agentic system defined through the declarative API.
     *
     * @param agentServiceClass the class of the agent service
     */
    public static <T> T createAgenticSystem(Class<T> agentServiceClass) {
        return createAgenticSystem(agentServiceClass, declarativeChatModel(AgentHelpers.staticOnly(agentServiceClass)));
    }

    /**
     * Creates an instance of an agentic system defined through the declarative API and using the provided ChatModel.
     *
     * @param agentServiceClass the class of the agent service
     * @param chatModel the ChatModel used by default for all agents participating in this agentic system
     */
    public static <T> T createAgenticSystem(Class<T> agentServiceClass, ChatModel chatModel) {
        return createAgenticSystem(agentServiceClass, chatModel, AgentConfigurator.empty());
    }

    /**
     * Creates an instance of an agentic system defined through the declarative API.
     *
     * @param agentServiceClass the class of the agent service
     * @param agentConfigurator A callback to tweak the configuration of each agent created in this agentic system
     */
    public static <T> T createAgenticSystem(Class<T> agentServiceClass, AgentConfigurator agentConfigurator) {
        // the helper objects of the root agent are needed twice, for its default chat model and to build it
        List<Object> rootHelperObjects = agentConfigurator.helperObjects(agentServiceClass);
        return createAgenticSystem(
                agentServiceClass,
                declarativeChatModel(AgentHelpers.of(agentServiceClass, rootHelperObjects)),
                agentConfigurator.withRootHelperObjects(agentServiceClass, rootHelperObjects));
    }

    /**
     * Creates an instance of an agentic system defined through the declarative API and using the provided ChatModel.
     *
     * @param agentServiceClass the class of the agent service
     * @param chatModel the ChatModel used by default for all agents participating in this agentic system
     * @param agentConfigurator A callback to tweak the configuration of each agent created in this agentic system
     */
    public static <T> T createAgenticSystem(
            Class<T> agentServiceClass, ChatModel chatModel, AgentConfigurator agentConfigurator) {
        T agent = createComposedAgent(agentServiceClass, chatModel, agentConfigurator);

        if (agent == null) {
            Optional<Method> a2aClientMethod = getAnnotatedMethodOnClass(agentServiceClass, A2AClientAgent.class);
            if (a2aClientMethod.isPresent()) {
                return createA2AClient(agentServiceClass, a2aClientMethod.get(), agentConfigurator);
            }

            Optional<Method> mcpClientMethod = getAnnotatedMethodOnClass(agentServiceClass, McpClientAgent.class);
            if (mcpClientMethod.isPresent()) {
                return createMcpClient(agentServiceClass, mcpClientMethod.get(), agentConfigurator);
            }

            if (isDecisionAgent(agentServiceClass)) {
                return createDecisionAgent(agentServiceClass, agentConfigurator);
            }

            var agentBuilder = AgentBuilder.withoutDeclarativeConfiguration(agentServiceClass);
            configureAgent(agentServiceClass, chatModel, agentBuilder, agentConfigurator);
            agent = agentBuilder.build();
        }

        if (agent == null) {
            throw new IllegalArgumentException("Provided class " + agentServiceClass.getName() + " is not an agent.");
        }

        return agent;
    }

    /**
     * The chat model used by default by the agents of an agentic system, when none is given: the one returned by the
     * {@link ChatModelSupplier} helper of its root agent whose parameters are all provided by a resolver, or
     * {@code null}.
     */
    private static ChatModel declarativeChatModel(AgentHelpers helpers) {
        Class<?> agentServiceClass = helpers.agentType();
        return helpers.select(
                        ChatModelSupplier.class, method -> frameworkParameterCount(agentServiceClass, method) == 0)
                .map(helper -> {
                    checkReturnType(helper.method(), ChatModel.class);
                    return invokeSupplierWithResolvers(agentServiceClass, helper, ChatModel.class);
                })
                .orElse(null);
    }

    /**
     * The helpers of the given agent: the static methods of its type and the instance methods of the helper objects
     * that the configurator resolves for it.
     */
    private static AgentHelpers helpers(Class<?> agentServiceClass, AgentConfigurator agentConfigurator) {
        return AgentHelpers.of(agentServiceClass, agentConfigurator.helperObjects(agentServiceClass));
    }

    private static <T> T createComposedAgent(
            Class<T> agentServiceClass, ChatModel chatModel, AgentConfigurator agentConfigurator) {
        Optional<Method> sequenceMethod = getAnnotatedMethodOnClass(agentServiceClass, SequenceAgent.class);
        if (sequenceMethod.isPresent()) {
            return buildSequentialAgent(agentServiceClass, sequenceMethod.get(), chatModel, agentConfigurator);
        }

        Optional<Method> loopMethod = getAnnotatedMethodOnClass(agentServiceClass, LoopAgent.class);
        if (loopMethod.isPresent()) {
            return buildLoopAgent(agentServiceClass, loopMethod.get(), chatModel, agentConfigurator);
        }

        Optional<Method> conditionalMethod = getAnnotatedMethodOnClass(agentServiceClass, ConditionalAgent.class);
        if (conditionalMethod.isPresent()) {
            return buildConditionalAgent(agentServiceClass, conditionalMethod.get(), chatModel, agentConfigurator);
        }

        Optional<Method> parallelMethod = getAnnotatedMethodOnClass(agentServiceClass, ParallelAgent.class);
        if (parallelMethod.isPresent()) {
            return buildParallelAgent(agentServiceClass, parallelMethod.get(), chatModel, agentConfigurator);
        }

        Optional<Method> parallelMapperMethod = getAnnotatedMethodOnClass(agentServiceClass, ParallelMapperAgent.class);
        if (parallelMapperMethod.isPresent()) {
            return buildParallelMapperAgent(
                    agentServiceClass, parallelMapperMethod.get(), chatModel, agentConfigurator);
        }

        Optional<Method> supervisorMethod =
                getAnnotatedMethodOnClass(agentServiceClass, dev.langchain4j.agentic.declarative.SupervisorAgent.class);
        if (supervisorMethod.isPresent()) {
            return buildSupervisorAgent(agentServiceClass, supervisorMethod.get(), chatModel, agentConfigurator);
        }

        Optional<Method> plannerMethod = getAnnotatedMethodOnClass(agentServiceClass, PlannerAgent.class);
        if (plannerMethod.isPresent()) {
            return buildPlannerAgent(agentServiceClass, plannerMethod.get(), chatModel, agentConfigurator);
        }

        return null;
    }

    private static void setAgentInstanceFactory(Object builder, AgentConfigurator agentConfigurator) {
        if (agentConfigurator.agentInstanceFactory() != null) {
            serviceBuilder(builder, "agent instance factory").agentInstanceFactory(agentConfigurator.agentInstanceFactory());
        }
        if (agentConfigurator.defaultMemoryIdSupplier() != null) {
            serviceBuilder(builder, "default memory id supplier")
                    .defaultMemoryIdSupplier(agentConfigurator.defaultMemoryIdSupplier());
        }
    }

    /**
     * @throws AgenticSystemConfigurationException if the given builder, returned by the {@link WorkflowAgentsBuilder},
     *         does not extend {@link AbstractServiceBuilder}, so it cannot get the given configuration of the agent
     */
    private static AbstractServiceBuilder<?, ?> serviceBuilder(Object builder, String configuration) {
        if (builder instanceof AbstractServiceBuilder<?, ?> serviceBuilder) {
            return serviceBuilder;
        }
        throw new AgenticSystemConfigurationException("The builder " + builder.getClass().getName()
                + " returned by the WorkflowAgentsBuilder cannot get the " + configuration + " of the agent: it has to"
                + " extend " + AbstractServiceBuilder.class.getName() + ", typically through the default builder of"
                + " its kind, like SequentialAgentServiceImpl.");
    }

    /**
     * Applies the helper objects of the agent to the builder returned by the {@link WorkflowAgentsBuilder}, whose
     * constructor applied the static helpers of the agent type: the helpers of the objects are applied on top of
     * them, before the attributes of the agent annotation.
     */
    private static void setHelperObjects(Object builder, List<Object> helperObjects) {
        if (!helperObjects.isEmpty()) {
            serviceBuilder(builder, "helper objects").helperObjects(helperObjects);
        }
    }

    /**
     * Hands the builder of an agent orchestrating subagents to the configurator, once its declarative configuration
     * has been applied.
     */
    private static <T> void applyConfigurator(
            Class<T> agentServiceClass, AgenticService<?, T> builder, AgentConfigurator agentConfigurator) {
        agentConfigurator.configurator().accept(new AgenticServiceCreationContext<>(agentServiceClass, builder));
    }

    private static void buildAgentSpecs(
            Method agentMethod,
            String name,
            String description,
            String outputKey,
            boolean compensateOnError,
            AgenticService<?, ?> builder) {
        if (!isNullOrBlank(name)) {
            builder.name(name);
        } else {
            builder.name(agentMethod.getName());
        }
        if (!isNullOrBlank(description)) {
            builder.description(description);
        }
        if (!isNullOrBlank(outputKey)) {
            builder.outputKey(outputKey);
        }
        if (compensateOnError) {
            builder.compensateOnError(true);
        }
    }

    private static <T> T buildSequentialAgent(
            Class<T> agentServiceClass, Method agentMethod, ChatModel chatModel, AgentConfigurator agentConfigurator) {
        SequenceAgent annotation = agentMethod.getAnnotation(SequenceAgent.class);
        var builder = sequenceBuilder(agentServiceClass);
        setHelperObjects(builder, agentConfigurator.helperObjects(agentServiceClass));
        builder.subAgents(createSubagents(annotation.subAgents(), chatModel, agentConfigurator));

        setAgentInstanceFactory(builder, agentConfigurator);

        buildAgentSpecs(
                agentMethod,
                annotation.name(),
                annotation.description(),
                AgentUtil.outputKey(annotation.outputKey(), annotation.typedOutputKey()),
                annotation.compensateOnError(),
                builder);

        applyConfigurator(agentServiceClass, builder, agentConfigurator);
        return builder.build();
    }

    private static <T> T buildLoopAgent(
            Class<T> agentServiceClass, Method agentMethod, ChatModel chatModel, AgentConfigurator agentConfigurator) {
        LoopAgent annotation = agentMethod.getAnnotation(LoopAgent.class);
        var builder = loopBuilder(agentServiceClass);
        setHelperObjects(builder, agentConfigurator.helperObjects(agentServiceClass));
        builder.subAgents(createSubagents(annotation.subAgents(), chatModel, agentConfigurator))
                .maxIterations(annotation.maxIterations());

        setAgentInstanceFactory(builder, agentConfigurator);

        buildAgentSpecs(
                agentMethod,
                annotation.name(),
                annotation.description(),
                AgentUtil.outputKey(annotation.outputKey(), annotation.typedOutputKey()),
                annotation.compensateOnError(),
                builder);

        applyConfigurator(agentServiceClass, builder, agentConfigurator);
        return builder.build();
    }

    private static <T> T buildConditionalAgent(
            Class<T> agentServiceClass, Method agentMethod, ChatModel chatModel, AgentConfigurator agentConfigurator) {
        ConditionalAgent annotation = agentMethod.getAnnotation(ConditionalAgent.class);
        var builder = conditionalBuilder(agentServiceClass);
        List<Object> helperObjects = agentConfigurator.helperObjects(agentServiceClass);
        setHelperObjects(builder, helperObjects);

        setAgentInstanceFactory(builder, agentConfigurator);

        buildAgentSpecs(
                agentMethod,
                annotation.name(),
                annotation.description(),
                AgentUtil.outputKey(annotation.outputKey(), annotation.typedOutputKey()),
                annotation.compensateOnError(),
                builder);

        AgentHelpers helpers = AgentHelpers.of(agentServiceClass, helperObjects);
        for (Class<?> subagent : annotation.subAgents()) {
            Predicate<Method> namesSubagent = method -> Arrays.asList(
                            method.getAnnotation(ActivationCondition.class).value())
                    .contains(subagent);
            checkSingleCondition(helpers, subagent, namesSubagent);
            predicateHelper(helpers, ActivationCondition.class, namesSubagent)
                    .ifPresent(helper -> builder.subAgent(
                            helper.method()
                                    .getAnnotation(ActivationCondition.class)
                                    .description(),
                            agenticScopePredicate(agentServiceClass, helper),
                            createSubagent(subagent, chatModel, agentConfigurator)));
        }

        applyConfigurator(agentServiceClass, builder, agentConfigurator);
        return builder.build();
    }

    private static void checkSingleCondition(
            AgentHelpers helpers, Class<?> subagent, Predicate<Method> namesSubagent) {
        List<HelperMethod> conditions = helpers.selectAll(ActivationCondition.class, namesSubagent);
        if (conditions.size() > 1) {
            throw new AgenticSystemConfigurationException("The subagent " + subagent.getName()
                    + " of the @ConditionalAgent " + helpers.agentType().getName()
                    + " is named by two @ActivationCondition helpers, " + conditions.get(0).describe() + " and "
                    + conditions.get(1).describe() + ": name each subagent in only one condition.");
        }
    }

    private static <T> T buildParallelAgent(
            Class<T> agentServiceClass, Method agentMethod, ChatModel chatModel, AgentConfigurator agentConfigurator) {
        ParallelAgent annotation = agentMethod.getAnnotation(ParallelAgent.class);
        var builder = parallelBuilder(agentServiceClass);
        setHelperObjects(builder, agentConfigurator.helperObjects(agentServiceClass));
        builder.subAgents(createSubagents(annotation.subAgents(), chatModel, agentConfigurator));

        setAgentInstanceFactory(builder, agentConfigurator);

        buildAgentSpecs(
                agentMethod,
                annotation.name(),
                annotation.description(),
                AgentUtil.outputKey(annotation.outputKey(), annotation.typedOutputKey()),
                annotation.compensateOnError(),
                builder);

        applyConfigurator(agentServiceClass, builder, agentConfigurator);
        return builder.build();
    }

    private static <T> T buildParallelMapperAgent(
            Class<T> agentServiceClass, Method agentMethod, ChatModel chatModel, AgentConfigurator agentConfigurator) {
        ParallelMapperAgent annotation = agentMethod.getAnnotation(ParallelMapperAgent.class);
        var builder = parallelMapperBuilder(agentServiceClass);
        setHelperObjects(builder, agentConfigurator.helperObjects(agentServiceClass));
        builder.subAgents(List.of(createSubagent(annotation.subAgent(), chatModel, agentConfigurator)))
                .itemsProvider(annotation.itemsProvider());

        setAgentInstanceFactory(builder, agentConfigurator);

        buildAgentSpecs(
                agentMethod,
                annotation.name(),
                annotation.description(),
                AgentUtil.outputKey(annotation.outputKey(), annotation.typedOutputKey()),
                annotation.compensateOnError(),
                builder);

        applyConfigurator(agentServiceClass, builder, agentConfigurator);
        return builder.build();
    }

    private static <T> T buildPlannerAgent(
            Class<T> agentServiceClass, Method agentMethod, ChatModel chatModel, AgentConfigurator agentConfigurator) {
        PlannerAgent annotation = agentMethod.getAnnotation(PlannerAgent.class);
        var builder = new PlannerBasedServiceImpl<>(
                        agentServiceClass, agentMethod, agentConfigurator.helperObjects(agentServiceClass))
                .subAgents(createSubagents(annotation.subAgents(), chatModel, agentConfigurator));

        setAgentInstanceFactory(builder, agentConfigurator);

        buildAgentSpecs(
                agentMethod,
                annotation.name(),
                annotation.description(),
                AgentUtil.outputKey(annotation.outputKey(), annotation.typedOutputKey()),
                annotation.compensateOnError(),
                builder);

        applyConfigurator(agentServiceClass, builder, agentConfigurator);
        return builder.build();
    }

    private static <T> T buildSupervisorAgent(
            Class<T> agentServiceClass, Method agentMethod, ChatModel chatModel, AgentConfigurator agentConfigurator) {
        dev.langchain4j.agentic.declarative.SupervisorAgent supervisorAgent =
                agentMethod.getAnnotation(dev.langchain4j.agentic.declarative.SupervisorAgent.class);
        var builder = new SupervisorAgentServiceImpl<>(
                        agentServiceClass, agentMethod, chatModel, agentConfigurator.helperObjects(agentServiceClass))
                .maxAgentsInvocations(supervisorAgent.maxAgentsInvocations())
                .contextGenerationStrategy(supervisorAgent.contextStrategy())
                .responseStrategy(supervisorAgent.responseStrategy())
                .subAgents(createSubagents(supervisorAgent.subAgents(), chatModel, agentConfigurator));

        setAgentInstanceFactory(builder, agentConfigurator);

        if (!isNullOrBlank(supervisorAgent.name())) {
            builder.name(supervisorAgent.name());
        } else {
            builder.name(agentMethod.getName());
        }
        if (!isNullOrBlank(supervisorAgent.description())) {
            builder.description(supervisorAgent.description());
        }
        builder.outputKey(AgentUtil.outputKey(supervisorAgent.outputKey(), supervisorAgent.typedOutputKey()));
        if (supervisorAgent.compensateOnError()) {
            builder.compensateOnError(true);
        }

        applyConfigurator(agentServiceClass, builder, agentConfigurator);
        return builder.build();
    }

    private static List<AgentExecutor> createSubagents(
            Class<?>[] subAgents, ChatModel chatModel, AgentConfigurator agentConfigurator) {
        return Stream.of(subAgents)
                .map(subagent -> createSubagent(subagent, chatModel, agentConfigurator))
                .toList();
    }

    private static AgentExecutor createSubagent(
            Class<?> subgentClass, ChatModel chatModel, AgentConfigurator agentConfigurator) {
        if (agentConfigurator.subAgentResolver() != null) {
            Object subagent = agentConfigurator.subAgentResolver().apply(subgentClass);
            if (subagent != null) {
                return agentToExecutor(subagent, () -> agentConfigurator.helperObjects(subgentClass));
            }
        }

        AgentExecutor agentExecutor = createBuiltInAgentExecutor(subgentClass, chatModel, agentConfigurator);
        if (agentExecutor != null) {
            return agentExecutor;
        }

        AgentBuilder<?, ?> agentBuilder = AgentBuilder.withoutDeclarativeConfiguration(subgentClass);
        configureAgent(subgentClass, chatModel, agentBuilder, agentConfigurator);

        return agentToExecutor(agentBuilder.build());
    }

    public static AgentExecutor createBuiltInAgentExecutor(Class<?> agentServiceClass) {
        return createBuiltInAgentExecutor(
                agentServiceClass,
                declarativeChatModel(AgentHelpers.staticOnly(agentServiceClass)),
                AgentConfigurator.empty());
    }

    private static AgentExecutor createBuiltInAgentExecutor(
            Class<?> agentServiceClass, ChatModel chatModel, AgentConfigurator agentConfigurator) {
        Optional<Method> sequenceMethod = getAnnotatedMethodOnClass(agentServiceClass, SequenceAgent.class);
        if (sequenceMethod.isPresent()) {
            Method method = sequenceMethod.get();
            InternalAgent agent =
                    (InternalAgent) buildSequentialAgent(agentServiceClass, method, chatModel, agentConfigurator);
            return new AgentExecutor(AgentInvoker.fromMethod(agent, method), agent);
        }

        Optional<Method> loopMethod = getAnnotatedMethodOnClass(agentServiceClass, LoopAgent.class);
        if (loopMethod.isPresent()) {
            Method method = loopMethod.get();
            InternalAgent agent =
                    (InternalAgent) buildLoopAgent(agentServiceClass, method, chatModel, agentConfigurator);
            return new AgentExecutor(AgentInvoker.fromMethod(agent, method), agent);
        }

        Optional<Method> conditionalMethod = getAnnotatedMethodOnClass(agentServiceClass, ConditionalAgent.class);
        if (conditionalMethod.isPresent()) {
            Method method = conditionalMethod.get();
            InternalAgent agent =
                    (InternalAgent) buildConditionalAgent(agentServiceClass, method, chatModel, agentConfigurator);
            return new AgentExecutor(AgentInvoker.fromMethod(agent, method), agent);
        }

        Optional<Method> parallelMethod = getAnnotatedMethodOnClass(agentServiceClass, ParallelAgent.class);
        if (parallelMethod.isPresent()) {
            Method method = parallelMethod.get();
            InternalAgent agent =
                    (InternalAgent) buildParallelAgent(agentServiceClass, method, chatModel, agentConfigurator);
            return new AgentExecutor(AgentInvoker.fromMethod(agent, method), agent);
        }

        Optional<Method> parallelMapperMethod = getAnnotatedMethodOnClass(agentServiceClass, ParallelMapperAgent.class);
        if (parallelMapperMethod.isPresent()) {
            Method method = parallelMapperMethod.get();
            InternalAgent agent =
                    (InternalAgent) buildParallelMapperAgent(agentServiceClass, method, chatModel, agentConfigurator);
            return new AgentExecutor(AgentInvoker.fromMethod(agent, method), agent);
        }

        Optional<Method> supervisorMethod =
                getAnnotatedMethodOnClass(agentServiceClass, dev.langchain4j.agentic.declarative.SupervisorAgent.class);
        if (supervisorMethod.isPresent()) {
            Method method = supervisorMethod.get();
            InternalAgent agent =
                    (InternalAgent) buildSupervisorAgent(agentServiceClass, method, chatModel, agentConfigurator);
            return new AgentExecutor(AgentInvoker.fromMethod(agent, method), agent);
        }

        Optional<Method> plannerMethod = getAnnotatedMethodOnClass(agentServiceClass, PlannerAgent.class);
        if (plannerMethod.isPresent()) {
            Method method = plannerMethod.get();
            InternalAgent agent =
                    (InternalAgent) buildPlannerAgent(agentServiceClass, method, chatModel, agentConfigurator);
            return new AgentExecutor(AgentInvoker.fromMethod(agent, method), agent);
        }

        Optional<Method> humanInTheLoopMethod =
                getAnnotatedMethodOnClass(agentServiceClass, dev.langchain4j.agentic.declarative.HumanInTheLoop.class);
        if (humanInTheLoopMethod.isPresent()) {
            return humanInTheLoopExecutor(
                    humanInTheLoopMethod.get(), null, helpers(agentServiceClass, agentConfigurator));
        }

        Optional<Method> a2aClientMethod = getAnnotatedMethodOnClass(agentServiceClass, A2AClientAgent.class);
        if (a2aClientMethod.isPresent()) {
            return agentToExecutor(createA2AClient(agentServiceClass, a2aClientMethod.get(), agentConfigurator));
        }

        Optional<Method> registryAgentMethod = getAnnotatedMethodOnClass(agentServiceClass, RegistryAgent.class);
        if (registryAgentMethod.isPresent()) {
            return createRegistryAgent(
                    agentServiceClass, registryAgentMethod.get(), helpers(agentServiceClass, agentConfigurator));
        }

        Optional<Method> mcpClientMethod = getAnnotatedMethodOnClass(agentServiceClass, McpClientAgent.class);
        if (mcpClientMethod.isPresent()) {
            return createMcpClientAgent(agentServiceClass, mcpClientMethod.get(), agentConfigurator);
        }

        if (isDecisionAgent(agentServiceClass)) {
            return agentToExecutor(createDecisionAgent(agentServiceClass, agentConfigurator));
        }

        if (!agentServiceClass.isInterface()) {
            Method agenticMethod = nonAiAgentMethod(agentServiceClass);
            if (agenticMethod != null) {
                AgentHelpers helpers = helpers(agentServiceClass, agentConfigurator);
                checkNoDecisionSuppliers(helpers);
                checkNoAgenticScopeStoreSupplier(helpers);
                ResolvedParameters parameters = ResolvedParameters.of(agentServiceClass, agenticMethod);
                return nonAiAgentToExecutor(
                        new AgenticScopeFunction<>(scope -> invokeStatic(
                                agenticMethod,
                                parameters
                                        .invocationArguments(scope, Map.of(), true)
                                        .positionalArgs())),
                        agenticMethod,
                        helpers);
            }
        }

        return null;
    }

    private static <T> T createDecisionAgent(Class<T> agentServiceClass, AgentConfigurator agentConfigurator) {
        DecisionAgentBuilder<T> builder = DecisionAgentBuilder.withoutDeclarativeConfiguration(agentServiceClass);
        configureDecisionAgent(agentServiceClass, builder, agentConfigurator);
        if (!builder.hasDecisionModel()) {
            throw new AgenticSystemConfigurationException("DecisionModel not provided for the decision agent "
                    + agentServiceClass.getName()
                    + ". Please provide one with a method annotated with @DecisionModelSupplier, static on the agent "
                    + "type or declared by a helper object.");
        }
        return builder.build();
    }

    private static AgentExecutor createRegistryAgent(
            Class<?> agentServiceClass, Method registryMethod, AgentHelpers helpers) {
        if (activationCondition(helpers) != null) {
            throw new AgenticSystemConfigurationException(
                    "An @ActivationCondition is not supported on the @RegistryAgent "
                            + agentServiceClass.getName()
                            + ", because its agent is taken already built from the registry. "
                            + "Set the activation condition when building the agent registered as '"
                            + registryMethod.getAnnotation(RegistryAgent.class).value() + "'.");
        }
        if (helpers.select(AgenticScopeStoreSupplier.class).isPresent()) {
            throw new AgenticSystemConfigurationException(
                    "An @AgenticScopeStoreSupplier is not supported on the @RegistryAgent "
                            + agentServiceClass.getName()
                            + ", because its agent is taken already built from the registry. "
                            + "Set the store when building the agent registered as '"
                            + registryMethod.getAnnotation(RegistryAgent.class).value() + "'.");
        }
        String registryName = registryMethod.getAnnotation(RegistryAgent.class).value();
        AgentInstance agent = AgentsRegistry.get().getAgent(registryName);
        return agentToExecutor(agent);
    }

    private static <T> T createA2AClient(
            Class<T> agentServiceClass, Method a2aMethod, AgentConfigurator agentConfigurator) {
        AgentHelpers helpers = helpers(agentServiceClass, agentConfigurator);
        checkNoAgenticScopeStoreSupplier(helpers);
        var a2aClient = a2aMethod.getAnnotation(A2AClientAgent.class);
        String a2aServerUrl = resolveA2AServerUrl(helpers, a2aClient);
        // checked before creating the builder, which validates the A2A server URL, and its resolved parameters are
        // resolved now, while the method runs when the client is created on the first invocation of the agent
        Optional<ResolvedParameters> customizer = helpers.select(A2AClientCustomizer.class)
                .map(helper -> ResolvedParameters.of(agentServiceClass, helper)
                        .checkFrameworkParameters(Object.class)
                        .resolvedNow());
        Optional<ResolvedParameters> cardHeaders = helpers.select(A2AAgentCardHeaders.class)
                .map(helper -> {
                    checkReturnType(helper.method(), Map.class);
                    return ResolvedParameters.of(agentServiceClass, helper)
                            .checkAllResolved()
                            .resolvedNow();
                });
        var a2aClientBuilder = a2aBuilder(a2aServerUrl, a2aClient.tenant(), agentServiceClass);

        a2aClientBuilder
                .inputKeys(Stream.of(a2aMethod.getParameters())
                        .map(AgentInvoker::parameterName)
                        .toArray(String[]::new))
                .outputKey(AgentUtil.outputKey(a2aClient.outputKey(), a2aClient.typedOutputKey()))
                .async(a2aClient.async());
        // The factory of the configurator is the one of all the agents of an integration, which is not expected to
        // know an agent that can be a JDK proxy: it is passed on only for a class, which cannot be created without it
        if (!agentServiceClass.isInterface()) {
            a2aClientBuilder.agentInstanceFactory(agentConfigurator.agentInstanceFactory());
        }
        if (a2aClient.resolutionTimeoutSeconds() != -1) {
            a2aClientBuilder.resolutionTimeout(Duration.ofSeconds(a2aClient.resolutionTimeoutSeconds()));
        }
        AgentCondition a2aActivationCondition = activationCondition(helpers);
        if (a2aActivationCondition != null) {
            a2aClientBuilder.activationCondition(
                    a2aActivationCondition.description(), a2aActivationCondition.predicate());
        }
        customizer.ifPresent(parameters -> a2aClientBuilder.clientCustomizer(cb -> parameters.invoke(cb)));
        cardHeaders.ifPresent(parameters -> a2aClientBuilder.agentCardHeaders(parameters::invoke));

        buildListener(helpers, a2aClientBuilder::listener);

        return a2aClientBuilder.build();
    }

    private static String resolveA2AServerUrl(AgentHelpers helpers, A2AClientAgent a2aClient) {
        String annotationUrl = a2aClient.a2aServerUrl();
        Optional<HelperMethod> supplierMethod = helpers.select(A2AServerUrlSupplier.class);

        if (!isNullOrBlank(annotationUrl) && supplierMethod.isPresent()) {
            throw new IllegalArgumentException(
                    "Provide either a2aServerUrl in the @A2AClientAgent annotation or an @A2AServerUrlSupplier method, not both.");
        }

        if (supplierMethod.isPresent()) {
            checkReturnType(supplierMethod.get().method(), String.class);
            return invokeSupplierWithResolvers(helpers.agentType(), supplierMethod.get(), String.class);
        }

        if (!isNullOrBlank(annotationUrl)) {
            return annotationUrl;
        }

        throw new IllegalArgumentException(
                "An A2A client agent requires either a2aServerUrl in the @A2AClientAgent annotation or a method annotated with @A2AServerUrlSupplier.");
    }

    private static AgentExecutor createMcpClientAgent(
            Class<?> agentServiceClass, Method mcpMethod, AgentConfigurator agentConfigurator) {
        return agentToExecutor(createMcpClient(agentServiceClass, mcpMethod, agentConfigurator));
    }

    private static <T> T createMcpClient(
            Class<T> agentServiceClass, Method mcpMethod, AgentConfigurator agentConfigurator) {
        AgentHelpers helpers = helpers(agentServiceClass, agentConfigurator);
        checkNoAgenticScopeStoreSupplier(helpers);
        var mcpAgent = mcpMethod.getAnnotation(McpClientAgent.class);

        HelperMethod mcpClientSupplierMethod = helpers.select(McpClientSupplier.class)
                .orElseThrow(
                        () -> new IllegalArgumentException(
                                "An MCP client agent requires a method annotated with @McpClientSupplier that returns the McpClient instance."));
        // A void or primitive return type is rejected here, like for every other helper method, while the declared
        // type is checked against McpClient, which this module cannot see, by the MCP service when the agent is built
        checkReturnType(mcpClientSupplierMethod.method(), Object.class);
        // The method is invoked when the MCP client is first needed, on the first invocation of the agent, because
        // creating the client normally connects to the MCP server, while its resolved parameters are resolved now,
        // like those of the other supplier methods
        ResolvedParameters mcpClientSupplier = ResolvedParameters.of(agentServiceClass, mcpClientSupplierMethod)
                .checkAllResolved()
                .resolvedNow();

        var mcpClientBuilder = McpService.get()
                .mcpBuilder(
                        () -> invokeMcpClientSupplier(mcpClientSupplier),
                        mcpClientSupplierMethod.method().getReturnType(),
                        agentServiceClass)
                .toolName(mcpAgent.toolName())
                .inputKeys(Stream.of(mcpMethod.getParameters())
                        .map(AgentInvoker::parameterName)
                        .toArray(String[]::new))
                .outputKey(AgentUtil.outputKey(mcpAgent.outputKey(), mcpAgent.typedOutputKey()))
                .async(mcpAgent.async());
        // Only for a class, as for an A2A client agent, so that a builder compiled before this method was added keeps
        // working for an interface, also when the integration sets a factory
        if (!agentServiceClass.isInterface()) {
            mcpClientBuilder.agentInstanceFactory(agentConfigurator.agentInstanceFactory());
        }
        if (mcpAgent.resolutionTimeoutSeconds() != -1) {
            mcpClientBuilder.resolutionTimeout(Duration.ofSeconds(mcpAgent.resolutionTimeoutSeconds()));
        }
        AgentCondition mcpActivationCondition = activationCondition(helpers);
        if (mcpActivationCondition != null) {
            mcpClientBuilder.activationCondition(
                    mcpActivationCondition.description(), mcpActivationCondition.predicate());
        }

        buildListener(helpers, mcpClientBuilder::listener);

        return mcpClientBuilder.build();
    }

    /**
     * Invokes the MCP client supplier, reporting a failure of the method itself, which normally means that the MCP
     * server is unreachable, as it is, without the reflection wrappers, so that it is the cause of the exception
     * reaching the caller and the error handler.
     */
    private static Object invokeMcpClientSupplier(ResolvedParameters mcpClientSupplier) {
        try {
            return mcpClientSupplier.invoke();
        } catch (RuntimeException e) {
            if (e.getCause() instanceof InvocationTargetException invocationFailure
                    && invocationFailure.getCause() instanceof RuntimeException failure) {
                throw failure;
            }
            throw e;
        }
    }

    private static Method nonAiAgentMethod(Class<?> agentServiceClass) {
        Method agenticMethod = null;
        for (Method method : agentServiceClass.getDeclaredMethods()) {
            if (method.isAnnotationPresent(Agent.class) && Modifier.isStatic(method.getModifiers())) {
                if (agenticMethod != null) {
                    throw new IllegalArgumentException(
                            "Multiple agent methods found in class: " + agentServiceClass.getName());
                }
                agenticMethod = method;
            }
        }
        return agenticMethod;
    }

    /**
     * Wraps a runnable into an agent action that can be executed within the context of an agent.
     *
     * @param runnable the runnable to be executed
     * @return an AgentAction that encapsulates the runnable
     */
    public static AgentAction agentAction(AgentAction.NonThrowingRunnable runnable) {
        return new AgentAction(runnable);
    }

    public static class AgentAction {
        private final NonThrowingRunnable runnable;

        @FunctionalInterface
        public interface NonThrowingRunnable {
            void run() throws Exception;
        }

        private AgentAction(NonThrowingRunnable runnable) {
            this.runnable = runnable;
        }

        @Agent
        public void run() {
            try {
                runnable.run();
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }
    }

    /**
     * Wraps a consumer of the AgenticScope into an agent action that can be executed within the context of an agent.
     *
     * @param consumer the consumer to be executed
     * @return an AgentAction that encapsulates the consumer
     */
    public static AgenticScopeAction agentAction(AgenticScopeAction.NonThrowingConsumer<AgenticScope> consumer) {
        return new AgenticScopeAction(consumer);
    }

    public static class AgenticScopeAction {
        private final NonThrowingConsumer<AgenticScope> consumer;

        @FunctionalInterface
        public interface NonThrowingConsumer<T> {
            void accept(T arg) throws Exception;
        }

        private AgenticScopeAction(NonThrowingConsumer<AgenticScope> consumer) {
            this.consumer = consumer;
        }

        @Agent
        public void accept(AgenticScope agenticScope) {
            try {
                consumer.accept(agenticScope);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }
    }

    /**
     * Creates a builder for a non-AI agent whose logic is a function of the {@link AgenticScope}. Unlike an
     * {@link #agentAction(AgenticScopeAction.NonThrowingConsumer) agentAction}, the resulting agent can be given a
     * name, a description, typed input keys and an output key, so that it can also be used as a subagent of a
     * supervisor or of any other planner that relies on this metadata.
     *
     * @param function the function computing the agent's result from the AgenticScope
     * @return a new NonAiAgentBuilder instance
     */
    public static <T> NonAiAgentBuilder<T> nonAiAgentBuilder(
            AgenticScopeFunction.NonThrowingFunction<AgenticScope, T> function) {
        return new NonAiAgentBuilder<>(function);
    }

    public static class NonAiAgentBuilder<T> {
        private final AgenticScopeFunction.NonThrowingFunction<AgenticScope, T> function;
        private String name;
        private String description = "";
        private List<AgentArgument> inputs = List.of();
        private String outputKey;
        private Type outputType = Object.class;
        private boolean async;
        private AgentListener listener;
        private AgentCondition activationCondition;

        private NonAiAgentBuilder(AgenticScopeFunction.NonThrowingFunction<AgenticScope, T> function) {
            this.function = function;
        }

        /**
         * Sets the agent name used for identification in multi-agent systems. If not set, the name of the
         * {@link AgenticScopeFunction#accept(AgenticScope)} method is used, as for an agentAction.
         */
        public NonAiAgentBuilder<T> name(String name) {
            this.name = name;
            return this;
        }

        /**
         * Sets a human-readable description of what this agent does, used by planners and orchestrators.
         */
        public NonAiAgentBuilder<T> description(String description) {
            this.description = description;
            return this;
        }

        /**
         * Declares the keys of the AgenticScope that this agent reads. Before invoking the function, each input is
         * read from the AgenticScope, converted to its declared type and written back, so that the function can
         * read it with the expected type. If an input without default value is missing the invocation fails with a
         * {@link dev.langchain4j.agentic.agent.MissingArgumentException}.
         */
        public NonAiAgentBuilder<T> inputs(AgentArgument... inputs) {
            this.inputs = List.of(inputs);
            return this;
        }

        public NonAiAgentBuilder<T> inputKey(Class<?> type, String name) {
            return inputs(new AgentArgument(type, name));
        }

        public NonAiAgentBuilder<T> inputKeys(Class<?> type1, String name1, Class<?> type2, String name2) {
            return inputs(new AgentArgument(type1, name1), new AgentArgument(type2, name2));
        }

        public NonAiAgentBuilder<T> inputKeys(
                Class<?> type1, String name1, Class<?> type2, String name2, Class<?> type3, String name3) {
            return inputs(
                    new AgentArgument(type1, name1), new AgentArgument(type2, name2), new AgentArgument(type3, name3));
        }

        public NonAiAgentBuilder<T> inputKeys(
                Class<?> type1,
                String name1,
                Class<?> type2,
                String name2,
                Class<?> type3,
                String name3,
                Class<?> type4,
                String name4) {
            return inputs(
                    new AgentArgument(type1, name1),
                    new AgentArgument(type2, name2),
                    new AgentArgument(type3, name3),
                    new AgentArgument(type4, name4));
        }

        /**
         * Sets the key under which this agent's result is stored in the {@link AgenticScope}.
         */
        public NonAiAgentBuilder<T> outputKey(String outputKey) {
            this.outputKey = outputKey;
            return this;
        }

        /**
         * Sets the output key using a {@link TypedKey} class for type-safe scope access.
         */
        public NonAiAgentBuilder<T> outputKey(Class<? extends TypedKey<?>> outputKey) {
            return outputKey(keyName(outputKey));
        }

        /**
         * Sets the type of the result produced by this agent. Since the generic type of the function is erased at
         * runtime, it defaults to {@link Object}.
         */
        public NonAiAgentBuilder<T> outputType(Type outputType) {
            this.outputType = outputType;
            return this;
        }

        /**
         * Controls whether this agent executes asynchronously within an agentic system.
         * The result is awaited only where it is read: by another agent taking it as an argument, or by the output
         * function or output key of the agentic system.
         * <p>
         * When nothing reads the result, the call to the agentic system returns while the agent is still running, and
         * the result or the failure of the agent is then reported only to its {@link AgentListener}. The next call on
         * the same memory id waits for these agents to complete before it starts.
         *
         * @param async {@code true} to run asynchronously
         * @return this builder
         */
        public NonAiAgentBuilder<T> async(boolean async) {
            this.async = async;
            return this;
        }

        /**
         * Adds a listener notified of this agent's invocations.
         */
        public NonAiAgentBuilder<T> listener(AgentListener listener) {
            this.listener = ComposedAgentListener.compose(this.listener, listener);
            return this;
        }

        /**
         * Sets the condition under which this agent runs when it is invoked as a subagent of an agentic system.
         * When the condition is false the agent is skipped, without writing anything to the {@link AgenticScope}.
         * It can be evaluated more than once, so it must be free of side effects.
         */
        public NonAiAgentBuilder<T> activationCondition(Predicate<AgenticScope> activationCondition) {
            return activationCondition("<unknown>", activationCondition);
        }

        /**
         * Sets the condition, with its description, under which this agent runs when it is invoked as a subagent of
         * an agentic system. When the condition is false the agent is skipped, without writing anything to the
         * {@link AgenticScope}. It can be evaluated more than once, so it must be free of side effects.
         */
        public NonAiAgentBuilder<T> activationCondition(
                String description, Predicate<AgenticScope> activationCondition) {
            this.activationCondition = new AgentCondition(description, activationCondition);
            return this;
        }

        public AgenticScopeFunction<T> build() {
            return new AgenticScopeFunction<>(
                    function, name, description, inputs, outputKey, outputType, async, listener, activationCondition);
        }
    }

    public static class AgenticScopeFunction<T> {
        private final NonThrowingFunction<AgenticScope, T> function;
        private final String name;
        private final String description;
        private final List<AgentArgument> inputs;
        private final String outputKey;
        private final Type outputType;
        private final boolean async;
        private final AgentListener listener;
        private final AgentCondition activationCondition;

        @FunctionalInterface
        public interface NonThrowingFunction<A, B> {
            B apply(A arg) throws Exception;
        }

        private AgenticScopeFunction(NonThrowingFunction<AgenticScope, T> function) {
            this(function, null, "", List.of(), null, Object.class, false, null, null);
        }

        private AgenticScopeFunction(
                NonThrowingFunction<AgenticScope, T> function,
                String name,
                String description,
                List<AgentArgument> inputs,
                String outputKey,
                Type outputType,
                boolean async,
                AgentListener listener,
                AgentCondition activationCondition) {
            this.function = function;
            this.name = name;
            this.description = description;
            this.inputs = inputs;
            this.outputKey = outputKey;
            this.outputType = outputType;
            this.async = async;
            this.listener = listener;
            this.activationCondition = activationCondition;
        }

        @Agent
        public T accept(AgenticScope agenticScope) {
            try {
                return function.apply(agenticScope);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }

        public String name() {
            return name;
        }

        public String description() {
            return description;
        }

        public List<AgentArgument> inputs() {
            return inputs;
        }

        public String outputKey() {
            return outputKey;
        }

        public Type outputType() {
            return outputType;
        }

        public boolean async() {
            return async;
        }

        public AgentListener listener() {
            return listener;
        }

        public AgentCondition activationCondition() {
            return activationCondition;
        }
    }
}
