Hi @dliubarsky — a quick note before diving into the details below. I know this is a substantial change, so I tried to be as thorough as possible with both the implementation and verification while holding backwards compatibility as a high bar (especially around keeping existing public/protected APIs intact and calling out any subtle behavior differences).

I held off on tackling quarkiverse/quarkus-langchain4j#3162 until this lands, since having a single shared tool loop driver here will really clean up tool execution going forward and make that follow-up much simpler. Also, the full planning, verification, and audit artifacts are included under .plans/gh-7218-tool-loop-driver for transparency during review—we can push a commit to remove that folder right before merging so it doesn't end up in main.
Thanks in advance for taking the time to review — please let me know if anything looks off or if you'd prefer any adjustments!

## Issue

Fixes #7218

## Change

Blocking, `CompletableFuture`, `TokenStream` and `Flow.Publisher` AI Services now share one asynchronous tool loop. The adapters call the model and deliver events in their respective styles. The runner checks each round, executes calls, applies guardrails and approval policy, updates memory, handles cancellation and compensation, and requests the next response. Approval resumes and tool-aware output guardrail reprompts use the same runner.

**Two round-limit corrections**

- Blocking and future services accept a final text answer after the last allowed round. Only responses requesting tools consume a round, regardless of how many tools they request.
- Neither streaming adapter starts tools in an over-budget round. Announcements are still delivered and the limit error still arrives with the complete response.

The budget remains **per tool loop**. Each approval resume and each output guardrail retry or reprompt that requests tools starts with a fresh budget. A whole-invocation limit needs separate work, as discussed in #7660.

The runner preserves #7340. Adapters deliver announcements immediately. The runner holds the latest eligible call until a new position arrives or the response completes. A duplicate cannot release it. A `LENGTH` response requesting tools fails with `ResponseTruncatedException` before storage. Earlier starts settle first. With compensation enabled, successful compensable calls of the truncated round roll back with `RESPONSE_TRUNCATED`. A tool failure instead triggers normal error compensation across rounds. A cut-off text answer without tool calls is still allowed.

## Framework integration and review questions

Quarkus LangChain4j can keep generated invokers, build-time metadata and CDI wiring. Supply a model invoker and resolved `AiServiceTool` instances to the experimental `ToolLoopRunner.run(ToolLoopRequest)`. The framework-package test `FrameworkToolLoopRunnerTest` invokes the model twice. The tool and core output guardrail each run once. The runner initiates the second model call with only the guarded result. It also exercises cancellation without a final response and tool reuse in a reprompt after the original budget is exhausted.

Set `ToolLoopConfig.toolGuardrailService` explicitly. With no service, a run fails with an `IllegalStateException` naming the tool if a static or dynamic-provider tool has guardrails set on its `AiServiceTool`. If a provider adds such a tool between rounds, the run fails before the next model call and tools that already ran are not compensated. Guardrails declared only by annotation are not detected and are skipped. Tools prepared through the deprecated `ToolService` methods are not checked. Core AI Services supply a service. A reprompt uses `firstResponse` and `reusingToolsOf(originalResult)` in the same invocation, with no separate dynamic providers or chat memory. Keep the same tool guardrail service instance on the prepared context and captured configuration, or none if the run had none. The builder enforces the identity check unless the run had no static tools, dynamic providers or search.

**Should core retain the tool-free approval pre-check outside the runner?** It keeps stale approvals from resolving providers and firing a start event. Under #7611 the error already reaches the stream at start, so this check cannot provide a synchronous HTTP 409.

**Can we retire the four older streaming properties here?** This removes the public getters and builder setters for `toolSpecifications` (deprecated since 1.12.0), `effectiveTools`, `availableTools` and `toolExecutors` (since 1.13.0) on the internal `AiServiceTokenStreamParameters` API. They assembled or read the same prepared tool context. We found no callers outside the class in this repository or current Quarkus LangChain4j. Their long deprecation and the removal of the old loops make this a natural time to retire them. **We can restore all eight methods if reviewers know of a consumer or prefer a longer migration window.** Existing binaries calling those signatures would need them restored or would have to migrate.

