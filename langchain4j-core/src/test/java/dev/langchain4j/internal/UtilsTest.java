package dev.langchain4j.internal;

import static dev.langchain4j.internal.Utils.getAnnotatedMethod;
import static dev.langchain4j.internal.Utils.merge;
import static dev.langchain4j.internal.Utils.quoted;
import static dev.langchain4j.internal.Utils.toStringValueMap;
import static java.lang.annotation.ElementType.METHOD;
import static java.lang.annotation.RetentionPolicy.RUNTIME;
import static java.util.Arrays.asList;
import static java.util.Collections.emptyList;
import static java.util.Collections.emptyMap;
import static java.util.Collections.emptySet;
import static java.util.Collections.singletonList;
import static java.util.Collections.singletonMap;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.assertj.core.api.Assertions.assertThatNoException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.entry;

import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.annotation.Retention;
import java.lang.annotation.Target;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.GZIPOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

@SuppressWarnings({"ObviousNullCheck", "ConstantValue"})
class UtilsTest {

    @Test
    void get_or_default() {
        assertThat(Utils.getOrDefault("foo", "bar")).isEqualTo("foo");
        assertThat(Utils.getOrDefault(null, "bar")).isEqualTo("bar");

        assertThat(Utils.getOrDefault("foo", () -> "bar")).isEqualTo("foo");
        assertThat(Utils.getOrDefault(null, () -> "bar")).isEqualTo("bar");
    }

    @Test
    void get_or_default_list() {
        List<Integer> nullList = null;
        List<Integer> emptyList = List.of();
        List<Integer> list1 = List.of(1);
        List<Integer> list2 = List.of(2);

        assertThat(Utils.getOrDefault(nullList, nullList)).isSameAs(nullList);
        assertThat(Utils.getOrDefault(nullList, emptyList)).isSameAs(emptyList);

        assertThat(Utils.getOrDefault(emptyList, nullList)).isSameAs(nullList);
        assertThat(Utils.getOrDefault(emptyList, emptyList)).isSameAs(emptyList);

        assertThat(Utils.getOrDefault(nullList, list1)).isSameAs(list1);
        assertThat(Utils.getOrDefault(emptyList, list1)).isSameAs(list1);

        assertThat(Utils.getOrDefault(list1, list2)).isSameAs(list1).isNotSameAs(list2);
    }

    @Test
    void get_or_default_map() {
        Map<String, String> nullMap = null;
        Map<String, String> emptyMap = Map.of();
        Map<String, String> map1 = Map.of("one", "1");
        Map<String, String> map2 = Map.of("two", "2");

        assertThat(Utils.getOrDefault(nullMap, nullMap)).isSameAs(nullMap);
        assertThat(Utils.getOrDefault(nullMap, emptyMap)).isSameAs(emptyMap);

        assertThat(Utils.getOrDefault(emptyMap, nullMap)).isSameAs(nullMap);
        assertThat(Utils.getOrDefault(emptyMap, emptyMap)).isSameAs(emptyMap);

        assertThat(Utils.getOrDefault(nullMap, map1)).isSameAs(map1);
        assertThat(Utils.getOrDefault(emptyMap, map1)).isSameAs(map1);

        assertThat(Utils.getOrDefault(map1, map2)).isSameAs(map1).isNotSameAs(map2);
    }

    @Test
    void is_null_or_blank() {
        assertThat(Utils.isNullOrBlank(null)).isTrue();
        assertThat(Utils.isNullOrBlank("")).isTrue();
        assertThat(Utils.isNullOrBlank(" ")).isTrue();
        assertThat(Utils.isNullOrBlank("foo")).isFalse();

        assertThat(Utils.isNotNullOrBlank(null)).isFalse();
        assertThat(Utils.isNotNullOrBlank("")).isFalse();
        assertThat(Utils.isNotNullOrBlank(" ")).isFalse();
        assertThat(Utils.isNotNullOrBlank("foo")).isTrue();
    }

