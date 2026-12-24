# Task 05 findings for #7218

## Implementation checkpoint (2026-12-16)

These findings are from the first focused test run, before the final review.

1. **Decision needed on TokenStream cancellation cleanup.** Task 03e requires the tool executor with fallback to the default executor on inline execution or rejection. Task 05 requires preserving executor selection. The legacy handler uses the complete response processing executor if configured and runs inline otherwise or on rejection. Two tests in `AiServiceToolCompensationTest` explicitly cover the processing executor and its rejection. The draft preserves legacy selection, which conflicts with the Task 03e rule. A third test holds the final response processing task and timed out waiting for rollback. Cancellation must still initiate cleanup while that task is queued.
2. **Earlier memory can be rewritten on a failed save.** Both publisher cases of `flow_publisher_should_not_rewrite_the_result_of_an_earlier_turn_when_cancelled_while_results_fail_to_be_saved` rewrote the earlier successful credit. Protect earlier turns with and without a call ID when the canceled round's result write fails.
3. **Exception identity and delivery.** Two `ConcurrentToolFailureTest` cases lost the original completion exception. A concurrent fatal tool error became a null-result failure in `AiServiceInvocationEventsTest`. The transformer failure in `AiServiceTokenStreamEarlyFailuresTest` must still escape start when errors are ignored.
4. **Cancellation assertions.** The invocation event test that cancels from the before-execution callback still waits for the stopped tool to execute. Two compensation tests join the thread that started the stream and inspect results before cleanup settles. Verify the approved skipped-call rule and await observable cleanup before checking exact results.

## Second checkpoint (2026-12-16)

The user chose the hybrid executor rule for finding 1. TokenStream prefers its configured response processing executor. With no processor it uses the configured or default tool executor. All paths hand off inline or rejected cleanup to the default executor. The original runner tests remain unchanged. The latest focused run passed 1,869 of 1,870 cases, including the cases for findings 1–4.

5. **Stale TokenStream resume delivery conflicts with the recorded Resume decision.** The new test expects the service call to throw. Upstream #7611 wraps the pre-check failure in a `FailedTokenStream`. The pre-check still runs before provider resolution or the started event, but the application gets the error through `onError` when starting the stream. With `ignoreErrors()`, `start()` throws. `ToolApprovalIntegrityTest.a_second_resume_with_the_same_response_fails_and_runs_nothing_again` and the approval tutorial already require this behavior. The Resume row and PR note assume a synchronous throw. The user agreed to preserve upstream #7611 delivery. The tests and notes now distinguish detection from delivery.

## Task 05 review (2026-12-16)

Reviewed the uncommitted task 05 changes against `2c15b7bb6`, including the new adapter and test class. The review covers only the streaming migration and changes it required in shared code. Earlier tasks and unrelated upstream code were outside the review.

### New findings addressed during review

6. **High — final callback could escape the response executor.** If a model delivers inline and the processing executor finishes before the runner returns its future, attaching `whenComplete` invokes it on the caller. A synchronous handoff test reproduced the wrong thread. `TokenStreamRun` now checks the processing thread and hands the final callback and guardrails back to the configured executor when necessary. The existing one-task-per-response tests and the new deterministic test pass.
7. **High — clearing a buffer during iteration could truncate guarded text.** A concurrent edit had put `responseBuffer.clear()` inside the loop. The handler clears it after delivery. Both buffered response callback variants passed with multiple chunks.
8. **Medium — cancellation remained connected after delivery.** The cancellation signal could retain completed rounds and allow cancellation during a terminal publisher callback to roll back an already delivered result. Both adapters complete their signal at the terminal boundary. Cancellation can still win during validation. Late callbacks from an earlier model call are ignored once its response has completed.
9. **Medium — tool activation and settings could diverge.** A live approval flag could change the stale-approval and retrieval checks after the service captured its policy. These checks use the captured configuration, falling back to live settings for direct framework callers without a build. Service callbacks and registered tools remain live. Both decorator cases change the live round limit after build and still execute a tool during a reprompt using the original configuration.
10. **Medium — unannounced calls could block a shared single-thread executor.** Streaming TokenStream calls dispatch through the runner without joining the tool worker. This applies even after a policy decision. An intermediate version changed standalone `asyncDecisionsOnly()` thread selection. The behavior is now restricted to streaming requests. The original profile and cleanup executor tests pass unchanged.
11. **Low — ambiguous ownership and repeated setup.** `StreamingToolLoopAdapter` prepares requests and reprompts. Only the shared runner advances rounds. `TokenStreamRun` and `PublisherRun` own one start and one subscription respectively. The latter does not implement `Flow.Subscription`. `StreamingOptions` carries the optional processing executor and identifies the streaming delivery lifetime. `ResumeInvocation` holds the tool-free pre-check result, while the existing `ResumeSetup` holds the additional blocking and future bridge inputs. `ToolApprovalReviewInput` names the purpose of the user message and retrieved texts. The adapters share resume preparation without rediscovering the return mode or building a dummy tool context.

### Checks and remaining code smells

- Both adapters send every active model announcement to the runner. The publisher emits the announcement first so a subscriber can cancel. The runner owns policy, position tracking, limits, history, compensation and follow-up calls. A subscriber requests events through the existing bounded buffer, and upstream model demand remains unbounded. Neither adapter creates a tool execution round.
- Both resume paths pre-check the stored reply and defer resolution to the runner. The provider failure test checks that the provider was not called at stream creation, receives the original exception at start and retains the suspension. The existing changed-source case checks error delivery. Input guardrails and the stored AI tool-call message occur once per resumed turn.
- For cancellation, the tests check an executor rejection, inline execution, queued work, an executor shared with tools, a full response that never arrives, cancellation from the announcement, duplicate positions, synchronous validation, pending asynchronous validation, and the safe stored result. The new cases distinguish a recorded denial, rejection and unknown-tool response from an unstarted call. Only the undo action receives the unvalidated raw result.
- For output guardrails, all four modes use initial tools on a reprompt. Both streaming modes keep the decorated result, drop chat memory and the model-only user message, and preserve cancellation. The counter verifies one static resolution. A throwing intermediate callback on a suspension preserves the original error, answers both rounds, clears the pending approval and compensates the earlier call.
- **Remaining low-priority coupling.** The response handler constructor still takes seven callback arguments. They correspond to the existing handler overloads and raw events. The former round, tool, policy, compensation and memory arguments are gone. The temporary prepared-tool path still crosses the internal package boundary for direct framework callers. Removing that path belongs with retirement of the deprecated setters. These are maintainability costs, with no failing behavior identified.
- Reviewed fluent assertions, callback exception identity, visibility, internal API documentation and deprecation tags. No new supported public API or dependency was added. A silently discarding executor can still prevent cleanup. The guides document that inherited limitation.

### Final disposition

No open correctness finding remains in the task 05 changes. Findings 1–11 were addressed during implementation and review. The remaining coupling is described above. The final ten-module run had 7,975 passes, 68 skips and zero failures or errors. All 29 cross-agent compensation tests passed separately. Spotless checked only new files. Javadoc passed on all 17 changed production sources with `--release 17 -Xdoclint:all,-missing -Werror` and the project's `implSpec` tag. The branch remains uncommitted for review.

## Framework bridge deprecations (2026-12-17)

The prepared-tools path stays available during framework migration. Six temporary methods now carry `@Deprecated(since = "1.26.0", forRemoval = true)`. Their Javadoc identifies the replacement and removal condition.

- Both `ToolService.requestWithPreparedTools` overloads and `ToolLoopContexts.withPreparedTools` adapt externally prepared tools.
- `ToolLoopContexts.withClaimedSuspension` accepts a suspension already claimed by an integration.
- `ToolLoopContexts.finalContext` and `ToolServiceResult.buildRepromptRequest` support the legacy result.

Core still uses `ToolLoopContexts.of`, `withoutBridgeInputs`, `withStreamingOptions` and `initialToolSpecifications`. These remain available. Suppressions are limited to intentional production bridge calls. A separate Java caller compiled with `--release 17 -Xlint:removal` reported all six warnings and none for the shared helpers it called. All 2,126 focused tests passed. Spotless checked 48 additions, strict Javadoc passed for 18 sources and all six helpers appeared on the generated removal list.

## Second review (2026-12-17)

**Reopened Task 05.** Reviewed only the uncommitted streaming migration against `2c15b7bb6`, including the new adapter, tests, guides and the shared code changed for streaming. The first review's disposition records the earlier checkpoint. Findings 12–29 were open at this checkpoint. No production or test sources were changed during this review. See the [follow-up](#second-review-follow-up-2026-12-17) for their disposition.

### High priority

12. **A guardrail reprompt can deadlock the only worker.** `StreamingToolLoopAdapter.java:69–71,176–187,228–239`, `ToolLoopContexts.java:120–125`, `ToolService.java:3683–3691`. Supply the same single-thread executor through the two framework setters, leave the service executor unset, reject a draft and have the reprompt request two tools. The old stream ran both and returned the final answer. The new stream stopped with two tools queued and zero executions. The only worker was in `CompletableFuture.join` inside `executeToolsAndCollectOutcome`. The reprompt inherits the tool executor, loses the streaming options and uses the synchronous profile. Avoid waiting on work queued to the occupied processor. Test two calls in the reprompt, including when the two setters wrap the same worker in different executors.

13. **A policy-deferred tool can run, lose its compensation and be recorded as never executed.** `ToolLoopRound.java:182–203`, `DefaultToolLoopRunner.java:598–603`, `CanceledRunCleanup.java:139–145`. Announce the only call at position 1, allow it through a policy, use concurrent TokenStream execution, and cancel from `onToolExecuted`. Fully announced responses already support numbering above zero. Dispatch chooses position 0 while `started` is empty. Cleanup recomputes the positions after dispatch and looks up position 1. The probe executed one credit, performed zero undos and saved the skipped-call text. The baseline undid it once and stored the rollback. Keep the actual mapping used for dispatch through reporting and cleanup. Cover offset positions, deferred calls and mixed recorded outcomes.

14. **A rejected continuation leaves a stored call unanswered after the tool succeeds.** `DefaultToolLoopRunner.java:427–441,513–517,593–623`. Accept the first response task, hold an unannounced tool on a separate worker and reject the processing task submitted when it finishes. The new stream sent the rejection to `onError` with only the user and AI messages in memory. The baseline saved the result. The failed scheduling stage bypasses both result processing and round failure handling. Settle the stored round and account for executed tools before propagating the rejection. A test should check memory, execution events, compensation semantics and exactly one error.

15. **Cancellation can duplicate already persisted results.** `DefaultToolLoopRunner.java:617–623`, `CanceledRunCleanup.java:139–145`. Save result 1, cancel on the first attempt to add result 2 and have that write throw once. The new memory contained result IDs `[1, 1, 2]`. A single write that persists and then throws also produced two copies. The runner clears `unanswered` only after the whole write succeeds, then cleanup replays the entire batch. Reconcile the persisted prefix against this AI message and add only missing positions. Test repeated and absent IDs as well as distinct IDs. Preserve rollback even if the store remains unavailable.

16. **The publisher disables cancellation before a buffered terminal event reaches its subscriber.** `AiServiceStreamingEventPublisher.java:416–431`. Request one event, run a compensable credit, let the model finish and cancel without requesting more. In both versions the subscriber received only `PartialToolCallEvent`. The baseline rolled back once. Task 05 rolled back zero times because `cancellation.complete(null)` preceded `tube.send`. Sending can enqueue the event. This also affects a queued approval request. Distinguish cancellation while the event is buffered from cancellation inside the actual terminal callback, where the first review correctly ruled out rollback. Test both boundaries and check the stored suspension and terminal listener event.

17. **Delayed cancellation cleanup can leave a rolled-back result marked successful.** `ToolService.java:3398–3433`. Hold the processor's cleanup task after a successful credit, cancel, append the next user message after `cancel()` returns, then release cleanup. The undo ran once. The baseline rewrote the credit, while Task 05 left its original success because the reverse search stopped at the new user message. With an identical result in the later turn, the search can instead rewrite that result. The current-turn check protects earlier turns on a failed save but assumes the canceled turn is still last. Locate the affected turn explicitly or coordinate cleanup and reuse of the memory. Keep the first review's failed-save tests. This probe used sequential memory writes with cleanup delayed, without simultaneous writes.

### Error delivery and integration

18. **Medium — asynchronous policy failures bypass the processing executor.** `DefaultToolLoopRunner.java:513–541`, `AiServiceTokenStream.java:388–393`. Let the processor return after starting a pending decision, then fail it on another thread. The baseline called `onError` on the processor. The migration ran it on the thread completing the decision. The exceptional branch enters `failRound` before the success-only handoff, so synchronous rollback and memory work can also occupy that thread. Route failed decisions through the same processing and captured-context boundary. Include an earlier compensable call in the regression test.

19. **Medium — fast completion still changes callback threads and which exceptions escape start.** `AiServiceTokenStream.java:377–409,422–436`. A synchronous handoff to a worker plus a throwing intermediate callback moved `onError` from the worker to the caller. With no processor, a model delivering a response on a worker before `chat` returns moved `onCompleteResponse` from the model worker to the caller. The first review's handoff only covers successful outcomes with a configured processor. A throwing error handler can consequently escape `start()` where it previously would have been logged. Test these two orderings, including a throwing handler. Preserve the delivery context without using the last observed thread as proof that the executor's context is active.

20. **Medium — replacing the model invoker breaks output validation.** `StreamingToolLoopAdapter.java:88–93,170–175,208–218`. A decorator that delegates to the real runner with a replacement invoker returning a cached text response fails with `chatRequest cannot be null` before the output guardrail runs. Only the original invoker sets `firstRequest`. This contradicts the documented decorator use in `tool-approval.md:2201–2210`. Preserve the prepared first request independently of that callback. Cover both adapters with a replacement invoker, a successful validation and a tool-aware retry. The existing decorator test only changes the result.

21. **Medium — a failed announcement leaves the provider streaming.** `AiServiceTokenStream.java:499–504`, `TokenStreamCancellation.java:72–85`, `AiServiceStreamingResponseHandler.java:108–110`. Give the stream a cancellable model handle, then throw from an announcement gatekeeper and withhold completion. The error arrived, but the handle was never canceled, even after an explicit cancel. Ending the run clears the handle and canceling the local response future only drops callbacks. Stop the outstanding model call on early failure as required by `ToolLoopModelInvoker`. Cover a handle already present and one first delivered after failure, preserving the original error.

22. **Medium — model exception identity is lost.** `DefaultToolLoopRunner.java:356,565–570,718–719`. Report an explicit `CompletionException` with a cause through the model's `onError`. The baseline delivered the same wrapper instance. The migration handed the application the cause. The first review's `originalRoundFailure` only covers failures passing through `failRound`. Keep the original model failure at the adapter boundary and distinguish it from wrappers added by future composition. Assert identity at the listener and application callback.

23. **Medium — a fatal error thrown by the application's error handler disappears.** `AiServiceTokenStream.java:388–394,511–514`, `AiServiceStreamingResponseHandler.java:254–264`. With a hand-driven model, throw a simulated `StackOverflowError` from the application's error handler after start returns. The original delivery propagated it. The migrated delivery returned normally because `notifyError` rethrows into an unobserved dependent future. Preserve the fatal-error path and keep ordinary handler failures subject to the agreed start-thread rule.

24. **Medium — one fatal eager failure prevents cancellation cleanup of successful siblings.** `ToolLoopRound.java:226–240`, `CanceledRunCleanup.java:75–87`. Announce a successful compensable credit, throw a simulated `StackOverflowError` from the second before-execution callback and cancel without a complete response. The baseline undid the credit once. The new cleanup logged the fatal error and never ran the undo. The exceptional wait skips the entire cleanup continuation. Separate waiting for settlement from propagating a fatal error on the normal path. Keep successful siblings eligible for rollback without treating the failed call as a valid result.

### Compatibility decisions

25. **Low — regression coverage for direct model exceptions.** Decision on 2026-12-17 — keep the migrated behavior. `StreamingChatModel.chat()` requires model failures to be reported through the handler. A custom override that throws directly used to make `start()` throw with `ignoreErrors()`. Treat that exception like a model failure reported through the handler, even when it occurs on the calling thread. See `AiServiceTokenStream.java:434–436,511–519`.

    **Regression tests for finding 25.** The tests override `StreamingChatModel.chat()` directly because the existing test throws from `doChat()`, where the default `chat()` catches it. The preparation failure tests remain in place.

    - [x] With `ignoreErrors()`, verify that `start()` returns normally, logs the model failure once at WARN and delivers no partial or complete response.
    - [x] With `onError()`, verify that the handler receives the original model exception exactly once, `start()` returns normally and no response is delivered.
    - [x] When the application's `onError()` handler throws on the starting thread before `start()` returns, verify that the handler receives the original model exception once and `start()` rethrows the handler's exception by identity, as required by #7611.

26. **Low — regression coverage and documentation for missing announced calls.** On 2026-12-17 the user approved the migrated behavior as an intentional correction. The legacy adapters tracked only calls eligible for eager execution. With sequential `TokenStream`, announcing position 0 and then returning text alone succeeded on the baseline and failed after migration. Neither version executed a tool. Both adapters should track every complete announcement so concurrency and policy settings cannot change whether a response is valid. Keep the existing `ToolLoopModelRequest.announce` contract and the runner test `an_announcement_missing_from_the_response_fails_even_when_deferred`. No production change is needed for this finding. Truncated calls remain separate work.

    **Regression tests and documentation for finding 26**

    - [x] Announce one complete call and deliver a text-only response on a sequential `TokenStream`. Verify zero tool executions.
    - [x] Repeat with a policy deferring execution on a concurrent `TokenStream` and on a publisher. Verify zero tool executions in both cases.
    - [x] With compensation enabled, run a successful compensable tool in an earlier round. Verify exactly one rollback when the next response omits an announced call.
    - [x] For each failure, assert one `IllegalStateException` identifying the unmatched position, no successful terminal response, no follow-up model call and no unanswered calls in memory.
    - [x] Cover the reverse case on both adapters. A complete response can request a tool without a prior announcement. Verify that the tool runs exactly once and the invocation succeeds.
    - [x] Update `non-blocking.md` and the streaming API Javadoc to explain both cases. The correction is recorded in the PR notes in `PLAN.md` for Task 06.

### Tests, standards and maintainability

