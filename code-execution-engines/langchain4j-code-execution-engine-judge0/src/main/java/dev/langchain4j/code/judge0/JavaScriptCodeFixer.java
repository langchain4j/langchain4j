package dev.langchain4j.code.judge0;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

class JavaScriptCodeFixer {

    private static final Logger log = LoggerFactory.getLogger(JavaScriptCodeFixer.class);

    static String fixIfNoLogToConsole(String code) {
        if (code.contains("\n")) {
            return fixIfNoLogToConsole(code, "\n");
        }
        return fixSingleLineIfNoLogToConsole(code);
    }

    private static String fixIfNoLogToConsole(String code, String separator) {
        String[] parts = code.split(separator);
        String lastPart = parts[parts.length - 1];
        String fixedLastPart = fixLastLineIfNoLogToConsole(lastPart);
        if (fixedLastPart.equals(lastPart)) {
            return code;
        }

        parts[parts.length - 1] = fixedLastPart;
        String fixedCode = String.join(separator, parts);
        log.debug("The following code \"{}\" was fixed: \"{}\"", code, fixedCode);
        return fixedCode;
    }

    private static String fixLastLineIfNoLogToConsole(String line) {
        String trimmed = line.strip();
        if (trimmed.isEmpty() || trimmed.startsWith("//") || startsWithClosingBracket(trimmed)) {
            // A comment has no value to log, and a line starting with a closing bracket ends a statement that
            // starts on an earlier line, so wrapping it alone would break the code
            return line;
        }

        // A trailing semicolon ends the last statement, it does not start an empty one
        String statements = trimmed.endsWith(";") ? line.substring(0, line.lastIndexOf(';')) : line;
        String fixedStatements = fixSingleLineIfNoLogToConsole(statements);
        return fixedStatements.equals(statements) ? line : fixedStatements;
    }

    private static boolean startsWithClosingBracket(String trimmed) {
        char first = trimmed.charAt(0);
        return first == '}' || first == ')' || first == ']';
    }

    private static String fixSingleLineIfNoLogToConsole(String code) {
        int lastSemicolon = code.lastIndexOf(';');
        String trailing = code.substring(lastSemicolon + 1);
        String statement = trailing.trim();
        if (statement.isEmpty() || statement.startsWith("console.log")) {
            return code;
        }
        if (statement.startsWith("//")) {
            // A comment after the last statement, e.g. "result; // the answer": wrap the statement, keep the comment
            String beforeComment = code.substring(0, lastSemicolon);
            String fixedBeforeComment = fixSingleLineIfNoLogToConsole(beforeComment);
            return fixedBeforeComment.equals(beforeComment) ? code : fixedBeforeComment + trailing;
        }

        String prefix = code.substring(0, lastSemicolon + 1);
        String leadingWhitespace = trailing.substring(0, trailing.indexOf(statement));
        // A line comment would also comment out the closing parenthesis, so it goes on the next line
        String closing = statement.contains("//") ? "\n);" : ");";
        String fixedCode = prefix + leadingWhitespace + "console.log(" + statement + closing;
        log.debug("The following code \"{}\" was fixed: \"{}\"", code, fixedCode);
        return fixedCode;
    }
}
