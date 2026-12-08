package dev.langchain4j.service.tool.policy;

import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.internal.Json;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/**
 * Writes and reads {@link ToolApprovalRequest} as JSON. The JSON is built from plain maps and lists, so any
 * {@link Json} codec can write it, and it is read back strictly, because it comes from outside.
 */
final class ToolApprovalRequestJson {

    static final int VERSION = 1;

    private static final String VERSION_FIELD = "version";
    private static final String SUSPENDED_METHOD_KEY = "suspendedMethodKey";
    private static final String SUSPENSION_ID = "suspensionId";
    private static final String TOOL_CALLS = "toolCalls";
    private static final String ID = "id";
    private static final String NAME = "name";
    private static final String ARGUMENTS = "arguments";
    private static final String OUTCOME = "outcome";
    private static final String RESULT_TEXT = "resultText";
    private static final String APPROVAL_REASON = "approvalReason";
    private static final String TOOL_SOURCE = "toolSource";

    private static final Set<String> REQUEST_FIELDS = Set.of(VERSION_FIELD, SUSPENDED_METHOD_KEY, SUSPENSION_ID, TOOL_CALLS);
    private static final Set<String> TOOL_CALL_FIELDS =
            Set.of(ID, NAME, ARGUMENTS, OUTCOME, RESULT_TEXT, APPROVAL_REASON, TOOL_SOURCE);

    private ToolApprovalRequestJson() {}

