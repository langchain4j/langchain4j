package dev.langchain4j.service.tool.loop;

import static dev.langchain4j.service.tool.loop.ScriptedModel.ANSWER;
import static dev.langchain4j.service.tool.loop.ScriptedModel.USER;
import static dev.langchain4j.service.tool.loop.ScriptedModel.createMemoryWithUserMessage;
import static dev.langchain4j.service.tool.loop.ScriptedModel.responseWithToolCalls;
import static dev.langchain4j.service.tool.loop.ScriptedModel.scriptedTool;
import static dev.langchain4j.service.tool.loop.ScriptedModel.toolCall;
import static dev.langchain4j.service.tool.loop.ToolLoopExecutionProfile.async;
import static java.util.concurrent.CompletableFuture.completedFuture;
import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.guardrail.ToolInputGuardrail;
import dev.langchain4j.guardrail.ToolInputGuardrailRequest;
import dev.langchain4j.guardrail.ToolInputGuardrailResult;
import dev.langchain4j.internal.CurrentInvocation;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.service.guardrail.ToolGuardrailService;
import dev.langchain4j.service.tool.CompensatedToolExecution;
import dev.langchain4j.service.tool.ToolExecution;
import dev.langchain4j.service.tool.ToolExecutionErrorHandler;
import dev.langchain4j.service.tool.ToolService;
import dev.langchain4j.service.tool.search.ToolSearchRequest;
import dev.langchain4j.service.tool.search.ToolSearchResult;
import dev.langchain4j.service.tool.search.ToolSearchStrategy;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

