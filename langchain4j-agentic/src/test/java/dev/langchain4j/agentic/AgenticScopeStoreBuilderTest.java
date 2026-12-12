package dev.langchain4j.agentic;

import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.agentic.AgenticServices.AgentConfigurator;
import dev.langchain4j.agentic.declarative.SequenceAgent;
import dev.langchain4j.agentic.scope.AgenticScope;
import dev.langchain4j.agentic.scope.AgenticScopeAccess;
import dev.langchain4j.agentic.scope.AgenticScopeKey;
import dev.langchain4j.agentic.scope.AgenticScopePersister;
import dev.langchain4j.agentic.scope.AgenticScopeStore;
import dev.langchain4j.agentic.workflow.SequentialAgentService;
import dev.langchain4j.agentic.workflow.impl.SequentialPlanner;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.V;
import dev.langchain4j.test.mock.MockChatModel;
import java.util.Locale;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Tests that an agentic system persists its {@link AgenticScope}s in the {@link AgenticScopeStore} set on its
 * builder, in place of the global one of {@link AgenticScopePersister}, and only when it is invoked directly: as a
 * subagent it works on the scope of the root system, persisted in the store of that one.
 */
class AgenticScopeStoreBuilderTest {

    public interface Shouting extends AgenticScopeAccess {

        @Agent
        String shout(@MemoryId String memoryId, @V("input") String input);
    }

    public interface Whispering extends AgenticScopeAccess {

        @Agent
        String whisper(@MemoryId String memoryId, @V("input") String input);
    }

    /** A system having another agentic system, the shouting one, as its subagent. */
    public interface Wrapping extends AgenticScopeAccess {

        @Agent
        String wrap(@MemoryId String memoryId, @V("input") String input);
    }

    public interface Supervising extends AgenticScopeAccess {

        @Agent
        String supervise(@MemoryId String memoryId, @V("request") String request);
    }

    public interface Echo {

        @dev.langchain4j.service.UserMessage("{{input}}")
        @Agent(outputKey = "echoed")
        String echo(@V("input") String input);
    }

    public interface DeclarativeEchoing extends AgenticScopeAccess {

        @SequenceAgent(outputKey = "echoed", subAgents = Echo.class)
        String echo(@MemoryId String memoryId, @V("input") String input);
    }

    /** A declarative system having another declarative system, the echoing one, as its subagent. */
    public interface DeclarativeWrapping extends AgenticScopeAccess {

        @SequenceAgent(outputKey = "echoed", subAgents = DeclarativeEchoing.class)
        String wrap(@MemoryId String memoryId, @V("input") String input);
    }

    public static class Shouter {

        @Agent(outputKey = "shouted")
        public String shout(@V("input") String input) {
            return input.toUpperCase(Locale.ROOT);
        }
    }

    public static class Whisperer {

        @Agent(outputKey = "whispered")
        public String whisper(@V("input") String input) {
            return input.toLowerCase(Locale.ROOT);
        }
    }

    /** Replies with the last user message it receives. */
    static ChatModel echoModel() {
        return MockChatModel.thatResponds(chatRequest -> {
            ChatMessage last = chatRequest.messages().get(chatRequest.messages().size() - 1);
            return AiMessage.from(last instanceof UserMessage userMessage ? userMessage.singleText() : "");
        }).thenRepeats();
    }

    private static Shouting shouting(AgenticScopeStore store) {
        return AgenticServices.sequenceBuilder(Shouting.class)
                .subAgents(new Shouter())
                .outputKey("shouted")
                .agenticScopeStore(store)
                .build();
    }

    private static AgenticScopeKey key(Class<?> agentType, Object memoryId) {
        return new AgenticScopeKey(agentType.getName(), memoryId);
    }

    @AfterEach
    void resetGlobalStore() {
        AgenticScopePersister.setStore(null);
    }

    @Test
    void a_store_set_on_the_builder_persists_the_scopes_of_that_system() {
        JsonInMemoryAgenticScopeStore store = new JsonInMemoryAgenticScopeStore();
        Shouting system = shouting(store);

        assertThat(system.shout("m1", "hello")).isEqualTo("HELLO");

        assertThat(store.getAllKeys()).containsExactly(key(Shouting.class, "m1"));
    }

    @Test
    void the_builder_store_wins_over_the_global_one() {
        JsonInMemoryAgenticScopeStore globalStore = new JsonInMemoryAgenticScopeStore();
        AgenticScopePersister.setStore(globalStore);
        JsonInMemoryAgenticScopeStore store = new JsonInMemoryAgenticScopeStore();
        Shouting system = shouting(store);

        system.shout("m1", "hello");

        assertThat(store.getAllKeys()).containsExactly(key(Shouting.class, "m1"));
        assertThat(globalStore.getAllKeys()).isEmpty();
    }

