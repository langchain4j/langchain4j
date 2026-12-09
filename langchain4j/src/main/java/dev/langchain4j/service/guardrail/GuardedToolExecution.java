package dev.langchain4j.service.guardrail;

import dev.langchain4j.Experimental;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.Content;
import dev.langchain4j.guardrail.GuardrailRequestParams;
import dev.langchain4j.guardrail.ToolInputGuardrailException;
import dev.langchain4j.guardrail.ToolOutputGuardrailException;
import dev.langchain4j.guardrail.config.ToolInputGuardrailsConfig;
import dev.langchain4j.model.input.PromptTemplate;
import dev.langchain4j.service.tool.ToolExecutionResult;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;
import org.jspecify.annotations.Nullable;

/**
 * A tool call run through its tool guardrails by
 * {@link ToolGuardrailService#executeGuardrails(ToolGuardrailService.ToolKey, ToolExecutionRequest,
 * GuardrailRequestParams, Function)}: the call as the input guardrails left it, and the result the LLM gets.
 * <p>
 *     An input guardrail can rewrite the arguments of the call. The rewritten request replaces the one of the LLM for
 *     everything that follows, the way a rewritten user message does for the AI service guardrails: report the call
 *     with {@link #toolExecutionRequest()}, not with the request the LLM sent.
 * </p>
 *
 * @since 1.25.0
 */
@Experimental
public sealed interface GuardedToolExecution permits DefaultGuardedToolExecution {

    /**
     * Creates a builder.
     *
     * @return A new builder.
     */
    static Builder builder() {
        return new Builder();
    }

    /**
     * Creates a builder that starts from this execution, for a service that decorates the execution of
     * {@link ToolGuardrailService#executeGuardrails(ToolGuardrailService.ToolKey, ToolExecutionRequest,
     * GuardrailRequestParams, Function)}. The copy keeps the arguments rewrite note of this execution (see
     * {@link #resultContentsForLlm(List)}), also when it is given another request: the note describes what the input
     * guardrails changed in the call of the LLM.
     *
     * @return A new builder, with the request, the result, the failed stage, whether the result was replaced and the
     *         note of this execution.
     */
    default Builder toBuilder() {
        return new Builder(this);
    }

    /**
     * The tool call as the input guardrails left it: the request of the LLM, with the arguments rewritten by the input
     * guardrails if they rewrote them. For a call an input guardrail rejected, the arguments as the guardrails that
     * ran before the rejection left them.
     *
     * @return The request, never {@code null}.
     */
    ToolExecutionRequest toolExecutionRequest();

    /**
     * The result to send to the LLM: the result of the tool as the output guardrails left it, or the error result of
     * a guardrail failure (whose text is the failure message, verbatim).
     *
     * @return The result, never {@code null}.
     */
    ToolExecutionResult result();

    /**
     * The stage whose guardrails turned the call into an error result, so that a caller does not have to infer it:
     * {@link ToolGuardrailStage#INPUT} when an input guardrail rejected the call (the tool did not run), and
     * {@link ToolGuardrailStage#OUTPUT} when the output guardrails turned the successful result of the tool into an
     * error result (a failure, or a rewrite to an error).
     * <p>
     *     Empty for every other call: a call without a guardrail failure, a tool that failed on its own (also when an
     *     output guardrail rewrote its error result), and a rewrite that keeps a success. A fatal failure does not
     *     return an execution: it throws a {@link ToolInputGuardrailException} or a
     *     {@link ToolOutputGuardrailException}.
     * </p>
     *
     * @return The stage, empty if no guardrail failed the call.
     */
    Optional<ToolGuardrailStage> failedStage();

