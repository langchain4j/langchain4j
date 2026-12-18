package dev.langchain4j.service.tool.loop;

import static dev.langchain4j.internal.CompletableFutureUtils.propagateCancellation;
import static dev.langchain4j.internal.Exceptions.restoreInterruptIfInterrupted;
import static dev.langchain4j.internal.Exceptions.runtime;
import static dev.langchain4j.internal.Exceptions.unwrapCompletionException;
import static java.util.concurrent.CompletableFuture.allOf;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.service.tool.ToolExecutionRound;
import dev.langchain4j.service.tool.loop.ToolLoopOperations.RoundContext;
import dev.langchain4j.service.tool.policy.ToolCallPolicy;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class ToolLoopRound implements ToolCallAnnouncer {

    private static final Logger log = LoggerFactory.getLogger(ToolLoopRound.class);

    private final RoundContext context;
    private final int number;
    private final ToolLoopOperations operations;
    private final @Nullable ToolCallPolicy policy;
    private final List<ToolRoundGatekeeper> gatekeepers;
    // The monitor guards announcements and starts. Gatekeepers and tool dispatch run outside it.
    private int latestPosition = -1;
    private @Nullable HeldBackToolCall heldBack;
    private final Set<Integer> announced = new TreeSet<>();
    private final Map<Integer, CompletableFuture<?>> started = new TreeMap<>();
    private final CompletableFuture<ChatResponse> response = new CompletableFuture<>();
    private volatile @Nullable CompletableFuture<ChatResponse> modelFuture;
    private @Nullable List<Integer> dispatchedPositions;

    ToolLoopRound(RoundContext context, int number, ToolLoopOperations operations) {
        this.context = context;
        this.number = number;
        this.operations = operations;
        this.policy = context.service().toolCallPolicy(context.tools()).orElse(null);
        var config = context.request().config();
        gatekeepers = Stream.concat(
                        Stream.of(
                                new RoundLimitGatekeeper(config.maxToolCallingRoundTrips()),
                                new PolicyGatekeeper(policy != null)),
                        config.gatekeepers().stream())
                .toList();
    }

    RoundContext context() {
        return context;
    }

    Optional<ToolCallPolicy> policy() {
        return Optional.ofNullable(policy);
    }

    CompletableFuture<ChatResponse> awaitModelResponse(CompletableFuture<ChatResponse> model) {
        modelFuture = model;
        // A failed announcement or cancellation must end the wait even if the model never answers.
        var target = response;
        propagateCancellation(context.request().cancellation(), target);
        model.whenComplete((value, error) -> {
            if (error == null) {
                target.complete(value);
            } else {
                target.completeExceptionally(error);
            }
        });
        return target;
    }

    @Override
    public void announce(int position, ToolExecutionRequest call) {
        HeldBackToolCall previous;
        synchronized (this) {
            if (isModelFutureDone()) {
                throw new IllegalStateException(
                        "Cannot announce a tool call after the model response future completed");
            }
            if (response.isDone() || context.isCanceled() || !announced.add(position)) {
                return;
            }
            latestPosition = position;
            previous = heldBack;
            heldBack = null;
        }

        // The output token limit can still cut off the most recently announced call.
        if (previous != null) {
            startToolOnce(previous.position(), previous.request(), ToolStartTiming.EAGER);
        }
        if (operations.canProfileStartEagerly(context) && doGatekeepersAllowEagerStart(position, call)) {
            synchronized (this) {
                if ((position == latestPosition) && !response.isDone() && !context.isCanceled()) {
                    heldBack = new HeldBackToolCall(position, call);
                    return;
                }
            }
            // Another announcement arrived while the gatekeepers decided this one.
            startToolOnce(position, call, ToolStartTiming.EAGER);
        }
    }

    void startHeldBackCall() {
        HeldBackToolCall pending;
        synchronized (this) {
            pending = heldBack;
            heldBack = null;
        }
        if (pending != null) {
            startToolOnce(pending.position(), pending.request(), ToolStartTiming.AFTER_RESPONSE);
        }
    }

    private record HeldBackToolCall(int position, ToolExecutionRequest request) {}

    private void startToolOnce(int position, ToolExecutionRequest call, ToolStartTiming timing) {
        var dispatch = new CompletableFuture<Void>();
        synchronized (this) {
            // The response can claim the call while an announcement gatekeeper is still deciding.
            var canStart = (timing == ToolStartTiming.AFTER_RESPONSE) || (!response.isDone() && !isModelFutureDone());
            if (canStart && !context.isCanceled() && !started.containsKey(position)) {
                started.put(position, dispatch.thenCompose(ignored -> operations.startTool(context, position, call)));
            }
        }
        // Register before dispatch and release the monitor before even a direct executor runs user code.
        dispatch.complete(null);
    }

    private boolean isModelFutureDone() {
        var future = modelFuture;
        return (future != null) && future.isDone();
    }

    private boolean doGatekeepersAllowEagerStart(int position, ToolExecutionRequest call) {
        var input = AnnouncedToolCall.builder()
                .position(position)
                .request(call)
                .round(number)
                .invocationContext(context.request().invocationContext())
                .build();
        return gatekeepers.stream().allMatch(gatekeeper -> doesGatekeeperAllowEagerStart(gatekeeper, input));
    }

    private boolean doesGatekeeperAllowEagerStart(ToolRoundGatekeeper gatekeeper, AnnouncedToolCall input) {
        try {
            var verdict = gatekeeper.decideOnAnnouncedCall(input);
            if (verdict == null) {
                throw missingVerdictError(gatekeeper, "decideOnAnnouncedCall");
            }
            return verdict instanceof StartVerdict;
        } catch (VirtualMachineError fatal) {
            throw fatal;
        } catch (Throwable error) {
            restoreInterruptIfInterrupted(error);
            if (!response.completeExceptionally(error) && !context.isCanceled()) {
                log.warn("""
                        Gatekeeper {} failed in decideOnAnnouncedCall \
                        after the complete response arrived, the model call failed, \
                        or another announcement already failed the run""", gatekeeper.getClass().getName(), error);
            }
            return false;
        }
    }

    Optional<RuntimeException> findToolCallResponseError(ChatResponse value) {
        var input = ToolCallResponse.builder()
                .response(value)
                .round(number)
                .invocationContext(context.request().invocationContext())
                .build();
        for (var gatekeeper : gatekeepers) {
            var verdict = gatekeeper.decideOnResponse(input);
            if (verdict == null) {
                throw missingVerdictError(gatekeeper, "decideOnResponse");
            }
            if (verdict instanceof FailVerdict failure) {
                return Optional.of(failure.error());
            }
        }
        return Optional.empty();
    }

    private static IllegalStateException missingVerdictError(ToolRoundGatekeeper gatekeeper, String method) {
        return new IllegalStateException("The gatekeeper %s returned null for %s"
                .formatted(gatekeeper.getClass().getName(), method));
    }

    synchronized Optional<IllegalStateException> findAnnouncementPositionError(int count) {
        // Fully announced calls match in position order, even when a provider starts numbering above zero.
        return (announced.size() == count)
                ? Optional.empty()
                : announced.stream()
                        .filter(position -> position >= count)
                        .findFirst()
                        .map(position -> new IllegalStateException("""
                                The streaming model announced a tool call at position %s, \
                                but its response has %s tool calls, of which %s were announced. \
                                The position of a CompleteToolCall is the position of the tool call \
                                in the response, starting from 0.""".formatted(position, count, announced.size())));
    }

    CompletableFuture<ToolExecutionRound.Outcome> executeRemainingTools(List<ToolExecutionRequest> calls) {
        var dispatchCalls = ((DefaultToolLoopRequest) context.request())
                        .streamingOptions()
                        .filter(StreamingOptions::dispatchWithoutJoining)
                        .isPresent()
                && operations.shouldDispatchAfterResponse(context, calls.size());
        if (!hasStartedTools() && !dispatchCalls) {
            return operations.executeTools(context, calls);
        } else {
            var positions = dispatchPositions(calls.size());
            for (int i = 0; (i < calls.size()) && !context.isCanceled(); i++) {
                startToolOnce(positions.get(i), calls.get(i), ToolStartTiming.AFTER_RESPONSE);
            }
            return awaitStartedTools()
                    .thenCompose(ignored -> context.isCanceled()
                            ? context.round().completeAsync()
                            : context.round().completeAsync(calls));
        }
    }

    private synchronized List<Integer> dispatchPositions(int count) {
        // Deferred decisions already belong to zero-based response positions. Only eager
        // starts need to retain a provider's offset. Freeze this choice before dispatch.
        if (dispatchedPositions == null) {
            dispatchedPositions = !started.isEmpty() && (announced.size() == count)
                    ? List.copyOf(announced)
                    : responsePositions(count);
        }
        return dispatchedPositions;
    }

    ToolExecutionRound.Outcome settleFailedCalls(
            List<ToolExecutionRequest> stored, Optional<ToolExecutionRound.Outcome> executed) {
        // Listeners and gatekeepers can fail after the final IDs arrive but before storage.
        // An invalid announcement has no reliable mapping, so report the original eager calls.
        if (stored.isEmpty() && hasStartedTools() && response.isDone() && !response.isCompletedExceptionally()) {
            var calls = response.join().aiMessage().toolExecutionRequests();
            if (findAnnouncementPositionError(calls.size()).isEmpty()) {
                return context.round().settleFailedCalls(calls, dispatchPositions(calls.size()), null);
            }
        }
        return context.round().settleFailedCalls(stored, dispatchPositions(stored.size()), executed.orElse(null));
    }

    ToolExecutionRound.Outcome storedOutcomeAfterCancellation(List<ToolExecutionRequest> calls) {
        return context.round().buildStoredCallsOutcomeAfterCancellation(calls, dispatchPositions(calls.size()));
    }

    private static List<Integer> responsePositions(int count) {
        return IntStream.range(0, count).boxed().toList();
    }

    synchronized boolean hasStartedTools() {
        return !started.isEmpty();
    }

    private synchronized List<CompletableFuture<?>> snapshotStartedTools() {
        return List.copyOf(started.values());
    }

    void suppressStartedToolFailures(Throwable primary) {
        for (var execution : snapshotStartedTools()) {
            var failure = execution.handle((ignored, error) -> error).join();
            if (failure != null) {
                var cause = unwrapCompletionException(failure);
                if (cause != primary) {
                    primary.addSuppressed(cause);
                }
            }
        }
    }

    CompletableFuture<Void> awaitSettlementForCancellation() {
        return awaitStartedTools().exceptionally(failure -> {
            CanceledRunCleanup.prepareCancellationFailureLog(failure)
                    .log("A tool failed during cancellation. Rolling back successful calls");
            return null;
        });
    }

    CompletableFuture<Void> awaitStartedTools() {
        // The round records each failure and reports the first one in call order.
        var executions = snapshotStartedTools();
        return allOf(executions.toArray(CompletableFuture<?>[]::new)).handle((ignored, error) -> {
            // Fatal errors bypass the round's normal failure recording. Never collect a null tool result.
            if (error != null) {
                for (var execution : executions) {
                    var failure = execution.handle((value, cause) -> cause).join();
                    if (unwrapCompletionException(failure) instanceof VirtualMachineError fatal) {
                        throw fatal;
                    }
                }
            }
            return null;
        });
    }

    private enum ToolStartTiming {
        EAGER,
        AFTER_RESPONSE
    }

    private record RoundLimitGatekeeper(int maximum) implements ToolRoundGatekeeper {
        @Override
        public AnnouncedToolCallVerdict decideOnAnnouncedCall(AnnouncedToolCall call) {
            return (call.round() > maximum)
                    ? AnnouncedToolCallVerdict.waitForResponse()
                    : AnnouncedToolCallVerdict.start();
        }

        @Override
        public ToolCallResponseVerdict decideOnResponse(ToolCallResponse response) {
            return (response.round() > maximum)
                    ? ToolCallResponseVerdict.fail(runtime(
                            "Something is wrong, exceeded %s tool calling round trips (maxToolCallingRoundTrips)",
                            maximum))
                    : ToolCallResponseVerdict.proceed();
        }
    }

    private record PolicyGatekeeper(boolean hasPolicy) implements ToolRoundGatekeeper {
        @Override
        public AnnouncedToolCallVerdict decideOnAnnouncedCall(AnnouncedToolCall call) {
            return hasPolicy ? AnnouncedToolCallVerdict.waitForResponse() : AnnouncedToolCallVerdict.start();
        }
    }
}
