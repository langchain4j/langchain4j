package dev.langchain4j.service.tool.policy;

import static dev.langchain4j.service.tool.policy.ToolApprovalHarness.model;
import static dev.langchain4j.test.mock.MockChatModel.toolCall;
import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.guardrail.InputGuardrail;
import dev.langchain4j.guardrail.InputGuardrailRequest;
import dev.langchain4j.guardrail.InputGuardrailResult;
import dev.langchain4j.invocation.InvocationParameters;
import dev.langchain4j.rag.content.Content;
import dev.langchain4j.rag.content.retriever.ContentRetriever;
import dev.langchain4j.rag.query.Query;
import dev.langchain4j.service.tool.ToolProviderResult;
import dev.langchain4j.service.tool.policy.ToolApprovalHarness.End;
import dev.langchain4j.service.tool.policy.ToolApprovalHarness.Mode;
import dev.langchain4j.service.tool.policy.ToolApprovalHarness.Model;
import dev.langchain4j.service.tool.policy.ToolApprovalHarness.Service;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * Retrieval augmentation (RAG) in an invocation that suspends for approval: the content retrieved for the user message
 * stays in the conversation, so the resume continues with it, without retrieving again.
 */
class ToolApprovalRetrievalTest {

    static class Bank {

        final List<String> calls = new CopyOnWriteArrayList<>();

        @Tool(requiresApproval = true)
        String transfer(@P(name = "iban") String iban) {
            calls.add("transfer " + iban);
            return "transferred";
        }
    }

    final Bank bank = new Bank();
    final AtomicInteger retrievals = new AtomicInteger();

    final ContentRetriever retriever = new ContentRetriever() {

        @Override
        public List<Content> retrieve(Query query) {
            retrievals.incrementAndGet();
            return List.of(Content.from("Bob's IBAN is DE00 1234."));
        }

        @Override
        public CompletableFuture<List<Content>> retrieveAsync(Query query) {
            return CompletableFuture.completedFuture(retrieve(query));
        }
    };

    @ParameterizedTest
    @EnumSource(Mode.class)
    void the_retrieved_content_stays_in_the_conversation_and_is_not_retrieved_again_at_resume(Mode mode) {
        Model model = model(
                mode, AiMessage.from(toolCall("transfer", Map.of("iban", "DE00 1234"))), AiMessage.from("Sent."));
        Service service = ToolApprovalHarness.service(
                mode, model, services -> services.tools(bank).contentRetriever(retriever));

        End suspended = service.chat("Pay Bob");

        if (!mode.isStreaming()) {
            assertThat(suspended.result().sources())
                    .extracting(content -> content.textSegment().text())
                    .containsExactly("Bob's IBAN is DE00 1234.");
        }
        assertThat(service.resume(suspended.suspension().approveAll()).answer()).isEqualTo("Sent.");

        assertThat(retrievals).hasValue(1);
        assertThat(bank.calls).containsExactly("transfer DE00 1234");
        UserMessage sentAtResume = UserMessage.findLast(model.request(1).messages()).orElseThrow();
        assertThat(sentAtResume.singleText()).startsWith("Pay Bob").contains("Bob's IBAN is DE00 1234.");
    }

    @ParameterizedTest
    @CsvSource({"TOKEN_STREAM,false", "TOKEN_STREAM,true", "REACTIVE,false", "REACTIVE,true"})
    void streaming_suspends_unknown_calls_with_review_inputs_even_without_tools(Mode mode, boolean hasEmptyProvider) {
        var call = toolCall("transfer", Map.of("iban", "DE00 1234"));
        var policy = ToolApprovalHarness.policy(ignored -> ToolCallPolicyDecision.requireApproval());
        var service = ToolApprovalHarness.service(mode, model(mode, AiMessage.from(call)), services -> {
            if (hasEmptyProvider) {
                services.toolProvider(request -> new ToolProviderResult(List.of()));
            }
            services.contentRetriever(retriever)
                    .toolCallPolicy(policy);
        });

        var suspension = service.chat("Pay Bob")
                .suspension();

        var assistant = (mode == Mode.TOKEN_STREAM)
                ? ToolApprovalHarness.StreamingAssistant.class
                : ToolApprovalHarness.ReactiveAssistant.class;
        assertThat(suspension.suspendedMethodKey())
                .isEqualTo("%s#chat(java.lang.String,java.lang.String,%s)"
                        .formatted(assistant.getName(), InvocationParameters.class.getName()));
        assertThat(suspension.pendingToolCalls())
                .singleElement()
                .returns(call.name(), PendingToolCall::toolName)
                .returns(call.arguments(), PendingToolCall::toolArguments);
        assertThat(policy.requests)
                .singleElement()
                .returns(UserMessage.from("Pay Bob"), ToolCallPolicyRequest::userMessageForReview)
                .returns(List.of("Bob's IBAN is DE00 1234."), ToolCallPolicyRequest::retrievedTextsForReview);
    }

