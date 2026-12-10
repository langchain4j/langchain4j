package dev.langchain4j.service.tool.policy;

import static dev.langchain4j.internal.ToolArgumentsParser.argumentsAsReadOnlyMap;
import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;

import dev.langchain4j.Experimental;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.exception.ToolArgumentsException;
import dev.langchain4j.service.tool.AiServiceTool;
import java.util.Map;
import java.util.Objects;
import java.util.function.BiFunction;
import org.jspecify.annotations.Nullable;

/**
 * A tool call the LLM requested in its response, before any decision about it: what a {@link ToolCallPolicy} decides
 * about. {@link ToolCallPolicyRequest#toolCalls()} has the calls of one LLM response, and
 * {@link ToolCallPolicy#forEachToolCall(BiFunction)} gets them one by one.
 * <p>
 * The LLM does not run the tool itself: it asks for the call in its response, and the AI Service runs it, if the policy
 * lets it. After the policy decided, a {@link ToolCallApprover} and your application see the call as a
 * {@link ToolCallWithStatus}: a {@link PendingToolCall} when it waits for a decision, a {@link DecidedToolCall}
 * otherwise.
 *
 * @since 1.25.0
 */
@Experimental
public final class RequestedToolCall {

    private final ToolExecutionRequest toolExecutionRequest;
    private final @Nullable AiServiceTool tool;

    RequestedToolCall(ToolExecutionRequest toolExecutionRequest, @Nullable AiServiceTool tool) {
        this.toolExecutionRequest = ensureNotNull(toolExecutionRequest, "toolExecutionRequest");
        this.tool = tool;
    }

    /**
     * Returns the name of the tool the LLM wants to call.
     */
    public String toolName() {
        return toolExecutionRequest.name();
    }

    /**
     * Returns the arguments of the call as a JSON string, the ones the call will run with: the tool input guardrails may
     * have rewritten the ones the LLM wrote. They come from the LLM and are <b>untrusted</b>.
     *
     * @return the arguments, or {@code null} when the call has none (see {@link #toolArgumentsAsMap()}, which gives an empty
     * map for them).
     */
    public @Nullable String toolArguments() {
        return toolExecutionRequest.arguments();
    }

    /**
     * Parses {@link #toolArguments()} into a read-only map, for example to decide by the amount of a transfer.
     * <p>
     * It parses the same way as the AI Service does for a local {@code @Tool} method: no arguments, blank arguments and
     * the JSON literal {@code null} give an empty map; surrounding quotes, escaped quotes and trailing commas are fixed
     * when the strict parse fails. Nested objects are maps, nested arrays are lists, and JSON {@code null} values are kept
     * as {@code null} map values. Number types depend on the JSON codec. The map is parsed on every call.
     *
     * @return the parsed arguments, never {@code null}.
     * @throws ToolArgumentsException if the arguments are not a valid JSON object (malformed JSON or a non-object
     *                                root). The LLM can write such arguments; {@link #toolArguments()} gives them as they
     *                                are.
     */
    public Map<String, Object> toolArgumentsAsMap() {
        return argumentsAsReadOnlyMap(toolArguments());
    }

    /**
     * Returns the tool the LLM wants to call, for example to read its {@link AiServiceTool#toolSource()} or whether it
     * {@link AiServiceTool#requiresApproval() requires approval}. It is the same as
     * {@link ToolCallPolicyRequest#toolByName(String)} for {@link #toolName()}.
     *
     * @return the tool, or {@code null} if the round has no tool with this name (for example when the LLM made up a
     * tool name).
     */
    public @Nullable AiServiceTool tool() {
        return tool;
    }

    /**
     * Returns the tool call as it will run if it runs: the arguments are the ones the tool input guardrails left (a
     * guardrail may have rewritten them).
     */
    public ToolExecutionRequest toolExecutionRequest() {
        return toolExecutionRequest;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof RequestedToolCall that)) return false;
        return toolExecutionRequest.equals(that.toolExecutionRequest) && Objects.equals(tool, that.tool);
    }

    @Override
    public int hashCode() {
        return Objects.hash(toolExecutionRequest, tool);
    }

    @Override
    public String toString() {
        return "RequestedToolCall{toolExecutionRequest=" + toolExecutionRequest + ", tool="
                + (tool == null ? null : tool.name()) + "}";
    }
}
