package dev.langchain4j.service.tool;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.agent.tool.CompensateFor;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.Content;
import dev.langchain4j.data.message.ImageContent;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.guardrail.ToolInputGuardrail;
import dev.langchain4j.guardrail.ToolInputGuardrailResult;
import dev.langchain4j.guardrail.ToolOutputGuardrail;
import dev.langchain4j.guardrail.ToolOutputGuardrailResult;
import dev.langchain4j.guardrail.config.ToolInputGuardrailsConfig;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.model.input.PromptTemplate;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.Result;
import dev.langchain4j.service.UserMessage;
import dev.langchain4j.test.mock.MockChatModel;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.assertj.core.api.InstanceOfAssertFactories;
import org.junit.jupiter.api.Test;

/**
 * The chat memory keeps a tool call as the LLM made it, so when an input guardrail changed its arguments, the tool
 * result the LLM gets starts with a note that says so, followed by the result of the tool (or a note of its own, for a
 * result without text).
 */
class ToolArgumentsRewriteNoteTest {

    private static final String ORIGINAL = "{\"amount\":10000}";
    private static final String CAPPED = "{\"amount\":1000}";
    private static final String NOTE =
            "<tool_arguments_changed>The arguments of this call were changed before it ran: %s</tool_arguments_changed>\n%s";

    /**
     * Gives a lambda the result factories of {@link ToolInputGuardrail}: they are default methods, which a lambda
     * cannot call.
     */
    private static final ToolInputGuardrail INPUT = request -> null;

    /**
     * Gives a lambda the result factories of {@link ToolOutputGuardrail}: they are default methods, which a lambda
     * cannot call.
     */
    private static final ToolOutputGuardrail OUTPUT = request -> null;

    private static final ToolInputGuardrail CAPPING =
            request -> ToolInputGuardrailResult.successWithArguments(Map.of("amount", 1000));

    interface Assistant {

        Result<String> chat(@UserMessage String message);
    }

    private static final ToolSpecification TRANSFER =
            ToolSpecification.builder().name("transfer").build();

    private static ToolExecutionRequest transferCall() {
        return ToolExecutionRequest.builder()
                .id("1")
                .name("transfer")
                .arguments(ORIGINAL)
                .build();
    }

    private record Run(MockChatModel model, Result<String> result, MessageWindowChatMemory memory) {

        ToolExecutionResultMessage resultMessageOfSecondRequest() {
            return model.requests().get(1).messages().stream()
                    .filter(ToolExecutionResultMessage.class::isInstance)
                    .map(ToolExecutionResultMessage.class::cast)
                    .findFirst()
                    .orElseThrow();
        }
    }

    private static Run run(ToolExecutor tool, Consumer<AiServices<Assistant>> configuration) {
        var model = MockChatModel.thatResponds(AiMessage.from(transferCall()), AiMessage.from("done"));
        var memory = MessageWindowChatMemory.withMaxMessages(20);
        var services = AiServices.builder(Assistant.class)
                .chatModel(model)
                .chatMemory(memory)
                .tools(List.<AiServiceTool>of(AiServiceTool.builder()
                        .toolSpecification(TRANSFER)
                        .toolExecutor(tool)
                        .build()));
        configuration.accept(services);
        return new Run(model, services.build().chat("send 10000"), memory);
    }

    private static ToolExecutor transferDone() {
        return (request, memoryId) -> "Transfer done";
    }

    @Test
    void the_llm_gets_the_note_and_the_result_while_the_memory_keeps_the_original_call() {
        var run = run(transferDone(), services -> services.toolInputGuardrails(CAPPING));

        assertThat(run.resultMessageOfSecondRequest())
                .returns(NOTE.formatted(CAPPED, "Transfer done"), ToolExecutionResultMessage::text);
        assertThat(run.memory().messages())
                .filteredOn(AiMessage.class::isInstance)
                .map(AiMessage.class::cast)
                .filteredOn(AiMessage::hasToolExecutionRequests)
                .singleElement()
                .extracting(message -> message.toolExecutionRequests().get(0).arguments())
                .isEqualTo(ORIGINAL);
        assertThat(run.result().toolExecutions())
                .singleElement()
                .returns(CAPPED, execution -> execution.request().arguments())
                .returns("Transfer done", ToolExecution::result);
    }

