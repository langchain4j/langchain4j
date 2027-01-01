package dev.langchain4j.internal;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class TypesTest {

    record Person(String name, int age) {}

    private final Json.JsonCodec codec =
            ProviderJson.codec(ProviderJsonSpec.builder().build());

    @Test
    void reads_a_list_of_a_generic_type() {
        List<Person> people = codec.fromJson("[{\"name\":\"Ada\",\"age\":36}]", Types.listOf(Person.class));

        assertThat(people).containsExactly(new Person("Ada", 36));
    }

    @Test
    void reads_a_parameterized_type() {
        Map<String, Person> byName = codec.fromJson(
                "{\"ada\":{\"name\":\"Ada\",\"age\":36}}", Types.parameterized(Map.class, String.class, Person.class));

        assertThat(byName).containsEntry("ada", new Person("Ada", 36));
    }

    @Test
    void equal_parameterized_types_have_the_same_hash_code() {
        Type first = Types.parameterized(Map.class, String.class, Object.class);
        Type second = Types.parameterized(Map.class, String.class, Object.class);

        assertThat(first).isEqualTo(second).hasSameHashCodeAs(second);
    }

    @Test
    void compares_nested_types_by_value() {
        Type first = Types.listOf(Types.listOf(String.class));
        Type second = Types.listOf(Types.listOf(String.class));

        assertThat(first).isEqualTo(second).hasSameHashCodeAs(second);
    }

    @Test
    void distinguishes_different_types_and_null() {
        assertThat(Types.listOf(String.class))
                .isNotEqualTo(Types.listOf(Integer.class))
                .isNotEqualTo(Types.parameterized(Set.class, String.class))
                .isNotEqualTo(null);
    }

    @Test
    void equals_an_anonymous_parameterized_type_with_the_same_declaration_and_arguments() {
        ParameterizedType other = new ParameterizedType() {
            @Override
            public Type[] getActualTypeArguments() {
                return new Type[] {String.class};
            }

            @Override
            public Type getRawType() {
                return List.class;
            }

            @Override
            public Type getOwnerType() {
                return null;
            }
        };

        assertThat(Types.listOf(String.class)).isEqualTo(other);
    }

    @Test
    void agrees_with_reflection_on_equality_and_hash_code() {
        record Holder(List<String> values) {}
        Type reflected = Holder.class.getRecordComponents()[0].getGenericType();
        Type type = Types.listOf(String.class);

        assertThat(type).isEqualTo(reflected).hasSameHashCodeAs(reflected);
        assertThat(reflected).isEqualTo(type);
    }

    @Test
    void does_not_equal_a_type_with_a_non_null_owner() {
        record Holder(Map.Entry<String, Object> entry) {}
        Type reflected = Holder.class.getRecordComponents()[0].getGenericType();

        assertThat(Types.parameterized(Map.Entry.class, String.class, Object.class))
                .isNotEqualTo(reflected);
    }

    @Test
    void renders_the_generic_type_name() {
        assertThat(Types.parameterized(Map.class, String.class, Object.class))
                .hasToString("java.util.Map<java.lang.String, java.lang.Object>");
    }

    @Test
    void does_not_expose_its_argument_array() {
        Type[] arguments = {String.class, Person.class};
        ParameterizedType type = (ParameterizedType) Types.parameterized(Map.class, arguments);

        arguments[0] = Integer.class;
        type.getActualTypeArguments()[0] = Integer.class;

        assertThat(type.getActualTypeArguments()[0]).isEqualTo(String.class);
    }
}
