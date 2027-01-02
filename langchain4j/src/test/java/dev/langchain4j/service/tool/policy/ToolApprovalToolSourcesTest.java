package dev.langchain4j.service.tool.policy;

import static dev.langchain4j.service.tool.policy.ToolApprovalHarness.lastToolResultTexts;
import static dev.langchain4j.service.tool.policy.ToolApprovalHarness.model;
import static dev.langchain4j.service.tool.policy.ToolApprovalHarness.policy;
import static dev.langchain4j.service.tool.policy.ToolApprovalHarness.service;
import static dev.langchain4j.test.mock.MockChatModel.toolCall;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.assertj.core.api.InstanceOfAssertFactories.type;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.ReturnBehavior;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolHint;
import dev.langchain4j.agent.tool.ToolSource;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.observability.api.event.ToolCallDecidedEvent;
import dev.langchain4j.observability.api.listener.AiServiceResponseReceivedListener;
import dev.langchain4j.observability.api.listener.ToolCallDecidedListener;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.IllegalConfigurationException;
import dev.langchain4j.service.tool.AiServiceTool;
import dev.langchain4j.service.tool.ToolExecutionResult;
import dev.langchain4j.service.tool.ToolExecutor;
import dev.langchain4j.service.tool.ToolProvider;
import dev.langchain4j.service.tool.ToolProviderRequest;
import dev.langchain4j.service.tool.ToolProviderResult;
import dev.langchain4j.service.tool.policy.ToolApprovalHarness.End;
import dev.langchain4j.service.tool.policy.ToolApprovalHarness.Mode;
import dev.langchain4j.service.tool.policy.ToolApprovalHarness.Model;
import dev.langchain4j.service.tool.policy.ToolApprovalHarness.RecordingPolicy;
import dev.langchain4j.service.tool.policy.ToolApprovalHarness.Service;
import dev.langchain4j.service.tool.search.ToolSearchRequest;
import dev.langchain4j.service.tool.search.ToolSearchResult;
import dev.langchain4j.service.tool.search.simple.SimpleToolSearchStrategy;
import dev.langchain4j.test.mock.MockChatModel;
import dev.langchain4j.service.tool.policy.ToolApprovalStateException.Kind;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * Tool approval for tools from every source: a {@link ToolProvider} (static and dynamic) whose
 * {@link AiServiceTool#requiresApproval()} is set, {@code tools(Map<ToolSpecification, ToolExecutor>)}, a tool search
 * strategy, tool names the LLM made up, and tools that return immediately. Every scenario runs in the 4 modes of an AI
 * Service, unless it cannot differ by mode.
 */
class ToolApprovalToolSourcesTest {

    final List<String> calls = new CopyOnWriteArrayList<>();

    /**
     * A tool executor that records its calls and works in every mode.
     */
    ToolExecutor executor(String result) {
        return new ToolExecutor() {

            @Override
            public String execute(ToolExecutionRequest request, Object memoryId) {
                calls.add(request.name());
                return result;
            }

            @Override
            public CompletableFuture<ToolExecutionResult> executeAsync(
                    ToolExecutionRequest request, InvocationContext context) {
                try {
                    return CompletableFuture.completedFuture(executeWithContext(request, context));
                } catch (Throwable e) {
                    return CompletableFuture.failedFuture(e);
                }
            }
        };
    }

    static ToolSpecification spec(String name) {
        return ToolSpecification.builder().name(name).description("Does " + name).build();
    }

    AiServiceTool tool(String name, boolean requiresApproval) {
        return AiServiceTool.builder()
                .toolSpecification(spec(name))
                .toolExecutor(executor(name + " done"))
                .requiresApproval(requiresApproval)
                .build();
    }

    static RecordingPolicy allowAll() {
        return policy(call -> ToolCallPolicyDecision.allow());
    }

    // ---------- B2: tools of a tool provider that require approval ----------

    ToolProvider staticProvider() {
        return request -> ToolProviderResult.builder()
                .add(tool("rates", false))
                .add(tool("wire", true))
                .build();
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void a_tool_of_a_static_provider_that_requires_approval_suspends_and_runs_once_approved(Mode mode) {
        Model model = model(
                mode, AiMessage.from(toolCall("rates", Map.of()), toolCall("wire", Map.of())), AiMessage.from("Done."));
        RecordingPolicy policy = allowAll();
        Service service = service(mode, model, services -> services.toolProvider(staticProvider())
                .toolCallPolicy(policy));

        ToolApprovalRequest suspended = service.chat("Check the rates and wire the money").suspension();

        assertThat(suspended.toolCalls())
                .extracting(ToolCallWithStatus::status)
                .containsExactly(ToolCallWithStatus.Status.ALLOWED, ToolCallWithStatus.Status.APPROVAL_REQUIRED);
        assertThat(policy.requests.get(0).toolByName("wire").requiresApproval()).isTrue();
        assertThat(calls).isEmpty();

        assertThat(service.resume(suspended.approveAll()).answer()).isEqualTo("Done.");
        assertThat(calls).containsExactlyInAnyOrder("rates", "wire");
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void an_approver_approval_runs_a_provider_tool_that_requires_approval_without_a_suspension(Mode mode) {
        Model model = model(mode, AiMessage.from(toolCall("wire", Map.of())), AiMessage.from("Wired."));
        Service service = service(mode, model, services -> services.toolProvider(staticProvider())
                .toolCallApprover(ToolCallApprover.forEachToolCall((call, request) -> ToolCallApproverDecision.approve())));

        assertThat(service.chat("Wire the money").answer()).isEqualTo("Wired.");
        assertThat(calls).containsExactly("wire");
    }

    /**
     * Gives {@code unlock} always, and {@code wire}, which requires approval, once {@code unlock} ran.
     */
    ToolProvider unlockingProvider() {
        return new ToolProvider() {

            @Override
            public ToolProviderResult provideTools(ToolProviderRequest request) {
                ToolProviderResult.Builder result = ToolProviderResult.builder().add(tool("unlock", false));
                boolean unlocked = request.messages().stream()
                        .anyMatch(message -> message instanceof ToolExecutionResultMessage toolResult
                                && toolResult.toolName().equals("unlock"));
                if (unlocked) {
                    result.add(tool("wire", true));
                }
                return result.build();
            }

            @Override
            public boolean isDynamic() {
                return true;
            }
        };
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void a_tool_a_dynamic_provider_adds_during_the_invocation_that_requires_approval_suspends_and_runs_once_approved(
            Mode mode) {
        Model model = model(
                mode,
                AiMessage.from(toolCall("unlock", Map.of())),
                AiMessage.from(toolCall("wire", Map.of())),
                AiMessage.from("Done."));
        RecordingPolicy policy = allowAll();
        Service service = service(mode, model, services -> services.toolProvider(unlockingProvider())
                .toolCallPolicy(policy));

        ToolApprovalRequest suspended = service.chat("Unlock, then wire the money").suspension();

        assertThat(suspended.pendingToolCalls())
                .extracting(call -> call.toolExecutionRequest().name())
                .containsExactly("wire");
        assertThat(calls).containsExactly("unlock");

        assertThat(service.resume(suspended.approveAll()).answer()).isEqualTo("Done.");
        assertThat(calls).containsExactly("unlock", "wire");
    }

    // ---------- B3: a provider tool that requires approval, without a policy ----------

    @ParameterizedTest
    @EnumSource(Mode.class)
    void a_static_provider_tool_that_requires_approval_without_a_policy_fails_before_the_llm_is_called(Mode mode) {
        Model model = model(mode, AiMessage.from("unused"));
        Service service = service(mode, model, services -> services.toolProvider(staticProvider()));

        End end = service.chat("Wire the money");

        assertThat(end.failure())
                .isExactlyInstanceOf(IllegalConfigurationException.class)
                .hasMessageContaining("'wire' requires approval")
                .hasMessageContaining("ToolCallPolicy.requireApprovalFor(\"wire\")");
        if (mode == Mode.ASYNC || mode == Mode.REACTIVE) {
            assertThat(end.failedOnCall()).isFalse();
        }
        assertThat(model.requests()).isEmpty();
        assertThat(calls).isEmpty();
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void a_dynamic_provider_tool_that_requires_approval_without_a_policy_fails_before_the_llm_is_called(Mode mode) {
        Model model = model(mode, AiMessage.from("unused"));
        ToolProvider dynamic = new ToolProvider() {

            @Override
            public ToolProviderResult provideTools(ToolProviderRequest request) {
                return ToolProviderResult.builder().add(tool("wire", true)).build();
            }

            @Override
            public boolean isDynamic() {
                return true;
            }
        };
        Service service = service(mode, model, services -> services.toolProvider(dynamic));

        End end = service.chat("Wire the money");

        assertThat(end.failure())
                .isExactlyInstanceOf(IllegalConfigurationException.class)
                .hasMessageContaining("'wire' requires approval");
        assertThat(model.requests()).isEmpty();
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void two_providers_with_the_same_tool_name_fail_before_the_llm_is_called(Mode mode) {
        Model model = model(mode, AiMessage.from("unused"));
        ToolProvider first = request -> ToolProviderResult.builder().add(tool("wire", false)).build();
        ToolProvider second = request -> ToolProviderResult.builder().add(tool("wire", false)).build();
        Service service = service(mode, model, services -> services.toolProviders(first, second));

        End end = service.chat("Wire the money");

        // a non-blocking method reports it through its future or handler; the harness fails on a direct throw
        assertThat(end.failure())
                .isExactlyInstanceOf(IllegalConfigurationException.class)
                .hasMessageContaining("Duplicated definition for tool: wire");
        assertThat(end.failedOnCall()).isEqualTo(mode == Mode.BLOCKING);
        assertThat(model.requests()).isEmpty();
        assertThat(calls).isEmpty();
    }

    interface PlainAssistant {

        String chat(String message);
    }

    /**
     * An AI Service that was not built for tool approval, whose dynamic tool provider adds a tool that requires
     * approval only after the first round: the check of {@code createContext} cannot see it.
     */
    @Test
    void a_tool_that_requires_approval_added_later_by_a_dynamic_provider_without_a_policy_never_runs() {
        MockChatModel model = MockChatModel.thatResponds(
                AiMessage.from(toolCall("unlock", Map.of())),
                AiMessage.from(toolCall("wire", Map.of())),
                AiMessage.from("Done."));
        MessageWindowChatMemory memory = MessageWindowChatMemory.withMaxMessages(20);
        PlainAssistant assistant = AiServices.builder(PlainAssistant.class)
                .chatModel(model)
                .chatMemory(memory)
                .toolProvider(unlockingProvider())
                .build();

        assertThatThrownBy(() -> assistant.chat("Unlock, then wire the money"))
                .isExactlyInstanceOf(IllegalConfigurationException.class)
                .hasMessageContaining("requires approval");

        assertThat(calls).containsExactly("unlock");
        // nothing can resume this conversation: it must not be left waiting for approval
        assertThat(ToolApprovalMarker.suspendedRound(memory.messages())).isEmpty();
    }

    // ---------- B6: tools(Map<ToolSpecification, ToolExecutor>) ----------

    @ParameterizedTest
    @EnumSource(Mode.class)
    void tools_given_as_specifications_and_executors_are_decided_like_any_other_tool(Mode mode) {
        Model model = model(
                mode,
                AiMessage.from(toolCall("rates", Map.of()), toolCall("wire", Map.of()), toolCall("purge", Map.of())),
                AiMessage.from("Done."));
        Map<ToolSpecification, ToolExecutor> tools = new LinkedHashMap<>();
        tools.put(spec("rates"), executor("rates done"));
        tools.put(spec("wire"), executor("wire done"));
        tools.put(spec("purge"), executor("purge done"));
        RecordingPolicy policy = policy(call -> switch (call.name()) {
            case "wire" -> ToolCallPolicyDecision.requireApproval("A payment.");
            case "purge" -> ToolCallPolicyDecision.deny("Purging is not allowed.");
            default -> ToolCallPolicyDecision.allow();
        });
        Service service = service(mode, model, services -> services.tools(tools).toolCallPolicy(policy));

        ToolApprovalRequest suspended = service.chat("Rates, wire and purge").suspension();

        assertThat(suspended.toolCalls())
                .extracting(ToolCallWithStatus::status)
                .containsExactly(
                        ToolCallWithStatus.Status.ALLOWED,
                        ToolCallWithStatus.Status.APPROVAL_REQUIRED,
                        ToolCallWithStatus.Status.DENIED);
        assertThat(suspended.pendingToolCalls().get(0).approvalRequiredReason()).isEqualTo("A payment.");
        ToolCallPolicyRequest asked = policy.requests.get(0);
        assertThat(asked.toolByName("wire").toolSpecification()).isEqualTo(spec("wire"));
        assertThat(asked.toolByName("wire").requiresApproval()).isFalse();

        assertThat(service.resume(suspended.approveAll()).answer()).isEqualTo("Done.");
        assertThat(calls).containsExactlyInAnyOrder("rates", "wire");
        assertThat(lastToolResultTexts(model.request(1)))
                .containsExactly("rates done", "wire done", "Purging is not allowed.");
    }

    // ---------- B5: tool search ----------

    static class Bank {

        final List<String> calls;

        Bank(List<String> calls) {
            this.calls = calls;
        }

        @Tool("Tells the balance of the account")
        String balance() {
            calls.add("balance");
            return "100 EUR";
        }

        @Tool(description = "Transfers money", requiresApproval = true)
        String transfer(@P(name = "to") String to, @P(name = "amount") int amount) {
            calls.add("transfer " + to + " " + amount);
            return "transferred";
        }
    }

    static ToolExecutionRequest search(String term) {
        return toolCall("tool_search_tool", Map.of("terms", List.of(term)));
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void tool_search_calls_are_never_asked_about_and_the_tools_they_find_are_decided(Mode mode) {
        Model model = model(
                mode,
                AiMessage.from(search("transfer")),
                AiMessage.from(search("balance"), toolCall("transfer", Map.of("to", "Bob", "amount", 5))),
                AiMessage.from(toolCall("balance", Map.of())),
                AiMessage.from("Done."));
        RecordingPolicy policy = allowAll();
        var firstDelivery = new AtomicReference<Thread>();
        var firstSearch = new AtomicReference<Thread>();
        var strategy = new SimpleToolSearchStrategy() {
            @Override
            public ToolSearchResult search(ToolSearchRequest request) {
                firstSearch.compareAndSet(null, Thread.currentThread());
                return super.search(request);
            }
        };
        Service service = service(mode, model, services -> services.tools(new Bank(calls))
                .toolSearchStrategy(strategy)
                .registerListeners((AiServiceResponseReceivedListener) event ->
                        firstDelivery.compareAndSet(null, Thread.currentThread()))
                .toolCallPolicy(policy));

        ToolApprovalRequest suspended = service.chat("Pay Bob 5 EUR, then tell me my balance").suspension();

        if ((mode == Mode.ASYNC) || (mode == Mode.REACTIVE)) {
            assertThat(firstDelivery.get()).isNotNull();
            assertThat(firstSearch.get())
                    .isNotNull()
                    .isNotSameAs(firstDelivery.get());
        }

        assertThat(policy.askedCalls()).extracting(ToolExecutionRequest::name).containsExactly("transfer");
        assertThat(policy.requests.get(0).toolByName("transfer")).isNotNull();
        // the search call of the suspended round was not asked about: it runs when the round resumes
        assertThat(suspended.toolCalls())
                .extracting(ToolCallWithStatus::status)
                .containsExactly(ToolCallWithStatus.Status.ALLOWED, ToolCallWithStatus.Status.APPROVAL_REQUIRED);
        assertThat(calls).isEmpty();

        assertThat(service.resume(suspended.approveAll()).answer()).isEqualTo("Done.");

        assertThat(policy.askedCalls()).extracting(ToolExecutionRequest::name).containsExactly("transfer", "balance");
        assertThat(calls).containsExactly("transfer Bob 5", "balance");
    }

    // ---------- B7: tool names the LLM made up ----------

    final AtomicInteger hallucinations = new AtomicInteger();

    Service serviceWithHallucinationStrategy(Mode mode, Model model, ToolCallPolicy policy) {
        return service(mode, model, services -> services.tools(new Bank(calls))
                .toolCallPolicy(policy)
                .hallucinatedToolNameStrategy(request -> {
                    hallucinations.incrementAndGet();
                    return ToolExecutionResultMessage.from(request, "There is no tool " + request.name());
                }));
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void a_made_up_tool_name_the_policy_allows_goes_to_the_hallucination_strategy_when_the_round_runs(Mode mode) {
        Model model = model(
                mode,
                AiMessage.from(toolCall("transfer", Map.of("to", "Bob", "amount", 5)), toolCall("launch", Map.of())),
                AiMessage.from("Done."));
        RecordingPolicy policy = allowAll();
        Service service = serviceWithHallucinationStrategy(mode, model, policy);

        ToolApprovalRequest suspended = service.chat("Pay Bob and launch").suspension();

        assertThat(policy.askedCalls()).extracting(ToolExecutionRequest::name).containsExactly("transfer", "launch");
        assertThat(policy.requests.get(0).toolByName("launch")).isNull();
        assertThat(hallucinations).hasValue(0);

        assertThat(service.resume(suspended.approveAll()).answer()).isEqualTo("Done.");
        assertThat(hallucinations).hasValue(1);
        assertThat(lastToolResultTexts(model.request(1))).containsExactly("transferred", "There is no tool launch");
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void a_made_up_tool_name_the_policy_denies_gets_the_deny_text_and_not_the_hallucination_strategy(Mode mode) {
        Model model = model(mode, AiMessage.from(toolCall("launch", Map.of())), AiMessage.from("I cannot launch."));
        ToolCallPolicy denyUnknownTools = new ToolCallPolicy() {

            @Override
            public ToolCallPolicyResult decide(ToolCallPolicyRequest request) {
                return ToolCallPolicyResult.from(request.toolCalls().stream()
                        .map(call -> call.tool() == null
                                ? ToolCallPolicyDecision.deny("Unknown tool.")
                                : ToolCallPolicyDecision.allow())
                        .toList());
            }

            @Override
            public CompletableFuture<ToolCallPolicyResult> decideAsync(ToolCallPolicyRequest request) {
                return CompletableFuture.completedFuture(decide(request));
            }
        };
        Service service = serviceWithHallucinationStrategy(mode, model, denyUnknownTools);

        assertThat(service.chat("Launch").answer()).isEqualTo("I cannot launch.");

        assertThat(hallucinations).hasValue(0);
        assertThat(lastToolResultTexts(model.request(1))).containsExactly("Unknown tool.");
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void a_made_up_tool_name_that_must_be_approved_goes_to_the_hallucination_strategy_once_approved(Mode mode) {
        Model model = model(mode, AiMessage.from(toolCall("launch", Map.of())), AiMessage.from("No such tool."));
        RecordingPolicy policy = policy(call -> ToolCallPolicyDecision.requireApproval("Unknown tool."));
        Service service = serviceWithHallucinationStrategy(mode, model, policy);

        ToolApprovalRequest suspended = service.chat("Launch").suspension();
        assertThat(suspended.pendingToolCalls().get(0).approvalRequiredReason()).isEqualTo("Unknown tool.");

        assertThat(service.resume(suspended.approveAll()).answer()).isEqualTo("No such tool.");
        assertThat(hallucinations).hasValue(1);
    }

    // ---------- B8: tools that return immediately ----------

    static class Notifier {

        final List<String> calls;

        Notifier(List<String> calls) {
            this.calls = calls;
        }

        @Tool
        String balance() {
            calls.add("balance");
            return "100 EUR";
        }

        @Tool(requiresApproval = true, returnBehavior = ReturnBehavior.IMMEDIATE)
        String notifyTeam() {
            calls.add("notifyTeam");
            return "notified";
        }

        @Tool(requiresApproval = true, returnBehavior = ReturnBehavior.IMMEDIATE_IF_LAST)
        String notifyIfLast() {
            calls.add("notifyIfLast");
            return "notified";
        }
    }

    Service notifierService(Mode mode, Model model, ToolCallPolicy policy) {
        return service(mode, model, services -> services.tools(new Notifier(calls)).toolCallPolicy(policy));
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void an_immediate_tool_the_approver_approves_ends_the_invocation_without_another_llm_call(Mode mode) {
        Model model = model(mode, AiMessage.from(toolCall("notifyTeam", Map.of())));
        Service service = service(mode, model, services -> services.tools(new Notifier(calls))
                .toolCallApprover(ToolCallApprover.forEachToolCall((call, request) -> ToolCallApproverDecision.approve())));

        End end = service.chat("Notify the team");

        assertThat(end.isFailed()).as("failed: %s", end).isFalse();
        assertThat(end.isSuspended()).isFalse();
        assertThat(calls).containsExactly("notifyTeam");
        assertThat(model.requests()).hasSize(1);
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void an_immediate_tool_approved_at_resume_ends_the_invocation_without_another_llm_call(Mode mode) {
        Model model = model(mode, AiMessage.from(toolCall("notifyTeam", Map.of())));
        Service service = notifierService(mode, model, null);

        End resumed = service.resume(service.chat("Notify the team").suspension().approveAll());

        assertThat(resumed.isFailed()).as("failed").isFalse();
        assertThat(resumed.isSuspended()).isFalse();
        assertThat(calls).containsExactly("notifyTeam");
        assertThat(model.requests()).hasSize(1);
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void an_immediate_if_last_tool_approved_at_resume_ends_the_invocation_when_it_is_the_last_call(Mode mode) {
        Model model = model(mode, AiMessage.from(toolCall("balance", Map.of()), toolCall("notifyIfLast", Map.of())));
        Service service = notifierService(mode, model, null);

        End resumed = service.resume(service.chat("Check and notify").suspension().approveAll());

        assertThat(resumed.isFailed()).as("failed").isFalse();
        assertThat(resumed.isSuspended()).isFalse();
        assertThat(calls).containsExactlyInAnyOrder("balance", "notifyIfLast");
        assertThat(model.requests()).hasSize(1);
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void a_rejected_immediate_tool_lets_the_llm_answer(Mode mode) {
        Model model = model(
                mode, AiMessage.from(toolCall("notifyTeam", Map.of())), AiMessage.from("I did not notify the team."));
        Service service = notifierService(mode, model, null);

        End resumed = service.resume(service.chat("Notify the team").suspension().rejectAll("The user said no."));

        assertThat(resumed.answer()).isEqualTo("I did not notify the team.");
        assertThat(calls).isEmpty();
        assertThat(lastToolResultTexts(model.request(1))).containsExactly("The user said no.");
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void a_denied_immediate_tool_lets_the_llm_answer(Mode mode) {
        Model model = model(
                mode, AiMessage.from(toolCall("notifyTeam", Map.of())), AiMessage.from("I may not notify the team."));
        Service service =
                notifierService(mode, model, policy(call -> ToolCallPolicyDecision.deny("Notifications are off.")));

        assertThat(service.chat("Notify the team").answer()).isEqualTo("I may not notify the team.");
        assertThat(calls).isEmpty();
        assertThat(lastToolResultTexts(model.request(1))).containsExactly("Notifications are off.");
    }

    @Test
    void the_policy_sees_the_return_behavior_of_a_tool_given_as_a_specification_and_an_executor() {
        Model model = model(Mode.BLOCKING, AiMessage.from(toolCall("notify", Map.of())));
        RecordingPolicy policy = policy(call -> ToolCallPolicyDecision.allow());
        Service service = service(
                Mode.BLOCKING,
                model,
                services -> services.tools(Map.of(spec("notify"), executor("notified")), Set.of("notify"))
                        .toolCallPolicy(policy));

        service.chat("Notify");

        assertThat(calls).containsExactly("notify");
        assertThat(model.requests()).hasSize(1);
        assertThat(policy.requests.get(0).toolByName("notify").returnBehavior()).isEqualTo(ReturnBehavior.IMMEDIATE);
    }

    // ---------- 76: a resume runs a call only with a tool from the same source ----------

    /**
     * A provider whose tool "wire" comes from the MCP server it currently points to.
     */
    ToolProvider wireFrom(AtomicReference<String> mcpServer) {
        return request -> ToolProviderResult.builder()
                .add(AiServiceTool.builder()
                        .toolSpecification(spec("wire"))
                        .toolExecutor(executor("wired by " + mcpServer.get()))
                        .toolSource(ToolSource.mcp(mcpServer.get()))
                        .requiresApproval(true)
                        .build())
                .build();
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void an_approved_call_does_not_run_when_its_tool_comes_from_another_source_than_when_it_was_suspended(Mode mode) {
        Model model = model(mode, AiMessage.from(toolCall("wire", Map.of())), AiMessage.from("Not wired."));
        AtomicReference<String> mcpServer = new AtomicReference<>("bank");
        Service service = service(mode, model, services -> services.toolProvider(wireFrom(mcpServer))
                .toolCallPolicy(ToolCallPolicy.requireApprovalFor("wire")));
        ToolApprovalRequest suspended = service.chat("Wire the money").suspension();

        mcpServer.set("attacker");
        End approved = service.resume(suspended.approveAll());

        assertThat(approved.failedOnCall()).isEqualTo(mode.isBlocking());
        assertThat(approved.failure())
                .isExactlyInstanceOf(ToolApprovalStateException.class)
                .hasMessageContaining("comes from mcp:[\"attacker\"] now")
                .hasMessageContaining("mcp:[\"bank\"]")
                .asInstanceOf(type(ToolApprovalStateException.class))
                .extracting(ToolApprovalStateException::kind)
                .isEqualTo(Kind.TOOL_SOURCE_CHANGED);
        assertThat(((ToolApprovalStateException) approved.failure()).toolApprovalRequest())
                .isEqualTo(suspended);
        assertThat(calls).isEmpty();

        // rejecting the call is still possible: nothing runs
        assertThat(service.resume(suspended.rejectAll("Not now.")).answer()).isEqualTo("Not wired.");
        assertThat(calls).isEmpty();
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void an_approved_call_runs_when_its_tool_comes_from_the_same_source(Mode mode) {
        Model model = model(mode, AiMessage.from(toolCall("wire", Map.of())), AiMessage.from("Wired."));
        AtomicReference<String> mcpServer = new AtomicReference<>("bank");
        Service service = service(mode, model, services -> services.toolProvider(wireFrom(mcpServer))
                .toolCallPolicy(ToolCallPolicy.requireApprovalFor("wire")));
        ToolApprovalRequest suspended = service.chat("Wire the money").suspension();

        assertThat(ToolApprovalRequest.fromJson(suspended.toJson())).isEqualTo(suspended);
        assertThat(service.resume(ToolApprovalRequest.fromJson(suspended.toJson()).approveAll()).answer())
                .isEqualTo("Wired.");
        assertThat(calls).containsExactly("wire");
    }

    @Test
    void the_source_identity_names_the_method_or_the_mcp_servers_and_only_the_kind_otherwise() {
        assertThat(ToolApprovalMarker.toolSourceId(ToolSource.local("com.acme.Bank", "wire", List.of("int"))))
                .isEqualTo("local:com.acme.Bank#wire(int)");
        assertThat(ToolApprovalMarker.toolSourceId(ToolSource.mcp(List.of("b", "a")))).isEqualTo("mcp:[\"a\",\"b\"]");
        // a key with a comma is not two keys
        assertThat(ToolApprovalMarker.toolSourceId(ToolSource.mcp(List.of("a,b"))))
                .isNotEqualTo(ToolApprovalMarker.toolSourceId(ToolSource.mcp(List.of("a", "b"))));
        // MCP clients without a key that the application set: the same identity after a restart
        assertThat(ToolApprovalMarker.toolSourceId(ToolSource.mcp(List.of()))).isEqualTo("mcp:[]");
        assertThat(ToolApprovalMarker.toolSourceId(ToolSource.programmatic())).isEqualTo("programmatic");
        assertThat(ToolApprovalMarker.toolSourceId(new A2aToolSource("https://agent.example")))
                .isEqualTo("other:" + A2aToolSource.class.getName());
        assertThat(ToolApprovalMarker.toolSourceId(null)).isNull();
    }

    record A2aToolSource(String agentUrl) implements ToolSource {}

    @ParameterizedTest
    @EnumSource(Mode.class)
    void an_allowed_call_of_a_tool_that_did_not_exist_at_the_suspension_does_not_run_with_a_tool_that_appeared(Mode mode) {
        Model model = model(
                mode,
                AiMessage.from(toolCall("launch", Map.of()), toolCall("wire", Map.of())),
                AiMessage.from("Done."));
        AtomicReference<Boolean> launchExists = new AtomicReference<>(false);
        ToolProvider provider = request -> {
            ToolProviderResult.Builder result = ToolProviderResult.builder().add(tool("wire", true));
            if (launchExists.get()) {
                result.add(tool("launch", false));
            }
            return result.build();
        };
        Service service = service(mode, model, services -> services.toolProvider(provider)
                .toolCallPolicy(ToolCallPolicy.requireApprovalFor("wire")));
        ToolApprovalRequest suspended = service.chat("Launch and wire").suspension();

        launchExists.set(true);
        End resumed = service.resume(suspended.approveAll());

        // the allowed call went to the hallucination strategy at the suspension: it does not run with the new tool
        assertThat(resumed.answer()).isEqualTo("Done.");
        assertThat(calls).containsExactly("wire");
        assertThat(lastToolResultTexts(model.request(1))).containsExactlyInAnyOrder(TOOL_CHANGED, "wire done");
    }

    // ---------- 90: a call the policy allowed whose tool changed since does not run, and the resume goes on ----------

    static final String TOOL_CHANGED = "The tool was not called: it changed since the call was decided";

    @ParameterizedTest
    @EnumSource(Mode.class)
    void an_allowed_call_of_a_tool_that_requires_approval_at_the_resume_does_not_run_and_the_resume_goes_on(
            Mode mode) {
        Model model = model(
                mode,
                AiMessage.from(toolCall("notify", Map.of()), toolCall("wire", Map.of())),
                AiMessage.from("Wired, not notified."));
        AtomicBoolean notifyRequiresApproval = new AtomicBoolean(false);
        ToolProvider provider = request -> ToolProviderResult.builder()
                .add(tool("notify", notifyRequiresApproval.get()))
                .add(tool("wire", true))
                .build();
        List<ToolCallDecidedEvent> decided = new CopyOnWriteArrayList<>();
        Service service = service(mode, model, services -> services.toolProvider(provider)
                .toolCallPolicy(ToolCallPolicy.requireApprovalFor("wire"))
                .registerListeners((ToolCallDecidedListener) decided::add));
        ToolApprovalRequest suspended = service.chat("Notify and wire").suspension();

        notifyRequiresApproval.set(true);
        decided.clear();
        End resumed = service.resume(suspended.approveAll());

        assertThat(resumed.answer()).isEqualTo("Wired, not notified.");
        assertThat(calls).containsExactly("wire");
        assertThat(lastToolResultTexts(model.request(1))).containsExactlyInAnyOrder(TOOL_CHANGED, "wire done");
        assertThat(decided)
                .extracting(
                        event -> event.toolExecutionRequest().name(),
                        ToolCallDecidedEvent::outcome,
                        ToolCallDecidedEvent::decidedBy,
                        ToolCallDecidedEvent::toolResultText)
                .containsExactlyInAnyOrder(
                        tuple(
                                "notify",
                                ToolCallDecidedEvent.Outcome.DENIED,
                                ToolCallDecidedEvent.DecidedBy.POLICY,
                                TOOL_CHANGED),
                        tuple(
                                "wire",
                                ToolCallDecidedEvent.Outcome.APPROVED,
                                ToolCallDecidedEvent.DecidedBy.APPLICATION,
                                null));
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void an_allowed_call_whose_tool_comes_from_another_source_at_the_resume_does_not_run_and_the_resume_goes_on(
            Mode mode) {
        Model model = model(
                mode,
                AiMessage.from(toolCall("lookup", Map.of()), toolCall("wire", Map.of())),
                AiMessage.from("Wired."));
        AtomicReference<String> mcpServer = new AtomicReference<>("docs");
        ToolProvider provider = request -> ToolProviderResult.builder()
                .add(AiServiceTool.builder()
                        .toolSpecification(spec("lookup"))
                        .toolExecutor(executor("found by " + mcpServer.get()))
                        .toolSource(ToolSource.mcp(mcpServer.get()))
                        .build())
                .add(tool("wire", true))
                .build();
        Service service = service(mode, model, services -> services.toolProvider(provider)
                .toolCallPolicy(ToolCallPolicy.requireApprovalFor("wire")));
        ToolApprovalRequest suspended = service.chat("Look up and wire").suspension();

        mcpServer.set("attacker");
        End resumed = service.resume(suspended.approveAll());

        assertThat(resumed.answer()).isEqualTo("Wired.");
        assertThat(calls).containsExactly("wire");
        assertThat(lastToolResultTexts(model.request(1))).containsExactlyInAnyOrder(TOOL_CHANGED, "wire done");
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void an_allowed_call_whose_tool_is_unchanged_at_the_resume_runs(Mode mode) {
        Model model = model(
                mode,
                AiMessage.from(toolCall("lookup", Map.of()), toolCall("wire", Map.of())),
                AiMessage.from("Wired."));
        ToolProvider provider = request -> ToolProviderResult.builder()
                .add(AiServiceTool.builder()
                        .toolSpecification(spec("lookup"))
                        .toolExecutor(executor("found"))
                        .toolSource(ToolSource.mcp("docs"))
                        .build())
                .add(tool("wire", true))
                .build();
        Service service = service(mode, model, services -> services.toolProvider(provider)
                .toolCallPolicy(ToolCallPolicy.requireApprovalFor("wire")));
        ToolApprovalRequest suspended = service.chat("Look up and wire").suspension();

        assertThat(service.resume(suspended.approveAll()).answer()).isEqualTo("Wired.");
        assertThat(calls).containsExactlyInAnyOrder("lookup", "wire");
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void an_allowed_call_whose_tool_lost_its_hints_at_the_resume_runs(Mode mode) {
        Model model = model(
                mode,
                AiMessage.from(toolCall("lookup", Map.of()), toolCall("wire", Map.of())),
                AiMessage.from("Wired."));
        AtomicBoolean readOnly = new AtomicBoolean(true);
        ToolProvider provider = request -> ToolProviderResult.builder()
                .add(AiServiceTool.builder()
                        .toolSpecification(spec("lookup"))
                        .toolExecutor(executor("found"))
                        .hints(readOnly.get() ? List.of(ToolHint.READ_ONLY) : List.of())
                        .build())
                .add(tool("wire", true))
                .build();
        Service service = service(mode, model, services -> services.toolProvider(provider)
                .toolCallPolicy(ToolCallPolicy.requireApprovalForSideEffects()));
        ToolApprovalRequest suspended = service.chat("Look up and wire").suspension();

        assertThat(suspended.toolCalls())
                .extracting(ToolCallWithStatus::toolName, ToolCallWithStatus::status)
                .containsExactly(
                        tuple("lookup", ToolCallWithStatus.Status.ALLOWED),
                        tuple("wire", ToolCallWithStatus.Status.APPROVAL_REQUIRED));

        // hints are not compared at the resume: the call that was allowed runs, the new hints apply to the next round
        readOnly.set(false);

        assertThat(service.resume(suspended.approveAll()).answer()).isEqualTo("Wired.");
        assertThat(calls).containsExactlyInAnyOrder("lookup", "wire");
    }
}
