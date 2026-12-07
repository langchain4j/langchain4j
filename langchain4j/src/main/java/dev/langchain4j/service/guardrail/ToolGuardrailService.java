package dev.langchain4j.service.guardrail;

import static dev.langchain4j.internal.CompletableFutureUtils.failOnThrow;
import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;

import dev.langchain4j.Experimental;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolHint;
import dev.langchain4j.agent.tool.ToolSource;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.exception.ToolArgumentsException;
import dev.langchain4j.guardrail.Guardrail;
import dev.langchain4j.guardrail.GuardrailRequest;
import dev.langchain4j.guardrail.GuardrailRequestParams;
import dev.langchain4j.guardrail.InputGuardrailRequest;
import dev.langchain4j.guardrail.ToolInputGuardrail;
import dev.langchain4j.guardrail.ToolInputGuardrailException;
import dev.langchain4j.guardrail.ToolInputGuardrailRequest;
import dev.langchain4j.guardrail.ToolInputGuardrailResult;
import dev.langchain4j.guardrail.ToolOutputGuardrail;
import dev.langchain4j.guardrail.ToolOutputGuardrailException;
import dev.langchain4j.guardrail.ToolOutputGuardrailRequest;
import dev.langchain4j.guardrail.ToolOutputGuardrailResult;
import dev.langchain4j.guardrail.config.ToolInputGuardrailsConfig;
import dev.langchain4j.guardrail.config.ToolOutputGuardrailsConfig;
import dev.langchain4j.service.guardrail.spi.ToolGuardrailServiceBuilderFactory;
import dev.langchain4j.service.tool.AiServiceTool;
import dev.langchain4j.service.tool.ToolExecutionResult;
import dev.langchain4j.service.tool.ToolProvider;
import dev.langchain4j.spi.classloading.ClassInstanceFactory;
import dev.langchain4j.spi.classloading.ClassMetadataProviderFactory;
import java.util.List;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;
import org.jspecify.annotations.Nullable;

