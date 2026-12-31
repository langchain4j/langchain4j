package dev.langchain4j.docs.reference;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.File;
import java.io.IOException;
import java.io.StringWriter;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import javax.tools.Diagnostic;
import javax.tools.DocumentationTool;
import javax.tools.JavaFileObject;
import javax.tools.ToolProvider;

/**
 * Writes the reference data of the documentation: one JSON file per artifact of {@code langchain4j-bom}, with the
 * builder options of every model, store, retriever and search engine class in it.
 *
 * <pre>
 * ReferenceGenerator --repository &lt;repository root&gt; --output &lt;folder&gt; --overrides &lt;folder&gt;
 *                    [--artifacts &lt;artifactId&gt;,&lt;artifactId&gt;...] [--verbose]
 * </pre>
 *
 * With {@code --artifacts}, only those artifacts are read (and the output folder then holds only their files).
 * {@code --verbose} also lists the integration classes that have no builder factory (a static {@code builder()} or {@code ...Builder()} method), and the contract tests
 * that were skipped, that build no reference class, or whose capability values could not be read.
 *
 * The sources are read by the JDK's Javadoc tool with {@link ReferenceDoclet}. Third-party libraries are not on the
 * class path: their types keep the name written in the source, which is all the reference needs.
 */
public final class ReferenceGenerator {

    /** A Maven module whose classes go into the reference. */
    record Module(Path sources, String groupId, String artifactId, String releaseLine) {}

    /**
     * The outcome of a run: whether it worked, the problems found (they stop the run), the builders that could not be
     * read (they do not stop it) and the counts.
     */
    record Result(
            boolean success,
            List<String> problems,
            List<String> unreadable,
            List<String> withoutBuilder,
            List<String> contractTests,
            Map<String, Object> statistics) {}

