package dev.langchain4j.service.guardrail;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSource;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.guardrail.GuardrailRequestParams;
import dev.langchain4j.guardrail.InputGuardrail;
import dev.langchain4j.guardrail.InputGuardrailResult;
import dev.langchain4j.guardrail.ToolInputGuardrail;
import dev.langchain4j.guardrail.ToolInputGuardrailExecutor;
import dev.langchain4j.guardrail.ToolInputGuardrailRequest;
import dev.langchain4j.guardrail.ToolInputGuardrailResult;
import dev.langchain4j.guardrail.ToolOutputGuardrail;
import dev.langchain4j.guardrail.ToolOutputGuardrailExecutor;
import dev.langchain4j.guardrail.ToolOutputGuardrailRequest;
import dev.langchain4j.guardrail.ToolOutputGuardrailResult;
import dev.langchain4j.guardrail.config.ToolInputGuardrailsConfig;
import dev.langchain4j.guardrail.config.ToolOutputGuardrailsConfig;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.service.guardrail.lookalike.ParentWithAPackagePrivateLookalike;
import dev.langchain4j.service.tool.AiServiceTool;
import dev.langchain4j.service.tool.DefaultToolExecutor;
import dev.langchain4j.service.tool.ToolExecutor;
import dev.langchain4j.service.tool.ToolProvider;
import dev.langchain4j.service.tool.ToolProviderRequest;
import dev.langchain4j.service.tool.ToolProviderResult;
import dev.langchain4j.service.tool.ToolService;
import dev.langchain4j.service.tool.ToolServiceContext;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;
import org.assertj.core.api.InstanceOfAssertFactories;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;

/**
 * The tests share static state (the recording builders, the guardrails that record what they saw).
 */
@Execution(ExecutionMode.SAME_THREAD)
class ToolGuardrailResolutionTest {

    private static final InvocationContext CONTEXT = InvocationContext.builder().build();
    private static final UserMessage USER_MESSAGE = UserMessage.from("hi");
    private static final AtomicReference<String> SEEN_BY_CLASS_LEVEL = new AtomicReference<>();

    @BeforeEach
    void resetSeenText() {
        SEEN_BY_CLASS_LEVEL.set(null);
    }

    // --- guardrails -----------------------------------------------------------------------------

    public static class InClass implements ToolInputGuardrail {
        @Override
        public ToolInputGuardrailResult validate(ToolInputGuardrailRequest request) {
            return success();
        }
    }

    public static class InMethod implements ToolInputGuardrail {
        @Override
        public ToolInputGuardrailResult validate(ToolInputGuardrailRequest request) {
            return success();
        }
    }

    public static class InGlobal implements ToolInputGuardrail {
        @Override
        public ToolInputGuardrailResult validate(ToolInputGuardrailRequest request) {
            return success();
        }
    }

    public static class OutClass implements ToolOutputGuardrail {
        @Override
        public ToolOutputGuardrailResult validate(ToolOutputGuardrailRequest request) {
            SEEN_BY_CLASS_LEVEL.set(request.text());
            return success();
        }
    }

    public static class OutMethod implements ToolOutputGuardrail {
        @Override
        public ToolOutputGuardrailResult validate(ToolOutputGuardrailRequest request) {
            return success();
        }
    }

    public static class OutGlobal implements ToolOutputGuardrail {
        @Override
        public ToolOutputGuardrailResult validate(ToolOutputGuardrailRequest request) {
            return successWith(request.text() + "[global]");
        }
    }

    public static class OutOfTool implements ToolOutputGuardrail {
        @Override
        public ToolOutputGuardrailResult validate(ToolOutputGuardrailRequest request) {
            return success();
        }
    }

    public static class OutRejecting implements ToolOutputGuardrail {
        @Override
        public ToolOutputGuardrailResult validate(ToolOutputGuardrailRequest request) {
            return failure("rejected");
        }

        @Override
        public CompletableFuture<ToolOutputGuardrailResult> validateAsync(ToolOutputGuardrailRequest request) {
            return CompletableFuture.completedFuture(validate(request));
        }
    }

    public static class AiServiceInputGuardrail implements InputGuardrail {
        @Override
        public InputGuardrailResult validate(UserMessage userMessage) {
            return success();
        }
    }

    // --- tools ----------------------------------------------------------------------------------

    static class Plain {
        @Tool
        String plain() {
            return "plain";
        }
    }

    @ToolInputGuardrails(InClass.class)
    @ToolOutputGuardrails(OutClass.class)
    static class ClassOnly {
        @Tool
        String classOnly() {
            return "classOnly";
        }
    }

    static class MethodOnly {
        @Tool
        @ToolInputGuardrails(InMethod.class)
        @ToolOutputGuardrails(OutMethod.class)
        String methodOnly() {
            return "methodOnly";
        }
    }

    @ToolOutputGuardrails(OutClass.class)
    static class WebTools {
        @Tool
        @ToolOutputGuardrails(OutMethod.class)
        String fetch() {
            return "fetch";
        }

        @Tool
        String other() {
            return "other";
        }
    }

    @ToolOutputGuardrails({OutClass.class, OutClass.class})
    static class Twice {
        @Tool
        @ToolOutputGuardrails(OutClass.class)
        String twice() {
            return "twice";
        }
    }

    public static class PublicTools {
        @Tool
        @ToolOutputGuardrails(OutMethod.class)
        public String publicTool() {
            return "publicTool";
        }

        @Tool
        @ToolOutputGuardrails(OutMethod.class)
        private String privateTool() {
            return "privateTool";
        }
    }

