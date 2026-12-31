package dev.langchain4j.docs.reference;

import static java.nio.charset.StandardCharsets.UTF_8;

import com.sun.source.doctree.DocCommentTree;
import com.sun.source.doctree.DeprecatedTree;
import com.sun.source.doctree.DocTree;
import com.sun.source.doctree.SinceTree;
import com.sun.source.tree.AssignmentTree;
import com.sun.source.tree.ClassTree;
import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.CompoundAssignmentTree;
import com.sun.source.tree.ExpressionStatementTree;
import com.sun.source.tree.ExpressionTree;
import com.sun.source.tree.IdentifierTree;
import com.sun.source.tree.LiteralTree;
import com.sun.source.tree.MemberSelectTree;
import com.sun.source.tree.MethodInvocationTree;
import com.sun.source.tree.MethodTree;
import com.sun.source.tree.NewClassTree;
import com.sun.source.tree.PrimitiveTypeTree;
import com.sun.source.tree.VariableTree;
import com.sun.source.tree.Tree;
import com.sun.source.tree.ParenthesizedTree;
import com.sun.source.tree.UnaryTree;
import com.sun.source.tree.ImportTree;
import com.sun.source.util.DocTrees;
import com.sun.source.util.TreePath;
import com.sun.source.util.JavacTask;
import com.sun.source.util.TreeScanner;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import javax.lang.model.SourceVersion;
import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.Modifier;
import javax.lang.model.element.TypeElement;
import javax.lang.model.element.VariableElement;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.TypeKind;
import javax.lang.model.type.TypeMirror;
import javax.lang.model.util.ElementFilter;
import jdk.javadoc.doclet.Doclet;
import jdk.javadoc.doclet.DocletEnvironment;
import jdk.javadoc.doclet.Reporter;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;

/**
 * Reads the builders of the integration classes and writes one JSON file per artifact. Started by
 * {@link ReferenceGenerator}, which passes the modules, the output and overrides folders, and the report file.
 */
public class ReferenceDoclet implements Doclet {

    /** The interfaces whose implementations go into the reference. */
    static final Set<String> INTEGRATION_INTERFACES = Set.of(
            "dev.langchain4j.code.CodeExecutionEngine",
            "dev.langchain4j.data.document.DocumentParser",
            "dev.langchain4j.model.TokenCountEstimator",
            "dev.langchain4j.model.audio.AudioTranscriptionModel",
            "dev.langchain4j.model.audio.TextToSpeechModel",
            "dev.langchain4j.model.chat.BatchChatModel",
            "dev.langchain4j.model.chat.ChatModel",
            "dev.langchain4j.model.catalog.ModelCatalog",
            "dev.langchain4j.model.chat.StreamingChatModel",
            "dev.langchain4j.model.decision.DecisionModel",
            "dev.langchain4j.model.embedding.BatchEmbeddingModel",
            "dev.langchain4j.model.embedding.EmbeddingModel",
            "dev.langchain4j.model.image.BatchImageModel",
            "dev.langchain4j.model.image.ImageModel",
            "dev.langchain4j.model.language.LanguageModel",
            "dev.langchain4j.model.language.StreamingLanguageModel",
            "dev.langchain4j.model.moderation.ModerationModel",
            "dev.langchain4j.model.scoring.ScoringModel",
            "dev.langchain4j.rag.content.retriever.ContentRetriever",
            "dev.langchain4j.store.embedding.EmbeddingStore",
            "dev.langchain4j.store.memory.chat.ChatMemoryStore",
            "dev.langchain4j.web.search.WebSearchEngine");

    private static final String EXPERIMENTAL = "dev.langchain4j.Experimental";
    static final String INDEX_FILE = "index.json";
    private static final Set<String> INTEGRATION_INTERFACE_NAMES = INTEGRATION_INTERFACES.stream()
            .map(name -> name.substring(name.lastIndexOf('.') + 1))
            .collect(Collectors.toSet());
    private static final Pattern QUALIFIED_TYPE =
            Pattern.compile("\\b((?:[a-z_][a-z0-9_]*\\.)+)([A-Za-z_][A-Za-z0-9_]*)");
    private static final Set<String> NOT_OPTIONS = Set.of("build", "toString", "equals", "hashCode");
    private static final Set<String> OVERRIDE_OPTION_KEYS = Set.of("default", "description");
    private static final Set<String> OVERRIDE_CLASS_KEYS = Set.of("options", "capabilities");
    private static final Set<String> OVERRIDE_CAPABILITY_KEYS = Set.of("value", "note");
    private static final Map<String, Object> OVERRIDE_CAPABILITY_VALUES = Map.of("yes", true, "no", false, "varies", "varies");

    private record ModuleInfo(Path sources, String groupId, String artifactId, String releaseLine) {}

    private final Map<String, String> optionValues = new HashMap<>();
    private final List<String> problems = new ArrayList<>();
    private final Map<String, Integer> statistics = new LinkedHashMap<>();
    private final List<String> unreadable = new ArrayList<>();
    private final List<String> withoutBuilder = new ArrayList<>();
    private final List<String> contractTestNotes = new ArrayList<>();
    private final Map<Path, CompilationUnitTree> parsedFiles = new HashMap<>();
    private final JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
    private final StandardJavaFileManager fileManager = compiler.getStandardFileManager(null, null, UTF_8);
    private DocletEnvironment environment;
    private DocTrees docTrees;

    @Override
    public void init(Locale locale, Reporter reporter) {}

    @Override
    public String getName() {
        return "ReferenceDoclet";
    }

    @Override
    public SourceVersion getSupportedSourceVersion() {
        return SourceVersion.latest();
    }

    @Override
    public Set<? extends Option> getSupportedOptions() {
        Set<Option> options = new LinkedHashSet<>();
        for (String name : List.of("--modules", "--tests", "--output", "--overrides", "--report")) {
            options.add(new Option() {
                @Override
                public int getArgumentCount() {
                    return 1;
                }

                @Override
                public String getDescription() {
                    return name.substring(2);
                }

                @Override
                public Kind getKind() {
                    return Kind.STANDARD;
                }

                @Override
                public List<String> getNames() {
                    return List.of(name);
                }

                @Override
                public String getParameters() {
                    return "<path>";
                }

                @Override
                public boolean process(String option, List<String> arguments) {
                    optionValues.put(option, arguments.get(0));
                    return true;
                }
            });
        }
        return options;
    }

    @Override
    public boolean run(DocletEnvironment environment) {
        this.environment = environment;
        this.docTrees = environment.getDocTrees();
        for (String counter : List.of(
                "artifacts",
                "classes",
                "classes with several builders",
                "options",
                "options with a default from the code",
                "options with a default from an override",
                "capability values from an override",
                "options with a Javadoc sentence",
                "options with @since",
                "options with several different defaults in the code",
                "contract tests",
                "classes with capabilities",
                "capability values checked by a test",
                "capability values not tested")) {
            statistics.put(counter, 0);
        }
        try {
            List<ModuleInfo> modules = readModules(Path.of(optionValues.get("--modules")));
            Map<ModuleInfo, List<Map<String, Object>>> classesByModule = new LinkedHashMap<>();
            modules.forEach(module -> classesByModule.put(module, new ArrayList<>()));

            List<TypeElement> types = new ArrayList<>(ElementFilter.typesIn(environment.getIncludedElements()));
            types.sort(Comparator.comparing(type -> type.getQualifiedName().toString()));
            for (TypeElement type : types) {
                Optional<ModuleInfo> module = moduleOf(type, modules);
                if (module.isPresent() && isIntegrationClass(type)) {
                    readClass(type).ifPresent(entry -> classesByModule.get(module.get()).add(entry));
                }
            }

            addCapabilities(classesByModule);

            Path output = Path.of(optionValues.get("--output"));
            Path overrides = Path.of(optionValues.get("--overrides"));
            Map<Path, String> files = new TreeMap<>();
            for (Map.Entry<ModuleInfo, List<Map<String, Object>>> entry : classesByModule.entrySet()) {
                ModuleInfo module = entry.getKey();
                applyOverrides(module, entry.getValue(), overrides);
                if (entry.getValue().isEmpty()) {
                    continue;
                }
                files.put(output.resolve(module.artifactId() + ".json"), Json.write(moduleJson(module, entry.getValue())));
            }
            files.put(output.resolve(INDEX_FILE), Json.write(index(classesByModule)));
            if (problems.isEmpty()) {
                writeFiles(output, files);
            }
            count("artifacts", files.size() - 1);
        } catch (RuntimeException | IOException e) {
            problems.add("the reference doclet failed: " + e);
        }
        writeReport();
        return problems.isEmpty();
    }

