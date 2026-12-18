package dev.langchain4j.agentic.scope;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.CustomMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The messages that an {@link AgenticScope} keeps, without the attributes that could not be read back from a saved
 * scope. A model provider can attach to its messages values of types of its own, which are not registered with the
 * {@link AgenticScopeSerializer}: a scope holding one is saved, and then fails to load.
 */
final class PersistableMessages {

    private static final Logger LOG = LoggerFactory.getLogger(PersistableMessages.class);

    /** The attributes reported so far, so that each one is reported once and not for every message that has it. */
    private static final Set<String> REPORTED = ConcurrentHashMap.newKeySet();

    private PersistableMessages() {}

    static List<ChatMessage> persistable(List<ChatMessage> messages) {
        return messages.stream().map(PersistableMessages::persistable).toList();
    }

    /**
     * @return the given message, or a copy of it without the attributes that cannot be read back, if it has any
     */
    static ChatMessage persistable(ChatMessage message) {
        Map<String, Object> attributes = attributes(message);
        Map<String, Object> kept = new HashMap<>();
        attributes.forEach((name, value) -> {
            if (canBeReadBack(message, name, value)) {
                kept.put(name, value);
            } else if (REPORTED.add(message.type() + " " + name + " " + value.getClass().getName())) {
                LOG.warn(
                        "The attribute '{}' of a message of type {} holds a {}, which cannot be read back from a saved"
                                + " AgenticScope: the messages are kept in the AgenticScope without it. Register its"
                                + " type with the AgenticScopeSerializer to keep it.",
                        name,
                        message.type(),
                        value.getClass().getName());
            }
        });
        return kept.size() == attributes.size() ? message : withAttributes(message, kept);
    }

    /**
     * Takes the message with that attribute alone through the serializer, which is the only one to know the types
     * that the application registered. A number is one of them unless it is of a type of the language, like an
     * {@code Integer} or a {@code Double}: a provider can have its own, and the JDK has some that are not values.
     */
    private static boolean canBeReadBack(ChatMessage message, String name, Object value) {
        if (value == null
                || value instanceof String
                || value instanceof Boolean
                || (value instanceof Number && value.getClass().getPackageName().equals("java.lang"))) {
            return true;
        }
        DefaultAgenticScope scratchScope = DefaultAgenticScope.ephemeralAgenticScope();
        scratchScope
                .context()
                .add(new DefaultAgenticScope.AgentMessage("", "", withAttributes(message, Map.of(name, value))));
        try {
            AgenticScopeSerializer.fromJson(AgenticScopeSerializer.toJson(scratchScope));
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static Map<String, Object> attributes(ChatMessage message) {
        if (message instanceof AiMessage aiMessage) {
            return aiMessage.attributes();
        }
        if (message instanceof UserMessage userMessage) {
            return userMessage.attributes();
        }
        if (message instanceof ToolExecutionResultMessage toolExecutionResultMessage) {
            return toolExecutionResultMessage.attributes();
        }
        if (message instanceof SystemMessage systemMessage) {
            return systemMessage.attributes();
        }
        if (message instanceof CustomMessage customMessage) {
            return customMessage.attributes();
        }
        return Map.of();
    }

    private static ChatMessage withAttributes(ChatMessage message, Map<String, Object> attributes) {
        if (message instanceof AiMessage aiMessage) {
            return aiMessage.toBuilder().attributes(attributes).build();
        }
        if (message instanceof UserMessage userMessage) {
            return userMessage.toBuilder().attributes(attributes).build();
        }
        if (message instanceof ToolExecutionResultMessage toolExecutionResultMessage) {
            return toolExecutionResultMessage.toBuilder().attributes(attributes).build();
        }
        if (message instanceof SystemMessage systemMessage) {
            return systemMessage.toBuilder().attributes(attributes).build();
        }
        return CustomMessage.from(attributes);
    }
}