    @Test
    void string_is_null_or_empty() {
        assertThat(Utils.isNullOrEmpty((String) null)).isTrue();
        assertThat(Utils.isNullOrEmpty("")).isTrue();
        assertThat(Utils.isNullOrEmpty(" ")).isFalse();
        assertThat(Utils.isNullOrEmpty("\n")).isFalse();
        assertThat(Utils.isNullOrEmpty("foo")).isFalse();
    }

    @Test
    void string_is_not_null_or_empty() {
        assertThat(Utils.isNotNullOrEmpty((String) null)).isFalse();
        assertThat(Utils.isNotNullOrEmpty("")).isFalse();
        assertThat(Utils.isNotNullOrEmpty(" ")).isTrue();
        assertThat(Utils.isNotNullOrEmpty("\n")).isTrue();
        assertThat(Utils.isNotNullOrEmpty("foo")).isTrue();
    }

    @Test
    void are_not_null_or_blank() {
        assertThat(Utils.areNotNullOrBlank()).isFalse();
        assertThat(Utils.areNotNullOrBlank((String) null)).isFalse();
        assertThat(Utils.areNotNullOrBlank("")).isFalse();
        assertThat(Utils.areNotNullOrBlank(" ")).isFalse();
        assertThat(Utils.areNotNullOrBlank("foo")).isTrue();
        assertThat(Utils.areNotNullOrBlank("foo", "bar")).isTrue();
        assertThat(Utils.areNotNullOrBlank("foo", null)).isFalse();
        assertThat(Utils.areNotNullOrBlank(null, "bar")).isFalse();
        assertThat(Utils.areNotNullOrBlank(null, null)).isFalse();
    }

    @Test
    void collection_is_null_or_empty() {
        assertThat(Utils.isNullOrEmpty((Collection<?>) null)).isTrue();
        assertThat(Utils.isNullOrEmpty(emptyList())).isTrue();
        assertThat(Utils.isNullOrEmpty(Collections.singletonList("abc"))).isFalse();
    }

    @Test
    void collection_is_not_null_or_empty() {
        assertThat(Utils.isNotNullOrEmpty((Collection<?>) null)).isFalse();
        assertThat(Utils.isNotNullOrEmpty(emptyList())).isFalse();
        assertThat(Utils.isNotNullOrEmpty(new ArrayList<>())).isFalse();
        assertThat(Utils.isNotNullOrEmpty(Collections.singletonList("abc"))).isTrue();
    }

    @Test
    void iterable_is_null_or_empty() {
        assertThat(Utils.isNullOrEmpty((Iterable<?>) null)).isTrue();
        assertThat(Utils.isNullOrEmpty((Iterable<?>) emptyList())).isTrue();
        assertThat(Utils.isNullOrEmpty((Iterable<?>) Collections.singletonList("abc")))
                .isFalse();
    }

    @Test
    void array_is_null_or_empty() {
        // Null array
        assertThat(Utils.isNullOrEmpty((Object[]) null)).isTrue();

        // Empty array
        assertThat(Utils.isNullOrEmpty(new Object[0])).isTrue();

        // Non-empty array with one element
        assertThat(Utils.isNullOrEmpty(new Object[] {"abc"})).isFalse();

        // Non-empty array with multiple elements
        assertThat(Utils.isNullOrEmpty(new Object[] {"a", "b", "c"})).isFalse();

        // Array with a null element (still non-empty)
        assertThat(Utils.isNullOrEmpty(new Object[] {null})).isFalse();

        // Mixed null and non-null elements
        assertThat(Utils.isNullOrEmpty(new Object[] {null, "xyz"})).isFalse();
    }

    @Test
    void repeat() {
        assertThat(Utils.repeat("foo", 0)).isEmpty();
        assertThat(Utils.repeat("foo", 1)).isEqualTo("foo");
        assertThat(Utils.repeat("foo", 2)).isEqualTo("foofoo");
        assertThat(Utils.repeat("foo", 3)).isEqualTo("foofoofoo");
    }

