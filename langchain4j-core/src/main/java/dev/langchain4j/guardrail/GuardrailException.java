package dev.langchain4j.guardrail;

import dev.langchain4j.exception.LangChain4jException;

/**
 * Exception thrown when an input, output, tool input or tool output guardrail validation fails.
 * <p>
 *     This class is not intended to be used within guardrail implementations. It is for the framework only.
 * </p>
 * <p>
 *     This class is sealed: it permits the exceptions of the kinds of guardrails that LangChain4j has.
 *     Later versions may permit more, and an exhaustive {@code switch} over it then needs the new cases.
 * </p>
 * @see InputGuardrailException
 * @see OutputGuardrailException
 * @see ToolInputGuardrailException
 * @see ToolOutputGuardrailException
 */
public sealed class GuardrailException extends LangChain4jException
        permits InputGuardrailException,
                OutputGuardrailException,
                ToolInputGuardrailException,
                ToolOutputGuardrailException {
    protected GuardrailException(String message) {
        super(message);
    }

    protected GuardrailException(String message, Throwable cause) {
        super(message, cause);
    }
}
