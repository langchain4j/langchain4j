package dev.langchain4j.service.tool;

import static dev.langchain4j.agent.tool.ToolHint.CLOSED_WORLD;
import static dev.langchain4j.agent.tool.ToolHint.IDEMPOTENT;
import static dev.langchain4j.agent.tool.ToolHint.NON_DESTRUCTIVE;
import static dev.langchain4j.agent.tool.ToolHint.READ_ONLY;
import static dev.langchain4j.agent.tool.ToolSpecifications.toolSpecificationFrom;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolHint;
import dev.langchain4j.agent.tool.ToolSpecification;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

class AiServiceToolHintsTest {

    static class Notes {

        @Tool(
                description = "Adds a note",
                hints = {CLOSED_WORLD, NON_DESTRUCTIVE})
        String addNote(String note) {
            return "added";
        }

        @Tool(description = "Reads the notes", hints = READ_ONLY)
        String readNotes() {
            return "notes";
        }

        @Tool("Deletes the notes")
        String deleteNotes() {
            return "deleted";
        }
    }

    // a proxy that a framework creates for a @Tool bean: the methods it overrides have no @Tool annotation
    static class ProxiedNotes extends Notes {

        @Override
        String addNote(String note) {
            return super.addNote(note);
        }
    }

    private static Method addNote() throws NoSuchMethodException {
        return Notes.class.getDeclaredMethod("addNote", String.class);
    }

    private static Map<String, AiServiceTool> byName(List<AiServiceTool> tools) {
        return tools.stream().collect(Collectors.toMap(AiServiceTool::name, Function.identity()));
    }

    private static AiServiceTool programmaticTool() {
        return AiServiceTool.builder()
                .toolSpecification(ToolSpecification.builder().name("search").build())
                .toolExecutor((request, memoryId) -> "found")
                .build();
    }

    @Test
    void a_tool_method_has_the_hints_of_its_annotation() {
        Map<String, AiServiceTool> tools = byName(ToolService.findTools(new Notes()));

        assertThat(tools.get("addNote").hints()).containsExactly(NON_DESTRUCTIVE, CLOSED_WORLD);
        assertThat(tools.get("readNotes").hints()).containsExactly(READ_ONLY, NON_DESTRUCTIVE, IDEMPOTENT);
        assertThat(tools.get("deleteNotes").hints()).isEmpty();
    }

    @Test
    void a_tool_method_of_a_proxied_bean_has_the_hints_of_its_annotation() {
        Map<String, AiServiceTool> tools = byName(ToolService.findTools(new ProxiedNotes()));

        assertThat(tools.get("addNote").hints()).containsExactly(NON_DESTRUCTIVE, CLOSED_WORLD);
    }

    @Test
    void a_tool_given_as_a_specification_and_its_default_executor_has_the_hints_of_the_original_method()
            throws Exception {
        // a framework registers a proxied @Tool bean this way, with tools(Map)
        Method original = addNote();
        Method proxied = ProxiedNotes.class.getDeclaredMethod("addNote", String.class);

        AiServiceTool tool = AiServiceTool.builder()
                .toolSpecification(toolSpecificationFrom(original))
                .toolExecutor(new DefaultToolExecutor(new ProxiedNotes(), original, proxied))
                .build();

        assertThat(tool.hints()).containsExactly(NON_DESTRUCTIVE, CLOSED_WORLD);
    }

    @Test
    void a_tool_without_a_tool_method_has_no_hints_by_default() {
        assertThat(programmaticTool().hints()).isEmpty();
    }

    @Test
    void hints_set_on_the_builder_replace_the_hints_of_the_annotation() throws Exception {
        AiServiceTool tool = AiServiceTool.builder()
                .toolSpecification(toolSpecificationFrom(addNote()))
                .toolExecutor(new DefaultToolExecutor(new Notes(), addNote()))
                .hints(CLOSED_WORLD)
                .build();

        assertThat(tool.hints()).containsExactly(CLOSED_WORLD);
    }

    @Test
    void a_read_only_tool_is_also_non_destructive() {
        assertThat(programmaticTool().toBuilder().hints(READ_ONLY).build().hints())
                .containsExactly(READ_ONLY, NON_DESTRUCTIVE, IDEMPOTENT);
        assertThat(programmaticTool().toBuilder()
                        .hints(READ_ONLY, NON_DESTRUCTIVE)
                        .build()
                        .hints())
                .containsExactly(READ_ONLY, NON_DESTRUCTIVE, IDEMPOTENT);
        assertThat(programmaticTool().toBuilder().hints(NON_DESTRUCTIVE).build().hints())
                .containsExactly(NON_DESTRUCTIVE);
    }

    @Test
    void no_hints_set_on_the_builder_replace_the_hints_of_the_annotation_too() throws Exception {
        AiServiceTool.Builder builder = AiServiceTool.builder()
                .toolSpecification(toolSpecificationFrom(addNote()))
                .toolExecutor(new DefaultToolExecutor(new Notes(), addNote()));

        assertThat(builder.hints().build().hints()).isEmpty();
        assertThat(builder.hints(List.of()).build().hints()).isEmpty();
    }

    @Test
    void fails_on_null_hints() {
        assertThatThrownBy(() -> AiServiceTool.builder().hints((Collection<ToolHint>) null))
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("hints cannot be null");
        assertThatThrownBy(() -> AiServiceTool.builder().hints((ToolHint[]) null))
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("hints cannot be null");
    }