27. **Low — the new cancellation assertion can pass before the tool could run.** `AiServiceInvocationEventsTest.java:837–852`. The latch opens inside the before-execution callback. The test can observe zero after-callbacks before that callback returns, and the counter measures notifications instead of the tool body. Drive the model synchronously or await the stored skipped result, then assert both actual tool entries and after-callbacks. In `AiServiceTokenStreamEarlyFailuresTest.java:242–263` the logging test only checks that nothing escapes and the original error arrives. Check the log too, using the project's existing logging test support.

28. **Low — the streaming state and method names obscure ownership.** `StreamingToolLoopAdapter.java:44–45,165–187`, `AiServiceTokenStream.java:367–409`, `ToolLoopRequest.java:655–657`. The mutable request pair, a boolean choosing the reprompt profile, a profile identity check for TokenStream and a volatile thread reference encode related decisions in separate places. Findings 12, 19 and 20 show where the assumptions disagree. Make the run inputs and delivery policy explicit. Use descriptive names for the three layers of `start` and the test helpers `start` and `cancel` in `StreamingToolLoopTest.java:404–408`. Split new fluent chains such as `StreamingToolLoopAdapter.java:70,77,99,102,119,212` and `StreamingToolLoopTest.java:100,106,405,499` into one operation per line as required by the project.

29. **Low — parts of the guides still describe the old contracts.** `tool-approval.md:2212–2219` describes the build snapshot for only blocking and future calls. Include both streaming modes and their captured search and guardrail settings. `TokenStream.java:317–343` promises that ignored failures before a model call escape start without explaining the approved resume provider exception. `tools.md:1068–1079` promises immediate dispatch for every announcement without the policy and gatekeeper exceptions. Align these with the new adapter behavior and the decisions on findings 25–26.

### Verification

- Reviewed the adapter entry points, model events, executor selection, approval pre-checks and claims, RAG, tool reuse, cancellation, guardrails, deprecations, tests and documentation. Both main paths delegate to the shared runner. The approval, RAG, round-limit, decorator and framework delegation cases passed in the focused run.
- Ran temporary Java probes outside the worktree on JDK 21 with Java 17 compilation. Compared the changed production classes with the corresponding sources compiled from `2c15b7bb6` on the same test classpath. Findings 12–19 and 22–26 were reproduced against both versions. Findings 20–21 exercise the new streaming integration directly. The user approved the behavior for findings 25 and 26. Both remain open for the follow-up work listed above.
- The focused Maven run passed all 1,960 tests. The expanded selection included both publisher compatibility suites, context propagation, guardrails, memory, events and compensation. Its first run failed at `FrameworkToolLoopTest.java:518` in the unchanged asynchronous framework resume test. The stored result order passed but the concurrent tool entry order was `transfer, lookup`. The same selection passed on rerun across the reactor with 2,708 passes and 19 skips. No Task 05 change was established as the cause of the ordering failure.
- `git diff --check` passed. The review only updated this record and Task 05 tracking. The probes were run separately from the Maven suites.

## Second review follow-up (2026-12-17)

The earlier findings describe the code as reviewed. The changes below address findings 12–29 on the same uncommitted Task 05 branch.

- **12, 19, 20 and 28.** A run has immutable inputs and an explicit delivery mode. A completed loop carries its transformed first request through result copies, including when a decorator supplies a cached response. Synchronous guardrail reprompts on a configured processor run tools inline because two different executors can use the same worker. `TokenStreamDelivery` installs continuations before submitting the model call or handing off a response. Its scope lasts only for the current callback or executor task. The handler groups the partial and raw callbacks in one record.
- **13, 15, 17 and 24.** Dispatch, reporting and cancellation share the round's position mapping. Cleanup waits for all eager calls even when one has a fatal failure. A failed result batch is reconciled by the number of positions already stored after the reply. A failed store still permits rollback. The rewrite locates the canceled turn before searching backward for compensable results, so appending a later user message does not move the rewrite to that turn.
- **14 and 18.** Failed decisions return to the response processor before round failure handling. If the processor rejects a continuation after a successful execution, the runner reports and saves the successful call and propagates the rejection once. A scheduling failure alone does not turn a successful tool into a failed tool or trigger a tool-error rollback.
- **16.** A buffered answer or approval request remains cancelable until terminal event delivery begins. Canceling inside that callback preserves the delivered result or suspension. The subscriber tests check both sides of that boundary and the single terminal listener event.
- **21–23 and 25.** An announcement failure stops the model call, including a handle received later. An explicit model `CompletionException` reaches the listener and application unchanged. A fatal handler error can escape to a hand-driven provider. Direct throws from `chat()` use the agreed callback, logging and starting-thread rules.
- **26, 27 and 29.** The tests cover missing announced calls, responses with unannounced calls, rollback of an earlier success, tool entry and callback counts after cancellation, and the actual logs for ignored model and handler failures. The streaming API and guides cover those contracts, build-time settings and resume provider failures. The PR notes for Task 06 include the approved compatibility changes.

**Verification.** On JDK 21 with Java 17 compilation the ten-module run passed 8,012 tests with 68 skipped. After the implementation cleanup, a service and cross-agent rerun passed 5,161 with eight skipped, including all 29 cross-agent compensation cases. A further focused run passed 212 tests. Strict Javadoc passed for 23 changed production sources. The original review probes were rerun with the bounded-demand probe waiting for the stored answer, since the completed event now waits for delivery.

**Formatting decision.** For finding 28 the user confirmed that Spotless takes precedence when it rejoins short fluent chains. Spotless applied and checked only the 50 Java files added since `upstream/main`. `git diff --check` passed.

## Third review (2026-12-17)

