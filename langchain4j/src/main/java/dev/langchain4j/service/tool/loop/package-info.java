/**
 * Framework entry point for the AI Service tool loop.
 * <p>
 * Share a {@link dev.langchain4j.service.tool.loop.ToolLoopConfig} across invocations of one service.
 * For each invocation, build a fresh {@link dev.langchain4j.service.tool.loop.ToolLoopRequest}
 * and pass it to {@link dev.langchain4j.service.tool.loop.ToolLoopRunner#run}.
 * The caller stores the system and user messages in chat memory before starting the run.
 * If the model should see a different user message, supply it in the first request and set
 * {@link dev.langchain4j.service.tool.loop.ToolLoopRequest.Builder#userMessageForModel}
 * for follow-up requests built from memory.
 * The runner records AI messages and tool results, checks the round limit, runs tool guardrails and
 * policies, and asks the framework's model invoker for each response.
 * Tool guardrails run only when the configuration has a
 * {@link dev.langchain4j.service.tool.loop.ToolLoopConfig#toolGuardrailService() tool guardrail service}.
 * Without one, a run fails if a tool has guardrails set on its {@link dev.langchain4j.service.tool.AiServiceTool}.
 * Guardrails declared only by annotation are not detected and are skipped.
 * When tool approval is enabled, a policy can suspend a call to an unknown tool even when
 * no tools were registered.
 * <p>
 * Supply a first request without adding the loop's tools. The runner resolves static tools once
 * and refreshes dynamic providers between rounds. A tool-aware output guardrail reprompt can start
 * from a response and reuse the original run's tools with a fresh round budget. To resume a
 * suspension, supply the approval response, chat memory and invocation parameters.
 * <p>
 * Streaming adapters deliver model events themselves and announce complete calls to the runner.
 * The runner holds the latest announced call until the next distinct announcement or the full response.
 * A response with tool calls cut off by the output token limit fails with
 * {@link dev.langchain4j.exception.ResponseTruncatedException} before the reply enters chat memory.
 * The runner waits for earlier calls that already started and handles cancellation and compensation.
 * Register a
 * {@link dev.langchain4j.service.tool.loop.ToolExecutionObserver} for the whole service and a
 * {@link dev.langchain4j.service.tool.loop.ToolLoopObserver} for an individual invocation.
 * The service observer runs first for events that both receive. Handle each
 * {@link dev.langchain4j.service.tool.loop.ToolLoopResult} ending, including a fallback for future endings.
 * The caller evaluates output guardrails on the final answer.
 *
 * @since 1.27.0
 */
@dev.langchain4j.Experimental
package dev.langchain4j.service.tool.loop;
