package dev.langchain4j.code.judge0;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class JavaScriptCodeFixerTest {

    @Test
    void should_fix_multi_line_code_when_result_is_not_logged_to_console() {
        String code =
                "const startDate = new Date('Feb 21, 1988 17:00:00');\nconst endDate = new Date('Apr 12, 2014 04:00:00');\nconst diff = endDate - startDate;\nconst result = diff / (1000*60*60);\n;const startDate = new Date('Feb 21, 1988 17:00:00');\nconst endDate = new Date('Apr 12, 2014 04:00:00');\nconst diff = endDate - startDate;\nconst result = diff / (1000*60*60);\n";

        String result = JavaScriptCodeFixer.fixIfNoLogToConsole(code + "result");

        assertThat(result).isEqualTo(code + "console.log(result);");
    }

    @Test
    void should_not_fix_multi_line_code_when_result_is_logged_to_console() {
        String code =
                "const startDate = new Date('Feb 21, 1988 17:00:00');\nconst endDate = new Date('Apr 12, 2014 04:00:00');\nconst diff = endDate - startDate;\nconst result = diff / (1000*60*60);\nconsole.log(result);";

        String result = JavaScriptCodeFixer.fixIfNoLogToConsole(code);

        assertThat(result).isEqualTo(code);
    }

    @Test
    void should_fix_one_line_code_when_result_is_not_logged_to_console() {
        String code =
                "const start = new Date('1988-02-21T17:00:00'); const end = new Date('2014-04-12T04:00:00'); const hours = (end - start) / (1000 * 60 * 60); ";

        String result = JavaScriptCodeFixer.fixIfNoLogToConsole(code + "hours");

        assertThat(result).isEqualTo(code + "console.log(hours);");
    }

    @Test
    void should_not_fix_one_line_code_when_result_is_logged_to_console() {
        String code =
                "const start = new Date('1988-02-21T17:00:00'); const end = new Date('2014-04-12T04:00:00'); const hours = (end - start) / (1000 * 60 * 60); console.log(hours);";

        String result = JavaScriptCodeFixer.fixIfNoLogToConsole(code);

        assertThat(result).isEqualTo(code);
    }

    @Test
    void should_fix_one_statement_when_result_is_not_logged_to_console() {
        String code = "Math.sqrt(49506838032859)";

        String result = JavaScriptCodeFixer.fixIfNoLogToConsole(code);

        assertThat(result).isEqualTo("console.log(Math.sqrt(49506838032859));");
    }

    @Test
    void should_not_fix_one_statement_when_result_is_logged_to_console() {
        String code = "console.log(Math.sqrt(49506838032859));";

        String result = JavaScriptCodeFixer.fixIfNoLogToConsole(code);

        assertThat(result).isEqualTo(code);
    }

    @Test
    void should_wrap_full_expression_for_single_line_code_with_spaces() {
        assertThat(JavaScriptCodeFixer.fixIfNoLogToConsole("2 + 3")).isEqualTo("console.log(2 + 3);");
        assertThat(JavaScriptCodeFixer.fixIfNoLogToConsole("Math.min(3, 7)")).isEqualTo("console.log(Math.min(3, 7));");
    }

    @Test
    void should_wrap_full_last_expression_when_single_line_has_preceding_statements() {
        String code = "const a = 2; const b = 3; a + b";
        assertThat(JavaScriptCodeFixer.fixIfNoLogToConsole(code))
                .isEqualTo("const a = 2; const b = 3; console.log(a + b);");
    }

    @ParameterizedTest
    @ValueSource(strings = {"}", "});", "];", "  }"})
    void should_not_fix_multi_line_code_ending_with_a_closing_bracket(String lastLine) {
        String code = "for (let i = 1; i <= 3; i++) {\n  console.log(i * i);\n" + lastLine;

        String result = JavaScriptCodeFixer.fixIfNoLogToConsole(code);

        assertThat(result).isEqualTo(code);
    }

    @Test
    void should_not_fix_multi_line_code_ending_with_a_comment() {
        String code = "const x = 6;\nconsole.log(x * 7);\n// done";

        String result = JavaScriptCodeFixer.fixIfNoLogToConsole(code);

        assertThat(result).isEqualTo(code);
    }

    @Test
    void should_not_fix_multi_line_code_when_indented_result_is_logged_to_console() {
        String code = "function double(n) {\n  return n * 2;\n}\n  console.log(double(21));";

        String result = JavaScriptCodeFixer.fixIfNoLogToConsole(code);

        assertThat(result).isEqualTo(code);
    }

    @Test
    void should_wrap_only_the_last_statement_of_the_last_line() {
        String code = "const nums = [3, 1, 2];\nnums.sort(); nums.join(',')";

        String result = JavaScriptCodeFixer.fixIfNoLogToConsole(code);

        assertThat(result).isEqualTo("const nums = [3, 1, 2];\nnums.sort(); console.log(nums.join(','));");
    }

    @Test
    void should_wrap_last_line_that_ends_with_a_semicolon() {
        String code = "const x = 6;\nconst y = 7;\nx * y;";

        String result = JavaScriptCodeFixer.fixIfNoLogToConsole(code);

        assertThat(result).isEqualTo("const x = 6;\nconst y = 7;\nconsole.log(x * y);");
    }

    @Test
    void should_end_the_line_comment_before_closing_console_log() {
        String code = "const x = 6;\nconst y = 7;\nx * y // the answer";

        String result = JavaScriptCodeFixer.fixIfNoLogToConsole(code);

        assertThat(result).isEqualTo("const x = 6;\nconst y = 7;\nconsole.log(x * y // the answer\n);");
    }

    @Test
    void should_end_the_line_comment_before_closing_console_log_for_single_line_code() {
        String result = JavaScriptCodeFixer.fixIfNoLogToConsole("6 * 7 // the answer");

        assertThat(result).isEqualTo("console.log(6 * 7 // the answer\n);");
    }

    @Test
    void should_keep_the_comment_after_the_last_statement() {
        String code = "const x = 6;\nconst y = 7;\nx * y; // the answer";

        String result = JavaScriptCodeFixer.fixIfNoLogToConsole(code);

        assertThat(result).isEqualTo("const x = 6;\nconst y = 7;\nconsole.log(x * y); // the answer");
    }

    @Test
    void should_keep_the_comment_after_the_last_statement_for_single_line_code() {
        String result = JavaScriptCodeFixer.fixIfNoLogToConsole("const x = 6; x * 7; // the answer");

        assertThat(result).isEqualTo("const x = 6; console.log(x * 7); // the answer");
    }

    @Test
    void should_not_fix_code_when_result_before_the_comment_is_logged_to_console() {
        String code = "const x = 6;\nconsole.log(x * 7); // the answer";

        String result = JavaScriptCodeFixer.fixIfNoLogToConsole(code);

        assertThat(result).isEqualTo(code);
    }
}
