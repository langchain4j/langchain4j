package dev.langchain4j.docs.reference;

import static java.nio.charset.StandardCharsets.UTF_8;

import com.sun.source.tree.AnnotationTree;
import com.sun.source.tree.BinaryTree;
import com.sun.source.tree.ClassTree;
import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.ExpressionTree;
import com.sun.source.tree.IdentifierTree;
import com.sun.source.tree.ImportTree;
import com.sun.source.tree.LiteralTree;
import com.sun.source.tree.MemberSelectTree;
import com.sun.source.tree.MethodInvocationTree;
import com.sun.source.tree.MethodTree;
import com.sun.source.tree.NewClassTree;
import com.sun.source.tree.ParameterizedTypeTree;
import com.sun.source.tree.ParenthesizedTree;
import com.sun.source.tree.PrimitiveTypeTree;
import com.sun.source.tree.ReturnTree;
import com.sun.source.tree.StatementTree;
import com.sun.source.tree.Tree;
import com.sun.source.tree.UnaryTree;
import com.sun.source.util.JavacTask;
import com.sun.source.util.TreeScanner;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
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
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import javax.lang.model.element.Modifier;
import javax.lang.model.type.TypeKind;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;

/**
 * Reads the capabilities of the integration classes from their contract tests.
 *
 * <p>A contract test is a concrete test class that extends one of the {@link #CONTRACTS} of
 * {@code langchain4j-core}, for example {@code OpenAiChatModelIT extends AbstractChatModelIT}. A capability is a
 * {@code boolean supportsX()} (or {@code reportsX()}, {@code rejectsX()}) method without parameters that the contract
 * declares and that a test may override. Its value for a test is what the method returns there, read from the source
 * without running anything: a {@code true} or {@code false} literal, or {@code !}, {@code &&} and {@code ||} over other
 * such methods. Any other body (a field, a condition, a model name) gives no value: the value is never guessed.
 *
 * <p>The classes a test is about are the reference classes it builds with {@code X.builder()} or {@code new X(...)}
 * anywhere in its body, in the bodies of its own superclasses, and in the static methods of other test classes that
 * these bodies call.
 */
final class ContractTests {

    /** The contracts of {@code langchain4j-core}, and the interface the tested class must implement for each. */
    static final Map<String, String> CONTRACTS = Map.of(
            "dev.langchain4j.model.chat.common.AbstractChatModelIT", "ChatModel",
            "dev.langchain4j.model.chat.common.AbstractStreamingChatModelIT", "StreamingChatModel",
            "dev.langchain4j.model.embedding.common.AbstractEmbeddingModelIT", "EmbeddingModel",
            "dev.langchain4j.model.decision.common.AbstractDecisionModelIT", "DecisionModel",
            "dev.langchain4j.store.embedding.EmbeddingStoreWithoutMetadataIT", "EmbeddingStore",
            "dev.langchain4j.store.embedding.EmbeddingStoreWithRemovalIT", "EmbeddingStore");

    private static final List<String> CAPABILITY_PREFIXES = List.of("supports", "reports", "rejects");
    private static final Pattern EXTENDS = Pattern.compile("\\bextends\\s+(?:[\\w.]+\\.)?(\\w+)\\b");

    /**
     * One contract test: its qualified name, its test source folder, the interface its contract tests, the reference
     * classes it builds, the capabilities with a value read from the source, and those whose value could not be read.
     */
    record Test(
            String name,
            Path root,
            String contractInterface,
            Set<String> builtTypes,
            Map<String, Boolean> capabilities,
            Set<String> unknown) {}

    /** The contract tests found, and the concrete tests of a contract that are skipped (with the reason). */
    record Result(List<Test> tests, List<String> skipped) {}

    private record TestClass(String qualifiedName, ClassTree tree, CompilationUnitTree unit, Path root) {}

    private final List<Path> roots;
    private final Set<String> referenceClasses;
    private final Map<String, List<Path>> filesBySimpleName = new HashMap<>();
    private final Map<Path, String> texts = new HashMap<>();
    private final Set<Path> parsedFiles = new HashSet<>();
    private final Map<String, TestClass> classes = new HashMap<>();
    private final JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
    private final StandardJavaFileManager fileManager = compiler.getStandardFileManager(null, null, UTF_8);