    @InputGuardrails(AiServiceInputGuardrail.class)
    @ToolInputGuardrails(InClass.class)
    static class AiServiceUsedAsTool {
        @Tool
        String proxy() {
            return "proxy";
        }
    }

    @ToolOutputGuardrails(OutClass.class)
    interface AnnotatedInterface {}

    static class InheritsClassAnnotation implements AnnotatedInterface {
        @Tool
        String inherited() {
            return "inherited";
        }
    }

    @ToolOutputGuardrails(OutOfTool.class)
    static class ParentWithAnnotation {}

    static class ChildOfAnnotatedParent extends ParentWithAnnotation {
        @Tool
        String child() {
            return "child";
        }
    }

    @ToolOutputGuardrails(OutClass.class)
    static class AnnotatedChildOfAnnotatedParent extends ParentWithAnnotation implements AnnotatedInterface {
        @Tool
        String annotatedChild() {
            return "annotatedChild";
        }
    }

    // --- the override chain and the runtime class ------------------------------------------------

    public interface SearchApi {
        @Tool
        String search(String query);
    }

    public static class GuardedSearchImplementation implements SearchApi {
        @Override
        @ToolInputGuardrails(InMethod.class)
        public String search(String query) {
            return "found";
        }
    }

    public interface GuardedSearchApi {
        @Tool
        @ToolInputGuardrails(InMethod.class)
        String search(String query);
    }

    public static class PlainSearchImplementation implements GuardedSearchApi {
        @Override
        public String search(String query) {
            return "found";
        }
    }

    public static class ParentTool {
        @Tool
        @ToolOutputGuardrails(OutMethod.class)
        public String lookup() {
            return "parent";
        }
    }

    public static class ChildReplacesTheMethodGuardrails extends ParentTool {
        @Override
        @ToolOutputGuardrails(OutOfTool.class)
        public String lookup() {
            return "child";
        }
    }

    public static class ChildInheritsTheMethodGuardrails extends ParentTool {
        @Override
        public String lookup() {
            return "child";
        }
    }

    @ToolInputGuardrails(InClass.class)
    public static class ParentWithClassGuardrails {
        @Tool
        public String lookup() {
            return "parent";
        }
    }

    @ToolInputGuardrails({})
    public static class ChildRemovesTheClassGuardrails extends ParentWithClassGuardrails {}

    @ToolOutputGuardrails(OutClass.class)
    public static class AnnotatedSubclassOfPlain extends Plain {}

    public interface LookupApi {
        String lookup();
    }

    @ToolOutputGuardrails(OutClass.class)
    public static class LookupImplementation implements LookupApi {
        @Tool
        @Override
        public String lookup() {
            return "found";
        }
    }

    public interface Finder<T> {
        @Tool
        String find(T query);
    }

    public static class StringFinder implements Finder<String> {
        @Override
        @ToolInputGuardrails(InMethod.class)
        public String find(String query) {
            return "found";
        }
    }

    /** Another interface of a JDK proxy, unrelated to its tool. */
    @ToolOutputGuardrails(OutOfTool.class)
    public interface UnrelatedApi {}

    @ToolOutputGuardrails(OutClass.class)
    public interface GuardedLookupApi {
        @Tool
        String lookup();
    }

    // a diamond: Left and Right both extend Ancestor, and Right, nearer than Ancestor, has its own guardrails

    @ToolInputGuardrails({})
    public interface Ancestor {
        @Tool
        @ToolInputGuardrails({})
        String find();
    }

    public interface Left extends Ancestor {}

    @ToolInputGuardrails(InClass.class)
    public interface Right extends Ancestor {
        @Override
        @ToolInputGuardrails(InMethod.class)
        String find();
    }

    public static class Diamond implements Left, Right {
        @Override
        public String find() {
            return "found";
        }
    }

    public interface GuardedFinder<T> {
        @Tool
        @ToolInputGuardrails(InMethod.class)
        String find(T query);
    }

    public static class PlainStringFinder implements GuardedFinder<String> {
        @Override
        public String find(String query) {
            return "found";
        }
    }

    public static class SearchWithAGuardedOverload {
        @ToolInputGuardrails(InMethod.class)
        public String search(Object query) {
            return "overload";
        }
    }

    public static class SearchToolNextToAnOverload extends SearchWithAGuardedOverload {
        @Tool
        public String search(String query) {
            return "found";
        }
    }

    /** A tool registered through {@code tools(Map)}, as a framework does, running {@code method} on {@code target}. */
    private static Setup mapTool(Object target, Method method) {
        var setup = new Setup();
        setup.toolService()
                .tools(Map.of(
                        ToolSpecification.builder().name("tool").build(),
                        new DefaultToolExecutor(target, method, method)));
        return setup;
    }

    @Test
    void a_guardrail_on_the_implementation_applies_when_tool_is_on_the_interface() throws Exception {
        var setup = mapTool(new GuardedSearchImplementation(), SearchApi.class.getMethod("search", String.class));

        assertThat(setup.inputChain("tool")).containsExactly(InMethod.class);
    }

    @Test
    void a_guardrail_on_the_interface_applies_to_an_implementation_without_one() throws Exception {
        var setup = mapTool(
                new PlainSearchImplementation(), PlainSearchImplementation.class.getMethod("search", String.class));

        assertThat(setup.inputChain("tool")).containsExactly(InMethod.class);
    }

    @Test
    void the_nearest_method_annotation_in_the_override_chain_wins() throws Exception {
        var replacing = mapTool(new ChildReplacesTheMethodGuardrails(), ParentTool.class.getMethod("lookup"));
        var inheriting = mapTool(new ChildInheritsTheMethodGuardrails(), ParentTool.class.getMethod("lookup"));

        assertThat(replacing.outputChain("tool")).containsExactly(OutOfTool.class);
        assertThat(inheriting.outputChain("tool")).containsExactly(OutMethod.class);
    }

