package dev.langchain4j.service.guardrail.lookalike;

import dev.langchain4j.service.guardrail.ToolInputGuardrails;

/**
 * A class with a package-private method that a subclass in another package cannot override, so its annotation must not
 * reach the methods of such a subclass.
 */
public class ParentWithAPackagePrivateLookalike {

    @ToolInputGuardrails({})
    String lookup() {
        return "parent";
    }
}
