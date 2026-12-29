package dev.langchain4j.service.guardrail;

import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;
import static java.util.function.Predicate.not;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.Content;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.internal.ArgumentsRewriteNoteTemplates;
import dev.langchain4j.model.input.PromptTemplate;
import dev.langchain4j.service.tool.ToolExecutionResult;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.UnaryOperator;
import java.util.stream.IntStream;
import java.util.stream.Stream;

/**
 * @param argumentsRewriteNote the note that the arguments were changed, present when an input guardrail changed a
 *                             value the LLM sent and the tool ran with it
 */
record DefaultGuardedToolExecution(
        ToolExecutionRequest toolExecutionRequest,
        ToolExecutionResult result,
        Optional<ToolGuardrailStage> failedStage,
        boolean isResultReplaced,
        Optional<ArgumentsRewriteNote> argumentsRewriteNote)
        implements GuardedToolExecution {

    DefaultGuardedToolExecution {
        ensureNotNull(toolExecutionRequest, "toolExecutionRequest");
        ensureNotNull(result, "result");
        ensureNotNull(failedStage, "failedStage");
        ensureNotNull(argumentsRewriteNote, "argumentsRewriteNote");
    }

    DefaultGuardedToolExecution(GuardedToolExecution.Builder builder) {
        this(
                builder.toolExecutionRequest,
                builder.result,
                Optional.ofNullable(builder.failedStage),
                builder.resultReplaced,
                Optional.ofNullable(builder.argumentsRewriteNoteTemplate)
                        .map(template -> new ArgumentsRewriteNote(template, builder.changedArguments)));
    }

    /**
     * The note goes into the first text content, so that a result with a text keeps its number of contents: some
     * model integrations (the one of the OpenAI Chat Completions API) reject a tool result with more than one content.
     * Those integrations reject a result without text anyway, so the note of such a result is a text content of its
     * own (none when the template has no text of its own: an empty text content is rejected by some providers).
     */
    @Override
    public List<Content> resultContentsForLlm(List<Content> contents) {
        ensureNotNull(contents, "contents");
        return argumentsRewriteNote
                .map(note -> withNote(contents, note))
                .orElse(contents);
    }

    private static List<Content> withNote(List<Content> contents, ArgumentsRewriteNote note) {
        return IntStream.range(0, contents.size())
                .filter(i -> contents.get(i) instanceof TextContent)
                .boxed()
                .findFirst()
                .map(index -> {
                    var updated = new ArrayList<>(contents);
                    updated.set(index, TextContent.from(note.render(((TextContent) contents.get(index)).text())));
                    return List.copyOf(updated);
                })
                .orElseGet(() -> Optional.of(note.render("").strip())
                        .filter(not(String::isEmpty))
                        .map(text -> Stream.concat(Stream.of(TextContent.from(text)), contents.stream())
                                .toList())
                        .orElse(contents));
    }

    /**
     * The note is rendered once, so that every result message of the call gets the same note, also from a template
     * with date and time variables.
     */
    static final class ArgumentsRewriteNote {

        private final PromptTemplate template;
        private final String changedArguments;
        private final UnaryOperator<String> withResult;

        ArgumentsRewriteNote(PromptTemplate template, String changedArguments) {
            this.template = ensureNotNull(template, "template");
            this.changedArguments = ensureNotNull(changedArguments, "changedArguments");
            this.withResult = ArgumentsRewriteNoteTemplates.render(template, changedArguments);
        }

        PromptTemplate template() {
            return template;
        }

        String changedArguments() {
            return changedArguments;
        }

        String render(String resultText) {
            return withResult.apply(resultText);
        }

        /**
         * {@link PromptTemplate} has no {@code equals}, so two notes are equal when their template texts are equal.
         */
        @Override
        public boolean equals(Object o) {
            return (this == o)
                    || ((o instanceof ArgumentsRewriteNote that)
                            && template.template().equals(that.template.template())
                            && changedArguments.equals(that.changedArguments));
        }

        @Override
        public int hashCode() {
            return Objects.hash(template.template(), changedArguments);
        }

        @Override
        public String toString() {
            return "ArgumentsRewriteNote[template=%s, changedArguments=%s]"
                    .formatted(template.template(), changedArguments);
        }
    }
}