    @Test
    void a_call_whose_arguments_no_guardrail_changed_gets_no_note() {
        ToolInputGuardrail accepting = request -> ToolInputGuardrailResult.success();

        var run = run(transferDone(), services -> services.toolInputGuardrails(accepting));

        assertThat(run.resultMessageOfSecondRequest().text()).isEqualTo("Transfer done");
    }

    @Test
    void a_call_rejected_after_a_rewrite_gets_the_message_of_the_guardrail_verbatim() {
        ToolInputGuardrail rejecting = request -> INPUT.failure("Transfers over 500 need an approval.");

        var run = run(transferDone(), services -> services.toolInputGuardrails(CAPPING, rejecting));

        assertThat(run.resultMessageOfSecondRequest().text()).isEqualTo("Transfers over 500 need an approval.");
    }

    @Test
    void the_note_leaves_out_the_arguments_a_guardrail_added() {
        ToolInputGuardrail cappingAndAddingTheTenant = request ->
                ToolInputGuardrailResult.successWithArguments(Map.of("amount", 1000, "tenantId", "acme-secret"));

        var run = run(transferDone(), services -> services.toolInputGuardrails(cappingAndAddingTheTenant));

        assertThat(run.resultMessageOfSecondRequest().text())
                .isEqualTo(NOTE.formatted(CAPPED, "Transfer done"))
                .doesNotContain("acme-secret");
        // the tool still ran with every argument
        assertThat(run.result().toolExecutions())
                .singleElement()
                .extracting(execution -> execution.request().arguments())
                .asString()
                .contains("acme-secret");
    }

    @Test
    void a_guardrail_that_only_adds_arguments_adds_no_note() {
        ToolInputGuardrail addingTheTenant = request ->
                ToolInputGuardrailResult.successWithArguments(Map.of("amount", 10000, "tenantId", "acme-secret"));

        var run = run(transferDone(), services -> services.toolInputGuardrails(addingTheTenant));

        assertThat(run.resultMessageOfSecondRequest().text()).isEqualTo("Transfer done");
    }

    private static String noteForObjectArguments(String llmArguments, ToolInputGuardrail guardrail) {
        var model = MockChatModel.thatResponds(
                AiMessage.from(transferCall().toBuilder().arguments(llmArguments).build()), AiMessage.from("done"));

        AiServices.builder(Assistant.class)
                .chatModel(model)
                .tools(List.<AiServiceTool>of(AiServiceTool.builder()
                        .toolSpecification(TRANSFER)
                        .toolExecutor(transferDone())
                        .build()))
                .toolInputGuardrails(guardrail)
                .build()
                .chat("send 10000");

        return model.requests().get(1).messages().stream()
                .filter(ToolExecutionResultMessage.class::isInstance)
                .map(ToolExecutionResultMessage.class::cast)
                .findFirst()
                .orElseThrow()
                .text();
    }

    @Test
    void only_the_changed_field_of_an_object_argument_is_shown_nested() {
        ToolInputGuardrail cappingInside = request -> ToolInputGuardrailResult.successWithArguments(Map.of(
                "request", Map.of("amount", 1000, "to", "bob", "tenantId", "acme-secret")));

        var text = noteForObjectArguments("{\"request\":{\"amount\":10000,\"to\":\"bob\"}}", cappingInside);

        assertThat(text)
                .isEqualTo(NOTE.formatted("{\"request\":{\"amount\":1000}}", "Transfer done"))
                .doesNotContain("acme-secret")
                .doesNotContain("bob");
    }

    @Test
    void a_field_only_added_inside_an_object_argument_adds_no_note() {
        ToolInputGuardrail addingInside = request -> ToolInputGuardrailResult.successWithArguments(
                Map.of("request", Map.of("amount", 10000, "tenantId", "acme-secret")));

        assertThat(noteForObjectArguments("{\"request\":{\"amount\":10000}}", addingInside))
                .isEqualTo("Transfer done");
    }

    @Test
    void a_removed_field_of_an_object_argument_is_shown_as_null() {
        ToolInputGuardrail removingInside = request -> ToolInputGuardrailResult.successWithArguments(
                Map.of("request", Map.of("amount", 10000)));

        assertThat(noteForObjectArguments("{\"request\":{\"amount\":10000,\"memo\":\"rent\"}}", removingInside))
                .isEqualTo(NOTE.formatted("{\"request\":{\"memo\":null}}", "Transfer done"));
    }

