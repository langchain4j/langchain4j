package dev.langchain4j.agentic.micrometer;

import static dev.langchain4j.internal.Utils.isNullOrBlank;
import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;
import static dev.langchain4j.spi.ServiceHelper.loadFactories;

import dev.langchain4j.Experimental;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.agentic.agent.AgentInvocationException;
import dev.langchain4j.agentic.observability.AfterAgentToolExecution;
import dev.langchain4j.agentic.observability.AgentAiServiceEvent;
import dev.langchain4j.agentic.observability.AgentInvocationError;
import dev.langchain4j.agentic.observability.AgentInvocationSuspended;
import dev.langchain4j.agentic.observability.AgentListener;
import dev.langchain4j.agentic.observability.AgentRequest;
import dev.langchain4j.agentic.observability.AgentResponse;
import dev.langchain4j.agentic.observability.BeforeAgentToolExecution;
import dev.langchain4j.agentic.observability.PlannerModelResponse;
import dev.langchain4j.agentic.planner.AgentInstance;
import dev.langchain4j.agentic.planner.AgenticSystemTopology;
import dev.langchain4j.agentic.scope.AgenticScope;
import dev.langchain4j.agentic.scope.ResultWithAgenticScope;
import dev.langchain4j.micrometer.metrics.conventions.OTelGenAiAttributes;
import dev.langchain4j.micrometer.metrics.conventions.OTelGenAiMetricName;
import dev.langchain4j.micrometer.metrics.conventions.OTelGenAiOperationName;
import dev.langchain4j.micrometer.metrics.conventions.OTelGenAiTokenType;
import dev.langchain4j.model.output.TokenUsage;
import dev.langchain4j.observability.api.event.AiServiceCancelledEvent;
import dev.langchain4j.observability.api.event.AiServiceCompletedEvent;
import dev.langchain4j.observability.api.event.AiServiceErrorEvent;
import dev.langchain4j.observability.api.event.AiServiceEvent;
import dev.langchain4j.observability.api.event.AiServiceRequestIssuedEvent;
import dev.langchain4j.observability.api.event.AiServiceResponseReceivedEvent;
import dev.langchain4j.observability.api.event.AiServiceStartedEvent;
import dev.langchain4j.observability.api.event.ToolExecutedEvent;
import dev.langchain4j.service.TokenStream;
import dev.langchain4j.service.tool.ToolExecution;
import dev.langchain4j.spi.services.CompletableFutureAdapter;
import dev.langchain4j.spi.services.PublisherAdapter;
import dev.langchain4j.spi.services.TokenStreamAdapter;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.LongTaskTimer;
import io.micrometer.core.instrument.Meter.MeterProvider;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tag;
import io.micrometer.core.instrument.Tags;
import io.micrometer.core.instrument.Timer;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.lang.reflect.UndeclaredThrowableException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiPredicate;
import java.util.function.Function;