    /**
     * Adds {@code "capabilities": {"tests": [...], "values": {...}}} to each class that a contract test of
     * {@code langchain4j-core} builds, or {@code null} when none does.
     */
    @SuppressWarnings("unchecked")
    private void addCapabilities(Map<ModuleInfo, List<Map<String, Object>>> classesByModule) throws IOException {
        Map<String, Set<String>> interfaces = new HashMap<>();
        Map<String, Path> testRoots = new HashMap<>();
        classesByModule.forEach((module, classes) -> classes.forEach(entry -> {
            String qualifiedName = entry.get("qualifiedName").toString();
            interfaces.put(qualifiedName, Set.copyOf((List<String>) entry.get("implements")));
            testRoots.put(qualifiedName, module.sources().getParent().resolveSibling("test").resolve("java"));
        }));
        List<Path> roots = new ArrayList<>();
        for (String line : Files.readAllLines(Path.of(optionValues.get("--tests")), UTF_8)) {
            if (!line.isBlank()) {
                roots.add(Path.of(line));
            }
        }
        ContractTests.Result result = ContractTests.read(roots, interfaces.keySet());
        Map<String, Map<String, Object>> capabilities = ContractTests.capabilitiesByClass(result.tests(), interfaces, testRoots);
        count("contract tests", result.tests().size());
        count("classes with capabilities", capabilities.size());
        capabilities.values().forEach(entry -> ((Map<String, Object>) entry.get("values")).values().forEach(value ->
                count(ContractTests.NOT_TESTED.equals(value) ? "capability values not tested" : "capability values checked by a test", 1)));
        result.skipped().forEach(skipped -> contractTestNotes.add("skipped " + skipped));
        for (ContractTests.Test test : result.tests()) {
            boolean matched = test.builtTypes().stream()
                    .anyMatch(type -> interfaces.get(type).contains(test.contractInterface())
                            && test.root().equals(testRoots.get(type)));
            if (!matched) {
                contractTestNotes.add(test.name() + ": builds no reference class of its own module that implements "
                        + test.contractInterface());
            }
            if (!test.unknown().isEmpty()) {
                contractTestNotes.add(test.name() + ": value not read from the source for "
                        + String.join(", ", test.unknown()));
            }
        }
        classesByModule.values().forEach(classes -> classes.forEach(entry ->
                entry.put("capabilities", capabilities.get(entry.get("qualifiedName").toString()))));
    }

    private static List<ModuleInfo> readModules(Path file) throws IOException {
        List<ModuleInfo> modules = new ArrayList<>();
        for (String line : Files.readAllLines(file, UTF_8)) {
            if (line.isBlank()) {
                continue;
            }
            String[] parts = line.split("\t");
            modules.add(new ModuleInfo(Path.of(parts[0]), parts[1], parts[2], parts[3]));
        }
        return modules;
    }

    private Optional<ModuleInfo> moduleOf(TypeElement type, List<ModuleInfo> modules) {
        Optional<Path> file = sourceFile(type);
        if (file.isEmpty()) {
            return Optional.empty();
        }
        return modules.stream()
                .filter(module -> file.get().startsWith(module.sources()))
                .max(Comparator.comparingInt(module -> module.sources().getNameCount()));
    }

    private Optional<Path> sourceFile(Element element) {
        TreePath path = docTrees.getPath(element);
        if (path == null) {
            return Optional.empty();
        }
        return Optional.of(
                Path.of(path.getCompilationUnit().getSourceFile().toUri()).toAbsolutePath().normalize());
    }

    private boolean isIntegrationClass(TypeElement type) {
        Set<Modifier> modifiers = type.getModifiers();
        return type.getKind() == ElementKind.CLASS
                && modifiers.contains(Modifier.PUBLIC)
                && !modifiers.contains(Modifier.ABSTRACT)
                && (type.getNestingKind().isNested() ? modifiers.contains(Modifier.STATIC) : true)
                && !integrationInterfaces(type).isEmpty();
    }

    /** The integration interfaces {@code type} implements, also through superclasses and superinterfaces. */
    private Set<String> integrationInterfaces(TypeElement type) {
        Set<String> found = new TreeSet<>();
        List<TypeMirror> queue = new ArrayList<>(List.of(type.asType()));
        Set<String> seen = new HashSet<>();
        while (!queue.isEmpty()) {
            TypeMirror current = queue.remove(queue.size() - 1);
            if (current.getKind() != TypeKind.DECLARED) {
                continue;
            }
            TypeElement element = (TypeElement) ((DeclaredType) current).asElement();
            String name = element.getQualifiedName().toString();
            if (!seen.add(name)) {
                continue;
            }
            if (INTEGRATION_INTERFACES.contains(name)) {
                found.add(element.getSimpleName().toString());
            }
            queue.addAll(environment.getTypeUtils().directSupertypes(current));
        }
        return found;
    }

    private Optional<Map<String, Object>> readClass(TypeElement type) {
        List<Factory> factories = builderFactories(type);
        if (factories.isEmpty()) {
            withoutBuilder.add(type.getQualifiedName().toString());
            return Optional.empty();
        }
        List<TypeElement> builderTypes = factories.stream().map(Factory::builder).toList();
        List<Map<String, Object>> builders = new ArrayList<>();
        for (Factory factory : factories) {
            Map<String, DefaultValue> defaults = readDefaults(type, factory.builder(), builderTypes);
            List<Map<String, Object>> options = new ArrayList<>();
            readOptions(factory.builder())
                    .forEach((name, signatures) -> options.add(option(name, signatures, defaults.get(name))));
            Map<String, Object> builder = new LinkedHashMap<>();
            builder.put("factory", factory.call());
            builder.put("type", factory.type());
            builder.put("options", options);
            builders.add(builder);
        }

        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("name", type.getSimpleName().toString());
        entry.put("qualifiedName", type.getQualifiedName().toString());
        entry.put("implements", new ArrayList<>(integrationInterfaces(type)));
        entry.put("description", firstSentence(type).orElse(""));
        entry.put("since", since(type).orElse(null));
        entry.put("experimental", isExperimental(type));
        entry.put("deprecated", environment.getElementUtils().isDeprecated(type));
        entry.put("builders", builders);
        count("classes", 1);
        count("classes with several builders", builders.size() > 1 ? 1 : 0);
        return Optional.of(entry);
    }

    /** A static method that creates a builder of the class, as {@code builder()} or {@code datasourceBuilder()}. */
    private record Factory(String call, String type, TypeElement builder) {}

    /**
     * The public static methods of {@code type} named {@code builder} or {@code ...Builder} that return a class, one
     * per builder class: {@code builder()} first, then the others in source order. A factory whose return type is not
     * a class (a type variable, for example) is reported as unreadable.
     */
    private List<Factory> builderFactories(TypeElement type) {
        List<ExecutableElement> methods = ElementFilter.methodsIn(type.getEnclosedElements()).stream()
                .filter(method -> method.getModifiers().containsAll(Set.of(Modifier.PUBLIC, Modifier.STATIC)))
                .filter(method -> method.getSimpleName().contentEquals("builder")
                        || method.getSimpleName().toString().endsWith("Builder"))
                .sorted(Comparator.comparing(method -> !(method.getSimpleName().contentEquals("builder")
                        && method.getParameters().isEmpty())))
                .toList();
        Map<String, Factory> factories = new LinkedHashMap<>();
        for (ExecutableElement method : methods) {
            String call = method.getSimpleName() + "(" + String.join(", ", parameterTypes(method)) + ")";
            if (method.getReturnType().getKind() != TypeKind.DECLARED) {
                unreadable.add(type.getQualifiedName() + ": " + call + " returns " + method.getReturnType()
                        + ", which cannot be read");
                continue;
            }
            TypeElement builder = (TypeElement) ((DeclaredType) method.getReturnType()).asElement();
            factories.putIfAbsent(builder.getQualifiedName().toString(), new Factory(call, simpleTypeName(method.getReturnType().toString()), builder));
        }
        return new ArrayList<>(factories.values());
    }

