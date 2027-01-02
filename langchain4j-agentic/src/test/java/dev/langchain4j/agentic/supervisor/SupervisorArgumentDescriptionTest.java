package dev.langchain4j.agentic.supervisor;

import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.agentic.Agent;
import dev.langchain4j.agentic.AgenticServices;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.service.V;
import java.io.File;
import java.io.Serializable;
import java.lang.reflect.Type;
import java.math.BigDecimal;
import java.net.InetAddress;
import java.net.URI;
import java.net.URL;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Currency;
import java.util.Date;
import java.util.HashMap;
import java.util.Locale;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.TimeZone;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * Tests the generation of the argument descriptions the supervisor includes in
 * its agent cards ({@link SupervisorPlanner#argumentDescription(java.lang.reflect.Type, String)}),
 * in particular for argument types extending a base class.
 */
class SupervisorArgumentDescriptionTest {

    static class BaseTask {

        private final String title;

        BaseTask(String title) {
            this.title = title;
        }
    }

    static class ExtendingTask extends BaseTask {

        private final int priority;

        ExtendingTask(String title, int priority) {
            super(title);
            this.priority = priority;
        }
    }

    static class ShadowingTask extends BaseTask {

        private final int title;

        ShadowingTask(int title) {
            super(null);
            this.title = title;
        }
    }

    record Point(int x, int y) {}

    static class NestedHolder {

        private final ExtendingTask task;

        NestedHolder(ExtendingTask task) {
            this.task = task;
        }
    }

    @Test
    void should_describe_inherited_fields_of_extending_class() {
        String description = SupervisorPlanner.argumentDescription(ExtendingTask.class, "task");
        // Superclass fields first, then the subclass's own fields.
        assertThat(description).isEqualTo("task: {title: String, priority: int}");
    }

    @Test
    void should_not_duplicate_field_shadowed_by_subclass() {
        String description = SupervisorPlanner.argumentDescription(ShadowingTask.class, "task");
        // The subclass redeclaration shadows the inherited String field.
        assertThat(description).isEqualTo("task: {title: int}");
    }

    @Test
    void should_keep_record_descriptions_unchanged() {
        String description = SupervisorPlanner.argumentDescription(Point.class, "point");
        assertThat(description).isEqualTo("point: {x: int, y: int}");
    }

    @Test
    void should_describe_simple_types_as_before() {
        assertThat(SupervisorPlanner.argumentDescription(String.class, "query")).isEqualTo("query: String");
        assertThat(SupervisorPlanner.argumentDescription(int.class, "count")).isEqualTo("count: int");
        assertThat(SupervisorPlanner.argumentDescription(Double.class, "score")).isEqualTo("score: Double");
    }

    @Test
    void should_recurse_into_nested_types_honoring_their_superclasses() {
        String description = SupervisorPlanner.argumentDescription(NestedHolder.class, "holder");
        assertThat(description).isEqualTo("holder: {task: {title: String, priority: int}}");
    }

    static class SelfConst implements Serializable {

        private static final long serialVersionUID = 1L;
        public static final SelfConst DEFAULT = new SelfConst("default");

        private final String name;

        SelfConst() {
            this("empty");
        }

        SelfConst(String name) {
            this.name = name;
        }
    }

    static class StaticShadowingSub extends BaseTask {

        private static final int title = 42;
        private final boolean active;

        StaticShadowingSub(String title, boolean active) {
            super(title);
            this.active = active;
        }
    }

    class NonStaticInner {

        private final String label;

        NonStaticInner(String label) {
            this.label = label;
        }
    }

    static class TreeNode {

        private final String label;
        private final TreeNode parent;

        TreeNode(String label, TreeNode parent) {
            this.label = label;
            this.parent = parent;
        }
    }

    static class Author {

        private final String name;
        private final Book latestBook;

        Author(String name, Book latestBook) {
            this.name = name;
            this.latestBook = latestBook;
        }
    }

    static class Book {

        private final String title;
        private final Author author;

        Book(String title, Author author) {
            this.title = title;
            this.author = author;
        }
    }

    static class ArrayNode {

        private final String name;
        private final ArrayNode[] children;

        ArrayNode(String name, ArrayNode[] children) {
            this.name = name;
            this.children = children;
        }
    }

    record LinkedItem(String name, LinkedItem next) {}

    static class Address {

        private final String city;

        Address(String city) {
            this.city = city;
        }
    }

    static class Shipment {

        private final Address origin;
        private final Address destination;

        Shipment(Address origin, Address destination) {
            this.origin = origin;
            this.destination = destination;
        }
    }

    enum Priority {
        LOW,
        HIGH
    }

    static class CustomStringList extends ArrayList<String> {}

    static class CustomMap extends HashMap<String, Integer> {}

    static class CustomGenericList<T> extends ArrayList<T> {}

    static class CustomGenericMap<K, V> extends HashMap<K, V> {}

    static class TransientHolder {

        private final String name;
        private transient String cachedSummary;
        private transient TransientHolder selfRef;

        TransientHolder(String name) {
            this.name = name;
        }
    }

    static class TransientBase {

        private final String id;
        private transient String secret;

        TransientBase(String id) {
            this.id = id;
        }
    }

    static class TransientChild extends TransientBase {

        private final int version;
        private transient Object runtimeCache;

        TransientChild(String id, int version) {
            super(id);
            this.version = version;
        }
    }

    record AnnotatedPoint(@V("custom_x") int x, int y) {

        AnnotatedPoint(int x) {
            this(x, 0);
        }
    }

    @SuppressWarnings("unused")
    private static void genericSignatures(
            Optional<String> text,
            Optional<LocalDate> date,
            CompletableFuture<String> future,
            Class<String> type,
            Optional<String>[] notes,
            CustomGenericList<String> genericItems,
            CustomGenericMap<String, Integer> genericCounts) {}

    interface ComplexArgSubAgent {

        @Agent("Processes complex typed inputs")
        String process(
                @V("startDate") LocalDate startDate,
                @V("note") Optional<String> note,
                @V("doc") SelfConst doc,
                @V("holder") TransientHolder holder,
                @V("node") TreeNode node);
    }

    static class CapturingChatModel implements ChatModel {

        private final AtomicReference<String> systemMessage = new AtomicReference<>();

        @Override
        public ChatResponse doChat(ChatRequest chatRequest) {
            chatRequest.messages().stream()
                    .filter(SystemMessage.class::isInstance)
                    .findFirst()
                    .ifPresent(message -> systemMessage.compareAndSet(null, ((SystemMessage) message).text()));
            throw new IllegalStateException("prompt captured, aborting the planning loop");
        }

        String capturedPrompt() {
            return systemMessage.get();
        }
    }

    @Test
    void should_return_empty_string_for_null_name() {
        assertThat(SupervisorPlanner.argumentDescription(ExtendingTask.class, null))
                .isEmpty();
    }

    @Test
    void should_describe_java_package_and_simple_types_without_recursing() throws NoSuchMethodException {
        assertThat(SupervisorPlanner.argumentDescription(LocalDate.class, "date"))
                .isEqualTo("date: LocalDate");
        assertThat(SupervisorPlanner.argumentDescription(Instant.class, "at")).isEqualTo("at: Instant");
        assertThat(SupervisorPlanner.argumentDescription(Duration.class, "ttl")).isEqualTo("ttl: Duration");
        assertThat(SupervisorPlanner.argumentDescription(ZoneId.class, "zone")).isEqualTo("zone: ZoneId");
        assertThat(SupervisorPlanner.argumentDescription(Date.class, "legacy")).isEqualTo("legacy: Date");
        assertThat(SupervisorPlanner.argumentDescription(UUID.class, "id")).isEqualTo("id: UUID");
        assertThat(SupervisorPlanner.argumentDescription(URI.class, "uri")).isEqualTo("uri: URI");
        assertThat(SupervisorPlanner.argumentDescription(URL.class, "url")).isEqualTo("url: URL");
        assertThat(SupervisorPlanner.argumentDescription(Locale.class, "locale"))
                .isEqualTo("locale: Locale");
        assertThat(SupervisorPlanner.argumentDescription(Currency.class, "currency"))
                .isEqualTo("currency: Currency");
        assertThat(SupervisorPlanner.argumentDescription(Path.class, "path")).isEqualTo("path: Path");
        assertThat(SupervisorPlanner.argumentDescription(File.class, "file")).isEqualTo("file: File");
        assertThat(SupervisorPlanner.argumentDescription(Character.class, "ch")).isEqualTo("ch: Character");
        assertThat(SupervisorPlanner.argumentDescription(CharSequence.class, "seq"))
                .isEqualTo("seq: CharSequence");
        assertThat(SupervisorPlanner.argumentDescription(Optional.class, "opt")).isEqualTo("opt: Optional");
        assertThat(SupervisorPlanner.argumentDescription(OptionalInt.class, "optInt"))
                .isEqualTo("optInt: OptionalInt");
        assertThat(SupervisorPlanner.argumentDescription(Pattern.class, "pattern"))
                .isEqualTo("pattern: Pattern");
        assertThat(SupervisorPlanner.argumentDescription(InetAddress.class, "host"))
                .isEqualTo("host: InetAddress");
        assertThat(SupervisorPlanner.argumentDescription(TimeZone.class, "tz")).isEqualTo("tz: TimeZone");
        assertThat(SupervisorPlanner.argumentDescription(BigDecimal.class, "amount"))
                .isEqualTo("amount: BigDecimal");
        assertThat(SupervisorPlanner.argumentDescription(Object.class, "anything"))
                .isEqualTo("anything: Object");
        assertThat(SupervisorPlanner.argumentDescription(LocalDate[].class, "dates"))
                .isEqualTo("dates: LocalDate[]");
        assertThat(SupervisorPlanner.argumentDescription(Priority.class, "priority"))
                .isEqualTo("priority: Priority");
        assertThat(SupervisorPlanner.argumentDescription(CustomStringList.class, "items"))
                .isEqualTo("items: CustomStringList");
        assertThat(SupervisorPlanner.argumentDescription(CustomMap.class, "counts"))
                .isEqualTo("counts: CustomMap");

        Type[] genericTypes = SupervisorArgumentDescriptionTest.class
                .getDeclaredMethod(
                        "genericSignatures",
                        Optional.class,
                        Optional.class,
                        CompletableFuture.class,
                        Class.class,
                        Optional[].class,
                        CustomGenericList.class,
                        CustomGenericMap.class)
                .getGenericParameterTypes();
        assertThat(SupervisorPlanner.argumentDescription(genericTypes[0], "text"))
                .isEqualTo("text: Optional<String>");
        assertThat(SupervisorPlanner.argumentDescription(genericTypes[1], "date"))
                .isEqualTo("date: Optional<LocalDate>");
        assertThat(SupervisorPlanner.argumentDescription(genericTypes[2], "future"))
                .isEqualTo("future: CompletableFuture<String>");
        assertThat(SupervisorPlanner.argumentDescription(genericTypes[3], "type"))
                .isEqualTo("type: Class<String>");
        assertThat(SupervisorPlanner.argumentDescription(genericTypes[4], "notes"))
                .isEqualTo("notes: Optional<String>[]");
        assertThat(SupervisorPlanner.argumentDescription(genericTypes[5], "genericItems"))
                .isEqualTo("genericItems: CustomGenericList<String>");
        assertThat(SupervisorPlanner.argumentDescription(genericTypes[6], "genericCounts"))
                .isEqualTo("genericCounts: CustomGenericMap<String, Integer>");
    }

    @Test
    void should_exclude_static_transient_and_synthetic_fields() {
        assertThat(SupervisorPlanner.argumentDescription(SelfConst.class, "doc"))
                .isEqualTo("doc: {name: String}");
        assertThat(SupervisorPlanner.argumentDescription(StaticShadowingSub.class, "sub"))
                .isEqualTo("sub: {title: String, active: boolean}");
        assertThat(SupervisorPlanner.argumentDescription(NonStaticInner.class, "inner"))
                .isEqualTo("inner: {label: String}");
        assertThat(SupervisorPlanner.argumentDescription(TransientHolder.class, "holder"))
                .isEqualTo("holder: {name: String}");
        assertThat(SupervisorPlanner.argumentDescription(TransientChild.class, "child"))
                .isEqualTo("child: {id: String, version: int}");
    }

    @Test
    void should_break_cycles_while_expanding_non_cyclic_sibling_references() {
        assertThat(SupervisorPlanner.argumentDescription(TreeNode.class, "node"))
                .isEqualTo("node: {label: String, parent: TreeNode}");
        assertThat(SupervisorPlanner.argumentDescription(Author.class, "author"))
                .isEqualTo("author: {name: String, latestBook: {title: String, author: Author}}");
        assertThat(SupervisorPlanner.argumentDescription(ArrayNode.class, "root"))
                .isEqualTo("root: {name: String, children: ArrayNode[]}");
        assertThat(SupervisorPlanner.argumentDescription(LinkedItem.class, "item"))
                .isEqualTo("item: {name: String, next: LinkedItem}");
        assertThat(SupervisorPlanner.argumentDescription(Shipment.class, "shipment"))
                .isEqualTo("shipment: {origin: {city: String}, destination: {city: String}}");
    }

    @Test
    void should_use_canonical_constructor_and_honor_v_annotation_for_records() {
        assertThat(SupervisorPlanner.argumentDescription(AnnotatedPoint.class, "point"))
                .isEqualTo("point: {custom_x: int, y: int}");
    }

    @Test
    void should_build_supervisor_agent_card_with_value_static_and_cyclic_arguments() {
        CapturingChatModel model = new CapturingChatModel();

        ComplexArgSubAgent subAgent = AgenticServices.agentBuilder(ComplexArgSubAgent.class)
                .chatModel(model)
                .build();

        SupervisorAgent supervisor = AgenticServices.supervisorBuilder()
                .chatModel(model)
                .subAgents(subAgent)
                .build();

        try {
            supervisor.invoke("process request");
        } catch (RuntimeException expected) {
            // The capturing model aborts after recording the system prompt.
        }

        String card = model.capturedPrompt();
        assertThat(card).isNotNull();
        assertThat(card).contains("startDate: LocalDate");
        assertThat(card).contains("note: Optional<String>");
        assertThat(card).contains("doc: {name: String}");
        assertThat(card).contains("holder: {name: String}");
        assertThat(card).contains("node: {label: String, parent: TreeNode}");
        assertThat(card).doesNotContain("serialVersionUID");
        assertThat(card).doesNotContain("DEFAULT");
        assertThat(card).doesNotContain("cachedSummary");
        assertThat(card).doesNotContain("selfRef");
    }
}
