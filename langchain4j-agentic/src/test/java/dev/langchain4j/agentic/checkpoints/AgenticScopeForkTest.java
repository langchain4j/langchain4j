package dev.langchain4j.agentic.checkpoints;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import dev.langchain4j.agentic.Agent;
import dev.langchain4j.agentic.AgenticServices;
import dev.langchain4j.agentic.JsonInMemoryAgenticScopeStore;
import dev.langchain4j.agentic.UntypedAgent;
import dev.langchain4j.agentic.internal.SuspendedResponse;
import dev.langchain4j.agentic.observability.AgentListener;
import dev.langchain4j.agentic.scope.AgenticScope;
import dev.langchain4j.agentic.scope.AgenticScopeAccess;
import dev.langchain4j.agentic.scope.AgenticScopeCheckpoint;
import dev.langchain4j.agentic.scope.AgenticScopeCheckpoint.Event;
import dev.langchain4j.agentic.scope.AgenticScopeStore;
import dev.langchain4j.agentic.scope.AgenticSystemSuspendedException;
import dev.langchain4j.agentic.scope.InMemoryAgenticScopeStore;
import dev.langchain4j.agentic.supervisor.SupervisorContextStrategy;
import dev.langchain4j.agentic.supervisor.SupervisorResponseStrategy;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.memory.chat.ChatMemoryProvider;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.V;
import dev.langchain4j.service.memory.ChatMemoryAccess;
import dev.langchain4j.store.memory.chat.InMemoryChatMemoryStore;
import dev.langchain4j.test.mock.MockChatModel;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * A fork of a scope is another scope of the same agentic system, with the content of a checkpoint of the first one
 * under another memory id, and a history of its own.
 */
class AgenticScopeForkTest {

    private static final String MEMORY_ID = "origin";

    public interface Workflow extends AgenticScopeAccess {

        @Agent
        String run(@MemoryId String memoryId, @V("input") String input, @V("style") String style);
    }

    /** The agents that ran, in order, with the memory id of the scope they ran on. */
    private final List<String> runs = new CopyOnWriteArrayList<>();

    private final CountDownLatch release = new CountDownLatch(1);

    @AfterEach
    void releaseTheAgentsLeftRunning() {
        release.countDown();
    }

    /** An agent that writes, under its name, its name applied to the value it reads. */
    private Object step(String name, String reads) {
        return AgenticServices.<Object>nonAiAgentBuilder(scope -> {
                    runs.add(name + "@" + scope.memoryId());
                    return name + "(" + scope.readState(reads) + ")";
                })
                .name(name)
                .outputKey(name)
                .build();
    }

    /** An agent that writes its draft in the style it is asked for. */
    private Object styled(String name, String reads) {
        return AgenticServices.<Object>nonAiAgentBuilder(scope -> {
                    runs.add(name + "@" + scope.memoryId());
                    return name + "(" + scope.readState(reads) + ", " + scope.readState("style") + ")";
                })
                .name(name)
                .outputKey(name)
                .build();
    }

    private Workflow draftThenStyle(AgenticScopeStore store, AgentListener listener) {
        var builder = AgenticServices.sequenceBuilder(Workflow.class)
                .subAgents(step("draft", "input"), styled("edit", "draft"))
                .outputKey("edit")
                .agenticScopeStore(store);
        if (listener != null) {
            builder.listener(listener);
        }
        return builder.build();
    }

    private static long checkpointAfter(AgenticScope scope, String agentName) {
        return scope.history().stream()
                .filter(checkpoint -> checkpoint.event() == Event.AGENT_COMPLETED
                        && agentName.equals(checkpoint.agentName()))
                .findFirst()
                .orElseThrow()
                .id();
    }

    private static List<String> described(List<AgenticScopeCheckpoint> checkpoints) {
        return checkpoints.stream()
                .map(checkpoint -> checkpoint.id() + " " + checkpoint.event()
                        + (checkpoint.agentName() == null ? "" : " " + checkpoint.agentName()))
                .toList();
    }