/**
 * An {@link AgentListener} that uses a Micrometer {@link MeterRegistry} to collect metrics about the agents of an
 * agentic system following the OpenTelemetry Semantic Conventions for Generative AI.
 * <p>
 * Registered on the root of an agentic system, it is inherited by all its subagents and records:
 * <ul>
 *     <li>{@code gen_ai.invoke_agent.duration}: the duration of each invocation of an agent, tagged with
 *     {@code gen_ai.agent.name} and with {@code gen_ai.operation.name} set to {@code invoke_agent}, or to
 *     {@code invoke_workflow} for an agent coordinating subagents, like a sequence or a supervisor. For an LLM-based
 *     agent it is the duration of the invocation of its AI Service, so for a streaming agent it ends when the stream
 *     completes, not when the stream is returned. It is not recorded when it cannot be measured here: for a remote
 *     A2A agent, whose duration includes the transport, and for a workflow returning a stream or a future, which ends
 *     after it;</li>
 *     <li>{@code gen_ai.invoke_agent.inference_calls} and {@code gen_ai.invoke_agent.tool_calls}: the number of model
 *     calls, failed ones included, and of tool calls made by each invocation of an LLM-based agent, without the ones
 *     of other agents it calls. The tool calls are recorded only for an invocation that was offered tools;</li>
 *     <li>{@code gen_ai.execute_tool.duration}: the duration of each tool execution, tagged with
 *     {@code gen_ai.tool.name} and {@code gen_ai.agent.name};</li>
 *     <li>{@code langchain4j.agent.token.usage}: the input and the output tokens of the model calls made by each
 *     invocation of an agent itself, without the ones of other agents it calls, tagged with {@code gen_ai.token.type}:
 *     the calls of the AI Service of an LLM-based agent, the call of a decision agent to its decision model, and the
 *     calls that the planner of a supervisor or of another pattern makes to decide what to do, as reported to
 *     {@link #onPlannerModelResponse}. Not part of the conventions, which have no token metric per agent;</li>
 *     <li>{@code langchain4j.agent.invocations}: the number of invocations of each agent by each agent coordinating
 *     it, tagged with {@code gen_ai.agent.name} and {@code langchain4j.agent.parent.name}, to show for instance which
 *     subagents a supervisor calls. Not part of the conventions;</li>
 *     <li>{@code langchain4j.agent.invocations.active}: a {@link LongTaskTimer} of the invocations in progress, tagged
 *     like their durations without the outcome, giving how many are running and for how long, to spot an agent that
 *     never ends. Not part of the conventions.</li>
 * </ul>
 * Durations and invocations carry an {@code outcome} tag set to {@code SUCCESS}, {@code ERROR}, {@code CANCELLED}
 * or {@code SUSPENDED}; durations also carry an {@code error.type} tag set to {@code none}, to the class name of the
 * exception that caused the failure, or to {@code _OTHER} for a failed tool execution whose exception is not known.
 * A tool the model asks for that was not offered to it is tagged {@code gen_ai.tool.name=_OTHER}, as the model can
 * invent any name.
 * Every meter carries the same set of tags, as some registries (e.g., Prometheus) require that; tags of your own can
 * be added to all of them with {@link Builder#tags(Function)}.
 * <p>
 * Agents are tagged with the name they are defined with: the items of a parallel mapper are all reported under the
 * name of its subagent, so the number of series does not grow with the number of items. When a human in the loop
 * suspends the agentic system, the agents waiting for it are recorded as {@code SUSPENDED}, and resuming the system
 * starts new invocations, so the time the human takes is never part of a duration. An asynchronous agent whose
 * output is not read runs detached from the root call: it is recorded when it completes, also after the root call
 * returned, and the duration of the workflow does not include it. An LLM-based agent returning a reactive stream is
 * recorded once per subscription, and a {@code TokenStream} that is never started stays active. A workflow returning a
 * stream or a future returns before its outcome is known, so neither its duration nor its success is recorded.
 * <p>
 * Histogram publishing and bucket boundaries are not configured by this listener.
 * Users can enable histograms and set bucket boundaries through their {@link MeterRegistry} configuration.
 */
@Experimental
public class MicrometerMetricsAgentListener implements AgentListener {

    private static final String AGENT_TOKEN_USAGE = "langchain4j.agent.token.usage";
    private static final String AGENT_INVOCATIONS = "langchain4j.agent.invocations";
    private static final String ACTIVE_AGENT_INVOCATIONS = "langchain4j.agent.invocations.active";
    private static final String PARENT_AGENT_NAME = "langchain4j.agent.parent.name";

    private static final String OUTCOME = "outcome";
    private static final String FUNCTION_TOOL = "function";
    private static final String OTHER_TOOL = "_OTHER";

    private static final Tags INPUT_TOKENS =
            Tags.of(OTelGenAiAttributes.TOKEN_TYPE.value(), OTelGenAiTokenType.INPUT.value());
    private static final Tags OUTPUT_TOKENS =
            Tags.of(OTelGenAiAttributes.TOKEN_TYPE.value(), OTelGenAiTokenType.OUTPUT.value());

    private static final Collection<PublisherAdapter> PUBLISHER_ADAPTERS = loadFactories(PublisherAdapter.class);
    private static final Collection<CompletableFutureAdapter> FUTURE_ADAPTERS =
            loadFactories(CompletableFutureAdapter.class);
    private static final Collection<TokenStreamAdapter> TOKEN_STREAM_ADAPTERS = loadFactories(TokenStreamAdapter.class);