    @Test
    void a_store_set_back_to_null_leaves_the_system_on_the_global_store() {
        JsonInMemoryAgenticScopeStore store = new JsonInMemoryAgenticScopeStore();
        Shouting system = AgenticServices.sequenceBuilder(Shouting.class)
                .subAgents(new Shouter())
                .outputKey("shouted")
                .agenticScopeStore(store)
                .agenticScopeStore(null)
                .build();
        // the global store is read at the first invocation, not when the system is built
        JsonInMemoryAgenticScopeStore globalStore = new JsonInMemoryAgenticScopeStore();
        AgenticScopePersister.setStore(globalStore);

        system.shout("m1", "hello");

        assertThat(globalStore.getAllKeys()).containsExactly(key(Shouting.class, "m1"));
        assertThat(store.getAllKeys()).isEmpty();
    }

    @Test
    void two_systems_use_their_own_stores() {
        JsonInMemoryAgenticScopeStore shoutingStore = new JsonInMemoryAgenticScopeStore();
        JsonInMemoryAgenticScopeStore whisperingStore = new JsonInMemoryAgenticScopeStore();
        Shouting shouting = shouting(shoutingStore);
        Whispering whispering = AgenticServices.sequenceBuilder(Whispering.class)
                .subAgents(new Whisperer())
                .outputKey("whispered")
                .agenticScopeStore(whisperingStore)
                .build();

        assertThat(shouting.shout("m1", "Hello")).isEqualTo("HELLO");
        assertThat(whispering.whisper("m1", "Hello")).isEqualTo("hello");

        assertThat(shoutingStore.getAllKeys()).containsExactly(key(Shouting.class, "m1"));
        assertThat(whisperingStore.getAllKeys()).containsExactly(key(Whispering.class, "m1"));
    }

    @Test
    void two_systems_of_the_same_type_keep_their_scopes_apart_in_their_own_stores() {
        JsonInMemoryAgenticScopeStore firstStore = new JsonInMemoryAgenticScopeStore();
        JsonInMemoryAgenticScopeStore secondStore = new JsonInMemoryAgenticScopeStore();
        shouting(firstStore).shout("m1", "first");
        shouting(secondStore).shout("m1", "second");

        assertThat(shouting(firstStore).getAgenticScope("m1").readState("shouted"))
                .isEqualTo("FIRST");
        assertThat(shouting(secondStore).getAgenticScope("m1").readState("shouted"))
                .isEqualTo("SECOND");
    }

    @Test
    void the_scope_of_a_stateless_invocation_does_not_stay_in_the_store() {
        JsonInMemoryAgenticScopeStore store = new JsonInMemoryAgenticScopeStore();
        UntypedAgent system = AgenticServices.sequenceBuilder()
                .subAgents(new Shouter())
                .outputKey("shouted")
                .agenticScopeStore(store)
                .build();

        assertThat(system.invoke(Map.of("input", "hello"))).isEqualTo("HELLO");

        assertThat(store.getAllKeys()).isEmpty();
    }

    @Test
    void a_scope_is_deleted_from_the_builder_store() {
        JsonInMemoryAgenticScopeStore globalStore = new JsonInMemoryAgenticScopeStore();
        AgenticScopePersister.setStore(globalStore);
        JsonInMemoryAgenticScopeStore store = new JsonInMemoryAgenticScopeStore();
        Shouting system = shouting(store);
        system.shout("m1", "hello");

        assertThat(system.deleteAgenticScope("m1")).isTrue();

        assertThat(store.getAllKeys()).isEmpty();
        assertThat(globalStore.getAllKeys()).isEmpty();
    }

    @Test
    void the_store_of_a_nested_system_is_used_only_when_it_is_invoked_directly() {
        JsonInMemoryAgenticScopeStore nestedStore = new JsonInMemoryAgenticScopeStore();
        JsonInMemoryAgenticScopeStore rootStore = new JsonInMemoryAgenticScopeStore();
        Shouting nested = shouting(nestedStore);
        Wrapping root = AgenticServices.sequenceBuilder(Wrapping.class)
                .subAgents(nested)
                .outputKey("shouted")
                .agenticScopeStore(rootStore)
                .build();

        assertThat(root.wrap("m1", "hello")).isEqualTo("HELLO");

        assertThat(rootStore.getAllKeys()).containsExactly(key(Wrapping.class, "m1"));
        assertThat(nestedStore.getAllKeys()).isEmpty();

        assertThat(nested.shout("m2", "hi")).isEqualTo("HI");

        assertThat(nestedStore.getAllKeys()).containsExactly(key(Shouting.class, "m2"));
        assertThat(rootStore.getAllKeys()).containsExactly(key(Wrapping.class, "m1"));
    }

