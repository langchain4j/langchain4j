package dev.langchain4j.agentic.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agentic.agent.AgentInvocationException;
import dev.langchain4j.agentic.planner.AgentArgument;
import dev.langchain4j.agentic.scope.DefaultAgenticScope;
import dev.langchain4j.internal.Json;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class AgentUtilTest {

    static class DescribedArguments {
        void invoke(@P(name = "query", description = "Text to search for") String query) {}
    }

    record Address(String street, String city) {}

    record Person(String name, int age, Address address) {}

    enum Category {
        LEGAL,
        MEDICAL
    }

    @Test
    void should_pass_string_argument_as_is() throws Exception {
        DefaultAgenticScope scope = DefaultAgenticScope.ephemeralAgenticScope();
        scope.writeState("name", "Alice");

        AgentInvocationArguments args =
                AgentUtil.agentInvocationArguments(scope, List.of(new AgentArgument(String.class, "name")));

        assertThat(args.positionalArgs()[0]).isEqualTo("Alice");
    }

    @Test
    void should_deserialize_json_string_to_custom_object() throws Exception {
        DefaultAgenticScope scope = DefaultAgenticScope.ephemeralAgenticScope();
        scope.writeState(
                "person", "{\"name\":\"Alice\",\"age\":30,\"address\":{\"street\":\"Main St\",\"city\":\"NY\"}}");

        AgentInvocationArguments args =
                AgentUtil.agentInvocationArguments(scope, List.of(new AgentArgument(Person.class, "person")));

        Person person = (Person) args.positionalArgs()[0];
        assertThat(person.name()).isEqualTo("Alice");
        assertThat(person.age()).isEqualTo(30);
        assertThat(person.address().city()).isEqualTo("NY");
    }

    @Test
    void should_pass_custom_object_directly_when_already_correct_type() throws Exception {
        DefaultAgenticScope scope = DefaultAgenticScope.ephemeralAgenticScope();
        Person alice = new Person("Alice", 30, new Address("Main St", "NY"));
        scope.writeState("person", alice);

        AgentInvocationArguments args =
                AgentUtil.agentInvocationArguments(scope, List.of(new AgentArgument(Person.class, "person")));

        assertThat(args.positionalArgs()[0]).isSameAs(alice);
    }

    @Test
    void should_coerce_string_to_integer() throws Exception {
        DefaultAgenticScope scope = DefaultAgenticScope.ephemeralAgenticScope();
        scope.writeState("count", "42");

        AgentInvocationArguments args =
                AgentUtil.agentInvocationArguments(scope, List.of(new AgentArgument(Integer.class, "count")));

        assertThat(args.positionalArgs()[0]).isEqualTo(42);
    }

    @Test
    void should_coerce_string_to_boolean() throws Exception {
        DefaultAgenticScope scope = DefaultAgenticScope.ephemeralAgenticScope();
        scope.writeState("flag", "true");

        AgentInvocationArguments args =
                AgentUtil.agentInvocationArguments(scope, List.of(new AgentArgument(Boolean.class, "flag")));

        assertThat(args.positionalArgs()[0]).isEqualTo(true);
    }

    @Test
    void should_coerce_boolean_to_string() throws Exception {
        should_coerce_json_value_to_string(Boolean.TRUE);
    }

    @Test
    void should_coerce_list_to_string() throws Exception {
        should_coerce_json_value_to_string(List.of("cats", "dogs"));
    }

    @Test
    void should_coerce_map_to_string() throws Exception {
        should_coerce_json_value_to_string(Map.of("title", "cats", "pages", 3));
    }

    private void should_coerce_json_value_to_string(Object value) throws Exception {
        DefaultAgenticScope scope = DefaultAgenticScope.ephemeralAgenticScope();
        scope.writeState("topic", value);

        AgentInvocationArguments args =
                AgentUtil.agentInvocationArguments(scope, List.of(new AgentArgument(String.class, "topic")));

        assertThat(args.positionalArgs()[0]).isEqualTo(Json.toJson(value));
    }

    @Test
    void should_coerce_integer_to_string() throws Exception {
        DefaultAgenticScope scope = DefaultAgenticScope.ephemeralAgenticScope();
        scope.writeState("count", 12);

        AgentInvocationArguments args =
                AgentUtil.agentInvocationArguments(scope, List.of(new AgentArgument(String.class, "count")));

        assertThat(args.positionalArgs()[0]).isEqualTo("12");
    }

    @Test
    void should_coerce_integer_to_short() throws Exception {
        DefaultAgenticScope scope = DefaultAgenticScope.ephemeralAgenticScope();
        scope.writeState("count", 42);

        AgentInvocationArguments args =
                AgentUtil.agentInvocationArguments(scope, List.of(new AgentArgument(short.class, "count")));

        assertThat(args.positionalArgs()[0]).isEqualTo((short) 42);
    }

    @Test
    void should_coerce_integer_to_byte() throws Exception {
        DefaultAgenticScope scope = DefaultAgenticScope.ephemeralAgenticScope();
        scope.writeState("count", 42);

        AgentInvocationArguments args =
                AgentUtil.agentInvocationArguments(scope, List.of(new AgentArgument(byte.class, "count")));

        assertThat(args.positionalArgs()[0]).isEqualTo((byte) 42);
    }

    @Test
    void should_coerce_string_to_enum() throws Exception {
        DefaultAgenticScope scope = DefaultAgenticScope.ephemeralAgenticScope();
        scope.writeState("category", "LEGAL");

        AgentInvocationArguments args =
                AgentUtil.agentInvocationArguments(scope, List.of(new AgentArgument(Category.class, "category")));

        assertThat(args.positionalArgs()[0]).isEqualTo(Category.LEGAL);
    }

    @Test
    void should_coerce_string_to_enum_ignoring_case_and_surrounding_whitespace() throws Exception {
        DefaultAgenticScope scope = DefaultAgenticScope.ephemeralAgenticScope();
        scope.writeState("category", " medical ");

        AgentInvocationArguments args =
                AgentUtil.agentInvocationArguments(scope, List.of(new AgentArgument(Category.class, "category")));

        assertThat(args.positionalArgs()[0]).isEqualTo(Category.MEDICAL);
    }

    @Test
    void should_still_read_json_string_as_enum() throws Exception {
        DefaultAgenticScope scope = DefaultAgenticScope.ephemeralAgenticScope();
        scope.writeState("category", "\"LEGAL\"");

        AgentInvocationArguments args =
                AgentUtil.agentInvocationArguments(scope, List.of(new AgentArgument(Category.class, "category")));

        assertThat(args.positionalArgs()[0]).isEqualTo(Category.LEGAL);
    }

    @ParameterizedTest
    @ValueSource(strings = {"SPORTS", "\"SPORTS\""})
    void should_list_the_enum_constants_when_string_is_not_one_of_them(String value) {
        DefaultAgenticScope scope = DefaultAgenticScope.ephemeralAgenticScope();
        scope.writeState("category", value);

        assertThatThrownBy(() -> AgentUtil.agentInvocationArguments(
                        scope, List.of(new AgentArgument(Category.class, "category"))))
                .isInstanceOf(AgentInvocationException.class)
                .hasMessage("Cannot read agent argument 'category' as " + Category.class.getName()
                        + ". It must be the name of one of its constants: LEGAL, MEDICAL.");
    }

    @Test
    void should_throw_when_json_string_is_invalid_for_target_type() {
        DefaultAgenticScope scope = DefaultAgenticScope.ephemeralAgenticScope();
        scope.writeState("person", "not-valid-json");

        assertThatThrownBy(() ->
                        AgentUtil.agentInvocationArguments(scope, List.of(new AgentArgument(Person.class, "person"))))
                .isInstanceOf(AgentInvocationException.class);
    }

    @Test
    void should_preserve_parameter_description_for_agent_planner() throws Exception {
        Method method = DescribedArguments.class.getDeclaredMethod("invoke", String.class);

        AgentArgument argument = AgentUtil.argumentFromParameter(method.getParameters()[0]);

        assertThat(argument.name()).isEqualTo("query");
        assertThat(argument.description()).isEqualTo("Text to search for");
    }
}