    @Test
    void hints_are_kept_in_the_order_of_the_enum_without_duplicates() {
        AiServiceTool tool = programmaticTool().toBuilder()
                .hints(CLOSED_WORLD, READ_ONLY, CLOSED_WORLD)
                .build();

        assertThat(tool.hints()).containsExactly(READ_ONLY, NON_DESTRUCTIVE, CLOSED_WORLD, IDEMPOTENT);
    }

    @Test
    void the_builder_copies_the_hints() {
        List<ToolHint> hints = new ArrayList<>(List.of(READ_ONLY));
        AiServiceTool.Builder builder = programmaticTool().toBuilder().hints(hints);
        hints.add(CLOSED_WORLD);

        assertThat(builder.build().hints()).containsExactly(READ_ONLY, NON_DESTRUCTIVE, IDEMPOTENT);
    }

    @Test
    void hints_cannot_be_modified() {
        AiServiceTool tool = programmaticTool().toBuilder().hints(READ_ONLY).build();

        assertThatThrownBy(() -> tool.hints().add(NON_DESTRUCTIVE)).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> programmaticTool().hints().add(NON_DESTRUCTIVE))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void fails_on_a_null_hint() {
        assertThatThrownBy(() -> AiServiceTool.builder().hints(READ_ONLY, null))
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("hints[1] cannot be null");
        assertThatThrownBy(() -> AiServiceTool.builder().hints(Arrays.asList(null, READ_ONLY)))
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("hints[0] cannot be null");
    }

    @Test
    void to_builder_keeps_the_hints() throws Exception {
        AiServiceTool annotated = AiServiceTool.builder()
                .toolSpecification(toolSpecificationFrom(addNote()))
                .toolExecutor(new DefaultToolExecutor(new Notes(), addNote()))
                .build();
        AiServiceTool replacedByNone = annotated.toBuilder().hints().build();

        assertThat(annotated.toBuilder().build().hints()).containsExactly(NON_DESTRUCTIVE, CLOSED_WORLD);
        assertThat(replacedByNone.hints()).isEmpty();
        assertThat(replacedByNone.toBuilder().build().hints()).isEmpty();
    }

    @Test
    void to_builder_reads_the_annotation_of_a_new_executor_again() throws Exception {
        Method readNotes = Notes.class.getDeclaredMethod("readNotes");
        AiServiceTool annotated = AiServiceTool.builder()
                .toolSpecification(toolSpecificationFrom(addNote()))
                .toolExecutor(new DefaultToolExecutor(new Notes(), addNote()))
                .build();
        AiServiceTool explicit = annotated.toBuilder().hints(CLOSED_WORLD).build();

        assertThat(annotated.toBuilder()
                        .toolExecutor(new DefaultToolExecutor(new Notes(), readNotes))
                        .build()
                        .hints())
                .containsExactly(READ_ONLY, NON_DESTRUCTIVE, IDEMPOTENT);
        assertThat(annotated.toBuilder()
                        .toolExecutor((request, memoryId) -> "wrapped")
                        .build()
                        .hints())
                .isEmpty();
        assertThat(explicit.toBuilder()
                        .toolExecutor(new DefaultToolExecutor(new Notes(), readNotes))
                        .build()
                        .hints())
                .containsExactly(READ_ONLY, NON_DESTRUCTIVE, IDEMPOTENT);
    }

    @Test
    void to_builder_drops_the_hints_set_on_the_builder_when_the_executor_changes() {
        AiServiceTool readOnly = programmaticTool().toBuilder().hints(READ_ONLY).build();
        ToolExecutor otherExecutor = (request, memoryId) -> "other";

        assertThat(readOnly.toBuilder().toolExecutor(otherExecutor).build().hints())
                .isEmpty();
        assertThat(readOnly.toBuilder()
                        .toolExecutor(otherExecutor)
                        .hints(readOnly.hints())
                        .build()
                        .hints())
                .containsExactly(READ_ONLY, NON_DESTRUCTIVE, IDEMPOTENT);
        assertThat(readOnly.toBuilder()
                        .toolSpecification(
                                ToolSpecification.builder().name("renamed").build())
                        .build()
                        .hints())
                .containsExactly(READ_ONLY, NON_DESTRUCTIVE, IDEMPOTENT);
        assertThat(readOnly.toBuilder()
                        .toolExecutor(readOnly.toolExecutor())
                        .build()
                        .hints())
                .containsExactly(READ_ONLY, NON_DESTRUCTIVE, IDEMPOTENT);
    }

    @Test
    void hints_are_part_of_equals_hash_code_and_to_string() {
        AiServiceTool withoutHints = programmaticTool();
        AiServiceTool readOnly = withoutHints.toBuilder().hints(READ_ONLY).build();
        AiServiceTool readOnlyCopy = readOnly.toBuilder().build();

        assertThat(readOnlyCopy).isEqualTo(readOnly).hasSameHashCodeAs(readOnly);
        assertThat(readOnly).isNotEqualTo(withoutHints);
        assertThat(readOnly.toBuilder().hints().build()).isEqualTo(withoutHints);
        assertThat(readOnly.toString()).contains("hints=[READ_ONLY, NON_DESTRUCTIVE, IDEMPOTENT]");
        assertThat(withoutHints.toString()).contains("hints=[]");
    }
}
