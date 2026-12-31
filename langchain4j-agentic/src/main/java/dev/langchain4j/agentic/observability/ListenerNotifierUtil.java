package dev.langchain4j.agentic.observability;

import dev.langchain4j.agentic.planner.AgentInstance;
import dev.langchain4j.agentic.scope.AgenticScope;
import dev.langchain4j.agentic.scope.AgenticScopeCheckpoint;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.decision.response.DecisionResponse;
import dev.langchain4j.observability.api.event.AiServiceEvent;
import dev.langchain4j.service.tool.BeforeToolExecution;
import dev.langchain4j.service.tool.ToolExecution;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class ListenerNotifierUtil {

    private static final Logger LOG = LoggerFactory.getLogger(ListenerNotifierUtil.class);

    private ListenerNotifierUtil() {}

    /**
     * Notifies the given listener, if there is one. A listener that fails does not fail what it is notified of: its
     * failure is logged, with the callback and the agent that the notification is about.
     *
     * @param agentName gives the name of that agent, or {@code null} for a notification about a scope
     */
    private static void notify(
            AgentListener listener,
            String callback,
            Supplier<String> agentName,
            Consumer<AgentListener> notification) {
        if (listener == null) {
            return;
        }
        try {
            notification.accept(listener);
        } catch (Exception e) {
            String agent = agentName == null ? "" : " for agent " + agentName.get();
            LOG.error(callback + " listener" + agent + " failed: " + e.getMessage(), e);
        }
    }

    public static void beforeAgentInvocation(
            AgentListener listener, AgenticScope agenticScope, AgentInstance agent, Map<String, Object> inputs) {
        notify(
                listener,
                "beforeAgentInvocation",
                () -> agent.name(),
                l -> l.beforeAgentInvocation(new AgentRequest(agenticScope, agent, inputs)));
    }

    public static void afterAgentInvocation(
            AgentListener listener,
            AgenticScope agenticScope,
            AgentInstance agent,
            Map<String, Object> inputs,
            Object output) {
        afterAgentInvocation(listener, agenticScope, agent, inputs, output, null, null);
    }

    public static void afterAgentInvocation(
            AgentListener listener,
            AgenticScope agenticScope,
            AgentInstance agent,
            Map<String, Object> inputs,
            Object output,
            ChatRequest chatRequest,
            ChatResponse chatResponse) {
        afterAgentInvocation(
                listener, new AgentResponse(agenticScope, agent, inputs, output, chatRequest, chatResponse));
    }

    public static void afterAgentInvocation(
            AgentListener listener,
            AgenticScope agenticScope,
            AgentInstance agent,
            Map<String, Object> inputs,
            Object output,
            DecisionResponse decisionResponse) {
        afterAgentInvocation(listener, new AgentResponse(agenticScope, agent, inputs, output, decisionResponse));
    }

    public static void afterAgentInvocation(AgentListener listener, AgentResponse agentResponse) {
        notify(listener, "afterAgentInvocation", () -> agentResponse.agentName(), l -> l.afterAgentInvocation(agentResponse));
    }

    public static void agentError(
            AgentListener listener,
            AgenticScope agenticScope,
            AgentInstance agent,
            Map<String, Object> inputs,
            Throwable error) {
        notify(
                listener,
                "agentError",
                () -> agent.name(),
                l -> l.onAgentInvocationError(new AgentInvocationError(agenticScope, agent, inputs, error)));
    }

    public static void agentSkipped(
            AgentListener listener, AgenticScope agenticScope, AgentInstance agent, String reason) {
        notify(
                listener,
                "agentSkipped",
                () -> agent.name(),
                l -> l.onAgentSkipped(new AgentSkipped(agenticScope, agent, reason)));
    }

    public static void beforeAgentToolExecution(
            AgentListener listener, AgentInstance agent, BeforeToolExecution beforeToolExecution) {
        notify(
                listener,
                "beforeAgentToolExecution",
                () -> agent.name(),
                l -> l.beforeAgentToolExecution(new BeforeAgentToolExecution(agent, beforeToolExecution)));
    }

    public static void afterAgentToolExecution(
            AgentListener listener, AgentInstance agent, ToolExecution toolExecution) {
        notify(
                listener,
                "afterAgentToolExecution",
                () -> agent.name(),
                l -> l.afterAgentToolExecution(new AfterAgentToolExecution(agent, toolExecution)));
    }

    public static void onAgentAiServiceEvent(
            AgentListener listener, AgentInstance agent, AiServiceEvent aiServiceEvent) {
        notify(
                listener,
                "onAgentAiServiceEvent",
                () -> agent.name(),
                l -> l.onAgentAiServiceEvent(new AgentAiServiceEvent(agent, aiServiceEvent)));
    }

    public static void onPlannerModelResponse(AgentListener listener, PlannerModelResponse plannerModelResponse) {
        notify(
                listener,
                "onPlannerModelResponse",
                () -> plannerModelResponse.agentName(),
                l -> l.onPlannerModelResponse(plannerModelResponse));
    }

    public static void afterAgenticScopeCreated(AgentListener listener, AgenticScope agenticScope) {
        notify(listener, "afterAgenticScopeCreated", null, l -> l.afterAgenticScopeCreated(agenticScope));
    }

    public static void beforeAgenticScopeDestroyed(AgentListener listener, AgenticScope agenticScope) {
        notify(listener, "beforeAgenticScopeDestroyed", null, l -> l.beforeAgenticScopeDestroyed(agenticScope));
    }

    public static void afterAgenticScopeRolledBack(
            AgentListener listener, AgenticScope agenticScope, AgenticScopeCheckpoint checkpoint) {
        notify(
                listener,
                "afterAgenticScopeRolledBack",
                null,
                l -> l.afterAgenticScopeRolledBack(agenticScope, checkpoint));
    }

    public static void onAgenticSystemSuspended(AgentListener listener, AgenticScope agenticScope) {
        notify(listener, "onAgenticSystemSuspended", null, l -> l.onAgenticSystemSuspended(agenticScope));
    }
}