    private ContractTests(List<Path> roots, Set<String> referenceClasses) {
        this.roots = roots;
        this.referenceClasses = referenceClasses;
    }

    /**
     * Reads the contract tests in the test source folders {@code roots}. Only the classes in
     * {@code referenceClasses} (qualified names) count as built types.
     */
    static Result read(List<Path> roots, Set<String> referenceClasses) throws IOException {
        return new ContractTests(roots, referenceClasses).read();
    }

    private Result read() throws IOException {
        for (Path root : roots) {
            if (!Files.isDirectory(root)) {
                continue;
            }
            try (Stream<Path> files = Files.walk(root)) {
                for (Path file : files.filter(path -> path.toString().endsWith(".java")).sorted().toList()) {
                    String simpleName = file.getFileName().toString().replaceFirst("\\.java$", "");
                    filesBySimpleName.computeIfAbsent(simpleName, name -> new ArrayList<>()).add(file);
                }
            }
        }
        parse(candidateFiles());

        List<Test> tests = new ArrayList<>();
        List<String> skipped = new ArrayList<>();
        for (TestClass test : new TreeMap<>(classes).values()) {
            if (test.tree().getModifiers().getFlags().contains(Modifier.ABSTRACT)
                    || CONTRACTS.containsKey(test.qualifiedName())) {
                continue;
            }
            List<TestClass> chain = chain(test);
            Optional<TestClass> contract = chain.stream()
                    .filter(type -> CONTRACTS.containsKey(type.qualifiedName()))
                    .findFirst();
            if (contract.isEmpty()) {
                continue;
            }
            if (hasAnnotation(test.tree(), "Disabled")) {
                skipped.add(test.qualifiedName() + ": @Disabled");
                continue;
            }
            tests.add(readTest(test, chain, contract.get()));
        }
        return new Result(tests, skipped);
    }

    /**
     * The files that may hold a contract test or one of its superclasses: the files of the contracts, and every file
     * that extends a class of a file already found. Found by text, so that only these files are parsed.
     */
    private Set<Path> candidateFiles() throws IOException {
        Set<String> names = new HashSet<>();
        CONTRACTS.keySet().forEach(contract -> names.add(contract.substring(contract.lastIndexOf('.') + 1)));
        Set<Path> found = new LinkedHashSet<>();
        boolean grew = true;
        while (grew) {
            grew = false;
            for (Map.Entry<String, List<Path>> entry : filesBySimpleName.entrySet()) {
                for (Path file : entry.getValue()) {
                    if (found.contains(file)) {
                        continue;
                    }
                    boolean candidate = names.contains(entry.getKey());
                    Matcher extended = EXTENDS.matcher(text(file));
                    while (!candidate && extended.find()) {
                        candidate = names.contains(extended.group(1));
                    }
                    if (candidate) {
                        found.add(file);
                        grew |= names.add(entry.getKey());
                    }
                }
            }
        }
        return found;
    }

