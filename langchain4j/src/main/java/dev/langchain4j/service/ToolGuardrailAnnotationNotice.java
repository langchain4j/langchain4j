package dev.langchain4j.service;

import static dev.langchain4j.internal.Utils.getAnnotatedMethod;

import java.lang.annotation.Annotation;
import java.lang.reflect.Method;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.classloading.ClassMetadataProvider;
import dev.langchain4j.service.guardrail.ToolInputGuardrails;
import dev.langchain4j.service.guardrail.ToolOutputGuardrails;
import dev.langchain4j.spi.classloading.ClassMetadataProviderFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Logs a WARN, once per AI service class, when a {@link ToolInputGuardrails} / {@link ToolOutputGuardrails}
 * annotation on the AI service interface cannot reach any tool: these annotations guard the tool they are put on, not
 * the tools the AI service calls, so there they guard nothing. They do guard something when a method of the interface
 * is itself a tool (an AI service used as a tool of another AI service), so a class annotation on an interface with a
 * {@link Tool @Tool} method, and a method annotation on a {@code @Tool} method, are not reported.
 */
class ToolGuardrailAnnotationNotice {

    private static final Logger LOG = LoggerFactory.getLogger(ToolGuardrailAnnotationNotice.class);

    private static final List<Class<? extends Annotation>> ANNOTATIONS =
            List.of(ToolInputGuardrails.class, ToolOutputGuardrails.class);

    // whether an AI service class was checked; a ClassValue, so that the AI service classes of a redeployed
    // application are not kept
    private static final ClassValue<AtomicBoolean> LOGGED = new ClassValue<>() {
        @Override
        protected AtomicBoolean computeValue(Class<?> type) {
            return new AtomicBoolean();
        }
    };

    private ToolGuardrailAnnotationNotice() {}

    /**
     * A notice never fails the build of the AI service: a {@link ClassMetadataProviderFactory} that throws (which it
     * must not) is logged at DEBUG.
     */
    static void logOnceIfNeeded(Class<?> aiServiceClass) {
        try {
            logOnceIfNeeded(aiServiceClass, ClassMetadataProvider.getClassMetadataProviderFactory());
        } catch (RuntimeException e) {
            LOG.debug("Could not check the tool guardrail annotations of AI Service '{}'", aiServiceClass.getName(), e);
        }
    }

    /**
     * Checks each AI service class once: the thread that wins the {@code compareAndSet} checks it, so the places are
     * computed once per class, and the WARN is logged at most once, whatever the threads that build the AI service.
     */
    static void logOnceIfNeeded(Class<?> aiServiceClass, ClassMetadataProviderFactory<?> factory) {
        if (LOGGED.get(aiServiceClass).compareAndSet(false, true)) {
            var places = unreachablePlaces(aiServiceClass, factory);
            if (!places.isEmpty()) {
                LOG.warn(
                        "AI Service '{}' has tool guardrail annotations that guard no tool: {}. "
                                + "@ToolInputGuardrails and @ToolOutputGuardrails guard the tool they are put on, not "
                                + "the tools this AI Service calls, unless a method of this interface is used as a "
                                + "tool. Put them on the classes or the methods of the tools, on the AiServiceTool, or "
                                + "set the guardrails on the AiServices or AgentBuilder builder.",
                        aiServiceClass.getName(),
                        String.join(", ", places));
            }
        }
    }

    /**
     * Where the AI service carries a tool guardrail annotation that cannot reach a tool: the interface and its
     * superinterfaces, read through the {@link ClassMetadataProviderFactory} as the tool guardrails read them, when no
     * method of the interface is a tool; and the methods that are not tools.
     */
    static List<String> unreachablePlaces(Class<?> aiServiceClass, ClassMetadataProviderFactory<?> factory) {
        var methods = Stream.of(aiServiceClass.getMethods())
                .filter(method -> method.getDeclaringClass() != Object.class)
                .toList();
        var hasToolMethod = methods.stream().anyMatch(ToolGuardrailAnnotationNotice::isTool);

        var classPlaces = hasToolMethod
                ? Stream.<String>empty()
                : interfaces(aiServiceClass).stream()
                        .flatMap(type -> ANNOTATIONS.stream()
                                .filter(annotation ->
                                        factory.getDeclaredAnnotation(type, annotation).isPresent())
                                .map(annotation -> "@%s on %s".formatted(annotation.getSimpleName(), type.getName())));

        var methodPlaces = methods.stream()
                .filter(method -> !isTool(method))
                .flatMap(method -> ANNOTATIONS.stream()
                        .filter(method::isAnnotationPresent)
                        .map(annotation -> "@%s on %s#%s"
                                .formatted(
                                        annotation.getSimpleName(),
                                        method.getDeclaringClass().getName(),
                                        method.getName())));

        return Stream.concat(classPlaces, methodPlaces).toList();
    }

    private static boolean isTool(Method method) {
        return getAnnotatedMethod(method, Tool.class).isPresent();
    }

    /**
     * The interface, then the interfaces it extends, level by level, as the tool guardrails walk them.
     */
    private static List<Class<?>> interfaces(Class<?> type) {
        var interfaces = new LinkedHashSet<Class<?>>();
        interfaces.add(type);

        for (List<Class<?>> level = List.of(type); !level.isEmpty(); ) {
            level = level.stream()
                    .flatMap(c -> Stream.of(c.getInterfaces()))
                    .filter(interfaces::add)
                    .toList();
        }
        return List.copyOf(interfaces);
    }
}
