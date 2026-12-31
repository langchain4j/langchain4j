package dev.langchain4j.agentic;

import static dev.langchain4j.agentic.UntypedAgent.MEMORY_ID_KEY;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.agentic.agent.UntypedAgentBuilder;
import dev.langchain4j.agentic.internal.AbstractServiceBuilder;
import dev.langchain4j.agentic.internal.SuspendedResponse;
import dev.langchain4j.agentic.planner.AgenticSystemConfigurationException;
import dev.langchain4j.agentic.workflow.impl.SequentialPlanner;
import dev.langchain4j.agentic.scope.AgenticScope;
import dev.langchain4j.agentic.scope.AgenticScopeAccess;
import dev.langchain4j.agentic.scope.AgenticScopeKey;
import dev.langchain4j.agentic.scope.AgenticScopeStore;
import dev.langchain4j.agentic.scope.AgenticSystemSuspendedException;
import dev.langchain4j.agentic.scope.InMemoryAgenticScopeStore;
import dev.langchain4j.agentic.workflow.SequentialAgentService;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.memory.chat.ChatMemoryProvider;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.V;
import dev.langchain4j.service.memory.ChatMemoryService;
import dev.langchain4j.test.mock.MockChatModel;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * An untyped agent takes its memory id from the entry of its input map under {@link UntypedAgent#MEMORY_ID_KEY}: it
 * selects the scope of an untyped agentic system, and the chat memory of an untyped agent backed by a model.
 */
class UntypedAgentMemoryIdTest {

    /** A typed system whose memory id is in the state under the name of its parameter. */
    public interface NamedIdConversation extends AgenticScopeAccess {

        @Agent
        String ask(@MemoryId @V("user") String user, @V("question") String question);
    }

    /** A typed system whose memory id is in the state under the reserved key. */
    public interface Conversation extends AgenticScopeAccess {

        @Agent
        String ask(@MemoryId String memoryId, @V("question") String question);
    }

    public interface ConversationWithoutMemoryId extends AgenticScopeAccess {

        @Agent
        String ask(@V("question") String question);
    }

    /** The ids that the chat memory provider of a test was asked a chat memory for, in the order of their first use. */
    private final List<Object> chatMemoryIds = new CopyOnWriteArrayList<>();

    private ChatMemoryProvider recordingItsIds() {
        return memoryId -> {
            chatMemoryIds.add(memoryId);
            return MessageWindowChatMemory.withMaxMessages(20);
        };
    }

    /** A model that answers the last question it is asked. */
    private static MockChatModel model() {
        return MockChatModel.thatResponds(request -> AiMessage.from("answer to " + lastUserMessage(request)))
                .thenRepeats();
    }

    private static String lastUserMessage(ChatRequest request) {
        List<ChatMessage> messages = request.messages();
        for (int i = messages.size() - 1; i >= 0; i--) {
            if (messages.get(i) instanceof UserMessage userMessage) {
                return userMessage.singleText();
            }
        }
        return "";
    }

    /** The messages of a request without the system message, as their texts. */
    private static List<String> conversation(ChatRequest request) {
        return request.messages().stream()
                .filter(message -> !(message instanceof SystemMessage))
                .map(message ->
                        message instanceof UserMessage userMessage ? userMessage.singleText() : ((AiMessage) message).text())
                .toList();
    }

    private static UntypedAgentBuilder untypedAssistant(MockChatModel model) {
        return AgenticServices.agentBuilder()
                .chatModel(model)
                .name("assistant")
                .description("Answers a question")
                .userMessage("{{question}}")
                .inputKey(String.class, "question")
                .outputKey("answer");
    }

    /**
     * Sets the supplier of the memory id of the calls that have none, as an integration does: it is a method of the
     * implementation of the builders, not of their interfaces.
     */
    private static <T> SequentialAgentService<T> withDefaultMemoryId(
            SequentialAgentService<T> builder, Supplier<Object> defaultMemoryIdSupplier) {
        ((AbstractServiceBuilder<?, ?>) builder).defaultMemoryIdSupplier(defaultMemoryIdSupplier);
        return builder;
    }

    private static Object countingItsCalls() {
        return AgenticServices.agentAction(scope -> scope.writeState("calls", scope.readState("calls", 0) + 1));
    }

    /** An untyped system without a name, whose result is the number of calls made on its scope. */
    private static UntypedAgent callCounter() {
        return AgenticServices.sequenceBuilder()
                .subAgents(countingItsCalls())
                .outputKey("calls")
                .build();
    }

    private static UntypedAgent callCounter(String name, AgenticScopeStore store) {
        return AgenticServices.sequenceBuilder()
                .name(name)
                .subAgents(countingItsCalls())
                .outputKey("calls")
                .agenticScopeStore(store)
                .build();
    }

    // the scope of an untyped agentic system

    @Test
    void untyped_system_works_on_the_scope_of_the_memory_id_in_its_input() {
        UntypedAgent counter = callCounter();

        assertThat(counter.invoke(Map.of(MEMORY_ID_KEY, "alice"))).isEqualTo(1);
        assertThat(counter.invoke(Map.of(MEMORY_ID_KEY, "alice"))).isEqualTo(2);

        AgenticScope scope = counter.getAgenticScope("alice");
        assertThat(scope.memoryId()).isEqualTo("alice");
        assertThat(scope.readState("calls")).isEqualTo(2);
        // in the state, like the @MemoryId argument of a typed system
        assertThat(scope.readState(MEMORY_ID_KEY)).isEqualTo("alice");
    }

    @Test
    void untyped_system_without_a_memory_id_in_its_input_gets_a_new_scope_for_each_call() {
        UntypedAgent counter = callCounter();

        assertThat(counter.invoke(Map.of())).isEqualTo(1);
        assertThat(counter.invoke(Map.of())).isEqualTo(1);
    }

    @Test
    void each_memory_id_has_its_own_scope() {
        UntypedAgent counter = callCounter();

        assertThat(counter.invoke(Map.of(MEMORY_ID_KEY, "alice"))).isEqualTo(1);
        assertThat(counter.invoke(Map.of(MEMORY_ID_KEY, "bob"))).isEqualTo(1);
        assertThat(counter.invoke(Map.of(MEMORY_ID_KEY, "alice"))).isEqualTo(2);

        assertThat(counter.getAgenticScope("bob").readState("calls")).isEqualTo(1);
    }

    @Test
    void memory_id_in_the_input_wins_over_the_default_memory_id_supplier() {
        UntypedAgent counter = withDefaultMemoryId(
                        AgenticServices.sequenceBuilder()
                                .subAgents(countingItsCalls())
                                .outputKey("calls"),
                        () -> "from the supplier")
                .build();

        assertThat(counter.invoke(Map.of(MEMORY_ID_KEY, "alice"))).isEqualTo(1);
        assertThat(counter.getAgenticScope("from the supplier")).isNull();

        // the supplier still gives the id of a call without one
        assertThat(counter.invoke(Map.of())).isEqualTo(1);
        assertThat(counter.invoke(Map.of())).isEqualTo(2);
        assertThat(counter.getAgenticScope("from the supplier").readState("calls"))
                .isEqualTo(2);
        assertThat(counter.getAgenticScope("alice").readState("calls")).isEqualTo(1);
    }

    @Test
    void invoke_with_agentic_scope_takes_the_memory_id_from_the_input_too() {
        UntypedAgent counter = callCounter();

        AgenticScope first =
                counter.invokeWithAgenticScope(Map.of(MEMORY_ID_KEY, "alice")).agenticScope();
        AgenticScope second =
                counter.invokeWithAgenticScope(Map.of(MEMORY_ID_KEY, "alice")).agenticScope();

        assertThat(second).isSameAs(first);
        assertThat(second.memoryId()).isEqualTo("alice");
        assertThat(second.readState("calls")).isEqualTo(2);
    }

    @Test
    // on a thread of its own, since the one waiting for a human cannot be interrupted
    @Timeout(value = 20, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void suspended_untyped_system_resumes_when_called_again_with_the_same_memory_id() {
        List<String> invoked = new CopyOnWriteArrayList<>();
        UntypedAgent workflow = AgenticServices.sequenceBuilder()
                .subAgents(
                        AgenticServices.agentAction(scope -> invoked.add("before")),
                        AgenticServices.humanInTheLoopBuilder()
                                .description("Approves the draft")
                                .outputKey("answer")
                                .responseProvider(scope -> {
                                    invoked.add("ask");
                                    return new SuspendedResponse<>("approve?");
                                })
                                .build(),
                        AgenticServices.agentAction(scope -> invoked.add("after")))
                .outputKey("answer")
                .build();
        Map<String, Object> input = Map.of(MEMORY_ID_KEY, "alice", "input", "in");

        assertThatThrownBy(() -> workflow.invoke(input)).isInstanceOf(AgenticSystemSuspendedException.class);
        AgenticScope scope = workflow.getAgenticScope("alice");
        assertThat(scope.pendingResponseIds()).hasSize(1);
        scope.completePendingResponse(scope.pendingResponseIds().iterator().next(), "yes");

        assertThat(workflow.invoke(input)).isEqualTo("yes");
        assertThat(invoked).containsExactly("before", "ask", "after");
    }

    /** The input of a caller that lost the id of its user, like a lookup that found none. */
    private static Map<String, Object> inputWithANullMemoryId() {
        Map<String, Object> input = new HashMap<>();
        input.put(MEMORY_ID_KEY, null);
        input.put("question", "one");
        return input;
    }

    @Test
    void null_memory_id_in_the_input_of_an_untyped_system_is_refused() {
        InMemoryAgenticScopeStore store = new InMemoryAgenticScopeStore();
        UntypedAgent counter = callCounter("counter", store);
        UntypedAgent withASupplier = withDefaultMemoryId(
                        AgenticServices.sequenceBuilder()
                                .name("supplied")
                                .subAgents(countingItsCalls())
                                .outputKey("calls")
                                .agenticScopeStore(store),
                        () -> "from the supplier")
                .build();

        assertThatThrownBy(() -> counter.invoke(inputWithANullMemoryId()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(MEMORY_ID_KEY)
                .hasMessageContaining("must not be null");
        assertThatThrownBy(() -> counter.invokeWithAgenticScope(inputWithANullMemoryId()))
                .isInstanceOf(IllegalArgumentException.class);
        // a null memory id is not a call without one: the supplier does not give it another
        assertThatThrownBy(() -> withASupplier.invoke(inputWithANullMemoryId()))
                .isInstanceOf(IllegalArgumentException.class);

        assertThat(store.getAllKeys()).isEmpty();
        assertThat(withASupplier.getAgenticScope("from the supplier")).isNull();
    }

    // the chat memory of an untyped agent backed by a model

    @Test
    void null_memory_id_in_the_input_of_an_untyped_agent_invoked_directly_is_refused() {
        MockChatModel model = model();
        UntypedAgent assistant =
                untypedAssistant(model).chatMemoryProvider(recordingItsIds()).build();

        // as for a null argument of the @MemoryId parameter of a typed agent, under the exception of the agent
        assertThatThrownBy(() -> assistant.invoke(inputWithANullMemoryId()))
                .hasRootCauseInstanceOf(IllegalArgumentException.class)
                .hasStackTraceContaining("must not be null");

        // not even the chat memory shared by the invocations without a memory id was used
        assertThat(chatMemoryIds).isEmpty();
        assertThat(model.requests()).isEmpty();
    }

    @Test
    void untyped_agent_invoked_directly_has_a_chat_memory_for_each_memory_id() {
        MockChatModel model = model();
        UntypedAgent assistant =
                untypedAssistant(model).chatMemoryProvider(recordingItsIds()).build();

        assistant.invoke(Map.of(MEMORY_ID_KEY, "alice", "question", "one"));
        assistant.invoke(Map.of(MEMORY_ID_KEY, "bob", "question", "two"));
        assertThat(conversation(model.lastRequest())).containsExactly("two");
        assistant.invoke(Map.of(MEMORY_ID_KEY, "alice", "question", "three"));

        assertThat(conversation(model.lastRequest())).containsExactly("one", "answer to one", "three");
        assertThat(chatMemoryIds).containsExactly("alice", "bob");
    }

    @Test
    void untyped_agent_invoked_directly_without_a_memory_id_uses_the_default_chat_memory() {
        MockChatModel model = model();
        UntypedAgent assistant =
                untypedAssistant(model).chatMemoryProvider(recordingItsIds()).build();

        assistant.invoke(Map.of("question", "one"));
        assistant.invoke(Map.of("question", "two"));

        assertThat(conversation(model.lastRequest())).containsExactly("one", "answer to one", "two");
        assertThat(chatMemoryIds).containsExactly(ChatMemoryService.DEFAULT);
    }

    @Test
    void untyped_subagent_has_a_chat_memory_for_each_memory_id_of_a_system_naming_its_memory_id_parameter() {
        MockChatModel model = model();
        NamedIdConversation conversation = AgenticServices.sequenceBuilder(NamedIdConversation.class)
                .subAgents(untypedAssistant(model)
                        .chatMemoryProvider(recordingItsIds())
                        .build())
                .outputKey("answer")
                .build();

        conversation.ask("alice", "one");
        conversation.ask("bob", "two");
        assertThat(conversation(model.lastRequest())).containsExactly("two");
        conversation.ask("alice", "three");

        assertThat(conversation(model.lastRequest())).containsExactly("one", "answer to one", "three");
        assertThat(chatMemoryIds).containsExactly("alice", "bob");
        // given to the agent with its input, without being written to the state
        assertThat(conversation.getAgenticScope("alice").state()).doesNotContainKey(MEMORY_ID_KEY);
    }

    @Test
    void untyped_subagent_has_a_chat_memory_for_each_memory_id_given_by_the_default_memory_id_supplier() {
        MockChatModel model = model();
        AtomicReference<Object> currentUser = new AtomicReference<>("alice");
        ConversationWithoutMemoryId conversation = withDefaultMemoryId(
                        AgenticServices.sequenceBuilder(ConversationWithoutMemoryId.class)
                                .subAgents(untypedAssistant(model)
                                        .chatMemoryProvider(recordingItsIds())
                                        .build())
                                .outputKey("answer"),
                        currentUser::get)
                .build();

        conversation.ask("one");
        currentUser.set("bob");
        conversation.ask("two");
        assertThat(conversation(model.lastRequest())).containsExactly("two");
        currentUser.set("alice");
        conversation.ask("three");

        assertThat(conversation(model.lastRequest())).containsExactly("one", "answer to one", "three");
        assertThat(chatMemoryIds).containsExactly("alice", "bob");
    }

    @Test
    void untyped_subagent_of_a_stateless_system_keeps_one_chat_memory_for_all_the_calls() {
        MockChatModel model = model();
        ConversationWithoutMemoryId conversation = AgenticServices.sequenceBuilder(ConversationWithoutMemoryId.class)
                .subAgents(untypedAssistant(model)
                        .chatMemoryProvider(recordingItsIds())
                        .build())
                .outputKey("answer")
                .build();

        conversation.ask("one");
        conversation.ask("two");

        assertThat(conversation(model.lastRequest())).containsExactly("one", "answer to one", "two");
        assertThat(chatMemoryIds).containsExactly(ChatMemoryService.DEFAULT);
    }

    @Test
    void agent_writing_the_memory_id_key_does_not_change_the_chat_memory_of_an_untyped_subagent() {
        MockChatModel model = model();
        Conversation conversation = AgenticServices.sequenceBuilder(Conversation.class)
                .subAgents(
                        AgenticServices.agentAction(scope -> scope.writeState(MEMORY_ID_KEY, "mallory")),
                        untypedAssistant(model)
                                .chatMemoryProvider(recordingItsIds())
                                .build())
                .outputKey("answer")
                .build();

        conversation.ask("alice", "one");
        conversation.ask("alice", "two");

        assertThat(conversation(model.lastRequest())).containsExactly("one", "answer to one", "two");
        assertThat(chatMemoryIds).containsExactly("alice");
    }

    @Test
    void agent_writing_the_memory_id_key_does_not_give_a_memory_id_to_an_untyped_subagent_of_a_stateless_system() {
        MockChatModel model = model();
        ConversationWithoutMemoryId conversation = AgenticServices.sequenceBuilder(ConversationWithoutMemoryId.class)
                .subAgents(
                        AgenticServices.agentAction(scope -> scope.writeState(MEMORY_ID_KEY, "mallory")),
                        untypedAssistant(model)
                                .chatMemoryProvider(recordingItsIds())
                                .build())
                .outputKey("answer")
                .build();

        conversation.ask("one");
        conversation.ask("two");

        assertThat(conversation(model.lastRequest())).containsExactly("one", "answer to one", "two");
        assertThat(chatMemoryIds).containsExactly(ChatMemoryService.DEFAULT);
    }

    @Test
    void memory_id_given_to_an_untyped_agent_without_a_chat_memory_provider_is_not_an_error() {
        MockChatModel model = model();
        UntypedAgent withASingleChatMemory = untypedAssistant(model)
                .chatMemory(MessageWindowChatMemory.withMaxMessages(20))
                .build();
        UntypedAgent withoutChatMemory = untypedAssistant(model)
                .systemMessageProvider(memoryId -> "You talk to " + memoryId)
                .build();

        assertThat(withASingleChatMemory.invoke(Map.of(MEMORY_ID_KEY, "alice", "question", "one")))
                .isEqualTo("answer to one");
        assertThat(withASingleChatMemory.invoke(Map.of(MEMORY_ID_KEY, "bob", "question", "two")))
                .isEqualTo("answer to two");
        // one chat memory, whatever the id
        assertThat(conversation(model.lastRequest())).containsExactly("one", "answer to one", "two");

        assertThat(withoutChatMemory.invoke(Map.of(MEMORY_ID_KEY, "alice", "question", "three")))
                .isEqualTo("answer to three");
        // the id still reaches what is given the memory id of an invocation
        assertThat(model.lastRequest().messages().get(0)).isEqualTo(SystemMessage.from("You talk to alice"));
    }

    @Test
    void nested_untyped_workflow_is_given_the_memory_id_and_runs_on_the_scope_of_its_parent() {
        AtomicReference<Object> memoryIdOfItsScope = new AtomicReference<>();
        NamedIdConversation conversation = AgenticServices.sequenceBuilder(NamedIdConversation.class)
                .subAgents(AgenticServices.sequenceBuilder()
                        .name("nested")
                        .subAgents(AgenticServices.agentAction(scope -> {
                            memoryIdOfItsScope.set(scope.memoryId());
                            scope.writeState("answer", "done");
                        }))
                        .outputKey("answer")
                        .build())
                .outputKey("answer")
                .build();

        conversation.ask("alice", "one");

        AgenticScope scope = conversation.getAgenticScope("alice");
        assertThat(scope.agentInvocations("nested").get(0).input()).containsEntry(MEMORY_ID_KEY, "alice");
        assertThat(memoryIdOfItsScope.get()).isEqualTo("alice");
    }

    // the scopes of an untyped agentic system in a store

    @Test
    void untyped_systems_with_names_of_their_own_keep_separate_scopes_in_the_store_they_share() {
        InMemoryAgenticScopeStore store = new InMemoryAgenticScopeStore();
        UntypedAgent first = callCounter("first", store);
        UntypedAgent second = callCounter("second", store);

        assertThat(first.invoke(Map.of(MEMORY_ID_KEY, "alice"))).isEqualTo(1);
        assertThat(first.invoke(Map.of(MEMORY_ID_KEY, "alice"))).isEqualTo(2);
        assertThat(second.invoke(Map.of(MEMORY_ID_KEY, "alice"))).isEqualTo(1);

        assertThat(store.getAllKeys())
                .containsExactlyInAnyOrder(
                        new AgenticScopeKey("first", "alice"), new AgenticScopeKey("second", "alice"));
    }

    @Test
    void untyped_system_built_again_with_the_same_name_finds_its_scope_in_the_store() {
        InMemoryAgenticScopeStore store = new InMemoryAgenticScopeStore();

        assertThat(callCounter("counter", store).invoke(Map.of(MEMORY_ID_KEY, "alice")))
                .isEqualTo(1);
        assertThat(callCounter("counter", store).invoke(Map.of(MEMORY_ID_KEY, "alice")))
                .isEqualTo(2);
    }

    @Test
    void untyped_system_built_again_with_the_same_name_finds_its_scope_in_a_store_that_serializes_it() {
        JsonInMemoryAgenticScopeStore store = new JsonInMemoryAgenticScopeStore();

        assertThat(callCounter("counter", store).invoke(Map.of(MEMORY_ID_KEY, "alice")))
                .isEqualTo(1);
        UntypedAgent rebuilt = callCounter("counter", store);
        assertThat(rebuilt.invoke(Map.of(MEMORY_ID_KEY, "alice"))).isEqualTo(2);

        AgenticScope scope = rebuilt.getAgenticScope("alice");
        assertThat(scope.memoryId()).isEqualTo("alice");
        assertThat(scope.readState(MEMORY_ID_KEY)).isEqualTo("alice");
    }

    @Test
    void untyped_system_without_a_name_is_refused_when_its_scope_would_be_stored() {
        InMemoryAgenticScopeStore store = new InMemoryAgenticScopeStore();
        UntypedAgent unnamed = AgenticServices.sequenceBuilder()
                .subAgents(countingItsCalls())
                .outputKey("calls")
                .agenticScopeStore(store)
                .build();
        UntypedAgent unnamedWithASupplier = withDefaultMemoryId(
                        AgenticServices.sequenceBuilder()
                                .subAgents(countingItsCalls())
                                .outputKey("calls")
                                .agenticScopeStore(store),
                        () -> "alice")
                .build();

        assertThatThrownBy(() -> unnamed.invoke(Map.of(MEMORY_ID_KEY, "alice")))
                .isInstanceOf(AgenticSystemConfigurationException.class)
                .hasMessageContaining("name(...)")
                .hasMessageContaining("Sequential");
        assertThatThrownBy(() -> unnamedWithASupplier.invoke(Map.of()))
                .isInstanceOf(AgenticSystemConfigurationException.class)
                .hasMessageContaining("name(...)");

        assertThat(store.getAllKeys()).isEmpty();
    }

    @Test
    void untyped_planner_without_a_name_is_refused_when_its_scope_would_be_stored() {
        InMemoryAgenticScopeStore store = new InMemoryAgenticScopeStore();
        UntypedAgent unnamed = AgenticServices.plannerBuilder()
                .subAgents(countingItsCalls())
                .planner(SequentialPlanner::new)
                .outputKey("calls")
                .agenticScopeStore(store)
                .build();

        assertThatThrownBy(() -> unnamed.invoke(Map.of(MEMORY_ID_KEY, "alice")))
                .isInstanceOf(AgenticSystemConfigurationException.class)
                .hasMessageContaining("name(...)");

        assertThat(store.getAllKeys()).isEmpty();
    }

    @Test
    void untyped_system_given_the_default_name_of_its_kind_is_accepted_when_its_scope_is_stored() {
        InMemoryAgenticScopeStore store = new InMemoryAgenticScopeStore();

        assertThat(callCounter("Sequential", store).invoke(Map.of(MEMORY_ID_KEY, "alice")))
                .isEqualTo(1);
        assertThat(callCounter("Sequential", store).invoke(Map.of(MEMORY_ID_KEY, "alice")))
                .isEqualTo(2);
    }

    @Test
    void untyped_system_without_a_name_is_accepted_when_its_scope_is_not_stored() {
        InMemoryAgenticScopeStore store = new InMemoryAgenticScopeStore();
        UntypedAgent withAStore = AgenticServices.sequenceBuilder()
                .subAgents(countingItsCalls())
                .outputKey("calls")
                .agenticScopeStore(store)
                .build();

        // a store, but no memory id: the scope of a stateless call is not kept
        assertThat(withAStore.invoke(Map.of())).isEqualTo(1);
        // a memory id, but no store
        assertThat(callCounter().invoke(Map.of(MEMORY_ID_KEY, "alice"))).isEqualTo(1);
    }
}
