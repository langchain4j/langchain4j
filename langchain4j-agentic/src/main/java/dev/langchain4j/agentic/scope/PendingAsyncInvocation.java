package dev.langchain4j.agentic.scope;

import static com.fasterxml.jackson.annotation.JsonInclude.Include.NON_DEFAULT;
import static com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import dev.langchain4j.Internal;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.UnaryOperator;

/**
 * The invocation of an asynchronous agent that did not complete yet. An {@link AgenticScope} keeps one for each such
 * agent and saves it with its state, since the response of the agent is not part of a saved scope: a root call
 * resuming on a scope that lost that response invokes the agent again from this record, wherever the agent is in the
 * agentic system and whichever call submitted it.
 *
 * @param id the id of this invocation, which it keeps when it is made again
 * @param targetAgentId the id of the agent to invoke again, as it is found in the tree of the agentic system. For
 *        an instance of a parallel mapper, which is not in that tree, it is the id of the agent that the mapper
 *        invokes for each item
 * @param agentId the id that the invocation had
 * @param agentName the name that the invocation had
 * @param outputKey the key that the agent writes its result to, or {@code null} when it has none
 * @param arguments the arguments of the invocation, by name, so that the agent runs again on what it was first given
 *        instead of what the scope holds when it is invoked again, or {@code null} for an agent whose input is the
 *        whole state of the scope, which is read again
 * @param compensated whether the tools that the agent executes take part in the cross-agent compensation, as the
 *        invocation of the agentic system that submitted the agent decided: it is invoked again in the same way,
 *        by the root agent, which could not tell it for an agent of a system nested in it. Absent from the saved
 *        scope when false
 * @param order the position of this invocation among the ones that were pending in its scope when it was submitted,
 *        see {@link DefaultAgenticScope#nextAsyncInvocationOrder()}: the invocations that a scope lost are made again
 *        in this order
 */
@Internal
@JsonInclude(NON_NULL)
public record PendingAsyncInvocation(
        @JsonProperty("id") String id,
        @JsonProperty("targetAgentId") String targetAgentId,
        @JsonProperty("agentId") String agentId,
        @JsonProperty("agentName") String agentName,
        @JsonProperty("outputKey") String outputKey,
        @JsonProperty("arguments") Map<String, Object> arguments,
        @JsonProperty("compensated") @JsonInclude(NON_DEFAULT) boolean compensated,
        @JsonProperty("order") long order) {

    /**
     * @return whether the agent writes its result to the scope
     */
    public boolean hasOutputKey() {
        return outputKey != null && !outputKey.isBlank();
    }

    /**
     * @return what the scope keeps this invocation under: its output key, since an invocation made later with the same
     *         one takes its place there, so that the result of this one is not written anymore, or its id when it has
     *         none, since the invocations of such an agent that overlap, as in a loop, are independent of each other
     */
    public String key() {
        return hasOutputKey() ? outputKey : id;
    }

    /**
     * @return this invocation without the arguments that cannot be saved with a scope, which are read from the scope
     *         when the agent is invoked again
     */
    PendingAsyncInvocation persistable() {
        if (arguments == null) {
            return this;
        }
        Map<String, Object> persistable = new LinkedHashMap<>();
        arguments.forEach((name, value) -> {
            if (DefaultAgenticScope.isSerializable(value)) {
                persistable.put(name, value);
            }
        });
        return new PendingAsyncInvocation(id, targetAgentId, agentId, agentName, outputKey, persistable, compensated, order);
    }

    /**
     * @return this invocation with each of its arguments replaced by the one that the given converter returns
     */
    PendingAsyncInvocation withArguments(UnaryOperator<Object> converter) {
        if (arguments == null) {
            return this;
        }
        Map<String, Object> converted = new LinkedHashMap<>();
        arguments.forEach((name, value) -> converted.put(name, converter.apply(value)));
        return new PendingAsyncInvocation(id, targetAgentId, agentId, agentName, outputKey, converted, compensated, order);
    }

    /**
     * @return this invocation with the given memory id as each of its arguments read from the given keys, under which
     *         a call of the root agent writes the memory id of its scope
     */
    PendingAsyncInvocation withMemoryId(Set<String> memoryIdKeys, Object memoryId) {
        if (arguments == null || memoryIdKeys.stream().noneMatch(arguments::containsKey)) {
            return this;
        }
        Map<String, Object> replaced = new LinkedHashMap<>(arguments);
        memoryIdKeys.forEach(key -> replaced.computeIfPresent(key, (name, value) -> memoryId));
        return new PendingAsyncInvocation(id, targetAgentId, agentId, agentName, outputKey, replaced, compensated, order);
    }
}