    /**
     * The options of a builder: its public instance methods and those of its superclasses that return the builder (or
     * a type variable, for generic base builders), grouped by name. A method overridden in a subclass counts once.
     *
     * <p>When a parameter type is not on the class path, javac may take two overloads for the same method and keep
     * only the first one in the element model, as with {@code baseUrl(CloudRegion)}, {@code baseUrl(String)} and
     * {@code baseUrl(URI)}. The methods are therefore also read from the source tree of each class, and the ones that
     * the element model does not have are added from there.
     */
    private Map<String, List<Map<String, Object>>> readOptions(TypeElement builder) {
        Map<String, List<Map<String, Object>>> options = new TreeMap<>();
        Set<String> signatures = new HashSet<>();
        Set<String> matchKeys = new HashSet<>();
        Set<String> builderTypes = new HashSet<>();
        Set<String> builderSimpleNames = new HashSet<>();
        List<TypeElement> chain = new ArrayList<>();
        for (TypeElement current = builder; current != null; current = superclass(current).orElse(null)) {
            chain.add(current);
            builderTypes.add(current.getQualifiedName().toString());
            builderSimpleNames.add(current.getSimpleName().toString());
            current.getTypeParameters().forEach(parameter -> builderSimpleNames.add(parameter.getSimpleName().toString()));
        }
        for (TypeElement current : chain) {
            for (ExecutableElement method : ElementFilter.methodsIn(current.getEnclosedElements())) {
                Set<Modifier> modifiers = method.getModifiers();
                if (!modifiers.contains(Modifier.PUBLIC)
                        || modifiers.contains(Modifier.STATIC)
                        || isNotAnOption(method.getSimpleName().toString(), method.getParameters().size())
                        || !returnsBuilder(method, builderTypes)) {
                    continue;
                }
                List<String> parameters = parameterTypes(method);
                matchKeys.add(matchKey(method.getSimpleName().toString(), parameters));
                if (signatures.add(method.getSimpleName() + parameters.toString())) {
                    options.computeIfAbsent(method.getSimpleName().toString(), name -> new ArrayList<>())
                            .add(signature(method, parameters));
                }
            }
        }
        for (TypeElement current : chain) {
            for (Map.Entry<MethodTree, TreePath> method : sourceOnlyMethods(current, builderSimpleNames).entrySet()) {
                List<String> parameters = writtenParameterTypes(method.getKey());
                if (matchKeys.add(matchKey(method.getKey().getName().toString(), parameters))) {
                    options.computeIfAbsent(method.getKey().getName().toString(), name -> new ArrayList<>())
                            .add(signature(method.getKey(), method.getValue(), parameters));
                }
            }
        }
        return options;
    }

    /**
     * The public instance methods in the source of {@code type} that return one of {@code builderNames} (simple names
     * and type variables) and that the element model of {@code type} does not have.
     */
    private Map<MethodTree, TreePath> sourceOnlyMethods(TypeElement type, Set<String> builderNames) {
        TreePath typePath = docTrees.getPath(type);
        if (typePath == null || !(typePath.getLeaf() instanceof ClassTree classTree)) {
            return Map.of();
        }
        Set<String> known = new HashSet<>();
        ElementFilter.methodsIn(type.getEnclosedElements())
                .forEach(method -> known.add(matchKey(method.getSimpleName().toString(), parameterTypes(method))));
        Map<MethodTree, TreePath> found = new LinkedHashMap<>();
        for (Tree member : classTree.getMembers()) {
            if (!(member instanceof MethodTree method) || method.getReturnType() == null) {
                continue;
            }
            Set<Modifier> flags = method.getModifiers().getFlags();
            String returned = method.getReturnType().toString().replaceAll("<.*", "");
            if (flags.contains(Modifier.PUBLIC)
                    && !flags.contains(Modifier.STATIC)
                    && !isNotAnOption(method.getName().toString(), method.getParameters().size())
                    && builderNames.contains(returned.substring(returned.lastIndexOf('.') + 1))
                    && !known.contains(matchKey(method.getName().toString(), writtenParameterTypes(method)))) {
                found.put(method, new TreePath(typePath, method));
            }
        }
        return found;
    }

    /**
     * A method by its name and the simple names of its parameter types, without type arguments and nesting, so that a
     * method read from the source matches its element: {@code Model} and {@code String[]} match {@code Outer.Model}
     * and {@code String...}.
     */
    private static String matchKey(String name, List<String> parameters) {
        return name + parameters.stream()
                .map(type -> type.replaceAll("<.*>", "").replaceAll("\\[]|\\.\\.\\.", "[]"))
                .map(type -> type.substring(type.lastIndexOf('.', type.length() - 1) + 1))
                .toList();
    }

    private static List<String> writtenParameterTypes(MethodTree method) {
        return method.getParameters().stream()
                .map(parameter -> simpleTypeName(parameter.getType().toString()))
                .toList();
    }

    private static boolean isNotAnOption(String name, int parameters) {
        return NOT_OPTIONS.contains(name) || (name.equals("self") && parameters == 0);
    }

    private Optional<TypeElement> superclass(TypeElement type) {
        TypeMirror superclass = type.getSuperclass();
        if (superclass.getKind() != TypeKind.DECLARED) {
            return Optional.empty();
        }
        TypeElement element = (TypeElement) ((DeclaredType) superclass).asElement();
        String name = element.getQualifiedName().toString();
        return name.startsWith("java.") ? Optional.empty() : Optional.of(element);
    }

    private static boolean returnsBuilder(ExecutableElement method, Set<String> builderTypes) {
        TypeMirror returnType = method.getReturnType();
        if (returnType.getKind() == TypeKind.TYPEVAR) {
            return true;
        }
        return returnType.getKind() == TypeKind.DECLARED
                && builderTypes.contains(((TypeElement) ((DeclaredType) returnType).asElement())
                        .getQualifiedName()
                        .toString());
    }

    private Map<String, Object> signature(ExecutableElement method, List<String> parameters) {
        boolean deprecated = environment.getElementUtils().isDeprecated(method);
        return signature(
                parameters,
                firstSentence(method).or(() -> inherited(method, this::firstSentence)),
                since(method),
                isExperimental(method),
                deprecated,
                deprecated ? deprecatedText(method).or(() -> inherited(method, this::deprecatedText)) : Optional.empty());
    }

    private Map<String, Object> signature(MethodTree method, TreePath path, List<String> parameters) {
        DocCommentTree comment = docTrees.getDocCommentTree(path);
        boolean deprecated = hasAnnotation(method, "Deprecated");
        return signature(
                parameters,
                firstSentence(comment),
                blockTag(comment, DocTree.Kind.SINCE, tag -> ((SinceTree) tag).getBody()),
                hasAnnotation(method, "Experimental"),
                deprecated,
                deprecated
                        ? blockTag(comment, DocTree.Kind.DEPRECATED, tag -> ((DeprecatedTree) tag).getBody())
                        : Optional.empty());
    }

    private static Map<String, Object> signature(
            List<String> parameters,
            Optional<String> description,
            Optional<String> since,
            boolean experimental,
            boolean deprecated,
            Optional<String> deprecatedText) {
        Map<String, Object> signature = new LinkedHashMap<>();
        signature.put("parameters", parameters);
        signature.put("description", description.orElse(""));
        signature.put("since", since.orElse(null));
        signature.put("experimental", experimental);
        signature.put("deprecated", deprecated);
        signature.put("deprecatedText", deprecatedText.orElse(null));
        return signature;
    }

    private static boolean hasAnnotation(MethodTree method, String simpleName) {
        return method.getModifiers().getAnnotations().stream()
                .map(annotation -> annotation.getAnnotationType().toString())
                .anyMatch(name -> name.equals(simpleName) || name.endsWith("." + simpleName));
    }

    /**
     * A {@code long}, {@code float}, {@code double} or {@code char} value as the Java literal of its type ({@code 10L},
     * {@code 1.0}), so that the default still compiles when it is passed to a parameter of the boxed type.
     */
    private static Object javaLiteral(Object value) {
        if (value instanceof Long number) {
            return new JavaExpression(number + "L");
        }
        if (value instanceof Float number) {
            return new JavaExpression(number + "f");
        }
        if (value instanceof Double number) {
            return new JavaExpression(number.toString());
        }
        if (value instanceof Character character) {
            return new JavaExpression(character == '\'' || character == '\\' ? "'\\" + character + "'" : "'" + character + "'");
        }
        return value;
    }