    @Test
    void an_empty_class_annotation_on_a_subclass_removes_the_guardrails_of_its_parent() throws Exception {
        var setup =
                mapTool(new ChildRemovesTheClassGuardrails(), ParentWithClassGuardrails.class.getMethod("lookup"));

        assertThat(setup.inputChain("tool")).isEmpty();
    }

    @Test
    void a_map_tool_gets_the_class_annotations_of_the_runtime_class_of_its_target() throws Exception {
        var setup = mapTool(new AnnotatedSubclassOfPlain(), Plain.class.getDeclaredMethod("plain"));

        assertThat(setup.outputChain("tool")).containsExactly(OutClass.class);
    }

    @Test
    void a_jdk_proxy_target_gets_the_class_annotations_of_the_declaring_class_of_the_method() throws Exception {
        var implementation = new LookupImplementation();
        var proxy = (LookupApi) Proxy.newProxyInstance(
                LookupApi.class.getClassLoader(),
                new Class<?>[] {LookupApi.class},
                (ignored, method, arguments) -> method.invoke(implementation, arguments));
        var setup = new Setup();
        setup.toolService()
                .tools(Map.of(
                        ToolSpecification.builder().name("tool").build(),
                        new DefaultToolExecutor(
                                proxy,
                                LookupImplementation.class.getMethod("lookup"),
                                LookupApi.class.getMethod("lookup"))));

        assertThat(setup.outputChain("tool")).containsExactly(OutClass.class);
    }

    @Test
    void a_guardrail_on_a_generic_interface_method_applies_to_its_implementation() throws Exception {
        var setup = mapTool(new PlainStringFinder(), PlainStringFinder.class.getMethod("find", String.class));

        assertThat(setup.inputChain("tool")).containsExactly(InMethod.class);
    }

    @Test
    void an_overload_in_a_superclass_is_not_part_of_the_override_chain() throws Exception {
        var setup = mapTool(
                new SearchToolNextToAnOverload(), SearchToolNextToAnOverload.class.getMethod("search", String.class));

        assertThat(setup.inputChain("tool")).isEmpty();
    }

    @Test
    void a_guardrail_on_the_implementation_of_a_generic_interface_method_applies() throws Exception {
        var setup = mapTool(new StringFinder(), Finder.class.getMethod("find", Object.class));

        assertThat(setup.inputChain("tool")).containsExactly(InMethod.class);
    }

    @Test
    void a_jdk_proxy_target_does_not_get_the_class_annotations_of_another_interface_of_the_proxy() throws Exception {
        var method = GuardedLookupApi.class.getMethod("lookup");
        var proxy = Proxy.newProxyInstance(
                GuardedLookupApi.class.getClassLoader(),
                new Class<?>[] {UnrelatedApi.class, GuardedLookupApi.class},
                (ignored, invoked, arguments) -> "found");

        var setup = mapTool(proxy, method);

        assertThat(setup.outputChain("tool")).containsExactly(OutClass.class);
    }

    // a method with the signature of the tool that cannot override it, nor be overridden by it, is not in its chain

    public interface GuardedLookupTool {
        @Tool
        @ToolInputGuardrails(InMethod.class)
        String lookup();
    }

    public static class ParentWithAPrivateLookalike {
        @ToolInputGuardrails({})
        private String lookup() {
            return "parent";
        }
    }

    public static class LookupNextToAPrivateLookalike extends ParentWithAPrivateLookalike
            implements GuardedLookupTool {
        @Override
        public String lookup() {
            return "found";
        }
    }

    public interface StaticLookalike {
        @ToolInputGuardrails({})
        static String lookup() {
            return "static";
        }
    }

    public static class LookupNextToAStaticLookalike implements StaticLookalike, GuardedLookupTool {
        @Override
        public String lookup() {
            return "found";
        }
    }

    public static class LookupNextToAPackagePrivateLookalike extends ParentWithAPackagePrivateLookalike
            implements GuardedLookupTool {
        @Override
        public String lookup() {
            return "found";
        }
    }

    public static class ParentWithAnOverriddenPackagePrivateMethod {
        @ToolInputGuardrails({})
        String lookup() {
            return "parent";
        }
    }

    public static class LookupOverridingAPackagePrivateMethod extends ParentWithAnOverriddenPackagePrivateMethod
            implements GuardedLookupTool {
        @Override
        public String lookup() {
            return "found";
        }
    }

    @Test
    void a_private_superclass_method_with_the_signature_of_the_tool_does_not_remove_its_guardrails() throws Exception {
        var setup = mapTool(new LookupNextToAPrivateLookalike(), GuardedLookupTool.class.getMethod("lookup"));

        assertThat(setup.inputChain("tool")).containsExactly(InMethod.class);
    }

    @Test
    void a_static_interface_method_with_the_signature_of_the_tool_does_not_remove_its_guardrails() throws Exception {
        var setup = mapTool(new LookupNextToAStaticLookalike(), GuardedLookupTool.class.getMethod("lookup"));

        assertThat(setup.inputChain("tool")).containsExactly(InMethod.class);
    }

    @Test
    void a_package_private_method_of_another_package_does_not_remove_the_guardrails_of_the_tool() throws Exception {
        var setup = mapTool(new LookupNextToAPackagePrivateLookalike(), GuardedLookupTool.class.getMethod("lookup"));

        assertThat(setup.inputChain("tool")).containsExactly(InMethod.class);
    }