@Timeout(value = 15, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class ToolLoopAsyncTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(5);

    @Test
    void async_tools_start_on_the_default_executor_before_the_model_responds() {
        var started = new CompletableFuture<Thread>();
        var response = new CompletableFuture<ChatResponse>();
        var result = announceWeatherWithoutConfiguredExecutor(async(), started, response);

        assertThat(started).succeedsWithin(TIMEOUT).isNotSameAs(Thread.currentThread());
        assertThat(result).isNotDone();
        response.complete(responseWithToolCalls(toolCall("1", "weather"), toolCall("2", "weather")));
        assertThat(result).succeedsWithin(TIMEOUT);
    }

    @ParameterizedTest
    @MethodSource("dev.langchain4j.service.tool.loop.ScriptedModel#synchronousToolProfiles")
    void synchronous_tools_without_an_executor_wait_for_the_response_and_run_on_its_thread(
            ToolLoopExecutionProfile profile) {
        var started = new CompletableFuture<Thread>();
        var response = new CompletableFuture<ChatResponse>();
        var result = announceWeatherWithoutConfiguredExecutor(profile, started, response);

        assertThat(started).isNotDone();
        response.complete(responseWithToolCalls(toolCall("1", "weather"), toolCall("2", "weather")));
        assertThat(result).succeedsWithin(TIMEOUT);
        assertThat(started.join()).isSameAs(Thread.currentThread());
    }

    private CompletableFuture<ToolLoopResult> announceWeatherWithoutConfiguredExecutor(
            ToolLoopExecutionProfile profile,
            CompletableFuture<Thread> started,
            CompletableFuture<ChatResponse> response) {
        var model = new ScriptedModel(ANSWER);
        var streaming = new CompletableFuture<ToolLoopModelRequest>();
        var request = model.requestBuilder(ToolLoopConfig.builder().build(), profile)
                .modelInvoker(input -> streaming.complete(input) ? response : model.invoke(input))
                .staticToolResolver(() -> List.of(scriptedTool("weather", (call, id) -> {
                    started.complete(Thread.currentThread());
                    return "rain";
                })))
                .build();
        var result = ToolLoopRunner.instance().run(request);
        streaming.join().announce(0, toolCall("1", "weather"));
        streaming.join().announce(1, toolCall("2", "weather"));
        return result;
    }

    @ParameterizedTest
    @MethodSource("dev.langchain4j.service.tool.loop.ScriptedModel#asynchronousToolProfiles")
    void async_tools_without_a_configured_executor_check_announcements(ToolLoopExecutionProfile profile) {
        assertThat(recordAnnouncementChecksWithoutConfiguredExecutor(profile)).containsExactly(0);
    }

    @ParameterizedTest
    @MethodSource("dev.langchain4j.service.tool.loop.ScriptedModel#synchronousToolProfiles")
    void synchronous_tools_without_a_configured_executor_skip_announcement_checks(ToolLoopExecutionProfile profile) {
        assertThat(recordAnnouncementChecksWithoutConfiguredExecutor(profile)).isEmpty();
    }

    private List<Integer> recordAnnouncementChecksWithoutConfiguredExecutor(ToolLoopExecutionProfile profile) {
        var checks = new ArrayList<Integer>();
        var settings = ToolLoopConfig.builder()
                .gatekeepers(List.of(new ToolRoundGatekeeper() {
                    @Override
                    public AnnouncedToolCallVerdict decideOnAnnouncedCall(AnnouncedToolCall call) {
                        checks.add(call.position());
                        return AnnouncedToolCallVerdict.waitForResponse();
                    }
                }))
                .build();
        var model = new ScriptedModel(ANSWER);
        var response = new CompletableFuture<ChatResponse>();
        var streaming = new CompletableFuture<ToolLoopModelRequest>();
        var request = model.requestBuilder(settings, profile)
                .modelInvoker(input -> streaming.complete(input) ? response : model.invoke(input))
                .build();
        var result = ToolLoopRunner.instance().run(request);
        var call = toolCall("1", "weather");
        streaming.join().announce(0, call);
        var checksBeforeResponse = List.copyOf(checks);
        response.complete(responseWithToolCalls(call));
        assertThat(result).succeedsWithin(TIMEOUT);
        return checksBeforeResponse;
    }

    private enum SearchTiming {
        EAGER,
        COMPLETE_RESPONSE
    }

    @ParameterizedTest
    @EnumSource
    void async_search_without_a_configured_executor_runs_off_the_delivery_thread(SearchTiming timing) {
        var searchThread = runAsyncSearch(ToolLoopConfig.builder(), timing);
        assertThat(searchThread).isNotSameAs(Thread.currentThread());
    }

    @ParameterizedTest
    @EnumSource
    void async_search_runs_on_the_configured_tool_executor(SearchTiming timing) {
        var workers = new CopyOnWriteArrayList<Thread>();
        var config = ToolLoopConfig.builder().toolExecutor(task -> {
            var thread = new Thread(task);
            workers.add(thread);
            thread.start();
        });

        var searchThread = runAsyncSearch(config, timing);

        assertThat(workers).contains(searchThread);
        assertThat(searchThread).isNotSameAs(Thread.currentThread());
    }

    private Thread runAsyncSearch(ToolLoopConfig.Builder config, SearchTiming timing) {
        var delivery = new CompletableFuture<ChatResponse>();
        var model = new ScriptedModel(ANSWER);
        var searchedOn = new CompletableFuture<Thread>();
        var streaming = new CompletableFuture<ToolLoopModelRequest>();
        var strategy = new ToolSearchStrategy() {
            @Override
            public List<ToolSpecification> getToolSearchTools(InvocationContext context) {
                return List.of(ToolSpecification.builder().name("search").build());
            }

            @Override
            public ToolSearchResult search(ToolSearchRequest request) {
                assertThat(CurrentInvocation.invocationId()).isEqualTo(model.invocation.invocationId());
                searchedOn.complete(Thread.currentThread());
                return new ToolSearchResult(List.of("weather"), "found");
            }
        };
        var request = model.requestBuilder(config.toolSearchStrategy(strategy).build(), async())
                .modelInvoker(input -> streaming.complete(input) ? delivery : model.invoke(input))
                .build();

        var result = ToolLoopRunner.instance().run(request);
        assertThat(result).isNotDone();
        var search = toolCall("1", "search");
        // Both timings share the executor and result contract. Only an eager search can start before delivery.
        if (timing == SearchTiming.EAGER) {
            streaming.join().announce(0, search);
            streaming.join().announce(1, toolCall("2", "search"));
            assertThat(searchedOn).succeedsWithin(TIMEOUT);
            assertThat(result).isNotDone();
            delivery.complete(responseWithToolCalls(search, toolCall("2", "search")));
        } else {
            delivery.complete(responseWithToolCalls(search));
        }

        assertThat(result)
                .succeedsWithin(TIMEOUT)
                .satisfies(ending -> assertThat(ending.toolExecutions())
                        .hasSize((timing == SearchTiming.EAGER) ? 2 : 1)
                        .extracting(ToolExecution::result)
                        .containsOnly("found"));
        assertThat(model.requests)
                .singleElement()
                .satisfies(sent -> assertThat(sent.toolSpecifications())
                        .extracting(ToolSpecification::name)
                        .containsExactly("search", "weather"));
        assertThat(searchedOn).isDone();
        return searchedOn.join();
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
        var credit = scriptedTool("credit", (call, id) -> "credited").toBuilder()
                .compensatingAction(execution -> rollback)
                .build();
        var failing = scriptedTool("fail", (call, id) -> {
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
        var model = new ScriptedModel(
                responseWithToolCalls(toolCall("1", "credit"), toolCall("2", "credit"), toolCall("3", "fail")));
        var request = model.requestBuilder(config, async())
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
        // Both handlers must await the same writes and notifications. Rethrowing only changes error precedence.
        var primary = rethrow ? toolFailure : first;
        assertThat(primary.getSuppressed()).isEmpty();

        memory.save.complete(null);

        assertThat(result).failsWithin(TIMEOUT).withThrowableThat().withCause(primary);
        assertThat(primary.getSuppressed())
                .containsExactlyElementsOf(rethrow ? List.of(first, second) : List.of(second));
        assertThat(memory.history())
                .filteredOn(ToolExecutionResultMessage.class::isInstance)
                .map(ToolExecutionResultMessage.class::cast)
                .extracting(ToolExecutionResultMessage::id)
                .containsExactly("1", "2", "3");
        assertThat(model.requests).hasSize(1);
    }

    @Test
    void cancellation_after_input_validation_skips_the_queued_tool_and_stores_a_canceled_result() {
        var tasks = new ArrayDeque<Runnable>();
        var validation = new CompletableFuture<ToolInputGuardrailResult>();
        var input = new ToolInputGuardrail() {
            @Override
            public ToolInputGuardrailResult validate(ToolInputGuardrailRequest request) {
                throw new AssertionError("Unexpected synchronous validation");
            }

            @Override
            public CompletableFuture<ToolInputGuardrailResult> validateAsync(ToolInputGuardrailRequest request) {
                return validation;
            }
        };
        var executions = new ArrayList<String>();
        var credit = scriptedTool("credit", (call, id) -> {
                    executions.add(call.id());
                    return "credited";
                })
                .toBuilder()
                .toolInputGuardrails(input)
                .build();
        var config = ToolLoopConfig.builder()
                .toolExecutor(tasks::add)
                .toolGuardrailService(
                        ToolGuardrailService.builder(ToolLoopAsyncTest.class).build())
                .build();
        var memory = createMemoryWithUserMessage();
        var call = toolCall("1", "credit");
        var response = responseWithToolCalls(call);
        var model = new ScriptedModel(response);
        var request = model.requestBuilder(config, async())
                .staticToolResolver(() -> List.of(credit))
                .chatMemory(memory)
                .build();
        var result = ToolLoopRunner.instance().run(request);
        tasks.remove().run();
        assertThat(tasks).isEmpty();
        validation.complete(input.success());
        assertThat(tasks).hasSize(1);

        request.cancellation().cancel(false);
        while (!tasks.isEmpty()) {
            tasks.remove().run();
        }

        assertThat(result).isCancelled();
        assertThat(executions).isEmpty();
        assertThat(memory.messages())
                .containsExactly(USER, response.aiMessage(), ToolService.cancelledResultMessage(call));
    }

    @Test
    void cancellation_during_a_result_write_waits_for_storage_and_rewrites_the_result_once() {
        var memory = new PendingResultsMemory();
        var model = new ScriptedModel(responseWithToolCalls(toolCall("1", "credit")));
        var report = new CompletableFuture<CompensatedToolExecution>();
        var actions = new ArrayList<String>();
        var credit = scriptedTool("credit", (call, id) -> "credited").toBuilder()
                .compensatingAction(execution -> {
                    actions.add(execution.result());
                    return completedFuture(null);
                })
                .build();
        var config = ToolLoopConfig.builder()
                .compensateOnToolErrors(true)
                .toolExecutor(Runnable::run)
                .build();
        var request = model.requestBuilder(config, async())
                .staticToolResolver(() -> List.of(credit))
                .chatMemory(memory)
                .observer(new ToolLoopObserver() {
                    @Override
                    public void onToolCompensated(CompensatedToolExecution execution) {
                        report.complete(execution);
                    }
                })
                .build();

        var result = ToolLoopRunner.instance().run(request);
        assertThat(memory.savingResults).succeedsWithin(TIMEOUT);
        request.cancellation().cancel(false);
        assertThat(result).isCancelled();
        assertThat(actions).isEmpty();

        memory.save.complete(null);
        assertThat(report).succeedsWithin(TIMEOUT);
        assertThat(actions).containsExactly("credited");
        assertThat(memory.history())
                .last()
                .isInstanceOfSatisfying(
                        ToolExecutionResultMessage.class,
                        message -> assertThat(message.text()).contains("rolled back"));
        assertThat(model.requests).hasSize(1);
    }
}