    @Test
    void fork_goes_on_from_the_checkpoint_under_its_own_memory_id_and_leaves_the_origin_as_it_is() {
        Workflow workflow = draftThenStyle(new InMemoryAgenticScopeStore(), null);
        assertThat(workflow.run(MEMORY_ID, "in", "comedy")).isEqualTo("edit(draft(in), comedy)");
        AgenticScope origin = workflow.getAgenticScope(MEMORY_ID);
        Map<String, Object> stateOfTheOrigin = Map.copyOf(origin.state());
        List<AgenticScopeCheckpoint> historyOfTheOrigin = origin.history();
        runs.clear();

        AgenticScope fork = origin.fork(checkpointAfter(origin, "draft"), "fork");

        assertThat(fork).isNotSameAs(origin);
        assertThat(fork.memoryId()).isEqualTo("fork");
        assertThat(workflow.getAgenticScope("fork")).isSameAs(fork);
        assertThat(fork.readState("draft")).isEqualTo("draft(in)");
        assertThat(fork.hasState("edit")).isFalse();
        // the memory id that the call wrote in the state is the one of the fork
        assertThat(fork.state().values()).contains("fork").doesNotContain(MEMORY_ID);
        assertThat(fork.history()).singleElement().satisfies(checkpoint -> {
            assertThat(checkpoint.id()).isEqualTo(1);
            assertThat(checkpoint.event()).isEqualTo(Event.FORKED);
            assertThat(checkpoint.source())
                    .isEqualTo(AgenticScopeCheckpoint.Source.from(MEMORY_ID, checkpointAfter(origin, "draft")));
        });

        assertThat(workflow.run("fork", "in", "tragedy")).isEqualTo("edit(draft(in), tragedy)");

        assertThat(runs).containsExactly("edit@fork");
        assertThat(described(fork.history())).containsExactly("1 FORKED", "2 AGENT_COMPLETED edit", "3 CALL_ENDED");
        assertThat(origin.state()).isEqualTo(stateOfTheOrigin);
        assertThat(origin.history()).isEqualTo(historyOfTheOrigin);
        assertThat(workflow.run(MEMORY_ID, "in", "comedy")).isEqualTo("edit(draft(in), comedy)");
    }

    @Test
    void fork_can_be_forked_and_rolled_back_in_its_own_history() {
        Workflow workflow = draftThenStyle(new InMemoryAgenticScopeStore(), null);
        workflow.run(MEMORY_ID, "in", "comedy");
        AgenticScope origin = workflow.getAgenticScope(MEMORY_ID);
        AgenticScope fork = origin.fork(checkpointAfter(origin, "draft"), "fork");
        workflow.run("fork", "in", "tragedy");

        fork.rollback(1);
        AgenticScope forkOfTheFork = fork.fork(1, "fork of the fork");

        assertThat(workflow.run("fork", "in", "satire")).isEqualTo("edit(draft(in), satire)");
        assertThat(workflow.run("fork of the fork", "in", "epic")).isEqualTo("edit(draft(in), epic)");
        assertThat(forkOfTheFork.history().get(0).source())
                .isEqualTo(AgenticScopeCheckpoint.Source.from("fork", 1));
        assertThat(runs).filteredOn(run -> run.startsWith("draft")).containsExactly("draft@" + MEMORY_ID);
    }

