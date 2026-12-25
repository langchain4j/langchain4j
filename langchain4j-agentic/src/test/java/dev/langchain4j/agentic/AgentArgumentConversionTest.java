package dev.langchain4j.agentic;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.agentic.agent.AgentInvocationException;
import dev.langchain4j.agentic.agent.ErrorRecoveryResult;
import dev.langchain4j.agentic.internal.AgentUtil;
import dev.langchain4j.agentic.scope.AgenticScopeRegistry;
import dev.langchain4j.agentic.scope.DefaultAgenticScope;
import dev.langchain4j.service.V;
import java.lang.reflect.Method;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.net.URI;
import java.net.URL;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * A planner describes an agent argument as JSON, so the declared parameter type has to be one a JSON
 * library can build. When it is not, the failure should name the argument and say what to do, rather
 * than pass on the JSON library's own wording.
 */
class AgentArgumentConversionTest {

    private static final UUID ORDER_ID = UUID.fromString("123e4567-e89b-12d3-a456-426614174000");

    static class NotConstructible {
        private final String author;

        NotConstructible(String author) {
            this.author = author;
        }

        public String getAuthor() {
            return author;
        }
    }

    record Constructible(String author, double amountInUSD) {}

    interface RegistrationAgent {
        @Agent("registers something")
        String register(@V("doc") NotConstructible doc);
    }

    interface RecordAgent {
        @Agent("registers something")
        String register(@V("doc") Constructible doc);
    }

    interface PaymentAgent {
        @Agent("pays an amount")
        String pay(@V("doc") BigDecimal amount);
    }

    interface CountingAgent {
        @Agent("counts something")
        String count(@V("doc") BigInteger count);
    }

    interface TaggingAgent {
        @Agent("tags something")
        String tag(@V("doc") String[] tags);
    }

    interface ScoringAgent {
        @Agent("scores something")
        String score(@V("doc") int[] scores);
    }

    interface LabelingAgent {
        @Agent("labels something")
        String label(@V("doc") Set<String> labels);
    }

    interface ListingAgent {
        @Agent("lists something")
        String list(@V("doc") List<String> items);
    }

    record Envelope<T>(T content) {}

    interface RecordSetAgent {
        @Agent("registers something")
        String register(@V("doc") Set<Constructible> docs);
    }

    interface NotConstructibleSetAgent {
        @Agent("registers something")
        String register(@V("doc") Set<NotConstructible> docs);
    }

    interface RecordListAgent {
        @Agent("registers something")
        String register(@V("doc") List<Constructible> docs);
    }

    interface EnvelopeAgent {
        @Agent("registers something")
        String register(@V("doc") Envelope<Constructible> doc);
    }

    interface NotConstructibleListAgent {
        @Agent("registers something")
        String register(@V("doc") List<NotConstructible> docs);
    }

    interface WildcardListAgent {
        @Agent("registers something")
        String register(@V("doc") List<? extends Constructible> docs);
    }

    interface RecordMapAgent {
        @Agent("registers something")
        String register(@V("doc") Map<String, Constructible> docs);
    }

    interface NestedRecordMapAgent {
        @Agent("registers something")
        String register(@V("doc") Map<String, List<Constructible>> docs);
    }

    interface LongListAgent {
        @Agent("counts something")
        String count(@V("doc") List<Long> counts);
    }

    interface AgeAgent {
        @Agent("checks an age")
        String check(@V("doc") int age);
    }

    interface DateAgent {
        @Agent("books a date")
        String book(@V("doc") LocalDate date);
    }

    interface DateTimeAgent {
        @Agent("books a date and time")
        String book(@V("doc") LocalDateTime dateTime);
    }

    interface OrderAgent {
        @Agent("finds an order")
        String find(@V("doc") UUID orderId);
    }

    interface LinkAgent {
        @Agent("opens a link")
        String open(@V("doc") URI link);
    }

    interface PageAgent {
        @Agent("downloads a page")
        String download(@V("doc") URL page);
    }

    interface GradeAgent {
        @Agent("grades something")
        String grade(@V("doc") char grade);
    }

    interface TimeZoneAgent {
        @Agent("sets a time zone")
        String set(@V("doc") TimeZone timeZone);
    }

