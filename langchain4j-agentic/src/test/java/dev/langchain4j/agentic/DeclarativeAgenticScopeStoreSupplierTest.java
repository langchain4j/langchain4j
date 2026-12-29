package dev.langchain4j.agentic;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.agentic.AgenticServices.AgentConfigurator;
import dev.langchain4j.agentic.declarative.A2AClientAgent;
import dev.langchain4j.agentic.declarative.ActivationCondition;
import dev.langchain4j.agentic.declarative.AgenticScopeStoreSupplier;
import dev.langchain4j.agentic.declarative.ConditionalAgent;
import dev.langchain4j.agentic.declarative.DeclarativeUtil;
import dev.langchain4j.agentic.declarative.HumanInTheLoop;
import dev.langchain4j.agentic.declarative.LoopAgent;
import dev.langchain4j.agentic.declarative.McpClientAgent;
import dev.langchain4j.agentic.declarative.McpClientSupplier;
import dev.langchain4j.agentic.declarative.ParallelAgent;
import dev.langchain4j.agentic.declarative.ParallelMapperAgent;
import dev.langchain4j.agentic.declarative.PlannerAgent;
import dev.langchain4j.agentic.declarative.PlannerSupplier;
import dev.langchain4j.agentic.declarative.RegistryAgent;
import dev.langchain4j.agentic.declarative.SequenceAgent;
import dev.langchain4j.agentic.declarative.SupervisorAgent;
import dev.langchain4j.agentic.declarative.SupplierParameterResolver;
import dev.langchain4j.agentic.planner.AgenticSystemConfigurationException;
import dev.langchain4j.agentic.planner.Planner;
import dev.langchain4j.agentic.scope.AgenticScope;
import dev.langchain4j.agentic.scope.AgenticScopeAccess;
import dev.langchain4j.agentic.scope.AgenticScopeCheckpoint;
import dev.langchain4j.agentic.scope.AgenticScopeCheckpoint.Event;
import dev.langchain4j.agentic.scope.AgenticScopeKey;
import dev.langchain4j.agentic.scope.AgenticScopePersister;
import dev.langchain4j.agentic.scope.AgenticScopeStore;
import dev.langchain4j.agentic.scope.InMemoryAgenticScopeStore;
import dev.langchain4j.agentic.workflow.impl.SequentialPlanner;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.UserMessage;
import dev.langchain4j.service.V;
import dev.langchain4j.service.decision.Decide;
import dev.langchain4j.test.mock.MockChatModel;
import java.util.List;
import java.util.Locale;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Tests that a declarative agentic system persists its {@link AgenticScope}s in the store returned by its
 * {@link AgenticScopeStoreSupplier} method, as when that store is set on its builder.
 */
class DeclarativeAgenticScopeStoreSupplierTest {

    /** The store returned by the suppliers of these tests, another one for each test. */
    static AgenticScopeStore supplied;

    @BeforeEach
    void newStore() {
        supplied = new InMemoryAgenticScopeStore();
    }

    @AfterEach
    void resetGlobalState() {
        AgenticScopePersister.setStore(null);
        DeclarativeUtil.getSupplierParameterResolvers().clear();
    }

    private static ChatModel model() {
        return MockChatModel.thatResponds("""
                        {"agentName": "done", "arguments": {"response": "nothing to do"}}
                        """)
                .thenRepeats();
    }

    private static AgenticScopeKey key(Class<?> agentType) {
        return new AgenticScopeKey(agentType.getName(), "m1");
    }

    public static class Shouter {

        @Agent(outputKey = "shouted", description = "shouts")
        public static String shout(@V("input") String input) {
            return input.toUpperCase(Locale.ROOT);
        }
    }

    /** The method of the systems of these tests, which differ in how they orchestrate the shouter. */
    public interface Shouting extends AgenticScopeAccess {

        Object run(@MemoryId String memoryId, @V("input") String input);

        @AgenticScopeStoreSupplier
        static AgenticScopeStore store() {
            return supplied;
        }
    }

    public interface ShoutingSequence extends Shouting {

        @Override
        @SequenceAgent(outputKey = "shouted", subAgents = Shouter.class)
        Object run(@MemoryId String memoryId, @V("input") String input);
    }

    public interface ShoutingLoop extends Shouting {

        @Override
        @LoopAgent(outputKey = "shouted", maxIterations = 1, subAgents = Shouter.class)
        Object run(@MemoryId String memoryId, @V("input") String input);
    }

    public interface ShoutingParallel extends Shouting {

