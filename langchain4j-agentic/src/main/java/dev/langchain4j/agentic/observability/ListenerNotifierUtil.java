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
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class ListenerNotifierUtil {

    private static final Logger LOG = LoggerFactory.getLogger(ListenerNotifierUtil.class);

    private ListenerNotifierUtil() {}

    public static void beforeAgentInvocation(
            AgentListener listener, AgenticScope agenticScope, AgentInstance agent, Map<String, Object> inputs) {
        beforeAgentInvocation(listener, agenticScope, agent, inputs, null);
    }

    public static void beforeAgentInvocation(
            AgentListener listener,
            AgenticScope agenticScope,
            AgentInstance agent,
            Map<String, Object> inputs,
            UUID invocationId) {
        if (listener != null) {
            try {
                listener.beforeAgentInvocation(new AgentRequest(agenticScope, agent, inputs, invocationId));
            } catch (Exception e) {
                LOG.error("beforeAgentInvocation listener for agent " + agent.name() + " failed: " + e.getMessage(), e);
            }
        }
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

    public static void agentError(
            AgentListener listener,
            AgenticScope agenticScope,
            AgentInstance agent,
            Map<String, Object> inputs,
            Throwable error) {
        agentError(listener, agenticScope, agent, inputs, error, null);
    }

    public static void agentError(
            AgentListener listener,
            AgenticScope agenticScope,
            AgentInstance agent,
            Map<String, Object> inputs,
            Throwable error,
            UUID invocationId) {
        if (listener != null) {
            try {
                listener.onAgentInvocationError(
                        new AgentInvocationError(agenticScope, agent, inputs, error, invocationId));
            } catch (Exception e) {
                LOG.error("agentError listener for agent " + agent.name() + " failed: " + e.getMessage(), e);
            }
        }
    }

    public static void agentSuspended(
            AgentListener listener,
            AgenticScope agenticScope,
            AgentInstance agent,
            Map<String, Object> inputs,
            UUID invocationId) {
        if (listener != null) {
            try {
                listener.onAgentInvocationSuspended(
                        new AgentInvocationSuspended(agenticScope, agent, inputs, invocationId));
            } catch (Exception e) {
                LOG.error("agentSuspended listener for agent " + agent.name() + " failed: " + e.getMessage(), e);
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
        onAgentAiServiceEvent(listener, agent, aiServiceEvent, null);
    }

    public static void onAgentAiServiceEvent(
            AgentListener listener, AgentInstance agent, AiServiceEvent aiServiceEvent, UUID agentInvocationId) {
        if (listener != null) {
            try {
                listener.onAgentAiServiceEvent(new AgentAiServiceEvent(agent, aiServiceEvent, agentInvocationId));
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

    public static void afterAgenticScopeRolledBack(
            AgentListener listener, AgenticScope agenticScope, AgenticScopeCheckpoint checkpoint) {
        if (listener != null) {
            try {
                listener.afterAgenticScopeRolledBack(agenticScope, checkpoint);
            } catch (Exception e) {
                LOG.error("afterAgenticScopeRolledBack listener failed: " + e.getMessage(), e);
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