    public static class Title {
        private final String text;

        public Title(String text) {
            this.text = text;
        }

        public String getText() {
            return text;
        }
    }

    interface TitleAgent {
        @Agent("registers a title")
        String register(@V("doc") Title title);
    }

    @Test
    void a_list_from_the_planner_is_converted_to_an_array_argument() {
        assertThat(arguments(TaggingAgent.class, List.of("urgent", "legal")))
                .isEqualTo(new String[] {"urgent", "legal"});
        assertThat(arguments(ScoringAgent.class, List.of(1, 2, 3))).isEqualTo(new int[] {1, 2, 3});
    }

    @Test
    void a_list_from_the_planner_is_converted_to_a_set_argument() {
        assertThat(arguments(LabelingAgent.class, List.of("urgent", "legal")))
                .isInstanceOf(Set.class)
                .isEqualTo(Set.of("urgent", "legal"));
    }

    @Test
    void a_list_from_the_planner_is_converted_to_a_set_of_the_declared_element_type() {
        assertThat(arguments(RecordSetAgent.class, List.of(Map.of("author", "Mario", "amountInUSD", 100.0))))
                .isEqualTo(Set.of(new Constructible("Mario", 100.0)));
    }

    @Test
    void a_list_whose_elements_cannot_be_read_as_the_declared_element_type_names_the_argument() {
        assertThatThrownBy(() -> arguments(NotConstructibleSetAgent.class, List.of(Map.of("author", "Mario"))))
                .isInstanceOf(AgentInvocationException.class)
                .hasMessageContaining("Cannot read agent argument 'doc'")
                .hasMessageContaining("Set<" + NotConstructible.class.getName() + ">");
    }

    @Test
    void a_json_string_is_read_as_a_list_of_the_declared_element_type() {
        assertThat(arguments(RecordListAgent.class, "[{\"author\": \"Mario\", \"amountInUSD\": 100.0}]"))
                .isEqualTo(List.of(new Constructible("Mario", 100.0)));
    }

    @Test
    void a_map_from_the_planner_is_read_as_the_declared_generic_type() {
        Object argument =
                arguments(EnvelopeAgent.class, Map.of("content", Map.of("author", "Mario", "amountInUSD", 100.0)));

        assertThat(argument).isEqualTo(new Envelope<>(new Constructible("Mario", 100.0)));
    }

    @Test
    void a_list_argument_is_passed_unchanged() {
        List<String> items = List.of("urgent", "legal");
        assertThat(arguments(ListingAgent.class, items)).isSameAs(items);
    }

    @Test
    void a_list_of_maps_from_the_planner_is_converted_to_a_list_of_the_declared_element_type() {
        List<Map<String, Object>> docs = List.of(Map.of("author", "Mario", "amountInUSD", 100.0));

        assertThat(arguments(RecordListAgent.class, docs)).isEqualTo(List.of(new Constructible("Mario", 100.0)));
        assertThat(arguments(WildcardListAgent.class, docs)).isEqualTo(List.of(new Constructible("Mario", 100.0)));
    }

    @Test
    void a_map_of_maps_from_the_planner_is_converted_to_a_map_of_the_declared_value_type() {
        assertThat(arguments(RecordMapAgent.class, Map.of("first", Map.of("author", "Mario", "amountInUSD", 100.0))))
                .isEqualTo(Map.of("first", new Constructible("Mario", 100.0)));
    }

    @Test
    void nested_collections_from_the_planner_are_converted_to_the_declared_element_types() {
        assertThat(arguments(
                        NestedRecordMapAgent.class,
                        Map.of("first", List.of(Map.of("author", "Mario", "amountInUSD", 100.0)))))
                .isEqualTo(Map.of("first", List.of(new Constructible("Mario", 100.0))));
    }

    @Test
    void a_list_of_numbers_from_the_planner_is_converted_to_the_declared_number_type() {
        assertThat(arguments(LongListAgent.class, List.of(1, 2))).isEqualTo(List.of(1L, 2L));
    }

