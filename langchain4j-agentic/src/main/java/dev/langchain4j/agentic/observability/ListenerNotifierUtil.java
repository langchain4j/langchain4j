package dev.langchain4j.agentic.observability;

import dev.langchain4j.agentic.planner.AgentInstance;
import dev.langchain4j.agentic.scope.AgenticScope;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.decision.response.DecisionResponse;
import dev.langchain4j.observability.api.event.AiServiceEvent;
import dev.langchain4j.service.tool.BeforeToolExecution;
import dev.langchain4j.service.tool.ToolExecution;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class ListenerNotifierUtil {

    private static final Logger LOG = LoggerFactory.getLogger(ListenerNotifierUtil.class);

    private ListenerNotifierUtil() {}

    // The overloads without an AgentInvocationContext are kept for backward compatibility: each of them reports a
    // new root invocation, unrelated to any other. Prefer the ones taking the context of the invocation.

    public static void beforeAgentInvocation(
            AgentListener listener, AgenticScope agenticScope, AgentInstance agent, Map<String, Object> inputs) {
        beforeAgentInvocation(AgentInvocationContext.root(), listener, agenticScope, agent, inputs);
    }

    public static void afterAgentInvocation(
            AgentListener listener,
            AgenticScope agenticScope,
            AgentInstance agent,
            Map<String, Object> inputs,
            Object output) {
        afterAgentInvocation(AgentInvocationContext.root(), listener, agenticScope, agent, inputs, output);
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
                AgentInvocationContext.root(),
                listener,
                agenticScope,
                agent,
                inputs,
                output,
                chatRequest,
                chatResponse);
    }

    public static void afterAgentInvocation(
            AgentListener listener,
            AgenticScope agenticScope,
            AgentInstance agent,
            Map<String, Object> inputs,
            Object output,
            DecisionResponse decisionResponse) {
        afterAgentInvocation(
                AgentInvocationContext.root(), listener, agenticScope, agent, inputs, output, decisionResponse);
    }

    public static void beforeAgentInvocation(
            AgentInvocationContext invocationContext,
            AgentListener listener,
            AgenticScope agenticScope,
            AgentInstance agent,
            Map<String, Object> inputs) {
        if (listener != null) {
            try {
                listener.beforeAgentInvocation(new AgentRequest(invocationContext, agenticScope, agent, inputs));
            } catch (Exception e) {
                LOG.error("beforeAgentInvocation listener for agent " + agent.name() + " failed: " + e.getMessage(), e);
            }
        }
    }

    public static void afterAgentInvocation(
            AgentInvocationContext invocationContext,
            AgentListener listener,
            AgenticScope agenticScope,
            AgentInstance agent,
            Map<String, Object> inputs,
            Object output) {
        afterAgentInvocation(invocationContext, listener, agenticScope, agent, inputs, output, null, null);
    }

    public static void afterAgentInvocation(
            AgentInvocationContext invocationContext,
            AgentListener listener,
            AgenticScope agenticScope,
            AgentInstance agent,
            Map<String, Object> inputs,
            Object output,
            ChatRequest chatRequest,
            ChatResponse chatResponse) {
        afterAgentInvocation(
                listener,
                new AgentResponse(
                        invocationContext, agenticScope, agent, inputs, output, chatRequest, chatResponse, null));
    }

    public static void afterAgentInvocation(
            AgentInvocationContext invocationContext,
            AgentListener listener,
            AgenticScope agenticScope,
            AgentInstance agent,
            Map<String, Object> inputs,
            Object output,
            DecisionResponse decisionResponse) {
        afterAgentInvocation(
                listener, new AgentResponse(invocationContext, agenticScope, agent, inputs, output, decisionResponse));
    }

    public static void afterAgentInvocation(AgentListener listener, AgentResponse agentResponse) {
        if (listener != null) {
            try {
                listener.afterAgentInvocation(agentResponse);
            } catch (Exception e) {
                LOG.error(
                        "afterAgentInvocation listener for agent " + agentResponse.agentName() + " failed: "
                                + e.getMessage(),
                        e);
            }
        }
    }

    /**
     * Reports the failure as the one of a new root invocation, unrelated to any other. Kept for backward
     * compatibility; prefer the overload taking the {@link AgentInvocationContext}
     * of the failed invocation.
     */
    public static void agentError(
            AgentListener listener,
            AgenticScope agenticScope,
            AgentInstance agent,
            Map<String, Object> inputs,
            Throwable error) {
        agentError(AgentInvocationContext.root(), listener, agenticScope, agent, inputs, error);
    }

    public static void agentError(
            AgentInvocationContext invocationContext,
            AgentListener listener,
            AgenticScope agenticScope,
            AgentInstance agent,
            Map<String, Object> inputs,
            Throwable error) {
        if (listener != null) {
            try {
                listener.onAgentInvocationError(
                        new AgentInvocationError(invocationContext, agenticScope, agent, inputs, error));
            } catch (Exception e) {
                LOG.error("agentError listener for agent {} failed: {}", agent.name(), e.getMessage(), e);
            }
        }
    }

    public static void agentSkipped(
            AgentListener listener, AgenticScope agenticScope, AgentInstance agent, String reason) {
        if (listener != null) {
            try {
                listener.onAgentSkipped(new AgentSkipped(agenticScope, agent, reason));
            } catch (Exception e) {
                LOG.error("agentSkipped listener for agent " + agent.name() + " failed: " + e.getMessage(), e);
            }
        }
    }

    public static void beforeAgentToolExecution(
            AgentListener listener, AgentInstance agent, BeforeToolExecution beforeToolExecution) {
        if (listener != null) {
            try {
                listener.beforeAgentToolExecution(new BeforeAgentToolExecution(agent, beforeToolExecution));
            } catch (Exception e) {
                LOG.error(
                        "beforeAgentToolExecution listener for agent " + agent.name() + " failed: " + e.getMessage(),
                        e);
            }
        }
    }

    public static void afterAgentToolExecution(
            AgentListener listener, AgentInstance agent, ToolExecution toolExecution) {
        if (listener != null) {
            try {
                listener.afterAgentToolExecution(new AfterAgentToolExecution(agent, toolExecution));
            } catch (Exception e) {
                LOG.error(
                        "afterAgentToolExecution listener for agent " + agent.name() + " failed: " + e.getMessage(), e);
            }
        }
    }

    public static void onAgentAiServiceEvent(
            AgentListener listener, AgentInstance agent, AiServiceEvent aiServiceEvent) {
        if (listener != null) {
            try {
                listener.onAgentAiServiceEvent(new AgentAiServiceEvent(agent, aiServiceEvent));
            } catch (Exception e) {
                LOG.error("onAgentAiServiceEvent listener for agent " + agent.name() + " failed: " + e.getMessage(), e);
            }
        }
    }

    public static void onPlannerModelResponse(AgentListener listener, PlannerModelResponse plannerModelResponse) {
        if (listener != null) {
            try {
                listener.onPlannerModelResponse(plannerModelResponse);
            } catch (Exception e) {
                LOG.error(
                        "onPlannerModelResponse listener for agent " + plannerModelResponse.agentName() + " failed: "
                                + e.getMessage(),
                        e);
            }
        }
    }

    public static void afterAgenticScopeCreated(AgentListener listener, AgenticScope agenticScope) {
        if (listener != null) {
            try {
                listener.afterAgenticScopeCreated(agenticScope);
            } catch (Exception e) {
                LOG.error("afterAgenticScopeCreated listener failed: " + e.getMessage(), e);
            }
        }
    }

    public static void beforeAgenticScopeDestroyed(AgentListener listener, AgenticScope agenticScope) {
        if (listener != null) {
            try {
                listener.beforeAgenticScopeDestroyed(agenticScope);
            } catch (Exception e) {
                LOG.error("beforeAgenticScopeDestroyed listener failed: " + e.getMessage(), e);
            }
        }
    }

    public static void onAgenticSystemSuspended(AgentListener listener, AgenticScope agenticScope) {
        if (listener != null) {
            try {
                listener.onAgenticSystemSuspended(agenticScope);
            } catch (Exception e) {
                LOG.error("onAgenticSystemSuspended listener failed: " + e.getMessage(), e);
            }
        }
    }
}