    private String text(Path file) {
        return texts.computeIfAbsent(file, path -> {
            try {
                return Files.readString(path, UTF_8);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        });
    }

    private void parse(Set<Path> files) {
        List<Path> toParse = files.stream().filter(parsedFiles::add).toList();
        if (toParse.isEmpty()) {
            return;
        }
        Iterable<? extends JavaFileObject> objects = fileManager.getJavaFileObjectsFromPaths(toParse);
        JavacTask task =
                (JavacTask) compiler.getTask(null, fileManager, diagnostic -> {}, List.of("-proc:none"), null, objects);
        try {
            for (CompilationUnitTree unit : task.parse()) {
                Path file = Path.of(unit.getSourceFile().toUri()).toAbsolutePath().normalize();
                Path root = roots.stream()
                        .map(path -> path.toAbsolutePath().normalize())
                        .filter(file::startsWith)
                        .findFirst()
                        .orElse(file.getParent());
                String packageName = unit.getPackageName() == null ? "" : unit.getPackageName() + ".";
                for (Tree declaration : unit.getTypeDecls()) {
                    if (declaration instanceof ClassTree type && !type.getSimpleName().isEmpty()) {
                        String qualifiedName = packageName + type.getSimpleName();
                        classes.putIfAbsent(qualifiedName, new TestClass(qualifiedName, type, unit, root));
                    }
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** The class and its superclasses, as far as they are found in the test sources. */
    private List<TestClass> chain(TestClass type) {
        List<TestClass> chain = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        Optional<TestClass> current = Optional.of(type);
        while (current.isPresent() && seen.add(current.get().qualifiedName())) {
            chain.add(current.get());
            current = superclass(current.get());
        }
        return chain;
    }

    private Optional<TestClass> superclass(TestClass type) {
        Tree extendsClause = type.tree().getExtendsClause();
        if (extendsClause instanceof ParameterizedTypeTree parameterized) {
            extendsClause = parameterized.getType();
        }
        if (extendsClause == null) {
            return Optional.empty();
        }
        return testClass(type, extendsClause.toString());
    }

    /** The qualified names {@code name} may stand for in {@code unit}, the most likely first. */
    private static List<String> candidates(CompilationUnitTree unit, String name) {
        List<String> candidates = new ArrayList<>();
        String first = name.contains(".") ? name.substring(0, name.indexOf('.')) : name;
        String rest = name.contains(".") ? name.substring(name.indexOf('.')) : "";
        for (ImportTree importTree : unit.getImports()) {
            String imported = importTree.getQualifiedIdentifier().toString();
            if (!importTree.isStatic() && imported.endsWith("." + first)) {
                candidates.add(imported + rest);
            }
        }
        String packageName = unit.getPackageName() == null ? "" : unit.getPackageName() + ".";
        candidates.add(packageName + name);
        for (ImportTree importTree : unit.getImports()) {
            String imported = importTree.getQualifiedIdentifier().toString();
            if (!importTree.isStatic() && imported.endsWith(".*")) {
                candidates.add(imported.substring(0, imported.length() - 1) + name);
            }
        }
        if (name.contains(".")) {
            candidates.add(name);
        }
        return candidates;
    }

    private Test readTest(TestClass test, List<TestClass> chain, TestClass contract) {
        Path contractRoot = contract.root();
        int contractIndex = chain.indexOf(contract);
        Set<TestClass> contractClasses = new LinkedHashSet<>();
        for (int i = 1; i < chain.size(); i++) {
            TestClass type = chain.get(i);
            if (i >= contractIndex || type.root().equals(contractRoot)) {
                contractClasses.add(type);
            }
        }

        Set<String> capabilityNames = new TreeSet<>();
        for (TestClass type : contractClasses) {
            for (MethodTree method : methods(type)) {
                if (isCapability(method)) {
                    capabilityNames.add(method.getName().toString());
                }
            }
        }
        Map<String, Boolean> capabilities = new TreeMap<>();
        Set<String> unknown = new TreeSet<>();
        for (String capability : capabilityNames) {
            Optional<Boolean> value = value(chain, 0, capability, new HashSet<>());
            if (value.isPresent()) {
                capabilities.put(capability, value.get());
            } else {
                unknown.add(capability);
            }
        }

        Set<String> builtTypes = new TreeSet<>();
        for (TestClass type : chain) {
            if (!contractClasses.contains(type)) {
                builtTypes.addAll(builtTypes(type));
            }
        }
        return new Test(test.qualifiedName(), test.root(), CONTRACTS.get(contract.qualifiedName()), builtTypes, capabilities, unknown);
    }

    private static List<MethodTree> methods(TestClass type) {
        return type.tree().getMembers().stream()
                .filter(MethodTree.class::isInstance)
                .map(MethodTree.class::cast)
                .toList();
    }

    private static boolean isCapability(MethodTree method) {
        Set<Modifier> flags = method.getModifiers().getFlags();
        return method.getParameters().isEmpty()
                && method.getReturnType() instanceof PrimitiveTypeTree type
                && type.getPrimitiveTypeKind() == TypeKind.BOOLEAN
                && !flags.contains(Modifier.PRIVATE)
                && !flags.contains(Modifier.STATIC)
                && !hasAnnotation(method.getModifiers().getAnnotations(), "Deprecated")
                && CAPABILITY_PREFIXES.stream()
                        .anyMatch(prefix -> method.getName().toString().startsWith(prefix));
    }

    /**
     * What {@code name()} returns when it is called on the class {@code chain.get(0)}, looking for the method from
     * {@code chain.get(from)} up (a {@code super} call starts one class higher).
     */
    private Optional<Boolean> value(List<TestClass> chain, int from, String name, Set<String> evaluating) {
        for (int i = from; i < chain.size(); i++) {
            Optional<MethodTree> method = methods(chain.get(i)).stream()
                    .filter(candidate -> candidate.getName().contentEquals(name))
                    .filter(candidate -> candidate.getParameters().isEmpty())
                    .findFirst();
            if (method.isEmpty()) {
                continue;
            }
            if (method.get().getBody() == null || !evaluating.add(i + ":" + name)) {
                return Optional.empty();
            }
            List<? extends StatementTree> statements = method.get().getBody().getStatements();
            if (statements.size() != 1 || !(statements.get(0) instanceof ReturnTree returned)) {
                return Optional.empty();
            }
            Optional<Boolean> value = evaluate(returned.getExpression(), chain, i, evaluating);
            evaluating.remove(i + ":" + name);
            return value;
        }
        return Optional.empty();
    }

    private Optional<Boolean> evaluate(ExpressionTree expression, List<TestClass> chain, int declaredIn, Set<String> evaluating) {
        if (expression instanceof ParenthesizedTree parenthesized) {
            return evaluate(parenthesized.getExpression(), chain, declaredIn, evaluating);
        }
        if (expression instanceof LiteralTree literal && literal.getValue() instanceof Boolean value) {
            return Optional.of(value);
        }
        if (expression instanceof UnaryTree unary && unary.getKind() == Tree.Kind.LOGICAL_COMPLEMENT) {
            return evaluate(unary.getExpression(), chain, declaredIn, evaluating).map(value -> !value);
        }
        if (expression instanceof BinaryTree binary
                && (binary.getKind() == Tree.Kind.CONDITIONAL_AND || binary.getKind() == Tree.Kind.CONDITIONAL_OR)) {
            Optional<Boolean> left = evaluate(binary.getLeftOperand(), chain, declaredIn, evaluating);
            Optional<Boolean> right = evaluate(binary.getRightOperand(), chain, declaredIn, evaluating);
            if (left.isEmpty() || right.isEmpty()) {
                return Optional.empty();
            }
            return Optional.of(binary.getKind() == Tree.Kind.CONDITIONAL_AND
                    ? left.get() && right.get()
                    : left.get() || right.get());
        }
        if (expression instanceof MethodInvocationTree invocation && invocation.getArguments().isEmpty()) {
            ExpressionTree select = invocation.getMethodSelect();
            if (select instanceof IdentifierTree identifier) {
                return value(chain, 0, identifier.getName().toString(), evaluating);
            }
            if (select instanceof MemberSelectTree member && member.getExpression() instanceof IdentifierTree owner) {
                if (owner.getName().contentEquals("this")) {
                    return value(chain, 0, member.getIdentifier().toString(), evaluating);
                }
                if (owner.getName().contentEquals("super")) {
                    return value(chain, declaredIn + 1, member.getIdentifier().toString(), evaluating);
                }
            }
        }
        return Optional.empty();
    }

    /**
     * The reference classes that {@code type} builds with {@code X.builder()} (or another static {@code X.*Builder()}
     * method) or {@code new X(...)}, also in the static methods of other test classes that it calls, such as
     * {@code TestUtils.store()}, and in the methods these call in their own class.
     */
    private Set<String> builtTypes(TestClass type) {
        Set<String> built = new TreeSet<>();
        collectBuiltTypes(type, type.tree(), built, new HashSet<>());
        return built;
    }

    private void collectBuiltTypes(TestClass type, Tree tree, Set<String> built, Set<String> visited) {
        new TreeScanner<Void, Void>() {
            @Override
            public Void visitMethodInvocation(MethodInvocationTree invocation, Void unused) {
                if (invocation.getMethodSelect() instanceof IdentifierTree identifier) {
                    String method = identifier.getName().toString();
                    methods(type).stream()
                            .filter(candidate -> candidate.getName().contentEquals(method))
                            .filter(candidate -> visited.add(type.qualifiedName() + "#" + method))
                            .forEach(candidate -> collectBuiltTypes(type, candidate, built, visited));
                } else if (invocation.getMethodSelect() instanceof MemberSelectTree member
                        && (member.getExpression() instanceof IdentifierTree
                                || member.getExpression() instanceof MemberSelectTree)) {
                    String owner = member.getExpression().toString();
                    String method = member.getIdentifier().toString();
                    Optional<String> referenceClass = referenceClass(type, owner);
                    if (referenceClass.isPresent()) {
                        if (method.toLowerCase(Locale.ROOT).endsWith("builder")) {
                            built.add(referenceClass.get());
                        }
                    } else {
                        testClass(type, owner).ifPresent(helper -> methods(helper).stream()
                                .filter(candidate -> candidate.getName().contentEquals(method))
                                .filter(candidate -> candidate.getModifiers().getFlags().contains(Modifier.STATIC))
                                .filter(candidate -> visited.add(helper.qualifiedName() + "#" + method))
                                .forEach(candidate -> collectBuiltTypes(helper, candidate, built, visited)));
                    }
                }
                return super.visitMethodInvocation(invocation, unused);
            }

            @Override
            public Void visitNewClass(NewClassTree newClass, Void unused) {
                Tree created = newClass.getIdentifier();
                if (created instanceof ParameterizedTypeTree parameterized) {
                    created = parameterized.getType();
                }
                referenceClass(type, created.toString()).ifPresent(built::add);
                return super.visitNewClass(newClass, unused);
            }
        }.scan(tree, null);
    }

    private Optional<String> referenceClass(TestClass type, String name) {
        return candidates(type.unit(), name).stream()
                .filter(referenceClasses::contains)
                .findFirst();
    }

    private Optional<TestClass> testClass(TestClass type, String name) {
        if (!Character.isUpperCase(name.charAt(name.lastIndexOf('.') + 1))) {
            return Optional.empty();
        }
        for (String candidate : candidates(type.unit(), name)) {
            String simpleName = candidate.substring(candidate.lastIndexOf('.') + 1);
            parse(new HashSet<>(filesBySimpleName.getOrDefault(simpleName, List.of())));
            if (classes.containsKey(candidate)) {
                return Optional.of(classes.get(candidate));
            }
        }
        return Optional.empty();
    }

    private static boolean hasAnnotation(ClassTree type, String simpleName) {
        return hasAnnotation(type.getModifiers().getAnnotations(), simpleName);
    }

    private static boolean hasAnnotation(List<? extends AnnotationTree> annotations, String simpleName) {
        return annotations.stream()
                .map(annotation -> annotation.getAnnotationType().toString())
                .anyMatch(name -> name.equals(simpleName) || name.endsWith("." + simpleName));
    }

    /**
     * The capabilities of each reference class: the value of every capability that all its contract tests agree on,
     * {@code "varies"} where they do not, and the tests that were read. A capability that one test gives no value for
     * is left out, so that the reference never shows a guess.
     *
     * <p>Only the tests of the class's own module count ({@code testRoots}: class to test source folder). A test of
     * another module that builds the class tests it against another server, such as {@code OpenAiChatModel} against
     * Ollama in {@code langchain4j-ollama}, and says nothing about the provider of the class.
     */
    static Map<String, Map<String, Object>> capabilitiesByClass(
            List<Test> tests, Map<String, Set<String>> interfaces, Map<String, Path> testRoots) {
        Map<String, List<Test>> testsByClass = new TreeMap<>();
        for (Test test : tests) {
            for (String type : test.builtTypes()) {
                if (interfaces.getOrDefault(type, Set.of()).contains(test.contractInterface())
                        && test.root().equals(testRoots.get(type))) {
                    testsByClass.computeIfAbsent(type, name -> new ArrayList<>()).add(test);
                }
            }
        }
        Map<String, Map<String, Object>> result = new TreeMap<>();
        testsByClass.forEach((type, classTests) -> {
            Map<String, Object> values = new TreeMap<>();
            Set<String> unknown = new HashSet<>();
            for (Test test : classTests) {
                unknown.addAll(test.unknown());
                test.capabilities().forEach((name, value) -> values.merge(name, value, (a, b) -> a.equals(b) ? a : "varies"));
            }
            unknown.forEach(values::remove);
            Map<String, Object> capabilities = new LinkedHashMap<>();
            capabilities.put("tests", classTests.stream()
                    .map(test -> test.name().substring(test.name().lastIndexOf('.') + 1))
                    .distinct()
                    .sorted()
                    .collect(Collectors.toList()));
            capabilities.put("values", values);
            result.put(type, capabilities);
        });
        return result;
    }
}