    @Test
    void a_list_or_map_of_the_declared_element_type_is_passed_unchanged() {
        List<Constructible> list = List.of(new Constructible("Mario", 100.0));
        Map<String, Constructible> map = Map.of("first", new Constructible("Mario", 100.0));
        Map<String, List<Constructible>> nested = Map.of("first", list);

        assertThat(arguments(RecordListAgent.class, list)).isSameAs(list);
        assertThat(arguments(WildcardListAgent.class, list)).isSameAs(list);
        assertThat(arguments(RecordMapAgent.class, map)).isSameAs(map);
        assertThat(arguments(NestedRecordMapAgent.class, nested)).isSameAs(nested);
    }

    @Test
    void a_list_of_the_declared_element_type_is_copied_to_a_set_argument_without_reading_it_through_json() {
        // a NotConstructible can't be read from JSON, so it reaches the Set only if it is copied
        NotConstructible doc = new NotConstructible("Mario");

        Object argument = arguments(NotConstructibleSetAgent.class, List.of(doc));

        assertThat(argument).isInstanceOf(Set.class);
        assertThat((Set<?>) argument).hasSize(1).first().isSameAs(doc);
    }

    @Test
    void a_list_of_maps_that_cannot_be_read_as_the_declared_element_type_names_the_argument() {
        assertThatThrownBy(() -> arguments(NotConstructibleListAgent.class, List.of(Map.of("author", "Mario"))))
                .isInstanceOf(AgentInvocationException.class)
                .hasMessageContaining("Cannot read agent argument 'doc'")
                .hasMessageContaining("List<" + NotConstructible.class.getName() + ">");
    }

    @Test
    void a_list_that_cannot_be_read_as_the_array_names_the_argument() {
        assertThatThrownBy(() -> arguments(ScoringAgent.class, List.of(Map.of("score", 1))))
                .isInstanceOf(AgentInvocationException.class)
                .hasMessageContaining("Cannot read agent argument 'doc'");
    }

    public static class Tagger {
        @Agent(description = "tags a request", outputKey = "tagged")
        public String tag(@V("tags") String[] tags) {
            return "tagged " + Arrays.toString(tags);
        }
    }

    @Test
    void an_agent_with_an_array_argument_can_be_invoked_with_a_list() {
        UntypedAgent agent = AgenticServices.sequenceBuilder()
                .subAgents(new Tagger())
                .outputKey("tagged")
                .build();

        assertThat(agent.invoke(Map.of("tags", List.of("urgent", "legal")))).isEqualTo("tagged [urgent, legal]");
    }

    @Test
    void a_text_that_is_not_a_number_names_the_argument() {
        assertThatThrownBy(() -> arguments(AgeAgent.class, "forty"))
                .isInstanceOf(AgentInvocationException.class)
                .hasMessageContaining("Cannot read agent argument 'doc' as int")
                .hasCauseInstanceOf(NumberFormatException.class);
    }

    @Test
    void a_plain_text_is_converted_to_a_date_an_id_or_a_link() {
        assertThat(arguments(DateAgent.class, "2026-12-24")).isEqualTo(LocalDate.of(2026, 12, 24));
        assertThat(arguments(DateTimeAgent.class, "2026-12-24T10:15:30"))
                .isEqualTo(LocalDateTime.of(2026, 12, 24, 10, 15, 30));
        assertThat(arguments(OrderAgent.class, ORDER_ID.toString())).isEqualTo(ORDER_ID);
        assertThat(arguments(LinkAgent.class, "https://docs.langchain4j.dev"))
                .isEqualTo(URI.create("https://docs.langchain4j.dev"));
        assertThat(arguments(PageAgent.class, "https://docs.langchain4j.dev"))
                .isInstanceOf(URL.class)
                .hasToString("https://docs.langchain4j.dev");
    }

    @Test
    void a_text_of_one_character_is_converted_to_that_character() {
        assertThat(arguments(GradeAgent.class, "A")).isEqualTo('A');
        assertThat(arguments(GradeAgent.class, "5")).isEqualTo('5');
        assertThat(arguments(GradeAgent.class, " ")).isEqualTo(' ');
        assertThatThrownBy(() -> arguments(GradeAgent.class, "AB"))
                .isInstanceOf(AgentInvocationException.class)
                .hasMessageContaining("Cannot read agent argument 'doc' as char");
    }