        @Override
        @ParallelAgent(outputKey = "shouted", subAgents = Shouter.class)
        Object run(@MemoryId String memoryId, @V("input") String input);
    }

    public interface ShoutingRouter extends Shouting {

        @Override
        @ConditionalAgent(outputKey = "shouted", subAgents = Shouter.class)
        Object run(@MemoryId String memoryId, @V("input") String input);

        @ActivationCondition(Shouter.class)
        static boolean always() {
            return true;
        }
    }

    public interface ShoutingPlanner extends Shouting {

        @Override
        @PlannerAgent(outputKey = "shouted", subAgents = Shouter.class)
        Object run(@MemoryId String memoryId, @V("input") String input);

        @PlannerSupplier
        static Planner planner() {
            return new SequentialPlanner();
        }
    }

    public interface ShoutingSupervisor extends Shouting {

        @Override
        @SupervisorAgent(outputKey = "shouted", subAgents = Shouter.class)
        Object run(@MemoryId String memoryId, @V("request") String input);
    }

    public interface ShoutingMapper extends AgenticScopeAccess {

        @ParallelMapperAgent(outputKey = "allShouted", itemsProvider = "items", subAgent = Shouter.class)
        List<String> run(@MemoryId String memoryId, @V("items") List<String> items);

        @AgenticScopeStoreSupplier
        static AgenticScopeStore store() {
            return supplied;
        }
    }

    @ParameterizedTest
    @ValueSource(
            classes = {
                ShoutingSequence.class,
                ShoutingLoop.class,
                ShoutingParallel.class,
                ShoutingRouter.class,
                ShoutingPlanner.class,
                ShoutingSupervisor.class
            })
    void supplied_store_persists_the_scopes_of_every_kind_of_agentic_system(Class<? extends Shouting> type) {
        JsonInMemoryAgenticScopeStore globalStore = new JsonInMemoryAgenticScopeStore();
        AgenticScopePersister.setStore(globalStore);

        AgenticServices.createAgenticSystem(type, model()).run("m1", "hello");

        assertThat(supplied.getAllKeys()).containsExactly(key(type));
        assertThat(globalStore.getAllKeys()).isEmpty();
    }

    @Test
    void supplied_store_persists_the_scopes_of_a_parallel_mapper() {
        assertThat(AgenticServices.createAgenticSystem(ShoutingMapper.class, model())
                        .run("m1", List.of("a", "b")))
                .containsExactly("A", "B");

        assertThat(supplied.getAllKeys()).containsExactly(key(ShoutingMapper.class));
    }

    @Test
    void supplied_store_keeping_checkpoints_gives_the_scopes_a_history() {
        ShoutingSequence system = AgenticServices.createAgenticSystem(ShoutingSequence.class, model());
        system.run("m1", "one");
        AgenticScope scope = system.getAgenticScope("m1");
        AgenticScopeCheckpoint endOfTheFirstCall =
                scope.checkpoints().get(0);
        assertThat(endOfTheFirstCall.event()).isEqualTo(Event.CALL_ENDED);
        system.run("m1", "two");
        assertThat(scope.readState("shouted")).isEqualTo("TWO");

        scope.rollback(endOfTheFirstCall.id());

        assertThat(scope.readState("shouted")).isEqualTo("ONE");
    }

    @Test
    void system_whose_supplier_returns_no_store_uses_the_global_one() {
        supplied = null;
        JsonInMemoryAgenticScopeStore globalStore = new JsonInMemoryAgenticScopeStore();
        AgenticScopePersister.setStore(globalStore);

        AgenticServices.createAgenticSystem(ShoutingSequence.class, model()).run("m1", "hello");

        assertThat(globalStore.getAllKeys()).containsExactly(key(ShoutingSequence.class));
    }

    @Test
    void builder_of_a_type_with_a_supplier_uses_it_unless_it_is_given_another_store() {
        ShoutingSequence withTheSupplier = AgenticServices.sequenceBuilder(ShoutingSequence.class)
                .subAgents(new Shouter())
                .build();
        withTheSupplier.run("m1", "hello");
        assertThat(supplied.getAllKeys()).containsExactly(key(ShoutingSequence.class));

        AgenticScopeStore suppliedToTheSecond = new InMemoryAgenticScopeStore();
        supplied = suppliedToTheSecond;
        InMemoryAgenticScopeStore given = new InMemoryAgenticScopeStore();
        ShoutingSequence withAnotherStore = AgenticServices.sequenceBuilder(ShoutingSequence.class)
                .subAgents(new Shouter())
                .agenticScopeStore(given)
                .build();
        withAnotherStore.run("m1", "hello");
        assertThat(given.getAllKeys()).containsExactly(key(ShoutingSequence.class));
        assertThat(suppliedToTheSecond.getAllKeys()).isEmpty();
    }