The cleanup also removes obsolete persistence, next-request, result combination and compensation steps on internal `ToolService` and `ToolExecutionRound`. Cancellation no longer needs a separate list of unsaved requests. Against 1.25.0, two nested types and 31 method signatures on surviving internal types were removed, replaced or made less accessible, including the eight stream methods above. Against the upstream base the count is 33 signatures. Direct callers can encounter source and binary breaks. Revapi excludes these internal APIs.

When a framework supplies prepared tools, the runner preserves the service's registered `@CompensateFor` method for a name with a current executor. It takes precedence over a prepared annotation or programmatic action, even if the framework omits the descriptor. Policy checks still require descriptors. A successful unknown-tool response alone never registers the missing tool's annotated action.

### Temporary framework adapters

- Both overloads of `ToolService.executeInferenceAndToolsLoop` and `executeInferenceAndToolsLoopAsync`, plus `resumeInferenceAndToolsLoop` and `resumeInferenceAndToolsLoopAsync`, are deprecated for removal after framework migration. Ordinary and resumed calls still honor overrides. Tool-aware reprompts go directly to the runner. To intercept every loop, decorate `AiServiceContext.toolLoopRunner` before the first invocation. Core reads it on each call.
- Blocking and future calls still make their first model call outside the runner. Each delegate uses the supplied `ToolServiceContext` and the invocation's memory ID. The separate `memoryId` argument remains for signature compatibility. Decorators can change configuration, invoker, parameters and messages or post-process the result. Prepared tools preclude replacing the tool source. Builder errors identify the deprecated bridge. Replace the model invoker too if replacing cancellation. Copying a result with `toBuilder()` preserves reuse and immediate returns.
- Core snapshots the marked history before notifying listeners or resolving providers. A marked reply requires a claim even if a concurrent resume has changed live memory. Within one JVM, a competing caller can still run providers before losing the claim, but cannot execute the same approved calls again. Frameworks that already claimed through `startResume` or `startResumeAsync` can pass the unmarked values as in 1.25.0. The runner skips the second claim. In that case the framework stores missing results on failure **except cancellation**. Cancellation before a claim leaves the marker available. After a framework claim the runner handles missing results even when cancellation precedes dispatch. Cleanup can outlive the canceled future. Skip framework writes for `CancellationException`, including one wrapped by `CompletionException`. Unconditionally wrapping the call in `storeMissingResultsOnFailure` can duplicate results.
- Both `ToolService.requestWithPreparedTools` overloads, `ToolLoopContexts.withPreparedTools`, `withClaimedSuspension`, `finalContext` and `ToolServiceResult.buildRepromptRequest` are deprecated for removal. New integrations should use resolvers and providers, let the runner claim approvals and reuse its result for reprompts.
- `AiServiceTokenStream` stays. The `AiServiceTokenStreamParameters` setters and getters for the prepared tool context, tool executor, complete response processing executor and streaming model are deprecated for removal without direct replacements. The two pairs for argument and execution error handlers are ignored and retained only for compatibility. These six pairs remain source and binary compatible, but calls now produce removal warnings. Builds using `-Werror` may need `@SuppressWarnings("removal")` even if they suppress deprecation warnings.
- In a later change, retire the delegates and helpers together with prepared tools, the claimed-suspension input and legacy reprompt wiring. Switch ordinary blocking and future calls to `firstRequest` with core's resolver and resolve resume tools under the claim. Keep the runner decoration point.

## Functional backward-compatibility changes

### Configuration after build (C8)

Applications that configure once are unaffected. A retained builder, `AiServiceContext` or `ToolService` previously allowed replacements to affect later calls or even the next round of an active call. All four styles now use the built configuration for the first request, approval preparation, follow-ups and reprompts.