/**
 * Executes the tool guardrails of the tools of an AI service: the {@link ToolInputGuardrail}s, which validate or
 * rewrite the arguments of a tool call before the tool runs, and the {@link ToolOutputGuardrail}s, which validate or
 * rewrite its result before the LLM sees it. It is the tool counterpart of {@link GuardrailService}.
 * <p>
 *     <strong>Keys.</strong> The key of a tool is the {@link ToolKey} that {@link #bind(AiServiceTool)}
 *     returns for it: it is only meaningful to the service that created it. A tool provided anew for every
 *     invocation (by a {@link ToolProvider}, for example an MCP server) is bound for every
 *     invocation. The key carries the specification and the source of the tool, so the guardrail requests are built
 *     from it.
 * </p>
 * <p>
 *     <strong>Which guardrails run.</strong> The levels add up, as one chain, separately for input and output
 *     (within the class level and within the method level, the nearest declaration wins). The levels nest around the
 *     tool, with the guardrails given to the builder on the side of the LLM: they are the first to see the call of
 *     the LLM and the last to see the result it gets. The input guardrails run in this order:
 * </p>
 * <ol>
 *     <li>the guardrails given to the builder (set on the {@code AiServices} builder; they apply to every tool)</li>
 *     <li>the guardrails of the {@link ToolInputGuardrails} annotation of the class of the tool</li>
 *     <li>the guardrails of the annotation of the tool method, then the guardrails of the {@link AiServiceTool}</li>
 * </ol>
 * <p>
 *     The output guardrails run the levels in the reverse order: the guardrails of the {@link AiServiceTool}, those of
 *     the {@link ToolOutputGuardrails} annotation of the tool method, then of its class, and the guardrails given to
 *     the builder last, so that they are the last to see the result before it goes to the LLM (the note of
 *     {@link GuardedToolExecution#resultContentsForLlm(List)} is added after them). Within a level, the guardrails keep
 *     the order they are given in, in both directions.
 * </p>
 * <p>
 *     No level replaces another. This deliberately differs from the AI service guardrails of {@link GuardrailService},
 *     where the builder replaces the annotations. A guardrail that applies to every tool can skip some tools by looking
 *     at {@link ToolInputGuardrailRequest#toolName()} or {@link ToolInputGuardrailRequest#toolSource()}.
 * </p>
 * <p>
 *     A guardrail class that is given at several levels (by annotations or {@code *GuardrailClasses(..)}) runs once, at
 *     its first position for input; for output, a guardrail class given to the builder runs once, at the position of
 *     the builder (last), and any other one at its first position. Guardrail instances only count as duplicates of
 *     themselves (the same object twice), since two instances of one class can be configured differently, and an
 *     instance and a class naming the same class both run.
 * </p>
 * <p>
 *     <strong>Results.</strong> A non-fatal failure is returned as a failed result, never thrown, so that the caller
 *     can send it to the LLM as an error tool result. A fatal failure throws a
 *     {@link ToolInputGuardrailException} or a
 *     {@link ToolOutputGuardrailException} (the asynchronous methods fail their future
 *     with it). {@link #executeGuardrails(ToolKey, ToolExecutionRequest, GuardrailRequestParams, Function)} runs a
 *     whole tool call through the guardrails and applies these rules, the way
 *     {@link GuardrailService#executeGuardrails(Object, InputGuardrailRequest)} does for the AI service guardrails;
 *     {@link #executeGuardrailsAsync(ToolKey, ToolExecutionRequest, GuardrailRequestParams, Function)} is its
 *     non-blocking counterpart, for which the guardrails must implement
 *     {@link Guardrail#validateAsync(GuardrailRequest)}.
 * </p>
 * <p>
 *     <strong>Customizing.</strong> The default implementation finds the annotations of the classes of the tools
 *     through {@link ClassMetadataProviderFactory}, reads the annotations of the tool methods from the {@code Method}
 *     itself, and creates guardrails from their classes through {@link ClassInstanceFactory}, like the AI service
 *     guardrails. A framework can also replace the whole builder with a {@link ToolGuardrailServiceBuilderFactory}.
 *     An implementation must be thread-safe: one AI service runs many invocations at the same time, and the tools of
 *     one LLM response can run in parallel.
 * </p>
 * <p>
 *     This interface is separate from {@link GuardrailService}: the two kinds of guardrails share their
 *     implementation, not a public contract.
 * </p>
 *
 * @since 1.25.0
 */
@Experimental
public interface ToolGuardrailService {

    /**
     * Binds a tool to this service: resolves the tool guardrails that apply to the tool, and returns the key to run
     * them with.
     * <p>
     *     The {@link ToolInputGuardrails} / {@link ToolOutputGuardrails} annotations of a tool are read when its
     *     executor is a {@code DefaultToolExecutor}: those of its method, and those of the class hierarchy of the
     *     object the method is invoked on (for a JDK dynamic proxy, which only implements interfaces, of the class that
     *     declares the method). Any other tool gets no annotation.
     * </p>
     * <p>
     *     A framework that runs its own tool loop, and has no {@code Method} for a tool, passes the guardrails of the
     *     class and of the method of the tool as the guardrails of the {@link AiServiceTool}, and binds a tool whose
     *     executor is not a {@code DefaultToolExecutor}: no annotation is read then, and the chain of the tool is the
     *     {@link AiServiceTool} guardrails and the guardrails given to the builder (see {@link ToolGuardrailService}
     *     for the order). For input, it passes the class guardrails before the method guardrails, and for output the
     *     method guardrails before the class guardrails. Guardrail instances only count as duplicates of themselves,
     *     so it leaves out the guardrails it already gave to the builder. It binds every tool once, and binds again a
     *     tool whose guardrails change: a key keeps the guardrails the tool had when it was bound.
     * </p>
     *
     * @param tool The tool. Must not be null.
     * @return The {@link ToolKey} that identifies this tool to this service: pass it to
     *         {@link #executeInputGuardrails(ToolKey, ToolInputGuardrailRequest)},
     *         {@link #executeOutputGuardrails(ToolKey, ToolOutputGuardrailRequest)}, their asynchronous variants,
     *         {@link #hasInputGuardrails(ToolKey)} / {@link #hasOutputGuardrails(ToolKey)} and
     *         {@link #executeGuardrails(ToolKey, ToolExecutionRequest, GuardrailRequestParams, Function)}. It carries
     *         the specification and the source of the tool, is only meaningful to the service that returned it, and is
     *         never {@code null}. A tool without guardrails also gets a key, and running its guardrails returns a
     *         success. The default implementation rejects, with an {@link IllegalArgumentException}, a {@code null}
     *         key and any key it did not return itself, including a key of another service built the same way.
     */
    ToolKey bind(AiServiceTool tool);

