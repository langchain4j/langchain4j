package dev.langchain4j.skills;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class SkillLoaderCommonTest {

    @ParameterizedTest
    @ValueSource(strings = {">", ">-", ">+", ">2", "> # a comment"})
    void should_fold_folded_block(String indicator) {
        String markdown = """
                ---
                name: pdf
                description: %s
                  Extracts text from PDFs.
                  Use when the user mentions PDFs.
                ---
                Body
                """.formatted(indicator);

        Map<String, List<String>> frontMatter = SkillLoaderCommon.parseFrontMatter(markdown);

        assertThat(frontMatter.get("name")).containsExactly("pdf");
        assertThat(frontMatter.get("description"))
                .containsExactly("Extracts text from PDFs. Use when the user mentions PDFs.");
    }

    @Test
    void should_keep_empty_line_in_folded_block_as_line_break() {
        String markdown = """
                ---
                name: pdf
                description: >
                  Extracts text
                  from PDFs.

                  Use when the user mentions PDFs.

                ---
                Body
                """;

        assertThat(SkillLoaderCommon.parseFrontMatter(markdown).get("description"))
                .containsExactly("Extracts text from PDFs.\nUse when the user mentions PDFs.");
    }

    @Test
    void should_fold_multi_line_plain_value() {
        String markdown = """
                ---
                name: pdf
                description: Extracts text from PDFs.
                  Use when the user mentions PDFs.
                ---
                Body
                """;

        assertThat(SkillLoaderCommon.parseFrontMatter(markdown).get("description"))
                .containsExactly("Extracts text from PDFs. Use when the user mentions PDFs.");
    }

    @Test
    void should_fold_folded_block_with_windows_line_endings() {
        String markdown = "---\r\nname: pdf\r\ndescription: >\r\n  Extracts text\r\n  from PDFs.\r\n---\r\nBody";

        assertThat(SkillLoaderCommon.parseFrontMatter(markdown).get("description"))
                .containsExactly("Extracts text from PDFs.");
    }

    @Test
    void should_keep_literal_block() {
        String markdown = """
                ---
                name: pdf
                description: |
                  Extracts text from PDFs.
                  Use when the user mentions PDFs.
                ---
                Body
                """;

        assertThat(SkillLoaderCommon.parseFrontMatter(markdown).get("description"))
                .containsExactly("Extracts text from PDFs.\nUse when the user mentions PDFs.");
    }

    @Test
    void should_keep_single_line_and_quoted_values_and_lists() {
        String markdown = """
                ---
                name: pdf
                description: "Extracts text: from PDFs"
                allowed-tools:
                  - read
                  - write
                ---
                Body
                """;

        Map<String, List<String>> frontMatter = SkillLoaderCommon.parseFrontMatter(markdown);

        assertThat(frontMatter.get("name")).containsExactly("pdf");
        assertThat(frontMatter.get("description")).containsExactly("Extracts text: from PDFs");
        assertThat(frontMatter.get("allowed-tools")).containsExactly("read", "write");
    }
}