Replacing transformer A with B after build or during an invocation leaves A in use. Adding, replacing or removing a policy or approver on the live tool service alone also leaves the built approval rules in effect. Blocking and future calls retain the captured approval setting through provider lookup, including when a provider changes that setting or returns no tools. **New restrictions require a configuration update.**

The snapshot covers the round limit, transformer, argument and execution error handlers, unknown-tool handler, compensation flag, executor, policy, approver and approval enablement. Callbacks are captured by reference, so changing their internal state is different from replacing them. The listener registrar follows `AiServiceContext.eventListenerRegistrar`, including a replacement installed after build by the agentic module. Tools, providers and the four tool execution callbacks remain live through their registration methods. A direct edit to the internal executor map no longer reliably replaces a registered tool. Streaming captures search and the tool guardrail service. While the bridge remains, blocking and future use the search and guardrail service of the tool service preparing the tools.

Rebuild to apply changes. A framework can also replace `AiServiceContext.toolLoopConfig` after build, retaining the same guardrail service instance as `ToolService`. Rebuilding on a shared context also updates services previously built from it.

### Incompatible publisher guardrail results (C12)

An output guardrail returning `successWithResult("Approved")` where a `ChatResponse` is required could leave a publisher hanging after validation. An active subscriber now receives one `onError` with a `ClassCastException`, and listeners get one error event. No final response or `onComplete` follows. A null response also fails an active subscription. Recovery and retries can run immediately instead of waiting for a timeout. Valid results and subscriptions canceled before delivery are unaffected. This correction requires no source or binary changes.

### Canceled approval resumes (C13)

When a resumed future or publisher is canceled after its start event, listeners now receive one `AiServiceCancelledEvent` where the start could previously go unmatched. Remove any workaround that would end spans or count cancellations twice. Cancellation during the preliminary check remains silent and a canceled subscriber still receives no terminal signal. This event change does not affect successful resumes or ordinary calls.

## Other observable differences

### Reprompts and approvals

- All return styles reuse the initial tools for output guardrail reprompts. Streaming previously allowed tools added later. Those calls now use the configured unknown-tool strategy. Dynamic providers refresh after tool execution. Per-turn policy counts still carry over.
- Without a separate response processor, built-in TokenStream guardrails free the draft's delivery thread while waiting for a retry. Validation and memory stay synchronous. Multiple tools use the configured executor, a single tool runs inline, and delivery can resume on the thread completing the retry. This avoids deadlock when the only tool worker delivers the draft inline. Custom guardrail services and executors control their own retries.
- A policy can now suspend an unknown call with no tools or providers, just as with an empty provider. Previously the missing method key caused an `IllegalStateException`. No call in a suspended round runs. Review inputs retain the original user message and retrieved texts when supplied, and guardrail parameters use the current invocation. An unknown tool has no executor to guard. Allowed unknown calls still follow the unknown-tool strategy.
- A per-turn policy such as `limitCalls` counts unknown, denied and rejected requests across rounds and reprompts even if the provider returns no tools and memory evicts earlier requests. This also applies to policies that cannot suspend. A new invocation gets its own history. A resume can recover only the earlier calls still in memory.
- A resumed round was checked when received. Blocking, future and TokenStream no longer check it again, which matters if the limit drops to zero between suspension and resume.
- A stale approval produces only an error in every AI Service style. A blocking or future resume that loses its claim now reports `AiServiceStartedEvent` before the error. Direct runner callers with a resolver acquire the claim before resolving static tools on the calling thread and reading memory. A stale approval reaching that path can run static providers once, and a provider failure can take precedence. A caller that loses the claim never runs its resolver.
- TokenStream delivers a stale pre-check failure and a changed tool source to `onError` at start. With `ignoreErrors()` only the pre-check failure escapes `start()`. A tool-source failure under the claim logs a warning.
- Future and publisher services can use built-in search instead of failing with `AsyncNotSupportedException`. Synchronous search occupies a tool executor thread until it returns.

