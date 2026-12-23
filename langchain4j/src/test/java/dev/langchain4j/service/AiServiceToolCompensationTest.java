package dev.langchain4j.service;

import static dev.langchain4j.service.ToolResultsInMemory.toolResultTexts;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.spy;

import dev.langchain4j.agent.tool.CompensateFor;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.internal.CurrentInvocation;
import dev.langchain4j.memory.ChatMemory;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.ChatModelStreamingEvent;
import dev.langchain4j.model.chat.response.CompleteResponse;
import dev.langchain4j.model.chat.response.CompleteToolCall;
import dev.langchain4j.model.chat.response.StreamingHandle;
import dev.langchain4j.model.chat.response.PartialToolCall;
import dev.langchain4j.observability.api.event.CompensationReason;
import dev.langchain4j.observability.api.event.ToolCompensatedEvent;
import dev.langchain4j.observability.api.event.ToolExecutedEvent;
import dev.langchain4j.observability.api.listener.AiServiceCancelledListener;
import dev.langchain4j.observability.api.listener.AiServiceErrorListener;
import dev.langchain4j.observability.api.listener.AiServiceResponseReceivedListener;
import dev.langchain4j.observability.api.listener.ToolCompensatedEventListener;
import dev.langchain4j.observability.api.listener.ToolExecutedEventListener;
import dev.langchain4j.service.tool.AiServiceTool;
import dev.langchain4j.service.tool.ToolArgumentsErrorHandler;
import dev.langchain4j.service.tool.ToolCompensatingAction;
import dev.langchain4j.service.tool.ToolExecution;
import dev.langchain4j.service.tool.ToolExecutionErrorHandler;
import dev.langchain4j.service.tool.ToolExecutionResult;
import dev.langchain4j.service.tool.ToolExecutor;
import dev.langchain4j.service.tool.ToolProvider;
import dev.langchain4j.service.tool.ToolProviderRequest;
import dev.langchain4j.service.tool.ToolProviderResult;
import dev.langchain4j.service.tool.ToolServiceContext;
import dev.langchain4j.test.mock.MockChatModel;
import dev.langchain4j.test.mock.MockStreamingChatModel;
import dev.langchain4j.exception.ToolExecutionException;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Compensation on tool errors works the same way in every AI Service mode: when a tool error is sent to the LLM,
 * when it fails the invocation, and when the invocation is cancelled, the tools that succeeded and have a
 * compensating action are rolled back.
 */
class AiServiceToolCompensationTest {

    private static final ToolExecutionRequest CREDIT = ToolExecutionRequest.builder()
            .id("1")
            .name("credit")
            .arguments("{\"arg0\": \"Mario\", \"arg1\": 100.0}")
            .build();

    private static final ToolExecutionRequest WITHDRAW = ToolExecutionRequest.builder()
            .id("2")
            .name("withdraw")
            .arguments("{\"arg0\": \"Mario\", \"arg1\": 100.0}")
            .build();

    private static final ToolExecutionRequest SECOND_CREDIT = ToolExecutionRequest.builder()
            .id("3")
            .name("credit")
            .arguments("{\"arg0\": \"Mario\", \"arg1\": 50.0}")
            .build();

    private static final ToolExecutionRequest CREDIT_FOR_LUIGI = ToolExecutionRequest.builder()
            .id("6")
            .name("credit")
            .arguments("{\"arg0\": \"Luigi\", \"arg1\": 25.0}")
            .build();

    private static final ToolExecutionRequest WITHDRAW_WITH_INVALID_ARGUMENTS = ToolExecutionRequest.builder()
            .id("2")
            .name("withdraw")
            .arguments("{ invalid json }")
            .build();

    private static final ToolExecutionRequest RESERVE = ToolExecutionRequest.builder()
            .id("4")
            .name("reserve")
            .arguments("{\"arg0\": \"Mario\", \"arg1\": 100.0}")
            .build();

    private static final String CREDIT_ROLLED_BACK =
            "Tool 'credit' was executed successfully but was rolled back because tool 'withdraw' failed";

    private static final String NOT_EXECUTED_BECAUSE_CANCELLED =
            "The invocation was cancelled before this tool was executed";

    private static final String CREDIT_ROLLED_BACK_ON_CANCELLATION =
            "Tool 'credit' was executed successfully but was rolled back because the invocation was cancelled";

    private static final String RESERVE_ROLLED_BACK_ON_CANCELLATION =
            "Tool 'reserve' was executed successfully but was rolled back because the invocation was cancelled";

    private static final String RESERVE_ROLLED_BACK =
            "Tool 'reserve' was executed successfully but was rolled back because tool 'withdraw' failed";

    private static final String CREDIT_ROLLBACK_FAILED = "Tool 'credit' was executed successfully. "
            + "It had to be rolled back because tool 'withdraw' failed, "
            + "but the rollback failed, so its effects may still be in place";

    private static final String CREDIT_ROLLBACK_FAILED_ON_CANCELLATION = "Tool 'credit' was executed successfully. "
            + "It had to be rolled back because the invocation was cancelled, "
            + "but the rollback failed, so its effects may still be in place";

    static class InsufficientFundsException extends RuntimeException {

        InsufficientFundsException() {
            super("insufficient funds");
        }
    }

    static class Bank {

        final List<String> calls = new CopyOnWriteArrayList<>();
        volatile InsufficientFundsException thrown;
        volatile Thread uncreditThread;

        @Tool
        String credit(String name, double amount) {
            calls.add("credit:" + name);
            return "credited";
        }

        @CompensateFor("credit")
        void uncredit(String name, double amount) {
            uncreditThread = Thread.currentThread();
            calls.add("uncredit:" + name);
        }

        @Tool
        String reserve(String name, double amount) {
            calls.add("reserve:" + name);
            return "reserved";
        }

        @CompensateFor("reserve")
        void unreserve(String name, double amount) {
            calls.add("unreserve:" + name);
        }

        @Tool
        String withdraw(String name, double amount) {
            calls.add("withdraw:" + name);
            thrown = new InsufficientFundsException();
            throw thrown;
        }
    }

    // the first rollback of credit fails, the next ones work
    static class BankWithFirstUncreditFailing {

        final List<String> calls = new CopyOnWriteArrayList<>();
        final IllegalStateException uncreditFailure = new IllegalStateException("uncredit failed");

        @Tool
        String credit(String name, double amount) {
            calls.add("credit:" + name);
            return "credited";
        }

        @CompensateFor("credit")
        void uncredit(String name, double amount) {
            calls.add("uncredit:" + name);
            if (calls.stream().filter(call -> call.startsWith("uncredit")).count() == 1) {
                throw uncreditFailure;
            }
        }

        @Tool
        String withdraw(String name, double amount) {
            calls.add("withdraw:" + name);
            throw new InsufficientFundsException();
        }
    }

    // the rollback of credit fails, in a compensating action that takes the ToolExecution
    static class BankWithFailingUncreditTakingTheToolExecution {

        final IllegalStateException uncreditFailure = new IllegalStateException("uncredit failed");
        volatile InsufficientFundsException thrown;

        @Tool
        String credit(String name, double amount) {
            return "credited";
        }

        @CompensateFor("credit")
        void uncredit(ToolExecution toolExecution) {
            throw uncreditFailure;
        }

        @Tool
        String withdraw(String name, double amount) {
            thrown = new InsufficientFundsException();
            throw thrown;
        }
    }

    // the rollback of credit fails, in a compensating action that returns a failed future
    static class BankWithUncreditReturningAFailedFuture {

        final IllegalStateException uncreditFailure = new IllegalStateException("uncredit failed");
        volatile InsufficientFundsException thrown;

        @Tool
        String credit(String name, double amount) {
            return "credited";
        }

        @CompensateFor("credit")
        CompletableFuture<Void> uncredit(String name, double amount) {
            return CompletableFuture.failedFuture(uncreditFailure);
        }

        @Tool
        String withdraw(String name, double amount) {
            thrown = new InsufficientFundsException();
            throw thrown;
        }
    }

    // the rollback of credit fails with a ToolExecutionException that has a cause and an error code, in a compensating
    // action that takes the ToolExecution and returns a failed future
    static class BankWithUncreditTakingTheToolExecutionFailingWithAToolExecutionException {

        final ToolExecutionException uncreditFailure =
                new ToolExecutionException(new IllegalStateException("ledger is down"), 42);
        volatile InsufficientFundsException thrown;

        @Tool
        String credit(String name, double amount) {
            return "credited";
        }

        @CompensateFor("credit")
        CompletableFuture<Void> uncredit(ToolExecution toolExecution) {
            return CompletableFuture.failedFuture(uncreditFailure);
        }

        @Tool
        String withdraw(String name, double amount) {
            thrown = new InsufficientFundsException();
            throw thrown;
        }
    }

    // the rollback of credit fails, in a compensating action that takes the ToolExecution and returns a type that a
    // CompletableFutureAdapter adapts
    static class BankWithUncreditTakingTheToolExecutionReturningAFailedFutureBox {

        final IllegalStateException uncreditFailure = new IllegalStateException("uncredit failed");
        volatile InsufficientFundsException thrown;

        @Tool
        String credit(String name, double amount) {
            return "credited";
        }

        @CompensateFor("credit")
        FutureBox<Void> uncredit(ToolExecution toolExecution) {
            return new FutureBox<>(CompletableFuture.failedFuture(uncreditFailure));
        }

        @Tool
        String withdraw(String name, double amount) {
            thrown = new InsufficientFundsException();
            throw thrown;
        }
    }

    // the rollback of credit takes the ToolExecution and finishes later, in a type that a CompletableFutureAdapter adapts
    static class BankWithLateUncreditTakingTheToolExecution {

        final List<String> calls = new CopyOnWriteArrayList<>();

        @Tool
        String credit(String name, double amount) {
            calls.add("credit:" + name);
            return "credited";
        }

        @CompensateFor("credit")
        FutureBox<Void> uncredit(ToolExecution toolExecution) {
            return new FutureBox<>(CompletableFuture.runAsync(
                    () -> calls.add("uncredit:" + toolExecution.request().id()),
                    CompletableFuture.delayedExecutor(300, MILLISECONDS)));
        }

        @Tool
        String withdraw(String name, double amount) {
            calls.add("withdraw:" + name);
            throw new InsufficientFundsException();
        }
    }

    // the rollback of credit fails, and reserve runs until it is released
    static class BankWithFailingUncreditAndSlowReserve {

        final List<String> calls = new CopyOnWriteArrayList<>();
        final IllegalStateException uncreditFailure = new IllegalStateException("uncredit failed");
        final CountDownLatch reserveStarted = new CountDownLatch(1);
        final CountDownLatch releaseReserve = new CountDownLatch(1);

        @Tool
        String credit(String name, double amount) {
            calls.add("credit:" + name);
            return "credited";
        }

        @CompensateFor("credit")
        void uncredit(String name, double amount) {
            calls.add("uncredit:" + name);
            throw uncreditFailure;
        }