    @Test
    void randomUUIDWorks() {
        String uuid1 = Utils.randomUUID();
        String uuid2 = Utils.randomUUID();

        assertThat(uuid1).isNotNull().isNotEmpty();
        assertThat(uuid2).isNotNull().isNotEmpty();

        // Checking if the two generated UUIDs are not the same
        assertThat(uuid1).isNotEqualTo(uuid2);

        // Validate if the returned string is in the UUID format
        assertThat(UUID.fromString(uuid1)).isInstanceOf(UUID.class);
        assertThat(UUID.fromString(uuid2)).isInstanceOf(UUID.class);
    }

    @Test
    void generateUUIDFromTextWorks() {
        String input1 = "Hello";
        String input2 = "World";

        String uuidFromInput1 = Utils.generateUUIDFrom(input1);
        String uuidFromInput2 = Utils.generateUUIDFrom(input2);

        assertThat(uuidFromInput1).isNotNull().isNotEmpty();
        assertThat(uuidFromInput2).isNotNull().isNotEmpty();

        // Different inputs should produce different UUIDs
        assertThat(uuidFromInput1).isNotEqualTo(uuidFromInput2);

        // Validate if the returned string is in the UUID format
        assertThat(UUID.fromString(uuidFromInput1)).isInstanceOf(UUID.class);
        assertThat(UUID.fromString(uuidFromInput2)).isInstanceOf(UUID.class);

        // Test if hashing is consistent for the same input
        assertThat(Utils.generateUUIDFrom(input1)).isEqualTo(uuidFromInput1);
    }

    @Test
    void generateUUIDFromEmptyInputWorks() {
        String uuidFromEmptyInput = Utils.generateUUIDFrom("");

        assertThat(uuidFromEmptyInput).isNotNull().isNotEmpty();

        // Validate if the returned string is in the UUID format
        assertThat(UUID.fromString(uuidFromEmptyInput)).isInstanceOf(UUID.class);
    }

    @SuppressWarnings("DataFlowIssue")
    @Test
    void generateUUIDFromNullInputWorks() {
        assertThatExceptionOfType(NullPointerException.class).isThrownBy(() -> Utils.generateUUIDFrom(null));
    }

    @MethodSource
    @ParameterizedTest
    void test_quoted(String string, String expected) {
        assertThat(quoted(string)).isEqualTo(expected);
    }

    static Stream<Arguments> test_quoted() {
        return Stream.of(
                Arguments.of(null, "null"),
                Arguments.of("", "\"\""),
                Arguments.of(" ", "\" \""),
                Arguments.of("hello", "\"hello\""));
    }

    @Test
    void first_chars() {
        assertThat(Utils.firstChars(null, 3)).isNull();
        assertThat(Utils.firstChars("", 3)).isEmpty();
        assertThat(Utils.firstChars("foo", 3)).isEqualTo("foo");
        assertThat(Utils.firstChars("foobar", 3)).isEqualTo("foo");
    }

