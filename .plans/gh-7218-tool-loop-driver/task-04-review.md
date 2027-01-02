# Review of Task 04 (#7218): migrate blocking and future invocations

Review of the uncommitted Task 04 work on `gh-7218-tool-loop-driver`, written 2026-12-16. This file lives next to the task file. The user decides whether to commit it, which findings to fix, and whether to reopen Task 04. Task 04 is currently checked in PLAN.md and in the task file.

## Session rules (unchanged from the task file)

- Run the routine in PLAN.md "Before each task and step" first.
- Leave everything uncommitted for the user's review. No PR. Raise any conflict with a recorded decision instead of changing it.
- Run Spotless on new files only.

## First review (2026-12-16)

### What was checked

The uncommitted work: `AiServiceContext` (`toolLoopRunner`, `toolLoopConfig`, `runToolLoopSync`), `DefaultAiServices` (dispatch, resume, config at `build()`), `ToolAwareRepromptExecutor`, `ToolService` (config factory, six deprecated delegates, `LoopDispatch`, deleted `toolsLoop` and `AsyncToolLoop`), `ToolServiceResult` (reprompt source), the new `ToolLoopContexts`, small runner changes (`DefaultToolLoopRunner`, `ToolLoopResult`, `ToolLoopRequest`, `CanceledRunCleanup`), the two streaming call sites, five changed tests, two new test classes, `tool-approval.md`, PLAN.md, and the task-04 and task-06 files.

- **Every "What to do" bullet was traced to code or a test.** Approval without tools (4 combinations in `suspends_unknown_calls_with_review_inputs_even_without_tools`). Config factory with `ChatRequestTransformer.from` and `UnknownToolHandler.from`. Observer adapter with live reads of the four callbacks. Late cross-agent registration waits on the undo future (`onCompensableToolExecution` joins `action.compensate(..)`). `userMessageForModel` is set only with memory, `storeRetrievedContentInChatMemory == false`, and a changed message, and is not set on resume. Dispatch goes through the six methods with `firstResponse`. `LoopDispatch.toToolServiceResult` covers all three endings. Resume pre-check is in place, and so are the claim-failure test and the unchanged stale-resume test. Reprompts use `toBuilder()`, `reusingToolsOf` and the cleared fields. All six methods are deprecated, and the how-to Javadoc with snippet, #3162 and the reprompt gap is on the `Function` overload. Four dispatch tests plus a decorator test. Docs updated. Old loops deleted. Sync-thread, failure-type, held-write, invocation-context and cancellation tests.
- **Old versus new semantics.** I compared the deleted loops line by line for intermediate responses on resume (including an immediate return in the resumed round), token usage, `lastRoundToolExecutions`, the `storeRetrievedContentInChatMemory` message replacement, and empty-context tool parameters. No regression found.
- **Unchanged tests.** `ImmediateReturnWithReplacedToolServiceTest` and `FrameworkWholeLoopDelegationTest` have no diff. The only remaining callers of the six methods are core's dispatch sites and tests.
- **Bookkeeping.** The branch is 16 ahead of and 0 behind `upstream/main`, and HEAD matches the fork. New Java files have no line over 120 characters. The Outcome's test counts (17 new tests) match the two new classes.

I did not rerun the suites. The Outcome records a full module run. There's no blocking correctness bug. Findings 1, 2 and 4 need decisions. 1 conflicts with the single entry/exit rule and with the row's "no API change is needed". The rest are bookkeeping, smells and nits.

### New findings

1. **The runner switches behavior on the concrete class of the `StaticToolResolver` (medium-high, needs a decision).**
   - `DefaultToolLoopRunner` now runs `request.reusingToolsOf()...or(() -> ToolLoopContexts.preparedToolsOf(request))`. `preparedToolsOf` checks `staticToolResolver() instanceof PreparedToolResolver` on a `firstResponse` start. If it matches, the runner takes the prepared `ToolServiceContext` and the service-wide `ToolSearchService` as its initial tools. It never calls `resolve()` and skips the first dynamic refresh.
   - This conflicts with recorded decisions. The Overridden ToolService loop methods row says "the delegate's `StaticToolResolver` returns the tools of the `ToolServiceContext` it receives … The builder already allows `firstResponse` with `staticToolResolver`, so no API change is needed." Instead, the runner gained a hidden input. Behavior depends on an object's class rather than on a request field, which breaks the single entry/exit rule: a framework that wraps or decorates the resolver silently gets different round-1 behavior. The session rule says to raise such a conflict, not to resolve it in code.
   - The change also edits the Task 03 runner without a loop-level test. The service-level test `static_providers_run_once_and_dynamic_providers_refresh_only_between_rounds` covers it only indirectly.
   - `PreparedToolResolver.resolve()` (builds `AiServiceTool`s from `availableTools()` plus executors) runs only if the resolver is used with a `firstRequest` start, which core never does. This path is untested. A spec without an executor, such as a search-only spec, would reach `AiServiceTool.builder().toolExecutor(null)`.
   - Options:
     - (a) Recommended: make the input explicit and internal. For example, add an `@Internal` builder method `preparedTools(ToolServiceContext, ToolSearchService)` that is allowed only with `firstResponse` and is copied by `toBuilder()`. The runner reads that field, and the bridge state is visible in one place and removed at #3162. Add a loop test: no static resolution, no round-1 dynamic refresh, and search executors kept.
     - (b) Keep the delegate's plain resolver as the row says, and accept a second round-1 dynamic refresh and losing first-call search executors. Record both as behavior changes. This isn't viable if search results from the first call must carry over.
     - (c) Keep the `instanceof` and record it in the row as a temporary exception, with a loop test for both branches.
   - Decided by the user on 2026-12-16: **(a), without a public builder method.**
     - `DefaultToolLoopRequest` gets a package-private field for the prepared tools (`InitialTools`: the prepared `ToolServiceContext` plus the optional `ToolSearchService`). The public `ToolLoopRequest.Builder` gains no method. Only an `@Internal` static in `tool.loop` sets the field, for example `ToolLoopContexts.withPreparedTools(ToolLoopRequest.Builder, ToolServiceContext, ToolSearchService)`.
     - `build()` rejects the prepared tools unless the start is `firstResponse`, and rejects them together with a `staticToolResolver` or `reusingToolsOf`. `toBuilder()` copies the field. `ToolServiceResult.repromptRequest` clears it, because the reprompt sets `reusingToolsOf`.
     - The runner reads the field (`request.reusingToolsOf()...or(preparedTools)`) instead of checking the resolver's class. `requestFromFirstResponse` passes no `staticToolResolver` and keeps the dynamic providers, which refresh from round 2 on.
     - Delete `PreparedToolResolver`, `ToolLoopContexts.preparedToolResolver(..)` and `preparedToolsOf(..)`.
     - Loop test (`ToolLoopRequestTest` for the `build()` rules, and a runner test): a `firstResponse` start with prepared tools resolves no static tools, doesn't call the dynamic providers for round 1, calls them for round 2, and keeps the prepared search service's state.
     - Record it in the PLAN.md Overridden ToolService loop methods row as a temporary internal input, removed at #3162 together with the `firstResponse` dispatch, and add it to the Task 06 removal list.

2. **The resume delegates ignore the tools in the `ToolServiceContext` they receive (medium, needs a decision).**
   - `resumeRequest` passes core's `staticToolResolver(..)` and `dynamicProviders()`. The received context supplies only the method key, guardrail parameters and review inputs. For ordinary calls, the row keeps "tools that only an override or a framework put in the context". For resume, an override or framework that adds tools to the context loses them, and the resumed calls fail as unknown tools.
   - The non-streaming `checkedResumeSetup` now builds a tool-less context on purpose, so that static resolution happens under the claim (03f Resolver thread). The asymmetry is therefore a design choice, but no plan row records it and no Javadoc says it.
   - Options:
     - (a) Recommended: record it in the Overridden ToolService loop methods row. State in both resume Javadocs that tools come from the service's registered tools and providers, resolved under the claim, and that the context supplies only the method key, guardrail parameters and review inputs. Add a PR note.
     - (b) Use a prepared resolver from the received context when it has tools, and core's resolver otherwise. This restores parity but reopens 03f's rule that resolution happens after the claim.
   - Discussed options in the decision session (2026-12-16): (a) document the current behavior; (b) use the context's tools only when it has tools or dynamic providers, else core's resolver after the claim; (c) always use the received context's tools through finding 1's prepared-tools field.
   - Decided by the user on 2026-12-16: **(c).**
     - All six deprecated methods run with the tools of the `ToolServiceContext` they receive, as before Task 04.
     - `DefaultAiServices` builds the full resume context for blocking and future after the stale pre-check, as the streaming paths do: `withMethodKey(createContext(resumeContext, userMessage, messages, commonGuardrailParam), suspendedMethod)`. The non-streaming branch of `checkedResumeSetup` that builds a tool-less context goes away. `recordCallsOfTheTurn` and `ensureResumable` stay in the runner for blocking and future.
     - The resume delegates pass that context through the prepared-tools field from finding 1, and pass neither `staticToolResolver(..)` nor core's `dynamicProviders()`. `build()` allows the field with `firstResponse` or `resume`, still never with a static resolver or `reusingToolsOf`.
     - Under the claim, the runner uses the prepared context for `ensureResumable`, the turn's calls and the approvals. The context's dynamic providers refresh from round 2 on.
     - `ToolServiceResult.resumeRepromptParameters` must still give the first reprompt call the tools of the resumed run. With the full context, `setup.parameters()` may already carry them. Check this, and delete the method if it's no longer needed.
     - Tests: a resume override that adds a tool to the received context and calls `super` runs that tool (blocking and future, in `AiServiceToolLoopDispatchTest`). A loop test covers a `resume` start with prepared tools: no static resolution, `ensureResumable` runs against the prepared tools, and round 2 refreshes. The stale-resume test stays unchanged. `ToolApprovalOutputGuardrailsTest.a_reprompt_after_approval_offers_and_reuses_the_tools_resolved_for_the_resume` keeps passing, with its resolution count rechecked.
     - Record in PLAN.md: the Prepared tools paragraph covers resume, and is an exception for core's bridge to 03f's "resolve after the claim" rule, which still holds for framework callers of `ToolLoopRunner.run`. Update the "Temporary ToolService methods" PR note.

3. **Several delegate parameters are now ignored silently (low).**
   - All four first-response methods ignore `memoryId`. Before, the loop passed it to the chat request transformer. The runner now passes `invocationContext.chatMemoryId()`. A caller whose `memoryId` differs from the invocation's sees a different transformer argument.
   - The resume methods ignore `memoryId` and `suspendedAiMessage`. They use `messages` only for the static providers' `ToolProviderRequest`.
   - Fix: add one sentence to the `Function` overload's Javadoc that the other five link to, such as "The runner uses the invocation's memory ID; `memoryId`, and on resume `suspendedAiMessage`, are kept only for signature compatibility". Or decide to reject a mismatching `memoryId`. Also add a PR note line under "Temporary ToolService methods".
   - Decided by the user on 2026-12-16: **fix.** Document it: add the sentence to the `Function` overload's Javadoc, which the other five link to, saying the runner uses the invocation's memory ID and that `memoryId`, and on resume `suspendedAiMessage`, are kept only for signature compatibility. Don't reject a mismatching `memoryId`. Add the PR note line.

4. **The per-service `ToolLoopConfig` is a snapshot taken at `build()`, while the old loops read `ToolService` live (medium, needs a decision).**
   - `context.toolLoopConfig` captures round trips, policy, approver, error handlers, hallucination strategy, executor, search strategy, guardrail service and the listener registrar. The observer and the tools still read `ToolService` live. A setting changed on `context.toolService` after `build()`, or a `ToolService` replaced after `build()`, is ignored by blocking and future but still honored by `TokenStream` and the publisher until Task 05. The old loops read every setting live.
   - Core doesn't do this today: agentic sets only the callbacks, which the observer reads live, and `ImmediateReturnWithReplacedToolServiceTest` replaces the service before `build()`. But `AiServiceContext` fields are public, and `toolLoopConfig` is a mutable public field whose Javadoc says only "Direct framework callers can leave this unset". A second `build()` on the same context also replaces the config of services already built from it.
   - Options:
     - (a) Recommended: keep the snapshot ("built once per AI service" is decided) and document it on `toolLoopConfig` and `createToolLoopConfig`: ToolService settings are read at `build()` and later changes need a rebuild. Add a PR note.
     - (b) Build the config per invocation. This reads live, but it contradicts the decision and allocates on every call.
   - Discussed options in the decision session (2026-12-16) also included (c), caching the config and clearing it from every `ToolService` setter. Rejected: it's complex and incomplete, because the transformer and registrar are `AiServiceContext` fields with no setters to hook.
   - Decided by the user on 2026-12-16: **(a).**
     - Javadoc on `AiServiceContext.toolLoopConfig` and `ToolService.createToolLoopConfig`:
       - The settings read at `build()` are round trips, tool search strategy, error handlers, unknown-tool handling, `compensateOnToolErrors`, the tool executor, the policy, the approver, whether approval is enabled, the tool guardrail service, the chat request transformer and the listener registrar.
       - The four tool execution callbacks and the tools and providers stay live.
       - To change a setting afterward, build the service again or set a new `toolLoopConfig`.
       - `null` means a config is built on every call from the current settings, which is the path frameworks that call the deprecated methods without `build()` use.
     - Add to the "Temporary ToolService methods" PR note that blocking and future calls read these settings at `build()`, while the old loops read them on every call.
     - Test in `AiServiceToolLoopDispatchTest`: a `ToolCallPolicy` set on `context.toolService` after `build()` doesn't apply to a blocking call, and a `beforeToolExecution` callback registered after `build()` does. Chain the assertions.

5. **New public `@Internal` surface from Task 04 isn't listed anywhere (low-medium, bookkeeping for Task 06 and Revapi).**
   - The added members are `AiServiceContext.toolLoopRunner`, `.toolLoopConfig` and `.runToolLoopSync(..)`; `ToolService.createToolLoopConfig(..)` and `.requestFromFirstResponse(..)`; `ToolServiceResult.resumeRepromptParameters(..)` and `.repromptRequest(..)`; and the public class `ToolLoopContexts`. 03g kept an Outcome table of public internals for Task 06. Task 04 has none.
   - Smells to decide on at the same time:
     - `ToolLoopContexts` is a public type in the experimental, framework-facing `tool.loop` package. It exists only for the deprecated bridge, and its API exposes `ToolServiceContext` and `ToolSearchService`. It sits there only to reach package-private `InitialTools` and `RunnerResult`.
     - `ToolServiceResult` now holds the whole `ToolLoopRequest` (memory, invoker, cancellation) and result, and gains bridge logic. `resumeRepromptParameters` makes sense only for a resume result.
     - `runToolLoopSync` is behavior on a context data holder, made public only because `ToolService` and `ToolAwareRepromptExecutor` live in different packages.
   - Fix: add a Task 04 table of public internals to the Outcome, like 03g's, and a Task 06 bullet to delete them with the bridge at #3162. Consider moving `runToolLoopSync` to an `@Internal` static on `ToolService` next to the delegates.
   - Decided by the user on 2026-12-16: **fix.** Add a Task 04 table of public internals to the Outcome, like 03g's, listing the final set after findings 1 and 2 (the prepared-tools static, and `resumeRepromptParameters` only if it survives). Add a Task 06 bullet to delete them with the bridge at #3162. Move `runToolLoopSync` from `AiServiceContext` to an `@Internal` static on `ToolService` next to the delegates.