    @Test
    void a_package_private_method_of_the_same_package_that_the_tool_overrides_is_in_its_chain() throws Exception {
        var setup = mapTool(new LookupOverridingAPackagePrivateMethod(), GuardedLookupTool.class.getMethod("lookup"));

        // the overridden method is nearer than the interface, and its empty annotation removes the guardrails
        assertThat(setup.inputChain("tool")).isEmpty();
    }

    @Test
    void a_nearer_interface_wins_over_an_interface_both_of_its_siblings_extend() throws Exception {
        var setup = mapTool(new Diamond(), Diamond.class.getMethod("find"));

        // the class level and the method level each take the nearest declaration: Right, not Ancestor through Left
        assertThat(setup.inputChain("tool")).containsExactly(InClass.class, InMethod.class);
    }

    // --- helpers --------------------------------------------------------------------------------

    interface Assistant {}

    /**
     * A {@link ToolService} with tools, and the builder of the tool guardrail service it is given on first use (like
     * {@code AiServices}, which gives it the service when the AI service is built).
     */
    private static final class Setup {
        private final ToolService toolService = new ToolService();
        private final ToolGuardrailService.Builder guardrails = ToolGuardrailService.builder(Assistant.class);
        private boolean built;

        Setup tools(Object... objectsWithTools) {
            this.toolService.tools(List.of(objectsWithTools));
            return this;
        }

        ToolService toolService() {
            return this.toolService;
        }

        ToolGuardrailService.Builder guardrails() {
            return this.guardrails;
        }

        void rebuild() {
            this.built = false;
        }

        ToolServiceContext context() {
            if (!this.built) {
                this.toolService.toolGuardrailService(this.guardrails.build());
                this.built = true;
            }

            return this.toolService.createContext(CONTEXT, USER_MESSAGE, List.of(USER_MESSAGE));
        }

        Binding binding(String toolName) {
            var context = context();
            return new Binding(
                    context.toolGuardrailService().orElseThrow(),
                    context.toolGuardrailKeys().get(toolName));
        }

        Optional<ToolInputGuardrailExecutor> inputExecutor(String toolName) {
            var binding = binding(toolName);
            return ((DefaultToolKey) binding.key()).inputExecutor();
        }

        Optional<ToolOutputGuardrailExecutor> outputExecutor(String toolName) {
            var binding = binding(toolName);
            return ((DefaultToolKey) binding.key()).outputExecutor();
        }

        List<Class<?>> inputChain(String toolName) {
            return inputExecutor(toolName)
                    .map(executor -> classesOf(executor.guardrails()))
                    .orElseGet(List::of);
        }

        List<Class<?>> outputChain(String toolName) {
            return outputExecutor(toolName)
                    .map(executor -> classesOf(executor.guardrails()))
                    .orElseGet(List::of);
        }

        private static List<Class<?>> classesOf(List<?> guardrails) {
            return guardrails.stream().<Class<?>>map(Object::getClass).toList();
        }
    }

    /** A tool bound to the tool guardrail service of the context. */
    private record Binding(ToolGuardrailService service, ToolGuardrailService.ToolKey key) {}

    private static Setup setupWith(Object... tools) {
        return new Setup().tools(tools);
    }

    /** A request for the tool of the key, built from the key, as a framework does. */
    private static ToolOutputGuardrailRequest outputRequest(ToolGuardrailService.ToolKey key, String result) {
        return outputRequest(key.toolSpecification(), key.toolSource(), result);
    }

    private static ToolOutputGuardrailRequest outputRequest(String toolName, String result) {
        return outputRequest(ToolSpecification.builder().name(toolName).build(), ToolSource.programmatic(), result);
    }

    private static ToolOutputGuardrailRequest outputRequest(
            ToolSpecification specification, ToolSource source, String result) {
        return ToolOutputGuardrailRequest.builder()
                .toolExecutionRequest(ToolExecutionRequest.builder()
                        .id("1")
                        .name(specification.name())
                        .arguments("{}")
                        .build())
                .toolSpecification(specification)
                .toolSource(source)
                .requestParams(GuardrailRequestParams.builder()
                        .userMessageTemplate("t")
                        .variables(Map.of())
                        .invocationContext(CONTEXT)
                        .build())
                .resultContents(List.of(TextContent.from(result)))
                .isError(false)
                .build();
    }

    // --- resolution matrix ----------------------------------------------------------------------

    @Test
    void no_guardrails_means_no_executor_and_a_success() {
        var setup = setupWith(new Plain());
        var binding = setup.binding("plain");

        assertThat(setup.inputExecutor("plain")).isEmpty();
        assertThat(setup.outputExecutor("plain")).isEmpty();
        assertThat(binding.service().hasInputGuardrails(binding.key())).isFalse();
        assertThat(binding.service().hasOutputGuardrails(binding.key())).isFalse();
        assertThat(binding.service()
                        .executeOutputGuardrails(binding.key(), outputRequest(binding.key(), "result"))
                        .isSuccess())
                .isTrue();
    }

    @Test
    void the_service_tells_which_guardrails_a_bound_tool_has_and_the_binding_carries_its_specification() {
        var setup = setupWith(new WebTools(), new ClassOnly());
        var fetch = setup.binding("fetch");
        var classOnly = setup.binding("classOnly");

        assertThat(fetch)
                .returns("fetch", binding -> binding.key().toolName())
                .returns(false, binding -> binding.service().hasInputGuardrails(binding.key()))
                .returns(true, binding -> binding.service().hasOutputGuardrails(binding.key()));
        assertThat(classOnly)
                .returns("classOnly", binding -> binding.key().toolName())
                .returns(true, binding -> binding.service().hasInputGuardrails(binding.key()))
                .returns(true, binding -> binding.service().hasOutputGuardrails(binding.key()));
    }