    private Map<String, Object> option(String name, List<Map<String, Object>> signatures, DefaultValue defaultValue) {
        signatures.sort(Comparator.comparing((Map<String, Object> signature) ->
                        ((List<?>) signature.get("parameters")).size())
                .thenComparing(signature -> signature.get("parameters").toString()));
        boolean hasDescription = signatures.stream().anyMatch(signature -> !"".equals(signature.get("description")));
        boolean hasSince = signatures.stream().anyMatch(signature -> signature.get("since") != null);

        Map<String, Object> option = new LinkedHashMap<>();
        option.put("name", name);
        if (defaultValue != null && defaultValue.isKnown()) {
            Object value = javaLiteral(defaultValue.value());
            option.put("default", value instanceof JavaExpression expression ? expression.text() : value);
            option.put("defaultSource", "code");
            option.put("defaultExpression", value instanceof JavaExpression);
            count("options with a default from the code", 1);
        } else {
            option.put("default", null);
            option.put("defaultSource", null);
            option.put("defaultExpression", false);
            if (defaultValue != null && defaultValue.isConflicting()) {
                count("options with several different defaults in the code", 1);
            }
        }
        option.put("signatures", signatures);
        count("options", 1);
        count("options with a Javadoc sentence", hasDescription ? 1 : 0);
        count("options with @since", hasSince ? 1 : 0);
        return option;
    }

    private List<String> parameterTypes(ExecutableElement method) {
        List<String> types = new ArrayList<>();
        List<? extends VariableElement> parameters = method.getParameters();
        for (int i = 0; i < parameters.size(); i++) {
            String type = simpleTypeName(typeName(method, i));
            if (method.isVarArgs() && i == parameters.size() - 1 && type.endsWith("[]")) {
                type = type.substring(0, type.length() - 2) + "...";
            }
            types.add(type);
        }
        return types;
    }

    /**
     * The type of a parameter. When the type uses a class that is not on the class path, some JDKs print
     * {@code <any>}: then the type is taken as written in the source.
     */
    private String typeName(ExecutableElement method, int index) {
        String type = method.getParameters().get(index).asType().toString();
        if (!type.contains("<any>")) {
            return type;
        }
        Tree tree = docTrees.getTree(method);
        if (tree instanceof MethodTree methodTree) {
            VariableTree parameter = methodTree.getParameters().get(index);
            String written = parameter.getType().toString();
            return written.endsWith("...") ? written.substring(0, written.length() - 3) + "[]" : written;
        }
        return type;
    }

    /**
     * Drops the package prefixes from a type name, also inside type arguments. A type of another library keeps its
     * package when its simple name is the name of an integration interface, as {@code com.openai.models.ChatModel}.
     */
    static String simpleTypeName(String type) {
        return QUALIFIED_TYPE
                .matcher(type)
                .replaceAll(match -> Matcher.quoteReplacement(
                        !match.group(1).startsWith("dev.langchain4j.")
                                        && INTEGRATION_INTERFACE_NAMES.contains(match.group(2))
                                ? match.group()
                                : match.group(2)))
                .replaceAll(",(?! )", ", ");
    }

    /** The first value that {@code text} gives for a method of a superclass that {@code method} overrides. */
    private Optional<String> inherited(ExecutableElement method, Function<Element, Optional<String>> text) {
        Element owner = method.getEnclosingElement();
        if (!(owner instanceof TypeElement type)) {
            return Optional.empty();
        }
        for (TypeElement current = superclass(type).orElse(null);
                current != null;
                current = superclass(current).orElse(null)) {
            for (ExecutableElement candidate : ElementFilter.methodsIn(current.getEnclosedElements())) {
                if (environment.getElementUtils().overrides(method, candidate, type)) {
                    Optional<String> found = text.apply(candidate);
                    if (found.isPresent()) {
                        return found;
                    }
                }
            }
        }
        return Optional.empty();
    }

    private Optional<String> firstSentence(Element element) {
        return firstSentence(docTrees.getDocCommentTree(element));
    }

    private static Optional<String> firstSentence(DocCommentTree comment) {
        if (comment == null) {
            return Optional.empty();
        }
        String text = JavadocText.firstSentence(comment);
        return text.isEmpty() ? Optional.empty() : Optional.of(text);
    }

    private Optional<String> since(Element element) {
        return blockTag(docTrees.getDocCommentTree(element), DocTree.Kind.SINCE, tag -> ((SinceTree) tag).getBody());
    }

    /** The text of the {@code @deprecated} tag, which usually names the replacement. */
    private Optional<String> deprecatedText(Element element) {
        return blockTag(
                docTrees.getDocCommentTree(element), DocTree.Kind.DEPRECATED, tag -> ((DeprecatedTree) tag).getBody());
    }

    private static Optional<String> blockTag(
            DocCommentTree comment, DocTree.Kind kind, Function<DocTree, List<? extends DocTree>> body) {
        if (comment == null) {
            return Optional.empty();
        }
        return comment.getBlockTags().stream()
                .filter(tag -> tag.getKind() == kind)
                .map(tag -> JavadocText.render(body.apply(tag)))
                .filter(text -> !text.isEmpty())
                .findFirst();
    }

    private static boolean isExperimental(Element element) {
        return element.getAnnotationMirrors().stream()
                .anyMatch(annotation -> ((TypeElement) annotation.getAnnotationType().asElement())
                        .getQualifiedName()
                        .contentEquals(EXPERIMENTAL));
    }

    /**
     * What the code gives as the default of one builder field: the constant values (keyed by their JSON form), and
     * whether some call computes it instead.
     */
    private record DefaultValue(Map<String, Object> constants, boolean computed) {

        boolean isKnown() {
            return !computed && constants.size() == 1;
        }

        Object value() {
            return constants.values().iterator().next();
        }

        boolean isConflicting() {
            return constants.size() + (computed ? 1 : 0) > 1;
        }
    }

    /**
     * A default that is Java code rather than a JSON value, as {@code Duration.ofSeconds(60)} or
     * {@code SearchMode.VECTOR}.
     */
    private record JavaExpression(String text) {}

    /**
     * Reads the defaults of the options, by the name of the builder field. A default counts only when it is the same
     * everywhere for that field and is a literal, a constant, an enum constant, {@code Duration.ofX(<number>)} or a
     * {@code static final} field set to one of these. The Javadoc tool drops method bodies, so the files are parsed
     * again here. A default is read from:
     *
     * <ul>
     *   <li>{@code getOrDefault(builder.<field>, <default>)} in the class and its superclasses, also with a fallback
     *       to the default request parameters first: {@code getOrDefault(builder.<field>,
     *       getOrDefault(parameters.<getter>(), <default>))};
     *   <li>{@code getOrDefault(<parameter>, <default>)} in the constructor that {@code build()} calls with the
     *       builder fields as arguments, as in {@code new X(this.a, this.b)};
     *   <li>a private {@code boolean} builder field without an initializer that only its own setter sets: {@code
     *       false}.
     * </ul>
     *
     * When the class has several builders, a {@code getOrDefault(builder.<field>, ...)} where {@code builder} is
     * another of them does not count. A builder that passes its field to another one, as in {@code new
     * DatasourceBuilder().table(builder.table)}, takes the default of that other builder's option.
     */
    private Map<String, DefaultValue> readDefaults(TypeElement type, TypeElement builder, List<TypeElement> builders) {
        return readDefaults(type, builder, builders, true);
    }