    @Test
    void a_json_text_is_still_read_as_a_date_an_id_or_a_character() {
        assertThat(arguments(DateAgent.class, "\"2026-12-24\"")).isEqualTo(LocalDate.of(2026, 12, 24));
        assertThat(arguments(DateAgent.class, "{\"year\": 2026, \"month\": 12, \"day\": 24}"))
                .isEqualTo(LocalDate.of(2026, 12, 24));
        assertThat(arguments(GradeAgent.class, "\"A\"")).isEqualTo('A');
        assertThat(arguments(OrderAgent.class, "\"" + ORDER_ID + "\"")).isEqualTo(ORDER_ID);
    }

    @Test
    void a_text_that_is_not_a_date_names_the_argument_without_the_remedy_for_other_types() {
        assertThatThrownBy(() -> arguments(DateAgent.class, "tomorrow"))
                .isInstanceOf(AgentInvocationException.class)
                .hasMessage("Cannot read agent argument 'doc' as java.time.LocalDate.");
    }

    @Test
    void a_blank_text_is_not_converted_to_an_empty_value() {
        assertThatThrownBy(() -> arguments(OrderAgent.class, ""))
                .isInstanceOf(AgentInvocationException.class)
                .hasMessage("Cannot read agent argument 'doc' as java.util.UUID.");
        assertThatThrownBy(() -> arguments(LinkAgent.class, " "))
                .isInstanceOf(AgentInvocationException.class)
                .hasMessage("Cannot read agent argument 'doc' as java.net.URI.");
    }

    @Test
    void a_text_is_not_converted_to_a_jdk_type_that_accepts_any_text() {
        assertThatThrownBy(() -> arguments(TimeZoneAgent.class, "Europe/Londn"))
                .isInstanceOf(AgentInvocationException.class)
                .hasMessageContaining("Cannot read agent argument 'doc' as java.util.TimeZone");
    }

    @Test
    void a_text_that_is_not_json_is_not_passed_to_the_constructor_of_another_type() {
        assertThatThrownBy(() -> arguments(TitleAgent.class, "{\"text\": "))
                .isInstanceOf(AgentInvocationException.class)
                .hasMessageContaining("Cannot read agent argument 'doc' as " + Title.class.getName())
                .hasMessageContaining("@JsonCreator");
    }

    public static class Booker {
        @Agent(description = "books a date", outputKey = "booking")
        public String book(@V("date") LocalDate date) {
            return "booked " + date;
        }
    }

    @Test
    void an_agent_with_a_date_argument_can_be_invoked_with_a_plain_text() {
        UntypedAgent agent = AgenticServices.sequenceBuilder()
                .subAgents(new Booker())
                .outputKey("booking")
                .build();

        assertThat(agent.invoke(Map.of("date", "2026-12-24"))).isEqualTo("booked 2026-12-24");
    }

    @Test
    void the_error_handler_can_fix_an_argument_that_cannot_be_converted_and_retry() {
        AtomicReference<AgentInvocationException> failure = new AtomicReference<>();
        UntypedAgent agent = AgenticServices.sequenceBuilder()
                .subAgents(new Tagger())
                .errorHandler(errorContext -> {
                    if (errorContext.agentName().equals("tag")
                            && failure.compareAndSet(null, errorContext.exception())) {
                        errorContext.agenticScope().writeState("tags", List.of("urgent", "legal"));
                        return ErrorRecoveryResult.retry();
                    }
                    return ErrorRecoveryResult.throwException();
                })
                .outputKey("tagged")
                .build();

        assertThat(agent.invoke(Map.of("tags", List.of(Map.of("name", "urgent")))))
                .isEqualTo("tagged [urgent, legal]");
        assertThat(failure.get()).hasMessageContaining("Cannot read agent argument 'tags'");
    }

    @Test
    void the_error_handler_can_replace_the_result_of_an_agent_whose_argument_cannot_be_converted() {
        UntypedAgent agent = AgenticServices.sequenceBuilder()
                .subAgents(new Tagger())
                .errorHandler(errorContext -> ErrorRecoveryResult.result("not tagged"))
                .outputKey("tagged")
                .build();

        assertThat(agent.invoke(Map.of("tags", List.of(Map.of("name", "urgent")))))
                .isEqualTo("not tagged");
    }