    @Test
    void without_a_tool_guardrail_service_no_tool_is_bound() {
        var toolService = new ToolService();
        toolService.tools(List.of(new ClassOnly()));

        assertThat(toolService.toolGuardrailService()).isEmpty();
        assertThat(toolService
                        .createContext(CONTEXT, USER_MESSAGE, List.of(USER_MESSAGE))
                        .toolGuardrailKeys())
                .isEmpty();
    }

    @Test
    void tools_registered_before_and_after_the_service_is_set_are_bound() {
        var setup = setupWith(new ClassOnly());
        setup.context();
        setup.tools(new MethodOnly());

        assertThat(setup.outputChain("classOnly")).containsExactly(OutClass.class);
        assertThat(setup.outputChain("methodOnly")).containsExactly(OutMethod.class);
    }

    @Test
    void builder_only_applies_to_every_tool() {
        var setup = setupWith(new Plain(), new MethodOnly());
        setup.guardrails().outputGuardrails(new OutGlobal());

        assertThat(setup.outputChain("plain")).containsExactly(OutGlobal.class);
        assertThat(setup.outputChain("methodOnly")).containsExactly(OutMethod.class, OutGlobal.class);
    }

    @Test
    void builder_guardrail_classes_follow_the_instances() {
        var setup = setupWith(new Plain());
        setup.guardrails().inputGuardrailClasses(InClass.class).inputGuardrails(new InGlobal());

        assertThat(setup.inputChain("plain")).containsExactly(InGlobal.class, InClass.class);
    }

    @Test
    void null_varargs_clear_the_builder_guardrails_like_a_null_list() {
        var setup = setupWith(new Plain());
        setup.guardrails()
                .inputGuardrails(new InGlobal())
                .inputGuardrailClasses(InClass.class)
                .outputGuardrails(new OutGlobal())
                .outputGuardrailClasses(OutClass.class)
                .inputGuardrails((ToolInputGuardrail[]) null)
                .inputGuardrailClasses((Class<? extends ToolInputGuardrail>[]) null)
                .outputGuardrails((ToolOutputGuardrail[]) null)
                .outputGuardrailClasses((Class<? extends ToolOutputGuardrail>[]) null);

        assertThat(setup.inputChain("plain")).isEmpty();
        assertThat(setup.outputChain("plain")).isEmpty();
    }

    @Test
    void class_only() {
        var setup = setupWith(new ClassOnly());

        assertThat(setup.inputChain("classOnly")).containsExactly(InClass.class);
        assertThat(setup.outputChain("classOnly")).containsExactly(OutClass.class);
    }

    @Test
    void method_only() {
        var setup = setupWith(new MethodOnly());

        assertThat(setup.inputChain("methodOnly")).containsExactly(InMethod.class);
        assertThat(setup.outputChain("methodOnly")).containsExactly(OutMethod.class);
    }

    @Test
    void output_runs_method_then_class_and_other_methods_only_get_the_class_one() {
        var setup = setupWith(new WebTools());

        assertThat(setup.outputChain("fetch")).containsExactly(OutMethod.class, OutClass.class);
        assertThat(setup.outputChain("other")).containsExactly(OutClass.class);
    }

    @Test
    void output_runs_method_then_class_then_builder() {
        var setup = setupWith(new WebTools());
        setup.guardrails().outputGuardrails(new OutGlobal());

        assertThat(setup.outputChain("fetch")).containsExactly(OutMethod.class, OutClass.class, OutGlobal.class);
    }

    @Test
    void builder_then_method_annotation() {
        var setup = setupWith(new MethodOnly());
        setup.guardrails().inputGuardrails(new InGlobal());

        assertThat(setup.inputChain("methodOnly")).containsExactly(InGlobal.class, InMethod.class);
    }

    @Test
    void builder_first_for_input_and_last_for_output_around_the_ai_service_tool_guardrails() {
        var setup = new Setup();
        setup.toolService()
                .tools(List.<AiServiceTool>of(AiServiceTool.builder()
                        .toolSpecification(
                                ToolSpecification.builder().name("custom").build())
                        .toolExecutor((request, memoryId) -> "ok")
                        .toolOutputGuardrails(new OutMethod())
                        .toolInputGuardrails(List.of(new InMethod()))
                        .build()));
        setup.guardrails().outputGuardrails(new OutGlobal()).inputGuardrails(new InGlobal());

        assertThat(setup.outputChain("custom")).containsExactly(OutMethod.class, OutGlobal.class);
        assertThat(setup.inputChain("custom")).containsExactly(InGlobal.class, InMethod.class);
    }

    @Test
    void the_levels_run_from_the_builder_to_the_ai_service_tool_for_input_and_back_for_output() throws Exception {
        var setup = new Setup();
        setup.toolService()
                .tools(List.<AiServiceTool>of(
                        AiServiceTool.builder()
                                .toolSpecification(ToolSpecification.builder()
                                        .name("fetch")
                                        .build())
                                .toolExecutor(new DefaultToolExecutor(
                                        new WebTools(), WebTools.class.getDeclaredMethod("fetch")))
                                .toolOutputGuardrails(new OutOfTool())
                                .build(),
                        AiServiceTool.builder()
                                .toolSpecification(ToolSpecification.builder()
                                        .name("methodOnly")
                                        .build())
                                .toolExecutor(new DefaultToolExecutor(
                                        new MethodOnly(), MethodOnly.class.getDeclaredMethod("methodOnly")))
                                .toolInputGuardrails(new InClass())
                                .build()));
        setup.guardrails().outputGuardrails(new OutGlobal()).inputGuardrails(new InGlobal());

        assertThat(setup.outputChain("fetch"))
                .containsExactly(OutOfTool.class, OutMethod.class, OutClass.class, OutGlobal.class);
        assertThat(setup.inputChain("methodOnly")).containsExactly(InGlobal.class, InMethod.class, InClass.class);
    }

