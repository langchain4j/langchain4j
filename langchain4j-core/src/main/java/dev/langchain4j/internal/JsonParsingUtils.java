package dev.langchain4j.internal;

import dev.langchain4j.Internal;

@Internal
public class JsonParsingUtils {

    @FunctionalInterface
    public interface ThrowingFunction<T, R> {
        R apply(T t) throws Exception;
    }

    public record ParsedJson<T>(T value, String json) {}

    public static <T> ParsedJson<T> extractAndParseJson(String text, Class<T> type) throws Exception {
        return extractAndParseJson(text, s -> Json.fromJson(s, type));
    }

    public static <T> ParsedJson<T> extractAndParseJson(String text, ThrowingFunction<String, T> parser)
            throws Exception {
        Exception parseException = null;
        try {
            return new ParsedJson<>(parser.apply(text), text);
        } catch (Exception ex) {
            // Temporarily ignore parsing errors and try to find a JSON block in the text
            parseException = ex;
        }

        int index = text.length();
        while (true) {

            int jsonEnd = findJsonEnd(text, index);
            if (jsonEnd < 0) {
                throw parseException;
            }

            char closingBrace = text.charAt(jsonEnd);
            int jsonStart = findJsonStart(text, jsonEnd, closingBrace);
            if (jsonStart < 0) {
                // An unmatched closing bracket (e.g. "(0, 1]" in the text after the JSON): skip it
                // and continue with the previous closing bracket
                index = jsonEnd - 1;
                continue;
            }

            char openingBrace = closingBrace == '}' ? '{' : '[';
            if (jsonStart > 0 && text.charAt(jsonStart - 1) == openingBrace) {
                // A block such as "[[...]" or "{{...}" is invalid: reject it as a whole and
                // continue before it, instead of extracting a block nested inside it
                index = jsonStart;
                continue;
            }

            try {
                String tentativeJson = text.substring(jsonStart, jsonEnd + 1);
                return new ParsedJson<>(parser.apply(tentativeJson), tentativeJson);
            } catch (Exception ignored) {
                // If parsing fails, try to extract a JSON block from the text
            }
            index = jsonStart; // Move to the next character after the found JSON block
        }
    }

    private static int findJsonEnd(String text, int fromIndex) {
        int jsonMapEnd = text.lastIndexOf('}', fromIndex);
        int jsonListEnd = text.lastIndexOf(']', fromIndex);
        return Math.max(jsonMapEnd, jsonListEnd);
    }

    private static int findJsonStart(String text, int jsonEnd, char closingBrace) {
        char openingBrace = closingBrace == '}' ? '{' : '[';
        int braceCount = 0;

        for (int i = jsonEnd; i >= 0; i--) {
            char c = text.charAt(i);
            if (c == '"' && !isEscaped(text, i)) {
                i--;
                while (i >= 0) {
                    if (text.charAt(i) == '"' && !isEscaped(text, i)) {
                        break;
                    }
                    i--;
                }
                continue;
            }
            if (c == openingBrace) {
                braceCount++;
                if (braceCount == 0) {
                    return i;
                }
            } else if (c == closingBrace) {
                braceCount--;
            }
        }
        return -1;
    }

    private static boolean isEscaped(String text, int index) {
        int backslashCount = 0;
        int i = index - 1;
        while (i >= 0 && text.charAt(i) == '\\') {
            backslashCount++;
            i--;
        }
        return backslashCount % 2 != 0;
    }
}
