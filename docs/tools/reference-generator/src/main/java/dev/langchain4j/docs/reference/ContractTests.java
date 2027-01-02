package dev.langchain4j.docs.reference;

import static java.nio.charset.StandardCharsets.UTF_8;

import com.sun.source.tree.AnnotationTree;
import com.sun.source.tree.AssignmentTree;
import com.sun.source.tree.BinaryTree;
import com.sun.source.tree.ClassTree;
import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.ExpressionTree;
import com.sun.source.tree.IdentifierTree;
import com.sun.source.tree.IfTree;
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
import com.sun.source.tree.VariableTree;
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
import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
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
 * <p>A value counts only when a test checks it ({@link Test#tested()}). A contract test method is guarded by a
 * capability when its {@code @EnabledIf} or {@code @DisabledIf} names it, when its body calls it (for example in
 * {@code assumeTrue(...)} or an {@code if}), or through a capability that is derived from it (such as
 * {@code supportsToolChoiceRequiredWithSingleTool()}, which returns {@code supportsToolChoiceRequired()}). A guarded
 * test is active unless the test class overrides it with {@code @Disabled} or without a test annotation. Then:
 * <ul>
 *     <li>a value that the test class or one of its superclasses of the same module sets counts when at least one
 *     active test is guarded by the capability;</li>
 *     <li>a value inherited from the contract counts only when an active test that runs for the test class checks
 *     that value: an {@code @EnabledIf}, {@code assumeTrue(...)} or {@code if} for {@code true}, a {@code @DisabledIf}
 *     or the {@code else} of an {@code if} for {@code false}. For example, {@code supportsChatAsync()} is
 *     {@code false} in the contract, which only means that its test does not run.</li>
 * </ul>
 *
 * <p>The classes a test is about are the reference classes that its subject methods build with {@code X.builder()}
 * or {@code new X(...)}: the methods of the contract that give the object under test, such as {@code models()} or
 * {@code embeddingStore()}, as the test class and its own superclasses implement them, with the methods and fields they
 * use and the static methods of other test classes they call. A class that a test builds only for something else, such
 * as a content retriever next to the store under test, does not count.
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
     * classes it builds, the capabilities with a value read from the source, those whose value could not be read, and
     * the capabilities (of both) that an active test checks.
     */
    record Test(
            String name,
            Path root,
            String contractInterface,
            Set<String> builtTypes,
            Map<String, Boolean> capabilities,
            Set<String> unknown,
            Set<String> tested) {}

    /** The value that {@link #capabilitiesByClass} gives a capability that no active test checks. */
    static final String NOT_TESTED = "not-tested";

    /**
     * Capabilities that are left out instead of {@link #NOT_TESTED} when no active test checks them. The contract
     * checks {@code supportsDefaultRequestParameters()} only in the tests of features that a model does not support,
     * so for most classes it would be "Not tested", which says nothing useful.
     */
    static final Set<String> LEFT_OUT_WHEN_NOT_TESTED = Set.of("supportsDefaultRequestParameters");

    private static final Set<String> TEST_ANNOTATIONS =
            Set.of("Test", "ParameterizedTest", "RepeatedTest", "TestFactory", "TestTemplate");

    /**
     * How a test method depends on capabilities: the capabilities that must be true or false for the test to run
     * ({@code @EnabledIf}, {@code @DisabledIf}, and the parts of an {@code assumeTrue(...)} or {@code assumeFalse(...)}
     * that must all hold), and those it checks when they are true, when they are false, or either way (also through
     * derived capabilities and {@code if} conditions).
     */
    private record Guards(
            Set<String> requiredTrue,
            Set<String> requiredFalse,
            Set<String> whenTrue,
            Set<String> whenFalse,
            Set<String> either) {

        Guards() {
            this(new HashSet<>(), new HashSet<>(), new HashSet<>(), new HashSet<>(), new HashSet<>());
        }

        /** Whether the test runs to its end, given the capability values of the test class. */
        boolean runs(Map<String, Boolean> values) {
            return requiredTrue.stream().allMatch(name -> Boolean.TRUE.equals(values.get(name)))
                    && requiredFalse.stream().allMatch(name -> Boolean.FALSE.equals(values.get(name)));
        }

        boolean mentions(String capability) {
            return whenTrue.contains(capability) || whenFalse.contains(capability) || either.contains(capability);
        }

        Set<String> runningWhen(boolean value) {
            return value ? whenTrue : whenFalse;
        }
    }

    private enum Polarity {
        TRUE,
        FALSE,
        EITHER;

        Polarity negate() {
            return this == TRUE ? FALSE : this == FALSE ? TRUE : EITHER;
        }
    }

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
        ContractTests reader = new ContractTests(roots, referenceClasses);
        try {
            return reader.read();
        } finally {
            reader.fileManager.close();
        }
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
        DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
        JavacTask task = (JavacTask) compiler.getTask(null, fileManager, diagnostics, List.of("-proc:none"), null, objects);
        try {
            Iterable<? extends CompilationUnitTree> units = task.parse();
            List<String> errors = syntaxErrors(diagnostics);
            if (!errors.isEmpty()) {
                throw new IllegalStateException("cannot parse the test sources: " + String.join("; ", errors));
            }
            for (CompilationUnitTree unit : units) {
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

    /** The syntax errors that javac found while parsing, as {@code <file>:<line>: <message>}. */
    static List<String> syntaxErrors(DiagnosticCollector<JavaFileObject> diagnostics) {
        return diagnostics.getDiagnostics().stream()
                .filter(diagnostic -> diagnostic.getKind() == Diagnostic.Kind.ERROR)
                .map(diagnostic -> (diagnostic.getSource() == null ? "" : diagnostic.getSource().getName() + ":")
                        + diagnostic.getLineNumber() + ": " + diagnostic.getMessage(Locale.ROOT))
                .toList();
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

        Set<TestClass> ownClasses = new HashSet<>();
        for (TestClass type : chain) {
            if (!contractClasses.contains(type) && type.root().equals(test.root())) {
                ownClasses.add(type);
            }
        }
        List<Guards> activeTests = activeContractTests(chain, contractClasses, capabilityNames);
        Set<String> tested = new TreeSet<>();
        for (String capability : capabilityNames) {
            Boolean value = capabilities.get(capability);
            boolean checked = value == null
                    // the value cannot be read, so it is left out later instead of being shown as not tested
                    ? setsValue(chain, 0, capability, ownClasses, new HashSet<>())
                            && activeTests.stream().anyMatch(guards -> guards.mentions(capability))
                    : activeTests.stream()
                            .anyMatch(guards -> guards.runs(capabilities)
                                    && guards.runningWhen(value).contains(capability));
            if (checked) {
                tested.add(capability);
            }
        }

        String contractInterface = CONTRACTS.get(contract.qualifiedName());
        List<TestClass> ownChain = chain.stream().filter(type -> !contractClasses.contains(type)).toList();
        Set<String> builtTypes = new TreeSet<>();
        Set<String> visited = new HashSet<>();
        for (String subject : subjectMethods(contractClasses, contractInterface)) {
            collectCalledMethod(ownChain, subject, builtTypes, visited);
        }
        return new Test(
                test.qualifiedName(),
                test.root(),
                contractInterface,
                builtTypes,
                capabilities,
                unknown,
                tested);
    }

    /**
     * Whether the value of {@code name()}, called on {@code chain.get(0)}, comes from a method of {@code ownClasses}:
     * the method itself or a capability it calls.
     */
    private boolean setsValue(List<TestClass> chain, int from, String name, Set<TestClass> ownClasses, Set<String> visiting) {
        for (int i = from; i < chain.size(); i++) {
            TestClass type = chain.get(i);
            Optional<MethodTree> method = methods(type).stream()
                    .filter(candidate -> candidate.getName().contentEquals(name))
                    .filter(candidate -> candidate.getParameters().isEmpty())
                    .findFirst();
            if (method.isEmpty()) {
                continue;
            }
            if (ownClasses.contains(type)) {
                return true;
            }
            if (method.get().getBody() == null || !visiting.add(i + ":" + name)) {
                return false;
            }
            int declaredIn = i;
            boolean[] own = {false};
            new TreeScanner<Void, Void>() {
                @Override
                public Void visitMethodInvocation(MethodInvocationTree invocation, Void unused) {
                    if (invocation.getArguments().isEmpty()) {
                        ExpressionTree select = invocation.getMethodSelect();
                        if (select instanceof IdentifierTree identifier) {
                            own[0] |= setsValue(chain, 0, identifier.getName().toString(), ownClasses, visiting);
                        } else if (select instanceof MemberSelectTree member
                                && member.getExpression() instanceof IdentifierTree owner) {
                            if (owner.getName().contentEquals("this")) {
                                own[0] |= setsValue(chain, 0, member.getIdentifier().toString(), ownClasses, visiting);
                            } else if (owner.getName().contentEquals("super")) {
                                own[0] |= setsValue(
                                        chain, declaredIn + 1, member.getIdentifier().toString(), ownClasses, visiting);
                            }
                        }
                    }
                    return super.visitMethodInvocation(invocation, unused);
                }
            }.scan(method.get().getBody(), null);
            return own[0];
        }
        return false;
    }

    /**
     * The guards of each test method of the contract that runs for the test class {@code chain.get(0)}: not
     * overridden there, or overridden with a test annotation and without {@code @Disabled}.
     */
    private List<Guards> activeContractTests(
            List<TestClass> chain, Set<TestClass> contractClasses, Set<String> capabilityNames) {
        Map<String, Guards> guardsByTest = new LinkedHashMap<>();
        for (TestClass type : contractClasses) {
            for (MethodTree method : methods(type)) {
                if (isTest(method)) {
                    readGuards(
                            method,
                            guardsByTest.computeIfAbsent(testKey(method), key -> new Guards()),
                            chain,
                            contractClasses,
                            capabilityNames);
                }
            }
        }
        List<Guards> active = new ArrayList<>();
        guardsByTest.forEach((key, guards) -> {
            Optional<MethodTree> effective = chain.stream()
                    .flatMap(type -> methods(type).stream())
                    .filter(method -> testKey(method).equals(key))
                    .findFirst();
            if (effective.isPresent()
                    && isTest(effective.get())
                    && !hasAnnotation(effective.get().getModifiers().getAnnotations(), "Disabled")) {
                active.add(guards);
            }
        });
        return active;
    }

    private static String testKey(MethodTree method) {
        return method.getName() + "/" + method.getParameters().size();
    }

    private static boolean isTest(MethodTree method) {
        return TEST_ANNOTATIONS.stream()
                .anyMatch(annotation -> hasAnnotation(method.getModifiers().getAnnotations(), annotation));
    }

    private void readGuards(
            MethodTree method,
            Guards guards,
            List<TestClass> chain,
            Set<TestClass> contractClasses,
            Set<String> capabilityNames) {
        for (AnnotationTree annotation : method.getModifiers().getAnnotations()) {
            String name = annotation.getAnnotationType().toString();
            Polarity polarity = name.equals("EnabledIf") || name.endsWith(".EnabledIf")
                    ? Polarity.TRUE
                    : name.equals("DisabledIf") || name.endsWith(".DisabledIf") ? Polarity.FALSE : null;
            if (polarity == null) {
                continue;
            }
            for (ExpressionTree argument : annotation.getArguments()) {
                ExpressionTree value = argument instanceof AssignmentTree assignment ? assignment.getExpression() : argument;
                if (value instanceof LiteralTree literal && literal.getValue() instanceof String capability) {
                    (polarity == Polarity.TRUE ? guards.requiredTrue() : guards.requiredFalse()).add(capability);
                    addGuard(capability, polarity, guards, chain, contractClasses, capabilityNames, new HashSet<>());
                }
            }
        }
        if (method.getBody() == null) {
            return;
        }
        new TreeScanner<Void, Void>() {
            @Override
            public Void visitIf(IfTree ifTree, Void unused) {
                // the then branch runs when the condition is true, the else branch when it is false
                guardsOf(ifTree.getCondition(), Polarity.TRUE, guards, chain, contractClasses, capabilityNames, new HashSet<>());
                if (ifTree.getElseStatement() != null) {
                    guardsOf(ifTree.getCondition(), Polarity.FALSE, guards, chain, contractClasses, capabilityNames, new HashSet<>());
                }
                return super.visitIf(ifTree, unused);
            }

            @Override
            public Void visitMethodInvocation(MethodInvocationTree invocation, Void unused) {
                String called = calledName(invocation);
                if ((called.equals("assumeTrue") || called.equals("assumeFalse")) && !invocation.getArguments().isEmpty()) {
                    Polarity polarity = called.equals("assumeTrue") ? Polarity.TRUE : Polarity.FALSE;
                    requirements(invocation.getArguments().get(0), polarity, guards, capabilityNames);
                    guardsOf(invocation.getArguments().get(0), polarity, guards, chain, contractClasses, capabilityNames, new HashSet<>());
                    invocation.getArguments().stream().skip(1).forEach(argument -> scan(argument, null));
                    return null;
                }
                if (invocation.getArguments().isEmpty() && capabilityNames.contains(called)) {
                    addGuard(called, Polarity.EITHER, guards, chain, contractClasses, capabilityNames, new HashSet<>());
                }
                return super.visitMethodInvocation(invocation, unused);
            }
        }.scan(method.getBody(), null);
    }

    /**
     * Adds the capabilities that must have a given value for {@code condition} to be {@code polarity}: {@code a && b}
     * is true only when both are true, {@code a || b} is false only when both are false. A condition that can hold in
     * several ways adds nothing.
     */
    private static void requirements(
            ExpressionTree condition, Polarity polarity, Guards guards, Set<String> capabilityNames) {
        if (condition instanceof ParenthesizedTree parenthesized) {
            requirements(parenthesized.getExpression(), polarity, guards, capabilityNames);
        } else if (condition instanceof UnaryTree unary && unary.getKind() == Tree.Kind.LOGICAL_COMPLEMENT) {
            requirements(unary.getExpression(), polarity.negate(), guards, capabilityNames);
        } else if (condition instanceof BinaryTree binary
                && ((binary.getKind() == Tree.Kind.CONDITIONAL_AND && polarity == Polarity.TRUE)
                        || (binary.getKind() == Tree.Kind.CONDITIONAL_OR && polarity == Polarity.FALSE))) {
            requirements(binary.getLeftOperand(), polarity, guards, capabilityNames);
            requirements(binary.getRightOperand(), polarity, guards, capabilityNames);
        } else if (condition instanceof MethodInvocationTree invocation
                && invocation.getArguments().isEmpty()
                && capabilityNames.contains(calledName(invocation))) {
            (polarity == Polarity.TRUE ? guards.requiredTrue() : guards.requiredFalse()).add(calledName(invocation));
        }
    }

    /** The simple name of the called method: {@code x()}, {@code this.x()} or {@code Assumptions.x()}. */
    private static String calledName(MethodInvocationTree invocation) {
        ExpressionTree select = invocation.getMethodSelect();
        if (select instanceof IdentifierTree identifier) {
            return identifier.getName().toString();
        }
        if (select instanceof MemberSelectTree member
                && member.getExpression() instanceof IdentifierTree owner
                && !owner.getName().contentEquals("super")) {
            return member.getIdentifier().toString();
        }
        return "";
    }

    /** Adds {@code capability}, and the capabilities that its body in the contract derives it from, to the guards. */
    private void addGuard(
            String capability,
            Polarity polarity,
            Guards guards,
            List<TestClass> chain,
            Set<TestClass> contractClasses,
            Set<String> capabilityNames,
            Set<String> visiting) {
        (polarity == Polarity.TRUE ? guards.whenTrue() : polarity == Polarity.FALSE ? guards.whenFalse() : guards.either())
                .add(capability);
        if (!visiting.add(capability + ":" + polarity)) {
            return;
        }
        chain.stream()
                .filter(contractClasses::contains)
                .flatMap(type -> methods(type).stream())
                .filter(method -> method.getName().contentEquals(capability) && method.getParameters().isEmpty())
                .findFirst()
                .filter(method -> method.getBody() != null && method.getBody().getStatements().size() == 1)
                .map(method -> method.getBody().getStatements().get(0))
                .filter(ReturnTree.class::isInstance)
                .ifPresent(returned -> guardsOf(
                        ((ReturnTree) returned).getExpression(),
                        polarity,
                        guards,
                        chain,
                        contractClasses,
                        capabilityNames,
                        visiting));
    }

    private void guardsOf(
            ExpressionTree expression,
            Polarity polarity,
            Guards guards,
            List<TestClass> chain,
            Set<TestClass> contractClasses,
            Set<String> capabilityNames,
            Set<String> visiting) {
        if (expression instanceof ParenthesizedTree parenthesized) {
            guardsOf(parenthesized.getExpression(), polarity, guards, chain, contractClasses, capabilityNames, visiting);
        } else if (expression instanceof UnaryTree unary && unary.getKind() == Tree.Kind.LOGICAL_COMPLEMENT) {
            guardsOf(unary.getExpression(), polarity.negate(), guards, chain, contractClasses, capabilityNames, visiting);
        } else if (expression instanceof BinaryTree binary
                && (binary.getKind() == Tree.Kind.CONDITIONAL_AND || binary.getKind() == Tree.Kind.CONDITIONAL_OR)) {
            // a && b is true only when both are true; a || b is false only when both are false
            Polarity both = binary.getKind() == Tree.Kind.CONDITIONAL_AND
                    ? (polarity == Polarity.TRUE ? Polarity.TRUE : Polarity.EITHER)
                    : (polarity == Polarity.FALSE ? Polarity.FALSE : Polarity.EITHER);
            guardsOf(binary.getLeftOperand(), both, guards, chain, contractClasses, capabilityNames, visiting);
            guardsOf(binary.getRightOperand(), both, guards, chain, contractClasses, capabilityNames, visiting);
        } else if (expression instanceof MethodInvocationTree invocation && invocation.getArguments().isEmpty()) {
            String called = calledName(invocation);
            if (capabilityNames.contains(called)) {
                addGuard(called, polarity, guards, chain, contractClasses, capabilityNames, visiting);
            }
        } else if (expression != null) {
            new TreeScanner<Void, Void>() {
                @Override
                public Void visitMethodInvocation(MethodInvocationTree invocation, Void unused) {
                    String called = calledName(invocation);
                    if (invocation.getArguments().isEmpty() && capabilityNames.contains(called)) {
                        addGuard(called, Polarity.EITHER, guards, chain, contractClasses, capabilityNames, visiting);
                    }
                    return super.visitMethodInvocation(invocation, unused);
                }
            }.scan(expression, null);
        }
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
     * The methods of the contract that give the object under test: those that return the contract interface, or a
     * type variable of the contract or a list of it, such as {@code models()}, {@code createModelWith(...)} or
     * {@code embeddingStore()}.
     */
    private static Set<String> subjectMethods(Set<TestClass> contractClasses, String contractInterface) {
        Set<String> subjects = new TreeSet<>();
        Pattern interfaceName = Pattern.compile("\\b" + contractInterface + "\\b");
        for (TestClass type : contractClasses) {
            Set<String> typeVariables = type.tree().getTypeParameters().stream()
                    .map(parameter -> parameter.getName().toString())
                    .collect(Collectors.toSet());
            for (MethodTree method : methods(type)) {
                if (method.getReturnType() == null || method.getModifiers().getFlags().contains(Modifier.STATIC)) {
                    continue;
                }
                String returned = method.getReturnType().toString();
                boolean typeVariable = typeVariables.stream()
                        .anyMatch(name -> returned.equals(name) || returned.matches("(?:java\\.util\\.)?List<" + name + ">"));
                if (typeVariable || interfaceName.matcher(returned).find()) {
                    subjects.add(method.getName().toString());
                }
            }
        }
        return subjects;
    }

    /**
     * Collects the reference classes that the methods named {@code name} build, in the first class of {@code scope}
     * that declares such a method (all its overloads).
     */
    private void collectCalledMethod(List<TestClass> scope, String name, Set<String> built, Set<String> visited) {
        for (TestClass type : scope) {
            List<MethodTree> declared = methods(type).stream()
                    .filter(method -> method.getName().contentEquals(name))
                    .toList();
            if (!declared.isEmpty()) {
                if (visited.add(type.qualifiedName() + "#" + name)) {
                    declared.forEach(method -> collectBuiltTypes(scope, type, method, method, built, visited));
                }
                return;
            }
        }
    }

    /**
     * Collects the reference classes that the field {@code name} of the first class of {@code scope} that declares it
     * holds: built in its initializer or in an assignment to it in one of these classes.
     */
    private void collectField(List<TestClass> scope, String name, Set<String> built, Set<String> visited) {
        for (TestClass type : scope) {
            Optional<VariableTree> field = type.tree().getMembers().stream()
                    .filter(VariableTree.class::isInstance)
                    .map(VariableTree.class::cast)
                    .filter(variable -> variable.getName().contentEquals(name))
                    .findFirst();
            if (field.isEmpty()) {
                continue;
            }
            if (!visited.add(type.qualifiedName() + "." + name)) {
                return;
            }
            if (field.get().getInitializer() != null) {
                collectBuiltTypes(scope, type, field.get().getInitializer(), null, built, visited);
            }
            for (TestClass owner : scope) {
                for (Tree member : owner.tree().getMembers()) {
                    collectAssignments(scope, owner, member, name, built, visited);
                }
            }
            return;
        }
    }

    /**
     * Collects the reference classes assigned to {@code name} in {@code member}: a field, or a local variable of
     * {@code member} when {@code member} is the method that declares it. A local variable that is assigned is followed
     * in the same method, as in {@code store = storeBuiltHere;}.
     */
    private void collectAssignments(
            List<TestClass> scope, TestClass owner, Tree member, String name, Set<String> built, Set<String> visited) {
        new TreeScanner<Void, Void>() {
            @Override
            public Void visitAssignment(AssignmentTree assignment, Void unused) {
                if (isField(assignment.getVariable(), name)) {
                    collectBuiltTypes(scope, owner, assignment.getExpression(), member, built, visited);
                }
                return super.visitAssignment(assignment, unused);
            }
        }.scan(member, null);
    }

    private void collectLocal(
            List<TestClass> scope, TestClass type, Tree method, String name, Set<String> built, Set<String> visited) {
        if (!visited.add(System.identityHashCode(method) + ":" + name)) {
            return;
        }
        new TreeScanner<Void, Void>() {
            @Override
            public Void visitVariable(VariableTree variable, Void unused) {
                if (variable.getName().contentEquals(name) && variable.getInitializer() != null) {
                    collectBuiltTypes(scope, type, variable.getInitializer(), method, built, visited);
                }
                return super.visitVariable(variable, unused);
            }
        }.scan(method, null);
        collectAssignments(scope, type, method, name, built, visited);
    }

    private static boolean declaresLocal(Tree method, String name) {
        boolean[] found = {false};
        new TreeScanner<Void, Void>() {
            @Override
            public Void visitVariable(VariableTree variable, Void unused) {
                found[0] |= variable.getName().contentEquals(name);
                return super.visitVariable(variable, unused);
            }
        }.scan(method, null);
        return found[0];
    }

    private static boolean isField(ExpressionTree variable, String name) {
        if (variable instanceof IdentifierTree identifier) {
            return identifier.getName().contentEquals(name);
        }
        return variable instanceof MemberSelectTree member
                && member.getExpression() instanceof IdentifierTree owner
                && owner.getName().contentEquals("this")
                && member.getIdentifier().contentEquals(name);
    }

    /**
     * Collects the reference classes that {@code tree} (code of {@code type}) builds with {@code X.builder()} (or
     * another static {@code X.*Builder()} method) or {@code new X(...)}, following the methods and fields of
     * {@code scope} it uses, the local variables of {@code method} (the member {@code tree} is in, or {@code null}
     * for a field initializer), and the static methods of other test classes it calls, such as
     * {@code TestUtils.store()}.
     */
    private void collectBuiltTypes(
            List<TestClass> scope, TestClass type, Tree tree, Tree method, Set<String> built, Set<String> visited) {
        new TreeScanner<Void, Void>() {
            @Override
            public Void visitMethodInvocation(MethodInvocationTree invocation, Void unused) {
                ExpressionTree select = invocation.getMethodSelect();
                if (select instanceof IdentifierTree identifier) {
                    collectCalledMethod(scope, identifier.getName().toString(), built, visited);
                } else if (select instanceof MemberSelectTree member
                        && member.getExpression() instanceof IdentifierTree self
                        && (self.getName().contentEquals("this") || self.getName().contentEquals("super"))) {
                    collectCalledMethod(scope, member.getIdentifier().toString(), built, visited);
                } else if (select instanceof MemberSelectTree member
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
                                .forEach(candidate -> collectBuiltTypes(List.of(helper), helper, candidate, candidate, built, visited)));
                    }
                }
                return super.visitMethodInvocation(invocation, unused);
            }

            @Override
            public Void visitIdentifier(IdentifierTree identifier, Void unused) {
                String name = identifier.getName().toString();
                if (method != null && declaresLocal(method, name)) {
                    collectLocal(scope, type, method, name, built, visited);
                } else {
                    collectField(scope, name, built, visited);
                }
                return null;
            }

            @Override
            public Void visitMemberSelect(MemberSelectTree member, Void unused) {
                if (member.getExpression() instanceof IdentifierTree self && self.getName().contentEquals("this")) {
                    collectField(scope, member.getIdentifier().toString(), built, visited);
                    return null;
                }
                return super.visitMemberSelect(member, unused);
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
     * The capabilities of each reference class: the value of every capability that all its contract tests that check
     * it agree on, {@code "varies"} where they do not, {@link #NOT_TESTED} where no test checks it, and the tests that
     * were read. A capability that a checking test gives no value for is left out, so that the reference never shows a
     * guess.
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
            Set<String> names = new TreeSet<>();
            Set<String> unreadable = new HashSet<>();
            for (Test test : classTests) {
                names.addAll(test.capabilities().keySet());
                names.addAll(test.unknown());
                for (String name : test.tested()) {
                    if (test.unknown().contains(name)) {
                        unreadable.add(name);
                    } else {
                        values.merge(name, test.capabilities().get(name), (a, b) -> a.equals(b) ? a : "varies");
                    }
                }
            }
            unreadable.forEach(values::remove);
            names.stream()
                    .filter(name -> !unreadable.contains(name) && !LEFT_OUT_WHEN_NOT_TESTED.contains(name))
                    .forEach(name -> values.putIfAbsent(name, NOT_TESTED));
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
