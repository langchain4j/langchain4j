package dev.langchain4j.service.tool.policy;

import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;

import dev.langchain4j.Experimental;
import dev.langchain4j.exception.LangChain4jException;
import org.jspecify.annotations.Nullable;

/**
 * Thrown when an AI Service invocation does not fit the state of tool calls that wait for approval: a normal call of
 * the AI Service while an earlier invocation is suspended and waits for approval in the same chat memory, or a resume
 * with nothing waiting or with decisions that do not match the suspended calls.
 * <p>
 * {@link #kind()} says what does not fit, so that your application can react to each case; the Javadoc of each
 * {@link Kind} says what to do. When the conversation waits for approval, {@link #toolApprovalRequest()} returns the
 * suspended calls, so that your application can decide about them even if it lost the original request, for example to
 * reject them when the user sent a new message instead (the calls of the suspended round that need no approval still
 * run), and then send the message:
 * <pre>{@code
 * try {
 *     return assistant.chat(memoryId, userMessage);
 * } catch (ToolApprovalStateException e) {
 *     if (e.kind() != ToolApprovalStateException.Kind.CALLS_WAIT_FOR_APPROVAL) {
 *         throw e;
 *     }
 *     Result<String> rejected = assistant.resume(memoryId, e.toolApprovalRequest().rejectAll("The user moved on."));
 *     return rejected.toolApprovalRequest() == null ? assistant.chat(memoryId, userMessage) : rejected;
 * }
 * }</pre>
 *
 * @since 1.25.0
 */
@Experimental
public class ToolApprovalStateException extends LangChain4jException {

    /**
     * What does not fit the state of the tool calls that wait for approval.
     * <p>
     * More kinds may be added in later versions: a {@code switch} over this enum should have a {@code default} branch.
     */
    @Experimental
    public enum Kind {

        /**
         * A new message was sent while tool calls of the conversation wait for approval. Resume the suspended invocation
         * first: {@link ToolApprovalStateException#toolApprovalRequest()} returns the suspended calls, for example to
         * reject them all with {@link ToolApprovalRequest#rejectAll(String)} when the user moved on.
         */
        CALLS_WAIT_FOR_APPROVAL,

        /**
         * A resume found no tool calls that wait for approval in the conversation: the suspended invocation was
         * resumed already (for example because the resume was sent twice), or the resume uses another memory id than
         * the suspended invocation. {@link ToolApprovalStateException#toolApprovalRequest()} returns {@code null}.
         */
        NOTHING_TO_RESUME,

        /**
         * The {@link ToolApprovalResponse} of a resume does not answer the tool calls that wait for approval, for
         * example because it was made from the request of an earlier suspension. Resume with the
         * {@link ToolApprovalRequest} of the suspended invocation, unchanged:
         * {@link ToolApprovalStateException#toolApprovalRequest()} returns it.
         */
        RESPONSE_DOES_NOT_MATCH,

        /**
         * The tool calls that wait for approval are not the calls of the suspended LLM response any more, because the
         * chat memory was changed. They cannot be resumed, and
         * {@link ToolApprovalStateException#toolApprovalRequest()} returns {@code null}. To go on with the
         * conversation, remove the suspended LLM response (its last message) from the chat memory, or clear the chat
         * memory.
         */
        CHAT_MEMORY_CHANGED,

        /**
         * The conversation ends with tool calls that wait for approval, but they cannot be read, for example because
         * another version of LangChain4j wrote them; the cause of the exception says why. They cannot be resumed, and
         * {@link ToolApprovalStateException#toolApprovalRequest()} returns {@code null}. To go on with the
         * conversation, remove the suspended LLM response (its last message) from the chat memory, or clear the chat
         * memory.
         */
        SUSPENSION_UNREADABLE,

        /**
         * Another resume of the same suspended invocation is running, for example because the user clicked "Approve"
         * twice: the suspended calls can be resumed only once. Wait for the other resume, whose result answers the
         * user. {@link ToolApprovalStateException#toolApprovalRequest()} returns {@code null}.
         */
        RESUME_IN_PROGRESS,

        /**
         * An approved call would run another tool than when the invocation was suspended: its tool now comes from
         * another source (for example another MCP server under the same tool name), or did not exist then. Reject the
         * call instead, for example with {@link ToolApprovalRequest#rejectAll(String)}:
         * {@link ToolApprovalStateException#toolApprovalRequest()} returns the suspended calls.
         */
        TOOL_SOURCE_CHANGED
    }

    private final Kind kind;
    private final transient @Nullable ToolApprovalRequest toolApprovalRequest;

    /**
     * @param kind                what does not fit.
     * @param message             what does not fit, and what to do about it.
     * @param toolApprovalRequest the tool calls of the conversation that wait for approval, if they can be resumed;
     *                            {@code null} when nothing waits for approval or the suspended calls cannot be resumed.
     */
    public ToolApprovalStateException(Kind kind, String message, @Nullable ToolApprovalRequest toolApprovalRequest) {
        super(message);
        this.kind = ensureNotNull(kind, "kind");
        this.toolApprovalRequest = toolApprovalRequest;
    }

    /**
     * Returns what does not fit the state of the tool calls that wait for approval.
     *
     * @return the kind of this failure; the Javadoc of each {@link Kind} says what to do.
     */
    public Kind kind() {
        return kind;
    }

    /**
     * Returns the tool calls of the conversation that wait for approval, so that your application can resume them, for
     * example with {@link ToolApprovalRequest#rejectAll(String)} to drop the suspension.
     *
     * @return the suspended calls for {@link Kind#CALLS_WAIT_FOR_APPROVAL}, {@link Kind#RESPONSE_DOES_NOT_MATCH} and
     * {@link Kind#TOOL_SOURCE_CHANGED}; {@code null} for the other kinds, where nothing waits for approval, another
     * resume of the suspension is running, or the suspended calls cannot be resumed.
     */
    public @Nullable ToolApprovalRequest toolApprovalRequest() {
        return toolApprovalRequest;
    }
}
