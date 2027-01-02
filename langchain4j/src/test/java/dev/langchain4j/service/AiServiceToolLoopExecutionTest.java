package dev.langchain4j.service;

import static dev.langchain4j.test.mock.MockChatModel.toolCall;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.internal.CurrentInvocation;
import dev.langchain4j.memory.ChatMemory;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.service.tool.AiServiceTool;
import dev.langchain4j.service.tool.ToolExecutor;
import dev.langchain4j.service.tool.ToolProvider;
import dev.langchain4j.service.tool.ToolProviderRequest;
import dev.langchain4j.service.tool.ToolProviderResult;
import dev.langchain4j.service.tool.policy.ToolApprovalResponse;
import dev.langchain4j.store.memory.chat.InMemoryChatMemoryStore;
import dev.langchain4j.test.mock.MockChatModel;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(value = 15, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class AiServiceToolLoopExecutionTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final ToolSpecification LOOKUP = toolSpecification("lookup");
    private static final AiMessage CALL = AiMessage.from(toolCall("lookup", Map.of()));
    private static final AiMessage ANSWER = AiMessage.from("Found it");

    private static ToolSpecification toolSpecification(String name) {
        return ToolSpecification.builder().name(name).build();
    }

    interface Assistant {
        String chat(String message);

        CompletableFuture<String> chatAsync(String message);
    }

    @Test
    void blocking_tool_and_follow_up_run_on_the_calling_thread_with_sync_only_dependencies() {
        var threads = new CopyOnWriteArrayList<Thread>();
        var caller = Thread.currentThread();
        var memory = new SyncMemory();
        var model = new ChatModel() {
            @Override
            public ChatResponse doChat(ChatRequest request) {
                threads.add(Thread.currentThread());
                return ChatResponse.builder()
                        .aiMessage((threads.size() == 1) ? CALL : ANSWER)
                        .build();
            }
        };
        ToolExecutor lookup = (call, id) -> {
            threads.add(Thread.currentThread());
            return "result";
        };
        var assistant = AiServices.builder(Assistant.class)
                .chatModel(model)
                .chatMemory(memory)
                .tools(Map.of(LOOKUP, lookup))
                .executeToolsConcurrently()
                .build();

        assertThat(assistant.chat("Find it")).isEqualTo("Found it");
        assertThat(threads).containsExactly(caller, caller, caller);
        assertThat(memory.messages())
                .hasSize(4)
                .startsWith(UserMessage.from("Find it"))
                .endsWith(ANSWER);
    }

    @Test
    void blocking_follow_up_rethrows_the_original_failure() {
        var failure = new IllegalArgumentException("follow-up failed");
        var assistant = AiServices.builder(Assistant.class)
                .chatModel(MockChatModel.thatResponds(CALL).thenFails(failure))
                .tools(Map.of(LOOKUP, (call, id) -> "result"))
                .build();

        assertThatThrownBy(() -> assistant.chat("Find it")).isSameAs(failure);
    }

    interface AssistantWithApproval {
        Result<String> chat(String message);

        Result<String> resume(ToolApprovalResponse approval);
    }

    @Test
    void blocking_tool_decision_rethrows_the_original_policy_failure() {
        var failure = new IllegalArgumentException("policy failed");
        var assistant = AiServices.builder(AssistantWithApproval.class)
                .chatModel(MockChatModel.thatResponds(CALL))
                .chatMemory(MessageWindowChatMemory.withMaxMessages(10))
                .tools(new Lookup())
                .toolCallPolicy(request -> {
                    throw failure;
                })
                .build();

        assertThatThrownBy(() -> assistant.chat("Find it")).isSameAs(failure);
    }

    @Test
    void blocking_tool_result_write_rethrows_the_original_memory_failure() {
        var failure = new IllegalArgumentException("memory write failed");
        var memory = new SyncMemory() {
            @Override
            public void add(ChatMessage message) {
                if (message instanceof ToolExecutionResultMessage) {
                    throw failure;
                }
                super.add(message);
            }
        };
        var assistant = AiServices.builder(Assistant.class)
                .chatModel(MockChatModel.thatResponds(CALL))
                .chatMemory(memory)
                .tools(new Lookup())
                .build();

        assertThatThrownBy(() -> assistant.chat("Find it")).isSameAs(failure);
    }

    @Test
    void future_waits_for_tool_result_persistence_and_restores_the_invocation_on_the_follow_up() {
        var store = new HoldingStore();
        var memory = MessageWindowChatMemory.builder()
                .maxMessages(10)
                .chatMemoryStore(store)
                .build();
        var invocations = new CopyOnWriteArrayList<UUID>();
        var model = MockChatModel.thatResponds(CALL, ANSWER);
        var assistant = AiServices.builder(Assistant.class)
                .chatModel(model)
                .chatMemory(memory)
                .tools(new Lookup())
                .chatRequestTransformer((request, id) -> {
                    invocations.add(CurrentInvocation.invocationId());
                    return request;
                })
                .build();

        var answer = assistant.chatAsync("Find it");

        assertThat(store.writeStarted).succeedsWithin(TIMEOUT);
        assertThat(answer).isNotDone();
        assertThat(model.requests()).hasSize(1);
        store.releaseWrite.complete(null);
        assertThat(answer)
                .as("The model should answer once the tool result has been stored")
                .succeedsWithin(TIMEOUT)
                .isEqualTo("Found it");
        assertThat(model.requests())
                .hasSize(2)
                .last()
                .satisfies(request -> assertThat(request.messages())
                        .last()
                        .isInstanceOfSatisfying(
                                ToolExecutionResultMessage.class,
                                result -> assertThat(result.text()).isEqualTo("result")));
        assertThat(invocations)
                .doesNotContainNull()
                .containsExactly(store.writeStarted.join(), store.writeStarted.join());
        assertThat(CurrentInvocation.invocationId()).isNull();
    }

    @Test
    void canceling_the_invocation_cancels_the_pending_follow_up_call() {
        var followUp = new CompletableFuture<ChatResponse>();
        var started = new CompletableFuture<Void>();
        var model = new ChatModel() {
            @Override
            public CompletableFuture<ChatResponse> chatAsync(ChatRequest request) {
                if (request.messages().size() == 1) {
                    return CompletableFuture.completedFuture(
                            ChatResponse.builder().aiMessage(CALL).build());
                } else {
                    started.complete(null);
                    return followUp;
                }
            }
        };
        var assistant = AiServices.builder(Assistant.class)
                .chatModel(model)
                .tools(new Lookup())
                .build();

        var answer = assistant.chatAsync("Find it");
        assertThat(started).succeedsWithin(TIMEOUT);
        answer.cancel(true);

        assertThat(followUp)
                .as("Cancellation must reach the model's pending follow-up call")
                .failsWithin(TIMEOUT)
                .withThrowableOfType(CancellationException.class);
        assertThat(answer).isCancelled();
    }

    @Test
    void static_providers_run_once_and_dynamic_providers_refresh_only_between_rounds() {
        var staticCalls = new AtomicInteger();
        var sizes = new ArrayList<Integer>();
        var model = MockChatModel.thatResponds(CALL, ANSWER);
        var assistant = AiServices.builder(Assistant.class)
                .chatModel(model)
                .toolProviders(
                        request -> {
                            staticCalls.incrementAndGet();
                            return ToolProviderResult.builder()
                                    .add(LOOKUP, (call, id) -> "result")
                                    .build();
                        },
                        new ToolProvider() {
                            @Override
                            public boolean isDynamic() {
                                return true;
                            }

                            @Override
                            public ToolProviderResult provideTools(ToolProviderRequest request) {
                                sizes.add(request.messages().size());
                                return new ToolProviderResult(List.of());
                            }
                        })
                .build();

        assertThat(assistant.chat("Find it")).isEqualTo("Found it");
        assertThat(staticCalls).hasValue(1);
        assertThat(sizes).containsExactly(1, 3);
    }

    @Test
    void late_cross_agent_registration_defers_undo_and_waits_for_each_compensation_future() {
        var context = AiServiceContext.create(Assistant.class);
        var actions = new ArrayDeque<Runnable>();
        var undone = new CopyOnWriteArrayList<String>();
        var started = new CompletableFuture<Void>();
        var release = new CompletableFuture<Void>();
        var first = AiServiceTool.builder()
                .toolSpecification(LOOKUP)
                .toolExecutor((call, id) -> "result")
                .compensatingAction(execution -> {
                    undone.add("lookup");
                    return CompletableFuture.completedFuture(null);
                })
                .build();
        var second = AiServiceTool.builder()
                .toolSpecification(toolSpecification("reserve"))
                .toolExecutor((call, id) -> "reserved")
                .compensatingAction(execution -> {
                    started.complete(null);
                    return release.thenRun(() -> undone.add("reserve"));
                })
                .build();
        var assistant = new DefaultAiServices<Assistant>(context)
                .chatModel(MockChatModel.thatResponds(CALL)
                        .thenCallsTool("reserve", Map.of())
                        .thenResponds(ANSWER))
                .tools(List.<AiServiceTool>of(first, second))
                .build();
        // This test supplies reverse order with push. CrossAgentCompensationTest covers the real agentic callback.
        context.toolService.onCompensableToolExecution((execution, undo) -> actions.push(() -> undo.accept(execution)));

        assertThat(assistant.chat("Find it")).isEqualTo("Found it");
        assertThat(actions).hasSize(2);
        assertThat(started).isNotDone();
        var rollback = CompletableFuture.runAsync(() -> {
            for (var action : actions) {
                action.run();
            }
        });
        assertThat(started).succeedsWithin(TIMEOUT);
        assertThat(rollback).isNotDone();
        assertThat(undone).isEmpty();
        release.complete(null);
        assertThat(rollback).succeedsWithin(TIMEOUT);
        assertThat(undone).containsExactly("reserve", "lookup");
    }

    private static class Lookup {
        @Tool
        String lookup() {
            return "result";
        }
    }

    private static class HoldingStore extends InMemoryChatMemoryStore {
        private final CompletableFuture<UUID> writeStarted = new CompletableFuture<>();
        private final CompletableFuture<Void> releaseWrite = new CompletableFuture<>();

        @Override
        public CompletableFuture<Void> updateMessagesAsync(Object id, List<ChatMessage> messages) {
            if (messages.get(messages.size() - 1) instanceof ToolExecutionResultMessage) {
                writeStarted.complete(CurrentInvocation.invocationId());
                return releaseWrite.thenCompose(ignored -> super.updateMessagesAsync(id, messages));
            } else {
                return super.updateMessagesAsync(id, messages);
            }
        }
    }

    private static class SyncMemory implements ChatMemory {
        private final List<ChatMessage> messages = new ArrayList<>();

        @Override
        public Object id() {
            return "default";
        }

        @Override
        public void add(ChatMessage message) {
            messages.add(message);
        }

        @Override
        public List<ChatMessage> messages() {
            return List.copyOf(messages);
        }

        @Override
        public void clear() {
            messages.clear();
        }
    }
}