    @Test
    void configurator_is_applied_after_the_supplier_so_its_store_replaces_the_supplied_one() {
        InMemoryAgenticScopeStore configured = new InMemoryAgenticScopeStore();
        AgentConfigurator configurator = AgentConfigurator.builder()
                .configurator(context -> {
                    if (context.agenticService() != null) {
                        context.agenticService().agenticScopeStore(configured);
                    }
                })
                .build();

        AgenticServices.createAgenticSystem(ShoutingSequence.class, model(), configurator)
                .run("m1", "hello");

        assertThat(configured.getAllKeys()).containsExactly(key(ShoutingSequence.class));
        assertThat(supplied.getAllKeys()).isEmpty();
    }

    /** A system without a store that has one with a store, the shouting sequence, as its subagent. */
    public interface Wrapping extends AgenticScopeAccess {

        @SequenceAgent(outputKey = "shouted", subAgents = ShoutingSequence.class)
        String wrap(@MemoryId String memoryId, @V("input") String input);
    }

    @Test
    void supplier_of_a_nested_system_is_not_used_while_it_is_nested() {
        JsonInMemoryAgenticScopeStore globalStore = new JsonInMemoryAgenticScopeStore();
        AgenticScopePersister.setStore(globalStore);

        assertThat(AgenticServices.createAgenticSystem(Wrapping.class, model()).wrap("m1", "hello"))
                .isEqualTo("HELLO");

        assertThat(globalStore.getAllKeys()).containsExactly(key(Wrapping.class));
        assertThat(supplied.getAllKeys()).isEmpty();
    }

    // ── Parameters and helper objects ──

    public interface WithAParameter extends AgenticScopeAccess {

        @SequenceAgent(outputKey = "shouted", subAgents = Shouter.class)
        String run(@MemoryId String memoryId, @V("input") String input);

        @AgenticScopeStoreSupplier
        static AgenticScopeStore store(InMemoryAgenticScopeStore managedByAContainer) {
            return managedByAContainer;
        }
    }

    @Test
    void store_of_a_container_is_given_to_the_supplier_by_a_parameter_resolver() {
        DeclarativeUtil.addSupplierParameterResolver(new SupplierParameterResolver() {
            @Override
            public boolean supports(Context context) {
                return context.parameter().getType() == InMemoryAgenticScopeStore.class;
            }

            @Override
            public Object resolve(Context context) {
                return supplied;
            }
        });

        AgenticServices.createAgenticSystem(WithAParameter.class, model()).run("m1", "hello");

        assertThat(supplied.getAllKeys()).containsExactly(key(WithAParameter.class));
    }

    @Test
    void parameter_that_no_resolver_supports_is_rejected() {
        assertThatThrownBy(() -> AgenticServices.createAgenticSystem(WithAParameter.class, model()))
                .isInstanceOf(AgenticSystemConfigurationException.class)
                .hasMessageContaining("store");
    }

    public interface WithoutASupplier extends AgenticScopeAccess {

        @SequenceAgent(outputKey = "shouted", subAgents = Shouter.class)
        String run(@MemoryId String memoryId, @V("input") String input);
    }

    public static class StoreHelper {

        private final AgenticScopeStore store;

        StoreHelper(AgenticScopeStore store) {
            this.store = store;
        }

        @AgenticScopeStoreSupplier
        AgenticScopeStore store() {
            return store;
        }
    }

    @Test
    void supplier_can_be_declared_by_a_helper_object() {
        AgentConfigurator configurator = AgentConfigurator.builder()
                .helperObjectsResolver(
                        type -> type == WithoutASupplier.class ? List.of(new StoreHelper(supplied)) : List.of())
                .build();

        AgenticServices.createAgenticSystem(WithoutASupplier.class, model(), configurator)
                .run("m1", "hello");

        assertThat(supplied.getAllKeys()).containsExactly(key(WithoutASupplier.class));
    }

    // ── Suppliers that are rejected ──

    public interface WithTheWrongType {

        @SequenceAgent(outputKey = "shouted", subAgents = Shouter.class)
        String run(@MemoryId String memoryId, @V("input") String input);

        @AgenticScopeStoreSupplier
        static String store() {
            return "store";
        }
    }