    /**
     * The configuration of the input guardrails of the tools, which also sets the arguments rewrite note of
     * {@link GuardedToolExecution#resultContentsForLlm(List)}.
     *
     * @return The configuration, the default one if none was given, never {@code null}.
     */
    ToolInputGuardrailsConfig toolInputGuardrailsConfig();

    /**
     * The configuration of the output guardrails of the tools, which sets {@link ToolOutputGuardrailsConfig#maxAttempts()}
     * of an idempotent tool (see {@link ToolKey#toolHints()}).
     *
     * @return The configuration, the default one if none was given, never {@code null}.
     * @since 1.26.0
     */
    default ToolOutputGuardrailsConfig toolOutputGuardrailsConfig() {
        return ToolOutputGuardrailsConfig.builder().build();
    }

    /**
     * Executes the input guardrails of the tool.
     *
     * @param key     The key {@link #bind(AiServiceTool)} returned for the tool. Must not be null.
     * @param request The request to validate. Must not be null, and must carry the tool name, the specification and
     *                the source of the key.
     * @return The result, a success if the tool has no input guardrails. A non-fatal failure is returned, not thrown.
     * @throws ToolInputGuardrailException for a fatal failure
     * @throws IllegalArgumentException if the key was not returned by this service, or the request does not carry the
     *                                  tool name, the specification and the source of the key
     */
    ToolInputGuardrailResult executeInputGuardrails(ToolKey key, ToolInputGuardrailRequest request);

    /**
     * Non-blocking counterpart of {@link #executeInputGuardrails(ToolKey, ToolInputGuardrailRequest)}: nothing is
     * thrown, a fatal failure, an invalid key or a request that does not match the key fails the returned future.
     *
     * @param key     The key {@link #bind(AiServiceTool)} returned for the tool. Must not be null.
     * @param request The request to validate. Must not be null, and must carry the tool name, the specification and
     *                the source of the key.
     * @return A future of the result.
     */
    CompletableFuture<ToolInputGuardrailResult> executeInputGuardrailsAsync(
            ToolKey key, ToolInputGuardrailRequest request);

    /**
     * Executes the output guardrails of the tool.
     *
     * @param key     The key {@link #bind(AiServiceTool)} returned for the tool. Must not be null.
     * @param request The request to validate. Must not be null, and must carry the tool name, the specification and
     *                the source of the key.
     * @return The result, a success if the tool has no output guardrails. A non-fatal failure is returned, not thrown.
     * @throws ToolOutputGuardrailException for a fatal failure
     * @throws IllegalArgumentException if the key was not returned by this service, or the request does not carry the
     *                                  tool name, the specification and the source of the key
     */
    ToolOutputGuardrailResult executeOutputGuardrails(ToolKey key, ToolOutputGuardrailRequest request);

    /**
     * Non-blocking counterpart of {@link #executeOutputGuardrails(ToolKey, ToolOutputGuardrailRequest)}: nothing is
     * thrown, a fatal failure, an invalid key or a request that does not match the key fails the returned future.
     *
     * @param key     The key {@link #bind(AiServiceTool)} returned for the tool. Must not be null.
     * @param request The request to validate. Must not be null, and must carry the tool name, the specification and
     *                the source of the key.
     * @return A future of the result.
     */
    CompletableFuture<ToolOutputGuardrailResult> executeOutputGuardrailsAsync(
            ToolKey key, ToolOutputGuardrailRequest request);

    /**
     * Whether the tool has input guardrails.
     *
     * @param key The key {@link #bind(AiServiceTool)} returned for the tool. Must not be null.
     * @return {@code true} if at least one input guardrail applies to the tool.
     */
    boolean hasInputGuardrails(ToolKey key);