    @Test
    void read_bytes() throws IOException {
        HttpServer httpServer =
                HttpServer.create(new InetSocketAddress(0), 0); // or use InetSocketAddress(0) for ephemeral port
        try {
            int port = httpServer.getAddress().getPort();
            httpServer.createContext("/ok_endpoint", exchange -> {
                byte[] response = "hello".getBytes();
                exchange.sendResponseHeaders(HttpURLConnection.HTTP_OK, response.length);
                exchange.getResponseBody().write(response);
                exchange.close();
            });
            httpServer.createContext("/error_endpoint", exchange -> {
                byte[] response = "nope".getBytes();
                exchange.sendResponseHeaders(HttpURLConnection.HTTP_INTERNAL_ERROR, response.length);
                exchange.getResponseBody().write(response);
                exchange.close();
            });
            httpServer.createContext("/gzip_endpoint", exchange -> {
                ByteArrayOutputStream compressed = new ByteArrayOutputStream();
                try (GZIPOutputStream gzip = new GZIPOutputStream(compressed)) {
                    gzip.write("hello".getBytes());
                }
                byte[] response = compressed.toByteArray();
                exchange.getResponseHeaders().set("Content-Encoding", "gzip");
                exchange.sendResponseHeaders(HttpURLConnection.HTTP_OK, response.length);
                exchange.getResponseBody().write(response);
                exchange.close();
            });
            httpServer.createContext("/deflate_endpoint", exchange -> {
                ByteArrayOutputStream compressed = new ByteArrayOutputStream();
                try (DeflaterOutputStream deflate = new DeflaterOutputStream(compressed)) {
                    deflate.write("hello".getBytes());
                }
                byte[] response = compressed.toByteArray();
                exchange.getResponseHeaders().set("Content-Encoding", "deflate");
                exchange.sendResponseHeaders(HttpURLConnection.HTTP_OK, response.length);
                exchange.getResponseBody().write(response);
                exchange.close();
            });
            httpServer.start();

            assertThat(Utils.readBytes("http://localhost:" + port + "/ok_endpoint"))
                    .isEqualTo("hello".getBytes());

            // A compressed response must be transparently decoded, not returned as raw bytes.
            assertThat(Utils.readBytes("http://localhost:" + port + "/gzip_endpoint"))
                    .isEqualTo("hello".getBytes());
            assertThat(Utils.readBytes("http://localhost:" + port + "/deflate_endpoint"))
                    .isEqualTo("hello".getBytes());

            assertThatExceptionOfType(RuntimeException.class)
                    .isThrownBy(() -> Utils.readBytes("http://localhost:" + port + "/error_endpoint"))
                    .withMessageContaining("Error while reading: 500");

        } finally {
            httpServer.stop(0);
        }
    }

    @Test
    void read_bytes_from_local_file_system_path(@TempDir Path tempDir) throws IOException {
        Path file = tempDir.resolve("cat.jpg");
        Files.write(file, "meow".getBytes());

        // a plain filesystem path, as shown in the user documentation
        assertThat(Utils.readBytes(file.toString())).isEqualTo("meow".getBytes());

        // a file:// URI keeps working
        assertThat(Utils.readBytes(file.toUri().toString())).isEqualTo("meow".getBytes());

        // a plain filesystem path that is not a valid URI
        Path fileWithSpace = tempDir.resolve("my cat.jpg");
        Files.write(fileWithSpace, "purr".getBytes());
        assertThat(Utils.readBytes(fileWithSpace.toString())).isEqualTo("purr".getBytes());
    }

    @Test
    void read_bytes_from_local_file_system_should_fail(@TempDir Path tempDir) throws IOException {
        Path missingFile = tempDir.resolve("missing.jpg");
        assertThatThrownBy(() -> Utils.readBytes(missingFile.toString()))
                .isExactlyInstanceOf(RuntimeException.class)
                .hasCauseExactlyInstanceOf(NoSuchFileException.class);

        // a malformed file URI is reported as such, not retried as a plain path
        Path file = tempDir.resolve("cat.jpg");
        Files.write(file, "meow".getBytes());
        assertThatThrownBy(() -> Utils.readBytes(file.toUri() + "#fragment"))
                .isExactlyInstanceOf(RuntimeException.class)
                .hasCauseExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("URI has a fragment component");
    }

    @Test
    void copy_if_not_null_set() {
        assertThat(Utils.copyIfNotNull((Set<?>) null)).isNull();
        assertThat(Utils.copyIfNotNull(emptySet())).isEmpty();
        assertThat(Utils.copyIfNotNull(Set.of("one"))).containsExactly("one");
        assertThat(Utils.copyIfNotNull(Set.of("one", "two"))).containsExactlyInAnyOrder("one", "two");
    }

    @Test
    void copy_set() {
        assertThat(Utils.copy((Set<?>) null)).isEmpty();
        assertThat(Utils.copy(emptySet())).isEmpty();
        assertThat(Utils.copy(Set.of("one"))).containsExactly("one");
        assertThat(Utils.copy(Set.of("one", "two"))).containsExactlyInAnyOrder("one", "two");
    }

    @Test
    void copy_if_not_null_list() {
        assertThat(Utils.copyIfNotNull((List<?>) null)).isNull();
        assertThat(Utils.copyIfNotNull(emptyList())).isEmpty();
        assertThat(Utils.copyIfNotNull(singletonList("one"))).containsExactly("one");
        assertThat(Utils.copyIfNotNull(asList("one", "two"))).containsExactly("one", "two");
    }

