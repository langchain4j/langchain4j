package dev.langchain4j.service.guardrail;

import dev.langchain4j.Experimental;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.guardrail.ToolOutputGuardrail;
import dev.langchain4j.guardrail.ToolOutputGuardrailRequest;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.IllegalConfigurationException;
import dev.langchain4j.service.tool.AiServiceTool;
import dev.langchain4j.spi.classloading.ClassMetadataProviderFactory;
import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Applies {@link ToolOutputGuardrail}s to a tool: they validate, or rewrite, the result of the tool
 * <strong>before</strong> the LLM sees it. This is the place to protect against indirect prompt injection in
 * text returned by tools.
 * <p>
 *     The annotation can be placed on a tool method (annotated with {@link Tool @Tool})
 *     or on the class declaring tool methods. On a class, it applies to every tool method of that class.
 * </p>
 * <p>
 *     Within the class level and within the method level, the nearest declaration wins. A class annotation is looked up
 *     on the class of the object the tool runs on, then on its superclasses, then on its interfaces: an annotation on a
 *     subclass replaces the one of its parents (and an annotation without guardrails removes them), also for the tool
 *     methods the subclass only inherits. This differs from the class-level annotations of Spring and Jakarta EE (such
 *     as {@code @Transactional} or {@code @RolesAllowed}), which do not apply to inherited methods. A method annotation
 *     is looked up on the tool method of that class, then on the methods it overrides in its superclasses, then in its
 *     interfaces ({@link Tool @Tool} can be on any of them, and an overload is not part of the chain), so an annotation
 *     on an implementation applies when {@code @Tool} is on the interface, and the reverse. The class annotation is
 *     found through the {@link ClassMetadataProviderFactory}, and the method annotation is read from the methods.
 * </p>
 * <p>
 *     A framework that runs its own tool loop, and has no {@code Method} for a tool, does not have these annotations
 *     read: it passes the guardrails it found for the tool as the guardrails of the {@link AiServiceTool}, and binds
 *     the tool with {@link ToolGuardrailService#bind(AiServiceTool) bind(tool)}.
 * </p>
 * <p>
 *     The levels add up, as one chain. They run in the reverse order of the input guardrails, so that the guardrails
 *     set on the builder, which belong to the application, are the last to see the result before it goes to the LLM
 *     (the note that an input guardrail changed the arguments, if any, is added after them):
 * </p>
 * <ol>
 *     <li>the guardrails of the {@link AiServiceTool} of the tool</li>
 *     <li>the guardrails of the method annotation</li>
 *     <li>the guardrails of the class annotation</li>
 *     <li>the guardrails set on the {@link AiServices} builder (they apply to every tool)</li>
 * </ol>
 * <p>
 *     Within a level, the guardrails run in the order they are given.
 * </p>
 * <p>
 *     No level replaces another. This <strong>differs</strong>
 *     from {@link OutputGuardrails}, where the guardrails set on the builder replace the ones of the annotations.
 *     A guardrail that must not apply to some tools can skip them by checking
 *     {@link ToolOutputGuardrailRequest#toolName() toolName()} or
 *     {@link ToolOutputGuardrailRequest#toolSource() toolSource()}.
 * </p>
 * <p>
 *     The guardrails also run on error results; use
 *     {@link ToolOutputGuardrailRequest#isError() isError()} to skip them. Unlike
 *     {@link OutputGuardrails}, there is no reprompt: a failure is sent to the LLM as the result of the tool. Only an
 *     idempotent tool ({@link dev.langchain4j.agent.tool.ToolHint#IDEMPOTENT}) runs again first (see {@link dev.langchain4j.guardrail.config.ToolOutputGuardrailsConfig#maxAttempts()}).
 * </p>
 * <p>
 *     Duplicates are removed: the same guardrail <strong>class</strong> declared by annotations or by the {@code
 *     toolOutputGuardrailClasses(..)} methods of the builder, at any level, runs once for a tool, at the position of
 *     the builder (last) when the builder names it, otherwise at its first occurrence. Guardrail
 *     <strong>instances</strong> set on the builder or on an {@link AiServiceTool} are only duplicates of themselves
 *     (the same object twice), since two instances of one class can differ in their state, and an instance and a class
 *     naming the same class both run.
 * </p>
 * <p>
 *     This annotation is unrelated to {@link OutputGuardrails}, which applies to the response of an AI service.
 *     On a class that is both an AI service and is used as a tool, each annotation keeps its own meaning. On an AI
 *     service interface, it does not guard the tools the AI service calls: it only guards a method of the interface
 *     that is itself a tool. Building an AI service whose annotation guards no tool fails with an
 *     {@link IllegalConfigurationException}.
 * </p>
 *
 * @since 1.25.0
 */
@Experimental
@Retention(RetentionPolicy.RUNTIME)
@Documented
@Target({ElementType.TYPE, ElementType.METHOD})
public @interface ToolOutputGuardrails {

    /**
     * The tool output guardrail classes to apply. They are instantiated through the same mechanism as the classes of
     * {@link OutputGuardrails}.
     *
     * @return the guardrail classes, in the order they are applied.
     */
    Class<? extends ToolOutputGuardrail>[] value();
}