    /**
     * Whether the tool has output guardrails.
     *
     * @param key The key {@link #bind(AiServiceTool)} returned for the tool. Must not be null.
     * @return {@code true} if at least one output guardrail applies to the tool.
     */
    boolean hasOutputGuardrails(ToolKey key);

    /**
     * The first step of {@link #executeGuardrails(ToolKey, ToolExecutionRequest, GuardrailRequestParams, Function)}:
     * runs the input guardrails of a tool call, blocking, with the same rules. AI services run the two steps apart, so
     * that a tool call policy can decide about the calls of a round between them; they always call the steps, never
     * {@code executeGuardrails}. Override the steps to change how the tool guardrails run in AI services.
     *
     * @param key           The key {@link #bind(AiServiceTool)} returned for the tool. Must not be null.
     * @param request       The tool call of the LLM. Must not be null.
     * @param requestParams The parameters of the guardrail requests: those of the AI service invocation. Must not be
     *                      null.
     * @return What the input guardrails decided: the call as they left it, and for a call they rejected with a
     * non-fatal failure, the execution to report.
     * @throws ToolInputGuardrailException for a fatal failure
     * @throws ToolArgumentsException      thrown by an input guardrail, as is
     * @throws IllegalArgumentException    if a parameter is {@code null}, or the key is not the key of the tool that
     *                                     {@code request} calls
     */
    default GuardedToolInput guardInput(
            ToolKey key, ToolExecutionRequest request, GuardrailRequestParams requestParams) {
        ensureStepArguments(key, request, requestParams);
        return ToolGuardrailSteps.guardInput(this, key, request, requestParams);
    }

    /**
     * Non-blocking counterpart of {@link #guardInput(ToolKey, ToolExecutionRequest, GuardrailRequestParams)}: nothing is thrown, every failure fails the returned future, and canceling it cancels
     * the guardrails in flight.
     *
     * @param key           The key {@link #bind(AiServiceTool)} returned for the tool. Must not be null.
     * @param request       The tool call of the LLM. Must not be null.
     * @param requestParams The parameters of the guardrail requests. Must not be null.
     * @return A future of what the input guardrails decided. It fails with an {@link IllegalArgumentException} if a
     * parameter is {@code null}, or the key is not the key of the tool that {@code request} calls.
     */
    default CompletableFuture<GuardedToolInput> guardInputAsync(
            ToolKey key, ToolExecutionRequest request, GuardrailRequestParams requestParams) {
        try {
            ensureStepArguments(key, request, requestParams);
        } catch (IllegalArgumentException e) {
            return CompletableFuture.failedFuture(e);
        }
        return ToolGuardrailSteps.guardInputAsync(this, key, request, requestParams);
    }

    /**
     * The second step of {@link #executeGuardrails(ToolKey, ToolExecutionRequest, GuardrailRequestParams, Function)},
     * for a call that passed its input guardrails: runs {@code tool} with the call as the input guardrails left it,
     * then the output guardrails, blocking, with the same rules (including the note that tells the LLM that an input
     * guardrail changed the arguments of its call).
     *
     * @param key            The key {@link #bind(AiServiceTool)} returned for the tool. Must not be null.
     * @param request        The tool call of the LLM. Must not be null.
     * @param guardedRequest The call as the input guardrails left it (see
     *                       {@link GuardedToolInput#toolExecutionRequest()}). Must not be null.
     * @param requestParams  The parameters of the guardrail requests. Must not be null.
     * @param tool           Executes the tool for the request it is given and returns its result. Must not be null.
     * @return The request the tool ran with, and the result to send to the LLM.
     * @throws ToolOutputGuardrailException for a fatal failure; an exception thrown by {@code tool} propagates as is
     * @throws IllegalArgumentException     if a parameter is {@code null}, or the key is not the key of the tool that
     *                                      {@code request} calls; then {@code tool} does not run
     */
    default GuardedToolExecution executeToolAndOutputGuardrails(
            ToolKey key,
            ToolExecutionRequest request,
            ToolExecutionRequest guardedRequest,
            GuardrailRequestParams requestParams,
            Function<ToolExecutionRequest, ToolExecutionResult> tool) {
        ensureStepArguments(key, request, requestParams);
        ensureNotNull(guardedRequest, "guardedRequest");
        ensureNotNull(tool, "tool");
        return ToolGuardrailSteps.executeToolAndOutputGuardrails(
                this, key, request, guardedRequest, requestParams, tool);
    }

