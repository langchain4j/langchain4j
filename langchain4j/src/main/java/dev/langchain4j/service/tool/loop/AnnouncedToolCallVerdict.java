package dev.langchain4j.service.tool.loop;

import dev.langchain4j.Experimental;

/**
 * Whether an announced call is eligible for an eager start.
 *
 * @since 1.26.0
 */
@Experimental
public sealed interface AnnouncedToolCallVerdict permits StartVerdict, WaitForResponseVerdict {

    /**
     * Allows an eager start if the other gatekeepers and the execution profile allow it.
     *
     * @since 1.26.0
     */
    static AnnouncedToolCallVerdict start() {
        return StartVerdict.INSTANCE;
    }

    /**
     * Defers execution until the complete response passes all checks.
     *
     * @since 1.26.0
     */
    static AnnouncedToolCallVerdict waitForResponse() {
        return WaitForResponseVerdict.INSTANCE;
    }
}

record StartVerdict() implements AnnouncedToolCallVerdict {
    static final StartVerdict INSTANCE = new StartVerdict();
}

record WaitForResponseVerdict() implements AnnouncedToolCallVerdict {
    static final WaitForResponseVerdict INSTANCE = new WaitForResponseVerdict();
}
