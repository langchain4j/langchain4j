# Review of Task 03f (#7218): resume

Review of the uncommitted Task 03f work on `gh-7218-tool-loop-driver`, written 2026-12-15. This file lives next to the task file. The user decides whether to commit it, which findings to fix, and whether to reopen 03f. 03f is checked in PLAN.md and `task-03-build-shared-driver.md`.

## Session rules (unchanged from the task file)

- Run the routine in PLAN.md "Before each task and step" first.
- Leave everything uncommitted for the user's review. No PR.
- Do not change a decision while implementing. Raise any conflict with the user.
- Run Spotless on new files only.
- Run the `langchain4j` module tests before reporting done, and record the evidence in the Task 03f Outcome in PLAN.md.

## First review (2026-12-15)

### What was checked

Everything the task file asks for is in place:
- **Resume order (Resume row, "Resolver thread").** `resumeLoop` claims through `ToolRoundDecider.whileClaimedAsync`, then calls `resolveStaticTools()` on the thread calling `run` inside `CurrentInvocation.callWith`, then reads memory through the profile. `removeSuspension` checks the round (`suspendedReplyAnsweredBy`), builds the context from the resolved tools, the dynamic providers and the stored (marked) messages, runs `ensureResumable`, starts round 1 and replaces memory with the unmarked history. The claim covers the write. `executeResumedRound` records the calls of the turn, applies the approvals and runs the round through `executeRound`, so it skips gatekeepers, the policy and input guardrails, and it does not call `onIntermediateResponse` or fire `AiServiceResponseReceivedEvent` for the resumed response.
- **Memory contract.** `ToolLoopOperations.replaceMessages` uses `set` by default and `setAsync` (through `failOnThrow`) on `async()`. The resume read uses `readMessages`.
- **Javadoc.** `ToolLoopRunner.run` has the resume exception for the first model call on `async()`. `StaticToolResolver` is unchanged. `ToolLoopRequest.Builder.resume` and the `ToolLoopExecutionProfile` type Javadoc describe the resume.
- **Missing results after cancellation.** A cancel after the mark is removed but before execution leaves `unanswered` as a suspended `StoredToolCalls`, so `CanceledRunCleanup` writes the "not completed" results. A non-cancel failure after removal writes them in `failResume`. A cancel before removal writes nothing and keeps the suspension resumable.
- **Cleanup class.** `CanceledRunCleanup` holds all six methods the task names. `Run` reaches it only from `finishRun`. The 03e cancellation tests pass unchanged in behavior.
- **03e nit 64.** The `storeMissingResultsForCanceledSuspension` Javadoc now says "for an undelivered suspension or an interrupted resume" (see finding 6).
- **Tests.** Group 5 is covered: approved arguments run once without input guardrails or gatekeepers, the mark is gone when the tool runs, the round budget (round 1, a later round over the limit fails, zero budget still returns immediately), rejections in response order, calls of the turn after window eviction, a second resume (`NOTHING_TO_RESUME`), another round (`RESPONSE_DOES_NOT_MATCH`, `resolve()` once, no context build), a concurrent resume (`RESUME_IN_PROGRESS`, `resolve()` not called again), a changed approved tool (`TOOL_SOURCE_CHANGED`, mark kept), a changed policy-allowed tool (the "changed since the call was decided" result), and all three endings, including a second suspension. `ToolLoopResumeMemoryTest` covers the resolver thread with an `async()` read completed on another thread, plus the profile trap fakes.
- **Legacy paths.** `ToolService`, `ToolExecutionRound` and `ToolRoundDecider` have no changes, so `startResume`, `resumeInferenceAndToolsLoop` and the streaming resume paths are untouched. The Outcome records the Quarkus downstream check.

Evidence: the branch is 14 ahead of and 0 behind `upstream/main`, and 0/0 against the fork. I reran the loop and approval tests: 0 failures and 0 errors. `ToolLoopResumeTest` has 42 cases and `ToolLoopResumeMemoryTest` 9, which matches the 51 in the Outcome. No line in the new or changed Java files is longer than 120 characters.

I found one correctness issue (finding 1, low severity, parity with legacy). The rest are test gaps, code smells and nits.

### New findings

1. **A memory read that never completes keeps the claim after cancellation (low, needs a decision).**
   - `resumeLoop` reads memory with `operations.readMessages(memory)` directly. `readHistory()` wraps the same read in `awaitUnlessCanceled`, but the resume path doesn't use it. `whileClaimedAsync` releases the claim only when the step's future completes.
   - Failure scenario: with `async()`, `messagesAsync()` stalls (a slow or hung store), and the caller cancels. The run future is canceled at once, but the claim stays until the read completes. If it never completes, every later resume of that suspension fails with `RESUME_IN_PROGRESS` until the JVM restarts, because the claim set is static.
   - Legacy `ToolService.startResumeAsync` has the same shape, but legacy has no cancellation. The write is different: the Resume row keeps the claim until the write settles, and that stays.
   - Options:
     - (a) Recommended: read through `awaitUnlessCanceled`, for example by reusing `readHistory()`. A cancel during the read releases the claim. Nothing has been written yet, so a released claim is safe. The late read result is dropped, because the canceled copy never reaches `removeSuspension`. Test (`async()`, `ResumeMemory`): cancel while `allowRead` is pending, then a retry with a fresh cancellation succeeds before `allowRead` completes.
     - (b) Keep legacy parity and say in the `run` Javadoc that a resume canceled during its memory read holds the suspension until the read completes.
   - Decided by the user on 2026-12-15: **(a).** Recorded in the PLAN.md Resume row as "Canceled read".
     - `resumeLoop` reads through `readHistory()`, which already wraps the read in `awaitUnlessCanceled` inside `CurrentInvocation.callWith`. A resume always has chat memory, so `readHistory()`'s fallback to the internal history never applies.
     - The `checkCancellation()` at the start of `removeSuspension` stays. It covers a read that completed before the cancellation.
     - Only the read stops waiting. The claim still covers the write until it settles, as the Resume row says.
     - Test in `ToolLoopResumeMemoryTest` (`async()`, `ResumeMemory`): start a resume, cancel while `allowRead` is pending, and assert that the run is canceled. A retry with a fresh cancellation then succeeds (`Completed`, the tool ran once) while the first read is still pending. Then complete `allowRead`, and assert that the first run's late read writes nothing: `replacing` completes only once, for the retry, and memory has the retry's four messages. The retry needs its own `ResumeMemory`, with its read and write already allowed, on the same `stored` memory.

2. **The resume cancellation test's `compensate` parameter changes nothing, and no resume test covers a rollback (test gap).**
   - `cancellation_during_approval_answers_every_call_without_running_tools(boolean compensate)` cancels from `ToolCallDecidedListener` before any tool runs, so compensation on and off behave the same.
   - No test cancels a resume while a resumed tool runs or after it succeeded. That path differs from 03e's because the round is started in `removeSuspension` and `executeResumedRound` switches `unanswered` from suspended to stored.
   - Fix: drop the parameter. Add one test, parameterized over compensation on and off as `ToolLoopCancellationTest` does: two approved `credit` calls, and the first cancels from inside its tool. Assert that memory ends with user, the AI message, call 1's result (rolled back with compensation on, real with it off) and call 2's canceled result. With compensation on, also assert that `onToolCompensated` reports `INVOCATION_CANCELLED`.
   - Decided by the user on 2026-12-15: **fix as suggested.**
     - Drop the `boolean compensate` parameter from `cancellation_during_approval_answers_every_call_without_running_tools`, and keep the compensation setting at its default.
     - Add the resumed-round rollback test to `ToolLoopResumeTest`, so it runs on all three profiles. Parameterize it with an enum (for example `Compensation.ENABLED` and `DISABLED`), not a boolean. The expected text of call 1 is a field of the constant or comes from a switch expression, so the test has no `if`. Follow `ToolLoopCancellationTest.cancelDuringFirstCredit` for the compensable `credit` tool and the wait for the rollback (`await()` until memory has four messages).
     - Assert, chained where the subject is the same: the run is canceled, memory is user, AI message (two calls), call 1's result and call 2's canceled result (`ToolService.cancelledResultMessage` text), and no model request was made. With compensation on, the compensating action ran once and `onToolCompensated` reported `INVOCATION_CANCELLED` for call 1.

3. **`resolution_runs_on_the_caller_before_the_profile_reads_and_replaces_memory` branches on the profile (test smell).**
   - The test runs `if (memory.isAsync()) { ... } else { ... }` with different assertions in each branch. 03e findings 30 and 37 removed this pattern from the loop tests.
   - Fix: split it into a test for `sync()` and `asyncDecisionsOnly()` (a `@MethodSource` without `async()`: the write runs on the caller, and the run is done when `run` returns) and an `async()` test (`@Test` on the async profile: the run waits for the read and the write, and the write runs off the caller).
   - Decided by the user on 2026-12-15: **fix as suggested.** Add a `ScriptedModel` source that returns the two synchronous-memory profiles, next to `executionProfiles`. Name both tests for what each one proves, and give neither an `if` on the profile.