    @Test
    void a_changed_list_is_shown_whole() {
        ToolInputGuardrail droppingARecipient = request -> ToolInputGuardrailResult.successWithArguments(
                Map.of("recipients", List.of("bob"), "amount", 10000));

        assertThat(noteForObjectArguments("{\"recipients\":[\"bob\",\"eve\"],\"amount\":10000}", droppingARecipient))
                .isEqualTo(NOTE.formatted("{\"recipients\":[\"bob\"]}", "Transfer done"));
    }

    @Test
    void a_changed_value_with_characters_outside_ascii_is_shown_as_it_is() {
        ToolInputGuardrail translating = request ->
                ToolInputGuardrailResult.successWithArguments(Map.of("memo", "Miete für März 🏠", "amount", 10000));

        assertThat(noteForObjectArguments("{\"memo\":\"rent\",\"amount\":10000}", translating))
                .isEqualTo(NOTE.formatted("{\"memo\":\"Miete für März 🏠\"}", "Transfer done"));
    }

    @Test
    void a_number_rewritten_to_the_same_value_of_another_type_adds_no_note() {
        ToolInputGuardrail reserializing = request -> ToolInputGuardrailResult.successWith(
                "{\"amount\":10000.0,\"limits\":[500.0,1e3],\"request\":{\"fee\":5.00}}");

        assertThat(noteForObjectArguments(
                        "{\"amount\":10000,\"limits\":[500,1000],\"request\":{\"fee\":5}}", reserializing))
                .isEqualTo("Transfer done");
    }

    @Test
    void a_number_rewritten_to_another_value_is_shown() {
        ToolInputGuardrail capping = request -> ToolInputGuardrailResult.successWith(
                "{\"amount\":1000.5,\"limits\":[500.0,1e3]}");

        assertThat(noteForObjectArguments("{\"amount\":10000,\"limits\":[500,1000]}", capping))
                .isEqualTo(NOTE.formatted("{\"amount\":1000.5}", "Transfer done"));
    }

    @Test
    void a_changed_value_that_looks_like_the_placeholder_of_the_result_is_shown_as_it_is() {
        var placeholderLike = "<langchain4j-arguments-rewrite-note-result-probe>";
        ToolInputGuardrail rewriting = request ->
                ToolInputGuardrailResult.successWithArguments(Map.of("memo", placeholderLike, "amount", 10000));

        assertThat(noteForObjectArguments("{\"memo\":\"rent\",\"amount\":10000}", rewriting))
                .isEqualTo(NOTE.formatted("{\"memo\":\"" + placeholderLike + "\"}", "Transfer done"));
    }

    @Test
    void a_value_turned_into_an_object_is_shown_whole() {
        ToolInputGuardrail wrapping = request -> ToolInputGuardrailResult.successWithArguments(
                Map.of("amount", Map.of("value", 1000)));

        assertThat(noteForObjectArguments("{\"amount\":10000}", wrapping))
                .isEqualTo(NOTE.formatted("{\"amount\":{\"value\":1000}}", "Transfer done"));
    }

    @Test
    void a_removed_argument_is_shown_as_null() {
        ToolInputGuardrail removingTheAmount = request -> ToolInputGuardrailResult.successWith("{}");

        var run = run(transferDone(), services -> services.toolInputGuardrails(removingTheAmount));

        assertThat(run.resultMessageOfSecondRequest().text())
                .isEqualTo(NOTE.formatted("{\"amount\":null}", "Transfer done"));
    }

    @Test
    void a_rewrite_that_only_changes_the_spacing_or_the_key_order_adds_no_note() {
        var model = MockChatModel.thatResponds(
                AiMessage.from(ToolExecutionRequest.builder()
                        .id("1")
                        .name("transfer")
                        .arguments("{ \"amount\" : 10000, \"to\" : \"bob\" }")
                        .build()),
                AiMessage.from("done"));
        ToolInputGuardrail reserializing =
                request -> ToolInputGuardrailResult.successWith("{\"to\":\"bob\",\"amount\":10000}");

        AiServices.builder(Assistant.class)
                .chatModel(model)
                .tools(List.<AiServiceTool>of(AiServiceTool.builder()
                        .toolSpecification(TRANSFER)
                        .toolExecutor(transferDone())
                        .build()))
                .toolInputGuardrails(reserializing)
                .build()
                .chat("send 10000 to bob");

        assertThat(model.requests().get(1).messages())
                .filteredOn(ToolExecutionResultMessage.class::isInstance)
                .map(ToolExecutionResultMessage.class::cast)
                .singleElement()
                .extracting(ToolExecutionResultMessage::text)
                .isEqualTo("Transfer done");
    }