    /**
     * Non-blocking counterpart of {@link #executeToolAndOutputGuardrails(ToolKey, ToolExecutionRequest,
     * ToolExecutionRequest, GuardrailRequestParams, Function)}: nothing is thrown, every failure fails the returned
     * future, and canceling it cancels the tool or the output guardrails in flight. Nothing moves to another thread:
     * {@code tool} is started on the calling thread.
     *
     * @param key            The key {@link #bind(AiServiceTool)} returned for the tool. Must not be null.
     * @param request        The tool call of the LLM. Must not be null.
     * @param guardedRequest The call as the input guardrails left it. Must not be null.
     * @param requestParams  The parameters of the guardrail requests. Must not be null.
     * @param tool           Starts the tool for the request it is given and returns the future of its result. Must
     *                       not be null.
     * @return A future of the request the tool ran with and of the result to send to the LLM. It fails with an
     * {@link IllegalArgumentException}, without starting {@code tool}, if a parameter is {@code null}, or the key is
     * not the key of the tool that {@code request} calls.
     */
    default CompletableFuture<GuardedToolExecution> executeToolAndOutputGuardrailsAsync(
            ToolKey key,
            ToolExecutionRequest request,
            ToolExecutionRequest guardedRequest,
            GuardrailRequestParams requestParams,
            Function<ToolExecutionRequest, CompletableFuture<ToolExecutionResult>> tool) {
        try {
            ensureStepArguments(key, request, requestParams);
            ensureNotNull(guardedRequest, "guardedRequest");
            ensureNotNull(tool, "tool");
        } catch (IllegalArgumentException e) {
            return CompletableFuture.failedFuture(e);
        }
        return ToolGuardrailSteps.executeToolAndOutputGuardrailsAsync(
                this, key, request, guardedRequest, requestParams, tool);
    }

