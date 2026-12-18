# Tool loop audit fixes

## Batch 1 — Findings 1, 3, 6, 8

December 18, 2026 · [Read-only audit](read-only-audit.md) · [Issue 7218](https://github.com/langchain4j/langchain4j/issues/7218)

### Starting point

The checkout at `1e428b069` already had 40 modified tracked files, the audit and a local PR draft. The SHA-256 of `git diff --binary 98887945e` matched the audited tree (`40ad86a62ee42b54ecb2c35220163bea9e7e87d87fabcdb199cf1e0d85384a0d`). I saved copies of the affected files for comparison. I read the four findings, the three Java probes and the framework cancellation fixture before editing code.

Java paths below are relative to `dev/langchain4j/service/` under the `langchain4j` module's main or test source root. Original line references refer to the audited tree.

### Confirmed causes

- **1** — `DefaultAiServices.java:1739–1764` kept a live memory view across the started event and provider lookup. `tool/ToolService.java:1784` interpreted disappearance of the marker as a framework claim even when another resume had consumed it.
- **3** — `tool/ToolService.java:1826–1833` passed prepared tools into a fresh service created at `tool/loop/DefaultToolLoopRunner.java:93–100,178–188`. Its empty registry meant `tool/ToolService.java:2209–2220` lost the registered annotation both when a descriptor was missing and when a framework supplied its own action.
- **6** — `tool/loop/DefaultToolLoopRunner.java:62–64` returned before recording unanswered calls at lines 375–378. After a framework claim, the marker was already gone and `tool/ToolService.java:1733–1744` assigned cancellation repair to the runner.
- **8** — `tool/ToolService.java:1380–1386` compared captured and live flags before provider lookup. The matching path read the live flag again at lines 1271–1290 after lookup. An empty provider could then select the shared empty context. `DefaultAiServices.java:2333–2336` skipped its method key and `tool/loop/ToolLoopRequest.java:630–631` correctly rejected the request.

### Decisions and compatibility

The user approved A for each of the four decisions before production edits. For each A and B below, supported public/protected and externally callable `@Internal` signatures remain binary and source compatible. This is a source review of the affected signatures. No project-wide compatibility check was run in this batch.

| Finding | A · approved | B · considered | Observable impact |
| --- | --- | --- | --- |
| 1 | Snapshot history and let `isClaimedByFramework` check the immutable reply. | Tag the context. Copying it would break the existing framework identity assertion. Mutating it risks stale claims on reuse. | A preserves virtual dispatch and rejects the losing core resume. Framework callers continue to pass the unmarked reply from `startResume` or `startResumeAsync`. Undocumented mixed inputs follow the reply. Both options require a history snapshot. |
| 3 | Carry an immutable `registeredCompensatingActions` map through `ToolServiceContext` copies. | Pass the same map through `InitialTools` and new internal bridge methods into each runner service. This adds cross-package wiring and reprompt state. | Both restore registered annotation priority over a programmatic action. A keeps the executor, descriptor, return behavior and guardrail maps intact. Fabricating missing descriptors would weaken policy validation, so neither option does that. The changed lookup helper is package-private and compiled together with its callers. |
| 6 | Limit the pre-cancellation fast exit to requests without a framework claim. | Write missing results at bridge entry. This duplicates cleanup scheduling and misses a decorator canceling before delegation. | A applies the runner's existing cancellation cleanup even on entry and maintains the fast exit for ordinary canceled runs. Both restore writes for the reported case. Non-cancellation failures after a framework claim remain the framework's responsibility. |
| 8 | Bind the captured flag for synchronous virtual dispatch, keyed by service and invocation. Save and restore it like `CurrentInvocation`. | Snapshot at three-argument `createContext` entry. This bypasses the four-argument `createContextForLoop` override and leaves a window before a framework calls `super`. | Both handle the provider probe. A preserves the existing override path for matching flags and the explicit path for differing flags. Nested contexts keep their own settings. Live search and guardrail bindings and method-key validation are unchanged. |

### Verification notes

- The live-view fixture implements `messagesAsync`, `addAsync` and `setAsync` because the default memory methods reject asynchronous use. The inner resume completes deterministically during provider lookup. The losing future exposes the same rejection as the blocking call through an `ExecutionException`.
- The existing framework-first test checks the original context's identity and covers pre-recorded calls. The existing during-transfer test already checks one actual result per ID. The new pre-dispatch test shares its cancellation assertion and checks both placeholder results, zero executions and zero decision events.
- The first full offline build was blocked by the sandbox when `langchain4j-core` tried to open a local HTTP server in `UtilsTest.java:278`. The rerun used the same Maven command with permission to bind sockets.
- During the run, the untracked source audit changed independently of this batch. Its SHA-256 changed from `870397f9…` to `1af98dad…`. I rechecked the four finding sections. The requested changes remained the same. I left the audit untouched.

### Implementation and review

Line numbers in this section refer to the resulting working tree.

- **Finding 1, single-use resume.** `DefaultAiServices.java:1731–1742` copies history before validating the suspension, firing events or calling providers. Both blocking and future dispatch retain that snapshot. `tool/ToolService.java:1802–1819` checks the reply's approval attribute. Core's marked reply still requires the runner to claim and reread memory. Only the unmarked framework reply takes the already-claimed path.
- **Finding 3, annotated undo.** `tool/ToolService.java:1856–1881` snapshots the registered annotated actions separately from framework bindings. `tool/ToolServiceContext.java:41,58,81,218–220,294,362,506–509` stores them immutably and preserves them in copies. `tool/ToolExecutionRound.java:1290–1291` passes the actual context. `tool/ToolService.java:2085,2251–2285` checks the original registration, then the prepared annotation, then the descriptor action. The same lookup serves the existing unguarded result path.
   - **Additional decision approved by the user.** A requires a current executor for a captured annotation. B would match the upstream lookup by name even if the framework omitted the executor. Both preserve binary and source compatibility for supported and `@Internal` APIs. A preserves the audited branch's behavior for an absent executor. B risks registering undo for a successful response from the unknown-tool handler. The lookup at `tool/ToolService.java:2261–2265` checks the current bindings so dynamic additions still count. The original service's direct-round lookup is unchanged.
   - **Empty contexts.** Copying `ToolServiceContext.Empty.INSTANCE` would lose its subtype while retaining its immutable call list. A later policy decision could try to append to that list. `tool/ToolService.java:1868–1870` leaves this singleton intact. No empty-provider call-limit behavior was changed.
- **Finding 6, cancellation after a claim.** `tool/loop/DefaultToolLoopRunner.java:61–70` keeps the early cancellation return only when no claim is attached. A claimed round records unanswered calls and starts its round before the cancellation check at lines 381–384. The existing cleanup at lines 450–453 fills missing results once. It runs asynchronously and can finish after the canceled future. The single progression loop at line 476 is unchanged.
- **Finding 8, captured approval.** `tool/ToolService.java:130–133,1294–1305,1394–1413` uses a private thread-local binding only across the synchronous override chain. The service and invocation must both match. A `finally` block restores any outer binding or removes the value on success and failure. Context selection and provider approval validation use the same captured flag. No relaxation of method-key validation was necessary.

### Permanent regression tests

| Finding | Test file and line | New method |
| --- | --- | --- |
| 1 | `AiServiceToolLoopDispatchTest.java:160` | `overlapping_resumes_with_live_history_execute_the_approved_tool_only_once` (blocking and future) |
| 3 | `tool/FrameworkToolContextCompensationTest.java:72` | `a_framework_context_without_descriptors_rolls_back_with_the_registered_annotation` |
| 3 | `tool/FrameworkToolContextCompensationTest.java:88` | `a_framework_action_cannot_replace_the_registered_annotation_in_the_compensation_callback` |
| 3 | `tool/FrameworkToolContextCompensationTest.java:117` | `registered_annotations_leave_an_empty_framework_context_unchanged` |
| 3 | `tool/FrameworkToolContextCompensationTest.java:130` | `a_successful_unknown_tool_response_does_not_register_undo_for_an_absent_executor` |
| 3 | `tool/FrameworkToolContextCompensationTest.java:149` | `a_registered_annotation_does_not_exempt_a_framework_executor_from_approval_checks` |
| 6 | `tool/framework/FrameworkToolLoopTest.java:485` | `canceling_an_unclaimed_resume_before_dispatch_leaves_the_suspension_available` |
| 6 | `tool/framework/FrameworkToolLoopTest.java:516` | `canceling_a_claimed_resume_before_dispatch_stores_each_result_once_without_running_tools` |
| 8 | `AiServiceToolLoopDispatchTest.java:353` | `clearing_the_live_policy_during_provider_lookup_keeps_approval_for_unknown_tools` (blocking and future) |
| 8 | `AiServiceToolLoopDispatchTest.java:374` | `enabling_approval_during_lookup_cannot_admit_a_tool_that_requires_it` |
| 8 | `AiServiceToolLoopDispatchTest.java:398` | `nested_context_creation_in_a_framework_override_restores_the_outer_approval_setting` |

### Maven commands and results

I ran Maven from the repository root with the default Temurin JDK 25.0.5.1 and Java 17 compilation target. The commands below omit only shell log redirection and exit-code handling.

**Focused command** (runs 1 and 2)

```sh
./mvnw -B -ntp -o -pl langchain4j -am -Dsurefire.failIfNoSpecifiedTests=false '-Dtest=AiServiceToolLoopDispatchTest,FrameworkToolContextCompensationTest,FrameworkToolLoopTest' test
```

1. Before production edits, the build failed as expected in 20.095 seconds. Of 100 tests, 5 failed assertions and 3 reported errors, with none skipped. Both outer live-view resumes succeeded. The missing-descriptor probe skipped undo and the callback probe called the programmatic action. The pre-canceled claim had no results after ten seconds. Clearing the live policy lost the method key in both modes, and the nested override returned the empty singleton. The missing-descriptor approval check passed.
2. After the initial production changes, the same 100 tests passed in 10.257 seconds with no failures, errors or skips. The review subsequently added the empty-context and absent-executor cases, the reverse approval change with failure cleanup, and unclaimed cancellation.

**Full offline command** (runs 3 and 4)

```sh
./mvnw -B -ntp -o -pl langchain4j -am test
```

3. Sandbox run failed in 15.340 seconds. Core reported 2,291 tests, 0 failures, 1 socket error and 5 skips. Maven stopped before the target module.
4. The same command outside the sandbox finished with **BUILD SUCCESS** in 4 minutes 4 seconds. All 10 reactor projects succeeded. Surefire reported 8,370 tests across the reactor, 8,301 passed, 69 skipped, 0 failures and 0 errors. The `langchain4j` module reported 5,227 tests, 5,208 passed and 19 skipped. The HTTP and OpenAI test logs included simulated error responses. Their suites passed.

The target module compiled after the review edits. Its final Surefire reports show 46 tests in `AiServiceToolLoopDispatchTest`, 8 in `FrameworkToolContextCompensationTest` and 50 in `FrameworkToolLoopTest`. All 104 passed with no skips, including all 13 cases from the 11 new methods.

`git diff --check` passed. I compared the working tree against the saved starting files. Batch edits cover five production files, three test files and this new log. I left the other findings, documentation, original audit and PR draft alone. No Spotless apply, commits or remote changes were made.

## Batch 2 — Findings 2, 4, 5, 9

December 18, 2026 · [Read-only audit](read-only-audit.md) · [Issue 7218](https://github.com/langchain4j/langchain4j/issues/7218)

The working tree at `1e428b069` included Batch 1 and other uncommitted edits. I saved its tracked diff and the Batch 1 log before editing. I read the four findings, the appendix's `PublisherOverflowAuditTest` and the Batch 1 notes. Java paths are relative to `dev/langchain4j/service/` under the module's main or test source root. Cause references use the starting tree. Implementation and test references use the resulting tree.

### Causes and decisions

The user approved option A for Findings 2, 5 and 9 before edits to those paths. All options below preserve binary and source compatibility for supported public/protected APIs and externally callable `@Internal` APIs. This assessment is based on the signatures and source, without a separate Revapi run.

- **2 · Publisher overflow.** `AiServiceStreamingEventPublisher.java:246–267,302–305,332–342,435–438` forwarded a tube error without stopping the runner. Mutiny Zero 1.3.1 calls `onError` on overflow without running `whenCancelled`. Canceling the model subscription alone could not stop a completed response from progressing through `tool/loop/DefaultToolLoopRunner.java:659–666,714–728,850–853`.
  - **A, approved.** Use the existing cancellation future to claim a runner error by completing normally with its cause. An independent tube error cancels an active run and uses the captured listener registrar. The future still completes with null for a delivered answer or approval. A decorator inspecting the undocumented normal completion value can now see the cause on failure. `ToolLoopRequest.cancellation()` promises a wildcard future and distinguishes cancellation from normal completion.
  - **B, considered.** A separate private terminal claim would preserve the null value but require synchronization with the cancellation future and buffered delivery. Both options keep an existing runner error primary and prevent further dispatch on independent failure. Overflow now permits cancellation cleanup of earlier work. A runner error by itself does not trigger cancellation rollback.

- **4 · Cancellation during input validation.** `tool/ToolExecutionRound.java:562–580` invoked the executor unconditionally after successful blocking validation. Both `sync()` and `asyncDecisionsOnly()` use that path. The asynchronous path already checked cancellation at lines 647–659. The requested behavior was explicit. I mirrored the check at the point of invocation and retained the existing distinction between recording a validated request and entering the executor. Marking the entire attempt skipped would be inaccurate because callbacks or validation may already have run. A tool that ran and threw still keeps its error. This changes the observable effect of cancellation during validation and preserves supported public/protected and `@Internal` binary and source compatibility.

- **5 · Delayed rollback.** `tool/loop/ToolTurnMemory.java:51–106` trusted an equal prefix before checking whether the window still held the original user object. After a follow-up starts, `tool/loop/DefaultToolLoopRunner.java:905,922–925` has cleared `unanswered` and included the reply and results in the next round's preceding history. Checking only the separate pending reply would miss that case.
  - **A, approved.** Check unique retained identity and verify the turn. Count copied matches at or before the original position before checking retained history. Eviction can move a turn earlier. An identical later append cannot move it later. This preserves `TokenStreamDeliveryTest.copied_identical_turns_keep_their_own_results` and declines both plausible positions in the shifted six-message window. Unidentifiable turns keep their stored contents and still receive external compensation.
  - **B, considered.** Reject every duplicate copy. This is simpler but loses valid first-turn repair when a later identical turn was appended. Neither option changes the stored format.
- **9 · Final processor submission.** `TokenStreamDelivery.java:127–138` submitted the final task without checking which path owned delivery. `AiServiceTokenStream.java:391–410,516–559` could report the throw even after success, or let a queued task validate and drain buffered partials after an error.
  - **A, approved.** Guard only the final submission with an atomic claim like the one used by `tool/loop/CanceledRunCleanup.java:110–131`. A losing queued task does nothing. If the task started, a late nonfatal throw is logged at WARN and no second outcome is delivered. A fatal processor error still follows the fatal path.
  - **B, considered.** Claim all outcomes in `AiServiceTokenStream.deliverOutcome`. This could also change how direct callback failures are classified and would allocate state on paths with no submission. A leaves inline delivery outside the processor, runner error precedence and the fatal-error boundary intact.

### Implementation, review and edge cases

- **2.** `AiServiceStreamingEventPublisher.java:238–253,274–289,301–306,322–339` uses one subscription future. Delivery cancels it before notifying the listener and subscriber of overflow. An error from the runner first claims the unwrapped cause. A second error, including invalid demand from inside the error listener, cannot displace that cause. The publisher still claims success only upon delivery. `tool/loop/DefaultToolLoopRunner.java:603–613,721,852` already checks cancellation on the way from the intermediate response to execution. Lines 430–453 already arrange cleanup, including late cancellation. No extra runner branch was needed.
  - **Follow-up decision, A approved.** A review found that Mutiny Zero's `TubeBase.drainLoop` calls its termination hook after `onError` returns. An error listener configured to throw prevented model subscription cancellation even after the runner had stopped. The additional test reproduced it. A moves resource references to the subscriber at `AiServiceStreamingEventPublisher.java:242–243`. Lines 252–253, 263–272, 326–333, 389–395 and 505–508 stop the model and validation before error callbacks and keep the termination hook for other paths. Atomic removal prevents duplicate cancellation and the registration checks cover late arrivals. B would log and absorb nonfatal listener exceptions. Both keep supported and `@Internal` binary and source compatibility. A changes resource cancellation timing on independent failure and preserves the opt-in propagation contract of `AiServiceListenerRegistrar.java:87–97` in core. B would relax that contract and still depend on the subscriber returning normally.
  - The appendix probe now uses the existing controlled publisher and direct executor. One requested event and two partials fill the one-slot buffer. The intermediate response for an unannounced credit overflows it. The test verifies one model invocation, zero tool executions, the same overflow for listener and subscriber and a canceled result in memory. The eager variant leaves a second announced call pending and verifies one undo, no new work and no completion, including when the error listener throws.
- **4.** `tool/ToolExecutionRound.java:562–568` checks cancellation after validation and before `invokeToolExecutor`. Lines 148–150 and 1200–1206 still use actual executor entry to distinguish an unexecuted call from a tool failure. The test runs without a policy or compensation to expose even a single unwanted execution. It also checks memory and zero follow-up calls in all profiles.
- **5.** `tool/loop/ToolTurnMemory.java:29–40,56–95` constructs the expected turn, including a pending reply when present. It checks unique user identity first and can use a unique AI reply when the user object was reused. A mismatched retained turn is rejected. Lines 97–129 check the copied candidates, original prefix, possible retained suffix and system message. Checking uniqueness before the suffix prevents an earlier duplicate from winning just because the prefix changed. An intact prefix with a missing reply cannot borrow an older equal reply.
  - The six-message test pauses undo, appends a third equal turn and verifies that the window is still equal by value even though its first object changed. In the copying store the two plausible positions are indistinguishable. In both stores undo runs once. No concurrent write during the cleanup read and write is involved.
  - Remaining limits include a store that replaces every object with a single indistinguishable equal turn at the same position. There is no durable turn ID. The existing small-window fallback can identify a pending reply without its user by reference. If the follow-up was already pending and the user alone disappears during cleanup, the complete preceding turn may no longer be verifiable. Cleanup conservatively declines that rewrite. The change adds no persistent IDs or concurrency guarantees.
- **9.** `TokenStreamDelivery.java:139–160` claims the submission before running the task or propagating a scheduling failure. A fatal throw also prevents an unstarted queued task from running. The existing `AiServiceTokenStream.java:391–410` boundary retains the original runner failure when applicable. No global change to `reportFailure` or callback behavior was needed. A silently discarded task still cannot report its own rejection.
- **Documentation.** `AiServiceStreamingEventPublisher.java:97–98`, `AiServices.java:759` and `docs/docs/tutorials/non-blocking.md:129–130` describe overflow cleanup. `docs/docs/tutorials/tool-guardrails.md:1092` covers blocking input validation. `docs/docs/tutorials/tools.md:2470–2474` explains retained and copied turns. `AiServiceTokenStreamParameters.java:312–314` and `docs/docs/tutorials/ai-services.md:724–726` explain nonfatal executor throws after acceptance.

### Permanent regression tests

| Finding | Test file and line | New method |
| --- | --- | --- |
| 2 | `StreamingToolLoopTest.java:197` | `publisher_overflow_stops_tool_dispatch` (from the appendix) |
| 2 | `StreamingToolLoopTest.java:232` | `publisher_overflow_stops_the_model_and_rolls_back_an_earlier_eager_call` (ordinary and throwing listeners) |
| 2 | `StreamingToolLoopTest.java:281` | `a_publisher_delivery_failure_cannot_replace_an_already_reported_runner_error` |
| 4 | `tool/loop/ToolLoopCancellationTest.java:1140` | `cancellation_during_input_validation_prevents_tool_execution_and_the_follow_up` |
| 5 | `tool/loop/ToolLoopCancellationTest.java:390` | `delayed_rollback_after_window_eviction_rewrites_only_an_identifiable_turn` (retained objects and copies) |
| 5 | `tool/loop/ToolLoopCancellationTest.java:449` | `a_unique_reply_identifies_the_turn_when_the_same_user_object_is_reused` |
| 5 | `tool/loop/ToolLoopCancellationTest.java:463` | `a_missing_reply_in_copied_history_cannot_be_repaired_using_an_earlier_equal_reply` |
| 5 | `tool/loop/ToolLoopCancellationTest.java:474` | `a_retained_user_message_does_not_identify_a_replaced_reply` |
| 9 | `TokenStreamDeliveryTest.java:893` | `a_processor_that_accepts_the_final_handoff_then_throws_delivers_only_one_outcome` (queued and inline) |

### Maven commands and results

I ran the Maven wrapper from the repository root with Temurin 25.0.5.1 and Java 17 compilation. Commands omit only shell log redirection and result reporting.

1. Before the Finding 4 production change, two of three cases failed in 8.903 seconds. The synchronous tool paths recorded both validation and credit. The asynchronous control passed.

```sh
./mvnw -B -ntp -o -pl langchain4j -am -Dsurefire.failIfNoSpecifiedTests=false '-Dtest=ToolLoopCancellationTest#cancellation_during_input_validation_prevents_tool_execution_and_the_follow_up' test
```

2. After the change, 138 tests passed in 9.788 seconds with no failures, errors or skips. These included all three new cases and both error policies for a tool that runs and throws `CancellationException`.

```sh
./mvnw -B -ntp -o -pl langchain4j -am -Dsurefire.failIfNoSpecifiedTests=false '-Dtest=ToolLoopCancellationTest,ToolExecutionRound*Test' test
```

3–4. Focused publisher, memory and final delivery regressions, before and after the initial changes.

```sh
./mvnw -B -ntp -o -pl langchain4j -am -Dsurefire.failIfNoSpecifiedTests=false '-Dtest=StreamingToolLoopTest#publisher_overflow_stops_tool_dispatch+publisher_overflow_stops_the_model_and_rolls_back_an_earlier_eager_call+a_publisher_delivery_failure_cannot_replace_an_already_reported_runner_error,ToolLoopCancellationTest#delayed_rollback_after_window_eviction_rewrites_only_an_identifiable_turn+a_retained_user_message_does_not_identify_a_replaced_reply,TokenStreamDeliveryTest#a_processor_that_accepts_the_final_handoff_then_throws_delivers_only_one_outcome' test
```

3. All 14 cases failed assertions in 18.695 seconds. The unannounced credit ran, the earlier eager credit had no compensation after ten seconds, and reentrant invalid demand replaced the model error for the subscriber. All three profiles rewrote the later turn in both stores and accepted a different reply. The queued processor delivered validation and a partial after the error. The inline processor delivered an error after the answer.
4. The same 14 cases passed in 9.403 seconds with no failures, errors or skips. Subsequent review simplified the window test to start from a supplied first response and separated the copied history checks.

5–6. Affected unit tests with reactor dependencies, including the publisher compatibility suites.

```sh
./mvnw -B -ntp -o -pl langchain4j -am -Dsurefire.failIfNoSpecifiedTests=false '-Dtest=*Streaming*Test,*TokenStream*Test,*Publisher*Test,*Loop*Test,ToolRoundGatekeeperTest,ToolExecutionRound*Test,*Memory*Test,*ToolCompensation*Test,ToolApproval*Test,AiServiceListenerRegistrarSwapTest,DeferredSubscriptionTest' test
```

5. The sandbox run stopped after 5.556 seconds in `langchain4j-http-client-jdk`. Both HTTP publisher TCK fixtures failed to bind WireMock to a local socket. Surefire counted those startup errors plus one TestNG engine error. The target module had not run.
6. The same command with local socket access succeeded in 3 minutes 27 seconds. The reactor reported 2,689 tests, 2,625 passed, 64 skipped, 0 failures and 0 errors. The `langchain4j` module reported 2,369 tests, 2,350 passed and 19 skipped. OpenAI fixture logs included simulated HTTP errors. Their suites passed. This run preceded the resource cleanup follow-up and additional test cases.

7–8. Throwing error listener and two additional memory cases.

```sh
./mvnw -B -ntp -o -pl langchain4j -am -Dsurefire.failIfNoSpecifiedTests=false '-Dtest=StreamingToolLoopTest#publisher_overflow_stops_the_model_and_rolls_back_an_earlier_eager_call,ToolLoopCancellationTest#a_unique_reply_identifies_the_turn_when_the_same_user_object_is_reused+a_missing_reply_in_copied_history_cannot_be_repaired_using_an_earlier_equal_reply' test
```

7. Before moving resource cleanup, seven of eight cases passed in 8.956 seconds. Only the throwing listener case failed. The model cancellation future remained incomplete. The original overflow reached the subscriber and the configured listener exception propagated.
8. With cleanup before notification, all eight passed in 9.447 seconds with no failures, errors or skips.

9. Final service and memory suites with local socket access. The package filters include both AI Service publisher TCKs and avoid rerunning unrelated HTTP client and provider tests from run 6.

```sh
./mvnw -B -ntp -o -pl langchain4j -am -Dsurefire.failIfNoSpecifiedTests=false '-Dtest=**/service/**/*Test,**/memory/**/*Test' test
```

**BUILD SUCCESS** in 1 minute 35 seconds. The `langchain4j` module reported 5,000 tests, 4,981 passed, 19 skipped, 0 failures and 0 errors. Core passed 15 more tests, giving 5,015 tests, 4,996 passed and 19 skipped across the reactor. I checked the final Surefire XML for every new test method. All 24 cases from the nine methods passed without skips. The three changed suites reported 85 tests in `StreamingToolLoopTest`, 120 in `ToolLoopCancellationTest` and 54 in `TokenStreamDeliveryTest`, all passing.

`git diff --check` passed. The saved starting diff confirms the batch changed four implementation files, two additional Java files for Javadoc, three test files and four tutorial files, plus this log. The first 89 lines of this file match the saved Batch 1 log byte for byte. I left the source audit, other findings and unrelated working-tree edits intact. No commits or remote changes were made.

## Batch 3 — Findings 7, 10, Spotless, Docs & Verification

December 18, 2026 · [Read-only audit](read-only-audit.md) · [Issue 7218](https://github.com/langchain4j/langchain4j/issues/7218)

I read Batches 1 and 2 first. The checkout at `1e428b069` included those edits and other uncommitted changes. I saved the existing log, PR draft and `git diff --binary 98887945e` (SHA-256 `db6c73ac73b963a7e9d18a9477df7467b909ac5a87548307451cb22e1b65ee2c`). Both local main references pointed to `98887945e`. Java paths below start at `dev/langchain4j/service/` in the main or test source root of `langchain4j`. Cause references use the start of Batch 3. Implementation references use the resulting files.

### Confirmed causes and approved decisions

The user approved A for both findings and for the follow-up before the corresponding edits. Each A and B below preserves binary and source compatibility for supported public/protected and externally callable `@Internal` APIs. The implementation changes one package-private signature and adds a package-private helper. The earlier branch-wide internal removals described in [PR.md](PR.md) remain outside this batch.

**7 · Policy history.** At `tool/ToolService.java:1313–1319`, an empty static result, no dynamic providers or search and disabled approval selected the singleton even with a policy. `tool/loop/DefaultToolLoopRunner.java:176–181` kept it. Its immutable list at `tool/ToolServiceContext.java:85` cannot hold this invocation's calls. `tool/policy/ToolRoundDecider.java:199–202,388` and `tool/ToolService.java:755–758` deliberately skip reading or updating it. `tool/policy/LimitCallsPolicy.java:63–66,79–80` cannot require approval and uses the greater count from memory and the loop. Without the latter, a two-message window let a third unknown call through a limit of two.

- **A, approved.** Reserve the singleton for contexts without a policy or approval. Allocate history both in the service and when a framework supplies the singleton to a runner with captured policy settings. Direct framework callers now see a regular context for a policy alone. Earlier calls, including denials, continue to count after eviction. A new invocation gets independent history. An empty dynamic provider already took the regular path.
- **B, considered.** Allocate only in the runner. This preserves the old context identity for direct callers but leaves framework-managed rounds vulnerable to the same undercount.
- **Review follow-up, A approved.** A streaming decorator can return a cached draft without delegating. `tool/loop/ToolLoopContexts.java:227–234` then builds a lazy reprompt source, and `StreamingToolLoopAdapter.java:317–334` reuses that source for sibling retries. Allocating only inside each retry lost the previous retry's count in all three profiles with an explicitly prepared singleton. Share `InitialTools.withPolicyHistory(config)` between both initialization sites. **B** would allocate in the request builder. It could leak counts between independent runs of the same built request.

**10 · Explicit verdict identity.** `tool/loop/ToolCallResponseVerdict.java:24–32` promised the supplied instance. `tool/loop/ToolLoopRound.java:176–191` threw that instance into the same handler as a direct gatekeeper throw. `tool/loop/DefaultToolLoopRunner.java:622–627` passed false for identity preservation. Line 434 unwrapped a supplied `CompletionException`, leaving its suppressed errors on a wrapper the caller did not receive.

- **A, approved.** Return an explicit rejection from the package-private `findToolCallResponseError`, following the neighboring `findAnnouncementPositionError` convention. Reuse the existing preservation path only for a returned verdict. The runner future exposes the identical wrapper with its suppressed errors. No relaxation of the contract was necessary.
- **B, considered.** Preserve all response check failures with one flag. That would also change which exception a caller observes when a gatekeeper throws a `CompletionException` directly. The direct-throw control confirms that path still exposes its cause.

### Implementation and edge cases

- **7.** `tool/ToolService.java:1313–1319` now requires the absence of a policy to share the singleton. `tool/loop/DefaultToolLoopRunner.java:99–107,177–181,254–263` installs the policy during tool binding, retains the invocation's initial tools for reuse and copies regular contexts with the same call list. `tool/loop/ToolLoopResult.java:613–620` creates a fresh regular context for a supplied singleton when a policy or approval needs it, preserving search. Copying the singleton with `toBuilder()` would copy its immutable list. `tool/loop/ToolLoopContexts.java:230–234` applies the same helper to the lazy streaming source. No changes were required to the decider, limit algorithm, suspension eligibility or round budget. A resume can reconstruct only earlier calls still in memory.
- **10.** `tool/loop/ToolLoopRound.java:176–192` returns the first explicit failure as an `Optional<RuntimeException>`. Null verdicts still fail and exceptions thrown by checks still propagate. `tool/loop/DefaultToolLoopRunner.java:617–629` now passes true for explicit verdicts and false for throws. Lines 765–783 and 837–848 settle started tools and attach secondary errors to the supplied exception before the marker at lines 1009–1021 protects it across completion stages. Lines 427–433 remove that marker exactly once. The tests check the runner's `handle` and `join` behavior. Other adapters and `Future.get()` retain their own exception handling.

### Permanent regression tests

The appendix's `EmptyProviderAuditTest` became a parameterized case in the existing call-limit suite using its search tool, two-message memory, three requests and counting unknown-tool handler. No standalone audit class remains. All eight methods below ran 19 cases in the final focused run.

| Finding | Test file and line | Method and coverage |
| --- | --- | --- |
| 7 | `tool/policy/ToolApprovalCallLimitsTest.java:352` | `an_empty_provider_preserves_the_call_limit_after_memory_eviction` (static and dynamic, one and four lookups respectively) |
| 7 | `tool/policy/ToolApprovalCallLimitsTest.java:386` | `a_policy_that_cannot_require_approval_gets_fresh_history_per_invocation_with_an_empty_provider` (denied-call counts 0, 1, 2, then 0) |
| 7 | `tool/ToolServiceTest.java:52` | `a_call_limit_keeps_separate_histories_for_empty_tool_contexts` |
| 7 | `tool/loop/ToolLoopPolicyTest.java:241` | `a_reprompt_shares_the_call_limit_when_a_framework_supplies_the_empty_context` (three profiles) |
| 7 | `tool/loop/ToolLoopPolicyTest.java:274` | `reprompts_of_a_cached_answer_share_the_call_limit_with_an_empty_prepared_context` (three profiles) |
| 10 | `tool/loop/ToolRoundGatekeeperTest.java:164` | `a_failure_verdict_preserves_the_supplied_completion_exception` (three profiles) |
| 10 | `tool/loop/ToolRoundGatekeeperTest.java:179` | `a_completion_exception_thrown_by_a_response_gatekeeper_is_unwrapped` (three profiles) |
| 10 | `tool/loop/ToolLoopAnnouncementTest.java:505` | `a_failure_verdict_suppresses_an_eager_tool_failure_on_the_supplied_completion_exception` (three profiles, existing suppressed error followed by a delayed tool error, cause unchanged) |

### Focused verification

Maven commands ran from the root with Temurin 25.0.5.1 and Java 17 compilation. Commands omit log redirection and shell exit reporting.

```sh
./mvnw -B -ntp -o -pl langchain4j -am -Dsurefire.failIfNoSpecifiedTests=false '-Dtest=ToolApprovalCallLimitsTest,ToolServiceTest,ToolLoopPolicyTest,ToolRoundGatekeeperTest,ToolLoopAnnouncementTest' test
```

1. Before production edits, **BUILD FAILURE** in 9.255 seconds, exit 1. Of 238 tests, 12 failed, 0 errors and 0 skipped. The static handler ran three times. The custom policy saw no loop history, the direct context dropped its call and the framework reprompt exceeded the limit in all three profiles. Six verdict cases exposed the cause. The dynamic provider and directly thrown wrapper controls passed.
2. After the initial changes, **BUILD SUCCESS** in 9.606 seconds, exit 0. All 238 passed with no skips.
3. The cache follow-up alone before sharing the helper failed in 9.037 seconds, exit 1. All three cases failed assertions, with 0 errors and 0 skips. The second retry ran the unknown-tool handler again.

```sh
./mvnw -B -ntp -o -pl langchain4j -am -Dsurefire.failIfNoSpecifiedTests=false '-Dtest=ToolLoopPolicyTest#reprompts_of_a_cached_answer_share_the_call_limit_with_an_empty_prepared_context' test
```

4. After sharing the helper and formatting the selected additions, the first command passed in 9.807 seconds, exit 0. All ten reactor projects succeeded. All **241 tests passed**, with 0 failures, errors or skips.

### Spotless on new files only

The selection in [PLAN.md](PLAN.md#spotless-on-new-files-only) contained 59 Java files, 28 production and 31 test. Batches 1–3 added cases in existing suites, including suites created on this branch. There were no untracked Java files or added POMs. Upstream files with new cases stayed outside the selection.

```sh
{ git diff --name-only --diff-filter=A upstream/main -- 'langchain4j/src/**/*.java' langchain4j/pom.xml; git ls-files --others --exclude-standard -- 'langchain4j/src/**/*.java' langchain4j/pom.xml; } > "/private/tmp/7218-b3.zm8pQZso/added.txt"
newFiles=$(awk -v root="$PWD/" '{print "\\Q" root $0 "\\E"}' "/private/tmp/7218-b3.zm8pQZso/added.txt" | paste -sd, -)
wc -l "/private/tmp/7218-b3.zm8pQZso/added.txt"
if [ -n "$newFiles" ]; then ./mvnw -B -ntp -o -pl langchain4j -Pspotless "-DspotlessFiles=$newFiles" spotless:check; fi
```

- Initial check, exit 1 in 2.480 seconds. Four additions needed formatting, `ToolTurnMemory`, `AiServiceToolLoopDispatchTest`, `StreamingToolLoopTest` and `ToolLoopCancellationTest`.
- I used the same explicit selection with `spotless:apply spotless:check` per the plan. The first pass changed those four files plus `ToolLoopPolicyTest` and passed in 2.495 seconds. After the cache follow-up, the second pass changed only `DefaultToolLoopRunner` and passed in 2.218 seconds. Both exited 0. SHA-256 comparisons of all 552 tracked Java and POM files in the module before and after each pass confirmed the other 493 files were untouched.
- Final standalone Spotless 3.12.0 check, exit 0 in 2.079 seconds. All 59 were clean, 59 cache hits and 0 changes needed. No project-wide Spotless run. The previous audit's project-wide result covered a different selection.

### Documentation and PR draft

- [PR.md](PR.md) now describes all three batches. It covers the marked reply and single-use claim, registered compensation priority and its current-executor requirement, pre-dispatch cancellation after a framework claim, captured approval through provider lookup, per-turn counts, publisher overflow and error precedence, cancellation during input validation, delayed repair of copied turns, final response processor races and explicit gatekeeper errors. It retains the offer to restore the eight older stream methods. It separates the previous internal signature inventory and integration audit from this batch's verification.
- [PLAN.md](PLAN.md) now distinguishes a marked reply from a live history view, records the policy requirement for an empty context and corrects the earlier claims about compensation storage, direct-round coverage and approval capture.
- Updated `tools.md`, `tool-approval.md`, `ai-services.md`, `non-blocking.md`, `guardrails.md` and `_guardrails-extension-points.mdx`. The prepared context and captured configuration should use the same tool guardrail service. The per-turn count spans reprompts even when the model round budget starts over. The blocking validation check in `tool-guardrails.md` was already documented in Batch 2. A local heading check verified all four newly linked tutorial anchors.
- `AiServiceTokenStreamParameters.java:291–292` limits model-thread delivery to unbuffered partials. The processor may replay buffered responses. Other Javadoc changes cover the runner future, per-invocation history, resume counts, compensation, cancellation, output validation and partial announcements. Strict Javadoc on 30 sources passed with no output, exit 0. I used the focused Surefire report's classpath for the six named sources and the 24 files in the loop package.

```sh
s=langchain4j/src/main/java/dev/langchain4j/service
d=/private/tmp/7218-b3.zm8pQZso
classpath=$(python3 -c "from xml.etree.ElementTree import parse;print(parse('langchain4j/target/surefire-reports/TEST-dev.langchain4j.service.tool.loop.ToolLoopPolicyTest.xml').find('properties/property[@name=\"java.class.path\"]').get('value'))")
javadoc -quiet --release 17 -private -Xdoclint:all,-missing -Werror -tag 'implSpec:a:Implementation Requirements:' -tag 'implNote:a:Implementation Note:' -tag 'apiNote:a:API Note:' -classpath "$classpath" -d "$d/javadoc" "$s"/{AiServiceTokenStreamParameters,AiServiceStreamingEventPublisher,AiServices,TokenStream}.java "$s"/tool/ToolService.java "$s"/tool/policy/ToolCallPolicy.java "$s"/tool/loop/*.java
```

**Inherited limits, documented only.** A store that persists a new approval marker and then throws can strand an undelivered approval. Reconciliation on removal covers a different write. Canceling a TokenStream while validating a finished reprompt's answer can leave its tool effects in place. Partial announcements with an offset can execute a call twice and misattribute its first result. The original audit did not rerun that last case. No changes to those behaviors or external issue filings were made. The docs also flag ambiguity after eviction, an indistinguishable same-position copy and concurrent memory writes during cleanup.

### Full verification

```sh
./mvnw -B -ntp -T4 -fae -DembeddingsSkipDownload test
```

**BUILD SUCCESS** in 05:21 min (wall clock), exit 0. All 127 reactor projects succeeded. The 106 Maven test summaries reported 17,331 executions, 17,204 passed, 127 skipped, 0 failures and 0 errors. Counts include both executions of the test module. The main module reported 5,270 tests, 5,251 passed and 19 skipped. Its 15 loop suites passed all 712 cases. I checked Surefire XML by method for all three batches. All 56 cases from 28 methods passed without skips (13, 24 and 19 cases respectively). The OpenAI HTTP fixtures logged simulated errors and their tests passed. The build ran with local socket and dependency access because earlier batches confirmed that the sandbox blocked local HTTP servers.

```sh
./mvnw -B -ntp -fae -T3 -DskipTests -DskipITs -DembeddingsSkipDownload -Dmaven.javadoc.skip=true verify
```

**BUILD SUCCESS** in 01:12 min (wall clock), exit 0. All 127 projects succeeded using coverage from the unit run. Revapi 0.15.1 ran 125 check goals and logged 108 comparisons. Of those, 107 used earlier artifacts, including `langchain4j-core` and `langchain4j` against 1.25.0. The internal `langchain4j-docu-chatbot-updater` had only snapshot candidates and compared against an empty archive. Revapi excludes `@Internal`. No compatibility filters or exceptions were added. This run skipped tests and integration tests as requested. It does not supersede the audit's 16 integration failures or errors and two incomplete classes.

```sh
git diff --check 98887945e
```

Passed with no output, exit 0. The untracked PR draft and audit log also passed a separate whitespace check. The first 29,367 bytes of this file match the saved Batches 1 and 2 byte for byte. I compared the tracked changes with the starting snapshot. This batch changed the plan, six tutorial files, 15 production Java files and eight test files, including four files changed only by the scoped formatter. The draft and this log remain local. I left the source audit and unrelated changes untouched. No commit, push or external PR update was made.
