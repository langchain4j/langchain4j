package dev.langchain4j.service.tool.policy;

import static dev.langchain4j.internal.ToolArgumentsParser.argumentsAsReadOnlyMap;

import dev.langchain4j.Experimental;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.exception.ToolArgumentsException;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * One tool call of an LLM response that suspended an AI Service invocation, with its {@link #status()}: what will
 * happen to it when the invocation resumes. {@link ToolApprovalRequest#toolCalls()} and
 * {@link ToolCallApproverRequest#toolCalls()} give every call of the LLM response in this form, in the order of the LLM.
 * <p>
 * A call is one of two kinds:
 * <ul>
 *     <li>a {@link PendingToolCall}: the call waits for a decision ({@link Status#APPROVAL_REQUIRED});</li>
 *     <li>a {@link DecidedToolCall}: the call was already decided (any other {@link Status}).</li>
 * </ul>
 * None of the calls has run yet: they all run (or not) when the invocation resumes. To handle each kind, check the
 * type of the call:
 * <pre>{@code
 * for (ToolCallWithStatus call : request.toolCalls()) {
 *     if (call instanceof PendingToolCall pending) {
 *         showApproveAndRejectButtons(pending);
 *     } else if (call instanceof DecidedToolCall decided) {
 *         showStatus(decided.status(), decided.toolResultText());
 *     }
 * }
 * }</pre>
 * On Java 21 or later, a {@code switch} with a {@code case} for each of the two types works too.
 *
 * @since 1.25.0
 */
@Experimental
public sealed interface ToolCallWithStatus permits PendingToolCall, DecidedToolCall {

    /**
     * Returns the tool call as it will run if it runs: the arguments are the ones the tool input guardrails left (a
     * guardrail may have rewritten them).
     */
    ToolExecutionRequest toolExecutionRequest();

    /**
     * Returns the name of the tool the LLM wants to call.
     */
    default String toolName() {
        return toolExecutionRequest().name();
    }

    /**
     * Returns the arguments of the call as a JSON string, the ones the call will run with: the tool input guardrails may
     * have rewritten the ones the LLM wrote. They come from the LLM and are <b>untrusted</b>.
     *
     * @return the arguments, or {@code null} when the call has none (see {@link #toolArgumentsAsMap()}, which gives an
     * empty map for them).
     */
    default @Nullable String toolArguments() {
        return toolExecutionRequest().arguments();
    }

    /**
     * Parses {@link #toolArguments()} into a read-only map, for example to show them to the person who approves the call.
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
    default Map<String, Object> toolArgumentsAsMap() {
        return argumentsAsReadOnlyMap(toolArguments());
    }

    /**
     * Returns what will happen to the call when the invocation resumes. It is {@link Status#APPROVAL_REQUIRED} for a
     * {@link PendingToolCall}, and any other status for a {@link DecidedToolCall}.
     */
    Status status();

    /**
     * What will happen to a tool call when the suspended invocation resumes.
     *
     * @since 1.25.0
     */
    @Experimental
    enum Status {

        /**
         * The tool call policy allowed the call, or did not decide about it (as for a call of a tool search): it runs
         * when the invocation resumes.
         */
        ALLOWED,

        /**
         * The automatic {@link ToolCallApprover} approved the call on behalf of a person
         * ({@link ToolCallApproverDecision#approve()}): it runs when the invocation resumes.
         */
        APPROVED,

        /**
         * The tool call policy denied the call: it does not run, and the LLM gets the policy's
         * {@link DecidedToolCall#toolResultText() tool result text} as the tool result.
         */
        DENIED,

        /**
         * The automatic {@link ToolCallApprover} rejected the call on behalf of a person
         * ({@link ToolCallApproverDecision#reject(String)}): it does not run, and the LLM gets the approver's
         * {@link DecidedToolCall#toolResultText() tool result text} as the tool result.
         */
        REJECTED,

        /**
         * A tool input guardrail blocked the call: it does not run, and the LLM gets the guardrail's failure message
         * ({@link DecidedToolCall#toolResultText()}) as an error result.
         */
        BLOCKED_BY_GUARDRAIL,

        /**
         * The call must be approved: your application approves or rejects it when it resumes the invocation. The
         * automatic {@link ToolCallApprover} may have decided about it first, unless the policy left the call to your
         * application alone ({@link ToolCallPolicyDecision#requireApplicationApproval()}). Only a
         * {@link PendingToolCall} has this status.
         */
        APPROVAL_REQUIRED
    }
}
