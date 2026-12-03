package dev.langchain4j.service.tool.policy;

import dev.langchain4j.Experimental;
import dev.langchain4j.exception.LangChain4jException;
import org.jspecify.annotations.Nullable;

/**
 * Thrown when an AI Service invocation does not fit the state of tool calls that wait for approval: a normal call of
 * the AI Service while an earlier invocation is suspended and waits for approval in the same chat memory, or a resume
 * with nothing waiting or with decisions that do not match the suspended calls.
 * <p>
 * When the conversation waits for approval, {@link #toolApprovalRequest()} returns the suspended calls, so that your
 * application can decide about them even if it lost the original request, for example to reject them when the user sent
 * a new message instead (the calls of the suspended round that need no approval still run), and then send the message:
 * <pre>{@code
 * try {
 *     return assistant.chat(memoryId, userMessage);
 * } catch (ToolApprovalStateException e) {
 *     if (e.toolApprovalRequest() == null) {
 *         throw e;
 *     }
 *     Result<String> rejected = assistant.resume(memoryId, e.toolApprovalRequest().rejectAll("The user moved on."));
 *     return rejected.toolApprovalRequest() == null ? assistant.chat(memoryId, userMessage) : rejected;
 * }
 * }</pre>
 * When {@link #toolApprovalRequest()} is {@code null}, the suspended calls cannot be resumed (for example because a call
 * the policy allowed would now run another tool): remove the suspended LLM response, the last message, from the chat
 * memory to go on with the conversation.
 *
 * @since 1.25.0
 */
@Experimental
public class ToolApprovalStateException extends LangChain4jException {

    private final @Nullable ToolApprovalRequest toolApprovalRequest;

    /**
     * @param message what does not fit, and what to do about it.
     */
    public ToolApprovalStateException(String message) {
        this(message, null);
    }

    /**
     * @param message             what does not fit, and what to do about it.
     * @param toolApprovalRequest the tool calls of the conversation that wait for approval, if they can be resumed.
     */
    public ToolApprovalStateException(String message, @Nullable ToolApprovalRequest toolApprovalRequest) {
        super(message);
        this.toolApprovalRequest = toolApprovalRequest;
    }

    /**
     * Returns the tool calls of the conversation that wait for approval, so that your application can resume them, for
     * example with {@link ToolApprovalRequest#rejectAll(String)} to drop the suspension.
     *
     * @return the suspended calls, or {@code null} when nothing waits for approval or the suspended calls cannot be resumed
     * (for example because the chat memory was changed).
     */
    public @Nullable ToolApprovalRequest toolApprovalRequest() {
        return toolApprovalRequest;
    }
}