    private static final List<BiPredicate<ToolExecutionRequest, ToolExecutionRequest>> SAME_TOOL_EXECUTION = List.of(
            Objects::equals,
            (started, ended) -> !isNullOrBlank(started.id()) && started.id().equals(ended.id()));

    private final Function<AgenticScope, Iterable<Tag>> tags;

    private final MeterProvider<Timer> invocationDuration;
    private final MeterProvider<DistributionSummary> inferenceCalls;
    private final MeterProvider<DistributionSummary> toolCalls;
    private final MeterProvider<Timer> toolDuration;
    private final MeterProvider<DistributionSummary> tokenUsage;
    private final MeterProvider<Counter> invocations;
    private final MeterProvider<LongTaskTimer> activeInvocations;

    private final Map<UUID, Invocation> pendingInvocations = new ConcurrentHashMap<>();
    private final Map<UUID, AiServiceInvocation> aiServiceInvocations = new ConcurrentHashMap<>();

    /**
     * Creates a new {@link MicrometerMetricsAgentListener}.
     *
     * @param meterRegistry the {@link MeterRegistry} to register metrics with
     */
    public MicrometerMetricsAgentListener(MeterRegistry meterRegistry) {
        this(builder().meterRegistry(meterRegistry));
    }

    private MicrometerMetricsAgentListener(Builder builder) {
        MeterRegistry meterRegistry = ensureNotNull(builder.meterRegistry, "meterRegistry");
        this.tags = builder.tags;
        invocationDuration = Timer.builder(OTelGenAiMetricName.INVOKE_AGENT_DURATION.value())
                .description("Measures the duration of agent and workflow invocations")
                .withRegistry(meterRegistry);
        inferenceCalls = DistributionSummary.builder(OTelGenAiMetricName.INVOKE_AGENT_INFERENCE_CALLS.value())
                .description("Measures the number of model calls of agent invocations")
                .baseUnit("{inference_call}")
                .withRegistry(meterRegistry);
        toolCalls = DistributionSummary.builder(OTelGenAiMetricName.INVOKE_AGENT_TOOL_CALLS.value())
                .description("Measures the number of tool calls of agent invocations")
                .baseUnit("{tool_call}")
                .withRegistry(meterRegistry);
        toolDuration = Timer.builder(OTelGenAiMetricName.EXECUTE_TOOL_DURATION.value())
                .description("Measures the duration of tool executions")
                .withRegistry(meterRegistry);
        tokenUsage = DistributionSummary.builder(AGENT_TOKEN_USAGE)
                .description("Measures the token usage of agent invocations")
                .baseUnit("tokens")
                .withRegistry(meterRegistry);
        invocations = Counter.builder(AGENT_INVOCATIONS)
                .description("Counts the invocations of agents by the agents coordinating them")
                .withRegistry(meterRegistry);
        activeInvocations = LongTaskTimer.builder(ACTIVE_AGENT_INVOCATIONS)
                .description("Measures the agent and workflow invocations in progress")
                .withRegistry(meterRegistry);
    }

    /**
     * Opens an invocation until its end callback or until its AI Service takes it over; one whose tags could not be
     * computed is opened too, without them, so that its AI Service is not recorded either.
     */
    @Override
    public void beforeAgentInvocation(AgentRequest agentRequest) {
        if (agentRequest.invocationId() == null) {
            return;
        }
        AgentInstance agent = agentRequest.agent();
        Invocation invocation = new Invocation(agent, null, null, null);
        try {
            Tags customTags = customTags(agentRequest.agenticScope());
            Tags agentTags = agentTags(agent, customTags);
            invocation = new Invocation(agent, customTags, agentTags, startActive(agentTags));
        } finally {
            pendingInvocations.put(agentRequest.invocationId(), invocation);
        }
    }

    @Override
    public void afterAgentInvocation(AgentResponse agentResponse) {
        Invocation invocation = endInvocation(agentResponse.invocationId());
        if (invocation == null) {
            return;
        }
        if (agentResponse.decisionResponse() != null) {
            invocation.addTokens(agentResponse.decisionResponse().tokenUsage());
        }
        if (completesLater(agentResponse)) {
            invocation.endActive();
            invocation.recordTokens();
        } else {
            recordInvocation(invocation, Outcome.SUCCESS);
        }
    }