    /**
     * Executes a tool call through the tool guardrails of the tool: the input guardrails, then {@code tool}, then the
     * output guardrails, with {@link #guardInput(ToolKey, ToolExecutionRequest, GuardrailRequestParams)}
     * and {@link #executeToolAndOutputGuardrails(ToolKey, ToolExecutionRequest, ToolExecutionRequest,
     * GuardrailRequestParams, Function)}. AI services call those steps themselves, not this method. It is the tool counterpart of {@link GuardrailService#executeGuardrails(Object,
     * InputGuardrailRequest)}: it builds the guardrail requests and turns the guardrail
     * results into the request the tool runs with and the result to send to the LLM. One thing is left to the caller:
     * the contents of the result it sends to the LLM, and the text that replaces the result when the call is rolled
     * back, go through {@link GuardedToolExecution#resultContentsForLlm(List)}, which adds the note that tells the LLM
     * that an input guardrail changed the arguments of its call.
     * <ul>
     *     <li>Without guardrails for the tool, {@code tool} runs with {@code request}, and its result is returned as
     *     is.</li>
     *     <li>An input guardrail that rewrites the arguments changes the request that {@code tool} runs with, and
     *     {@link GuardedToolExecution#toolExecutionRequest()}.</li>
     *     <li>A non-fatal input failure does not run {@code tool}: the result is an error result whose text is the
     *     failure message, verbatim, and the request carries the arguments as the guardrails that ran before the
     *     failure left them.</li>
     *     <li>The output guardrails also run on an error result of {@code tool}. A rewrite replaces the contents and
     *     the error flag of the result, keeps its attributes, and drops its raw {@link ToolExecutionResult#result()},
     *     which no longer matches what the LLM sees. A non-fatal output failure replaces the result with an error
     *     result whose text is the failure message, verbatim.</li>
     *     <li>A fatal failure throws a {@link ToolInputGuardrailException} or a
     *     {@link ToolOutputGuardrailException}. It is thrown outside {@code tool}, so the
     *     error handling of the tool does not see it. An exception thrown by {@code tool} propagates as is. The
     *     {@code toolExecutionRequest()} of the exception gives the call it stopped: for the input stage with the
     *     arguments as the guardrails before the failure left them, for the output stage as the tool ran with
     *     it.</li>
     *     <li>A {@link ToolArgumentsException} thrown by an input guardrail, for example by
     *     {@link ToolInputGuardrailRequest#toolArgumentsAsMap()} for arguments that cannot be parsed, is not a guardrail
     *     failure: {@code tool} does not run, and the exception is thrown as is, so that the caller handles it like an
     *     arguments error of the tool.</li>
     * </ul>
     *
     * @param key           The key {@link #bind(AiServiceTool)} returned for the tool. It also gives the
     *                      specification and the source of the tool to the guardrail requests. Must not be null.
     * @param request       The tool call of the LLM. Must not be null.
     * @param requestParams The parameters of the guardrail requests: those of the AI service invocation, so the tool
     *                      guardrails see the same context as the AI service guardrails and their events reach the
     *                      listeners of the invocation. Must not be null.
     * @param tool          Executes the tool for the request it is given (the call, or the call as the input
     *                      guardrails rewrote it) and returns its result. Must not be null.
     * @return The request as the input guardrails left it, and the result to send to the LLM.
     * @throws IllegalArgumentException if a parameter is {@code null}, the key is one this service rejects (see
     *                                  {@link #bind(AiServiceTool)}), or the key is not the key of the tool
     *                                  that {@code request} calls
     */
    default GuardedToolExecution executeGuardrails(
            ToolKey key,
            ToolExecutionRequest request,
            GuardrailRequestParams requestParams,
            Function<ToolExecutionRequest, ToolExecutionResult> tool) {

        ensureNotNull(key, "key");
        ensureNotNull(request, "request");
        ensureNotNull(requestParams, "requestParams");
        ensureNotNull(tool, "tool");
        ensureKeyOfTheCalledTool(key, request);

        return ToolGuardrailSteps.guard(this, key, request, requestParams, tool);
    }

    private static void ensureStepArguments(
            ToolKey key, ToolExecutionRequest request, GuardrailRequestParams requestParams) {
        ensureNotNull(key, "key");
        ensureNotNull(request, "request");
        ensureNotNull(requestParams, "requestParams");
        ensureKeyOfTheCalledTool(key, request);
    }

    private static void ensureKeyOfTheCalledTool(ToolKey key, ToolExecutionRequest request) {
        if (!key.toolName().equals(request.name())) {
            throw new IllegalArgumentException("The key of the tool '%s' was given for a call of the tool '%s'"
                    .formatted(key.toolName(), request.name()));
        }
    }