    @Test
    void input_and_output_are_resolved_independently() {
        var setup = setupWith(new Plain());
        setup.guardrails().outputGuardrails(new OutGlobal());

        assertThat(setup.inputChain("plain")).isEmpty();
        assertThat(setup.outputChain("plain")).containsExactly(OutGlobal.class);
    }

    @Test
    void global_guardrail_and_method_annotation_both_run_global_last_for_output() {
        // a format check on the fetching tool, plus a global injection check on the builder, which checks what the
        // LLM gets
        var setup = setupWith(new MethodOnly());
        setup.guardrails().outputGuardrailClasses(OutGlobal.class);

        assertThat(setup.outputChain("methodOnly")).containsExactly(OutMethod.class, OutGlobal.class);
    }

    // --- deduplication --------------------------------------------------------------------------

    @Test
    void the_same_guardrail_class_at_several_levels_runs_once_at_the_position_of_the_builder() {
        var setup = setupWith(new Twice());
        setup.guardrails().outputGuardrailClasses(OutMethod.class, OutClass.class);

        assertThat(setup.outputChain("twice")).containsExactly(OutMethod.class, OutClass.class);
    }

    @Test
    void an_output_guardrail_class_of_the_builder_redeclared_on_a_tool_runs_last() {
        var setup = setupWith(new WebTools());
        setup.guardrails().outputGuardrailClasses(OutClass.class);

        assertThat(setup.outputChain("fetch")).containsExactly(OutMethod.class, OutClass.class);
    }

    @Test
    void two_distinct_instances_of_one_class_both_run() {
        var setup = setupWith(new Plain());
        var first = new OutMethod();
        var second = new OutMethod();
        setup.guardrails().outputGuardrails(first, second);

        assertThat(setup.outputExecutor("plain"))
                .get()
                .extracting(ToolOutputGuardrailExecutor::guardrails)
                .asInstanceOf(InstanceOfAssertFactories.LIST)
                .containsExactly(first, second);
    }

    @Test
    void the_same_instance_twice_runs_once() {
        var setup = setupWith(new Plain());
        var instance = new OutMethod();
        setup.guardrails().outputGuardrails(instance, instance);

        assertThat(setup.outputExecutor("plain"))
                .get()
                .extracting(ToolOutputGuardrailExecutor::guardrails)
                .asInstanceOf(InstanceOfAssertFactories.LIST)
                .containsExactly(instance);
    }

    @Test
    void a_builder_instance_and_an_annotation_class_naming_the_same_class_both_run() {
        var setup = setupWith(new ClassOnly());
        setup.guardrails().outputGuardrails(new OutClass());

        assertThat(setup.outputChain("classOnly")).containsExactly(OutClass.class, OutClass.class);
    }

    @Test
    void null_or_empty_global_lists_mean_no_global_guardrails() {
        var setup = setupWith(new ClassOnly());
        setup.guardrails()
                .outputGuardrails((List<ToolOutputGuardrail>) null)
                .inputGuardrails(List.of())
                .outputGuardrailClasses((List<Class<? extends ToolOutputGuardrail>>) null);

        assertThat(setup.outputChain("classOnly")).containsExactly(OutClass.class);
        assertThat(setup.inputChain("classOnly")).containsExactly(InClass.class);
    }

    // --- annotations ----------------------------------------------------------------------------

    @Test
    void ai_service_guardrail_annotations_are_not_tool_guardrails() {
        var setup = setupWith(new AiServiceUsedAsTool());

        assertThat(setup.inputChain("proxy")).containsExactly(InClass.class);
    }

    @Test
    void method_annotations_are_found_on_public_methods_and_on_methods_the_factory_does_not_list() {
        var setup = setupWith(new PublicTools());

        assertThat(setup.outputChain("publicTool")).containsExactly(OutMethod.class);
        assertThat(setup.outputChain("privateTool")).containsExactly(OutMethod.class);
    }

    @Test
    void class_annotation_is_found_on_interfaces_and_superclasses() {
        var setup = setupWith(new InheritsClassAnnotation(), new ChildOfAnnotatedParent());

        assertThat(setup.outputChain("inherited")).containsExactly(OutClass.class);
        assertThat(setup.outputChain("child")).containsExactly(OutOfTool.class);
    }

    @Test
    void a_class_annotation_on_a_subclass_hides_the_ones_of_its_parents() {
        var setup = setupWith(new AnnotatedChildOfAnnotatedParent());

        assertThat(setup.outputChain("annotatedChild")).containsExactly(OutClass.class);
    }

    @Test
    void map_tools_backed_by_a_default_tool_executor_keep_their_method_annotations_and_are_local() throws Exception {
        var method = MethodOnly.class.getDeclaredMethod("methodOnly");
        var setup = new Setup();
        setup.toolService()
                .tools(Map.of(
                        ToolSpecification.builder().name("fromMap").build(),
                        new DefaultToolExecutor(new MethodOnly(), method)));

        assertThat(setup.outputChain("fromMap")).containsExactly(OutMethod.class);
        assertThat(setup.inputChain("fromMap")).containsExactly(InMethod.class);
        // a DefaultToolExecutor runs a local method, however the tool is registered
        assertThat(setup.binding("fromMap").key().toolSource()).isEqualTo(ToolSource.local(method));
    }

    // --- executors ------------------------------------------------------------------------------