**Reopened Task 05.** Reviewed only the uncommitted Task 05 changes against `2c15b7bb6`. The review covered the four new sources, the 21 changed production files, the test and guide changes, and the plan files. Each new finding was compared with the legacy sources at `2c15b7bb6`. Findings 30–38 were open at this checkpoint. See the [follow-up](#third-review-follow-up-2026-12-17). No production or test sources were changed during this review. Line numbers refer to the current tree.

### Medium priority

30. **A publisher setup failure leaves the subscriber waiting forever.** `AiServiceStreamingEventPublisher.java:157–159,251–259`, `DefaultAiServices.java:745,1846`.
    - **Old behavior:** the old publisher built its run state inside the `ZeroPublisher` generator, where a failure became an error event and `onError`.
    - **New behavior:** `subscribe()` now constructs `PublisherRun` before `ZeroPublisher.create`. Its field initializers do fallible work: `hasOutputGuardrails`, `StreamingToolLoopAdapter.configuration` (which can call `createToolLoopConfig`), the invocation memory lookup and `ToolLoopRequest.Builder.build()`. The build validates the method key, for example.
    - **Effect:** an exception escapes `subscribe()` before `onSubscribe`, which violates Reactive Streams rule 1.9. Both service call sites subscribe inside a `whenComplete` callback outside their `try`, so the future swallows the exception. The subscriber never receives `onError`, and `AiServiceStartedEvent` gets no matching terminal event.
    - **Fix:** create the adapter inside the existing `try` in `startSubscription`, or deliver `onSubscribe` followed by `onError`.
    - **Test:** a failing tool loop configuration or memory provider, checking the subscriber error and the error listener event.

31. **A decorator result built from scratch breaks streaming output validation.** `StreamingToolLoopAdapter.java:216–231,233–257`.
    - **Resumed stream:** on a resumed stream with output guardrails, `initialRepromptRequest` runs before any guardrail and calls `ToolLoopContexts.of(result).orElseThrow()`. A decorator that returns a new `Completed` (for example, a cached answer) therefore fails every guarded resume with a message-less `NoSuchElementException`, even when validation would pass without a reprompt.
    - **Fresh stream:** a reprompt that requests a tool fails while building the request with "reusingToolsOf requires a result produced by the runner". Blocking and future reprompts fall back to the prepared tools in this case through `ToolAwareRepromptExecutor.reusingOrFallbackRepromptRequest`.
    - **Why it matters:** the guide only asks decorators to use `toBuilder()` to preserve tools for reprompts. It does not warn that a guarded streaming resume fails without a reprompt.
    - **Fix:** use the adapter's own first request and initial tools when the result has no runner contexts, or fail with an explicit message. Either way, document the streaming behavior.
    - **Test:** cover both adapters with a decorator returning a result built from scratch, a passing guardrail on a resume and a reprompt that calls a tool.

32. **A rejected continuation hides the tool's own error.** `DefaultToolLoopRunner.java:628–641`.
    - **Scenario:** an unannounced TokenStream tool fails and the response processor then rejects the continuation.
    - **Effect:** `settleRejectedContinuation` calls `failRound(context, calls, rejected)`. The `RejectedExecutionException` becomes the primary failure, and the tool's `outcome.firstError()` is neither primary nor suppressed. The tool-error rollback, the stored error results and `originalFailure` describe the rejection instead of the tool failure. The listener and `onError` never see the tool error.
    - **Gap:** finding 14 fixed only the success branch.
    - **Fix:** fail the round with the tool error and record the rejection as suppressed, or record the decided reverse order.
    - **Test:** check memory, the compensation reason and both exceptions.

### Low priority

33. **Result reconciliation after cancellation can skip writes silently.** `CanceledRunCleanup.java:153–171`.
    - **Assumption:** after a failed batch write (finding 15), `storeMissingResults` assumes the canceled reply is still the last non-result message. Otherwise it returns without writing or logging.
    - **Scenario:** use the finding 17 timing. Delay cleanup on the processor and append the next user message after `cancel()` returns. The canceled reply's remaining calls stay unanswered, which most providers reject on the next request, with no trace.
    - **Fix:** locate the reply as `endOfCanceledTurn` does, or at least log a warning when reconciliation is skipped.

34. **The publisher's `fail()` checks the claim but does not take it.** `AiServiceStreamingEventPublisher.java:465–473`. `fail()` tests `cancellation.isCancelled()` and then ignores the result of `cancellation.complete(null)`. `onNext` at `:275` already treats `complete` as the claim on the terminal event. If a subscriber's `onNext` throws after the terminal event was claimed, `fail()` still calls `tube.fail` and fires an error event after delivery. Use `!cancellation.complete(null)` as the guard.

35. **Test gaps and fragile tests.**
    - `StreamingToolLoopTest.java:605–606` waits with `untilAsserted(() -> assertThat(storedResultTexts().get(0))...)`. Awaitility retries only on assertion errors, so an `IndexOutOfBoundsException` before cleanup writes fails the test immediately. Assert on the list instead, for example `first()`.
    - `a_fatal_eager_failure_does_not_prevent_rollback_of_its_sibling` and `an_announcement_failure_stops_the_provider_even_if_its_handle_arrives_late` (`StreamingToolLoopTest.java:490–540`) run only for TokenStream. Add publisher cases, since the publisher stops the model through `tube.fail` and `whenTerminates`. Also add a setup-failure case for finding 30.
    - No streaming test asserts `userMessageForModel` on the runner request. `AiServicesRagChatMemoryBehaviorTest` covers only TokenStream, so the publisher path required by the task has no RAG case. Assert the message for both adapters and its absence on resume, as `AiServiceToolLoopDispatchTest` does.
    - `AiServiceTokenStreamEarlyFailuresTest.java:161–162,214–215,316–326` makes the whole class `@Isolated` to swap `System.err`, and its assertions depend on the slf4j-simple text format. Two fixtures are declared mid-class. Its "other thread" case runs on the test thread after `start()` returns. Use the project's existing log capture if one exists (none does; see the handoff check results), and move the fixtures to the top.
    - `TokenStreamDeliveryTest.java:100–109` initializes its fixtures in `@BeforeEach` instead of at field declaration, as `PLAN.md` asks.

36. **The deprecation notes in `AiServiceTokenStreamParameters` are inconsistent.**
    - **Wrong replacement:** the notes at `:269,368,408,493` tell callers to use `ToolLoopRunner#run`. It offers no TokenStream callbacks or processing executor, and frameworks keep building `AiServiceTokenStream`.
    - **Missing tags:** the getters for `toolServiceContext`, `toolExecutor`, `completeResponseProcessingExecutor` and `streamingChatModel` are not deprecated, although their only setters are deprecated for removal.
    - **Mismatched tags:** the two error-handler getters (`:138,148`) lack `forRemoval` while their setters have it.
    - **Contradictory wording:** the error-handler setters (`:342,355`) are described as a temporary bridge while also having no effect.
    - **Fix:** align the tags and correct the replacement text. Per the user decision in the handoff below, the notes say there is no direct replacement instead of naming a migration path. Task 06 confirms the final list.

37. **Code smells.**
    - `StreamingToolLoopAdapter` takes `Optional<TokenStreamDelivery>` as a constructor parameter and derives the delivery mode from whether it is present. Pass the `Delivery` explicitly, with a nullable or overloaded TokenStream input.
    - `TokenStreamRun.handler` (`AiServiceTokenStream.java:366,437`) is a mutable, non-volatile field written for each model call. The latest call's `hasCompleteResponse()` then picks the delivery thread in the compound condition at `:400–401`. Like `DefaultToolLoopRunner.originalFailure`, it relies on implicit happens-before through the future chain. Make the routing decision explicit at completion time.
    - `PublisherRun` implements both `Flow.Subscriber` and `ToolLoopObserver`. It also shares `terminalResponse` through a plain field, although the approval event could carry it. Only `onToolCompensated` checks `tube.cancelled()`.
    - `AiServiceStreamingEventPublisher.java:119–120` has a double blank line.

38. **Documentation wording.**
    - `TokenStream.java:299–301,317–318` refers to the internal "runner".
    - `ai-services.md:722–723` ("The same rule applies if a custom model throws…") is ambiguous after the resume sentence. Say what happens with `ignoreErrors()` and with `onError()`.
    - The `AiServiceContext.toolLoopConfig` Javadoc still ends with "Change these settings on `ToolService`", which now applies only to blocking and future calls.
    - The new first paragraph of "Event ordering" in `non-blocking.md` describes cancellation of a buffered terminal event. Move it under the cancellation section or retitle the section.

### Earlier issue found during the review

- **Offset announcements with an additional unannounced call** (`ToolLoopRound.java:166–208`). A model announces call A at position 1, A starts eagerly, and the response contains `[A, B]`. No position error is raised. The zero-based dispatch starts A again at position 0, skips B because position 1 is taken, and reports A's result for B. The legacy `startCallsNotAnnounced` used the same mapping, so this is not a Task 05 regression. The new `ToolLoopModelRequest` Javadoc promises support for unannounced calls, and the TokenStream path now uses this dispatch. The user decided to track it in a separate upstream issue, filed as the last step after opening the PR ([Task 06](task-06-verify-and-document.md#after-opening-the-pr)). Issue link: pending.

### Checked without new findings

- **Legacy behavior matched:**
  - The TokenStream reprompt model call has no invocation scope or cancellation handle, the same as legacy `executeSynchronously`.
  - Exceptions from the final callbacks still reach `onError` after the run ends, as legacy `onError` did.
  - Buffered partial responses come only from the last model call, as before.
- **Accepted behavior:** `TokenStreamDelivery` drops queued continuations only when a fatal error escapes, which is the finding 23 behavior.
- **Earlier fixes verified:**
  - The finding 16 terminal gate, finding 13 shared positions, finding 17 turn location, finding 18 failed-decision routing and finding 24 settlement.
  - The six deprecated setters are exactly those core no longer calls.
  - All three `AiServiceTokenStreamParameters` builder sites in `DefaultAiServices` use only the retained setters.
- **Requirements covered by tests:** approval without tools, both resume paths, `onError` on and off the starting thread, observer failure, cancellation before registration, publisher cancellation between announcement and eager start, the cancellation result rules, cancellation during validation, the decorator test for both adapters and the collapsed compensation branches.

### Bookkeeping done during this review

- `PLAN.md`: reopened Task 05, placed the streaming reprompt note under the PR-body heading and merged the duplicate design question into the TokenStream resume note.
- The task file now lists the new sources and tests under affected areas and requires findings 30–38 in "Done when".
- No tests were run. Each finding was confirmed by reading the code and comparing it with the legacy sources.

### Handoff for findings 30–38

The user asked for the triage to be recorded so another agent can take over. Findings 30–38 were open at handoff. The user answered the decisions for 31, 32, 36 and 37 on 2026-12-17; see "User decisions" below. The options are kept for context, listed with the recommended one first.

#### User decisions (2026-12-17)

- **31: Option A.** When `ToolLoopContexts.of(result)` is empty, fall back to the adapter's first request and initial tools, as blocking and future calls do. Build the reprompt request lazily, only when a reprompt happens, and document the streaming behavior in the guide.
- **32: Option A.** The tool's error is primary and the `RejectedExecutionException` is added to it as suppressed. Add a test.
- **36:**
  - **Replacement text.** Say there is no direct replacement and the setter is removed once frameworks move to the runner. Do not write "yet" or anything else that suggests a replacement is coming.
  - **Getters.** Yes. Deprecate the `toolServiceContext`, `toolExecutor`, `completeResponseProcessingExecutor` and `streamingChatModel` getters for removal, and add `forRemoval = true` to the two error-handler getters. Add `@SuppressWarnings("removal")` where core still reads them.
  - **Older setters.** Agreed. Leave `effectiveTools`, `toolSpecifications`, `availableTools` and `toolExecutors` without `forRemoval`; Task 06 decides.
  - Reword the two error-handler setters as ignored and kept only for compatibility, and update the matching "Streaming bridge" note in `PLAN.md`.
- **37: Option B.** Do the small changes from Option A and also split `PublisherRun` into a subscriber interposer and an observer, and pass the suspended response with the approval event instead of keeping the `terminalResponse` field.

#### Options presented to the user

- **31 — decorator result without runner contexts.** What should a streaming reprompt do when `ToolLoopContexts.of(result)` is empty?
  - **Option A (recommended):** fall back to the adapter's own first request and initial tools. This matches blocking and future calls (`ToolAwareRepromptExecutor.reusingOrFallbackRepromptRequest`), so all four styles behave alike.
  - **Option B:** fail with an explicit message that tells decorators to use `toBuilder()`.
  - **Either option:** build the reprompt request lazily, only when a reprompt happens. Today `initialRepromptRequest` runs before the guardrail, so a guarded resume fails even when validation passes. Document the streaming behavior in the guide.
- **32 — exception order when a continuation is rejected after a tool failure.**
  - **Option A (recommended):** the tool's error is primary and the `RejectedExecutionException` is added as suppressed. Rollback, stored results, `originalFailure`, listeners and `onError` then describe the real failure.
  - **Option B:** the rejection is primary and the tool's error is added as suppressed.
- **36 — deprecation notes in `AiServiceTokenStreamParameters`.**
  - **Replacement text.** Option A (recommended): say there is no direct replacement and the setter is removed once frameworks move to the runner. As first presented, this option said "no direct replacement yet"; the user accepted it without "yet". Option B: name `ToolLoopContexts.withStreamingOptions`. It is `@Internal`, so pointing users to it is discouraged.
  - **Getters.** Recommended: also deprecate the `toolServiceContext`, `toolExecutor`, `completeResponseProcessingExecutor` and `streamingChatModel` getters for removal, and add `forRemoval = true` to the two error-handler getters. Core reads then need `@SuppressWarnings("removal")`.
  - **Older setters.** Recommended: leave `effectiveTools`, `toolSpecifications`, `availableTools` and `toolExecutors` without `forRemoval` for Task 06 to decide.
  - **No decision needed:** reword the two error-handler setters as ignored and kept only for compatibility, not as a bridge. Update the matching "Streaming bridge" note in `PLAN.md`.
- **37 — refactoring scope.**
  - **Option A (recommended): small changes only.** Pass the delivery mode to `StreamingToolLoopAdapter` explicitly instead of through `Optional<TokenStreamDelivery>`. Pick the TokenStream delivery thread at completion instead of reading the shared `handler` field. Remove the double blank line.
  - **Option B:** also split `PublisherRun` into a subscriber interposer and an observer, and pass the suspended response with the approval event instead of the `terminalResponse` field. Cleaner, but it grows an already large PR.

#### Check results (2026-12-17)

The three checks were done by reading the code. No tests were run.

- **33: results can be placed in the middle of memory.** `ChatMemory` has no positional insert, but the loop already replaces the whole contents through `replaceMessages` (`ToolLoopExecutionProfile.java:85` and `:228`, calling `set` or `setAsync`). The finding 17 rollback rewrite uses the same path.
  - In `CanceledRunCleanup.storeMissingResults` (`:160–170`), locate the canceled reply by searching backward as `endOfCanceledTurn` does. Build a new list with the missing results right after that reply's stored results, and save it with `replaceMessages`.
  - When the reply is still the last message apart from tool results, keep the current `addMessages`.
  - When the reply can't be found, log at WARN instead of returning silently (`:166–167`).
  - Same limitation as finding 17: a full rewrite can overwrite a message the application adds concurrently.
- **35: no log-capture helper exists.** No test uses `ListAppender`, `LogCaptor` or similar. `ToolCompensationRollbackLoggingTest`, `ToolErrorHandlingNoticeLoggingTest`, `ToolErrorLoggingTest` and `DefaultToolExecutorLocaleTest` swap `System.err` the same way and are also `@Isolated` and `SAME_THREAD`. Keep that pattern in `AiServiceTokenStreamEarlyFailuresTest` and don't add a logging test dependency in this PR; a shared helper can be a follow-up. The rest of finding 35 is mechanical:
  - the wait at `StreamingToolLoopTest:606` that throws `IndexOutOfBoundsException` instead of retrying
  - the fixtures declared mid-class in `AiServiceTokenStreamEarlyFailuresTest`
  - the "other thread" case in `AiServiceTokenStreamEarlyFailuresTest`, which actually runs on the test thread after `start()` returns; make it fail on another thread or rename it to match what it tests
  - the fixtures in `TokenStreamDeliveryTest`, initialized in `@BeforeEach` instead of at field declaration
  - the publisher variants of the TokenStream-only tests, plus the publisher setup-failure case for finding 30
  - the publisher RAG streaming case, with `userMessageForModel` asserted for both adapters and absent on resume
- **38: behavior when a custom model throws on resume.** `reportFailure` in `AiServiceTokenStream.java` (`:513–534`) decides it:
  - **With `onError(...)`:** the failure goes to `onError`. If `onError` throws on the `start()` thread before `start()` returns, that exception escapes `start()`; otherwise it is logged.
  - **With `ignoreErrors()`:** `start()` throws only when no response handler exists yet and the run is not a resume (`toolApprovalResponse == null`). On a resume that is always false, so the failure is logged at WARN as "Ignored error" and `start()` doesn't throw. Throwing from `chat()` and reporting through the handler behave the same.
  - `ai-services.md:723–726` is correct but its last sentence is unclear. Suggested wording: "On a resume, once tools are being resolved, a provider failure or a failure of the model, whether it throws from `chat()` or reports it through its handler, is logged at WARN and not thrown from `start()`."

#### Fix only

- **30.** Construct `PublisherRun`'s fallible state inside the existing `try` in `startSubscription`, so a setup failure reaches `onSubscribe` then `onError` and fires the error listener event. Add the test described in the finding.
- **34.** Replace the guard in `fail()` with `if (tube.cancelled() || !cancellation.complete(null)) return;`.

#### Backward compatibility (checked 2026-12-17)

None of the fixes for 30–38 breaks source or binary compatibility or changes a public signature; checked by reading the code against 1.25.0. Most of the touched code is unreleased (`tool/loop`), package-private (`StreamingToolLoopAdapter`, `TokenStreamDelivery`), private (`PublisherRun`) or `@Internal` (`AiServiceStreamingEventPublisher`, `AiServiceTokenStream`). Keep the public constructor of `AiServiceTokenStream` unchanged during the finding 37 refactor. Two fixes are visible to users, and both have PR-body notes in [PLAN.md](PLAN.md#pr-notes-for-reviewers):

- **36:** the getters deprecated for removal cause new removal warnings in frameworks such as Quarkus LangChain4j; `-Werror` builds need `@SuppressWarnings("removal")`.
- **32:** when a tool has failed, the reported exception is the tool's error instead of the `RejectedExecutionException`, which is attached as suppressed.

If a fix lands differently from the decisions above, update those two PR notes to match.

#### Not part of this handoff

- The offset-announcement issue is tracked in [Task 06](task-06-verify-and-document.md#after-opening-the-pr). The known-limitation note for the PR body is added in that step, not in `PLAN.md` now.
- After the fixes, run the focused suites (`StreamingToolLoopTest`, `TokenStreamDeliveryTest`, `AiServiceTokenStreamEarlyFailuresTest`, `AiServiceToolCompensationTest`, `AiServicesRagChatMemoryBehaviorTest` and the publisher compatibility suites), then the ten-module run. Record the results here and close Task 05 in `PLAN.md` only once 30–38 are resolved.

## Third review follow-up (2026-12-17)

- **30 and 34.** The publisher creates the observer and adapter inside the subscription error boundary. A setup failure reaches the subscriber after subscription and fires one error listener event. Error delivery must claim the same terminal signal as answer and approval delivery. A subscriber throwing inside the terminal callback cannot claim it again.
- **31.** Both streaming modes defer the reprompt executor until a guardrail asks for another answer. A decorator can rebuild a completed result and still reuse the delegated run's first request and tools. If the decorator skipped the runner, the first reprompt prepares the original invocation's tools once. The tests cover both cases and a guarded resume that needs no reprompt.
- **32.** A failed tool remains the primary exception for rollback, the listener and the error callback. The processor rejection is suppressed on that error. The test checks the stored failed result and rolled-back sibling, the compensation reason, both exceptions and the number of submissions.
- **33.** Cleanup finds the canceled reply, counts the contiguous results already saved and inserts the missing suffix before a later turn. At the end of memory it still appends. A missing reply produces a warning. A delayed cleanup test reuses the same calls in both turns. As with the rollback rewrite, replacing a memory snapshot cannot protect against a simultaneous application write.
- **35.** Both adapters cover fatal eager failures, announcement failures, retrieval across tool rounds, and the absence of a model-only user message on resume. Retrieval and resume use separate scenarios because approval requires storing retrieved content. The cleanup wait now retries an empty list. Fixtures are initialized at declaration. The late failure runs on another thread and uses the existing isolated log capture pattern.
- **36.** The six streaming bridge getters and their setters are deprecated for removal. Four inputs have no direct replacement. The two ignored handlers remain for compatibility. The four older setters retain their existing deprecations pending Task 06.
- **37 and 38.** The adapter takes an explicit delivery mode. TokenStream publishes the delivery state before completing a response. The subscriber handles terminal delivery and the observer sends tool events. Each approval event carries its own suspended response internally. The guides and Javadoc explain resume failures, buffered cancellation, build-time settings and reprompt fallback.

The preexisting offset-announcement issue remains scheduled for [Task 06](task-06-verify-and-document.md#after-opening-the-pr).

**Verification.** On JDK 21 targeting Java 17, the focused run passed 693 tests with 64 skipped, including the event and string publisher compatibility suites. The full `./mvnw -B -ntp -o -pl langchain4j -am -Dspotless.skip=true -Dsurefire.failIfNoSpecifiedTests=false test` run passed 8,026 of 8,094 tests across ten modules, with 68 skipped and no failures or errors. A separate run through `langchain4j-agentic` passed all 346 selected service cases and all 29 cross-agent compensation cases.

Spotless applied and checked only the 50 Java files added since `upstream/main`. Strict Javadoc passed for 23 changed production sources with `--release 17 -Xdoclint:all,-missing -Werror`. An external caller compiled with `--release 17 -Xlint:removal,deprecation` produced 12 removal warnings for the six getter/setter pairs and eight ordinary deprecation warnings for the four older pairs. `git diff --check` passed. Findings 30–38 are addressed. Task 05 remains uncommitted for review.

## Fourth review (2026-12-17)

**Reopened Task 05.** Reviewed only the uncommitted Task 05 changes against `2c15b7bb6`: the two new production sources and two new test classes, the 21 changed production files, the test and guide changes, and the plan files. Each candidate finding was checked against the legacy sources at `2c15b7bb6`. Findings 39–53 were open at this checkpoint. Findings 46–53 came from a second pass on the same day, before any of 39–45 was fixed, and were first recorded as a separate fifth review. They are merged here because both passes reviewed the same unchanged tree. No production or test sources were changed. Line numbers refer to the current tree.

### Medium priority

39. **A response processor that throws anything other than `RejectedExecutionException` leaves a TokenStream hanging.** `AiServiceTokenStream.java:391–405`, `TokenStreamDelivery.java:31–41,106–119`, `DefaultToolLoopRunner.java:459–467`.
    - **Scenario:** configure a `completeResponseProcessingExecutor` that throws `IllegalStateException`, for example because it has been closed, and have the model return text.
    - **Mechanism:** the runner's `scheduleResponseProcessing` catches any `RuntimeException | Error` and fails the run. The `TokenStreamDelivery.responseExecutor` wrapper only records `ProcessingRejected` for `RejectedExecutionException`, so `modelCall` stays `Answered`. `deliverOutcome` then retries the same processor for the failure. The second `IllegalStateException` escapes `TokenStreamRun.deliverOutcome`, which only catches `RejectedExecutionException`, and disappears into the unobserved future returned by `whenComplete`.
    - **Effect:** the application gets neither `onError` nor `onCompleteResponse`, and no error listener event fires. It is not logged either.
    - **Legacy:** `onCompleteResponse` caught `Exception` around `completeResponseProcessingExecutor.execute` and called `onError`.
    - **Probe:** a temporary test with that executor reported no callback within three seconds after migration. At `2c15b7bb6`, `onError` received the same `IllegalStateException`.
    - **Fix:** treat every exception thrown by the processor as a scheduling failure in both the wrapper and `deliverOutcome`. Never let `deliverOutcome` throw out of `whenComplete`: report any failure other than a `VirtualMachineError` through `reportFailure`.
    - **Test:** a throwing processor with `onError` (the original exception arrives exactly once) and with `ignoreErrors()` (logged once). Cover both the first response and the continuation after a tool.

40. **On the publisher, a throwing completion listener leaves the subscriber waiting forever.** `AiServiceStreamingEventPublisher.java:258–286,439–489`.
    - **Scenario:** call `shouldThrowExceptionOnEventError(true)` on the listener registrar and register an `AiServiceCompletedListener` that throws.
    - **Mechanism:** `DeliverySubscriber.onNext` claims the terminal signal with `cancellation.complete(null)` and then calls `TerminalEvents.fireCompleted`. The exception propagates out of `onNext` and back through `tube.send`, so `tube.complete()` never runs. `deliverResult` (or `validateOutput`) reaches `delivery.fail`, which returns early because the claim is already taken.
    - **Effect:** the subscriber gets no `FinalResponseEvent` or `ToolApprovalRequestedEvent` and no `onError` or `onComplete`. When the event was buffered, the listener exception is thrown out of the subscriber's `request()` call instead.
    - **Legacy:** the completion event fired before `tube.send`, and the listener failure reached `onError`.
    - **TokenStream:** not affected. `finishRun` catches the listener failure and passes it to `onError`.
    - **Probe:** after migration, the subscriber received only `PartialResponseEvent` and no terminal signal within three seconds. At `2c15b7bb6` it received `onError` with the listener exception.
    - **Fix:** keep the finding 16 boundary, so the claim still happens when delivery begins. If firing the completion event throws, deliver `onError` to the subscriber instead of the terminal event and stop the tube. `TerminalEvents` has already marked the invocation as ended, so no error event fires, as before.
    - **Test:** a throwing completion listener for both a final answer and an approval request, delivered immediately and from the buffer. Check `onError` with the listener exception, no terminal event, and no rollback of the delivered result.

Found on the second pass:

46. **When a later model round answers before `chat()` returns, the TokenStream callbacks move to the tool thread.** `AiServiceTokenStream.java:433–444`, `TokenStreamDelivery.java:97–104`.
    - **Scenario:** no response processor and `executeToolsConcurrently(executor)`. Round 1 requests a tool. Round 2 delivers its answer on the model's own worker thread before `chat()` returns, as a provider with a fast cache or a synchronous handoff can.
    - **Mechanism:** the finding 19 fix defers `chat()` through `afterRegistration` so the runner can attach its continuations first. This only works inside a delivery scope. Round 2 starts from the thread that completes the tool, which has no scope, so `afterRegistration` runs `chat()` at once from inside the runner's `invokeModel`. The model thread completes the response future before `round.awaitModelResponse` attaches its continuation. The runner then continues synchronously on the tool thread, and `deliverOutcome` runs `onCompleteResponse` there.
    - **Effect:** `onCompleteResponse` runs on the tool worker instead of the model worker. A round-2 model failure moves `onError` the same way, and so do the intermediate and tool callbacks of later rounds. This is the same compatibility break as finding 19, now for every round after the first.
    - **Legacy:** the handler processed `onCompleteResponse` directly on the thread that delivered it.
    - **Probe:** a temporary test with a model that answers on a `model-N` thread and joins it before returning. After migration, `onCompleteResponse` ran on `tool`. At `2c15b7bb6`, run in a temporary worktree, it ran on `model-2`. The test and worktree were removed afterwards.
    - **Fix:** a later round's model call must also wait until the runner has attached its continuations. For example, run each TokenStream tool task, or the runner's next-round invocation, inside a `TokenStreamDelivery` scope. Alternatively, have the runner invoke the model through `StreamingOptions.afterRegistration` after attaching. A model that answers inline on the calling thread must keep its current behavior.
    - **Test:** the probe above for `onCompleteResponse`, plus a round-2 model failure for `onError`, with and without output guardrails. Also a configured processor, where the final callback must stay on the processor.

### Low priority

41. **`TokenStreamDelivery` encodes processor failure as a model-call state.** `TokenStreamDelivery.java:19–25,35–38,53–55,109`.
    - `ProcessingRejected` is never matched. Its only effect is that `modelCall instanceof Answered` becomes false and `hasModelCall()` stays true.
    - Assigning it also replaces the `InFlight` or `Answered` value, so the response executor wrapper changes model-call state as a side effect.
    - The comment "The rejection may be suppressed on a tool failure by the time we deliver it" does not explain why `deliverOutcome` must not retry the processor.
    - **Fix:** with finding 39, track a processor failure separately, for example as a volatile flag that `deliverOutcome` reads directly. Keep `ModelCall` for the model call's lifecycle.

42. **Delivery-specific policy is still spread across the shared runner.** `ToolLoopContexts.java:178–199`, `ToolLoopRound.java:181–185`, `ToolLoopRequest.java:655–660`.
    - `withoutBridgeInputs` is public `@since 1.26.0` API. For a TokenStream request with a processor, it also drops the configured tool executor. Neither the name nor the first Javadoc sentence says so.
    - `ToolLoopRound.executeRemainingTools` checks `isTokenStream()` to decide whether to dispatch without joining.
    - The finding 28 concern remains in a different form. The adapter already knows the delivery mode (`StreamingToolLoopAdapter.buildRepromptRequest` switches on it), but the shared code infers it again in two places.
    - **Fix:** have the adapter state each decision explicitly, for example as two named options on `StreamingOptions` (dispatch without joining, and reprompt tools run inline), or set the executor in `buildRepromptRequest`'s TokenStream branch. Keep `withoutBridgeInputs` limited to what its name says.

43. **Test gaps.**
    - **Missing publisher test:** a provider failure on resume. `ToolApprovalTokenStreamTest.resume_resolves_providers_only_at_start_and_reports_the_original_failure` covers only TokenStream. The publisher also resolves providers in the runner on resume.
    - **Fatal sibling not checked:** `StreamingToolLoopTest.a_fatal_eager_failure_does_not_prevent_rollback_of_its_sibling` (`:681–701`) checks the rollback but not that the failed sibling was kept out of the results. Finding 24 required this. Check the single compensation event and that the failed call is not reported as executed.
    - **Weak thread assertions:** in `AiServiceToolCompensationTest.java:2419,2606`, `isNotSameAs(cancellingThread)` only rules out one thread. Assert the expected cleanup thread, as `TokenStreamDeliveryTest` does with the processor's thread name.
    - **Hard-coded timeout:** `TokenStreamDeliveryTest.java:76` uses `orTimeout(10, SECONDS)` although the class defines `TIMEOUT`.
    - **Duplicated helpers:** `StreamingToolLoopTest.storedResultTexts`, `TokenStreamDeliveryTest.storedResults`, `AiServiceTokenStreamTest.toolResultsIn` and `AiServiceToolCompensationTest.toolResultTexts` each filter tool results out of memory. A shared package-private helper is optional.

44. **Code smells in `StreamingToolLoopAdapter`.**
    - `prepareRequest(RunInputs run, ...)` (`:95–123`) names the run inputs `run`, while its local `inputs` holds the chat request parameters. Elsewhere in the TokenStream code, `run` means the `TokenStreamCancellation`. Rename them `runInputs` and `parameters`, or similar.
    - The constructor still does fallible work: memory lookup, tool preparation and `ToolLoopRequest.Builder.build()`. Finding 30 made the publisher safe by constructing the adapter inside the subscription error boundary. A static factory, or a comment on the constructor, would keep that dependency visible to future callers.

45. **Documentation wording.**
    - `tool-approval.md:2185–2188` uses "a changed tool source" and "a tool-source failure during execution" for different cases. "During execution" is unclear. Suggested: "With `TokenStream`, a stale approval and a tool source that no longer offers an approved tool both reach `onError` when the stream starts. With `ignoreErrors()`, `start()` throws the stale approval error, while a tool-source failure after the claim is logged at WARN."
    - `AiServiceTokenStreamParameters` has eight `@deprecated` notes (`:88,162,173,226,285,380,422,507`) that end with "once frameworks migrate to the runner" and never name the type. `AiServiceContext.toolLoopRunner` (`:55`) says "if the runner was bypassed". The `ToolLoopContexts`, `ToolService` and `ToolServiceResult` deprecations introduce it with `{@link ToolLoopRunner#run}` first. Do the same here.
    - `ToolLoopContexts.initialToolSpecifications()` says "for a streaming approval reprompt", but every streaming output guardrail reprompt uses it.
    - The "Event ordering" paragraph in the `AiServiceStreamingEventPublisher` class Javadoc (`:84–86`) has stray line breaks inside a sentence. Reflow it.

Found on the second pass:

47. **Delivery-specific failure handling in `DefaultToolLoopRunner` relies on implicit state.** `DefaultToolLoopRunner.java:102,373,610–612,668,792–795`.
    - **More branches:** besides the two places listed in finding 42, the runner branches on `request.isTokenStream()` three more times: exception identity in `failRound`, exception identity in `invokeModel`, and recording eager results in `processToolResults`. The publisher therefore receives an unwrapped model `CompletionException` while TokenStream receives it unchanged, which matches each adapter's legacy behavior. Nothing in the request says why.
    - **`originalFailure`:** a `volatile` field written from two sites, last write wins and never cleared. `finishRun` prefers it over the failure that actually completed the run. This is correct today only because every write is followed by a failure of the same run. A future path that records a failure and then recovers, or fails differently, would report the stale exception.
    - **Fix:** with finding 42, have the adapter state the rule, for example a `StreamingOptions` flag "preserve model exception identity", or return the original failure through the failed stage instead of a side field.

48. **`scheduleResponseProcessing` turns a fatal error from the processor into an ordinary rejection.** `DefaultToolLoopRunner.java:459–466`.
    - If `responseExecutor.execute` throws a `VirtualMachineError`, `ready.complete(rejected)` normally succeeds and the error flows into `onRejection`. On a tool continuation, `settleRejectedContinuation` then attaches a `StackOverflowError` as a suppressed exception or propagates it as the scheduling failure. The fatal error is rethrown only when `ready` was already complete, which inverts the rule used elsewhere ("a `VirtualMachineError` is rethrown directly").
    - The catch variable is named `rejected` although it catches every `RuntimeException | Error`. That is the same naming gap as finding 39.
    - **Fix:** rethrow a `VirtualMachineError` unconditionally (after completing `ready` exceptionally, so the run does not hang) and fix this together with finding 39.

49. **The rule for the model-only user message is duplicated.** `StreamingToolLoopAdapter.java:116–120` repeats `ToolService.userMessageForModel` (`ToolService.java:1744–1752`): memory present, `storeRetrievedContentInChatMemory` false, user message different from the original. If one copy changes, streaming and blocking calls store different turns. Share one helper (the package boundary needs an `@Internal` static method), or document why the copies must stay identical.

50. **A failure can be dropped silently when errors are ignored.** `AiServiceTokenStream.java:518–520`. `reportFailure` calls `run.keepErrorHandlerFailure(failure)` and ignores the result. If the call is not on the starting thread, or `start()` has already returned, the method returns `false`. The failure is then neither thrown nor logged, and no listener event fires either, since `run.end()` was claimed just before. Today every failure before the first model call is reported synchronously on the starting thread, so this is latent. Log at WARN when `keepErrorHandlerFailure` returns `false`, as `notifyError` does.

51. **Code smells in the adapters.**
    - **Duplicated guardrail state:** both `AiServiceTokenStream` (`:61,473`) and `AiServiceStreamingEventPublisher` (`:126,447`) keep `commonGuardrailParams` to decide whether output validation runs. `StreamingToolLoopAdapter.buildOutputGuardrailRequest` then calls `guardrails.orElseThrow()` (`:182`) on its own copy, which fails with a message-less `NoSuchElementException` if the two diverge, for example after a `guardrailsForRun` change. Let the adapter answer "has output validation" and own the parameters.
    - **Two configuration lookups in the publisher:** `DeliverySubscriber` derives the listener registrar from `context.toolLoopConfig` or `context.eventListenerRegistrar` (`:245–246`). `PublisherRun` calls `StreamingToolLoopAdapter.configuration(parameters)` separately (`:315`), which can build a new config through `createToolLoopConfig`. Compute the configuration once per subscription and pass it to both, as `TokenStreamRun` does.
    - **Naming and comments:** `PublisherRun.delivery` is the `DeliverySubscriber`, while `delivery` in the TokenStream code is a `TokenStreamDelivery`. Rename the publisher field `subscriber`. The class comment of `TokenStreamDelivery` (`:11–13`) speaks of "the runner's continuations" and "future composition", which assumes knowledge of the runner internals. State the guarantee instead: which thread runs each application callback, and that a fatal handler error reaches the delivering thread.

52. **Documentation.**
    - **Undefined term, wrong link (`tool-approval.md:329`):** the new resume-failure paragraph says "after the marker is gone". "Marker" is the internal `ToolApprovalMarker` and appears nowhere else in the guides, which call it "the suspended response" or "the suspension". "Removal or approval processing" is also unclear. The link `tools#compensating-tool-actions` lands at the top of that section, about 245 lines above the cleanup rules under "Enabling Compensation". Cleanup also stores results without compensation (`CanceledRunCleanup.java:78`). The paragraph is one line of about 400 characters. Reword it in user terms, link the specific section and wrap it.
    - **Undefined term (`tools.md:1072`, `AiServices.java:668`):** "A gatekeeper can also defer an individual call". The guides never mention gatekeepers. The two built-in gatekeepers are private, and a custom `ToolRoundGatekeeper` needs a replaced `ToolLoopConfig`. Name the user-visible reasons (round limit, policy, missing executor) and link `ToolRoundGatekeeper` in the Javadoc, or drop the sentence.
    - **Lost statement (`tools.md:2180–2189`):** the rewrite removed the only sentence saying that compensation after a tool error does not restore the `captureContext()` context. Only cancellation cleanup is now described. Restore one sentence for the tool-error case.
    - **Hidden effect (`AiServiceTokenStreamParameters.java:395–396`):** "A synchronous output guardrail reprompt runs its tools on this processor…" does not say that `withoutBridgeInputs` drops the tool executor, so `executeToolsConcurrently(..)` is ignored and the reprompt's tools run one after the other on the processing thread. Say so, and drop the "worker/wrappers" sentence.
    - **Internal terms in public Javadoc:** `AiServiceContext.toolLoopConfig` says "streaming adapters" for a package-private class. Say "`TokenStream` and `Flow.Publisher` calls". `ToolLoopRunner.java:59–60` describes a TokenStream response processor that a framework caller can only set through the `@Internal` `withStreamingOptions`. Keep the public runner contract to the tool or default executor.
    - **Placement and wording:** the new announcement and cancellation sentences in `AiServiceStreamingEvent.java:64–68` were added to the unrelated "Every event carries the `InvocationContext`" paragraph. Start a new `<p>`. "Every complete announcement" (`non-blocking.md:58–61`, matching Javadoc in `TokenStream.java` and `AiServiceStreamingEvent.java`) is jargon. Say "every call announced through `CompleteToolCallEvent` or `onCompleteToolCall`". `guardrails.md:308–310` says "all four AI Service modes" without linking `non-blocking#the-four-modes`. "Does not store its conversation in chat memory" reads as if nothing is stored. Only the reprompt's tool calls and results are left out.
    - **Spelling:** the four guides used "cancelled" and "cancelling" only (15 occurrences at `2c15b7bb6`). The changes add "Canceling" and "canceling" (`non-blocking.md:278,280,283`, including a heading and its anchor) and "canceled" (`tools.md:2436`). Use the British spelling.

53. **Test gaps and fragile tests.**
    - **Assertions before cleanup settles:**
      - `AiServiceTokenStreamTest.java:732–735` and `:1036–1037` check `tools.ran`, the execution count and the exact callback list before the new wait for the stored results. With an inline tool executor, cleanup is handed to the default executor, so a tool started wrongly or a late callback during cleanup would come after these checks.
      - `ToolApprovalCancellationTest.java:467–469` checks `bank.calls`, `callbacks` and the request count before `assertTheCallGetsAResult()`.
      - Move the assertions after the wait, or repeat them there.
    - **One side of the finding 16 boundary cannot fail:** `StreamingToolLoopTest.java:805–811`, the non-buffered branch, asserts no rollback immediately after the subscriber cancels inside the terminal callback. Tools run inline, so a wrong rollback would be handed to the default executor after the assertions run. Drain a test-controlled cleanup executor first, or use Awaitility `during(...)`.
    - **Counts after waiting for the first event:** `AiServiceToolCompensationTest.awaitCompensation` (`:3735`) returns at the first compensation event. About 14 callers then assert exactly one event or one `uncredit`, so a duplicate rollback arriving later would go unnoticed. `:3165,3173` runs only the last queued task, assumes it is the cleanup, and never runs the skipped `withdraw` dispatch. Run the whole queue, then assert that nothing changed.
    - **Missing publisher cases:**
      - `StreamingToolLoopTest.java:704–731` has no `PUBLISHER,true` case, and `lateHandle` is ignored in publisher mode.
      - `:571` leaves out `PUBLISHER,false`, the eager path for an omitted announced call.
      - `:647–677` (offset-position cancellation) runs only for TokenStream, although the publisher uses the same mapping.
    - **Names that claim more than the tests check:** `a_guarded_resume_accepts_a_new_result_without_preparing_a_reprompt` (`StreamingToolLoopTest.java:273–329`) never checks that no reprompt was prepared. Count tool resolutions or model calls.
    - **`TokenStreamDeliveryTest`:**
      - `:311` asserts `errors` is empty, which can never fail for a canceled stream.
      - The only worker is named `"processor"` (`:74`) even in `model_worker_delivers_the_answer…` (`:411`), where no processor is configured.
    - **`AiServiceTokenStreamEarlyFailuresTest`:**
      - `:253,281` check only `hasMessageContaining("missing")` without the exception type.
      - `:258` shadows the `model` field.
      - The `streamThrowingDirectly` helper (`:284`) sits between tests.
    - **Timeouts and imports:**
      - `StreamingToolLoopTest.java:127,309,863,977` and `AiServiceTokenStreamCompleteResponseProcessingExecutorTest.java:87` hard-code `orTimeout(10, SECONDS)` instead of the `TIMEOUT` constant. Finding 43 covers only `TokenStreamDeliveryTest`.
      - `AiServiceTokenStreamTest.java:5` adds the `await` import between two AssertJ imports. Spotless runs only on new files ([Spotless on new files only](PLAN.md#spotless-on-new-files-only)), so fix the order by hand in this modified file.

### Checked without new findings

- **Earlier fixes still in place:** the fixes for findings 1–38 recorded in the three follow-ups. Spot checks covered the finding 13 position mapping, finding 16 terminal claim, finding 17 turn location, finding 24 settlement, finding 30 subscription boundary, finding 31 deferred reprompt, finding 32 suppression order and finding 33 reply lookup.
- **Runner and cleanup:** the finding 13, 15, 17, 24 and 33 fixes in `ToolLoopRound`, `CanceledRunCleanup.storeMissingResults`, `findStoredReply` and `ToolService.endOfCanceledTurn`.
- **Synchronous throws:** a response scheduled without a processor can throw `CancellationException` synchronously, but every caller runs inside `thenCompose`.
- **No missing round:** `finishRun` cannot reach `requireCurrentRound()` without a round, because `startLoop` and `executeResumedRound` start one first.
- **Executors that never throw:** the `afterRegistration` executors are inline or `TokenStreamDelivery::afterRegistration`, and neither throws.
- **Legacy behavior matched:**
  - When output guardrails are present but `onCompleteResponse` is not set, TokenStream skips guardrails and never delivers buffered partial text, as legacy did.
  - A rejected final handoff with a configured processor reaches `onError`, as legacy did.
- **Processor timing:** the processor is only used after a complete response, so recording a processor failure cannot replace an in-flight model call.
- **Not regressions:** the tests helper's vacuous-assertion claims for `StreamingToolLoopTest` (`:404`, `:466`) do not hold, because the executors are inline. The compensation thread assertions read a non-null thread after the undo has run.
- **Runner and invoker:**
  - The runner calls every model invoker inside `CurrentInvocation.callWith` and `failOnThrow` (`DefaultToolLoopRunner.java:785–788`). The publisher's model call (unlike legacy, without its own `callWith`) and the TokenStream reprompt invoker therefore keep the invocation scope. A synchronous throw from them still fails the run.
  - The new cleanup after a successful completion (`:376–383`) and the existing race handler (`:386–389`) cannot both start cleanup, because the second requires `result.isCancelled()`.
- **Legacy behavior matched:**
  - `AiServiceStreamingEventPublisher.fail` unwraps `CompletionException`, as the legacy publisher did.
  - A nested scope on the processor thread for an inline model answer causes one extra processor task per response, which matches the legacy rule of one processing task per complete response.
- **Cleanup and memory:**
  - `CanceledRunCleanup.storeMissingResults` and `findStoredReply` handle a missing reply, a reply at the end of memory and a later turn.
  - `endOfCanceledTurn` and `lastIndexOfResult` stop at the canceled turn only for `INVOCATION_CANCELLED`.
- **Requests and tools:**
  - `ToolLoopRequest.toBuilder()` keeps the same `repromptContexts` reference, so a decorator that copies the request still records its reprompt source. `withoutBridgeInputs` clears it for reprompts.
  - `DefaultAiServices` passes the guarded user message through `invocationContext.userMessage()`, which `configureStreamingTools` and the model-only user message rule both read.
- **Delegated checks:** guide and Javadoc statements on event ordering, intermediate-callback failures, the cleanup executor and context, error-handler deprecation links and deferred reprompt preparation match the code.

### Bookkeeping done during this review

- `PLAN.md`: reopened Task 05 in the task list and added a fourth review note under the Task 05 outcome, covering findings 39–53 and their decisions.
- Task file: "Done when" now requires findings 39–53 to be fixed as the decisions record.
- **Probes:**
  - A temporary test reproduced findings 39 and 40 on the current tree. The same test at `2c15b7bb6`, run in a temporary worktree, showed `onError` for both.
  - A second temporary test reproduced finding 46 on the current tree. At `2c15b7bb6`, run in a temporary worktree, it delivered `onCompleteResponse` on the model thread.
  - The tests and worktrees were removed afterwards. No other tests were run.

## Fourth review decisions (2026-12-17)

Decisions taken with the user, one finding at a time. Every finding from 39 to 53 now has a decision, and all of them are fixed in Task 05. The [fourth review follow-up](#fourth-review-follow-up-2026-12-17) records the implementation and verification.

- **Finding 46: fix the ordering in the runner (option B).**
  - The runner attaches its response continuation before it calls the model, and starts the model call through `StreamingOptions.afterRegistration`. This applies to every round, including later rounds started from a tool thread, reprompts and approval resumes, and to both adapters.
  - The runner still does not branch on the adapter type for this. Coordinate the change to `invokeModel` with the work on findings 42 and 47.
  - Rejected: a `TokenStreamDelivery` scope around TokenStream tool tasks (option A), because it covers only rounds started from a tool thread. Deferring the regression was also rejected.
  - A model that answers inline on the calling thread keeps its current behavior.
  - **Tests:** a round-2 answer delivered on a model thread before `chat()` returns must reach `onCompleteResponse` on that thread. A round-2 model failure must reach `onError` on the model thread, with and without output guardrails. With a configured response processor, the final callback must stay on the processor.
- **Findings 42 and 47: adapters state their rules through named `StreamingOptions`; the runner stops asking which adapter it serves.**
  - **Named options:** replace the five `isTokenStream()` branches in `DefaultToolLoopRunner` and `ToolLoopRound` with explicit fields on the `@Internal` `StreamingOptions` record. Each adapter sets its own values. The rules to name: dispatch tools without joining the tool worker (finding 10), keep the model exception unchanged in `invokeModel` and `failRound` (TokenStream) or unwrap `CompletionException` (publisher), and record eager results in `processToolResults`. Field names are settled during the fix, for example `dispatchWithoutJoining`, `preserveModelExceptionIdentity` and `recordEagerResults`. Each field gets a one-line Javadoc saying which legacy behavior it keeps.
  - **Executor drop moves into the adapter:** `ToolLoopContexts.withoutBridgeInputs` only clears the bridge inputs its name describes. The TokenStream branch of `StreamingToolLoopAdapter.buildRepromptRequest` removes the tool executor itself when a response processor is set. The method's `@since 1.26.0` is unreleased and absent from `upstream/main`, so changing it breaks nothing.
  - **`originalFailure` goes away:** the failed stage carries the original exception to `finishRun`, so no side field can report a stale failure.
  - **Reprompt behavior kept and documented:** during a synchronous output guardrail reprompt with a response processor, `executeToolsConcurrently(..)` is ignored and the reprompt's tools run one after the other on the processing thread. This avoids waiting on work queued to the same worker. Document it in the `completeResponseProcessingExecutor` Javadoc of `AiServiceTokenStreamParameters`, as finding 52 asks, and next to the executor drop in the adapter.
  - Rejected: keeping `isTokenStream()` with a comment at each branch, because the shared runner would still depend on its callers.
  - **Tests:** this is a refactor, so the existing tests for both adapters must pass unchanged. Add a test for any rule that no existing test pins down, and for the reprompt case if no test checks that its tools run on the processing thread.
- **Finding 49: share one helper for the model-only user message rule (option A).**
  - Make `ToolService.userMessageForModel(AiServiceContext, InvocationContext, ChatMemory)` an `@Internal public static` method with `@since 1.26.0`, and have `StreamingToolLoopAdapter.prepareRequest` call it instead of repeating the rule. This follows the precedent of `ToolService.runToolLoopSync`, an `@Internal public static` helper added in this work for the same package boundary.
  - Rejected: keeping both copies with cross-referencing comments (option B), because nothing would enforce that they stay identical.
  - **Tests:** a streaming call (TokenStream and publisher) with chat memory, a retrieval augmentor and `storeRetrievedContentInChatMemory(false)` must send the augmented message to the model and store the original user message in memory, as a blocking call does. Reuse an existing test if one already covers this.
- **Finding 51: fix all three smells in Task 05.**
  - **a. `StreamingToolLoopAdapter` owns the guardrail parameters.** The adapter holds the per-run `commonGuardrailParams` and answers whether the run has output validation. `AiServiceTokenStream` and `AiServiceStreamingEventPublisher` ask it and drop their own fields. The `guardrailService().hasOutputGuardrails(methodKey)` lookups in both adapters (TokenStream `:383`, publisher `:310`) may move into the same answer. The `orElseThrow()` in `buildOutputGuardrailRequest` can no longer see a diverged copy. If an absent value is still possible there, fail with an `IllegalStateException` that has a message.
  - **Caveat, single entry point:** the guardrail parameters stay on the caller side. They must not reach the runner through `StreamingOptions`, `ToolLoopRequest` or `ToolLoopConfig`; the runner has no use for them, and `PLAN.md`'s "Single entry and exit point" rule keeps its input limited to what it needs.
  - **b. The publisher computes its configuration once per subscription.** Resolve it once, as `TokenStreamRun` does, and pass it to both `DeliverySubscriber` (for the listener registrar) and `PublisherRun` (for the runner). This removes the separate `context.toolLoopConfig`/`context.eventListenerRegistrar` lookup at `:245–246`. Resolve it inside the subscription error boundary from finding 30, so a failure still reaches `onError`.
  - **c. Naming and class comment.**
    - Rename `PublisherRun.delivery` to `deliverySubscriber`, not `subscriber` as the finding suggested: `DeliverySubscriber` already has a `subscriber` field, which would read `subscriber.subscriber`.
    - Rewrite the `TokenStreamDelivery` class comment (`:11–13`) as a guarantee: which thread runs each application callback, and that a fatal handler error reaches the thread that delivered the response. Drop the references to the runner's continuations and future composition.
  - **d. Scope:** fixed in Task 05, together with findings 39, 41, 46 and 42/47, which change the same code. Rejected: deferring to Task 06, which would change the adapters twice.
  - **Tests:** a refactor, so the existing tests for both adapters must pass unchanged. A failure while the publisher resolves its configuration must still reach `onError`; reuse the finding 30 test if it covers this.
- **Finding 44: rename the `prepareRequest` names and replace the fallible constructor with a static factory (option A).**
  - **Names:** in `prepareRequest`, the parameter `run` becomes `runInputs` and the local `inputs` becomes `requestParameters`. `parameters` is not used because the adapter already names its `AiServiceTokenStreamParameters` that way.
  - **Factory:** a static factory, for example `StreamingToolLoopAdapter.prepare(...)`, does the fallible work (memory lookup, tool preparation, `ToolLoopRequest.Builder.build()`). Its Javadoc says it may throw and must be called inside the caller's error boundary. The constructor becomes private and only assigns fields. Both call sites (`AiServiceTokenStream.java:375`, `AiServiceStreamingEventPublisher.java:311`) use the factory; the publisher keeps calling it inside the finding 30 subscription error boundary. The factory takes the arguments as changed by finding 51 (guardrail parameters, the publisher's single configuration).
  - Rejected: keeping the constructor with a comment (option B), because nothing at the call site would show that it can fail.
  - **Tests:** a refactor, so the existing tests must pass unchanged, including the finding 30 test for a failure while the publisher prepares its run.
- **Finding 52, two wording choices.** The other finding 52 items keep the fix stated in the finding.
  - **a. Rewrite the "gatekeeper" sentence in user terms.** In `tools.md:1072`, replace "A gatekeeper can also defer an individual call." with "A call that would exceed `maxToolCallingRoundTrips` also waits for the full response." In the `AiServices` Javadoc (`:668–669`), use the same sentence and add "…or one deferred by a custom {@link ToolRoundGatekeeper}" for framework readers. Rejected: dropping the sentence, which would leave readers without the reason a call sometimes does not start early.
  - **b. US spelling for the new text.** Keep "Canceling"/"canceling" (`non-blocking.md:278,280,283`, including the heading and its anchor `#canceling-a-buffered-response-or-approval-request`) and "canceled" (`tools.md:2436`). The finding's suggestion to switch to British spelling is rejected, so no change is needed for this item.
    - Scope: existing British prose in the guides is not converted in Task 05. Public API names (`onCancelled`, `AiServiceCancelledEvent`, `CompensationReason.INVOCATION_CANCELLED`) and quoted runtime messages (for example "The call was not completed: the invocation failed or was cancelled") never change spelling, because renaming them would break callers or the documented text.
- **Finding 43, duplicated helpers: merge them into one package-private test helper (option A).**
  - Add one package-private test helper class in `dev.langchain4j.service` (test sources) that reads tool results from a `ChatMemory`: the result messages, their texts, and their texts for one tool name. Names are settled during the fix.
  - Replace the four copies the finding lists: `StreamingToolLoopTest.storedResultTexts` (new; it reads the `memory` field, so callers pass it), `TokenStreamDeliveryTest.storedResults` (new; `SyncOnlyMemory` is a `ChatMemory`), and `AiServiceTokenStreamTest.toolResultsIn` and `AiServiceToolCompensationTest.toolResultTexts(memory, toolName)` (both already present at `2c15b7bb6`). Also replace the identical `AiServiceToolCallMemoryTest.toolResultsIn`, already present at `2c15b7bb6` and on `upstream/main`, so no copy is left in the package.
  - Copies in other packages (`service.tool.ToolServiceTest`, `ToolCompensationEqualCallsTest`, `service.tool.loop.ToolLoopCompensationTest`, `ToolApprovalHarness`) are out of reach of a package-private helper and stay as they are.
  - Rejected: leaving the copies (option B).
  - **Tests:** a test-only refactor, so assertions stay unchanged and the affected classes must pass.
- **Confirmed as written: findings 39, 40, 41, 45, 48, 50, the remaining finding 52 items and finding 53.** Each keeps the single fix stated in its finding, to be done in Task 05. The notes below only pin down details.
  - **39, 41 and 48 together:** any exception from the response processor is a scheduling failure, both in `TokenStreamDelivery.responseExecutor` and around `delivery.deliverOutcome`. `deliverOutcome` never throws out of `whenComplete` and reports every failure except a `VirtualMachineError` through `reportFailure`. A processor failure gets its own flag; `ModelCall` describes only the model call. `scheduleResponseProcessing` fails `ready` first and then always rethrows a `VirtualMachineError`, and its catch variable is no longer named `rejected`. Tests: `onError` receives the exception exactly once, and with `ignoreErrors()` it is logged once, for the first response and for the round after a tool.
  - **40:** a throwing completion listener keeps the finding 16 boundary: the subscriber gets `onError` with the listener's exception instead of the terminal event, the tube stops, and the delivered result is not rolled back. Tests: a final answer and an approval request, each delivered immediately and from the buffer.
  - **45:** the wording fixes listed in the finding, including `{@link ToolLoopRunner#run}` in the eight `@deprecated` notes and the `AiServiceContext.toolLoopRunner` Javadoc, and "for a streaming output guardrail reprompt" in `ToolLoopContexts`.
  - **50:** log at WARN when `keepErrorHandlerFailure` returns `false`, as `notifyError` does.
  - **52, remaining items:** as listed in the finding. The reprompt Javadoc item is covered by decision d of findings 42 and 47.
  - **53:** as listed in the finding. For the two "add a publisher case or rename the test" items (the late-handle case and the omitted announced call), the fix adds the publisher case if the publisher can reach that path, and otherwise renames the test and limits its parameter to TokenStream. The choice and its reason are recorded with the fix.

## Fourth review follow-up (2026-12-17)

Findings 39–53 are addressed. The new tests reproduced the extra processor submission, the missing publisher error (or an exception escaping a buffered request), and delivery on the tool worker before the changes.

- **39, 41, 48, 50.** Processor failure is independent of the model call. A failed submission ends the wait without retrying the processor. Fatal processor errors fail the waiting stage and are rethrown. An ignored preparation error that cannot escape `start()` is logged at WARN. Tests cover the first response, the response after a tool, a separate final handoff and a fatal error.
- **40.** The subscriber claims completion when the terminal event reaches it. A throwing completion listener stops the subscription and delivers the exception through `onError`. The invocation remains complete. Tests verify immediate and buffered delivery of both an answer and an approval request, with no second terminal notification or rollback.
- **42, 46, 47.** The runner registers response processing and the next step before starting each streaming model call. A synchronous publisher can complete 500 tool rounds without nesting subscriptions. Fast second-round answers and errors stay on the model thread without a processor, including with output guardrails. Configured processors still deliver final answers. The adapters specify dispatch, exception identity and eager reporting through named options. A failed stage carries explicit completion exceptions through cleanup. The adapter selects sequential tools for synchronous reprompts on a processor.
- **44, 49, 51.** The adapter factory prepares the request inside the start or subscription error boundary. It owns the output guardrail parameters and shares `ToolService.userMessageForModel` with the other modes. Each subscription uses one configuration for the listener registrar and the runner. The existing setup-failure and augmented-message tests cover these paths.
- **45, 52.** Updated the guides and Javadoc on announcement timing, memory, compensation context, cancellation, approval failures, reprompt execution and framework migration. Kept US spelling in new prose and preserved API names and quoted runtime messages.
- **43, 53.** Added publisher coverage for resume provider failure, offset positions with deferred calls and the omitted eager announcement. The publisher can start a call before a response omits it, so the test checks execution and rollback. A late streaming handle applies only to TokenStream. A publisher receives its subscription before announcements and has a separate cancellation test. Tests now check the fatal sibling, compensation counts, executor threads, model call counts and post-cleanup state. They drain all queued work, share memory helpers and use the timeout constants.

**Verification.** On JDK 21 targeting Java 17, the offline ten-module reactor passed 8,046 tests with 68 skipped and no failures or errors. The sandbox blocked the local HTTP server in `UtilsTest.read_bytes`, so the successful full run used host permissions. After adding the separate final handoff case and formatting, all 2,038 selected service tests passed, including 54 in `StreamingToolLoopTest` and 26 in `TokenStreamDeliveryTest`. All 29 `CrossAgentCompensationTest` cases passed. Spotless applied and checked the 51 new Java files only. Strict Javadoc passed for all 23 changed production sources. `git diff --check` passed.

## Fifth review (2026-12-17)

**Reopened Task 05.** Reviewed only the uncommitted Task 05 changes against `2c15b7bb6`: the production sources, the guides and Javadoc, and the test classes. The review re-read the adapters, `TokenStreamDelivery`, the runner changes, `CanceledRunCleanup` and `ToolService`, then spot-checked the fixes for findings 1–53. Nothing in 1–53 had regressed. Two new findings (54 and 55) are behavior changes against `2c15b7bb6` that the plan does not record. The others are smaller. No production or test source was changed. Line numbers refer to the current tree.

### Medium priority

54. **Tool providers now resolve when `start()` runs or the publisher is subscribed, and again on every `start()`.** `StreamingToolLoopAdapter.java:144–148`, `ToolService.configureStreamingTools` (`ToolService.java:1354–1358`), `DefaultAiServices.java:~875`.
    - **Mechanism:** the old streaming path called `ToolService.createContext(..)` while the AI Service method ran, so `ToolProvider.provideTools(..)` ran once, on the calling thread, and every `start()` of that stream reused the result. Finding 11 and the resume decision moved resolution into the runner's `staticToolResolver`, which runs on each start or subscription. The move was recorded for resume only (`PLAN.md`, Resume row and PR note "TokenStream resume checks"). Ordinary calls changed too.
    - **Probe:** a stream with a counting provider. The stream was created, then started twice. At `2c15b7bb6` the count was 1 after the method call, 1 after the first `start()` and 1 after the second. On the current tree it is 0, 1 and 2. A temporary test ran in both trees and was removed.
    - **Effect:**
      - `provideTools` runs on the thread that calls `start()`, which can differ from the thread that called the AI Service method. A provider that reads thread-bound state such as a request scope, a security identity or MDC sees a different thread. `PLAN.md` gives exactly this reason for the runner's resolver guarantee, so it applies here too.
      - A provider that is expensive or has side effects runs once per `start()` instead of once per call.
      - A provider failure now surfaces during `start()` (`onError`, or a throw with `ignoreErrors()`), as an error event of the run. Before, it surfaced through `FailedTokenStream` created by the method call. The probe showed `onError` in both trees, so the visible outcome matches. Only the timing differs.
    - **Not covered:** `tools.md:1333` says a provider "will be called each time the AI service is invoked". `TokenStream.start()` says only "the model call, the tools and the output guardrails run again". Neither names the change. No test pins it, and `ToolApprovalTokenStreamTest.resume_resolves_providers_only_at_start…` covers only resume.
    - **Decide:** keep the new timing, or resolve once per AI Service call and let every start reuse the result.
      - **Keep:** it matches "each start is a separate invocation" and the runner's resolver contract. Add a PR note, state it in the `TokenStream.start()` Javadoc and `tools.md`, and add a test (provider count and thread after two starts, for both adapters).
      - **Resolve once per call:** the method call would resolve the providers and pass the result to the adapter, which hands it to `withPreparedTools`. That reintroduces the prepared-tools bridge for ordinary calls and resolves before the claim on resume, which the Resume row rejected.
      - Lean: keep, with the note and test.

55. **A fatal error thrown by an application callback no longer reaches `onError`.** `AiServiceTokenStream.java:404–414`, `TokenStreamDelivery.java:96–103`.
    - **Scenario:** `onCompleteResponse` (or another terminal callback) throws a `VirtualMachineError`, for example a `StackOverflowError` from a deep handler.
    - **Mechanism:** `finishRun` rethrows every `VirtualMachineError`. `run.end()` has already claimed the run, so no error event or `onError` follows. The error escapes to the thread that delivered the response, usually the model's I/O thread.
    - **Probe:** a model that calls `onCompleteResponse` on its own thread, with a handler that throws `StackOverflowError`. At `2c15b7bb6` the error handler received it and the model thread returned normally. On the current tree the model thread receives it, `onError` is never called and `start()` returns normally.
    - **Recorded?** Finding 23 and the `TokenStreamDelivery` comment record a fatal error escaping from the *error handler* and the *response processor*. A fatal error from the success callback is not recorded, and no test covers it.
    - **Decide:** either keep the escape (consistent with "a `VirtualMachineError` is rethrown directly" elsewhere in the plan) or route it to `onError` as before. Lean: keep, add a PR note, a one-line statement in the `TokenStream.onCompleteResponse` Javadoc, and a test that pins the new behavior.

### Low priority

56. **The runner still infers "streaming" from `streamingOptions().isPresent()`, and the new internal API has a boolean trap.** `DefaultToolLoopRunner.java:382,896`, `ToolLoopContexts.java:76–91,203–215`, `ToolLoopRequest.java:554–558`.
    - The decision for findings 42 and 47 named three options and replaced the five `isTokenStream()` branches. Two more places still read the presence of `streamingOptions` to decide behavior: watching for a cancellation after a completed result (`finishRun`) and recording the reprompt source (`buildCompletedResult`). They are not named options, so the shared runner still treats "streaming" as a mode. (The cleanup executor choice in `CanceledRunCleanup` reads the `responseExecutor` option, so it is fine.) At minimum, give them one named accessor (for example `isStreaming()`) so the rule has a home.
    - `withStreamingOptions` takes three adjacent booleans. The adapter compensates with `/* name= */` comments, which a refactor can leave stale. A small `@Internal` builder or an enum set would make the call self-checking.
    - The `@param` list on `withStreamingOptions` omits `builder`, `responseExecutor` and `afterRegistration`, and the record `StreamingOptions` documents three of its six components. Strict Javadoc passes only because `missing` is excluded.
    - The build error for prepared tools still says "carries its tools and requires firstResponse or resume", although a request with streaming options may now also carry `firstRequest`. Make the message say so.

57. **`StreamingToolLoopAdapter` shape.** `StreamingToolLoopAdapter.java:48–110,160–168,368–375`.
    - `prepare(..)` takes a `Delivery` enum and a nullable `TokenStreamDelivery`, so `PUBLISHER` with a delivery object and `TOKEN_STREAM` with `null` are both representable. The second fails only at `Objects.requireNonNull` inside `prepareRequest`. Let the TokenStream caller pass its delivery and the publisher caller pass nothing, for example through two small factory methods or a sealed delivery type, and drop the enum switch.
    - `Preparation` exists only to carry arguments into the constructor and `prepareRequest`, and the constructor then copies seven of its fields into the adapter. Either keep `Preparation` as the adapter's state or pass the fields directly.
    - `buildRepromptRequest` tests `delivery == Delivery.TOKEN_STREAM && hasResponseProcessor`. `hasResponseProcessor` is already false for the publisher, so the first condition is redundant. Say the intent once, in the factory that computes the flag.

58. **`DeliverySubscriber` shares mutable state across threads without a safe publication.** `AiServiceStreamingEventPublisher.java:239–243`.
    - `registrar` and `subscription` are plain fields. `startSubscription` and `onSubscribe` write them on the subscribing thread. `fail(..)` and `onNext(..)` read them from model, tool and guardrail threads. In practice the executor handoff orders the writes, but nothing in the code guarantees it. Mark both `volatile`, or set `registrar` through a final holder.
    - `fail(..)` falls back to `context.eventListenerRegistrar` when `registrar` is null, which only happens when `configuration(parameters)` itself threw. A one-line comment would say so, because `onNext` uses `registrar` with no fallback.

59. **Test and documentation gaps for findings 54 and 55.** No test or note covers either one.
    - Add the provider-count test for both adapters (finding 54) and the fatal callback test (finding 55). Reuse `TokenStreamDeliveryTest`'s hand-driven model for the second.
    - After the decisions, add a PR note for each and update `TokenStream.start()` and `onCompleteResponse` and the sentence in `tools.md:1333`.

### Checked without new findings

- **Earlier fixes still in place:** spot checks of findings 13, 16, 17, 24, 30–34, 39–41, 46, 48 and 49 against the current code and tests. All hold.
- **Behavior still matching `2c15b7bb6`** (probed in a temporary worktree, then removed):
  - A provider that throws reaches `onError` in both trees.
  - The publisher's terminal claim (`cancellation.complete`) still lets a subscriber cancel only before the terminal event arrives.
  - `fail()` still unwraps `CompletionException`.
- **Code quality:** the new classes have no unused imports, no `System.out`, no sleeps and no JUnit or Hamcrest assertions. Every executor the tests create is shut down. The remaining helper duplicates in other packages are out of scope, as decided for finding 43.
- **Documentation:** the guide and Javadoc statements on event ordering, buffered cancellation, compensation context, cleanup executor and reprompt tools match the code. `Canceling` follows US spelling, and API names and quoted runtime messages keep their original spelling, as decided for finding 52.
- **Spotless:** the five new files pass `spotless:check`. `ToolApprovalCancellationTest` still has import-order violations that were already in the file at `2c15b7bb6`. The change here is one added line, so the violations are not part of this task, and the plan formats new files only.

### Bookkeeping done during this review

- **`FrameworkToolLoopTest.canceling_a_claimed_resume_during_the_approved_transfer_stores_each_result_once` is flaky, and it is not caused by Task 05.** It failed once in the full service run and once in three reruns. It also failed 4 of 8 runs in a temporary worktree at `2c15b7bb6`, so it predates this task. The assertion at `:518` expects `executedTools` in the order `["lookup", "transfer"]`, but the two approved calls start concurrently and either order is legitimate. Move it to a follow-up for Task 04's test: assert with `containsExactlyInAnyOrder`, as `:445` already does for the neighboring case. It was not fixed here.
- **Test runs:**
  - Focused suites (`StreamingToolLoopTest`, `TokenStreamDeliveryTest`, `AiServiceTokenStreamEarlyFailuresTest`, `AiServiceToolCompensationTest`, `AiServicesRagChatMemoryBehaviorTest`, `AiServiceTokenStreamTest`, `AiServiceStreamingPublisherTest`, `ToolApproval*Test`): passed.
  - Whole `dev.langchain4j.service` package: 4,689 tests, one failure (the flaky test above), 19 skipped.
  - The ten-module run was not repeated.
- **Probes:** temporary tests reproduced findings 54 and 55 on the current tree and showed the old behavior at `2c15b7bb6` in a temporary worktree. All of them and the worktree were removed.
- **`PLAN.md`:** Task 05 is reopened in the task list, with a fifth review note under its outcome.
- **Task file:** "Done when" now requires findings 54–59 to be fixed or decided.

## Fifth review decisions (2026-12-17)

Decisions taken with the user, one finding at a time. Findings without an entry are still open.

- **Finding 54: keep per-start resolution.**
  - Tool providers resolve inside the runner on every `start()` or subscription, on the thread that calls it, for ordinary calls as well as resumes. They no longer resolve once when the AI Service method is called.
  - Why: it matches "each `start()` is a separate invocation" in the guides and the runner's resolver contract, and it avoids bringing the prepared-tools bridge back for ordinary calls. A restarted stream sees current tools.
  - Rejected: resolving once per method call and handing the result to the adapter (deprecated bridge, stale tools on restart).
  - **Work:**
    - PR note in `PLAN.md`: a provider can run once per `start()` or subscription, on that caller's thread. It must tolerate repeated calls and must not rely on the thread that called the AI Service method.
    - State it in `TokenStream.start()` and in `tools.md` (the sentence at `:1333` says "each time the AI service is invoked").
    - Test, parameterized over `TokenStream` and the publisher: provider count after two starts or subscriptions, the thread it runs on, and a provider failure reaching `onError` (and, for `TokenStream`, `ignoreErrors()`). Probe the publisher and `ignoreErrors()` outcomes first, since the review probed only `TokenStream` with `onError`. **`ignoreErrors()` outcome (resolved 2026-12-17 after the implementer's probe):** for an ordinary call, a provider failure is a preparation failure. `start()` throws the original exception unchanged and logs no WARN. This is what `2c15b7bb6` did, because the method call returned a `FailedTokenStream` whose `start()` rethrows with `ignoreErrors()`, and it is the existing rule in `AiServiceTokenStream.reportFailure` (a failure before the first model call, outside a resume, is kept for `start()`). A resume stays as decided: the failure is logged at WARN and `start()` returns normally. **Stop condition (publisher only):** if the publisher's subscriber `onError` receives a different exception type or wrapping than `TokenStream`'s `onError` (the review saw the original `IllegalStateException` for `TokenStream` in both trees), do not change production code or pick a behavior. Record the difference here and ask the user.
- **Finding 55: keep the escape.**
  - A `VirtualMachineError` thrown by an application callback such as `onCompleteResponse` is rethrown on the thread that delivered the response. It does not reach `onError`, no error listener event fires, and `start()` is unaffected. The run has already ended when the callback runs.
  - Why: it matches the plan's rule that a `VirtualMachineError` is rethrown directly, and the existing paths for the error handler and the response processor (findings 23 and 39). Rerouting it would reopen the terminal-claim rules from findings 16 and 34, and running more application code after a fatal error is unreliable.
  - Rejected: catching it in `finishRun` and passing it to `onError`.
  - **Consequences to state, not to fix:** the run has already ended when the callback runs, so no error event fires and nothing is rolled back (a completed run has nothing to roll back). The invocation ends with its completed event only. The same holds for the other accepted fatal paths. If an implementer finds a case where the fatal error leaves a tool call without a result in chat memory, stop and ask the user.
  - **Work:**
    - PR note in `PLAN.md`: a fatal error from a terminal callback no longer reaches `onError`. At `2c15b7bb6` it did. Only an application that relied on `onError` for a `VirtualMachineError` thrown by its own callback can notice.
    - One sentence in the `TokenStream.onCompleteResponse` Javadoc.
    - Test with a hand-driven model that delivers on its own thread: the error reaches that thread, `onError` is not called, and the run ends once (one completed event).
- **Finding 56: named options, a builder, and the Javadoc and message fixes.**
  - **a. Named options for the two remaining reads.** Replace the two `request.streamingOptions().isPresent()` checks in `DefaultToolLoopRunner` (`finishRun`, `buildCompletedResult`) with named `StreamingOptions` fields that both adapters set. Names are settled during the fix, for example `cancelableAfterCompletion` (keep watching for a cancellation after the result completes, because the adapter may still be validating) and `recordsRepromptSource` (record the reprompt source for a decorator that rebuilds the result). Each field gets a one-line Javadoc naming the behavior it keeps. After this change the runner reads no option by its presence alone. Rejected: a single `isStreaming()` accessor, because the shared runner would still treat "streaming" as a mode.
  - **b. A fluent `@Internal` builder for `withStreamingOptions`.** It replaces the argument list of booleans, so a new option no longer widens a signature or relies on `/* name= */` comments. The builder sets the optional response executor, the `afterRegistration` executor and each named flag, with the TokenStream and publisher values at the two call sites in `StreamingToolLoopAdapter.prepareRequest`. Rejected: passing the `StreamingOptions` record directly, and leaving the booleans.
  - **c. Javadoc.** Complete the `@param` list of the builder entry point and document all components of `StreamingOptions`.
  - **d. Error message.** In `ToolLoopRequest.Builder.build()`, reword "carries its tools and requires firstResponse or resume" so it also covers a request with streaming options, which may carry `firstRequest`.
  - **Tests:** a refactor, so existing tests must pass unchanged. Add a runner test for each new option that the existing suites do not already pin (late cancellation after a completed result; reprompt source kept when a decorator rebuilds the result), if none exists.
- **Finding 57: two factory methods, `Preparation` as the adapter's state, simpler reprompt condition.**
  - **a. Two factories.** Replace `prepare(.., Delivery, @Nullable TokenStreamDelivery)` with one factory for `TokenStream` (taking the `TokenStreamDelivery`) and one for the publisher (taking none), for example `prepareForTokenStream` and `prepareForPublisher`. A `PUBLISHER` with a delivery object and a `TOKEN_STREAM` with `null` are no longer representable, so the `Objects.requireNonNull` goes away. Each factory sets what differs once: the execution profile, the streaming option values and how a reprompt is wrapped. The three `switch`es on `Delivery` (`prepareRequest`, `buildRepromptExecutor`, `buildRepromptRequest`) go away, and so does the `Delivery` enum if nothing else reads it. Both factories keep the documented rule that they can throw and must be called inside the caller's error boundary. Rejected: a sealed delivery type, because the three switches would remain as pattern matches.
  - **b. `Preparation` is the adapter's state.** The adapter holds one `Preparation` instead of copying seven of its fields in the constructor. `prepareRequest` stays on it.
  - **c. Reprompt condition.** `buildRepromptRequest` tests only `hasResponseProcessor && config.toolExecutor().isPresent()`. The TokenStream factory computes `hasResponseProcessor`, and the publisher factory sets it to `false`. A comment says why a synchronous reprompt runs its tools one after another on the processor.
  - **Tests:** a refactor, so existing tests for both adapters must pass unchanged, including the reprompt cases in `TokenStreamDeliveryTest` and `StreamingToolLoopTest`.
- **Finding 58: `volatile` with a comment.**
  - Mark `DeliverySubscriber.registrar` and `DeliverySubscriber.subscription` `volatile`. Both are written on the subscribing thread and read from model, tool and guardrail threads.
  - Comment on the fallback in `fail(..)`: it applies only when resolving the configuration failed, so `registrar` was never set. `onNext` runs only after resolution succeeded, so it needs no fallback.
  - Rejected: a final holder, because the registrar comes from the configuration resolved inside the subscription error boundary from finding 30, so it cannot be known before the subscriber is created.
  - **Tests:** none. A visibility fix cannot be observed deterministically. Existing publisher tests must pass unchanged.
- **Finding 59: no further choice.** The tests and documentation follow the decisions for findings 54 and 55, and the [handoff](#handoff-for-findings-5459) lists them as instructions. The publisher outcome is unverified: the handoff's probe-first rule and stop condition for finding 54 apply to the test written for this finding.

### Handoff for findings 54–59

The implementer is not the reviewer. Everything needed is recorded here and in the decisions above.

#### Rules

- **Base.** Work on the current uncommitted tree on top of `2c15b7bb6`. It holds all earlier Task 05 work (findings 1–53), so do not reset, stash, checkout or rebase it. Compare with the old behavior only in a temporary `git worktree` of `2c15b7bb6`, and remove the worktree and any probe test afterwards. Line numbers in the review refer to this tree and move as you edit.
- Leave all work uncommitted. Raise any conflict with a recorded decision instead of changing it.
- Follow the [Spotless rule](PLAN.md#spotless-on-new-files-only): format only files this task adds. Keep the public constructor of `AiServiceTokenStream` unchanged. Use US spelling in new text.
- Findings 56–58 are refactors. The existing tests for both adapters must pass unchanged. Add a test only where a decision below says so.
- Do not reformat modified files that already fail `spotless:check` at `2c15b7bb6`, for example `ToolApprovalCancellationTest` (import order). Only files this task adds are formatted.
- Do not touch the flaky `FrameworkToolLoopTest` case (see [Bookkeeping](#bookkeeping-done-during-this-review)). Leave it for a Task 04 follow-up.

#### Stop and ask the user

Do not decide these alone. Record what you found in this file and ask:

- **Publisher provider failure differs.** The publisher's subscriber receives a different exception type or wrapping than `TokenStream`'s `onError` when a provider throws (finding 54). The review verified only `TokenStream` with `onError`, which gave the original `IllegalStateException` at `2c15b7bb6` and now.
- **Publisher provider thread or timing differs.** The publisher resolves a provider at the method call (count above 0 before the first subscription), or on a thread other than the one calling `subscribe()` (finding 54). Only `TokenStream` was probed.
- **`ignoreErrors()` provider failure differs from the resolved rule.** For an ordinary call, `start()` must throw the original provider exception with no WARN. For a resume, `start()` must return normally and log one WARN. Stop if either does not hold (finding 54).
- **A fatal callback error leaves state behind.** A `VirtualMachineError` from `onCompleteResponse` leaves a tool call without a result in chat memory or fires an error event (finding 55). The decision expects neither.
- **A fix would land differently from a decision.** This includes a different option set, factory shape or builder than recorded for 56 and 57, and any change to the PR notes' wording.
- **A refactor test must change.** An existing test for findings 56–58 needs editing to pass. The refactors must keep the existing tests unchanged.
- **A new runner option cannot be tested.** No deterministic test exists for the late-cancellation or reprompt-source option (finding 56).

#### Fix and test

- **54, keep per-start resolution (no production change).**
  - **Probe first.** Before writing the test, check what the publisher does when a provider throws, when it is first called and on which thread, and what `TokenStream` does with `ignoreErrors()`. Use a temporary test, run it on the current tree, and delete it. It is enough to print the counts, threads and outcomes. The review probed only `TokenStream` with `onError`, where both trees delivered the same `IllegalStateException`. If the publisher's subscriber receives a different exception type or wrapping than `TokenStream`'s `onError`, stop and bring it to the user before changing anything.
  - **Test**, parameterized over `TokenStream` and the publisher, in `StreamingToolLoopTest` (it already has the `Mode` enum for both adapters):
    - A counting provider is called 0 times after the method call, once after the first start or subscription and twice after the second.
    - The provider runs on the thread that calls `start()` or `subscribe()`. Record `Thread.currentThread()` in the provider.
    - A throwing provider reaches `onError` (publisher: the subscriber's `onError`) with the original exception.
    - `TokenStream` with `ignoreErrors()`, ordinary call: `start()` throws the original provider exception, and nothing is logged at WARN. Use the existing isolated log capture pattern to assert the absence.
    - `TokenStream` with `ignoreErrors()`, resume: `start()` returns normally and the failure is logged once at WARN. `ToolApprovalTokenStreamTest.resume_resolves_providers_only_at_start_and_reports_the_original_failure` may already cover this. Reuse it instead of adding a second test.
  - **Javadoc.** Add one sentence to `TokenStream.start()`: tool providers are asked again on each call, on the calling thread. Also name the provider failure in the preparation-failure list of `start()` and of `ignoreErrors()`: with `ignoreErrors()`, `start()` throws a failure of a tool provider on an ordinary call, and logs it at WARN on a resume. The `ignoreErrors()` Javadoc currently names only the resume case, and `ai-services.md` (around `:723`) says the same. Update both so an ordinary call is not left unstated.
  - **Guide.** In `tools.md` (`Specifying Tools Dynamically`, around `:1333`), change "each time the AI service is invoked" so it says that for a `TokenStream` or `Flow.Publisher`, this means each `start()` or subscription.
- **55, keep the escape (no production change).**
  - **Test** in `TokenStreamDeliveryTest`, with its hand-driven model delivering on its own thread: an `onCompleteResponse` that throws `StackOverflowError` reaches the delivering thread, `onError` is not called, one `AiServiceCompletedEvent` fires and no `AiServiceErrorEvent`. The delivering thread (the model's thread in the test) must catch the simulated error and hand it to the test thread, so the test itself neither dies nor leaks the error into the JUnit worker.
  - **Javadoc.** Add one sentence to `TokenStream.onCompleteResponse`: a `VirtualMachineError` thrown by this callback is rethrown on the thread that delivered the response and is not passed to `onError`.
- **56, runner and API.**
  - Replace the two `streamingOptions().isPresent()` reads in `DefaultToolLoopRunner` (`finishRun`, `buildCompletedResult`) with named `StreamingOptions` fields, each with a one-line Javadoc.
  - Replace the `ToolLoopContexts.withStreamingOptions(..)` argument list with a fluent `@Internal` builder. Update both call sites in `StreamingToolLoopAdapter`.
  - Complete the `@param` list and the `StreamingOptions` component docs. Reword the bridge message in `ToolLoopRequest.Builder.build()`.
  - Add a runner test for each new option that no existing test pins: a late cancellation after a completed result, and the reprompt source kept when a decorator rebuilds the result.
- **57, adapter.**
  - Two factories, `Preparation` as the adapter's state, simplified reprompt condition with a comment, and no `Delivery` enum if nothing else reads it. Keep the "can throw, call inside the error boundary" Javadoc on both factories.
  - Do 56 and 57 together, because both change the `StreamingOptions` call sites in `prepareRequest`.
- **58, publisher.** `volatile` on `registrar` and `subscription`, with the comment on the `fail(..)` fallback. No test.

#### Documentation and bookkeeping

- The PR notes for 54 and 55 are already in [PLAN.md](PLAN.md#pr-notes-for-reviewers). If a fix lands differently from the decisions above, update them to match.
- Update the "Internal API inventory" paragraph in the `PLAN.md` Task 05 outcome if the factory names or the `StreamingOptions` builder differ from what it lists.

#### Verification and closing

- Run the focused suites: `StreamingToolLoopTest`, `TokenStreamDeliveryTest`, `AiServiceTokenStreamEarlyFailuresTest`, `AiServiceToolCompensationTest`, `AiServicesRagChatMemoryBehaviorTest`, `AiServiceTokenStreamTest`, `AiServiceStreamingPublisherTest`, `ToolApproval*Test`, the runner suites in `service.tool.loop` and the publisher compatibility suites. Then run the ten-module run with `./mvnw -B -ntp -o -pl langchain4j -am -Dspotless.skip=true -Dsurefire.failIfNoSpecifiedTests=false test`.
- Expect `FrameworkToolLoopTest.canceling_a_claimed_resume_during_the_approved_transfer_stores_each_result_once` to fail at random. A failure there is not a Task 05 regression. Rerun it to confirm, and record that in the results.
- If the ten-module run fails in `UtilsTest.read_bytes` because the sandbox blocks a local HTTP server, rerun with host permissions. The fourth follow-up saw the same failure.
- Run strict Javadoc on the changed production sources, as in earlier follow-ups: `--release 17 -Xdoclint:all,-missing -Werror`. Run `git diff --check`.
- Record the results in a "Fifth review follow-up" section here. Tick the findings 54–59 item in the task file's "Done when", and close Task 05 in `PLAN.md` only when 54–59 are resolved.

## Fifth review follow-up (2026-12-17)

**Finding 54 probe.** The publisher called the provider zero times at method return and once per subscription on the subscribing thread. Both subscriptions and the TokenStream error handler received the original `IllegalStateException`. On an ordinary TokenStream with `ignoreErrors()`, `start()` threw that same exception without a WARN log. The temporary test confirmed both exception identity and the absence of a warning, then was removed. The updated decision preserves this behavior. `TokenStreamRun.reportFailure` treats an ordinary failure before the first model call as a preparation failure. Resumes have a separate logging path.

- **54 and 59.** Both adapters now have tests for provider calls at creation, first start and second start, including a different calling thread on the second run. The publisher test uses a service without chat memory because a memory-backed publisher rejects a second subscription before tool resolution. Both error handlers receive the original exception. Isolated log capture verifies that an ordinary call throws without a warning under `ignoreErrors()` and a resume returns normally with one warning. The provider and TokenStream Javadoc and the tools and AI Services guides explain the timing and error rules.
- **55 and 59.** The hand-driven model completes a credit and then delivers the answer on its own worker. That worker catches the simulated `StackOverflowError` thrown by `onCompleteResponse`. The invocation fires one completed event, no error event and no `onError` callback. The stored credit stays intact and no rollback runs. The existing PR notes for 54 and 55 stand.
- **56.** The internal streaming options builder names both executors and all five choices. The runner checks `cancelableAfterCompletion` and `recordsRepromptSource` independently. The existing `cancellation_only_wins_before_the_terminal_event_reaches_the_subscriber` case covers cancellation after the runner completes with a buffered answer. The delegated case in `a_decorator_building_a_new_result_still_offers_and_executes_initial_tools_on_reprompt` checks both adapters and would resolve tools twice if the source were lost. I ran each test against a temporary build with the corresponding option disabled. The first left the credit marked successful and the second resolved the provider twice. Both passed with the options enabled, so no additional runner tests were needed. The bridge error now explains when prepared tools can accompany `firstRequest`.
- **57 and 58.** Separate factories configure the execution profile, delivery options and reprompt wrapper. The adapter retains one `Preparation`. Only a synchronous reprompt on a response processor needs sequential tools when the tool executor might use the same worker. The subscriber publishes the registrar and subscription through volatile fields. Only configuration failure requires the fallback registrar.

**Verification.** Findings 54–59 are addressed. On JDK 21 targeting Java 17, the focused suites passed 1,850 tests with 19 skipped, including all 15 runner suites and both AI Service publisher compatibility suites. The sandbox blocked the local HTTP server in `UtilsTest.read_bytes`. With host permissions, the offline ten-module run passed 8,054 of 8,122 tests with 68 skipped, zero failures and zero errors. All 48 `FrameworkToolLoopTest` cases passed, including the previously flaky claimed-resume case. Its ordering assertion remains a Task 04 follow-up. A separate run through `langchain4j-agentic` passed all 60 streaming loop, 27 delivery and 29 cross-agent compensation cases. Spotless applied and checked only the 51 new Java files. Strict Javadoc passed on 24 changed production sources with `--release 17 -Xdoclint:all,-missing -Werror` and the project's `implSpec` tag. `git diff --check` passed.

## Sixth review (2026-12-17)

**Reopened Task 05.** Reviewed only the uncommitted Task 05 changes against `2c15b7bb6`: the two new production sources and the new tests, the changed production files, the guides and Javadoc, and the plan files. Findings 1–59 were spot-checked and none had regressed. Findings 60–64 are open at this checkpoint. They are low priority: no production behavior regression was found against `2c15b7bb6`. No production or test sources were changed. Line numbers refer to the current tree.

### Low priority

60. **One added line exceeds 120 characters.** `ToolLoopRequest.java:559`. The reworded bridge message (finding 56d) is 133 characters. Task 06 requires no line added by #7218 under `langchain4j/src/main` to be longer than 120. Wrap the string literal. `ToolLoopRequestTest:95` matches only the fragments `deprecated ToolService bridge` and `requires firstResponse or resume`, so wrapping keeps it passing.

61. **Two `ToolService` members have no caller left and are not on Task 06's removal list.** `ToolService.persistToolResultsAndResolveMessagesSync` (`:2263`, `@since 1.20.0`, public, not `@Internal`) and `ToolService.processToolResultsOfFailedRound` (`:1986`, `@Internal`, `@since 1.25.0`). At `2c15b7bb6` the first was called only by the deleted `AiServiceStreamingResponseHandler` loop and the second only by the deleted publisher loop. No main or test source references either now. Task 06 names only the five-argument `persistToolResultsAndResolveMessages` overload. The Javadoc at `:3124` still links `processToolResultsOfFailedRound`. Add both to the Task 06 removal bullet (done as bookkeeping) and let Revapi decide whether the public one needs a justification. Do not delete them in Task 05.

62. **Regression tests do not pin every runner option.** I flipped each `StreamingOptions` value in `prepareForTokenStream` and `prepareForPublisher` in turn, one at a time, and ran 1,887 focused tests (`StreamingToolLoopTest`, `TokenStreamDeliveryTest`, the early-failure, compensation, token stream, publisher, invocation-event, approval and `ToolLoop*` suites). The unmodified tree passed all 1,887. Results:

    | Adapter | Option, flipped | Outcome |
    |---|---|---|
    | TokenStream | `dispatchWithoutJoining` true to false | caught: the run hung in `TokenStreamDeliveryTest` until the 240 s surefire timeout |
    | TokenStream | `preserveExceptionIdentity` true to false | caught: `a_model_completion_exception_reaches_the_listener_and_callback_unchanged` |
    | TokenStream | `recordEagerResults` true to false | caught: `token_stream_should_not_start_a_queued_tool_call_of_a_response_that_is_being_processed_when_cancelled` |
    | TokenStream | `recordsRepromptSource` true to false | caught: `a_decorator_building_a_new_result_still_offers_and_executes_initial_tools_on_reprompt` |
    | Publisher | `recordsRepromptSource` true to false | caught: the same decorator test |
    | Publisher | `cancelableAfterCompletion` true to false | caught: `cancellation_only_wins_before_the_terminal_event_reaches_the_subscriber` |
    | TokenStream | `cancelableAfterCompletion` true to false | **survived**: all 1,887 passed |
    | Publisher | `dispatchWithoutJoining` false to true | **survived** |
    | Publisher | `preserveExceptionIdentity` false to true | **survived** |
    | Publisher | `recordEagerResults` false to true | **survived** |

    - **Publisher values.** Finding 47 records that the publisher deliberately unwraps `CompletionException` and does not record eager results after cancellation, as the legacy publisher did. No test fails if it adopts the TokenStream values. Add a publisher case for each: an explicit `CompletionException` from the model reaches the listener and the subscriber unwrapped; and a shared single-worker case or a documented reason why `dispatchWithoutJoining` cannot matter for `async()`.
    - **TokenStream `cancelableAfterCompletion`.** No test cancels a TokenStream during synchronous output validation after the runner completed. Either add that case (the task file requires that synchronous validation can finish and report its guarded result) or set the option to `false` for TokenStream if it has no effect there, and say so in a comment.
    - **Reading the table.** The fifth follow-up claimed both new options were checked against a temporary build with the option disabled. That holds for `recordsRepromptSource` and for the publisher's `cancelableAfterCompletion`. It does not hold for the TokenStream value of `cancelableAfterCompletion`.

63. **A broken `dispatchWithoutJoining` hangs the suite instead of failing a test.** In the first mutant above the run stopped producing output and only ended at the 240 s surefire timeout, with `TokenStreamDeliveryTest` as the last class started. The reprompt test `reprompt_tools_can_share_the_only_processing_worker` waits on a bounded future, but a worker blocked in `join` is not released by it. I did not identify the exact blocking test. Add a `@Timeout` to the single-worker tests in `TokenStreamDeliveryTest` so a regression there fails quickly with the test name.

64. **Stale and undefined terms in the publisher class Javadoc.** `AiServiceStreamingEventPublisher.java:62–68`. It still says each tool is executed through `ToolExecutor#executeAsync` as the event is emitted, which the runner now owns. "Policies and gatekeepers can defer execution" uses a term the guides never define. Finding 52 replaced the same sentence in `tools.md` and in the `AiServices` Javadoc with the round-limit wording, but not here. Use the same sentence and link `ToolRoundGatekeeper` for framework readers.

### Checked without new findings

- **Runner and cleanup:** the finding 13, 15, 17, 24, 33, 39, 46 and 48 fixes in `DefaultToolLoopRunner`, `ToolLoopRound` and `CanceledRunCleanup`. Nothing contradicts them.
- **Adapters:** `StreamingToolLoopAdapter`, `TokenStreamDelivery`, `TokenStreamCancellation`, `AiServiceStreamingResponseHandler`, `AiServiceTokenStream` and `AiServiceStreamingEventPublisher`. No new correctness defect found.
- **Legacy parity:** the publisher's terminal completed event now fires when the subscriber receives the terminal event, not before `tube.send`. That is the recorded finding 16 and 40 behavior and is covered by `a_throwing_completion_listener_fails_delivery_without_rollback` and `cancellation_only_wins_before_the_terminal_event_reaches_the_subscriber`.
- **Standards:** no unused imports in any changed Java file, no `System.out`, `printStackTrace`, `Thread.sleep` or TODOs in added code, and no JUnit or Hamcrest assertions in the new tests. The only added line over 120 columns is finding 60. `git diff --check` passed. Spotless check passed on the 51 new files.
- **Documentation:** the guide and Javadoc statements on provider timing, `ignoreErrors()`, buffered cancellation, cleanup executors and reprompt tools match the code. The `TokenStream.onCompleteResponse` fatal-error sentence is present.
- **Known flake, not Task 05:** `FrameworkToolLoopTest.canceling_a_claimed_resume_during_the_approved_transfer_stores_each_result_once:518` failed once in the 4,696-test service run and passed 3 of 3 isolated reruns. It also fails at `2c15b7bb6` (fifth review).

### Verification

- Focused streaming and approval suites: 1,374 tests, 0 failures. Mutation baseline selection: 1,887 tests, 0 failures.
- Whole `dev.langchain4j.service` package: 4,696 tests, 1 failure (the known flake above), 19 skipped.
- The ten-module run was not repeated, because no source changed.
- Revapi could not run offline (`No plugin found for prefix 'revapi'`), so API compatibility is still unchecked here. Task 06 owns it.

### Bookkeeping done during this review

- `StreamingToolLoopAdapter.java` was mutated temporarily for the check above and restored byte for byte from a backup taken before the first mutation. The first attempt was interrupted by a tool timeout, and I confirmed and repaired the file before continuing. No other source file was touched.
- `PLAN.md`: reopened Task 05 in the task list and added a sixth review note under the Task 05 outcome.
- Task 05 file: "Done when" now requires findings 60–64 to be fixed or decided.
- Task 06 file: the removal bullet now lists `persistToolResultsAndResolveMessagesSync` and `processToolResultsOfFailedRound`.

## Sixth review decisions (2026-12-17)

Decisions taken with the user. Findings 61, 63 and 64 are recorded as written above; the user gave no decision for them, so they keep the fix stated in the finding and are still open.

- **Finding 60: leave alone.** The 133-character line in `ToolLoopRequest.java:559` stays as it is. Task 06's line-length check must not report it again for this line.
- **Finding 62: agreed with the recommendation.**
  - **Publisher options:** add a test for each unpinned publisher value: `dispatchWithoutJoining` (false), `preserveExceptionIdentity` (false) and `recordEagerResults` (false). Per finding 47, the publisher unwraps an explicit `CompletionException` from the model and does not record eager results after cancellation, as the legacy publisher did. If a deterministic test cannot be written for an option, bring that to the user instead of removing the option or changing its value.
  - **TokenStream `cancelableAfterCompletion`:** first check whether the option has any effect on TokenStream. If it has, add a test that cancels during synchronous output validation after the runner completed (the task file requires that this validation can finish and report its guarded result). If it has none, bring the result to the user before changing the option's value.
  - **Method:** repeat the flip check from the review after each test is added. The new test must fail with the option flipped and pass without. Record the results in a sixth review follow-up.

## Sixth review follow-up (2026-12-17)

**60 and 61.** The prepared-tools validation message in `ToolLoopRequest.Builder.build()` is unchanged. Task 06 excludes that specific line from its length check. A repository search found only the declarations of `persistToolResultsAndResolveMessagesSync` and `processToolResultsOfFailedRound` and a Javadoc link to the latter. Both methods remain in place for Task 06, which includes the link update and the Revapi check for the public method.

**62.** Each new `StreamingToolLoopTest` case passed with the current adapter. For each check, I compiled a temporary copy of the adapter with just the corresponding setting flipped and ran the same case through the JUnit Platform launcher. All four failed as expected. The original settings are unchanged. The four cases also passed 50 consecutive runs together.

| Adapter and option | What the test observes | Failure with the option flipped |
|---|---|---|
| TokenStream `cancelableAfterCompletion` | The final output guardrail cancels the stream and returns a rewritten answer. The guardrail listener sees that result. Only cancellation reaches the terminal listeners, the application gets no answer and the credit is rolled back. | With `false`, the compensation event never arrived. |
| Publisher `preserveExceptionIdentity` | A model reports an explicit `CompletionException`. A runner decorator, the error listener and the subscriber all see the original cause. | With `true`, the decorator received the wrapper. The publisher unwraps again at delivery, so checking the subscriber alone would miss the change. |
| Publisher `recordEagerResults` | The subscriber cancels on `AfterToolExecutionEvent` after the model's call is stored. The credit is rolled back in memory without publishing a `ToolExecutedEvent` to listeners. | With `true`, the listener received the credit result. |
| Publisher `dispatchWithoutJoining` | The model returns two unannounced calls. The first succeeds and the callback before the second throws a simulated `StackOverflowError`. The async profile settles both calls, rolls back the credit and stores both results before reporting the error. | With `true`, the eager path propagated the fatal error without rolling back the credit. |

**63.** A separate-thread JUnit timeout bounds each `TokenStreamDeliveryTest` invocation. A same-thread interrupt cannot release a thread blocked in `CompletableFuture.join()`. With only TokenStream `dispatchWithoutJoining` disabled, JUnit reported `a_rejected_continuation_keeps_the_tool_failure_primary_and_rolls_back_its_sibling` by name after 15 seconds. The same case passed with the original setting.

I repeated the other five checks from the review. Disabling `recordsRepromptSource` caused two provider resolutions on each adapter. Disabling publisher `cancelableAfterCompletion` left the credit in place for both buffered terminal events. The existing TokenStream exception identity and queued-call cancellation tests caught the other two changes. Each selected case passed with the original setting. Together with the four new tests and the timeout, the tests detected all ten single-option changes.

**64.** The publisher Javadoc describes when the runner can start a call and when policy, the round limit or a custom `ToolRoundGatekeeper` defers it. I verified the generated link. Checking private Javadoc also exposed a stale signature in the link from `ToolService.internalExecuteToolAsync` to `internalExecuteTool`. That link now uses the method name.

**Verification.** Findings 60–64 are addressed as decided. On JDK 21 targeting Java 17, the focused run passed 1,993 tests with 19 skipped. It included the 15 runner suites and both AI Service publisher compatibility suites. The offline ten-module Maven run with host permissions passed 8,058 of 8,126 tests with 68 skipped, zero failures and zero errors. All 48 `FrameworkToolLoopTest` cases passed, including the previously flaky claimed-resume case. All 29 `CrossAgentCompensationTest` cases passed separately through the JUnit Platform launcher. Spotless applied and checked only the 51 new Java files. Strict Javadoc passed on the 24 changed production sources with `--release 17 -private -Xdoclint:all,-missing -Werror` and the project's `implSpec` tag. `git diff --check` passed.

## Seventh review (2026-12-17)

**Task 05 reopened.** Findings 65–74 are open. This review covers only the uncommitted streaming migration against `2c15b7bb6`, including the untracked files, related changes in the shared runner, tests and documentation. Line numbers refer to the reviewed tree. I used temporary Java probes outside the checkout. No production or test source changed.

### High priority

65. **TokenStream can deadlock on a guardrail reprompt even without a response processor.** `StreamingToolLoopAdapter.java:389–407`, `ToolLoopRound.java:180–187`, `ToolService.java:3732–3742`. This is a regression through the public `AiServices` builder. Finding 12 covered a configured processor. The assumption in the follow-ups to 12 and 57 that only a processor can occupy the worker is false.

    - Configure `executeToolsConcurrently` with one worker. Hold its first task until the model has returned one unannounced credit and the runner is waiting. Release the worker. On that worker the next model call answers inline with a draft. Reject the draft and have the reprompt request two credits. The synchronous reprompt retains the executor because `hasResponseProcessor` is false.
    - At the baseline the model was called four times, all three credits ran and the answer arrived. Now the only worker waits in `executeToolsAndCollectOutcome` at `CompletableFuture.join()` with two tasks in its own queue. The model stopped at three calls, one credit ran and neither terminal callback fired. Both the public builder and framework parameters reproduced it.
    - Ensure synchronous validation cannot wait on the worker it occupies, including when a tool completion starts the next inline model call. Keep the publisher asynchronous. Add this case alongside `reprompt_tools_can_share_the_only_processing_worker`. Use a controlled queue that the test can drain on failure so a blocked join cannot strand a worker. Running every synchronous reprompt sequentially would broaden the recorded executor decision and needs explicit agreement.

66. **A throwing response processor can leave a credit in place after cancellation.** `TokenStreamDelivery.java:34–43`, `CanceledRunCleanup.java:94–124`. Announce a compensable credit, finish it, withhold the full response and cancel. A processor that throws `IllegalStateException` before accepting the cleanup task caused one warning and zero undos. The baseline ran one undo. A control using `RejectedExecutionException` ran one undo on both trees.

    Finding 39 handles both exceptions during response delivery. The cleanup handoff catches only `RejectedExecutionException`, although the old TokenStream cancellation path caught `RuntimeException`. Handle a failed submission consistently, retaining the approved default-executor fallback. Track whether the task already began so an executor that runs it and then throws cannot trigger a second undo. Test both exception types, one compensation event and zero follow-up model calls. This is distinct from the accepted limitation for silently discarded work.

67. **Delayed cleanup can rewrite another turn and leave the canceled turn unanswered.** `CanceledRunCleanup.java:155–219`, `ToolService.java:3412–3487`. The two searches for the canceled turn use separate heuristics. Both can select the newest equal turn when a store returns copies, and `endOfCanceledTurn` falls back to the newest turn even when its user message differs.

    - Repeat `delayed_cleanup_rewrites_only_the_canceled_turn` using a memory that returns fresh, equal copies of each message. Append a second “Credit” turn with the same call ID, name, arguments and result before draining cleanup. After one undo the two results were `[credited, rolled back]`. The expected order is `[rolled back, credited]`. A distinct second prompt with both turns retained worked. The wrong-turn rewrite also occurs at the baseline.
    - Cancel as the first result write fails before persistence, then append the identical successful turn and drain cleanup. The new repair path counts the later result as already saved. The original AI call remains unanswered and only the later success becomes a rollback. In a separate probe, removing the old turn entirely and adding a different prompt with the same tool result also rewrote that new result. All writes were sequential.
    - Use one way to identify the stored turn for both insertion and rewriting. Carry enough information from the original write or history to distinguish occurrences when object identity is lost. When the old turn was evicted or cannot be identified safely, leave unrelated turns alone and report the ambiguity. Extend both delayed-cleanup tests with copied messages, repeated prompts, repeated or absent IDs and eviction.

68. **A stored AI message can escape cancellation repair if its write reports failure.** `DefaultToolLoopRunner.java:597–609,785–793`, `CanceledRunCleanup.java:72–83,128–151`. In a synchronous memory, persist the AI tool-call message, cancel the stream inside that write and throw once to simulate a lost acknowledgment. Allow later reads and writes. After draining the processor, memory contained only the user and the unanswered AI call. With an eager credit, the undo ran once but the result was still missing. Without an eager start, no repair was even scheduled. The baseline also left the call unanswered.

    Finding 15 reconciles writes of **results**. Here `unanswered` is assigned only after the **AI message** write reports success. Retain the candidate before the write and verify persistence on cancellation before adding anything. Test throws both before and after persistence, including the equivalent failed publisher write future. A write that never committed must not create orphan results or change an earlier matching turn.

69. **Rejecting the first response task lets a queued tool run after the application receives the terminal error.** `DefaultToolLoopRunner.java:493–509,523–532,651–670`, `AiServiceTokenStream.java:494–516`. Queue an announced credit without running it, deliver the complete response, and have the response processor reject its first submission. `onError` received the rejection with the tool still queued. Draining the queue then executed the credit once with zero `ToolExecutedEvent`s. The same ordering occurs at the baseline. As a control, reporting a model error instead now waits for the credit and reports its execution before the failure.

    The initial scheduling path uses `failedFuture` directly. The settlement path for a rejected continuation in finding 14 starts later. Apply the eager-start settlement rule to a refused initial submission, preserving the original failure and accounting for compensable calls before terminating. Test both queued and already completed calls, observer and error order, and cancellation while waiting. Do not store results for an AI message that was never saved.

### Medium priority

70. **A fatal processor error on the tool continuation bypasses stored-round settlement.** `DefaultToolLoopRunner.java:518–532,622–633,701–729`, `TokenStreamDeliveryTest.java:509–530`. Accept the first processor task, let an unannounced credit succeed on a held tool worker, then throw a simulated `StackOverflowError` on the next processor submission. The application received that error through `onError`, the worker returned normally, the credit ran once, no execution event fired and the stored call had no result. The baseline probe blocked waiting for the held tool and was stopped, so this is a current-tree finding only.

    `ready.completeExceptionally(fatal)` skips both branches of `ready.thenCompose`. The rethrow occurs inside another future continuation. Finding 48's test covers only the initial submission. This case needs a decision on safe handling of an already executed call when the processor fails fatally. Preserve the distinction between a fatal error and an ordinary rejection. Add a second-submission test checking the escaping error, application notification, stored result and execution event.

71. **Fatal application callback errors can still disappear outside a delivery scope.** `AiServiceTokenStream.java:378–410`, `TokenStreamDelivery.java:100–120`, `TokenStream.java:222–225`. Two probes exercised the guarantees in findings 23 and 55.

    - With no processor, let a runner decorator delay its completed result using a separately controlled future. Return from the model callback, then release the future. An `onCompleteResponse` throwing a simulated `StackOverflowError` ran, but nothing escaped the releasing thread and `onError` received nothing. The baseline sent the error to `onError`.
    - Report a model error while an eager credit is queued. Once the tool settles, let the application's `onError` throw the same kind of fatal error. It disappeared too. With the model's default handler guard bypassed, the baseline propagated the fatal handler error.
    - When there is no active scope, `afterRegistration` runs the callback inside `whenComplete`. Its rethrow only fails a discarded dependent future. Provide an observable fatal-error path at this boundary and pin both delayed cases. Retain the single terminal event and the decision against redirecting a fatal completion callback to `onError`. If direct propagation to a third-party future's completing thread is infeasible, agree on the fallback and qualify the Javadoc and PR note.

72. **Checked exceptions from JVM callbacks bypass two streaming failure paths.** `StreamingToolLoopAdapter.java:247–263`, `DefaultToolLoopRunner.java:611–618`, `TokenStream.java:155–166,341–348`. Use the existing `AiServiceTokenStreamEarlyFailuresTest.sneakyThrow` technique, which models a Kotlin implementation.

    - Throw an `IOException` directly from the second `chat()` after a successful credit. It escaped the first response's delivery method. Neither the error listener nor the application's `onError` ran. The baseline also missed this failure.
    - Throw an `IOException` from the second intermediate callback after a compensable first round. The application received the exception, but the second stored call had no result and the first credit had zero undos. The baseline let the exception escape. The new observer-failure guarantee requires settlement.
    - Both boundaries catch `RuntimeException | Error` after treating fatal errors separately. Handle the remaining throwables consistently with the project's `failOnThrow` and interruption rules. Verify original exception identity, one error notification, completed memory and rollback, including suspension.

73. **The publisher's documented provider thread and earlier compatibility notes overstate what was verified.** `ToolProvider.java:13–16`, `tools.md:1333–1335`, `DefaultAiServices.java:630–735,1819–1849`, `StreamingToolLoopTest.java:253–283`, `PLAN.md` PR note for finding 54.

    - Subscribe on the main thread with a pending `ContentRetriever.retrieveAsync` future. Complete retrieval on a named worker. Both trees invoked the static provider once on that worker. The existing test has entirely inline preparation. Asynchronous input validation and memory reads can likewise move the call. The reliable boundary is the thread entering the runner after preparation, which can differ from the subscriber's thread. The baseline publisher already resolved on subscription in this example.
    - A provider throwing an explicit `CompletionException` around an `IllegalStateException` reached TokenStream as the wrapper and the publisher as the cause on both trees. The ordinary exception used in finding 54 does not expose this difference. The publisher unwraps at `AiServiceStreamingEventPublisher.java:261`.
    - Both cases meet the fifth review's decision criteria. Recommend preserving the observed behavior, narrowing the thread and historical timing claims, and testing delayed retrieval and wrapped failures. No provider contract or PR wording was changed in this review.

### Code quality and standards

74. **TokenStream restores captured context twice for one cleanup task.** `TokenStreamDelivery.java:26–43`, `CanceledRunCleanup.java:94–100`. The delivery executor already wraps work with `CapturedContextSupport.restoringIn`. Cleanup wraps that same executor again. With a queued processor and a counting `CapturedContext.wrap`, the undo ran at nesting depth two versus one at the baseline. This adds unnecessary work and requires context providers to support nested restoration of the same capture. Give cleanup the raw processor and restore context once around the actual task, including fallback. Test the depth inside the undo and restoration of the worker's previous context afterward.

The most consequential maintainability issues are the two independent turn searches in 67 and the different failure paths for initial processing, continuation scheduling and terminal delivery in 69–72. The new tests follow the project's JUnit and AssertJ conventions. I found no reason to reopen the approved line-length exception, bridge deprecations or adapter option values. The existing single-option checks do not exercise the combinations above.

### Verification

- JDK 21, offline Maven reactor with the AI Service package selected. **4,700 tests discovered, 4,681 passed, 19 skipped, zero failures or errors.** This includes 64 streaming loop tests, 27 delivery tests, both publisher compatibility suites, the approval and runner suites, and both framework delegation cases. An initial broader publisher filter also selected HTTP-client tests that could not open local sockets in the sandbox. The service run succeeded with host permissions.
- Temporary probes used the service test classpath and a separate compilation of the changed production classes at `2c15b7bb6` with `--release 17`. The probes are separate from the passing test count. The blocked baseline continuation probe was terminated. No checkout sources were swapped or mutated.
- Spotless check passed on the explicit 51-file addition list. `git diff --check` passed. The full unfiltered reactor, cross-agent tests, Javadoc and Revapi were not rerun for this review.

## Seventh review decisions (2026-12-17)

- **65 — Investigate Option C during the fix.** Evaluate asynchronous TokenStream reprompt execution so the thread processing the guardrail never waits for tools queued to that same worker. Check the single-worker reproduction and compatibility with synchronous output guardrails, configured executor use, concurrency, context propagation, callback delivery, cancellation and tool failure handling. If Option C does not work, stop and regroup with the user before choosing another approach. Neither always running reprompt tools sequentially (A) nor detecting tool workers and conditionally switching to sequential execution (B) is an approved fallback. Finding 65 remains open.

- **67 — Use Option A and the ambiguity fallback.** Capture the original turn's position and enough history to distinguish repeated occurrences even when the store returns fresh copies. Use the same matching logic for missing-result insertion and rollback rewriting. If eviction or ambiguity prevents reliable identification, still perform compensation, leave memory untouched and log a warning. Keep the public API and persisted message format unchanged. Cover copied messages, repeated prompts, repeated or absent tool IDs, failed writes and eviction. Implementation and verification remain open.

- **70 — Use Option B for fatal response processor failures.** Preserve the original `VirtualMachineError` and rethrow it directly wherever possible. Stop processing without attempting settlement, compensation, further application callbacks (including `onError`), tool execution or model calls. Document that memory consistency and compensation cannot be guaranteed after a fatal processor failure. Test both the initial submission and the continuation after a successful tool. Verify the original error, absence of further callbacks and work, and the possibility of an unanswered stored call. Ordinary executor rejection still follows the existing settlement rules. Finding 71 covers the fallback when a future captures the rethrow. Implementation and verification remain open.

- **71 — Use Option B for consistency with cancellation cleanup.** Propagate the original `VirtualMachineError` directly wherever possible. When a future would otherwise capture and hide it, log the original error once at ERROR through SLF4J. Apply this fallback to fatal application callback failures and the processor continuation in finding 70. Do not explicitly invoke the thread's uncaught exception handler, call `onError` again or fire another terminal event. Document the fallback and test both delayed callback cases, the processor continuation and direct propagation without duplicate logging. Implementation and verification remain open.

- **73 — Use Option A for both provider threading and exception delivery.** Preserve both adapters' existing behavior. A static provider runs on the thread calling `TokenStream.start()`. For a publisher, it runs after preparation on the thread entering the runner, which can be the subscribing thread or a worker completing asynchronous retrieval, input validation or memory access. If the provider throws a `CompletionException` with a cause, TokenStream delivers the original wrapper and the publisher delivers the underlying cause. Correct the Javadoc, tutorials and finding 54 PR note to distinguish the TokenStream timing change from the publisher's existing subscription behavior. Add regression tests for delayed retrieval and explicitly wrapped provider failures in both adapters where applicable. Documentation and verification remain open.

## Seventh review follow-up (2026-12-17)

Implemented 66–74 first. Then investigated and implemented Option C for 65. The decisions above describe the starting point for this work.

### Cancellation, failed submissions and delivery

- **66 and 74.** Cancellation cleanup now takes the raw response processor and restores the captured context once around the actual task. If submission throws a runtime exception, a single atomic claim decides which submission can run. Tests cover a queued task, both rejection types, a task accepted before the executor throws and a worker that already ran it. The original probe observed one undo at context depth one. The configured processor still takes precedence and inline cleanup still moves to the default executor.
- **67 and 68.** The runner retains the conversation preceding the round and records the candidate AI message before requesting its write. A cleanup-scoped `CanceledTurnMemory` selects the same turn for result insertion and rollback. It uses the retained prefix and position for copied messages, and unique references when a window has shifted. An uncertain match leaves memory alone, logs a warning and still permits rollback. Tests cover a failed acknowledgment before and after persistence in both streaming modes, an earlier identical turn, copied repeated prompts with repeated or absent call IDs, and eviction. The eager probe stored one rolled-back result after a lost acknowledgment. The memory format and public memory API are unchanged. A store that replaces an entire history with a value-identical sequence provides no way to observe that replacement.
- **69.** A refused initial response task now waits for eagerly started calls and reports their executions before delivering the original failure. Tests cover queued and completed calls, listener order, no orphan results, and cancellation during that wait.
- **70 and 71.** A fatal processor failure ends delivery without calling application handlers or attempting settlement. The continuation test deliberately expects the stored call to remain unanswered. Direct delivery still rethrows fatal errors. A future that would hide a fatal processor or callback error now produces one ERROR log. Tests cover both processor submissions, a delayed decorator and a delayed error handler.
- **72 and 73.** Checked model and observer failures use the existing failure paths, including interrupt restoration. Tests verify error identity, suspension cleanup and rollback. Provider tests cover retrieval completed on another worker and an explicit completion wrapper in both modes. Updated the guides, Javadoc and PR notes without changing provider behavior.

### Finding 65 — Option C

The publisher path requires asynchronous guardrails, memory and reactive model support. TokenStream instead uses synchronous validation and memory access with a future for the automatic retry exchange. The handler-based model remains in use. When the built-in guardrail chain reprompts with concurrent tools and no response processor, the runner submits multiple calls to the configured executor without joining them. A single call stays inline. A pending retry releases the worker. When its answer arrives, validation continues in the original guardrail order. The callback can run on the thread completing the retry. Frameworks with a configured response processor retain the previously agreed sequential reprompt behavior. Custom guardrail services or executor implementations retain control of their own retry loops.

The original public-builder and both framework probes now finish with four model calls and three executed credits on the single tool worker. The permanent cases check queued dispatch, synchronous-only memory and validation, context depth, final delivery, failure of one sibling and compensation of the other, and cancellation before the second tool starts. All three cases passed 50 consecutive runs. A core test holds the retry future and verifies that synchronous validation resumes only after completion.

### Verification

- Spotless applied and checked only the 52 new Java files. Strict private Javadoc passed on 28 changed production sources with `--release 17 -Xdoclint:all,-missing -Werror` and the project's `implSpec` tag. All 29 cross-agent compensation tests passed separately through the JUnit Platform launcher.
- The first full run encountered the existing Task 04 race in `FrameworkToolLoopTest.canceling_a_claimed_resume_during_the_approved_transfer_stores_each_result_once`. The two executions were recorded in reverse order. An isolated run also showed the transfer canceling the lookup before it started. With a controlled executor, lookup-first passed three times on both the current tree and `2c15b7bb6`. Transfer-first produced the same skipped lookup on both. The Task 04 test is unchanged.
- The final offline ten-module Maven run on JDK 21 targeting Java 17 passed 8,087 of 8,155 tests with 68 skipped, zero failures and zero errors. All 48 framework loop cases, 47 delivery cases, 72 streaming loop cases and both publisher compatibility suites passed. The separate review probes also reproduced the corrected behavior. `git diff --check` passed.

**Disposition.** Findings 65–74 are addressed as agreed. Task 05 is complete. The separate Task 04 scheduling race remains open. Changes are uncommitted.

## Guardrail dispatch follow-up (2026-12-17)

TokenStream now calls the experimental default method `GuardrailService.executeGuardrailsWithAsyncReprompts`. Existing services inherit a call to their synchronous `executeGuardrails` override, including services that customize only `executeOutputGuardrails`. The built-in service resolves the method key and dispatches to the executor. The built-in executor builder selects asynchronous retries. The existing protected constructor delegates to the subclass's `execute` method. An executor can also override `executeWithAsyncReprompts` explicitly. Neither layer checks implementation classes. Custom synchronous retry loops still own their scheduling.

The first pass unwrapped an explicit `CompletionException` thrown by a custom service or executor. Both regression cases passed against the previous static helper and failed on that first pass. The built-in retry path now unwraps its own completion failures, and TokenStream preserves errors supplied by custom integrations.

Verification covered 143 core and 895 service tests, all passing with no skips. An external compatibility check compiled a custom service and executor against the API at `2c15b7bb6` and ran both unchanged binaries against the updated implementation. Both overrides ran. Strict private Javadoc passed for 30 production sources, Spotless checked the 52 new files, and `git diff --check` passed. The unfiltered reactor results above predate this follow-up.

## Option C design and verification (2026-12-17)

The design review found three gaps. A canceled validation future left its retry running. A custom service calling `executeAsync(history)` on a handler-only model received `AsyncNotSupportedException` even though `exchangeAsync(history)` worked. A guardrail returning a value incompatible with `ChatResponse` could lose the terminal signal because the completion callback cast the value before entering its error handler. All three regression tests failed before the changes.

- The adapter chooses the reprompt mode when preparing the stream. Both chat executor entry points now share the same lazily prepared request, model and initial tools. The streaming builder takes the handler invocation directly. There is no surrogate `ChatModel` or synthetic loop request. The publisher retains its reactive invocation path, and the synchronous profile owns the single-call dispatch rule.
- Canceling a pending validation now reaches the current retry. Canceling the stream also cancels a pending custom validation future. Running synchronous validation can finish. The stream ignores late answers. A model may continue work already in flight.
- Synchronous and asynchronous validation use the same buffered and terminal delivery logic. The stream checks the guardrail result type inside the error boundary so a type mismatch reaches the error listener and application exactly once.
- Eight delivery cases passed 50 consecutive runs, including both custom-service outcomes, reverse tool completion order, paired request and response events across repeated retries, rollback, and the single-worker scenarios. A separate two-worker barrier probe passed 30 runs and an inline retry probe exhausted its limit of 500 validations without overflowing the stack. Both precompiled custom overrides passed against the final classes. Strict private Javadoc passed for 32 production sources, Spotless checked 52 new Java files, and all 29 cross-agent compensation tests passed.
- The offline ten-module run on JDK 21 targeting Java 17 passed 8,100 of 8,169 tests, with 68 skipped and one error in the known Task 04 scheduling race. All 52 TokenStream delivery tests and 72 streaming loop tests passed. The approved transfer canceled the lookup before it started in `FrameworkToolLoopTest.canceling_a_claimed_resume_during_the_approved_transfer_stores_each_result_once`. This is the transfer-first outcome previously reproduced on both trees. All 48 framework cases passed in a separate Maven rerun without code changes. The full run itself was not green. `git diff --check` passed.
