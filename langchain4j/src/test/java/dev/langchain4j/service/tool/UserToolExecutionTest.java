package dev.langchain4j.service.tool;

import static dev.langchain4j.agent.tool.ToolExecutionMode.USER;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.IllegalConfigurationException;
import dev.langchain4j.service.Result;
import dev.langchain4j.service.tool.policy.ToolApprovalResponse;
import dev.langchain4j.test.mock.MockChatModel;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class UserToolExecutionTest {

    interface Assistant {
        String chat(String message);
    }

    static class Tools {
        int localCalls;
        int questionnaireCalls;

        @Tool
        String lookup() {
            localCalls++;
            return "in stock";
        }

        @Tool(executionMode = USER)
        String questionnaire() {
            questionnaireCalls++;
            return "server answer";
        }
    }

    private static ToolExecutionRequest call(String id, String name) {
        return ToolExecutionRequest.builder().id(id).name(name).arguments("{}").build();
    }

    private static ToolExecutionResultMessage success(ToolExecutionRequest request, String text) {
        return ToolExecutionResultMessage.from(request, text).toBuilder()
                .isError(false)
                .build();
    }

    @Test
    void should_route_only_the_user_tool_and_match_each_result_to_its_call() {
        Tools tools = new Tools();
        var lookup = call("1", "lookup");
        var question = call("2", "questionnaire");
        var model = MockChatModel.thatResponds(AiMessage.from(lookup, question), AiMessage.from("done"));
        Assistant assistant = AiServices.builder(Assistant.class)
                .chatModel(model)
                .toolsWithUserExecutor(
                        (request, memoryId) -> {
                            assertThat(request).isEqualTo(question);
                            return "client answer";
                        },
                        tools)
                .build();

        assertThat(assistant.chat("order")).isEqualTo("done");
        assertThat(tools.localCalls).isOne();
        assertThat(tools.questionnaireCalls).isZero();
        assertThat(model.requests()).hasSize(2);
        assertThat(model.requests().get(1).messages())
                .containsExactly(
                        dev.langchain4j.data.message.UserMessage.from("order"),
                        AiMessage.from(lookup, question),
                        success(lookup, "in stock"),
                        success(question, "client answer"));
    }

    @Test
    void should_reject_user_tools_without_an_executor_at_registration() {
        assertThatThrownBy(() -> AiServices.builder(Assistant.class).tools(new Tools()))
                .isInstanceOf(IllegalConfigurationException.class)
                .hasMessageContaining("questionnaire")
                .hasMessageContaining("toolsWithUserExecutor");
    }

    interface ApprovalAssistant {
        Result<String> chat(String message);

        Result<String> resume(ToolApprovalResponse approval);
    }

    @Test
    void should_wait_for_approval_before_routing_a_user_tool() {
        class Form {
            @Tool(executionMode = USER, requiresApproval = true)
            String submit() {
                throw new AssertionError("User tool must not run locally");
            }
        }
        var calls = new java.util.ArrayList<String>();
        var model = MockChatModel.thatResponds(AiMessage.from(call("3", "submit")), AiMessage.from("done"));
        var assistant = AiServices.builder(ApprovalAssistant.class)
                .chatModel(model)
                .chatMemory(MessageWindowChatMemory.withMaxMessages(10))
                .toolsWithUserExecutor(
                        (request, memoryId) -> {
                            calls.add(request.id());
                            return "submitted";
                        },
                        new Form())
                .build();

        var approval = assistant.chat("submit").toolApprovalRequest();
        assertThat(approval).isNotNull();
        assertThat(calls).isEmpty();
        assertThat(assistant.resume(approval.approveAll()).content()).isEqualTo("done");
        assertThat(calls).containsExactly("3");
    }

    interface AsyncAssistant {
        CompletableFuture<String> chat(String message);
    }

    @Test
    void should_resume_once_the_user_supplies_the_result() throws Exception {
        Tools tools = new Tools();
        var question = call("client-1", "questionnaire");
        var model = MockChatModel.thatResponds(AiMessage.from(question), AiMessage.from("done"));
        var pending = new CompletableFuture<ToolExecutionResult>();
        var received = new CompletableFuture<ToolExecutionRequest>();
        ToolExecutor executor = new ToolExecutor() {
            @Override
            public String execute(ToolExecutionRequest request, Object memoryId) {
                throw new AssertionError("Unexpected blocking call");
            }

            @Override
            public CompletableFuture<ToolExecutionResult> executeAsync(
                    ToolExecutionRequest request, InvocationContext context) {
                received.complete(request);
                return pending;
            }
        };
        var assistant = AiServices.builder(AsyncAssistant.class)
                .chatModel(model)
                .toolsWithUserExecutor(executor, tools)
                .build();

        var answer = assistant.chat("order");
        assertThat(received.get(5, TimeUnit.SECONDS)).isEqualTo(question);
        assertThat(answer).isNotDone();
        assertThat(model.requests()).hasSize(1);

        pending.complete(ToolExecutionResult.builder().resultText("yes").build());
        assertThat(answer.get(5, TimeUnit.SECONDS)).isEqualTo("done");
        assertThat(model.requests()).hasSize(2);
        assertThat(model.requests().get(1).messages()).endsWith(success(question, "yes"));
        assertThat(tools.questionnaireCalls).isZero();
    }
}
