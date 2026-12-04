package dev.langchain4j.service.tool.policy;

import static dev.langchain4j.test.mock.MockChatModel.toolCall;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNoException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.UserMessage;
import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.IllegalConfigurationException;
import dev.langchain4j.service.Result;
import dev.langchain4j.service.TokenStream;
import dev.langchain4j.service.V;
import dev.langchain4j.service.tool.ToolProvider;
import dev.langchain4j.service.tool.ToolProviderResult;
import dev.langchain4j.test.mock.MockChatModel;
import dev.langchain4j.test.mock.MockStreamingChatModel;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ToolApprovalConfigurationTest {

    static class Tools {

        @Tool
        String balance() {
            return "100 EUR";
        }

        @Tool(requiresApproval = true)
        String transfer() {
            return "transferred";
        }
    }

    static class ToolsWithoutApproval {

        @Tool
        String balance() {
            return "100 EUR";
        }
    }

    interface ResultAssistant {

        Result<String> chat(String message);

        Result<String> resume(ToolApprovalResponse response);
    }

    interface StringAssistant {

        String chat(String message);
    }

    interface MixedAssistant {

        Result<String> chat(String message);

        TokenStream stream(String message);

        String plain(String message);
    }

    @Test
    void a_tool_that_requires_approval_needs_a_chat_memory() {
        assertThatThrownBy(() -> AiServices.builder(ResultAssistant.class)
                        .chatModel(MockChatModel.thatResponds("unused"))
                        .tools(new Tools())
                        .build())
                .isExactlyInstanceOf(IllegalConfigurationException.class)
                .hasMessageContaining("configure a chat memory");
    }

    @Test
    void a_tool_call_policy_needs_a_chat_memory() {
        assertThatThrownBy(() -> AiServices.builder(ResultAssistant.class)
                        .chatModel(MockChatModel.thatResponds("unused"))
                        .tools(new ToolsWithoutApproval())
                        .toolCallPolicy(ToolCallPolicy.requireApprovalFor("balance"))
                        .build())
                .isExactlyInstanceOf(IllegalConfigurationException.class)
                .hasMessageContaining("configure a chat memory");
    }

    @Test
    void every_method_must_be_able_to_return_a_suspension() {
        assertThatThrownBy(() -> AiServices.builder(StringAssistant.class)
                        .chatModel(MockChatModel.thatResponds("unused"))
                        .chatMemory(MessageWindowChatMemory.withMaxMessages(10))
                        .tools(new Tools())
                        .build())
                .isExactlyInstanceOf(IllegalConfigurationException.class)
                .hasMessageContaining("'chat' returns java.lang.String");
        assertThatThrownBy(() -> AiServices.builder(MixedAssistant.class)
                        .chatModel(MockChatModel.thatResponds("unused"))
                        .chatMemory(MessageWindowChatMemory.withMaxMessages(10))
                        .tools(new Tools())
                        .build())
                .isExactlyInstanceOf(IllegalConfigurationException.class)
                .hasMessageContaining("'plain' returns java.lang.String");
    }

    @Test
    void without_tool_approval_nothing_changes() {
        assertThatNoException()
                .isThrownBy(() -> AiServices.builder(StringAssistant.class)
                        .chatModel(MockChatModel.thatResponds("unused"))
                        .tools(new ToolsWithoutApproval())
                        .build());
    }

    @Test
    void retrieved_content_must_stay_in_the_chat_memory() {
        assertThatThrownBy(() -> AiServices.builder(ResultAssistant.class)
                        .chatModel(MockChatModel.thatResponds("unused"))
                        .chatMemory(MessageWindowChatMemory.withMaxMessages(10))
                        .tools(new Tools())
                        .storeRetrievedContentInChatMemory(false)
                        .build())
                .isExactlyInstanceOf(IllegalConfigurationException.class)
                .hasMessageContaining("storeRetrievedContentInChatMemory(false)");
    }

    interface ResumeAsNumberAssistant {

        Result<String> chat(String message);

        Result<Integer> resumeAsNumber(ToolApprovalResponse response);
    }

    interface ResumeWithTextAssistant {

        Result<String> chat(String message);

        Result<String> resumeWithText(ToolApprovalResponse response, @V("text") String text);
    }

    interface ResumeWithoutMemoryIdAssistant {

        Result<String> chat(@MemoryId String userId, @UserMessage String message);

        Result<String> resume(ToolApprovalResponse response);
    }

    interface ResumeWithoutApprovalAssistant {

        Result<String> chat(String message);

        Result<String> resume(ToolApprovalResponse response);
    }

    interface MemoryIdAndPlainSuspendingAssistant {

        Result<String> chat(@MemoryId String userId, @UserMessage String message);

        Result<String> other(@UserMessage String message);

        Result<String> resume(ToolApprovalResponse response);
    }

    static class HarmlessTools {

        @Tool
        String balance() {
            return "100 EUR";
        }
    }

    @Test
    void a_resume_method_that_returns_what_no_method_returns_fails_the_build() {
        assertThatThrownBy(() -> AiServices.builder(ResumeAsNumberAssistant.class)
                        .chatModel(MockChatModel.thatResponds("unused"))
                        .chatMemory(MessageWindowChatMemory.withMaxMessages(10))
                        .tools(new Tools())
                        .build())
                .isExactlyInstanceOf(IllegalConfigurationException.class)
                .hasMessageContaining("no method of the AI Service that can suspend returns java.lang.Integer");
    }

    @Test
    void a_resume_method_with_another_parameter_fails_the_build() {
        assertThatThrownBy(() -> AiServices.builder(ResumeWithTextAssistant.class)
                        .chatModel(MockChatModel.thatResponds("unused"))
                        .chatMemory(MessageWindowChatMemory.withMaxMessages(10))
                        .tools(new Tools())
                        .build())
                .isExactlyInstanceOf(IllegalConfigurationException.class)
                .hasMessageContaining("can only take a @MemoryId, InvocationParameters and ChatRequestParameters");
    }

    @Test
    void a_resume_method_without_the_memory_id_of_the_methods_that_suspend_fails_the_build() {
        assertThatThrownBy(() -> AiServices.builder(ResumeWithoutMemoryIdAssistant.class)
                        .chatModel(MockChatModel.thatResponds("unused"))
                        .chatMemoryProvider(memoryId -> MessageWindowChatMemory.withMaxMessages(10))
                        .tools(new Tools())
                        .build())
                .isExactlyInstanceOf(IllegalConfigurationException.class)
                .hasMessageContaining("without a @MemoryId parameter");
    }

    @Test
    void a_method_that_suspends_with_a_memory_id_needs_a_resume_method_with_a_memory_id() {
        assertThatThrownBy(() -> AiServices.builder(MemoryIdAndPlainSuspendingAssistant.class)
                        .chatModel(MockChatModel.thatResponds("unused"))
                        .chatMemoryProvider(memoryId -> MessageWindowChatMemory.withMaxMessages(10))
                        .tools(new Tools())
                        .build())
                .isExactlyInstanceOf(IllegalConfigurationException.class)
                .hasMessageContaining("'chat' can suspend, but no method of the AI Service can resume it")
                .hasMessageContaining("takes a ToolApprovalResponse and a @MemoryId")
                .hasMessageContaining("java.lang.String");
    }

    @Test
    void a_resume_method_on_an_ai_service_that_cannot_suspend_fails_the_build() {
        assertThatThrownBy(() -> AiServices.builder(ResumeWithoutApprovalAssistant.class)
                        .chatModel(MockChatModel.thatResponds("unused"))
                        .chatMemory(MessageWindowChatMemory.withMaxMessages(10))
                        .tools(new HarmlessTools())
                        .build())
                .isExactlyInstanceOf(IllegalConfigurationException.class)
                .hasMessageContaining("no invocation of the AI Service")
                .hasMessageContaining("can suspend");
    }

    @Test
    void the_build_error_names_the_tools_that_require_approval() {
        assertThatThrownBy(() -> AiServices.builder(ResumeWithoutApprovalAssistant.class)
                        .chatModel(MockChatModel.thatResponds("unused"))
                        .tools(new Tools())
                        .build())
                .isExactlyInstanceOf(IllegalConfigurationException.class)
                .hasMessageContaining("tools that require approval (transfer)");
    }

    interface ResultAssistantWithoutResume {

        Result<String> chat(String message);
    }

    @Test
    void an_ai_service_that_can_suspend_needs_a_resume_method() {
        assertThatThrownBy(() -> AiServices.builder(ResultAssistantWithoutResume.class)
                        .chatModel(MockChatModel.thatResponds("unused"))
                        .chatMemory(MessageWindowChatMemory.withMaxMessages(10))
                        .tools(new Tools())
                        .build())
                .isExactlyInstanceOf(IllegalConfigurationException.class)
                .hasMessageContaining("tools that require approval (transfer)")
                .hasMessageContaining("no method to resume a suspended invocation");
    }

    @Test
    void an_ai_service_whose_policy_can_suspend_needs_a_resume_method() {
        assertThatThrownBy(() -> AiServices.builder(ResultAssistantWithoutResume.class)
                        .chatModel(MockChatModel.thatResponds("unused"))
                        .chatMemory(MessageWindowChatMemory.withMaxMessages(10))
                        .tools(new ToolsWithoutApproval())
                        .toolCallPolicy(ToolCallPolicy.requireApprovalForAll())
                        .build())
                .isExactlyInstanceOf(IllegalConfigurationException.class)
                .hasMessageContaining("no method to resume a suspended invocation");
    }

    interface TwoContentTypesAssistant {

        Result<String> chat(String message);

        Result<Integer> count(String message);

        Result<String> resume(ToolApprovalResponse response);
    }

    @Test
    void every_method_that_can_suspend_needs_a_resume_method_of_its_type() {
        assertThatThrownBy(() -> AiServices.builder(TwoContentTypesAssistant.class)
                        .chatModel(MockChatModel.thatResponds("unused"))
                        .chatMemory(MessageWindowChatMemory.withMaxMessages(10))
                        .tools(new Tools())
                        .build())
                .isExactlyInstanceOf(IllegalConfigurationException.class)
                .hasMessageContaining("'count' can suspend, but no method of the AI Service can resume it")
                .hasMessageContaining("java.lang.Integer");
    }

    interface StreamingWithBlockingResumeAssistant {

        TokenStream chat(String message);

        Result<String> resume(ToolApprovalResponse response);
    }

    @Test
    void a_resume_method_needs_the_model_of_its_mode() {
        assertThatThrownBy(() -> AiServices.builder(StreamingWithBlockingResumeAssistant.class)
                        .streamingChatModel(MockStreamingChatModel.thatResponds("unused"))
                        .chatMemory(MessageWindowChatMemory.withMaxMessages(10))
                        .tools(new Tools())
                        .build())
                .isExactlyInstanceOf(IllegalConfigurationException.class)
                .hasMessageContaining("'resume' resumes a suspended invocation in a blocking or asynchronous mode")
                .hasMessageContaining("chatModel(...)");
    }

    @Test
    void a_policy_that_names_an_unknown_tool_fails_when_built() {
        assertThatThrownBy(() -> AiServices.builder(ResultAssistant.class)
                        .chatModel(MockChatModel.thatResponds("unused"))
                        .chatMemory(MessageWindowChatMemory.withMaxMessages(10))
                        .tools(new ToolsWithoutApproval())
                        .toolCallPolicy(ToolCallPolicy.requireApprovalFor("balanse"))
                        .build())
                .isExactlyInstanceOf(IllegalConfigurationException.class)
                .hasMessageContaining("names the tool 'balanse'")
                .hasMessageContaining("[balance]");
        assertThatThrownBy(() -> AiServices.builder(StringAssistant.class)
                        .chatModel(MockChatModel.thatResponds("unused"))
                        .tools(new ToolsWithoutApproval())
                        .toolCallPolicy(ToolCallPolicy.limitCalls("search", 3))
                        .build())
                .isExactlyInstanceOf(IllegalConfigurationException.class)
                .hasMessageContaining("names the tool 'search'")
                .hasMessageContaining("[balance]");
    }

    @Test
    void a_policy_that_names_an_unknown_tool_inside_strictest_fails_when_built() {
        assertThatThrownBy(() -> AiServices.builder(ResultAssistant.class)
                        .chatModel(MockChatModel.thatResponds("unused"))
                        .chatMemory(MessageWindowChatMemory.withMaxMessages(10))
                        .tools(new Tools())
                        .toolCallPolicy(ToolCallPolicy.strictest(
                                ToolCallPolicy.limitCalls("balance", 3),
                                ToolCallPolicy.strictest(ToolCallPolicy.requireApprovalFor("transfer", "delete"))))
                        .build())
                .isExactlyInstanceOf(IllegalConfigurationException.class)
                .hasMessageContaining("names the tool 'delete'")
                .hasMessageContaining("[balance, transfer]");
    }

    @Test
    void a_policy_that_names_known_tools_builds() {
        assertThatNoException()
                .isThrownBy(() -> AiServices.builder(ResultAssistant.class)
                        .chatModel(MockChatModel.thatResponds("unused"))
                        .chatMemory(MessageWindowChatMemory.withMaxMessages(10))
                        .tools(new Tools())
                        .toolCallPolicy(ToolCallPolicy.strictest(
                                ToolCallPolicy.limitCalls("balance", 3), ToolCallPolicy.requireApprovalFor("transfer")))
                        .build());
    }

    @Test
    void with_a_tool_provider_the_names_of_a_policy_are_not_checked_when_built() {
        ToolProvider provider = request -> ToolProviderResult.builder().build();

        assertThatNoException()
                .isThrownBy(() -> AiServices.builder(ResultAssistant.class)
                        .chatModel(MockChatModel.thatResponds("unused"))
                        .chatMemory(MessageWindowChatMemory.withMaxMessages(10))
                        .tools(new ToolsWithoutApproval())
                        .toolProvider(provider)
                        .toolCallPolicy(ToolCallPolicy.requireApprovalFor("searchIssues"))
                        .build());
    }
}
