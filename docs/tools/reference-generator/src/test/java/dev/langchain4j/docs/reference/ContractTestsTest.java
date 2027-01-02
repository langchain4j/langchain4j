package dev.langchain4j.docs.reference;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.docs.reference.ContractTests.Result;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ContractTestsTest {

    private static final String CHAT_MODEL = "dev.langchain4j.model.fixture.FixtureChatModel";
    private static final String STREAMING_CHAT_MODEL = "dev.langchain4j.model.fixture.FixtureStreamingChatModel";
    private static final String STORE = "dev.langchain4j.store.fixture.FixtureEmbeddingStore";
    private static final String OTHER_CHAT_MODEL = "dev.langchain4j.model.other.OtherChatModel";

    @TempDir
    static Path folder;

    private static Path coreTests;
    private static Path fixtureTests;
    private static Path otherTests;
    private static Result result;

    @BeforeAll
    static void readFixture() throws IOException {
        coreTests = folder.resolve("core/src/test/java");
        write(coreTests, "dev/langchain4j/model/chat/common/AbstractBaseChatModelIT.java", """
                package dev.langchain4j.model.chat.common;

                import java.util.List;

                import org.junit.jupiter.api.Test;
                import org.junit.jupiter.api.condition.DisabledIf;
                import org.junit.jupiter.params.ParameterizedTest;
                import static org.junit.jupiter.api.Assumptions.assumeTrue;

                public abstract class AbstractBaseChatModelIT<M> {

                    protected abstract List<M> models();

                    @ParameterizedTest
                    @org.junit.jupiter.api.condition.EnabledIf("supportsTools")
                    protected void should_execute_a_tool(M model) {
                    }

                    @ParameterizedTest
                    @DisabledIf("supportsTools")
                    protected void should_fail_if_tools_are_not_supported(M model) {
                        if (supportsImages()) {
                            return;
                        }
                    }

                    @ParameterizedTest
                    @org.junit.jupiter.api.condition.EnabledIf(value = "supportsToolChoiceRequiredWithSingleTool")
                    protected void should_force_a_specific_tool(M model) {
                    }

                    @Test
                    protected void should_answer_in_JSON() {
                        if (supportsJsonResponseFormat()) {
                            return;
                        }
                    }

                    @Test
                    void should_answer_with_tools_in_JSON() {
                        assumeTrue(supportsToolsAndJsonResponseFormat(), "skipped");
                    }

                    @Test
                    protected void should_stop() {
                        assumeTrue(supportsStopSequences());
                    }

                    @Test
                    void should_reject_an_unknown_model_name() {
                        assumeTrue(supportsModelNames() && rejectsUnknownModelNames());
                    }

                    protected boolean supportsModelNames() {
                        return true;
                    }

                    protected boolean rejectsUnknownModelNames() {
                        return true;
                    }

                    protected boolean supportsStopSequences() {
                        return true;
                    }

                    protected boolean supportsImages() {
                        return true;
                    }

                    protected boolean supportsTools() {
                        return true;
                    }

                    protected boolean supportsJsonResponseFormat() {
                        return true;
                    }

                    protected boolean supportsToolChoiceRequired() {
                        return true;
                    }

                    protected boolean supportsToolChoiceRequiredWithSingleTool() {
                        return supportsToolChoiceRequired();
                    }

                    protected boolean supportsToolsAndJsonResponseFormat() {
                        return supportsTools() && supportsJsonResponseFormat();
                    }

                    protected boolean supportsNotTools() {
                        return !(supportsTools());
                    }

                    protected boolean supportsPartialToolStreaming(Object model) {
                        return true;
                    }

                    @Deprecated
                    protected boolean supportsOldThing() {
                        return true;
                    }

                    protected boolean assertTokenUsage() {
                        return true;
                    }
                }
                """);
        write(coreTests, "dev/langchain4j/model/chat/common/AbstractChatModelIT.java", """
                package dev.langchain4j.model.chat.common;

                import dev.langchain4j.model.chat.ChatModel;

                import org.junit.jupiter.api.Test;
                import org.junit.jupiter.api.condition.EnabledIf;

                public abstract class AbstractChatModelIT extends AbstractBaseChatModelIT<ChatModel> {

                    @Test
                    @EnabledIf("supportsChatAsync")
                    protected void should_chat_asynchronously() {
                    }

                    protected boolean supportsChatAsync() {
                        return false;
                    }
                }
                """);
        write(coreTests, "dev/langchain4j/model/chat/common/AbstractStreamingChatModelIT.java", """
                package dev.langchain4j.model.chat.common;

                import dev.langchain4j.model.chat.StreamingChatModel;

                public abstract class AbstractStreamingChatModelIT extends AbstractBaseChatModelIT<StreamingChatModel> {
                }
                """);
        write(coreTests, "dev/langchain4j/store/embedding/EmbeddingStoreWithoutMetadataIT.java", """
                package dev.langchain4j.store.embedding;

                public abstract class EmbeddingStoreWithoutMetadataIT {

                    protected abstract EmbeddingStore<TextSegment> embeddingStore();

                    protected abstract EmbeddingModel embeddingModel();
                }
                """);
        write(coreTests, "dev/langchain4j/store/embedding/EmbeddingStoreWithFilteringIT.java", """
                package dev.langchain4j.store.embedding;

                public abstract class EmbeddingStoreWithFilteringIT extends EmbeddingStoreWithoutMetadataIT {

                    protected boolean supportsContains() {
                        return true;
                    }
                }
                """);

        fixtureTests = folder.resolve("fixture/src/test/java");
        write(fixtureTests, "dev/langchain4j/model/fixture/FixtureChatModelIT.java", """
                package dev.langchain4j.model.fixture;

                import java.util.List;

                import dev.langchain4j.model.chat.common.AbstractChatModelIT;
                import dev.langchain4j.model.chat.request.ToolSpecification;

                class FixtureChatModelIT extends AbstractChatModelIT {

                    private final boolean strict = true;

                    @Override
                    protected List<ChatModel> models() {
                        ToolSpecification.builder().build();
                        return List.of(FixtureModels.chatModel());
                    }

                    @Override
                    protected boolean supportsChatAsync() {
                        return true; // the fixture model has a native async API
                    }

                    @Override
                    protected boolean supportsToolChoiceRequired() {
                        return false;
                    }

                    @Override
                    protected boolean supportsJsonResponseFormat() {
                        return strict;
                    }
                }
                """);
        write(fixtureTests, "dev/langchain4j/model/fixture/FixtureChatModelWithoutToolsIT.java", """
                package dev.langchain4j.model.fixture;

                import java.util.List;

                import dev.langchain4j.model.chat.common.*;

                class FixtureChatModelWithoutToolsIT extends AbstractChatModelIT {

                    @Override
                    protected List<ChatModel> models() {
                        return List.of(FixtureChatModel.builder().build());
                    }

                    @Override
                    protected boolean supportsTools() {
                        return super.supportsTools() && false;
                    }

                    @Override
                    protected boolean supportsModelNames() {
                        return false;
                    }

                    @Override
                    @org.junit.jupiter.api.Test
                    @org.junit.jupiter.api.Disabled("the model cannot stop")
                    protected void should_stop() {
                    }

                    @Override
                    protected void should_force_a_specific_tool(ChatModel model) {
                        // not a test any more: no test annotation
                    }
                }
                """);
        write(fixtureTests, "dev/langchain4j/model/fixture/FixtureModels.java", """
                package dev.langchain4j.model.fixture;

                class FixtureModels {

                    static FixtureChatModel chatModel() {
                        return builder().build();
                    }

                    private static FixtureChatModel.Builder builder() {
                        return FixtureChatModel.builder().modelName("small");
                    }
                }
                """);
        write(fixtureTests, "dev/langchain4j/model/fixture/AbstractFixtureStreamingChatModelIT.java", """
                package dev.langchain4j.model.fixture;

                import java.util.List;

                import dev.langchain4j.model.chat.common.AbstractStreamingChatModelIT;

                abstract class AbstractFixtureStreamingChatModelIT extends AbstractStreamingChatModelIT {

                    @Override
                    protected List<StreamingChatModel> models() {
                        return List.of(new FixtureStreamingChatModel(null));
                    }
                }
                """);
        write(fixtureTests, "dev/langchain4j/model/fixture/FixtureStreamingChatModelIT.java", """
                package dev.langchain4j.model.fixture;

                class FixtureStreamingChatModelIT extends AbstractFixtureStreamingChatModelIT {

                    @Override
                    protected boolean supportsTools() {
                        return false;
                    }
                }
                """);
        write(fixtureTests, "dev/langchain4j/model/fixture/FixtureDisabledChatModelIT.java", """
                package dev.langchain4j.model.fixture;

                import java.util.List;

                import dev.langchain4j.model.chat.common.AbstractChatModelIT;
                import org.junit.jupiter.api.Disabled;

                @Disabled("the server is down")
                class FixtureDisabledChatModelIT extends AbstractChatModelIT {

                    @Override
                    protected List<ChatModel> models() {
                        return List.of(FixtureChatModel.builder().build());
                    }

                    @Override
                    protected boolean supportsTools() {
                        return false;
                    }
                }
                """);
        write(fixtureTests, "dev/langchain4j/store/fixture/FixtureEmbeddingStoreIT.java", """
                package dev.langchain4j.store.fixture;

                import dev.langchain4j.model.other.OtherChatModel;
                import dev.langchain4j.store.embedding.EmbeddingStoreWithFilteringIT;

                class FixtureEmbeddingStoreIT extends EmbeddingStoreWithFilteringIT {

                    FixtureEmbeddingStore store;

                    @BeforeEach
                    void createStore() {
                        store = FixtureEmbeddingStore.containerBuilder().build();
                    }

                    @Override
                    protected EmbeddingStore<TextSegment> embeddingStore() {
                        return store;
                    }

                    @Override
                    protected EmbeddingModel embeddingModel() {
                        return OtherChatModel.builder().build(); // not the object under test: does not count
                    }

                    private Object otherModel() {
                        return new OtherChatModel(); // used only next to the store: does not count
                    }

                    @Override
                    protected boolean supportsContains() {
                        return false;
                    }
                }
                """);

        otherTests = folder.resolve("other/src/test/java");
        write(otherTests, "dev/langchain4j/model/other/OtherChatModelIT.java", """
                package dev.langchain4j.model.other;

                import java.util.List;

                import dev.langchain4j.model.chat.common.AbstractChatModelIT;
                import dev.langchain4j.model.fixture.FixtureChatModel;

                class OtherChatModelIT extends AbstractChatModelIT {

                    @Override
                    protected List<ChatModel> models() {
                        return List.of(FixtureChatModel.builder().build(), OtherChatModel.builder().build());
                    }

                    @Override
                    protected boolean supportsTools() {
                        return false;
                    }
                }
                """);
        write(otherTests, "dev/langchain4j/model/other/NotAContractIT.java", """
                package dev.langchain4j.model.other;

                class NotAContractIT extends Object {

                    protected boolean supportsTools() {
                        return false;
                    }
                }
                """);

        result = ContractTests.read(
                List.of(coreTests, fixtureTests, otherTests),
                Set.of(CHAT_MODEL, STREAMING_CHAT_MODEL, STORE, OTHER_CHAT_MODEL));
    }

    @Test
    void finds_the_concrete_tests_of_a_contract_and_skips_disabled_ones() {
        assertThat(result.tests())
                .extracting(ContractTests.Test::name)
                .containsExactly(
                        "dev.langchain4j.model.fixture.FixtureChatModelIT",
                        "dev.langchain4j.model.fixture.FixtureChatModelWithoutToolsIT",
                        "dev.langchain4j.model.fixture.FixtureStreamingChatModelIT",
                        "dev.langchain4j.model.other.OtherChatModelIT",
                        "dev.langchain4j.store.fixture.FixtureEmbeddingStoreIT");
        assertThat(result.skipped()).containsExactly("dev.langchain4j.model.fixture.FixtureDisabledChatModelIT: @Disabled");
    }

    @Test
    void reads_literals_and_derived_values_and_never_guesses_the_others() {
        ContractTests.Test test = test("FixtureChatModelIT");

        assertThat(test.contractInterface()).isEqualTo("ChatModel");
        assertThat(test.capabilities())
                .containsExactly(
                        Map.entry("rejectsUnknownModelNames", true),
                        Map.entry("supportsChatAsync", true),
                        Map.entry("supportsImages", true),
                        Map.entry("supportsModelNames", true),
                        Map.entry("supportsNotTools", false),
                        Map.entry("supportsStopSequences", true),
                        Map.entry("supportsToolChoiceRequired", false),
                        Map.entry("supportsToolChoiceRequiredWithSingleTool", false),
                        Map.entry("supportsTools", true));
        assertThat(test.unknown()).containsExactly("supportsJsonResponseFormat", "supportsToolsAndJsonResponseFormat");
    }

    @Test
    void counts_a_value_when_a_test_that_runs_with_it_checks_it() {
        assertThat(test("FixtureChatModelIT").tested())
                .containsExactly(
                        "rejectsUnknownModelNames", // both parts of assumeTrue(a && b) are true
                        "supportsChatAsync", // set true by the test class, and @EnabledIf runs the test
                        "supportsJsonResponseFormat", // set by the test class, unreadable, called in the body of a test
                        "supportsModelNames",
                        "supportsStopSequences", // inherited true, and assumeTrue(...) runs the test
                        "supportsTools", // inherited true, and @EnabledIf runs the test
                        "supportsToolsAndJsonResponseFormat"); // assumeTrue(...) with a message
    }

    @Test
    void does_not_count_a_value_of_the_test_class_when_the_test_it_guards_is_skipped() {
        // supportsToolChoiceRequired is set false by the test class, so the @EnabledIf test that checks it
        // (through supportsToolChoiceRequiredWithSingleTool) is skipped
        assertThat(test("FixtureChatModelIT").tested())
                .doesNotContain("supportsToolChoiceRequired", "supportsToolChoiceRequiredWithSingleTool");
    }

    @Test
    void does_not_count_a_part_of_an_assumption_when_another_part_skips_the_test() {
        // assumeTrue(supportsModelNames() && rejectsUnknownModelNames()) skips the test when supportsModelNames is false
        assertThat(test("FixtureChatModelWithoutToolsIT").tested())
                .doesNotContain("supportsModelNames", "rejectsUnknownModelNames");
    }

    @Test
    void does_not_count_inherited_values_that_no_running_test_checks() {
        // supportsNotTools: no test is guarded by it
        // supportsChatAsync: inherited false, and its only test is @EnabledIf, so it does not run
        // supportsStopSequences: its test is overridden with @Disabled
        // supportsToolChoiceRequired(WithSingleTool): its test is overridden without a test annotation
        assertThat(test("FixtureChatModelWithoutToolsIT").tested())
                .containsExactly(
                        "supportsImages", // checked in an if of a test that runs because supportsTools() is false
                        "supportsJsonResponseFormat",
                        "supportsTools");
        // supportsToolsAndJsonResponseFormat: derived from the test class's supportsTools(), false, and its test
        // runs only when it is true
        // that test does not run when supportsTools() is true
        assertThat(test("FixtureChatModelIT").tested()).doesNotContain("supportsImages");
        assertThat(test("FixtureEmbeddingStoreIT").tested()).isEmpty();
    }

    @Test
    void evaluates_super_calls_from_the_class_above_the_override() {
        assertThat(test("FixtureChatModelWithoutToolsIT").capabilities())
                .containsEntry("supportsTools", false)
                .containsEntry("supportsNotTools", true)
                .containsEntry("supportsToolsAndJsonResponseFormat", false);
    }

    @Test
    void finds_the_built_classes_in_helpers_superclasses_fields_and_constructors() {
        assertThat(test("FixtureChatModelIT").builtTypes()).containsExactly(CHAT_MODEL);
        assertThat(test("FixtureStreamingChatModelIT").builtTypes()).containsExactly(STREAMING_CHAT_MODEL);
        assertThat(test("FixtureEmbeddingStoreIT").builtTypes()).containsExactly(STORE);
        assertThat(test("FixtureEmbeddingStoreIT").capabilities()).containsExactly(Map.entry("supportsContains", false));
    }

    @Test
    void merges_the_tests_of_a_class_of_its_own_module_only() {
        Map<String, Map<String, Object>> capabilities = ContractTests.capabilitiesByClass(
                result.tests(),
                Map.of(
                        CHAT_MODEL, Set.of("ChatModel"),
                        STREAMING_CHAT_MODEL, Set.of("StreamingChatModel"),
                        STORE, Set.of("EmbeddingStore"),
                        OTHER_CHAT_MODEL, Set.of("ChatModel")),
                Map.of(
                        CHAT_MODEL, fixtureTests,
                        STREAMING_CHAT_MODEL, fixtureTests,
                        STORE, fixtureTests,
                        OTHER_CHAT_MODEL, otherTests));

        assertThat(capabilities).containsOnlyKeys(CHAT_MODEL, STREAMING_CHAT_MODEL, STORE, OTHER_CHAT_MODEL);
        assertThat(capabilities.get(CHAT_MODEL))
                .containsEntry("tests", List.of("FixtureChatModelIT", "FixtureChatModelWithoutToolsIT"))
                .containsEntry(
                        "values",
                        Map.of(
                                "rejectsUnknownModelNames", true, // the other test skips it
                                "supportsChatAsync", true, // the other test does not check it
                                "supportsImages", true,
                                "supportsModelNames", true,
                                "supportsNotTools", ContractTests.NOT_TESTED,
                                "supportsStopSequences", true,
                                "supportsToolChoiceRequired", ContractTests.NOT_TESTED,
                                "supportsToolChoiceRequiredWithSingleTool", ContractTests.NOT_TESTED,
                                "supportsTools", "varies"));
        // supportsJsonResponseFormat and supportsToolsAndJsonResponseFormat are checked, but one value cannot be read
        assertThat(capabilities.get(STORE))
                .containsEntry("values", Map.of("supportsContains", ContractTests.NOT_TESTED));
        assertThat(capabilities.get(OTHER_CHAT_MODEL)).containsEntry("tests", List.of("OtherChatModelIT"));
        assertThat(capabilities.get(STREAMING_CHAT_MODEL))
                .containsEntry("tests", List.of("FixtureStreamingChatModelIT"));
    }

    @Test
    void needs_the_interface_of_the_contract() {
        Map<String, Map<String, Object>> capabilities = ContractTests.capabilitiesByClass(
                result.tests(), Map.of(CHAT_MODEL, Set.of("StreamingChatModel")), Map.of(CHAT_MODEL, fixtureTests));

        assertThat(capabilities).isEmpty();
    }

    private static ContractTests.Test test(String simpleName) {
        return result.tests().stream()
                .filter(test -> test.name().endsWith("." + simpleName))
                .findFirst()
                .orElseThrow();
    }

    @Test
    @SuppressWarnings("unchecked")
    void leaves_out_default_request_parameters_when_no_test_checks_it() {
        Map<String, Boolean> values = Map.of("supportsDefaultRequestParameters", true, "supportsTools", false);
        ContractTests.Test notChecked = new ContractTests.Test(
                "NotCheckedIT", fixtureTests, "ChatModel", Set.of(CHAT_MODEL), values, Set.of(), Set.of());
        ContractTests.Test checked = new ContractTests.Test(
                "CheckedIT", fixtureTests, "ChatModel", Set.of(OTHER_CHAT_MODEL), values, Set.of(),
                Set.of("supportsDefaultRequestParameters"));

        Map<String, Map<String, Object>> capabilities = ContractTests.capabilitiesByClass(
                List.of(notChecked, checked),
                Map.of(CHAT_MODEL, Set.of("ChatModel"), OTHER_CHAT_MODEL, Set.of("ChatModel")),
                Map.of(CHAT_MODEL, fixtureTests, OTHER_CHAT_MODEL, fixtureTests));

        assertThat((Map<String, Object>) capabilities.get(CHAT_MODEL).get("values"))
                .containsExactly(Map.entry("supportsTools", ContractTests.NOT_TESTED));
        assertThat((Map<String, Object>) capabilities.get(OTHER_CHAT_MODEL).get("values"))
                .containsExactly(
                        Map.entry("supportsDefaultRequestParameters", true),
                        Map.entry("supportsTools", ContractTests.NOT_TESTED));
    }

    @Test
    void fails_with_the_file_and_line_of_a_syntax_error_in_a_test_file(@TempDir Path brokenFolder) throws IOException {
        Path brokenTests = brokenFolder.resolve("broken/src/test/java");
        write(brokenTests, "dev/langchain4j/model/broken/BrokenChatModelIT.java", """
                package dev.langchain4j.model.broken;

                import dev.langchain4j.model.chat.common.AbstractChatModelIT;

                class BrokenChatModelIT extends AbstractChatModelIT {

                    @Override
                    protected boolean supportsTools() {
                        return false
                    }
                }
                """);

        assertThatThrownBy(() -> ContractTests.read(List.of(coreTests, brokenTests), Set.of(CHAT_MODEL)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("BrokenChatModelIT.java:9: ");
    }

    private static void write(Path root, String file, String content) throws IOException {
        Path path = root.resolve(file);
        Files.createDirectories(path.getParent());
        Files.writeString(path, content, UTF_8);
    }
}
