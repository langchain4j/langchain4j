package dev.langchain4j.guardrails;

import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.guardrail.InputGuardrail;
import dev.langchain4j.guardrail.InputGuardrailResult;
import dev.langchain4j.guardrail.OutputGuardrail;
import dev.langchain4j.guardrail.OutputGuardrailResult;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * A guardrail that detects Personally Identifiable Information (PII) in messages using
 * regular expression patterns, addressing the
 * <a href="https://genai.owasp.org/llmrisk/llm06-sensitive-information-disclosure/">OWASP LLM06:
 * Sensitive Information Disclosure</a> category.
 * <p>
 * This guardrail can protect both input (user messages sent to the LLM) and output (LLM
 * responses). Because {@link InputGuardrail} and {@link OutputGuardrail} define conflicting
 * default methods, a single class cannot implement both interfaces directly. Instead, this
 * class provides typed views via {@link #asInputGuardrail()} and {@link #asOutputGuardrail()}.
 * </p>
 * <p>
 * The default pattern set detects the following PII types:
 * <ul>
 *   <li><b>Email addresses</b> — standard email format (user{@literal @}domain.tld)</li>
 *   <li><b>Phone numbers</b> — US formats (xxx-xxx-xxxx, (xxx) xxx-xxxx, +1xxxxxxxxxx) and
 *       international (+xx...)</li>
 *   <li><b>Social Security Numbers</b> — US SSN format (xxx-xx-xxxx)</li>
 *   <li><b>Credit card numbers</b> — 13-19 digit sequences with optional separators, validated
 *       with the Luhn algorithm to reduce false positives</li>
 *   <li><b>IP addresses</b> — IPv4 addresses, excluding private and localhost ranges
 *       (10.x.x.x, 172.16-31.x.x, 192.168.x.x, 127.x.x.x)</li>
 *   <li><b>US Passport numbers</b> — 9 alphanumeric characters</li>
 * </ul>
 * <p>
 * Two operating modes are supported via {@link PiiAction}:
 * <ul>
 *   <li>{@link PiiAction#BLOCK} (default) — produces a fatal failure, stopping the guardrail chain</li>
 *   <li>{@link PiiAction#ANONYMIZE} — for input, produces a success with a warning message noting
 *       PII was found (the guardrail cannot modify the input text); for output, triggers a reprompt
 *       asking the LLM to rephrase without PII</li>
 * </ul>
 * <p>
 * <b>Limitations.</b> Pattern-based detection cannot catch all forms of PII. Names, physical
 * addresses, and contextually sensitive information require NLP-based classifiers. For deeper
 * analysis, chain this guardrail with an LLM-based or NER-based PII detector that runs afterwards.
 * </p>
 *
 * @see PiiType
 * @see PiiAction
 */
public class PatternBasedPiiDetectionGuardrail {

    private static final Logger LOGGER = LoggerFactory.getLogger(PatternBasedPiiDetectionGuardrail.class);

    /**
     * The types of PII that this guardrail can detect.
     */
    public enum PiiType {
        /** Email addresses (user{@literal @}domain.tld) */
        EMAIL,
        /** Phone numbers in US and international formats */
        PHONE,
        /** US Social Security Numbers (xxx-xx-xxxx) */
        SSN,
        /** Credit card numbers (Visa, MasterCard, Amex, Discover) */
        CREDIT_CARD,
        /** IPv4 addresses, excluding private and localhost ranges */
        IP_ADDRESS,
        /** US Passport numbers (9 alphanumeric characters) */
        PASSPORT
    }

    /**
     * The action to take when PII is detected.
     */
    public enum PiiAction {
        /**
         * Block the message by producing a fatal failure. This is the default.
         */
        BLOCK,
        /**
         * For input: produce a success with a warning message (the guardrail cannot modify the
         * input text). For output: trigger a reprompt asking the LLM to rephrase without PII.
         */
        ANONYMIZE
    }

    private static final Map<PiiType, Pattern> DEFAULT_PATTERNS;

    static {
        Map<PiiType, Pattern> map = new EnumMap<>(PiiType.class);

        // Email: simplified RFC 5322
        map.put(PiiType.EMAIL, Pattern.compile(
                "\\b[A-Za-z0-9._%+\\-]+@[A-Za-z0-9.\\-]+\\.[A-Za-z]{2,}\\b"));

        // Phone: US formats and international
        // Matches: (xxx) xxx-xxxx, xxx-xxx-xxxx, xxx.xxx.xxxx, +1xxxxxxxxxx, +xx xxx xxx xxxx, etc.
        // Uses lookbehind to avoid matching date-like sequences
        map.put(PiiType.PHONE, Pattern.compile(
                "(?<!\\d[\\-/])"
                        + "(?:"
                        + "\\+\\d{1,3}[\\s.\\-]?\\(?\\d{1,4}\\)?[\\s.\\-]?\\d{1,4}[\\s.\\-]?\\d{1,9}"
                        + "|"
                        + "\\(?\\d{3}\\)?[\\s.\\-]\\d{3}[\\s.\\-]\\d{4}"
                        + ")"
                        + "(?!\\d)"));

        // SSN: exactly xxx-xx-xxxx with dashes, not embedded in longer numbers
        // Excludes known invalid ranges: 000, 666, 900-999 in area number
        map.put(PiiType.SSN, Pattern.compile(
                "(?<!\\d)"
                        + "(?!000|666|9\\d{2})"
                        + "\\d{3}-(?!00)\\d{2}-(?!0000)\\d{4}"
                        + "(?!\\d)"));

        // Credit card: 13-19 digit sequences with optional separators (spaces or dashes)
        // Covers Visa (4xxx), MasterCard (5[1-5]xx, 2[2-7]xx), Amex (3[47]xx), Discover (6xxx)
        map.put(PiiType.CREDIT_CARD, Pattern.compile(
                "(?<!\\d)"
                        + "(?:"
                        + "4\\d{3}|5[1-5]\\d{2}|2[2-7]\\d{2}|3[47]\\d{2}|6(?:011|5\\d{2})"
                        + ")"
                        + "[\\s\\-]?"
                        + "\\d{4}[\\s\\-]?\\d{4}[\\s\\-]?\\d{1,7}"
                        + "(?!\\d)"));

        // IPv4: exclude private ranges (10.x.x.x, 172.16-31.x.x, 192.168.x.x) and localhost (127.x.x.x)
        map.put(PiiType.IP_ADDRESS, Pattern.compile(
                "(?<!\\d)"
                        + "(?!"
                        + "10\\."
                        + "|172\\.(?:1[6-9]|2\\d|3[01])\\."
                        + "|192\\.168\\."
                        + "|127\\."
                        + ")"
                        + "(?:(?:25[0-5]|2[0-4]\\d|1\\d{2}|[1-9]?\\d)\\.){3}"
                        + "(?:25[0-5]|2[0-4]\\d|1\\d{2}|[1-9]?\\d)"
                        + "(?!\\d)"));

        // US Passport: exactly 9 alphanumeric characters, typically starting with a letter
        // Must be bounded by non-alphanumeric characters
        map.put(PiiType.PASSPORT, Pattern.compile(
                "(?<![A-Za-z0-9])"
                        + "[A-Za-z]\\d{8}"
                        + "(?![A-Za-z0-9])"));

        DEFAULT_PATTERNS = Collections.unmodifiableMap(map);
    }

    private static final String DEFAULT_INPUT_FAILURE_MESSAGE = "PII detected in input";
    private static final String DEFAULT_OUTPUT_FAILURE_MESSAGE = "PII detected in LLM response";
    private static final String REPROMPT_MESSAGE =
            "Your response contains personally identifiable information (PII). "
                    + "Please rephrase your response without including any email addresses, phone numbers, "
                    + "Social Security numbers, credit card numbers, IP addresses, or passport numbers.";

    private final Set<PiiType> enabledTypes;
    private final List<Pattern> additionalPatterns;
    private final PiiAction action;

    private final InputGuardrail inputGuardrail = new PiiInputGuardrail();
    private final OutputGuardrail outputGuardrail = new PiiOutputGuardrail();

    /**
     * Creates a guardrail that detects all PII types with the {@link PiiAction#BLOCK} action.
     */
    public PatternBasedPiiDetectionGuardrail() {
        this.enabledTypes = EnumSet.allOf(PiiType.class);
        this.additionalPatterns = Collections.emptyList();
        this.action = PiiAction.BLOCK;
    }

    /**
     * Creates a guardrail that detects the specified PII types with the {@link PiiAction#BLOCK} action.
     *
     * @param enabledTypes the PII types to detect. Must not be {@code null} or empty.
     */
    public PatternBasedPiiDetectionGuardrail(Set<PiiType> enabledTypes) {
        ensureNotNull(enabledTypes, "enabledTypes");
        if (enabledTypes.isEmpty()) {
            throw new IllegalArgumentException("enabledTypes must not be empty");
        }
        this.enabledTypes = EnumSet.copyOf(enabledTypes);
        this.additionalPatterns = Collections.emptyList();
        this.action = PiiAction.BLOCK;
    }

    /**
     * Creates a guardrail that detects the specified PII types with the given action, plus any
     * additional custom patterns.
     *
     * @param enabledTypes the PII types to detect. Must not be {@code null} or empty.
     * @param action the action to take when PII is detected. Must not be {@code null}.
     * @param additionalPatterns extra patterns to check in addition to the built-in PII patterns.
     *     Must not be {@code null}.
     */
    public PatternBasedPiiDetectionGuardrail(Set<PiiType> enabledTypes, PiiAction action,
                                             List<Pattern> additionalPatterns) {
        ensureNotNull(enabledTypes, "enabledTypes");
        ensureNotNull(action, "action");
        ensureNotNull(additionalPatterns, "additionalPatterns");
        if (enabledTypes.isEmpty()) {
            throw new IllegalArgumentException("enabledTypes must not be empty");
        }
        this.enabledTypes = EnumSet.copyOf(enabledTypes);
        this.action = action;
        this.additionalPatterns = Collections.unmodifiableList(new ArrayList<>(additionalPatterns));
    }

    /**
     * Creates a guardrail that detects all PII types with the given action.
     *
     * @param action the action to take when PII is detected. Must not be {@code null}.
     */
    public PatternBasedPiiDetectionGuardrail(PiiAction action) {
        ensureNotNull(action, "action");
        this.enabledTypes = EnumSet.allOf(PiiType.class);
        this.additionalPatterns = Collections.emptyList();
        this.action = action;
    }

    /**
     * Returns this guardrail as an {@link InputGuardrail} that validates user messages for PII.
     *
     * @return an {@link InputGuardrail} backed by this guardrail's configuration
     */
    public InputGuardrail asInputGuardrail() {
        return inputGuardrail;
    }

    /**
     * Returns this guardrail as an {@link OutputGuardrail} that validates LLM responses for PII.
     *
     * @return an {@link OutputGuardrail} backed by this guardrail's configuration
     */
    public OutputGuardrail asOutputGuardrail() {
        return outputGuardrail;
    }

    /**
     * Validates a user message for PII. This is the core input validation logic, also used by
     * {@link #asInputGuardrail()}.
     *
     * @param userMessage the user message to validate. Must not be {@code null}.
     * @return the result of the validation
     */
    public InputGuardrailResult validateInput(UserMessage userMessage) {
        ensureNotNull(userMessage, "userMessage");
        String text = userMessage.singleText();
        if (text == null || text.isBlank()) {
            return InputGuardrailResult.success();
        }

        List<String> detectedTypes = detectPii(text);

        if (detectedTypes.isEmpty()) {
            return InputGuardrailResult.success();
        }

        String typeSummary = String.join(", ", detectedTypes);
        LOGGER.warn("PII detected in input. types=[{}]", typeSummary);

        if (action == PiiAction.ANONYMIZE) {
            return InputGuardrailResult.successWith(
                    "PII detected (" + typeSummary + ") but allowed in ANONYMIZE mode");
        }
        return inputGuardrail.fatal(buildInputFailureMessage(detectedTypes));
    }

    /**
     * Validates an LLM response for PII. This is the core output validation logic, also used by
     * {@link #asOutputGuardrail()}.
     *
     * @param responseFromLLM the AI message to validate. Must not be {@code null}.
     * @return the result of the validation
     */
    public OutputGuardrailResult validateOutput(AiMessage responseFromLLM) {
        ensureNotNull(responseFromLLM, "responseFromLLM");
        String text = responseFromLLM.text();
        if (text == null || text.isBlank()) {
            return OutputGuardrailResult.success();
        }

        List<String> detectedTypes = detectPii(text);

        if (detectedTypes.isEmpty()) {
            return OutputGuardrailResult.success();
        }

        String typeSummary = String.join(", ", detectedTypes);
        LOGGER.warn("PII detected in LLM response. types=[{}]", typeSummary);

        if (action == PiiAction.ANONYMIZE) {
            return outputGuardrail.reprompt(buildOutputFailureMessage(detectedTypes), REPROMPT_MESSAGE);
        }
        return outputGuardrail.fatal(buildOutputFailureMessage(detectedTypes));
    }

    /**
     * Detects PII in the given text and returns the names of the detected PII types.
     *
     * @param text the text to scan
     * @return a list of detected PII type names, empty if no PII was found
     */
    List<String> detectPii(String text) {
        List<String> detectedTypes = new ArrayList<>();

        for (PiiType type : enabledTypes) {
            Pattern pattern = DEFAULT_PATTERNS.get(type);
            if (pattern != null) {
                Matcher matcher = pattern.matcher(text);
                while (matcher.find()) {
                    String match = matcher.group();
                    if (type == PiiType.CREDIT_CARD && !passesLuhnCheck(match)) {
                        continue;
                    }
                    detectedTypes.add(type.name());
                    break;
                }
            }
        }

        for (Pattern pattern : additionalPatterns) {
            if (pattern.matcher(text).find()) {
                detectedTypes.add("CUSTOM(" + pattern.pattern() + ")");
            }
        }

        return detectedTypes;
    }

    /**
     * Validates a potential credit card number using the Luhn algorithm.
     * Strips separators (spaces and dashes) before validation.
     *
     * @param candidate the candidate credit card number string (may contain spaces or dashes)
     * @return {@code true} if the number passes the Luhn check
     */
    static boolean passesLuhnCheck(String candidate) {
        String digits = candidate.replaceAll("[\\s\\-]", "");
        if (digits.length() < 13 || digits.length() > 19) {
            return false;
        }
        for (char c : digits.toCharArray()) {
            if (c < '0' || c > '9') {
                return false;
            }
        }

        int sum = 0;
        boolean alternate = false;
        for (int i = digits.length() - 1; i >= 0; i--) {
            int n = digits.charAt(i) - '0';
            if (alternate) {
                n *= 2;
                if (n > 9) {
                    n -= 9;
                }
            }
            sum += n;
            alternate = !alternate;
        }
        return sum % 10 == 0;
    }

    /**
     * Builds the failure message for input validation. Subclasses may override.
     *
     * @param detectedTypes the PII types that were detected
     * @return the failure message
     */
    protected String buildInputFailureMessage(List<String> detectedTypes) {
        return DEFAULT_INPUT_FAILURE_MESSAGE + ": " + String.join(", ", detectedTypes);
    }

    /**
     * Builds the failure message for output validation. Subclasses may override.
     *
     * @param detectedTypes the PII types that were detected
     * @return the failure message
     */
    protected String buildOutputFailureMessage(List<String> detectedTypes) {
        return DEFAULT_OUTPUT_FAILURE_MESSAGE + ": " + String.join(", ", detectedTypes);
    }

    /**
     * Inner {@link InputGuardrail} implementation that delegates to the enclosing guardrail.
     */
    private class PiiInputGuardrail implements InputGuardrail {
        @Override
        public InputGuardrailResult validate(UserMessage userMessage) {
            return validateInput(userMessage);
        }
    }

    /**
     * Inner {@link OutputGuardrail} implementation that delegates to the enclosing guardrail.
     */
    private class PiiOutputGuardrail implements OutputGuardrail {
        @Override
        public OutputGuardrailResult validate(AiMessage responseFromLLM) {
            return validateOutput(responseFromLLM);
        }
    }
}
