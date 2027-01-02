package dev.langchain4j.service.tool;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.agent.tool.CompensateFor;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.exception.UnsupportedFeatureException;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.model.chat.request.ChatRequestParameters;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.service.AiServiceContext;
import dev.langchain4j.test.mock.MockChatModel;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

/**
 * Compensation with a {@link ToolServiceContext} that an integration builds itself, as a framework that implements the
 * AI service methods does, instead of one created by {@link ToolService#createContext}.
 */
class FrameworkToolContextCompensationTest {

    interface Assistant {

        String chat(String message);
    }

    private static final ToolSpecification CREDIT = ToolSpecification.builder().name("credit").build();
    private static final ToolSpecification WITHDRAW = ToolSpecification.builder().name("withdraw").build();

    private final List<String> calls = new CopyOnWriteArrayList<>();
    private final ToolExecutor credit = (request, memoryId) -> {
        calls.add("credit");
        return "credited";
    };
    private final ToolExecutor withdraw = (request, memoryId) -> {
        calls.add("withdraw");
        throw new IllegalStateException("insufficient funds");
    };

    private class Bank {
        @Tool
        String credit() {
            calls.add("credit");
            return "credited";
        }

        @CompensateFor("credit")
        void undoCredit(ToolExecution execution) {
            calls.add("annotated undo of %s".formatted(execution.result()));
        }

        @Tool
        String withdraw() {
            calls.add("withdraw");
            throw new IllegalStateException("insufficient funds");
        }
    }

    @Test
    void a_framework_context_without_descriptors_rolls_back_with_the_registered_annotation() {
        var context = aiServiceContext();
        var service = context.toolService;
        service.tools(List.<Object>of(new Bank()));
        var tools = ToolServiceContext.builder()
                .availableTools(service.toolSpecifications())
                .effectiveTools(service.toolSpecifications())
                .toolExecutors(service.toolExecutors())
                .build();

        runLoop(context, tools, call("1", "credit"), call("2", "withdraw"));

        assertThat(calls).containsExactly("credit", "withdraw", "annotated undo of credited");
    }

    @Test
    void a_framework_action_cannot_replace_the_registered_annotation_in_the_compensation_callback() {
        var context = aiServiceContext();
        var service = context.toolService;
        service.tools(List.<Object>of(new Bank()));
        var user = UserMessage.from("transfer");
        var invocation = InvocationContext.builder()
                .userMessage(user)
                .build();
        var prepared = service.createContext(invocation, user, List.of(user));
        var frameworkCredit = prepared.tools()
                .get("credit")
                .toBuilder()
                .compensatingAction(ToolCompensatingAction.from(execution -> calls.add("programmatic undo")))
                .build();
        var tools = prepared.toBuilder()
                .tools(Map.of("credit", frameworkCredit, "withdraw", prepared.tools().get("withdraw")))
                .build();
        var compensations = new ArrayList<Runnable>();
        service.onCompensableToolExecution((execution, action) -> compensations.add(() -> action.accept(execution)));

        runLoop(context, tools, call("1", "credit"));

        assertThat(compensations)
                .singleElement()
                .satisfies(Runnable::run);
        assertThat(calls).containsExactly("credit", "annotated undo of credited");
    }

    @Test
    void registered_annotations_leave_an_empty_framework_context_unchanged() {
        var context = aiServiceContext();
        context.toolService.tools(List.<Object>of(new Bank()));
        context.toolService.hallucinatedToolNameStrategy(
                request -> ToolExecutionResultMessage.from(request, "unavailable"));

        var result = runLoop(context, ToolServiceContext.Empty.INSTANCE, call("1", "credit"));

        assertThat(result.toolServiceContext()).isSameAs(ToolServiceContext.Empty.INSTANCE);
        assertThat(calls).isEmpty();
    }

    @Test
    void a_successful_unknown_tool_response_does_not_register_undo_for_an_absent_executor() {
        var context = aiServiceContext();
        var service = context.toolService;
        service.tools(List.<Object>of(new Bank()));
        service.hallucinatedToolNameStrategy(request -> ToolExecutionResultMessage.from(request, "unavailable"));
        service.onCompensableToolExecution((execution, action) -> calls.add("registered undo"));
        var tools = ToolServiceContext.builder()
                .availableTools(List.of(WITHDRAW))
                .effectiveTools(List.of(WITHDRAW))
                .toolExecutors(Map.of("withdraw", withdraw))
                .build();

        runLoop(context, tools, call("1", "credit"));

        assertThat(resultTextsOfNextRequest(context)).containsExactly("unavailable");
        assertThat(calls).isEmpty();
    }

    @Test
    void a_registered_annotation_does_not_exempt_a_framework_executor_from_approval_checks() {
        var context = aiServiceContext();
        var service = context.toolService;
        service.tools(List.<Object>of(new Bank()));
        service.toolApprovalEnabled(true);
        var tools = ToolServiceContext.builder()
                .methodKey("chat")
                .availableTools(List.of(CREDIT))
                .effectiveTools(List.of(CREDIT))
                .toolExecutors(Map.of("credit", service.toolExecutors().get("credit")))
                .build();

        assertThatThrownBy(() -> runLoop(context, tools, call("1", "credit")))
                .isInstanceOf(UnsupportedFeatureException.class)
                .hasMessageContaining("executor but no AiServiceTool");
        assertThat(calls).isEmpty();
    }

