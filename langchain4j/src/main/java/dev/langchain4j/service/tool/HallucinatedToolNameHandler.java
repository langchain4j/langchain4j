package dev.langchain4j.service.tool;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.service.AiServices;
import java.util.function.Function;

/**
 * Handler invoked when an LLM hallucinates a tool name (i.e., attempts to call a nonexistent tool).
 * <p>
 * An implementation can either return a {@link ToolExecutionResultMessage} that will be sent back
 * to the LLM (for example, telling it that the tool does not exist so it can retry with a valid tool),
 * or throw an exception to stop the AI Service flow.
 *
 * @see HallucinatedToolNameStrategy
 * @see AiServices#hallucinatedToolNameStrategy(Function)
 * @see ToolArgumentsErrorHandler
 * @see ToolExecutionErrorHandler
 * @since 1.26.0
 */
@FunctionalInterface
public interface HallucinatedToolNameHandler extends Function<ToolExecutionRequest, ToolExecutionResultMessage> {}