    /**
     * Allows every call, and keeps the user message of the conversation the model-based policies review.
     */
    static class ReviewedUserMessage implements ToolCallPolicy {

        final List<UserMessage> reviewed = new CopyOnWriteArrayList<>();

        @Override
        public ToolCallPolicyResult decide(ToolCallPolicyRequest request) {
            List<ChatMessage> conversation =
                    ToolCallPolicyUtils.conversationForReview(request, message -> true, 30, 2000, ToolCallPolicyUtils.DEFAULT_RETRIEVED_CONTENT_TEMPLATE);
            reviewed.add(UserMessage.findLast(conversation).orElseThrow());
            return ToolCallPolicyResult.from(request.toolCalls().stream()
                    .map(call -> ToolCallPolicyDecision.allow())
                    .toList());
        }

        @Override
        public CompletableFuture<ToolCallPolicyResult> decideAsync(ToolCallPolicyRequest request) {
            return CompletableFuture.completedFuture(decide(request));
        }
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void reviewers_get_the_user_message_as_the_user_wrote_it_and_the_retrieved_content_marked_as_such(Mode mode) {
        Model model = model(
                mode, AiMessage.from(toolCall("transfer", Map.of("iban", "DE00 1234"))), AiMessage.from("Sent."));
        ReviewedUserMessage policy = new ReviewedUserMessage();
        Service service = ToolApprovalHarness.service(
                mode, model, services -> services.tools(bank).contentRetriever(retriever).toolCallPolicy(policy));

        End suspended = service.chat("Pay Bob");

        assertThat(suspended.suspension()).isNotNull();
        assertThat(policy.reviewed)
                .singleElement()
                .isEqualTo(ToolCallPolicyRequests.userMessageForReview(
                        UserMessage.from("Pay Bob"),
                        List.of("Bob's IBAN is DE00 1234."),
                        ToolCallPolicyUtils.DEFAULT_RETRIEVED_CONTENT_TEMPLATE));
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void reviewers_get_the_stored_user_message_when_an_input_guardrail_changed_it(Mode mode) {
        Model model = model(
                mode, AiMessage.from(toolCall("transfer", Map.of("iban", "DE00 1234"))), AiMessage.from("Sent."));
        ReviewedUserMessage policy = new ReviewedUserMessage();
        InputGuardrail masking = new InputGuardrail() {
            @Override
            public InputGuardrailResult validate(UserMessage userMessage) {
                return successWith(userMessage.singleText().replace("Bob", "[name]"));
            }

            @Override
            public CompletableFuture<InputGuardrailResult> validateAsync(InputGuardrailRequest request) {
                return CompletableFuture.completedFuture(validate(request));
            }
        };
        Service service = ToolApprovalHarness.service(mode, model, services -> services.tools(bank)
                .contentRetriever(retriever)
                .inputGuardrails(masking)
                .toolCallPolicy(policy));

        service.chat("Pay Bob").suspension();

        // what the guardrail removed never reaches a reviewer
        assertThat(policy.reviewed).singleElement().satisfies(reviewed -> assertThat(reviewed.singleText())
                .startsWith("Pay [name]")
                .doesNotContain("Bob")
                .doesNotContain("<retrieved_content>"));
    }
}