    /**
     * Records a failed invocation. An agent that failed before being invoked, like one whose activation condition
     * throws or an MCP agent whose tool cannot be resolved, has no invocation id: its failure is counted under the
     * agent invoking it, without a duration, as it never started.
     */
    @Override
    public void onAgentInvocationError(AgentInvocationError agentInvocationError) {
        if (agentInvocationError.invocationId() == null) {
            countInvocation(
                    agentInvocationError.agent(),
                    customTags(agentInvocationError.agenticScope()),
                    Outcome.UNKNOWN_ERROR);
            return;
        }
        Invocation invocation = endInvocation(agentInvocationError.invocationId());
        if (invocation != null) {
            recordInvocation(invocation, Outcome.error(agentInvocationError.error()));
        }
    }

    @Override
    public void onAgentInvocationSuspended(AgentInvocationSuspended agentInvocationSuspended) {
        Invocation invocation = endInvocation(agentInvocationSuspended.invocationId());
        if (invocation != null) {
            recordInvocation(invocation, Outcome.SUSPENDED);
        }
    }

    /**
     * Adds the tokens of a model call made by the planner of a pattern, like a supervisor, to the invocation of that
     * pattern. These notifications are sent for the responses the planner receives, not for every call it makes, so
     * they are not counted as inference calls, which include the failed ones.
     */
    @Override
    public void onPlannerModelResponse(PlannerModelResponse plannerModelResponse) {
        if (plannerModelResponse.invocationId() == null) {
            return;
        }
        Invocation invocation = pendingInvocations.get(plannerModelResponse.invocationId());
        if (invocation != null) {
            invocation.addTokens(plannerModelResponse.tokenUsage());
        }
    }

    @Override
    public void beforeAgentToolExecution(BeforeAgentToolExecution beforeAgentToolExecution) {
        AiServiceInvocation invocation = aiServiceInvocations.get(
                beforeAgentToolExecution.toolExecution().invocationContext().invocationId());
        if (invocation != null) {
            invocation.toolStarted(beforeAgentToolExecution.toolExecution().request(), System.nanoTime());
        }
    }

    /**
     * Records a tool execution with the tags of the invocation of the AI Service executing it, which always starts
     * before its tools.
     */
    @Override
    public void afterAgentToolExecution(AfterAgentToolExecution afterAgentToolExecution) {
        ToolExecution toolExecution = afterAgentToolExecution.toolExecution();
        AiServiceInvocation invocation =
                aiServiceInvocations.get(toolExecution.invocationContext().invocationId());
        if (invocation == null) {
            return;
        }
        invocation.toolEnded(toolExecution.request());
        invocation
                .toolTimer(toolExecution.request(), toolExecution.hasFailed() ? Outcome.UNKNOWN_ERROR : Outcome.SUCCESS)
                .record(toolExecution.duration());
    }

    @Override
    public void onAgentAiServiceEvent(AgentAiServiceEvent agentAiServiceEvent) {
        AiServiceEvent event = agentAiServiceEvent.aiServiceEvent();
        UUID aiServiceInvocationId = event.invocationContext().invocationId();
        if (event instanceof AiServiceStartedEvent) {
            AiServiceInvocation started = startAiServiceInvocation(agentAiServiceEvent);
            if (started != null) {
                aiServiceInvocations.put(aiServiceInvocationId, started);
            }
            return;
        }
        AiServiceInvocation invocation = aiServiceInvocations.get(aiServiceInvocationId);
        if (invocation == null) {
            if (event instanceof AiServiceErrorEvent error) {
                recordFailureBeforeAiServiceStart(agentAiServiceEvent.agentInvocationId(), error);
            }
            return;
        }
        if (event instanceof AiServiceRequestIssuedEvent requestIssued) {
            invocation.inferenceCalls.incrementAndGet();
            invocation.offerTools(requestIssued.request().toolSpecifications());
        } else if (event instanceof AiServiceResponseReceivedEvent responseReceived) {
            invocation.addTokens(responseReceived.response().tokenUsage());
        } else if (event instanceof ToolExecutedEvent) {
            invocation.toolCalls.incrementAndGet();
        } else if (event instanceof AiServiceCompletedEvent) {
            recordAiServiceInvocation(aiServiceInvocationId, Outcome.SUCCESS);
        } else if (event instanceof AiServiceErrorEvent error) {
            recordAiServiceInvocation(aiServiceInvocationId, Outcome.error(error.error()));
        } else if (event instanceof AiServiceCancelledEvent) {
            recordAiServiceInvocation(aiServiceInvocationId, Outcome.CANCELLED);
        }
    }