    @Test
    void copy_list() {
        assertThat(Utils.copy((List<?>) null)).isEmpty();
        assertThat(Utils.copy(emptyList())).isEmpty();
        assertThat(Utils.copy(singletonList("one"))).containsExactly("one");
        assertThat(Utils.copy(asList("one", "two"))).containsExactly("one", "two");
    }

    @Test
    void mutableCopy_list() {
        assertThat(Utils.mutableCopy((List<?>) null)).isEmpty();
        assertThat(Utils.mutableCopy(emptyList())).isEmpty();
        assertThat(Utils.mutableCopy(singletonList("one"))).containsExactly("one");
        assertThat(Utils.mutableCopy(asList("one", "two"))).containsExactly("one", "two");

        List<String> emptyCopy = Utils.mutableCopy((List<String>) null);
        assertThatNoException().isThrownBy(() -> emptyCopy.add("one"));

        List<String> source = List.of("one");
        List<String> copy = Utils.mutableCopy(source);
        copy.add("two");
        assertThat(source).containsExactlyInAnyOrder("one");
        assertThat(copy).containsExactly("one", "two");
    }

    @Test
    void copy_collection() {
        assertThat(Utils.copy((Collection<?>) null)).isEmpty();
        assertThat(Utils.copy((Collection<?>) emptyList())).isEmpty();
        assertThat(Utils.copy((Collection<String>) singletonList("one"))).containsExactly("one");
        assertThat(Utils.copy((Collection<String>) asList("one", "two"))).containsExactly("one", "two");
    }

    @Test
    void copy_if_not_null_map() {
        assertThat(Utils.copyIfNotNull((Map<?, ?>) null)).isNull();
        assertThat(Utils.copyIfNotNull(emptyMap())).isEmpty();
        assertThat(Utils.copyIfNotNull(singletonMap("key", "value"))).containsExactly(entry("key", "value"));
    }

    @Test
    void copy_map() {
        assertThat(Utils.copy((Map<?, ?>) null)).isEmpty();
        assertThat(Utils.copy(emptyMap())).isEmpty();
        assertThat(Utils.copy(singletonMap("key", "value"))).containsExactly(entry("key", "value"));
    }

    @Test
    void copy_list_is_not_a_view_of_the_source() {
        List<String> source = new ArrayList<>(List.of("one"));

        List<String> copy = Utils.copy(source);
        source.add("two");
        source.remove("one");

        assertThat(copy).containsExactly("one");
    }

    @Test
    void copy_if_not_null_list_is_not_a_view_of_the_source() {
        List<String> source = new ArrayList<>(List.of("one"));

        List<String> copy = Utils.copyIfNotNull(source);
        source.add("two");
        source.remove("one");

        assertThat(copy).containsExactly("one");
    }

    @Test
    void copy_set_is_not_a_view_of_the_source() {
        Set<String> source = new LinkedHashSet<>(List.of("one"));

        Set<String> copy = Utils.copy(source);
        source.add("two");
        source.remove("one");

        assertThat(copy).containsExactly("one");
    }

    @Test
    void copy_if_not_null_set_is_not_a_view_of_the_source() {
        Set<String> source = new LinkedHashSet<>(List.of("one"));

        Set<String> copy = Utils.copyIfNotNull(source);
        source.add("two");
        source.remove("one");

        assertThat(copy).containsExactly("one");
    }

    @Test
    void copy_map_is_not_a_view_of_the_source() {
        Map<String, String> source = new LinkedHashMap<>(Map.of("key", "value"));

        Map<String, String> copy = Utils.copy(source);
        source.put("key2", "value2");
        source.remove("key");

        assertThat(copy).containsExactly(entry("key", "value"));
    }

    @Test
    void copy_if_not_null_map_is_not_a_view_of_the_source() {
        Map<String, String> source = new LinkedHashMap<>(Map.of("key", "value"));

        Map<String, String> copy = Utils.copyIfNotNull(source);
        source.put("key2", "value2");
        source.remove("key");

        assertThat(copy).containsExactly(entry("key", "value"));
    }

