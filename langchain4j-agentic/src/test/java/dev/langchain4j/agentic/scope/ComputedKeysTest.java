package dev.langchain4j.agentic.scope;

import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.agentic.internal.AgentUtil;
import dev.langchain4j.agentic.internal.AsyncResponse;
import dev.langchain4j.agentic.planner.AgentArgument;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * A value that an agent of a planner computed is removed by the next invocation of that planner, unless something else
 * wrote that key since, also through the map returned by {@link AgenticScope#state()}.
 */
class ComputedKeysTest {

    private static final String PLANNER = "planner";

    private static DefaultAgenticScope scopeWithAComputedValue() {
        DefaultAgenticScope scope = new DefaultAgenticScope("memory", DefaultAgenticScope.Kind.PERSISTENT);
        scope.writeState("input", "input");
        scope.settleState("key", "computed");
        scope.recordComputedKey(PLANNER, "key");
        return scope;
    }

    private static Arguments operation(String name, Consumer<Map<String, Object>> operation) {
        return Arguments.of(name, operation);
    }

    static Stream<Arguments> writing() {
        return Stream.of(
                operation("put", state -> state.put("key", "written")),
                operation("putAll", state -> state.putAll(Map.of("key", "written"))),
                operation("putIfAbsent", state -> {
                    state.remove("key");
                    state.putIfAbsent("key", "written");
                }),
                operation("computeIfAbsent", state -> {
                    state.remove("key");
                    state.computeIfAbsent("key", key -> "written");
                }),
                operation("computeIfPresent", state -> state.computeIfPresent("key", (key, value) -> "written")),
                operation("compute", state -> state.compute("key", (key, value) -> "written")),
                operation("merge", state -> state.merge("key", "written", (value, other) -> other)),
                operation("merge of an absent key", state -> {
                    state.remove("key");
                    state.merge("key", "written", (value, other) -> other);
                }),
                operation("replace", state -> state.replace("key", "written")),
                operation("replace of a value", state -> state.replace("key", "computed", "written")),
                operation("replaceAll", state -> state.replaceAll((key, value) -> "written")),
                operation("setValue", state -> state.entrySet().forEach(entry -> entry.setValue("written"))));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource
    void writing(String name, Consumer<Map<String, Object>> operation) {
        DefaultAgenticScope scope = scopeWithAComputedValue();

        operation.accept(scope.state());
        Object written = scope.readState("key");
        scope.forgetComputedKeys(PLANNER);

        assertThat(written).isNotNull();
        assertThat(scope.readState("key")).isEqualTo(written);
    }

    static Stream<Arguments> notWriting() {
        return Stream.of(
                operation("get", state -> state.get("key")),
                // nothing tells it from the value that was there: writeState does
                operation("put of the same value", state -> state.put("key", state.get("key"))),
                operation("iteration", state -> state.forEach((key, value) -> {})),
                operation("copy", HashMap::new),
                operation("put of another key", state -> state.put("other", "written")),
                operation("putIfAbsent", state -> state.putIfAbsent("key", "written")),
                operation("computeIfAbsent", state -> state.computeIfAbsent("key", key -> "written")),
                operation("replace of another value", state -> state.replace("key", "other", "written")));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource
    void notWriting(String name, Consumer<Map<String, Object>> operation) {
        DefaultAgenticScope scope = scopeWithAComputedValue();

        operation.accept(scope.state());
        assertThat(scope.readState("key")).isEqualTo("computed");
        scope.forgetComputedKeys(PLANNER);

        assertThat(scope.hasState("key")).isFalse();
        assertThat(scope.readState("input")).isEqualTo("input");
    }

    @Test
    void writing_the_same_value_with_write_state() {
        DefaultAgenticScope scope = scopeWithAComputedValue();

        scope.writeState("key", scope.readState("key"));
        scope.forgetComputedKeys(PLANNER);

        assertThat(scope.readState("key")).isEqualTo("computed");
    }

    /** The root agent of a system that was given no name has no id. */
    @Test
    void value_computed_by_a_planner_agent_without_an_id_is_removed_too() {
        DefaultAgenticScope scope = new DefaultAgenticScope("memory", DefaultAgenticScope.Kind.PERSISTENT);
        scope.settleState("key", "computed");
        scope.recordComputedKey(null, "key");

        scope.forgetComputedKeys(PLANNER);
        assertThat(scope.readState("key")).isEqualTo("computed");
        scope.forgetComputedKeys(null);

        assertThat(scope.hasState("key")).isFalse();
    }

    @Test
    void result_of_an_asynchronous_agent_is_the_computed_value() {
        CompletableFuture<Object> result = new CompletableFuture<>();
        AsyncResponse<Object> response = new AsyncResponse<>(result::join);
        DefaultAgenticScope scope = new DefaultAgenticScope("memory", DefaultAgenticScope.Kind.PERSISTENT);
        scope.settleState("key", response);
        scope.recordComputedKey(PLANNER, "key");

        result.complete("computed");
        assertThat(scope.readState("key")).isEqualTo("computed");
        scope.forgetComputedKeys(PLANNER);

        assertThat(scope.hasState("key")).isFalse();
    }

    @Test
    void computed_value_converted_to_the_type_that_an_agent_reads_is_still_the_computed_one() {
        DefaultAgenticScope scope = new DefaultAgenticScope("memory", DefaultAgenticScope.Kind.PERSISTENT);
        scope.settleState("key", "42");
        scope.recordComputedKey(PLANNER, "key");

        Object[] arguments = AgentUtil.agentInvocationArguments(
                        scope, List.of(new AgentArgument(Integer.class, "key")))
                .positionalArgs();
        assertThat(arguments).containsExactly(42);
        assertThat(scope.readState("key")).isEqualTo(42);
        scope.forgetComputedKeys(PLANNER);

        assertThat(scope.hasState("key")).isFalse();
    }

    private static DefaultAgenticScope savedAndLoaded(DefaultAgenticScope scope) {
        DefaultAgenticScope loaded = AgenticScopeSerializer.fromJson(AgenticScopeSerializer.toJson(scope));
        loaded.attach(new AgenticScopeRegistry("agent"));
        return loaded;
    }

    @Test
    void computed_value_of_a_loaded_scope() {
        DefaultAgenticScope loaded = savedAndLoaded(scopeWithAComputedValue());

        loaded.forgetComputedKeys(PLANNER);

        assertThat(loaded.state()).containsOnlyKeys("input");
    }

    @Test
    void computed_keys_of_a_loaded_scope_are_saved_again_before_an_agentic_system_takes_it() {
        DefaultAgenticScope notAttached =
                AgenticScopeSerializer.fromJson(AgenticScopeSerializer.toJson(scopeWithAComputedValue()));

        DefaultAgenticScope loaded = savedAndLoaded(notAttached);
        loaded.forgetComputedKeys(PLANNER);

        assertThat(loaded.state()).containsOnlyKeys("input");
    }

    @Test
    void writing_to_the_state_before_the_scope_is_saved_or_after_it_is_loaded() {
        DefaultAgenticScope writtenBefore = scopeWithAComputedValue();
        writtenBefore.state().put("key", "written");
        DefaultAgenticScope loaded = savedAndLoaded(writtenBefore);
        loaded.forgetComputedKeys(PLANNER);
        assertThat(loaded.readState("key")).isEqualTo("written");

        DefaultAgenticScope writtenAfter = savedAndLoaded(scopeWithAComputedValue());
        writtenAfter.state().put("key", "written");
        writtenAfter.forgetComputedKeys(PLANNER);
        assertThat(writtenAfter.readState("key")).isEqualTo("written");
    }

    @Test
    void computed_keys_are_saved_with_the_scope_and_are_not_in_its_state() {
        DefaultAgenticScope scope = scopeWithAComputedValue();
        assertThat(scope.state()).containsOnlyKeys("input", "key");

        DefaultAgenticScope loaded = savedAndLoaded(scope);
        assertThat(loaded.state()).containsOnlyKeys("input", "key");
        // also after the keys of another planner were recorded and one was written again
        loaded.recordComputedKey("another", "key");
        loaded.recordComputedKey("another", "input");
        loaded.writeState("input", "new input");
        loaded.forgetComputedKeys(PLANNER);
        loaded.forgetComputedKeys("another");

        assertThat(loaded.state()).containsOnlyKeys("input");
    }

    @Test
    void scope_without_computed_keys_is_saved_without_them() {
        DefaultAgenticScope scope = scopeWithAComputedValue();
        assertThat(AgenticScopeSerializer.toJson(scope)).contains("computedKeys");

        scope.forgetComputedKeys(PLANNER);

        assertThat(AgenticScopeSerializer.toJson(scope)).doesNotContain("computedKeys");
    }

    @Test
    void value_of_the_state_is_never_taken_for_the_names_of_the_computed_keys() {
        DefaultAgenticScope scope = new DefaultAgenticScope("memory", DefaultAgenticScope.Kind.PERSISTENT);
        scope.writeState("kept", "kept");
        scope.writeState("__computed_" + PLANNER, List.of("kept"));

        scope.forgetComputedKeys(PLANNER);

        assertThat(scope.state()).containsOnlyKeys("kept", "__computed_" + PLANNER);
    }
}