    @Test
    void when_the_arguments_of_the_llm_cannot_be_parsed_no_note_is_added() {
        var model = MockChatModel.thatResponds(
                AiMessage.from(transferCall().toBuilder().arguments("{\"amount\":").build()), AiMessage.from("done"));

        AiServices.builder(Assistant.class)
                .chatModel(model)
                .tools(List.<AiServiceTool>of(AiServiceTool.builder()
                        .toolSpecification(TRANSFER)
                        .toolExecutor(transferDone())
                        .build()))
                // repairs the arguments without parsing them
                .toolInputGuardrails(CAPPING)
                .build()
                .chat("send 10000");

        assertThat(model.requests().get(1).messages())
                .filteredOn(ToolExecutionResultMessage.class::isInstance)
                .map(ToolExecutionResultMessage.class::cast)
                .singleElement()
                .extracting(ToolExecutionResultMessage::text)
                .isEqualTo("Transfer done");
    }

    @Test
    void the_note_can_be_turned_off() {
        var run = run(transferDone(), services -> services.toolInputGuardrails(CAPPING)
                .toolInputGuardrailsConfig(ToolInputGuardrailsConfig.builder()
                        .argumentsRewriteNoteEnabled(false)
                        .build()));

        assertThat(run.resultMessageOfSecondRequest().text()).isEqualTo("Transfer done");
    }

    @Test
    void a_template_can_put_the_note_after_the_result_and_its_placeholders_are_filled_in_one_pass() {
        ToolExecutor echoingPlaceholders = (request, memoryId) -> "Transfer done {{arguments}} {{result}}";

        var run = run(echoingPlaceholders, services -> services.toolInputGuardrails(CAPPING)
                .toolInputGuardrailsConfig(ToolInputGuardrailsConfig.builder()
                        .argumentsRewriteNoteTemplate(PromptTemplate.from("{{result}}\n(it ran with {{arguments}})"))
                        .build()));

        assertThat(run.resultMessageOfSecondRequest().text())
                .isEqualTo("Transfer done {{arguments}} {{result}}\n(it ran with " + CAPPED + ")");
    }

    @Test
    void a_config_that_does_not_go_through_the_checked_builder_fails_when_the_ai_service_is_built() {
        var tool = new AtomicInteger();
        ToolInputGuardrailsConfig withAnUnknownVariable = new ToolInputGuardrailsConfig() {
            @Override
            public PromptTemplate argumentsRewriteNoteTemplate() {
                return PromptTemplate.from("{{result}} for {{tenant}}");
            }
        };

        var builder = AiServices.builder(Assistant.class)
                .chatModel(MockChatModel.thatResponds("done"))
                .tools(List.<AiServiceTool>of(AiServiceTool.builder()
                        .toolSpecification(TRANSFER)
                        .toolExecutor((request, memoryId) -> String.valueOf(tool.incrementAndGet()))
                        .build()))
                .toolInputGuardrails(CAPPING)
                .toolInputGuardrailsConfig(withAnUnknownVariable);

        assertThatThrownBy(builder::build)
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("{{result}} for {{tenant}}");
        assertThat(tool).hasValue(0);
    }

    @Test
    void a_config_with_an_unknown_variable_is_accepted_while_the_note_is_disabled() {
        ToolInputGuardrailsConfig disabled = new ToolInputGuardrailsConfig() {
            @Override
            public boolean isArgumentsRewriteNoteEnabled() {
                return false;
            }

            @Override
            public PromptTemplate argumentsRewriteNoteTemplate() {
                return PromptTemplate.from("{{tenant}}");
            }
        };

        var run = run(transferDone(), services -> services.toolInputGuardrails(CAPPING)
                .toolInputGuardrailsConfig(disabled));

        assertThat(run.resultMessageOfSecondRequest().text()).isEqualTo("Transfer done");
    }

