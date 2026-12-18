package dev.langchain4j.guardrails;

import static dev.langchain4j.internal.JsonParsingUtils.extractAndParseJson;
import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.guardrail.OutputGuardrail;
import dev.langchain4j.guardrail.OutputGuardrailResult;
import dev.langchain4j.internal.JsonParsingUtils;
import java.lang.reflect.Type;
import java.util.List;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * An {@link OutputGuardrail} that will check whether or not a response can be successfully deserialized to an object
 * of type {@code T} from JSON
 * <p>
 *     If deserialization fails, the LLM will be reprompted with {@link #getInvalidJsonReprompt(AiMessage, String)}, which
 *     defaults to {@link #DEFAULT_REPROMPT_PROMPT}.
 * </p>
 * <p>
 *     When the response is already clean JSON, the result is a plain {@code SUCCESS} carrying the deserialized
 *     object, not a rewritten output: a rewrite would prevent any guardrail later in the chain from reprompting.
 * </p>
 * <p>
 *     After a successful deserialization, {@link #validateObject(Object)} can check the object itself, for example
 *     its constraints. If it reports problems, the LLM is reprompted with
 *     {@link #getInvalidObjectReprompt(AiMessage, String, List)}, which lists them. By default it reports none; see
 *     {@link BeanValidatingJsonExtractorOutputGuardrail} for a subclass that runs Bean Validation.
 * </p>
 * <p>
 *     Deserialization uses a plain Jackson {@link ObjectMapper} with its default settings. A
 *     guardrail exists to reject output that does not fit the expected shape, so it deliberately
 *     does not use LangChain4j's own JSON codec, which is more forgiving: that codec reads private
 *     fields without setters, accepts enum constants case-insensitively, and parses dates an LLM
 *     has written in a field-wise form. Output this guardrail rejects should stay rejected.
 * </p>
 * <p>
 *     One consequence is that this guardrail always uses Jackson 2, and is the one part of
 *     LangChain4j that the {@code langchain4j-jackson3} opt-in does not switch over.
 * </p>
 *
 * @param <T> The type of object that the class should deserialize from JSON
 */
public class JsonExtractorOutputGuardrail<T> implements OutputGuardrail {
    /**
     * The default message to use when reprompting
     */
    public static final String DEFAULT_REPROMPT_MESSAGE = "Invalid JSON";

    /**
     * The default prompt to append to the LLM during a reprompt
     */
    public static final String DEFAULT_REPROMPT_PROMPT =
            "Make sure you return a valid JSON object following the specified format";

    /**
     * The default message to use when reprompting because the deserialized object has problems
     */
    public static final String DEFAULT_INVALID_OBJECT_MESSAGE = "Invalid JSON object";

    /**
     * The default prompt to append to the LLM, followed by one line per problem, when reprompting because the
     * deserialized object has problems
     */
    public static final String DEFAULT_INVALID_OBJECT_REPROMPT_PROMPT =
            "Fix the following problems and return the whole JSON object again:";

    private static final Logger LOGGER = LoggerFactory.getLogger(JsonExtractorOutputGuardrail.class);
    private final ObjectMapper objectMapper;
    private final Class<T> outputClass;
    private final Type reflectedType;

    /**
     * Creates a guardrail that checks the LLM response can be deserialized into the given class,
     * using a plain Jackson {@link ObjectMapper} with its default settings.
     */
    public JsonExtractorOutputGuardrail(Class<T> outputClass) {
        this.objectMapper = new ObjectMapper();
        this.outputClass = ensureNotNull(outputClass, "outputClass");
        this.reflectedType = null;
    }

    /**
     * Creates a guardrail that checks the LLM response can be deserialized into the given type,
     * using a plain Jackson {@link ObjectMapper} with its default settings. Use it for generic types
     * such as {@code List<Foo>}, obtained for example with
     * {@code new TypeReference<List<Foo>>() {}.getType()}.
     */
    public JsonExtractorOutputGuardrail(Type outputType) {
        this.objectMapper = new ObjectMapper();
        this.outputClass = null;
        this.reflectedType = ensureNotNull(outputType, "outputType");
    }

    private T parse(String text) throws Exception {
        if (outputClass != null) {
            return objectMapper.readValue(text, outputClass);
        }
        return objectMapper.readValue(text, objectMapper.constructType(reflectedType));
    }

    @Override
    public OutputGuardrailResult validate(AiMessage responseFromLLM) {
        var llmResponse = ensureNotNull(responseFromLLM, "responseFromLLM").text();
        LOGGER.debug("LLM output: {}", llmResponse);

        Optional<JsonParsingUtils.ParsedJson<T>> parsed = deserialize(llmResponse);
        if (parsed.isEmpty()) {
            return invokeInvalidJson(responseFromLLM, llmResponse);
        }
        JsonParsingUtils.ParsedJson<T> r = parsed.get();

        List<String> problems = validateObject(r.value());
        if (problems != null && !problems.isEmpty()) {
            return invokeInvalidObject(responseFromLLM, r.json(), problems);
        }

        return r.json().equals(llmResponse) ? successWithResult(r.value()) : successWith(r.json(), r.value());
    }

    /**
     * Checks the object deserialized from the response, after deserialization succeeded.
     * <p>
     *     Override it to check what deserialization can't, such as constraints on the values. Each returned problem
     *     should be one short line that tells the LLM what to fix, for example {@code "age: must be greater than or
     *     equal to 0"}.
     * </p>
     *
     * @param value the deserialized object; can be {@code null} if the response was the JSON literal {@code null}
     * @return the problems found, or an empty list (the default) if the object is valid
     * @since 1.25.0
     */
    protected List<String> validateObject(@SuppressWarnings("unused") T value) {
        return List.of();
    }

    /**
     * Called when {@link #validateObject(Object)} reports problems. Reprompts the LLM with
     * {@link #getInvalidObjectMessage(AiMessage, String, List)} and
     * {@link #getInvalidObjectReprompt(AiMessage, String, List)}.
     *
     * @param aiMessage the AI message whose object has problems
     * @param json      the JSON that was deserialized
     * @param problems  the problems reported by {@link #validateObject(Object)}, never empty
     * @return the result of this guardrail
     * @since 1.25.0
     */
    protected OutputGuardrailResult invokeInvalidObject(AiMessage aiMessage, String json, List<String> problems) {
        LOGGER.debug(
                "Found invalid JSON object for aiMessage = {}, json = {}, problems = {}", aiMessage, json, problems);
        return reprompt(
                getInvalidObjectMessage(aiMessage, json, problems),
                getInvalidObjectReprompt(aiMessage, json, problems));
    }

    /**
     * Generates the failure message when the deserialized object has problems.
     *
     * @param aiMessage the AI message whose object has problems. This parameter is not used.
     * @param json      the JSON that was deserialized. This parameter is not used.
     * @param problems  the problems reported by {@link #validateObject(Object)}
     * @return {@link #DEFAULT_INVALID_OBJECT_MESSAGE} followed by the problems
     * @since 1.25.0
     */
    protected String getInvalidObjectMessage(
            @SuppressWarnings("unused") AiMessage aiMessage,
            @SuppressWarnings("unused") String json,
            List<String> problems) {
        return DEFAULT_INVALID_OBJECT_MESSAGE + ": " + String.join("; ", problems);
    }

    /**
     * Generates the reprompt when the deserialized object has problems.
     * <p>
     *     This message is appended to the user message from the previous request.
     * </p>
     *
     * @param aiMessage the AI message whose object has problems. This parameter is not used.
     * @param json      the JSON that was deserialized. This parameter is not used.
     * @param problems  the problems reported by {@link #validateObject(Object)}
     * @return {@link #DEFAULT_INVALID_OBJECT_REPROMPT_PROMPT} followed by one line per problem
     * @since 1.25.0
     */
    protected String getInvalidObjectReprompt(
            @SuppressWarnings("unused") AiMessage aiMessage,
            @SuppressWarnings("unused") String json,
            List<String> problems) {
        return DEFAULT_INVALID_OBJECT_REPROMPT_PROMPT + "\n" + String.join("\n", problems);
    }

    protected OutputGuardrailResult invokeInvalidJson(AiMessage aiMessage, String json) {
        LOGGER.debug("Found invalid JSON for aiMessage = {} and json = {}", aiMessage, json);
        return reprompt(getInvalidJsonMessage(aiMessage, json), getInvalidJsonReprompt(aiMessage, json));
    }

    /**
     * Generates a message indicating that the provided JSON is invalid.
     *
     * @param aiMessage the AI message associated with the invalid JSON. This parameter is not used.
     * @param json the JSON that failed validation. This parameter is not used.
     * @return a default message indicating that the JSON is invalid.
     */
    protected String getInvalidJsonMessage(
            @SuppressWarnings("unused") AiMessage aiMessage, @SuppressWarnings("unused") String json) {
        return DEFAULT_REPROMPT_MESSAGE;
    }

    /**
     * Generates a reprompt message indicating that the provided JSON is invalid.
     * <p>
     *     This message is appended to the user message from the previous request.
     * </p>
     *
     * @param aiMessage the AI message associated with the invalid JSON. This parameter is not used.
     * @param json the JSON input that failed validation. This parameter is not used.
     * @return a reprompt message indicating that the JSON is invalid.
     */
    protected String getInvalidJsonReprompt(
            @SuppressWarnings("unused") AiMessage aiMessage, @SuppressWarnings("unused") String json) {
        return DEFAULT_REPROMPT_PROMPT;
    }

    /**
     * Tries to deserialize the provided LLM response string into an object of type T using a plain Jackson {@link ObjectMapper}.
     * If deserialization fails, an empty Optional is returned.
     *
     * @param llmResponse the JSON-formatted response string to be deserialized
     * @return an Optional containing the deserialized object if successful, or an empty Optional if deserialization fails
     */
    protected Optional<JsonParsingUtils.ParsedJson<T>> deserialize(String llmResponse) {
        try {
            return Optional.of(extractAndParseJson(llmResponse, this::parse));
        } catch (Exception e) {
            return Optional.empty();
        }
    }
}
