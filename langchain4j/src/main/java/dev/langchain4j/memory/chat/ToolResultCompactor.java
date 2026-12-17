package dev.langchain4j.memory.chat;

import dev.langchain4j.Experimental;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Clears old tool execution results to reclaim context window space before
 * the chat memory's eviction strategy removes whole messages.
 * <p>
 * When enabled on a {@link TokenWindowChatMemory} or {@link MessageWindowChatMemory},
 * the compactor replaces the contents of older {@link ToolExecutionResultMessage}s
 * with a short placeholder text, keeping the messages in place so that tool
 * call / result pairs remain structurally valid for LLM providers that require them.
 * <p>
 * Example usage:
 * <pre>{@code
 * ToolResultCompactor compactor = ToolResultCompactor.builder()
 *     .keepLastResults(5)
 *     .placeholder("[cleared]")
 *     .excludeToolNames("get_user_profile")
 *     .build();
 *
 * TokenWindowChatMemory memory = TokenWindowChatMemory.builder()
 *     .maxTokens(4000, tokenEstimator)
 *     .toolResultCompactor(compactor)
 *     .build();
 * }</pre>
 *
 * @since 1.27.0
 */
@Experimental
public class ToolResultCompactor {

    static final String DEFAULT_PLACEHOLDER = "[tool result cleared]";

    private final int keepLastResults;
    private final String placeholder;
    private final Predicate<String> excludeToolName;

    private ToolResultCompactor(Builder builder) {
        this.keepLastResults = builder.keepLastResults;
        this.placeholder = builder.placeholder != null ? builder.placeholder : DEFAULT_PLACEHOLDER;
        this.excludeToolName = builder.excludeToolName != null ? builder.excludeToolName : name -> false;
    }

    /**
     * Compacts tool results in the given message list in place.
     * Replaces the contents of older {@link ToolExecutionResultMessage}s with the
     * placeholder, keeping the last {@code keepLastResults} results intact.
     * Tool results whose tool name matches the exclude predicate are never compacted.
     *
     * @param messages the message list to compact (modified in place)
     * @return the number of tool results that were compacted
     */
    public int compact(List<ChatMessage> messages) {
        List<Integer> toolResultIndices = new ArrayList<>();
        for (int i = 0; i < messages.size(); i++) {
            if (messages.get(i) instanceof ToolExecutionResultMessage) {
                toolResultIndices.add(i);
            }
        }

        if (toolResultIndices.size() <= keepLastResults) {
            return 0;
        }

        int compacted = 0;
        int compactUpTo = toolResultIndices.size() - keepLastResults;
        for (int i = 0; i < compactUpTo; i++) {
            int idx = toolResultIndices.get(i);
            ToolExecutionResultMessage original = (ToolExecutionResultMessage) messages.get(idx);

            if (original.toolName() != null && excludeToolName.test(original.toolName())) {
                continue;
            }

            if (isAlreadyCompacted(original)) {
                continue;
            }

            ToolExecutionResultMessage compactedMsg = ToolExecutionResultMessage.builder()
                    .id(original.id())
                    .toolName(original.toolName())
                    .text(placeholder)
                    .isError(original.isError())
                    .attributes(original.attributes())
                    .build();
            messages.set(idx, compactedMsg);
            compacted++;
        }

        return compacted;
    }

    private boolean isAlreadyCompacted(ToolExecutionResultMessage msg) {
        return msg.hasSingleText() && placeholder.equals(msg.text());
    }

    public static Builder builder() {
        return new Builder();
    }

    public static class Builder {

        private int keepLastResults = 3;
        private String placeholder;
        private Predicate<String> excludeToolName;

        /**
         * @param keepLastResults the number of most recent tool results to keep intact.
         *                        Default: 3.
         * @return builder
         */
        public Builder keepLastResults(int keepLastResults) {
            if (keepLastResults < 0) {
                throw new IllegalArgumentException("keepLastResults must be >= 0");
            }
            this.keepLastResults = keepLastResults;
            return this;
        }

        /**
         * @param placeholder the text that replaces compacted tool results.
         *                    Default: "[tool result cleared]".
         * @return builder
         */
        public Builder placeholder(String placeholder) {
            this.placeholder = placeholder;
            return this;
        }

        /**
         * @param excludeToolName a predicate that returns {@code true} for tool names
         *                        whose results should never be compacted.
         * @return builder
         */
        public Builder excludeToolName(Predicate<String> excludeToolName) {
            this.excludeToolName = excludeToolName;
            return this;
        }

        /**
         * Convenience method: exclude specific tool names from compaction.
         *
         * @param toolNames tool names to exclude
         * @return builder
         */
        public Builder excludeToolNames(String... toolNames) {
            Set<String> excluded = Set.of(toolNames);
            this.excludeToolName = excluded::contains;
            return this;
        }

        public ToolResultCompactor build() {
            return new ToolResultCompactor(this);
        }
    }
}
