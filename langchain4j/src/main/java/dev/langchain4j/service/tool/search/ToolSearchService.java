package dev.langchain4j.service.tool.search;

import static dev.langchain4j.agent.tool.SearchBehavior.ALWAYS_VISIBLE;
import static dev.langchain4j.agent.tool.ToolSpecification.METADATA_SEARCH_BEHAVIOR;
import static dev.langchain4j.internal.CompletableFutureUtils.failOnThrow;
import static dev.langchain4j.internal.Utils.copy;
import static dev.langchain4j.internal.Utils.isNullOrEmpty;
import static dev.langchain4j.internal.Utils.merge;
import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;
import static java.util.stream.Collectors.toCollection;
import static java.util.stream.Collectors.toSet;

import dev.langchain4j.Internal;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.service.tool.ToolExecutionResult;
import dev.langchain4j.service.tool.ToolExecutor;
import dev.langchain4j.service.tool.ToolServiceContext;
import org.jspecify.annotations.Nullable;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

/**
 * @since 1.12.0
 */
@Internal
public class ToolSearchService {

    private static final String FOUND_TOOLS_ATTRIBUTE =
            "found_tools"; // do not change, will break backward compatibility!

    private final ToolSearchStrategy strategy;

    public ToolSearchService(ToolSearchStrategy toolSearchStrategy) {
        this.strategy = ensureNotNull(toolSearchStrategy, "toolSearchStrategy");
    }

    /**
     * Returns the strategy this service uses to select and search tools.
     *
     * @since 1.26.0
     */
    public ToolSearchStrategy strategy() {
        return strategy;
    }

    public ToolServiceContext adjust(
            ToolServiceContext toolServiceContext, List<ChatMessage> messages, InvocationContext invocationContext) {
        List<ToolSpecification> toolSearchTools = strategy.getToolSearchTools(invocationContext);
        List<ToolSpecification> availableTools = toolServiceContext.availableTools();
        List<ToolSpecification> effectiveTools = calculateEffectiveTools(toolSearchTools, availableTools, messages);
        List<ToolSpecification> searchableTools = calculateSearchableTools(availableTools, effectiveTools);
        Map<String, ToolExecutor> toolSearchToolExecutors = createExecutors(toolSearchTools, searchableTools);
        return toolServiceContext.toBuilder()
                .effectiveTools(effectiveTools)
                .toolExecutors(merge(toolServiceContext.toolExecutors(), toolSearchToolExecutors))
                .build();
    }

    private List<ToolSpecification> calculateEffectiveTools(
            List<ToolSpecification> toolSearchTools,
            List<ToolSpecification> availableTools,
            List<ChatMessage> messages) {
        List<ToolSpecification> effectiveTools = new ArrayList<>();

        availableTools.forEach(tool -> {
            if (tool.metadata().get(METADATA_SEARCH_BEHAVIOR) == ALWAYS_VISIBLE) {
                effectiveTools.add(tool);
            }
        });

        effectiveTools.addAll(toolSearchTools);

        if (isNullOrEmpty(messages)) {
            return effectiveTools;
        }

        Set<String> toolNamesFoundEarlier = messages.stream()
                .filter(it -> it instanceof ToolExecutionResultMessage)
                .map(it -> (ToolExecutionResultMessage) it)
                // an error result found no tool, also when a tool output guardrail made it one
                .filter(it -> !Boolean.TRUE.equals(it.isError()))
                .map(it -> it.attributes().get(FOUND_TOOLS_ATTRIBUTE))
                .filter(Objects::nonNull)
                .map(it -> (List<String>) it)
                .flatMap(List::stream)
                .collect(toCollection(LinkedHashSet::new));

        if (toolNamesFoundEarlier.isEmpty()) {
            return effectiveTools;
        }

        Map<String, ToolSpecification> toolsByName = new HashMap<>(availableTools.size());
        availableTools.forEach(tool -> toolsByName.put(tool.name(), tool));

        Set<String> effectiveToolNames =
                effectiveTools.stream().map(ToolSpecification::name).collect(toSet());

        toolNamesFoundEarlier.forEach(toolName -> {
            if (effectiveToolNames.contains(toolName)) {
                // already effective (e.g. ALWAYS_VISIBLE), adding it again would duplicate the tool
                return;
            }
            ToolSpecification toolFoundEarlier = toolsByName.get(toolName);
            // the tool names come from the chat memory, so they can refer to tools
            // that are no longer available in the current invocation
            if (toolFoundEarlier != null) {
                effectiveTools.add(toolFoundEarlier);
            }
        });

        return effectiveTools;
    }

