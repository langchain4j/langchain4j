package dev.langchain4j.guardrails;

import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;

import dev.langchain4j.Experimental;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;

/**
 * A {@link JsonExtractorOutputGuardrail} that also runs Bean Validation (Jakarta Validation) on the deserialized
 * object, and reprompts the LLM with one line per constraint violation, such as {@code age: must be greater than or
 * equal to 0}.
 * <p>
 *     Example:
 * </p>
 * <pre>{@code
 * record Person(@NotBlank String name, @Min(0) int age) {}
 *
 * var guardrail = new BeanValidatingJsonExtractorOutputGuardrail<>(Person.class);
 * // the response {"name":"","age":-1} is reprompted with:
 * // Fix the following problems and return the whole JSON object again:
 * // age: must be greater than or equal to 0
 * // name: must not be blank
 * }</pre>
 * <p>
 *     When the deserialized object is a {@link Collection}, for example with
 *     {@code new TypeReference<List<Person>>() {}.getType()}, each element is validated and the paths start with its
 *     index, such as {@code [1].age}.
 * </p>
 * <p>
 *     It needs {@code jakarta.validation:jakarta.validation-api} and a Bean Validation provider, such as Hibernate
 *     Validator, on the classpath. They are optional dependencies of this module.
 * </p>
 *
 * @param <T> The type of object that the class should deserialize from JSON
 * @since 1.25.0
 */
@Experimental
public class BeanValidatingJsonExtractorOutputGuardrail<T> extends JsonExtractorOutputGuardrail<T> {

    private final Validator validator;
    private final Class<?>[] groups;

    /**
     * Creates a guardrail for the given class, with the default {@link Validator} of the Bean Validation provider on
     * the classpath.
     */
    public BeanValidatingJsonExtractorOutputGuardrail(Class<T> outputClass) {
        this(outputClass, DefaultValidatorHolder.VALIDATOR);
    }

    /**
     * Creates a guardrail for the given class, with the given {@link Validator} and validation groups.
     *
     * @param outputClass the class to deserialize the response to
     * @param validator   the validator to use. Must not be null.
     * @param groups      the validation groups to validate; none means the {@code Default} group
     */
    public BeanValidatingJsonExtractorOutputGuardrail(Class<T> outputClass, Validator validator, Class<?>... groups) {
        super(outputClass);
        this.validator = ensureNotNull(validator, "validator");
        this.groups = groups == null ? new Class<?>[0] : groups.clone();
    }

    /**
     * Creates a guardrail for the given type, such as {@code List<Person>}, with the default {@link Validator} of the
     * Bean Validation provider on the classpath.
     */
    public BeanValidatingJsonExtractorOutputGuardrail(Type outputType) {
        this(outputType, DefaultValidatorHolder.VALIDATOR);
    }

    /**
     * Creates a guardrail for the given type, such as {@code List<Person>}, with the given {@link Validator} and
     * validation groups.
     *
     * @param outputType the type to deserialize the response to
     * @param validator  the validator to use. Must not be null.
     * @param groups     the validation groups to validate; none means the {@code Default} group
     */
    public BeanValidatingJsonExtractorOutputGuardrail(Type outputType, Validator validator, Class<?>... groups) {
        super(outputType);
        this.validator = ensureNotNull(validator, "validator");
        this.groups = groups == null ? new Class<?>[0] : groups.clone();
    }

    /**
     * Validates the deserialized object with Bean Validation.
     *
     * @param value the deserialized object
     * @return one {@code path: message} line per constraint violation (only the message for a violation on the object
     * itself), sorted by path and message
     */
    @Override
    protected List<String> validateObject(T value) {
        if (value == null) {
            return List.of();
        }
        List<String> problems = new ArrayList<>();
        if (value instanceof Collection<?> collection) {
            int index = 0;
            for (Object element : collection) {
                if (element != null) {
                    problems.addAll(problems("[" + index + "]", validator.validate(element, groups)));
                }
                index++;
            }
        } else {
            problems.addAll(problems("", validator.validate(value, groups)));
        }
        return problems;
    }

    private static List<String> problems(String prefix, Collection<? extends ConstraintViolation<?>> violations) {
        return violations.stream()
                .map(v -> problem(prefix, v.getPropertyPath().toString(), v.getMessage()))
                .sorted(Comparator.naturalOrder())
                .toList();
    }

    private static String problem(String prefix, String path, String message) {
        String fullPath = path.isEmpty() || prefix.isEmpty() ? prefix + path : prefix + "." + path;
        return fullPath.isEmpty() ? message : fullPath + ": " + message;
    }

    private static final class DefaultValidatorHolder {
        // the factory is never closed: the validator is shared by every guardrail that uses the default
        private static final Validator VALIDATOR =
                Validation.buildDefaultValidatorFactory().getValidator();
    }
}
