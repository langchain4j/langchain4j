package dev.langchain4j.model.anthropic;

import static dev.langchain4j.internal.Utils.copy;

import dev.langchain4j.Experimental;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * The capabilities Anthropic reports for a model, as returned by the
 * <a href="https://platform.claude.com/docs/en/api/models/retrieve">Models API</a>.
 * <p>
 * Anthropic reports each capability as an object with a {@code supported} flag, and some capabilities
 * nest further options of the same shape, for example the thinking types under {@code thinking.types}
 * or the effort levels under {@code effort}. {@link #isSupported(String...)} reads any of them by its path,
 * so capabilities that Anthropic adds later are available without a new release.
 *
 * @see AnthropicModelCatalog#describeModel(String)
 */
@Experimental
public class AnthropicModelCapabilities {

    private static final String SUPPORTED = "supported";

    private final Map<String, Object> capabilities;

    public AnthropicModelCapabilities(Map<String, Object> capabilities) {
        this.capabilities = copy(capabilities);
    }

    /**
     * Returns whether the capability at the given path is reported as supported, for example
     * {@code isSupported("batch")}, {@code isSupported("thinking", "types", "adaptive")}
     * or {@code isSupported("effort", "xhigh")}.
     *
     * @param path the keys leading to the capability, as Anthropic names them
     * @return {@code true} if the capability is reported with {@code supported: true},
     * {@code false} if it is reported as not supported or not reported at all
     */
    public boolean isSupported(String... path) {
        return supported(capabilityAt(path));
    }

    /**
     * Returns the thinking types the model accepts in {@code thinking.type},
     * for example {@code "adaptive"}, {@code "enabled"} or {@code "disabled"}.
     *
     * @return the supported thinking types, in the order Anthropic reports them, which carries no meaning
     */
    public Set<String> supportedThinkingTypes() {
        return supportedOptions("thinking", "types");
    }

    /**
     * Returns the effort levels the model accepts, for example {@code "low"}, {@code "medium"} or {@code "high"}.
     * Empty if the model does not support effort.
     * <p>
     * The levels are returned in the order Anthropic reports them, which carries no meaning:
     * in particular, they are not ordered by strength.
     *
     * @return the supported effort levels
     */
    public Set<String> supportedEffortLevels() {
        if (!isSupported("effort")) {
            return Set.of();
        }
        return supportedOptions("effort");
    }

    private Set<String> supportedOptions(String... path) {
        if (!(capabilityAt(path) instanceof Map<?, ?> options)) {
            return Set.of();
        }

        Set<String> names = new LinkedHashSet<>();
        options.forEach((name, option) -> {
            if (supported(option)) {
                names.add(String.valueOf(name));
            }
        });
        return Collections.unmodifiableSet(names);
    }

    private Object capabilityAt(String... path) {
        Object capability = capabilities;
        for (String key : path) {
            if (!(capability instanceof Map<?, ?> map)) {
                return null;
            }
            capability = map.get(key);
        }
        return capability;
    }

    private static boolean supported(Object capability) {
        return capability instanceof Map<?, ?> map && Boolean.TRUE.equals(map.get(SUPPORTED));
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof AnthropicModelCapabilities that)) return false;
        return Objects.equals(capabilities, that.capabilities);
    }

    @Override
    public int hashCode() {
        return Objects.hashCode(capabilities);
    }

    @Override
    public String toString() {
        return "AnthropicModelCapabilities{capabilities=" + capabilities + '}';
    }
}