    private Map<String, DefaultValue> readDefaults(
            TypeElement type, TypeElement builder, List<TypeElement> builders, boolean followDelegations) {
        Map<String, Map<String, Object>> constants = new HashMap<>();
        Set<String> computed = new HashSet<>();
        BiConsumer<String, Optional<Object>> add = (field, value) -> {
            if (value.isPresent()) {
                constants.computeIfAbsent(field, key -> new TreeMap<>()).putIfAbsent(defaultKey(value.get()), value.get());
            } else {
                computed.add(field);
            }
        };
        Set<String> own = hierarchyNames(builder);
        Map<String, TypeElement> others = new HashMap<>();
        for (TypeElement other : builders) {
            hierarchyNames(other).stream()
                    .filter(name -> !own.contains(name))
                    .forEach(name -> others.putIfAbsent(name, other));
        }
        Map<String, Map.Entry<TypeElement, String>> delegations = new HashMap<>();
        Map<Path, TypeElement> files = new LinkedHashMap<>();
        for (TypeElement current = type; current != null; current = superclass(current).orElse(null)) {
            TypeElement owner = current;
            sourceFile(current).ifPresent(file -> files.putIfAbsent(file, owner));
        }
        for (Map.Entry<Path, TypeElement> file : files.entrySet()) {
            CompilationUnitTree unit = parse(file.getKey());
            ConstantResolver resolver = new ConstantResolver(unit, file.getValue());
            new TreeScanner<Void, String>() {
                @Override
                public Void visitMethod(MethodTree method, String unused) {
                    String builderType = method.getParameters().stream()
                            .filter(parameter -> parameter.getName().contentEquals("builder"))
                            .map(parameter -> simpleName(parameter.getType().toString()))
                            .findFirst()
                            .orElse(null);
                    return super.visitMethod(method, builderType);
                }

                @Override
                public Void visitMethodInvocation(MethodInvocationTree invocation, String builderType) {
                    if (isGetOrDefault(invocation)
                            && invocation.getArguments().size() == 2
                            && (builderType == null || !others.containsKey(builderType))) {
                        builderField(invocation.getArguments().get(0))
                                .ifPresent(field -> add.accept(field, resolver.value(fallback(invocation))));
                    }
                    if (own.contains(builderType)
                            && invocation.getArguments().size() == 1
                            && invocation.getMethodSelect() instanceof MemberSelectTree setter) {
                        builderField(invocation.getArguments().get(0)).ifPresent(field -> createdType(setter)
                                .map(others::get)
                                .ifPresent(other -> delegations.putIfAbsent(
                                        field, Map.entry(other, setter.getIdentifier().toString()))));
                    }
                    return super.visitMethodInvocation(invocation, builderType);
                }
            }.scan(unit, null);
        }
        readConstructorDefaults(type, builder, add);
        readPrimitiveBooleanDefaults(builder, add);
        if (followDelegations) {
            delegations.forEach((field, target) -> {
                if (!constants.containsKey(field) && !computed.contains(field)) {
                    DefaultValue value = readDefaults(type, target.getKey(), builders, false).get(target.getValue());
                    if (value != null) {
                        value.constants().values().forEach(constant -> add.accept(field, Optional.of(constant)));
                        if (value.computed()) {
                            add.accept(field, Optional.empty());
                        }
                    }
                }
            });
        }
        Map<String, DefaultValue> defaults = new HashMap<>();
        Set<String> fields = new HashSet<>(constants.keySet());
        fields.addAll(computed);
        for (String field : fields) {
            defaults.put(field, new DefaultValue(constants.getOrDefault(field, Map.of()), computed.contains(field)));
        }
        return defaults;
    }

    private Set<String> hierarchyNames(TypeElement builder) {
        Set<String> names = new HashSet<>();
        for (TypeElement current = builder; current != null; current = superclass(current).orElse(null)) {
            names.add(current.getSimpleName().toString());
        }
        return names;
    }

    private static String simpleName(String typeName) {
        String raw = typeName.replaceAll("<.*", "");
        return raw.substring(raw.lastIndexOf('.') + 1);
    }

    /** The builder that a chain of setters starts from, as {@code DatasourceBuilder} in {@code new DatasourceBuilder().table(...)}. */
    private static Optional<String> createdType(MemberSelectTree setter) {
        ExpressionTree receiver = setter.getExpression();
        while (receiver instanceof MethodInvocationTree call && call.getMethodSelect() instanceof MemberSelectTree select) {
            receiver = select.getExpression();
        }
        return receiver instanceof NewClassTree created
                ? Optional.of(simpleName(created.getIdentifier().toString()))
                : Optional.empty();
    }

    private static String defaultKey(Object value) {
        return value instanceof JavaExpression expression ? "code " + expression.text() : Json.write(value);
    }

    /**
     * The default of {@code getOrDefault(builder.x, <default>)}: the second argument, or the last one of {@code
     * getOrDefault(builder.x, getOrDefault(parameters.y(), <default>))}, where the default request parameters come
     * first.
     */
    private static ExpressionTree fallback(MethodInvocationTree invocation) {
        ExpressionTree fallback = invocation.getArguments().get(1);
        if (fallback instanceof MethodInvocationTree inner
                && isGetOrDefault(inner)
                && inner.getArguments().size() == 2
                && inner.getArguments().get(0) instanceof MethodInvocationTree getter
                && getter.getArguments().isEmpty()
                && getter.getMethodSelect() instanceof MemberSelectTree member
                && member.getExpression() instanceof IdentifierTree receiver
                && (receiver.getName().contentEquals("parameters")
                        || receiver.getName().toString().endsWith("Parameters"))) {
            return inner.getArguments().get(1);
        }
        return fallback;
    }

    /**
     * Reads {@code getOrDefault(<parameter>, <default>)} in the constructor that {@code build()} calls as {@code new
     * X(a, this.b, ...)}, where each argument that is a builder field gives the option of the parameter at its
     * position. Nothing is read when the call or the constructor is not clear: several {@code new X(...)} calls,
     * several constructors with that many parameters, or a constructor that calls {@code this(...)}. A parameter that
     * the constructor sets in another way has no default.
     */
    private void readConstructorDefaults(TypeElement type, TypeElement builder, BiConsumer<String, Optional<Object>> add) {
        Optional<ClassTree> builderTree = sourceFile(builder).flatMap(file -> classTree(parse(file), builder));
        Optional<Path> typeFile = sourceFile(type);
        Optional<ClassTree> typeTree = typeFile.flatMap(file -> classTree(parse(file), type));
        if (builderTree.isEmpty() || typeTree.isEmpty()) {
            return;
        }
        Set<String> builderFields = new HashSet<>();
        for (TypeElement current = builder; current != null; current = superclass(current).orElse(null)) {
            ElementFilter.fieldsIn(current.getEnclosedElements()).stream()
                    .filter(field -> !field.getModifiers().contains(Modifier.STATIC))
                    .forEach(field -> builderFields.add(field.getSimpleName().toString()));
        }
        List<NewClassTree> calls = new ArrayList<>();
        Set<String> locals = new HashSet<>();
        builderTree.get().getMembers().stream()
                .filter(member -> member instanceof MethodTree method
                        && method.getName().contentEquals("build")
                        && method.getParameters().isEmpty()
                        && method.getBody() != null)
                .forEach(build -> new TreeScanner<Void, Void>() {
                    @Override
                    public Void visitNewClass(NewClassTree call, Void unused) {
                        String created = call.getIdentifier().toString().replaceAll("<.*", "");
                        if (created.equals(type.getSimpleName().toString())
                                || created.endsWith("." + type.getSimpleName())) {
                            calls.add(call);
                        }
                        return super.visitNewClass(call, unused);
                    }

                    @Override
                    public Void visitVariable(VariableTree variable, Void unused) {
                        locals.add(variable.getName().toString());
                        return super.visitVariable(variable, unused);
                    }
                }.scan(build, null));
        if (calls.size() != 1) {
            return;
        }
        List<? extends ExpressionTree> arguments = calls.get(0).getArguments();
        List<MethodTree> constructors = typeTree.get().getMembers().stream()
                .filter(member -> member instanceof MethodTree method
                        && method.getName().contentEquals("<init>")
                        && method.getParameters().size() == arguments.size())
                .map(MethodTree.class::cast)
                .toList();
        if (constructors.size() != 1 || constructors.get(0).getBody() == null || callsThis(constructors.get(0))) {
            return;
        }
        MethodTree constructor = constructors.get(0);
        Map<String, String> fieldsByParameter = new HashMap<>();
        for (int i = 0; i < arguments.size(); i++) {
            ExpressionTree argument = arguments.get(i);
            String field = argument instanceof IdentifierTree identifier
                            && !locals.contains(identifier.getName().toString())
                    ? identifier.getName().toString()
                    : argument instanceof MemberSelectTree member
                                    && member.getExpression() instanceof IdentifierTree owner
                                    && owner.getName().contentEquals("this")
                            ? member.getIdentifier().toString()
                            : null;
            if (field != null && builderFields.contains(field)) {
                fieldsByParameter.put(constructor.getParameters().get(i).getName().toString(), field);
            }
        }
        ConstantResolver resolver = new ConstantResolver(parse(typeFile.get()), type);
        new TreeScanner<Void, Void>() {
            @Override
            public Void visitMethodInvocation(MethodInvocationTree invocation, Void unused) {
                if (isGetOrDefault(invocation)
                        && invocation.getArguments().size() == 2
                        && invocation.getArguments().get(0) instanceof IdentifierTree parameter
                        && fieldsByParameter.containsKey(parameter.getName().toString())) {
                    add.accept(fieldsByParameter.get(parameter.getName().toString()),
                            resolver.value(fallback(invocation)));
                }
                return super.visitMethodInvocation(invocation, unused);
            }

            @Override
            public Void visitAssignment(AssignmentTree assignment, Void unused) {
                if (assignment.getVariable() instanceof IdentifierTree parameter
                        && fieldsByParameter.containsKey(parameter.getName().toString())
                        && !(assignment.getExpression() instanceof MethodInvocationTree invocation
                                && isGetOrDefault(invocation)
                                && invocation.getArguments().get(0) instanceof IdentifierTree same
                                && same.getName().contentEquals(parameter.getName()))) {
                    add.accept(fieldsByParameter.get(parameter.getName().toString()), Optional.empty());
                }
                return super.visitAssignment(assignment, unused);
            }
        }.scan(constructor.getBody(), null);
    }

