package dev.langchain4j.mcp;

import static dev.langchain4j.internal.CompletableFutureUtils.failOnThrow;
import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;

import dev.langchain4j.Experimental;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSource;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.mcp.client.McpToolMetadataKeys;
import dev.langchain4j.service.tool.AiServiceTool;
import dev.langchain4j.service.tool.policy.ToolCallPolicy;
import dev.langchain4j.service.tool.policy.ToolCallPolicyDecision;
import dev.langchain4j.service.tool.policy.ToolCallPolicyRequest;
import dev.langchain4j.service.tool.policy.ToolCallPolicyResult;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import org.jspecify.annotations.Nullable;

/**
 * {@link ToolCallPolicy Tool call policies} for tools that come from MCP servers, such as the tools of a
 * {@link McpToolProvider}.
 * <p>
 * Set one on an AI Service, next to the tool provider. A call that must be approved suspends the invocation, which
 * needs a chat memory and methods that can return a suspension, such as {@code Result<String>}:
 * <pre>{@code
 * McpToolProvider mcpToolProvider = McpToolProvider.builder()
 *         .mcpClients(mcpClient)
 *         .build();
 *
 * Assistant assistant = AiServices.builder(Assistant.class)
 *         .chatModel(chatModel)
 *         .chatMemory(MessageWindowChatMemory.withMaxMessages(20))
 *         .toolProvider(mcpToolProvider)
 *         .toolCallPolicy(McpToolCallPolicy.requireApprovalForSideEffects())
 *         .build();
 * }</pre>
 * <b>Warning:</b> these policies rely on what an MCP server says about its own tools, which may be wrong. Use them
 * only with MCP servers you trust (see {@link #requireApprovalForSideEffects()}).
 *
 * @since 1.25.0
 */
@Experimental
public final class McpToolCallPolicy {

    private McpToolCallPolicy() {}

    /**
     * Creates a policy under which a call of an MCP tool must be approved, unless the MCP server marks the tool as
     * read-only, or as a tool that only adds data and does not interact with external entities. So calls of tools that
     * may delete or overwrite data, and of tools that change something in the outside world, such as sending an email
     * or posting a message, must be approved. Calls of other tools are allowed.
     * <p>
     * An MCP server can describe each of its tools with hints, the tool annotations of the MCP specification.
     * LangChain4j puts them into the {@link ToolSpecification#metadata() metadata} of the tool. This policy reads three
     * of them:
     * <ul>
     *     <li>{@link McpToolMetadataKeys#READ_ONLY_HINT readOnlyHint}: if {@code true}, the tool does not change its
     *     environment. Default: {@code false}.</li>
     *     <li>{@link McpToolMetadataKeys#DESTRUCTIVE_HINT destructiveHint}: if {@code true}, the tool may delete or
     *     overwrite data; if {@code false}, it only adds data. Default: {@code true}.</li>
     *     <li>{@link McpToolMetadataKeys#OPEN_WORLD_HINT openWorldHint}: if {@code true}, the tool may interact with
     *     external entities, as a web search or sending an email does; if {@code false}, it stays inside a closed
     *     domain, as a memory tool does. Default: {@code true}.</li>
     * </ul>
     * When the server does not send a hint, or sends a value that is not a boolean, the policy uses the default of the
     * MCP specification given above. So a call of an MCP tool:
     * <ul>
     *     <li>is allowed when {@code readOnlyHint} is {@code true}, whatever the other hints are;</li>
     *     <li>is allowed when {@code destructiveHint} is {@code false} and {@code openWorldHint} is {@code false};</li>
     *     <li>must be approved in every other case, also for a tool without any hints. The
     *     {@link ToolCallPolicyDecision#approvalReason() approval reason} says that the MCP server does not mark the
     *     tool as read-only, or as non-destructive and closed to external entities.</li>
     * </ul>
     * A read-only tool runs without approval even when it reaches the outside world, as a web search or fetching a URL
     * does: it changes nothing, but its arguments can carry data from the conversation to a third party. To require
     * approval for such tools, combine this policy with one that names them:
     * <pre>{@code
     * ToolCallPolicy policy = ToolCallPolicy.strictest(
     *         McpToolCallPolicy.requireApprovalForSideEffects(),
     *         ToolCallPolicy.requireApprovalFor("web_search", "fetch_url"));
     * }</pre>
     * A tool comes from an MCP server when its {@link AiServiceTool#toolSource() source} is a {@link ToolSource.Mcp},
     * as for every tool of a {@link McpToolProvider}. Calls of other tools (for example the {@code @Tool} methods of
     * your application) and of tools the AI Service does not know are allowed: this policy only judges MCP tools.
     * Combine it with other policies with {@link ToolCallPolicy#strictest(ToolCallPolicy...)}.
     * <p>
     * <b>Warning:</b> the hints are only what the MCP server says about its own tools. They are not guaranteed to be
     * correct, and a server can mark a destructive tool as read-only. The MCP specification says: "Clients should
     * never make tool use decisions based on ToolAnnotations received from untrusted servers." Use this policy only
     * with MCP servers you trust. For other servers, combine it with a stricter policy that does not depend on what
     * the server says, for example one that requires approval for some of their tools by name:
     * <pre>{@code
     * ToolCallPolicy policy = ToolCallPolicy.strictest(
     *         McpToolCallPolicy.requireApprovalForSideEffects(),
     *         ToolCallPolicy.requireApprovalFor("delete_file", "send_email"));
     * }</pre>
     * The policy works with every kind of AI Service, including asynchronous, streaming and reactive ones.
     *
     * @return the policy.
     */
    public static ToolCallPolicy requireApprovalForSideEffects() {
        return RequireApprovalForSideEffectsPolicy.INSTANCE;
    }