    @Test
    void copy_returns_unmodifiable_collections() {
        List<String> list = Utils.copy(new ArrayList<>(List.of("one")));
        assertThatExceptionOfType(UnsupportedOperationException.class).isThrownBy(() -> list.add("two"));

        Set<String> set = Utils.copy(new LinkedHashSet<>(List.of("one")));
        assertThatExceptionOfType(UnsupportedOperationException.class).isThrownBy(() -> set.add("two"));

        Map<String, String> map = Utils.copy(new LinkedHashMap<>(Map.of("key", "value")));
        assertThatExceptionOfType(UnsupportedOperationException.class).isThrownBy(() -> map.put("k", "v"));

        List<String> listIfNotNull = Utils.copyIfNotNull(new ArrayList<>(List.of("one")));
        assertThatExceptionOfType(UnsupportedOperationException.class).isThrownBy(() -> listIfNotNull.add("two"));

        Set<String> setIfNotNull = Utils.copyIfNotNull(new LinkedHashSet<>(List.of("one")));
        assertThatExceptionOfType(UnsupportedOperationException.class).isThrownBy(() -> setIfNotNull.add("two"));

        Map<String, String> mapIfNotNull = Utils.copyIfNotNull(new LinkedHashMap<>(Map.of("key", "value")));
        assertThatExceptionOfType(UnsupportedOperationException.class).isThrownBy(() -> mapIfNotNull.put("k", "v"));
    }

    @Test
    void copy_preserves_iteration_order_and_null_elements() {
        List<String> list = new ArrayList<>();
        list.add("one");
        list.add(null);
        list.add("two");
        assertThat(Utils.copy(list)).containsExactly("one", null, "two");

        Set<String> set = new LinkedHashSet<>();
        set.add("one");
        set.add(null);
        set.add("two");
        assertThat(Utils.copy(set)).containsExactly("one", null, "two");

        Map<String, String> map = new LinkedHashMap<>();
        map.put("one", "1");
        map.put("two", null);
        assertThat(Utils.copy(map)).containsExactly(entry("one", "1"), entry("two", null));
    }

    @Test
    void ensure_trailing_forward_slash() {
        assertThat(Utils.ensureTrailingForwardSlash("https://example.com")).isEqualTo("https://example.com/");
        assertThat(Utils.ensureTrailingForwardSlash("https://example.com/")).isEqualTo("https://example.com/");
        assertThat(Utils.ensureTrailingForwardSlash("https://example.com/a")).isEqualTo("https://example.com/a/");
        assertThat(Utils.ensureTrailingForwardSlash("https://example.com/a/")).isEqualTo("https://example.com/a/");
        assertThat(Utils.ensureTrailingForwardSlash("https://example.com/a/b")).isEqualTo("https://example.com/a/b/");
    }

    @Test
    void shouldThrowNullPointerExceptionForNullInput() {
        assertThat(toStringValueMap(null)).isNull();
    }

    @Test
    void shouldReturnEmptyMapForEmptyInput() {
        Map<String, Object> input = new HashMap<>();
        Map<String, String> result = toStringValueMap(input);

        assertThat(result).isEmpty();
    }

    @Test
    void shouldConvertValuesToString() {
        Map<String, Object> input = new HashMap<>();
        input.put("int", 42);
        input.put("double", 3.14);
        input.put("boolean", true);
        input.put("string", "hello");

        Map<String, String> result = toStringValueMap(input);

        assertThat(result)
                .containsEntry("int", "42")
                .containsEntry("double", "3.14")
                .containsEntry("boolean", "true")
                .containsEntry("string", "hello");
    }

    @Test
    void shouldHandleNullValuesCorrectly() {
        Map<String, Object> input = new HashMap<>();
        input.put("key1", null);

        Map<String, String> result = toStringValueMap(input);

        assertThat(result).containsEntry("key1", null);
    }

    @MethodSource
    @ParameterizedTest
    void test_firstNotNull(Object[] values, Object expected) {
        assertThat(Utils.firstNotNull("testParam", values)).isEqualTo(expected);
    }

