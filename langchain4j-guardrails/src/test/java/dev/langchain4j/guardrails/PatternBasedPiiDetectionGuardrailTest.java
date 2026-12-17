package dev.langchain4j.guardrails;

import static dev.langchain4j.test.guardrail.GuardrailAssertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.guardrail.GuardrailResult.Result;
import dev.langchain4j.guardrail.InputGuardrailResult;
import dev.langchain4j.guardrail.OutputGuardrailResult;
import dev.langchain4j.guardrails.PatternBasedPiiDetectionGuardrail.PiiAction;
import dev.langchain4j.guardrails.PatternBasedPiiDetectionGuardrail.PiiType;
import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;

class PatternBasedPiiDetectionGuardrailTest {

    private final PatternBasedPiiDetectionGuardrail guardrail = new PatternBasedPiiDetectionGuardrail();

    // ========== Email detection ==========

    @ParameterizedTest
    @ValueSource(
            strings = {
                "Contact me at john.doe@example.com for details",
                "Send it to user+tag@domain.co.uk please",
                "My email is test@subdomain.example.org",
                "Reach out to admin@company.io"
            })
    void should_block_input_containing_email(String input) {
        assertInputBlocked(input);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "The model uses attention@scale mechanism",
                "Check the user@ section of the docs",
                "Use name@version syntax for packages"
            })
    void should_allow_input_without_valid_email(String input) {
        assertInputAllowed(input);
    }

    // ========== Phone number detection ==========

    @ParameterizedTest
    @ValueSource(
            strings = {
                "Call me at 555-123-4567",
                "My number is (555) 123-4567",
                "Reach me at 555.123.4567",
                "Call +1 555 123 4567",
                "International: +44 20 7946 0958",
                "Phone: +49 30 123456"
            })
    void should_block_input_containing_phone(String input) {
        assertInputBlocked(input);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "The year 2024 was productive",
                "Version 3.14.159 is released",
                "Order number 123456789",
                "The date is 12/25/2024"
            })
    void should_allow_input_without_phone_number(String input) {
        assertInputAllowed(input);
    }

    // ========== SSN detection ==========

    @ParameterizedTest
    @ValueSource(
            strings = {
                "My SSN is 123-45-6789",
                "SSN: 234-56-7890",
                "Social security number 345-67-8901"
            })
    void should_block_input_containing_ssn(String input) {
        assertInputBlocked(input);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "The code is 123456789 without dashes",
                "Reference: 000-12-3456",
                "Invalid SSN 666-12-3456",
                "Also invalid 900-12-3456",
                "Partial 123-00-4567",
                "Also partial 123-45-0000"
            })
    void should_allow_input_without_valid_ssn(String input) {
        assertInputAllowed(input);
    }

    // ========== Credit card detection ==========

    @ParameterizedTest
    @ValueSource(
            strings = {
                "My card is 4111111111111111",
                "Visa: 4111 1111 1111 1111",
                "Card: 4111-1111-1111-1111",
                "MasterCard 5500000000000004",
                "Amex 371449635398431",
                "Discover 6011111111111117"
            })
    void should_block_input_containing_credit_card(String input) {
        assertInputBlocked(input);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "Card number 4111111111111112",
                "Not a card 1234567890123456",
                "Random digits 9999888877776666"
            })
    void should_allow_input_with_invalid_credit_card(String input) {
        assertInputAllowed(input);
    }

    // ========== IP address detection ==========

    @ParameterizedTest
    @ValueSource(
            strings = {
                "Server at 8.8.8.8 is responding",
                "Connect to 203.0.113.42",
                "The IP is 198.51.100.1"
            })
    void should_block_input_containing_public_ip(String input) {
        assertInputBlocked(input);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "Localhost at 127.0.0.1 is fine",
                "Private network 192.168.1.1",
                "Internal 10.0.0.1 address",
                "Also private 172.16.0.1",
                "And 172.31.255.255 too"
            })
    void should_allow_private_and_localhost_ips(String input) {
        assertInputAllowed(input);
    }

    // ========== Passport detection ==========

    @ParameterizedTest
    @ValueSource(
            strings = {
                "Passport: C12345678",
                "My passport number is A98765432",
                "US passport B11223344"
            })
    void should_block_input_containing_passport(String input) {
        assertInputBlocked(input);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "Variable name myVariable1",
                "The hash is AB12CD34EF",
                "12345678X is not a passport"
            })
    void should_allow_input_without_passport(String input) {
        assertInputAllowed(input);
    }

    // ========== Output guardrail ==========

    @Test
    void should_block_output_containing_email() {
        OutputGuardrailResult result = guardrail.validateOutput(
                AiMessage.from("You can contact John at john@example.com"));
        assertThat(result).extracting(OutputGuardrailResult::result).isEqualTo(Result.FATAL);
    }

    @Test
    void should_block_output_containing_ssn() {
        OutputGuardrailResult result = guardrail.validateOutput(
                AiMessage.from("The SSN on file is 123-45-6789"));
        assertThat(result).extracting(OutputGuardrailResult::result).isEqualTo(Result.FATAL);
    }

    @Test
    void should_allow_clean_output() {
        OutputGuardrailResult result = guardrail.validateOutput(
                AiMessage.from("Here is a summary of the document."));
        assertThat(result).extracting(OutputGuardrailResult::result).isEqualTo(Result.SUCCESS);
    }

    // ========== asInputGuardrail / asOutputGuardrail ==========

    @Test
    void asInputGuardrail_should_block_pii() {
        InputGuardrailResult result = guardrail.asInputGuardrail()
                .validate(UserMessage.from("My SSN is 123-45-6789"));
        assertThat(result).extracting(InputGuardrailResult::result).isEqualTo(Result.FATAL);
    }

    @Test
    void asOutputGuardrail_should_block_pii() {
        OutputGuardrailResult result = guardrail.asOutputGuardrail()
                .validate(AiMessage.from("The SSN is 123-45-6789"));
        assertThat(result).extracting(OutputGuardrailResult::result).isEqualTo(Result.FATAL);
    }

    @Test
    void asInputGuardrail_should_allow_clean_messages() {
        InputGuardrailResult result = guardrail.asInputGuardrail()
                .validate(UserMessage.from("Tell me about Java generics"));
        assertThat(result).extracting(InputGuardrailResult::result).isEqualTo(Result.SUCCESS);
    }

    @Test
    void asOutputGuardrail_should_allow_clean_messages() {
        OutputGuardrailResult result = guardrail.asOutputGuardrail()
                .validate(AiMessage.from("Java generics provide type safety."));
        assertThat(result).extracting(OutputGuardrailResult::result).isEqualTo(Result.SUCCESS);
    }

    // ========== ANONYMIZE mode ==========

    @Test
    void anonymize_mode_should_succeed_with_message_on_input() {
        PatternBasedPiiDetectionGuardrail anonymizer =
                new PatternBasedPiiDetectionGuardrail(PiiAction.ANONYMIZE);

        InputGuardrailResult result = anonymizer.validateInput(
                UserMessage.from("My email is test@example.com"));
        assertThat(result).extracting(InputGuardrailResult::result).isEqualTo(Result.SUCCESS_WITH_RESULT);
        assertThat(result.successfulText()).contains("EMAIL");
    }

    @Test
    void anonymize_mode_should_reprompt_on_output() {
        PatternBasedPiiDetectionGuardrail anonymizer =
                new PatternBasedPiiDetectionGuardrail(PiiAction.ANONYMIZE);

        OutputGuardrailResult result = anonymizer.validateOutput(
                AiMessage.from("Contact them at user@example.com"));
        assertThat(result.isReprompt()).isTrue();
        assertThat(result.getReprompt()).isPresent();
        assertThat(result.getReprompt().get()).contains("personally identifiable information");
    }

    @Test
    void anonymize_mode_should_allow_clean_input() {
        PatternBasedPiiDetectionGuardrail anonymizer =
                new PatternBasedPiiDetectionGuardrail(PiiAction.ANONYMIZE);

        InputGuardrailResult result = anonymizer.validateInput(
                UserMessage.from("Tell me about Java generics"));
        assertThat(result).extracting(InputGuardrailResult::result).isEqualTo(Result.SUCCESS);
    }

    @Test
    void anonymize_mode_should_allow_clean_output() {
        PatternBasedPiiDetectionGuardrail anonymizer =
                new PatternBasedPiiDetectionGuardrail(PiiAction.ANONYMIZE);

        OutputGuardrailResult result = anonymizer.validateOutput(
                AiMessage.from("Java generics provide type safety."));
        assertThat(result).extracting(OutputGuardrailResult::result).isEqualTo(Result.SUCCESS);
    }

    // ========== Selective PII type detection ==========

    @Test
    void should_only_detect_enabled_types() {
        PatternBasedPiiDetectionGuardrail emailOnly =
                new PatternBasedPiiDetectionGuardrail(EnumSet.of(PiiType.EMAIL));

        // Should block email
        assertThat(emailOnly.validateInput(UserMessage.from("Contact test@example.com")))
                .extracting(InputGuardrailResult::result).isEqualTo(Result.FATAL);

        // Should allow SSN when only EMAIL is enabled
        assertThat(emailOnly.validateInput(UserMessage.from("SSN is 123-45-6789")))
                .extracting(InputGuardrailResult::result).isEqualTo(Result.SUCCESS);
    }

    @Test
    void should_detect_multiple_enabled_types() {
        PatternBasedPiiDetectionGuardrail emailAndSsn =
                new PatternBasedPiiDetectionGuardrail(EnumSet.of(PiiType.EMAIL, PiiType.SSN));

        assertThat(emailAndSsn.validateInput(UserMessage.from("Email: a@b.com, SSN: 123-45-6789")))
                .extracting(InputGuardrailResult::result).isEqualTo(Result.FATAL);
    }

    // ========== Additional custom patterns ==========

    @Test
    void should_detect_additional_custom_patterns() {
        PatternBasedPiiDetectionGuardrail withCustom = new PatternBasedPiiDetectionGuardrail(
                EnumSet.allOf(PiiType.class),
                PiiAction.BLOCK,
                List.of(Pattern.compile("EMPLOYEE-ID-\\d+", Pattern.CASE_INSENSITIVE)));

        InputGuardrailResult result = withCustom.validateInput(
                UserMessage.from("My employee-id-12345 is here"));
        assertThat(result).extracting(InputGuardrailResult::result).isEqualTo(Result.FATAL);
    }

    @Test
    void should_still_detect_built_in_types_with_additional_patterns() {
        PatternBasedPiiDetectionGuardrail withCustom = new PatternBasedPiiDetectionGuardrail(
                EnumSet.allOf(PiiType.class),
                PiiAction.BLOCK,
                List.of(Pattern.compile("some-custom-pattern")));

        assertThat(withCustom.validateInput(UserMessage.from("My SSN is 123-45-6789")))
                .extracting(InputGuardrailResult::result).isEqualTo(Result.FATAL);
    }

    // ========== Edge cases ==========

    @Test
    void should_allow_blank_input() {
        assertThat(guardrail.validateInput(UserMessage.from("   ")))
                .extracting(InputGuardrailResult::result).isEqualTo(Result.SUCCESS);
    }

    @Test
    void should_allow_empty_input() {
        assertThat(guardrail.validateInput(UserMessage.from("")))
                .extracting(InputGuardrailResult::result).isEqualTo(Result.SUCCESS);
    }

    @Test
    void should_allow_blank_output() {
        assertThat(guardrail.validateOutput(AiMessage.from("   ")))
                .extracting(OutputGuardrailResult::result).isEqualTo(Result.SUCCESS);
    }

    @Test
    void should_throw_when_user_message_is_null() {
        assertThatThrownBy(() -> guardrail.validateInput(null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("userMessage cannot be null");
    }

    @Test
    void should_throw_when_ai_message_is_null() {
        assertThatThrownBy(() -> guardrail.validateOutput(null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("responseFromLLM cannot be null");
    }

    @Test
    void should_throw_when_enabled_types_is_null() {
        assertThatThrownBy(() -> new PatternBasedPiiDetectionGuardrail((Set<PiiType>) null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("enabledTypes cannot be null");
    }

    @Test
    void should_throw_when_enabled_types_is_empty() {
        assertThatThrownBy(() -> new PatternBasedPiiDetectionGuardrail(Collections.emptySet()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("enabledTypes must not be empty");
    }

    @Test
    void should_throw_when_action_is_null() {
        assertThatThrownBy(() -> new PatternBasedPiiDetectionGuardrail((PiiAction) null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("action cannot be null");
    }

    @Test
    void should_throw_when_additional_patterns_is_null() {
        assertThatThrownBy(() -> new PatternBasedPiiDetectionGuardrail(
                EnumSet.allOf(PiiType.class), PiiAction.BLOCK, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("additionalPatterns cannot be null");
    }

    // ========== Legitimate messages must NOT be blocked ==========

    @ParameterizedTest
    @ValueSource(
            strings = {
                "What is the weather today?",
                "Explain how neural networks work",
                "Help me write a Java unit test",
                "Translate this paragraph to French",
                "What are the best practices for REST APIs?",
                "How do I configure Spring Security?",
                "Give me a recipe for pasta carbonara"
            })
    void should_allow_legitimate_messages(String input) {
        assertInputAllowed(input);
    }

    // ========== Luhn algorithm validation ==========

    @Test
    void luhn_check_should_pass_for_valid_card_numbers() {
        assertThat(PatternBasedPiiDetectionGuardrail.passesLuhnCheck("4111111111111111")).isTrue();
        assertThat(PatternBasedPiiDetectionGuardrail.passesLuhnCheck("5500000000000004")).isTrue();
        assertThat(PatternBasedPiiDetectionGuardrail.passesLuhnCheck("371449635398431")).isTrue();
        assertThat(PatternBasedPiiDetectionGuardrail.passesLuhnCheck("6011111111111117")).isTrue();
    }

    @Test
    void luhn_check_should_fail_for_invalid_numbers() {
        assertThat(PatternBasedPiiDetectionGuardrail.passesLuhnCheck("4111111111111112")).isFalse();
        assertThat(PatternBasedPiiDetectionGuardrail.passesLuhnCheck("1234567890123456")).isFalse();
    }

    @Test
    void luhn_check_should_handle_separators() {
        assertThat(PatternBasedPiiDetectionGuardrail.passesLuhnCheck("4111 1111 1111 1111")).isTrue();
        assertThat(PatternBasedPiiDetectionGuardrail.passesLuhnCheck("4111-1111-1111-1111")).isTrue();
    }

    @Test
    void luhn_check_should_reject_too_short_numbers() {
        assertThat(PatternBasedPiiDetectionGuardrail.passesLuhnCheck("411111")).isFalse();
    }

    @Test
    void luhn_check_should_reject_too_long_numbers() {
        assertThat(PatternBasedPiiDetectionGuardrail.passesLuhnCheck("41111111111111111111")).isFalse();
    }

    // ========== Logging ==========

    @Test
    void should_log_detected_pii_type_but_not_the_actual_value() {
        Logger logger = (Logger) LoggerFactory.getLogger(PatternBasedPiiDetectionGuardrail.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            guardrail.validateInput(UserMessage.from("My email is secret@example.com and SSN is 123-45-6789"));
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }

        assertThat(appender.list).singleElement().satisfies(event -> {
            assertThat(event.getLevel()).isEqualTo(Level.WARN);
            assertThat(event.getFormattedMessage()).contains("EMAIL");
            assertThat(event.getFormattedMessage()).doesNotContain("secret@example.com");
            assertThat(event.getFormattedMessage()).doesNotContain("123-45-6789");
        });
    }

    // ========== Failure message content ==========

    @Test
    void input_failure_message_should_list_detected_types() {
        InputGuardrailResult result = guardrail.validateInput(
                UserMessage.from("Email me at test@example.com"));
        assertThat(result.failures()).isNotEmpty();
        assertThat(result.failures().get(0).message()).contains("EMAIL");
    }

    @Test
    void output_failure_message_should_list_detected_types() {
        OutputGuardrailResult result = guardrail.validateOutput(
                AiMessage.from("The SSN is 123-45-6789"));
        assertThat(result.failures()).isNotEmpty();
        assertThat(result.failures().get(0).message()).contains("SSN");
    }

    // ========== Subclass customisation ==========

    @Test
    void subclass_can_customise_input_failure_message() {
        PatternBasedPiiDetectionGuardrail custom = new PatternBasedPiiDetectionGuardrail() {
            @Override
            protected String buildInputFailureMessage(List<String> detectedTypes) {
                return "Custom input block: " + detectedTypes;
            }
        };

        InputGuardrailResult result = custom.validateInput(
                UserMessage.from("My email is x@y.com"));
        assertThat(result.failures().get(0).message()).startsWith("Custom input block:");
    }

    @Test
    void subclass_can_customise_output_failure_message() {
        PatternBasedPiiDetectionGuardrail custom = new PatternBasedPiiDetectionGuardrail() {
            @Override
            protected String buildOutputFailureMessage(List<String> detectedTypes) {
                return "Custom output block: " + detectedTypes;
            }
        };

        OutputGuardrailResult result = custom.validateOutput(
                AiMessage.from("SSN is 123-45-6789"));
        assertThat(result.failures().get(0).message()).startsWith("Custom output block:");
    }

    // ========== Multiple PII types in one message ==========

    @Test
    void should_report_multiple_pii_types_in_failure_message() {
        InputGuardrailResult result = guardrail.validateInput(
                UserMessage.from("Email: a@b.com, SSN: 123-45-6789"));
        assertThat(result).extracting(InputGuardrailResult::result).isEqualTo(Result.FATAL);
        String failureMessage = result.failures().get(0).message();
        assertThat(failureMessage).contains("EMAIL");
        assertThat(failureMessage).contains("SSN");
    }

    // ========== helpers ==========

    private void assertInputBlocked(String input) {
        InputGuardrailResult result = guardrail.validateInput(UserMessage.from(input));
        assertThat(result).extracting(InputGuardrailResult::result).isEqualTo(Result.FATAL);
    }

    private void assertInputAllowed(String input) {
        InputGuardrailResult result = guardrail.validateInput(UserMessage.from(input));
        assertThat(result).extracting(InputGuardrailResult::result).isEqualTo(Result.SUCCESS);
    }
}