    /**
     * Whether {@link #requireApprovalForSideEffects()} requires approval for a call of an MCP tool with this
     * specification: {@code true} unless the hints in its {@link ToolSpecification#metadata() metadata} mark the tool as
     * read-only, or as non-destructive and closed to external entities. The rules, the defaults of missing hints and the
     * warning about servers you do not trust are the ones of {@link #requireApprovalForSideEffects()}.
     * <p>
     * For integrations with their own tool loop that decide about MCP tool calls themselves, so that they follow the
     * same rule as the policy.
     *
     * @param toolSpecification the specification of an MCP tool, as {@link McpToolProvider} gives it
     * @return {@code true} if a call of the tool must be approved
     * @since 1.25.0
     */
    public static boolean hasSideEffectsToApprove(ToolSpecification toolSpecification) {
        ensureNotNull(toolSpecification, "toolSpecification");
        Map<String, Object> metadata = toolSpecification.metadata();
        boolean readOnly = Boolean.TRUE.equals(metadata.get(McpToolMetadataKeys.READ_ONLY_HINT));
        boolean nonDestructiveAndClosedWorld = Boolean.FALSE.equals(metadata.get(McpToolMetadataKeys.DESTRUCTIVE_HINT))
                && Boolean.FALSE.equals(metadata.get(McpToolMetadataKeys.OPEN_WORLD_HINT));
        return !readOnly && !nonDestructiveAndClosedWorld;
    }

    private static final class RequireApprovalForSideEffectsPolicy implements ToolCallPolicy {

        private static final RequireApprovalForSideEffectsPolicy INSTANCE = new RequireApprovalForSideEffectsPolicy();

        private static final ToolCallPolicyDecision REQUIRE_APPROVAL = ToolCallPolicyDecision.requireApproval(
                "The MCP server does not mark this tool as read-only, or as non-destructive and closed to external "
                        + "entities.");

        @Override
        public ToolCallPolicyResult decide(ToolCallPolicyRequest request) {
            ensureNotNull(request, "request");
            return ToolCallPolicyResult.from(request.toolExecutionRequests().stream()
                    .map(call -> decide(tool(request, call)))
                    .toList());
        }

        private static @Nullable AiServiceTool tool(ToolCallPolicyRequest request, ToolExecutionRequest call) {
            return (call.name() == null) ? null : request.toolByName(call.name());
        }

        private static ToolCallPolicyDecision decide(@Nullable AiServiceTool tool) {
            if (tool == null
                    || !(tool.toolSource() instanceof ToolSource.Mcp)
                    || !hasSideEffectsToApprove(tool.toolSpecification())) {
                return ToolCallPolicyDecision.allow();
            }
            return REQUIRE_APPROVAL;
        }

        @Override
        public CompletableFuture<ToolCallPolicyResult> decideAsync(ToolCallPolicyRequest request) {
            return failOnThrow(() -> CompletableFuture.completedFuture(decide(request)));
        }

        @Override
        public String toString() {
            return "McpToolCallPolicy.requireApprovalForSideEffects()";
        }
    }
}