4. **`CanceledRunCleanup` and `DefaultToolLoopRunner` depend on each other (code smell).**
   - `CanceledRunCleanup` static-imports `DefaultToolLoopRunner.prepareCancellationFailureLog` and imports `DefaultToolLoopRunner.StoredToolCalls`. Both were private before 03f and are package-private only for this class. `DefaultToolLoopRunner` in turn creates `CanceledRunCleanup`.
   - Fix: make the dependency go one way. Move `StoredToolCalls` into `CanceledRunCleanup` (it is the cleanup's input) or into its own package-private file. Move `prepareCancellationFailureLog` into `CanceledRunCleanup`, and have `Run.reportCompensation` call it there. Pick the logger: `CanceledRunCleanup`'s own logger (the usual convention), or `LoggerFactory.getLogger(DefaultToolLoopRunner.class)` to keep one log category for the runner. Nothing has been released, so either is fine.
   - Decided by the user on 2026-12-15: **fix, with the dependency running from `DefaultToolLoopRunner` to `CanceledRunCleanup` only.**
     - Move `StoredToolCalls` into `CanceledRunCleanup` as a package-private nested record. `Run.unanswered` keeps using it.
     - Move `prepareCancellationFailureLog` into `CanceledRunCleanup` as a package-private static method. `Run.reportCompensation` calls it there.
     - `CanceledRunCleanup` gets its own `private static final Logger`, the usual convention. Cancellation-cleanup and cancellation-report failures then log under `CanceledRunCleanup`. `DefaultToolLoopRunner` keeps its logger only if something else still uses it; otherwise remove it.
     - Afterward, `CanceledRunCleanup` imports nothing from `DefaultToolLoopRunner`.

5. **The call site repeats the class name, and the constructor derives the operations again (nit).**
   - `new CanceledRunCleanup(round, isRoundCollected, unanswered).cleanUpCanceledRun()` says "cleanup" twice, and the object exists only for that one call.
   - The constructor runs `ToolLoopOperations.from(request.executionProfile())`, though the `ToolLoopRound` it receives was built with the run's `operations`.
   - Fix: a static entry point such as `CanceledRunCleanup.start(round, isRoundCollected, unanswered)` that builds the instance and starts the cleanup, or rename the method to `start()`. Take the operations from the round, or pass them in.
   - Decided by the user on 2026-12-15: **a static entry point, with the operations passed in.**
     - `finishRun` calls `CanceledRunCleanup.start(round, isRoundCollected, unanswered, operations)`, passing the run's `operations`. The constructor becomes private, and the instance method that starts the work becomes private.
     - `ToolLoopRound` gets no new accessor for its operations.

6. **The "canceled suspension" store also runs after a failure (nit).**
   - `failResume` calls `operations.storeMissingSuspensionResults` for a resume that failed, not canceled, after the mark was removed. On the synchronous memory profiles that is `ToolApprovalMarker.storeMissingResultsForCanceledSuspension`.
   - The new Javadoc wording, "an interrupted resume", doesn't say whether a failure counts, and the method name says canceled.
   - Fix: say it in the Javadoc ("for an undelivered suspension that was canceled, or for a resume that failed or was canceled after its mark was removed"). Optionally rename the method, since it is new in this branch (`@Internal`, `@since 1.26.0`). The name could say what differs from the legacy `storeMissingResults`: it never throws and reports failures through the returned future.
   - Decided by the user on 2026-12-15: **fix both the Javadoc and the name.**
     - Rename `ToolApprovalMarker.storeMissingResultsForCanceledSuspension` to `storeMissingResultsWithoutThrowing`, which names what differs from the legacy `storeMissingResults`. Use IntelliJ's rename. The only caller is `ToolLoopOperations.storeMissingSuspensionResults`, and the profile-contract test reaches it through that method.
     - The first Javadoc sentence says when the runner calls it: for an undelivered suspension that was canceled, or for a resume that failed or was canceled after its mark was removed. Keep the "never throws" sentence and the comment about the legacy method.
     - Check that no text in the loop package or the plan still uses the old name, apart from earlier review files, which keep their history.

7. **The `ToolLoopRunner.run` Javadoc says "when the run starts with a request" (nit).**
   - Every run starts with a `ToolLoopRequest`. The sentence means the `firstRequest` start mode. A run started with `firstResponse` also runs a round before its first model call, which has the same threading as a resume, and the Javadoc doesn't mention it.
   - The sentence "Cancellation ends a stored suspension only if the future never delivered it" was removed. The undelivered case is now only implied by "as it does for an undelivered suspension".
   - Suggested text: "With `firstRequest`, the first model call starts on the calling thread. With `firstResponse` or a resume, that round runs first, so with `async()` the first model call starts on the thread that completes the round's last step." Keep the undelivered-suspension rule as its own sentence, next to the new resume sentence.
   - Decided by the user on 2026-12-15: **fix with the suggested text.** Name each start mode with a `{@link}` to its builder method (`firstRequest`, `firstResponse`, `resume`). Restore "Cancellation ends a stored suspension only if the future never delivered it" as its own sentence, followed by the resume sentences.

8. **The resume casts the last message instead of using the checked reply (nit).**
   - `removeSuspension` ignores the `AiMessage` that `suspendedReplyAnsweredBy` returns. `executeResumedRound` then casts `(AiMessage) messages.get(messages.size() - 1)` from the unmarked list. That works because `withoutMark` keeps positions, but the type check now happens in another method.
   - Fix: have `removeSuspension` return a small private record (for example `UnmarkedSuspension(List<ChatMessage> messages, AiMessage reply)`) with the unmarked reply, so `executeResumedRound` needs no cast.
   - Decided by the user on 2026-12-15: **fix with the private record.**
     - `removeSuspension` builds `UnmarkedSuspension` from the unmarked list and its last message. The reply comes from that list, not from the marked reply that `suspendedReplyAnsweredBy` returns, because memory now holds the unmarked one and `missingResults` compares tool calls.
     - `executeResumedRound` takes the record, so there is no cast. Keep the record next to `LoopStep` in `Run`.

9. **The resume code reads its memory three times without a helper (nit).**
   - `request.chatMemory().orElseThrow()` appears in `resumeLoop`, `removeSuspension` and `failResume`, and the read and write each repeat `CurrentInvocation.callWith(invocation, ...)`.
   - Fix: if finding 1 takes option (a), the read moves to `readHistory()`. For the write and the cleanup, add a small accessor (for example `resumeMemory()`), or pass the memory along the chain once.
   - Decided by the user on 2026-12-15: **fix with an accessor.**
     - Add `private ChatMemory resumeMemory()`, which returns `request.chatMemory().orElseThrow()`, with a comment that `build()` requires chat memory for a resume. `resumeLoop`, `removeSuspension` and `failResume` call it.
     - The read uses `readHistory()` (finding 1, option (a)), so `resumeMemory()` serves the write in `removeSuspension` and the store in `failResume`.

10. **Only the resume copies the resolver's list (nit).**
    - `resumeLoop` calls `List.copyOf(resolveStaticTools())`. The other start modes pass the resolver's list as it is.
    - A resolver whose list contains `null` now fails differently in the two modes (`List.copyOf` throws `NullPointerException` on a resume only). The copy has a reason on a resume: the list crosses to the thread that completes the read.
    - Fix: copy in `resolveStaticTools()` for every mode, with a comment saying why, or don't copy anywhere.
    - Decided by the user on 2026-12-15: **copy in `resolveStaticTools()` for every start mode.**
      - Remove the `List.copyOf` from `resumeLoop`. The comment in `resolveStaticTools()` says the copy fixes the resolver's answer at resolution time, because the run can use it on another thread.
      - A resolver that returns `null`, or a list containing `null`, then fails the same way in every start mode. Add one test, parameterized over a `firstRequest` start and a resume (an enum with a switch expression for the setup), that asserts the run fails with `NullPointerException` and that nothing was written to memory. If `createContextForLoop` already rejects `null` with a clearer error, keep that error, and have the copy run after that check.

11. **`Run` now initializes in two phases (code smell, accept or comment).**
    - `initialTools` lost `final`. Both `initialTools` and `tools` stay `null` until `removeSuspension` builds them on a resume, and neither is annotated `@Nullable`. `search` is now held twice, in its own field and in `InitialTools`.
    - This is inherent to resolving later on a resume, and the future chain publishes the writes safely.
    - Fix: a short comment on the two fields saying that a resume sets them in `removeSuspension` before the first round starts. Alternatively, keep `initialTools` final by building the resume's tools before the `Run` exists. That would mean a resume-specific factory, which is probably more change than it's worth.
    - Decided by the user on 2026-12-15: **fix with comments.**
      - Comment the `initialTools` and `tools` fields: the constructor sets them, except on a resume, where `removeSuspension` sets them before the first round starts.
      - `search` has to stay in both places. The `Run` constructor reads `InitialTools::search` from a `reusingToolsOf` result, so `InitialTools` carries the search to a reused run. The `Run` field is needed because a resume has no `InitialTools` when the constructor builds the `ToolService`. Add a one-line comment on the field that says this.

12. **The Outcome doesn't list the refactor of six 03e test files or the new PLAN.md section (process).**
    - 03f changes `ToolLoopCancellationTest`, `ToolLoopCleanupExecutorTest`, `ToolLoopCompensationTest`, `ToolLoopExecutionTest`, `ToolLoopOutputValidationCancellationTest` and `ToolLoopPolicyTest`. Test constructors became named `@BeforeEach` methods, and `memory.add(USER)` moved into `ScriptedModel.createMemoryWithUserMessage()`. PLAN.md also has a new "JUnit test setup" section.
    - The task file says to keep the tests of 03e unchanged. Their behavior is unchanged: every changed test path added `USER` before using the memory, so no test sees different input.
    - If the "JUnit test setup" section came from the user, the refactor applies it. Either way, list these files in the 03f Outcome as a separable change, like the naming-review list, so the user can split them into their own commit.
    - Decided by the user on 2026-12-15: **keep the refactor with 03f and list it.**
      - Add a "Test setup refactor" paragraph to the 03f Outcome in PLAN.md. It names the six files and `ScriptedModel.createMemoryWithUserMessage()`, says which constructors became which `@BeforeEach` methods (`registerToolCompensationListener`, `registerToolExecutionListener`, `registerToolPolicyListeners`), and says that no test's input changed, because every changed path added `USER` before using the memory.
      - It also names the new PLAN.md "JUnit test setup" section as the rule the refactor applies.

### Decisions

- Decided by the user on 2026-12-15: fix every code and test smell, findings 3 to 11, as recorded under each finding, and reopen 03f.
- Decided by the user on 2026-12-15: finding 1 takes option (a), finding 2 is fixed as suggested, and finding 12 keeps the test refactor with 03f, listed in the Outcome. Every finding of this review is now decided.

### Done when

- Findings 1 to 12 are fixed as decided. A resume canceled during its memory read releases the claim, `CanceledRunCleanup` imports nothing from `DefaultToolLoopRunner`, and no 03f test chooses its assertions with an `if` on the profile.
- The `langchain4j` module tests pass, Spotless passes on new files only (not on `ToolApprovalMarker`), and no new or modified line is longer than 120 characters, including in untracked files.
- 03f is unchecked in PLAN.md and `task-03-build-shared-driver.md`, the Outcome heading says "reopened 2026-12-15", and the task file has a new "What to do" bullet and two new "Done when" items. Check them, and 03f again, once the module tests pass and the Outcome records the first review.

## Second review (2026-12-15)

### What was checked

Every first-review decision is in place:
- **1, canceled read.** `resumeLoop` reads through `readHistory()`, so the read goes through `awaitUnlessCanceled`. A cancel during the read fails the claimed step, `whileClaimedAsync` releases the claim, and `finishRun` cleans up nothing because no round has started. `cancellation_during_the_read_releases_the_claim_and_discards_the_late_read` covers it: the retry completes while the first read is pending, and the late read leaves the retry's four messages and never calls `setAsync`. The `ResumeMemory` snapshot makes the late read return the suspension, so the test would catch a late read that went on.
- **2.** The `compensate` parameter is gone. `cancellation_inside_the_first_resumed_tool_skips_the_second_and_honors_compensation` runs on all three profiles with an enum (see finding 15).
- **3.** The resolver-thread test is split into `resolution_and_memory_replacement_finish_on_the_caller_before_run_returns` (`ScriptedModel#synchronousMemoryProfiles`) and `async_resolves_on_the_caller_and_waits_for_the_read_and_replacement_off_the_caller`. Neither test has an `if` on the profile.
- **4 and 5.** `CanceledRunCleanup` owns `StoredToolCalls`, `prepareCancellationFailureLog` and its own logger, and imports nothing from `DefaultToolLoopRunner`. `DefaultToolLoopRunner` no longer has a logger. `start(round, isRoundCollected, unanswered, operations)` is the only entry point, and the constructor and `cleanUpCanceledRun` are private.
- **6.** The method is `storeMissingResultsWithoutThrowing`, and its Javadoc names both callers' situations. Outside the review files, no text in the loop package or the plan still uses the old name.
- **7.** The `run` Javadoc links the three start modes and has the undelivered-suspension sentence on its own line.
- **8 to 11.** `UnmarkedSuspension` replaces the cast in `executeResumedRound` (the cast moved into `removeSuspension`, as decided). `resumeMemory()` serves the write and `failResume`. `resolveStaticTools()` copies in every start mode, and `a_null_tool_list_or_element_fails_before_writing_memory` covers both nulls for `firstRequest` and a resume. `createContextForLoop` has no clearer null check, so the copy's `NullPointerException` is the error. Both late fields and `search` have comments.
- **12.** The Outcome has the "Test setup refactor" paragraph and names the "JUnit test setup" section.
- **Bookkeeping.** 03f is checked in PLAN.md and `task-03-build-shared-driver.md`. The task file's two new Done-when items are checked.

Evidence: the branch is 14 ahead of and 0 behind `upstream/main` (`f73fb3d60`, fetched for this review) and 0/0 against the fork. I reran the loop and approval tests: 1,203 tests in 53 classes, 0 failures, 0 errors. `ToolLoopResumeTest` has 57 cases and `ToolLoopResumeMemoryTest` 9, which matches the Outcome. The surefire reports from the implementing session's full module run (4,723 tests, 19 skipped, 0 failures) are in `target`. No added or changed Java line, tracked or untracked, is longer than 120 characters.

No correctness bugs. Finding 13 needs a decision. The rest are naming, documentation and layout nits.

### New findings

13. **A resume that fails after its tools ran stores "not completed" for those calls (low, needs a decision).**
    - `failResume` calls `storeMissingSuspensionResults` whenever `unanswered` is set. Once `executeResumedRound` switches `unanswered` to `isSuspended == false`, tools may have run and recorded results.
    - Failure scenario (pinned by `a_failed_result_write_after_mark_removal_fills_the_gap_before_reporting_failure`): `weather` runs and returns "rain", the result write fails, and `failResume` then writes "The call was not completed: the invocation failed or was cancelled". If that second write succeeds, the model's next turn sees a call that was not completed, though the tool ran and was not rolled back, so a retry can repeat the side effect. Other failures between execution and the result write, such as a thrown `processToolResults` or `compensateIfNeeded`, end the same way.
    - A cancellation in the same state takes another path: `CanceledRunCleanup` writes the recorded result when one exists (`buildStoredCallsOutcomeAfterCancellation`). After execution starts, a cancel and a failure therefore leave different text in memory.
    - The current behavior matches legacy: `DefaultAiServices` (line 1543) and `AiServiceStreamingResponseHandler` call `ToolApprovalMarker.storeMissingResults` with the same text after a failed resume.
    - Options:
      - (a) Recommended: keep the legacy behavior and write it down, in the PLAN.md Resume row and in the `ToolLoopRequest.Builder.resume` Javadoc. That Javadoc doesn't mention the failure fill yet, and `run` describes only the cancellation fill. The usual trigger is a failed memory write. A normal round that fails the same way stores nothing at all, so changing only the resume would make the two paths differ in a new way.
      - (b) When `isSuspended` is false, store the recorded outcome as the cancellation path does. That changes behavior for blocking, future and streaming resumes when Tasks 04 and 05 migrate them, so it needs a PR note. `buildStoredCallsOutcomeAfterCancellation` would also need a name that fits a failure.
    - Decided by the user on 2026-12-15: **(a), keep the legacy behavior.** Recorded in the PLAN.md Resume row as "Failed resume".
      - `failResume` keeps storing the "not completed" text for every call without a result. Add a comment there saying that this is legacy behavior on purpose.
      - Add to the `ToolLoopRequest.Builder.resume` Javadoc: if the resume fails after its mark was removed, the runner stores a "not completed" result for each call of the resumed response that has none, including calls whose tools already ran, before reporting the failure.
      - No new test. `a_failed_result_write_after_mark_removal_fills_the_gap_before_reporting_failure` already pins the behavior.

14. **`removeSuspension` does more than its name says (naming nit).**
    - Besides checking the round, removing the mark and writing memory, it builds the tool context (`initializeTools`), checks tool sources and starts round 1 (`startRound()`). From the call site in `resumeLoop`, a reader can't tell that the round starts there.
    - Fix: move `startRound()` to the top of `executeResumedRound`, before `unanswered` is set. That changes no behavior. A cancel during the write still reaches `finishRun` after `executeResumedRound` has started the round and set `unanswered`. A write that fails while canceled cleans up nothing either way, because there are no unanswered calls, no started tools and no accumulated executions. Optionally, extract `initializeTools(..)` plus `ensureResumable` into a helper such as `buildResumedTools(response, resolved, messages)`, so `removeSuspension` keeps only the check, the unmarking and the write.
    - Decided by the user on 2026-12-15: **fix both parts.**
      - Move `startRound()` to the first line of `executeResumedRound`, before `unanswered` is set and before its first `checkCancellation()`. The `checkCancellation()` before the write stays in `removeSuspension`.
      - Extract `initializeTools(buildInitialTools(resolved, messages))` and `service.ensureResumable(response, tools)` into `private void initializeResumedTools(ToolApprovalResponse response, List<AiServiceTool> resolved, List<ChatMessage> messages)`. The name starts with "initialize" because the method sets fields and returns nothing. `removeSuspension` calls it right after `suspendedReplyAnsweredBy`, so the order doesn't change: check the round, build the context, check sources, then unmark.
      - `removeSuspension` keeps its name. After the change it checks the round, unmarks and writes.
      - Update the `initialTools`/`tools` field comment if it names `removeSuspension` as the place that sets them.

15. **The compensation enum test still branches on a boolean it derives (test nit).**
    - `var isEnabled = compensation == Compensation.ENABLED;` feeds `compensateOnToolErrors(isEnabled)`, `isError(isEnabled)` and the ternary for `expectedRollbacks`. Finding 2 asked for the enum to carry the expectations so the test doesn't branch.
    - Fix: give `Compensation` the fields the test reads, for example `ENABLED(true, "Tool 'credit' was executed successfully but was rolled back …")` and `DISABLED(false, "credited")`, plus a method such as `List<String> expectedRollbacks(String id)` that returns `List.of(id)` or `List.of()` per constant. The test then reads `compensation.isCompensating`, which also drives `isError`.
    - Decided by the user on 2026-12-15: **fix as suggested.**
      - `Compensation` has two fields, `isCompensating` and `expectedResult`, and a method `List<String> expectedRollbacks(String id)` that uses a switch expression on `this` (`ENABLED -> List.of(id)`, `DISABLED -> List.of()`).
      - The test drops `isEnabled` and both ternaries. It passes `compensation.isCompensating` to `compensateOnToolErrors(..)` and `isError(..)`, and `compensation.expectedRollbacks(firstCall.id())` to the two rollback assertions.

16. **The new `ToolLoopExecutionProfile` Javadoc uses an undefined term (doc nit).**
    - The type Javadoc says "on the synchronous memory profiles". The public API defines no such term, and the `sync()` and `asyncDecisionsOnly()` method Javadocs list `decide`, `add`, `execute` and `validate` but not `messages` or `set`.
    - Fix: name the profiles with `{@link #sync()}` and `{@link #asyncDecisionsOnly()}`. Better still, add `messages` and `set` (and `messagesAsync` and `setAsync` for `async()`) to each profile method's list, so each profile describes its own contract, and drop the type-level sentence.
    - Decided by the user on 2026-12-15: **the fuller fix.**
      - Remove the type-level sentence added in 03f ("A resume reads and replaces memory …").
      - Add the memory methods to each profile method's Javadoc list: `sync()` and `asyncDecisionsOnly()` name `messages` and `set` next to `add`, and `async()` names `messagesAsync` and `setAsync` next to `addAsync`. If a list doesn't say that `set` or `setAsync` is used only by a resume, add "(on a resume)" after it.
      - Javadoc passes with `-Xdoclint:all,-missing -Werror` for the loop package.

17. **The new Outcome paragraphs in PLAN.md are hard-wrapped (doc nit).**
    - From "**First review (2026-12-15).**" to the end of the 03f Outcome, the paragraphs break at about 115 characters. The rest of PLAN.md, including the earlier 03f paragraphs, puts each paragraph on one line. Fix: unwrap them.
    - Decided by the user on 2026-12-15: **fix.** Unwrap every paragraph from "**First review (2026-12-15).**" to the end of the 03f Outcome, one paragraph per line, without changing its words. Write the second-review paragraph the same way.

18. **New declarations sit in odd places (layout nit).**
    - In `CanceledRunCleanup`, the static `prepareCancellationFailureLog` and the nested `StoredToolCalls` record sit between the private constructor and the `start` entry point. Fix: fields, then `StoredToolCalls`, then `start`, then the constructor, then the instance methods, with the shared log helper last (or first among the statics).
    - In `ToolLoopResumeTest`, `StartMode`, `invalidToolResolutions()` and `Compensation` sit between test methods. Fix: move them next to the private helpers at the bottom of the class, or just before the test that uses each one.
    - Decided by the user on 2026-12-15: **fix `CanceledRunCleanup`. `ToolLoopResumeTest` needs no change.**
      - `CanceledRunCleanup` order: the logger and the instance fields, then `StoredToolCalls`, then the package-private statics (`start`, then `prepareCancellationFailureLog`), then the private constructor, then the private methods in call order (`cleanUpCanceledRun`, `createCancellationExecutor`, `handOffInlineExecution`, `storeResultsAndRollBackCanceledRound`, `compensateAfterResultStore`, `writeToChatMemoryIfPresent`). Only the order changes, and Spotless runs on the file afterward.
      - Correction to this finding: the 03e loop tests already put each enum right before the test that uses it (`RecordedResult` and `CancellationExceptionHandling` in `ToolLoopCancellationTest`). `StartMode` with `invalidToolResolutions()` and `Compensation` in `ToolLoopResumeTest` follow that rule, so they stay where they are.

### Decisions

- Decided by the user on 2026-12-15: reopen 03f. Finding 13 keeps the legacy behavior and documents it, as recorded under the finding.
- 03f is unchecked in PLAN.md and `task-03-build-shared-driver.md`, and the Outcome heading says "reopened 2026-12-15". The task file has a new "What to do" bullet and two unchecked "Done when" items.
- Decided by the user on 2026-12-15: fix findings 14 to 18, as recorded under each finding. Finding 18 changes only `CanceledRunCleanup`. Every finding of the second review is now decided.

## Third review (2026-12-15)

### What was checked

Every second-review decision is in place:
- **13, failed resume.** `failResume` changed only by a comment: "Preserve the legacy "not completed" result for unanswered calls, even when the tool already ran." The `ToolLoopRequest.Builder.resume` Javadoc ends with the failure-fill sentence. The PLAN.md Resume row has "Failed resume".
- **14.** `startRound()` is the first line of `executeResumedRound`, before `unanswered` is set and before that method's first `checkCancellation()`. `initializeResumedTools(response, resolved, messages)` builds the context and runs `ensureResumable`. `removeSuspension` calls it right after `suspendedReplyAnsweredBy`. The field comment names `initializeResumedTools`. A cancel during the write still reaches `CanceledRunCleanup` with a started round and a suspended `unanswered`: `cancellation_during_the_write_keeps_the_claim_until_the_mark_is_removed_and_answers_the_call` pins this. Finding 19 covers a failure, rather than a cancel, in the same window.
- **15.** `Compensation` has `isCompensating`, `expectedResult` and `expectedRollbacks(id)`, which switches on `this`. The test has no derived boolean and no ternary.
- **16.** The type-level sentence is gone. `sync()` and `asyncDecisionsOnly()` name `messages` and `set` (on a resume). `async()` names `messagesAsync` and `setAsync` (on a resume).
- **17.** Every paragraph of the 03f Outcome is on one line.
- **18.** The order in `CanceledRunCleanup` matches the decision: the logger and fields, `StoredToolCalls`, `start`, `prepareCancellationFailureLog`, the constructor, then the private methods in call order. `ToolLoopResumeTest` is unchanged.
- **Cleanup state copied at `finishRun`.** `CanceledRunCleanup` copies `isRoundCollected` and `unanswered` when `finishRun` calls `start`. In 03e, the runner read both fields again after `awaitStartedTools()`. The two are equivalent: `finishRun` runs only after the loop future completes, and every write to these fields happens in a stage of that future, so nothing changes them later.
- **Bookkeeping.** 03f is checked in PLAN.md and `task-03-build-shared-driver.md`, the Outcome heading says "(complete)", and every Done-when item in the task file is checked.

Evidence: after a fresh fetch, the branch is 14 ahead of and 0 behind `upstream/main` (`f73fb3d60`), and 0/0 against the fork. I reran the loop and approval tests: 1,203 tests in 53 classes, 0 failures and 0 errors. That includes 512 loop tests, 57 in `ToolLoopResumeTest` and 9 in `ToolLoopResumeMemoryTest`. `spotless:check` (no apply) on the files added since upstream passes. Javadoc with `-Xdoclint:all,-missing -Werror` passes for the loop package and `ToolApprovalMarker`. No added or changed line is longer than 120 characters. The four long lines in `ToolApprovalMarker` come from upstream and are untouched. I did not rerun the full module.

No correctness bug a caller can reach today. Finding 19 needs a decision about robustness. Findings 20 and 21 are nits, and finding 22 is a test gap.

### New findings

19. **Moving `startRound()` opened a window after the mark is removed in which a failure leaves the calls without results (low, needs a decision).**
    - `executeResumedRound` calls `startRound()` before it sets `unanswered`, and `failResume` fills in missing results only when `unanswered` is set. If `startRound()` throws, memory holds the unmarked AI message with no result for any of its calls, and `failResume` writes nothing. The suspension is gone, and the next request in that conversation fails at the provider because tool calls have no results.
    - `startRound()` builds a `ToolLoopRound`, whose constructor calls `ToolService.toolCallPolicy(tools)`. That call validates the context (`ensureToolsAreKnown`, `ensureMethodKey`) and can throw `UnsupportedFeatureException`. Before finding 14, this ran in `removeSuspension` before the write, so the same failure left the mark in place. The second review said the move "changes no behavior". That holds for a cancel but not for a failure.
    - Reachability today is low. `build()` requires a method key whenever approval is on, and `createContextForLoop` gives every executor its tool, so neither check fails on a context the runner built. That leaves unexpected exceptions (a bug, an `Error`) and any check added to `toolCallPolicy` later.
    - Options:
      - (a) Recommended: set `unanswered = new StoredToolCalls(message, true)` before `startRound()`. The legacy fill then covers every step after the write. The cancel path doesn't change: `finishRun` still needs a started round, and a cancel cannot make `startRound()` throw. It is a one-line reorder, plus a word in the comment. No test can make `startRound()` throw without a test hook, so no new test.
      - (b) Start the round before the write again, inside `initializeResumedTools`, so that the policy checks run before the mark is removed, like `ensureResumable`. This reverses half of finding 14.
      - (c) Accept it, and add a comment saying that `startRound()` must not throw on a resume.
    - Decided by the user on 2026-12-15: **(a).**
      - In `executeResumedRound`, set `unanswered = new StoredToolCalls(message, true)` first, then call `startRound()`, then the first `checkCancellation()`. This replaces the order in finding 14's decision ("before `unanswered` is set"). `startRound()` stays in `executeResumedRound`, and `removeSuspension` still doesn't start the round.
      - Reword the comment above the assignment so it covers both endings, for example: "From the write until execution starts, a failure or a cancellation must fill in missing suspension results."
      - No new test, because `startRound()` can't be made to throw without a test hook. The existing resume tests, including the cancel-during-write test, must still pass unchanged.

20. **The new `Run.search` field is an `Optional` (nit).**
    - `private final Optional<ToolSearchService> search` is new in 03f. 03e finding 27 turned the `Optional` field `unanswered` into a `@Nullable` one, because `Optional` is meant for return values. The sibling field `compensableExecutions` is `@Nullable` too.
    - Uses: `search.ifPresent(service::toolSearchService)` in `createToolService`, `new InitialTools(context, search)` in `buildInitialTools`, and `search.isPresent()` when the round's tools are refreshed.
    - Fix: `private final @Nullable ToolSearchService search`, with `search != null` in the two checks and `Optional.ofNullable(search)` for `InitialTools`. `InitialTools` keeps its `Optional` component, which predates 03f. Alternatively, accept it, since the field only mirrors `InitialTools`.
    - Decided by the user on 2026-12-15: **fix.**
      - Declare `private final @Nullable ToolSearchService search`. The constructor sets it with `reused.flatMap(InitialTools::search).or(() -> config.toolSearchStrategy().map(ToolSearchService::new)).orElse(null)`, or an equivalent chain, with one operation per line.
      - `createToolService` and the round's tool refresh check `search != null`. In `createToolService`, set the service's search only when it isn't `null`.
      - `buildInitialTools` passes `Optional.ofNullable(search)` to `InitialTools`, which keeps its `Optional` component.
      - Keep the field comment.

21. **The `ToolLoopRunner.run` Javadoc says "that round runs first" without naming a round first (doc nit).**
    - The text from finding 7 reads: "With `firstResponse` or a `resume`, that round runs first". The sentence before it names a model call, not a round. The first review suggested this wording.
    - Fix: "With `firstResponse`, the round of the supplied response runs first. With a `resume`, the resumed round runs first. Either way, with `async()` the first model call starts on the thread that completes that round's last step." Keep the `{@link}`s.
    - Decided by the user on 2026-12-15: **fix with the suggested text.** Keep the `{@link}` for each start mode and for `ToolLoopExecutionProfile#async()`. The `firstRequest` sentence before it stays as it is. Javadoc must still pass with `-Xdoclint:all,-missing -Werror` for the loop package.

22. **No test covers a failure after the mark was removed but before any tool ran (test gap).**
    - `failResume` has two fill cases. In the first, `unanswered` is suspended: the failure falls between the write and the start of execution. In the second, `unanswered` is stored: execution has started. Only the second has a test (`a_failed_result_write_after_mark_removal_fills_the_gap_before_reporting_failure`). `cancellation_during_approval_answers_every_call_without_running_tools` reaches the first state with a cancel, which goes through `CanceledRunCleanup`, not `failResume`.
    - Fix: add a `ToolLoopResumeTest` case, which runs on all three profiles. Register a `ToolCallDecidedListener` that throws on a registrar with `shouldThrowExceptionOnEventError(true)`, after the suspension, as the cancellation test does. `applyApprovals` fires the event, and neither `ToolRoundDecider` nor the registrar swallows the error once that flag is set. Assert, in this order:
      - the run fails with the listener's error;
      - memory is the user message, the AI message, and a "not completed" result for each call, in call order;
      - no tool ran;
      - no model request was made.
    - Decided by the user on 2026-12-15: **fix as suggested.**
      - Add the test to `ToolLoopResumeTest`, next to `cancellation_during_approval_answers_every_call_without_running_tools`, with a name that says what it proves, for example `a_failure_while_applying_approvals_answers_every_call_without_running_tools`.
      - Use two `weather` calls, as the cancellation test does, so the call order is checked. Count the tool's executions with an `AtomicInteger`.
      - Chain the memory assertions on one subject, as the cancellation test does (`startsWith(USER, pending.aiMessage())`, then the result messages' texts and ids). Use the exact "not completed" text from `ToolLoopResumeMemoryTest.assertMissingResultStored`, not `contains`.
      - The test doesn't wait with `await()`: on every profile, `failResume` finishes its write before the run fails.

### Decisions

- Decided by the user on 2026-12-15: fix findings 19 to 22, as recorded under each finding. Finding 19 takes option (a). Every finding of the third review is decided.
- 03f is reopened. It is unchecked in PLAN.md and `task-03-build-shared-driver.md`, and the Outcome heading says "reopened 2026-12-15". The task file has a new "What to do" bullet and two unchecked "Done when" items.

## Fourth review (2026-12-15)

### What was checked

Every third-review decision is in place:
- **19.** `executeResumedRound` sets `unanswered = new StoredToolCalls(message, true)` first, then calls `startRound()`, then its first `checkCancellation()`. `startRound()` is still not called from `removeSuspension`. The comment reads "From mark removal until execution starts, failure or cancellation must fill in missing results." A `startRound()` failure now reaches `failResume` with `unanswered` set, so the legacy fill covers it. One narrow case remains and needs no action: if a cancellation races a `startRound()` failure, `failResume` skips the fill because the run is canceled, and `finishRun` skips `CanceledRunCleanup` because `currentRound` is still `null`. That needs a `startRound()` failure, which the third review found unreachable on a context the runner built, plus a concurrent cancel.
- **20.** `Run.search` is `private final @Nullable ToolSearchService`. The constructor builds it with `reused.flatMap(InitialTools::search)`, then `.or(..)` and `.orElse(null)`, each on its own line. `createToolService` and `buildNextRequest` check `search != null`. `buildInitialTools` passes `Optional.ofNullable(search)`, and `InitialTools` keeps its `Optional` component. The field comment is kept.
- **21.** The `ToolLoopRunner.run` Javadoc has the decided text: the round of the supplied response runs first for `firstResponse`, the resumed round runs first for `resume`, and "Either way, with `async()` …". The `firstRequest` sentence is unchanged, and the `{@link}`s are kept.
- **22.** `a_failure_while_applying_approvals_answers_every_call_without_running_tools` sits right after the cancellation test and runs on all three profiles. It suspends two `weather` calls with a counting tool, then registers a throwing `ToolCallDecidedListener` on a registrar with `shouldThrowExceptionOnEventError(true)`. It asserts that the run fails with the listener's error (`havingCause().isSameAs(error)`), that memory has four messages starting with `USER` and the unmarked AI message, that both results have the exact "not completed" text in call order, that no tool ran, and that the model got no request. It does not use `await()`.
- **Bookkeeping.** 03f is checked in PLAN.md and `task-03-build-shared-driver.md`, the Outcome heading says "(complete)", the Outcome has the "Third review" and "Verification after the third review" paragraphs, and every Done-when item in the task file is checked.

Evidence: after a fresh fetch, the branch is 14 ahead of and 0 behind `upstream/main` (`f73fb3d60`), and 0/0 against the fork. I reran every test class in the `service.tool.loop` and `service.tool.policy` packages: 1,582 tests in 76 classes, 0 failures, 0 errors, 0 skipped. That includes 515 loop tests, 60 in `ToolLoopResumeTest` and 9 in `ToolLoopResumeMemoryTest`, which matches the Outcome. `spotless:check` (no apply) passes on `CanceledRunCleanup`, `DefaultToolLoopRunner`, `ToolLoopRunner`, `ToolLoopResumeTest` and `ToolLoopResumeMemoryTest`. No line in the loop package's main sources or in the two resume test classes is longer than 120 characters. I did not rerun the full module or the Javadoc doclint check.

No correctness bugs. Findings 23 and 24 are a naming nit and a test nit.

### New findings

23. **`StoredToolCalls.isSuspended` is `true` for a message that is no longer suspended (naming nit).**
    - In 03e the component meant what it says: `decideAndStoreResponse` sets it to `true` only for a message stored with the approval mark. In 03f, `executeResumedRound` sets `new StoredToolCalls(message, true)` for the unmarked reply, after the write that removed the mark. The flag now means "no tool of this message can have run yet, so fill in the marker's 'not completed' text", not "this message is suspended".
    - The only reader is `CanceledRunCleanup.storeResultsAndRollBackCanceledRound` (`else if (unanswered.isSuspended())`). Someone reading it will assume a marked message, and someone changing the suspended branch later (for example to check the mark) would break the canceled resume without a hint. The comment in `executeResumedRound` is the only place that explains the reuse.
    - Options:
      - (a) Recommended: name the choice instead of the state. Replace the boolean with a nested enum in `CanceledRunCleanup`, for example `enum MissingResults { NOT_COMPLETED_TEXT, RECORDED_OUTCOME }`, and make the record `StoredToolCalls(AiMessage message, MissingResults missingResults)`. `decideAndStoreResponse` picks the constant from `suspension.isPresent()`, `executeResumedRound` uses `NOT_COMPLETED_TEXT` and then `RECORDED_OUTCOME`, and the cleanup switches on it. No behavior change and no new test.
      - (b) Keep the boolean but rename it to something true in both places, such as `isBeforeExecution`, and add a one-line comment on the record component.
      - (c) Keep the name and put a comment on the record component saying that a resume uses `true` until its round executes.
    - Decided by the user on 2026-12-15: **(a), the enum.**
      - Add a nested `enum MissingResults { NOT_COMPLETED_TEXT, RECORDED_OUTCOME }` to `CanceledRunCleanup`, declared right before `StoredToolCalls` (the rest of finding 18's member order stays).
      - The record becomes `StoredToolCalls(AiMessage message, MissingResults missingResults)`.
      - `decideAndStoreResponse` picks `NOT_COMPLETED_TEXT` when the message was stored with a suspension and `RECORDED_OUTCOME` otherwise. `executeResumedRound` uses `NOT_COMPLETED_TEXT` before `startRound()` and `RECORDED_OUTCOME` once the approvals are applied, as the boolean did. Keep the comment above the first assignment.
      - `storeResultsAndRollBackCanceledRound` keeps its `unanswered == null` branch first, then a switch on `unanswered.missingResults()` (arrow syntax) replaces the `isSuspended()` branch and the `else` branch. Each branch keeps its body.
      - `failResume` doesn't read the component and stays as it is.
      - No behavior change and no new test. The existing cancellation and resume tests must pass unchanged. Run Spotless on `CanceledRunCleanup` and `DefaultToolLoopRunner`, which are new files.

24. **The "not completed" text is repeated, and two sibling tests check it differently (test nit).**
    - The new test declares `var missingResult = "The call was not completed: the invocation failed or was cancelled";`. `ToolLoopResumeMemoryTest.assertMissingResultStored` repeats the same literal. The test right above the new one, `cancellation_during_approval_answers_every_call_without_running_tools`, checks the same text from the same helper with `allSatisfy(… contains("not completed"))`, and so does `ToolLoopCancellationTest` (line 500). The policy tests each define their own `NOT_COMPLETED` constant (`ToolApprovalUnansweredCallsTest`, `ToolApprovalCancelledSuspensionTest`), and production keeps the text in the private `ToolApprovalMarker.NOT_COMPLETED_RESULT_TEXT`.
    - Fix: add `static final String NOT_COMPLETED = "The call was not completed: the invocation failed or was cancelled";` to `ScriptedModel`, the loop tests' shared fixture, and use it in the new test and in `assertMissingResultStored`. Change the cancellation test in `ToolLoopResumeTest` to the exact-text form the new test uses (`extracting(id, text)` with `tuple`s), so the two neighbors read the same way. `ToolLoopCancellationTest` is 03e code. 03f already touched that file for the test setup refactor, so changing line 500 too is the user's call.
    - Decided by the user on 2026-12-15: **fix as suggested, including `ToolLoopCancellationTest`.**
      - Add `static final String NOT_COMPLETED = "The call was not completed: the invocation failed or was cancelled";` to `ScriptedModel`, after its other shared constants (`USER`, `FIRST`, `ANSWER`, `WEATHER`). Keep the upstream spelling "cancelled", because the text comes from `ToolApprovalMarker`.
      - Use it in `a_failure_while_applying_approvals_answers_every_call_without_running_tools` (drop the local `missingResult`) and in `ToolLoopResumeMemoryTest.assertMissingResultStored`.
      - In `cancellation_during_approval_answers_every_call_without_running_tools`, replace `allSatisfy(… contains("not completed"))` and `extracting(ToolExecutionResultMessage::id)` with `extracting(ToolExecutionResultMessage::id, ToolExecutionResultMessage::text)` and `containsExactly(tuple("1", NOT_COMPLETED), tuple("2", NOT_COMPLETED))`, as in the new test. Keep its `await()`, because a canceled run writes after the future completes.
      - Apply the same exact-text form at `ToolLoopCancellationTest` line 500, keeping that test's other assertions. List this 03e test change in the Outcome.
      - The policy tests keep their own `NOT_COMPLETED` constants, because they are in another package.

### Decisions

- Decided by the user on 2026-12-15: fix findings 23 and 24, as recorded under each finding. Finding 23 takes option (a). Finding 24 includes `ToolLoopCancellationTest`. Every finding of the fourth review is decided.
- 03f is reopened. It is unchecked in PLAN.md and `task-03-build-shared-driver.md`, and the Outcome heading says "reopened 2026-12-15". The task file has a new "What to do" bullet and two unchecked "Done when" items.

## Fifth review (2026-12-15)

### What was checked

Every fourth-review decision is in place:
- **23.** `CanceledRunCleanup` has a nested `enum MissingResults { NOT_COMPLETED_TEXT, RECORDED_OUTCOME }`, declared right before `record StoredToolCalls(AiMessage message, MissingResults missingResults)`. The rest of finding 18's member order is unchanged. `decideAndStoreResponse` picks `NOT_COMPLETED_TEXT` when `suspension.isPresent()` and `RECORDED_OUTCOME` otherwise. `executeResumedRound` uses `NOT_COMPLETED_TEXT` before `startRound()` and `RECORDED_OUTCOME` after the approvals are applied, and the comment above the first assignment is kept. `storeResultsAndRollBackCanceledRound` handles `unanswered == null` first, then uses an arrow `switch` on `unanswered.missingResults()`. Each branch body is unchanged from the 03e `if`/`else`. `failResume` is unchanged. No `isSuspended` reference is left in the loop package or the plan.
- **24.** `ScriptedModel.NOT_COMPLETED` comes right after `WEATHER` and keeps the upstream spelling "cancelled". `a_failure_while_applying_approvals_answers_every_call_without_running_tools` and `ToolLoopResumeMemoryTest.assertMissingResultStored` use it, and the local `missingResult` is gone. `cancellation_during_approval_answers_every_call_without_running_tools` and `ToolLoopCancellationTest.cancellation_before_delivery_ends_the_suspension_and_answers_each_call` (line 500) assert `extracting(id, text)` with `containsExactly(tuple("1", NOT_COMPLETED), tuple("2", NOT_COMPLETED))`. Both keep their `await()`. No loop test checks "not completed" with `contains` anymore. The policy tests keep their own constants.
- **Bookkeeping.** 03f is checked in PLAN.md and `task-03-build-shared-driver.md`, the Outcome heading says "(complete)", and the Outcome has the "Fourth review" paragraphs, which name the `ToolLoopCancellationTest` change, and the "Verification after the fourth review" paragraph. Every Done-when item in the task file is checked.

Evidence: after a fresh fetch, the branch is 14 ahead of and 0 behind `upstream/main` (`f73fb3d60`), and 0/0 against the fork. I reran every test class in the `service.tool.loop` and `service.tool.policy` packages: 515 loop tests and 1,067 policy tests, 0 failures, 0 errors, 0 skipped. That includes 60 in `ToolLoopResumeTest`, 9 in `ToolLoopResumeMemoryTest` and 78 in `ToolLoopCancellationTest`, which matches the Outcome. `spotless:check` (no apply) passes on `CanceledRunCleanup`, `DefaultToolLoopRunner`, `ScriptedModel`, `ToolLoopCancellationTest`, `ToolLoopResumeTest` and `ToolLoopResumeMemoryTest`. No added line in the module's diff, and no line in `CanceledRunCleanup` or the two resume test classes, is longer than 120 characters. I did not rerun the full module or the Javadoc doclint check.

No correctness bugs. Findings 25 to 27 are style and test nits.

### New findings

25. **`storeResultsAndRollBackCanceledRound` now returns early (style nit).**
    - The 03e version was `if (stored == null) { return … } else if (stored.isSuspended()) { return … } else { return … }`, so every branch returned its result. Finding 23 turned it into `if (unanswered == null) { …; return …; }` followed by `return switch (…)`. The `null` branch is now a guard-clause return that interrupts the main flow, which the "No early returns" rule in AGENTS.md and the "Return directly from branches" rule both avoid.
    - Fix: put the switch in an `else` branch: `if (unanswered == null) { … return compensateAfterResultStore(…); } else { return switch (unanswered.missingResults()) { … }; }`. No behavior change.
    - Decided by the user on 2026-12-15: **fix as suggested.** Keep the `null` branch first and its body as it is, and move the `return switch` into the `else` branch with its two arms unchanged. No behavior change and no new test.

26. **The statically imported enum constants read like `String` constants (readability nit).**
    - `DefaultToolLoopRunner` statically imports `MissingResults.NOT_COMPLETED_TEXT` and `RECORDED_OUTCOME`, so the call sites read `new StoredToolCalls(message, NOT_COMPLETED_TEXT)`. Nearby names are actual strings: `ToolApprovalMarker.NOT_COMPLETED_RESULT_TEXT` in production and `ScriptedModel.NOT_COMPLETED` in the tests. A reader can take `NOT_COMPLETED_TEXT` for the text itself rather than a choice of how to fill.
    - The same file qualifies its other enum constant (`CompensationReason.INVOCATION_CANCELLED` in `reportCompensation`) and imports `StoredToolCalls` as a nested type rather than statically.
    - Options:
      - (a) Recommended: import `CanceledRunCleanup.MissingResults` (like `StoredToolCalls`), drop the two static imports, and write `MissingResults.NOT_COMPLETED_TEXT` and `MissingResults.RECORDED_OUTCOME`. In `decideAndStoreResponse` the qualified ternary goes past 120 characters, so assign it to a local first (`var missingResults = suspension.isPresent() ? MissingResults.NOT_COMPLETED_TEXT : MissingResults.RECORDED_OUTCOME;`) and pass that.
      - (b) Keep the static imports. The record component type already says what the argument is.
    - Decided by the user on 2026-12-15: **(a).**
      - In `DefaultToolLoopRunner`, drop the two static imports and import `dev.langchain4j.service.tool.loop.CanceledRunCleanup.MissingResults` next to the `StoredToolCalls` import.
      - `executeResumedRound` writes `new StoredToolCalls(message, MissingResults.NOT_COMPLETED_TEXT)` and `new StoredToolCalls(message, MissingResults.RECORDED_OUTCOME)`, keeping the comment above the first one.
      - `decideAndStoreResponse` assigns the choice to a local `missingResults` first (`suspension.isPresent() ? MissingResults.NOT_COMPLETED_TEXT : MissingResults.RECORDED_OUTCOME`) and passes it to `new StoredToolCalls(stored, missingResults)`.
      - `CanceledRunCleanup`'s switch arms stay unqualified, as Java requires.
      - No behavior change and no new test. Run Spotless on `DefaultToolLoopRunner`, and keep every line within 120 characters.

27. **Three `ToolLoopResumeTest` cases repeat the counting `weather` tool (test nit).**
    - `a_changed_approved_tool_stops_the_whole_round_before_removing_the_mark`, `cancellation_during_approval_answers_every_call_without_running_tools` and `a_failure_while_applying_approvals_answers_every_call_without_running_tools` each declare `var executions = new AtomicInteger()` and the same five-line `scriptedTool("weather", …)` that counts and returns "rain". `ToolLoopResumeMemoryTest` keeps `executions` as a field for the same purpose.
    - The two approval neighbors also set up differently: the cancellation test suspends with `WEATHER` and resumes with the counting tool, while the failure test suspends and resumes with the counting tool. Both work, because the suspending run never executes the tool, but a reader has to check that.
    - Fix: add a `private final AtomicInteger executions` field and a `createCountingWeatherTool()` helper (or a field holding the tool), use it in the three tests, and let the cancellation test suspend with the same tool it resumes with, as its neighbor does. No assertion changes.
    - Decided by the user on 2026-12-15: **fix as suggested, with the helper.**
      - Add `private final AtomicInteger executions = new AtomicInteger();` to `ToolLoopResumeTest`'s fields and a private `createCountingWeatherTool()` that returns the `weather` tool which increments `executions` and returns "rain", placed with the other private helpers.
      - In the three tests, drop the local `executions` and the local tool, and use `var weather = createCountingWeatherTool();`.
      - `cancellation_during_approval_answers_every_call_without_running_tools` creates the tool before `suspendRound` and suspends with `weather` instead of `WEATHER`, as `a_failure_while_applying_approvals_answers_every_call_without_running_tools` does.
      - No assertion changes. All three tests still run on all three profiles. Run Spotless on `ToolLoopResumeTest`.

Considered, no action:
- If `failResume`'s "not completed" write fails, `unanswered` stays set (the `thenRun` that clears it is skipped). A cancel racing that failure would then make `CanceledRunCleanup` write again. This needs a failed memory write plus a concurrent cancel, the helpers only write when the message is still last apart from its results, and 03e's `failRound` has the same shape. No action.
- `continueAfterRound` casts `(RunEnding) step` after an `instanceof NextModelResponse` pattern. A `switch` with type patterns over the sealed `LoopStep` would be cleaner, but the module targets Java 17, where that is a preview feature. No action.

### Decisions

- Decided by the user on 2026-12-15: fix findings 25, 26 and 27, as recorded under each finding. Finding 26 takes option (a). Every finding of the fifth review is decided.
- 03f is reopened. It is unchecked in PLAN.md and `task-03-build-shared-driver.md`, and the Outcome heading says "reopened 2026-12-15". The task file has a new "What to do" bullet and two unchecked "Done when" items.

## Sixth review (2026-12-15)

### What was checked

Every fifth-review decision is in place:
- **25.** `storeResultsAndRollBackCanceledRound` keeps the `unanswered == null` branch first, with its body unchanged, and returns the `switch` from the `else` branch. Both arms are unchanged. No branch returns early.
- **26.** `DefaultToolLoopRunner` imports `CanceledRunCleanup.MissingResults` next to `StoredToolCalls`, with no static import from `CanceledRunCleanup`. `executeResumedRound` writes `MissingResults.NOT_COMPLETED_TEXT` (the comment above it is kept) and `MissingResults.RECORDED_OUTCOME`. `decideAndStoreResponse` assigns the choice to a local `missingResults`, one operand per line, and passes it to `new StoredToolCalls(stored, missingResults)`. The switch arms in `CanceledRunCleanup` stay unqualified.
- **27.** `ToolLoopResumeTest` has the `private final AtomicInteger executions` field and a private `createCountingWeatherTool()` next to `buildWeatherResult`. The three tests use `var weather = createCountingWeatherTool();` and declare no local counter or tool. The approval cancellation test suspends and resumes with the same tool. No assertion changed.
- **Constructor placement.** The task file's last "What to do" bullet is applied: `CanceledRunCleanup` declares the logger, the fields, `MissingResults`, `StoredToolCalls`, the private constructor, then `start`, `prepareCancellationFailureLog` and the private methods in call order. The Outcome records it under "Constructor placement". This bullet supersedes the order in finding 18's decision, which this file still records as it was decided. No "Done when" item names the bullet, but the last two cover the step's verification.
- **Bookkeeping.** 03f is checked in PLAN.md and `task-03-build-shared-driver.md`, the Outcome heading says "(complete)", and the Outcome has the "Fifth review", "Constructor placement" and "Verification after the fifth review" paragraphs. Every "Done when" item in the task file is checked.

Evidence: after a fresh fetch, the branch is 14 ahead of and 0 behind `upstream/main` (`f73fb3d60`), and 0/0 against the fork. I reran every test class in the `service.tool.loop` and `service.tool.policy` packages: 1,582 tests, 0 failures, 0 errors, 0 skipped. That includes 515 loop tests, 60 in `ToolLoopResumeTest`, 9 in `ToolLoopResumeMemoryTest` and 78 in `ToolLoopCancellationTest`, which matches the Outcome. `spotless:check` (no apply) passes on the 42 Java files added since upstream. No added line in the module's diff, and no line in an untracked file, is longer than 120 characters. I did not rerun the full module or the Javadoc doclint check.

I also reread the whole 03f diff with fresh eyes: the resume chain (`resumeLoop`, `removeSuspension`, `executeResumedRound`, `failResume`), its interplay with `finishRun` and `CanceledRunCleanup`, the claim release in `ToolRoundDecider.whileClaimedAsync`, the profile memory methods, the public Javadoc, and both resume test classes. No correctness bugs. Findings 28 and 29 are naming and test nits.

### New findings

28. **Three 03f method names read as another action or scope (naming nit).**
    - `DefaultToolLoopRunner.startModelRound()` (line 219). 03f moved the old `runLoop` body here. It starts round 1, gets the first response, and then runs the whole loop to its `ToolLoopResult`, so "start model round" names only its first step. It also doesn't pair with its sibling: `runLoop` reads `request.resume().map(this::resumeLoop).orElseGet(this::startModelRound)`. Suggested name: `startLoop()`.
    - `DefaultToolLoopRunner.resumeMemory()` (line 245). It reads like the verb phrase "resume the memory". It returns the chat memory and throws if there is none, like its neighbor `requireCurrentRound()`. Suggested name: `requireChatMemory()`. The first review (finding 9) proposed `resumeMemory()`, so this corrects my own suggestion.
    - `ToolLoopResumeTest.resumeRequestBuilder(..)` (line 568, 17 call sites). It has the same verb reading: it creates a builder and resumes nothing. Suggested name: `createResumeRequestBuilder(..)`, which matches `createCountingWeatherTool()` in the same class and `buildResumeRequest(..)` in `ToolLoopResumeMemoryTest`.
    - Fix: rename all three with IntelliJ. No behavior change. The task file's first-review bullet ("add `resumeMemory()`") and the review file keep the old names, as the 03f Outcome did for `storeMissingResultsWithoutThrowing`.
    - Decided by the user on 2026-12-15: **fix as suggested.**
      - Rename `DefaultToolLoopRunner.startModelRound()` to `startLoop()`, `DefaultToolLoopRunner.resumeMemory()` to `requireChatMemory()`, and `ToolLoopResumeTest.resumeRequestBuilder(..)` to `createResumeRequestBuilder(..)`, with IntelliJ so every call site follows.
      - Keep the comment in `requireChatMemory()` and each method's position in its class.
      - Name the three renames in the 03f Outcome. The task file's earlier bullets and this review file keep the old names.
      - No behavior change and no new test. Run Spotless on `DefaultToolLoopRunner` and `ToolLoopResumeTest`, and keep every line within 120 characters.

29. **`ToolLoopResumeMemoryTest` writes the same thing two ways (test nit).**
    - `ResumeMemory.addAsync` returns `CompletableFuture.failedFuture(failure)` in one branch and the statically imported `completedFuture(null)` in the other (lines 290 and 293). Fix: statically import `failedFuture` as well, as the production classes do.
    - The two retry requests are built differently: `buildResumeRequest(retryMemory).toBuilder()` with one call per line (lines 110 to 112), and `request.toBuilder().cancellation(new CompletableFuture<>()).build()` on one line (line 138). Fix: write the second one per line like the first. A shared helper isn't worth it for two uses.
    - No assertion changes. Run Spotless on the file.
    - Decided by the user on 2026-12-15: **fix as suggested.**
      - Add `import static java.util.concurrent.CompletableFuture.failedFuture;` and write `return failedFuture(failure);` in `ResumeMemory.addAsync`.
      - In `cancellation_during_the_write_keeps_the_claim_until_the_mark_is_removed_and_answers_the_call`, write the retry as `request.toBuilder()`, `.cancellation(new CompletableFuture<>())` and `.build()`, one call per line, like the retry in `cancellation_during_the_read_releases_the_claim_and_discards_the_late_read`. No shared helper.
      - No assertion changes. Run Spotless on `ToolLoopResumeMemoryTest`, and keep the per-line layout if Spotless accepts it.

Considered, no action:
- `orTimeout(5, TimeUnit.SECONDS)` in `ToolLoopResumeTest` and `ToolLoopResumeMemoryTest` repeats the `TIMEOUT` value. The literal appears 16 times in eight loop test files, six of them from 03d and 03e, so 03f follows the package convention.
- Many 03f lines keep two or more chained calls on one line, for example `publish.toBuilder().toolSource(ToolSource.mcp("other")).build()` and `ChatResponse.builder().aiMessage(message).build()`. That conflicts with the "one operation per line" preference, but the committed 03a–03e code has more than 150 such lines, and Spotless accepts both layouts. Changing it only in 03f would make the package inconsistent. If you want it, it belongs in a package-wide pass, not in 03f.
- `removeSuspension` still casts the last unmarked message to `AiMessage`. That is where the first review's finding 8 decision put it, and the legacy `ToolService.resumeStart` does the same after `suspendedReplyAnsweredBy` checked it.
- A failure while processing the resumed round's results (a failed result write or compensation) still reaches `failResume` with `RECORDED_OUTCOME` set, so the calls whose tools ran get the "not completed" text. That is the legacy behavior decided in finding 13 and documented on `ToolLoopRequest.Builder.resume`. A failure in a later model call reaches `failResume` with `unanswered` already `null`, so it only propagates.

### Decisions

- Decided by the user on 2026-12-15: fix findings 28 and 29, as recorded under each finding. Every finding of the sixth review is decided.
- 03f is reopened. It is unchecked in PLAN.md and `task-03-build-shared-driver.md`, and the Outcome heading says "reopened 2026-12-15". The task file has a new "What to do" bullet and two unchecked "Done when" items.

## Seventh review (2026-12-15)

### What was checked

Every sixth-review decision is in place:
- **28.** No `startModelRound`, `resumeMemory` or `resumeRequestBuilder` is left in the source tree. `runLoop` reads `request.resume().map(this::resumeLoop).orElseGet(this::startLoop)`. `requireChatMemory()` keeps its comment and its position next to `resumeLoop`, and `failResume` and `removeSuspension` call it. `ToolLoopResumeTest.createResumeRequestBuilder(..)` keeps its position at the end of the class. The task file's earlier bullets and this file keep the old names, as decided.
- **29.** `ToolLoopResumeMemoryTest` statically imports `failedFuture` next to `completedFuture`, and `ResumeMemory.addAsync` writes `return failedFuture(failure);`. Both retry requests are built one call per line. The write-cancellation test also names its first request `originalRequest`. That rename isn't in the decision, but the Outcome lists it and explains why (Spotless keeps the per-line layout with it). No assertion changed.
- **Bookkeeping.** 03f is checked in PLAN.md and `task-03-build-shared-driver.md`. The Outcome heading says "(complete)", and the Outcome has the "Sixth review" and "Verification after the sixth review" paragraphs, which name the three renames. Every "Done when" item in the task file is checked.

Evidence: after a fresh fetch, the branch is 14 ahead of and 0 behind `upstream/main` (`f73fb3d60`), and 0/0 against the fork. I reran every test class in the `service.tool.loop` and `service.tool.policy` packages: 1,582 tests, 0 failures, 0 errors, 0 skipped. That includes 515 loop tests, 60 in `ToolLoopResumeTest`, 9 in `ToolLoopResumeMemoryTest` and 78 in `ToolLoopCancellationTest`, which matches the Outcome. `spotless:check` (no apply) passes on `DefaultToolLoopRunner`, `CanceledRunCleanup`, `ScriptedModel`, `ToolLoopResumeTest` and `ToolLoopResumeMemoryTest`. No changed test file is left with an unused `USER` or `MessageWindowChatMemory` import after the setup refactor. I did not rerun the full module or the Javadoc doclint check.

I also reread the whole 03f diff with fresh eyes: the resume chain (`resumeLoop`, `removeSuspension`, `initializeResumedTools`, `executeResumedRound`, `failResume`, `continueAfterRound`), how it hands off to `finishRun` and `CanceledRunCleanup`, the profile memory methods, the public Javadoc (`ToolLoopRunner.run`, `ToolLoopRequest.Builder.resume`, `ToolLoopExecutionProfile`, `ToolApprovalMarker.storeMissingResultsWithoutThrowing`), both resume test classes and the 03e test setup refactor. No correctness bugs and no new findings.

### New findings

None. 03f can stay checked.

Considered, no action:
- **Could `failResume`'s fill race the cancellation cleanup?** No. If cancellation arrives while `failResume` is writing the "not completed" results, the run future is canceled at once, but `CanceledRunCleanup.start` runs only in `finishRun`. That happens after `propagateAfterCleanup` has waited for the write, which by then has set `unanswered` to `null`. The cleanup sees `unanswered` still set only when the write failed, and then it retries through the helper's last-message guard. If cancellation lands between the failure and `failResume`'s check, the cleanup stores the recorded outcome. That matches "A cancellation in the same state still stores the recorded results" in the Resume row.
- **What if a resume is canceled and `startRound()` throws?** Since finding 19, `executeResumedRound` sets `unanswered` before `startRound()`. If `startRound()` threw while the run was also canceled, `failResume` would skip the fill because of the cancellation. `finishRun` would skip the cleanup because `currentRound` is still `null`. The calls would then have no results. This needs both a cancellation and a `startRound()` failure at the same moment. `startRound()` only builds the round and its gatekeepers from config that `build()` already validated, so no realistic input makes it fail. That's not worth a `currentRound` special case.
- **Odd line wraps.** Some 03f lines wrap although the joined line would fit in 120 characters. Examples: `return executeRound(` / `context, ...` in `executeResumedRound`, `var replacement =` / `publish.toBuilder()...` and `createResumeRequestBuilder(..)` / `.build();` in `ToolLoopResumeTest`. These are Palantir's own break choices for chains and long arguments, and `spotless:check` passes, so a hand-joined line would be reformatted back.
- **Leftover memory setup.** The 03b–03d test files still use `MessageWindowChatMemory.withMaxMessages(10)` followed by `memory.add(USER)` in five places: `ToolLoopRunnerTest` lines 111, 243 and 486, `ToolLoopAsyncTest` line 306 and `ToolRoundGatekeeperTest` line 86. They could use `ScriptedModel.createMemoryWithUserMessage()`. Finding 12 kept the refactor to the six 03e files that 03f touched, and the Outcome says so. If you want the rest, it belongs in a package-wide pass or 03g, not in 03f.
- The repeated `orTimeout(5, TimeUnit.SECONDS)`, single-line builder chains and the `AiMessage` cast in `removeSuspension` are unchanged from the sixth review's "Considered, no action" items.

### Decisions

None needed. Every 03f finding (1–29) is implemented and verified. 03f stays checked.
