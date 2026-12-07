package dev.langchain4j.agent.tool;

import static java.lang.annotation.ElementType.PARAMETER;
import static java.lang.annotation.RetentionPolicy.RUNTIME;

import dev.langchain4j.Experimental;
import java.lang.annotation.Retention;
import java.lang.annotation.Target;

/**
 * If a {@link Tool} method parameter of type {@link String} is annotated with this annotation,
 * the id of the tool call ({@link ToolExecutionRequest#id()}) is injected automatically.
 * The parameter is not part of the tool's JSON schema, so the LLM does not see it.
 * <p>
 * The id is {@code null} when the LLM provider sends no id for the call.
 * <p>
 * Every run of the same call gets the same id, also when an idempotent tool runs again
 * (see {@link ToolHint#IDEMPOTENT}), so a tool can use it as an idempotency key.
 *
 * @since 1.26.0
 */
@Experimental
@Retention(RUNTIME)
@Target(PARAMETER)
public @interface ToolCallId {}