    /**
     * Non-blocking counterpart of {@link #executeGuardrails(ToolKey, ToolExecutionRequest, GuardrailRequestParams,
     * Function)}, with the same rules, for the asynchronous ({@code CompletableFuture}) and reactive
     * ({@code Flow.Publisher}) AI service modes. The guardrails run with
     * {@link #executeInputGuardrailsAsync(ToolKey, ToolInputGuardrailRequest)} and
     * {@link #executeOutputGuardrailsAsync(ToolKey, ToolOutputGuardrailRequest)}, so a guardrail that
     * overrides {@link Guardrail#validateAsync(GuardrailRequest)}
     * does not block the calling thread.
     * <p>
     *     Nothing is thrown from this method: a fatal guardrail failure, an exception thrown by a guardrail or by
     *     {@code tool} (including the {@link ToolArgumentsException} of an input
     *     guardrail), a failed future of {@code tool}, a {@code null} parameter, a key this service rejects and a key
     *     of another tool than the one {@code request} calls all fail the returned future. Canceling the returned
     *     future cancels the guardrails or the tool in flight.
     * </p>
     * <p>
     *     Nothing moves to another thread here: {@code tool} is called on the thread that completes the input
     *     guardrails (the calling thread when the tool has none, or when they complete at once), and the returned
     *     future completes on the thread that completes the last stage. A guardrail whose {@code validateAsync}
     *     completes on a thread of its own (an I/O thread, for example) therefore runs {@code tool}, and what the caller
     *     chains to the returned future, on that thread: a caller that must run the tool on its own executor starts it
     *     there in {@code tool}, and moves back to it when the returned future completes.
     * </p>
     *
     * @param key           The key {@link #bind(AiServiceTool)} returned for the tool. It also gives the
     *                      specification and the source of the tool to the guardrail requests. Must not be null.
     * @param request       The tool call of the LLM. Must not be null.
     * @param requestParams The parameters of the guardrail requests: those of the AI service invocation. Must not be
     *                      null.
     * @param tool          Starts the tool for the request it is given (the call, or the call as the input
     *                      guardrails rewrote it) and returns the future of its result. Must not be null.
     * @return A future of the request as the input guardrails left it and of the result to send to the LLM.
     */
    default CompletableFuture<GuardedToolExecution> executeGuardrailsAsync(
            ToolKey key,
            ToolExecutionRequest request,
            GuardrailRequestParams requestParams,
            Function<ToolExecutionRequest, CompletableFuture<ToolExecutionResult>> tool) {

        return failOnThrow(() -> {
            ensureNotNull(key, "key");
            ensureNotNull(request, "request");
            ensureNotNull(requestParams, "requestParams");
            ensureNotNull(tool, "tool");
            ensureKeyOfTheCalledTool(key, request);

            return ToolGuardrailSteps.guardAsync(this, key, request, requestParams, tool);
        });
    }

    /**
     * Creates a builder of {@link ToolGuardrailService}. If a {@link ToolGuardrailServiceBuilderFactory} is found by
     * {@link ServiceLoader}, the first one found provides the builder; otherwise the default builder is used.
     *
     * @param aiServiceClass The class of the AI service whose tools are guarded. Must not be null.
     * @return The builder.
     */
    static Builder builder(Class<?> aiServiceClass) {
        return ServiceLoader.load(ToolGuardrailServiceBuilderFactory.class)
                .findFirst()
                .map(builderFactory -> builderFactory.getBuilder(aiServiceClass))
                .orElseGet(() -> new ToolGuardrailServiceBuilder(aiServiceClass));
    }

    /**
     * Identifies a tool to the {@link ToolGuardrailService} that bound it (see {@link #bind(AiServiceTool)}),
     * as the key of the {@code execute*} and {@code has*} methods. It carries the specification and the source of the
     * tool, which the guardrail requests are built from. It is only meaningful to the service that bound it: what else
     * it holds is up to the implementation of the service.
     *
     * @since 1.25.0
     */
    @Experimental
    interface ToolKey {
        /**
         * The specification of the tool, as the LLM sees it.
         *
         * @return The specification, never {@code null}.
         */
        ToolSpecification toolSpecification();

        /**
         * Where the tool comes from.
         *
         * @return The source, never {@code null}.
         */
        ToolSource toolSource();

        /**
         * The name of the tool, as the LLM sees it.
         *
         * @return The name of the tool.
         */
        default String toolName() {
            return toolSpecification().name();
        }

        /**
         * The {@link AiServiceTool#hints() hints} of the tool. {@link ToolHint#IDEMPOTENT} lets an idempotent tool run
         * again when its output guardrails reject its result (see {@link ToolOutputGuardrailsConfig#maxAttempts()}).
         * <p>
         * This is a default method, so keys written before it was added keep working: they return no hints, and their
         * tools never run again.
         *
         * @return The hints, never {@code null}.
         * @since 1.26.0
         */
        default Set<ToolHint> toolHints() {
            return Set.of();
        }
    }

    /**
     * Builds a {@link ToolGuardrailService}. The guardrails and the guardrail classes it is given apply to every tool;
     * the input ones run first and the output ones last (see {@link ToolGuardrailService}). The configurations apply
     * to the executors of every tool.
     * Setting guardrails, or guardrail classes, replaces what was set before, and {@code null} clears them.
     *
     * @since 1.25.0
     */
    @Experimental
    interface Builder {

