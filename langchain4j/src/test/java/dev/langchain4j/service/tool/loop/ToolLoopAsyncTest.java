package dev.langchain4j.service.tool.loop;

import static dev.langchain4j.service.tool.loop.ScriptedModel.ANSWER;
import static dev.langchain4j.service.tool.loop.ScriptedModel.USER;
import static dev.langchain4j.service.tool.loop.ScriptedModel.call;
import static dev.langchain4j.service.tool.loop.ScriptedModel.calls;
import static dev.langchain4j.service.tool.loop.ScriptedModel.tool;
import static dev.langchain4j.service.tool.loop.ToolLoopExecutionProfile.async;
import static java.util.concurrent.CompletableFuture.completedFuture;
import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.internal.CurrentInvocation;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.memory.ChatMemory;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.service.tool.CompensatedToolExecution;
import dev.langchain4j.service.tool.ToolExecution;
import dev.langchain4j.service.tool.ToolExecutionErrorHandler;
import dev.langchain4j.service.tool.search.ToolSearchRequest;
import dev.langchain4j.service.tool.search.ToolSearchResult;
import dev.langchain4j.service.tool.search.ToolSearchStrategy;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ToolLoopAsyncTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(5);

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void async_search_runs_on_the_tool_executor_off_the_response_delivery_thread(boolean hasConfiguredExecutor) {
        var delivery = new CompletableFuture<ChatResponse>();
        var model = new ScriptedModel(ANSWER);
        var worker = new AtomicReference<Thread>();
        var searchedOn = new AtomicReference<Thread>();
        var strategy = new ToolSearchStrategy() {
            @Override
            public List<ToolSpecification> getToolSearchTools(InvocationContext context) {
                return List.of(ToolSpecification.builder().name("search").build());
            }

            @Override
            public ToolSearchResult search(ToolSearchRequest request) {
                assertThat(CurrentInvocation.invocationId()).isEqualTo(model.invocation.invocationId());
                searchedOn.set(Thread.currentThread());
                return new ToolSearchResult(List.of("weather"), "found");
            }
        };
        var config = ToolLoopConfig.builder().toolSearchStrategy(strategy);
        if (hasConfiguredExecutor) {
            config.toolExecutor(task -> {
                var thread = new Thread(task);
                worker.set(thread);
                thread.start();
            });
        }
        var request = model.request(config.build(), async())
                .modelInvoker(input -> delivery.isDone() ? model.invoke(input) : delivery)
                .build();

        var result = ToolLoopRunner.instance().run(request);
        assertThat(result).isNotDone();
        delivery.complete(calls(call("1", "search")));

        assertThat(result)
                .succeedsWithin(TIMEOUT)
                .satisfies(ending ->
                        assertThat(ending.toolExecutions()).singleElement().returns("found", ToolExecution::result));
        assertThat(searchedOn.get()).isNotNull().isNotSameAs(Thread.currentThread());
        if (hasConfiguredExecutor) {
            assertThat(searchedOn.get()).isSameAs(worker.get());
        }
        assertThat(model.requests)
                .singleElement()
                .satisfies(sent -> assertThat(sent.toolSpecifications())
                        .extracting(ToolSpecification::name)
                        .containsExactly("search", "weather"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void async_rollback_reports_on_another_thread_and_waits_for_storage_before_suppressing_failures(boolean rethrow) {
        var tasks = new ArrayList<Runnable>();
        var rollback = new CompletableFuture<Void>().orTimeout(5, TimeUnit.SECONDS);
        var memory = new PendingResultsMemory();
        var toolFailure = new IllegalStateException("tool failure");
        var first = new IllegalArgumentException("first report");
        var second = new IllegalStateException("second report");
        var reports = new ArrayList<String>();
        var lastReport = new CompletableFuture<Void>();
        var reportThreads = new ArrayList<Thread>();
        var credit = tool("credit", (call, id) -> "credited").toBuilder()
                .compensatingAction(execution -> rollback)
                .build();
        var failing = tool("fail", (call, id) -> {
            throw toolFailure;
        });
        var config = ToolLoopConfig.builder()
                .toolExecutor(tasks::add)
                .compensateOnToolErrors(true)
                .executionErrorHandler(
                        rethrow
                                ? ToolExecutionErrorHandler.failInvocation()
                                : ToolExecutionErrorHandler.sendExceptionMessageToLlm())
                .build();
        var model = new ScriptedModel(calls(call("1", "credit"), call("2", "credit"), call("3", "fail")));
        var request = model.request(config, async())
                .staticToolResolver(() -> List.of(credit, failing))
                .chatMemory(memory)
                .observer(new ToolLoopObserver() {
                    @Override
                    public void onToolCompensated(CompensatedToolExecution execution) {
                        reports.add(execution.toolExecution().request().id());
                        reportThreads.add(Thread.currentThread());
                        if (reports.size() == 2) {
                            lastReport.complete(null);
                        }
                        throw (reports.size() == 1) ? first : second;
                    }
                })
                .build();

        var result = ToolLoopRunner.instance().run(request);
        assertThat(tasks).hasSize(3);
        var dispatch = CompletableFuture.runAsync(() -> {
            for (var task : tasks) {
                task.run();
            }
        });
        assertThat(dispatch).succeedsWithin(TIMEOUT);
        assertThat(result).isNotDone();
        assertThat(reports).isEmpty();
        new Thread(() -> rollback.complete(null)).start();
        assertThat(lastReport).succeedsWithin(TIMEOUT);
        assertThat(memory.savingResults).succeedsWithin(TIMEOUT);
        assertThat(reports).containsExactly("1", "2");
        assertThat(reportThreads).hasSize(2).doesNotContain(Thread.currentThread());
        assertThat(result).isNotDone();
        var primary = rethrow ? toolFailure : first;
        assertThat(primary.getSuppressed()).isEmpty();

        memory.save.complete(null);

        assertThat(result).failsWithin(TIMEOUT).withThrowableThat().withCause(primary);
        assertThat(primary.getSuppressed())
                .containsExactlyElementsOf(rethrow ? List.of(first, second) : List.of(second));
        assertThat(memory.history)
                .filteredOn(ToolExecutionResultMessage.class::isInstance)
                .map(ToolExecutionResultMessage.class::cast)
                .extracting(ToolExecutionResultMessage::id)
                .containsExactly("1", "2", "3");
        assertThat(model.requests).hasSize(1);
    }

    private static final class PendingResultsMemory implements ChatMemory {
        private final List<ChatMessage> history = new ArrayList<>(List.of(USER));
        private final CompletableFuture<Void> savingResults = new CompletableFuture<>();
        private final CompletableFuture<Void> save = new CompletableFuture<Void>().orTimeout(5, TimeUnit.SECONDS);

        @Override
        public Object id() {
            return "conversation";
        }

        @Override
        public void add(ChatMessage message) {
            throw new AssertionError("Unexpected add");
        }

        @Override
        public List<ChatMessage> messages() {
            throw new AssertionError("Unexpected messages");
        }

        @Override
        public void clear() {
            throw new AssertionError("Unexpected clear");
        }

        @Override
        public CompletableFuture<Void> addAsync(List<ChatMessage> messages) {
            CompletableFuture<Void> ready = completedFuture(null);
            if (messages.get(0) instanceof ToolExecutionResultMessage) {
                savingResults.complete(null);
                ready = save;
            }
            return ready.thenRun(() -> history.addAll(messages));
        }
    }
}