    @Test
    void executor_is_created_once_per_tool() {
        var setup = setupWith(new ClassOnly());
        var binding = setup.binding("classOnly");
        var executor = setup.outputExecutor("classOnly").orElseThrow();

        assertThat(setup.binding("classOnly").key()).isSameAs(binding.key());
        assertThat(setup.outputExecutor("classOnly")).containsSame(executor);
    }

    @Test
    void tools_are_bound_again_when_the_service_changes() {
        var setup = setupWith(new Plain());
        setup.guardrails().outputGuardrails(new OutGlobal());
        assertThat(setup.outputChain("plain")).containsExactly(OutGlobal.class);

        setup.guardrails().outputGuardrails(List.of());
        setup.rebuild();

        assertThat(setup.outputChain("plain")).isEmpty();
    }

    @Test
    void a_rewrite_of_an_output_guardrail_of_the_tool_reaches_the_guardrail_of_the_builder() {
        var seenByTheBuilderGuardrail = new AtomicReference<String>();
        var setup = new Setup();
        setup.toolService()
                .tools(List.<AiServiceTool>of(AiServiceTool.builder()
                        .toolSpecification(ToolSpecification.builder().name("custom").build())
                        .toolExecutor((request, memoryId) -> "ok")
                        .toolOutputGuardrails(new ToolOutputGuardrail() {
                            @Override
                            public ToolOutputGuardrailResult validate(ToolOutputGuardrailRequest request) {
                                return successWith(request.text() + " <injected by the tool library>");
                            }
                        })
                        .build()));
        setup.guardrails().outputGuardrails(new ToolOutputGuardrail() {
            @Override
            public ToolOutputGuardrailResult validate(ToolOutputGuardrailRequest request) {
                seenByTheBuilderGuardrail.set(request.text());
                return success();
            }
        });
        var binding = setup.binding("custom");

        var result = binding.service().executeOutputGuardrails(binding.key(), outputRequest(binding.key(), "result"));

        assertThat(seenByTheBuilderGuardrail.get()).isEqualTo("result <injected by the tool library>");
        assertThat(result.successfulText()).isEqualTo("result <injected by the tool library>");
    }

    @Test
    void a_rewrite_of_a_level_is_what_the_next_level_sees() {
        var setup = setupWith(new ClassOnly());
        setup.guardrails().outputGuardrails(new OutGlobal());
        var binding = setup.binding("classOnly");

        var result = binding.service().executeOutputGuardrails(binding.key(), outputRequest(binding.key(), "result"));

        // the class level runs before the builder level for output
        assertThat(SEEN_BY_CLASS_LEVEL.get()).isEqualTo("result");
        assertThat(result.successfulText()).isEqualTo("result[global]");
    }

    @Test
    void a_non_fatal_failure_is_returned_not_thrown_blocking_and_non_blocking() {
        var setup = setupWith(new Plain());
        setup.guardrails().outputGuardrails(new OutRejecting());
        var binding = setup.binding("plain");

        assertThat(binding.service().executeOutputGuardrails(binding.key(), outputRequest(binding.key(), "result")))
                .extracting(ToolOutputGuardrailResult::isSuccess, ToolOutputGuardrailResult::failureMessage)
                .containsExactly(false, "rejected");
        assertThat(binding.service().executeOutputGuardrailsAsync(binding.key(), outputRequest(binding.key(), "result")))
                .succeedsWithin(Duration.ofSeconds(5))
                .extracting(ToolOutputGuardrailResult::isSuccess)
                .isEqualTo(false);
    }

    @Test
    void the_global_configs_are_given_to_the_executors_of_every_tool() {
        var setup = setupWith(new ClassOnly());
        var inputConfig = ToolInputGuardrailsConfig.builder().build();
        var outputConfig = ToolOutputGuardrailsConfig.builder().build();
        setup.guardrails().inputGuardrailsConfig(inputConfig).outputGuardrailsConfig(outputConfig);

        assertThat(setup.inputExecutor("classOnly"))
                .get()
                .extracting(ToolInputGuardrailExecutor::config)
                .isSameAs(inputConfig);
        assertThat(setup.outputExecutor("classOnly"))
                .get()
                .extracting(ToolOutputGuardrailExecutor::config)
                .isSameAs(outputConfig);
    }

    @Test
    void the_key_names_the_tool_it_was_bound_for() {
        var setup = setupWith(new Plain(), new ClassOnly());

        assertThat(setup.binding("plain").key().toolName()).isEqualTo("plain");
        assertThat(setup.binding("classOnly").key().toolName()).isEqualTo("classOnly");
    }

