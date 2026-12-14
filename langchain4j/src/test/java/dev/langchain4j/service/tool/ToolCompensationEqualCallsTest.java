package dev.langchain4j.service.tool;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.agent.tool.CompensateFor;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.memory.ChatMemory;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.model.chat.request.ChatRequestParameters;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.observability.api.event.ToolCompensatedEvent;
import dev.langchain4j.observability.api.listener.ToolCompensatedEventListener;
import dev.langchain4j.service.AiServiceContext;
import dev.langchain4j.service.UserMessage;
import dev.langchain4j.test.mock.MockChatModel;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Compensation of a round whose calls are equal, as a model that sends no tool call ids makes them: each call is
 * rolled back with its own result, and each is reported on its own. The first response of the model is built by hand,
 * because a {@link MockChatModel} gives every call an id.
 */
class ToolCompensationEqualCallsTest {

    interface Assistant {

        String chat(@UserMessage String message);
    }

    /** A compensable tool that returns a different result on every call, and one that always fails. */
    public static class Bank {

        final AtomicInteger transfers = new AtomicInteger();
        /** The result each compensating action received, in the order the actions ran. */
        final List<String> compensatedResults = new CopyOnWriteArrayList<>();

        @Tool
        String transfer(String name) {
            return "transferred " + transfers.incrementAndGet();
        }

        @CompensateFor("transfer")
        void untransfer(ToolExecution execution) {
            compensatedResults.add(execution.result());
        }

        @Tool
        String withdraw(String name) {
            throw new IllegalStateException("insufficient funds");
        }
    }

    /** A tool loop whose first model response is given, so its tool calls can have no id. */
    private static final class Loop {

        final Bank bank = new Bank();
        final MockChatModel model = MockChatModel.thatResponds("done");
        final AiServiceContext context = AiServiceContext.create(Assistant.class);
        final InvocationContext invocationContext = InvocationContext.builder().build();
        final List<ToolCompensatedEvent> compensatedEvents = new CopyOnWriteArrayList<>();
        final List<ToolExecution> compensableExecutions = new CopyOnWriteArrayList<>();
        final List<ChatMessage> messages =
                new ArrayList<>(List.of(dev.langchain4j.data.message.UserMessage.from("hello")));
        final ChatResponse firstResponse = ChatResponse.builder()
                .aiMessage(AiMessage.from(call("transfer"), call("transfer"), call("withdraw")))
                .build();

        Loop() {
            context.chatModel = model;
            context.eventListenerRegistrar.register((ToolCompensatedEventListener) compensatedEvents::add);
            context.toolService.tools(List.<Object>of(bank));
            context.toolService.compensateOnToolErrors(true);
            context.toolService.executionErrorHandler(
                    (error, errorContext) -> ToolErrorHandlerResult.text(error.getMessage()));
            context.toolService.onCompensableToolExecution(
                    (execution, ignored) -> compensableExecutions.add(execution));
        }

        ToolServiceContext toolServiceContext() {
            return context.toolService.createContext(invocationContext, null, messages);
        }

        private static ToolExecutionRequest call(String tool) {
            return ToolExecutionRequest.builder()
                    .name(tool)
                    .arguments("{\"arg0\": \"Mario\"}")
                    .build();
        }

        ToolServiceResult run() {
            return context.toolService.executeInferenceAndToolsLoop(
                    context,
                    null,
                    firstResponse,
                    ChatRequestParameters.builder().build(),
                    messages,
                    null,
                    invocationContext,
                    toolServiceContext(),
                    false);
        }

        /** The tool result messages the model got in its next request. */
        List<String> resultTextsOfNextRequest() {
            return model.requests().get(0).messages().stream()
                    .filter(ToolExecutionResultMessage.class::isInstance)
                    .map(message -> ((ToolExecutionResultMessage) message).text())
                    .toList();
        }
    }

    @Test
    void each_of_two_equal_compensable_calls_is_rolled_back_with_its_own_result() {
        var loop = new Loop();

        var result = loop.run();

        assertThat(result).isNotNull();
        assertThat(loop.bank.transfers).hasValue(2);
        assertThat(loop.bank.compensatedResults).containsExactlyInAnyOrder("transferred 1", "transferred 2");
        assertThat(loop.compensatedEvents)
                .hasSize(2)
                .extracting(event -> event.request().name())
                .containsOnly("transfer");
        assertThat(loop.resultTextsOfNextRequest())
                .hasSize(3)
                .filteredOn(text -> text.contains("rolled back"))
                .hasSize(2);
    }

