package dev.langchain4j.agentic.internal;

import static dev.langchain4j.agentic.internal.AgentUtil.agentsToExecutors;
import static dev.langchain4j.agentic.internal.AgentUtil.buildAgent;
import static dev.langchain4j.agentic.internal.AgentUtil.keyName;
import static dev.langchain4j.agentic.observability.ComposedAgentListener.listenerOfType;
import static dev.langchain4j.internal.Utils.isNullOrBlank;

import dev.langchain4j.agentic.Agent;
import dev.langchain4j.agentic.AgenticServices;
import dev.langchain4j.agentic.agent.ErrorContext;
import dev.langchain4j.agentic.agent.ErrorRecoveryResult;
import dev.langchain4j.agentic.declarative.TypedKey;
import dev.langchain4j.agentic.observability.AgentListener;
import dev.langchain4j.agentic.observability.AgentMonitor;
import dev.langchain4j.agentic.observability.ComposedAgentListener;
import dev.langchain4j.agentic.observability.MonitoredAgent;
import dev.langchain4j.agentic.planner.AgentCondition;
import dev.langchain4j.agentic.planner.AgentInstance;
import dev.langchain4j.agentic.planner.Planner;
import dev.langchain4j.agentic.scope.AgenticScope;
import dev.langchain4j.agentic.scope.AgenticScopeStore;
import dev.langchain4j.agentic.workflow.WorkflowAgentsBuilder;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;

public abstract class AbstractServiceBuilder<T, S> {

    private static final Consumer<AgenticScope> DEFAULT_INIT_FUNCTION = agenticScope -> {};

    protected final Class<T> agentServiceClass;
    protected final Method agenticMethod;

    protected Consumer<AgenticScope> beforeCall = DEFAULT_INIT_FUNCTION;

    protected String name;
    private boolean nameGiven;
    protected String description;
    protected String outputKey;
    protected Function<AgenticScope, Object> output;

    protected AgentListener agentListener;

    protected final List<AgentExecutor> subagents = new ArrayList<>();

    protected Function<ErrorContext, ErrorRecoveryResult> errorHandler;

    protected boolean compensateOnError = false;

    protected AgentCondition activationCondition;

    protected Function<InternalAgent, Object> agentInstanceFactory;

    protected Supplier<Object> defaultMemoryIdSupplier;

    protected Executor executor;

    protected @Nullable AgenticScopeStore agenticScopeStore;

    protected List<Object> helperObjects = List.of();

    private boolean helperObjectsApplied;

    protected AbstractServiceBuilder(Class<T> agentServiceClass, Method agenticMethod) {
        this.agentServiceClass = agentServiceClass;
        this.agenticMethod = agenticMethod;
        initService(agenticMethod);
    }

    private void initService(Method agenticMethod) {
        if (agenticMethod == null) {
            this.name = this.serviceType();
            return;
        }
        Agent agent = agenticMethod.getAnnotation(Agent.class);
        if (agent == null) {
            return;
        }

        if (!isNullOrBlank(agent.name())) {
            this.name = agent.name();
        } else {
            this.name = agenticMethod.getName();
        }
        if (!isNullOrBlank(agent.description())) {
            this.description = agent.description();
        } else if (!isNullOrBlank(agent.value())) {
            this.description = agent.value();
        }
        this.outputKey = AgentUtil.outputKey(agent.outputKey(), agent.typedOutputKey());
    }

    Type agentReturnType() {
        return agenticMethod == null ? Object.class : agenticMethod.getGenericReturnType();
    }

    public S beforeCall(Consumer<AgenticScope> beforeCall) {
        this.beforeCall = beforeCall;
        return (S) this;
    }

    public S name(String name) {
        this.name = name;
        this.nameGiven = true;
        return (S) this;
    }

    /**
     * @return whether the name of this service was set with {@link #name(String)}, and not taken from its kind or
     *         from its agent method
     */
    boolean nameGiven() {
        return nameGiven;
    }

    public S description(String description) {
        this.description = description;
        return (S) this;
    }

    public S outputKey(String outputKey) {
        this.outputKey = outputKey;
        return (S) this;
    }

    public S outputKey(Class<? extends TypedKey<?>> outputKey) {
        return outputKey(keyName(outputKey));
    }

    public S output(Function<AgenticScope, Object> output) {
        this.output = output;
        return (S) this;
    }

    public S subAgents(Object... agents) {
        return subAgents(List.of(agents));
    }

