package dev.langchain4j.agentic.patterns.internal;

import dev.langchain4j.Internal;
import dev.langchain4j.agentic.planner.AgentArgument;
import dev.langchain4j.agentic.planner.AgentInstance;
import dev.langchain4j.data.message.Content;
import dev.langchain4j.internal.Json;
import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * What the planners that decide with a decision model send to it.
 */
@Internal
public final class DecisionInputs {

    private DecisionInputs() {}

    /**
     * @return the names of the arguments of the given planner agent that its caller gives it, which are the input of
     *         its decisions: the ones provided by the framework, like {@code @MemoryId}, are not part of it
     */
    public static List<String> keys(AgentInstance plannerAgent) {
        return plannerAgent.arguments().stream()
                .map(AgentArgument::name)
                .filter(name -> !name.startsWith("@"))
                .toList();
    }

    /**
     * @return the given value as the decision model accepts it: a plain value is sent as it is, any other object is
     *         converted to maps and lists through a JSON round trip
     */
    public static Object plainValue(Object value) {
        return isPlain(value) ? value : Json.fromJson(Json.toJson(value), Object.class);
    }

    private static boolean isPlain(Object value) {
        if (value == null
                || value instanceof String
                || value instanceof Number
                || value instanceof Boolean
                || value instanceof Content) {
            return true;
        }
        if (value instanceof Map<?, ?> map) {
            return map.values().stream().allMatch(DecisionInputs::isPlain);
        }
        return value instanceof Collection<?> collection && collection.stream().allMatch(DecisionInputs::isPlain);
    }
}