    private static boolean callsThis(MethodTree constructor) {
        return constructor.getBody().getStatements().stream()
                .anyMatch(statement -> statement instanceof ExpressionStatementTree expression
                        && expression.getExpression() instanceof MethodInvocationTree invocation
                        && invocation.getMethodSelect() instanceof IdentifierTree name
                        && name.getName().contentEquals("this"));
    }

    /**
     * Reads the private {@code boolean} fields of the builder and of its superclasses that have no initializer and
     * that only their own setter sets, as in {@code this.logRequests = logRequests}: their default is {@code false}.
     */
    private void readPrimitiveBooleanDefaults(TypeElement builder, BiConsumer<String, Optional<Object>> add) {
        for (TypeElement current = builder; current != null; current = superclass(current).orElse(null)) {
            TypeElement declaring = current;
            Optional<ClassTree> tree = sourceFile(declaring).flatMap(file -> classTree(parse(file), declaring));
            if (tree.isEmpty()) {
                continue;
            }
            Set<String> fields = new HashSet<>();
            for (Tree member : tree.get().getMembers()) {
                if (member instanceof VariableTree field
                        && field.getInitializer() == null
                        && field.getType() instanceof PrimitiveTypeTree primitive
                        && primitive.getPrimitiveTypeKind() == TypeKind.BOOLEAN
                        && field.getModifiers().getFlags().contains(Modifier.PRIVATE)
                        && !field.getModifiers().getFlags().contains(Modifier.STATIC)) {
                    fields.add(field.getName().toString());
                }
            }
            Set<String> setElsewhere = new HashSet<>();
            new TreeScanner<Void, MethodTree>() {
                @Override
                public Void visitMethod(MethodTree method, MethodTree unused) {
                    return super.visitMethod(method, method);
                }

                @Override
                public Void visitAssignment(AssignmentTree assignment, MethodTree method) {
                    fieldName(assignment.getVariable()).filter(fields::contains).ifPresent(field -> {
                        boolean ownSetter = method != null
                                && method.getName().contentEquals(field)
                                && method.getParameters().size() == 1
                                && assignment.getExpression() instanceof IdentifierTree value
                                && value.getName().contentEquals(method.getParameters().get(0).getName());
                        if (!ownSetter) {
                            setElsewhere.add(field);
                        }
                    });
                    return super.visitAssignment(assignment, method);
                }

                @Override
                public Void visitCompoundAssignment(CompoundAssignmentTree assignment, MethodTree method) {
                    fieldName(assignment.getVariable()).ifPresent(setElsewhere::add);
                    return super.visitCompoundAssignment(assignment, method);
                }
            }.scan(tree.get(), null);
            fields.stream()
                    .filter(field -> !setElsewhere.contains(field))
                    .forEach(field -> add.accept(field, Optional.of(false)));
        }
    }

    /** {@code x} or {@code this.x}. */
    private static Optional<String> fieldName(ExpressionTree variable) {
        if (variable instanceof IdentifierTree identifier) {
            return Optional.of(identifier.getName().toString());
        }
        if (variable instanceof MemberSelectTree member
                && member.getExpression() instanceof IdentifierTree owner
                && owner.getName().contentEquals("this")) {
            return Optional.of(member.getIdentifier().toString());
        }
        return Optional.empty();
    }

    /** The declaration of {@code type} in {@code unit}, also when it is a nested class. */
    private Optional<ClassTree> classTree(CompilationUnitTree unit, TypeElement type) {
        String packageName = environment.getElementUtils().getPackageOf(type).getQualifiedName().toString();
        String name = type.getQualifiedName().toString().substring(packageName.isEmpty() ? 0 : packageName.length() + 1);
        List<? extends Tree> members = unit.getTypeDecls();
        ClassTree found = null;
        for (String part : name.split("\\.")) {
            found = members.stream()
                    .filter(member -> member instanceof ClassTree candidate && candidate.getSimpleName().contentEquals(part))
                    .map(ClassTree.class::cast)
                    .findFirst()
                    .orElse(null);
            if (found == null) {
                return Optional.empty();
            }
            members = found.getMembers();
        }
        return Optional.ofNullable(found);
    }

