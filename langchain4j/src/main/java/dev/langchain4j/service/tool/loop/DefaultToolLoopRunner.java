package dev.langchain4j.service.tool.loop;

import java.util.concurrent.CompletableFuture;

final class DefaultToolLoopRunner implements ToolLoopRunner {

    static final DefaultToolLoopRunner INSTANCE = new DefaultToolLoopRunner();

    private DefaultToolLoopRunner() {}

    @Override
    public CompletableFuture<ToolLoopResult> run(ToolLoopRequest request) {
        return CompletableFuture.failedFuture(
                new UnsupportedOperationException("Tool loop execution is not implemented yet"));
    }
}