    public S subAgents(Collection<?> agents) {
        addSubagents(agentsToExecutors(agents));
        return (S) this;
    }

    public S errorHandler(Function<ErrorContext, ErrorRecoveryResult> errorHandler) {
        this.errorHandler = errorHandler;
        return (S) this;
    }

    public S compensateOnError(boolean compensateOnError) {
        this.compensateOnError = compensateOnError;
        return (S) this;
    }

    public S activationCondition(Predicate<AgenticScope> activationCondition) {
        return activationCondition("<unknown>", activationCondition);
    }

    public S activationCondition(String description, Predicate<AgenticScope> activationCondition) {
        this.activationCondition = new AgentCondition(description, activationCondition);
        return (S) this;
    }

    public S listener(AgentListener agentListener) {
        this.agentListener = ComposedAgentListener.compose(this.agentListener, agentListener);
        return (S) this;
    }

    public S agentInstanceFactory(Function<InternalAgent, Object> factory) {
        this.agentInstanceFactory = factory;
        return (S) this;
    }

    public S defaultMemoryIdSupplier(Supplier<Object> supplier) {
        this.defaultMemoryIdSupplier = supplier;
        return (S) this;
    }

    public S executor(Executor executor) {
        this.executor = executor;
        return (S) this;
    }

    public S agenticScopeStore(@Nullable AgenticScopeStore agenticScopeStore) {
        this.agenticScopeStore = agenticScopeStore;
        return (S) this;
    }

    /**
     * Applies the helper objects of the agent to this builder: the objects whose instance methods, annotated with
     * the declarative annotations, configure the agent next to the static methods of its type, applied by the
     * constructor. Used by the declarative API with the helper objects returned by the {@code helperObjectsResolver}
     * of an {@link AgenticServices.AgentConfigurator}, also on the builders that a
     * {@link WorkflowAgentsBuilder} creates without knowing them.
     * <p>
     * It can be called only once: the helpers it applies cannot be removed afterwards. The builder keeps a copy of
     * the given list, so changing the list afterwards has no effect.
     *
     * @throws IllegalStateException if the helper objects have already been applied to this builder
     * @throws UnsupportedOperationException if this builder does not support helper objects, see
     *         {@link #applyHelperObjects(List)}
     */
    public S helperObjects(List<Object> helperObjects) {
        if (helperObjectsApplied) {
            throw new IllegalStateException(
                    "The helper objects of the agent " + agentServiceClass.getName() + " have already been applied");
        }
        helperObjectsApplied = true;
        this.helperObjects = Collections.unmodifiableList(new ArrayList<>(helperObjects));
        applyHelperObjects(this.helperObjects);
        return (S) this;
    }

    /**
     * Applies the instance helper methods of the given helper objects to this builder, whose static helpers have
     * been applied by its constructor, with {@link AgentHelpers#instanceOnly(Class, List)}. The builders of this
     * module all do it: the one of an integration that extends this class directly, instead of one of them, has to
     * override this method, or it rejects the helper objects instead of ignoring them silently.
     */
    protected void applyHelperObjects(List<Object> helperObjects) {
        throw new UnsupportedOperationException("The builder " + getClass().getName()
                + " cannot apply the helper objects of the agent " + agentServiceClass.getName()
                + ": it has to override applyHelperObjects.");
    }

    private void addSubagents(List<AgentExecutor> agents) {
        this.subagents.addAll(agents);
    }

    public T build(Supplier<Planner> plannerSupplier) {
        AgentMonitor monitor = listenerOfType(agentListener, AgentMonitor.class);
        if (MonitoredAgent.class.isAssignableFrom(agentServiceClass) && monitor == null) {
            monitor = new AgentMonitor();
            listener(monitor);
        }
        AgentInstance agent = (AgentInstance) build(new PlannerBasedInvocationHandler(this, plannerSupplier));
        if (monitor != null) {
            monitor.setRootAgent(agent);
        }
        return (T) agent;
    }

    public T build(InvocationHandler invocationHandler) {
        // the helper objects are all known only now: a non-static helper of the type needs one to be invoked on
        AgentHelpers.checkNonStaticHelpers(agentServiceClass, helperObjects);
        if (agentInstanceFactory != null) {
            return (T) agentInstanceFactory.apply((InternalAgent) invocationHandler);
        }
        return buildAgent(agentServiceClass, invocationHandler);
    }

    public abstract String serviceType();
}
