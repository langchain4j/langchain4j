package dev.langchain4j.service.tool.policy;

import static dev.langchain4j.service.tool.policy.ToolCallWithStatus.Status.ALLOWED;
import static dev.langchain4j.service.tool.policy.ToolCallWithStatus.Status.APPROVAL_REQUIRED;
import static dev.langchain4j.service.tool.policy.ToolCallWithStatus.Status.APPROVED;
import static dev.langchain4j.service.tool.policy.ToolCallWithStatus.Status.BLOCKED_BY_GUARDRAIL;
import static dev.langchain4j.service.tool.policy.ToolCallWithStatus.Status.DENIED;
import static dev.langchain4j.service.tool.policy.ToolCallWithStatus.Status.REJECTED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.internal.Json;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class ToolApprovalRequestJsonTest {

    private static final String METHOD_KEY = "com.example.Assistant#chat(java.lang.String,java.lang.String)";

    private static final ToolApprovalRequest REQUEST = ToolApprovalRequest.builder()
            .suspendedMethodKey(METHOD_KEY)
            .suspensionId("suspension-1")
            .toolCalls(List.of(
                    DecidedToolCall.builder()
                            .toolExecutionRequest(ToolExecutionRequest.builder()
                                    .id("call_1")
                                    .name("balance")
                                    .arguments("{}")
                                    .build())
                            .status(ALLOWED)
                            .build(),
                    PendingToolCall.builder()
                            .toolExecutionRequest(ToolExecutionRequest.builder()
                                    .id("call_2")
                                    .name("transferMoney")
                                    .arguments("{\"toAccount\":\"Bob\",\"amount\":500}")
                                    .build())
                            .approvalRequiredReason("Moves money.")
                            .build(),
                    DecidedToolCall.builder()
                            .toolExecutionRequest(ToolExecutionRequest.builder()
                                    .id("call_3")
                                    .name("deleteAccount")
                                    .arguments("{}")
                                    .build())
                            .status(DENIED)
                            .toolResultText("Deleting accounts is not allowed.")
                            .build(),
                    DecidedToolCall.builder()
                            .toolExecutionRequest(ToolExecutionRequest.builder()
                                    .name("readFile")
                                    .build())
                            .status(BLOCKED_BY_GUARDRAIL)
                            .toolResultText("Path not allowed.")
                            .build(),
                    PendingToolCall.builder()
                            .toolExecutionRequest(ToolExecutionRequest.builder()
                                    .id("call_5")
                                    .name("closeCard")
                                    .arguments("{\"card\":\"1234\"}")
                                    .build())
                            .build(),
                    DecidedToolCall.builder()
                            .toolExecutionRequest(ToolExecutionRequest.builder()
                                    .id("call_6")
                                    .name("orderCard")
                                    .arguments("{}")
                                    .build())
                            .status(APPROVED)
                            .build(),
                    DecidedToolCall.builder()
                            .toolExecutionRequest(ToolExecutionRequest.builder()
                                    .id("call_7")
                                    .name("raiseLimit")
                                    .arguments("{}")
                                    .build())
                            .status(REJECTED)
                            .toolResultText("The limit stays as it is.")
                            .build()))
            .build();

    @Test
    void writes_version_1_format() {
        assertThat(REQUEST.toJson())
                .isEqualTo("{\"version\":1,"
                        + "\"suspendedMethodKey\":\"" + METHOD_KEY + "\","
                        + "\"suspensionId\":\"suspension-1\","
                        + "\"toolCalls\":["
                        + "{\"toolExecutionRequest\":{\"id\":\"call_1\",\"name\":\"balance\",\"arguments\":\"{}\"},"
                        + "\"status\":\"ALLOWED\"},"
                        + "{\"toolExecutionRequest\":{\"id\":\"call_2\",\"name\":\"transferMoney\","
                        + "\"arguments\":\"{\\\"toAccount\\\":\\\"Bob\\\",\\\"amount\\\":500}\"},"
                        + "\"status\":\"APPROVAL_REQUIRED\",\"approvalRequiredReason\":\"Moves money.\"},"
                        + "{\"toolExecutionRequest\":{\"id\":\"call_3\",\"name\":\"deleteAccount\",\"arguments\":\"{}\"},"
                        + "\"status\":\"DENIED\",\"toolResultText\":\"Deleting accounts is not allowed.\"},"
                        + "{\"toolExecutionRequest\":{\"name\":\"readFile\"},\"status\":\"BLOCKED_BY_GUARDRAIL\","
                        + "\"toolResultText\":\"Path not allowed.\"},"
                        + "{\"toolExecutionRequest\":{\"id\":\"call_5\",\"name\":\"closeCard\","
                        + "\"arguments\":\"{\\\"card\\\":\\\"1234\\\"}\"},"
                        + "\"status\":\"APPROVAL_REQUIRED\"},"
                        + "{\"toolExecutionRequest\":{\"id\":\"call_6\",\"name\":\"orderCard\",\"arguments\":\"{}\"},"
                        + "\"status\":\"APPROVED\"},"
                        + "{\"toolExecutionRequest\":{\"id\":\"call_7\",\"name\":\"raiseLimit\",\"arguments\":\"{}\"},"
                        + "\"status\":\"REJECTED\",\"toolResultText\":\"The limit stays as it is.\"}"
                        + "]}");
    }

    @Test
    void the_fields_a_client_reads_keep_their_names_and_types() {
        // documented in ToolApprovalRequest.toJson() and in the tool approval docs: renaming or retyping them breaks
        // the clients that show the calls to the user
        Map<?, ?> json = Json.fromJson(REQUEST.toJson(), Map.class);

        assertThat(json.get("version")).isInstanceOf(Number.class);
        assertThat(((Number) json.get("version")).intValue()).isEqualTo(1);
        assertThat(json.get("toolCalls")).isInstanceOf(List.class);
        List<?> toolCalls = (List<?>) json.get("toolCalls");
        assertThat(toolCalls).hasSize(7);
        assertThat(toolCall(toolCalls, 1))
                .containsEntry("status", "APPROVAL_REQUIRED")
                .containsEntry("approvalRequiredReason", "Moves money.");
        assertThat(toolExecutionRequest(toolCalls, 1))
                .containsEntry("id", "call_2")
                .containsEntry("name", "transferMoney")
                .containsEntry("arguments", "{\"toAccount\":\"Bob\",\"amount\":500}");
        assertThat(toolCall(toolCalls, 0))
                .containsEntry("status", "ALLOWED")
                .doesNotContainKey("approvalRequiredReason");
        assertThat(toolCall(toolCalls, 3)).containsEntry("status", "BLOCKED_BY_GUARDRAIL");
        assertThat(toolExecutionRequest(toolCalls, 3))
                .containsEntry("name", "readFile")
                .doesNotContainKeys("id", "arguments");
        assertThat(toolCall(toolCalls, 5)).containsEntry("status", "APPROVED").doesNotContainKey("toolResultText");
        assertThat(toolCall(toolCalls, 6))
                .containsEntry("status", "REJECTED")
                .containsEntry("toolResultText", "The limit stays as it is.");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> toolCall(List<?> toolCalls, int index) {
        return (Map<String, Object>) toolCalls.get(index);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> toolExecutionRequest(List<?> toolCalls, int index) {
        return (Map<String, Object>) toolCall(toolCalls, index).get("toolExecutionRequest");
    }

    @Test
    void reads_the_example_of_the_documentation() {
        // the example of the section "Tool approval in a web application" of the tool approval docs
        String json =
                """
                {
                  "version": 1,
                  "suspendedMethodKey": "com.example.Assistant#chat(java.lang.String,java.lang.String)",
                  "suspensionId": "1d8e5c0a-8f3b-4a52-9c1e-0b6f2d7a4e93",
                  "toolCalls": [
                    {
                      "toolExecutionRequest": {
                        "id": "call_1",
                        "name": "getBalance",
                        "arguments": "{}"
                      },
                      "status": "ALLOWED",
                      "toolSource": "local:com.example.BankTools#getBalance()"
                    },
                    {
                      "toolExecutionRequest": {
                        "id": "call_2",
                        "name": "transferMoney",
                        "arguments": "{\\"recipient\\":\\"Bob\\",\\"amount\\":50}"
                      },
                      "status": "APPROVAL_REQUIRED",
                      "approvalRequiredReason": "Moves money to another account.",
                      "toolSource": "local:com.example.BankTools#transferMoney(java.lang.String,int)"
                    }
                  ]
                }
                """;

        ToolApprovalRequest request = ToolApprovalRequest.fromJson(json);

        assertThat(request.toolCalls()).extracting(ToolCallWithStatus::status).containsExactly(ALLOWED, APPROVAL_REQUIRED);
        assertThat(request.pendingToolCalls()).singleElement().satisfies(call -> {
            assertThat(call.toolExecutionRequest().id()).isEqualTo("call_2");
            assertThat(call.toolExecutionRequest().name()).isEqualTo("transferMoney");
            assertThat(call.toolExecutionRequest().arguments()).isEqualTo("{\"recipient\":\"Bob\",\"amount\":50}");
            assertThat(call.approvalRequiredReason()).isEqualTo("Moves money to another account.");
        });
        assertThat(Json.fromJson(request.toJson(), Map.class)).isEqualTo(Json.fromJson(json, Map.class));
    }

    @Test
    void reads_what_it_writes() {
        ToolApprovalRequest read = ToolApprovalRequest.fromJson(REQUEST.toJson());

        assertThat(read).isEqualTo(REQUEST);
        assertThat(read.pendingToolCalls()).containsExactlyElementsOf(REQUEST.pendingToolCalls());
    }

    @Test
    void reads_version_1_written_by_hand() {
        String json =
                """
                {
                  "toolCalls": [
                    {
                      "status": "APPROVAL_REQUIRED",
                      "toolExecutionRequest": { "arguments": "{}", "name": "transferMoney", "id": "call_2" }
                    }
                  ],
                  "suspendedMethodKey": "com.example.Assistant#chat()",
                  "suspensionId": "p-1",
                  "version": 1
                }
                """;

        ToolApprovalRequest request = ToolApprovalRequest.fromJson(json);

        assertThat(request)
                .isEqualTo(ToolApprovalRequest.builder()
                        .suspendedMethodKey("com.example.Assistant#chat()")
                        .suspensionId("p-1")
                        .toolCalls(List.of(PendingToolCall.builder()
                                .toolExecutionRequest(ToolExecutionRequest.builder()
                                        .id("call_2")
                                        .name("transferMoney")
                                        .arguments("{}")
                                        .build())
                                .build()))
                        .build());
    }

    @Test
    void null_json() {
        assertThatThrownBy(() -> ToolApprovalRequest.fromJson(null))
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("json cannot be null");
    }

    @Test
    void not_json() {
        assertThatThrownBy(() -> ToolApprovalRequest.fromJson("{not json"))
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("Invalid tool approval request: not valid JSON")
                .hasCauseInstanceOf(RuntimeException.class);
    }

    @ParameterizedTest
    @CsvSource(
            delimiter = '|',
            quoteCharacter = '`',
            value = {
                // the request itself
                "[]"
                        + "|the request must be a JSON object, but was a JSON array",
                "null"
                        + "|the request must be a JSON object, but was null",
                "{'suspendedMethodKey':'k','suspensionId':'p','toolCalls':[]}"
                        + "|\"version\" is missing",
                "{'version':'1','suspendedMethodKey':'k','suspensionId':'p','toolCalls':[]}"
                        + "|\"version\" must be an integer, but was a string",
                "{'version':1.5,'suspendedMethodKey':'k','suspensionId':'p','toolCalls':[]}"
                        + "|\"version\" must be an integer, but was 1.5",
                "{'version':1,'suspendedMethodKey':'k','toolCalls':[]}"
                        + "|\"suspensionId\" is missing in the request",
                "{'version':2,'suspendedMethodKey':'k','suspensionId':'p','toolCalls':[],'newField':true}"
                        + "|version 2 is not supported; this version of LangChain4j reads version 1."
                        + " A newer LangChain4j version probably wrote it.",
                "{'version':1,'suspendedMethodKey':'k','suspensionId':'p','toolCalls':[],'newField':true}"
                        + "|unknown field \"newField\" in the request",
                "{'version':1,'toolCalls':[]}"
                        + "|\"suspendedMethodKey\" is missing in the request",
                "{'version':1,'suspendedMethodKey':7,'suspensionId':'p','toolCalls':[]}"
                        + "|\"suspendedMethodKey\" in the request must be a string, but was a number",
                "{'version':1,'suspendedMethodKey':'k','suspensionId':'p'}"
                        + "|\"toolCalls\" is missing in the request",
                "{'version':1,'suspendedMethodKey':'k','suspensionId':'p','toolCalls':{}}"
                        + "|\"toolCalls\" in the request must be a JSON array, but was a JSON object",
                "{'version':1,'suspendedMethodKey':'k','suspensionId':'p','toolCalls':[]}"
                        + "|toolCalls cannot be null or empty",
                "{'version':1,'suspendedMethodKey':' ','suspensionId':'p','toolCalls':[{'toolExecutionRequest':{'name':'t'},'status':'APPROVAL_REQUIRED'}]}"
                        + "|suspendedMethodKey cannot be null or blank",
                "{'version':1,'suspendedMethodKey':'k','suspensionId':'p','toolCalls':[{'toolExecutionRequest':{'name':'t'},'status':'ALLOWED'}]}"
                        + "|toolCalls must contain at least one call whose status is APPROVAL_REQUIRED",
                // a tool call
                "{'version':1,'suspendedMethodKey':'k','suspensionId':'p','toolCalls':['call']}"
                        + "|toolCalls[0] must be a JSON object, but was a string",
                "{'version':1,'suspendedMethodKey':'k','suspensionId':'p','toolCalls':[{'toolExecutionRequest':{'name':'t'}"
                        + ",'status':'APPROVAL_REQUIRED','x':1}]}"
                        + "|unknown field \"x\" in toolCalls[0]",
                "{'version':1,'suspendedMethodKey':'k','suspensionId':'p','toolCalls':[{'toolExecutionRequest':{'name':'t'}}]}"
                        + "|\"status\" is missing in toolCalls[0]",
                "{'version':1,'suspendedMethodKey':'k','suspensionId':'p','toolCalls':[{'toolExecutionRequest':{'name':'t'}"
                        + ",'status':'approval_required'}]}"
                        + "|\"status\" in toolCalls[0] must be one of"
                        + " [ALLOWED, APPROVED, DENIED, REJECTED, BLOCKED_BY_GUARDRAIL, APPROVAL_REQUIRED], but was: approval_required",
                "{'version':1,'suspendedMethodKey':'k','suspensionId':'p','toolCalls':[{'status':'APPROVAL_REQUIRED'}]}"
                        + "|\"toolExecutionRequest\" is missing in toolCalls[0]",
                "{'version':1,'suspendedMethodKey':'k','suspensionId':'p','toolCalls':[{'name':'t'"
                        + ",'status':'APPROVAL_REQUIRED'}]}"
                        + "|unknown field \"name\" in toolCalls[0]",
                "{'version':1,'suspendedMethodKey':'k','suspensionId':'p','toolCalls':[{'toolExecutionRequest':'t'"
                        + ",'status':'APPROVAL_REQUIRED'}]}"
                        + "|toolCalls[0].toolExecutionRequest must be a JSON object, but was a string",
                "{'version':1,'suspendedMethodKey':'k','suspensionId':'p','toolCalls':[{'toolExecutionRequest':{'name':'t','x':1}"
                        + ",'status':'APPROVAL_REQUIRED'}]}"
                        + "|unknown field \"x\" in toolCalls[0].toolExecutionRequest",
                "{'version':1,'suspendedMethodKey':'k','suspensionId':'p','toolCalls':[{'toolExecutionRequest':{'name':'t','arguments':{}}"
                        + ",'status':'ALLOWED'}]}"
                        + "|\"arguments\" in toolCalls[0].toolExecutionRequest must be a string, but was a JSON object",
                "{'version':1,'suspendedMethodKey':'k','suspensionId':'p','toolCalls':[{'toolExecutionRequest':{'id':1,'name':'t'}"
                        + ",'status':'ALLOWED'}]}"
                        + "|\"id\" in toolCalls[0].toolExecutionRequest must be a string, but was a number",
                "{'version':1,'suspendedMethodKey':'k','suspensionId':'p','toolCalls':[{'toolExecutionRequest':{'name':true}"
                        + ",'status':'ALLOWED'}]}"
                        + "|\"name\" in toolCalls[0].toolExecutionRequest must be a string, but was a boolean",
                "{'version':1,'suspendedMethodKey':'k','suspensionId':'p','toolCalls':[{'toolExecutionRequest':{'name':'t'}"
                        + ",'status':'APPROVAL_REQUIRED'},{'toolExecutionRequest':{'name':'t'},'status':'DENIED'}]}"
                        + "|toolCalls[1]: toolResultText cannot be null or blank when status is DENIED",
                "{'version':1,'suspendedMethodKey':'k','suspensionId':'p','toolCalls':[{'toolExecutionRequest':{'name':'t'}"
                        + ",'status':'ALLOWED','approvalRequiredReason':'r'}]}"
                        + "|toolCalls[0]: approvalRequiredReason must be left out when status is ALLOWED",
                "{'version':1,'suspendedMethodKey':'k','suspensionId':'p','toolCalls':[{'toolExecutionRequest':{'name':'t'}"
                        + ",'status':'APPROVAL_REQUIRED','toolResultText':'r'}]}"
                        + "|toolCalls[0]: toolResultText must be left out when status is APPROVAL_REQUIRED",
            })
    void rejects_an_invalid_request(String json, String reason) {
        assertThatThrownBy(() -> ToolApprovalRequest.fromJson(json.replace('\'', '"')))
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("Invalid tool approval request: " + reason);
    }
}