    static Stream<Arguments> test_firstNotNull() {
        return Stream.of(
                Arguments.of(new Object[] {"first", "second"}, "first"),
                Arguments.of(new Object[] {null, "second"}, "second"),
                Arguments.of(new Object[] {null, null, "third"}, "third"),
                Arguments.of(new Object[] {42, null}, 42),
                Arguments.of(new Object[] {null, true}, true));
    }

    @Test
    void firstNotNull_throwsWhenAllValuesAreNull() {
        assertThatExceptionOfType(IllegalArgumentException.class)
                .isThrownBy(() -> Utils.firstNotNull("testParam", (Object) null, null))
                .withMessageContaining("At least one of the given 'testParam' values must be not null");
    }

    @Test
    void firstNotNull_throwsWhenValuesArrayIsEmpty() {
        assertThatExceptionOfType(IllegalArgumentException.class)
                .isThrownBy(() -> Utils.firstNotNull("testParam"))
                .withMessageContaining("testParam values cannot be null or empty");
    }

    @Retention(RUNTIME)
    @Target({METHOD})
    public @interface MyAnnotation {}

    @Retention(RUNTIME)
    @Target({METHOD})
    public @interface AnotherAnnotation {}

    public interface MyInterface {
        @MyAnnotation
        void myMethod();
    }

    @Test
    void shouldRetrieveAnnotationOnActualMethod() throws NoSuchMethodException {
        Method myMethod = MyInterface.class.getDeclaredMethod("myMethod");
        assertThat(getAnnotatedMethod(myMethod, MyAnnotation.class)).contains(myMethod);
        assertThat(getAnnotatedMethod(myMethod, AnotherAnnotation.class)).isEmpty();
    }

    @Test
    void shouldRetrieveAnnotationOnProxyMethod() throws NoSuchMethodException {
        Object proxyInstance = Proxy.newProxyInstance(
                MyInterface.class.getClassLoader(), new Class<?>[] {MyInterface.class}, new InvocationHandler() {
                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) throws Exception {
                        return null;
                    }
                });

        Method proxyMethod = proxyInstance.getClass().getDeclaredMethod("myMethod");
        Method myMethod = MyInterface.class.getDeclaredMethod("myMethod");

