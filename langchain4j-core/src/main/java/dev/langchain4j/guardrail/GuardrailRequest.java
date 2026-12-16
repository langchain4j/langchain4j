package dev.langchain4j.guardrail;

/**
 * Represents the parameter passed to {@link Guardrail#validate(GuardrailRequest)}} in order to validate an interaction
 * between a user and the LLM, or a tool interaction (tool input before execution, tool output after).
 * <p>
 *     This interface is sealed: it permits the requests of the kinds of guardrails that LangChain4j has.
 *     Later versions may permit more, and an exhaustive {@code switch} over it then needs the new cases.
 * </p>
 */
public sealed interface GuardrailRequest<P extends GuardrailRequest<P>>
        permits InputGuardrailRequest, OutputGuardrailRequest, ToolInputGuardrailRequest, ToolOutputGuardrailRequest {

    /**
     * Retrieves the common parameters that are shared across guardrail checks.
     *
     * @return an instance of {@code GuardrailRequestParams} containing shared parameters such as chat memory,
     *         user message template, and additional variables.
     */
    GuardrailRequestParams requestParams();

    /**
     * Recreate this guardrail param with the given input or output text.
     *
     * @param text
     *            The text of the rewritten param.
     *
     * @return A clone of this guardrail params with the given input or output text.
     */
    P withText(String text);
}