    static String toJson(ToolApprovalRequest request) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put(VERSION_FIELD, VERSION);
        map.put(SUSPENDED_METHOD_KEY, request.suspendedMethodKey());
        map.put(SUSPENSION_ID, request.suspensionId());
        List<Map<String, Object>> toolCalls = new ArrayList<>();
        for (ToolCallWithStatus toolCall : request.toolCalls()) {
            toolCalls.add(toMap(toolCall));
        }
        map.put(TOOL_CALLS, toolCalls);
        return Json.toJson(map);
    }

    private static Map<String, Object> toMap(ToolCallWithStatus toolCall) {
        ToolExecutionRequest toolExecutionRequest = toolCall.toolExecutionRequest();
        Map<String, Object> map = new LinkedHashMap<>();
        putIfNotNull(map, ID, toolExecutionRequest.id());
        putIfNotNull(map, NAME, toolExecutionRequest.name());
        putIfNotNull(map, ARGUMENTS, toolExecutionRequest.arguments());
        map.put(OUTCOME, toolCall.status().name());
        if (toolCall instanceof DecidedToolCall decided) {
            putIfNotNull(map, RESULT_TEXT, decided.toolResultText());
        } else if (toolCall instanceof PendingToolCall pending) {
            putIfNotNull(map, APPROVAL_REASON, pending.approvalRequiredReason());
        }
        putIfNotNull(map, TOOL_SOURCE, ToolApprovalMarker.toolSourceOf(toolCall));
        return map;
    }

    private static void putIfNotNull(Map<String, Object> map, String key, @Nullable Object value) {
        if (value != null) {
            map.put(key, value);
        }
    }

    static ToolApprovalRequest fromJson(String json) {
        ensureNotNull(json, "json");
        Object parsed;
        try {
            parsed = Json.fromJson(json, Object.class);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("Invalid tool approval request: not valid JSON", e);
        }
        Map<?, ?> map = object(parsed, "the request");
        checkVersion(map);
        checkFields(map, REQUEST_FIELDS, "the request");

        String suspendedMethodKey = requiredString(map, SUSPENDED_METHOD_KEY, "the request");
        String suspensionId = requiredString(map, SUSPENSION_ID, "the request");
        List<?> toolCallsJson = requiredList(map, TOOL_CALLS, "the request");
        List<ToolCallWithStatus> toolCalls = new ArrayList<>(toolCallsJson.size());
        for (int i = 0; i < toolCallsJson.size(); i++) {
            toolCalls.add(toolCall(toolCallsJson.get(i), "toolCalls[" + i + "]"));
        }
        if (!toolCalls.isEmpty() && toolCalls.stream().noneMatch(PendingToolCall.class::isInstance)) {
            throw invalid("toolCalls must contain at least one call whose outcome is APPROVAL_REQUIRED");
        }
        try {
            return ToolApprovalRequest.builder()
                    .suspendedMethodKey(suspendedMethodKey)
                    .suspensionId(suspensionId)
                    .toolCalls(toolCalls)
                    .build();
        } catch (IllegalArgumentException e) {
            throw invalid(e.getMessage());
        }
    }

    private static void checkVersion(Map<?, ?> map) {
        Object version = map.get(VERSION_FIELD);
        if (version == null) {
            throw invalid("\"version\" is missing");
        }
        // a JSON codec can read the number as any Number type
        if (!(version instanceof Number number) || number.doubleValue() != Math.rint(number.doubleValue())) {
            Object shown = version instanceof Number ? version : typeOf(version);
            throw invalid("\"version\" must be an integer, but was " + shown);
        }
        if (((Number) version).longValue() != VERSION) {
            throw invalid("version " + version + " is not supported; this version of LangChain4j reads version "
                    + VERSION + ". A newer LangChain4j version probably wrote it.");
        }
    }

    private static ToolCallWithStatus toolCall(Object json, String where) {
        Map<?, ?> map = object(json, where);
        checkFields(map, TOOL_CALL_FIELDS, where);
        ToolExecutionRequest toolExecutionRequest = ToolExecutionRequest.builder()
                .id(optionalString(map, ID, where))
                .name(optionalString(map, NAME, where))
                .arguments(optionalString(map, ARGUMENTS, where))
                .build();
        ToolCallWithStatus.Status status = status(requiredString(map, OUTCOME, where), where);
        String toolResultText = optionalString(map, RESULT_TEXT, where);
        String approvalRequiredReason = optionalString(map, APPROVAL_REASON, where);
        String toolSource = optionalString(map, TOOL_SOURCE, where);
        try {
            if (status == ToolCallWithStatus.Status.APPROVAL_REQUIRED) {
                if (toolResultText != null) {
                    throw new IllegalArgumentException("resultText must be left out when outcome is " + status);
                }
                return PendingToolCall.builder()
                        .toolExecutionRequest(toolExecutionRequest)
                        .approvalRequiredReason(approvalRequiredReason)
                        .toolSource(toolSource)
                        .build();
            }
            if (approvalRequiredReason != null) {
                throw new IllegalArgumentException("approvalReason must be left out when outcome is " + status);
            }
            return DecidedToolCall.builder()
                    .toolExecutionRequest(toolExecutionRequest)
                    .status(status)
                    .toolResultText(toolResultText)
                    .toolSource(toolSource)
                    .build();
        } catch (IllegalArgumentException e) {
            throw invalid(where + ": " + e.getMessage());
        }
    }

    private static ToolCallWithStatus.Status status(String value, String where) {
        for (ToolCallWithStatus.Status status : ToolCallWithStatus.Status.values()) {
            if (status.name().equals(value)) {
                return status;
            }
        }
        throw invalid("\"outcome\" in " + where + " must be one of "
                + Arrays.toString(ToolCallWithStatus.Status.values()) + ", but was: " + value);
    }

    private static Map<?, ?> object(@Nullable Object json, String where) {
        if (json instanceof Map<?, ?> map) {
            return map;
        }
        throw invalid(where + " must be a JSON object, but was " + typeOf(json));
    }

    private static void checkFields(Map<?, ?> map, Set<String> knownFields, String where) {
        for (Object field : map.keySet()) {
            if (!knownFields.contains(field)) {
                throw invalid("unknown field \"" + field + "\" in " + where);
            }
        }
    }

    private static String requiredString(Map<?, ?> map, String field, String where) {
        String value = optionalString(map, field, where);
        if (value == null) {
            throw invalid("\"" + field + "\" is missing in " + where);
        }
        return value;
    }

    private static @Nullable String optionalString(Map<?, ?> map, String field, String where) {
        Object value = map.get(field);
        if (value == null || value instanceof String) {
            return (String) value;
        }
        throw invalid("\"" + field + "\" in " + where + " must be a string, but was " + typeOf(value));
    }

    private static List<?> requiredList(Map<?, ?> map, String field, String where) {
        Object value = map.get(field);
        if (value == null) {
            throw invalid("\"" + field + "\" is missing in " + where);
        }
        if (value instanceof List<?> list) {
            return list;
        }
        throw invalid("\"" + field + "\" in " + where + " must be a JSON array, but was " + typeOf(value));
    }

    private static String typeOf(@Nullable Object value) {
        if (value == null) {
            return "null";
        } else if (value instanceof Map) {
            return "a JSON object";
        } else if (value instanceof List) {
            return "a JSON array";
        } else if (value instanceof String) {
            return "a string";
        } else if (value instanceof Number) {
            return "a number";
        } else if (value instanceof Boolean) {
            return "a boolean";
        }
        return value.getClass().getSimpleName();
    }

    private static IllegalArgumentException invalid(String reason) {
        return new IllegalArgumentException("Invalid tool approval request: " + reason);
    }
}