        @Tool
        String reserve(String name, double amount) {
            calls.add("reserve:" + name);
            reserveStarted.countDown();
            try {
                releaseReserve.await(10, SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return "reserved";
        }

        @CompensateFor("reserve")
        void unreserve(String name, double amount) {
            calls.add("unreserve:" + name);
        }
    }

    // the rollback of credit fails, the rollback of reserve works
    static class BankWithFailingUncredit {

        final List<String> calls = new CopyOnWriteArrayList<>();
        final IllegalStateException uncreditFailure = new IllegalStateException("uncredit failed");
        volatile InsufficientFundsException thrown;

        @Tool
        String reserve(String name, double amount) {
            calls.add("reserve:" + name);
            return "reserved";
        }

        @CompensateFor("reserve")
        void unreserve(String name, double amount) {
            calls.add("unreserve:" + name);
        }

        @Tool
        String credit(String name, double amount) {
            calls.add("credit:" + name);
            return "credited";
        }

        @CompensateFor("credit")
        void uncredit(String name, double amount) {
            calls.add("uncredit:" + name);
            throw uncreditFailure;
        }

        @Tool
        String withdraw(String name, double amount) {
            calls.add("withdraw:" + name);
            thrown = new InsufficientFundsException();
            throw thrown;
        }
    }

    // cancels the invocation while it runs, through the handle of the round it was requested in
    static class CancellingBank {

        final List<String> calls = new CopyOnWriteArrayList<>();
        volatile StreamingHandle streamingHandle;

        @Tool
        String credit(String name, double amount) {
            calls.add("credit:" + name);
            streamingHandle.cancel();
            calls.add("credit finished");
            return "credited";
        }

        @CompensateFor("credit")
        void uncredit(String name, double amount) {
            calls.add("uncredit:" + name);
        }

        @Tool
        String withdraw(String name, double amount) {
            calls.add("withdraw:" + name);
            return "withdrawn";
        }
    }

    /**
     * A bank whose credit tool waits until {@link #release} is released, so that the withdraw of the same round
     * stays in the queue of a tool executor with a single thread.
     */
    static class QueueingBank {

        final List<String> calls = new CopyOnWriteArrayList<>();
        final CountDownLatch started = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);

        @Tool
        String credit(String name, double amount) {
            calls.add("credit:" + name);
            started.countDown();
            try {
                release.await(10, SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            calls.add("credit finished");
            return "credited";
        }

        @CompensateFor("credit")
        void uncredit(String name, double amount) {
            calls.add("uncredit:" + name);
        }

        @Tool
        String withdraw(String name, double amount) {
            calls.add("withdraw:" + name);
            return "withdrawn";
        }
    }

    static class SlowBank {

        final List<String> calls = new CopyOnWriteArrayList<>();
        final CountDownLatch started = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);

        @Tool
        String credit(String name, double amount) {
            calls.add("credit:" + name);
            started.countDown();
            try {
                release.await(10, SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            calls.add("credit finished");
            return "credited";
        }

        @CompensateFor("credit")
        void uncredit(String name, double amount) {
            calls.add("uncredit:" + name);
        }
    }

    // runs in every AI service mode: the non-blocking modes execute it on the thread that calls executeAsync
    abstract static class BlockingToolExecutor implements ToolExecutor {

        @Override
        public CompletableFuture<ToolExecutionResult> executeAsync(
                ToolExecutionRequest request, InvocationContext context) {
            try {
                return CompletableFuture.completedFuture(executeWithContext(request, context));
            } catch (Throwable e) {
                return CompletableFuture.failedFuture(e);
            }
        }
    }

    // its tools are not @Tool methods: credit has a compensating action configured on its AiServiceTool
    static class BankWithToolExecutors {

        final List<String> calls = new CopyOnWriteArrayList<>();
        final InsufficientFundsException thrown = new InsufficientFundsException();
        final CountDownLatch credited = new CountDownLatch(1);
        final CountDownLatch reserveStarted = new CountDownLatch(1);
        final CountDownLatch releaseReserve = new CountDownLatch(1);
        volatile RuntimeException uncreditFailure;
        volatile InvocationContext uncreditContext;

        final ToolExecutor credit = new BlockingToolExecutor() {

            @Override
            public String execute(ToolExecutionRequest request, Object memoryId) {
                calls.add("credit");
                credited.countDown();
                return "credited";
            }

        };

        final ToolCompensatingAction uncredit = toolExecution -> {
            calls.add("uncredit:" + toolExecution.result());
            uncreditContext = toolExecution.invocationContext();
            if (uncreditFailure != null) {
                throw uncreditFailure;
            }
            return CompletableFuture.completedFuture(null);
        };

        final ToolExecutor reserve = new BlockingToolExecutor() {

            @Override
            public String execute(ToolExecutionRequest request, Object memoryId) {
                calls.add("reserve");
                reserveStarted.countDown();
                try {
                    releaseReserve.await(10, SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return "reserved";
            }
        };

        final ToolExecutor withdraw = new BlockingToolExecutor() {

            @Override
            public String execute(ToolExecutionRequest request, Object memoryId) {
                calls.add("withdraw");
                throw thrown;
            }
        };

        List<AiServiceTool> tools() {
            return tools(tool("reserve", reserve));
        }

        List<AiServiceTool> tools(AiServiceTool reserveTool) {
            return List.of(
                    tool("credit", credit).toBuilder().compensatingAction(uncredit).build(),
                    reserveTool,
                    tool("withdraw", withdraw));
        }

    }

    // a store with blocking methods only, as many custom stores are
    static class SyncOnlyMemory implements ChatMemory {

        private final ChatMemory delegate = MessageWindowChatMemory.withMaxMessages(20);

        @Override
        public Object id() {
            return delegate.id();
        }

        @Override
        public void add(ChatMessage message) {
            delegate.add(message);
        }

        @Override
        public void set(Iterable<ChatMessage> messages) {
            delegate.set(messages);
        }

        @Override
        public List<ChatMessage> messages() {
            return delegate.messages();
        }

        @Override
        public void clear() {
            delegate.clear();
        }
    }

    // a store that cannot be written to while it is being rolled back
    static class MemoryFailingOnRewrite implements ChatMemory {

        private final ChatMemory delegate = MessageWindowChatMemory.withMaxMessages(20);

        @Override
        public Object id() {
            return delegate.id();
        }

        @Override
        public void add(ChatMessage message) {
            delegate.add(message);
        }

        @Override
        public List<ChatMessage> messages() {
            return delegate.messages();
        }

        @Override
        public void clear() {
            delegate.clear();
        }

        @Override
        public CompletableFuture<Void> addAsync(List<ChatMessage> messages) {
            return delegate.addAsync(messages);
        }

        @Override
        public CompletableFuture<List<ChatMessage>> messagesAsync() {
            return delegate.messagesAsync();
        }

        @Override
        public void set(Iterable<ChatMessage> messages) {
            throw new IllegalStateException("store is down");
        }

        @Override
        public CompletableFuture<Void> setAsync(List<ChatMessage> messages) {
            return CompletableFuture.failedFuture(new IllegalStateException("store is down"));
        }
    }

    enum SavingFailure {
        READING_THE_SAVED_RESULTS,
        ADDING_THE_SECOND_RESULT
    }

    // fails while the results of a round are saved, once the first one is added: it cannot add the next result, or it
    // cannot be read until the tools are rolled back
    static class MemoryFailingAfterTheFirstToolResult extends SyncOnlyMemory {

        private final SavingFailure failure;
        private final BooleanSupplier rolledBack;

        MemoryFailingAfterTheFirstToolResult(SavingFailure failure, BooleanSupplier rolledBack) {
            this.failure = failure;
            this.rolledBack = rolledBack;
        }

        @Override
        public void add(ChatMessage message) {
            if (failure == SavingFailure.ADDING_THE_SECOND_RESULT
                    && message instanceof ToolExecutionResultMessage
                    && hasToolResult()) {
                throw new IllegalStateException("store is down");
            }
            super.add(message);
        }

        @Override
        public List<ChatMessage> messages() {
            if (failure == SavingFailure.READING_THE_SAVED_RESULTS && hasToolResult() && !rolledBack.getAsBoolean()) {
                throw new IllegalStateException("store is down");
            }
            return super.messages();
        }

        private boolean hasToolResult() {
            return super.messages().stream().anyMatch(message -> message instanceof ToolExecutionResultMessage);
        }
    }

    // saves the tool results only once it is released, and then cannot be read until the tools are rolled back
    static class MemorySavingToolResultsOnceReleasedAndFailingToReadThem implements ChatMemory {

        private final ChatMemory delegate = MessageWindowChatMemory.withMaxMessages(20);
        private final BooleanSupplier rolledBack;
        final CountDownLatch savingToolResults = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);

        MemorySavingToolResultsOnceReleasedAndFailingToReadThem(BooleanSupplier rolledBack) {
            this.rolledBack = rolledBack;
        }

        @Override
        public Object id() {
            return delegate.id();
        }

        @Override
        public void add(ChatMessage message) {
            delegate.add(message);
        }

        @Override
        public List<ChatMessage> messages() {
            return delegate.messages();
        }

        @Override
        public void clear() {
            delegate.clear();
        }

        @Override
        public CompletableFuture<Void> addAsync(List<ChatMessage> messages) {
            if (messages.stream().noneMatch(message -> message instanceof ToolExecutionResultMessage)) {
                return delegate.addAsync(messages);
            }
            savingToolResults.countDown();
            return CompletableFuture.runAsync(() -> {
                        try {
                            release.await(10, SECONDS);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    })
                    .thenCompose(ignored -> delegate.addAsync(messages));
        }

        @Override
        public CompletableFuture<List<ChatMessage>> messagesAsync() {
            boolean hasToolResult =
                    delegate.messages().stream().anyMatch(message -> message instanceof ToolExecutionResultMessage);
            if (hasToolResult && !rolledBack.getAsBoolean()) {
                return CompletableFuture.failedFuture(new IllegalStateException("store is down"));
            }
            return delegate.messagesAsync();
        }

        @Override
        public CompletableFuture<Void> setAsync(List<ChatMessage> messages) {
            return delegate.setAsync(messages);
        }
    }

    enum CancellationWhileSaving {
        WHILE_THE_FIRST_RESULT_IS_ADDED,
        ONCE_THE_RESULTS_ARE_ADDED
    }

    // cancels the invocation while the results of a round are saved: when the first tool result is added, or when the
    // messages are read once the results are added
    static class MemoryCancellingWhileSaving extends SyncOnlyMemory {

        private final CancellationWhileSaving moment;
        private final AtomicBoolean cancelled = new AtomicBoolean();
        volatile StreamingHandle streamingHandle;

        MemoryCancellingWhileSaving(CancellationWhileSaving moment) {
            this.moment = moment;
        }

        @Override
        public void add(ChatMessage message) {
            if (moment == CancellationWhileSaving.WHILE_THE_FIRST_RESULT_IS_ADDED
                    && message instanceof ToolExecutionResultMessage) {
                cancelOnce();
            }
            super.add(message);
        }

        @Override
        public List<ChatMessage> messages() {
            List<ChatMessage> messages = super.messages();
            if (moment == CancellationWhileSaving.ONCE_THE_RESULTS_ARE_ADDED
                    && messages.stream().anyMatch(message -> message instanceof ToolExecutionResultMessage)) {
                cancelOnce();
            }
            return messages;
        }

        private void cancelOnce() {
            if (cancelled.compareAndSet(false, true)) {
                streamingHandle.cancel();
            }
        }
    }

    // a store that cannot save tool results
    static class MemoryFailingToSaveToolResults extends SyncOnlyMemory {

        final IllegalStateException failure = new IllegalStateException("store is down");

        @Override
        public void add(ChatMessage message) {
            if (message instanceof ToolExecutionResultMessage) {
                throw failure;
            }
            super.add(message);
        }
    }

    // saves the tool results only once it is released, and then fails to save them
    static class MemoryFailingToSaveToolResultsOnceReleased implements ChatMemory {

        private final ChatMemory delegate = MessageWindowChatMemory.withMaxMessages(20);
        final CountDownLatch savingToolResults = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);

        @Override
        public Object id() {
            return delegate.id();
        }

        @Override
        public void add(ChatMessage message) {
            delegate.add(message);
        }

        @Override
        public List<ChatMessage> messages() {
            return delegate.messages();
        }

        @Override
        public void clear() {
            delegate.clear();
        }

        @Override
        public CompletableFuture<Void> addAsync(List<ChatMessage> messages) {
            if (messages.stream().noneMatch(message -> message instanceof ToolExecutionResultMessage)) {
                return delegate.addAsync(messages);
            }
            savingToolResults.countDown();
            return CompletableFuture.runAsync(() -> {
                try {
                    release.await(10, SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                throw new IllegalStateException("store is down");
            });
        }

        @Override
        public CompletableFuture<List<ChatMessage>> messagesAsync() {
            return delegate.messagesAsync();
        }

        @Override
        public CompletableFuture<Void> setAsync(List<ChatMessage> messages) {
            return delegate.setAsync(messages);
        }
    }

    // runs the first tasks on the calling thread, and rejects the others
    static class ExecutorRejectingAfter implements Executor {

        private final AtomicInteger accepted;

        ExecutorRejectingAfter(int accepted) {
            this.accepted = new AtomicInteger(accepted);
        }

        @Override
        public void execute(Runnable task) {
            if (accepted.getAndDecrement() <= 0) {
                throw new RejectedExecutionException("no more tasks");
            }
            task.run();
        }
    }

    // runs the tasks on the calling thread, and rejects only the given one (the first one is 1)
    static class ExecutorRejectingOnly implements Executor {

        private final int rejectedTask;
        private final AtomicInteger tasks = new AtomicInteger();

        ExecutorRejectingOnly(int rejectedTask) {
            this.rejectedTask = rejectedTask;
        }

        @Override
        public void execute(Runnable task) {
            if (tasks.incrementAndGet() == rejectedTask) {
                throw new RejectedExecutionException("no more tasks");
            }
            task.run();
        }
    }

    // runs the first tasks late on another thread, and rejects the others
    static class LateExecutorRejectingAfter implements Executor {

        private final AtomicInteger accepted;

        LateExecutorRejectingAfter(int accepted) {
            this.accepted = new AtomicInteger(accepted);
        }

        @Override
        public void execute(Runnable task) {
            if (accepted.getAndDecrement() <= 0) {
                throw new RejectedExecutionException("no more tasks");
            }
            new Thread(() -> {
                        try {
                            Thread.sleep(300);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                        task.run();
                    })
                    .start();
        }
    }

    enum Mode {
        SYNC,
        TOKEN_STREAM,
        COMPLETABLE_FUTURE,
        REACTIVE
    }

    enum ErrorHandling {
        SEND_TO_LLM,
        FAIL_INVOCATION
    }

    interface SyncAssistant {

        String chat(String message);
    }

    interface TokenStreamAssistant {

        TokenStream chat(String message);
    }

    interface AsyncAssistant {

        CompletableFuture<String> chat(String message);
    }

    interface ReactiveAssistant {

        Flow.Publisher<String> chat(String message);
    }

    static Stream<Arguments> modesAndToolConcurrency() {
        return Stream.of(Mode.values())
                .flatMap(mode -> Stream.of(Arguments.of(mode, false), Arguments.of(mode, true)));
    }

    static Stream<Arguments> modesAndErrorHandling() {
        return Stream.of(Mode.values())
                .flatMap(mode -> Stream.of(ErrorHandling.values()).map(handling -> Arguments.of(mode, handling)));
    }

    static Stream<Arguments> modesErrorHandlingAndToolCallIds() {
        return modesAndErrorHandling()
                .flatMap(arguments -> Stream.of("1", null)
                        .map(id -> Arguments.of(arguments.get()[0], arguments.get()[1], id)));
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void should_roll_back_tools_of_earlier_rounds_before_a_rethrown_tool_error_fails_the_invocation(Mode mode) {

        Bank bank = new Bank();
        ChatMemory memory = MessageWindowChatMemory.withMaxMessages(20);
        List<ToolCompensatedEvent> compensatedEvents = new CopyOnWriteArrayList<>();

        CompletableFuture<String> answer = chat(
                mode,
                List.of(AiMessage.from(CREDIT), AiMessage.from(WITHDRAW), AiMessage.from("done")),
                aiServices -> aiServices
                        .tools(bank)
                        .chatMemory(memory)
                        .compensateOnToolErrors(true)
                        .toolExecutionErrorHandler(ToolExecutionErrorHandler.failInvocation())
                        .registerListener((ToolCompensatedEventListener) compensatedEvents::add));

        assertThat(answer)
                .failsWithin(10, SECONDS)
                .withThrowableOfType(ExecutionException.class)
                .havingRootCause()
                .isSameAs(bank.thrown);
        assertThat(bank.calls).containsExactly("credit:Mario", "withdraw:Mario", "uncredit:Mario");
        assertThat(compensatedEvents).singleElement().satisfies(event -> {
            assertThat(event.request().name()).isEqualTo("credit");
            assertThat(event.resultText()).isEqualTo("credited");
            assertThat(event.reason()).isEqualTo(CompensationReason.TOOL_EXECUTION_FAILED);
        });
        assertThat(toolResultTexts(memory, "credit")).containsExactly(CREDIT_ROLLED_BACK);
    }

    @ParameterizedTest
    @MethodSource("modesAndToolConcurrency")
    void should_roll_back_tools_of_the_same_round_before_a_rethrown_tool_error_fails_the_invocation(
            Mode mode, boolean executeToolsConcurrently) {

        Bank bank = new Bank();
        List<ToolCompensatedEvent> compensatedEvents = new CopyOnWriteArrayList<>();

        CompletableFuture<String> answer = chat(
                mode, List.of(AiMessage.from(CREDIT, WITHDRAW), AiMessage.from("done")), aiServices -> {
                    aiServices
                            .tools(bank)
                            .compensateOnToolErrors(true)
                            .toolExecutionErrorHandler(ToolExecutionErrorHandler.failInvocation())
                            .registerListener((ToolCompensatedEventListener) compensatedEvents::add);
                    if (executeToolsConcurrently) {
                        aiServices.executeToolsConcurrently();
                    }
                });

        assertThat(answer)
                .failsWithin(10, SECONDS)
                .withThrowableOfType(ExecutionException.class)
                .havingRootCause()
                .isSameAs(bank.thrown);
        assertThat(bank.calls).containsExactlyInAnyOrder("credit:Mario", "withdraw:Mario", "uncredit:Mario");
        assertThat(bank.calls).last().isEqualTo("uncredit:Mario");
        assertThat(compensatedEvents).singleElement().satisfies(event -> {
            assertThat(event.request().name()).isEqualTo("credit");
            assertThat(event.reason()).isEqualTo(CompensationReason.TOOL_EXECUTION_FAILED);
        });
    }

    @ParameterizedTest
    @EnumSource(
            value = Mode.class,
            names = {"SYNC", "TOKEN_STREAM"})
    void should_roll_back_before_a_tool_arguments_error_fails_the_invocation_by_default(Mode mode) {

        // in these modes, an error while parsing the tool arguments fails the invocation by default
        Bank bank = new Bank();
        ChatMemory memory = MessageWindowChatMemory.withMaxMessages(20);

        CompletableFuture<String> answer = chat(
                mode,
                List.of(
                        AiMessage.from(CREDIT),
                        AiMessage.from(WITHDRAW_WITH_INVALID_ARGUMENTS),
                        AiMessage.from("done")),
                aiServices -> aiServices.tools(bank).chatMemory(memory).compensateOnToolErrors(true));

        assertInvalidArgumentsFailure(answer);
        assertThat(bank.calls).containsExactly("credit:Mario", "uncredit:Mario");
        assertThat(toolResultTexts(memory, "credit")).containsExactly(CREDIT_ROLLED_BACK);
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void should_roll_back_before_a_tool_arguments_error_fails_the_invocation(Mode mode) {

        Bank bank = new Bank();
        ChatMemory memory = MessageWindowChatMemory.withMaxMessages(20);

        CompletableFuture<String> answer = chat(
                mode,
                List.of(
                        AiMessage.from(CREDIT),
                        AiMessage.from(WITHDRAW_WITH_INVALID_ARGUMENTS),
                        AiMessage.from("done")),
                aiServices -> aiServices
                        .tools(bank)
                        .chatMemory(memory)
                        .compensateOnToolErrors(true)
                        .toolArgumentsErrorHandler(ToolArgumentsErrorHandler.failInvocation()));

        assertInvalidArgumentsFailure(answer);
        assertThat(bank.calls).containsExactly("credit:Mario", "uncredit:Mario");
        assertThat(toolResultTexts(memory, "credit")).containsExactly(CREDIT_ROLLED_BACK);
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void should_roll_back_when_a_tool_error_is_sent_to_the_llm(Mode mode) {

        Bank bank = new Bank();
        ChatMemory memory = MessageWindowChatMemory.withMaxMessages(20);
        List<ToolCompensatedEvent> compensatedEvents = new CopyOnWriteArrayList<>();

        CompletableFuture<String> answer = chat(
                mode,
                List.of(AiMessage.from(CREDIT), AiMessage.from(WITHDRAW), AiMessage.from("done")),
                aiServices -> aiServices
                        .tools(bank)
                        .chatMemory(memory)
                        .compensateOnToolErrors(true)
                        .toolExecutionErrorHandler(ToolExecutionErrorHandler.sendExceptionMessageToLlm())
                        .registerListener((ToolCompensatedEventListener) compensatedEvents::add));

        assertThat(answer).succeedsWithin(10, SECONDS).isEqualTo("done");
        assertThat(bank.calls).containsExactly("credit:Mario", "withdraw:Mario", "uncredit:Mario");
        assertThat(compensatedEvents).singleElement().satisfies(event -> {
            assertThat(event.request().name()).isEqualTo("credit");
            assertThat(event.reason()).isEqualTo(CompensationReason.TOOL_EXECUTION_FAILED);
        });
        assertThat(toolResultTexts(memory, "credit")).containsExactly(CREDIT_ROLLED_BACK);
        assertThat(toolResultTexts(memory, "withdraw")).containsExactly("insufficient funds");
    }

    @ParameterizedTest
    @MethodSource("modesErrorHandlingAndToolCallIds")
    void should_rewrite_the_result_of_this_invocation_when_tool_call_ids_are_repeated_or_missing(
            Mode mode, ErrorHandling errorHandling, String toolCallId) throws Exception {

        // an earlier turn of the conversation has the same tool call, with the same id or without an id
        ToolExecutionRequest credit = CREDIT.toBuilder().id(toolCallId).build();
        ToolExecutionRequest withdraw = WITHDRAW.toBuilder().id(toolCallId == null ? null : "2").build();
        ChatMemory memory = MessageWindowChatMemory.withMaxMessages(20);
        memory.add(UserMessage.from("transfer"));
        memory.add(AiMessage.from(credit));
        memory.add(ToolExecutionResultMessage.builder()
                .id(toolCallId)
                .toolName("credit")
                .text("credited")
                .build());
        memory.add(AiMessage.from("transferred"));
        Bank bank = new Bank();

        CompletableFuture<String> answer = chat(
                mode,
                List.of(AiMessage.from(credit), AiMessage.from(withdraw), AiMessage.from("done")),
                aiServices -> aiServices
                        .tools(bank)
                        .chatMemory(memory)
                        .compensateOnToolErrors(true)
                        .toolExecutionErrorHandler(
                                errorHandling == ErrorHandling.SEND_TO_LLM
                                        ? ToolExecutionErrorHandler.sendExceptionMessageToLlm()
                                        : ToolExecutionErrorHandler.failInvocation()));

        if (errorHandling == ErrorHandling.SEND_TO_LLM) {
            assertThat(answer).succeedsWithin(10, SECONDS).isEqualTo("done");
        } else {
            assertThat(failureOf(answer)).isSameAs(bank.thrown);
            assertThat(bank.thrown.getSuppressed()).isEmpty();
        }
        assertThat(bank.calls).containsExactly("credit:Mario", "withdraw:Mario", "uncredit:Mario");
        assertThat(toolResultTexts(memory, "credit")).containsExactly("credited", CREDIT_ROLLED_BACK);
    }

    @ParameterizedTest
    @MethodSource("modesErrorHandlingAndToolCallIds")
    void should_not_rewrite_the_result_of_an_earlier_turn_when_a_tool_of_the_failing_round_is_rolled_back(
            Mode mode, ErrorHandling errorHandling, String toolCallId) throws Exception {

        // an earlier turn of the conversation has the same tool call and result, with the same id or without an id
        ToolExecutionRequest credit = CREDIT.toBuilder().id(toolCallId).build();
        ToolExecutionRequest withdraw = WITHDRAW.toBuilder().id(toolCallId == null ? null : "2").build();
        ChatMemory memory = MessageWindowChatMemory.withMaxMessages(20);
        memory.add(UserMessage.from("transfer"));
        memory.add(AiMessage.from(credit));
        memory.add(ToolExecutionResultMessage.builder()
                .id(toolCallId)
                .toolName("credit")
                .text("credited")
                .isError(false)
                .build());
        memory.add(AiMessage.from("transferred"));
        Bank bank = new Bank();

        CompletableFuture<String> answer = chat(
                mode,
                List.of(AiMessage.from(credit, withdraw), AiMessage.from("done")),
                aiServices -> aiServices
                        .tools(bank)
                        .chatMemory(memory)
                        .compensateOnToolErrors(true)
                        .toolExecutionErrorHandler(
                                errorHandling == ErrorHandling.SEND_TO_LLM
                                        ? ToolExecutionErrorHandler.sendExceptionMessageToLlm()
                                        : ToolExecutionErrorHandler.failInvocation()));

        if (errorHandling == ErrorHandling.SEND_TO_LLM) {
            assertThat(answer).succeedsWithin(10, SECONDS).isEqualTo("done");
        } else {
            assertThat(failureOf(answer)).isSameAs(bank.thrown);
            // the results of the failing round are saved too, so that no tool call is left without a result
            assertThat(toolResultTexts(memory, "withdraw"))
                    .containsExactly("Tool 'withdraw' failed, so the request was stopped");
        }
        assertThat(toolResultTexts(memory, "credit")).containsExactly("credited", CREDIT_ROLLED_BACK);
        assertThat(bank.calls).containsExactlyInAnyOrder("credit:Mario", "withdraw:Mario", "uncredit:Mario");
    }

    @ParameterizedTest
    @MethodSource("modesAndErrorHandling")
    void should_rewrite_the_result_of_each_rolled_back_tool_when_a_tool_call_id_repeats_in_the_invocation(
            Mode mode, ErrorHandling errorHandling) throws Exception {

        // some providers number the tool calls of each response from 0
        ChatMemory memory = MessageWindowChatMemory.withMaxMessages(20);
        Bank bank = new Bank();

        CompletableFuture<String> answer = chat(
                mode,
                List.of(
                        AiMessage.from(RESERVE.toBuilder().id("0").build()),
                        AiMessage.from(
                                CREDIT.toBuilder().id("0").build(),
                                WITHDRAW.toBuilder().id("1").build()),
                        AiMessage.from("done")),
                aiServices -> aiServices
                        .tools(bank)
                        .chatMemory(memory)
                        .compensateOnToolErrors(true)
                        .toolExecutionErrorHandler(
                                errorHandling == ErrorHandling.SEND_TO_LLM
                                        ? ToolExecutionErrorHandler.sendExceptionMessageToLlm()
                                        : ToolExecutionErrorHandler.failInvocation()));

        if (errorHandling == ErrorHandling.SEND_TO_LLM) {
            assertThat(answer).succeedsWithin(10, SECONDS).isEqualTo("done");
        } else {
            assertThat(failureOf(answer)).isSameAs(bank.thrown);
        }
        assertThat(toolResultTexts(memory, "credit")).containsExactly(CREDIT_ROLLED_BACK);
        assertThat(toolResultTexts(memory, "reserve")).containsExactly(RESERVE_ROLLED_BACK);
        assertThat(bank.calls)
                .containsExactlyInAnyOrder(
                        "reserve:Mario", "credit:Mario", "withdraw:Mario", "uncredit:Mario", "unreserve:Mario");
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void should_give_each_rolled_back_tool_its_own_result_when_tool_calls_have_no_id(Mode mode) {

        // two identical calls without an id; the rollback of the second one runs first, and fails
        ToolExecutionRequest credit = CREDIT.toBuilder().id(null).build();
        ToolExecutionRequest withdraw = WITHDRAW.toBuilder().id(null).build();
        ChatMemory memory = MessageWindowChatMemory.withMaxMessages(20);
        BankWithFirstUncreditFailing bank = new BankWithFirstUncreditFailing();

        CompletableFuture<String> answer = chat(
                mode,
                List.of(
                        AiMessage.from(credit),
                        AiMessage.from(credit),
                        AiMessage.from(withdraw),
                        AiMessage.from("done")),
                aiServices -> aiServices
                        .tools(bank)
                        .chatMemory(memory)
                        .compensateOnToolErrors(true)
                        .toolExecutionErrorHandler(ToolExecutionErrorHandler.sendExceptionMessageToLlm()));

        assertThat(answer).succeedsWithin(10, SECONDS).isEqualTo("done");
        assertThat(bank.calls)
                .containsExactly(
                        "credit:Mario", "credit:Mario", "withdraw:Mario", "uncredit:Mario", "uncredit:Mario");
        assertThat(toolResultTexts(memory, "credit")).containsExactly(CREDIT_ROLLED_BACK, CREDIT_ROLLBACK_FAILED);
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void should_add_a_failure_while_rolling_back_as_suppressed_to_the_rethrown_tool_error(Mode mode) {

        Bank bank = new Bank();
        List<ToolCompensatedEvent> compensatedEvents = new CopyOnWriteArrayList<>();

        CompletableFuture<String> answer = chat(
                mode,
                List.of(AiMessage.from(CREDIT), AiMessage.from(WITHDRAW), AiMessage.from("done")),
                aiServices -> aiServices
                        .tools(bank)
                        .chatMemory(new MemoryFailingOnRewrite())
                        .compensateOnToolErrors(true)
                        .toolExecutionErrorHandler(ToolExecutionErrorHandler.failInvocation())
                        .registerListener((ToolCompensatedEventListener) compensatedEvents::add));

        assertThat(answer)
                .failsWithin(10, SECONDS)
                .withThrowableOfType(ExecutionException.class)
                .havingRootCause()
                .isSameAs(bank.thrown);
        assertThat(bank.thrown.getSuppressed()).singleElement().satisfies(suppressed -> assertThat(suppressed)
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("store is down"));
        assertThat(bank.calls).containsExactly("credit:Mario", "withdraw:Mario", "uncredit:Mario");
        // credit was rolled back, although its result in the chat memory could not be rewritten
        assertThat(compensatedEvents).singleElement().satisfies(event -> {
            assertThat(event.request().name()).isEqualTo("credit");
            assertThat(event.reason()).isEqualTo(CompensationReason.TOOL_EXECUTION_FAILED);
            assertThat(event.compensationError()).isNull();
        });
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void should_roll_back_before_failing_when_the_tool_executor_rejects_a_tool(Mode mode) {

        // the sync mode runs a single tool call itself, and only the tool calls of a round with several on the executor
        Executor executor = new ExecutorRejectingAfter(mode == Mode.SYNC ? 1 : 2);
        Bank bank = new Bank();
        List<ToolCompensatedEvent> compensatedEvents = new CopyOnWriteArrayList<>();

        CompletableFuture<String> answer = chat(
                mode,
                List.of(AiMessage.from(CREDIT), AiMessage.from(SECOND_CREDIT, WITHDRAW), AiMessage.from("done")),
                aiServices -> aiServices
                        .tools(bank)
                        .executeToolsConcurrently(executor)
                        .compensateOnToolErrors(true)
                        .registerListener((ToolCompensatedEventListener) compensatedEvents::add));

        assertThat(answer)
                .failsWithin(10, SECONDS)
                .withThrowableOfType(ExecutionException.class)
                .havingRootCause()
                .isInstanceOf(RejectedExecutionException.class);
        assertThat(bank.calls).containsExactly("credit:Mario", "credit:Mario", "uncredit:Mario", "uncredit:Mario");
        assertThat(compensatedEvents)
                .extracting(event -> event.request().id())
                .containsExactlyInAnyOrder("1", "3");
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void should_wait_for_the_started_tools_when_the_tool_executor_rejects_a_tool_without_compensation(Mode mode) {

        // the sync mode runs a single tool call itself, and only the tool calls of a round with several on the executor
        Executor executor = new LateExecutorRejectingAfter(mode == Mode.SYNC ? 1 : 2);
        Bank bank = new Bank();
        List<ToolExecutedEvent> executedEvents = new CopyOnWriteArrayList<>();

        CompletableFuture<String> answer = chat(
                mode,
                List.of(AiMessage.from(CREDIT), AiMessage.from(SECOND_CREDIT, WITHDRAW), AiMessage.from("done")),
                aiServices -> aiServices
                        .tools(bank)
                        .executeToolsConcurrently(executor)
                        .registerListener((ToolExecutedEventListener) executedEvents::add));

        assertThat(answer)
                .failsWithin(10, SECONDS)
                .withThrowableOfType(ExecutionException.class)
                .havingRootCause()
                .isInstanceOf(RejectedExecutionException.class);
        // the second credit, started before withdraw was rejected, has finished before the invocation failed
        assertThat(bank.calls).containsExactly("credit:Mario", "credit:Mario");
        assertThat(executedEvents)
                .extracting(event -> event.request().id(), ToolExecutedEvent::isError)
                .containsExactlyInAnyOrder(tuple("1", false), tuple("3", false), tuple("2", true));
    }

    static Stream<Arguments> modesWithAndWithoutCompensation() {
        return Stream.of(Mode.values())
                .flatMap(mode -> Stream.of(Arguments.of(mode, false), Arguments.of(mode, true)));
    }

    @ParameterizedTest
    @MethodSource("modesWithAndWithoutCompensation")
    void should_still_run_the_later_tool_calls_of_the_response_when_the_tool_executor_rejects_one(
            Mode mode, boolean compensateOnToolErrors) {

        // the second of the three tool calls of the response is rejected
        Executor executor = new ExecutorRejectingOnly(2);
        Bank bank = new Bank();
        List<ToolExecutedEvent> executedEvents = new CopyOnWriteArrayList<>();
        List<ToolCompensatedEvent> compensatedEvents = new CopyOnWriteArrayList<>();

        CompletableFuture<String> answer = chat(
                mode,
                List.of(AiMessage.from(CREDIT, SECOND_CREDIT, CREDIT_FOR_LUIGI), AiMessage.from("done")),
                aiServices -> aiServices
                        .tools(bank)
                        .executeToolsConcurrently(executor)
                        .compensateOnToolErrors(compensateOnToolErrors)
                        .registerListener((ToolExecutedEventListener) executedEvents::add)
                        .registerListener((ToolCompensatedEventListener) compensatedEvents::add));

        assertThat(answer)
                .failsWithin(10, SECONDS)
                .withThrowableOfType(ExecutionException.class)
                .havingRootCause()
                .isInstanceOf(RejectedExecutionException.class);
        assertThat(executedEvents)
                .extracting(event -> event.request().id(), ToolExecutedEvent::isError)
                .containsExactlyInAnyOrder(tuple("1", false), tuple("3", true), tuple("6", false));
        if (compensateOnToolErrors) {
            assertThat(bank.calls)
                    .containsExactly("credit:Mario", "credit:Luigi", "uncredit:Luigi", "uncredit:Mario");
            assertThat(compensatedEvents)
                    .extracting(event -> event.request().id())
                    .containsExactlyInAnyOrder("1", "6");
        } else {
            assertThat(bank.calls).containsExactly("credit:Mario", "credit:Luigi");
            assertThat(compensatedEvents).isEmpty();
        }
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void should_say_in_the_chat_memory_that_rolling_back_a_tool_failed(Mode mode) {

        BankWithFailingUncredit bank = new BankWithFailingUncredit();
        ChatMemory memory = MessageWindowChatMemory.withMaxMessages(20);
        List<ToolCompensatedEvent> compensatedEvents = new CopyOnWriteArrayList<>();

        CompletableFuture<String> answer = chat(
                mode,
                List.of(AiMessage.from(RESERVE), AiMessage.from(CREDIT, WITHDRAW), AiMessage.from("done")),
                aiServices -> aiServices
                        .tools(bank)
                        .chatMemory(memory)
                        .compensateOnToolErrors(true)
                        .toolExecutionErrorHandler(ToolExecutionErrorHandler.sendExceptionMessageToLlm())
                        .registerListener((ToolCompensatedEventListener) compensatedEvents::add));

        assertThat(answer).succeedsWithin(10, SECONDS).isEqualTo("done");
        // the failing rollback of credit does not stop the rollback of reserve
        assertCallsOfFailedRollback(bank);
        assertCompensationErrorsOfFailedRollback(compensatedEvents, bank);
        // credit is a result of the round that failed, reserve one of an earlier round
        assertThat(toolResultTexts(memory, "credit")).containsExactly(CREDIT_ROLLBACK_FAILED);
        assertThat(toolResultTexts(memory, "reserve")).containsExactly(RESERVE_ROLLED_BACK);
        assertThat(toolResultTexts(memory, "withdraw")).containsExactly("insufficient funds");
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void should_add_the_error_of_a_failed_rollback_as_suppressed_to_the_tool_error_that_fails_the_invocation(
            Mode mode) throws Exception {

        BankWithFailingUncredit bank = new BankWithFailingUncredit();
        ChatMemory memory = MessageWindowChatMemory.withMaxMessages(20);
        List<ToolCompensatedEvent> compensatedEvents = new CopyOnWriteArrayList<>();

        CompletableFuture<String> answer = chat(
                mode,
                List.of(AiMessage.from(RESERVE), AiMessage.from(CREDIT, WITHDRAW), AiMessage.from("done")),
                aiServices -> aiServices
                        .tools(bank)
                        .chatMemory(memory)
                        .compensateOnToolErrors(true)
                        .toolExecutionErrorHandler(ToolExecutionErrorHandler.failInvocation())
                        .registerListener((ToolCompensatedEventListener) compensatedEvents::add));

        Throwable failure = failureOf(answer);
        assertThat(failure).isSameAs(bank.thrown);
        assertThat(failure.getSuppressed()).singleElement().isSameAs(bank.uncreditFailure);
        assertCallsOfFailedRollback(bank);
        assertCompensationErrorsOfFailedRollback(compensatedEvents, bank);
        assertThat(toolResultTexts(memory, "reserve")).containsExactly(RESERVE_ROLLED_BACK);
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void should_add_the_error_of_a_failed_rollback_as_suppressed_also_when_rewriting_the_chat_memory_fails(
            Mode mode) throws Exception {

        BankWithFailingUncredit bank = new BankWithFailingUncredit();
        List<ToolCompensatedEvent> compensatedEvents = new CopyOnWriteArrayList<>();

        CompletableFuture<String> answer = chat(
                mode,
                List.of(AiMessage.from(RESERVE), AiMessage.from(CREDIT, WITHDRAW), AiMessage.from("done")),
                aiServices -> aiServices
                        .tools(bank)
                        .chatMemory(new MemoryFailingOnRewrite())
                        .compensateOnToolErrors(true)
                        .toolExecutionErrorHandler(ToolExecutionErrorHandler.failInvocation())
                        .registerListener((ToolCompensatedEventListener) compensatedEvents::add));

        Throwable failure = failureOf(answer);
        assertThat(failure).isSameAs(bank.thrown);
        assertThat(failure.getSuppressed()).hasSize(2);
        assertThat(failure.getSuppressed()[0]).isSameAs(bank.uncreditFailure);
        assertThat(failure.getSuppressed()[1])
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("store is down");
        assertCallsOfFailedRollback(bank);
        // the events are fired although the chat memory could not be rewritten
        assertCompensationErrorsOfFailedRollback(compensatedEvents, bank);
    }

    @ParameterizedTest
    @EnumSource(
            value = Mode.class,
            names = {"COMPLETABLE_FUTURE", "REACTIVE"})
    void should_fire_the_compensated_events_after_a_cancellation_also_when_rewriting_the_chat_memory_fails(Mode mode)
            throws Exception {

        BankWithFailingUncreditAndSlowReserve bank = new BankWithFailingUncreditAndSlowReserve();
        List<ToolCompensatedEvent> compensatedEvents = new CopyOnWriteArrayList<>();
        CountDownLatch rolledBack = new CountDownLatch(2);
        Consumer<AiServices<?>> configurer = aiServices -> aiServices
                .tools(bank)
                .chatMemory(new MemoryFailingOnRewrite())
                .executeToolsConcurrently()
                .compensateOnToolErrors(true)
                .registerListener((ToolCompensatedEventListener) event -> {
                    compensatedEvents.add(event);
                    rolledBack.countDown();
                });
        Runnable cancel = startCancellable(
                mode, List.of(AiMessage.from(CREDIT), AiMessage.from(RESERVE), AiMessage.from("done")), configurer);
        assertThat(bank.reserveStarted.await(10, SECONDS)).isTrue();
        cancel.run();
        bank.releaseReserve.countDown();

        // the result of credit, saved in the first round, cannot be rewritten
        assertThat(rolledBack.await(10, SECONDS)).isTrue();
        assertThat(bank.calls)
                .containsExactly("credit:Mario", "reserve:Mario", "unreserve:Mario", "uncredit:Mario");
        assertThat(compensatedEvents).allSatisfy(event -> {
            assertThat(event.reason()).isEqualTo(CompensationReason.INVOCATION_CANCELLED);
            if (event.request().name().equals("credit")) {
                assertThat(event.compensationError()).isSameAs(bank.uncreditFailure);
            } else {
                assertThat(event.compensationError()).isNull();
            }
        });
    }

    static Stream<Arguments> modesAndFailingCompensatingActions() {
        return Stream.of(Mode.values())
                .flatMap(mode -> Stream.of(
                        Arguments.of(mode, new BankWithFailingUncreditTakingTheToolExecution()),
                        Arguments.of(mode, new BankWithUncreditReturningAFailedFuture()),
                        Arguments.of(mode, new BankWithUncreditTakingTheToolExecutionReturningAFailedFutureBox()),
                        Arguments.of(mode, new BankWithUncreditTakingTheToolExecutionFailingWithAToolExecutionException())));
    }

    @ParameterizedTest
    @MethodSource("modesAndFailingCompensatingActions")
    void should_report_the_error_the_compensating_action_failed_with(Mode mode, Object bank) throws Exception {

        Throwable uncreditFailure;
        if (bank instanceof BankWithFailingUncreditTakingTheToolExecution taking) {
            uncreditFailure = taking.uncreditFailure;
        } else if (bank instanceof BankWithUncreditReturningAFailedFuture returning) {
            uncreditFailure = returning.uncreditFailure;
        } else if (bank instanceof BankWithUncreditTakingTheToolExecutionFailingWithAToolExecutionException failing) {
            uncreditFailure = failing.uncreditFailure;
        } else {
            uncreditFailure = ((BankWithUncreditTakingTheToolExecutionReturningAFailedFutureBox) bank).uncreditFailure;
        }
        List<ToolCompensatedEvent> compensatedEvents = new CopyOnWriteArrayList<>();

        CompletableFuture<String> answer = chat(
                mode,
                List.of(AiMessage.from(CREDIT), AiMessage.from(WITHDRAW), AiMessage.from("done")),
                aiServices -> aiServices
                        .tools(bank)
                        .compensateOnToolErrors(true)
                        .toolExecutionErrorHandler(ToolExecutionErrorHandler.failInvocation())
                        .registerListener((ToolCompensatedEventListener) compensatedEvents::add));

        Throwable failure = failureOf(answer);
        assertThat(failure).isInstanceOf(InsufficientFundsException.class);
        assertThat(failure.getSuppressed()).singleElement().isSameAs(uncreditFailure);
        assertThat(compensatedEvents)
                .singleElement()
                .satisfies(event -> assertThat(event.compensationError()).isSameAs(uncreditFailure));
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void should_wait_for_a_compensating_action_that_takes_the_tool_execution_and_returns_an_adapted_type(Mode mode) {

        BankWithLateUncreditTakingTheToolExecution bank = new BankWithLateUncreditTakingTheToolExecution();
        List<ToolCompensatedEvent> compensatedEvents = new CopyOnWriteArrayList<>();

        CompletableFuture<String> answer = chat(
                mode,
                List.of(AiMessage.from(CREDIT), AiMessage.from(WITHDRAW), AiMessage.from("done")),
                aiServices -> aiServices
                        .tools(bank)
                        .compensateOnToolErrors(true)
                        .toolExecutionErrorHandler(ToolExecutionErrorHandler.failInvocation())
                        .registerListener((ToolCompensatedEventListener) compensatedEvents::add));

        assertThat(answer)
                .failsWithin(10, SECONDS)
                .withThrowableOfType(ExecutionException.class)
                .havingRootCause()
                .isInstanceOf(InsufficientFundsException.class);
        // the rollback has finished before the invocation failed
        assertThat(bank.calls).containsExactly("credit:Mario", "withdraw:Mario", "uncredit:1");
        assertThat(compensatedEvents)
                .singleElement()
                .satisfies(event -> assertThat(event.compensationError()).isNull());
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void should_roll_back_before_failing_when_the_llm_calls_a_tool_that_does_not_exist(Mode mode) {

        // by default, a call to a tool that does not exist fails the invocation
        ToolExecutionRequest unknownTool = ToolExecutionRequest.builder()
                .id("5")
                .name("transfer")
                .arguments("{}")
                .build();
        Bank bank = new Bank();
        List<ToolCompensatedEvent> compensatedEvents = new CopyOnWriteArrayList<>();

        CompletableFuture<String> answer = chat(
                mode,
                List.of(AiMessage.from(CREDIT), AiMessage.from(unknownTool), AiMessage.from("done")),
                aiServices -> aiServices
                        .tools(bank)
                        .compensateOnToolErrors(true)
                        .registerListener((ToolCompensatedEventListener) compensatedEvents::add));

        assertThat(answer)
                .failsWithin(10, SECONDS)
                .withThrowableOfType(ExecutionException.class)
                .havingRootCause()
                .withMessageContaining("transfer");
        assertThat(bank.calls).containsExactly("credit:Mario", "uncredit:Mario");
        assertThat(compensatedEvents).singleElement().satisfies(event -> assertThat(event.request().name())
                .isEqualTo("credit"));
    }

    @ParameterizedTest
    @EnumSource(
            value = Mode.class,
            names = {"COMPLETABLE_FUTURE", "REACTIVE"})
    void should_say_in_the_chat_memory_that_rolling_back_a_tool_failed_after_a_cancellation(Mode mode)
            throws Exception {

        BankWithFailingUncreditAndSlowReserve bank = new BankWithFailingUncreditAndSlowReserve();
        ChatMemory memory = MessageWindowChatMemory.withMaxMessages(20);
        List<ToolCompensatedEvent> compensatedEvents = new CopyOnWriteArrayList<>();
        CountDownLatch rolledBack = new CountDownLatch(2);
        Consumer<AiServices<?>> configurer = aiServices -> aiServices
                .tools(bank)
                .chatMemory(memory)
                .executeToolsConcurrently()
                .compensateOnToolErrors(true)
                .registerListener((ToolCompensatedEventListener) event -> {
                    compensatedEvents.add(event);
                    rolledBack.countDown();
                });
        Runnable cancel = startCancellable(
                mode, List.of(AiMessage.from(CREDIT), AiMessage.from(RESERVE), AiMessage.from("done")), configurer);
        assertThat(bank.reserveStarted.await(10, SECONDS)).isTrue();

        await()
                .atMost(10, SECONDS)
                .until(() -> memory.messages()
                        .stream()
                        .filter(m -> m instanceof AiMessage ai && ai.hasToolExecutionRequests()).count() == 2);

        cancel.run();
        bank.releaseReserve.countDown();

        assertThat(rolledBack.await(10, SECONDS)).isTrue();
        assertThat(bank.calls)
                .containsExactly("credit:Mario", "reserve:Mario", "unreserve:Mario", "uncredit:Mario");
        assertThat(compensatedEvents).allSatisfy(event -> {
            assertThat(event.reason()).isEqualTo(CompensationReason.INVOCATION_CANCELLED);
            if (event.request().name().equals("credit")) {
                assertThat(event.compensationError()).isSameAs(bank.uncreditFailure);
            } else {
                assertThat(event.compensationError()).isNull();
            }
        });
        assertThat(toolResultTexts(memory, "credit")).containsExactly(CREDIT_ROLLBACK_FAILED_ON_CANCELLATION);
        assertThat(toolResultTexts(memory, "reserve"))
                .containsExactly(RESERVE_ROLLED_BACK_ON_CANCELLATION);
    }

    static Stream<Arguments> nonBlockingModesAndToolCallIds() {
        return Stream.of(Mode.COMPLETABLE_FUTURE, Mode.REACTIVE)
                .flatMap(mode -> Stream.of("1", null).map(id -> Arguments.of(mode, id)));
    }

    @ParameterizedTest
    @MethodSource("nonBlockingModesAndToolCallIds")
    void should_not_rewrite_the_result_of_an_earlier_turn_when_a_tool_is_rolled_back_after_a_cancellation(
            Mode mode, String toolCallId) throws Exception {

        // an earlier turn of the conversation has the same tool call and result, with the same id or without an id
        ToolExecutionRequest credit = CREDIT.toBuilder().id(toolCallId).build();
        ChatMemory memory = MessageWindowChatMemory.withMaxMessages(20);
        memory.add(UserMessage.from("transfer"));
        memory.add(AiMessage.from(credit));
        memory.add(ToolExecutionResultMessage.builder()
                .id(toolCallId)
                .toolName("credit")
                .text("credited")
                .isError(false)
                .build());
        memory.add(AiMessage.from("transferred"));
        SlowBank bank = new SlowBank();
        List<ToolCompensatedEvent> compensatedEvents = new CopyOnWriteArrayList<>();
        CountDownLatch rolledBack = new CountDownLatch(1);
        Consumer<AiServices<?>> configurer = aiServices -> aiServices
                .tools(bank)
                .chatMemory(memory)
                .compensateOnToolErrors(true)
                .registerListener((ToolCompensatedEventListener) event -> {
                    compensatedEvents.add(event);
                    rolledBack.countDown();
                });

        Runnable cancel = startCancellable(mode, List.of(AiMessage.from(credit), AiMessage.from("done")), configurer);
        assertThat(bank.started.await(10, SECONDS)).isTrue();

        await()
                .atMost(10, SECONDS)
                .until(() -> memory.messages()
                        .stream()
                        .filter(m -> m instanceof AiMessage ai && ai.hasToolExecutionRequests()).count() == 2);

        cancel.run();
        bank.release.countDown();

        assertThat(rolledBack.await(10, SECONDS)).isTrue();
        assertThat(bank.calls).containsExactly("credit:Mario", "credit finished", "uncredit:Mario");
        assertThat(compensatedEvents).singleElement().satisfies(event -> assertThat(event.reason())
                .isEqualTo(CompensationReason.INVOCATION_CANCELLED));
        // The runner saves the canceled round before rollback. The earlier turn must stay untouched.
        assertThat(toolResultTexts(memory, "credit"))
                .containsExactly("credited", CREDIT_ROLLED_BACK_ON_CANCELLATION);
    }

    static Stream<String> toolCallIds() {
        return Stream.of("1", null);
    }

    @ParameterizedTest
    @MethodSource("toolCallIds")
    void flow_publisher_should_not_rewrite_the_result_of_an_earlier_turn_when_cancelled_while_results_fail_to_be_saved(
            String toolCallId) throws Exception {

        // an earlier turn of the conversation has the same tool call and result, with the same id or without an id
        ToolExecutionRequest credit = CREDIT.toBuilder().id(toolCallId).build();
        MemoryFailingToSaveToolResultsOnceReleased memory = new MemoryFailingToSaveToolResultsOnceReleased();
        memory.add(UserMessage.from("transfer"));
        memory.add(AiMessage.from(credit));
        memory.add(ToolExecutionResultMessage.builder()
                .id(toolCallId)
                .toolName("credit")
                .text("credited")
                .isError(false)
                .build());
        memory.add(AiMessage.from("transferred"));
        Bank bank = new Bank();
        List<ToolCompensatedEvent> compensatedEvents = new CopyOnWriteArrayList<>();
        CountDownLatch rolledBack = new CountDownLatch(1);
        Consumer<AiServices<?>> configurer = aiServices -> aiServices
                .tools(bank)
                .chatMemory(memory)
                .compensateOnToolErrors(true)
                .registerListener((ToolCompensatedEventListener) event -> {
                    compensatedEvents.add(event);
                    rolledBack.countDown();
                });

        // the round is complete and its results are being saved when the invocation is cancelled
        Runnable cancel = startCancellable(
                Mode.REACTIVE, List.of(AiMessage.from(credit), AiMessage.from("done")), configurer);
        assertThat(memory.savingToolResults.await(10, SECONDS)).isTrue();
        cancel.run();
        memory.release.countDown();

        assertThat(rolledBack.await(10, SECONDS)).isTrue();
        assertThat(bank.calls).containsExactly("credit:Mario", "uncredit:Mario");
        assertThat(compensatedEvents).singleElement().satisfies(event -> assertThat(event.reason())
                .isEqualTo(CompensationReason.INVOCATION_CANCELLED));
        // the results of the round could not be saved, and the result of the earlier turn is left as it was
        assertThat(toolResultTexts(memory, "credit")).containsExactly("credited");
    }

    @Test
    void flow_publisher_should_rewrite_the_saved_results_when_cancelled_while_saving_them_and_reading_them_back_fails()
            throws Exception {

        Bank bank = new Bank();
        MemorySavingToolResultsOnceReleasedAndFailingToReadThem memory =
                new MemorySavingToolResultsOnceReleasedAndFailingToReadThem(
                        () -> bank.calls.contains("uncredit:Mario"));
        List<ToolCompensatedEvent> compensatedEvents = new CopyOnWriteArrayList<>();
        CountDownLatch rolledBack = new CountDownLatch(1);
        Consumer<AiServices<?>> configurer = aiServices -> aiServices
                .tools(bank)
                .chatMemory(memory)
                .compensateOnToolErrors(true)
                .registerListener((ToolCompensatedEventListener) event -> {
                    compensatedEvents.add(event);
                    rolledBack.countDown();
                });

        // the round is complete and its results are being saved when the invocation is cancelled; they are saved, and
        // then reading the messages back fails
        Runnable cancel = startCancellable(
                Mode.REACTIVE, List.of(AiMessage.from(CREDIT), AiMessage.from("done")), configurer);
        assertThat(memory.savingToolResults.await(10, SECONDS)).isTrue();
        cancel.run();
        memory.release.countDown();

        assertThat(rolledBack.await(10, SECONDS)).isTrue();
        assertThat(bank.calls).containsExactly("credit:Mario", "uncredit:Mario");
        assertThat(compensatedEvents).singleElement().satisfies(event -> assertThat(event.reason())
                .isEqualTo(CompensationReason.INVOCATION_CANCELLED));
        assertThat(toolResultTexts(memory, "credit")).containsExactly(CREDIT_ROLLED_BACK_ON_CANCELLATION);
    }

    private static AiServiceTool tool(String name, ToolExecutor executor) {
        return AiServiceTool.builder()
                .toolSpecification(ToolSpecification.builder().name(name).build())
                .toolExecutor(executor)
                .build();
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void should_run_the_compensating_action_under_the_current_invocation(Mode mode) {
        BankWithToolExecutors bank = new BankWithToolExecutors();
        ChatMemory memory = MessageWindowChatMemory.withMaxMessages(20);
        AtomicReference<UUID> compensationInvocation = new AtomicReference<>();
        AiServiceTool credit = tool("credit", bank.credit).toBuilder()
                .compensatingAction(execution -> {
                    compensationInvocation.set(CurrentInvocation.invocationId());
                    return bank.uncredit.compensate(execution);
                })
                .build();

        CompletableFuture<String> answer = chat(
                mode,
                List.of(AiMessage.from(CREDIT, WITHDRAW), AiMessage.from("done")),
                aiServices -> aiServices
                        .tools(List.<AiServiceTool>of(credit, tool("withdraw", bank.withdraw)))
                        .chatMemory(memory)
                        .compensateOnToolErrors(true)
                        .toolExecutionErrorHandler(ToolExecutionErrorHandler.sendExceptionMessageToLlm()));

        assertThat(answer).succeedsWithin(10, SECONDS).isEqualTo("done");
        assertThat(bank.calls)
                .containsExactlyInAnyOrder("credit", "withdraw", "uncredit:credited")
                .endsWith("uncredit:credited");
        assertThat(toolResultTexts(memory, "credit")).containsExactly(CREDIT_ROLLED_BACK);
        assertThat(bank.uncreditContext.invocationId()).isNotNull();
        assertThat(compensationInvocation).hasValue(bank.uncreditContext.invocationId());
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void should_wait_for_programmatic_compensating_actions_in_reverse_order_even_when_one_fails(Mode mode) throws Exception {
        BankWithToolExecutors bank = new BankWithToolExecutors();
        CompletableFuture<Void> pending = new CompletableFuture<>();
        CountDownLatch started = new CountDownLatch(1);
        List<ToolCompensatedEvent> compensatedEvents = new CopyOnWriteArrayList<>();
        IllegalStateException failure = new IllegalStateException("cannot release reservation");
        AiServiceTool reserve = tool("reserve", new BlockingToolExecutor() {
            @Override
            public String execute(ToolExecutionRequest request, Object memoryId) {
                return "reserved";
            }
        }).toBuilder().compensatingAction(execution -> {
            bank.calls.add("unreserve");
            started.countDown();
            return pending;
        }).build();

        CompletableFuture<String> answer = CompletableFuture.supplyAsync(() -> chat(
                mode,
                List.of(AiMessage.from(CREDIT), AiMessage.from(RESERVE), AiMessage.from(WITHDRAW), AiMessage.from("done")),
                aiServices -> aiServices
                        .tools(bank.tools(reserve))
                        .compensateOnToolErrors(true)
                        .toolExecutionErrorHandler(ToolExecutionErrorHandler.sendExceptionMessageToLlm())
                        .registerListener((ToolCompensatedEventListener) compensatedEvents::add)))
                .thenCompose(future -> future);

        try {
            assertThat(started.await(10, SECONDS)).isTrue();
            assertThat(bank.calls).containsExactly("credit", "withdraw", "unreserve");
            assertThat(answer).isNotDone();
        } finally {
            pending.completeExceptionally(failure);
        }

        assertThat(answer).succeedsWithin(10, SECONDS).isEqualTo("done");
        assertThat(bank.calls).containsExactly("credit", "withdraw", "unreserve", "uncredit:credited");
        assertThat(compensatedEvents).extracting(event -> event.request().name(), ToolCompensatedEvent::compensationError)
                .containsExactly(tuple("credit", null), tuple("reserve", failure));
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void should_roll_back_a_tool_with_a_programmatic_compensating_action(Mode mode) {

        BankWithToolExecutors bank = new BankWithToolExecutors();
        ChatMemory memory = MessageWindowChatMemory.withMaxMessages(20);
        List<ToolCompensatedEvent> compensatedEvents = new CopyOnWriteArrayList<>();

        CompletableFuture<String> answer = chat(
                mode,
                List.of(AiMessage.from(CREDIT), AiMessage.from(WITHDRAW), AiMessage.from("done")),
                aiServices -> aiServices
                        .tools(bank.tools())
                        .chatMemory(memory)
                        .compensateOnToolErrors(true)
                        .toolExecutionErrorHandler(ToolExecutionErrorHandler.sendExceptionMessageToLlm())
                        .registerListener((ToolCompensatedEventListener) compensatedEvents::add));

        assertThat(answer).succeedsWithin(10, SECONDS).isEqualTo("done");
        assertThat(bank.calls).containsExactly("credit", "withdraw", "uncredit:credited");
        assertThat(bank.uncreditContext).isNotNull();
        assertThat(compensatedEvents).singleElement().satisfies(event -> {
            assertThat(event.request().name()).isEqualTo("credit");
            assertThat(event.resultText()).isEqualTo("credited");
            assertThat(event.reason()).isEqualTo(CompensationReason.TOOL_EXECUTION_FAILED);
            assertThat(event.compensationError()).isNull();
        });
        assertThat(toolResultTexts(memory, "credit")).containsExactly(CREDIT_ROLLED_BACK);
        assertThat(toolResultTexts(memory, "withdraw")).containsExactly("insufficient funds");
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void should_roll_back_a_tool_of_the_same_round_with_a_programmatic_compensating_action(Mode mode) {

        BankWithToolExecutors bank = new BankWithToolExecutors();
        ChatMemory memory = MessageWindowChatMemory.withMaxMessages(20);

        CompletableFuture<String> answer = chat(
                mode,
                List.of(AiMessage.from(CREDIT, WITHDRAW), AiMessage.from("done")),
                aiServices -> aiServices
                        .tools(bank.tools())
                        .chatMemory(memory)
                        .compensateOnToolErrors(true)
                        .toolExecutionErrorHandler(ToolExecutionErrorHandler.sendExceptionMessageToLlm()));

        assertThat(answer).succeedsWithin(10, SECONDS).isEqualTo("done");
        assertThat(bank.calls).containsExactlyInAnyOrder("credit", "withdraw", "uncredit:credited");
        assertThat(bank.calls).last().isEqualTo("uncredit:credited");
        // the result of credit is not in the chat memory yet: it is replaced in the results of the round
        assertThat(toolResultTexts(memory, "credit")).containsExactly(CREDIT_ROLLED_BACK);
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void should_roll_back_a_tool_with_a_programmatic_compensating_action_before_a_rethrown_tool_error(
            Mode mode) {

        BankWithToolExecutors bank = new BankWithToolExecutors();
        List<ToolCompensatedEvent> compensatedEvents = new CopyOnWriteArrayList<>();

        CompletableFuture<String> answer = chat(
                mode,
                List.of(AiMessage.from(CREDIT, WITHDRAW), AiMessage.from("done")),
                aiServices -> aiServices
                        .tools(bank.tools())
                        .compensateOnToolErrors(true)
                        .toolExecutionErrorHandler(ToolExecutionErrorHandler.failInvocation())
                        .registerListener((ToolCompensatedEventListener) compensatedEvents::add));

        assertThat(answer)
                .failsWithin(10, SECONDS)
                .withThrowableOfType(ExecutionException.class)
                .havingRootCause()
                .isSameAs(bank.thrown);
        assertThat(bank.calls).containsExactlyInAnyOrder("credit", "withdraw", "uncredit:credited");
        assertThat(bank.calls).last().isEqualTo("uncredit:credited");
        assertThat(compensatedEvents).singleElement().satisfies(event -> {
            assertThat(event.request().name()).isEqualTo("credit");
            assertThat(event.reason()).isEqualTo(CompensationReason.TOOL_EXECUTION_FAILED);
        });
    }

    static Stream<Arguments> modesAndProviderKinds() {
        return Stream.of(Mode.values())
                .flatMap(mode -> Stream.of(Arguments.of(mode, false), Arguments.of(mode, true)));
    }

    @ParameterizedTest
    @MethodSource("modesAndProviderKinds")
    void should_roll_back_a_tool_of_a_tool_provider_with_a_programmatic_compensating_action(Mode mode, boolean dynamic) {

        BankWithToolExecutors bank = new BankWithToolExecutors();
        ChatMemory memory = MessageWindowChatMemory.withMaxMessages(20);
        List<ToolCompensatedEvent> compensatedEvents = new CopyOnWriteArrayList<>();

        CompletableFuture<String> answer = chat(
                mode,
                List.of(AiMessage.from(CREDIT), AiMessage.from(WITHDRAW), AiMessage.from("done")),
                aiServices -> aiServices
                        .toolProvider(new ToolProvider() {
                            @Override
                            public ToolProviderResult provideTools(ToolProviderRequest request) {
                                return ToolProviderResult.builder().addAll(bank.tools()).build();
                            }

                            @Override
                            public boolean isDynamic() {
                                return dynamic;
                            }
                        })
                        .chatMemory(memory)
                        .compensateOnToolErrors(true)
                        .toolExecutionErrorHandler(ToolExecutionErrorHandler.sendExceptionMessageToLlm())
                        .registerListener((ToolCompensatedEventListener) compensatedEvents::add));

        assertThat(answer).succeedsWithin(10, SECONDS).isEqualTo("done");
        assertThat(bank.calls).containsExactly("credit", "withdraw", "uncredit:credited");
        assertThat(compensatedEvents).singleElement().satisfies(event -> {
            assertThat(event.request().name()).isEqualTo("credit");
            assertThat(event.reason()).isEqualTo(CompensationReason.TOOL_EXECUTION_FAILED);
        });
        assertThat(toolResultTexts(memory, "credit")).containsExactly(CREDIT_ROLLED_BACK);
    }

    @ParameterizedTest
    @EnumSource(
            value = Mode.class,
            names = {"COMPLETABLE_FUTURE", "REACTIVE"})
    void should_roll_back_a_tool_with_a_programmatic_compensating_action_after_a_cancellation(Mode mode)
            throws Exception {

        BankWithToolExecutors bank = new BankWithToolExecutors();
        List<ToolCompensatedEvent> compensatedEvents = new CopyOnWriteArrayList<>();
        CountDownLatch rolledBack = new CountDownLatch(1);
        Consumer<AiServices<?>> configurer = aiServices -> aiServices
                .tools(bank.tools())
                .executeToolsConcurrently()
                .compensateOnToolErrors(true)
                .registerListener((ToolCompensatedEventListener) event -> {
                    compensatedEvents.add(event);
                    rolledBack.countDown();
                });
        // both tools are of the round that is cancelled: credit has finished, reserve is still running
        Runnable cancel =
                startCancellable(mode, List.of(AiMessage.from(CREDIT, RESERVE), AiMessage.from("done")), configurer);
        assertThat(bank.credited.await(10, SECONDS)).isTrue();
        assertThat(bank.reserveStarted.await(10, SECONDS)).isTrue();
        cancel.run();
        bank.releaseReserve.countDown();

        assertThat(rolledBack.await(10, SECONDS)).isTrue();
        assertThat(bank.calls).containsExactlyInAnyOrder("credit", "reserve", "uncredit:credited");
        assertThat(bank.calls).last().isEqualTo("uncredit:credited");
        assertThat(compensatedEvents).singleElement().satisfies(event -> {
            assertThat(event.request().name()).isEqualTo("credit");
            assertThat(event.reason()).isEqualTo(CompensationReason.INVOCATION_CANCELLED);
        });
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void should_report_the_error_the_programmatic_compensating_action_failed_with(Mode mode) {

        BankWithToolExecutors bank = new BankWithToolExecutors();
        bank.uncreditFailure = new IllegalStateException("cannot uncredit");
        ChatMemory memory = MessageWindowChatMemory.withMaxMessages(20);
        List<ToolCompensatedEvent> compensatedEvents = new CopyOnWriteArrayList<>();

        CompletableFuture<String> answer = chat(
                mode,
                List.of(AiMessage.from(CREDIT), AiMessage.from(WITHDRAW), AiMessage.from("done")),
                aiServices -> aiServices
                        .tools(bank.tools())
                        .chatMemory(memory)
                        .compensateOnToolErrors(true)
                        .toolExecutionErrorHandler(ToolExecutionErrorHandler.sendExceptionMessageToLlm())
                        .registerListener((ToolCompensatedEventListener) compensatedEvents::add));

        assertThat(answer).succeedsWithin(10, SECONDS).isEqualTo("done");
        assertThat(bank.calls).containsExactly("credit", "withdraw", "uncredit:credited");
        assertThat(compensatedEvents).singleElement().satisfies(event -> {
            assertThat(event.request().name()).isEqualTo("credit");
            assertThat(event.compensationError()).isSameAs(bank.uncreditFailure);
        });
        assertThat(toolResultTexts(memory, "credit")).containsExactly(CREDIT_ROLLBACK_FAILED);
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void should_roll_back_a_tool_with_a_compensating_action_created_from_a_consumer(Mode mode) {

        BankWithToolExecutors bank = new BankWithToolExecutors();
        ChatMemory memory = MessageWindowChatMemory.withMaxMessages(20);
        List<ToolCompensatedEvent> compensatedEvents = new CopyOnWriteArrayList<>();
        AiServiceTool credit = tool("credit", bank.credit).toBuilder()
                .compensatingAction(ToolCompensatingAction.from(
                        toolExecution -> bank.calls.add("uncredit:" + toolExecution.result())))
                .build();

        CompletableFuture<String> answer = chat(
                mode,
                List.of(AiMessage.from(CREDIT), AiMessage.from(WITHDRAW), AiMessage.from("done")),
                aiServices -> aiServices
                        .tools(List.<AiServiceTool>of(credit, tool("withdraw", bank.withdraw)))
                        .chatMemory(memory)
                        .compensateOnToolErrors(true)
                        .toolExecutionErrorHandler(ToolExecutionErrorHandler.sendExceptionMessageToLlm())
                        .registerListener((ToolCompensatedEventListener) compensatedEvents::add));

        assertThat(answer).succeedsWithin(10, SECONDS).isEqualTo("done");
        assertThat(bank.calls).containsExactly("credit", "withdraw", "uncredit:credited");
        assertThat(compensatedEvents).singleElement().satisfies(event -> {
            assertThat(event.request().name()).isEqualTo("credit");
            assertThat(event.compensationError()).isNull();
        });
        assertThat(toolResultTexts(memory, "credit")).containsExactly(CREDIT_ROLLED_BACK);
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void should_report_the_error_a_compensating_action_created_from_a_consumer_threw(Mode mode) {

        BankWithToolExecutors bank = new BankWithToolExecutors();
        ChatMemory memory = MessageWindowChatMemory.withMaxMessages(20);
        List<ToolCompensatedEvent> compensatedEvents = new CopyOnWriteArrayList<>();
        IllegalStateException failure = new IllegalStateException("cannot uncredit");
        AiServiceTool credit = tool("credit", bank.credit).toBuilder()
                .compensatingAction(ToolCompensatingAction.from(toolExecution -> {
                    throw failure;
                }))
                .build();

        CompletableFuture<String> answer = chat(
                mode,
                List.of(AiMessage.from(CREDIT), AiMessage.from(WITHDRAW), AiMessage.from("done")),
                aiServices -> aiServices
                        .tools(List.<AiServiceTool>of(credit, tool("withdraw", bank.withdraw)))
                        .chatMemory(memory)
                        .compensateOnToolErrors(true)
                        .toolExecutionErrorHandler(ToolExecutionErrorHandler.sendExceptionMessageToLlm())
                        .registerListener((ToolCompensatedEventListener) compensatedEvents::add));

        assertThat(answer).succeedsWithin(10, SECONDS).isEqualTo("done");
        assertThat(compensatedEvents).singleElement().satisfies(event -> {
            assertThat(event.request().name()).isEqualTo("credit");
            assertThat(event.compensationError()).isSameAs(failure);
        });
        assertThat(toolResultTexts(memory, "credit")).containsExactly(CREDIT_ROLLBACK_FAILED);
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void should_not_roll_back_a_tool_registered_as_a_map_without_compensating_action(Mode mode) {

        BankWithToolExecutors bank = new BankWithToolExecutors();
        ChatMemory memory = MessageWindowChatMemory.withMaxMessages(20);
        List<ToolCompensatedEvent> compensatedEvents = new CopyOnWriteArrayList<>();

        CompletableFuture<String> answer = chat(
                mode,
                List.of(AiMessage.from(CREDIT), AiMessage.from(WITHDRAW), AiMessage.from("done")),
                aiServices -> aiServices
                        .tools(Map.of(
                                ToolSpecification.builder().name("credit").build(), bank.credit,
                                ToolSpecification.builder().name("withdraw").build(), bank.withdraw))
                        .chatMemory(memory)
                        .compensateOnToolErrors(true)
                        .toolExecutionErrorHandler(ToolExecutionErrorHandler.sendExceptionMessageToLlm())
                        .registerListener((ToolCompensatedEventListener) compensatedEvents::add));

        assertThat(answer).succeedsWithin(10, SECONDS).isEqualTo("done");
        assertThat(bank.calls).containsExactly("credit", "withdraw");
        assertThat(compensatedEvents).isEmpty();
        assertThat(toolResultTexts(memory, "credit")).containsExactly("credited");
    }

    @ParameterizedTest
    @MethodSource("modesAndErrorHandling")
    void should_not_run_the_compensating_action_of_an_ai_service_tool_when_compensation_is_not_enabled(
            Mode mode, ErrorHandling errorHandling) {

        BankWithToolExecutors bank = new BankWithToolExecutors();
        ChatMemory memory = MessageWindowChatMemory.withMaxMessages(20);
        List<ToolCompensatedEvent> compensatedEvents = new CopyOnWriteArrayList<>();

        CompletableFuture<String> answer = chat(
                mode,
                List.of(AiMessage.from(CREDIT), AiMessage.from(WITHDRAW), AiMessage.from("done")),
                aiServices -> aiServices
                        .tools(bank.tools())
                        .chatMemory(memory)
                        .toolExecutionErrorHandler(
                                errorHandling == ErrorHandling.SEND_TO_LLM
                                        ? ToolExecutionErrorHandler.sendExceptionMessageToLlm()
                                        : ToolExecutionErrorHandler.failInvocation())
                        .registerListener((ToolCompensatedEventListener) compensatedEvents::add));

        if (errorHandling == ErrorHandling.SEND_TO_LLM) {
            assertThat(answer).succeedsWithin(10, SECONDS).isEqualTo("done");
        } else {
            assertThat(answer)
                    .failsWithin(10, SECONDS)
                    .withThrowableOfType(ExecutionException.class)
                    .havingRootCause()
                    .isSameAs(bank.thrown);
        }
        assertThat(bank.calls).containsExactly("credit", "withdraw");
        assertThat(compensatedEvents).isEmpty();
        assertThat(toolResultTexts(memory, "credit")).containsExactly("credited");
    }

    @ParameterizedTest
    @MethodSource("modesAndErrorHandling")
    void should_not_run_the_compensating_action_of_the_tool_that_failed(Mode mode, ErrorHandling errorHandling) {

        BankWithToolExecutors bank = new BankWithToolExecutors();
        List<ToolCompensatedEvent> compensatedEvents = new CopyOnWriteArrayList<>();
        AiServiceTool withdraw = tool("withdraw", bank.withdraw).toBuilder()
                .compensatingAction(ToolCompensatingAction.from(toolExecution -> bank.calls.add("unwithdraw")))
                .build();

        CompletableFuture<String> answer = chat(
                mode,
                List.of(AiMessage.from(CREDIT), AiMessage.from(WITHDRAW), AiMessage.from("done")),
                aiServices -> aiServices
                        .tools(List.<AiServiceTool>of(
                                tool("credit", bank.credit).toBuilder()
                                        .compensatingAction(bank.uncredit)
                                        .build(),
                                withdraw))
                        .compensateOnToolErrors(true)
                        .toolExecutionErrorHandler(
                                errorHandling == ErrorHandling.SEND_TO_LLM
                                        ? ToolExecutionErrorHandler.sendExceptionMessageToLlm()
                                        : ToolExecutionErrorHandler.failInvocation())
                        .registerListener((ToolCompensatedEventListener) compensatedEvents::add));

        if (errorHandling == ErrorHandling.SEND_TO_LLM) {
            assertThat(answer).succeedsWithin(10, SECONDS).isEqualTo("done");
        } else {
            assertThat(answer)
                    .failsWithin(10, SECONDS)
                    .withThrowableOfType(ExecutionException.class)
                    .havingRootCause()
                    .isSameAs(bank.thrown);
        }
        assertThat(bank.calls).containsExactly("credit", "withdraw", "uncredit:credited");
        assertThat(compensatedEvents).extracting(event -> event.request().name()).containsExactly("credit");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void token_stream_should_report_to_cross_agent_compensation_before_a_rethrown_tool_error_fails_the_invocation(
            boolean executeToolsConcurrently) {

        Bank bank = new Bank();
        List<String> reported = new CopyOnWriteArrayList<>();
        MockStreamingChatModel model = MockStreamingChatModel.thatResponds(
                AiMessage.from(CREDIT, WITHDRAW_WITH_INVALID_ARGUMENTS), AiMessage.from("done"));
        CompletableFuture<Throwable> error = new CompletableFuture<>();

        tokenStream(model, bank, null, null, executeToolsConcurrently ? Runnable::run : null, context -> {
                    context.toolService.onCompensableToolExecution((toolExecution, compensatingAction) ->
                            reported.add("compensable:" + toolExecution.request().name()));
                    context.toolService.onToolExecutionError(invocationContext -> reported.add("tool error"));
                })
                .onPartialResponse(ignored -> {})
                .onCompleteResponse(ignored -> error.complete(null))
                .onError(error::complete)
                .start();

        assertThat(error).succeedsWithin(10, SECONDS).isNotNull();
        assertThat(reported).containsExactly("compensable:credit", "tool error");
    }

    @Test
    void token_stream_should_say_in_the_chat_memory_that_rolling_back_a_tool_failed_after_a_cancellation() {

        BankWithFailingUncredit bank = new BankWithFailingUncredit();
        ChatMemory memory = MessageWindowChatMemory.withMaxMessages(20);
        List<ToolCompensatedEvent> compensatedEvents = new CopyOnWriteArrayList<>();
        MockStreamingChatModel model = MockStreamingChatModel.thatResponds(
                AiMessage.from(CREDIT), AiMessage.from("Withdrawing", List.of(WITHDRAW)), AiMessage.from("done"));

        TokenStreamAssistant assistant = AiServices.builder(TokenStreamAssistant.class)
                .streamingChatModel(model)
                .chatMemory(memory)
                .tools(bank)
                .compensateOnToolErrors(true)
                .registerListener((ToolCompensatedEventListener) compensatedEvents::add)
                .build();

        CompletableFuture<Void> cancelled = new CompletableFuture<>();
        assistant
                .chat("transfer")
                .onPartialResponseWithContext((partialResponse, context) -> {
                    context.streamingHandle().cancel();
                    cancelled.complete(null);
                })
                .onError(ignored -> {})
                .start();

        assertThat(cancelled).succeedsWithin(10, SECONDS);
        awaitSingleCompensation(compensatedEvents);
        assertThat(bank.calls).containsExactly("credit:Mario", "uncredit:Mario");
        assertThat(compensatedEvents).singleElement().satisfies(event -> {
            assertThat(event.reason()).isEqualTo(CompensationReason.INVOCATION_CANCELLED);
            assertThat(event.compensationError()).isSameAs(bank.uncreditFailure);
        });
        assertThat(toolResultTexts(memory, "credit")).containsExactly(CREDIT_ROLLBACK_FAILED_ON_CANCELLATION);
    }

    @Test
    void token_stream_should_roll_back_the_tools_that_ran_when_it_is_cancelled_from_outside_its_callbacks() {

        Bank bank = new Bank();
        ChatMemory memory = MessageWindowChatMemory.withMaxMessages(20);
        CompletableFuture<ToolCompensatedEvent> compensated = new CompletableFuture<>();
        MockStreamingChatModel model =
                MockStreamingChatModel.thatResponds(AiMessage.from(CREDIT), AiMessage.from("done"));

        TokenStreamAssistant assistant = AiServices.builder(TokenStreamAssistant.class)
                .streamingChatModel(model)
                .chatMemory(memory)
                .tools(bank)
                .compensateOnToolErrors(true)
                .registerListener((ToolCompensatedEventListener) compensated::complete)
                .build();

        // no callback of this stream gets a streaming handle to cancel with
        List<Object> ended = new CopyOnWriteArrayList<>();
        TokenStream tokenStream = assistant.chat("transfer");
        tokenStream
                .onToolExecuted(toolExecution -> tokenStream.cancel())
                .onCompleteResponse(ended::add)
                .onError(ended::add)
                .start();

        assertThat(compensated)
                .succeedsWithin(10, SECONDS)
                .extracting(ToolCompensatedEvent::reason)
                .isEqualTo(CompensationReason.INVOCATION_CANCELLED);
        assertThat(bank.calls).containsExactly("credit:Mario", "uncredit:Mario");
        assertThat(toolResultTexts(memory, "credit")).containsExactly(CREDIT_ROLLED_BACK_ON_CANCELLATION);
        assertThat(model.requests()).hasSize(1);
        assertThat(ended).isEmpty();
    }

    @ParameterizedTest
    @MethodSource("modesAndErrorHandling")
    void should_not_roll_back_when_compensation_is_not_enabled(Mode mode, ErrorHandling errorHandling) {

        Bank bank = new Bank();
        ChatMemory memory = MessageWindowChatMemory.withMaxMessages(20);
        List<ToolCompensatedEvent> compensatedEvents = new CopyOnWriteArrayList<>();

        CompletableFuture<String> answer = chat(
                mode,
                List.of(AiMessage.from(CREDIT), AiMessage.from(WITHDRAW), AiMessage.from("done")),
                aiServices -> aiServices
                        .tools(bank)
                        .chatMemory(memory)
                        .toolExecutionErrorHandler(
                                errorHandling == ErrorHandling.SEND_TO_LLM
                                        ? ToolExecutionErrorHandler.sendExceptionMessageToLlm()
                                        : ToolExecutionErrorHandler.failInvocation())
                        .registerListener((ToolCompensatedEventListener) compensatedEvents::add));

        if (errorHandling == ErrorHandling.SEND_TO_LLM) {
            assertThat(answer).succeedsWithin(10, SECONDS).isEqualTo("done");
            assertThat(toolResultTexts(memory, "withdraw")).containsExactly("insufficient funds");
        } else {
            assertThat(answer)
                    .failsWithin(10, SECONDS)
                    .withThrowableOfType(ExecutionException.class)
                    .havingRootCause()
                    .isSameAs(bank.thrown);
        }
        assertThat(bank.calls).containsExactly("credit:Mario", "withdraw:Mario");
        assertThat(compensatedEvents).isEmpty();
        assertThat(toolResultTexts(memory, "credit")).containsExactly("credited");
    }

    @Test
    void token_stream_should_roll_back_when_cancelled_in_a_later_round() {

        Bank bank = new Bank();
        ChatMemory memory = MessageWindowChatMemory.withMaxMessages(20);
        List<ToolCompensatedEvent> compensatedEvents = new CopyOnWriteArrayList<>();
        MockStreamingChatModel model = MockStreamingChatModel.thatResponds(
                AiMessage.from(CREDIT), AiMessage.from("Withdrawing", List.of(WITHDRAW)), AiMessage.from("done"));

        var cleanupThread = new AtomicReference<Thread>();
        Executor toolExecutor = task -> {
            var thread = new Thread(task, "tool-worker");
            cleanupThread.set(thread);
            thread.start();
        };
        TokenStreamAssistant assistant = AiServices.builder(TokenStreamAssistant.class)
                .streamingChatModel(model)
                .chatMemory(memory)
                .tools(bank)
                .executeToolsConcurrently(toolExecutor)
                .compensateOnToolErrors(true)
                .registerListener((ToolCompensatedEventListener) compensatedEvents::add)
                .build();

        AtomicReference<Thread> cancellingThread = new AtomicReference<>();
        CompletableFuture<Void> cancelled = new CompletableFuture<>();
        CompletableFuture<Object> completed = new CompletableFuture<>();
        assistant
                .chat("transfer")
                .onPartialResponseWithContext((partialResponse, context) -> {
                    cancellingThread.set(Thread.currentThread());
                    context.streamingHandle().cancel();
                    cancelled.complete(null);
                })
                .onCompleteResponse(completed::complete)
                .onError(completed::completeExceptionally)
                .start();

        assertThat(cancelled).succeedsWithin(10, SECONDS);
        awaitSingleCompensation(compensatedEvents);
        assertThat(bank.calls).containsExactly("credit:Mario", "uncredit:Mario");
        assertThat(bank.uncreditThread)
                .isSameAs(cleanupThread.get())
                .isNotSameAs(cancellingThread.get());
        assertThat(compensatedEvents).singleElement().satisfies(event -> {
            assertThat(event.request().name()).isEqualTo("credit");
            assertThat(event.reason()).isEqualTo(CompensationReason.INVOCATION_CANCELLED);
        });
        assertThat(toolResultTexts(memory, "credit")).containsExactly(CREDIT_ROLLED_BACK_ON_CANCELLATION);
        assertThat(model.requests()).hasSize(2);
        assertThat(completed).isNotDone();
    }

    @Test
    void token_stream_should_roll_back_each_of_two_equal_tool_calls_that_run_when_cancelled() throws Exception {

        List<String> calls = new CopyOnWriteArrayList<>();
        CountDownLatch bothStarted = new CountDownLatch(2);
        CountDownLatch release = new CountDownLatch(1);

        class SlowBank {

            @Tool
            String credit(String name) throws InterruptedException {
                calls.add("credit");
                bothStarted.countDown();
                release.await(10, SECONDS);
                return "credited";
            }

            @CompensateFor("credit")
            void uncredit(String name) {
                calls.add("uncredit");
            }
        }

        // two equal calls without ids, as a provider that sends no tool call ids makes them
        ToolExecutionRequest credit = MockChatModel.toolCall("credit", Map.of("name", "Mario"));
        ChatMemory memory = MessageWindowChatMemory.withMaxMessages(20);
        List<ToolCompensatedEvent> compensatedEvents = new CopyOnWriteArrayList<>();
        CountDownLatch responseReceived = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            TokenStreamAssistant assistant = AiServices.builder(TokenStreamAssistant.class)
                    .streamingChatModel(MockStreamingChatModel.thatResponds(
                                    AiMessage.from("Crediting", List.of(credit, credit)), AiMessage.from("unreachable"))
                            .withToolCallIdsAsGiven())
                    .chatMemory(memory)
                    .tools(new SlowBank())
                    .executeToolsConcurrently(executor)
                    .compensateOnToolErrors(true)
                    .registerListener((ToolCompensatedEventListener) compensatedEvents::add)
                    // fired once the processing of the response has claimed it, before it waits for the running tools
                    .registerListener((AiServiceResponseReceivedListener) event -> responseReceived.countDown())
                    .build();

            AtomicReference<StreamingHandle> streamingHandle = new AtomicReference<>();
            assistant
                    .chat("transfer")
                    .onPartialResponseWithContext(
                            (partialResponse, context) -> streamingHandle.set(context.streamingHandle()))
                    .onError(ignored -> {})
                    .start();

            // the tools start as their calls stream in, before the response is claimed: without waiting for the
            // claim, the cancellation could come first, and then the response, with its results, is never saved
            assertThat(responseReceived.await(10, SECONDS)).isTrue();
            assertThat(bothStarted.await(10, SECONDS)).isTrue();
            streamingHandle.get().cancel();
            release.countDown();

            await().atMost(Duration.ofSeconds(10)).until(() -> compensatedEvents.size() == 2);
            assertThat(calls).containsExactly("credit", "credit", "uncredit", "uncredit");
            assertThat(compensatedEvents)
                    .extracting(ToolCompensatedEvent::reason)
                    .containsOnly(CompensationReason.INVOCATION_CANCELLED);
            await().atMost(Duration.ofSeconds(10))
                    .untilAsserted(() -> assertThat(toolResultTexts(memory, "credit"))
                            .containsExactly(CREDIT_ROLLED_BACK_ON_CANCELLATION, CREDIT_ROLLED_BACK_ON_CANCELLATION));
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void token_stream_should_roll_back_on_cancellation_with_a_chat_memory_that_only_has_blocking_methods() {

        Bank bank = new Bank();
        ChatMemory memory = new SyncOnlyMemory();
        List<ToolCompensatedEvent> compensatedEvents = new CopyOnWriteArrayList<>();

        TokenStreamAssistant assistant = AiServices.builder(TokenStreamAssistant.class)
                .streamingChatModel(MockStreamingChatModel.thatResponds(
                        AiMessage.from(CREDIT), AiMessage.from("Withdrawing", List.of(WITHDRAW))))
                .chatMemory(memory)
                .tools(bank)
                .compensateOnToolErrors(true)
                .registerListener((ToolCompensatedEventListener) compensatedEvents::add)
                .build();

        CompletableFuture<Void> cancelled = new CompletableFuture<>();
        assistant
                .chat("transfer")
                .onPartialResponseWithContext((partialResponse, context) -> {
                    context.streamingHandle().cancel();
                    cancelled.complete(null);
                })
                .onError(ignored -> {})
                .start();

        assertThat(cancelled).succeedsWithin(10, SECONDS);
        awaitSingleCompensation(compensatedEvents);
        assertThat(compensatedEvents).hasSize(1);
        assertThat(toolResultTexts(memory, "credit")).containsExactly(CREDIT_ROLLED_BACK_ON_CANCELLATION);
    }

    @Test
    void token_stream_should_roll_back_on_cancellation_even_if_a_listener_of_the_cancellation_throws() {

        Bank bank = new Bank();
        List<ToolCompensatedEvent> compensatedEvents = new CopyOnWriteArrayList<>();
        MockStreamingChatModel model = MockStreamingChatModel.thatResponds(
                AiMessage.from(CREDIT), AiMessage.from("Withdrawing", List.of(WITHDRAW)));

        TokenStream tokenStream = tokenStream(model, bank, null, context -> {
            context.eventListenerRegistrar.shouldThrowExceptionOnEventError(true);
            context.eventListenerRegistrar.register((AiServiceCancelledListener) event -> {
                throw new IllegalStateException("listener failed");
            });
            context.eventListenerRegistrar.register((ToolCompensatedEventListener) compensatedEvents::add);
        });

        CompletableFuture<Throwable> cancelFailure = new CompletableFuture<>();
        tokenStream
                .onPartialResponseWithContext((partialResponse, context) -> {
                    try {
                        context.streamingHandle().cancel();
                        cancelFailure.complete(null);
                    } catch (RuntimeException e) {
                        cancelFailure.complete(e);
                    }
                })
                .onError(ignored -> {})
                .start();

        assertThat(cancelFailure)
                .succeedsWithin(10, SECONDS)
                .satisfies(failure -> assertThat(failure)
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessage("listener failed"));
        awaitSingleCompensation(compensatedEvents);
        assertThat(bank.calls).containsExactly("credit:Mario", "uncredit:Mario");
        assertThat(compensatedEvents).hasSize(1);
    }

    @Test
    void token_stream_should_roll_back_on_cancellation_on_the_complete_response_processing_executor() {

        Bank bank = new Bank();
        CompletableFuture<ToolCompensatedEvent> compensated = new CompletableFuture<>();
        List<Thread> processingThreads = new CopyOnWriteArrayList<>();
        Executor processingExecutor = task -> {
            Thread thread = new Thread(task, "processing");
            processingThreads.add(thread);
            thread.start();
        };
        MockStreamingChatModel model = MockStreamingChatModel.thatResponds(
                AiMessage.from(CREDIT), AiMessage.from("Withdrawing", List.of(WITHDRAW)));

        TokenStream tokenStream = tokenStream(
                model,
                bank,
                processingExecutor,
                context -> context.eventListenerRegistrar.register(
                        (ToolCompensatedEventListener) compensated::complete));

        AtomicReference<Thread> cancellingThread = new AtomicReference<>();
        tokenStream
                .onPartialResponseWithContext((partialResponse, context) -> {
                    cancellingThread.set(Thread.currentThread());
                    context.streamingHandle().cancel();
                })
                .onError(ignored -> {})
                .start();

        assertThat(compensated)
                .succeedsWithin(10, SECONDS)
                .satisfies(event -> assertThat(event.reason()).isEqualTo(CompensationReason.INVOCATION_CANCELLED));
        assertThat(bank.calls).containsExactly("credit:Mario", "uncredit:Mario");
        assertThat(processingThreads)
                .hasSize(2)
                .last()
                .isSameAs(bank.uncreditThread)
                .isNotSameAs(cancellingThread.get());
    }

    @Test
    void token_stream_should_not_deliver_the_final_answer_when_cancelled_before_it_is_processed() throws Exception {

        Bank bank = new Bank();
        ChatMemory memory = MessageWindowChatMemory.withMaxMessages(20);
        CompletableFuture<ToolCompensatedEvent> compensated = new CompletableFuture<>();
        CountDownLatch finalAnswerHeld = new CountDownLatch(1);
        CountDownLatch releaseFinalAnswer = new CountDownLatch(1);
        AtomicInteger submittedTasks = new AtomicInteger();
        List<Thread> processingThreads = new CopyOnWriteArrayList<>();
        // the second task processes the final answer: it is held until the invocation is cancelled
        Executor processingExecutor = task -> {
            int taskNumber = submittedTasks.incrementAndGet();
            Thread thread = new Thread(() -> {
                if (taskNumber == 2) {
                    finalAnswerHeld.countDown();
                    try {
                        releaseFinalAnswer.await(10, SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                task.run();
            });
            processingThreads.add(thread);
            thread.start();
        };
        MockStreamingChatModel model =
                MockStreamingChatModel.thatResponds(AiMessage.from(CREDIT), AiMessage.from("done"));

        TokenStream tokenStream = tokenStream(model, bank, processingExecutor, memory, context -> context
                .eventListenerRegistrar.register((ToolCompensatedEventListener) compensated::complete));

        AtomicReference<StreamingHandle> streamingHandle = new AtomicReference<>();
        CompletableFuture<Object> completed = new CompletableFuture<>();
        tokenStream
                .onPartialResponseWithContext(
                        (partialResponse, context) -> streamingHandle.set(context.streamingHandle()))
                .onCompleteResponse(completed::complete)
                .onError(completed::completeExceptionally)
                .start();

        assertThat(finalAnswerHeld.await(10, SECONDS)).isTrue();
        streamingHandle.get().cancel();
        assertThat(compensated).succeedsWithin(10, SECONDS);
        releaseFinalAnswer.countDown();
        for (Thread processingThread : processingThreads) {
            processingThread.join(10_000);
        }

        assertThat(bank.calls).containsExactly("credit:Mario", "uncredit:Mario");
        assertThat(completed).isNotDone();
        assertThat(memory.messages())
                .noneMatch(message -> message instanceof AiMessage aiMessage && "done".equals(aiMessage.text()));
    }

    @Test
    void token_stream_should_roll_back_a_tool_of_the_cancelled_round_once_it_has_finished() {

        CancellingBank bank = new CancellingBank();
        ChatMemory memory = MessageWindowChatMemory.withMaxMessages(20);
        List<ToolCompensatedEvent> compensatedEvents = new CopyOnWriteArrayList<>();
        // The model continues to deliver the response after cancellation.
        MockStreamingChatModel model = MockStreamingChatModel.thatResponds(
                AiMessage.from("Crediting", List.of(CREDIT, WITHDRAW)), AiMessage.from("done"));

        TokenStreamAssistant assistant = AiServices.builder(TokenStreamAssistant.class)
                .streamingChatModel(StreamingTestModels.streamingOnCallingThreadEvenAfterCancellation(model))
                .chatMemory(memory)
                .tools(bank)
                // credit is started once the next tool call is announced, and runs on the thread that streams the
                // response
                .executeToolsConcurrently(Runnable::run)
                .compensateOnToolErrors(true)
                .registerListener((ToolCompensatedEventListener) compensatedEvents::add)
                .build();

        CompletableFuture<Object> completed = new CompletableFuture<>();
        assistant
                .chat("transfer")
                .onPartialResponseWithContext(
                        (partialResponse, context) -> bank.streamingHandle = context.streamingHandle())
                .onCompleteResponse(completed::complete)
                .onError(completed::completeExceptionally)
                .start();

        awaitSingleCompensation(compensatedEvents);
        assertThat(bank.calls).containsExactly("credit:Mario", "credit finished", "uncredit:Mario");
        assertThat(compensatedEvents).singleElement().satisfies(event -> {
            assertThat(event.request().name()).isEqualTo("credit");
            assertThat(event.reason()).isEqualTo(CompensationReason.INVOCATION_CANCELLED);
        });
        // the response that arrived after the cancellation was not processed
        assertThat(memory.messages()).noneMatch(message -> message instanceof AiMessage);
        assertThat(model.requests()).hasSize(1);
        assertThat(completed).isNotDone();
    }

    @Test
    void token_stream_should_not_start_another_tool_of_the_round_after_the_cancellation() {

        CancellingBank bank = new CancellingBank();
        List<ToolCompensatedEvent> compensatedEvents = new CopyOnWriteArrayList<>();
        // the complete tool call of withdraw still arrives after credit cancelled the invocation
        MockStreamingChatModel model = MockStreamingChatModel.thatResponds(
                AiMessage.from("Paying", List.of(CREDIT, WITHDRAW)), AiMessage.from("done"));

        TokenStreamAssistant assistant = AiServices.builder(TokenStreamAssistant.class)
                .streamingChatModel(StreamingTestModels.streamingOnCallingThreadEvenAfterCancellation(model))
                .tools(bank)
                .executeToolsConcurrently(Runnable::run)
                .compensateOnToolErrors(true)
                .registerListener((ToolCompensatedEventListener) compensatedEvents::add)
                .build();

        assistant
                .chat("transfer")
                .onPartialResponseWithContext(
                        (partialResponse, context) -> bank.streamingHandle = context.streamingHandle())
                .onError(ignored -> {})
                .start();

        awaitSingleCompensation(compensatedEvents);
        assertThat(bank.calls).containsExactly("credit:Mario", "credit finished", "uncredit:Mario");
        assertThat(compensatedEvents).hasSize(1);
        assertThat(model.requests()).hasSize(1);
    }

    static Stream<Arguments> inconsistentStreamingResponses() {
        return Stream.of(
                Arguments.of(Mode.REACTIVE, 2), Arguments.of(Mode.REACTIVE, 0), Arguments.of(Mode.TOKEN_STREAM, 0));
    }

    @ParameterizedTest
    @MethodSource("inconsistentStreamingResponses")
    void should_wait_for_and_compensate_announced_tool_before_failing(Mode mode, int reportedCalls) throws Exception {
        var bank = new SlowBank();
        var responseReceived = new CountDownLatch(1);
        var textOnly = new CompleteResponse(
                ChatResponse.builder().aiMessage(AiMessage.from("done")).build());
        var model = (reportedCalls == 0)
                ? StreamingTestModels.mappingEvents(
                        MockStreamingChatModel.thatResponds(AiMessage.from(CREDIT)),
                        event -> (event instanceof CompleteResponse) ? textOnly : event)
                : StreamingTestModels.announcingToolCallsAt(
                        MockStreamingChatModel.thatResponds(AiMessage.from(CREDIT, WITHDRAW)), Map.of(0, 2));

        Consumer<AiServices<?>> configure = builder -> builder.streamingChatModel(model)
                .tools(bank)
                .executeToolsConcurrently()
                .compensateOnToolErrors(true)
                .registerListener((AiServiceResponseReceivedListener) event -> responseReceived.countDown())
                .registerListener((AiServiceErrorListener) event -> bank.calls.add("error"));
        var answer = CompletableFuture.supplyAsync(() -> chat(mode, List.of(AiMessage.from("done")), configure))
                .thenCompose(future -> future);

        try {
            assertThat(bank.started.await(5, SECONDS)).isTrue();
            assertThat(responseReceived.await(5, SECONDS)).isTrue();
            assertThat(answer).isNotDone();
        } finally {
            bank.release.countDown();
        }

        assertThat(answer)
                .failsWithin(5, SECONDS)
                .withThrowableOfType(ExecutionException.class)
                .havingCause()
                .isInstanceOf(IllegalStateException.class)
                .withMessageContaining("announced a tool call at position")
                .withMessageContaining("its response has %s tool calls".formatted(reportedCalls));
        assertThat(bank.calls).containsExactly("credit:Mario", "credit finished", "uncredit:Mario", "error");
    }

    private static final ToolExecutionRequest CREDIT_20 = ToolExecutionRequest.builder()
            .id("credit-call")
            .name("credit")
            .arguments("{\"amount\":20}")
            .build();

    private static final ToolExecutionRequest FAIL = ToolExecutionRequest.builder()
            .id("fail-call")
            .name("fail")
            .arguments("{}")
            .build();

    private static final String CREDIT_ROLLED_BACK_BECAUSE_FAIL_FAILED =
            "Tool 'credit' was executed successfully but was rolled back because tool 'fail' failed";

    // how a streaming model announces the credit call of its response, which starts the tool in the reactive mode
    enum AnnouncedCredit {
        OTHER_ARGUMENTS(call -> call.toBuilder().arguments("{\"amount\":10}").build()),
        OTHER_ID(call -> call.toBuilder().id("announced-credit-call").build()),
        OTHER_ARGUMENTS_FORMATTING(call -> call.toBuilder().arguments("{\"amount\": 20}").build()),
        OTHER_ID_AND_ARGUMENTS(call -> call.toBuilder()
                .id("announced-credit-call")
                .arguments("{\"amount\":10}")
                .build());

        final UnaryOperator<ToolExecutionRequest> announced;

        AnnouncedCredit(UnaryOperator<ToolExecutionRequest> announced) {
            this.announced = announced;
        }
    }

    static class Account {

        final List<ToolExecutionRequest> compensated = new CopyOnWriteArrayList<>();

        @Tool
        String credit(@P(name = "amount") int amount) {
            return "credited " + amount;
        }

        @CompensateFor("credit")
        void uncredit(ToolExecution toolExecution) {
            compensated.add(toolExecution.request());
        }
    }

    static class FailingTool {

        @Tool
        String fail() {
            throw new IllegalStateException("fail failed");
        }
    }

    static Stream<Arguments> streamingModesAndAnnouncedCredits() {
        return Stream.of(Mode.REACTIVE, Mode.TOKEN_STREAM)
                .flatMap(mode -> Stream.of(AnnouncedCredit.values()).map(announced -> Arguments.of(mode, announced)));
    }

    @ParameterizedTest
    @MethodSource("streamingModesAndAnnouncedCredits")
    void should_give_the_compensating_method_the_request_its_tool_was_executed_with(
            Mode mode, AnnouncedCredit announcedCredit) {

        Account account = new Account();
        ChatMemory memory = MessageWindowChatMemory.withMaxMessages(20);

        CompletableFuture<String> answer = chatAnnouncing(
                mode,
                announcedCredit,
                memory,
                List.of(AiMessage.from(CREDIT_20), AiMessage.from(FAIL), AiMessage.from("done")),
                aiServices -> aiServices.tools(account, new FailingTool()));

        assertThat(answer).succeedsWithin(10, SECONDS).isEqualTo("done");
        assertThat(account.compensated).containsExactly(executedCredit(mode, announcedCredit));
        assertCreditRolledBackInTheFinalResponse(memory);
    }

    @ParameterizedTest
    @EnumSource(value = Mode.class, names = {"REACTIVE", "TOKEN_STREAM"})
    void should_give_the_compensating_action_of_an_ai_service_tool_the_request_its_tool_was_executed_with(Mode mode) {

        List<ToolExecutionRequest> compensated = new CopyOnWriteArrayList<>();
        AiServiceTool credit = AiServiceTool.builder()
                .toolSpecification(ToolSpecification.builder()
                        .name("credit")
                        .parameters(JsonObjectSchema.builder()
                                .addIntegerProperty("amount")
                                .build())
                        .build())
                .toolExecutor(new CreditExecutor())
                .compensatingAction(ToolCompensatingAction.from(toolExecution -> compensated.add(toolExecution.request())))
                .build();
        List<AiServiceTool> programmaticTools = List.of(credit);
        ChatMemory memory = MessageWindowChatMemory.withMaxMessages(20);

        CompletableFuture<String> answer = chatAnnouncing(
                mode,
                AnnouncedCredit.OTHER_ID_AND_ARGUMENTS,
                memory,
                List.of(AiMessage.from(CREDIT_20), AiMessage.from(FAIL), AiMessage.from("done")),
                aiServices -> aiServices.tools(programmaticTools).tools(new FailingTool()));

        assertThat(answer).succeedsWithin(10, SECONDS).isEqualTo("done");
        assertThat(compensated).containsExactly(executedCredit(mode, AnnouncedCredit.OTHER_ID_AND_ARGUMENTS));
        assertCreditRolledBackInTheFinalResponse(memory);
    }

    @ParameterizedTest
    @EnumSource(value = Mode.class, names = {"REACTIVE", "TOKEN_STREAM"})
    void should_roll_back_in_the_same_round_a_call_announced_with_another_id_and_other_arguments(Mode mode) {

        Account account = new Account();
        ChatMemory memory = MessageWindowChatMemory.withMaxMessages(20);

        CompletableFuture<String> answer = chatAnnouncing(
                mode,
                AnnouncedCredit.OTHER_ID_AND_ARGUMENTS,
                memory,
                List.of(AiMessage.from(CREDIT_20, FAIL), AiMessage.from("done")),
                aiServices -> aiServices.tools(account, new FailingTool()));

        assertThat(answer).succeedsWithin(10, SECONDS).isEqualTo("done");
        assertThat(account.compensated)
                .containsExactly(executedCredit(mode, AnnouncedCredit.OTHER_ID_AND_ARGUMENTS));
        assertCreditRolledBackInTheFinalResponse(memory);
        assertThat(toolResultTexts(memory, "fail")).containsExactly("fail failed");
    }

    // the events report a call with the request of the final response, which the chat memory keeps
    @Test
    void should_report_the_request_of_the_final_response_in_the_tool_events_of_a_call_announced_with_another_one() {

        Account account = new Account();
        ChatMemory memory = MessageWindowChatMemory.withMaxMessages(20);
        List<ToolExecutedEvent> executedEvents = new CopyOnWriteArrayList<>();
        List<ToolCompensatedEvent> compensatedEvents = new CopyOnWriteArrayList<>();

        CompletableFuture<String> answer = chatAnnouncing(
                Mode.REACTIVE,
                AnnouncedCredit.OTHER_ID_AND_ARGUMENTS,
                memory,
                List.of(AiMessage.from(CREDIT_20), AiMessage.from(FAIL), AiMessage.from("done")),
                aiServices -> aiServices
                        .tools(account, new FailingTool())
                        .registerListener((ToolExecutedEventListener) executedEvents::add)
                        .registerListener((ToolCompensatedEventListener) compensatedEvents::add));

        assertThat(answer).succeedsWithin(10, SECONDS).isEqualTo("done");
        assertThat(account.compensated)
                .containsExactly(AnnouncedCredit.OTHER_ID_AND_ARGUMENTS.announced.apply(CREDIT_20));
        assertThat(executedEvents)
                .filteredOn(event -> event.request().name().equals("credit"))
                .singleElement()
                .satisfies(event -> assertThat(event.request()).isEqualTo(CREDIT_20));
        assertThat(compensatedEvents)
                .singleElement()
                .satisfies(event -> assertThat(event.request()).isEqualTo(CREDIT_20));
    }

    // the reactive mode starts a tool on the announcement of its call, the token stream on the final response
    private static ToolExecutionRequest executedCredit(Mode mode, AnnouncedCredit announcedCredit) {
        return (mode == Mode.REACTIVE) ? announcedCredit.announced.apply(CREDIT_20) : CREDIT_20;
    }

    private static CompletableFuture<String> chatAnnouncing(
            Mode mode,
            AnnouncedCredit announcedCredit,
            ChatMemory memory,
            List<AiMessage> responses,
            Consumer<AiServices<?>> tools) {
        StreamingChatModel model = StreamingTestModels.mappingEvents(
                MockStreamingChatModel.thatResponds(responses.toArray(new AiMessage[0])),
                event -> announcingCredit(event, announcedCredit));
        return chat(mode, List.of(AiMessage.from("unused")), aiServices -> {
            aiServices
                    .streamingChatModel(model)
                    .chatMemory(memory)
                    .compensateOnToolErrors(true)
                    .toolExecutionErrorHandler(ToolExecutionErrorHandler.sendExceptionMessageToLlm());
            tools.accept(aiServices);
        });
    }

    private static ChatModelStreamingEvent announcingCredit(
            ChatModelStreamingEvent event, AnnouncedCredit announcedCredit) {
        if (event instanceof PartialToolCall partialToolCall && "credit".equals(partialToolCall.name())) {
            return null;
        }
        if (event instanceof CompleteToolCall completeToolCall
                && "credit".equals(completeToolCall.toolExecutionRequest().name())) {
            return new CompleteToolCall(
                    completeToolCall.index(), announcedCredit.announced.apply(completeToolCall.toolExecutionRequest()));
        }
        return event;
    }

    private static void assertCreditRolledBackInTheFinalResponse(ChatMemory memory) {
        List<ChatMessage> messages = memory.messages();
        AiMessage creditCall = messages.stream()
                .filter(message -> message instanceof AiMessage aiMessage
                        && aiMessage.hasToolExecutionRequests()
                        && aiMessage.toolExecutionRequests().get(0).name().equals("credit"))
                .map(AiMessage.class::cast)
                .findFirst()
                .orElseThrow();
        assertThat(creditCall.toolExecutionRequests().get(0)).isEqualTo(CREDIT_20);
        assertThat(messages)
                .filteredOn(message -> message instanceof ToolExecutionResultMessage result
                        && "credit".equals(result.toolName()))
                .singleElement()
                .isInstanceOfSatisfying(ToolExecutionResultMessage.class, result -> {
                    assertThat(result.id()).isEqualTo(CREDIT_20.id());
                    assertThat(result.text()).isEqualTo(CREDIT_ROLLED_BACK_BECAUSE_FAIL_FAILED);
                });
    }

    // the reactive AI Service runs tools through executeAsync
    private static class CreditExecutor implements ToolExecutor {

        @Override
        public String execute(ToolExecutionRequest request, Object memoryId) {
            return "credited";
        }

        @Override
        public CompletableFuture<ToolExecutionResult> executeAsync(
                ToolExecutionRequest request, InvocationContext context) {
            return CompletableFuture.completedFuture(
                    ToolExecutionResult.builder().resultText("credited").build());
        }
    }

    @Test
    void token_stream_should_roll_back_a_tool_still_running_when_cancelled_exactly_once() throws Exception {

        SlowBank bank = new SlowBank();
        ChatMemory memory = MessageWindowChatMemory.withMaxMessages(20);
        List<ToolCompensatedEvent> compensatedEvents = new CopyOnWriteArrayList<>();
        CountDownLatch responseReceived = new CountDownLatch(1);
        MockStreamingChatModel model = MockStreamingChatModel.thatResponds(
                AiMessage.from("Crediting", List.of(CREDIT)), AiMessage.from("done"));

        TokenStreamAssistant assistant = AiServices.builder(TokenStreamAssistant.class)
                .streamingChatModel(StreamingTestModels.streamingOnCallingThread(model))
                .chatMemory(memory)
                .tools(bank)
                .executeToolsConcurrently()
                .compensateOnToolErrors(true)
                .registerListener((ToolCompensatedEventListener) compensatedEvents::add)
                // fired once the processing of the response has claimed it, before it waits for the running tool
                .registerListener((AiServiceResponseReceivedListener) event -> responseReceived.countDown())
                .build();

        AtomicReference<StreamingHandle> streamingHandle = new AtomicReference<>();
        CompletableFuture<Object> completed = new CompletableFuture<>();
        Thread streamingThread = new Thread(() -> assistant
                .chat("transfer")
                .onPartialResponseWithContext(
                        (partialResponse, context) -> streamingHandle.set(context.streamingHandle()))
                .onCompleteResponse(completed::complete)
                .onError(completed::completeExceptionally)
                .start());
        streamingThread.start();

        assertThat(responseReceived.await(10, SECONDS)).isTrue();
        // claiming the response does not mean that a thread of the executor has started credit yet
        assertThat(bank.started.await(10, SECONDS)).isTrue();
        streamingHandle.get().cancel();
        bank.release.countDown();
        streamingThread.join(10_000);

        awaitSingleCompensation(compensatedEvents);
        assertThat(bank.calls).containsExactly("credit:Mario", "credit finished", "uncredit:Mario");
        assertThat(compensatedEvents).singleElement().satisfies(event -> assertThat(event.reason())
                .isEqualTo(CompensationReason.INVOCATION_CANCELLED));
        // the result was saved before the rollback, so the tool call in the chat memory has a result
        assertThat(toolResultTexts(memory, "credit")).containsExactly(CREDIT_ROLLED_BACK_ON_CANCELLATION);
        assertThat(model.requests()).hasSize(1);
        assertThat(completed).isNotDone();
    }

    @Test
    void token_stream_should_not_start_a_queued_tool_call_of_a_response_that_is_being_processed_when_cancelled()
            throws Exception {

        QueueingBank bank = new QueueingBank();
        ChatMemory memory = MessageWindowChatMemory.withMaxMessages(20);
        List<ToolCompensatedEvent> compensatedEvents = new CopyOnWriteArrayList<>();
        List<ToolExecutedEvent> executedEvents = new CopyOnWriteArrayList<>();
        List<String> callbacks = new CopyOnWriteArrayList<>();
        var responseReceived = new CountDownLatch(1);
        var resumeProcessing = new CompletableFuture<Void>().orTimeout(10, SECONDS);
        ExecutorService toolExecutor = Executors.newSingleThreadExecutor();
        // withdraw waits for the only thread of the executor, which credit holds
        MockStreamingChatModel model = MockStreamingChatModel.thatResponds(
                AiMessage.from("Paying", List.of(CREDIT, WITHDRAW)), AiMessage.from("done"));

        TokenStreamAssistant assistant = AiServices.builder(TokenStreamAssistant.class)
                .streamingChatModel(StreamingTestModels.streamingOnCallingThread(model))
                .chatMemory(memory)
                .tools(bank)
                .executeToolsConcurrently(toolExecutor)
                .compensateOnToolErrors(true)
                .beforeToolExecution(
                        before -> callbacks.add("before " + before.request().name()))
                .afterToolExecution(
                        after -> callbacks.add("after " + after.request().name()))
                .registerListener((ToolExecutedEventListener) executedEvents::add)
                .registerListener((ToolCompensatedEventListener) compensatedEvents::add)
                // Cancel after claiming the response but before the runner can store it.
                .registerListener((AiServiceResponseReceivedListener) event -> {
                    responseReceived.countDown();
                    resumeProcessing.join();
                })
                .build();

        AtomicReference<StreamingHandle> streamingHandle = new AtomicReference<>();
        CompletableFuture<Object> completed = new CompletableFuture<>();
        Thread streamingThread = new Thread(() -> assistant
                .chat("transfer")
                .onPartialResponseWithContext(
                        (partialResponse, context) -> streamingHandle.set(context.streamingHandle()))
                .onCompleteResponse(completed::complete)
                .onError(completed::completeExceptionally)
                .start());
        streamingThread.start();

        try {
            // the processing of the response has claimed it, so this is the claimed-response path
            assertThat(responseReceived.await(10, SECONDS)).isTrue();
            // and the only thread of the executor is inside credit, so withdraw is waiting in its queue
            assertThat(bank.started.await(10, SECONDS)).isTrue();
            streamingHandle.get().cancel();
            resumeProcessing.complete(null);
            bank.release.countDown();
            streamingThread.join(10_000);
            awaitSingleCompensation(compensatedEvents);
        } finally {
            resumeProcessing.complete(null);
            bank.release.countDown();
            toolExecutor.shutdownNow();
        }

        // the queued withdraw did not start, and the credit that was running was rolled back
        assertThat(bank.calls).containsExactly("credit:Mario", "credit finished", "uncredit:Mario");
        assertThat(callbacks).containsExactly("before credit", "after credit");
        assertThat(executedEvents)
                .singleElement()
                .returns("credit", event -> event.request().name());
        assertThat(compensatedEvents).singleElement().satisfies(event -> {
            assertThat(event.request().name()).isEqualTo("credit");
            assertThat(event.reason()).isEqualTo(CompensationReason.INVOCATION_CANCELLED);
        });
        // no tool call of the round is left in the chat memory without a result
        assertThat(toolResultTexts(memory, "credit")).containsExactly(CREDIT_ROLLED_BACK_ON_CANCELLATION);
        assertThat(toolResultTexts(memory, "withdraw"))
                .containsExactly("The invocation was cancelled before this tool was executed");
        // in the order of the tool calls, each answering its own call, both as errors
        assertThat(memory.messages())
                .filteredOn(ToolExecutionResultMessage.class::isInstance)
                .map(ToolExecutionResultMessage.class::cast)
                .extracting(
                        ToolExecutionResultMessage::id,
                        ToolExecutionResultMessage::toolName,
                        ToolExecutionResultMessage::isError)
                .containsExactly(tuple("1", "credit", true), tuple("2", "withdraw", true));
        assertThat(model.requests()).hasSize(1);
        assertThat(completed).isNotDone();
    }

    @Test
    void token_stream_should_save_a_skipped_call_before_a_later_call_that_ran() {
        var bank = new CancellingBank();
        var memory = MessageWindowChatMemory.withMaxMessages(20);
        var queuedTools = new ArrayDeque<Runnable>();
        var model = MockStreamingChatModel.thatResponds(AiMessage.from("Paying", List.of(WITHDRAW, CREDIT)));
        var assistant = AiServices.builder(TokenStreamAssistant.class)
                .streamingChatModel(StreamingTestModels.streamingOnCallingThread(model))
                .chatMemory(memory)
                .tools(bank)
                .executeToolsConcurrently(queuedTools::addLast)
                .build();

        assistant
                .chat("transfer")
                .onPartialResponseWithContext((text, context) -> bank.streamingHandle = context.streamingHandle())
                // Run credit after the response is claimed. It cancels while withdraw is still queued.
                .onIntermediateResponse(response -> queuedTools.removeLast().run())
                .onError(error -> {
                    throw new AssertionError(error);
                })
                .start();

        assertThat(bank.calls).containsExactly("credit:Mario", "credit finished");
        // The same queue now holds the skipped dispatch and the cancellation cleanup.
        while (!queuedTools.isEmpty()) {
            queuedTools.removeFirst().run();
        }
        assertThat(bank.calls).containsExactly("credit:Mario", "credit finished");
        assertThat(memory.messages())
                .filteredOn(ToolExecutionResultMessage.class::isInstance)
                .map(ToolExecutionResultMessage.class::cast)
                .extracting(ToolExecutionResultMessage::id, ToolExecutionResultMessage::text)
                .containsExactly(
                        tuple(WITHDRAW.id(), "The invocation was cancelled before this tool was executed"),
                        tuple(CREDIT.id(), "credited"));
    }

    @Test
    void token_stream_should_start_no_further_tool_and_save_the_round_before_rolling_back_when_cancelled_during_sequential_tools() {

        CancellingBank bank = new CancellingBank();
        ChatMemory memory = MessageWindowChatMemory.withMaxMessages(20);
        List<ToolCompensatedEvent> compensatedEvents = new CopyOnWriteArrayList<>();
        MockStreamingChatModel model = MockStreamingChatModel.thatResponds(
                AiMessage.from("Paying", List.of(CREDIT, WITHDRAW)), AiMessage.from("done"));

        TokenStreamAssistant assistant = AiServices.builder(TokenStreamAssistant.class)
                .streamingChatModel(StreamingTestModels.streamingOnCallingThread(model))
                .chatMemory(memory)
                .tools(bank)
                .compensateOnToolErrors(true)
                .registerListener((ToolCompensatedEventListener) compensatedEvents::add)
                .build();

        CompletableFuture<Object> completed = new CompletableFuture<>();
        assistant
                .chat("transfer")
                .onPartialResponseWithContext(
                        (partialResponse, context) -> bank.streamingHandle = context.streamingHandle())
                .onCompleteResponse(completed::complete)
                .onError(completed::completeExceptionally)
                .start();

        // credit cancels the invocation while the tools of the round run one after the other: withdraw does not start
        awaitSingleCompensation(compensatedEvents);
        assertThat(bank.calls).containsExactly("credit:Mario", "credit finished", "uncredit:Mario");
        assertThat(compensatedEvents).singleElement().satisfies(event -> {
            assertThat(event.request().name()).isEqualTo("credit");
            assertThat(event.reason()).isEqualTo(CompensationReason.INVOCATION_CANCELLED);
        });
        assertThat(toolResultTexts(memory, "credit")).containsExactly(CREDIT_ROLLED_BACK_ON_CANCELLATION);
        assertThat(toolResultTexts(memory, "withdraw")).containsExactly(NOT_EXECUTED_BECAUSE_CANCELLED);
        assertThat(model.requests()).hasSize(1);
        assertThat(completed).isNotDone();
    }

    @Test
    void token_stream_should_send_no_further_request_when_cancelled_during_sequential_tools_without_compensation() {

        CancellingBank bank = new CancellingBank();
        ChatMemory memory = MessageWindowChatMemory.withMaxMessages(20);
        MockStreamingChatModel model = MockStreamingChatModel.thatResponds(
                AiMessage.from("Paying", List.of(CREDIT, WITHDRAW)), AiMessage.from("done"));

        TokenStreamAssistant assistant = AiServices.builder(TokenStreamAssistant.class)
                .streamingChatModel(StreamingTestModels.streamingOnCallingThread(model))
                .chatMemory(memory)
                .tools(bank)
                .compensateOnToolErrors(false)
                .build();

        CompletableFuture<Object> completed = new CompletableFuture<>();
        assistant
                .chat("transfer")
                .onPartialResponseWithContext(
                        (partialResponse, context) -> bank.streamingHandle = context.streamingHandle())
                .onCompleteResponse(completed::complete)
                .onError(completed::completeExceptionally)
                .start();

        // credit cancels the invocation: withdraw does not start, the results of the round are saved, and nothing more
        // is sent
        assertThat(bank.calls).containsExactly("credit:Mario", "credit finished");
        await().atMost(10, SECONDS)
                .until(() -> !toolResultTexts(memory, "withdraw").isEmpty());
        assertThat(toolResultTexts(memory, "credit")).containsExactly("credited");
        assertThat(toolResultTexts(memory, "withdraw")).containsExactly(NOT_EXECUTED_BECAUSE_CANCELLED);
        assertThat(model.requests()).hasSize(1);
        assertThat(completed).isNotDone();
    }

    @ParameterizedTest
    @EnumSource(CancellationWhileSaving.class)
    void token_stream_should_roll_back_and_stop_when_cancelled_while_the_results_of_a_round_are_saved(
            CancellationWhileSaving moment) {

        Bank bank = new Bank();
        MemoryCancellingWhileSaving memory = new MemoryCancellingWhileSaving(moment);
        List<ToolCompensatedEvent> compensatedEvents = new CopyOnWriteArrayList<>();
        AtomicInteger cancelledEvents = new AtomicInteger();
        MockStreamingChatModel model = MockStreamingChatModel.thatResponds(
                AiMessage.from("Crediting", List.of(CREDIT)), AiMessage.from("done"));

        TokenStreamAssistant assistant = AiServices.builder(TokenStreamAssistant.class)
                .streamingChatModel(StreamingTestModels.streamingOnCallingThread(model))
                .chatMemory(memory)
                .tools(bank)
                .compensateOnToolErrors(true)
                .registerListener((ToolCompensatedEventListener) compensatedEvents::add)
                .registerListener((AiServiceCancelledListener) event -> cancelledEvents.incrementAndGet())
                .build();

        CompletableFuture<Object> completed = new CompletableFuture<>();
        assistant
                .chat("transfer")
                .onPartialResponseWithContext(
                        (partialResponse, context) -> memory.streamingHandle = context.streamingHandle())
                .onCompleteResponse(completed::complete)
                .onError(completed::completeExceptionally)
                .start();

        awaitSingleCompensation(compensatedEvents);
        assertThat(bank.calls).containsExactly("credit:Mario", "uncredit:Mario");
        assertThat(compensatedEvents).singleElement().satisfies(event -> {
            assertThat(event.request().name()).isEqualTo("credit");
            assertThat(event.reason()).isEqualTo(CompensationReason.INVOCATION_CANCELLED);
        });
        assertThat(cancelledEvents).hasValue(1);
        // the result was saved before the rollback, so the tool call in the chat memory has a result
        assertThat(toolResultTexts(memory, "credit")).containsExactly(CREDIT_ROLLED_BACK_ON_CANCELLATION);
        // no next round
        assertThat(model.requests()).hasSize(1);
        assertThat(completed).isNotDone();
    }

    @Test
    void token_stream_should_roll_back_once_when_cancelled_while_saving_a_round_whose_tool_error_is_sent_to_the_llm() {

        Bank bank = new Bank();
        MemoryCancellingWhileSaving memory =
                new MemoryCancellingWhileSaving(CancellationWhileSaving.WHILE_THE_FIRST_RESULT_IS_ADDED);
        List<ToolCompensatedEvent> compensatedEvents = new CopyOnWriteArrayList<>();
        MockStreamingChatModel model = MockStreamingChatModel.thatResponds(
                AiMessage.from("Paying", List.of(CREDIT, WITHDRAW)), AiMessage.from("done"));

        TokenStreamAssistant assistant = AiServices.builder(TokenStreamAssistant.class)
                .streamingChatModel(StreamingTestModels.streamingOnCallingThread(model))
                .chatMemory(memory)
                .tools(bank)
                .compensateOnToolErrors(true)
                .toolExecutionErrorHandler(ToolExecutionErrorHandler.sendExceptionMessageToLlm())
                .registerListener((ToolCompensatedEventListener) compensatedEvents::add)
                .build();

        CompletableFuture<Object> completed = new CompletableFuture<>();
        assistant
                .chat("transfer")
                .onPartialResponseWithContext(
                        (partialResponse, context) -> memory.streamingHandle = context.streamingHandle())
                .onCompleteResponse(completed::complete)
                .onError(completed::completeExceptionally)
                .start();

        // the failed withdraw rolled back credit before the results were saved, so the cancellation has nothing left
        assertThat(bank.calls).containsExactly("credit:Mario", "withdraw:Mario", "uncredit:Mario");
        assertThat(compensatedEvents).singleElement().satisfies(event -> assertThat(event.reason())
                .isEqualTo(CompensationReason.TOOL_EXECUTION_FAILED));
        assertThat(toolResultTexts(memory, "credit")).containsExactly(CREDIT_ROLLED_BACK);
        assertThat(model.requests()).hasSize(1);
        assertThat(completed).isNotDone();
    }

    @Test
    void token_stream_should_roll_back_when_cancelled_during_a_round_whose_results_cannot_be_saved() {

        CancellingBank bank = new CancellingBank();
        MemoryFailingToSaveToolResults memory = new MemoryFailingToSaveToolResults();
        List<ToolCompensatedEvent> compensatedEvents = new CopyOnWriteArrayList<>();
        MockStreamingChatModel model = MockStreamingChatModel.thatResponds(
                AiMessage.from("Paying", List.of(CREDIT, WITHDRAW)), AiMessage.from("done"));

        TokenStreamAssistant assistant = AiServices.builder(TokenStreamAssistant.class)
                .streamingChatModel(StreamingTestModels.streamingOnCallingThread(model))
                .chatMemory(memory)
                .tools(bank)
                .compensateOnToolErrors(true)
                .registerListener((ToolCompensatedEventListener) compensatedEvents::add)
                .build();

        CompletableFuture<Object> completed = new CompletableFuture<>();
        assistant
                .chat("transfer")
                .onPartialResponseWithContext(
                        (partialResponse, context) -> bank.streamingHandle = context.streamingHandle())
                .onCompleteResponse(completed::complete)
                .onError(completed::completeExceptionally)
                .start();

        // credit cancels the invocation while the round runs, and then its results cannot be saved
        awaitSingleCompensation(compensatedEvents);
        assertThat(bank.calls).containsExactly("credit:Mario", "credit finished", "uncredit:Mario");
        assertThat(compensatedEvents).singleElement().satisfies(event -> assertThat(event.reason())
                .isEqualTo(CompensationReason.INVOCATION_CANCELLED));
        // a cancelled stream delivers nothing more, a failure included: it is logged
        assertThat(completed).isNotDone();
        assertThat(model.requests()).hasSize(1);
    }

    @ParameterizedTest
    @EnumSource(SavingFailure.class)
    void token_stream_should_rewrite_the_saved_results_of_a_cancelled_round_when_saving_them_fails(
            SavingFailure savingFailure) {

        CancellingBank bank = new CancellingBank();
        MemoryFailingAfterTheFirstToolResult memory = new MemoryFailingAfterTheFirstToolResult(
                savingFailure, () -> bank.calls.contains("uncredit:Mario"));
        List<ToolCompensatedEvent> compensatedEvents = new CopyOnWriteArrayList<>();
        MockStreamingChatModel model = MockStreamingChatModel.thatResponds(
                AiMessage.from("Paying", List.of(CREDIT, WITHDRAW)), AiMessage.from("done"));

        TokenStreamAssistant assistant = AiServices.builder(TokenStreamAssistant.class)
                .streamingChatModel(StreamingTestModels.streamingOnCallingThread(model))
                .chatMemory(memory)
                .tools(bank)
                .compensateOnToolErrors(true)
                .registerListener((ToolCompensatedEventListener) compensatedEvents::add)
                .build();

        assistant
                .chat("transfer")
                .onPartialResponseWithContext(
                        (partialResponse, context) -> bank.streamingHandle = context.streamingHandle())
                .onError(ignored -> {})
                .start();

        // credit cancels the invocation while the round runs, so withdraw does not start; the result of credit is
        // saved, and then saving fails
        awaitSingleCompensation(compensatedEvents);
        assertThat(bank.calls).containsExactly("credit:Mario", "credit finished", "uncredit:Mario");
        assertThat(compensatedEvents).singleElement().satisfies(event -> assertThat(event.reason())
                .isEqualTo(CompensationReason.INVOCATION_CANCELLED));
        assertThat(toolResultTexts(memory, "credit")).containsExactly(CREDIT_ROLLED_BACK_ON_CANCELLATION);
        if (savingFailure == SavingFailure.ADDING_THE_SECOND_RESULT) {
            assertThat(toolResultTexts(memory, "withdraw")).isEmpty();
        } else {
            assertThat(toolResultTexts(memory, "withdraw")).containsExactly(NOT_EXECUTED_BECAUSE_CANCELLED);
        }
        assertThat(model.requests()).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void token_stream_rolls_back_off_the_canceling_thread_when_the_processor_runs_inline_or_rejects_cleanup(
            boolean rejectsCleanup) {

        Bank bank = new Bank();
        List<ToolCompensatedEvent> compensatedEvents = new CopyOnWriteArrayList<>();
        MockStreamingChatModel model = MockStreamingChatModel.thatResponds(
                AiMessage.from(CREDIT), AiMessage.from("Withdrawing", List.of(WITHDRAW)));

        var cancelingThread = new AtomicReference<Thread>();
        Executor processor = rejectsCleanup ? new ExecutorRejectingAfter(1) : Runnable::run;
        TokenStream tokenStream = tokenStream(
                model,
                bank,
                processor,
                context -> context.eventListenerRegistrar.register(
                        (ToolCompensatedEventListener) compensatedEvents::add));

        CompletableFuture<Throwable> cancelFailure = new CompletableFuture<>();
        tokenStream
                .onPartialResponseWithContext((partialResponse, context) -> {
                    try {
                        cancelingThread.set(Thread.currentThread());
                        context.streamingHandle().cancel();
                        cancelFailure.complete(null);
                    } catch (RuntimeException e) {
                        cancelFailure.complete(e);
                    }
                })
                .onError(ignored -> {})
                .start();

        assertThat(cancelFailure).succeedsWithin(10, SECONDS).isNull();
        awaitSingleCompensation(compensatedEvents);
        assertThat(bank.uncreditThread).isNotSameAs(cancelingThread.get());
        assertThat(bank.calls).containsExactly("credit:Mario", "uncredit:Mario");
        assertThat(compensatedEvents).singleElement().satisfies(event -> assertThat(event.reason())
                .isEqualTo(CompensationReason.INVOCATION_CANCELLED));
    }

    @Test
    void token_stream_cancel_should_return_normally_when_the_chat_memory_cannot_be_rewritten() {

        Bank bank = new Bank();
        ChatMemory memory = new MemoryFailingOnRewrite();
        List<ToolCompensatedEvent> compensatedEvents = new CopyOnWriteArrayList<>();
        MockStreamingChatModel model = MockStreamingChatModel.thatResponds(
                AiMessage.from(CREDIT), AiMessage.from("Withdrawing", List.of(WITHDRAW)));

        TokenStreamAssistant assistant = AiServices.builder(TokenStreamAssistant.class)
                .streamingChatModel(model)
                .chatMemory(memory)
                .tools(bank)
                .compensateOnToolErrors(true)
                .registerListener((ToolCompensatedEventListener) compensatedEvents::add)
                .build();

        CompletableFuture<Throwable> cancelFailure = new CompletableFuture<>();
        assistant
                .chat("transfer")
                .onPartialResponseWithContext((partialResponse, context) -> {
                    try {
                        context.streamingHandle().cancel();
                        cancelFailure.complete(null);
                    } catch (RuntimeException e) {
                        cancelFailure.complete(e);
                    }
                })
                .onError(ignored -> {})
                .start();

        assertThat(cancelFailure).succeedsWithin(10, SECONDS).isNull();
        awaitSingleCompensation(compensatedEvents);
        assertThat(bank.calls).containsExactly("credit:Mario", "uncredit:Mario");
        // the failed rewrite is logged, and the event is fired anyway
        assertThat(toolResultTexts(memory, "credit")).containsExactly("credited");
        assertThat(compensatedEvents).singleElement().satisfies(event -> {
            assertThat(event.request().name()).isEqualTo("credit");
            assertThat(event.reason()).isEqualTo(CompensationReason.INVOCATION_CANCELLED);
        });
    }

    @Test
    void token_stream_should_not_roll_back_when_cancelled_without_compensation() {

        Bank bank = new Bank();
        List<ToolCompensatedEvent> compensatedEvents = new CopyOnWriteArrayList<>();
        MockStreamingChatModel model = MockStreamingChatModel.thatResponds(
                AiMessage.from(CREDIT), AiMessage.from("Withdrawing", List.of(WITHDRAW)), AiMessage.from("done"));

        TokenStreamAssistant assistant = AiServices.builder(TokenStreamAssistant.class)
                .streamingChatModel(model)
                .tools(bank)
                .registerListener((ToolCompensatedEventListener) compensatedEvents::add)
                .build();

        CompletableFuture<Void> cancelled = new CompletableFuture<>();
        assistant
                .chat("transfer")
                .onPartialResponseWithContext((partialResponse, context) -> {
                    context.streamingHandle().cancel();
                    cancelled.complete(null);
                })
                .onError(ignored -> {})
                .start();

        assertThat(cancelled).succeedsWithin(10, SECONDS);
        assertThat(bank.calls).containsExactly("credit:Mario");
        assertThat(compensatedEvents).isEmpty();
    }

    private static void assertCallsOfFailedRollback(BankWithFailingUncredit bank) {
        // credit and withdraw run in the same round, at the same time in the reactive mode
        assertThat(bank.calls)
                .containsExactlyInAnyOrder(
                        "reserve:Mario", "credit:Mario", "withdraw:Mario", "uncredit:Mario", "unreserve:Mario")
                .startsWith("reserve:Mario")
                .endsWith("uncredit:Mario", "unreserve:Mario");
    }

    private static void assertCompensationErrorsOfFailedRollback(
            List<ToolCompensatedEvent> compensatedEvents, BankWithFailingUncredit bank) {
        assertThat(compensatedEvents)
                .extracting(event -> event.request().name())
                .containsExactlyInAnyOrder("reserve", "credit");
        assertThat(compensatedEvents).allSatisfy(event -> {
            if (event.request().name().equals("credit")) {
                assertThat(event.compensationError()).isSameAs(bank.uncreditFailure);
            } else {
                assertThat(event.compensationError()).isNull();
            }
        });
    }

    // the error the invocation failed with, as the caller gets it
    private static Throwable failureOf(CompletableFuture<String> answer) throws Exception {
        Throwable failure = answer.handle((result, error) -> error).get(10, SECONDS);
        while (failure instanceof CompletionException && failure.getCause() != null) {
            failure = failure.getCause();
        }
        assertThat(failure).isNotNull();
        return failure;
    }

    private static void assertInvalidArgumentsFailure(CompletableFuture<String> answer) {
        assertThat(answer)
                .failsWithin(10, SECONDS)
                .withThrowableOfType(ExecutionException.class)
                .havingRootCause()
                .withMessageContaining("Unexpected character ('i'");
    }

    private static CompletableFuture<String> chat(
            Mode mode, List<AiMessage> responses, Consumer<AiServices<?>> configurer) {
        AiMessage[] aiMessages = responses.toArray(new AiMessage[0]);
        return switch (mode) {
            case SYNC -> {
                AiServices<SyncAssistant> aiServices =
                        AiServices.builder(SyncAssistant.class).chatModel(chatModel(aiMessages));
                configurer.accept(aiServices);
                SyncAssistant assistant = aiServices.build();
                try {
                    yield CompletableFuture.completedFuture(assistant.chat("transfer"));
                } catch (RuntimeException e) {
                    yield CompletableFuture.failedFuture(e);
                }
            }
            case TOKEN_STREAM -> {
                AiServices<TokenStreamAssistant> aiServices = AiServices.builder(TokenStreamAssistant.class)
                        .streamingChatModel(streamingChatModel(aiMessages));
                configurer.accept(aiServices);
                CompletableFuture<String> answer = new CompletableFuture<>();
                aiServices
                        .build()
                        .chat("transfer")
                        .onPartialResponse(ignored -> {})
                        .onCompleteResponse(response -> answer.complete(response.aiMessage().text()))
                        .onError(answer::completeExceptionally)
                        .start();
                yield answer;
            }
            case COMPLETABLE_FUTURE -> {
                AiServices<AsyncAssistant> aiServices =
                        AiServices.builder(AsyncAssistant.class).chatModel(chatModel(aiMessages));
                configurer.accept(aiServices);
                yield aiServices.build().chat("transfer");
            }
            case REACTIVE -> {
                AiServices<ReactiveAssistant> aiServices = AiServices.builder(ReactiveAssistant.class)
                        .streamingChatModel(StreamingEventChatModelMock.thatStreams(aiMessages));
                configurer.accept(aiServices);
                StringCollector collector = new StringCollector();
                aiServices.build().chat("transfer").subscribe(collector);
                yield collector.answer;
            }
        };
    }

    // the mock gives each tool call without an id an id of its own, so a script with tool calls without an id is
    // answered without ids, as by a provider that gives tool calls no id
    private static ChatModel chatModel(AiMessage[] aiMessages) {
        MockChatModel model = MockChatModel.thatResponds(aiMessages);
        return hasToolCallsWithoutId(aiMessages) ? withoutToolCallIds(model) : model;
    }

    private static StreamingChatModel streamingChatModel(AiMessage[] aiMessages) {
        MockStreamingChatModel model = MockStreamingChatModel.thatResponds(aiMessages);
        return hasToolCallsWithoutId(aiMessages) ? StreamingTestModels.withoutToolCallIds(model) : model;
    }

    private static boolean hasToolCallsWithoutId(AiMessage[] aiMessages) {
        return Stream.of(aiMessages)
                .flatMap(aiMessage -> aiMessage.toolExecutionRequests().stream())
                .anyMatch(toolCall -> toolCall.id() == null);
    }

    @SuppressWarnings("unchecked")
    private static ChatModel withoutToolCallIds(MockChatModel model) {
        MockChatModel withoutIds = spy(model);
        doAnswer(invocation -> withoutToolCallIds((ChatResponse) invocation.callRealMethod()))
                .when(withoutIds)
                .doChat(any(ChatRequest.class));
        doAnswer(invocation -> ((CompletableFuture<ChatResponse>) invocation.callRealMethod())
                        .thenApply(AiServiceToolCompensationTest::withoutToolCallIds))
                .when(withoutIds)
                .doChatAsync(any(ChatRequest.class));
        return withoutIds;
    }

    private static ChatResponse withoutToolCallIds(ChatResponse response) {
        AiMessage aiMessage = response.aiMessage();
        if (!aiMessage.hasToolExecutionRequests()) {
            return response;
        }
        List<ToolExecutionRequest> toolCalls = aiMessage.toolExecutionRequests().stream()
                .map(toolCall -> toolCall.toBuilder().id(null).build())
                .toList();
        return response.toBuilder()
                .aiMessage(aiMessage.toBuilder().toolExecutionRequests(toolCalls).build())
                .build();
    }

    // starts the invocation in a non-blocking mode, and returns what cancels it
    private static Runnable startCancellable(
            Mode mode, List<AiMessage> responses, Consumer<AiServices<?>> configurer) {
        AiMessage[] aiMessages = responses.toArray(new AiMessage[0]);
        if (mode == Mode.COMPLETABLE_FUTURE) {
            AiServices<AsyncAssistant> aiServices =
                    AiServices.builder(AsyncAssistant.class).chatModel(chatModel(aiMessages));
            configurer.accept(aiServices);
            CompletableFuture<String> answer = aiServices.build().chat("transfer");
            return () -> answer.cancel(true);
        }
        assertThat(mode).isEqualTo(Mode.REACTIVE);
        AiServices<ReactiveAssistant> aiServices = AiServices.builder(ReactiveAssistant.class)
                .streamingChatModel(StreamingEventChatModelMock.thatStreams(aiMessages));
        configurer.accept(aiServices);
        StringCollector collector = new StringCollector();
        aiServices.build().chat("transfer").subscribe(collector);
        return () -> collector.subscription.cancel();
    }

    private static TokenStream tokenStream(
            StreamingChatModel model,
            Object tools,
            Executor completeResponseProcessingExecutor,
            Consumer<AiServiceContext> configurer) {
        return tokenStream(model, tools, completeResponseProcessingExecutor, null, configurer);
    }

    private static TokenStream tokenStream(
            StreamingChatModel model,
            Object tools,
            Executor completeResponseProcessingExecutor,
            ChatMemory chatMemory,
            Consumer<AiServiceContext> configurer) {
        return tokenStream(model, tools, completeResponseProcessingExecutor, chatMemory, null, configurer);
    }

    // built directly, to set what AiServices does not offer (a complete response processing executor, a listener
    // registrar that rethrows the errors of the listeners, the hooks of cross-agent compensation)
    private static TokenStream tokenStream(
            StreamingChatModel model,
            Object tools,
            Executor completeResponseProcessingExecutor,
            ChatMemory chatMemory,
            Executor toolExecutor,
            Consumer<AiServiceContext> configurer) {
        AiServiceContext context = AiServiceContext.create(TokenStreamAssistant.class);
        context.streamingChatModel = model;
        context.toolService.compensateOnToolErrors(true);
        context.toolService.tools(List.of(tools));
        if (chatMemory != null) {
            context.initChatMemories(memoryId -> chatMemory);
        }
        configurer.accept(context);

        UserMessage userMessage = UserMessage.from("transfer");
        List<ChatMessage> messages = List.of(userMessage);
        InvocationContext invocationContext = InvocationContext.builder()
                .interfaceName(TokenStreamAssistant.class.getName())
                .methodName("chat")
                .chatMemoryId("default")
                .userMessage(userMessage)
                .build();
        ToolServiceContext toolServiceContext =
                context.toolService.createContext(invocationContext, userMessage, messages);

        return new AiServiceTokenStream(AiServiceTokenStreamParameters.builder()
                .messages(messages)
                .toolServiceContext(toolServiceContext)
                .completeResponseProcessingExecutor(completeResponseProcessingExecutor)
                .toolExecutor(toolExecutor)
                .context(context)
                .invocationContext(invocationContext)
                .build());
    }

    private static void awaitSingleCompensation(List<ToolCompensatedEvent> events) {
        await().pollInterval(Duration.ofMillis(20))
                .during(Duration.ofMillis(200))
                .atMost(10, SECONDS)
                .untilAsserted(() -> assertThat(events).hasSize(1));
    }

    static class StringCollector implements Flow.Subscriber<String> {

        final CompletableFuture<String> answer = new CompletableFuture<>();
        private final StringBuilder text = new StringBuilder();
        volatile Flow.Subscription subscription;

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            subscription.request(Long.MAX_VALUE);
        }

        @Override
        public void onNext(String token) {
            text.append(token);
        }

        @Override
        public void onError(Throwable throwable) {
            answer.completeExceptionally(throwable);
        }

        @Override
        public void onComplete() {
            answer.complete(text.toString());
        }
    }
}
