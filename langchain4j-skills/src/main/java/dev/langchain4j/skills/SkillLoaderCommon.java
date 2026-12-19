package dev.langchain4j.skills;

import static dev.langchain4j.internal.Utils.isNullOrBlank;
import static java.util.stream.Collectors.joining;
import static java.util.stream.StreamSupport.stream;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.MalformedInputException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.commonmark.ext.front.matter.YamlFrontMatterExtension;
import org.commonmark.ext.front.matter.YamlFrontMatterVisitor;
import org.commonmark.node.Node;
import org.commonmark.parser.Parser;
import org.slf4j.Logger;

/**
 * Shared utilities for skill loaders ({@link FileSystemSkillLoader}, {@link ClassPathSkillLoader}).
 */
class SkillLoaderCommon {

    static final Parser PARSER = Parser.builder()
            .extensions(List.of(YamlFrontMatterExtension.create()))
            .build();

    private static final Pattern FOLDED_BLOCK_INDICATOR = Pattern.compile(">(?:[-+]?[1-9]?|[1-9][-+])\\s*(?:#.*)?");
    private static final Pattern FRONT_MATTER_END = Pattern.compile("(?:---|\\.\\.\\.)\\s*");

    private SkillLoaderCommon() {}

    static Map<String, List<String>> parseFrontMatter(String markdown) {
        Node document = PARSER.parse(markdown);
        YamlFrontMatterVisitor visitor = new YamlFrontMatterVisitor();
        document.accept(visitor);
        Map<String, List<String>> data = visitor.getData();

        // YamlFrontMatterVisitor understands single-line values and "|" literal blocks only:
        // it returns ">" for a folded block and drops the continuation lines of a multi-line plain value
        List<String> frontMatterLines = frontMatterLines(markdown);
        Map<String, List<String>> result = new LinkedHashMap<>(data);
        data.forEach((key, values) -> {
            if (values.size() == 1) {
                String folded = foldedValue(frontMatterLines, key);
                if (folded != null) {
                    result.put(key, List.of(folded));
                }
            }
        });
        return result;
    }

    private static List<String> frontMatterLines(String markdown) {
        String[] lines = markdown.split("\\r?\\n|\\r", -1);
        List<String> frontMatterLines = new ArrayList<>();
        if (lines.length == 0 || !lines[0].strip().equals("---")) {
            return frontMatterLines;
        }
        for (int i = 1; i < lines.length; i++) {
            if (FRONT_MATTER_END.matcher(lines[i]).matches()) {
                return frontMatterLines;
            }
            frontMatterLines.add(lines[i]);
        }
        return List.of();
    }

    /**
     * Returns the value of the top-level {@code key} folded the way YAML folds it, if it is a folded block
     * ({@code key: >}) or a plain value that continues on indented lines. Returns {@code null} otherwise,
     * so that the value read by {@link YamlFrontMatterVisitor} is kept.
     */
    private static String foldedValue(List<String> frontMatterLines, String key) {
        Pattern keyLine = Pattern.compile(Pattern.quote(key) + "\\s*:(?:\\s+(.*))?");
        for (int i = 0; i < frontMatterLines.size(); i++) {
            Matcher matcher = keyLine.matcher(frontMatterLines.get(i));
            if (!matcher.matches()) {
                continue;
            }
            String value = matcher.group(1) == null ? "" : matcher.group(1).strip();
            List<String> continuation = continuationLines(frontMatterLines, i + 1);
            if (FOLDED_BLOCK_INDICATOR.matcher(value).matches()) {
                return fold(continuation);
            }
            if (!value.isEmpty() && !continuation.isEmpty() && isPlainScalarStart(value)) {
                List<String> lines = new ArrayList<>();
                lines.add(value);
                lines.addAll(continuation);
                return fold(lines);
            }
            return null;
        }
        return null;
    }

    private static List<String> continuationLines(List<String> frontMatterLines, int from) {
        int end = from;
        while (end < frontMatterLines.size()) {
            String line = frontMatterLines.get(end);
            if (!line.isBlank() && !Character.isWhitespace(line.charAt(0))) {
                break;
            }
            end++;
        }
        while (end > from && frontMatterLines.get(end - 1).isBlank()) {
            end--;
        }
        return frontMatterLines.subList(from, end);
    }

    private static boolean isPlainScalarStart(String value) {
        return "|\"'[{&*!#%@`".indexOf(value.charAt(0)) == -1;
    }

    /**
     * Joins lines with a space; an empty line becomes a line break.
     */
    private static String fold(List<String> lines) {
        StringBuilder folded = new StringBuilder();
        boolean lineBreak = true;
        for (String line : lines) {
            String stripped = line.strip();
            if (stripped.isEmpty()) {
                folded.append('\n');
                lineBreak = true;
            } else {
                if (!lineBreak) {
                    folded.append(' ');
                }
                folded.append(stripped);
                lineBreak = false;
            }
        }
        return folded.toString().strip();
    }

    static String extractContent(String markdown) {
        if (markdown.startsWith("---")) {
            int secondDelimiter = markdown.indexOf("\n---", 3);
            if (secondDelimiter != -1) {
                return markdown.substring(secondDelimiter + 4).trim();
            }
        }
        return markdown;
    }

    static String getSingle(Map<String, List<String>> map, String key) {
        return map.getOrDefault(key, List.of()).stream().findFirst().orElse(null);
    }

    static String readSkillMarkdown(Path realSkillDirectory) throws IOException {
        return readFileInsideSkillDirectory(realSkillDirectory.resolve("SKILL.md"), realSkillDirectory);
    }

    static List<DefaultSkillResource> loadResources(Path realSkillDirectory, Logger log) {
        try (Stream<Path> files = Files.walk(realSkillDirectory)) {
            return files.filter(Files::isRegularFile)
                    .filter(path -> !path.getFileName().toString().equals("SKILL.md"))
                    .filter(path -> !realSkillDirectory.relativize(path).startsWith("scripts"))
                    .map(path -> loadResource(path, realSkillDirectory, log))
                    .filter(Objects::nonNull)
                    .toList();
        } catch (IOException | UncheckedIOException e) {
            throw new RuntimeException("Failed to load skill resources from " + realSkillDirectory, e);
        }
    }

    private static DefaultSkillResource loadResource(Path path, Path realSkillDirectory, Logger log) {
        try {
            String content = readFileInsideSkillDirectory(path, realSkillDirectory);
            if (isNullOrBlank(content)) {
                return null;
            }
            String relativePath = stream(realSkillDirectory.relativize(path).spliterator(), false)
                    .map(Path::toString)
                    .collect(joining("/"));
            return SkillResource.builder()
                    .relativePath(relativePath)
                    .content(content)
                    .build();
        } catch (MalformedInputException e) {
            log.warn("Skipping binary file that cannot be read as UTF-8 text: {}", path);
            return null;
        } catch (IOException e) {
            throw new RuntimeException("Failed to load skill resource from " + path, e);
        }
    }

    private static String readFileInsideSkillDirectory(Path file, Path realSkillDirectory) throws IOException {
        Path realFile = file.toRealPath();
        if (!realFile.startsWith(realSkillDirectory)) {
            throw new IllegalArgumentException(
                    ("'%s' is a symbolic link to a file outside of the skill directory '%s'. "
                                    + "Copy the file into the skill directory instead.")
                            .formatted(file, realSkillDirectory));
        }
        return Files.readString(realFile);
    }
}
