package dev.langchain4j.guardrail;

import dev.langchain4j.Experimental;
import dev.langchain4j.data.message.Content;
import dev.langchain4j.guardrail.ToolOutputGuardrailResult.Failure;
import dev.langchain4j.guardrail.config.ToolInputGuardrailsConfig;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * A tool output guardrail is a rule applied after a tool was executed, to validate or rewrite the result before the LLM sees it.
 * <p>
 *     Unlike {@link OutputGuardrail}, it has no reprompt: a non-fatal failure becomes an error tool result
 *     sent to the LLM, which may then correct itself. Only an idempotent tool (see
 *     {@link dev.langchain4j.agent.tool.ToolHint#IDEMPOTENT}) runs again first, up to
 *     {@link dev.langchain4j.guardrail.config.ToolOutputGuardrailsConfig#maxAttempts()} times.
 * </p>
 * <p>
 *     A non-fatal failure does not stop the other guardrails of the chain from running; their failures are
 *     aggregated. A fatal failure stops the chain and aborts the AI service invocation.
 * </p>
 * <p>
 *     One instance can be shared by every tool and every invocation of an AI service, and called concurrently, so
 *     implementations must be thread-safe.
 * </p>
 *
 * @since 1.25.0
 */
@Experimental
public interface ToolOutputGuardrail extends Guardrail<ToolOutputGuardrailRequest, ToolOutputGuardrailResult> {
    /**
     * Validates the result of a tool execution, including error results ({@link ToolOutputGuardrailRequest#isError()}).
     * <p>
     *     Implementations must not modify the request.
     * </p>
     *
     * @param request
     *            the request
     * @return the result of the validation
     */
    @Override
    ToolOutputGuardrailResult validate(ToolOutputGuardrailRequest request);

    /**
     * Produces a successful result without any rewrite.
     *
     * @return the result of a successful tool output guardrail validation
     */
    default ToolOutputGuardrailResult success() {
        return ToolOutputGuardrailResult.success();
    }

    /**
     * Produces a successful result with rewritten text: the text contents of the tool result are replaced, the
     * other contents and the error flag are kept.
     *
     * @param rewrittenText
     *            the new text of the tool result. {@code null} means no rewrite (a plain success). To remove the
     *            text, prefer a short placeholder to an empty text, which some LLM providers reject
     * @return the result of a successful tool output guardrail validation carrying the rewritten text
     */
    default ToolOutputGuardrailResult successWith(@Nullable String rewrittenText) {
        return ToolOutputGuardrailResult.successWith(rewrittenText);
    }

    /**
     * Produces a successful result that replaces all the contents of the tool result and its error flag.
     * <p>
     *     Passing {@code isError == true} turns the result into an error result, which counts as a failed step
     *     for compensation purposes.
     * </p>
     *
     * @param rewrittenContents
     *            the new contents of the tool result, must not be {@code null} or empty (a tool result always has
     *            contents) and must not contain {@code null}
     * @param isError
     *            whether the rewritten tool result is an error
     * @return the result of a successful tool output guardrail validation carrying the rewritten contents
     * @throws IllegalArgumentException if {@code rewrittenContents} is {@code null} or empty, or contains {@code null}
     */
    default ToolOutputGuardrailResult successWith(List<Content> rewrittenContents, boolean isError) {
        return ToolOutputGuardrailResult.successWith(rewrittenContents, isError);
    }

    /**
     * Produces a non-fatal failure. The tool result is replaced by an error tool result, and the message is sent to the LLM
     * <strong>verbatim</strong> as the content of an error tool result, so it is fully under your control. The one
     * addition: when an input guardrail changed the arguments of the call, the note that says so comes before the
     * message (see {@link ToolInputGuardrailsConfig}), since the changed arguments may be why the result was rejected.
     * <p>
     *     Do not quote the checked content in the message: that would send it to the LLM anyway. Do not leave it
     *     blank either: some LLM providers reject an empty tool result.
     * </p>
     *
     * @param message
     *            the message describing the failure, sent to the LLM
     * @return the result of a failed tool output guardrail validation
     */
    default ToolOutputGuardrailResult failure(String message) {
        return new ToolOutputGuardrailResult(new Failure(message), false);
    }

    /**
     * Produces a non-fatal failure, see {@link #failure(String)}.
     *
     * @param message
     *            the message describing the failure, sent to the LLM
     * @param cause
     *            the exception that caused this failure; it is not sent to the LLM
     * @return the result of a failed tool output guardrail validation
     */
    default ToolOutputGuardrailResult failure(String message, Throwable cause) {
        return new ToolOutputGuardrailResult(new Failure(message, cause), false);
    }

    /**
     * Produces a fatal failure. It stops the other guardrails and aborts the AI service invocation with a
     * {@link ToolOutputGuardrailException}; the LLM does not get a chance to retry.
     * Use it when retrying cannot help, e.g. a rejected page that would come back identical.
     *
     * @param message
     *            the message describing the failure
     * @return the result of a fatally failed tool output guardrail validation
     */
    default ToolOutputGuardrailResult fatal(String message) {
        return new ToolOutputGuardrailResult(new Failure(message), true);
    }

    /**
     * Produces a fatal failure, see {@link #fatal(String)}.
     *
     * @param message
     *            the message describing the failure
     * @param cause
     *            the exception that caused this failure
     * @return the result of a fatally failed tool output guardrail validation
     */
    default ToolOutputGuardrailResult fatal(String message, Throwable cause) {
        return new ToolOutputGuardrailResult(new Failure(message, cause), true);
    }
}