    private CompilationUnitTree parse(Path file) {
        return parsedFiles.computeIfAbsent(file, path -> {
            try {
                DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
                JavacTask task = (JavacTask) compiler.getTask(
                        null, fileManager, diagnostics, List.of("-proc:none"), null,
                        fileManager.getJavaFileObjects(path));
                CompilationUnitTree unit = task.parse().iterator().next();
                ContractTests.syntaxErrors(diagnostics).forEach(error -> problems.add("cannot parse " + error));
                return unit;
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        });
    }

    /** {@code getOrDefault(...)} or {@code Utils.getOrDefault(...)}, never {@code map.getOrDefault(...)}. */
    private static boolean isGetOrDefault(MethodInvocationTree invocation) {
        ExpressionTree select = invocation.getMethodSelect();
        if (select instanceof IdentifierTree identifier) {
            return identifier.getName().contentEquals("getOrDefault");
        }
        return select instanceof MemberSelectTree member
                && member.getIdentifier().contentEquals("getOrDefault")
                && (member.getExpression().toString().equals("Utils")
                        || member.getExpression().toString().equals("dev.langchain4j.internal.Utils"));
    }

    private static Optional<String> builderField(ExpressionTree argument) {
        if (argument instanceof MemberSelectTree member
                && member.getExpression() instanceof IdentifierTree owner
                && owner.getName().contentEquals("builder")) {
            return Optional.of(member.getIdentifier().toString());
        }
        return Optional.empty();
    }

    /**
     * Finds the value of a default in one source file: a literal, a compile-time constant, an enum constant, {@code
     * Boolean.TRUE} or {@code Boolean.FALSE}, {@code Duration.ofX(<number>)}, or a {@code static final} field that
     * its source sets to one of these. A field is found by its name in the class (and its superclasses), in a static
     * import, or as {@code Type.NAME} with a type of the same package, an import, a nested type or a full name.
     */
    private final class ConstantResolver {

        private static final Set<String> DURATION_FACTORIES =
                Set.of("ofNanos", "ofMillis", "ofSeconds", "ofMinutes", "ofHours", "ofDays");
        private static final String DURATION = "java.time.Duration";

        private final CompilationUnitTree unit;
        private final TypeElement type;

        ConstantResolver(CompilationUnitTree unit, TypeElement type) {
            this.unit = unit;
            this.type = type;
        }

        Optional<Object> value(ExpressionTree tree) {
            return value(tree, new HashSet<>());
        }

        private Optional<Object> value(ExpressionTree tree, Set<String> visiting) {
            if (tree instanceof ParenthesizedTree parenthesized) {
                return value(parenthesized.getExpression(), visiting);
            }
            if (tree instanceof LiteralTree literal) {
                return Optional.ofNullable(literal.getValue());
            }
            if (tree instanceof UnaryTree unary
                    && unary.getKind() == Tree.Kind.UNARY_MINUS
                    && value(unary.getExpression(), visiting).orElse(null) instanceof Number number) {
                return Optional.of(negate(number));
            }
            if (tree instanceof IdentifierTree identifier) {
                String name = identifier.getName().toString();
                for (TypeElement current = type; current != null; current = superclass(current).orElse(null)) {
                    Optional<VariableElement> field = field(current, name);
                    if (field.isPresent()) {
                        return fieldValue(field.get(), visiting);
                    }
                }
                return staticImport(name).flatMap(field -> fieldValue(field, visiting));
            }
            if (tree instanceof MemberSelectTree member) {
                return typeOf(member.getExpression())
                        .flatMap(owner -> field(owner, member.getIdentifier().toString()))
                        .flatMap(field -> fieldValue(field, visiting));
            }
            if (tree instanceof MethodInvocationTree invocation) {
                return duration(invocation, visiting);
            }
            return Optional.empty();
        }

        private Optional<Object> fieldValue(VariableElement field, Set<String> visiting) {
            TypeElement owner = (TypeElement) field.getEnclosingElement();
            String name = field.getSimpleName().toString();
            if (canBeConstant(field) && field.getConstantValue() != null) {
                return Optional.of(field.getConstantValue());
            }
            if (field.getKind() == ElementKind.ENUM_CONSTANT) {
                return Optional.of(new JavaExpression(nameInPackage(owner) + "." + name));
            }
            if (owner.getQualifiedName().contentEquals("java.lang.Boolean") && Set.of("TRUE", "FALSE").contains(name)) {
                return Optional.of(name.equals("TRUE"));
            }
            if (!field.getModifiers().containsAll(Set.of(Modifier.STATIC, Modifier.FINAL))
                    || !visiting.add(owner.getQualifiedName() + "#" + name)) {
                return Optional.empty();
            }
            return sourceFile(owner).flatMap(file -> {
                CompilationUnitTree ownerUnit = parse(file);
                return classTree(ownerUnit, owner).flatMap(tree -> tree.getMembers().stream()
                        .filter(member -> member instanceof VariableTree variable
                                && variable.getName().contentEquals(name)
                                && variable.getInitializer() != null)
                        .map(member -> ((VariableTree) member).getInitializer())
                        .findFirst()
                        .flatMap(initializer -> new ConstantResolver(ownerUnit, owner).value(initializer, visiting)));
            });
        }

        /**
         * Only primitive and {@code String} fields can be compile-time constants. Asking any other field for its constant
         * value makes javac evaluate its initializer, which fails for types that are not on the class path.
         */
        private static boolean canBeConstant(VariableElement field) {
            TypeMirror type = field.asType();
            return type.getKind().isPrimitive() || type.toString().equals("java.lang.String");
        }

        /** {@code Duration.ofSeconds(60)}, also with a static import or a constant as the number. */
        private Optional<Object> duration(MethodInvocationTree invocation, Set<String> visiting) {
            ExpressionTree select = invocation.getMethodSelect();
            String method;
            boolean isDuration;
            if (select instanceof MemberSelectTree member) {
                method = member.getIdentifier().toString();
                isDuration = typeOf(member.getExpression())
                        .filter(found -> found.getQualifiedName().contentEquals(DURATION))
                        .isPresent();
            } else if (select instanceof IdentifierTree identifier) {
                method = identifier.getName().toString();
                isDuration = isStaticallyImported(method, DURATION);
            } else {
                return Optional.empty();
            }
            if (!isDuration || !DURATION_FACTORIES.contains(method) || invocation.getArguments().size() != 1) {
                return Optional.empty();
            }
            return value(invocation.getArguments().get(0), visiting)
                    .filter(amount -> amount instanceof Integer || amount instanceof Long)
                    .map(amount -> new JavaExpression("Duration." + method + "(" + amount + ")"));
        }

        private boolean isStaticallyImported(String name, String owner) {
            return unit.getImports().stream()
                    .anyMatch(importTree -> importTree.isStatic()
                            && importTree.getQualifiedIdentifier() instanceof MemberSelectTree member
                            && member.getExpression().toString().equals(owner)
                            && (member.getIdentifier().contentEquals(name) || member.getIdentifier().contentEquals("*")));
        }

        private Optional<VariableElement> staticImport(String name) {
            for (ImportTree importTree : unit.getImports()) {
                if (importTree.isStatic()
                        && importTree.getQualifiedIdentifier() instanceof MemberSelectTree member
                        && (member.getIdentifier().contentEquals(name) || member.getIdentifier().contentEquals("*"))) {
                    Optional<VariableElement> field =
                            typeElement(member.getExpression().toString()).flatMap(owner -> field(owner, name));
                    if (field.isPresent()) {
                        return field;
                    }
                }
            }
            return Optional.empty();
        }

        /** The type that {@code expression} names: a simple name (see {@link #typeNamed}), a nested type or a full name. */
        private Optional<TypeElement> typeOf(ExpressionTree expression) {
            if (expression instanceof IdentifierTree identifier) {
                return typeNamed(identifier.getName().toString());
            }
            if (expression instanceof MemberSelectTree member) {
                Optional<TypeElement> qualified = typeElement(member.toString());
                if (qualified.isPresent()) {
                    return qualified;
                }
                return typeOf(member.getExpression()).flatMap(outer -> ElementFilter.typesIn(outer.getEnclosedElements())
                        .stream()
                        .filter(nested -> nested.getSimpleName().contentEquals(member.getIdentifier()))
                        .findFirst());
            }
            return Optional.empty();
        }

        private Optional<TypeElement> typeNamed(String simpleName) {
            if (type.getSimpleName().contentEquals(simpleName)) {
                return Optional.of(type);
            }
            for (TypeElement nested : ElementFilter.typesIn(type.getEnclosedElements())) {
                if (nested.getSimpleName().contentEquals(simpleName)) {
                    return Optional.of(nested);
                }
            }
            for (ImportTree importTree : unit.getImports()) {
                String imported = importTree.getQualifiedIdentifier().toString();
                if (!importTree.isStatic() && imported.endsWith("." + simpleName)) {
                    return typeElement(imported);
                }
            }
            String packageName = unit.getPackageName() == null ? "" : unit.getPackageName() + ".";
            Optional<TypeElement> samePackage = typeElement(packageName + simpleName);
            return samePackage.isPresent() ? samePackage : typeElement("java.lang." + simpleName);
        }

        private Optional<TypeElement> typeElement(String qualifiedName) {
            return Optional.ofNullable(environment.getElementUtils().getTypeElement(qualifiedName));
        }

        private static Optional<VariableElement> field(TypeElement owner, String name) {
            return ElementFilter.fieldsIn(owner.getEnclosedElements()).stream()
                    .filter(field -> field.getSimpleName().contentEquals(name))
                    .findFirst();
        }

        /** {@code SearchMode} or {@code Outer.Inner}: the name of the type without its package. */
        private String nameInPackage(TypeElement owner) {
            String packageName = environment.getElementUtils().getPackageOf(owner).getQualifiedName().toString();
            return owner.getQualifiedName().toString().substring(packageName.isEmpty() ? 0 : packageName.length() + 1);
        }
    }

    private static Object negate(Number number) {
        if (number instanceof Integer value) {
            return -value;
        }
        if (number instanceof Long value) {
            return -value;
        }
        if (number instanceof Float value) {
            return -value;
        }
        return -number.doubleValue();
    }

    /**
     * Where each class is: {@code {"classes": {"<qualified name>": "<artifactId>"}, "simpleNames": {"<simple name>":
     * ["<qualified name>", ...]}}}. A simple name with more than one qualified name is ambiguous.
     */
    private static Map<String, Object> index(Map<ModuleInfo, List<Map<String, Object>>> classesByModule) {
        Map<String, Object> byQualifiedName = new TreeMap<>();
        Map<String, List<String>> bySimpleName = new TreeMap<>();
        classesByModule.forEach((module, classes) -> classes.forEach(type -> {
            String qualifiedName = type.get("qualifiedName").toString();
            byQualifiedName.put(qualifiedName, module.artifactId());
            bySimpleName.computeIfAbsent(type.get("name").toString(), name -> new ArrayList<>())
                    .add(qualifiedName);
        }));
        bySimpleName.values().forEach(names -> names.sort(Comparator.naturalOrder()));
        Map<String, Object> index = new LinkedHashMap<>();
        index.put("classes", byQualifiedName);
        index.put("simpleNames", bySimpleName);
        return index;
    }

    private Map<String, Object> moduleJson(ModuleInfo module, List<Map<String, Object>> classes) {
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("groupId", module.groupId());
        json.put("artifactId", module.artifactId());
        json.put("releaseLine", module.releaseLine());
        json.put("stability", "core".equals(module.releaseLine()) ? "stable" : "beta");
        json.put("classes", classes);
        return json;
    }

    /**
     * Applies {@code <overrides>/<artifactId>.json}:
     * {@code {"classes": {"<class>": {"options": {"<option>": {"default": ..., "description": "..."}},
     * "capabilities": {"<capability>": {"value": "yes|no|varies", "note": "..."}}}}}}.
     * A class may be named by its simple or qualified name. Every name must exist, and an override may not replace a
     * default that the code gives. An option override applies to every builder of the class that has the option. A capability override replaces the value from the contract tests (for example
     * "varies" where the tests use one model only) and adds an optional note.
     */
    @SuppressWarnings("unchecked")
    private void applyOverrides(ModuleInfo module, List<Map<String, Object>> classes, Path overridesFolder)
            throws IOException {
        Path file = overridesFolder.resolve(module.artifactId() + ".json");
        if (!Files.exists(file)) {
            return;
        }
        String where = file.toString();
        Object parsed;
        try {
            parsed = Json.parse(Files.readString(file, UTF_8));
        } catch (IllegalArgumentException e) {
            problems.add(where + ": not valid JSON: " + e.getMessage());
            return;
        }
        if (!(parsed instanceof Map<?, ?> root) || !root.keySet().equals(Set.of("classes"))
                || !(root.get("classes") instanceof Map<?, ?> classOverrides)) {
            problems.add(where + ": expected {\"classes\": {...}}");
            return;
        }
        for (Map.Entry<?, ?> classEntry : classOverrides.entrySet()) {
            String className = classEntry.getKey().toString();
            List<Map<String, Object>> matches = classes.stream()
                    .filter(entry -> className.equals(entry.get("name")) || className.equals(entry.get("qualifiedName")))
                    .toList();
            if (matches.size() != 1) {
                problems.add(where + ": class " + className
                        + (matches.isEmpty() ? " has no builder in " + module.artifactId() : " is ambiguous, use the qualified name"));
                continue;
            }
            if (!(classEntry.getValue() instanceof Map<?, ?> classOverride)
                    || classOverride.isEmpty()
                    || !OVERRIDE_CLASS_KEYS.containsAll(classOverride.keySet())
                    || classOverride.values().stream().anyMatch(value -> !(value instanceof Map<?, ?>))) {
                problems.add(where + ": class " + className + ": expected {\"options\": {...}, \"capabilities\": {...}}");
                continue;
            }
            if (classOverride.get("capabilities") instanceof Map<?, ?> capabilityOverrides) {
                applyCapabilityOverrides(where, className, matches.get(0), capabilityOverrides);
            }
            Map<?, ?> optionOverrides = classOverride.get("options") instanceof Map<?, ?> map ? map : Map.of();
            List<Map<String, Object>> builders = (List<Map<String, Object>>) matches.get(0).get("builders");
            for (Map.Entry<?, ?> optionEntry : optionOverrides.entrySet()) {
                String optionName = optionEntry.getKey().toString();
                List<Map<String, Object>> options = builders.stream()
                        .flatMap(builder -> ((List<Map<String, Object>>) builder.get("options")).stream())
                        .filter(entry -> optionName.equals(entry.get("name")))
                        .toList();
                if (options.isEmpty()) {
                    problems.add(where + ": class " + className + ": option " + optionName + " does not exist");
                    continue;
                }
                if (!(optionEntry.getValue() instanceof Map<?, ?> values)
                        || !OVERRIDE_OPTION_KEYS.containsAll(values.keySet())) {
                    problems.add(where + ": class " + className + ": option " + optionName
                            + ": only \"default\" and \"description\" can be set");
                    continue;
                }
                if (values.containsKey("description") && !(values.get("description") instanceof String)) {
                    problems.add(where + ": class " + className + ": option " + optionName
                            + ": \"description\" must be a string");
                    continue;
                }
                Optional<Map<String, Object>> withCodeDefault = options.stream()
                        .filter(option -> "code".equals(option.get("defaultSource")))
                        .findFirst();
                if (values.containsKey("default") && withCodeDefault.isPresent()) {
                    problems.add(where + ": class " + className + ": option " + optionName
                            + ": the code already gives the default " + Json.write(withCodeDefault.get().get("default")).trim());
                    continue;
                }
                for (Map<String, Object> option : options) {
                    if (values.containsKey("default")) {
                        option.put("default", values.get("default"));
                        option.put("defaultSource", "override");
                        option.put("defaultExpression", false);
                        count("options with a default from an override", 1);
                    }
                    if (values.containsKey("description")) {
                        ((List<Map<String, Object>>) option.get("signatures"))
                                .forEach(signature -> signature.put("description", values.get("description")));
                    }
                }
            }
        }
    }

    @SuppressWarnings("unchecked")
    private void applyCapabilityOverrides(String where, String className, Map<String, Object> type, Map<?, ?> overrides) {
        Map<String, Object> capabilities = (Map<String, Object>) type.get("capabilities");
        for (Map.Entry<?, ?> entry : overrides.entrySet()) {
            String capability = entry.getKey().toString();
            String prefix = where + ": class " + className + ": capability " + capability;
            if (capabilities == null || !((Map<String, Object>) capabilities.get("values")).containsKey(capability)) {
                problems.add(prefix + " does not exist (no contract test of the class has it)");
                continue;
            }
            if (!(entry.getValue() instanceof Map<?, ?> values)
                    || !OVERRIDE_CAPABILITY_KEYS.containsAll(values.keySet())
                    || !(values.get("value") instanceof String value)
                    || !OVERRIDE_CAPABILITY_VALUES.containsKey(value)
                    || (values.containsKey("note") && !(values.get("note") instanceof String))) {
                problems.add(prefix + ": expected {\"value\": \"yes\", \"no\" or \"varies\", \"note\": \"...\"}");
                continue;
            }
            ((Map<String, Object>) capabilities.get("values")).put(capability, OVERRIDE_CAPABILITY_VALUES.get(value));
            if (values.get("note") instanceof String note) {
                ((Map<String, Object>) capabilities.computeIfAbsent("notes", key -> new TreeMap<String, Object>()))
                        .put(capability, note);
            }
            count("capability values from an override", 1);
        }
    }

    /**
     * Writes the files, then deletes the artifact files that the index of the previous run lists and that were not
     * written this time. Other files of the output folder are left alone.
     */
    private static void writeFiles(Path output, Map<Path, String> files) throws IOException {
        Files.createDirectories(output);
        Set<Path> previous = previousArtifactFiles(output);
        for (Map.Entry<Path, String> file : files.entrySet()) {
            if (!Files.exists(file.getKey()) || !Files.readString(file.getKey(), UTF_8).equals(file.getValue())) {
                Files.writeString(file.getKey(), file.getValue(), UTF_8);
            }
        }
        for (Path path : previous) {
            if (!files.containsKey(path)) {
                Files.deleteIfExists(path);
            }
        }
    }

    private static Set<Path> previousArtifactFiles(Path output) throws IOException {
        Path index = output.resolve(INDEX_FILE);
        if (!Files.exists(index)) {
            return Set.of();
        }
        Set<Path> files = new HashSet<>();
        try {
            if (Json.parse(Files.readString(index, UTF_8)) instanceof Map<?, ?> root
                    && root.get("classes") instanceof Map<?, ?> classes) {
                classes.values().forEach(artifactId -> files.add(output.resolve(artifactId + ".json")));
            }
        } catch (IllegalArgumentException e) {
            return Set.of();
        }
        return files;
    }

    private void count(String counter, int amount) {
        statistics.merge(counter, amount, Integer::sum);
    }

    private void writeReport() {
        Map<String, Object> report = new LinkedHashMap<>();
        Map<String, Object> counts = new LinkedHashMap<>(statistics);
        counts.put("builders that could not be read", unreadable.size());
        counts.put("integration classes without a builder factory", withoutBuilder.size());
        report.put("statistics", counts);
        report.put("unreadable", unreadable);
        report.put("withoutBuilder", withoutBuilder);
        report.put("contractTests", contractTestNotes);
        report.put("problems", problems);
        try {
            Files.writeString(Path.of(optionValues.get("--report")), Json.write(report), UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