    private List<ToolSpecification> calculateSearchableTools(
            List<ToolSpecification> availableTools, List<ToolSpecification> effectiveTools) {
        Set<ToolSpecification> searchableTools = new LinkedHashSet<>(availableTools);
        searchableTools.removeAll(effectiveTools);
        return new ArrayList<>(searchableTools);
    }

    private Map<String, ToolExecutor> createExecutors(
            List<ToolSpecification> toolSearchTools, List<ToolSpecification> searchableTools) {
        Map<String, ToolExecutor> executors = new HashMap<>();
        for (ToolSpecification toolSearchTool : toolSearchTools) {
            executors.put(toolSearchTool.name(), new ToolSearchExecutor(searchableTools));
        }
        return executors;
    }

    public static ToolServiceContext addFoundTools(
            ToolServiceContext toolServiceContext, Collection<ToolExecutionResult> toolResults) {
        Set<String> foundToolNames = new LinkedHashSet<>();
        for (ToolExecutionResult toolResult : toolResults) {
            if (toolResult.isError()) {
                // an error result found no tool, also when a tool output guardrail made it one
                continue;
            }
            Object attribute = toolResult.attributes().get(FOUND_TOOLS_ATTRIBUTE);
            if (attribute instanceof List<?> foundToolNamesList) {
                foundToolNames.addAll((List<String>) foundToolNamesList);
            }
        }
        if (foundToolNames.isEmpty()) {
            return toolServiceContext;
        }

        Set<String> effectiveToolNames = toolServiceContext.effectiveTools().stream()
                .map(ToolSpecification::name)
                .collect(toSet());

        Map<String, ToolSpecification> availableToolsByName =
                new HashMap<>(toolServiceContext.availableTools().size());
        toolServiceContext.availableTools().forEach(tool -> availableToolsByName.put(tool.name(), tool));

        List<ToolSpecification> foundTools = new ArrayList<>();
        for (String foundToolName : foundToolNames) {
            if (effectiveToolNames.contains(foundToolName)) {
                continue;
            }
            ToolSpecification foundTool = availableToolsByName.get(foundToolName);
            if (foundTool == null) {
                throw new IllegalArgumentException("No tool with name '%s' exists".formatted(foundToolName));
            }
            foundTools.add(foundTool);
        }

        if (foundTools.isEmpty()) {
            return toolServiceContext;
        }

        return toolServiceContext.toBuilder()
                .effectiveTools(merge(toolServiceContext.effectiveTools(), foundTools))
                .build();
    }

    /**
     * Whether a tool executor is the executor of a tool search tool of this service, whose calls only search for
     * tools: a tool call policy does not decide about them.
     *
     * @param toolExecutor the executor of a tool; may be {@code null}
     * @return {@code true} if it executes a tool search tool
     * @since 1.25.0
     */
    public boolean isToolSearchExecutor(@Nullable ToolExecutor toolExecutor) {
        return toolExecutor instanceof ToolSearchExecutor searchExecutor && searchExecutor.owner() == this;
    }

    private class ToolSearchExecutor implements ToolExecutor {

        private final List<ToolSpecification> searchableTools;

        private ToolSearchExecutor(List<ToolSpecification> searchableTools) {
            this.searchableTools = copy(searchableTools);
        }

        private ToolSearchService owner() {
            return ToolSearchService.this;
        }

        @Override
        public ToolExecutionResult executeWithContext(ToolExecutionRequest request, InvocationContext context) {
            ToolSearchRequest toolSearchRequest = ToolSearchRequest.builder()
                    .toolExecutionRequest(request)
                    .searchableTools(searchableTools)
                    .invocationContext(context)
                    .build();

            ToolSearchResult toolSearchResult = strategy.search(toolSearchRequest);

            return ToolExecutionResult.builder()
                    .result(toolSearchResult)
                    .resultText(toolSearchResult.toolResultMessageText())
                    .attributes(Map.of(FOUND_TOOLS_ATTRIBUTE, toolSearchResult.foundToolNames()))
                    .build();
        }

        @Override
        public CompletableFuture<ToolExecutionResult> executeAsync(
                ToolExecutionRequest request, InvocationContext context) {
            // Search runs synchronously here. Callers must dispatch this method on the tool executor.
            return failOnThrow(() -> CompletableFuture.completedFuture(executeWithContext(request, context)));
        }

        @Override
        public String execute(ToolExecutionRequest request, Object memoryId) {
            throw new IllegalStateException("executeWithContext must be called instead");
        }
    }
}
