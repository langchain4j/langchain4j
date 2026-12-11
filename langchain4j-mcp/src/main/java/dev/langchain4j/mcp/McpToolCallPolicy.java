package dev.langchain4j.mcp;

import static dev.langchain4j.internal.CompletableFutureUtils.failOnThrow;
import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;

import dev.langchain4j.Experimental;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolHint;
import dev.langchain4j.agent.tool.ToolSource;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.mcp.client.DefaultMcpClient;
import dev.langchain4j.mcp.client.McpClient;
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
 * Set one on an AI Service, next to the tool provider. A call that must be approved, and that no automatic tool call
 * approver approves or rejects first, suspends the invocation, which needs a chat memory and methods that can return
 * a suspension, such as {@code Result<String>}:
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
 * These policies rely on what an MCP server says about its own tools, which may be wrong, so they do it only for the
 * servers you trust (see {@link #requireApprovalForSideEffects()}).
 *
 * @since 1.25.0
 * @deprecated use {@link ToolCallPolicy#requireApprovalForSideEffects()} instead. It applies the same rule to the
 * {@link AiServiceTool#hints() hints} of every tool: {@link McpToolProvider} gives the tools of a trusted MCP server the
 * hints of their tool annotations, and the tools of other MCP servers no hints. The difference: this class judges only
 * MCP tools and allows every other call, while {@link ToolCallPolicy#requireApprovalForSideEffects()} also requires
 * approval for the calls of your own tools ({@code @Tool} methods and programmatic tools) that have no hints, or hints
 * that are not enough. Give your own tools hints with {@link Tool#hints()} or {@link AiServiceTool.Builder#hints(ToolHint...)}.
 * This class will be removed in a later version.
 */
@Experimental
@Deprecated(since = "1.26.0", forRemoval = true)
public final class McpToolCallPolicy {

    static final String TRUSTED_TOOL_HINTS = McpToolProvider.TRUSTED_TOOL_HINTS;

    private McpToolCallPolicy() {}

    /**
     * Creates a policy under which a call of an MCP tool must be approved, unless a trusted MCP server marks the tool
     * as read-only, or as a tool that only adds data and does not interact with external entities. So calls of tools
     * that may delete or overwrite data, and of tools that change something in the outside world, such as sending an
     * email or posting a message, must be approved. Calls of other tools are allowed.
     * <p>
     * The policy relies on the hints of a server only when its client trusts them, which is not the default: set
     * {@link DefaultMcpClient.Builder#trustToolHints(boolean) trustToolHints(true)} on the client of each server you
     * control or trust (see {@link McpClient#trustsToolHints()}). The MCP specification says: "clients MUST consider
     * tool annotations to be untrusted unless they come from trusted servers". A call of a tool of any other MCP server
     * must be approved, whatever its hints say:
     * <pre>{@code
     * McpClient trustedClient = DefaultMcpClient.builder()
     *         .key("my-server")
     *         .transport(trustedTransport)
     *         .trustToolHints(true)
     *         .build();
     * }</pre>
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
     * A hint that the tool annotations do not have, but that the tool's {@code _meta} has with a boolean value, is used
     * in the same way. When the server does not send a hint, or sends a value that is not a boolean, the policy uses the
     * default of the MCP specification given above. So a call of an MCP tool:
     * <ul>
     *     <li>must be approved when its client does not trust the hints of its server. The
     *     {@link ToolCallPolicyDecision#approvalRequiredReason() approval reason} says that the hints of the MCP server
     *     are not trusted;</li>
     *     <li>is allowed when {@code readOnlyHint} is {@code true}, whatever the other hints are;</li>
     *     <li>is allowed when {@code destructiveHint} is {@code false} and {@code openWorldHint} is {@code false};</li>
     *     <li>must be approved in every other case, also for a tool without any hints. The approval reason says that the
     *     MCP server does not mark the tool as read-only, or as non-destructive and closed to external entities.</li>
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
     * your application, or MCP tools given to the AI Service as a map of tools, not with a tool provider) and of tools
     * the AI Service does not know are allowed: this policy only judges MCP tools.
     * Combine it with other policies with {@link ToolCallPolicy#strictest(ToolCallPolicy...)}.
     * <p>
     * <b>Warning:</b> the hints are only what the MCP server says about its own tools. They are not guaranteed to be
     * correct, and a server can mark a destructive tool as read-only. Trust the hints only of servers you control or
     * trust. To require approval for some tools of a trusted server whatever their hints say, combine this policy
     * with one that names them:
     * <pre>{@code
     * ToolCallPolicy policy = ToolCallPolicy.strictest(
     *         McpToolCallPolicy.requireApprovalForSideEffects(),
     *         ToolCallPolicy.requireApprovalFor("delete_file", "send_email"));
     * }</pre>
     * The policy works with every kind of AI Service, including asynchronous, streaming and reactive ones.
     *
     * @return the policy.
     * @deprecated use {@link ToolCallPolicy#requireApprovalForSideEffects()} instead, which reads the
     * {@link AiServiceTool#hints() hints} that {@link McpToolProvider} gives the tools of trusted MCP servers. Unlike this
     * policy, it also requires approval for the calls of tools that are not MCP tools when they have no hints, or hints
     * that are not enough: give them hints with {@link Tool#hints()} or
     * {@link AiServiceTool.Builder#hints(ToolHint...)}. This method will be removed in a later version.
     */
    @Deprecated(since = "1.26.0", forRemoval = true)
    public static ToolCallPolicy requireApprovalForSideEffects() {
        return RequireApprovalForSideEffectsPolicy.INSTANCE;
    }

    /**
     * Whether the hints in the {@link ToolSpecification#metadata() metadata} of an MCP tool leave a side effect to
     * approve: {@code true} unless they mark the tool as read-only, or as non-destructive and closed to external
     * entities. The rules and the defaults of missing hints are the ones of {@link #requireApprovalForSideEffects()}.
     * <p>
     * For integrations with their own tool loop that decide about MCP tool calls themselves, so that they follow the
     * same rule as the policy. This method reads only the hints: it does not check whether they can be trusted. Like
     * the policy, allow a call without approval only when the client of the tool
     * {@link McpClient#trustsToolHints() trusts the hints} of its server and this method returns {@code false}:
     * <pre>{@code
     * boolean approvalRequired = !mcpClient.trustsToolHints()
     *         || McpToolCallPolicy.hasSideEffectsToApprove(toolSpecification);
     * }</pre>
     *
     * @param toolSpecification the specification of an MCP tool, as {@link McpToolProvider} gives it
     * @return {@code true} if a call of the tool must be approved
     * @since 1.25.0
     * @deprecated use the {@link AiServiceTool#hints() hints} of the tools that {@link McpToolProvider} gives instead:
     * they are empty for the tools of an MCP server whose hints are not trusted, so a call has no side effect to
     * approve when its tool's hints contain {@link ToolHint#READ_ONLY}, or both {@link ToolHint#NON_DESTRUCTIVE} and
     * {@link ToolHint#CLOSED_WORLD}, the rule of {@link ToolCallPolicy#requireApprovalForSideEffects()}. This method
     * will be removed in a later version.
     */
    @Deprecated(since = "1.26.0", forRemoval = true)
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

        private static final ToolCallPolicyDecision REQUIRE_APPROVAL_UNTRUSTED = ToolCallPolicyDecision.requireApproval(
                "The hints of this MCP server about its tools are not trusted.");

        @Override
        public ToolCallPolicyResult decide(ToolCallPolicyRequest request) {
            ensureNotNull(request, "request");
            return ToolCallPolicyResult.from(request.toolCalls().stream()
                    .map(call -> decide(call.tool()))
                    .toList());
        }

        private static ToolCallPolicyDecision decide(@Nullable AiServiceTool tool) {
            if (tool == null || !(tool.toolSource() instanceof ToolSource.Mcp)) {
                return ToolCallPolicyDecision.allow();
            }
            ToolSpecification toolSpecification = tool.toolSpecification();
            if (!Boolean.TRUE.equals(toolSpecification.metadata().get(TRUSTED_TOOL_HINTS))) {
                return REQUIRE_APPROVAL_UNTRUSTED;
            }
            return hasSideEffectsToApprove(toolSpecification) ? REQUIRE_APPROVAL : ToolCallPolicyDecision.allow();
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