    @Test
    void a_scope_is_loaded_again_from_the_builder_store() {
        JsonInMemoryAgenticScopeStore store = new JsonInMemoryAgenticScopeStore();
        shouting(store).shout("m1", "hello");
        // another instance of the agentic system, as after a restart: the scope is only in the store
        Shouting restarted = shouting(store);

        AgenticScope scope = restarted.getAgenticScope("m1");

        assertThat(scope).isNotNull();
        assertThat(scope.readState("shouted")).isEqualTo("HELLO");
        assertThat(store.getLoadedIds()).containsExactly("m1");
    }

    @Test
    void the_planner_builder_takes_a_store() {
        JsonInMemoryAgenticScopeStore store = new JsonInMemoryAgenticScopeStore();
        Shouting system = AgenticServices.plannerBuilder(Shouting.class)
                .subAgents(new Shouter())
                .planner(SequentialPlanner::new)
                .outputKey("shouted")
                .agenticScopeStore(store)
                .build();

        assertThat(system.shout("m1", "hello")).isEqualTo("HELLO");

        assertThat(store.getAllKeys()).containsExactly(key(Shouting.class, "m1"));
    }

    @Test
    void the_supervisor_builder_takes_a_store() {
        JsonInMemoryAgenticScopeStore store = new JsonInMemoryAgenticScopeStore();
        Supervising supervisor = AgenticServices.supervisorBuilder(Supervising.class)
                .chatModel(MockChatModel.thatResponds("""
                        {"agentName": "done", "arguments": {"response": "nothing to do"}}
                        """).thenRepeats())
                .subAgents(new Shouter())
                .agenticScopeStore(store)
                .build();

        supervisor.supervise("m1", "do nothing");

        assertThat(store.getAllKeys()).containsExactly(key(Supervising.class, "m1"));
    }

    @Test
    void a_declarative_system_takes_its_store_from_the_configurator() {
        JsonInMemoryAgenticScopeStore store = new JsonInMemoryAgenticScopeStore();
        AgentConfigurator configurator = AgentConfigurator.builder()
                .configurator(context -> {
                    if (context.agenticService() != null) {
                        context.agenticService().agenticScopeStore(store);
                    }
                })
                .build();
        DeclarativeEchoing system =
                AgenticServices.createAgenticSystem(DeclarativeEchoing.class, echoModel(), configurator);

        assertThat(system.echo("m1", "hello")).isEqualTo("hello");

        assertThat(store.getAllKeys()).containsExactly(key(DeclarativeEchoing.class, "m1"));
    }

    @Test
    void a_store_given_by_the_configurator_to_every_agentic_system_is_used_by_the_root_one_only() {
        JsonInMemoryAgenticScopeStore store = new JsonInMemoryAgenticScopeStore();
        AgentConfigurator configurator = AgentConfigurator.builder()
                .configurator(context -> {
                    if (context.agenticService() != null) {
                        context.agenticService().agenticScopeStore(store);
                    }
                })
                .build();
        DeclarativeWrapping system =
                AgenticServices.createAgenticSystem(DeclarativeWrapping.class, echoModel(), configurator);

        assertThat(system.wrap("m1", "hello")).isEqualTo("hello");

        assertThat(store.getAllKeys()).containsExactly(key(DeclarativeWrapping.class, "m1"));
    }

    @Test
    void the_last_store_set_wins() {
        JsonInMemoryAgenticScopeStore first = new JsonInMemoryAgenticScopeStore();
        JsonInMemoryAgenticScopeStore last = new JsonInMemoryAgenticScopeStore();
        Shouting system = AgenticServices.sequenceBuilder(Shouting.class)
                .subAgents(new Shouter())
                .outputKey("shouted")
                .agenticScopeStore(first)
                .agenticScopeStore(last)
                .build();

        system.shout("m1", "hello");

        assertThat(last.getAllKeys()).containsExactly(key(Shouting.class, "m1"));
        assertThat(first.getAllKeys()).isEmpty();
    }

    @Test
    void a_store_set_on_the_builder_after_build_does_not_reach_the_built_agent() {
        JsonInMemoryAgenticScopeStore storeAtBuild = new JsonInMemoryAgenticScopeStore();
        JsonInMemoryAgenticScopeStore storeAfterBuild = new JsonInMemoryAgenticScopeStore();
        SequentialAgentService<Shouting> builder = AgenticServices.sequenceBuilder(Shouting.class)
                .subAgents(new Shouter())
                .outputKey("shouted")
                .agenticScopeStore(storeAtBuild);
        Shouting system = builder.build();
        builder.agenticScopeStore(storeAfterBuild);

        system.shout("m1", "hello");

        assertThat(storeAtBuild.getAllKeys()).containsExactly(key(Shouting.class, "m1"));
        assertThat(storeAfterBuild.getAllKeys()).isEmpty();
    }
}