### Streaming delivery and failures

- Ordinary TokenStream static providers now resolve on the starting thread on every `start()`, instead of once at the AI Service method call. Publisher lookup still follows preparation per accepted subscription. Async retrieval, input validation or memory access may move it to the completing worker. TokenStream preserves an explicit provider `CompletionException` and the publisher delivers its cause.
- Both adapters reject unmatched announcement positions with `IllegalStateException`, including sequential TokenStream and policy-deferred calls. The response may still add unannounced calls. See the offset limitation below.
- Publisher buffer overflow cancels an active loop before error notification. Pending model and validation work is canceled and earlier eager calls can require cleanup. A runner failure that already claimed the terminal signal stays primary.
- The runner future preserves the exact exception supplied to `ToolCallResponseVerdict.fail`, including a `CompletionException` and its suppressed errors. If a response gatekeeper throws a `CompletionException` directly, the runner still unwraps it.
- Under #7611, a direct throw from `StreamingChatModel.chat()` follows the same TokenStream error path as a handler failure. `onError` receives it, or with `ignoreErrors()` the stream logs a warning and `start()` returns normally.
- A throwing `TokenStream.onIntermediateResponse` handler now fails the round, answers outstanding calls in memory and rolls back successful compensable tools when enabled. Previously calls could remain unanswered or suspended. The handler error stays primary.
- If a custom response executor rejects a continuation after a tool failure, the tool failure reaches `onError` with the rejection suppressed. In 1.25.0 the rejection alone reached the caller. Code matching `RejectedExecutionException` should check suppressed errors. Listeners, memory and rollback reflect the tool failure. A rejected initial response submission also waits for and records eager work.
- If a TokenStream response processor queues the final task and throws before the task starts, the task skips delivery. Once delivery starts, a late throw is logged at WARN. Unbuffered partials arrive on the model thread. The processor can replay text buffered for output validation.
- A terminal callback's `VirtualMachineError` propagates directly where possible or is logged once at ERROR if a future would hide it. In 1.25.0 a fatal completion callback failure could reach `onError`. A fatal response processor failure stops further callbacks, settlement and compensation. An executed call can remain unanswered.

### Cancellation and memory

- If a framework supplies an augmented `userMessageForModel`, set `InvocationContext.originalUserMessage` to the message actually stored. Without it, cancellation can roll back the tool but leave unanswered calls because cleanup cannot identify the turn.
- Blocking callers can still interrupt a wait for concurrent tools. A model's explicit `CompletionException` keeps its identity on blocking follow-ups as on the first request.
- TokenStream cleanup prefers the response processor, then the configured or default tool executor. Inline execution or rejection falls back to the default executor. Cleanup restores context once. Observe `ToolCompensatedEvent` to track rollback, which can finish after `cancel()` returns.
- Cleanup tries to save results before rollback. It checks retained message identity and the expected reply. If eviction leaves multiple plausible copies, it skips the edit, logs a warning and still attempts rollback. A single identical replacement at the same position can be indistinguishable. Avoid concurrent writes during cleanup.
- Cancellation during input validation prevents entry into the tool executor and the follow-up request. A callback or guardrail may already have run.
- A claimed resume canceled before dispatch uses the incomplete-call text for unanswered calls. A call skipped during execution without a recorded result uses `ToolService.cancelledResultMessage`. Denials, rejections and other recorded results keep their text. A tool that ran and threw `CancellationException` keeps its own error result.
- During publisher output validation, cancellation used to leave an unanswered call and report `java.util.concurrent.CancellationException` in the compensation event. Memory and the event now say “The invocation was canceled after this tool was executed, before its result was validated”. Only the undo action receives the raw result. TokenStream keeps the validated result when synchronous validation finishes.
- Cancelling from `beforeToolExecution` now prevents that tool from starting, matching the `TokenStream.cancel()` contract ("starts no further tool"). In 1.25.0 the tool still ran after the callback cancelled. `AiServiceInvocationEventsTest.should_fire_one_terminal_event_when_token_stream_is_cancelled_between_tool_rounds` was updated accordingly: it now asserts that the tool did not run.
- For `CompletableFuture` and `Flow.Publisher` invocations with `compensateOnToolErrors`, chat memory after a cancellation now keeps rollback notes for the cancelled round. In 1.25.0 those results were absent. `AiServiceToolCompensationTest` assertions for this case were updated.