6. **The runner now cancels the policy decision future directly (low, unrecorded runner change).** `awaitDecision` replaced `awaitUnlessCanceled(decision)`, which waits on a copy and never cancels the source, with `propagateCancellation(request.cancellation(), decision)`. This is reasonable, because `ToolService` owns that future and cancellation should reach guards, policy and approver. It does change every profile, including `asyncDecisionsOnly()` for Task 05 and framework callers, and it was made in Task 04 without a PLAN entry or a loop-level test. Fix: record it in the Task 04 Outcome. Add a test to `ToolLoopCancellationTest`: with `async()`, canceling while the approver's future is pending cancels that future. With `asyncDecisionsOnly()`, the same holds.
   - Decided by the user on 2026-12-16: **fix.** Record the change in the Task 04 Outcome, and add the `ToolLoopCancellationTest` cases for `async()` and `asyncDecisionsOnly()`.

7. **`resumeAsync` cancels the memory store's own future (low).** `propagateCancellation(result, read)` cancels the future returned by `chatMemory.messagesAsync()`. The old path never did this. The runner deliberately avoids canceling futures it doesn't own (`awaitUnlessCanceled` waits on `copy()`). A store that returns a shared or cached future would have it canceled for other readers. Fix: drop the propagation and keep the `isCancelled()` check after the read, or cancel a `copy()`.
   - Test gap: `ToolApprovalCancellationTest` moved `holdRead(0)` to `holdRead(1)`, which keeps the claim scenario. Nothing now covers canceling during the pre-check read (read 0). Add a case: cancel during read 0, then the resume is canceled, nothing is claimed, and a later resume runs the calls.
   - Decided by the user on 2026-12-16: **fix.** Drop `propagateCancellation(result, read)` and keep the `isCancelled()` check after the read. Add the `ToolApprovalCancellationTest` case for canceling during the pre-check read (read 0).

8. **`checkedResumeSetup(.., boolean streaming)` is a flag argument (low, code smell).** It has two `if (streaming)` branches plus a ternary. The name says "checked", but the non-streaming branch checks only staleness. The Javadoc ("Streaming still checks sources here too") describes the flag rather than the method. Fix: split it into `resumeSetup(..)` (shared, with the stale pre-check) and `checkedStreamingResumeSetup(..)`, which adds `createContext`, `recordCallsOfTheTurn` and `ensureResumable`. Task 05 then deletes the streaming one.
   - Decided by the user on 2026-12-16: **fix.** Split as described. With finding 2, both variants build the full context, so `checkedStreamingResumeSetup(..)` adds only `recordCallsOfTheTurn` and `ensureResumable`.

9. **`ToolAwareRepromptExecutor.repromptRequest` takes nine parameters, and most are unused on the main path (low, smell).**
   - When `previousResult` carries runner state, `parameters`, `tools`, `profile` and `invoker` are ignored. The reprompt reuses the original request's invoker and profile, which is correct, since the future invoker carries cancellation propagation. But `wrap` and `wrapAsync` still take a `chatModelInvoker` that blocking and future callers pass and that is then dropped.
   - Fix: give the fallback its own small method (`firstResponseRepromptRequest(..)`), so that `repromptRequest` reads as "reuse, or else the fallback". Add a comment that a reused request keeps the original invoker and profile.
   - Decided by the user on 2026-12-16: **fix.** Extract the fallback into `firstResponseRepromptRequest(..)` and add the comment about the reused invoker and profile.

10. **`@SuppressWarnings("removal")` covers the whole 585-line `invoke(..)` (nit).** The task says to suppress "only on core's own call sites". Fix: extract the blocking dispatch into a small method, as `resumeToolLoopAsync` already does for future resume, and suppress only there. `invokeAsync` and `invokeResume` are also broader than their single call.
    - Decided by the user on 2026-12-16: **fix.** Extract each core call of a deprecated method into a small method and suppress only there.

11. **Javadoc nits on the deprecated methods (nit).**
    - The task asks the how-to text to tell integrations to decorate the runner "instead of subclassing `ToolService`". The Javadoc says only "decorate the runner on `AiServiceContext`". Add the phrase.
    - Five methods have a blank line between `@since` and `@deprecated`. Keep block tags together.
    - The `resumeInferenceAndToolsLoop` Javadoc says "The runner reads the suspended message from chat memory", but the method still takes `suspendedAiMessage` (see finding 3).
    - Decided by the user on 2026-12-16: **fix.** All three bullets.

12. **`@CompensateFor` actions are registered twice (low, smell).** `tools(Object)` keeps them in `compensatingExecutors` and also attaches them to the `guardedTools` entry through `toBuilder()`. Legacy paths prefer the annotated map (`compensatingActionOf`), and the runner uses the attached action, so there's no double rollback. But until Task 06 there are two sources of truth, and the guardrail key reuse in `bindResolvedTools` depends on the identity of the rebuilt instance (`guardedTools.get(name) == tool`). Fix: add a Task 06 bullet to drop `compensatingExecutors` once streaming is migrated. Add a comment on the identity check explaining why identity, not name, decides key reuse.
    - Decided by the user on 2026-12-16: **fix.** Add the Task 06 bullet and the comment on the identity check.

13. **Leftovers for Task 06 (low, bookkeeping).** `ToolApprovalMarker.storeMissingResultsOnFailure` has no main-code caller now. `startResumeAsync` is used only by the publisher, and `startResume` only by `TokenStream`. Add them to Task 06's list of internals to remove after Task 05.
    - Decided by the user on 2026-12-16: **fix.** Add them to Task 06's removal list.

14. **Test nits (nit).**
    - `AiServiceToolLoopExecutionTest.canceling_the_invocation_cancels_the_pending_follow_up_call` uses the fully qualified name `java.util.concurrent.CancellationException`. Import it.
    - The new tests put chained calls on one line, against the chained-formatting rule. Examples: `builder.chatModel(..).build()`, `assistant.chat("Find it").toolApprovalRequest().approveAll()`, `assertThat(followUp).failsWithin(TIMEOUT).withThrowableOfType(..)`.
    - `blocking_follow_up_rethrows_the_original_failure` covers only a failing model call. The task says "when an operation throws". Add a policy failure (`ToolCallPolicy` throwing) and a chat memory write failure, and assert `isSameAs` for both.
      - Decided by the user on 2026-12-16: **(a).** Write normal chains, one call per line, and accept palantir joining short ones in new files. Remove the workaround variables and statement-style builders in the new and changed Task 04 tests. Recorded in the PLAN.md "Spotless on new files only" section. Rejected: (b) keep the workaround; (c) `toggleOffOn()` with `// spotless:off` markers.
    - `late_cross_agent_registration_defers_undo_and_waits_for_each_action_in_reverse_order` simulates the agentic callback. That's fine because `CrossAgentCompensationTest` covers the real one. Mention this in a one-line comment so that the name doesn't suggest otherwise.
    - Decided by the user on 2026-12-16: **fix.** All four bullets.

### Decisions

- Finding 1: **(a), without a public builder method.**
- Finding 2: **(c).** The prepared-tools field also serves resume.
- Finding 4: **(a).** Keep the snapshot at `build()`, document it, and add a PR note and a test.
- Findings 3 and 5–14: **fix**, as recommended in each finding (decided 2026-12-16).

Task 04 is reopened (2026-12-16): unchecked in PLAN.md, the Outcome heading says "reopened 2026-12-16", and the task file has new bullets and unchecked Done-when items for findings 1, 2, 4, and 3 with 5–14.

## Second review (2026-12-16)

### What was checked

