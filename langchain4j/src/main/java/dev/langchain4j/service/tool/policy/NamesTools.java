package dev.langchain4j.service.tool.policy;

import java.util.Set;

/**
 * A built-in policy that applies to the tools it names, so that an AI Service can check at build time that it has
 * these tools.
 */
interface NamesTools {

    /**
     * The names of the tools the policy names, in the order they were given.
     */
    Set<String> toolNames();
}