    @Test
    void each_framework_built_context_should_roll_back_with_the_compensating_action_of_its_own_tool() {
        AiServiceContext context = aiServiceContext();
        ToolServiceContext first = context("first");
        ToolServiceContext second = context("second");

        runLoop(context, first, call("1", "credit"), call("2", "withdraw"));

        assertThat(calls).containsExactly("credit", "withdraw", "uncredit by first: credited");

        runLoop(context, second, call("1", "credit"), call("2", "withdraw"));

        assertThat(calls)
                .containsExactly(
                        "credit",
                        "withdraw",
                        "uncredit by first: credited",
                        "credit",
                        "withdraw",
                        "uncredit by second: credited");
    }

    @Test
    void should_answer_a_call_without_a_tool_name_when_the_context_has_no_ai_service_tools() {
        AiServiceContext context = aiServiceContext();
        context.toolService.hallucinatedToolNameStrategy(
                request -> ToolExecutionResultMessage.from(request, "there is no such tool"));
        Map<String, ToolExecutor> executors = new LinkedHashMap<>();
        executors.put("credit", credit);
        ToolServiceContext toolServiceContext = ToolServiceContext.builder()
                .effectiveTools(List.of(CREDIT))
                .availableTools(List.of(CREDIT))
                .toolExecutors(executors)
                .build();

        ToolServiceResult result = runLoop(
                context, toolServiceContext, ToolExecutionRequest.builder().id("1").arguments("{}").build());

        assertThat(result.finalResponse().aiMessage().text()).isEqualTo("done");
        assertThat(resultTextsOfNextRequest(context)).containsExactly("there is no such tool");
        assertThat(calls).isEmpty();
    }

    @Test
    @SuppressWarnings("deprecation")
    void processToolResults_with_results_by_request_should_report_the_compensating_action_of_the_context() {
        ToolService toolService = new ToolService();
        List<ToolExecution> reported = new ArrayList<>();
        List<Consumer<ToolExecution>> compensatingActions = new ArrayList<>();
        toolService.onCompensableToolExecution((toolExecution, compensatingAction) -> {
            reported.add(toolExecution);
            compensatingActions.add(compensatingAction);
        });
        ToolExecutionRequest creditCall = call("1", "credit");
        ToolExecutionRequest withdrawCall = call("2", "withdraw");

        toolService.processToolResults(
                AiServiceContext.create(Assistant.class),
                List.of(creditCall, withdrawCall),
                Map.of(
                        creditCall, ToolExecutionResult.builder().resultText("credited").build(),
                        withdrawCall, ToolExecutionResult.builder().resultText("withdrawn").build()),
                new ArrayList<>(),
                InvocationContext.builder().build(),
                context("first"));

        // withdraw has no compensating action, so it is not reported
        assertThat(reported).singleElement().satisfies(toolExecution -> {
            assertThat(toolExecution.request()).isEqualTo(creditCall);
            assertThat(toolExecution.result()).isEqualTo("credited");
        });
        compensatingActions.get(0).accept(reported.get(0));
        assertThat(calls).containsExactly("uncredit by first: credited");
    }

    private static AiServiceContext aiServiceContext() {
        AiServiceContext context = AiServiceContext.create(Assistant.class);
        context.chatModel = MockChatModel.thatResponds("done").thenRepeats();
        context.toolService.compensateOnToolErrors(true);
        context.toolService.executionErrorHandler(
                (error, errorContext) -> ToolErrorHandlerResult.text(error.getMessage()));
        return context;
    }

    /** A context as an integration builds it, whose credit tool has a compensating action of its own. */
    private ToolServiceContext context(String owner) {
        AiServiceTool creditTool = AiServiceTool.builder()
                .toolSpecification(CREDIT)
                .toolExecutor(credit)
                .compensatingAction(ToolCompensatingAction.from(
                        toolExecution -> calls.add("uncredit by " + owner + ": " + toolExecution.result())))
                .build();
        AiServiceTool withdrawTool = AiServiceTool.builder()
                .toolSpecification(WITHDRAW)
                .toolExecutor(withdraw)
                .build();
        Map<String, ToolExecutor> executors = new LinkedHashMap<>();
        executors.put("credit", credit);
        executors.put("withdraw", withdraw);
        Map<String, AiServiceTool> tools = new LinkedHashMap<>();
        tools.put("credit", creditTool);
        tools.put("withdraw", withdrawTool);
        return ToolServiceContext.builder()
                .effectiveTools(List.of(CREDIT, WITHDRAW))
                .availableTools(List.of(CREDIT, WITHDRAW))
                .toolExecutors(executors)
                .tools(tools)
                .build();
    }

    private static ToolServiceResult runLoop(
            AiServiceContext context, ToolServiceContext toolServiceContext, ToolExecutionRequest... calls) {
        List<ChatMessage> messages = new ArrayList<>(List.of(UserMessage.from("transfer")));
        return context.toolService.executeInferenceAndToolsLoop(
                context,
                null,
                ChatResponse.builder().aiMessage(AiMessage.from(calls)).build(),
                ChatRequestParameters.builder().build(),
                messages,
                null,
                InvocationContext.builder().build(),
                toolServiceContext,
                false);
    }

    private static List<String> resultTextsOfNextRequest(AiServiceContext context) {
        return ((MockChatModel) context.chatModel)
                .requests().get(0).messages().stream()
                        .filter(ToolExecutionResultMessage.class::isInstance)
                        .map(message -> ((ToolExecutionResultMessage) message).text())
                        .toList();
    }

    private static ToolExecutionRequest call(String id, String name) {
        return ToolExecutionRequest.builder().id(id).name(name).arguments("{}").build();
    }
}
