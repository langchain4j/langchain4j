package dev.langchain4j.service.tool.policy;

import static dev.langchain4j.service.tool.policy.PendingToolCall.Outcome.ALLOWED;
import static dev.langchain4j.service.tool.policy.PendingToolCall.Outcome.APPROVAL_REQUIRED;
import static dev.langchain4j.service.tool.policy.PendingToolCall.Outcome.BLOCKED_BY_GUARDRAIL;
import static dev.langchain4j.service.tool.policy.PendingToolCall.Outcome.DENIED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class ToolApprovalRequestJsonTest {

    private static final String METHOD_KEY = "com.example.Assistant#chat(java.lang.String,java.lang.String)";

    private static final ToolApprovalRequest REQUEST = ToolApprovalRequest.builder()
            .suspendedMethodKey(METHOD_KEY)
            .suspensionId("suspension-1")
            .toolCalls(List.of(
                    PendingToolCall.builder()
                            .toolExecutionRequest(ToolExecutionRequest.builder()
                                    .id("call_1")
                                    .name("balance")
                                    .arguments("{}")
                                    .build())
                            .outcome(ALLOWED)
                            .build(),
                    PendingToolCall.builder()
                            .toolExecutionRequest(ToolExecutionRequest.builder()
                                    .id("call_2")
                                    .name("transferMoney")
                                    .arguments("{\"toAccount\":\"Bob\",\"amount\":500}")
                                    .build())
                            .outcome(APPROVAL_REQUIRED)
                            .approvalReason("Moves money.")
                            .build(),
                    PendingToolCall.builder()
                            .toolExecutionRequest(ToolExecutionRequest.builder()
                                    .id("call_3")
                                    .name("deleteAccount")
                                    .arguments("{}")
                                    .build())
                            .outcome(DENIED)
                            .resultText("Deleting accounts is not allowed.")
                            .build(),
                    PendingToolCall.builder()
                            .toolExecutionRequest(ToolExecutionRequest.builder()
                                    .name("readFile")
                                    .build())
                            .outcome(BLOCKED_BY_GUARDRAIL)
                            .resultText("Path not allowed.")
                            .build(),
                    PendingToolCall.builder()
                            .toolExecutionRequest(ToolExecutionRequest.builder()
                                    .id("call_5")
                                    .name("closeCard")
                                    .arguments("{\"card\":\"1234\"}")
                                    .build())
                            .outcome(APPROVAL_REQUIRED)
                            .build()))
            .build();

    @Test
    void writes_version_1_format() {
        assertThat(REQUEST.toJson())
                .isEqualTo("{\"version\":1,"
                        + "\"suspendedMethodKey\":\"" + METHOD_KEY + "\","
                        + "\"suspensionId\":\"suspension-1\","
                        + "\"toolCalls\":["
                        + "{\"id\":\"call_1\",\"name\":\"balance\",\"arguments\":\"{}\",\"outcome\":\"ALLOWED\"},"
                        + "{\"id\":\"call_2\",\"name\":\"transferMoney\","
                        + "\"arguments\":\"{\\\"toAccount\\\":\\\"Bob\\\",\\\"amount\\\":500}\","
                        + "\"outcome\":\"APPROVAL_REQUIRED\",\"approvalReason\":\"Moves money.\"},"
                        + "{\"id\":\"call_3\",\"name\":\"deleteAccount\",\"arguments\":\"{}\",\"outcome\":\"DENIED\","
                        + "\"resultText\":\"Deleting accounts is not allowed.\"},"
                        + "{\"name\":\"readFile\",\"outcome\":\"BLOCKED_BY_GUARDRAIL\","
                        + "\"resultText\":\"Path not allowed.\"},"
                        + "{\"id\":\"call_5\",\"name\":\"closeCard\",\"arguments\":\"{\\\"card\\\":\\\"1234\\\"}\","
                        + "\"outcome\":\"APPROVAL_REQUIRED\"}"
                        + "]}");
    }

    @Test
    void reads_what_it_writes() {
        ToolApprovalRequest read = ToolApprovalRequest.fromJson(REQUEST.toJson());

        assertThat(read).isEqualTo(REQUEST);
        assertThat(read.toolCallsToApprove()).containsExactlyElementsOf(REQUEST.toolCallsToApprove());
    }

    @Test
    void reads_version_1_written_by_hand() {
        String json =
                """
                {
                  "toolCalls": [
                    { "outcome": "APPROVAL_REQUIRED", "arguments": "{}", "name": "transferMoney", "id": "call_2" }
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
                                .outcome(APPROVAL_REQUIRED)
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
                "{'version':1,'suspendedMethodKey':' ','suspensionId':'p','toolCalls':[{'name':'t','outcome':'APPROVAL_REQUIRED'}]}"
                        + "|suspendedMethodKey cannot be null or blank",
                "{'version':1,'suspendedMethodKey':'k','suspensionId':'p','toolCalls':[{'name':'t','outcome':'ALLOWED'}]}"
                        + "|toolCalls must contain at least one call whose outcome is APPROVAL_REQUIRED",
                // a tool call
                "{'version':1,'suspendedMethodKey':'k','suspensionId':'p','toolCalls':['call']}"
                        + "|toolCalls[0] must be a JSON object, but was a string",
                "{'version':1,'suspendedMethodKey':'k','suspensionId':'p','toolCalls':[{'name':'t','outcome':'APPROVAL_REQUIRED','x':1}]}"
                        + "|unknown field \"x\" in toolCalls[0]",
                "{'version':1,'suspendedMethodKey':'k','suspensionId':'p','toolCalls':[{'name':'t'}]}"
                        + "|\"outcome\" is missing in toolCalls[0]",
                "{'version':1,'suspendedMethodKey':'k','suspensionId':'p','toolCalls':[{'name':'t','outcome':'approval_required'}]}"
                        + "|\"outcome\" in toolCalls[0] must be one of"
                        + " [ALLOWED, APPROVED, DENIED, BLOCKED_BY_GUARDRAIL, APPROVAL_REQUIRED], but was: approval_required",
                "{'version':1,'suspendedMethodKey':'k','suspensionId':'p','toolCalls':[{'name':'t','arguments':{},'outcome':'ALLOWED'}]}"
                        + "|\"arguments\" in toolCalls[0] must be a string, but was a JSON object",
                "{'version':1,'suspendedMethodKey':'k','suspensionId':'p','toolCalls':[{'id':1,'name':'t','outcome':'ALLOWED'}]}"
                        + "|\"id\" in toolCalls[0] must be a string, but was a number",
                "{'version':1,'suspendedMethodKey':'k','suspensionId':'p','toolCalls':[{'name':true,'outcome':'ALLOWED'}]}"
                        + "|\"name\" in toolCalls[0] must be a string, but was a boolean",
                "{'version':1,'suspendedMethodKey':'k','suspensionId':'p','toolCalls':[{'name':'t','outcome':'APPROVAL_REQUIRED'},"
                        + "{'name':'t','outcome':'DENIED'}]}"
                        + "|toolCalls[1]: resultText cannot be null or blank when outcome is DENIED",
                "{'version':1,'suspendedMethodKey':'k','suspensionId':'p','toolCalls':[{'name':'t','outcome':'ALLOWED',"
                        + "'approvalReason':'r'}]}"
                        + "|toolCalls[0]: approvalReason must be null when outcome is ALLOWED",
            })
    void rejects_an_invalid_request(String json, String reason) {
        assertThatThrownBy(() -> ToolApprovalRequest.fromJson(json.replace('\'', '"')))
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("Invalid tool approval request: " + reason);
    }
}
