package dev.langchain4j.model.googleai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/**
 * TEMPORARY probe, not a real test. It never fails: every case catches everything and records a row.
 * It sends raw HTTP requests to the Gemini API to find out how strictly thought signatures are validated.
 * All results are printed at the end between the PROBE REPORT markers (lines "PROBE|" and "PARTS|"),
 * and also written to target/gemini-thought-signature-probe.txt.
 */
@EnabledIfEnvironmentVariable(named = "GOOGLE_AI_GEMINI_API_KEY", matches = ".+")
class GeminiThoughtSignatureProbeIT {

    private static final String API_KEY = System.getenv("GOOGLE_AI_GEMINI_API_KEY");
    private static final String BASE_URL = "https://generativelanguage.googleapis.com/v1beta/models/";
    private static final String SIG = "thoughtSignature";
    private static final String DUMMY_SIGNATURE = "skip_thought_signature_validator";

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final HttpClient HTTP =
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(30)).build();
    private static final List<String> REPORT = new ArrayList<>();
    private static int callCount = 0;

    private static final Model GEMINI_3 = new Model("gemini-3.8-flash", true);
    private static final Model GEMINI_2_5 = new Model("gemini-2.5-flash-lite", false);

    private static final String PARALLEL_PROMPT =
            "What's the weather in Paris and in Tokyo, and what time is it in Tokyo? Think first.";

    private static final String TOOLS_WEATHER_TIME =
            """
            [{"functionDeclarations":[
              {"name":"get_weather","description":"Gets the current weather in a city",
               "parameters":{"type":"object","properties":{"city":{"type":"string"}},"required":["city"]}},
              {"name":"get_time","description":"Gets the current local time in a city",
               "parameters":{"type":"object","properties":{"city":{"type":"string"}},"required":["city"]}}
            ]}]
            """;

    private static final String TOOLS_CAPITAL_WEATHER =
            """
            [{"functionDeclarations":[
              {"name":"get_capital","description":"Gets the capital city of a country",
               "parameters":{"type":"object","properties":{"country":{"type":"string"}},"required":["country"]}},
              {"name":"get_weather","description":"Gets the current weather in a city",
               "parameters":{"type":"object","properties":{"city":{"type":"string"}},"required":["city"]}}
            ]}]
            """;

    private static final String TOOLS_CODE = "[{\"codeExecution\":{}}]";

    private record Model(String name, boolean gemini3) {}

    private record Response(int status, String raw, JsonNode json) {}

    private record Variant(String id, UnaryOperator<ArrayNode> transform) {}

    /** Thrown by a variant when it cannot be applied to the step-1 response (it would be a no-op). */
    private static class NotApplicable extends RuntimeException {
        NotApplicable(String reason) {
            super(reason);
        }
    }

    @AfterAll
    static void printReport() {
        List<String> lines = new ArrayList<>();
        lines.add("===== GEMINI THOUGHT SIGNATURE PROBE BEGIN (api calls: " + callCount + ") =====");
        lines.addAll(REPORT);
        lines.add("===== GEMINI THOUGHT SIGNATURE PROBE END =====");
        lines.forEach(System.out::println);
        try {
            Path file = Path.of("target", "gemini-thought-signature-probe.txt");
            Files.createDirectories(file.getParent());
            Files.write(file, lines);
        } catch (Exception ignored) {
            // the stdout block is enough
        }
    }

    @Test
    void probe() {
        guarded("MATRIX-" + GEMINI_3.name(), GEMINI_3, () -> coreMatrix(GEMINI_3));
        guarded("MATRIX-" + GEMINI_2_5.name(), GEMINI_2_5, () -> coreMatrix(GEMINI_2_5));
        guarded("C13", GEMINI_3, () -> c13OldTurnHistory(GEMINI_3));
        guarded("C14", GEMINI_3, () -> c14Streaming(GEMINI_3));
        guarded("C15", GEMINI_3, () -> c15TextOnly(GEMINI_3));
        guarded("C16", GEMINI_3, () -> c16CodeExecution(GEMINI_3));
        guarded("C17", GEMINI_3, () -> c17Sequential(GEMINI_3));
    }

    // ---------------------------------------------------------------- cases

    /** C01-C12: one real parallel-call step 1, then one replay per variant. */
    private void coreMatrix(Model model) {
        ArrayNode history = contents(user(PARALLEL_PROMPT));
        JsonNode modelContent = step1("C00", model, TOOLS_WEATHER_TIME, history);

        List<Variant> variants = List.of(
                new Variant("C01", GeminiThoughtSignatureProbeIT::c01Exact),
                new Variant("C02", GeminiThoughtSignatureProbeIT::c02NoSignatureOnFirstCall),
                new Variant("C03", GeminiThoughtSignatureProbeIT::c03NoSignatures),
                new Variant("C04", GeminiThoughtSignatureProbeIT::c04JoinedOnFirstCall),
                new Variant("C05", GeminiThoughtSignatureProbeIT::c05DropThoughts),
                new Variant("C06", GeminiThoughtSignatureProbeIT::c06DropThoughtsMoveSignature),
                new Variant("C07", GeminiThoughtSignatureProbeIT::c07Reorder),
                new Variant("C08", GeminiThoughtSignatureProbeIT::c08SignatureOnAllCalls),
                new Variant("C09", p -> c09c10DummyOnFirstCall(p, DUMMY_SIGNATURE)),
                new Variant("C10", p -> c09c10DummyOnFirstCall(p, base64(DUMMY_SIGNATURE))),
                new Variant("C11", GeminiThoughtSignatureProbeIT::c11MergeText),
                new Variant("C12", GeminiThoughtSignatureProbeIT::c12ThoughtsAsPlainText));

        for (Variant variant : variants) {
            if (modelContent == null || !hasFunctionCall(parts(modelContent))) {
                record(variant.id(), model, "-", "SKIPPED", "no function call in step 1");
                continue;
            }
            guarded(variant.id(), model, () -> {
                ArrayNode variantParts = variant.transform().apply(parts(modelContent).deepCopy());
                ArrayNode replay = history.deepCopy();
                replay.add(modelContent(variantParts));
                replay.add(functionResponses(parts(modelContent)));
                send(variant.id(), model, TOOLS_WEATHER_TIME, replay);
            });
        }
    }

    /** C13: an OLD turn (before the latest user text message) has no signatures, the current turn is exact. */
    private void c13OldTurnHistory(Model model) {
        ArrayNode history = contents(user("What's the weather in Paris? Think first."));
        JsonNode model1 = step1("C13-turn1", model, TOOLS_WEATHER_TIME, history);
        if (model1 == null || !hasFunctionCall(parts(model1))) {
            record("C13", model, "-", "SKIPPED", "no function call in turn 1");
            return;
        }
        history.add(model1);
        history.add(functionResponses(parts(model1)));
        JsonNode model2 = step1("C13-turn1-answer", model, TOOLS_WEATHER_TIME, history);
        if (model2 == null) {
            record("C13", model, "-", "SKIPPED", "no answer to turn 1");
            return;
        }
        history.add(model2);
        history.add(user("Now what's the weather in Tokyo? Think first."));
        JsonNode model3 = step1("C13-turn2", model, TOOLS_WEATHER_TIME, history);
        if (model3 == null || !hasFunctionCall(parts(model3))) {
            record("C13", model, "-", "SKIPPED", "no function call in turn 2");
            return;
        }
        ArrayNode current = ofNodes(model3, functionResponses(parts(model3)));

        // a: old turn function-call signatures removed, current turn exact
        guarded("C13a", model, () -> {
            ArrayNode replay = history.deepCopy();
            stripSignaturesOfFunctionCalls(replay.get(1));
            replay.addAll(current);
            send("C13a-old-call-signatures-removed", model, TOOLS_WEATHER_TIME, replay);
        });
        // b: all signatures of the old turn removed (calls, thoughts and answer), current turn exact
        guarded("C13b", model, () -> {
            ArrayNode replay = history.deepCopy();
            stripAllSignatures(replay.get(1));
            stripAllSignatures(replay.get(3));
            replay.addAll(current);
            send("C13b-old-all-signatures-removed", model, TOOLS_WEATHER_TIME, replay);
        });
        // c: control, everything exact
        guarded("C13c", model, () -> {
            ArrayNode replay = history.deepCopy();
            replay.addAll(current);
            send("C13c-control-exact", model, TOOLS_WEATHER_TIME, replay);
        });
    }

    /** C14: streaming. Print per-chunk parts, then replay the assembled content in three ways. */
    private void c14Streaming(Model model) throws Exception {
        ArrayNode history = contents(user(PARALLEL_PROMPT));
        Response response = post(model, "streamGenerateContent?alt=sse", request(model, TOOLS_WEATHER_TIME, history));
        if (response.status() != 200) {
            record("C14-stream", model, String.valueOf(response.status()), "REJECTED", errorMessage(response));
            return;
        }
        ArrayNode all = MAPPER.createArrayNode();
        int chunkNumber = 0;
        for (String line : response.raw().split("\\R")) {
            if (!line.startsWith("data:")) {
                continue;
            }
            chunkNumber++;
            JsonNode chunk = MAPPER.readTree(line.substring("data:".length()).trim());
            ArrayNode chunkParts = parts(chunk.path("candidates").path(0).path("content"));
            describeParts("C14-chunk" + chunkNumber, model, chunkParts);
            chunkParts.forEach(part -> all.add(part.deepCopy()));
        }
        record("C14-stream", model, "200", "OK chunks=" + chunkNumber + " parts=" + kinds(all), "");
        if (!hasFunctionCall(all)) {
            record("C14", model, "-", "SKIPPED", "no function call in streamed response");
            return;
        }
        ObjectNode functionResponses = functionResponses(all);

        guarded("C14a", model, () -> {
            ArrayNode replay = history.deepCopy();
            replay.add(modelContent(all.deepCopy()));
            replay.add(functionResponses);
            send("C14a-concat-chunks-no-merge", model, TOOLS_WEATHER_TIME, replay);
        });
        guarded("C14b", model, () -> {
            ArrayNode replay = history.deepCopy();
            replay.add(modelContent(dropEmptyText(mergeConsecutiveText(all), true)));
            replay.add(functionResponses);
            send("C14b-merge-text-drop-all-empty", model, TOOLS_WEATHER_TIME, replay);
        });
        guarded("C14c", model, () -> {
            ArrayNode replay = history.deepCopy();
            replay.add(modelContent(dropEmptyText(mergeConsecutiveText(all), false)));
            replay.add(functionResponses);
            send("C14c-merge-text-keep-empty-with-signature", model, TOOLS_WEATHER_TIME, replay);
        });
    }

    /** C15: text-only answer with thoughts, then a second user turn with the last signature removed vs kept. */
    private void c15TextOnly(Model model) {
        ArrayNode history = contents(user("Explain in two sentences why the sky is blue. Think first."));
        JsonNode answer = step1("C15", model, null, history);
        if (answer == null || parts(answer).isEmpty()) {
            record("C15", model, "-", "SKIPPED", "no parts in step 1");
            return;
        }
        history.add(answer);
        history.add(user("Now explain in one sentence why sunsets are red."));
        List<Variant> variants = List.of(
                new Variant("C15a-last-signature-kept", GeminiThoughtSignatureProbeIT::c01Exact),
                new Variant("C15b-last-signature-removed", p -> {
                    JsonNode last = p.get(p.size() - 1);
                    if (!hasSignature(last)) {
                        throw new NotApplicable("last part has no signature");
                    }
                    strip(last);
                    return p;
                }),
                new Variant("C15c-all-signatures-removed", GeminiThoughtSignatureProbeIT::c03NoSignatures));
        for (Variant variant : variants) {
            guarded(variant.id(), model, () -> {
                ArrayNode replay = history.deepCopy();
                replay.set(1, modelContent(variant.transform().apply(parts(answer).deepCopy())));
                send(variant.id(), model, null, replay);
            });
        }
    }

    /** C16: code execution. Next turn with the exact content vs without executableCode/codeExecutionResult parts. */
    private void c16CodeExecution(Model model) {
        ArrayNode history = contents(user("Compute the sum of the first 50 primes with code."));
        JsonNode answer = step1("C16", model, TOOLS_CODE, history);
        if (answer == null || parts(answer).isEmpty()) {
            record("C16", model, "-", "SKIPPED", "no parts in step 1");
            return;
        }
        history.add(answer);
        history.add(user("Now compute the sum of the first 20 primes."));
        List<Variant> variants = List.of(
                new Variant("C16a-exact", GeminiThoughtSignatureProbeIT::c01Exact),
                new Variant("C16b-code-parts-removed", p -> {
                    ArrayNode out = MAPPER.createArrayNode();
                    p.forEach(part -> {
                        if (!part.has("executableCode") && !part.has("codeExecutionResult")) {
                            out.add(part);
                        }
                    });
                    if (out.size() == p.size()) {
                        throw new NotApplicable("no executableCode/codeExecutionResult parts");
                    }
                    return out;
                }));
        for (Variant variant : variants) {
            guarded(variant.id(), model, () -> {
                ArrayNode replay = history.deepCopy();
                replay.set(1, modelContent(variant.transform().apply(parts(answer).deepCopy())));
                send(variant.id(), model, TOOLS_CODE, replay);
            });
        }
    }

    /** C17: sequential calls inside one turn: step 2 needs the result of step 1. Both steps are of the current turn. */
    private void c17Sequential(Model model) {
        ArrayNode history = contents(
                user("Use get_capital to find the capital of France, then use get_weather for that city. Think first."));
        JsonNode model1 = step1("C17-step1", model, TOOLS_CAPITAL_WEATHER, history);
        if (model1 == null || !hasFunctionCall(parts(model1))) {
            record("C17", model, "-", "SKIPPED", "no function call in step 1");
            return;
        }
        history.add(model1);
        history.add(functionResponses(parts(model1)));
        JsonNode model2 = step1("C17-step2", model, TOOLS_CAPITAL_WEATHER, history);
        if (model2 == null || !hasFunctionCall(parts(model2))) {
            record("C17", model, "-", "SKIPPED", "no function call in step 2");
            return;
        }
        history.add(model2);
        history.add(functionResponses(parts(model2)));

        guarded("C17a", model, () -> send("C17a-exact", model, TOOLS_CAPITAL_WEATHER, history));
        guarded("C17b", model, () -> {
            requireCallSignature(parts(model1));
            ArrayNode replay = history.deepCopy();
            stripSignaturesOfFunctionCalls(replay.get(1));
            send("C17b-step1-call-signature-removed", model, TOOLS_CAPITAL_WEATHER, replay);
        });
        guarded("C17c", model, () -> {
            requireCallSignature(parts(model2));
            ArrayNode replay = history.deepCopy();
            stripSignaturesOfFunctionCalls(replay.get(3));
            send("C17c-step2-call-signature-removed", model, TOOLS_CAPITAL_WEATHER, replay);
        });
    }

    // ---------------------------------------------------------------- variants (C01-C12)

    private static ArrayNode c01Exact(ArrayNode parts) {
        return parts;
    }

    private static ArrayNode c02NoSignatureOnFirstCall(ArrayNode parts) {
        JsonNode first = firstCall(parts);
        if (!hasSignature(first)) {
            throw new NotApplicable("first call has no signature in step 1");
        }
        strip(first);
        return parts;
    }

    private static ArrayNode c03NoSignatures(ArrayNode parts) {
        if (signatures(parts).isEmpty()) {
            throw new NotApplicable("no signature in step 1");
        }
        parts.forEach(GeminiThoughtSignatureProbeIT::strip);
        return parts;
    }

    private static ArrayNode c04JoinedOnFirstCall(ArrayNode parts) {
        List<String> signatures = signatures(parts);
        if (signatures.isEmpty()) {
            throw new NotApplicable("no signature in step 1");
        }
        parts.forEach(GeminiThoughtSignatureProbeIT::strip);
        ((ObjectNode) firstCall(parts)).put(SIG, String.join("\n\n", signatures));
        return parts;
    }

    private static ArrayNode c05DropThoughts(ArrayNode parts) {
        ArrayNode out = MAPPER.createArrayNode();
        parts.forEach(part -> {
            if (!isThought(part)) {
                out.add(part);
            }
        });
        if (out.size() == parts.size()) {
            throw new NotApplicable("no thought parts in step 1");
        }
        return out;
    }

    private static ArrayNode c06DropThoughtsMoveSignature(ArrayNode parts) {
        ArrayNode out = MAPPER.createArrayNode();
        String pending = null;
        boolean moved = false;
        for (JsonNode part : parts) {
            if (isThought(part)) {
                if (hasSignature(part)) {
                    pending = part.get(SIG).asText();
                }
                continue;
            }
            if (pending != null && !hasSignature(part)) {
                ((ObjectNode) part).put(SIG, pending);
                moved = true;
            }
            pending = null;
            out.add(part);
        }
        if (!moved) {
            throw new NotApplicable("no thought part with a signature followed by an unsigned part");
        }
        return out;
    }

    private static ArrayNode c07Reorder(ArrayNode parts) {
        ArrayNode out = MAPPER.createArrayNode();
        parts.forEach(part -> {
            if (isThought(part)) {
                out.add(part);
            }
        });
        parts.forEach(part -> {
            if (!isThought(part) && !part.has("functionCall")) {
                out.add(part);
            }
        });
        parts.forEach(part -> {
            if (!isThought(part) && part.has("functionCall")) {
                out.add(part);
            }
        });
        if (out.equals(parts)) {
            throw new NotApplicable("parts already in order thoughts, text, calls");
        }
        return out;
    }

    private static ArrayNode c08SignatureOnAllCalls(ArrayNode parts) {
        JsonNode first = firstCall(parts);
        if (!hasSignature(first)) {
            throw new NotApplicable("first call has no signature in step 1");
        }
        int calls = 0;
        for (JsonNode part : parts) {
            if (part.has("functionCall")) {
                calls++;
                ((ObjectNode) part).put(SIG, first.get(SIG).asText());
            }
        }
        if (calls < 2) {
            throw new NotApplicable("only one function call in step 1");
        }
        return parts;
    }

    private static ArrayNode c09c10DummyOnFirstCall(ArrayNode parts, String value) {
        ((ObjectNode) firstCall(parts)).put(SIG, value);
        return parts;
    }

    private static ArrayNode c11MergeText(ArrayNode parts) {
        ArrayNode out = MAPPER.createArrayNode();
        ObjectNode target = null;
        StringBuilder text = new StringBuilder();
        int merged = 0;
        for (JsonNode part : parts) {
            if (isPlainText(part)) {
                merged++;
                text.append(part.get("text").asText());
                if (target == null) {
                    target = (ObjectNode) part;
                    out.add(part);
                }
                continue; // later text parts and their signatures are dropped
            }
            out.add(part);
        }
        if (merged < 2) {
            throw new NotApplicable("fewer than 2 text parts in step 1");
        }
        target.put("text", text.toString());
        return out;
    }

    private static ArrayNode c12ThoughtsAsPlainText(ArrayNode parts) {
        boolean found = false;
        for (JsonNode part : parts) {
            if (isThought(part)) {
                ((ObjectNode) part).remove("thought");
                found = true;
            }
        }
        if (!found) {
            throw new NotApplicable("no thought parts in step 1");
        }
        return parts;
    }

    // ---------------------------------------------------------------- streaming helpers

    /** Merges consecutive text parts with the same thought flag; the last signature of a merged group is kept. */
    private static ArrayNode mergeConsecutiveText(ArrayNode parts) {
        ArrayNode out = MAPPER.createArrayNode();
        ObjectNode current = null;
        for (JsonNode part : parts) {
            ObjectNode copy = part.deepCopy();
            boolean text = copy.has("text") && !copy.has("functionCall");
            if (text && current != null && isThought(current) == isThought(copy)) {
                current.put("text", current.get("text").asText() + copy.get("text").asText());
                if (hasSignature(copy)) {
                    current.put(SIG, copy.get(SIG).asText());
                }
                continue;
            }
            out.add(copy);
            current = text ? copy : null;
        }
        return out;
    }

    private static ArrayNode dropEmptyText(ArrayNode parts, boolean evenWithSignature) {
        ArrayNode out = MAPPER.createArrayNode();
        for (JsonNode part : parts) {
            boolean emptyText = part.has("text") && part.get("text").asText().isEmpty();
            if (emptyText && (evenWithSignature || !hasSignature(part))) {
                continue;
            }
            out.add(part);
        }
        return out;
    }

    // ---------------------------------------------------------------- probing

    /** Sends a real step-1 style request, records a row, prints the parts, and returns the model content (or null). */
    private JsonNode step1(String id, Model model, String tools, ArrayNode history) {
        Response response = post(model, "generateContent", request(model, tools, history));
        if (response.status() != 200) {
            record(id, model, String.valueOf(response.status()), "REJECTED", errorMessage(response));
            return null;
        }
        JsonNode content = response.json().path("candidates").path(0).path("content");
        ArrayNode parts = parts(content);
        describeParts(id, model, parts);
        List<String> signatures = signatures(parts);
        String note = signatures.isEmpty() ? "no signature in step 1" : signatures.size() + " signature(s)";
        record(id, model, "200", "OK " + note + " parts=" + kinds(parts), "");
        if (parts.isEmpty()) {
            return null;
        }
        return modelContent(parts.deepCopy());
    }

    private void send(String id, Model model, String tools, ArrayNode contents) {
        Response response = post(model, "generateContent", request(model, tools, contents));
        if (response.status() == 200) {
            ArrayNode parts = parts(response.json().path("candidates").path(0).path("content"));
            record(id, model, "200", "OK parts=" + kinds(parts), "");
        } else {
            record(id, model, String.valueOf(response.status()), "REJECTED", errorMessage(response));
        }
    }

    private static ObjectNode request(Model model, String tools, ArrayNode contents) {
        ObjectNode request = MAPPER.createObjectNode();
        request.set("contents", contents);
        if (tools != null) {
            request.set("tools", readTree(tools));
        }
        ObjectNode thinking = request.putObject("generationConfig").putObject("thinkingConfig");
        thinking.put("includeThoughts", true);
        if (!model.gemini3()) {
            thinking.put("thinkingBudget", -1); // dynamic thinking, so that Gemini 2.5 produces thoughts
        }
        return request;
    }

    private static Response post(Model model, String methodAndQuery, ObjectNode request) {
        for (int attempt = 1; attempt <= 3; attempt++) {
            pause(1000);
            callCount++;
            Response response;
            try {
                HttpRequest httpRequest = HttpRequest.newBuilder(URI.create(BASE_URL + model.name() + ":" + methodAndQuery))
                        .timeout(Duration.ofSeconds(180))
                        .header("x-goog-api-key", API_KEY)
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(MAPPER.writeValueAsString(request)))
                        .build();
                HttpResponse<String> httpResponse = HTTP.send(httpRequest, HttpResponse.BodyHandlers.ofString());
                response = new Response(httpResponse.statusCode(), httpResponse.body(), parseOrNull(httpResponse.body()));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return new Response(-1, "interrupted", null);
            } catch (Exception e) {
                return new Response(-1, e.getClass().getSimpleName() + ": " + e.getMessage(), null);
            }
            boolean transientFailure = response.status() == 429 || response.status() == 503;
            if (!transientFailure || attempt == 3) {
                return response;
            }
            pause(10_000);
        }
        throw new IllegalStateException("unreachable");
    }

    // ---------------------------------------------------------------- reporting

    private static void record(String id, Model model, String status, String outcome, String error) {
        REPORT.add("PROBE|" + id + "|" + model.name() + "|" + status + "|" + outcome + "|" + oneLine(error, 300));
    }

    private static void describeParts(String id, Model model, ArrayNode parts) {
        for (int i = 0; i < parts.size(); i++) {
            JsonNode part = parts.get(i);
            String function = part.has("functionCall") ? part.get("functionCall").path("name").asText() : "";
            REPORT.add("PARTS|" + id + "|" + model.name() + "|" + i + "|" + kind(part) + "|sig=" + hasSignature(part)
                    + "|sigLen=" + (hasSignature(part) ? part.get(SIG).asText().length() : 0) + "|fn=" + function);
        }
    }

    private static String kinds(ArrayNode parts) {
        List<String> kinds = new ArrayList<>();
        parts.forEach(part -> kinds.add(kind(part) + (hasSignature(part) ? "*" : "")));
        return kinds.toString();
    }

    private static String kind(JsonNode part) {
        if (isThought(part)) {
            return "thought";
        }
        if (part.has("functionCall")) {
            return "functionCall";
        }
        if (part.has("executableCode")) {
            return "executableCode";
        }
        if (part.has("codeExecutionResult")) {
            return "codeExecutionResult";
        }
        if (part.has("text")) {
            return part.get("text").asText().isEmpty() ? "text(empty)" : "text";
        }
        Set<String> keys = new LinkedHashSet<>();
        part.fieldNames().forEachRemaining(keys::add);
        keys.remove(SIG);
        return "other:" + String.join("+", keys);
    }

    private static String errorMessage(Response response) {
        JsonNode message = response.json() == null ? null : response.json().path("error").path("message");
        String text = message != null && message.isTextual() ? message.asText() : response.raw();
        return text == null ? "" : text;
    }

    private static String oneLine(String text, int max) {
        String line = text == null ? "" : text.replaceAll("\\s+", " ").replace("|", "/").trim();
        if (API_KEY != null && !API_KEY.isBlank()) {
            line = line.replace(API_KEY, "***");
        }
        return line.length() <= max ? line : line.substring(0, max);
    }

    /** Runs a case body; never lets anything escape. */
    private static void guarded(String id, Model model, ThrowingRunnable body) {
        try {
            body.run();
        } catch (NotApplicable e) {
            record(id, model, "-", "SKIPPED", e.getMessage());
        } catch (Throwable e) {
            record(id, model, "-", "EXCEPTION " + e.getClass().getSimpleName(), String.valueOf(e.getMessage()));
        }
    }

    private interface ThrowingRunnable {
        void run() throws Exception;
    }

    // ---------------------------------------------------------------- JSON helpers

    private static ObjectNode user(String text) {
        ObjectNode content = MAPPER.createObjectNode().put("role", "user");
        content.putArray("parts").addObject().put("text", text);
        return content;
    }

    private static ObjectNode modelContent(ArrayNode parts) {
        ObjectNode content = MAPPER.createObjectNode().put("role", "model");
        content.set("parts", parts);
        return content;
    }

    /** One functionResponse part per functionCall, in the same order and with the same ids. */
    private static ObjectNode functionResponses(ArrayNode modelParts) {
        ObjectNode content = MAPPER.createObjectNode().put("role", "user");
        ArrayNode parts = content.putArray("parts");
        for (JsonNode part : modelParts) {
            if (!part.has("functionCall")) {
                continue;
            }
            JsonNode call = part.get("functionCall");
            String name = call.path("name").asText();
            ObjectNode functionResponse = parts.addObject().putObject("functionResponse");
            functionResponse.put("name", name);
            if (call.hasNonNull("id")) {
                functionResponse.put("id", call.get("id").asText());
            }
            ObjectNode result = functionResponse.putObject("response");
            switch (name) {
                case "get_weather" -> result.put("temperature_celsius", 18).put("condition", "cloudy");
                case "get_time" -> result.put("local_time", "14:05");
                case "get_capital" -> result.put("capital", "Paris");
                default -> result.put("result", "ok");
            }
        }
        return content;
    }

    private static ArrayNode contents(JsonNode... items) {
        return ofNodes(items);
    }

    private static ArrayNode ofNodes(JsonNode... items) {
        ArrayNode array = MAPPER.createArrayNode();
        for (JsonNode item : items) {
            array.add(item);
        }
        return array;
    }

    private static ArrayNode parts(JsonNode content) {
        JsonNode parts = content.path("parts");
        return parts.isArray() ? (ArrayNode) parts : MAPPER.createArrayNode();
    }

    private static boolean hasFunctionCall(ArrayNode parts) {
        return firstCall(parts) != null;
    }

    private static JsonNode firstCall(ArrayNode parts) {
        for (JsonNode part : parts) {
            if (part.has("functionCall")) {
                return part;
            }
        }
        return null;
    }

    private static boolean isThought(JsonNode part) {
        return part.path("thought").asBoolean(false);
    }

    /** A text part that is not a thought and not a function call. */
    private static boolean isPlainText(JsonNode part) {
        return part.has("text") && !isThought(part) && !part.has("functionCall");
    }

    private static boolean hasSignature(JsonNode part) {
        return part != null && part.hasNonNull(SIG) && !part.get(SIG).asText().isEmpty();
    }

    private static List<String> signatures(ArrayNode parts) {
        List<String> signatures = new ArrayList<>();
        parts.forEach(part -> {
            if (hasSignature(part)) {
                signatures.add(part.get(SIG).asText());
            }
        });
        return signatures;
    }

    private static void strip(JsonNode part) {
        ((ObjectNode) part).remove(SIG);
    }

    private static void stripAllSignatures(JsonNode content) {
        parts(content).forEach(GeminiThoughtSignatureProbeIT::strip);
    }

    private static void stripSignaturesOfFunctionCalls(JsonNode content) {
        parts(content).forEach(part -> {
            if (part.has("functionCall")) {
                strip(part);
            }
        });
    }

    private static void requireCallSignature(ArrayNode parts) {
        if (!hasSignature(firstCall(parts))) {
            throw new NotApplicable("first call has no signature");
        }
    }

    private static String base64(String value) {
        return Base64.getEncoder().encodeToString(value.getBytes(StandardCharsets.UTF_8));
    }

    private static JsonNode readTree(String json) {
        try {
            return MAPPER.readTree(json);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static JsonNode parseOrNull(String json) {
        try {
            return MAPPER.readTree(json);
        } catch (Exception e) {
            return null;
        }
    }

    private static void pause(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