#6711: the `NullPointerException` on `compensableExecutions` can no longer occur because `AsyncToolLoop` is gone. The #6711 reproducer's expectations that the loop waits for a started tool to finish and for the asynchronous rollback before reporting cancellation no longer hold on the deprecated `executeInferenceAndToolsLoopAsync` bridge: its future is done as soon as `cancel()` takes effect, and the rollback finishes afterwards. #6711 remains open and is not addressed by this PR.

## Inherited limitations

- A store that writes a new approval marker and then throws can leave a pending approval the caller never received. The runner's read-back check covers failures while removing an existing marker.
- Canceling a TokenStream during validation of an already completed guardrail reprompt can leave that reprompt's tool effects in place. The original run and the reprompt have separate rollback lists.
- For partial announcements, use zero-based positions in the final list. Announcing A at position 1 and returning `[A, B]` can run A twice and attribute its first result to B.

## Review materials

The branch intentionally includes `.plans/gh-7218-tool-loop-driver/`. `PLAN.md` records the decisions, outcomes and review notes. Each `task-*.md` explains a step. We will remove the directory in a cleanup commit before merge and add an **Edit** here linking to its last committed version by SHA, following #7202.

## Verification

- After cleanup, the full JDK 25 unit build passed in all 127 projects. Of 17,331 test executions, 17,204 passed and 127 were skipped. All 56 regression cases from the three audit batches passed, including empty providers, cached reprompts and gatekeeper exception identity with suppressed errors.
- The JDK 25 verification run passed in all 127 projects. Revapi compared core and main against 1.25.0. Of 108 comparisons, 107 used released baselines. The internal documentation chatbot updater had no released baseline and used an empty archive.
- After adding the missing guardrail service check, the `langchain4j` module's unit tests passed on JDK 21: 5,181 run, 19 skipped. The full build was not repeated for that change.
- Strict Javadoc passed for 30 sources. Spotless passed for all 59 Java additions, including 31 test files.
- Before the audit, the 17-module Maven verification run passed on JDK 21 targeting Java 17. It included the core and main libraries, the full agentic unit suite, the test module, service and agentic integration tests, and 390 guardrail integration tests. The publisher compatibility suites ran separately. Provider-dependent tests were skipped where credentials were unavailable, including `AiServicesWithToolsIT`.
- Earlier focused runs passed all 24 upstream truncation tests, 20 round-limit tests, 246 service compensation tests, 29 cross-agent compensation tests and 26 agentic listener tests. Framework tests exercise both resume orders, including failure repair.
- The broader pre-cleanup integration audit reported 10 failures and 6 errors. Thirteen reproduced on the upstream base and three involved database setup. Two classes had incomplete coverage. The cleanup verification excluded integration tests.
- The pre-cleanup project Spotless run flagged 40 modified upstream files. The plan checks only Java additions. The earlier signature comparison found removals only in the internal API families described above.

## General checklist

- [ ] No breaking changes. See the functional changes and internal API removals above.
- [x] Added positive and negative tests.
- [x] Ran the available unit and integration suites.
- [ ] Ran all provider-backed tests. These require credentials.
- [x] Updated documentation.

No new Maven module, embedding store, Spring Boot starter or separate example is involved.
