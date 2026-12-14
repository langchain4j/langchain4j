package dev.langchain4j.agent.tool;

import dev.langchain4j.Experimental;

/**
 * Per-tool setting controlling what happens with a tool's result after execution.
 * <p>
 * In the default case ({@link #TO_LLM}), every tool result is appended to the conversation
 * and sent back to the LLM for further processing — AI Service execution loop runs another turn.
 * With {@link #IMMEDIATE} or {@link #IMMEDIATE_IF_LAST}, certain tool-call patterns
 * short-circuit the loop and return tool call result(s) directly to the caller inside the
 * {@code dev.langchain4j.service.Result}.
 * <p>
 * <b>Immediate-return rule</b> applied after each LLM response: AI Service execution loop
 * returns immediately iff
 * <ol>
 *   <li>no tool in the response errored, AND</li>
 *   <li>either the last tool is {@link #IMMEDIATE_IF_LAST}, or every tool is
 *       {@link #IMMEDIATE}/{@link #IMMEDIATE_IF_LAST} (no {@link #TO_LLM} mixed in).</li>
 * </ol>
 * <p>
 * <b>Immediate return vs. reprocess for every order of behaviors</b> (no errors), as
 * exercised by {@code ReturnBehaviorCombinationsTest}:
 * <pre>
 *   [TO_LLM]                                 -&gt; reprocess
 *   [TO_LLM, TO_LLM]                         -&gt; reprocess
 *   [IMMEDIATE]                              -&gt; return immediately
 *   [IMMEDIATE, IMMEDIATE]                   -&gt; return immediately
 *   [TO_LLM, IMMEDIATE]                      -&gt; reprocess
 *   [IMMEDIATE, TO_LLM]                      -&gt; reprocess
 *   [IMMEDIATE_IF_LAST]                      -&gt; return immediately
 *   [IMMEDIATE_IF_LAST, IMMEDIATE_IF_LAST]   -&gt; return immediately
 *   [TO_LLM, IMMEDIATE_IF_LAST]              -&gt; return immediately
 *   [IMMEDIATE_IF_LAST, TO_LLM]              -&gt; reprocess
 *   [IMMEDIATE, IMMEDIATE_IF_LAST]           -&gt; return immediately
 *   [IMMEDIATE_IF_LAST, IMMEDIATE]           -&gt; return immediately
 *   [TO_LLM, IMMEDIATE, IMMEDIATE_IF_LAST]   -&gt; return immediately
 *   [TO_LLM, IMMEDIATE_IF_LAST, IMMEDIATE]   -&gt; reprocess
 *   [IMMEDIATE, TO_LLM, IMMEDIATE_IF_LAST]   -&gt; return immediately
 *   [IMMEDIATE, IMMEDIATE_IF_LAST, TO_LLM]   -&gt; reprocess
 *   [IMMEDIATE_IF_LAST, TO_LLM, IMMEDIATE]   -&gt; reprocess
 *   [IMMEDIATE_IF_LAST, IMMEDIATE, TO_LLM]   -&gt; reprocess
 * </pre>
 * <p>
 * <b>Any tool error forces reprocess</b> regardless of behaviors, so the LLM
 * can react to the error on the next turn.
 * <p>
 * If the AI Service has a chat memory, the tool results are added to it before the AI Service returns,
 * whatever the behavior, so they are sent to the LLM on later calls that use the same memory.
 * <p>
 * {@link #IMMEDIATE} and {@link #IMMEDIATE_IF_LAST} are meant for AI Service methods declaring
 * {@code dev.langchain4j.service.Result} as their return type, which holds the result of every tool.
 * A method with another return type can end with an immediate return too, with the tools of the LLM
 * response that ended the loop (the tools of the earlier responses do not count): a {@code void}
 * method returns; any other method returns {@code null} when none of these tools returned a value,
 * or the value that exactly one of them returned, when it is of the return type of the method. In
 * every other case (one of these tools is {@link #TO_LLM}, several of them returned a value, the
 * value is of another type) the invocation fails with an {@code IllegalConfigurationException}.
 */
@Experimental
public enum ReturnBehavior {

    /**
     * The tool result is sent back to the LLM for further processing — AI Service execution loop
     * continues. This is the default behavior.
     */
    TO_LLM,

    /**
     * Returns AI Service execution loop result(s) to the caller (inside the
     * {@code dev.langchain4j.service.Result}) when every tool in the response is
     * {@code IMMEDIATE} or {@link #IMMEDIATE_IF_LAST}, and no tool errored.
     * <p>
     * A single {@link #TO_LLM} tool anywhere in the response prevents the immediate return and
     * the loop runs another turn. Errors in any tool also prevent the immediate return so the
     * LLM can react to the error.
     * <p>
     * Examples (full matrix in the {@link ReturnBehavior class-level Javadoc}):
     * <pre>
     *   [IMMEDIATE]                              -&gt; return immediately
     *   [IMMEDIATE, IMMEDIATE]                   -&gt; return immediately
     *   [IMMEDIATE, IMMEDIATE_IF_LAST]           -&gt; return immediately   (every tool is IMMEDIATE/IMMEDIATE_IF_LAST)
     *   [IMMEDIATE_IF_LAST, IMMEDIATE]           -&gt; return immediately   (every tool is IMMEDIATE/IMMEDIATE_IF_LAST)
     *   [TO_LLM, IMMEDIATE]                      -&gt; reprocess
     *   [IMMEDIATE, TO_LLM]                      -&gt; reprocess
     * </pre>
     * <p>
     * For AI Service methods that do not return {@code dev.langchain4j.service.Result}, see the
     * {@link ReturnBehavior class-level Javadoc}.
     */
    IMMEDIATE,

    /**
     * Returns AI Service execution loop result(s) to the caller when this tool is positioned
     * <b>last</b> in the LLM response. Intended for tools the LLM uses to explicitly close an
     * action sequence — placing the tool last is the LLM's signal that no further LLM processing
     * is needed.
     * <p>
     * Also counts toward the all-immediate rule of {@link #IMMEDIATE}: a response made up only
     * of {@code IMMEDIATE} and/or {@code IMMEDIATE_IF_LAST} tools returns immediately regardless
     * of which one is last.
     * <p>
     * If positioned anywhere other than last, AND any other tool in the response is
     * {@link #TO_LLM}, the loop runs another turn — all tool call results (including this one)
     * are sent to the LLM. Errors in any tool also prevent the immediate return so the LLM can
     * react to the error.
     * <p>
     * Examples (full matrix in the {@link ReturnBehavior class-level Javadoc}):
     * <pre>
     *   [IMMEDIATE_IF_LAST]                      -&gt; return immediately
     *   [TO_LLM, IMMEDIATE_IF_LAST]              -&gt; return immediately   (last is IMMEDIATE_IF_LAST)
     *   [IMMEDIATE_IF_LAST, IMMEDIATE_IF_LAST]   -&gt; return immediately
     *   [IMMEDIATE_IF_LAST, IMMEDIATE]           -&gt; return immediately   (every tool is IMMEDIATE/IMMEDIATE_IF_LAST)
     *   [IMMEDIATE_IF_LAST, TO_LLM]              -&gt; reprocess  (not last; TO_LLM disqualifies all-immediate rule)
     *   [TO_LLM, IMMEDIATE_IF_LAST, IMMEDIATE]   -&gt; reprocess  (not last; TO_LLM disqualifies all-immediate rule)
     * </pre>
     * <p>
     * For AI Service methods that do not return {@code dev.langchain4j.service.Result}, see the
     * {@link ReturnBehavior class-level Javadoc}.
     */
    IMMEDIATE_IF_LAST;
}
