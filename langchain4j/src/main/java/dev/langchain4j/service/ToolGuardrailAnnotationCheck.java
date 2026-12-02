package dev.langchain4j.service;

import static dev.langchain4j.internal.Utils.getAnnotatedMethod;
import static dev.langchain4j.service.IllegalConfigurationException.illegalConfiguration;

import java.lang.annotation.Annotation;
import java.lang.reflect.Method;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.stream.Stream;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.classloading.ClassMetadataProvider;
import dev.langchain4j.service.guardrail.ToolInputGuardrails;
import dev.langchain4j.service.guardrail.ToolOutputGuardrails;
import dev.langchain4j.spi.classloading.ClassMetadataProviderFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Fails the build of an AI service when a {@link ToolInputGuardrails} / {@link ToolOutputGuardrails} annotation on the
 * AI service interface cannot reach any tool: these annotations guard the tool they are put on, not the tools the AI
 * service calls, so there they guard nothing, and the tools the user meant to guard would run without them. They do
 * guard something when a method of the interface is itself a tool (an AI service used as a tool of another AI service),
 * so a class annotation on an interface that declares a {@link Tool @Tool} method (itself or through a subinterface),
 * and a method annotation on a {@code @Tool} method, are accepted.
 */
class ToolGuardrailAnnotationCheck {

    private static final Logger LOG = LoggerFactory.getLogger(ToolGuardrailAnnotationCheck.class);

    private static final List<Class<? extends Annotation>> ANNOTATIONS =
            List.of(ToolInputGuardrails.class, ToolOutputGuardrails.class);

    private ToolGuardrailAnnotationCheck() {}

    static void check(Class<?> aiServiceClass) {
        List<String> places;
        try {
            places = unreachablePlaces(aiServiceClass, ClassMetadataProvider.getClassMetadataProviderFactory());
        } catch (RuntimeException e) {
            // a factory that throws (which it must not) is a bug of the framework, not of this AI service
            LOG.debug("Could not check the tool guardrail annotations of AI Service '{}'", aiServiceClass.getName(), e);
            return;
        }
        if (!places.isEmpty()) {
            throw illegalConfiguration(
                    "AI Service '%s' has tool guardrail annotations that guard no tool: %s. @ToolInputGuardrails and "
                            + "@ToolOutputGuardrails guard the tool they are put on, not the tools this AI Service "
                            + "calls, unless a method of this interface is used as a tool. Put them on the classes or "
                            + "the methods of the tools, on the AiServiceTool, or set the guardrails on the AiServices "
                            + "or AgentBuilder builder.",
                    aiServiceClass.getName(),
                    String.join(", ", places));
        }
    }

    static List<String> unreachablePlaces(Class<?> aiServiceClass, ClassMetadataProviderFactory<?> factory) {
        var methods = Stream.of(aiServiceClass.getMethods())
                .filter(method -> method.getDeclaringClass() != Object.class)
                .toList();
        var annotatedTypes = interfaces(aiServiceClass).stream()
                .filter(type -> ANNOTATIONS.stream()
                        .anyMatch(annotation -> factory.getDeclaredAnnotation(type, annotation).isPresent()))
                .toList();
        var annotatedMethods = methods.stream()
                .filter(method -> ANNOTATIONS.stream().anyMatch(method::isAnnotationPresent))
                .toList();
        if (annotatedTypes.isEmpty() && annotatedMethods.isEmpty()) {
            return List.of();
        }

        var toolMethods = methods.stream().filter(ToolGuardrailAnnotationCheck::isTool).toList();

        // the class annotations of a tool method are looked up from the interface that declares it
        var classPlaces = annotatedTypes.stream()
                .filter(type -> toolMethods.stream()
                        .noneMatch(tool -> type.isAssignableFrom(tool.getDeclaringClass())))
                .flatMap(type -> ANNOTATIONS.stream()
                        .filter(annotation -> factory.getDeclaredAnnotation(type, annotation).isPresent())
                        .map(annotation -> "@%s on %s".formatted(annotation.getSimpleName(), type.getName())));

        var methodPlaces = annotatedMethods.stream()
                .filter(method -> !toolMethods.contains(method))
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