    @Test
    void each_of_two_equal_compensable_calls_is_reported_to_the_compensation_observer() {
        var loop = new Loop();

        loop.run();

        assertThat(loop.compensableExecutions)
                .hasSize(2)
                .extracting(ToolExecution::result)
                .containsExactlyInAnyOrder("transferred 1", "transferred 2");
    }

    @Test
    void two_equal_compensable_calls_that_all_succeed_are_not_rolled_back() {
        var loop = new Loop();
        var response = ChatResponse.builder()
                .aiMessage(AiMessage.from(Loop.call("transfer"), Loop.call("transfer")))
                .build();

        var result = loop.context.toolService.executeInferenceAndToolsLoop(
                loop.context,
                null,
                response,
                ChatRequestParameters.builder().build(),
                loop.messages,
                null,
                loop.invocationContext,
                loop.toolServiceContext(),
                false);

        assertThat(result).isNotNull();
        assertThat(loop.bank.compensatedResults).isEmpty();
        assertThat(loop.compensatedEvents).isEmpty();
        assertThat(loop.resultTextsOfNextRequest()).containsExactlyInAnyOrder("transferred 1", "transferred 2");
    }

    /** A compensable tool whose first call fails, and that succeeds afterwards. */
    public static class BankWithFirstTransferFailing {

        final AtomicInteger attempts = new AtomicInteger();
        final List<String> compensatedResults = new CopyOnWriteArrayList<>();

        @Tool
        String transfer(String name) {
            if (attempts.incrementAndGet() == 1) {
                throw new IllegalStateException("first transfer failed");
            }
            return "transferred";
        }

        @CompensateFor("transfer")
        void untransfer(ToolExecution execution) {
            compensatedResults.add(execution.result());
        }
    }

    @ParameterizedTest(name = "async = {0}")
    @ValueSource(booleans = {false, true})
    void a_call_that_repeats_the_request_instance_of_a_failed_call_is_rolled_back_at_its_own_position(boolean async) {
        // the same request instance twice: the first call fails, the second one runs and is rolled back
        var transfer = Loop.call("transfer");
        var response =
                ChatResponse.builder().aiMessage(AiMessage.from(transfer, transfer)).build();
        var bank = new BankWithFirstTransferFailing();
        var model = MockChatModel.thatResponds("done");
        var context = AiServiceContext.create(Assistant.class);
        context.chatModel = model;
        context.toolService.tools(List.<Object>of(bank));
        context.toolService.compensateOnToolErrors(true);
        context.toolService.executionErrorHandler(
                (error, errorContext) -> ToolErrorHandlerResult.text(error.getMessage()));
        var invocationContext = InvocationContext.builder().build();
        List<ChatMessage> messages =
                new ArrayList<>(List.of(dev.langchain4j.data.message.UserMessage.from("hello")));
        var toolServiceContext = context.toolService.createContext(invocationContext, null, messages);

        if (async) {
            context.toolService
                    .executeInferenceAndToolsLoopAsync(
                            context,
                            null,
                            response,
                            ChatRequestParameters.builder().build(),
                            messages,
                            null,
                            invocationContext,
                            toolServiceContext,
                            new CompletableFuture<>())
                    .join();
        } else {
            context.toolService.executeInferenceAndToolsLoop(
                    context,
                    null,
                    response,
                    ChatRequestParameters.builder().build(),
                    messages,
                    null,
                    invocationContext,
                    toolServiceContext,
                    false);
        }

        assertThat(bank.attempts).hasValue(2);
        assertThat(bank.compensatedResults).containsExactly("transferred");
        assertThat(model.requests().get(0).messages().stream()
                        .filter(ToolExecutionResultMessage.class::isInstance)
                        .map(message -> ((ToolExecutionResultMessage) message).text()))
                // the calls may run concurrently, so either one can be the one that fails
                .containsExactlyInAnyOrder(
                        "first transfer failed",
                        "Tool 'transfer' was executed successfully but was rolled back because tool 'transfer' failed");
    }