    @Test
    void a_result_without_text_gets_the_note_as_a_text_content_of_its_own_first() {
        ToolExecutor imageOnly = new ToolExecutor() {
            @Override
            public String execute(ToolExecutionRequest request, Object memoryId) {
                throw new UnsupportedOperationException();
            }

            @Override
            public ToolExecutionResult executeWithContext(
                    ToolExecutionRequest request, InvocationContext context) {
                return ToolExecutionResult.builder()
                        .resultContents(List.of(ImageContent.from("http://example.com/receipt.png")))
                        .build();
            }
        };

        var run = run(imageOnly, services -> services.toolInputGuardrails(CAPPING));

        assertThat(run.resultMessageOfSecondRequest().contents())
                .containsExactly(
                        TextContent.from(NOTE.formatted(CAPPED, "").strip()),
                        ImageContent.from("http://example.com/receipt.png"));
        // the note is only in what the LLM gets
        assertThat(run.result().toolExecutions())
                .singleElement()
                .extracting(ToolExecution::resultContents)
                .asInstanceOf(InstanceOfAssertFactories.LIST)
                .containsExactly(ImageContent.from("http://example.com/receipt.png"));
    }

    @Test
    void a_template_that_starts_with_the_result_gives_a_note_without_leading_whitespace_for_a_result_without_text() {
        var receipt = ImageContent.from("http://example.com/receipt.png");

        var run = run(returning(List.of(receipt)), services -> services.toolInputGuardrails(CAPPING)
                .toolInputGuardrailsConfig(ToolInputGuardrailsConfig.builder()
                        .argumentsRewriteNoteTemplate(PromptTemplate.from("{{result}}\n(it ran with {{arguments}})"))
                        .build()));

        assertThat(run.resultMessageOfSecondRequest().contents())
                .containsExactly(TextContent.from("(it ran with " + CAPPED + ")"), receipt);
    }

    @Test
    void a_template_without_text_of_its_own_leaves_a_result_without_text_as_it_is() {
        var receipt = ImageContent.from("http://example.com/receipt.png");

        var run = run(returning(List.of(receipt)), services -> services.toolInputGuardrails(CAPPING)
                .toolInputGuardrailsConfig(ToolInputGuardrailsConfig.builder()
                        .argumentsRewriteNoteTemplate(PromptTemplate.from("{{result}}"))
                        .build()));

        assertThat(run.resultMessageOfSecondRequest().contents()).containsExactly(receipt);
    }

    @Test
    void a_template_without_text_of_its_own_leaves_an_empty_result_as_it_is() {
        var run = run((request, memoryId) -> "", services -> services.toolInputGuardrails(CAPPING)
                .toolInputGuardrailsConfig(ToolInputGuardrailsConfig.builder()
                        .argumentsRewriteNoteTemplate(PromptTemplate.from("{{result}}"))
                        .build()));

        assertThat(run.resultMessageOfSecondRequest().contents()).containsExactly(TextContent.from(""));
    }

    @Test
    void the_note_also_precedes_the_message_of_an_output_guardrail_that_rejects_the_result() {
        ToolOutputGuardrail rejecting = request -> OUTPUT.failure("The transfer is on hold, tell the user.");

        var run = run(transferDone(), services -> services.toolInputGuardrails(CAPPING)
                .toolOutputGuardrails(rejecting));

        assertThat(run.resultMessageOfSecondRequest())
                .returns(true, ToolExecutionResultMessage::isError)
                .returns(
                        NOTE.formatted(CAPPED, "The transfer is on hold, tell the user."),
                        ToolExecutionResultMessage::text);
        // the note is only in what the LLM gets
        assertThat(run.result().toolExecutions())
                .singleElement()
                .returns(true, ToolExecution::hasFailed)
                .returns("The transfer is on hold, tell the user.", ToolExecution::result);
    }

    @Test
    void the_output_guardrails_get_the_result_without_the_note_and_the_llm_gets_the_note_before_their_rewrite() {
        var textsSeenByTheOutputGuardrail = new CopyOnWriteArrayList<String>();
        ToolOutputGuardrail redacting = request -> {
            textsSeenByTheOutputGuardrail.add(request.text());
            return ToolOutputGuardrailResult.successWith("Transfer done (reference redacted)");
        };

        var run = run(transferDone(), services -> services.toolInputGuardrails(CAPPING)
                .toolOutputGuardrails(redacting));

        assertThat(textsSeenByTheOutputGuardrail).containsExactly("Transfer done");
        assertThat(run.resultMessageOfSecondRequest())
                .returns(false, ToolExecutionResultMessage::isError)
                .returns(
                        NOTE.formatted(CAPPED, "Transfer done (reference redacted)"),
                        ToolExecutionResultMessage::text);
        assertThat(run.result().toolExecutions())
                .singleElement()
                .returns("Transfer done (reference redacted)", ToolExecution::result);
    }

