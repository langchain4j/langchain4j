package dev.langchain4j.agentic.declarative;

import static java.lang.annotation.ElementType.METHOD;
import static java.lang.annotation.RetentionPolicy.RUNTIME;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agentic.AgenticServices;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import java.lang.annotation.Retention;
import java.lang.annotation.Target;

/**
 * Marks a method answering the calls of an AI agent to a tool that doesn't exist, usually a hallucination of the LLM.
 * The annotated method must be static on the agent type, take a {@link ToolExecutionRequest} as argument and return a
 * {@link ToolExecutionResultMessage}, which is sent back to the LLM. Besides the {@link ToolExecutionRequest}, it can
 * declare parameters resolved through a {@link SupplierParameterResolver}.
 * <p>
 * It applies only to the AI agent declaring it, and without it calling a tool that doesn't exist fails the agent.
 * Declaring it on a workflow, supervisor or planner agent is a configuration error.
 * <p>
 * Example:
 * <pre>
 * {@code
 *     public interface Assistant {
 *
 *         @Agent
 *         String assist(@V("request") String request);
 *
 *         @HallucinatedToolNameStrategySupplier
 *         static ToolExecutionResultMessage onUnknownTool(ToolExecutionRequest request) {
 *             return ToolExecutionResultMessage.from(request, "There is no tool named " + request.name());
 *         }
 *     }
 * }
 * </pre>
 * <p>
 * Like every helper method, it can be an instance method of a helper object of the agent instead of a static method
 * of the agent type: see the "Helper objects" section of the agentic tutorial and
 * {@link AgenticServices.AgentConfigurator}.
 */
@Retention(RUNTIME)
@Target({METHOD})
public @interface HallucinatedToolNameStrategySupplier {}