    @Override
    public boolean inheritedBySubagents() {
        return true;
    }

    /**
     * Starts timing an agent by its AI Service, taking over the tags and the active invocation of the invocation that
     * the AI Service runs for, which is then no longer recorded by its invocation callbacks. An AI Service that runs
     * for no pending invocation of its agent, like the one of an agent called by a tool or by the code of another
     * agent, or of a subscription to a reactive stream, is timed on its own; one whose invocation is not recorded, as
     * its tags could not be computed, is not timed.
     */
    private AiServiceInvocation startAiServiceInvocation(AgentAiServiceEvent agentAiServiceEvent) {
        AgentInstance agent = agentAiServiceEvent.agent();
        Invocation pending = takeOverPendingInvocation(agentAiServiceEvent.agentInvocationId());
        if (pending == null) {
            Tags customTags = customTags(agentAiServiceEvent.agenticScope());
            Tags agentTags = agentTags(agent, customTags);
            return new AiServiceInvocation(agent, customTags, agentTags, startActive(agentTags));
        }
        return pending.customTags == null
                ? null
                : new AiServiceInvocation(agent, pending.customTags, pending.agentTags, pending.takeActive());
    }

    /**
     * Removes the pending invocation that an AI Service runs for, which can only be the invocation of an AI agent.
     */
    private Invocation takeOverPendingInvocation(UUID agentInvocationId) {
        Invocation pending = agentInvocationId == null ? null : pendingInvocations.get(agentInvocationId);
        return pending != null
                        && pending.agent.topology() == AgenticSystemTopology.AI_AGENT
                        && pendingInvocations.remove(agentInvocationId, pending)
                ? pending
                : null;
    }

    /**
     * Records the failure of an AI Service that failed before starting, like when the chat memory of its agent cannot
     * be created: an agent returning a stream or a future then returns one that already failed instead of throwing, so
     * its invocation callbacks do not report the failure.
     */
    private void recordFailureBeforeAiServiceStart(UUID agentInvocationId, AiServiceErrorEvent error) {
        Invocation invocation = takeOverPendingInvocation(agentInvocationId);
        if (invocation != null && invocation.customTags != null) {
            recordInvocation(invocation, Outcome.error(error.error()));
        }
    }

    /**
     * Removes a pending invocation, returning {@code null} when there is nothing to record for it: its AI Service took
     * it over, or its tags could not be computed.
     */
    private Invocation endInvocation(UUID invocationId) {
        Invocation invocation = invocationId == null ? null : pendingInvocations.remove(invocationId);
        return invocation == null || invocation.customTags == null ? null : invocation;
    }

    /**
     * Returns whether an agent returned a stream or a future, whose outcome is only known after the invocation of the
     * agent: an LLM-based agent is timed by its AI Service, which starts once per subscription to a reactive stream.
     */
    private static boolean completesLater(AgentResponse agentResponse) {
        Object output = agentResponse.output() instanceof ResultWithAgenticScope<?> scoped
                ? scoped.result()
                : agentResponse.output();
        if (output == null) {
            return false;
        }
        if (output instanceof TokenStream || output instanceof Flow.Publisher || output instanceof CompletionStage) {
            return true;
        }
        Type outputType = agentResponse.agent().outputType();
        Type type = outputType instanceof ParameterizedType parameterized
                        && parameterized.getRawType() == ResultWithAgenticScope.class
                ? parameterized.getActualTypeArguments()[0]
                : outputType;
        if (type != null) {
            for (PublisherAdapter adapter : PUBLISHER_ADAPTERS) {
                if (adapter.canAdapt(type)) {
                    return true;
                }
            }
            for (CompletableFutureAdapter adapter : FUTURE_ADAPTERS) {
                if (adapter.canAdapt(type)) {
                    return true;
                }
            }
            for (TokenStreamAdapter adapter : TOKEN_STREAM_ADAPTERS) {
                if (adapter.canAdaptTokenStreamTo(type)) {
                    return true;
                }
            }
        }
        return false;
    }

