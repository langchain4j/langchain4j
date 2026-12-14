package dev.langchain4j.service.tool.loop;

import dev.langchain4j.Experimental;

/**
 * Whether an announced call is eligible for an eager start.
 *
 * @since 1.26.0
 */
@Experimental
public sealed interface AnnouncedToolCallVerdict permits Start, WaitForResponse {

    /**
     * Allows an eager start if the other gatekeepers and the execution profile allow it.
     *
     * @since 1.26.0
     */
    static AnnouncedToolCallVerdict start() {
        return Start.INSTANCE;
    }

    /**
     * Defers execution until the complete response passes all checks.
     *
     * @since 1.26.0
     */
    static AnnouncedToolCallVerdict waitForResponse() {
        return WaitForResponse.INSTANCE;
    }
}

record Start() implements AnnouncedToolCallVerdict {
    static final Start INSTANCE = new Start();
}

record WaitForResponse() implements AnnouncedToolCallVerdict {
    static final WaitForResponse INSTANCE = new WaitForResponse();
}