    private static final Pattern DEPENDENCY = Pattern.compile("<dependency>(.*?)</dependency>", Pattern.DOTALL);
    private static final Map<String, String> BOM_LINES =
            Map.of("${langchain4j.stable.version}", "core", "${langchain4j.beta.version}", "beta");
    private static final int MAX_SOURCE_ERRORS = 20;
    private static final Set<String> OPTIONS_WITH_VALUE = Set.of("--repository", "--output", "--overrides", "--artifacts");
    private static final String USAGE = "usage: ReferenceGenerator --repository <folder> --output <folder>"
            + " --overrides <folder> [--artifacts <artifactId>,<artifactId>...] [--verbose]";
    private static final Pattern ARTIFACT_ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]*");
    private static final Set<String> SKIPPED_FOLDERS = Set.of(".git", "target", "node_modules", "docs");

    private ReferenceGenerator() {}

    public static void main(String[] args) throws IOException {
        Map<String, String> options = parseArguments(args);
        Path repository = Path.of(options.get("--repository")).toAbsolutePath().normalize();
        List<Module> modules = findModules(repository);
        List<Path> extraSources = List.of();
        if (options.containsKey("--artifacts")) {
            Set<String> artifacts = new TreeSet<>(List.of(options.get("--artifacts").split(",")));
            modules = modules.stream()
                    .filter(module -> artifacts.contains(module.artifactId()))
                    .toList();
            modules.forEach(module -> artifacts.remove(module.artifactId()));
            if (!artifacts.isEmpty()) {
                throw new IllegalArgumentException("--artifacts names artifacts that langchain4j-bom does not publish or"
                        + " that have no main sources: " + String.join(", ", artifacts));
            }
            extraSources = List.of(repository.resolve("langchain4j-core/src/main/java"));
        }
        long start = System.nanoTime();
        Result result = generate(
                modules,
                extraSources,
                Path.of(options.get("--output")).toAbsolutePath().normalize(),
                Path.of(options.get("--overrides")).toAbsolutePath().normalize());
        long seconds = (System.nanoTime() - start) / 1_000_000_000L;
        result.statistics().forEach((name, value) -> System.out.println(name + ": " + value));
        System.out.println("modules: " + modules.size() + ", time: " + seconds + " s");
        result.unreadable().forEach(builder -> System.out.println("not read: " + builder));
        if (options.containsKey("--verbose")) {
            result.withoutBuilder().forEach(type -> System.out.println("no builder factory: " + type));
            result.contractTests().forEach(note -> System.out.println("contract test: " + note));
        }
        result.problems().forEach(System.err::println);
        if (!result.success()) {
            throw new IllegalStateException("the reference data was not written, see the problems above");
        }
    }

    private static Map<String, String> parseArguments(String[] args) {
        Map<String, String> options = new LinkedHashMap<>();
        for (int i = 0; i < args.length; i++) {
            if (args[i].equals("--verbose")) {
                options.put(args[i], "true");
            } else if (OPTIONS_WITH_VALUE.contains(args[i]) && i + 1 < args.length) {
                options.put(args[i], args[++i]);
            } else {
                throw new IllegalArgumentException("unknown or incomplete argument " + args[i] + "\n" + USAGE);
            }
        }
        for (String required : List.of("--repository", "--output", "--overrides")) {
            if (!options.containsKey(required)) {
                throw new IllegalArgumentException(required + " is missing\n" + USAGE);
            }
        }
        return options;
    }

    /** The modules of the repository that {@code langchain4j-bom} publishes and that have main sources. */
    static List<Module> findModules(Path repository) throws IOException {
        Map<String, String> releaseLines = bomReleaseLines(repository.resolve("langchain4j-bom/pom.xml"));
        List<Module> modules = new ArrayList<>();
        try (Stream<Path> poms = Files.walk(repository)
                .filter(path -> path.getFileName().toString().equals("pom.xml"))
                .filter(path -> !isSkipped(repository.relativize(path)))) {
            for (Path pom : poms.sorted().toList()) {
                Path sources = pom.resolveSibling("src/main/java");
                Optional<String> artifactId = artifactId(Files.readString(pom, UTF_8));
                if (artifactId.isPresent() && releaseLines.containsKey(artifactId.get()) && Files.isDirectory(sources)) {
                    modules.add(new Module(
                            sources, "dev.langchain4j", artifactId.get(), releaseLines.get(artifactId.get())));
                }
            }
        }
        modules.sort(Comparator.comparing(Module::artifactId));
        return modules;
    }

    private static boolean isSkipped(Path relative) {
        for (Path part : relative) {
            if (SKIPPED_FOLDERS.contains(part.toString())) {
                return true;
            }
        }
        return false;
    }

    /** Maps each {@code dev.langchain4j} artifact of the BOM to its release line ({@code core} or {@code beta}). */
    static Map<String, String> bomReleaseLines(Path bom) throws IOException {
        String xml = withoutComments(Files.readString(bom, UTF_8));
        Map<String, String> lines = new LinkedHashMap<>();
        Matcher dependency = DEPENDENCY.matcher(xml);
        while (dependency.find()) {
            String body = dependency.group(1);
            String line = element(body, "version").map(BOM_LINES::get).orElse("");
            boolean ours = element(body, "groupId").filter("dev.langchain4j"::equals).isPresent();
            Optional<String> artifactId = element(body, "artifactId");
            if (ours && !line.isEmpty() && artifactId.isPresent()) {
                lines.put(artifactId.get(), line);
            }
        }
        return lines;
    }

    private static Optional<String> artifactId(String pom) {
        String xml = withoutComments(pom).replaceAll("(?s)<parent>.*?</parent>", "");
        return element(xml, "artifactId");
    }

    private static String withoutComments(String xml) {
        return xml.replaceAll("(?s)<!--.*?-->", "");
    }

    private static Optional<String> element(String xml, String name) {
        Matcher matcher = Pattern.compile("<" + name + ">\\s*([^<]*?)\\s*</" + name + ">").matcher(xml);
        return matcher.find() ? Optional.of(matcher.group(1)) : Optional.empty();
    }

    /**
     * Runs {@link ReferenceDoclet} over the sources of {@code modules}. {@code extraSources} are source folders that
     * are only read to resolve types (for example the core interfaces), not written to the reference.
     */
    static Result generate(List<Module> modules, List<Path> extraSources, Path output, Path overrides)
            throws IOException {
        Path outputFolder = output.toAbsolutePath().normalize();
        Path overridesFolder = overrides.toAbsolutePath().normalize();
        if (outputFolder.startsWith(overridesFolder) || overridesFolder.startsWith(outputFolder)) {
            return new Result(
                    false,
                    List.of("the output folder " + outputFolder + " and the overrides folder " + overridesFolder
                            + " must not be the same or inside each other: the output folder is written by the generator"),
                    List.of(),
                    List.of(),
                    List.of(),
                    Map.of());
        }
        Path work = Files.createTempDirectory("lc4j-reference-");
        try {
            Path modulesFile = work.resolve("modules.tsv");
            Path reportFile = work.resolve("report.json");
            Path testsFile = work.resolve("tests.txt");
            // the doclet writes here, and the files are copied to the output folder only when the whole run succeeds
            Path staged = work.resolve("output");
            Files.writeString(
                    testsFile,
                    Stream.concat(modules.stream().map(Module::sources), extraSources.stream())
                            .map(ReferenceGenerator::testSources)
                            .filter(Files::isDirectory)
                            .map(Path::toString)
                            .distinct()
                            .collect(Collectors.joining("\n", "", "\n")),
                    UTF_8);
            Files.writeString(
                    modulesFile,
                    modules.stream()
                            .map(module -> String.join(
                                    "\t",
                                    module.sources().toAbsolutePath().normalize().toString(),
                                    module.groupId(),
                                    module.artifactId(),
                                    module.releaseLine()))
                            .collect(Collectors.joining("\n", "", "\n")),
                    UTF_8);
            String sourcePath = Stream.concat(modules.stream().map(Module::sources), extraSources.stream())
                    .map(path -> path.toAbsolutePath().normalize().toString())
                    .distinct()
                    .collect(Collectors.joining(File.pathSeparator));
            List<String> options = List.of(
                    "--ignore-source-errors",
                    "-Xmaxerrs",
                    String.valueOf(Integer.MAX_VALUE),
                    "-quiet",
                    "-encoding",
                    "UTF-8",
                    "-sourcepath",
                    sourcePath,
                    "-subpackages",
                    "dev.langchain4j",
                    "--modules",
                    modulesFile.toString(),
                    "--tests",
                    testsFile.toString(),
                    "--output",
                    staged.toString(),
                    "--overrides",
                    overrides.toString(),
                    "--report",
                    reportFile.toString());

            List<Diagnostic<? extends JavaFileObject>> toolErrors = new ArrayList<>();
            List<Diagnostic<? extends JavaFileObject>> sourceErrors = new ArrayList<>();
            DocumentationTool tool = ToolProvider.getSystemDocumentationTool();
            if (tool == null) {
                return new Result(
                        false,
                        List.of("this Java has no Javadoc tool: run the generator with a JDK"),
                        List.of(),
                        List.of(),
                        List.of(),
                        Map.of());
            }
            DocumentationTool.DocumentationTask task = tool.getTask(
                    new StringWriter(),
                    null,
                    diagnostic -> {
                        if (diagnostic.getKind() != Diagnostic.Kind.ERROR) {
                            return;
                        }
                        if (diagnostic.getSource() == null) {
                            toolErrors.add(diagnostic);
                        } else if (sourceErrors.size() < MAX_SOURCE_ERRORS) {
                            sourceErrors.add(diagnostic);
                        }
                    },
                    ReferenceDoclet.class,
                    options,
                    null);
            boolean finished = task.call();

            if (!Files.exists(reportFile)) {
                List<String> problems = new ArrayList<>();
                problems.add("the Javadoc tool stopped before the reference doclet ran");
                problems.addAll(toolProblems(toolErrors, sourceErrors));
                return new Result(false, problems, List.of(), List.of(), List.of(), Map.of());
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> report = (Map<String, Object>) Json.parse(Files.readString(reportFile, UTF_8));
            @SuppressWarnings("unchecked")
            List<String> problems = (List<String>) report.get("problems");
            @SuppressWarnings("unchecked")
            List<String> unreadable = (List<String>) report.get("unreadable");
            @SuppressWarnings("unchecked")
            List<String> withoutBuilder = (List<String>) report.get("withoutBuilder");
            @SuppressWarnings("unchecked")
            List<String> contractTests = (List<String>) report.get("contractTests");
            @SuppressWarnings("unchecked")
            Map<String, Object> statistics = (Map<String, Object>) report.get("statistics");
            if (!finished && problems.isEmpty()) {
                problems = new ArrayList<>();
                problems.add("the Javadoc tool reported errors");
                problems.addAll(toolProblems(toolErrors, sourceErrors));
            }
            boolean success = finished && problems.isEmpty();
            if (success) {
                publish(staged, outputFolder);
            }
            return new Result(success, problems, unreadable, withoutBuilder, contractTests, statistics);
        } finally {
            deleteRecursively(work);
        }
    }

    /**
     * Copies the files of a successful run to the output folder: the artifact files first (only those that changed),
     * then it deletes the artifact files that the previous index lists and that this run did not write, and writes
     * the index last. Other files of the output folder are left alone.
     */
    private static void publish(Path staged, Path output) throws IOException {
        Files.createDirectories(output);
        Set<Path> previous = previousArtifactFiles(output);
        Set<Path> written = new HashSet<>();
        try (Stream<Path> files = Files.list(staged)) {
            for (Path file : files.sorted().toList()) {
                Path target = output.resolve(file.getFileName().toString());
                written.add(target);
                if (!file.getFileName().toString().equals(ReferenceDoclet.INDEX_FILE)) {
                    copyIfChanged(file, target);
                }
            }
        }
        for (Path path : previous) {
            if (!written.contains(path)) {
                Files.deleteIfExists(path);
            }
        }
        copyIfChanged(staged.resolve(ReferenceDoclet.INDEX_FILE), output.resolve(ReferenceDoclet.INDEX_FILE));
    }

    private static void copyIfChanged(Path source, Path target) throws IOException {
        if (!Files.exists(target) || Files.mismatch(source, target) != -1) {
            Files.copy(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /**
     * The artifact files that the index of the previous run lists. Only plain file names directly in the output folder
     * count, so an index that was edited by hand cannot make the generator delete other files.
     */
    private static Set<Path> previousArtifactFiles(Path output) throws IOException {
        Path index = output.resolve(ReferenceDoclet.INDEX_FILE);
        if (!Files.exists(index)) {
            return Set.of();
        }
        Set<Path> files = new HashSet<>();
        try {
            if (Json.parse(Files.readString(index, UTF_8)) instanceof Map<?, ?> root
                    && root.get("classes") instanceof Map<?, ?> classes) {
                for (Object artifactId : classes.values()) {
                    if (artifactId instanceof String name && ARTIFACT_ID.matcher(name).matches()) {
                        files.add(output.resolve(name + ".json"));
                    }
                }
            }
        } catch (IllegalArgumentException e) {
            return Set.of();
        }
        return files;
    }

    private static List<String> toolProblems(
            List<Diagnostic<? extends JavaFileObject>> toolErrors,
            List<Diagnostic<? extends JavaFileObject>> sourceErrors) {
        List<String> problems = new ArrayList<>();
        toolErrors.forEach(error -> problems.add(error.getMessage(null)));
        if (!sourceErrors.isEmpty()) {
            problems.add("the first errors in the sources (classes that are not on the class path are expected):");
        }
        sourceErrors.forEach(error -> problems.add(
                error.getSource().getName() + ":" + error.getLineNumber() + ": " + error.getMessage(null)));
        return problems;
    }

    /** The test sources next to {@code src/main/java}: {@code src/test/java}. */
    private static Path testSources(Path mainSources) {
        Path normalized = mainSources.toAbsolutePath().normalize();
        return normalized.getParent().resolveSibling("test").resolve("java");
    }

    private static void deleteRecursively(Path folder) {
        try (Stream<Path> paths = Files.walk(folder)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.delete(path);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