    private Tags customTags(AgenticScope agenticScope) {
        return tags == null ? Tags.empty() : Tags.of(ensureNotNull(tags.apply(agenticScope), "tags"));
    }

    private LongTaskTimer.Sample startActive(Tags agentTags) {
        return activeInvocations.withTags(agentTags).start();
    }

    private static Tags agentTags(AgentInstance agent, Tags customTags) {
        OTelGenAiOperationName operation =
                agent.leaf() ? OTelGenAiOperationName.INVOKE_AGENT : OTelGenAiOperationName.INVOKE_WORKFLOW;
        return customTags.and(
                OTelGenAiAttributes.OPERATION_NAME.value(),
                operation.value(),
                OTelGenAiAttributes.AGENT_NAME.value(),
                definitionName(agent));
    }

    private void recordAiServiceInvocation(UUID aiServiceInvocationId, Outcome outcome) {
        AiServiceInvocation invocation = aiServiceInvocations.remove(aiServiceInvocationId);
        if (invocation == null) {
            return;
        }
        long endNanos = System.nanoTime();
        invocation.endActive();
        invocation.recordDuration(outcome, endNanos);
        inferenceCalls.withTags(invocation.agentTags).record(invocation.inferenceCalls.get());
        if (invocation.toolsOffered || invocation.toolCalls.get() > 0) {
            toolCalls.withTags(invocation.agentTags).record(invocation.toolCalls.get());
        }
        invocation.recordTokens();
        invocation.recordOpenTools(outcome, endNanos);
        countInvocation(invocation.agent, invocation.customTags, outcome);
    }

    /**
     * Records an invocation ended by its callbacks. An {@link AgenticSystemTopology#AI_AGENT AI agent} gets here when
     * no AI Service ran for it, like a remote A2A agent, whose duration includes the transport and so is not the
     * in-process one that the conventions define.
     */
    private void recordInvocation(Invocation invocation, Outcome outcome) {
        invocation.endActive();
        if (invocation.agent.topology() != AgenticSystemTopology.AI_AGENT) {
            invocation.recordDuration(outcome, System.nanoTime());
        }
        invocation.recordTokens();
        countInvocation(invocation.agent, invocation.customTags, outcome);
    }

    private void countInvocation(AgentInstance agent, Tags customTags, Outcome outcome) {
        AgentInstance parent = agent.parent();
        if (parent == null) {
            return;
        }
        invocations
                .withTags(customTags.and(
                        OTelGenAiAttributes.AGENT_NAME.value(),
                        definitionName(agent),
                        PARENT_AGENT_NAME,
                        definitionName(parent),
                        OUTCOME,
                        outcome.name()))
                .increment();
    }

    int pendingInvocations() {
        return pendingInvocations.size() + aiServiceInvocations.size();
    }

    /**
     * Returns the name an agent is defined with: the item of a parallel mapper is reported under the name of the agent
     * it maps.
     */
    private static String definitionName(AgentInstance agent) {
        return agent.mappedAgent() == null ? agent.name() : agent.mappedAgent().name();
    }

    private record OpenTool(ToolExecutionRequest request, long startNanos) {}

    /**
     * How an invocation or a tool execution ended, with the tags that its duration is recorded with.
     */
    private record Outcome(String name, Tags tags) {

        static final Outcome SUCCESS = of("SUCCESS", "none");
        static final Outcome CANCELLED = of("CANCELLED", "none");
        static final Outcome SUSPENDED = of("SUSPENDED", "none");
        static final Outcome UNKNOWN_ERROR = of("ERROR", "_OTHER");

        /**
         * The error type is the class name of the exception that caused a failure, not of the exceptions wrapping it on
         * its way through the agents containing the failing one and their proxies, so that a workflow and its failing
         * subagent report the same type.
         */
        static Outcome error(Throwable error) {
            Throwable cause = error;
            while ((cause instanceof AgentInvocationException
                            || cause instanceof InvocationTargetException
                            || cause instanceof UndeclaredThrowableException)
                    && cause.getCause() != null) {
                cause = cause.getCause();
            }
            return of(UNKNOWN_ERROR.name, cause.getClass().getName());
        }

