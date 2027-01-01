package dev.langchain4j.docs.reference;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.entry;
import static org.assertj.core.api.Assertions.tuple;

import dev.langchain4j.docs.reference.ReferenceGenerator.Module;
import dev.langchain4j.docs.reference.ReferenceGenerator.Result;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.assertj.core.api.InstanceOfAssertFactories;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ReferenceDocletTest {

    private static final String ARTIFACT = "langchain4j-fixture";

    @TempDir
    static Path folder;

    private static Path core;
    private static Path fixture;
    private static Result result;
    private static Map<String, Object> json;
    private static Map<String, Object> patterns;

    @BeforeAll
    static void generateFixture() throws IOException {
        core = folder.resolve("core/src/main/java");
        write(core, "dev/langchain4j/model/chat/ChatModel.java", """
                package dev.langchain4j.model.chat;

                public interface ChatModel {}
                """);
        write(core, "dev/langchain4j/Experimental.java", """
                package dev.langchain4j;

                public @interface Experimental {}
                """);
        write(core, "dev/langchain4j/internal/Utils.java", """
                package dev.langchain4j.internal;

                public class Utils {
                    public static <T> T getOrDefault(T value, T defaultValue) {
                        return value != null ? value : defaultValue;
                    }
                }
                """);

        fixture = folder.resolve("fixture/src/main/java");
        write(fixture, "dev/langchain4j/model/fixture/BaseChatModel.java", """
                package dev.langchain4j.model.fixture;

                import static dev.langchain4j.internal.Utils.getOrDefault;

                public abstract class BaseChatModel {

                    protected BaseChatModel(BaseBuilder<?> builder) {
                        Boolean logRequests = getOrDefault(builder.logRequests, false);
                    }

                    public abstract static class BaseBuilder<B extends BaseBuilder<B>> {

                        Boolean logRequests;

                        /**
                         * Logs the requests to the provider. Disabled by default.
                         *
                         * @since 1.2.0
                         */
                        public B logRequests(Boolean logRequests) {
                            this.logRequests = logRequests;
                            return (B) this;
                        }

                        public B self() {
                            return (B) this;
                        }
                    }
                }
                """);
        write(fixture, "dev/langchain4j/model/fixture/FixtureChatModel.java", """
                package dev.langchain4j.model.fixture;

                import static dev.langchain4j.internal.Utils.getOrDefault;

                import com.example.missing.Listener;
                import com.example.missing.Region;
                import dev.langchain4j.Experimental;
                import dev.langchain4j.model.chat.ChatModel;
                import java.net.URI;
                import java.time.Duration;
                import java.util.List;
                import java.util.Map;

                /**
                 * A chat model used by the tests.
                 *
                 * @since 1.0.0
                 */
                @Experimental
                public class FixtureChatModel extends BaseChatModel implements ChatModel {

                    static final int DEFAULT_MAX_RETRIES = 3;

                    public FixtureChatModel(Builder builder) {
                        super(builder);
                        Integer maxRetries = getOrDefault(builder.maxRetries, DEFAULT_MAX_RETRIES);
                        Duration timeout = getOrDefault(builder.timeout, Duration.ofSeconds(5));
                        Double temperature = getOrDefault(builder.temperature, -0.5);
                        Double topP = getOrDefault(builder.topP, 1.0);
                        Long maxWait = getOrDefault(builder.maxWait, 10L);
                        String baseUrl = getOrDefault(builder.baseUrl, FixtureDefaults.BASE_URL);
                        Integer topK = getOrDefault(builder.topK, 1);
                        Integer otherTopK = getOrDefault(builder.topK, 2);
                        Integer notAnOption = getOrDefault(other.seed, 42);
                        Object fromAMap = Map.of().getOrDefault(builder.seed, 7);
                    }

                    public static Builder builder() {
                        return new Builder();
                    }

                    public static class Builder extends BaseChatModel.BaseBuilder<Builder> {

                        Integer maxRetries;
                        Duration timeout;
                        Double temperature;
                        Double topP;
                        Long maxWait;
                        String baseUrl;
                        Integer topK;

                        /**
                         * The number of {@code retries}, see <a href="https://example.com">the docs</a>. Not in the
                         * first sentence.
                         */
                        public Builder maxRetries(Integer maxRetries) {
                            return this;
                        }

                        public Builder timeout(Duration timeout) {
                            return this;
                        }

                        public Builder temperature(Double temperature) {
                            return this;
                        }

                        public Builder topP(Double topP) {
                            return this;
                        }

                        public Builder maxWait(Long maxWait) {
                            return this;
                        }

                        public Builder baseUrl(String baseUrl) {
                            return this;
                        }

                        /**
                         * Sets the top K (e.g. 5, i.e. a small number) used by
                         * {@link dev.langchain4j.model.chat.ChatModel}. Not in the first sentence.
                         */
                        public Builder topK(Integer topK) {
                            return this;
                        }

                        public Builder seed(Integer seed) {
                            return this;
                        }

                        /** Sets the model by its name. */
                        public Builder modelName(String modelName) {
                            return this;
                        }

                        /** Sets the model. */
                        public Builder modelName(FixtureModelName modelName) {
                            return this;
                        }

                        /** Sets the region. */
                        public Builder region(Region region) {
                            return this;
                        }

                        /**
                         * Sets the region by its URL.
                         *
                         * @since 1.2.0
                         */
                        public Builder region(String url) {
                            return this;
                        }

                        /**
                         * Sets the region by its URI.
                         *
                         * @deprecated use {@link #region(String)} instead
                         */
                        @Deprecated
                        @Experimental
                        public Builder region(URI url) {
                            return this;
                        }

                        public Builder listeners(Listener... listeners) {
                            return this;
                        }

                        public Builder customHeaders(Map<String, List<String>> customHeaders) {
                            return this;
                        }

                        /**
                         * Sets the old option.
                         *
                         * @deprecated use {@link #modelName(String)} instead
                         */
                        @Deprecated
                        public Builder oldOption(String value) {
                            return this;
                        }

                        /**
                         * Sets the new option.
                         *
                         * @since 1.25.0
                         */
                        @Experimental
                        public Builder newOption(Integer value) {
                            return this;
                        }

                        public String notAnOption() {
                            return "";
                        }

                        public static Builder notAnOptionEither() {
                            return new Builder();
                        }

                        @Override
                        public String toString() {
                            return "";
                        }

                        public FixtureChatModel build() {
                            return new FixtureChatModel(this);
                        }
                    }
                }
                """);
        write(fixture, "dev/langchain4j/model/fixture/FixtureDefaults.java", """
                package dev.langchain4j.model.fixture;

                class FixtureDefaults {
                    static final String BASE_URL = "https://fixture.example.com";
                }
                """);
        write(fixture, "dev/langchain4j/model/fixture/FixtureModelName.java", """
                package dev.langchain4j.model.fixture;

                public enum FixtureModelName {
                    SMALL
                }
                """);
        write(fixture, "dev/langchain4j/model/fixture/NotAModel.java", """
                package dev.langchain4j.model.fixture;

                public class NotAModel {
                    public static Builder builder() {
                        return new Builder();
                    }

                    public static class Builder {
                        public Builder name(String name) {
                            return this;
                        }
                    }
                }
                """);

        Path coreTests = folder.resolve("core/src/test/java");
        write(coreTests, "dev/langchain4j/model/chat/common/AbstractChatModelIT.java", """
                package dev.langchain4j.model.chat.common;

                import dev.langchain4j.model.chat.ChatModel;
                import java.util.List;
                import org.junit.jupiter.api.Test;
                import org.junit.jupiter.api.condition.EnabledIf;

                public abstract class AbstractChatModelIT {

                    protected abstract List<ChatModel> models();

                    @Test
                    @EnabledIf("supportsTools")
                    void should_use_tools() {
                    }

                    @Test
                    @EnabledIf("supportsChatAsync")
                    void should_chat_asynchronously() {
                    }

                    @Test
                    @EnabledIf("supportsStopSequences")
                    protected void should_stop() {
                    }

                    protected boolean supportsTools() {
                        return true;
                    }

                    protected boolean supportsStopSequences() {
                        return true;
                    }

                    protected boolean supportsChatAsync() {
                        return false;
                    }
                }
                """);
        write(folder.resolve("fixture/src/test/java"), "dev/langchain4j/model/fixture/FixtureChatModelIT.java", """
                package dev.langchain4j.model.fixture;

                import dev.langchain4j.model.chat.ChatModel;
                import dev.langchain4j.model.chat.common.AbstractChatModelIT;
                import java.util.List;

                class FixtureChatModelIT extends AbstractChatModelIT {

                    FixtureChatModel model = FixtureChatModel.builder().build();

                    @Override
                    protected List<ChatModel> models() {
                        return List.of(model);
                    }

                    @Override
                    protected boolean supportsChatAsync() {
                        return true;
                    }

                    @Override
                    @org.junit.jupiter.api.Disabled("the model cannot stop")
                    protected void should_stop() {
                    }
                }
                """);

        Path output = folder.resolve("output");
        Files.createDirectories(output);
        Files.writeString(output.resolve("langchain4j-removed.json"), "{}\n");
        Files.writeString(output.resolve("not-reference-data.json"), "{}\n");
        Files.writeString(
                output.resolve("index.json"),
                "{\"classes\": {\"dev.langchain4j.model.removed.RemovedChatModel\": \"langchain4j-removed\"}}\n");
        result = generate(output, folder.resolve("no-overrides"));
        json = parse(output.resolve(ARTIFACT + ".json"));
    }

    @Test
    void writes_one_file_per_artifact_and_deletes_old_files() {
        assertThat(result.problems()).isEmpty();
        assertThat(result.success()).isTrue();
        assertThat(folder.resolve("output")).isDirectoryContaining(path -> path.endsWith(ARTIFACT + ".json"));
        assertThat(folder.resolve("output").resolve("langchain4j-removed.json")).doesNotExist();
        assertThat(folder.resolve("output").resolve("not-reference-data.json")).exists();
        assertThat(json)
                .containsEntry("groupId", "dev.langchain4j")
                .containsEntry("artifactId", ARTIFACT)
                .containsEntry("releaseLine", "beta")
                .containsEntry("stability", "beta");
    }

    @Test
    void refuses_an_output_folder_that_is_or_holds_the_overrides_folder() throws IOException {
        Path overrides = folder.resolve("docs-reference");
        Files.createDirectories(overrides);
        Files.writeString(overrides.resolve(ARTIFACT + ".json"), "{\"classes\": {}}\n");

        for (Path output : List.of(overrides, folder, overrides.resolve("generated"))) {
            Result failed = generate(output, overrides);

            assertThat(failed.success()).isFalse();
            assertThat(failed.problems()).singleElement(InstanceOfAssertFactories.STRING)
                    .contains("must not be the same or inside each other");
        }
        assertThat(overrides.resolve(ARTIFACT + ".json")).hasContent("{\"classes\": {}}");
    }

    @Test
    void writes_an_index_to_find_a_class_by_its_simple_or_qualified_name() throws IOException {
        Map<String, Object> index = parse(folder.resolve("output").resolve("index.json"));

        assertThat(index)
                .containsEntry("classes", Map.of("dev.langchain4j.model.fixture.FixtureChatModel", ARTIFACT))
                .containsEntry(
                        "simpleNames",
                        Map.of("FixtureChatModel", List.of("dev.langchain4j.model.fixture.FixtureChatModel")));
    }

    @Test
    void reads_only_classes_that_implement_an_integration_interface() {
        assertThat(classes()).extracting(type -> type.get("name")).containsExactly("FixtureChatModel");
        Map<String, Object> model = model();
        assertThat(model)
                .containsEntry("qualifiedName", "dev.langchain4j.model.fixture.FixtureChatModel")
                .containsEntry("implements", List.of("ChatModel"))
                .containsEntry("description", "A chat model used by the tests.")
                .containsEntry("since", "1.0.0")
                .containsEntry("experimental", true)
                .containsEntry("deprecated", false);
        assertThat(builders(model()))
                .singleElement()
                .satisfies(builder -> assertThat(builder)
                        .containsEntry("factory", "builder()")
                        .containsEntry("type", "FixtureChatModel.Builder"));
    }

    @Test
    void reads_the_options_of_the_builder_and_of_its_superclasses() {
        assertThat(options()).extracting(option -> option.get("name")).containsExactly(
                "baseUrl",
                "customHeaders",
                "listeners",
                "logRequests",
                "maxRetries",
                "maxWait",
                "modelName",
                "newOption",
                "oldOption",
                "region",
                "seed",
                "temperature",
                "timeout",
                "topK",
                "topP");

        Map<String, Object> signature = signatures("logRequests").get(0);
        assertThat(signature)
                .containsEntry("parameters", List.of("Boolean"))
                .containsEntry("description", "Logs the requests to the provider.")
                .containsEntry("since", "1.2.0");
        assertThat(option("logRequests")).containsEntry("default", false).containsEntry("defaultSource", "code");
    }

    @Test
    void reads_literal_and_constant_defaults_and_never_guesses_the_others() {
        assertThat(option("maxRetries")).containsEntry("default", 3L).containsEntry("defaultSource", "code");
        // long and double defaults keep the literal of their type, so that they compile for a Long or Double parameter
        assertThat(option("temperature")).containsEntry("default", "-0.5").containsEntry("defaultExpression", true);
        assertThat(option("topP")).containsEntry("default", "1.0").containsEntry("defaultExpression", true);
        assertThat(option("maxWait")).containsEntry("default", "10L").containsEntry("defaultExpression", true);
        assertThat(option("baseUrl")).containsEntry("default", "https://fixture.example.com");

        assertThat(option("maxRetries")).containsEntry("defaultExpression", false);
        assertThat(option("timeout"))
                .containsEntry("default", "Duration.ofSeconds(5)")
                .containsEntry("defaultSource", "code")
                .containsEntry("defaultExpression", true);
        assertThat(option("topK")).containsEntry("default", null);
        assertThat(option("seed")).containsEntry("default", null);
        assertThat(result.statistics())
                .contains(entry("options with a default from the code", 7L))
                .contains(entry("options with several different defaults in the code", 1L));
    }

    @Test
    void reads_the_capabilities_from_the_contract_tests() {
        assertThat(model())
                .containsEntry(
                        "capabilities",
                        Map.of(
                                "tests", List.of("FixtureChatModelIT"),
                                "values",
                                Map.of(
                                        "supportsChatAsync", true,
                                        "supportsStopSequences", ContractTests.NOT_TESTED,
                                        "supportsTools", true)));
        assertThat(result.statistics())
                .containsEntry("contract tests", 1L)
                .containsEntry("classes with capabilities", 1L)
                .containsEntry("capability values checked by a test", 2L)
                .containsEntry("capability values not tested", 1L);
    }

    @Test
    void reads_the_first_sentence_as_plain_text() {
        assertThat(signatures("maxRetries").get(0)).containsEntry("description", "The number of retries, see the docs.");
        assertThat(signatures("timeout").get(0)).containsEntry("description", "");
        assertThat(signatures("topK").get(0))
                .containsEntry("description", "Sets the top K (e.g. 5, i.e. a small number) used by ChatModel.");
    }

    @Test
    void reads_since_deprecated_and_experimental_of_each_option() {
        assertThat(signatures("oldOption").get(0))
                .containsEntry("deprecated", true)
                .containsEntry("deprecatedText", "use modelName(String) instead")
                .containsEntry("experimental", false)
                .containsEntry("since", null);
        assertThat(signatures("newOption").get(0))
                .containsEntry("deprecated", false)
                .containsEntry("deprecatedText", null)
                .containsEntry("experimental", true)
                .containsEntry("since", "1.25.0");
        assertThat(result.statistics()).contains(entry("options with @since", 3L));
    }

    @Test
    void keeps_the_overloads_that_javac_drops_after_a_type_that_is_not_on_the_class_path() {
        assertThat(signatures("region")).containsExactly(
                signatureMap(List.of("Region"), "Sets the region.", null, false, false, null),
                signatureMap(List.of("String"), "Sets the region by its URL.", "1.2.0", false, false, null),
                signatureMap(List.of("URI"), "Sets the region by its URI.", null, true, true, "use region(String) instead"));
    }

    private static Map<String, Object> signatureMap(
            List<String> parameters, String description, String since, boolean experimental, boolean deprecated,
            String deprecatedText) {
        Map<String, Object> signature = new HashMap<>();
        signature.put("parameters", parameters);
        signature.put("description", description);
        signature.put("since", since);
        signature.put("experimental", experimental);
        signature.put("deprecated", deprecated);
        signature.put("deprecatedText", deprecatedText);
        return signature;
    }

    @Test
    void groups_overloads_and_keeps_the_names_of_types_that_are_not_on_the_class_path() {
        assertThat(signatures("modelName"))
                .extracting(signature -> signature.get("parameters"))
                .containsExactly(List.of("FixtureModelName"), List.of("String"));
        assertThat(signatures("listeners").get(0)).containsEntry("parameters", List.of("Listener..."));
        assertThat(signatures("customHeaders").get(0))
                .containsEntry("parameters", List.of("Map<String, List<String>>"));
    }

    @Test
    void keeps_the_package_of_a_type_of_another_library_named_like_an_integration_interface() {
        assertThat(ReferenceDoclet.simpleTypeName("java.util.List<com.openai.models.ChatModel>"))
                .isEqualTo("List<com.openai.models.ChatModel>");
        assertThat(ReferenceDoclet.simpleTypeName("java.util.Map<java.lang.String,dev.langchain4j.model.chat.ChatModel>"))
                .isEqualTo("Map<String, ChatModel>");
        assertThat(ReferenceDoclet.simpleTypeName("com.openai.models.ChatCompletion.Builder"))
                .isEqualTo("ChatCompletion.Builder");
    }

    @Test
    void writes_the_same_bytes_every_time() throws IOException {
        Path again = folder.resolve("again");
        assertThat(generate(again, folder.resolve("no-overrides")).success()).isTrue();
        assertThat(Files.readString(again.resolve(ARTIFACT + ".json"), UTF_8))
                .isEqualTo(Files.readString(folder.resolve("output").resolve(ARTIFACT + ".json"), UTF_8));
    }

    @Test
    void applies_an_override() throws IOException {
        Path overrides = folder.resolve("overrides-ok");
        write(overrides, ARTIFACT + ".json", """
                {
                  "classes": {
                    "FixtureChatModel": {
                      "options": {
                        "seed": {"default": 42, "description": "The seed of the random numbers."}
                      }
                    }
                  }
                }
                """);
        Path output = folder.resolve("output-ok");
        Result withOverride = generate(output, overrides);

        assertThat(withOverride.problems()).isEmpty();
        Map<String, Object> seed = option(parse(output.resolve(ARTIFACT + ".json")), "seed");
        assertThat(seed)
                .containsEntry("default", 42L)
                .containsEntry("defaultSource", "override")
                .containsEntry("defaultExpression", false);
        assertThat((List<?>) seed.get("signatures"))
                .singleElement()
                .asInstanceOf(InstanceOfAssertFactories.MAP)
                .containsEntry("description", "The seed of the random numbers.");
    }

    @Test
    @SuppressWarnings("unchecked")
    void applies_a_capability_override_with_a_note() throws IOException {
        Path overrides = folder.resolve("overrides-capability");
        write(overrides, ARTIFACT + ".json", """
                {
                  "classes": {
                    "FixtureChatModel": {
                      "capabilities": {
                        "supportsStopSequences": {"value": "varies", "note": "The tested model has no stop sequences."},
                        "supportsTools": {"value": "no"}
                      }
                    }
                  }
                }
                """);
        Path output = folder.resolve("output-capability");
        Result withOverride = generate(output, overrides);

        assertThat(withOverride.problems()).isEmpty();
        Map<String, Object> artifact = parse(output.resolve(ARTIFACT + ".json"));
        Map<String, Object> capabilities = (Map<String, Object>)
                ((List<Map<String, Object>>) artifact.get("classes")).get(0).get("capabilities");
        assertThat(capabilities)
                .containsEntry(
                        "values",
                        Map.of("supportsChatAsync", true, "supportsStopSequences", "varies", "supportsTools", false))
                .containsEntry("notes", Map.of("supportsStopSequences", "The tested model has no stop sequences."));
        assertThat(withOverride.statistics()).containsEntry("capability values from an override", 2L);
    }

    @Test
    void fails_when_a_capability_override_is_wrong() throws IOException {
        Path overrides = folder.resolve("overrides-capability-wrong");
        write(overrides, ARTIFACT + ".json", """
                {
                  "classes": {
                    "FixtureChatModel": {
                      "capabilities": {
                        "supportsVideo": {"value": "yes"},
                        "supportsTools": {"value": "maybe"},
                        "supportsChatAsync": {"value": "yes", "note": 3}
                      }
                    }
                  }
                }
                """);
        Path output = folder.resolve("output-capability-wrong");
        Result failed = generate(output, overrides);

        assertThat(failed.success()).isFalse();
        assertThat(failed.problems())
                .hasSize(3)
                .anySatisfy(problem -> assertThat(problem)
                        .endsWith("class FixtureChatModel: capability supportsVideo does not exist (no contract test of the class has it)"))
                .anySatisfy(problem -> assertThat(problem).contains("capability supportsTools: expected"))
                .anySatisfy(problem -> assertThat(problem).contains("capability supportsChatAsync: expected"));
        assertThat(output.resolve(ARTIFACT + ".json")).doesNotExist();
    }

    @Test
    void fails_when_an_override_names_an_option_that_does_not_exist() throws IOException {
        Path overrides = folder.resolve("overrides-missing");
        write(overrides, ARTIFACT + ".json", """
                {"classes": {"FixtureChatModel": {"options": {"maxRetry": {"default": 5}}}}}
                """);
        Path output = folder.resolve("output-missing");
        Result failed = generate(output, overrides);

        assertThat(failed.success()).isFalse();
        assertThat(failed.problems())
                .singleElement()
                .asString()
                .endsWith("class FixtureChatModel: option maxRetry does not exist");
        assertThat(output.resolve(ARTIFACT + ".json")).doesNotExist();
    }

    @Test
    void reads_durations_enum_constants_static_final_fields_and_fallbacks_to_the_request_parameters()
            throws IOException {
        Map<String, Map<String, Object>> options = patternOptions("PatternChatModel");

        assertThat(options.get("connectTimeout"))
                .containsEntry("default", "Duration.ofSeconds(10)")
                .containsEntry("defaultExpression", true);
        assertThat(options.get("readTimeout")).containsEntry("default", "Duration.ofMinutes(2)");
        assertThat(options.get("size")).containsEntry("default", "PatternSize.SMALL");
        assertThat(options.get("format")).containsEntry("default", "PatternChatModel.Format.TEXT");
        assertThat(options.get("strict")).containsEntry("default", true).containsEntry("defaultExpression", false);
        assertThat(options.get("maxTokens")).containsEntry("default", 1024L);

        assertThat(options.get("topP")).containsEntry("default", null); // falls back to another option
        assertThat(options.get("pollInterval")).containsEntry("default", null); // computed static final field
        assertThat(options.get("retryDelay")).containsEntry("default", null); // not a number of Duration.ofX
        assertThat(options.get("metric")).containsEntry("default", null); // a type that is not on the class path
    }

    @Test
    void reads_defaults_from_the_constructor_that_build_calls_and_from_boolean_builder_fields() throws IOException {
        Map<String, Map<String, Object>> options = patternOptions("LegacyChatModel");

        assertThat(options.get("host")).containsEntry("default", "localhost");
        assertThat(options.get("port")).containsEntry("default", 6334L);
        assertThat(options.get("offloadBlocking")).containsEntry("default", false);

        assertThat(options.get("timeout")).containsEntry("default", null); // the constructor also sets it otherwise
        assertThat(options.get("name")).containsEntry("default", null); // build() passes a local variable
        assertThat(options.get("verbose")).containsEntry("default", null); // set outside its setter
        assertThat(options.get("dimension")).containsEntry("default", null); // an int, not a boolean
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Map<String, Object>> patternOptions(String className) throws IOException {
        if (patterns == null) {
            patterns = writePatternFixture();
        }
        Map<String, Object> type = ((List<Map<String, Object>>) patterns.get("classes")).stream()
                .filter(entry -> className.equals(entry.get("name")))
                .findFirst()
                .orElseThrow();
        Map<String, Map<String, Object>> options = new HashMap<>();
        ((List<Map<String, Object>>) builders(type).get(0).get("options"))
                .forEach(option -> options.put(option.get("name").toString(), option));
        return options;
    }

    private static Map<String, Object> writePatternFixture() throws IOException {
        Path sources = folder.resolve("patterns/src/main/java");
        write(sources, "dev/langchain4j/model/patterns/PatternSize.java", """
                package dev.langchain4j.model.patterns;

                public enum PatternSize {
                    SMALL,
                    LARGE
                }
                """);
        write(sources, "dev/langchain4j/model/patterns/PatternDefaults.java", """
                package dev.langchain4j.model.patterns;

                import java.time.Duration;

                class PatternDefaults {
                    static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(TEN);
                    static final int TEN = 10;
                }
                """);
        write(sources, "dev/langchain4j/model/patterns/PatternChatModel.java", """
                package dev.langchain4j.model.patterns;

                import static dev.langchain4j.internal.Utils.getOrDefault;
                import static java.time.Duration.ofMinutes;

                import com.example.sdk.Metric;
                import dev.langchain4j.model.chat.ChatModel;
                import java.time.Duration;

                public class PatternChatModel implements ChatModel {

                    private static final int MINUTES = 2;
                    private static final Metric DEFAULT_METRIC = Metric.COSINE;
                    private static final Duration POLL_INTERVAL = Duration.ofSeconds(compute());

                    public PatternChatModel(Builder builder) {
                        Duration connectTimeout = getOrDefault(builder.connectTimeout, PatternDefaults.CONNECT_TIMEOUT);
                        Duration readTimeout = getOrDefault(builder.readTimeout, ofMinutes(MINUTES));
                        PatternSize size = getOrDefault(builder.size, PatternSize.SMALL);
                        Format format = getOrDefault(builder.format, Format.TEXT);
                        Boolean strict = getOrDefault(builder.strict, Boolean.TRUE);
                        Integer maxTokens = getOrDefault(builder.maxTokens, getOrDefault(commonParameters.maxOutputTokens(), 1024));
                        Double topP = getOrDefault(builder.topP, getOrDefault(builder.other(), 0.9));
                        Duration pollInterval = getOrDefault(builder.pollInterval, POLL_INTERVAL);
                        Duration retryDelay = getOrDefault(builder.retryDelay, Duration.ofSeconds(1.5));
                        Metric metric = getOrDefault(builder.metric, DEFAULT_METRIC);
                    }

                    private static long compute() {
                        return 3;
                    }

                    public static Builder builder() {
                        return new Builder();
                    }

                    public enum Format {
                        TEXT,
                        JSON
                    }

                    public static class Builder {
                        Duration connectTimeout;
                        Duration readTimeout;
                        PatternSize size;
                        Format format;
                        Boolean strict;
                        Integer maxTokens;
                        Double topP;
                        Duration pollInterval;
                        Duration retryDelay;
                        Metric metric;

                        public Builder connectTimeout(Duration connectTimeout) { return this; }
                        public Builder readTimeout(Duration readTimeout) { return this; }
                        public Builder size(PatternSize size) { return this; }
                        public Builder format(Format format) { return this; }
                        public Builder strict(Boolean strict) { return this; }
                        public Builder maxTokens(Integer maxTokens) { return this; }
                        public Builder topP(Double topP) { return this; }
                        public Builder pollInterval(Duration pollInterval) { return this; }
                        public Builder retryDelay(Duration retryDelay) { return this; }
                        public Builder metric(Metric metric) { return this; }

                        public PatternChatModel build() {
                            return new PatternChatModel(this);
                        }
                    }
                }
                """);
        write(sources, "dev/langchain4j/model/patterns/LegacyChatModel.java", """
                package dev.langchain4j.model.patterns;

                import static dev.langchain4j.internal.Utils.getOrDefault;

                import dev.langchain4j.model.chat.ChatModel;
                import java.time.Duration;

                public class LegacyChatModel implements ChatModel {

                    public LegacyChatModel(String host, Integer port, Duration timeout, String name, boolean offloadBlocking,
                            boolean verbose, int dimension) {
                        String actualHost = getOrDefault(host, "localhost");
                        port = getOrDefault(port, 6334);
                        timeout = timeout == null ? Duration.ofSeconds(1) : timeout;
                        Duration actualTimeout = getOrDefault(timeout, Duration.ofSeconds(2));
                        String actualName = getOrDefault(name, "legacy");
                    }

                    public LegacyChatModel(String host) {
                        this(host, null, null, null, false, false, 0);
                    }

                    public static Builder builder() {
                        return new Builder();
                    }

                    public static class Builder {
                        private String host;
                        private Integer port;
                        private Duration timeout;
                        private String name;
                        private boolean offloadBlocking;
                        private boolean verbose;
                        private int dimension;

                        public Builder host(String host) { this.host = host; return this; }
                        public Builder port(Integer port) { this.port = port; return this; }
                        public Builder timeout(Duration timeout) { this.timeout = timeout; return this; }
                        public Builder name(String name) { this.name = name; return this; }
                        public Builder offloadBlocking(boolean offloadBlocking) { this.offloadBlocking = offloadBlocking; return this; }
                        public Builder verbose(boolean verbose) { this.verbose = verbose; return this; }
                        public Builder debug() { verbose = true; return this; }
                        public Builder dimension(int dimension) { this.dimension = dimension; return this; }

                        public LegacyChatModel build() {
                            String name = this.name == null ? null : this.name.trim();
                            return new LegacyChatModel(this.host, port, timeout, name, offloadBlocking, verbose, dimension);
                        }
                    }
                }
                """);
        Path output = folder.resolve("output-patterns");
        Result generated = ReferenceGenerator.generate(
                List.of(new Module(sources, "dev.langchain4j", "langchain4j-patterns", "beta")),
                List.of(core),
                output,
                folder.resolve("overrides-patterns"));
        assertThat(generated.problems()).isEmpty();
        return parse(output.resolve("langchain4j-patterns.json"));
    }

    @Test
    void fails_when_an_override_description_is_not_a_string() throws IOException {
        Path overrides = folder.resolve("overrides-description");
        write(overrides, ARTIFACT + ".json", """
                {"classes": {"FixtureChatModel": {"options": {"timeout": {"description": 123}}}}}
                """);
        Path output = folder.resolve("output-description");
        Result failed = generate(output, overrides);

        assertThat(failed.success()).isFalse();
        assertThat(failed.problems())
                .singleElement()
                .asString()
                .endsWith("class FixtureChatModel: option timeout: \"description\" must be a string");
        assertThat(output.resolve(ARTIFACT + ".json")).doesNotExist();
    }

    @Test
    void fails_with_the_file_and_line_of_a_syntax_error_in_a_source_file() throws IOException {
        Path broken = folder.resolve("broken/src/main/java");
        write(broken, "dev/langchain4j/model/broken/BrokenChatModel.java", """
                package dev.langchain4j.model.broken;

                import dev.langchain4j.model.chat.ChatModel;

                public class BrokenChatModel implements ChatModel {

                    public BrokenChatModel(Builder builder) {
                        Integer value = getOrDefault(builder.value, 1;
                    }

                    public static Builder builder() {
                        return new Builder();
                    }

                    public static class Builder {
                        Integer value;

                        public Builder value(Integer value) {
                            return this;
                        }
                    }
                }
                """);
        Result failed = ReferenceGenerator.generate(
                List.of(new Module(broken, "dev.langchain4j", "langchain4j-broken", "beta")),
                List.of(core),
                folder.resolve("output-broken"),
                folder.resolve("overrides-broken"));

        assertThat(failed.success()).isFalse();
        assertThat(failed.problems()).anySatisfy(problem -> assertThat(problem).contains("BrokenChatModel.java:8: "));
        // a failed run writes nothing
        assertThat(folder.resolve("output-broken")).doesNotExist();
    }

    @Test
    void deletes_only_artifact_files_of_the_output_folder_that_the_previous_index_lists() throws IOException {
        Path output = folder.resolve("output-index");
        Files.createDirectories(output);
        Path outside = folder.resolve("outside.json");
        Files.writeString(outside, "{}\n");
        Files.writeString(output.resolve("langchain4j-old.json"), "{}\n");
        Files.writeString(output.resolve("index.json"), """
                {"classes": {"a.Old": "langchain4j-old", "a.Outside": "../outside", "a.Number": 7}}
                """);

        assertThat(generate(output, folder.resolve("no-overrides")).success()).isTrue();

        assertThat(output.resolve("langchain4j-old.json")).doesNotExist();
        assertThat(outside).exists();
        assertThat(output.resolve(ARTIFACT + ".json")).exists();
    }

    @Test
    void fails_when_an_override_replaces_a_default_from_the_code() throws IOException {
        Path overrides = folder.resolve("overrides-conflict");
        write(overrides, ARTIFACT + ".json", """
                {"classes": {"FixtureChatModel": {"options": {"maxRetries": {"default": 5}}}}}
                """);
        Result failed = generate(folder.resolve("output-conflict"), overrides);

        assertThat(failed.success()).isFalse();
        assertThat(failed.problems()).singleElement().asString().endsWith("the code already gives the default 3");
    }

    @Test
    void fails_when_an_override_names_a_class_that_does_not_exist() throws IOException {
        Path overrides = folder.resolve("overrides-class");
        write(overrides, ARTIFACT + ".json", """
                {"classes": {"NotAModel": {"options": {"name": {"default": "x"}}}}}
                """);
        Result failed = generate(folder.resolve("output-class"), overrides);

        assertThat(failed.success()).isFalse();
        assertThat(failed.problems())
                .singleElement()
                .asString()
                .endsWith("class NotAModel has no builder in " + ARTIFACT);
    }

    @Test
    void reads_the_release_lines_of_the_bom() throws IOException {
        Path bom = folder.resolve("bom.xml");
        Files.writeString(bom, """
                <project>
                  <dependencyManagement>
                    <dependencies>
                      <dependency>
                        <groupId>dev.langchain4j</groupId>
                        <artifactId>langchain4j-open-ai</artifactId>
                        <version>${langchain4j.stable.version}</version>
                      </dependency>
                      <!-- <dependency><groupId>dev.langchain4j</groupId><artifactId>commented-out</artifactId>
                           <version>${langchain4j.beta.version}</version></dependency> -->
                      <dependency>
                        <groupId>dev.langchain4j</groupId>
                        <artifactId>langchain4j-pgvector</artifactId>
                        <version>${langchain4j.beta.version}</version>
                      </dependency>
                      <dependency>
                        <groupId>com.example</groupId>
                        <artifactId>other</artifactId>
                        <version>${langchain4j.beta.version}</version>
                      </dependency>
                    </dependencies>
                  </dependencyManagement>
                </project>
                """);

        assertThat(ReferenceGenerator.bomReleaseLines(bom))
                .containsExactly(entry("langchain4j-open-ai", "core"), entry("langchain4j-pgvector", "beta"));
    }

    @Test
    void reads_every_builder_factory_with_the_defaults_of_its_own_builder() throws IOException {
        Map<String, Object> artifact = generateFactories(folder.resolve("overrides-factories"));
        Map<String, Object> twoBuilders = factoriesClass(artifact, "TwoBuilderChatModel");

        assertThat(builders(twoBuilders))
                .extracting(builder -> builder.get("factory"), builder -> builder.get("type"))
                .containsExactly(
                        tuple("builder()", "TwoBuilderChatModel.Builder"),
                        tuple("sourceBuilder()", "TwoBuilderChatModel.SourceBuilder"));
        assertThat(defaults(builders(twoBuilders).get(0)))
                .containsExactly(
                        entry("host", "null"),
                        entry("mode", "fast"),
                        entry("name", "null"),
                        entry("size", "null"),
                        entry("table", "items"));
        assertThat(defaults(builders(twoBuilders).get(1)))
                .containsExactly(
                        entry("mode", "fast"),
                        entry("name", "null"),
                        entry("size", "7"),
                        entry("source", "null"),
                        entry("table", "items"));

        assertThat(builders(factoriesClass(artifact, "NamedChatModel")))
                .singleElement()
                .satisfies(builder -> {
                    assertThat(builder).containsEntry("factory", "builder(String)");
                    assertThat(defaults(builder)).containsExactly(entry("temperature", "0.5"));
                });
    }

    @Test
    @SuppressWarnings("unchecked")
    void applies_an_option_override_to_every_builder_that_has_the_option() throws IOException {
        Path overrides = folder.resolve("overrides-factories-name");
        write(overrides, "langchain4j-factories.json", """
                {"classes": {"TwoBuilderChatModel": {"options": {"name": {"default": "store", "description": "The name."}}}}}
                """);
        Map<String, Object> twoBuilders = factoriesClass(generateFactories(overrides), "TwoBuilderChatModel");

        for (Map<String, Object> builder : builders(twoBuilders)) {
            Map<String, Object> name = ((List<Map<String, Object>>) builder.get("options")).stream()
                    .filter(option -> "name".equals(option.get("name")))
                    .findFirst()
                    .orElseThrow();
            assertThat(name).containsEntry("default", "store").containsEntry("defaultSource", "override");
            assertThat((List<Map<String, Object>>) name.get("signatures"))
                    .allSatisfy(signature -> assertThat(signature).containsEntry("description", "The name."));
        }
    }

    @Test
    void fails_when_an_override_sets_a_default_that_one_of_the_builders_gives() throws IOException {
        Path overrides = folder.resolve("overrides-factories-size");
        write(overrides, "langchain4j-factories.json", """
                {"classes": {"TwoBuilderChatModel": {"options": {"size": {"default": 3}}}}}
                """);
        Result failed = ReferenceGenerator.generate(
                List.of(new Module(factoriesSources(), "dev.langchain4j", "langchain4j-factories", "beta")),
                List.of(core),
                folder.resolve("output-factories-size"),
                overrides);

        assertThat(failed.problems())
                .singleElement()
                .asString()
                .endsWith("class TwoBuilderChatModel: option size: the code already gives the default 7");
    }

    private static Map<String, Object> generateFactories(Path overrides) throws IOException {
        Path output = folder.resolve("output-" + overrides.getFileName());
        Result generated = ReferenceGenerator.generate(
                List.of(new Module(factoriesSources(), "dev.langchain4j", "langchain4j-factories", "beta")),
                List.of(core),
                output,
                overrides);
        assertThat(generated.problems()).isEmpty();
        return parse(output.resolve("langchain4j-factories.json"));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> factoriesClass(Map<String, Object> artifact, String name) {
        return ((List<Map<String, Object>>) artifact.get("classes")).stream()
                .filter(type -> name.equals(type.get("name")))
                .findFirst()
                .orElseThrow();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, String> defaults(Map<String, Object> builder) {
        Map<String, String> defaults = new LinkedHashMap<>();
        ((List<Map<String, Object>>) builder.get("options"))
                .forEach(option -> defaults.put(option.get("name").toString(), String.valueOf(option.get("default"))));
        return defaults;
    }

    private static Path factoriesSources() throws IOException {
        Path sources = folder.resolve("factories/src/main/java");
        if (Files.exists(sources)) {
            return sources;
        }
        write(sources, "dev/langchain4j/model/factories/TwoBuilderChatModel.java", """
                package dev.langchain4j.model.factories;

                import static dev.langchain4j.internal.Utils.getOrDefault;

                import dev.langchain4j.model.chat.ChatModel;

                public class TwoBuilderChatModel implements ChatModel {

                    protected TwoBuilderChatModel(Builder builder) {
                        this(new SourceBuilder()
                                .source(builder.host)
                                .table(builder.table)
                                .mode(builder.mode)
                                .name(builder.name)
                                .size(checked(builder.size)));
                    }

                    protected TwoBuilderChatModel(SourceBuilder builder) {
                        String table = getOrDefault(builder.table, "items");
                        String mode = getOrDefault(builder.mode, "fast");
                        Integer size = getOrDefault(builder.size, 7);
                    }

                    private static Integer checked(Integer size) {
                        return size;
                    }

                    public static SourceBuilder sourceBuilder() {
                        return new SourceBuilder();
                    }

                    public static Builder builder() {
                        return new Builder();
                    }

                    public static class SourceBuilder {
                        String source;
                        String table;
                        String mode;
                        String name;
                        Integer size;

                        public SourceBuilder source(String source) { this.source = source; return this; }
                        public SourceBuilder table(String table) { this.table = table; return this; }
                        public SourceBuilder mode(String mode) { this.mode = mode; return this; }
                        public SourceBuilder name(String name) { this.name = name; return this; }
                        public SourceBuilder size(Integer size) { this.size = size; return this; }
                        public TwoBuilderChatModel build() { return new TwoBuilderChatModel(this); }
                    }

                    public static class Builder {
                        String host;
                        String table;
                        String mode;
                        String name;
                        Integer size;

                        public Builder host(String host) { this.host = host; return this; }
                        public Builder table(String table) { this.table = table; return this; }
                        public Builder mode(String mode) { this.mode = mode; return this; }
                        public Builder name(String name) { this.name = name; return this; }
                        public Builder size(Integer size) { this.size = size; return this; }
                        public TwoBuilderChatModel build() { return new TwoBuilderChatModel(this); }
                    }
                }
                """);
        write(sources, "dev/langchain4j/model/factories/NamedChatModel.java", """
                package dev.langchain4j.model.factories;

                import static dev.langchain4j.internal.Utils.getOrDefault;

                import dev.langchain4j.model.chat.ChatModel;

                public class NamedChatModel implements ChatModel {

                    NamedChatModel(Builder builder) {
                        Double temperature = getOrDefault(builder.temperature, 0.5);
                    }

                    public static Builder builder(String name) {
                        return new Builder();
                    }

                    public static class Builder {
                        Double temperature;

                        public Builder temperature(Double temperature) { this.temperature = temperature; return this; }
                        public NamedChatModel build() { return new NamedChatModel(this); }
                    }
                }
                """);
        return sources;
    }

    private static Result generate(Path output, Path overrides) throws IOException {
        return ReferenceGenerator.generate(
                List.of(new Module(fixture, "dev.langchain4j", ARTIFACT, "beta")), List.of(core), output, overrides);
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> classes() {
        return (List<Map<String, Object>>) json.get("classes");
    }

    private static Map<String, Object> model() {
        return classes().get(0);
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> options() {
        return (List<Map<String, Object>>) builders(model()).get(0).get("options");
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> builders(Map<String, Object> type) {
        return (List<Map<String, Object>>) type.get("builders");
    }

    private static Map<String, Object> option(String name) {
        return option(json, name);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> option(Map<String, Object> artifact, String name) {
        List<Map<String, Object>> classes = (List<Map<String, Object>>) artifact.get("classes");
        return ((List<Map<String, Object>>) builders(classes.get(0)).get(0).get("options"))
                .stream()
                .filter(option -> name.equals(option.get("name")))
                .findFirst()
                .orElseThrow();
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> signatures(String option) {
        return (List<Map<String, Object>>) option(option).get("signatures");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> parse(Path file) throws IOException {
        return (Map<String, Object>) Json.parse(Files.readString(file, UTF_8));
    }

    private static void write(Path root, String file, String content) throws IOException {
        Path path = root.resolve(file);
        Files.createDirectories(path.getParent());
        Files.writeString(path, content, UTF_8);
    }
}