    @Test
    void an_argument_that_cannot_be_converted_fails_the_invocation_without_an_error_handler() {
        UntypedAgent agent = AgenticServices.sequenceBuilder()
                .subAgents(new Tagger())
                .outputKey("tagged")
                .build();

        assertThatThrownBy(() -> agent.invoke(Map.of("tags", List.of(Map.of("name", "urgent")))))
                .isInstanceOf(AgentInvocationException.class)
                .hasMessageContaining("Cannot read agent argument 'tags'");
    }

    @Test
    void a_number_from_the_planner_is_converted_to_a_big_decimal_argument() {
        assertThat(arguments(PaymentAgent.class, 12)).isEqualTo(new BigDecimal("12"));
        assertThat(arguments(PaymentAgent.class, 12.5)).isEqualTo(new BigDecimal("12.5"));
        assertThat(arguments(PaymentAgent.class, 0.1)).isEqualTo(new BigDecimal("0.1"));
        assertThat(arguments(PaymentAgent.class, new BigInteger("123456789012345678901234567890")))
                .isEqualTo(new BigDecimal("123456789012345678901234567890"));
    }

    @Test
    void a_number_from_the_planner_is_converted_to_a_big_integer_argument() {
        assertThat(arguments(CountingAgent.class, 12)).isEqualTo(BigInteger.valueOf(12));
        assertThat(arguments(CountingAgent.class, 12L)).isEqualTo(BigInteger.valueOf(12));
        assertThat(arguments(CountingAgent.class, new BigDecimal("123456789012345678901234567890")))
                .isEqualTo(new BigInteger("123456789012345678901234567890"));
    }

    @Test
    void a_string_from_the_planner_is_converted_to_a_big_number_argument() {
        assertThat(arguments(PaymentAgent.class, "12.5")).isEqualTo(new BigDecimal("12.5"));
        assertThat(arguments(CountingAgent.class, "12")).isEqualTo(BigInteger.valueOf(12));
    }

    public static class Payer {
        @Agent(description = "pays an amount", outputKey = "receipt")
        public String pay(@V("amount") BigDecimal amount) {
            return "paid " + amount.toPlainString();
        }
    }

    @Test
    void an_agent_with_a_big_decimal_argument_can_be_invoked_with_a_number() {
        UntypedAgent agent = AgenticServices.sequenceBuilder()
                .subAgents(new Payer())
                .outputKey("receipt")
                .build();

        assertThat(agent.invoke(Map.of("amount", 12.5))).isEqualTo("paid 12.5");
    }

    @Test
    void a_type_the_planner_cannot_build_names_the_argument_and_the_remedy() {
        assertThatThrownBy(() -> arguments(RegistrationAgent.class, Map.of("author", "Mario")))
                .isInstanceOf(AgentInvocationException.class)
                .hasMessageContaining("doc")
                .hasMessageContaining(NotConstructible.class.getName())
                .hasMessageContaining("@JsonCreator")
                .hasMessageContaining("record");
    }

    @Test
    void the_message_does_not_repeat_what_the_model_sent() {
        assertThatThrownBy(() -> arguments(RegistrationAgent.class, Map.of("author", "some-sensitive-value")))
                .hasMessageNotContaining("some-sensitive-value");
    }

    @Test
    void a_record_argument_is_built_from_the_planners_map() {
        Object argument = arguments(RecordAgent.class, Map.of("author", "Mario", "amountInUSD", 100.0));

        assertThat(argument).isInstanceOf(Constructible.class);
        assertThat(((Constructible) argument).author()).isEqualTo("Mario");
    }

    private static Object arguments(Class<?> agentClass, Object plannerValue) {
        DefaultAgenticScope scope = new AgenticScopeRegistry("test-agent").create("test-memory");
        scope.writeState("doc", plannerValue);
        Method method = agentClass.getDeclaredMethods()[0];
        return AgentUtil.agentInvocationArguments(scope, method).positionalArgs()[0];
    }
}
