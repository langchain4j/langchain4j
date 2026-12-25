package dev.langchain4j.guardrail;

import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;

import dev.langchain4j.Experimental;
import dev.langchain4j.model.chat.response.ChatResponse;
import java.util.Objects;

/**
 * An earlier attempt of the same output guardrail validation: a response of the model that the output guardrails
 * rejected with a retry or a reprompt, and the result they returned for it.
 * <p>
 * A guardrail gets the earlier attempts with {@link OutputGuardrailRequest#previousAttempts()}, for example to check
 * that a reprompted response changed only what the reprompt asked for.
 *
 * @since 1.25.0
 */
@Experimental
public final class OutputGuardrailAttempt {

    private final ChatResponse responseFromLLM;
    private final OutputGuardrailResult result;

    /**
     * Creates an attempt.
     *
     * @param responseFromLLM the response of the model that was validated. Must not be null.
     * @param result          the result of the output guardrails for that response. Must not be null.
     */
    public OutputGuardrailAttempt(ChatResponse responseFromLLM, OutputGuardrailResult result) {
        this.responseFromLLM = ensureNotNull(responseFromLLM, "responseFromLLM");
        this.result = ensureNotNull(result, "result");
    }

    /**
     * @return the response of the model that was validated
     */
    public ChatResponse responseFromLLM() {
        return responseFromLLM;
    }

    /**
     * @return the result of the output guardrails for that response: its failures, and the reprompt if any
     */
    public OutputGuardrailResult result() {
        return result;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof OutputGuardrailAttempt that)) return false;
        return responseFromLLM.equals(that.responseFromLLM) && result.equals(that.result);
    }

    @Override
    public int hashCode() {
        return Objects.hash(responseFromLLM, result);
    }

    @Override
    public String toString() {
        return "OutputGuardrailAttempt{responseFromLLM=" + responseFromLLM + ", result=" + result + "}";
    }
}
