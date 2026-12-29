package dev.langchain4j.service.tool;

import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;

import java.util.Objects;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.invocation.InvocationContext;

/**
 * Describes a tool call that an AI Service is about to process.
 * <p>
 * It is created before the tool input guardrails run, so {@link #request()} contains the arguments
 * exactly as the LLM generated them. A guardrail can still rewrite the arguments. It can also reject the call,
 * and then the tool is not executed.
 *
 * @since 1.2.0
 */
public class BeforeToolExecution {

    private final ToolExecutionRequest request;
    private final InvocationContext invocationContext;

    private BeforeToolExecution(Builder builder) {
        this.request = ensureNotNull(builder.request, "request");
        this.invocationContext = ensureNotNull(builder.invocationContext, "invocationContext");
    }

    /**
     * Returns the tool execution request as the LLM generated it, before any tool input guardrail runs.
     *
     * @return the tool execution request
     */
    public ToolExecutionRequest request() {
        return request;
    }

    /**
     * Returns the invocation context of the AI Service invocation in which the tool is called.
     */
    public InvocationContext invocationContext() {
        return invocationContext;
    }

    @Override
    public boolean equals(Object obj) {
        if (this == obj) return true;
        if (obj == null || getClass() != obj.getClass()) return false;
        BeforeToolExecution that = (BeforeToolExecution) obj;
        return Objects.equals(request, that.request);
    }

    @Override
    public String toString() {
        return "BeforeToolExecution {" + " request = " + request + " }";
    }

    @Override
    public int hashCode() {
        int h = 5381;
        h += (h << 5) + Objects.hashCode(request);
        return h;
    }

    public static Builder builder() {
        return new Builder();
    }

    public static class Builder {

        private ToolExecutionRequest request;
        private InvocationContext invocationContext;

        private Builder() {}

        public Builder request(ToolExecutionRequest request) {
            this.request = request;
            return this;
        }

        public Builder invocationContext(InvocationContext invocationContext) {
            this.invocationContext = invocationContext;
            return this;
        }

        public BeforeToolExecution build() {
            return new BeforeToolExecution(this);
        }
    }
}