The uncommitted Task 04 work after findings 1–14: every "What to do" bullet and Done-when item in the task file, the later additions (finding 58's reprompt copy and the stale-resume decision), the PLAN.md rows, the Outcome, the internals table and the PR notes. In code: `ToolLoopContexts`, the `ToolLoopRequest` prepared-tools field and `build()` rules, the `DefaultToolLoopRunner` changes (supplied tools, resume under the claim, decision cancellation), `ToolLoopResult` contexts, `ToolService` (config factory, observer adapter, six delegates, `LoopDispatch`, `runToolLoopSync`, `createContext`, `tools(Object)`), `ToolServiceResult.repromptRequest`, `ToolAwareRepromptExecutor`, `DefaultAiServices` (dispatch helpers, `resumeSetup`, `checkedStreamingResumeSetup`, `resumeAsync`), the two streaming call sites, `CanceledRunCleanup`, `tool-approval.md`, and every new or changed test.

- **Findings 1–14 are implemented as decided.** The runner reads the explicit prepared input and no longer checks a resolver's class. Resume delegates use the received context. The snapshot is documented and tested. `runToolLoopSync` moved to `ToolService`. Suppressions are narrow. `checkedResumeSetup` is split, and `resumeRepromptParameters` is gone because `setup.parameters()` already carries the tools.
- **Later decisions are implemented.** The reprompt copy clears `firstRequest`, `resume`, chat memory, `userMessageForModel`, the resolver and providers, and keeps parameters and cancellation. `OutputGuardrailChatRequestTest` and the dispatch reprompt test cover blocking and future. The stale pre-check runs in `resumeSetup` before the started event. The claim-failure test checks started-before-error.
- **Legacy parity.** The decision-future cancellation (finding 6) restores what `AsyncToolLoop` did (`propagateCancellation(cancellation, decision)`), so it isn't a new contract for approvers. The `CanceledRunCleanup` message keeps the legacy text pinned by `ToolCompensationRollbackLoggingTest`. `ResumeSetup.chatRequest()` uses the marked messages, as the old setup did. No public member was removed, and the new public members match the internals table.
- **Bookkeeping.** The branch is 16 ahead of and 0 behind `upstream/main`. No changed line is over 120 characters. The added British spellings are legacy, model-facing text.

I did not rerun the suites. I found no blocking correctness bug. Findings 15–17 need decisions. The rest are smells, bookkeeping and nits.

### New findings

15. **Bridge requests set `dynamicToolProviders`, but the runner ignores them when tools are prepared (medium, needs a decision).**
    - The runner reads `request.dynamicToolProviders()` only in `buildInitialTools`, which a prepared start skips. Refreshes from round two use the prepared context's own providers (`ToolService.prepareNextChatRequest` reads `toolServiceContext.dynamicToolProviders()`).
    - `requestFromFirstResponse` still sets `.dynamicToolProviders(tools.dynamicToolProviders())`, and `loopRequest` (resume) doesn't. The two bridge starts disagree on an input that has no effect on either. `ToolServiceResult.repromptRequest` clears them only because the bridge set them. `a_prepared_first_response_keeps_search_executors...` passes them too.
    - A decorator that changes a bridge request's providers sees no effect, and the `dynamicToolProviders(..)` Javadoc ("refreshed between rounds") is wrong for these requests. `reusingToolsOf`, which has the same "providers come from the supplied context" semantics, rejects providers in `build()`.
    - Options:
      - (a) Recommended: `build()` rejects non-empty `dynamicToolProviders` with prepared tools, as it does with `reusingToolsOf`. `requestFromFirstResponse` stops setting them and becomes identical to `loopRequest`, so keep one method. Drop `.dynamicToolProviders(List.of())` from `repromptRequest` if nothing else sets them. Add a `ToolLoopRequestTest` case and update the runner test.
      - (b) Keep the redundant input and document that prepared tools bring their own providers.
    - Decided by the user on 2026-12-16: **(a).**
      - `build()` rejects a non-empty `dynamicToolProviders` list together with prepared tools, as it does with `reusingToolsOf`.
      - `requestFromFirstResponse` stops setting providers, so it matches `loopRequest`. Keep one method, the public `requestFromFirstResponse` listed in the internals table, for the four delegates and the streaming reprompt fallback.
      - `ToolServiceResult.repromptRequest` drops `.dynamicToolProviders(List.of())`.
      - Tests: a `ToolLoopRequestTest` case for the rejection, and `a_prepared_first_response_keeps_search_executors_and_refreshes_providers_only_for_the_follow_up` stops passing providers.

16. **Decorators see bridge state they can't inspect or clear (medium-low, needs a decision).**
    - The documented migration for `ToolService` subclasses is a decorator on `AiServiceContext.toolLoopRunner`. Every blocking or future request it receives starts with `firstResponse` or `resume` and carries prepared tools, so `staticToolResolver()` is empty.
    - `toBuilder()` copies the prepared tools. A decorator that switches to `firstRequest`, adds a resolver or reuses a result fails with "Prepared tools require firstResponse or resume" or "Prepared tools and … are mutually exclusive". These messages name a concept that the public API doesn't have.
    - Options:
      - (a) Recommended: document it on `AiServiceContext.toolLoopRunner` and in the "Temporary ToolService methods" PR note. Until #3162, AI Service requests carry the tools the service prepared. A decorator can change the config, invoker, parameters and messages, but not the tool source. Reword the three `build()` messages so that they say the request came from the deprecated `ToolService` bridge.
      - (b) Add an `@Internal` way to drop the prepared tools (`ToolLoopContexts.withoutPreparedTools` already exists). Document it for decorators.
    - Discussed in the decision session (2026-12-16): (c) change nothing until #3162.
    - Decided by the user on 2026-12-16: **(a).**
      - The `AiServiceContext.toolLoopRunner` Javadoc and the "Temporary ToolService methods" PR note say that until #3162, blocking and future AI Service requests arrive with the tools the service prepared. A decorator can change the config, invoker, parameters, messages and cancellation, or post-process the result, but not the tool source.
      - Reword the four prepared-tools `build()` messages, including finding 15's provider rejection, so that they say the request came from the deprecated `ToolService` bridge. Example: "A request from the deprecated ToolService bridge carries its tools and requires firstResponse or resume".
      - Update the `ToolLoopRequestTest` assertions for the new wording.

17. **The documented decorator snippet drops the runner state that reprompts and immediate returns reuse (medium-low, needs a decision).**
    - `ToolLoopResult.*.toBuilder().build()` calls the no-argument `build()`, so the post-processed result has no `ToolLoopContexts`. After `thenApply(this::postProcess)`:
      - `ToolServiceResult` has no `repromptSource` or final context, so a guardrail reprompt falls back to `firstResponseRepromptRequest`. In the future path that fallback has no cancellation and uses the start-of-call context.
      - An immediate return uses `processToolServiceResult`'s fallback context.
      - A framework that passes the decorated result to `reusingToolsOf` gets "requires a result produced by the runner".
    - `decorates_the_shared_runner_and_post_processes_its_answer` covers only a plain answer.
    - Options:
      - (a) Recommended: the copy constructors used by `toBuilder()` keep the source's runner contexts when the source is a `RunnerResult`. A copy then reuses tools, while a result built from scratch still has none. This refines 03's "reusingToolsOf rejects a hand-built result" rule: a copy isn't hand-built. Test a decorated blocking result followed by a reprompt that reuses tools (`reusingToolsOf` present on the reprompt request), and add a `ToolLoopResultTest` case for the copy.
      - (b) Keep the behavior and document it in the decorator Javadoc and the tutorial. Add a test for the fallback reprompt after decoration.
    - Conflict raised in the decision session (2026-12-16): (a) reverses the PLAN.md Builder construction row (decided 2026-12-14 in the 03c review: "The public `build()` omits reusable tool state, including after `toBuilder()`"). That row records no rationale. Also discussed: (c) start bridge reprompts from the original request's prepared tools, which are the runner's initial tools for bridge requests, instead of `reusingToolsOf(result)`. Rejected because it doesn't help immediate returns or framework callers, and the problem comes back at #3162.
    - Decided by the user on 2026-12-16: **(a)**, reversing the Builder construction row for copies.
      - `toBuilder()` on a runner result copies its `ToolLoopContexts` into a package-private builder field, and the public `build()` keeps it. A result built from scratch still has none. Reuse still requires the same tool guardrail service instance.
      - Update the PLAN.md Builder construction row: copies made with `toBuilder()` keep the runner's state, and only results built from scratch have none. Note the reversal and its reason (the runner decorator is the long-term customization point, and post-processing must not lose tool reuse).
      - Javadoc: the three `toBuilder()` and public `build()` methods, and `ToolLoopRequest.Builder.reusingToolsOf`, which currently mentions copied results.
      - Tests: in `rejects_a_hand_built_result_and_a_copy_of_a_runner_result`, only the hand-built case still fails. Rename the test and add a `ToolLoopResultTest` case showing that a copy keeps reuse. In `AiServiceToolLoopDispatchTest`, a decorator that rebuilds the result with `toBuilder()`, followed by a guardrail reprompt that calls a tool, reuses tools (`reusingToolsOf` present on the reprompt request) in blocking and future. An immediate return after decoration uses the last round's context.

18. **Conflicting guidance on when to set the two context fields (low).**
    - The `executeInferenceAndToolsLoop` Javadoc says "Set the decorator before building the service". But `toolLoopRunner` is read on every call, both by the delegates and by `wrapAsync`, so the requirement is unexplained.
    - The `toolLoopConfig` Javadoc says to "replace `AiServiceContext#toolLoopConfig`", but `build()` overwrites any value set before it. A second `build()` also replaces the config of services already built from the context.
    - The tutorial mentions only rebuilding.
    - Fix:
      - Runner Javadoc: say it's read on each call and set it before the first invocation, or drop the sentence.
      - Config Javadoc: say `build()` sets the field, so replace it after `build()`. Mention that a second `build()` on the same context affects earlier services.
      - Tutorial: align the text with the Javadoc.
    - Decided by the user on 2026-12-16: **fix as recommended.**
      - The `executeInferenceAndToolsLoop` Javadoc replaces "Set the decorator before building the service" with "The field is read on every call. Set it before the first invocation."
      - The `AiServiceContext.toolLoopConfig` and `ToolService.createToolLoopConfig` Javadoc say that `build()` sets the field, so a replacement has to come after `build()`, and that a second `build()` on the same context replaces the config for services already built from it.
      - `tool-approval.md` and the "Temporary ToolService methods" PR note mention both ways to change captured settings: rebuild the service, or replace the config after `build()`.

19. **`ToolService.staticToolResolver(..)` is vestigial and breaks the stream rule (low, smell).**
    - After findings 1 and 2, no core path hands core's resolver to the runner. `createContext` builds the lambda only to call `resolve()` on the next line.
    - The lambda collects provider tools with `.forEach(tools::addAll)` into a mutable list, against "Avoid `Stream.forEach()` for side effects".
    - The task file and the Build strategy row also name `createContextFromStaticToolsAndProviders`, which doesn't exist.
    - Fix: replace it with a `resolveStaticTools(..)` that returns `Stream.concat(guardedTools.values().stream(), <non-dynamic provider tools>).toList()`. Reintroduce the resolver at #3162: add it to the Task 06 #3162 bullet, which switches ordinary calls to `firstRequest` with core's resolver. Correct the method name in the plan.
    - Discussed in the decision session (2026-12-16): (B) keep the resolver shape for #3162 and fix only the `forEach`. Under both options, #3162 has to expose a resolver from `ToolService` to `DefaultAiServices` as a public `@Internal` method, because `guardedTools` and `toolProviders` are private. B saves only the one-line lambda.
    - Decided by the user on 2026-12-16: **A.**
      - Replace `staticToolResolver(..)` with a private `resolveStaticTools(InvocationContext, UserMessage, List<ChatMessage>)` that returns the registered tools plus the non-dynamic providers' tools through `Stream.concat(..)` and `flatMap`, with no `forEach`. End with `List.copyOf(..)` so `null` elements are still rejected. Build the `ToolProviderRequest` only when providers exist. `createContext` calls it inside the same `CurrentInvocation.callWith`.
      - Task 06's #3162 bullet: when ordinary calls switch to `firstRequest`, add a public `@Internal` `ToolService` method that returns `() -> resolveStaticTools(..)` for `DefaultAiServices`, along with the dynamic-provider helper, and test the runner path (thread, scope, resolve once).
      - Plan text: the Task 04 bullet and the Build strategy row stop listing core's `StaticToolResolver` as a Task 04 deliverable. They describe core's static resolution in `ToolService.createContext` and point to #3162 for the resolver. Remove the nonexistent `createContextFromStaticToolsAndProviders`.

20. **`ToolLoopContexts` API shape (low, smell).**
    - One public type has three jobs. It's a value (`finalContext()`), a lookup (`of(result)`), and two builder mutators.
    - `withPreparedTools(Builder, ..)` mutates and returns the builder it's given. `withoutPreparedTools(ToolLoopRequest)` takes a request and returns a new builder.
    - `withPreparedTools` doesn't check `context` for `null`. A `null` context would fail later, inside the runner, with an NPE.
    - Fix: add `ensureNotNull(context, "context")`. Since the type goes away at #3162, keep its shape unless the user prefers symmetric signatures, such as `withoutPreparedTools(Builder)`.
    - Discussed in the decision session (2026-12-16): (b) also make `withoutPreparedTools` take and return a `Builder`; (c) also split the request helpers into a separate `@Internal` class.
    - Decided by the user on 2026-12-16: **(a).** Add `ensureNotNull(context, "context")` to `withPreparedTools`, with a `ToolLoopRequestTest` assertion. Keep the type's shape until #3162.

21. **`ToolService` keeps the search strategy twice (low).** Task 04 added a `toolSearchStrategy` field next to `toolSearchService`. The `@Internal toolSearchService(..)` setter updates only the service, so `createToolLoopConfig` can report no strategy while the bridge uses a service. Today nothing changes, because prepared starts use the service. At #3162, when ordinary calls move to `firstRequest` and the config's strategy, a service installed through that setter would be lost. Fix: clear or set both fields in each setter, or add a line to Task 06's #3162 bullet.
    - Discussed in the decision session (2026-12-16): (a) one source, through a `strategy()` accessor on `ToolSearchService`; (b) keep both fields and document the setter; (c) a Task 06 note only.
    - Decided by the user on 2026-12-16: **(a).** Drop `ToolService.toolSearchStrategy`, and add `strategy()` to `ToolSearchService` (an `@Internal` class; add Javadoc with `@since 1.26.0`). `createToolLoopConfig` reads `Optional.ofNullable(toolSearchService).map(ToolSearchService::strategy).orElse(null)`. Test: a config built after `toolSearchService(..)` reports that service's strategy. Add `strategy()` to the Task 04 public internals table.

22. **Task 05 doesn't carry Task 04's open threads (low-medium, bookkeeping).**
    - Streaming adapters must run through `context.toolLoopRunner` and `context.toolLoopConfig`. Otherwise the documented decoration point ("Runs the AI Service's tool loops"), the tutorial and the snapshot PR note are wrong for `TokenStream` and the publisher. Task 05 needs a decorator test for both.
    - Both streaming reprompt call sites now pass `null` for `previousResult`, so they always use `requestFromFirstResponse`, which is scheduled for removal at #3162. Task 05 should pass the runner's result so reprompts reuse tools, or record that the fallback stays. This interacts with the finding 61 check that Task 05 already has.
    - Task 05 mentions only the `TokenStream` reprompt. The publisher's `wrapAsync` reprompt isn't named.
    - Until Task 05, streaming reprompts read the `build()` snapshot while the rest of the streaming invocation reads `ToolService` live. That's acceptable for the interim, but worth a line in the Task 05 file.
    - Fix: add Task 05 bullets and Done-when items for the three points.
    - Decided by the user on 2026-12-16: **fix as recommended.** Add these Task 05 bullets, each with a Done-when item:
      - Both adapters run through `context.toolLoopRunner` with `context.toolLoopConfig`. Add a decorator test for `TokenStream` and the publisher, as in `decorates_the_shared_runner_and_post_processes_its_answer`.
      - Both streaming reprompts (`wrap` for `TokenStream`, `wrapAsync` for the publisher) pass the runner's result, so they reuse tools instead of falling back to `requestFromFirstResponse`. Finding 17 keeps a decorated result reusable. If the finding-61 comparison decides otherwise, record that the fallback stays and why, and keep `requestFromFirstResponse` off the #3162 removal list until streaming stops using it.
      - One sentence noting that, until Task 05, streaming reprompts read the `build()` snapshot while the rest of the stream reads `ToolService` live.

23. **Outcome gaps (low, bookkeeping).**
    - The `CanceledRunCleanup` log change isn't recorded. It now logs the legacy "Failed to roll back the tools after the invocation was cancelled" text whenever `needsRollback` is true, even when the failure came from storing results, before any rollback ran. Consider choosing the message by the step that failed, or record it as accepted.
    - Also record that the streaming handler's `executeSynchronously` comment changed and that the two streaming call sites now pass `null`.
    - Correction (2026-12-16): the message isn't misattributed relative to legacy. The old future loop's `compensateOnCancellationAsync` stored the results and rolled back in one step, and logged this message for a failure in either part. No code change.
    - Done on 2026-12-16 (bookkeeping): the Task 04 Outcome in PLAN.md records the three items.

24. **Small code smells (nit).**
    - `ToolService.userMessageForModel(..)`: `.filter(message -> (memory != null) && !context.storeRetrievedContentInChatMemory)` ignores its argument. Move the condition out of the chain, or start from `Optional.ofNullable(memory)`.
    - `LoopDispatch` is a private record used as a holder for one field. Two static methods taking `(context, request)` would read more directly. `toToolServiceResult` also reassigns its local `intermediate`.
    - `ResumeSetup.chatRequest()` looks like a record accessor but builds a new `ChatRequest` on every call, and each resume calls it twice. Name it `buildChatRequest()` or compute it once.
    - The `previousResult` parameter of `wrap` and `wrapAsync` isn't `@Nullable`, though the streaming call sites pass `null`. Neither Javadoc mentions the parameter or the fallback.

    - Decided by the user on 2026-12-16: **fix all four.**
      - `userMessageForModel(..)`: start the chain from `Optional.ofNullable(memory)`, or use an `if` that returns `Optional.empty()`, so no `filter` ignores its argument.
      - Replace `LoopDispatch` with private static `runSync(context, request)`, `runAsync(context, request)` and `toToolServiceResult(request, result)`. Trim the resumed intermediate responses in a helper instead of reassigning the local.
      - Rename `ResumeSetup.chatRequest()` to `buildChatRequest()` and call it once in each resume path.
      - Mark `previousResult` `@Nullable` on `wrap` and `wrapAsync`, and add the Javadoc sentence: "Reuses the runner state of `previousResult` when it has any. Otherwise it starts from `toolServiceContext`."

25. **Test smells (nit, the first bullet needs a decision).**
    - Fluent chains are split into statements, probably to keep Spotless from joining short chains. Examples:
      - `var weatherBuilder = original.toBuilder(); weatherBuilder.toolSource(..); var weather = weatherBuilder.build();`
      - `searchToolSpecification()`
      - `var response = ChatResponse.builder(); response.aiMessage(CALL);`
      - `var runner = ToolLoopRunner.instance(); return runner.run(request);`
      - `var run = runner.run(request); var result = run.join();`
      - `var pending = ...; return pending.join();`
      The rule asks for one operation per line, not for avoiding chains. Decide whether to write normal chains and accept Spotless joining the short ones (only new files are formatted), or keep the workaround.
    - `late_cross_agent_registration_defers_undo_and_waits_for_each_action_in_reverse_order`: the reverse order comes from the test's own `ArrayDeque.push`. The code under test contributes the deferred registration and the wait on each compensation future. Rename it, for example `..._defers_undo_and_waits_for_each_compensation_future`, or say so in the existing comment.
    - `resume_checks_the_prepared_source_and_refreshes_providers_only_after_the_approved_call` reuses one builder for two requests, against the builder's "fresh builder for each invocation" Javadoc. It also tests two scenarios, so split it.
    - `AiServiceToolLoopDispatchTest` sets `requireApprovalForAll()` in `@BeforeEach` for every test, and two tests depend on it implicitly. Set it in the tests that need it.
    - `blocking_tool_and_follow_up_run_on_the_calling_thread...` collects threads in a plain `ArrayList`. Use `CopyOnWriteArrayList`, so that a wrong-thread regression fails the assertion instead of racing.
    - `prepared_tools_can_be_copied_for_a_first_response_or_resume_only` asserts inside a `for` loop. Use `assertThat(List.of(firstRound, resume)).allSatisfy(..)`.

    - Decided by the user on 2026-12-16 for the other five bullets: **fix all five.**
      - Rename `late_cross_agent_registration_defers_undo_and_waits_for_each_action_in_reverse_order` to `late_cross_agent_registration_defers_undo_and_waits_for_each_compensation_future`, and extend its comment to say the test supplies the reverse order.
      - Split `resume_checks_the_prepared_source_and_refreshes_providers_only_after_the_approved_call` into `a_resume_with_prepared_tools_fails_when_the_approved_source_changed` and `a_resume_with_prepared_tools_refreshes_providers_only_after_the_approved_call`, each with its own builder.
      - Move `requireApprovalForAll()` from `@BeforeEach` in `AiServiceToolLoopDispatchTest` to `assistantRequiringApproval()` and `suspends_unknown_calls_with_review_inputs_even_without_tools`.
      - Use a `CopyOnWriteArrayList` for the threads in `blocking_tool_and_follow_up_run_on_the_calling_thread_with_sync_only_dependencies`.
      - Replace the `for` loop in `prepared_tools_can_be_copied_for_a_first_response_or_resume_only` with `assertThat(List.of(firstRound, resume)).allSatisfy(..)`.

### Decisions

- Finding 15: **(a)** (decided 2026-12-16).
- Finding 16: **(a)** (decided 2026-12-16).
- Finding 17: **(a)** (decided 2026-12-16). It reverses the PLAN.md Builder construction row for copies. Update the row when Task 04 is reopened.
- Finding 18: **fix as recommended** (decided 2026-12-16).
- Finding 19: **A** (decided 2026-12-16).
- Finding 20: **(a)** (decided 2026-12-16).
- Finding 21: **(a)** (decided 2026-12-16).
- Finding 22: **fix as recommended** (decided 2026-12-16). These are Task 05 bullets. Add them to the Task 05 file when Task 04 is reopened.

- Finding 23: **bookkeeping, done** (2026-12-16). No code change.

Plan bookkeeping for the decided findings was done on 2026-12-16:
- Task 04 is reopened: unchecked in PLAN.md, the Outcome heading says "reopened 2026-12-16", and the task file has a bullet and a Done-when item for findings 15–21.
- The PLAN.md Builder construction row is revised (finding 17).
- The "Temporary ToolService methods" PR note covers findings 16–18.
- The Task 04 bullet and the Build strategy row describe core's static resolution (finding 19).
- The Task 06 #3162 bullet covers the resolver and the search strategy (findings 19 and 21).
- Task 05 has the bullets and Done-when items from finding 22.

- Finding 24: **fix all four** (decided 2026-12-16).

- Finding 25, first bullet: **(a)** (decided 2026-12-16).

- Finding 25, other five bullets: **fix all five** (decided 2026-12-16).

All second-review findings are decided.

## Third review (2026-12-16)

### What was checked

The uncommitted Task 04 work after findings 15–25: every "What to do" bullet and Done-when item in the task file, the PLAN.md rows touched by Task 04 (Builder construction, Overridden ToolService loop methods), the Outcome and its internals table, the PR notes, the Task 03c, 03g, 05 and 06 edits, `tool-approval.md`, and every changed or new main and test file (31 changed, 3 new).

- **Findings 15–25 are implemented as decided.** `build()` rejects providers with prepared tools, and all four bridge messages name the deprecated `ToolService` bridge. `loopRequest` is gone. Runner-result copies keep `ToolLoopContexts`, with the decorator reprompt and immediate-return tests in blocking and future. The runner, config and tutorial text say when to set each field. `resolveStaticTools` returns a list without `forEach`. `withPreparedTools` checks `context`. `ToolService.toolSearchStrategy` is gone, and `ToolSearchService.strategy()` feeds the config. `LoopDispatch` is replaced by static methods, and `buildChatRequest()` runs once per resume path. `previousResult` is `@Nullable`. The test smells from finding 25 are fixed, and no statement-style chain workaround is left in the changed tests.
- **No public or protected member was removed** (`git diff` shows no removed `public`/`protected` declaration). No changed line is over 120 characters.
- **Tests.** A focused offline run (`-pl langchain4j -am`, loop, policy, service dispatch and execution, compensation, guardrail, round-limit and RAG memory suites) passed: 4,930 tests in 249 classes, 76 skipped, 0 failures, inside the sandbox. `CrossAgentCompensationTest` (agentic module), the whole module, doclint and Spotless weren't rerun.
- **Branch.** 16 ahead of and 0 behind `upstream/main`, 0/0 with the fork.
- **Probe.** A scratchpad program (not in the repo) confirmed finding 26: a search strategy set on `ToolService` after `build()` still applies to blocking calls, and a `toolLoopConfig` replaced with another tool guardrail service makes a guardrail reprompt that calls a tool fail with `IllegalArgumentException`.

No blocking correctness bug in the default configuration. Findings 26 and 27 need decisions. The rest are smells and nits.

### New findings

26. **Two settings documented as captured at `build()` stay live for blocking and future, and replacing one of them breaks reprompts (medium, needs a decision).**
    - The `AiServiceContext.toolLoopConfig` and `ToolService.createToolLoopConfig` Javadoc, `tool-approval.md` and the "Temporary ToolService methods" PR note list the tool search strategy and the tool guardrail service among the settings captured at `build()`. They say to replace `toolLoopConfig` after `build()` to change them.
    - Bridge requests don't use the config's copies. `createContext` adjusts the first round with the live `ToolService.toolSearchService` and binds tools to the live `toolGuardrailService`. The prepared context carries that service, and `requestFromFirstResponse` passes the live search service. The runner reuses both (`suppliedTools.map(InitialTools::search)`, and `withOwnGuardrailService` only fills a context that has none).
    - Probe 1: `context.toolService.toolSearchStrategy(..)` after `build()`. `toolLoopConfig.toolSearchStrategy()` is empty, yet the first and the follow-up request both carry the search tool.
    - Probe 2: `context.toolLoopConfig = context.toolLoopConfig.toBuilder().toolGuardrailService(other).build()` after `build()`. The main loop keeps the old service because the prepared context carries it. A guardrail reprompt that calls a tool fails in `ToolLoopRequest.build()` with "reusingToolsOf requires the same tool guardrail service instance as the run it reuses", because the copied request has the replaced config and the reused initial tools have the old service.
    - Options:
      - (a) Recommended: correct the four texts. Until #3162, blocking and future calls take tool search and the tool guardrail service from the `ToolService` on every call, through the tools it prepares. Change them on the service, or rebuild. A replaced `toolLoopConfig` must keep the `ToolService`'s guardrail service. Add a `AiServiceToolLoopDispatchTest` case that pins the live search strategy, next to the policy snapshot test.
      - (b) (a)'s texts, plus a code fix: `requestFromFirstResponse` uses a config whose guardrail service is the prepared context's when they differ (a per-call `toBuilder()` only in that case). Reprompts then never fail, but a replaced guardrail service is still ignored silently.
      - (c) Make the snapshot real: `DefaultAiServices` prepares the context with the config's guardrail service and search strategy. This changes the `createContext` inputs for a temporary bridge. Not recommended.
    - Revised (a) after the user's correction on #3162 (finding 34): the texts say "while the deprecated `ToolService` loop methods remain", not "until #3162". That can last several releases, which makes (b) a little stronger, but the recommendation stays (a).
    - Decided by the user on 2026-12-16: **revised (a).**
      - The `AiServiceContext.toolLoopConfig` and `ToolService.createToolLoopConfig` Javadoc drop the tool search strategy and the tool guardrail service from the settings captured at `build()`. They say that while the deprecated `ToolService` loop methods remain, blocking and future calls take tool search and the tool guardrail service from the `ToolService` on every call, through the tools it prepares, so change them on the service. A replacement `toolLoopConfig` must keep the service's tool guardrail service.
      - `tool-approval.md` says the same. No #3162 link (finding 34).
      - The "Temporary ToolService methods" PR note says the same (done in plan bookkeeping).
      - Test in `AiServiceToolLoopDispatchTest`, next to `a_blocking_call_uses_the_policy_from_build_and_the_latest_before_execution_callback`: a search strategy set on `context.toolService` after `build()` is offered on the first and the follow-up request of a blocking call, while `toolLoopConfig.toolSearchStrategy()` stays empty. Chain the assertions.
      - No production code change.

27. **Resume overrides now run before the claim and receive the stored, still-marked values (low-medium, needs a decision).**
    - Before Task 04, core called `resumeInferenceAndToolsLoop(Async)` after `startResume` had claimed the suspension and taken it off memory. It passed `start.suspendedAiMessage()` and `start.messages()`, the unmarked reply and conversation.
    - Now `resumeSetup` passes the reply returned by `suspendedReplyAnsweredBy` and the history it read, both still marked, and the claim happens inside `super`. An override that reads `suspendedAiMessage` or `messages`, or that does its own work before or instead of calling `super`, sees different values and a memory that still holds the suspension.
    - The PR note and the Javadoc say only that these arguments "remain for signature compatibility". The "resume order" PR note covers the started event, not the override contract.
    - Options:
      - (a) Recommended: record it. Add a sentence to both resume methods' Javadoc ("Core calls this method before the suspension is claimed. `suspendedAiMessage` and `messages` are the stored values, still marked. The runner claims the suspension and removes the mark.") and a line under "Temporary ToolService methods".
      - (b) Pass `ToolApprovalMarker.withoutMark(messages)` and its last `AiMessage` so that the values match the old ones. Keep the marked history in `ResumeSetup` for `buildChatRequest()`. The claim timing still differs, so (a)'s note is still needed.
    - Decided by the user on 2026-12-16: **(a).**
      - Add to the Javadoc of `resumeInferenceAndToolsLoop` and `resumeInferenceAndToolsLoopAsync`: "Core calls this method before the suspension is claimed. `suspendedAiMessage` and `messages` are the stored values, still marked. The runner claims the suspension and removes the mark."
      - Add the matching line under "Temporary ToolService methods" in the PR notes (done in plan bookkeeping).
      - No code change and no new test.

28. **`Optional` fields in the result builders (low, smell).**
    - The three `ToolLoopResult` builders declare `Optional<ToolLoopContexts> toolLoopContexts = Optional.empty();`. The package replaced `Optional` fields before (03e finding 27, 03f finding 20 for `Run.search`).
    - Fix: `@Nullable ToolLoopContexts toolLoopContexts`, set with `ToolLoopContexts.of(source).orElse(null)`, and wrap it with `Optional.ofNullable(..)` in each public `build()`.
    - Also mark `ToolServiceResult.Builder.repromptSource` `@Nullable`, as the class field already is.
    - Decided by the user on 2026-12-16: **fix.** In each of the three builders, declare `@Nullable ToolLoopContexts toolLoopContexts;`, set it with `ToolLoopContexts.of(source).orElse(null)` in the copy constructor, and pass `Optional.ofNullable(toolLoopContexts)` from each public `build()`. The package-private `build(InitialTools, ToolServiceContext)` and the record components stay. Add `@Nullable` to `ToolServiceResult.Builder.repromptSource`. No new test.

29. **Public Javadoc names the internal "prepared tools" concept (nit).**
    - `ToolLoopRequest.staticToolResolver()` says "empty when tools are already prepared or reused". `dynamicToolProviders()` says "empty when tools are already prepared or reused. In those cases the runner refreshes the providers of the supplied tools". The experimental API has no "prepared tools", which is why finding 16 reworded the `build()` messages.
    - Fix: say "for requests from the deprecated ToolService bridge", as the `dynamicToolProviders(..)` setter already does.
    - `ToolServiceResult.repromptRequest` Javadoc says "Starts a fresh tool loop", but the method only builds a request. Say "Builds the request for a guardrail reprompt that reuses the original invocation's tools".
    - Decided by the user on 2026-12-16: **fix with this wording.**
      - `staticToolResolver()`: "Returns the resolver for this run. Empty when reusing tools or for a request from the deprecated ToolService bridge, which carries its own tools."
      - `dynamicToolProviders()`: "Returns the dynamic providers supplied separately. Empty when reusing tools or for a request from the deprecated ToolService bridge. In those cases the runner refreshes the providers of the reused or bridge tools between rounds."
      - `ToolServiceResult.repromptRequest`: "Builds the request for a guardrail reprompt that reuses the original invocation's tools. Results built by older integrations have no runner state to reuse."

30. **Method names that no longer describe what the methods do (nit).**
    - `ToolService.requestFromFirstResponse` also builds both resume requests and the streaming reprompt fallback. Finding 15 kept this one method, but not the name. Suggest `requestWithPreparedTools` (IntelliJ rename). Update the internals table and the Task 05 and 06 text. Earlier review text keeps the old name.
    - `DefaultAiServices.resumeToolLoopAsync` dispatches the resume and then turns the result into the method's return value. `dispatchResumeToolLoopAsync` is the method that only dispatches. Suggest `resumeAndProcessResultAsync`.
    - Both methods are new in the uncommitted Task 04 work (neither is on `upstream/main` or in a branch commit), so the rename has no compatibility cost.
    - Decided by the user on 2026-12-16: **rename as suggested.** Use IntelliJ's rename: `ToolService.requestFromFirstResponse` → `requestWithPreparedTools`, `DefaultAiServices.resumeToolLoopAsync` → `resumeAndProcessResultAsync`. The implementing session updates the Task 04 Outcome paragraph and internals table. The PLAN.md Overridden ToolService loop methods row and the Task 05 and 06 bullets already use the new name (plan bookkeeping). Earlier review sections keep the old names.

31. **Style in new and changed main code (nit).**
    - `ToolLoopRequest.Builder.build()`: `final var source = "A request from the deprecated ToolService bridge carries its tools and ";` is the only `final` local in the service packages. `source` reads like a tool source, and the messages are built with `+`. Suggest `var bridgeMessage = "A request from the deprecated ToolService bridge carries its tools and %s";` with `bridgeMessage.formatted("requires firstResponse or resume")` and so on.
    - `DefaultAiServices.resumeAsync`: `var read = chatMemory.messagesAsync(); return read.thenCompose(..)` keeps a single-use local only for the comment (the finding 25 rule), and the lambda returns early from an `if` with no `else`. Write `return chatMemory.messagesAsync().thenCompose(..)` with the comment above it, and use `if`/`else` with a direct return in each branch.
    - `ToolService.resolveStaticTools`: the `if (toolProviders.isEmpty()) return ..;` guard returns early. Use `if`/`else` with direct returns. `List.copyOf(Stream.concat(..).toList())` copies twice. `.collect(Collectors.toUnmodifiableList())` also rejects `null` elements, in one pass.
    - Hand-wrapped argument lists in `DefaultAiServices`: the `resumeSetup(..)` calls in `invokeResume` and `resumeAsync` and both `checkedStreamingResumeSetup(..)` calls split their arguments over two continuation lines. The file follows palantir's layout, with all arguments on one continuation line or one per line. Use one per line.
    - `ToolApprovalOutputGuardrailsTest.a_reprompt_after_approval_offers_and_reuses_the_tools_resolved_for_the_resume`: `assertThat(retry.parameters()\n.toolSpecifications())` is an odd wrap. `assertThat(retry.toolSpecifications())` says the same.
    - Decided by the user on 2026-12-16: **fix all five** as described: the `bridgeMessage` template with `formatted(..)` (no `final`); `chatMemory.messagesAsync().thenCompose(..)` with the comment above it and `if`/`else` direct returns in `resumeAsync`; `if`/`else` direct returns and `Collectors.toUnmodifiableList()` in `resolveStaticTools`; one argument per line in the four `resumeSetup`/`checkedStreamingResumeSetup` calls; `assertThat(retry.toolSpecifications())`. No new tests.

32. **Unlisted import reordering in two existing files (nit).** `ToolService` moves about ten imports that the change doesn't add or remove (`ToolCallDecidedEvent`, `ToolCallEscalatedEvent`, `ToolGuardrailStage`, `ToolGuardrailService`, `ToolKey`, `Collectors`, `IntStream`, `DecidedToolCall`, `ToolCallWithStatus`, `ToolApprovalStateException`). `ToolAwareRepromptExecutor` moves `UnsupportedFeatureException` and `ChatExchange`. Spotless doesn't format these upstream files, so the moves are only diff noise (03e finding 36 precedent). Fix: restore the original positions and keep only the added and removed imports, or list the reordering in the Outcome.
    - Decided by the user on 2026-12-16: **(a).** Restore the original import positions in `ToolService` and `ToolAwareRepromptExecutor`. Keep only the real additions and removals, with each addition where IntelliJ would insert it into the existing order. Check with `git diff upstream/main` that the import hunks contain only additions and removals. No test.

33. **Test smells (nit).**
    - `ToolLoopCancellationTest.canceling_during_approval_stops_the_run_and_cancels_the_pending_approver_future` branches on `profile != ToolLoopExecutionProfile.sync()`. Its approver cancels from `decide` for `sync()` and holds a future for the asynchronous profiles, so it tests two scenarios (03e precedent for profile-branching tests). Split it into a `sync()` test and an asynchronous-profiles test, or skip `sync()` with an assumption and test it separately.
    - `AiServiceToolLoopDispatchTest.reprompt_reuses_tools_and_cancellation_but_leaves_retrieved_content_out_of_memory` makes twelve separate `assertThat` calls, seven of them on `reprompt`. Chain them on one `assertThat(reprompt)` with `returns(..)` and `satisfies(..)`. `assertFirstResponseStart`, `assertResumeStart` and `suspends_unknown_calls_with_review_inputs_even_without_tools` each follow a `singleElement()` chain with another `assertThat(requests.get(..)..)`. Fold it into the chain.
    - `ToolApprovalCancellationTest` imports `ToolApprovalChatMemoryReadTest.ChatMemoryWithReplaceableRead` from another test class. If more tests need it, move it to `ToolApprovalHarness`. Optional.
    - Decided by the user on 2026-12-16:
      - Bullet 1: **fix without the `if`.** After the response, always call `cancellation.cancel(true)`. Expect `events` to be `List.of("approver")` for the asynchronous profiles and empty for `sync()`, and `approval.isCancelled()` to be `true` for the asynchronous profiles and `false` for `sync()`, chosen with ternaries as in `ToolLoopExecutionTest`. `assertRunCanceled(result)` and the empty model requests stay shared.
      - Bullet 2: **fix.** Chain the seven `reprompt` assertions on one `assertThat(reprompt)`. Fold the trailing `assertThat(requests.get(..)..)` into the `singleElement()` chains in `assertFirstResponseStart`, `assertResumeStart` and `suspends_unknown_calls_with_review_inputs_even_without_tools`.
      - Bullet 3: **no action.** Move the fixture to `ToolApprovalHarness` only if a third class needs it.

34. **Public code and docs reference Quarkus LangChain4j #3162 (raised by the user, decided).**
    - Three places from #7218 link the downstream issue:
      - `AiServiceContext.toolLoopRunner` Javadoc ("Until #3162, blocking and future requests carry the tools the service prepared").
      - `ToolService.executeInferenceAndToolsLoop(.., Function)` Javadoc ("The bridge will be removed once frameworks have migrated (Quarkus LangChain4j #3162)").
      - `tool-approval.md` ("They remain available while [frameworks migrate to the runner](…/issues/3162)").
    - Closing #3162 changes nothing in this repository. Removing the deprecated methods is a separate, later LangChain4j change. "Until #3162" therefore misstates the lifetime.
    - The two links in `tool-guardrails.md` come from upstream, not from #7218, and stay.
    - Decided by the user on 2026-12-16: **nothing public from #7218 references #3162.** That covers code, Javadoc and user docs. Plans may keep it.
      - `AiServiceContext.toolLoopRunner`: "While the deprecated `ToolService` loop methods remain, blocking and future requests carry the tools the service prepared."
      - `executeInferenceAndToolsLoop(.., Function)`: "These methods are a temporary bridge and will be removed once frameworks have moved to `ToolLoopRunner`." No link.
      - `tool-approval.md`: "They remain available while frameworks migrate to the runner." No link.
      - New text from findings 26 and 27 follows the same rule.
      - Extended by the user on 2026-12-16: the PR body doesn't reference or link #3162 either. The PR notes no longer mention it, and the Task 06 Done-when item says not to (plan bookkeeping).
      - The PLAN.md Task 01 decision 1 ("Temporary adapters"), the Task 04 how-to-adapt bullet and the Task 06 temporary-adapters bullet no longer ask for a #3162 link. Earlier review text that quotes "until #3162" is superseded.

### Bookkeeping done (2026-12-16)

- Task 05 has a new bullet: once the publisher runs through the runner, collapse the `COMPLETABLE_FUTURE`/`REACTIVE` branches in the two `AiServiceToolCompensationTest` cancellation tests that Task 04 added, and extend the "Memory after a canceled future" PR note to the publisher.

### Decisions

- Finding 26: **revised (a)** (decided 2026-12-16).
- Finding 27: **(a)** (decided 2026-12-16).
- Finding 28: **fix** (decided 2026-12-16).
- Finding 29: **fix with the suggested wording** (decided 2026-12-16).
- Finding 30: **rename as suggested** (decided 2026-12-16).
- Finding 31: **fix all five** (decided 2026-12-16).
- Finding 32: **(a)** (decided 2026-12-16).
- Finding 33: **fix bullets 1 and 2, no action on 3** (decided 2026-12-16).
- Finding 34: **no #3162 in public code or docs** (decided 2026-12-16).

Task 04 is reopened (2026-12-16): unchecked in PLAN.md, the Outcome heading says "reopened 2026-12-16", and the task file has a bullet and a Done-when item for the third-review findings.

All third-review findings are decided. Next: implement 26–34 in a separate session, uncommitted.

## Fourth review (2026-12-16)

### What was checked

The uncommitted Task 04 work after findings 26–34: every "What to do" bullet and Done-when item in the task file, the Task 04 Outcome, its internals table and the PR notes, `tool-approval.md` (and `tool-guardrails.md` for stale loop text), and every changed or new main and test file. IntelliJ inspections ran on the seven changed main files. A usage comparison against HEAD looked for public `ToolService` members left without a main-code caller.

- **Findings 26–34 are implemented as decided.** The config Javadoc and the tutorial separate the settings captured at `build()` from the live search and guardrail service. `a_blocking_call_offers_the_search_strategy_installed_after_build_in_both_rounds` pins the live strategy. Both resume methods have the claim-order sentence. The result builders use `@Nullable` fields. The Javadoc wording from finding 29 is in place. Both renames are done. The five style fixes are in. The import hunks in `ToolService` and `ToolAwareRepromptExecutor` contain only real additions and removals against `upstream/main`. The cancellation test has no profile `if`. The dispatch assertions are chained. Nothing under `langchain4j/src` or in the changed docs references #3162.
- **Behavior.** I traced the bridge requests (`requestWithPreparedTools`), the runner's supplied-tools path for first responses and resumes, the reprompt copy (`ToolServiceResult.repromptRequest`) and the fallback, `runToolLoopSync`, `toToolServiceResult`, and the async resume pre-check. I found no new correctness bug in blocking or future.
- **Tests.** An offline focused run (`-pl langchain4j -am`: `AiServiceToolLoop*`, `ToolLoop*`, `ToolApproval*`, `OutputGuardrailChatRequestTest`, `AiServiceToolCompensationTest`, `AiServiceRoundTripLimitTest`, `ImmediateReturnWithReplacedToolServiceTest`, `AiServicesRagChatMemoryBehaviorTest`, `ToolAwareRepromptExecutorTest`) passed: 1,579 tests in 61 classes, 0 failures, 0 errors.
- **Branch.** 16 ahead of and 0 behind `upstream/main`, 0/0 with the fork.

Finding 35 needs a decision. The rest are nits.

### New findings

35. **The approval-without-tools context change already reaches `TokenStream` and the publisher (low-medium, needs a decision).**
    - Task 04 added `&& !isToolApprovalEnabled()` to `hasNoTools` in `ToolService.createContextForLoop`. Every `DefaultAiServices` style builds its context through `context.toolService.createContext(..)`, including the publisher (`reactiveToolServiceContext`) and `TokenStream`. With approval enabled and no tools or providers, the legacy streaming loops now get a regular context instead of `ToolServiceContext.Empty`. `withMethodKey` and `withReviewInput` now apply, `recordCallsOfTheTurn` tracks calls, and an unknown call that needs approval suspends instead of throwing the old `IllegalStateException`.
    - This is the approved behavior change ([Approval without registered tools](PLAN.md#approval-without-registered-tools), "Tasks 04 and 05"). But it lands for streaming in Task 04 through the legacy streaming code, not through the runner. No streaming test covers it: the 4-case `suspends_unknown_calls_with_review_inputs_even_without_tools` runs only blocking and future. The Task 04 Outcome doesn't mention it, and Task 05's bullet reads as if streaming still has the old behavior.
    - The runner alone wouldn't need it: `DefaultToolLoopRunner.initializeTools` already turns an `Empty` context into a regular one when approval is enabled. Core's `createContext` needs it because the bridge copies the method key, review inputs and guardrail parameters from the prepared context.
    - Options:
      - (a) Recommended: test it now. Add a `TokenStream` and a publisher case (no providers, and a provider that returns no tools) that suspends with the method key and review inputs, for example through `ToolApprovalHarness` streaming modes. Record in the Task 04 Outcome that the change already applies to the legacy streaming loops. Change the Task 05 bullet to "keep" the behavior through the runner.
      - (b) Record it in the Outcome and in Task 05 only, and let Task 05's tests cover streaming. The commit then ships an untested behavior change for two styles until Task 05.
      - (c) Keep `Empty` for streaming until Task 05 (for example, a bridge-only flag on `createContext`). Not recommended: it adds a temporary parameter to a public method to delay an approved change.

36. **`removeSuspension` takes an `Optional` parameter whose emptiness signals the other tool source (nit).**
    - `DefaultToolLoopRunner.resumeLoop` passes `request.staticToolResolver().map(this::resolveStaticTools)`, and `removeSuspension(.., Optional<List<AiServiceTool>> resolved, ..)` calls `resolved.orElseThrow()` only when `request.preparedTools()` is empty. The two inputs are coupled through `build()`'s rules, not through the code. IntelliJ flags the `Optional` parameter. The package replaced `Optional` fields for the same reason (03e finding 27, 03f finding 20, Task 04 finding 28).
    - Fix: pass `@Nullable List<AiServiceTool> resolved` (`request.staticToolResolver().map(this::resolveStaticTools).orElse(null)`), or decide the tool source once in `resumeLoop` as a `Function<List<ChatMessage>, InitialTools>` (the prepared tools, or `messages -> buildInitialTools(resolved, messages)`), so `removeSuspension` just applies it.

37. **Two `repromptRequest` methods with different jobs (nit).** `ToolServiceResult.repromptRequest(response, messages)` builds the reuse request and returns `Optional`. The private `ToolAwareRepromptExecutor.repromptRequest(previousResult, response, messages, fallback)` chooses between that and the fallback. The method-naming rule asks to make the difference visible at the call site. Fix: rename the private one, for example `reusingOrFallbackRepromptRequest(..)`.

38. **Inlined rollback text in `AiServiceToolCompensationTest` (nit).** The first changed cancellation test inlines `"Tool 'reserve' was executed successfully but was rolled back" + " because the invocation was cancelled"`. The second uses the existing `CREDIT_ROLLED_BACK_ON_CANCELLATION` constant. Fix: add a `RESERVE_ROLLED_BACK_ON_CANCELLATION` constant next to it. Task 05 collapses both branches later, so the constant also keeps that change small.

### Bookkeeping done (2026-12-16)

- Task 06's removal bullet now lists the five-argument `ToolService.persistToolResultsAndResolveMessages` overload. Since the deleted `AsyncToolLoop` it has no main-code caller (IntelliJ: "never used"). The six-argument overload is still used by streaming.

### Decisions

- Finding 35: **(a)** (decided 2026-12-16).
  - Add a `TokenStream` and a publisher test, each with no providers and with a provider that returns no tools: an unknown call that needs approval suspends, and the suspension carries the method key and the review inputs. Use the `ToolApprovalHarness` streaming modes where they fit.
  - Record in the Task 04 Outcome that the change already applies to the legacy streaming loops through `ToolService.createContextForLoop`.
  - Task 05's bullet says to keep the behavior through the runner (plan bookkeeping, done).
- Finding 36: **decide the tool source once in `resumeLoop`** (decided 2026-12-16). `resumeLoop` picks the source a single time: the prepared tools, or `messages -> buildInitialTools(resolved, messages)` with the resolver called under the claim on the caller's thread, as now. It passes the choice (for example a `Function<List<ChatMessage>, InitialTools>`) to `removeSuspension`, which applies it. No `Optional` parameter. No new test, because the existing resume tests cover both sources.
- Finding 37: **rename the private method** (decided 2026-12-16). Rename `ToolAwareRepromptExecutor.repromptRequest` with IntelliJ, for example to `reusingOrFallbackRepromptRequest`. `ToolServiceResult.repromptRequest` keeps its name.
- Finding 38: **add a matching constant** (decided 2026-12-16). Add `RESERVE_ROLLED_BACK_ON_CANCELLATION` next to `CREDIT_ROLLED_BACK_ON_CANCELLATION` in `AiServiceToolCompensationTest`, and use it in place of the inlined text.

Task 04 is reopened (2026-12-16): unchecked in PLAN.md, the Outcome heading says "reopened 2026-12-16", and the task file has a bullet and a Done-when item for the fourth-review findings.

All fourth-review findings are decided. Next: implement 35–38 in a separate session, uncommitted.

## Fifth review (2026-12-16)

### What was checked

The uncommitted Task 04 work after findings 35–38: every "What to do" bullet and Done-when item in the task file, the Task 04 Outcome, its internals table and the PR notes, the Task 05 and 06 edits, `tool-approval.md`, and every changed or new main and test file. I compared the removed `toolsLoop`/`AsyncToolLoop` code and the old `createContextFromStaticToolsAndProviders` with their replacements. IntelliJ inspections ran on the nine changed main files.

- **Findings 35–38 are implemented as decided.** Four streaming cases in `ToolApprovalRetrievalTest` cover approval without tools for `TokenStream` and the publisher, and the Outcome records that the change already applies to the legacy streaming loops. `resumeLoop` picks the tool source once and `removeSuspension` takes a `Function`, with no `Optional` parameter. The private helper is `reusingOrFallbackRepromptRequest`. `RESERVE_ROLLED_BACK_ON_CANCELLATION` replaces the inlined text.
- **Behavior.** I traced the bridge requests, prepared-tools rules, both resume paths (pre-check, setup, claim inside the runner), the reprompt copy and fallback, cancellation into the model call (`asyncModelInvoker`, since the runner never cancels the invoker's future) and into the decision future, `toToolServiceResult`, and static resolution from `guardedTools` (kept in step with the specification and executor maps, including immediate-return and `@CompensateFor` updates). I found no correctness bug.
- **Tests.** An offline focused run (`-pl langchain4j -am`: `AiServiceToolLoop*`, `ToolLoop*`, `ToolApproval*`, `OutputGuardrailChatRequestTest`, `AiServiceToolCompensationTest`, `AiServiceRoundTripLimitTest`, `ImmediateReturnWithReplacedToolServiceTest`, `AiServicesRagChatMemoryBehaviorTest`, `ToolAwareRepromptExecutorTest`, `FrameworkWholeLoopDelegationTest`, `ToolCompensationRollbackLoggingTest`, `AiServicesAsyncTest`) passed: 1,635 tests, 0 failures, 0 errors. The whole module, `CrossAgentCompensationTest` and doclint weren't rerun.
- **Formatting.** Spotless check is clean on the 46 new files. No added main line is over 120 characters. `git diff --check` is clean.
- **IntelliJ.** The only warnings on Task 04 lines are finding 39's self-link and the `toList()` suggestion in finding 43. The rest predate the branch or follow an earlier decision (`Optional<ToolLoopContexts>` record components).
- **Branch.** 16 ahead of and 0 behind `upstream/main` (`8cbf85452`), 0/0 with the fork.

No finding needs a design decision. Finding 39 has two options; the rest are nits.

### New findings

39. **`AiServiceContext.toolLoopConfig` Javadoc links to itself and duplicates `createToolLoopConfig` (nit, small choice).**
    - The field's own Javadoc says "Each `build()` sets {@link AiServiceContext#toolLoopConfig}" and then "When that field is `null`". IntelliJ flags "Javadoc pointing to itself" (`AiServiceContext.java` near line 67).
    - `ToolService.createToolLoopConfig` (line 1391) repeats the same twelve sentences word for word. It also describes what happens "at `build()`", although the method only reads the current settings. `build()` is the caller. Two copies of the captured-settings list will drift. Findings 4, 18 and 26 each had to edit both.
    - Options:
      - (a) Recommended: the field keeps the full text, with "this field" in place of the self-link and "that field". `createToolLoopConfig` says "Creates a configuration from the current settings. `build()` stores it in {@link AiServiceContext#toolLoopConfig}, which describes the captured and live settings."
      - (b) Keep both texts and fix only the self-reference.

40. **`userMessageForModel` returns early from a guard clause (nit).** `ToolService.userMessageForModel` (line 1688) has `if (..) { return Optional.empty(); }` followed by a second `return`, with no `else`. Finding 31 fixed the same shape in `resolveStaticTools` and `resumeAsync`. Fix: put the second return in an `else`.

41. **`executeSequentially` Javadoc misses the cancellation stop (nit).** Line 3994. The loop also stops when the round is canceled, but the Javadoc says only "up to the first one that fails". The `break` in the `catch` replaced the old `(error == null)` loop condition, and the comment explains it. Fix: add "or until the round is canceled" to the Javadoc. Keep the `break`: a failure flag would bring back the mutable local that the change removed.

42. **`runSync`/`runAsync` sit next to `runToolLoopSync` with the same parameters (nit, naming).** The private `runSync(context, request)` (line 1731) runs the loop and converts the result to a `ToolServiceResult`. The public `runToolLoopSync(context, request)` runs it and returns the `ToolLoopResult`. At the call site, nothing says which one converts. Fix: rename the private pair, for example `runForToolServiceResult` and `runForToolServiceResultAsync` (IntelliJ rename).

43. **Annotation and Javadoc nits on the new `ToolService` members (nit).**
    - `runToolLoopSync` carries a member `@Internal`, as do the file's other recent public internals (`createContextForLoop`, `toolSearchService(..)`). `createToolLoopConfig` and `requestWithPreparedTools` don't. Add it to both.
    - `requestWithPreparedTools` Javadoc says "Starts a request", but the method returns a builder. Suggest "Creates a request builder with the tools prepared for a first response or resume."
    - `resolveStaticTools` uses `Collectors.toUnmodifiableList()` (line 1364) on purpose, because it rejects `null` elements (finding 31). IntelliJ suggests `toList()`, which accepts them. Add a short comment so nobody applies the quick fix.

44. **`resumeLoop` picks the tool source through a type witness and a curried lambda (nit).** `DefaultToolLoopRunner` line 242: `.<Function<List<ChatMessage>, InitialTools>>map(prepared -> ignored -> prepared)`. It works, but it's the densest line in the runner. Fix: two small named methods, for example `request.preparedTools().map(this::usePreparedTools).orElseGet(this::resolveStaticToolsUnderClaim)`, where each returns the `Function`. The resolver's comment moves into the second method. No behavior change.

45. **Compound ternary condition isn't parenthesized (nit, style rule).** `ToolLoopRequest.Builder.effectiveStaticToolResolver` (line 584): `return (reusingToolsOf == null) && (preparedTools == null) ? .. : ..;`. The rule wraps a ternary condition that contains comparisons. Fix: `((reusingToolsOf == null) && (preparedTools == null)) ? ..`.

46. **Test nits (nit).**
    - Boolean test parameters don't read as questions: `async` and `emptyProvider` in `AiServiceToolLoopDispatchTest` (six tests and the `chat(assistant, async)` helper). The streaming sibling in `ToolApprovalRetrievalTest` uses `hasEmptyProvider`, and `ToolLoopCancellationTest` uses `isAsync`. Rename them to `isAsync` and `hasEmptyProvider`.
    - `a_resume_override_can_supply_the_approved_tool_missing_from_the_provider` makes two `assertThat` calls on `result`. Chain them: `assertThat(result).returns("Found it", Result::content).extracting(Result::toolExecutions, list(ToolExecution.class)).singleElement()..`.

47. **The tutorial points to an internal field without saying how to reach it (nit, docs).** `tool-approval.md` (line 2181) tells readers to decorate `AiServiceContext.toolLoopRunner`. Two paragraphs later it flags `ToolService` as `@Internal`, but `AiServiceContext` is internal too. The tutorial doesn't say how an application gets a context, which is `AiServices.builder(AiServiceContext)` or an `AiServiceContextFactory`. Fix: add one sentence, for example "Create the context with `AiServiceContext.create(..)` and pass it to `AiServices.builder(AiServiceContext)`. `AiServiceContext` is internal and can change in any release."

### Considered, no action

- `ToolServiceResult.equals`/`hashCode` ignore `repromptSource`. Two equal results can therefore reprompt differently. This is acceptable: the source is wiring, not a value.
- `CountingToolService` uses plain `int` counters that the future path updates on another thread. Each test reads them after `join()`, so the reads are safe.
- The approval-without-tools cases for the four styles live in two classes (`AiServiceToolLoopDispatchTest` for blocking and future, `ToolApprovalRetrievalTest` for streaming). Task 05 can merge them when streaming runs through the runner. That's optional and doesn't need a bullet.
- `AiServiceToolCompensationTest` still branches on `COMPLETABLE_FUTURE`. Task 05 already has the bullet to collapse it.

### Bookkeeping done (2026-12-16)

- The task file's Affected areas now also list `ToolLoopContexts`, the runner, request and result types, `ToolSearchService`, the two new `AiServiceToolLoop*Test` classes, the loop tests and the other changed tests.

### Decisions

- Finding 39: **(a)** (decided 2026-12-16). The field keeps the full text with "this field". `createToolLoopConfig` says "Creates a configuration from the current settings. `build()` stores it in {@link AiServiceContext#toolLoopConfig}, which describes the captured and live settings."
- Findings 40–47: **fix as suggested** in each finding (decided 2026-12-16).

Task 04 is reopened (2026-12-16): unchecked in PLAN.md, the Outcome heading says "reopened 2026-12-16", and the task file has a bullet and a Done-when item for the fifth-review findings.

All fifth-review findings are decided. Next: implement 39–47 in a separate session, uncommitted.

## Sixth review (2026-12-16)

### What was checked

The uncommitted Task 04 work after findings 39–47: every "What to do" bullet and Done-when item in the task file, the Task 04 Outcome, its internals table, the Task 05 and 06 edits, `tool-approval.md`, and the full diff of all 13 changed main files, the new `ToolLoopContexts`, the two new test classes and the 13 changed test files.

- **Findings 39–47 are implemented as decided.** The `toolLoopConfig` Javadoc says "this field", and `createToolLoopConfig` points to it. `userMessageForModel` has the `else`. The `executeSequentially` Javadoc mentions cancellation. `runForToolServiceResult` and `runForToolServiceResultAsync` are the new names. `createToolLoopConfig` and `requestWithPreparedTools` carry `@Internal`, and the `toUnmodifiableList()` comment is in place. `usePreparedTools` and `resolveStaticToolsUnderClaim` replace the curried lambda. The ternary condition is parenthesized. The tests use `isAsync`/`hasEmptyProvider` and a chained resume assertion. The tutorial has the `AiServiceContext.create(..)` sentence.
- **Behavior.** I traced the static resolution again against the deleted `createContextFromStaticToolsAndProviders`. `guardedTools` is now a `LinkedHashMap`, every registration path updates it, duplicate names still fail in `addTools`, and the tool order matches the old `toolSpecifications` order. I also traced the observer adapter (the legacy undo joins the compensation future), the `@CompensateFor` attachment, both bridge starts, the reprompt copy and fallback, the resume pre-check and dispatch, `toToolServiceResult` with the trimmed resumed response, and the decision-future cancellation. I found no correctness bug.
- **Remaining callers.** Outside core's four dispatch helpers, only tests call the six deprecated methods (`ToolServiceTest`, `FrameworkToolContextCompensationTest`, `ToolGuardrailExecutionTest` and others). They cover the `toolLoopConfig == null` path implicitly. No main code or docs refer to `toolsLoop`, `AsyncToolLoop`, `LoopDispatch`, `PreparedToolResolver`, `requestFromFirstResponse`, `resumeToolLoopAsync` or `checkedResumeSetup`.
- **IntelliJ.** No warning on a Task 04 line in main code. The `Optional` record components follow an earlier decision. In tests, the only warnings are reflective `@Tool` methods flagged as unused, `approveAll()` NPE hints and a false positive on `withThrowableOfType`.
- **Tests.** The offline `./mvnw -B -ntp -o -pl langchain4j -am -Dspotless.skip=true test` run passed for the `langchain4j` module: 4,878 tests in 248 classes, 19 skipped, 0 failures, 0 errors.
- **Branch.** 16 ahead of and 0 behind `upstream/main`, 0/0 with the fork.

No finding needs a design decision. All four are nits.

### New findings

48. **The blocking model-invoker lambda is written three times (nit, duplication).** `model -> CompletableFuture.completedFuture(chatModelInvoker.apply(model.chatRequest()))` appears in `executeInferenceAndToolsLoop(.., Function)`, `resumeInferenceAndToolsLoop` and the `ToolAwareRepromptExecutor.wrap` fallback. The asynchronous form already has `asyncModelInvoker(..)`. Fix: add a private `syncModelInvoker(Function<ChatRequest, ChatResponse>)` next to `asyncModelInvoker` and use it in the two `ToolService` delegates. Leave `wrap` as is, because sharing the helper across packages would add another public internal for a one-line lambda.

49. **`ResumeSetup.memoryId` exists only to feed an ignored argument (nit).** The record component equals `invocationContext.chatMemoryId()`. After Task 04 its only readers are `dispatchResumeToolLoop` and `dispatchResumeToolLoopAsync`, which pass it as the `memoryId` that the deprecated methods ignore. The ordinary dispatch helpers pass `invocation.chatMemoryId()` instead. Fix: drop the component and pass `setup.invocationContext().chatMemoryId()` in both resume helpers, so all four helpers fill the ignored argument the same way. Keep `suspendedAiMessage`, because it carries the stored reply that finding 27 documents.

50. **The `resumeAsync` comment doesn't say what it explains (nit).** "The memory may share the read future with other callers." sits above `return chatMemory.messagesAsync()..`. A reader can't tell that it explains why cancellation isn't propagated to the read (finding 7). Fix: "Don't propagate cancellation to the read. The memory may share that future with other callers."

51. **Test nits in `AiServiceToolLoopDispatchTest` (nit).**
    - `reprompt_reuses_tools_and_cancellation_but_leaves_retrieved_content_out_of_memory` asserts `service.blockingCalls + service.futureCalls` is one, which would also pass if the wrong override ran. Assert `isAsync ? service.futureCalls : service.blockingCalls` is one and the other is zero, or assert both counters together with `assertThat(List.of(service.blockingCalls, service.futureCalls))`.
    - The same test uses `assertThat(answer.content()).isEqualTo("Found it")`, while the rest of the class uses `returns("Found it", Result::content)`. Use the class's form.
    - `a_resume_override_can_supply_the_approved_tool_missing_from_the_provider` resumes with an inline ternary, while chatting goes through the `chat(assistant, isAsync)` helper. Add a matching `resume(assistant, response, isAsync)` helper.

### Considered, no action

- `toToolServiceResult` and `ToolAwareRepromptExecutor.toolLoopExchange` each dispatch over the three endings, with the same `UnsupportedFeatureException` fallback. They live in different packages and build different types. The fallback follows the `ToolLoopResult` Javadoc ("include a fallback for unknown endings"), and a decorator can return a custom result.
- The publisher's reprompt fallback (`wrapAsync` with `previousResult == null`) carries no cancellation. That isn't a regression: the old call passed `null` for `cancellation` too. Task 05 already replaces the fallback with the runner's result, which keeps the original cancellation.
- `ToolService.onToolCompensated` set on the AI Service's `ToolService` no longer fires for blocking and future calls, because only the runner's per-run service uses it. It was added in Task 03 on this branch and never released, so no compatibility is lost. The tutorial lists only the four released callbacks as live.
- `build()` stores the new config before `ToolGuardrailAnnotationCheck` runs, so a failing `build()` still replaces the config for services built earlier from the same context. Finding 18's "each `build()` sets this field" covers it.
- `ToolLoopContexts.withoutPreparedTools` has no loop-level test. `build()` rejects prepared tools together with `reusingToolsOf`, so every reprompt test that sees `reusingToolsOf` on the request already proves the field was cleared.

### Decisions

- Findings 48–51: **fix all four** (decided 2026-12-16).
  - 48: add a private `syncModelInvoker(Function<ChatRequest, ChatResponse>)` next to `asyncModelInvoker` in `ToolService` and use it in `executeInferenceAndToolsLoop(.., Function)` and `resumeInferenceAndToolsLoop`. Leave the `ToolAwareRepromptExecutor.wrap` fallback as is.
  - 49: drop `ResumeSetup.memoryId`. Both resume dispatch helpers pass `setup.invocationContext().chatMemoryId()`.
  - 50: reword the `resumeAsync` comment to "Don't propagate cancellation to the read. The memory may share that future with other callers."
  - 51: in `reprompt_reuses_tools_and_cancellation_but_leaves_retrieved_content_out_of_memory`, assert that the override matching `isAsync` ran once and the other didn't run, and use `returns("Found it", Result::content)`. Add a `resume(assistant, response, isAsync)` helper and use it in `a_resume_override_can_supply_the_approved_tool_missing_from_the_provider`.
  - No new tests.

Task 04 is reopened (2026-12-16): unchecked in PLAN.md, the Outcome heading says "reopened 2026-12-16", and the task file has a bullet and a Done-when item for the sixth-review findings.

All sixth-review findings are decided. Next: implement 48–51 in a separate session, uncommitted.

## Seventh review (2026-12-16)

### What was checked

The uncommitted Task 04 work after findings 48–51: every "What to do" bullet and Done-when item in the task file, the Task 04 Outcome, its internals table, the PR notes, the Task 05 and 06 edits, `tool-approval.md`, the full diff of the 13 changed main files, `ToolLoopContexts`, the two new test classes and the 13 changed test files.

- **Findings 48–51 are implemented as decided.** `syncModelInvoker` serves both blocking delegates, and the `wrap` fallback keeps its own lambda. `ResumeSetup` has no `memoryId`, and both resume helpers pass `setup.invocationContext().chatMemoryId()`. The `resumeAsync` comment says why cancellation stops at the read. The reprompt test checks the matching override and uses `returns(.., Result::content)`, and the `resume(assistant, response, isAsync)` helper is in place.
- **Behavior.** I traced the code again against `HEAD`:
  - Static resolution: `guardedTools` against the deleted `createContextFromStaticToolsAndProviders`. Duplicate names still fail in `addTools` inside `bindResolvedTools`, and executor identity is preserved for `compensatingActionOf`.
  - `@CompensateFor`: the attachment covers the same tools as the legacy map, because both look the tool up across every registered object.
  - Bridge requests and the reprompt copy, on both first-response and resume results.
  - `runToolLoopSync`, `toToolServiceResult`, and the started-event order in `resumeSetup`.
  - The `build()` snapshot against every main-code caller outside core. The agentic module sets only the four live callbacks.
  I found no correctness bug.
- **IntelliJ.** On Task 04 lines, the only warnings are the intended ones: the unused `memoryId` and `isReturnTypeResult`, deprecated members still in use, and the deliberate `toUnmodifiableList()`. The rest predate the branch.
- **Tests.** `./mvnw -B -ntp -o -pl langchain4j -am -Dspotless.skip=true test` passed for the `langchain4j` module: 4,878 tests in 248 classes, 19 skipped, 0 failures, 0 errors. `CrossAgentCompensationTest` and doclint weren't rerun.
- **Branch.** 16 ahead of and 0 behind `upstream/main` (`8cbf85452`), 0/0 with the fork.

No finding needs a design decision. Finding 53 has two options. The rest are nits.

### New findings

52. **`tools` names a `ToolServiceContext` in the new code (nit, naming).**
    - Task 04 names a context `tools` in `DefaultAiServices.dispatchToolLoop`, `dispatchToolLoopAsync`, `resumeSetup` (`var tools = withMethodKey(..)`) and `checkedStreamingResumeSetup`, in `ToolService.requestWithPreparedTools(.., ToolServiceContext tools)`, and in `ToolAwareRepromptExecutor.firstResponseRepromptRequest(.., ToolServiceContext tools)`.
    - In the same `ToolService`, `createContext` uses `var tools = resolveStaticTools(..)` for a `List<AiServiceTool>`. The tests use `var tools = ToolService.findTools(..)` for the same thing. The deprecated methods and the rest of `DefaultAiServices` call it `toolServiceContext`.
    - The two dispatch helpers also shorten `chatMemory` and `invocationContext` to `memory` and `invocation`, unlike the surrounding code.
    - Parameter order differs between `resumeAndProcessResultAsync(suspendedMethod, chatMemory, setup, cancellation)` and the `dispatchResumeToolLoopAsync(setup, chatMemory, cancellation)` it calls.
    - Fix: rename the Task 04 parameters and locals to `toolServiceContext`, `chatMemory` and `invocationContext` with IntelliJ. Put `setup` first in `resumeAndProcessResultAsync`, after `suspendedMethod` or instead of it. No behavior change.

53. **A `null` `AiServiceContext.toolLoopRunner` fails with an NPE, while a `null` `toolLoopConfig` falls back (low).**
    - `requestWithPreparedTools` treats a `null` `toolLoopConfig` as "build one now", and its Javadoc documents that.
    - `runToolLoopSync`, `runForToolServiceResultAsync` and `wrapAsync` dereference `context.toolLoopRunner` without a check. Both are public mutable fields on the same internal type. A framework that clears the runner, or a context built by an `AiServiceContextFactory` that subclasses `AiServiceContext` and sets fields reflectively, gets an NPE inside a deprecated method, far from the cause.
    - Options:
      - (a) Recommended: say in the `toolLoopRunner` Javadoc that the field must not be `null`, and leave the code as is.
      - (b) Fall back to `ToolLoopRunner.instance()` when it is `null`, like the config. This adds a third place that reads the field with a fallback, or a small helper.

54. **Javadoc wording on the deprecated methods (nit).**
    - All five `@deprecated` tags say "for migration instructions and the exception for reprompts". Next to `UnsupportedFeatureException` and the failure sentences, "exception" reads like a thrown exception. Suggest "for migration instructions and how reprompts differ".
    - The `Function` overload says "temporary bridge" twice: in "This temporary bridge preserves overrides…" and again in "These methods are a temporary bridge and will be removed…". Keep the second and start the paragraph with "These methods preserve overrides for ordinary and resumed invocations."
    - `requestWithPreparedTools` says only streaming reprompts use it as a fallback. Blocking and future reprompts use it too, when an override returns a `ToolServiceResult` without runner state. The private `firstResponseRepromptRequest` comment already says "Streaming adapters and older overrides". Add "and results from older overrides".

55. **Test nits in `AiServiceToolLoopDispatchTest` (nit).**
    - The four `dispatches_once_to_*` tests assert only the counter they expect. Finding 51 made the reprompt test assert that the other override didn't run. For a consistent check against double dispatch, assert all four counters together, for example `assertThat(List.of(service.blockingCalls, service.futureCalls, service.blockingResumes, service.futureResumes)).containsExactly(1, 0, 1, 0)` for the blocking resume.
    - `a_decorated_immediate_return_uses_the_tool_added_in_the_last_round` chats with an inline ternary, while the class now routes the `isAsync` choice through helpers (finding 51). Add a `chat(ImmediateAssistant, boolean isAsync)` overload, or leave it, since the interface differs.

### Considered, no action

- `runToolLoopSync` rethrows the `CompletionException` itself when the cause is a checked exception. Only a decorator that fails its future with a checked exception can trigger that, and unwrapping would need a sneaky throw.
- `ToolLoopContexts.withPreparedTools` doesn't check `builder` for `null`. It fails right away with an NPE on the first line, at the caller.
- `AiServiceToolCompensationTest` still branches on `COMPLETABLE_FUTURE`. Task 05 has the bullet.

### Bookkeeping done (2026-12-16)

- Task 06's bullet on retiring the deprecated methods now also removes the bridge wording from public text: the `ToolLoopRequest` Javadoc (`firstResponse(..)`, `staticToolResolver()`, `dynamicToolProviders()` and its setter), the four bridge messages in `build()`, the `AiServiceContext.toolLoopRunner` and `toolLoopConfig` Javadoc, and the matching `tool-approval.md` paragraphs.

### Decisions

- Findings 52–55: **fix all four** (decided 2026-12-16).
  - 52: use IntelliJ to rename the Task 04 parameters and locals that hold a `ToolServiceContext` from `tools` to `toolServiceContext`. That covers `dispatchToolLoop`, `dispatchToolLoopAsync`, `resumeSetup`, `checkedStreamingResumeSetup`, `requestWithPreparedTools` and `firstResponseRepromptRequest`. In both dispatch helpers, rename `memory` and `invocation` to `chatMemory` and `invocationContext`. Make `setup` the first parameter of `resumeAndProcessResultAsync`, so its order matches `dispatchResumeToolLoopAsync`.
  - 53: **(a).** The `AiServiceContext.toolLoopRunner` Javadoc says the field must not be `null`. No code change.
  - 54: in the five `@deprecated` tags, replace "the exception for reprompts" with "how reprompts differ". In the `Function` overload, start the paragraph with "These methods preserve overrides for ordinary and resumed invocations." and keep the closing "temporary bridge" sentence. In the `requestWithPreparedTools` Javadoc, add that results from older overrides also use the fallback.
  - 55: each `dispatches_once_to_*` test asserts all four override counters together. Add a `chat(ImmediateAssistant, boolean isAsync)` overload and use it in `a_decorated_immediate_return_uses_the_tool_added_in_the_last_round`.
  - No new tests beyond the changed assertions.

Task 04 is reopened (2026-12-16): unchecked in PLAN.md, the Outcome heading says "reopened 2026-12-16", and the task file has a bullet and a Done-when item for the seventh-review findings.

All seventh-review findings are decided. Next: implement 52–55 in a separate session, uncommitted.

## Eighth review (2026-12-16)

### What was checked

The uncommitted Task 04 work after findings 52–55: every "What to do" bullet and Done-when item in the task file, the Task 04 Outcome, its internals table, the PR notes, the Task 05 and 06 edits, `tool-approval.md`, the full diff of the 13 changed main files, `ToolLoopContexts`, the two new test classes and the 13 changed test files. This time I also checked the deprecated methods from the caller's side: a framework that calls them directly, as the 1.25.0 tutorial described, rather than a subclass that overrides them.

- **Findings 52–55 are implemented as decided.** The dispatch helpers, `resumeSetup`, `checkedStreamingResumeSetup`, `requestWithPreparedTools` and `firstResponseRepromptRequest` use `toolServiceContext`. The dispatch helpers use `chatMemory` and `invocationContext`, and `resumeAndProcessResultAsync` takes `setup` first. The `toolLoopRunner` Javadoc and the tutorial say the runner must not be `null`. The five `@deprecated` tags say "how reprompts differ", the `Function` overload says "temporary bridge" once, and `requestWithPreparedTools` mentions older overrides. The four `dispatches_once_to_*` tests assert all four counters, and the `chat(ImmediateAssistant, boolean)` overload is in place.
- **Every "What to do" bullet is done.** The deleted loops have no remaining references in main code or docs (`toolsLoop`, `AsyncToolLoop`). The six methods keep their `@since` tags. No other module or doc calls the deprecated methods.
- **Behavior.** I traced again the bridge starts, the reprompt copy (`ToolServiceResult.repromptRequest`) for first-response and resume results, the reprompt fallback for streaming, `toToolServiceResult` with a decorator that returns a result built from scratch (the `processToolServiceResult` fallback still applies), the decision-future cancellation, the `@CompensateFor` attachment in `tools(Collection)`, and the `CanceledRunCleanup` log text. Inside core's own AI Services I found no correctness bug. Finding 56 is a compatibility break for direct callers.
- **Tests.** An offline focused run (`./mvnw -B -ntp -o -pl langchain4j -am -Dspotless.skip=true` with `AiServiceToolLoop*Test`, `ToolLoop*Test`, `ToolApproval*Test`, `OutputGuardrailChatRequestTest`, `AiServiceToolCompensationTest`, `ImmediateReturnWithReplacedToolServiceTest`, `FrameworkWholeLoopDelegationTest`, `FrameworkToolLoopTest`, `AiServiceRoundTripLimitTest`, `AiServicesRagChatMemoryBehaviorTest`, `ToolAwareRepromptExecutorTest`, `ToolCompensationRollbackLoggingTest` and `AiServicesAsyncTest`) passed: 1,676 tests in 64 classes, 0 failures, 0 errors. I didn't rerun the whole module, `CrossAgentCompensationTest`, doclint or Spotless.
- **Formatting.** No added Java line is over 120 characters. `git diff --check` is clean.
- **Branch.** 16 ahead of and 0 behind `upstream/main`, 0/0 with the fork.

Finding 56 needs a design decision. Finding 57 has a small choice. The rest are nits.

### New findings

56. **The deprecated resume methods now fail when a framework calls them after `startResume` (high, needs a decision).**
    - In 1.25.0, the "Frameworks with their own tool loop" section of `tool-approval.md` said that `startResume(...)` or `startResumeAsync(...)` takes the suspension off. It then said that "`resumeInferenceAndToolsLoop(...)` or `resumeInferenceAndToolsLoopAsync(...)` continues it after a resume". Core used the same order before Task 04: `startResume` claimed and unmarked, then core called `resumeInferenceAndToolsLoop` with `start.suspendedAiMessage()`, `start.messages()` and `start.toolServiceContext()`.
    - The 03f Outcome's downstream check (PLAN.md, "Downstream check") records that Quarkus LangChain4j does exactly this. `ToolApprovalSupport.takeOffSuspension` calls `ToolService.startResume`, and `AiServiceMethodImplementationSupport` then delegates blocking execution to `resumeInferenceAndToolsLoop`. That outcome says these entry points "remain unchanged". That was true at 03f, but not after Task 04.
    - Now both resume methods ignore `suspendedAiMessage` and `messages` and start the runner with `resume(response)`. The runner claims the suspension, reads `chatMemory` and calls `ToolApprovalMarker.suspendedReplyAnsweredBy` (`DefaultToolLoopRunner` line 272). `startResume` has already removed the mark, so the read finds no suspended round and throws `ToolApprovalStateException` (`NOTHING_TO_RESUME`: "it may have been resumed already"). `unanswered` is still `null`, so `failResume` writes nothing. The approved calls never run, and the framework gets a stale-resume error on every resume.
    - Finding 27 recorded the change only for overrides: core now calls them before the claim, with marked values. It didn't consider callers that claim first. Task 04 removed the tutorial bullet, so the new docs no longer describe the combination. But nothing tells a 1.25.0 caller that the order changed. Task 06's "Quarkus approvals" item says to check these callers "before narrowing any of them", but Task 04 has already narrowed them.
    - No test calls `startResume` and then a resume method. `FrameworkToolLoopTest` covers `startResume` alone, and `AiServiceToolLoopDispatchTest` covers only overrides that core calls.
    - The deprecated methods exist so that frameworks keep working while they move to the runner (Task 01 decision 1, Overridden ToolService loop methods row). This break hits the one framework the plan names.
    - Options:
      - (a) Recommended: accept both orders in the bridge. When the supplied `messages` no longer hold the suspension (`ToolApprovalMarker.suspendedRound(messages)` is empty, so the caller already claimed), the resume methods run the resumed round from the supplied `suspendedAiMessage`, `messages` and `toolServiceContext`. They do this through a package-private bridge input on `ToolLoopContexts`, such as `withClaimedSuspension(..)`. The runner skips its claim, the mark check and the mark removal, and keeps `ensureResumable`, call recording, the approvals, the round and the failure handling. Core keeps its current order (marked values, the runner claims). Update the Javadoc sentence that calls these arguments "only for signature compatibility" and the finding 27 sentence. Also update the PR note, the Task 06 Quarkus item and the removal bullet, so the bridge input goes away with the deprecated methods. Add a blocking and a future test: `startResume` followed by the resume method runs the approved call once, stores its result and leaves no mark. Also check that a call the framework already recorded with `recordCallsOfTheTurn` isn't counted twice.
      - (b) Make core call `startResume`/`startResumeAsync` again before dispatch, so the methods always receive a claimed suspension, as in 1.25.0. This restores the old override contract and reverses finding 27. It brings back the pre-runner claim order for core's blocking and future resumes, which conflicts with the Resume row ("the runner owns the whole resume") and the decided resume order.
      - (c) Accept the break and document it. The resume methods' Javadoc, the tutorial and the "Temporary ToolService methods" PR note say: don't call `startResume` first, because the method claims the suspension itself. Tell Quarkus before the release. This is the cheapest option, but Quarkus approval resumes fail at runtime after an upgrade until it changes.

57. **A decorator that replaces `cancellation` doesn't reach the bridge's in-flight model call (low, small choice).**
    - The `AiServiceContext.toolLoopRunner` Javadoc, the tutorial and the PR note say that a decorator can change the cancellation of a bridge request.
    - The future bridge builds its model invoker with `asyncModelInvoker(chatModelInvoker, cancellation)`, which captures the invocation's original future. `ToolLoopModelInvoker` says the runner never cancels the invoker's future, and that the invoker stops the call when `ToolLoopRequest#cancellation()` is canceled. After a decorator swaps in its own future and cancels it, the runner stops, but the pending `chatAsync` call keeps running. The reverse also happens: canceling the caller's future cancels the model call while the runner keeps the decorator's cancellation.
    - Reprompts that reuse the request copy the same invoker, so they behave the same way.
    - Options:
      - (a) Recommended: docs only. Remove "cancellation" from the list of settings a decorator can change, or add: "The service's model invoker follows the invocation's cancellation. A decorator that replaces the cancellation must also replace the model invoker." Update the tutorial and the PR note the same way.
      - (b) Have the bridge's invoker also follow the request's cancellation. `ToolLoopModelRequest` doesn't carry it, so this needs a new input. It isn't worth that for a temporary bridge.

58. **Naming and order left over in the Task 04 main code (nit).**
    - Finding 52 renamed `memory` and `invocation` in `DefaultAiServices`. The same short names remain in the Task 04 code of `ToolService` and `ToolAwareRepromptExecutor`, where the rest of `ToolService` uses `invocationContext` 70 times and `invocation` only in these places:
      - `resolveStaticTools(InvocationContext invocation, ..)` (line 1348)
      - `requestWithPreparedTools(.., InvocationContext invocation, ..)` (line 1669)
      - `userMessageForModel(.., InvocationContext invocation, ChatMemory memory)` (line 1682)
      - `serviceObserver().onToolExecutionError(InvocationContext invocation)` (line 1428)
      - `ToolAwareRepromptExecutor.firstResponseRepromptRequest(.., InvocationContext invocation, ..)` (line 81)
      Rename them to `invocationContext` and `chatMemory` with IntelliJ.
    - `invokeResume` calls `setup.buildChatRequest()` after `dispatchResumeToolLoop`. `resumeAndProcessResultAsync` calls it before `dispatchResumeToolLoopAsync`. Build it in the same place in both, before the dispatch, so the two resume paths read alike.

59. **`ToolServiceResult.repromptRequest` is named like an accessor but builds a new request (nit, naming).**
    - It returns `Optional<ToolLoopRequest>` and builds a new request on each call. Finding 24 renamed `ResumeSetup.chatRequest()` to `buildChatRequest()` for the same reason, and finding 37 renamed the private `ToolAwareRepromptExecutor.repromptRequest`.
    - Fix: rename it to `buildRepromptRequest(..)` with IntelliJ, and update the internals table in the Task 04 Outcome.

60. **Plain-text class names in the new Javadoc (nit).**
    - Most of the bridge Javadoc writes `{@code ToolService}`. These places use plain text:
      - `ToolLoopRequest.Builder.dynamicToolProviders(List)`: "Requests from the deprecated ToolService bridge"
      - `ToolLoopContexts` class Javadoc: "Bridges the deprecated ToolService methods"
      - `ToolLoopContexts.finalContext()`: "for the legacy ToolServiceResult"
    - Fix: `{@code ToolService}` and `{@code ToolServiceResult}`. They're in another package, so `{@link}` would need the full name. Use `{@code}`, as the other bridge sentences do.

61. **Test nit in `AiServiceToolLoopDispatchTest` (nit).**
    - The four `dispatches_once_to_*` tests each spell out `List.of(service.blockingCalls, service.futureCalls, service.blockingResumes, service.futureResumes)`, and the reprompt test spells out two of them. Add a `dispatchCounts()` method to `CountingToolService` that returns the four counts, and assert `assertThat(service.dispatchCounts()).containsExactly(1, 0, 1, 0)`.

### Considered, no action

- `CanceledRunCleanup` logs "…after the invocation was cancelled" with the British spelling. That's the existing upstream message, pinned by `ToolCompensationRollbackLoggingTest`, so it stays as legacy text. The Outcome records it.
- Until Task 05, streaming reprompts use `context.toolLoopConfig` and the runner decorator through the `requestWithPreparedTools` fallback, while the main streaming loops still read live `ToolService` settings and skip the decorator. This only exists between tasks, because Task 05 migrates the streaming loops in the same PR. No doc change is needed.
- `ToolApprovalCancellationTest` reuses `ToolApprovalChatMemoryReadTest.ChatMemoryWithReplaceableRead` and its fields. Moving that upstream helper into `ToolApprovalHarness` would add unrelated churn.
- `CountingToolService` overrides methods deprecated for removal without `@SuppressWarnings("removal")`. The task limits suppressions to core's own call sites, and other unchanged tests already call these methods.

### Bookkeeping done (2026-12-16)

- After the decisions below: PLAN.md's Overridden ToolService loop methods row has a "Claimed resume" entry. The "Temporary ToolService methods" PR note covers both resume orders and the decorator's cancellation. The 03f "Downstream check" points to finding 56. Task 06's removal bullet and Quarkus item name the claimed-suspension input.

### Decisions

- Finding 56: **(a)** (decided 2026-12-16).
  - The four-argument deprecated resume methods accept both orders. If the supplied `messages` no longer hold the suspension (`ToolApprovalMarker.suspendedRound(messages)` is empty), the caller has already claimed it with `startResume`/`startResumeAsync`. The method then passes `suspendedAiMessage`, `messages` and `toolServiceContext` to the runner through a package-private bridge input on `ToolLoopContexts`, such as `withClaimedSuspension(..)`.
  - The runner skips its claim, its memory read and mark check, and the mark removal. It keeps `ensureResumable`, call recording, the approvals, the round and the cancellation handling.
  - Match the 1.25.0 contract on failure: in 1.25.0 the caller stored the missing results after a failure (core did, and Quarkus does). So in the claimed path the runner doesn't store `ToolApprovalMarker`'s "not completed" results, and a failure doesn't write them twice. Also check that calls a caller already recorded with `recordCallsOfTheTurn` aren't counted twice.
  - Core keeps its current order (marked values, the runner claims).
  - `build()` allows the claimed input only together with `resume` and prepared tools, and `toBuilder()` keeps it. A reprompt clears it, as it clears prepared tools.
  - Javadoc: in the `Function` overload, replace "on resume, `suspendedAiMessage` and `messages` remain only for signature compatibility". Add a sentence to both resume methods covering both orders: called before the claim (core), the stored, still-marked values; called after `startResume`, its unmarked values, which the method then uses.
  - Tutorial: say in "Frameworks with their own tool loop" that a framework that calls `startResume` can still continue with the deprecated resume methods while it migrates.
  - Tests: blocking and future, `startResume`/`startResumeAsync` followed by the matching resume method. It runs the approved call once, stores its result, leaves no mark and fires the tool events once. A failed claimed resume stores no missing results itself. Plus the `ToolLoopRequestTest` builder rules for the new input.
  - Remove the input together with the deprecated methods (Task 06).
- Finding 57: **(a)** (decided 2026-12-16). The `AiServiceContext.toolLoopRunner` Javadoc, `tool-approval.md` and the PR note no longer list cancellation among the settings a decorator can change. They add: "The service's model invoker follows the invocation's cancellation. A decorator that replaces the cancellation must also replace the model invoker." No code change.
- Findings 58–61: **fix as suggested** in each finding (decided 2026-12-16).
  - 58: rename the five `invocation`/`memory` parameters to `invocationContext`/`chatMemory` with IntelliJ. `invokeResume` builds the chat request before `dispatchResumeToolLoop`.
  - 59: rename `ToolServiceResult.repromptRequest` to `buildRepromptRequest` with IntelliJ and update the Task 04 internals table.
  - 60: `{@code ToolService}` and `{@code ToolServiceResult}` in the three Javadoc spots.
  - 61: add `CountingToolService.dispatchCounts()` and use it in the five counter assertions.

Task 04 is reopened (2026-12-16): unchecked in PLAN.md, the Outcome heading says "reopened 2026-12-16", and the task file has a bullet and a Done-when item for the eighth-review findings.

All eighth-review findings are decided. Next: implement 56–61 in a separate session, uncommitted.

## Ninth review (2026-12-16)

### What was checked

The uncommitted Task 04 work after findings 56–61: every "What to do" bullet and Done-when item, the Task 04 Outcome and its internals table, the PR notes, the Task 05 and 06 edits, `tool-approval.md`, the full diff of the 13 changed main files, `ToolLoopContexts`, the two new test classes and the 13 changed test files. I focused on the new claimed-resume path from finding 56: its build rules, the runner branch, failure and cancellation handling, and how a 1.25.0 framework would use it. I compared it with the deleted `AsyncToolLoop` and core's 1.25.0 resume (`ToolApprovalMarker.storeMissingResultsOnFailure`).

- **Findings 56–61 are implemented as decided.** `requestForResume` chooses the claimed path when the supplied messages have no mark. `ToolLoopContexts.withClaimedSuspension` sets the package-private input. `build()` requires `resume` and prepared tools. `toBuilder()` keeps the input and a reprompt clears it. The runner skips the claim, read, mark check and mark removal, rechecks the source, and records the turn unless the framework already did. Without `failResume`, it leaves missing results to the caller. Both resume Javadocs, the `Function` overload, the tutorial and the PR note cover both orders and the model invoker's cancellation (57). The renames (58, 59), `{@code}` spots (60) and `dispatchCounts()` (61) are in place. `invokeResume` builds the chat request before dispatch.
- **Tests.** `FrameworkToolLoopTest` covers both claimed orders, with and without recorded calls, plus a failed claimed resume. `ToolLoopResumeTest` covers a changed source after a framework claim. `ToolLoopRequestTest` covers the builder rules. An offline run (`./mvnw -B -ntp -o -pl langchain4j -am -Dspotless.skip=true test` with the eighth review's `-Dtest` list) passed: 4,888 tests, 0 failures, 0 errors, 19 skipped. I didn't rerun `CrossAgentCompensationTest`, doclint or Spotless.
- **Other checks.** `@SuppressWarnings("removal")` appears only on the four `DefaultAiServices` dispatch helpers. No other module calls the deprecated methods. `git diff --check` is clean. The branch is 16 ahead of and 0 behind `upstream/main`, and 0/0 with the fork.

Finding 62 was decided in favor of option (a). The decisions below also cover the three nits.

### New findings

62. **An async claimed resume that is canceled can store the results twice (medium-low, option a).**
    - The claimed path leaves missing results to the framework "on failure", as in 1.25.0. In 1.25.0, core wrapped `resumeInferenceAndToolsLoopAsync` in `ToolApprovalMarker.storeMissingResultsOnFailure`, and that helper's Javadoc says it stores "when it fails (also when it is cancelled)". It's still public (`@Internal`) for frameworks, and Task 06 keeps it while the resume methods remain.
    - The deleted `AsyncToolLoop` ran its cancellation cleanup (`withCancellationCompensation`, `storeMissingResultsAsync`) before it surfaced the `CancellationException`, so the caller's helper then found nothing missing.
    - The runner does it the other way round. `startRun` propagates the request's cancellation straight to the result future, and `finishRun` starts `CanceledRunCleanup` only after that. The cleanup then waits for started tools. In the claimed path `executeResumedRound` still sets `unanswered` ("Cancellation needs the unanswered calls even when the framework removed the mark"), so the cleanup writes `NOT_COMPLETED_TEXT` results or, after approvals, the recorded outcomes through `addMessages`. A framework that follows the 1.25.0 pattern reacts to the canceled future first, so it writes "not completed" results for the same call IDs. Then the runner appends its own results. Memory ends up with two results per call, and the next model request can fail at the provider. With `NOT_COMPLETED_TEXT`, both writers read before either writes, so it's a race.
    - Blocking is unaffected because `resumeInferenceAndToolsLoop` has no cancellation. The 03f downstream check says Quarkus uses the blocking method, so the known framework isn't affected today. But the async method is the one this bridge keeps for frameworks, and its Javadoc, the tutorial and the PR note say only "the caller remains responsible for storing missing results on failure", without excluding cancellation. No test cancels a claimed resume.
    - Options:
      - (a) Recommended: document and test. Both resume Javadocs, the tutorial paragraph and the PR note say that on cancellation the runner stores the missing results itself, after the returned future is canceled, so a framework must not store them for a `CancellationException`, or wrap the call in `storeMissingResultsOnFailure`. Add a future test to `FrameworkToolLoopTest`: `startResumeAsync`, then the async resume method, cancel inside the approved tool, and check one result per call ID after the cleanup.
      - (b) Make the claimed path match 1.25.0. Clear `unanswered` for a claimed suspension, so the runner stores nothing on cancellation either and only rolls back. The framework's helper then writes "not completed" for every call, including tools that ran. This drops the recorded outcomes that the Missing results after cancellation row keeps, and the rollback rewrite can still race with the framework's write.
      - (c) Accept and record it as a known gap of the temporary bridge in the PR note only.

63. **Import churn is back in two files (nit, regression of finding 32).**
    - Against `upstream/main`, `ToolAwareRepromptExecutor` removes and re-adds `UnsupportedFeatureException`, `ChatExchange` and the three `java.util` imports in new positions. `ToolServiceResult` does the same with `ChatRequest`, `ToolApprovalRequest` and `Nullable`. Finding 32 restored the upstream order so that the import hunks show only real additions and removals, and the third-review verification confirmed it for `ToolAwareRepromptExecutor`. A later IntelliJ rename (likely 58 or 59) reorganized the imports again.
    - Fix: restore the upstream import order in both files and add only the new imports. Check `git diff upstream/main` shows no removed-and-re-added import lines in any changed main file.

64. **`ToolLoopContexts` naming and checks after the claimed input (nit).**
    - `withoutPreparedTools(..)` now also clears the claimed suspension. Its Javadoc says so, but the name doesn't, which goes against the descriptive-names rule. Rename it with IntelliJ to something like `withoutBridgeInputs(..)` and update the Task 04 internals table and the task text.
    - `withClaimedSuspension` checks `reply` with `ensureNotNull` but passes `messages` straight to `List.copyOf`. A `null` then throws a bare `NullPointerException` with no name. Use `ensureNotNull(messages, "messages")` like `reply` and `context`. The record lists `(messages, reply)` while the method takes `(reply, messages)`. Use one order for both.
    - The claimed-suspension `build()` message ("A claimed suspension in the deprecated ToolService bridge requires resume and prepared tools") doesn't use the bridge template that finding 31 introduced for the other four messages. Move the check into the `preparedTools` block, or use the same template, so all bridge errors read alike.

65. **A profile `if` in a new test (nit).**
    - `FrameworkToolLoopTest.a_failed_claimed_resume_leaves_missing_results_to_the_framework` branches on `isAsync` to call `hasCause(failure)` or `isSameAs(failure)`. Finding 33 removed the same kind of profile `if` from the approval cancellation test.
    - Fix: `assertThatThrownBy(..).satisfies(thrown -> assertThat(isAsync ? thrown.getCause() : thrown).isSameAs(failure))`.

### Considered, no action

- The claimed path is selected only because the supplied messages have no mark, so it takes no claim and doesn't check memory. A caller that passes unmarked messages without calling `startResume` runs the calls unchecked. The 1.25.0 resume methods also trusted their caller, and core always passes marked messages after the read-only pre-check. The Javadoc says when to pass unmarked values.
- `UnmarkedSuspension` is now a second top-level type in `ToolLoopContexts.java`. `ToolLoopResult.java` already does the same with `InitialTools` and `RunnerResult`, so it follows the package's convention.
- The recorded-calls check in `executeResumedRound` (`callsOfTheTurn().isEmpty()`) is needed because `recordCallsOfTheTurn` appends. The `hasRecordedCalls` cases pin it.
- The `@CompensateFor` attachment in `tools(Collection)` keeps the annotated method first in `compensatingActionOf`, so legacy streaming loops don't compensate twice.

### Bookkeeping done (2026-12-16)

- Removed the duplicate `FrameworkToolLoopTest` from the task file's Affected areas.
- Task 06's leftover-callers bullet told the next session to remove `startResume`, `startResumeAsync`, `ResumeStart` and `storeMissingResultsOnFailure` once they have no main-code caller. That contradicted finding 56 and Task 06's Quarkus item. The bullet now keeps them while the deprecated resume methods remain and removes them together.

### Decisions and implementation (2026-12-16)

- **62 (a).** The runner still handles cancellation cleanup. Both resume Javadocs, the helper Javadoc, the tutorial and the PR note explain why frameworks must skip their own writes on cancellation. The new `FrameworkToolLoopTest` case claims with `startResumeAsync`, cancels inside the approved transfer and waits for memory to contain exactly one recorded result for each call, including the preceding lookup.
- **63.** Skip manual import changes. Keep the existing Spotless scope.
- **64.** `withoutBridgeInputs` clears both inputs. The helper and record take the reply before the messages. Both inputs have named null checks, and both builder errors use the shared bridge message. `ToolLoopRequestTest` covers these checks.
- **65.** The failed-resume test uses one `satisfies` assertion to check the original failure in both profiles.

Task 04 remains complete. See the [Task 04 outcome](PLAN.md#review-of-task-04-2026-12-16) for verification.
