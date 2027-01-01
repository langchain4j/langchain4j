package dev.langchain4j.agent.tool;

import java.util.LinkedHashMap;
import java.util.Map;
import org.assertj.core.api.WithAssertions;
import org.junit.jupiter.api.Test;

class ToolSpecificationMetadataTest implements WithAssertions {

    @Test
    void null_metadata_clears_previous_entries() {
        var builder = ToolSpecification.builder().name("search").addMetadata("limit", 5);

        assertThat(builder.metadata(null).build().metadata()).isEmpty();
    }

    @Test
    void can_add_metadata_after_null() {
        var builder = ToolSpecification.builder().name("search").metadata(null);

        assertThat(builder.addMetadata("limit", 5).build().metadata()).containsOnly(entry("limit", 5));
    }

    @Test
    void can_extend_immutable_metadata() {
        ToolSpecification tool = ToolSpecification.builder()
                .name("search")
                .metadata(Map.of("source", "docs"))
                .addMetadata("limit", 5)
                .build();

        assertThat(tool.metadata()).isEqualTo(Map.of("source", "docs", "limit", 5));
    }

    @Test
    void builder_and_caller_do_not_share_metadata() {
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("limit", 5);
        var builder = ToolSpecification.builder().name("search").metadata(input);

        ToolSpecification first = builder.build();
        builder.addMetadata("limit", 10);
        assertThat(first.metadata()).containsOnly(entry("limit", 5));
        assertThat(input).containsOnly(entry("limit", 5));

        input.clear();
        assertThat(builder.build().metadata()).containsOnly(entry("limit", 10));
    }

    @Test
    void changing_metadata_on_a_copy_keeps_the_original_unchanged() {
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("z", 1);
        input.put("a", 2);
        ToolSpecification original =
                ToolSpecification.builder().name("search").metadata(input).build();

        ToolSpecification copy = original.toBuilder().addMetadata("b", 3).build();

        assertThat(original.metadata()).containsExactly(entry("z", 1), entry("a", 2));
        assertThat(copy.metadata()).containsExactly(entry("z", 1), entry("a", 2), entry("b", 3));
    }
}