    /**
     * Whether a tool output guardrail replaced the result of the tool, with a rewrite or with the message of a
     * non-fatal failure: {@link #result()} is then not the result the tool returned. That is also the case when an
     * output guardrail rewrote the error result of a tool that failed on its own. {@code false} when the tool's result
     * is sent as it is, and when an input guardrail rejected the call (the tool did not run).
     * <p>
     *     A framework that reports the call with its own {@code ToolExecution} passes it to
     *     {@code ToolExecution.Builder.resultReplaced(boolean)}.
     * </p>
     *
     * @return Whether a tool output guardrail replaced the result of the tool.
     */
    boolean isResultReplaced();

    /**
     * The contents that the LLM gets for contents of a result of this call. They are the contents as they are, unless
     * an input guardrail changed a value the LLM sent and the tool ran with it: the chat memory keeps the call as the
     * LLM made it, so the arguments rewrite note of the {@link ToolInputGuardrailsConfig} of the service tells the LLM
     * what ran. The note then goes into the first text content, or, when there is none, into a text content of its
     * own, in front of the other contents.
     * <p>
     *     Apply it to the contents of every result message of the call that the LLM gets: the contents of
     *     {@link #result()}, and the text that replaces the result when the call is rolled back
     *     ({@code List.of(TextContent.from(text))}). The events and the {@code ToolExecution}s of the call keep the
     *     result without the note.
     * </p>
     *
     * @param contents The contents of a result of this call. Must not be null.
     * @return The contents the LLM gets: {@code contents} itself when there is no note, otherwise an unmodifiable
     *         copy with the note.
     */
    List<Content> resultContentsForLlm(List<Content> contents);

    /**
     * Builds a {@link GuardedToolExecution}.
     *
     * @since 1.25.0
     */
    @Experimental
    final class Builder {
        ToolExecutionRequest toolExecutionRequest;
        ToolExecutionResult result;
        ToolGuardrailStage failedStage;
        boolean resultReplaced;
        PromptTemplate argumentsRewriteNoteTemplate;
        String changedArguments;

        private Builder() {}

        private Builder(GuardedToolExecution execution) {
            this.toolExecutionRequest = execution.toolExecutionRequest();
            this.result = execution.result();
            this.failedStage = execution.failedStage().orElse(null);
            this.resultReplaced = execution.isResultReplaced();
            if (execution instanceof DefaultGuardedToolExecution defaultExecution) {
                defaultExecution.argumentsRewriteNote().ifPresent(note -> {
                    this.argumentsRewriteNoteTemplate = note.template();
                    this.changedArguments = note.changedArguments();
                });
            }
        }

        /**
         * @param toolExecutionRequest The tool call as the input guardrails left it. Must not be null.
         * @return This builder.
         */
        public Builder toolExecutionRequest(ToolExecutionRequest toolExecutionRequest) {
            this.toolExecutionRequest = toolExecutionRequest;
            return this;
        }

        /**
         * @param result The result to send to the LLM. Must not be null.
         * @return This builder.
         */
        public Builder result(ToolExecutionResult result) {
            this.result = result;
            return this;
        }

        /**
         * @param failedStage The stage whose guardrails turned the call into an error result, or {@code null} (the
         *                    default) if no guardrail failed the call.
         * @return This builder.
         * @see GuardedToolExecution#failedStage()
         */
        public Builder failedStage(@Nullable ToolGuardrailStage failedStage) {
            this.failedStage = failedStage;
            return this;
        }

        /**
         * @param resultReplaced Whether a tool output guardrail replaced the result of the tool; {@code false} by
         *                       default.
         * @return This builder.
         * @see GuardedToolExecution#isResultReplaced()
         */
        public Builder resultReplaced(boolean resultReplaced) {
            this.resultReplaced = resultReplaced;
            return this;
        }

        Builder argumentsRewriteNote(PromptTemplate template, String changedArguments) {
            this.argumentsRewriteNoteTemplate = template;
            this.changedArguments = changedArguments;
            return this;
        }

        /**
         * @return The execution.
         * @throws IllegalArgumentException if the request or the result is missing
         */
        public GuardedToolExecution build() {
            return new DefaultGuardedToolExecution(this);
        }
    }
}