    @Test
    void supplier_returning_another_type_is_rejected() {
        assertThatThrownBy(() -> AgenticServices.createAgenticSystem(WithTheWrongType.class, model()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("must return " + AgenticScopeStore.class.getName());
    }

    public interface AiAgentWithAStore {

        @UserMessage("{{input}}")
        @Agent(outputKey = "answer")
        String answer(@V("input") String input);

        @AgenticScopeStoreSupplier
        static AgenticScopeStore store() {
            return supplied;
        }
    }

    public interface DecisionAgentWithAStore {

        @Decide("Is it urgent?")
        @Agent(outputKey = "urgent")
        boolean isUrgent(@V("input") String input);

        @AgenticScopeStoreSupplier
        static AgenticScopeStore store() {
            return supplied;
        }
    }

    public static class NonAiAgentWithAStore {

        @Agent(outputKey = "answer")
        public static String answer(@V("input") String input) {
            return input;
        }

        @AgenticScopeStoreSupplier
        static AgenticScopeStore store() {
            return supplied;
        }
    }

    public static class HumanWithAStore {

        @HumanInTheLoop(outputKey = "answer")
        public static String answer(@V("input") String input) {
            return input;
        }

        @AgenticScopeStoreSupplier
        static AgenticScopeStore store() {
            return supplied;
        }
    }

    public interface A2AClientWithAStore {

        @A2AClientAgent(a2aServerUrl = "http://localhost:8080", outputKey = "answer")
        String answer(@V("input") String input);

        @AgenticScopeStoreSupplier
        static AgenticScopeStore store() {
            return supplied;
        }
    }

    public interface McpClientWithAStore {

        @McpClientAgent(toolName = "answer", outputKey = "answer")
        String answer(@V("input") String input);

        @McpClientSupplier
        static Object mcpClient() {
            return new Object();
        }

        @AgenticScopeStoreSupplier
        static AgenticScopeStore store() {
            return supplied;
        }
    }

    public interface SequenceOfAnA2AClient {

        @SequenceAgent(outputKey = "answer", subAgents = A2AClientWithAStore.class)
        String run(@V("input") String input);
    }

    public interface SequenceOfAnMcpClient {

        @SequenceAgent(outputKey = "answer", subAgents = McpClientWithAStore.class)
        String run(@V("input") String input);
    }

    public interface SequenceOfANonAiAgent {

        @SequenceAgent(outputKey = "answer", subAgents = NonAiAgentWithAStore.class)
        String run(@V("input") String input);
    }

    public interface SequenceOfAHuman {

        @SequenceAgent(outputKey = "answer", subAgents = HumanWithAStore.class)
        String run(@V("input") String input);
    }

    // these agents orchestrate no subagents, so they have no scope of their own and would ignore the supplier

    @ParameterizedTest
    @ValueSource(
            classes = {
                AiAgentWithAStore.class,
                DecisionAgentWithAStore.class,
                SequenceOfANonAiAgent.class,
                SequenceOfAHuman.class,
                A2AClientWithAStore.class,
                McpClientWithAStore.class,
                SequenceOfAnA2AClient.class,
                SequenceOfAnMcpClient.class
            })
    void supplier_on_an_agent_that_orchestrates_no_subagents_is_rejected(Class<?> type) {
        assertRejected(() -> AgenticServices.createAgenticSystem(type, model()));
    }

    @Test
    void supplier_on_an_agent_given_to_a_builder_is_rejected_too() {
        assertRejected(() -> AgenticServices.agentBuilder(AiAgentWithAStore.class));
        assertRejected(() -> AgenticServices.sequenceBuilder().subAgents(new NonAiAgentWithAStore()));
        assertRejected(() -> AgenticServices.sequenceBuilder().subAgents(new HumanWithAStore()));
    }

    public interface RegistryAgentWithAStore {

        @RegistryAgent("greeter")
        String greet(@V("name") String name);

        @AgenticScopeStoreSupplier
        static AgenticScopeStore store() {
            return supplied;
        }
    }

    @Test
    void supplier_on_a_registry_agent_is_rejected() {
        assertThatThrownBy(() -> AgenticServices.sequenceBuilder().subAgents(RegistryAgentWithAStore.class))
                .isInstanceOf(AgenticSystemConfigurationException.class)
                .hasMessageContaining("@AgenticScopeStoreSupplier is not supported on the @RegistryAgent")
                .hasMessageContaining("'greeter'");
    }

    private static void assertRejected(ThrowingCallable creation) {
        assertThatThrownBy(creation)
                .isInstanceOf(AgenticSystemConfigurationException.class)
                .hasMessageContaining("WithAStore declares a method annotated with @AgenticScopeStoreSupplier");
    }
}