    @Test
    void memory_id_already_used_by_a_scope_of_the_system_is_refused() {
        InMemoryAgenticScopeStore store = new InMemoryAgenticScopeStore();
        Workflow workflow = draftThenStyle(store, null);
        workflow.run(MEMORY_ID, "in", "comedy");
        workflow.run("another", "in", "comedy");
        AgenticScope origin = workflow.getAgenticScope(MEMORY_ID);

        assertThatThrownBy(() -> origin.fork(2, "another"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("already has a scope with that memory id");
        assertThatThrownBy(() -> origin.fork(2, MEMORY_ID)).isInstanceOf(IllegalArgumentException.class);

        // also when only the store has it
        AgenticScope originOfAnotherInstance = draftThenStyle(store, null).getAgenticScope(MEMORY_ID);
        assertThatThrownBy(() -> originOfAnotherInstance.fork(2, "another"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("already has a scope with that memory id");
        assertThat(workflow.getAgenticScope("another").readState("edit")).isEqualTo("edit(draft(in), comedy)");
    }

    @Test
    void fork_needs_a_memory_id_a_checkpoint_that_exists_and_a_history() {
        Workflow workflow = draftThenStyle(new InMemoryAgenticScopeStore(), null);
        workflow.run(MEMORY_ID, "in", "comedy");
        AgenticScope origin = workflow.getAgenticScope(MEMORY_ID);

        assertThatThrownBy(() -> origin.fork(2, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("cannot be null");
        assertThatThrownBy(() -> origin.fork(42, "fork"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("has no checkpoint with id 42");
        assertThat(workflow.getAgenticScope("fork")).isNull();

        Workflow withoutHistory = draftThenStyle(new JsonInMemoryAgenticScopeStore(), null);
        withoutHistory.run(MEMORY_ID, "in", "comedy");
        assertThatThrownBy(() -> withoutHistory.getAgenticScope(MEMORY_ID).fork(2, "fork"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("it has no history");
    }

    @Test
    void completing_the_pending_response_of_a_fork_leaves_the_origin_suspended() {
        Workflow workflow = AgenticServices.sequenceBuilder(Workflow.class)
                .subAgents(
                        step("draft", "input"),
                        AgenticServices.humanInTheLoopBuilder()
                                .description("Asks for an approval")
                                .outputKey("approval")
                                .responseProvider(scope -> new SuspendedResponse<>("approval"))
                                .build(),
                        step("edit", "approval"))
                .outputKey("edit")
                .agenticScopeStore(new InMemoryAgenticScopeStore())
                .build();
        assertThatThrownBy(() -> workflow.run(MEMORY_ID, "in", "comedy"))
                .isInstanceOf(AgenticSystemSuspendedException.class);
        AgenticScope origin = workflow.getAgenticScope(MEMORY_ID);
        long suspension = origin.checkpoints().get(0).id();

        AgenticScope fork = origin.fork(suspension, "fork");

        assertThat(fork.pendingResponseIds()).containsExactly("approval");
        fork.completePendingResponse("yes");
        assertThat(workflow.run("fork", "in", "comedy")).isEqualTo("edit(yes)");
        assertThat(origin.pendingResponseIds()).containsExactly("approval");
        origin.completePendingResponse("no");
        assertThat(workflow.run(MEMORY_ID, "in", "comedy")).isEqualTo("edit(no)");
    }

    @Test
    void evicting_the_origin_leaves_the_fork() {
        InMemoryAgenticScopeStore store = new InMemoryAgenticScopeStore();
        Workflow workflow = draftThenStyle(store, null);
        workflow.run(MEMORY_ID, "in", "comedy");
        AgenticScope origin = workflow.getAgenticScope(MEMORY_ID);
        AgenticScope fork = origin.fork(checkpointAfter(origin, "draft"), "fork");

        workflow.evictAgenticScope(MEMORY_ID);

        assertThat(workflow.getAgenticScope(MEMORY_ID)).isNull();
        assertThat(fork.history()).hasSize(1);
        assertThat(workflow.run("fork", "in", "tragedy")).isEqualTo("edit(draft(in), tragedy)");
        assertThat(draftThenStyle(store, null).getAgenticScope("fork").readState("edit"))
                .isEqualTo("edit(draft(in), tragedy)");
    }

    @Test
    void listener_is_told_of_the_fork_as_of_a_scope_that_was_created() {
        List<String> notified = new CopyOnWriteArrayList<>();
        Workflow workflow = draftThenStyle(new InMemoryAgenticScopeStore(), new AgentListener() {
            @Override
            public void afterAgenticScopeCreated(AgenticScope agenticScope) {
                notified.add("created " + agenticScope.memoryId() + " with " + agenticScope.readState("draft"));
            }

            @Override
            public void afterAgenticScopeRolledBack(AgenticScope agenticScope, AgenticScopeCheckpoint checkpoint) {
                notified.add("rolled back " + agenticScope.memoryId());
            }
        });
        workflow.run(MEMORY_ID, "in", "comedy");
        AgenticScope origin = workflow.getAgenticScope(MEMORY_ID);

        origin.fork(checkpointAfter(origin, "draft"), "fork");

        assertThat(notified).containsExactly("created " + MEMORY_ID + " with null", "created fork with draft(in)");
    }

    @Test
    void fork_of_a_checkpoint_taken_inside_a_nested_loop_resumes_inside_it() {
        Workflow workflow = AgenticServices.sequenceBuilder(Workflow.class)
                .subAgents(
                        step("a", "input"),
                        AgenticServices.loopBuilder()
                                .subAgents(step("b", "a"), step("c", "b"))
                                .maxIterations(2)
                                .exitCondition(scope -> false)
                                .build())
                .outputKey("c")
                .agenticScopeStore(new InMemoryAgenticScopeStore())
                .build();
        workflow.run(MEMORY_ID, "in", "comedy");
        AgenticScope origin = workflow.getAgenticScope(MEMORY_ID);
        runs.clear();

        origin.fork(checkpointAfter(origin, "b"), "fork");

        assertThat(workflow.run("fork", "in", "comedy")).isEqualTo("c(b(a(in)))");
        assertThat(runs).containsExactly("c@fork", "b@fork", "c@fork");
    }

    @Test
    void asynchronous_agent_running_at_the_checkpoint_is_invoked_again_by_the_first_call_on_the_fork() {
        Workflow workflow = AgenticServices.sequenceBuilder(Workflow.class)
                .subAgents(
                        AgenticServices.<Object>nonAiAgentBuilder(scope -> {
                                    runs.add("late@" + scope.memoryId());
                                    try {
                                        release.await();
                                    } catch (InterruptedException e) {
                                        Thread.currentThread().interrupt();
                                    }
                                    return "late-done";
                                })
                                .name("late")
                                .outputKey("late")
                                .async(true)
                                .build(),
                        step("b", "input"))
                .outputKey("b")
                .agenticScopeStore(new InMemoryAgenticScopeStore())
                .build();
        workflow.run(MEMORY_ID, "in", "comedy");
        AgenticScope origin = workflow.getAgenticScope(MEMORY_ID);

        // the origin is still waiting for its asynchronous agent: the fork reads the checkpoint from the store
        AgenticScope fork = origin.fork(checkpointAfter(origin, "b"), "fork");
        release.countDown();

        assertThat(workflow.run("fork", "in", "comedy")).isEqualTo("b(in)");
        await().atMost(10, SECONDS).until(() -> "late-done".equals(fork.readState("late")));
        await().atMost(10, SECONDS).until(() -> "late-done".equals(origin.readState("late")));
        assertThat(runs).containsExactlyInAnyOrder("late@" + MEMORY_ID, "b@" + MEMORY_ID, "late@fork");
    }

    public interface Session extends AgenticScopeAccess {

        @Agent
        String run(@MemoryId @V("sessionId") String sessionId);
    }

    public static class Archiver {

        private final List<String> runs;
        private final CountDownLatch release;

        Archiver(List<String> runs, CountDownLatch release) {
            this.runs = runs;
            this.release = release;
        }

        @Agent(name = "archiver", outputKey = "archived", async = true)
        public String archive(@V("sessionId") String sessionId) throws InterruptedException {
            runs.add("archive " + sessionId);
            release.await();
            return "archived " + sessionId;
        }
    }

    /** The arguments of the invocation were recorded on the origin, where the memory id was the one of the origin. */
    @Test
    void asynchronous_agent_invoked_again_on_the_fork_is_given_the_memory_id_of_the_fork() {
        Session workflow = AgenticServices.sequenceBuilder(Session.class)
                .subAgents(new Archiver(runs, release), step("b", "sessionId"))
                .outputKey("b")
                .agenticScopeStore(new InMemoryAgenticScopeStore())
                .build();
        workflow.run(MEMORY_ID);
        AgenticScope origin = workflow.getAgenticScope(MEMORY_ID);

        AgenticScope fork = origin.fork(checkpointAfter(origin, "b"), "fork");
        release.countDown();
        workflow.run("fork");

        await().atMost(10, SECONDS).until(() -> fork.readState("archived") instanceof String);
        assertThat(fork.readState("archived")).isEqualTo("archived fork");
        assertThat(runs).containsExactlyInAnyOrder("archive " + MEMORY_ID, "b@" + MEMORY_ID, "archive fork");
    }

    // ---- chat memories

    public interface Assistant {

        @dev.langchain4j.service.UserMessage("{{question}}")
        @Agent(name = "assistant", description = "Answers a question", outputKey = "answer")
        String answer(@MemoryId String memoryId, @V("question") String question);
    }

    public interface Conversation extends AgenticScopeAccess {

        @Agent
        String ask(@MemoryId String memoryId, @V("question") String question);
    }

    public interface Supervisor extends AgenticScopeAccess {

        @Agent
        String invoke(@MemoryId String memoryId, @V("request") String request);
    }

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

    private static List<String> texts(List<ChatMessage> messages) {
        return messages.stream()
                .filter(message -> !(message instanceof SystemMessage))
                .map(message -> message instanceof UserMessage userMessage
                        ? userMessage.singleText()
                        : ((AiMessage) message).text())
                .toList();
    }

    private static ChatMemoryProvider backedBy(InMemoryChatMemoryStore chatMemoryStore) {
        return memoryId -> MessageWindowChatMemory.builder()
                .id(memoryId)
                .maxMessages(20)
                .chatMemoryStore(chatMemoryStore)
                .build();
    }

    private static Conversation conversationWith(Object assistant, AgenticScopeStore store) {
        return AgenticServices.sequenceBuilder(Conversation.class)
                .subAgents(assistant)
                .outputKey("answer")
                .agenticScopeStore(store)
                .build();
    }

    private static long endOfTheFirstCall(AgenticScope scope) {
        return scope.history().stream()
                .filter(checkpoint -> checkpoint.event() == Event.CALL_ENDED)
                .findFirst()
                .orElseThrow()
                .id();
    }

    @Test
    void fork_has_the_chat_messages_of_the_checkpoint_under_its_memory_id_and_the_two_diverge() {
        MockChatModel model = model();
        Assistant assistant = AgenticServices.agentBuilder(Assistant.class)
                .chatModel(model)
                .chatMemoryProvider(memoryId -> MessageWindowChatMemory.withMaxMessages(20))
                .build();
        Conversation conversation = conversationWith(assistant, new InMemoryAgenticScopeStore());
        conversation.ask(MEMORY_ID, "one");
        conversation.ask(MEMORY_ID, "two");
        AgenticScope origin = conversation.getAgenticScope(MEMORY_ID);
        ChatMemoryAccess chatMemories = (ChatMemoryAccess) assistant;

        origin.fork(endOfTheFirstCall(origin), "fork");

        assertThat(texts(chatMemories.getChatMemory("fork").messages())).containsExactly("one", "answer to one");
        conversation.ask("fork", "three");
        conversation.ask(MEMORY_ID, "four");
        assertThat(texts(chatMemories.getChatMemory("fork").messages()))
                .containsExactly("one", "answer to one", "three", "answer to three");
        assertThat(texts(chatMemories.getChatMemory(MEMORY_ID).messages()))
                .containsExactly("one", "answer to one", "two", "answer to two", "four", "answer to four");
    }

    @Test
    void fork_of_the_scope_of_an_untyped_system_has_its_memory_id_and_the_chat_messages_of_its_untyped_agent() {
        UntypedAgent assistant = AgenticServices.agentBuilder()
                .chatModel(model())
                .name("assistant")
                .description("Answers a question")
                .userMessage("{{question}}")
                .inputKey(String.class, "question")
                .outputKey("answer")
                .chatMemoryProvider(memoryId -> MessageWindowChatMemory.withMaxMessages(20))
                .build();
        UntypedAgent conversation = AgenticServices.sequenceBuilder()
                .name("conversation")
                .subAgents(assistant)
                .outputKey("answer")
                .agenticScopeStore(new InMemoryAgenticScopeStore())
                .build();
        conversation.invoke(Map.of(UntypedAgent.MEMORY_ID_KEY, MEMORY_ID, "question", "one"));
        conversation.invoke(Map.of(UntypedAgent.MEMORY_ID_KEY, MEMORY_ID, "question", "two"));
        AgenticScope origin = conversation.getAgenticScope(MEMORY_ID);
        ChatMemoryAccess chatMemories = (ChatMemoryAccess) assistant;

        AgenticScope fork = origin.fork(endOfTheFirstCall(origin), "fork");

        // the memory id that the call wrote to the state with the rest of its input
        assertThat(fork.readState(UntypedAgent.MEMORY_ID_KEY)).isEqualTo("fork");
        assertThat(origin.readState(UntypedAgent.MEMORY_ID_KEY)).isEqualTo(MEMORY_ID);
        assertThat(texts(chatMemories.getChatMemory("fork").messages())).containsExactly("one", "answer to one");
        conversation.invoke(Map.of(UntypedAgent.MEMORY_ID_KEY, "fork", "question", "three"));
        assertThat(texts(chatMemories.getChatMemory("fork").messages()))
                .containsExactly("one", "answer to one", "three", "answer to three");
        assertThat(texts(chatMemories.getChatMemory(MEMORY_ID).messages()))
                .containsExactly("one", "answer to one", "two", "answer to two");
    }

    public interface UntypedConversation extends UntypedAgent {}

    @Test
    void fork_of_the_scope_of_a_system_whose_interface_extends_untyped_agent_has_its_memory_id() {
        UntypedAgent assistant = AgenticServices.agentBuilder()
                .chatModel(model())
                .name("assistant")
                .description("Answers a question")
                .userMessage("{{question}}")
                .inputKey(String.class, "question")
                .outputKey("answer")
                .chatMemoryProvider(memoryId -> MessageWindowChatMemory.withMaxMessages(20))
                .build();
        UntypedConversation conversation = AgenticServices.sequenceBuilder(UntypedConversation.class)
                .subAgents(assistant)
                .outputKey("answer")
                .agenticScopeStore(new InMemoryAgenticScopeStore())
                .build();
        conversation.invoke(Map.of(UntypedAgent.MEMORY_ID_KEY, MEMORY_ID, "question", "one"));
        conversation.invoke(Map.of(UntypedAgent.MEMORY_ID_KEY, MEMORY_ID, "question", "two"));
        AgenticScope origin = conversation.getAgenticScope(MEMORY_ID);

        AgenticScope fork = origin.fork(endOfTheFirstCall(origin), "fork");

        // the inherited invoke(Map) wrote the memory id to the state with the rest of its input
        assertThat(fork.readState(UntypedAgent.MEMORY_ID_KEY)).isEqualTo("fork");
        assertThat(texts(((ChatMemoryAccess) assistant).getChatMemory("fork").messages()))
                .containsExactly("one", "answer to one");
    }

    @Test
    void fork_has_its_chat_messages_written_in_the_chat_memory_store() {
        InMemoryChatMemoryStore chatMemoryStore = new InMemoryChatMemoryStore();
        Assistant assistant = AgenticServices.agentBuilder(Assistant.class)
                .chatModel(model())
                .chatMemoryProvider(backedBy(chatMemoryStore))
                .build();
        Conversation conversation = conversationWith(assistant, new InMemoryAgenticScopeStore());
        conversation.ask(MEMORY_ID, "one");
        conversation.ask(MEMORY_ID, "two");
        AgenticScope origin = conversation.getAgenticScope(MEMORY_ID);

        origin.fork(endOfTheFirstCall(origin), "fork");

        assertThat(texts(chatMemoryStore.getMessages("fork"))).containsExactly("one", "answer to one");
        assertThat(texts(chatMemoryStore.getMessages(MEMORY_ID)))
                .containsExactly("one", "answer to one", "two", "answer to two");
    }

    @Test
    void two_forks_of_the_same_checkpoint_run_at_once_without_sharing_a_chat_memory() {
        MockChatModel model = model();
        Assistant assistant = AgenticServices.agentBuilder(Assistant.class)
                .chatModel(model)
                .chatMemoryProvider(memoryId -> MessageWindowChatMemory.withMaxMessages(20))
                .build();
        Conversation conversation = conversationWith(assistant, new InMemoryAgenticScopeStore());
        conversation.ask(MEMORY_ID, "one");
        AgenticScope origin = conversation.getAgenticScope(MEMORY_ID);
        long checkpoint = endOfTheFirstCall(origin);
        Map<String, String> answers = new ConcurrentHashMap<>();

        CompletableFuture.allOf(
                        CompletableFuture.runAsync(() -> {
                            origin.fork(checkpoint, "left");
                            answers.put("left", conversation.ask("left", "left question"));
                        }),
                        CompletableFuture.runAsync(() -> {
                            origin.fork(checkpoint, "right");
                            answers.put("right", conversation.ask("right", "right question"));
                        }))
                .join();

        assertThat(answers).containsEntry("left", "answer to left question").containsEntry("right", "answer to right question");
        ChatMemoryAccess chatMemories = (ChatMemoryAccess) assistant;
        assertThat(texts(chatMemories.getChatMemory("left").messages()))
                .containsExactly("one", "answer to one", "left question", "answer to left question");
        assertThat(texts(chatMemories.getChatMemory("right").messages()))
                .containsExactly("one", "answer to one", "right question", "answer to right question");
        assertThat(texts(chatMemories.getChatMemory(MEMORY_ID).messages())).containsExactly("one", "answer to one");
    }

    @Test
    void fork_of_a_supervisor_in_the_middle_of_its_plan_goes_on_with_the_conversation_up_to_that_point() {
        MockChatModel model = MockChatModel.thatResponds(request -> {
                    String lastUserMessage = lastUserMessage(request);
                    if (lastUserMessage.contains("second-done")) {
                        return AiMessage.from("{\"agentName\": \"done\", \"arguments\": {\"response\": \"all done\"}}");
                    }
                    if (lastUserMessage.contains("first-done")) {
                        return AiMessage.from("{\"agentName\": \"second\", \"arguments\": {}}");
                    }
                    return AiMessage.from("{\"agentName\": \"first\", \"arguments\": {}}");
                })
                .thenRepeats();
        InMemoryChatMemoryStore chatMemoryStore = new InMemoryChatMemoryStore();
        Supervisor supervisor = AgenticServices.supervisorBuilder(Supervisor.class)
                .chatModel(model)
                .responseStrategy(SupervisorResponseStrategy.LAST)
                .contextGenerationStrategy(SupervisorContextStrategy.CHAT_MEMORY)
                .chatMemoryProvider(backedBy(chatMemoryStore))
                .subAgents(worker("first"), worker("second"))
                .agenticScopeStore(new InMemoryAgenticScopeStore())
                .build();
        supervisor.invoke(MEMORY_ID, "do the work");
        List<String> conversationOfTheLastDecision = texts(model.requests().get(2).messages());
        List<ChatMessage> messagesOfTheOrigin = chatMemoryStore.getMessages(MEMORY_ID);
        AgenticScope origin = supervisor.getAgenticScope(MEMORY_ID);
        runs.clear();

        origin.fork(checkpointAfter(origin, "first"), "fork");

        assertThat(chatMemoryStore.getMessages("fork")).isNotEmpty().hasSizeLessThan(messagesOfTheOrigin.size());
        supervisor.invoke("fork", "do the work");
        assertThat(runs).containsExactly("second@fork");
        assertThat(texts(model.requests().get(3).messages())).isEqualTo(conversationOfTheLastDecision);
        assertThat(chatMemoryStore.getMessages(MEMORY_ID)).isEqualTo(messagesOfTheOrigin);
    }

    private Object worker(String name) {
        return AgenticServices.<Object>nonAiAgentBuilder(scope -> {
                    runs.add(name + "@" + scope.memoryId());
                    return name + "-done";
                })
                .name(name)
                .description("Does the " + name + " part of the work")
                .outputKey(name + "Out")
                .build();
    }
}