        /**
         * Configures the input guardrails of every tool.
         *
         * @param config The configuration for the input guardrails. Must not be null.
         * @return This builder.
         * @throws IllegalArgumentException if {@code config} is null.
         */
        Builder inputGuardrailsConfig(ToolInputGuardrailsConfig config);

        /**
         * Configures the output guardrails of every tool.
         *
         * @param config The configuration for the output guardrails. Must not be null.
         * @return This builder.
         * @throws IllegalArgumentException if {@code config} is null.
         */
        Builder outputGuardrailsConfig(ToolOutputGuardrailsConfig config);

        /**
         * Sets the classes of the input guardrails that apply to every tool, replacing the ones set before.
         *
         * @param guardrailClasses The classes of the input guardrails. May be {@code null}.
         * @param <I> The type of the input guardrails
         * @return This builder.
         */
        <I extends ToolInputGuardrail> Builder inputGuardrailClasses(
                @Nullable List<Class<? extends I>> guardrailClasses);

        /**
         * Sets the classes of the input guardrails that apply to every tool, replacing the ones set before.
         *
         * @param guardrailClasses The classes of the input guardrails. May be {@code null}.
         * @param <I> The type of the input guardrails
         * @return This builder.
         */
        @SuppressWarnings("unchecked")
        default <I extends ToolInputGuardrail> Builder inputGuardrailClasses(Class<? extends I>... guardrailClasses) {
            return inputGuardrailClasses((guardrailClasses != null) ? List.of(guardrailClasses) : null);
        }

        /**
         * Sets the classes of the output guardrails that apply to every tool, replacing the ones set before.
         *
         * @param guardrailClasses The classes of the output guardrails. May be {@code null}.
         * @param <O> The type of the output guardrails
         * @return This builder.
         */
        <O extends ToolOutputGuardrail> Builder outputGuardrailClasses(
                @Nullable List<Class<? extends O>> guardrailClasses);

        /**
         * Sets the classes of the output guardrails that apply to every tool, replacing the ones set before.
         *
         * @param guardrailClasses The classes of the output guardrails. May be {@code null}.
         * @param <O> The type of the output guardrails
         * @return This builder.
         */
        @SuppressWarnings("unchecked")
        default <O extends ToolOutputGuardrail> Builder outputGuardrailClasses(Class<? extends O>... guardrailClasses) {
            return outputGuardrailClasses((guardrailClasses != null) ? List.of(guardrailClasses) : null);
        }

        /**
         * Sets the input guardrails that apply to every tool, replacing the ones set before.
         *
         * @param guardrails The input guardrails. May be {@code null}.
         * @param <I> The type of the input guardrails
         * @return This builder.
         */
        <I extends ToolInputGuardrail> Builder inputGuardrails(@Nullable List<I> guardrails);

        /**
         * Sets the input guardrails that apply to every tool, replacing the ones set before.
         *
         * @param guardrails The input guardrails. May be {@code null}.
         * @param <I> The type of the input guardrails
         * @return This builder.
         */
        @SuppressWarnings("unchecked")
        default <I extends ToolInputGuardrail> Builder inputGuardrails(I... guardrails) {
            return inputGuardrails((guardrails != null) ? List.of(guardrails) : null);
        }

        /**
         * Sets the output guardrails that apply to every tool, replacing the ones set before.
         *
         * @param guardrails The output guardrails. May be {@code null}.
         * @param <O> The type of the output guardrails
         * @return This builder.
         */
        <O extends ToolOutputGuardrail> Builder outputGuardrails(@Nullable List<O> guardrails);

        /**
         * Sets the output guardrails that apply to every tool, replacing the ones set before.
         *
         * @param guardrails The output guardrails. May be {@code null}.
         * @param <O> The type of the output guardrails
         * @return This builder.
         */
        @SuppressWarnings("unchecked")
        default <O extends ToolOutputGuardrail> Builder outputGuardrails(O... guardrails) {
            return outputGuardrails((guardrails != null) ? List.of(guardrails) : null);
        }

        /**
         * Builds the service.
         *
         * @return The service, configured with the guardrails and the configurations the builder was given.
         */
        ToolGuardrailService build();
    }
}