        assertThat(getAnnotatedMethod(proxyMethod, MyAnnotation.class)).contains(myMethod);
        assertThat(getAnnotatedMethod(proxyMethod, AnotherAnnotation.class)).isEmpty();
    }

    public static class MyBaseClass {

        @MyAnnotation
        public void myMethod() {}
    }

    /**
     * Overrides an annotated method without repeating the annotation,
     * just like the subclasses generated by class-based proxies (CGLIB, Byte Buddy).
     */
    public static class MySubclass extends MyBaseClass {

        @Override
        public void myMethod() {}
    }

    public static class MyImplementation implements MyInterface {

        @Override
        public void myMethod() {}
    }

    @Test
    void shouldRetrieveAnnotationOnOverriddenSuperclassMethod() throws NoSuchMethodException {
        Method subclassMethod = MySubclass.class.getDeclaredMethod("myMethod");
        Method baseClassMethod = MyBaseClass.class.getDeclaredMethod("myMethod");

        assertThat(getAnnotatedMethod(subclassMethod, MyAnnotation.class)).contains(baseClassMethod);
        assertThat(getAnnotatedMethod(subclassMethod, AnotherAnnotation.class)).isEmpty();
    }

    @Test
    void shouldRetrieveAnnotationOnImplementedInterfaceMethod() throws NoSuchMethodException {
        Method implementationMethod = MyImplementation.class.getDeclaredMethod("myMethod");
        Method interfaceMethod = MyInterface.class.getDeclaredMethod("myMethod");

        assertThat(getAnnotatedMethod(implementationMethod, MyAnnotation.class)).contains(interfaceMethod);
        assertThat(getAnnotatedMethod(implementationMethod, AnotherAnnotation.class))
                .isEmpty();
    }

    @Test
    void shouldNotRetrieveAnnotationWhenNoSupertypeDeclaresTheMethod() throws NoSuchMethodException {
        Method myMethod = MyClassWithoutSupertypes.class.getDeclaredMethod("myMethod");

        assertThat(getAnnotatedMethod(myMethod, MyAnnotation.class)).isEmpty();
    }

    public static class MyClassWithoutSupertypes {

        public void myMethod() {}
    }

    @Test
    void test_merge_lists() {
        assertThat(merge(List.of(1), List.of(2))).isEqualTo(List.of(1, 2));
        assertThat(merge(List.of(1), List.of())).isEqualTo(List.of(1));
        assertThat(merge(List.of(), List.of(2))).isEqualTo(List.of(2));
        assertThat(merge(List.of(), List.of())).isEqualTo(List.of());

        // more than two lists
        assertThat(merge(List.of(1), List.of(2), List.of(3))).isEqualTo(List.of(1, 2, 3));

        assertThatThrownBy(() -> merge(List.of()))
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("at least 2 elements");
    }

    @Test
    void test_merge_lists_is_null_safe() {
        // null lists are treated as empty, for any number of arguments
        assertThat(merge(null, List.of(2))).isEqualTo(List.of(2));
        assertThat(merge(List.of(1), null)).isEqualTo(List.of(1));
        assertThat(merge(List.of(1), null, List.of(3))).isEqualTo(List.of(1, 3));

        // never returns null, even when every list is null or empty
        assertThat(merge((List<Integer>) null, null)).isNotNull().isEmpty();
        assertThat(merge(List.of(), (List<Integer>) null)).isNotNull().isEmpty();
    }

    @Test
    void test_merge_maps() {
        assertThat(merge(Map.of("one", 1), Map.of("two", 2))).isEqualTo(Map.of("one", 1, "two", 2));
        assertThat(merge(Map.of("one", 1), Map.of())).isEqualTo(Map.of("one", 1));
        assertThat(merge(Map.of(), Map.of("two", 2))).isEqualTo(Map.of("two", 2));
        assertThat(merge(Map.of(), Map.of())).isEqualTo(Map.of());

        // more than two maps
        assertThat(merge(Map.of("one", 1), Map.of("two", 2), Map.of("three", 3)))
                .isEqualTo(Map.of("one", 1, "two", 2, "three", 3));

        assertThatThrownBy(() -> merge(Map.of()))
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("at least 2 elements");
        assertThatThrownBy(() -> merge(Map.of("one", 1), Map.of("one", 1)))
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("Duplicate key: one");
    }

    @MethodSource
    @ParameterizedTest
    void test_merge_maps_rejects_duplicate_keys_with_null_values(Integer first, Integer second) {
        assertThatThrownBy(() -> merge(singletonMap("k", first), singletonMap("k", second)))
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("Duplicate key: k");
    }

    static Stream<Arguments> test_merge_maps_rejects_duplicate_keys_with_null_values() {
        return Stream.of(Arguments.of(null, 2), Arguments.of(1, null), Arguments.of(null, null));
    }

    @Test
    void test_merge_maps_preserves_null_values() {
        Map<String, Integer> map = singletonMap("k", null);
        assertThat(merge(map, Map.of())).isEqualTo(map);
        assertThat(merge(map, singletonMap("other", null))).containsOnly(entry("k", null), entry("other", null));
    }

    @Test
    void test_merge_maps_is_null_safe() {
        // null maps are treated as empty, for any number of arguments
        assertThat(merge(null, Map.of("two", 2))).isEqualTo(Map.of("two", 2));
        assertThat(merge(Map.of("one", 1), null)).isEqualTo(Map.of("one", 1));
        assertThat(merge(Map.of("one", 1), null, Map.of("three", 3))).isEqualTo(Map.of("one", 1, "three", 3));

        // never returns null, even when every map is null or empty
        assertThat(merge((Map<String, Integer>) null, null)).isNotNull().isEmpty();
        assertThat(merge(Map.of(), (Map<String, Integer>) null)).isNotNull().isEmpty();
    }
}