    @Test
    void a_key_the_service_did_not_create_fails_instead_of_skipping_the_guardrails() {
        var service = ToolGuardrailService.builder(Assistant.class)
                .outputGuardrails(new OutGlobal())
                .build();

        var foreignKey = new ToolGuardrailService.ToolKey() {
            @Override
            public ToolSpecification toolSpecification() {
                return ToolSpecification.builder().name("plain").build();
            }

            @Override
            public ToolSource toolSource() {
                return ToolSource.programmatic();
            }
        };

        assertThatThrownBy(() -> service.hasOutputGuardrails(foreignKey)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.executeOutputGuardrails(foreignKey, outputRequest("plain", "result")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.hasOutputGuardrails(null)).isInstanceOf(IllegalArgumentException.class);
    }

    // --- tool source ----------------------------------------------------------------------------

    @Test
    void local_tools_have_a_local_source() throws Exception {
        var setup = setupWith(new Plain());

        assertThat(setup.binding("plain").key().toolSource())
                .isEqualTo(ToolSource.local(Plain.class.getDeclaredMethod("plain")));
    }

    @Test
    void programmatic_tools_have_a_programmatic_source() {
        var setup = new Setup();
        setup.toolService()
                .tools(Map.of(ToolSpecification.builder().name("mapped").build(), (ToolExecutor)
                        (request, memoryId) -> "ok"));

        assertThat(setup.binding("mapped").key().toolSource()).isEqualTo(ToolSource.programmatic());
    }

    @Test
    void ai_service_tool_source_is_used_and_defaults_to_programmatic() {
        var setup = new Setup();
        setup.toolService()
                .tools(List.<AiServiceTool>of(
                        AiServiceTool.builder()
                                .toolSpecification(ToolSpecification.builder()
                                        .name("mcpLike")
                                        .build())
                                .toolExecutor((request, memoryId) -> "ok")
                                .toolSource(ToolSource.mcp("server-1"))
                                .build(),
                        AiServiceTool.builder()
                                .toolSpecification(ToolSpecification.builder()
                                        .name("noSource")
                                        .build())
                                .toolExecutor((request, memoryId) -> "ok")
                                .build()));

        assertThat(setup.binding("mcpLike").key().toolSource()).isEqualTo(ToolSource.mcp("server-1"));
        assertThat(setup.binding("noSource").key().toolSource()).isEqualTo(ToolSource.programmatic());
    }

    @Test
    void tools_of_a_tool_provider_get_their_source_and_guardrails() {
        var setup = new Setup();
        setup.toolService()
                .toolProvider(request -> ToolProviderResult.builder()
                        .add(AiServiceTool.builder()
                                .toolSpecification(ToolSpecification.builder()
                                        .name("provided")
                                        .build())
                                .toolExecutor((toolRequest, memoryId) -> "ok")
                                .toolSource(ToolSource.mcp("server-2"))
                                .toolOutputGuardrails(new OutMethod())
                                .build())
                        .build());
        setup.guardrails().outputGuardrails(new OutGlobal());

        assertThat(setup.binding("provided").key().toolSource()).isEqualTo(ToolSource.mcp("server-2"));
        assertThat(setup.outputChain("provided")).containsExactly(OutMethod.class, OutGlobal.class);
    }

    @Test
    void tools_without_their_own_guardrails_share_the_executors_of_the_global_guardrails_across_invocations() {
        var setup = setupWith(new Plain());
        setup.toolService()
                .toolProvider(request -> ToolProviderResult.builder()
                        .add(providedTool("first"))
                        .add(providedTool("second"))
                        .build());
        setup.guardrails().inputGuardrails(new InGlobal()).outputGuardrails(new OutGlobal());

        // every call of binding(..) creates the context of a new invocation, which provides the tools anew
        var sharedInput = setup.inputExecutor("first").orElseThrow();
        var sharedOutput = setup.outputExecutor("first").orElseThrow();

        assertThat(List.of(setup.inputExecutor("first"), setup.inputExecutor("second"), setup.inputExecutor("plain")))
                .allSatisfy(executor -> assertThat(executor).containsSame(sharedInput));
        assertThat(List.of(
                        setup.outputExecutor("first"), setup.outputExecutor("second"), setup.outputExecutor("plain")))
                .allSatisfy(executor -> assertThat(executor).containsSame(sharedOutput));
        assertThat(setup.inputChain("first")).containsExactly(InGlobal.class);
        assertThat(setup.outputChain("first")).containsExactly(OutGlobal.class);
    }

    @Test
    void a_tool_with_its_own_guardrails_does_not_share_the_executor_of_the_global_guardrails() {
        var setup = setupWith(new Plain(), new MethodOnly());
        setup.guardrails().inputGuardrails(new InGlobal());

        assertThat(setup.inputExecutor("methodOnly"))
                .isPresent()
                .get()
                .isNotSameAs(setup.inputExecutor("plain").orElseThrow());
        assertThat(setup.inputChain("methodOnly")).containsExactly(InGlobal.class, InMethod.class);
        assertThat(setup.inputChain("plain")).containsExactly(InGlobal.class);
    }

    @Test
    void the_shared_executor_of_the_global_guardrails_has_no_duplicate_classes() {
        var setup = setupWith(new Plain());
        setup.guardrails().inputGuardrailClasses(InClass.class, InClass.class);

        assertThat(setup.inputChain("plain")).containsExactly(InClass.class);
    }

    private static AiServiceTool providedTool(String name) {
        return AiServiceTool.builder()
                .toolSpecification(ToolSpecification.builder().name(name).build())
                .toolExecutor((toolRequest, memoryId) -> "ok")
                .toolSource(ToolSource.mcp("server"))
                .build();
    }

    @Test
    void dynamic_tool_provider_tools_are_bound_when_refreshed() {
        var setup = new Setup();
        setup.toolService().toolProvider(new ToolProvider() {
            @Override
            public ToolProviderResult provideTools(ToolProviderRequest request) {
                return ToolProviderResult.builder()
                        .add(AiServiceTool.builder()
                                .toolSpecification(ToolSpecification.builder()
                                        .name("dynamic")
                                        .build())
                                .toolExecutor((toolRequest, memoryId) -> "ok")
                                .toolSource(ToolSource.mcp("server-3"))
                                .toolOutputGuardrails(new OutMethod())
                                .build())
                        .build();
            }

            @Override
            public boolean isDynamic() {
                return true;
            }
        });
        setup.guardrails().outputGuardrails(new OutGlobal());

        assertThat(setup.binding("dynamic").key().toolSource()).isEqualTo(ToolSource.mcp("server-3"));
        assertThat(setup.outputChain("dynamic")).containsExactly(OutMethod.class, OutGlobal.class);
    }
}