        private static Outcome of(String name, String errorType) {
            return new Outcome(name, Tags.of(OUTCOME, name, OTelGenAiAttributes.ERROR_TYPE.value(), errorType));
        }
    }

    /**
     * One invocation being measured: its agent, the tags provided for it, or {@code null} when they could not be
     * computed, these tags with the ones of the agent, its active invocation, and the tokens of its model calls, summed
     * per token type; a type no call reported is not recorded, as 0 would be wrong.
     */
    private class Invocation {

        final AgentInstance agent;
        final Tags customTags;
        final Tags agentTags;
        private final long startNanos = System.nanoTime();
        private LongTaskTimer.Sample active;
        private long inputTokens = -1;
        private long outputTokens = -1;

        Invocation(AgentInstance agent, Tags customTags, Tags agentTags, LongTaskTimer.Sample active) {
            this.agent = agent;
            this.customTags = customTags;
            this.agentTags = agentTags;
            this.active = active;
        }

        synchronized LongTaskTimer.Sample takeActive() {
            LongTaskTimer.Sample taken = active;
            active = null;
            return taken;
        }

        synchronized void endActive() {
            if (active != null) {
                active.stop();
                active = null;
            }
        }

        synchronized void addTokens(TokenUsage usage) {
            if (usage == null) {
                return;
            }
            if (usage.inputTokenCount() != null) {
                inputTokens = Math.max(inputTokens, 0) + usage.inputTokenCount();
            }
            if (usage.outputTokenCount() != null) {
                outputTokens = Math.max(outputTokens, 0) + usage.outputTokenCount();
            }
        }

        void recordDuration(Outcome outcome, long endNanos) {
            invocationDuration
                    .withTags(agentTags.and(outcome.tags()))
                    .record(endNanos - startNanos, TimeUnit.NANOSECONDS);
        }

        synchronized void recordTokens() {
            recordTokens(INPUT_TOKENS, inputTokens);
            recordTokens(OUTPUT_TOKENS, outputTokens);
        }

        private void recordTokens(Tags tokenType, long tokens) {
            if (tokens >= 0) {
                tokenUsage.withTags(agentTags.and(tokenType)).record(tokens);
            }
        }
    }

    private final class AiServiceInvocation extends Invocation {

        private final AtomicInteger inferenceCalls = new AtomicInteger();
        private final AtomicInteger toolCalls = new AtomicInteger();
        private volatile List<ToolSpecification> offeredTools = List.of();
        private volatile boolean toolsOffered;
        private ToolExecutionRequest openTool;
        private long openToolStartNanos;
        private List<OpenTool> otherOpenTools;

        private AiServiceInvocation(AgentInstance agent, Tags customTags, Tags agentTags, LongTaskTimer.Sample active) {
            super(agent, customTags, agentTags, active);
        }

        private void offerTools(List<ToolSpecification> tools) {
            offeredTools = tools;
            if (!tools.isEmpty()) {
                toolsOffered = true;
            }
        }

        /**
         * Tools executed sequentially, the default, are open one at a time, so the start of a single open tool is kept
         * without allocating; tools executed concurrently go to a list, which keeps identical calls apart.
         */
        private synchronized void toolStarted(ToolExecutionRequest request, long nanos) {
            if (openTool == null) {
                openTool = request;
                openToolStartNanos = nanos;
            } else {
                if (otherOpenTools == null) {
                    otherOpenTools = new ArrayList<>();
                }
                otherOpenTools.add(new OpenTool(request, nanos));
            }
        }

        /**
         * Returns the name of a requested tool, or {@code _OTHER} for a tool that the model asked for but was not
         * offered, as the model can invent any name and each would create new series.
         */
        private String toolName(ToolExecutionRequest request) {
            String name = request.name();
            for (ToolSpecification tool : offeredTools) {
                if (tool.name().equals(name)) {
                    return name;
                }
            }
            return OTHER_TOOL;
        }

