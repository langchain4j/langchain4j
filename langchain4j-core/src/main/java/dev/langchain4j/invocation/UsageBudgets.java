package dev.langchain4j.invocation;

import dev.langchain4j.Internal;
import dev.langchain4j.model.output.TokenUsage;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.jspecify.annotations.Nullable;

/**
 * Keeps the usage of the AI Service invocations that have {@link UsageLimits}, or that are nested in one that has,
 * and checks it against the limits. AI Services call {@link #start} when an invocation starts, {@link #end} when it
 * ends, and the {@code before}/{@code after} methods around each model request and tool call.
 * <p>
 * An invocation nested in another one (see {@link InvocationContext#parentInvocationId()}) counts against the budget
 * of the enclosing invocation as well as against its own limits, if it has any.
 * <p>
 * When no invocation has limits, every method returns right away.
 */
@Internal
public final class UsageBudgets {

    private static final Map<UUID, Budget> BUDGETS = new ConcurrentHashMap<>();

    private UsageBudgets() {}

    /**
     * Starts keeping the usage of the given invocation, if it has limits or is nested in an invocation whose usage is
     * kept.
     */
    public static void start(@Nullable InvocationContext invocationContext, @Nullable UsageLimits limits) {
        if (invocationContext == null || invocationContext.invocationId() == null) {
            return;
        }
        UUID parentId = invocationContext.parentInvocationId();
        Budget parent = parentId == null ? null : BUDGETS.get(parentId);
        if (limits == null && parent == null) {
            return;
        }
        BUDGETS.putIfAbsent(invocationContext.invocationId(), new Budget(limits, parent));
    }

    /**
     * Stops keeping the usage of the given invocation. Its usage stays counted in the enclosing invocations.
     */
    public static void end(@Nullable InvocationContext invocationContext) {
        if (BUDGETS.isEmpty() || invocationContext == null || invocationContext.invocationId() == null) {
            return;
        }
        BUDGETS.remove(invocationContext.invocationId());
    }

    /**
     * Called before a model request is issued.
     *
     * @throws UsageLimitExceededException if the invocation, or one it is nested in, has reached its model request or
     *                                     token limit
     */
    public static void beforeModelRequest(@Nullable InvocationContext invocationContext) {
        Budget budget = find(invocationContext);
        if (budget != null) {
            budget.beforeModelRequest();
        }
    }

    /**
     * Called once a model response is received, with its token usage.
     */
    public static void afterModelResponse(
            @Nullable InvocationContext invocationContext, @Nullable TokenUsage tokenUsage) {
        Budget budget = find(invocationContext);
        if (budget != null && tokenUsage != null) {
            budget.afterModelResponse(tokenUsage);
        }
    }

    /**
     * Called before a tool is called.
     *
     * @throws UsageLimitExceededException if the invocation, or one it is nested in, has reached its tool call or
     *                                     token limit
     */
    public static void beforeToolCall(@Nullable InvocationContext invocationContext) {
        Budget budget = find(invocationContext);
        if (budget != null) {
            budget.beforeToolCall();
        }
    }

    /**
     * @return the usage so far of the given invocation, including the invocations nested in it, or {@code null} if
     *         its usage is not kept
     */
    public static @Nullable InvocationUsage usage(@Nullable InvocationContext invocationContext) {
        Budget budget = find(invocationContext);
        return budget == null ? null : budget.usage();
    }

    private static @Nullable Budget find(@Nullable InvocationContext invocationContext) {
        if (BUDGETS.isEmpty() || invocationContext == null || invocationContext.invocationId() == null) {
            return null;
        }
        return BUDGETS.get(invocationContext.invocationId());
    }

    private static final class Budget {

        private final @Nullable UsageLimits limits;
        private final List<Budget> chain; // this budget, then the ones of the enclosing invocations
        private final Object lock; // the one of the outermost invocation, shared by the whole chain

        private int modelRequests;
        private int toolCalls;
        private TokenUsage tokenUsage = new TokenUsage();

        Budget(@Nullable UsageLimits limits, @Nullable Budget parent) {
            this.limits = limits;
            List<Budget> chain = new ArrayList<>();
            chain.add(this);
            if (parent != null) {
                chain.addAll(parent.chain);
            }
            this.chain = List.copyOf(chain);
            this.lock = parent == null ? new Object() : parent.lock;
        }

        void beforeModelRequest() {
            synchronized (lock) {
                for (Budget budget : chain) {
                    budget.checkTokens();
                    if (budget.limits != null
                            && budget.limits.maxModelRequests() != null
                            && budget.modelRequests >= budget.limits.maxModelRequests()) {
                        throw budget.exceeded(UsageLimits.Limit.MODEL_REQUESTS, budget.limits.maxModelRequests());
                    }
                }
                for (Budget budget : chain) {
                    budget.modelRequests++;
                }
            }
        }

        void afterModelResponse(TokenUsage responseTokenUsage) {
            synchronized (lock) {
                for (Budget budget : chain) {
                    budget.tokenUsage = TokenUsage.sum(budget.tokenUsage, responseTokenUsage);
                }
            }
        }

        void beforeToolCall() {
            synchronized (lock) {
                for (Budget budget : chain) {
                    budget.checkTokens();
                    if (budget.limits != null
                            && budget.limits.maxToolCalls() != null
                            && budget.toolCalls >= budget.limits.maxToolCalls()) {
                        throw budget.exceeded(UsageLimits.Limit.TOOL_CALLS, budget.limits.maxToolCalls());
                    }
                }
                for (Budget budget : chain) {
                    budget.toolCalls++;
                }
            }
        }

        InvocationUsage usage() {
            synchronized (lock) {
                return new InvocationUsage(modelRequests, toolCalls, tokenUsage);
            }
        }

        private void checkTokens() {
            if (limits != null
                    && limits.maxTotalTokens() != null
                    && InvocationUsage.totalTokens(tokenUsage) >= limits.maxTotalTokens()) {
                throw exceeded(UsageLimits.Limit.TOTAL_TOKENS, limits.maxTotalTokens());
            }
        }

        private UsageLimitExceededException exceeded(UsageLimits.Limit limit, int limitValue) {
            return new UsageLimitExceededException(limit, limitValue, usage());
        }
    }
}
