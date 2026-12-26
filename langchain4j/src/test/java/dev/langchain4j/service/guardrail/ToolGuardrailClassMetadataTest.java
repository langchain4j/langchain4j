package dev.langchain4j.service.guardrail;

import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.guardrail.ToolInputGuardrail;
import dev.langchain4j.guardrail.ToolInputGuardrailExecutor;
import dev.langchain4j.guardrail.ToolInputGuardrailRequest;
import dev.langchain4j.guardrail.ToolInputGuardrailResult;
import dev.langchain4j.guardrail.ToolOutputGuardrail;
import dev.langchain4j.guardrail.ToolOutputGuardrailExecutor;
import dev.langchain4j.guardrail.ToolOutputGuardrailRequest;
import dev.langchain4j.guardrail.ToolOutputGuardrailResult;
import dev.langchain4j.service.tool.AiServiceTool;
import dev.langchain4j.service.tool.DefaultToolExecutor;
import dev.langchain4j.service.tool.ToolService;
import dev.langchain4j.spi.classloading.ClassMetadataProviderFactory;
import java.lang.annotation.Annotation;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BiPredicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * Where the default tool guardrail service finds the tool guardrail annotations: the annotations of the classes of the
 * tools come from {@link ClassMetadataProviderFactory#getDeclaredAnnotation(Class, Class)} only, and the annotations of
 * the tool methods come from {@link ClassMetadataProviderFactory#resolveMethodKey(Class, Method)} and
 * {@link ClassMetadataProviderFactory#getAnnotation(Object, Class)} (falling back to the {@link Method} itself when the
 * factory returns no key for it).
 */
class ToolGuardrailClassMetadataTest {

    interface Assistant {}

    public static class ClassGuardrail implements ToolInputGuardrail {

        @Override
        public ToolInputGuardrailResult validate(ToolInputGuardrailRequest request) {
            return success();
        }
    }

    public static class MethodGuardrail implements ToolInputGuardrail {

        @Override
        public ToolInputGuardrailResult validate(ToolInputGuardrailRequest request) {
            return success();
        }
    }

    /** Only here to provide an instance of the annotation that a factory can return. */
    @ToolInputGuardrails(ClassGuardrail.class)
    static class AnnotationHolder {}

    static class NotAnnotatedTools {

        @Tool
        String search(String query) {
            return "found";
        }
    }

    @ToolInputGuardrails(ClassGuardrail.class)
    static class AnnotatedTools {

        @Tool
        String search(String query) {
            return "found";
        }
    }

    static class MethodAnnotatedTools {

        @Tool
        @ToolInputGuardrails(MethodGuardrail.class)
        String search(String query) {
            return "found";
        }
    }

    /**
     * A factory that answers the class annotations from a fixed map, whatever the classes carry, and whose method keys
     * are not {@link Method}s, like a framework that reads annotations from a build-time index.
     */
    private static final class IndexedFactory implements ClassMetadataProviderFactory<String> {

        private final Map<Class<?>, Annotation> classAnnotations;

        private IndexedFactory(Map<Class<?>, Annotation> classAnnotations) {
            this.classAnnotations = classAnnotations;
        }

        @Override
        public <T extends Annotation> Optional<T> getAnnotation(String method, Class<T> annotationClass) {
            return Optional.empty();
        }

        @Override
        public <T extends Annotation> Optional<T> getAnnotation(Class<?> clazz, Class<T> annotationClass) {
            return Optional.ofNullable(this.classAnnotations.get(clazz))
                    .filter(annotationClass::isInstance)
                    .map(annotationClass::cast);
        }

        @Override
        public Iterable<String> getNonStaticMethodsOnClass(Class<?> clazz) {
            return Stream.of(clazz.getMethods()).map(Method::getName).toList();
        }
    }

    @SuppressWarnings("unchecked")
    private static ToolGuardrailService serviceWith(IndexedFactory factory) {
        var resolver =
                new ToolGuardrailChainResolver(List.of(), List.of(), null, null, (ClassMetadataProviderFactory<Object>)
                        (ClassMetadataProviderFactory<?>) factory);
        return new DefaultToolGuardrailService(resolver);
    }

    private static List<Class<?>> inputChain(ToolGuardrailService.ToolKey key) {
        return ((DefaultToolKey) key)
                .inputExecutor().map(ToolInputGuardrailExecutor::guardrails).orElseGet(List::of).stream()
                        .<Class<?>>map(Object::getClass)
                        .toList();
    }

    @Test
    void the_answer_of_the_factory_for_the_class_of_a_tool_is_used() {
        var annotation = AnnotationHolder.class.getAnnotation(ToolInputGuardrails.class);
        var service = serviceWith(new IndexedFactory(Map.of(NotAnnotatedTools.class, annotation)));
        var tool = ToolService.findTools(new NotAnnotatedTools()).get(0);

        var key = service.bind(tool);

        assertThat(inputChain(key)).containsExactly(ClassGuardrail.class);
    }

    @Test
    void a_class_the_factory_has_no_annotation_for_has_no_class_level_guardrails_even_if_it_carries_one() {
        var service = serviceWith(new IndexedFactory(Map.of()));
        var tool = ToolService.findTools(new AnnotatedTools()).get(0);

        var key = service.bind(tool);

        assertThat(inputChain(key)).isEmpty();
        assertThat(service.hasInputGuardrails(key)).isFalse();
    }

    @Test
    void the_annotation_of_a_tool_method_is_read_from_the_method_whatever_the_keys_of_the_factory() {
        var service = serviceWith(new IndexedFactory(Map.of()));
        var tool = ToolService.findTools(new MethodAnnotatedTools()).get(0);

        var key = service.bind(tool);

        assertThat(inputChain(key)).containsExactly(MethodGuardrail.class);
    }

    @Test
    void a_tool_bound_again_gets_the_guardrails_created_for_its_annotations_the_first_time() {
        var service = ToolGuardrailService.builder(Assistant.class).build();
        var tool = ToolService.findTools(new AnnotatedTools()).get(0);

        var first = (DefaultToolKey) service.bind(tool);
        var second = (DefaultToolKey) service.bind(tool);

        assertThat(second.inputExecutor().orElseThrow().guardrails())
                .singleElement()
                .isSameAs(first.inputExecutor().orElseThrow().guardrails().get(0));
    }

    // ---------- a factory whose getAnnotation(Class, ..) searches the supertypes ----------

    public static class InterfaceGuardrail implements ToolInputGuardrail {

        @Override
        public ToolInputGuardrailResult validate(ToolInputGuardrailRequest request) {
            return success();
        }
    }

    @ToolInputGuardrails(ClassGuardrail.class)
    static class AnnotatedParent {}

    @ToolInputGuardrails(InterfaceGuardrail.class)
    interface AnnotatedInterface {}

    static class ChildTools extends AnnotatedParent implements AnnotatedInterface {

        @Tool
        String search(String query) {
            return "found";
        }
    }

    /**
     * Like Spring's {@code AnnotationUtils.findAnnotation}: {@code getAnnotation(Class, ..)} also searches the
     * interfaces of a class, before its superclass.
     */
    private static class SearchingFactory implements ClassMetadataProviderFactory<Method> {

        @Override
        public <T extends Annotation> Optional<T> getAnnotation(Method method, Class<T> annotationClass) {
            return Optional.ofNullable(method.getAnnotation(annotationClass));
        }

        @Override
        public <T extends Annotation> Optional<T> getAnnotation(Class<?> clazz, Class<T> annotationClass) {
            return Stream.concat(
                            Stream.of(clazz),
                            Stream.concat(Stream.of(clazz.getInterfaces()), Stream.ofNullable(clazz.getSuperclass())))
                    .flatMap(type -> Optional.ofNullable(type.getDeclaredAnnotation(annotationClass)).stream())
                    .findFirst();
        }

        @Override
        public Iterable<Method> getNonStaticMethodsOnClass(Class<?> clazz) {
            return List.of(clazz.getMethods());
        }
    }

    /** {@link SearchingFactory}, with the declared-only lookup that the hierarchy walk of the tool guardrails needs. */
    private static final class SearchingFactoryWithDeclaredLookup extends SearchingFactory {

        @Override
        public <T extends Annotation> Optional<T> getDeclaredAnnotation(Class<?> clazz, Class<T> annotationClass) {
            return Optional.ofNullable(clazz.getDeclaredAnnotation(annotationClass));
        }
    }

    @SuppressWarnings("unchecked")
    private static ToolGuardrailService serviceWith(ClassMetadataProviderFactory<?> factory) {
        var resolver = new ToolGuardrailChainResolver(
                List.of(), List.of(), null, null, (ClassMetadataProviderFactory<Object>) factory);
        return new DefaultToolGuardrailService(resolver);
    }

    @Test
    void a_factory_with_the_declared_lookup_keeps_the_superclass_before_the_interfaces() {
        var service = serviceWith(new SearchingFactoryWithDeclaredLookup());
        var tool = ToolService.findTools(new ChildTools()).get(0);

        assertThat(inputChain(service.bind(tool))).containsExactly(ClassGuardrail.class);
    }

    /** A {@link SearchingFactory} with the declared-only lookup, recording the classes and methods it is asked about. */
    private static final class RecordingFactory extends SearchingFactory {

        final List<Class<?>> askedClasses = new CopyOnWriteArrayList<>();
        final List<Class<?>> askedMethodClasses = new CopyOnWriteArrayList<>();

        @Override
        public <T extends Annotation> Optional<T> getDeclaredAnnotation(Class<?> clazz, Class<T> annotationClass) {
            askedClasses.add(clazz);
            return Optional.ofNullable(clazz.getDeclaredAnnotation(annotationClass));
        }

        @Override
        public Optional<Method> resolveMethodKey(Class<?> clazz, Method method) {
            askedMethodClasses.add(clazz);
            return Optional.of(method);
        }
    }

    @Test
    void the_hierarchy_walk_never_asks_about_object() throws Exception {
        var factory = new RecordingFactory();
        var service = serviceWith(factory);
        var tool = ToolService.findTools(new ChildTools()).get(0);

        assertThat(inputChain(service.bind(tool))).containsExactly(ClassGuardrail.class);
        assertThat(factory.askedClasses)
                .contains(ChildTools.class, AnnotatedParent.class, AnnotatedInterface.class)
                .doesNotContain(Object.class);
        assertThat(factory.askedMethodClasses).containsOnly(ChildTools.class).doesNotContain(Object.class);

        var objectMethod = Object.class.getMethod("toString");
        var objectTool = AiServiceTool.builder()
                .toolSpecification(ToolSpecification.builder().name("toString").build())
                .toolExecutor(new DefaultToolExecutor(new Object(), objectMethod, objectMethod))
                .build();
        service.bind(objectTool);

        assertThat(factory.askedClasses).doesNotContain(Object.class);
        assertThat(factory.askedMethodClasses).doesNotContain(Object.class);
    }

    @Test
    void the_default_declared_lookup_delegates_to_the_class_lookup_of_the_factory() {
        // so a factory whose class lookup searches the supertypes changes the order until it overrides the method
        var service = serviceWith(new SearchingFactory());
        var tool = ToolService.findTools(new ChildTools()).get(0);

        assertThat(inputChain(service.bind(tool))).containsExactly(InterfaceGuardrail.class);
    }

    // ---------- method-level annotations through resolveMethodKey + getAnnotation ----------

    public static class ParentMethodGuardrail implements ToolInputGuardrail {

        @Override
        public ToolInputGuardrailResult validate(ToolInputGuardrailRequest request) {
            return success();
        }
    }

    public static class ChildMethodGuardrail implements ToolInputGuardrail {

        @Override
        public ToolInputGuardrailResult validate(ToolInputGuardrailRequest request) {
            return success();
        }
    }

    public static class ClassOutputGuardrail implements ToolOutputGuardrail {

        @Override
        public ToolOutputGuardrailResult validate(ToolOutputGuardrailRequest request) {
            return success();
        }
    }

    public static class MethodOutputGuardrail implements ToolOutputGuardrail {

        @Override
        public ToolOutputGuardrailResult validate(ToolOutputGuardrailRequest request) {
            return success();
        }
    }

    @ToolInputGuardrails(ClassGuardrail.class)
    @ToolOutputGuardrails(ClassOutputGuardrail.class)
    static class ClassOutputAnnotationHolder {}

    @ToolInputGuardrails(MethodGuardrail.class)
    @ToolOutputGuardrails(MethodOutputGuardrail.class)
    static class MethodAnnotationHolder {}

    @ToolInputGuardrails(InterfaceGuardrail.class)
    static class InterfaceMethodAnnotationHolder {}

    @ToolInputGuardrails(ParentMethodGuardrail.class)
    static class ParentMethodAnnotationHolder {}

    @ToolInputGuardrails(ChildMethodGuardrail.class)
    static class ChildMethodAnnotationHolder {}

    @ToolInputGuardrails({})
    static class EmptyInputAnnotationHolder {}

    static class FullyMethodAnnotatedTools {

        @Tool
        @ToolInputGuardrails(MethodGuardrail.class)
        @ToolOutputGuardrails(MethodOutputGuardrail.class)
        String search(String query) {
            return "found";
        }
    }

    public interface UnannotatedSearchApi {

        @Tool
        String search(String query);
    }

    public static class UnannotatedParentSearch implements UnannotatedSearchApi {

        @Override
        public String search(String query) {
            return "parent";
        }
    }

    public static class UnannotatedChildSearch extends UnannotatedParentSearch {

        @Override
        public String search(String query) {
            return "child";
        }
    }

    public static class PhysicallyAnnotatedChildSearch extends UnannotatedParentSearch {

        @Override
        @ToolInputGuardrails(ChildMethodGuardrail.class)
        public String search(String query) {
            return "child";
        }
    }

    public interface UnannotatedFinder<T> {

        @Tool
        String find(T query);
    }

    public static class UnannotatedStringFinder implements UnannotatedFinder<String> {

        @Override
        public String find(String query) {
            return "found";
        }
    }

    public static class ParentWithOverload {

        public String search(Object query) {
            return "overload";
        }
    }

    public static class ChildWithOverloadedTool extends ParentWithOverload {

        @Tool
        public String search(String query) {
            return "found";
        }
    }

    public static class MixedVisibilityTools {

        @Tool
        public String publicSearch(String query) {
            return "public";
        }

        @Tool
        @ToolInputGuardrails(MethodGuardrail.class)
        String packagePrivateSearch(String query) {
            return "internal";
        }
    }

    private record ResolvedMethod(Class<?> clazz, Method method) {}

    /**
     * A non-{@link Method}-keyed factory that overrides {@link #resolveMethodKey(Class, Method)} and answers both class
     * and method annotations from fixed maps, recording every method it is asked to resolve and rejecting any unknown
     * key passed to {@link #getAnnotation(String, Class)}.
     */
    private static final class MethodIndexedFactory implements ClassMetadataProviderFactory<String> {

        private final Map<Class<?>, List<Annotation>> classAnnotations;
        private final Map<String, List<Annotation>> methodAnnotations;
        private final BiPredicate<Class<?>, Method> resolvesKey;
        private final Set<String> resolvedKeys = ConcurrentHashMapKeySet.create();
        final List<ResolvedMethod> askedMethods = new CopyOnWriteArrayList<>();

        private MethodIndexedFactory(
                Map<Class<?>, List<Annotation>> classAnnotations, Map<String, List<Annotation>> methodAnnotations) {
            this(classAnnotations, methodAnnotations, (clazz, method) -> true);
        }

        private MethodIndexedFactory(
                Map<Class<?>, List<Annotation>> classAnnotations,
                Map<String, List<Annotation>> methodAnnotations,
                BiPredicate<Class<?>, Method> resolvesKey) {
            this.classAnnotations = classAnnotations;
            this.methodAnnotations = methodAnnotations;
            this.resolvesKey = resolvesKey;
        }

        static String keyOf(Class<?> clazz, Method method) {
            var params =
                    Stream.of(method.getParameterTypes()).map(Class::getName).collect(Collectors.joining(","));
            return "%s#%s(%s)".formatted(clazz.getName(), method.getName(), params);
        }

        @Override
        public Optional<String> resolveMethodKey(Class<?> clazz, Method method) {
            askedMethods.add(new ResolvedMethod(clazz, method));
            if (!resolvesKey.test(clazz, method)) {
                return Optional.empty();
            }
            var key = keyOf(clazz, method);
            resolvedKeys.add(key);
            return Optional.of(key);
        }

        @Override
        public <T extends Annotation> Optional<T> getAnnotation(String methodKey, Class<T> annotationClass) {
            if (!resolvedKeys.contains(methodKey)) {
                throw new AssertionError("getAnnotation called with unresolved key: " + methodKey);
            }
            return findAnnotation(this.methodAnnotations.get(methodKey), annotationClass);
        }

        @Override
        public <T extends Annotation> Optional<T> getAnnotation(Class<?> clazz, Class<T> annotationClass) {
            return findAnnotation(this.classAnnotations.get(clazz), annotationClass);
        }

        @Override
        public Iterable<String> getNonStaticMethodsOnClass(Class<?> clazz) {
            return Stream.of(clazz.getMethods())
                    .filter(method -> !Modifier.isStatic(method.getModifiers()))
                    .map(method -> keyOf(clazz, method))
                    .toList();
        }

        private static <T extends Annotation> Optional<T> findAnnotation(
                List<Annotation> annotations, Class<T> annotationClass) {
            return Optional.ofNullable(annotations).orElseGet(List::of).stream()
                    .filter(annotationClass::isInstance)
                    .map(annotationClass::cast)
                    .findFirst();
        }
    }

    private static final class ConcurrentHashMapKeySet {

        private ConcurrentHashMapKeySet() {}

        static <T> Set<T> create() {
            return java.util.concurrent.ConcurrentHashMap.newKeySet();
        }
    }

    private static List<Class<?>> outputChain(ToolGuardrailService.ToolKey key) {
        return ((DefaultToolKey) key)
                .outputExecutor().map(ToolOutputGuardrailExecutor::guardrails).orElseGet(List::of).stream()
                        .<Class<?>>map(Object::getClass)
                        .toList();
    }

    private static AiServiceTool mapTool(Object target, Method method) {
        return AiServiceTool.builder()
                .toolSpecification(
                        ToolSpecification.builder().name(method.getName()).build())
                .toolExecutor(new DefaultToolExecutor(target, method, method))
                .build();
    }

    @Test
    void the_answer_of_the_factory_for_the_method_of_a_tool_is_used_for_input_and_output() throws Exception {
        var search = NotAnnotatedTools.class.getDeclaredMethod("search", String.class);
        var factory = new MethodIndexedFactory(
                Map.of(
                        NotAnnotatedTools.class,
                        List.of(
                                ClassOutputAnnotationHolder.class.getAnnotation(ToolInputGuardrails.class),
                                ClassOutputAnnotationHolder.class.getAnnotation(ToolOutputGuardrails.class))),
                Map.of(
                        MethodIndexedFactory.keyOf(NotAnnotatedTools.class, search),
                        List.of(
                                MethodAnnotationHolder.class.getAnnotation(ToolInputGuardrails.class),
                                MethodAnnotationHolder.class.getAnnotation(ToolOutputGuardrails.class))));
        var service = serviceWith(factory);
        var tool = ToolService.findTools(new NotAnnotatedTools()).get(0);

        var key = service.bind(tool);

        assertThat(inputChain(key)).containsExactly(ClassGuardrail.class, MethodGuardrail.class);
        assertThat(outputChain(key)).containsExactly(MethodOutputGuardrail.class, ClassOutputGuardrail.class);
    }

    @Test
    void
            a_method_the_factory_resolves_a_key_for_without_an_annotation_has_no_method_guardrails_even_if_it_carries_one() {
        var service = serviceWith(new MethodIndexedFactory(Map.of(), Map.of()));
        var tool = ToolService.findTools(new FullyMethodAnnotatedTools()).get(0);

        var key = service.bind(tool);

        assertThat(inputChain(key)).isEmpty();
        assertThat(outputChain(key)).isEmpty();
        assertThat(service.hasInputGuardrails(key)).isFalse();
        assertThat(service.hasOutputGuardrails(key)).isFalse();
    }

    @Test
    void the_nearest_method_annotation_from_the_factory_in_the_override_chain_wins() throws Exception {
        var apiSearch = UnannotatedSearchApi.class.getMethod("search", String.class);
        var parentSearch = UnannotatedParentSearch.class.getMethod("search", String.class);
        var childSearch = UnannotatedChildSearch.class.getMethod("search", String.class);
        var interfaceAnnotation = InterfaceMethodAnnotationHolder.class.getAnnotation(ToolInputGuardrails.class);
        var parentAnnotation = ParentMethodAnnotationHolder.class.getAnnotation(ToolInputGuardrails.class);
        var childAnnotation = ChildMethodAnnotationHolder.class.getAnnotation(ToolInputGuardrails.class);
        var emptyAnnotation = EmptyInputAnnotationHolder.class.getAnnotation(ToolInputGuardrails.class);

        // interface only
        var interfaceFactory = new MethodIndexedFactory(
                Map.of(),
                Map.of(
                        MethodIndexedFactory.keyOf(UnannotatedSearchApi.class, apiSearch),
                        List.of(interfaceAnnotation)));
        var interfaceService = serviceWith(interfaceFactory);
        var interfaceTool = mapTool(new UnannotatedChildSearch(), apiSearch);
        var interfaceKey = interfaceService.bind(interfaceTool);
        assertThat(inputChain(interfaceKey)).containsExactly(InterfaceGuardrail.class);
        assertThat(interfaceFactory.askedMethods.stream().distinct().toList())
                .containsExactly(
                        new ResolvedMethod(UnannotatedChildSearch.class, childSearch),
                        new ResolvedMethod(UnannotatedParentSearch.class, parentSearch),
                        new ResolvedMethod(UnannotatedSearchApi.class, apiSearch));
        var callsAfterFirstBind = interfaceFactory.askedMethods.size();
        interfaceService.bind(interfaceTool);
        assertThat(interfaceFactory.askedMethods).hasSize(callsAfterFirstBind);

        // superclass nearer than interface
        var parentFactory = new MethodIndexedFactory(
                Map.of(),
                Map.of(
                        MethodIndexedFactory.keyOf(UnannotatedSearchApi.class, apiSearch),
                        List.of(interfaceAnnotation),
                        MethodIndexedFactory.keyOf(UnannotatedParentSearch.class, parentSearch),
                        List.of(parentAnnotation)));
        assertThat(inputChain(serviceWith(parentFactory).bind(mapTool(new UnannotatedChildSearch(), apiSearch))))
                .containsExactly(ParentMethodGuardrail.class);

        // subclass nearer than superclass and interface
        var childFactory = new MethodIndexedFactory(
                Map.of(),
                Map.of(
                        MethodIndexedFactory.keyOf(UnannotatedSearchApi.class, apiSearch),
                        List.of(interfaceAnnotation),
                        MethodIndexedFactory.keyOf(UnannotatedParentSearch.class, parentSearch),
                        List.of(parentAnnotation),
                        MethodIndexedFactory.keyOf(UnannotatedChildSearch.class, childSearch),
                        List.of(childAnnotation)));
        assertThat(inputChain(serviceWith(childFactory).bind(mapTool(new UnannotatedChildSearch(), apiSearch))))
                .containsExactly(ChildMethodGuardrail.class);

        // empty annotation on subclass removes inherited method guardrails
        var clearingFactory = new MethodIndexedFactory(
                Map.of(),
                Map.of(
                        MethodIndexedFactory.keyOf(UnannotatedParentSearch.class, parentSearch),
                        List.of(parentAnnotation),
                        MethodIndexedFactory.keyOf(UnannotatedChildSearch.class, childSearch),
                        List.of(emptyAnnotation)));
        assertThat(inputChain(serviceWith(clearingFactory).bind(mapTool(new UnannotatedChildSearch(), apiSearch))))
                .isEmpty();
    }

    @Test
    void a_physical_annotation_on_an_override_is_ignored_when_the_factory_resolves_its_key_without_an_annotation()
            throws Exception {
        var apiSearch = UnannotatedSearchApi.class.getMethod("search", String.class);
        var parentSearch = UnannotatedParentSearch.class.getMethod("search", String.class);
        var parentAnnotation = ParentMethodAnnotationHolder.class.getAnnotation(ToolInputGuardrails.class);
        var factory = new MethodIndexedFactory(
                Map.of(),
                Map.of(
                        MethodIndexedFactory.keyOf(UnannotatedParentSearch.class, parentSearch),
                        List.of(parentAnnotation)));

        var key = serviceWith(factory).bind(mapTool(new PhysicallyAnnotatedChildSearch(), apiSearch));

        assertThat(inputChain(key)).containsExactly(ParentMethodGuardrail.class);
    }

    @Test
    void the_method_annotation_from_the_factory_applies_across_a_generic_bridge_override() throws Exception {
        var genericFind = UnannotatedFinder.class.getMethod("find", Object.class);
        var implFind = UnannotatedStringFinder.class.getMethod("find", String.class);
        var methodAnnotation = MethodAnnotationHolder.class.getAnnotation(ToolInputGuardrails.class);

        var onImplementation = new MethodIndexedFactory(
                Map.of(),
                Map.of(MethodIndexedFactory.keyOf(UnannotatedStringFinder.class, implFind), List.of(methodAnnotation)));
        assertThat(inputChain(serviceWith(onImplementation).bind(mapTool(new UnannotatedStringFinder(), genericFind))))
                .containsExactly(MethodGuardrail.class);
        assertThat(onImplementation.askedMethods)
                .noneMatch(resolved -> resolved.method().isBridge());
        assertThat(onImplementation.askedMethods.stream().distinct().toList())
                .containsExactly(
                        new ResolvedMethod(UnannotatedStringFinder.class, implFind),
                        new ResolvedMethod(UnannotatedFinder.class, genericFind));

        var onGenericInterface = new MethodIndexedFactory(
                Map.of(),
                Map.of(MethodIndexedFactory.keyOf(UnannotatedFinder.class, genericFind), List.of(methodAnnotation)));
        assertThat(inputChain(serviceWith(onGenericInterface).bind(mapTool(new UnannotatedStringFinder(), implFind))))
                .containsExactly(MethodGuardrail.class);
    }

    @Test
    void a_method_the_factory_returns_no_key_for_falls_back_to_reading_the_annotation_from_the_method()
            throws Exception {
        var publicSearch = MixedVisibilityTools.class.getMethod("publicSearch", String.class);
        var parentAnnotation = ParentMethodAnnotationHolder.class.getAnnotation(ToolInputGuardrails.class);
        // Only public methods have keys in this factory; package-private @Tool methods return Optional.empty().
        var factory = new MethodIndexedFactory(
                Map.of(),
                Map.of(MethodIndexedFactory.keyOf(MixedVisibilityTools.class, publicSearch), List.of(parentAnnotation)),
                (clazz, method) -> Modifier.isPublic(method.getModifiers()));
        var service = serviceWith(factory);
        var toolsByName = ToolService.findTools(new MixedVisibilityTools()).stream()
                .collect(Collectors.toMap(tool -> tool.toolSpecification().name(), tool -> tool));

        assertThat(inputChain(service.bind(toolsByName.get("publicSearch"))))
                .containsExactly(ParentMethodGuardrail.class);
        assertThat(inputChain(service.bind(toolsByName.get("packagePrivateSearch"))))
                .containsExactly(MethodGuardrail.class);
    }

    @Test
    void an_overload_with_the_same_name_is_not_queried_or_part_of_the_override_chain() throws Exception {
        var overload = ParentWithOverload.class.getMethod("search", Object.class);
        var toolMethod = ChildWithOverloadedTool.class.getMethod("search", String.class);
        var methodAnnotation = MethodAnnotationHolder.class.getAnnotation(ToolInputGuardrails.class);
        var factory = new MethodIndexedFactory(
                Map.of(),
                Map.of(MethodIndexedFactory.keyOf(ParentWithOverload.class, overload), List.of(methodAnnotation)));
        var service = serviceWith(factory);
        var tool = ToolService.findTools(new ChildWithOverloadedTool()).get(0);

        var key = service.bind(tool);

        assertThat(inputChain(key)).isEmpty();
        assertThat(factory.askedMethods.stream().distinct().toList())
                .containsExactly(new ResolvedMethod(ChildWithOverloadedTool.class, toolMethod))
                .doesNotContain(new ResolvedMethod(ParentWithOverload.class, overload));
    }

    public interface AnnotatedMethodInterface {

        @Tool
        @ToolInputGuardrails(InterfaceGuardrail.class)
        String search(String query);
    }

    public static class AnnotatedMethodParent {

        @ToolInputGuardrails(ParentMethodGuardrail.class)
        public String search(String query) {
            return "parent";
        }
    }

    public static class ChildInheritingBothMethodAnnotations extends AnnotatedMethodParent
            implements AnnotatedMethodInterface {

        @Override
        public String search(String query) {
            return "child";
        }
    }

    @Test
    void a_method_keyed_factory_resolving_method_keys_keeps_the_superclass_method_before_the_interface_method() {
        var factory = new RecordingFactory();
        var service = serviceWith(factory);
        var tool = ToolService.findTools(new ChildInheritingBothMethodAnnotations())
                .get(0);

        assertThat(inputChain(service.bind(tool))).containsExactly(ParentMethodGuardrail.class);
        assertThat(factory.askedMethodClasses.stream().distinct().toList())
                .containsExactly(
                        ChildInheritingBothMethodAnnotations.class,
                        AnnotatedMethodParent.class,
                        AnnotatedMethodInterface.class);
    }
}