    @ParameterizedTest(name = "async = {0}")
    @ValueSource(booleans = {false, true})
    void when_one_of_two_equal_calls_fails_the_invocation_each_call_keeps_its_own_result_in_the_chat_memory(
            boolean async) {
        var bank = new BankWithFirstTransferFailing();
        ChatMemory memory = MessageWindowChatMemory.withMaxMessages(20);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            var context = contextFailingTheInvocationOnToolErrors(bank, executor);

            assertInvocationFails(
                    async,
                    context,
                    AiMessage.from(Loop.call("transfer"), Loop.call("transfer")),
                    memory,
                    IllegalStateException.class,
                    "first transfer failed");

            assertThat(bank.attempts).hasValue(2);
            assertThat(bank.compensatedResults).containsExactly("transferred");
            // the calls run concurrently, so either one can be the one that fails
            assertThat(toolResultTexts(memory))
                    .containsExactlyInAnyOrder(
                            "Tool 'transfer' failed, so the request was stopped",
                            "Tool 'transfer' was executed successfully but was rolled back because tool 'transfer' failed");
        } finally {
            executor.shutdownNow();
        }
    }

    @ParameterizedTest(name = "async = {0}")
    @ValueSource(booleans = {false, true})
    void when_the_executor_rejects_the_second_of_two_equal_calls_the_first_one_is_rolled_back(boolean async) {
        var bank = new Bank();
        ChatMemory memory = MessageWindowChatMemory.withMaxMessages(20);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        AtomicInteger submissions = new AtomicInteger();
        Executor rejectingTheSecondCall = task -> {
            if (submissions.incrementAndGet() == 2) {
                throw new RejectedExecutionException("no thread left");
            }
            pool.execute(task);
        };
        try {
            var context = contextFailingTheInvocationOnToolErrors(bank, rejectingTheSecondCall);

            assertInvocationFails(
                    async,
                    context,
                    AiMessage.from(Loop.call("transfer"), Loop.call("transfer")),
                    memory,
                    RejectedExecutionException.class,
                    "no thread left");

            assertThat(bank.transfers).hasValue(1);
            assertThat(bank.compensatedResults).containsExactly("transferred 1");
            assertThat(toolResultTexts(memory))
                    .containsExactly(
                            "Tool 'transfer' was executed successfully but was rolled back because tool 'transfer' failed",
                            "Tool 'transfer' failed, so the request was stopped");
        } finally {
            pool.shutdownNow();
        }
    }

    private static AiServiceContext contextFailingTheInvocationOnToolErrors(Object tool, Executor executor) {
        var context = AiServiceContext.create(Assistant.class);
        context.chatModel = MockChatModel.thatResponds("unreachable");
        context.toolService.tools(List.of(tool));
        context.toolService.compensateOnToolErrors(true);
        context.toolService.executeToolsConcurrently(executor);
        context.toolService.executionErrorHandler((error, errorContext) -> {
            throw (error instanceof RuntimeException runtimeException)
                    ? runtimeException
                    : new RuntimeException(error);
        });
        return context;
    }

    private static void assertInvocationFails(
            boolean async,
            AiServiceContext context,
            AiMessage aiMessage,
            ChatMemory memory,
            Class<? extends Throwable> errorType,
            String errorMessage) {
        memory.add(dev.langchain4j.data.message.UserMessage.from("hello"));
        var invocationContext = InvocationContext.builder().build();
        List<ChatMessage> messages = new ArrayList<>(memory.messages());
        var toolServiceContext = context.toolService.createContext(invocationContext, null, messages);
        var response = ChatResponse.builder().aiMessage(aiMessage).build();
        if (async) {
            assertThat(context.toolService.executeInferenceAndToolsLoopAsync(
                            context,
                            "memory",
                            response,
                            ChatRequestParameters.builder().build(),
                            messages,
                            memory,
                            invocationContext,
                            toolServiceContext,
                            new CompletableFuture<>()))
                    .failsWithin(10, SECONDS)
                    .withThrowableThat()
                    .havingRootCause()
                    .isInstanceOf(errorType)
                    .withMessage(errorMessage);
        } else {
            assertThatThrownBy(() -> context.toolService.executeInferenceAndToolsLoop(
                            context,
                            "memory",
                            response,
                            ChatRequestParameters.builder().build(),
                            messages,
                            memory,
                            invocationContext,
                            toolServiceContext,
                            false))
                    .isInstanceOf(errorType)
                    .hasMessage(errorMessage);
        }
    }

    private static List<String> toolResultTexts(ChatMemory memory) {
        return memory.messages().stream()
                .filter(ToolExecutionResultMessage.class::isInstance)
                .map(message -> ((ToolExecutionResultMessage) message).text())
                .toList();
    }
}
