package dev.langchain4j.service;

import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.memory.ChatMemory;
import java.util.List;
import java.util.Objects;

final class ToolResultsInMemory {

    private ToolResultsInMemory() {}

    static List<ToolExecutionResultMessage> toolResultsIn(ChatMemory memory) {
        return memory.messages().stream()
                .filter(ToolExecutionResultMessage.class::isInstance)
                .map(ToolExecutionResultMessage.class::cast)
                .toList();
    }

    static List<String> toolResultTexts(ChatMemory memory) {
        return toolResultsIn(memory).stream()
                .map(ToolExecutionResultMessage::text)
                .toList();
    }

    static List<String> toolResultTexts(ChatMemory memory, String toolName) {
        return toolResultsIn(memory).stream()
                .filter(result -> Objects.equals(result.toolName(), toolName))
                .map(ToolExecutionResultMessage::text)
                .toList();
    }
}