        /**
         * Ends the execution of a tool. Its end can report another request than its start, as an input guardrail can
         * rewrite the arguments of the request before the tool runs: a single open tool is the one ending, and among
         * several, the request is matched by equality, then by the id that every tool call is given.
         */
        private synchronized void toolEnded(ToolExecutionRequest request) {
            if (otherOpenTools == null || otherOpenTools.isEmpty()) {
                openTool = null;
                return;
            }
            for (BiPredicate<ToolExecutionRequest, ToolExecutionRequest> sameExecution : SAME_TOOL_EXECUTION) {
                if (sameExecution.test(openTool, request)) {
                    OpenTool next = otherOpenTools.remove(0);
                    openTool = next.request();
                    openToolStartNanos = next.startNanos();
                    return;
                }
                for (Iterator<OpenTool> tools = otherOpenTools.iterator(); tools.hasNext(); ) {
                    if (sameExecution.test(tools.next().request(), request)) {
                        tools.remove();
                        return;
                    }
                }
            }
        }

        /**
         * Records the tool executions that started but never ended: their failure propagated and ended the invocation
         * of the AI Service, so the tool execution listener was not notified of their end, which is then taken as the
         * end of the invocation. When several were running, the exception of each is not known.
         */
        private synchronized void recordOpenTools(Outcome outcome, long endNanos) {
            int open = (openTool == null ? 0 : 1) + (otherOpenTools == null ? 0 : otherOpenTools.size());
            boolean known = open == 1 && outcome.name().equals(Outcome.UNKNOWN_ERROR.name());
            Outcome toolOutcome = known ? outcome : Outcome.UNKNOWN_ERROR;
            if (openTool != null) {
                recordOpenTool(openTool, openToolStartNanos, toolOutcome, endNanos);
                openTool = null;
            }
            if (otherOpenTools != null) {
                otherOpenTools.forEach(
                        tool -> recordOpenTool(tool.request(), tool.startNanos(), toolOutcome, endNanos));
                otherOpenTools = null;
            }
        }

        private void recordOpenTool(ToolExecutionRequest request, long startNanos, Outcome outcome, long endNanos) {
            toolTimer(request, outcome).record(endNanos - startNanos, TimeUnit.NANOSECONDS);
        }

        private Timer toolTimer(ToolExecutionRequest request, Outcome outcome) {
            return toolDuration.withTags(customTags
                    .and(
                            OTelGenAiAttributes.TOOL_NAME.value(),
                            toolName(request),
                            OTelGenAiAttributes.TOOL_TYPE.value(),
                            FUNCTION_TOOL,
                            OTelGenAiAttributes.AGENT_NAME.value(),
                            agent.name())
                    .and(outcome.tags()));
        }
    }

    /**
     * @return a builder of {@link MicrometerMetricsAgentListener}
     */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * Builds a {@link MicrometerMetricsAgentListener}.
     */
    public static final class Builder {

        private MeterRegistry meterRegistry;
        private Function<AgenticScope, Iterable<Tag>> tags;

        Builder() {}

        /**
         * Required: {@link #build()} fails if it is not set.
         *
         * @param meterRegistry the {@link MeterRegistry} to register metrics with
         * @return this builder
         */
        public Builder meterRegistry(MeterRegistry meterRegistry) {
            this.meterRegistry = meterRegistry;
            return this;
        }

        /**
         * Adds tags of your own to every meter recorded for an invocation, for instance the tenant read from the state
         * of its {@link AgenticScope}. The function is called once, when the invocation starts, and must return the
         * same tag keys for every invocation, as some registries (e.g., Prometheus) require all the meters of a name
         * to have the same tags, and values from a bounded set, as each distinct value creates new series: never a
         * user, a memory id or a request id. The tags of the listener win over added tags with the same key. When the
         * function throws, the invocation is not recorded; the agent is not affected.
         *
         * @param tags the function giving the tags to add from the {@link AgenticScope} of an invocation
         * @return this builder
         */
        public Builder tags(Function<AgenticScope, Iterable<Tag>> tags) {
            this.tags = tags;
            return this;
        }

        /**
         * @return a new {@link MicrometerMetricsAgentListener}
         */
        public MicrometerMetricsAgentListener build() {
            return new MicrometerMetricsAgentListener(this);
        }
    }
}