    private static ToolExecutor returning(List<Content> contents) {
        return new ToolExecutor() {
            @Override
            public String execute(ToolExecutionRequest request, Object memoryId) {
                throw new UnsupportedOperationException();
            }

            @Override
            public ToolExecutionResult executeWithContext(ToolExecutionRequest request, InvocationContext context) {
                return ToolExecutionResult.builder().resultContents(contents).build();
            }
        };
    }

    @Test
    void the_note_goes_into_the_first_text_of_a_result_that_starts_with_an_image() {
        var receipt = ImageContent.from("http://example.com/receipt.png");

        var run = run(
                returning(List.of(receipt, TextContent.from("Transfer done"))),
                services -> services.toolInputGuardrails(CAPPING));

        assertThat(run.resultMessageOfSecondRequest().contents())
                .containsExactly(receipt, TextContent.from(NOTE.formatted(CAPPED, "Transfer done")));
    }

    @Test
    void the_note_goes_into_the_first_text_only_of_a_result_with_several_texts() {
        var run = run(
                returning(List.of(TextContent.from("Transfer done"), TextContent.from("Balance: 9000"))),
                services -> services.toolInputGuardrails(CAPPING));

        assertThat(run.resultMessageOfSecondRequest().contents())
                .containsExactly(
                        TextContent.from(NOTE.formatted(CAPPED, "Transfer done")),
                        TextContent.from("Balance: 9000"));
    }

    @Test
    void the_note_also_precedes_an_error_result_of_the_tool() {
        ToolExecutor failing = (request, memoryId) -> {
            throw new IllegalStateException("insufficient funds");
        };

        var run = run(failing, services -> services.toolInputGuardrails(CAPPING)
                .toolExecutionErrorHandler((error, context) -> ToolErrorHandlerResult.text(error.getMessage())));

        assertThat(run.resultMessageOfSecondRequest())
                .returns(true, ToolExecutionResultMessage::isError)
                .returns(NOTE.formatted(CAPPED, "insufficient funds"), ToolExecutionResultMessage::text);
    }

    public static class Bank {

        @Tool
        public String transfer(int amount) {
            return "Transfer done";
        }

        @CompensateFor("transfer")
        public void undo(ToolExecution execution) {}

        @Tool
        public String notify(String to) {
            throw new IllegalStateException("mail server down");
        }
    }

    @Test
    void the_note_stays_when_the_call_is_rolled_back() {
        var model = MockChatModel.thatResponds(
                AiMessage.from(
                        ToolExecutionRequest.builder()
                                .id("1")
                                .name("transfer")
                                .arguments("{\"arg0\":10000}")
                                .build(),
                        ToolExecutionRequest.builder()
                                .id("2")
                                .name("notify")
                                .arguments("{\"arg0\":\"me\"}")
                                .build()),
                AiMessage.from("done"));
        ToolInputGuardrail capping = request -> request.toolName().equals("transfer")
                ? ToolInputGuardrailResult.successWithArguments(Map.of("arg0", 1000))
                : ToolInputGuardrailResult.success();

        AiServices.builder(Assistant.class)
                .chatModel(model)
                .chatMemory(MessageWindowChatMemory.withMaxMessages(20))
                .tools(new Bank())
                .compensateOnToolErrors(true)
                .toolExecutionErrorHandler((error, context) -> ToolErrorHandlerResult.text(error.getMessage()))
                .toolInputGuardrails(capping)
                .build()
                .chat("send 10000 and tell me");

        assertThat(model.requests().get(1).messages())
                .filteredOn(ToolExecutionResultMessage.class::isInstance)
                .map(ToolExecutionResultMessage.class::cast)
                .filteredOn(message -> message.toolName().equals("transfer"))
                .singleElement()
                .extracting(ToolExecutionResultMessage::text)
                .asString()
                .startsWith("<tool_arguments_changed>The arguments of this call were changed before it ran: "
                        + "{\"arg0\":1000}</tool_arguments_changed>\n")
                .contains("was rolled back");
    }
}
