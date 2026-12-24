package dev.langchain4j.service.tool.loop;

import dev.langchain4j.Experimental;
import dev.langchain4j.service.tool.AiServiceTool;
import java.util.List;

/**
 * Resolves the static tools of one invocation, including tools from non-dynamic providers.
 *
 * @since 1.26.0
 */
@Experimental
@FunctionalInterface
public interface StaticToolResolver {

    /**
     * Returns the tools available at the start of the run. The runner calls this at most once,
     * on the thread calling {@link ToolLoopRunner#run}, in the current invocation scope.
     * Resolution failures fail the run. A reprompt reusing a result skips resolution.
     *
     * @since 1.26.0
     */
    List<AiServiceTool> resolve();
}
