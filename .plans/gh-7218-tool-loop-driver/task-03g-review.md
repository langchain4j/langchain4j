# Review of Task 03g (#7218): framework proof and wrap-up

Review of the uncommitted Task 03g work on `gh-7218-tool-loop-driver`, written 2026-12-15. This file lives next to the task file. The user decides whether to commit it, which findings to fix, and whether to reopen 03g. 03g and Task 03 are checked in PLAN.md, `task-03-build-shared-driver.md` and the task file.

## Session rules (unchanged from the task file)

- Run the routine in PLAN.md "Before each task and step" first.
- Leave everything uncommitted for the user's review. No PR.
- Do not change a decision while implementing. Raise any conflict with the user.
- Run Spotless on new files only.
- Keep the existing loops untouched (Build strategy row).
- Run the `langchain4j` module tests before reporting done.

## First review (2026-12-15)

### What was checked

The uncommitted work is: the new `FrameworkToolLoopRunnerTest`, one Javadoc sentence each in `ToolLoopConfig.Builder.toolGuardrailService` and `ToolLoopModelInvoker.invoke`, the Task 03g and Task 03 Outcomes in PLAN.md, and the checkboxes.

- **Framework test (group 7).** `dev.langchain4j.service.tool.framework.FrameworkToolLoopRunnerTest` sits next to `FrameworkToolLoopTest` and `FrameworkWholeLoopDelegationTest`. It imports only public types. None of them, or the members it calls, is `@Internal`: `AiServiceTool`, `ToolExecution`, `ToolCompensatingAction.from`, `InvocationContext`, `ToolGuardrailService.builder`, `ToolOutputGuardrailResult` and the `loop` types. Tools arrive only through the static resolver. The first test delivers the response on a framework worker. It proves the runner owns the next-round decision (second invoker call on the worker, with the guarded result) and guardrail execution (the output guardrail runs once and rewrites the result). The second test proves it owns cancellation: the run is canceled, the eager tool is rolled back, and there is no follow-up model call. This meets Task 03's first criterion.
- **Determinism.** I traced both tests for races. In test 1, everything after delivery runs inline on the single framework thread. The tool runs inline because no tool executor is configured. The second model call is queued behind the delivery task on the same executor, and nothing blocks. In test 2, `propagateCancellation(request.cancellation(), result)` cancels the run future synchronously, so `isCancelled()` right after `cancel(false)` is safe. The rollback waits for the started tool to settle, so the `"reserved"` result is deterministic.
- **Public internal list.** The diff against `upstream/main` adds exactly 15 member-level `@Internal` annotations. They match the Outcome table. Every one except `executeToolsOrThrow` is called from `service.tool.loop` (see finding 2). No other existing type or member changed visibility. `ToolSearchExecutor.executeAsync` is an override on a private type.
- **Javadoc.** `javadoc -Xdoclint:missing` over `service.tool.loop` and `CompensatedToolExecution` reports no member without a comment. The only warnings are 77 missing `@return` and 23 missing `@param` tags, which the plan excludes on purpose (`-missing`). Every public type and nested builder carries `@Experimental`.
- **Bookkeeping.** The branch is 15 ahead of and 0 behind `upstream/main` (`f73fb3d60`), and HEAD matches the fork (`577cceeea`). The module version is still 1.26.0. Task 03 and 03g are ticked, along with their Done-when items. The Task 03 summary reflects all seven steps.

Evidence: the framework package passes 45 tests (41 + 2 + the 2 new ones), which matches the Outcome. Spotless check on the 43 files added since `upstream/main` is clean. No line in the new or changed Java files is longer than 120 characters. I reran the whole module (`./mvnw -B -ntp -pl langchain4j -o -Dspotless.skip=true test`): 4,728 tests, 19 skipped, 0 failures and 0 errors, which matches the Outcome.

There are no correctness bugs in the 03g changes. Finding 1 is a design gap that 03g documented instead of raising, finding 2 is about the internal list that 03g was asked to confirm, and the rest are Javadoc, test and plan nits.

### New findings

1. **Guardrails declared on resolved tools silently don't run without a guardrail service (medium, needs a decision).**
   - 03g found that the framework test needs `ToolGuardrailService.builder(..).build()` in the config, or the tool's output guardrail never runs. It documented this in the setter Javadoc. The session rule says to raise a conflict, and this is at least a gap: Task 03's first criterion says the runner owns guardrail execution.
   - Mechanics: `DefaultToolLoopRunner` passes the config's service to `ToolService.toolGuardrailService` only when present. `bindResolvedTools` and the dynamic refresh (`bindTool(toolServiceContext.toolGuardrailService().orElse(null), ..)`) bind nothing when it is `null`. So guardrails on static, reused and dynamic-provider tools are all skipped, with no error and no log.
   - Core is not affected: `AiServiceContext.toolGuardrailService()` always builds one, and Task 04's config factory will pass it. A framework, the consumer this API is for, can hand over guarded tools, forget the service, and lose its safety checks without noticing. Legacy `ToolService` has the same rule (`null` means guardrails are not executed). This is parity, but in the legacy case the AI Service builder always sets the service.
   - A fail-fast check can only see guardrails set on `AiServiceTool` (`toolInputGuardrails()`/`toolOutputGuardrails()`). Guardrails declared by annotation are discovered by the service's own `bind`, so the runner can't see them without a service.
   - Options:
     - (a) Recommended: keep the parity, and state it in a black-box way. That means the corrected Javadoc from finding 4 on the setter and the accessor, a sentence in `package-info.java` for frameworks, a loop test that pins it (a tool with an output guardrail and no service: the guardrail does not run, and the raw result reaches the model), and a PR note.
     - (b) Fail the run with `IllegalStateException` naming the tool when a resolved or refreshed tool has programmatic guardrails and the config has no service. This is safer for the common programmatic case, but it only catches some cases (annotations are invisible) and adds a check that core never needs.
     - (c) Log a WARN once per run for the same condition as (b), without failing.
   - **Reversed by the user on 2026-12-26 after PR feedback: (b).** The runner fails the run. The decision below is superseded.
   - Decided by the user on 2026-12-15: **(a).** Recorded in the PLAN.md Tool inputs row as "Missing guardrail service", with a PR note ("Tool guardrails need the guardrail service").
     - Setter and accessor Javadoc: use finding 4's suggested text, which replaces 03g's sentence and drops "binds".
     - `package-info.java`: after "The runner records AI messages and tool results, checks the round limit, runs tool guardrails and policies, ...", add a sentence such as "Tool guardrails run only when the configuration has a tool guardrail service."
     - Test in `ToolLoopExecutionTest`, next to the guardrail tests: a tool whose output guardrail would rewrite the result, and a config without `toolGuardrailService`. Assert, chained, that the guardrail never ran, the tool execution keeps the raw result with `isResultReplaced()` false, and the follow-up request's tool result message has the raw text.

2. **`ToolService.executeToolsOrThrow` is `public @Internal` with no caller outside `ToolService` (low, needs a decision).**
   - 03b made the five-argument `executeTools` `public @Internal` for the runner. 03e moved the runner to `executeToolsAndCollectOutcome` and renamed the old method `executeToolsOrThrow`. Now only the legacy private `executeTools` calls it. The Outcome notes this and defers it to Task 06 ("Recheck its visibility in Task 06 after migrating the adapters").
   - 03g's job was to confirm the final list. Migrating the adapters doesn't change the fact that the runner doesn't need this method, so there is nothing to wait for. It is also the only remaining reshaping of the legacy blocking path that the runner doesn't use, against "keep the existing loops untouched".
   - The deferral exists only in an Outcomes paragraph. `task-06-verify-and-document.md` has a general "narrowing obsolete public `@Internal` step methods" bullet but does not name this method.
   - Options:
     - (a) Recommended: inline it back into the private `executeTools` exactly as on upstream (the only difference is `round.invocationContext()` versus the `invocationContext` parameter, which hold the same value). The legacy method then has no diff, the list shrinks to 14, and the Outcome table and "The runner uses 14 of these methods" sentence change to match. The 03e "Renames outside 03e" bullet that lists `executeTools` → `executeToolsOrThrow` then goes out of date. Update it or note it.
     - (b) Make it `private` and keep the extraction.
     - (c) Keep it and add a named bullet to Task 06.
   - Decided by the user on 2026-12-15: **(a).**
     - Inline `executeToolsOrThrow` back into the private eight-argument `executeTools` so that the method matches `upstream/main` line for line, including its Javadoc and the `invocationContext` parameter passed to `executeConcurrently`. Delete `executeToolsOrThrow`. 03e's `isCancelled()` stop in `executeSequentially` is a separate change and stays. Check with `git diff upstream/main` that `executeTools` has no hunk left.
     - The Task 03g Outcome: remove the method from the table, change "adds 15 methods" to 14, replace "The runner uses 14 of these methods. Only the legacy `ToolService.executeTools` calls `executeToolsOrThrow`. Recheck its visibility in Task 06 after migrating the adapters." with "The runner uses all 14.", and say that 03g restored the legacy `executeTools`.
     - The 03e "Renames outside 03e" bullet ("Production files with other changes"): leave its text, and add that 03g reverted the `executeTools` → `executeToolsOrThrow` change.
     - No new test: the legacy blocking suites cover `executeTools`.

3. **`ToolLoopModelInvoker.invoke` doesn't say the runner leaves the returned future alone on cancellation (low, Javadoc gap).**
   - The runner never cancels the invoker's future: `ToolLoopRound.awaitModelResponse` only cancels its own `response` stage. Test 2 pins this with `assertThat(firstResponse).isNotDone()`. A framework has to stop its own model call by watching `ToolLoopRequest.cancellation()`, but no public Javadoc says so. `ToolLoopRunner.run` only covers the run's own future.
   - The sentence 03g added describes how `CompletableFuture` works ("when the runner attaches its callback", "processing can continue") rather than what the caller sees.
   - Suggested text for the last two sentences: "If the future is already complete when {@code invoke} returns, the runner continues on the thread that called {@code invoke}. The runner never cancels this future: to stop the model call when the invocation is canceled, watch {@link ToolLoopRequest#cancellation()}."
   - If you'd rather not promise this, drop the `isNotDone()` assertion from test 2 instead.
   - Decided by the user on 2026-12-15: **document it**, with the suggested text, which replaces 03g's sentence. Test 2 keeps `assertThat(firstResponse).isNotDone()` as the check of this promise.

4. **The `toolGuardrailService` Javadoc names a mechanism and covers only part of the case (low, wording; depends on finding 1).**
   - The setter says "Without it, the runner skips guardrail binding for those tools". "Binding" is internal mechanics (the black-box rule). The sentence names only `StaticToolResolver` tools, but tools from dynamic providers and from `reusingToolsOf` are skipped too. "Even when all guardrails are declared on the tools" suggests that guardrails declared some other way would work without the service, but no way does.
   - The accessor `toolGuardrailService()` still says "binds and executes tool guardrails" and doesn't say what empty means. The setter's first sentence also says "binds".
   - Suggested setter text, with option (a) of finding 1: "Sets the service that runs tool guardrails. Without it, the runner runs no tool guardrails, including those declared on the tools from the {@link StaticToolResolver} or a dynamic tool provider." Accessor: "Returns the service that runs tool guardrails. When empty, no tool guardrails run."
   - Decided by the user on 2026-12-15: **fix as suggested**, as part of finding 1 (a).

5. **Test 2's framework side runs on the test thread, and the framework executor doubles as the tool executor (nit, test).**
   - `firstCall.request().announce(0, CALL)` runs on the JUnit thread. The Outcome says "the framework announces a call", and group 7 is about a framework working on its own thread. A streaming framework announces from its callback thread.
   - `frameworkExecutor` is the framework's delivery thread in test 1 and the configured tool executor in test 2. A separate `toolExecutor` field would keep the roles clear.
   - Fix: announce from the framework thread (for example `CompletableFuture.runAsync(() -> firstCall.request().announce(0, CALL), frameworkExecutor)`), and give the tool its own single-thread executor, shut down in the same `@AfterEach`.
   - Decided by the user on 2026-12-15: **fix as suggested.**
     - Add a `toolExecutor` field (`Executors.newSingleThreadExecutor()`) and pass it to `ToolLoopConfig.builder().toolExecutor(..)` in test 2. `frameworkExecutor` only delivers and announces.
     - Announce through `CompletableFuture.runAsync(() -> firstCall.request().announce(0, CALL), frameworkExecutor)`, and assert that this future succeeds within `TIMEOUT` before canceling, chained with the `started` check where possible.
     - The `@AfterEach` method shuts down both executors. Rename it for what it does now, for example `shutDownExecutors`.
     - Update the Outcome's test 2 bullet to say the framework announces on its own thread.

6. **Test 1's assertions are spread out and the caller thread is captured partway through (nit, test style).**
   - `modelCalls` is asserted in three places: callers inside the `delivery` `satisfies`, tool specifications at line 107, and messages through `modelCalls.get(1)` at line 110. One `assertThat(modelCalls).satisfiesExactly(first -> .., second -> ..)` would check each call's thread, tools and messages together, without an index.
   - `var caller = Thread.currentThread()` is declared at line 100, after the run. Declare it before `runner.run(..)`, where it names the thread that calls `run`.
   - `guardrails` holds a `ToolGuardrailService`, so `guardrailService` is a better name. `delivery` is a `CompletableFuture<Thread>` of the worker, so `deliveryThread` is clearer.
   - Decided by the user on 2026-12-15: **fix as suggested.**
     - Declare `var caller = Thread.currentThread()` before `runner.run(..)`.
     - Replace the three `modelCalls` assertions with one `assertThat(modelCalls).satisfiesExactly(first -> .., second -> ..)`. The first call checks the caller thread and the advertised `RESERVE` tool. The second checks the worker thread, the advertised tool and the three messages (user, the tool-call AI message, and the guarded `"reserved"` result for `CALL.id()`). Get the worker from the `deliveryThread` future after its `succeedsWithin` check (for example `deliveryThread.join()`), so the `satisfies` block keeps only the tool-thread check or merges into the single `modelCalls` assertion.
     - Rename `guardrails` to `guardrailService` and `delivery` to `deliveryThread`.

7. **Plan bookkeeping nits (nit, PLAN.md).**
   - The public internal table repeats `ToolService` as the key of three rows. Use one row per type with all its methods, or one row per method.
   - "A Java compiler check of the test's LangChain4j references found no nonpublic or `@Internal` dependencies" doesn't say how the check was done. Name the command or method, as the other evidence lines do, or say "reviewed the imports and called members".
   - If finding 2 is fixed as (a), update the table, the "15" and "14" counts and the Task 06 sentence.
   - Decided by the user on 2026-12-15: **fix as suggested.**
     - Rebuild the table with one row per declaring type: `ToolService` (nine methods after finding 2), `ToolExecutionRound` (four), `ToolApprovalMarker` (one).
     - Replace the "Java compiler check" sentence with the check actually done, with the command if there is one. Otherwise say that the imports and the members called were reviewed for `@Internal` and nonpublic types.
     - Finding 2's Outcome changes apply as recorded there.

8. **The leftover memory setup carried over from 03f is neither done nor deferred (nit, needs a decision).**
   - The 03f seventh review said the five `MessageWindowChatMemory.withMaxMessages(10)` + `memory.add(USER)` blocks in `ToolLoopRunnerTest` (three), `ToolLoopAsyncTest` and `ToolRoundGatekeeperTest` "belong in a package-wide pass or 03g". 03g doesn't mention them.
   - Options: (a) do it in 03g with `ScriptedModel.createMemoryWithUserMessage()`, (b) add a bullet to Task 06's test review, or (c) drop it. Recommended: (b), because the Task 04 and 05 migrations will touch these tests anyway.
   - Decided by the user on 2026-12-15: **(a).**
     - Replace the five blocks with `ScriptedModel.createMemoryWithUserMessage()`: `ToolLoopRunnerTest` lines 111, 243 and 486, `ToolLoopAsyncTest` line 306 and `ToolRoundGatekeeperTest` line 86 (line numbers as of this review). Keep the local `memory` variable where the test uses it afterward. Drop imports that become unused (`MessageWindowChatMemory`, and `USER` if nothing else uses it).
     - Afterward, `grep -rn 'MessageWindowChatMemory.withMaxMessages(10)' langchain4j/src/test/java/dev/langchain4j/service/tool/loop/` shows only `ScriptedModel` and any site that doesn't add the user message right after.
     - Behavior doesn't change. List the five sites in the Task 03g Outcome as test cleanup carried over from the 03f seventh review.

Considered, no action:
- **Member-level `@Internal` in already-`@Internal` classes.** `ToolExecutionRound` and `ToolApprovalMarker` are `@Internal` at class level and had no member-level annotations upstream. The new methods add them anyway. `ToolService` already uses member-level `@Internal` upstream (12 members). The PLAN rows say "made `public @Internal`", so this is deliberate and harmless.
- **Single-line chains** (`assertThat(result).succeedsWithin(TIMEOUT).isInstanceOfSatisfying(..)`, `ToolLoopConfig.builder().toolGuardrailService(guardrails).build()`). Palantir output, and a package-wide matter as in the 03f reviews.
- **Missing `@return`/`@param` tags.** The plan's doclint excludes `missing` on purpose, and every member has a description.
- **`ToolGuardrailService.builder(FrameworkToolLoopRunnerTest.class)`.** A framework must name some class for the guardrail service. Same pattern as the loop tests, and the test SPI factory returns the default builder for this class. It belongs to finding 1's discussion only if option (a) adds framework guidance.

### Decisions

- Finding 1: **(a)**, decided 2026-12-15. 03g is reopened: unchecked in PLAN.md and `task-03-build-shared-driver.md` (Task 03 too), both Outcome headings say "reopened 2026-12-15", and the task file has a new bullet and two unchecked Done-when items.

- Finding 2: **(a)**, decided 2026-12-15.

- Finding 8: **(a)**, decided 2026-12-15.

- Nits 3–7: **fix all**, decided 2026-12-15. For 3, document that the runner never cancels the invoker's future.

Every first-review finding is decided. Next: implement findings 1–8 in a separate session, uncommitted.

## Second review (2026-12-15)

### What was checked

Every first-review decision is in place:
- **1 and 4.** The `ToolLoopConfig.toolGuardrailService()` accessor and the builder setter use finding 4's text, with no "binds". `package-info.java` has the sentence after the runner paragraph, linking the accessor. `ToolLoopExecutionTest.without_a_guardrail_service_the_runner_skips_the_output_guardrail_and_sends_the_raw_result` (line 131) runs on all three profiles: the guardrail never runs, the execution keeps `"rain"` with `isResultReplaced()` false, and the follow-up request ends with the raw result. The PLAN.md Tool inputs row has "Missing guardrail service", and the PR notes have "Tool guardrails need the guardrail service (03g)". But see finding 9: the promise is wrong for reused tools.
- **2.** `executeToolsOrThrow` is gone. `git diff upstream/main` has no hunk in the private eight-argument `executeTools` (line 4167) or its Javadoc. The 03e `isCancelled()` stop in `executeSequentially` stays. `ToolExecutionRound.invocationContext()` is still used by `executeToolsAndCollectOutcome`, so the inlining left no dead accessor. No Java or plan file names `executeToolsOrThrow` except the history in the 03e/03g reviews, the 03e Renames bullet (which now says that 03g reverted it) and the 03g Outcome.
- **3.** `ToolLoopModelInvoker.invoke` has the suggested text in place of 03g's sentence. I checked the promise: `ToolLoopRound` stores the invoker's future only to read `isDone()`, and `awaitModelResponse` cancels only its own `response` stage, so the runner never cancels the invoker's future. Test 2 keeps `assertThat(firstResponse).isNotDone()`.
- **5 and 6.** `FrameworkToolLoopRunnerTest` has a separate `toolExecutor`, `shutDownExecutors` shuts down both, and test 2 announces through `CompletableFuture.runAsync(.., frameworkExecutor)`, with `announcement.thenCompose(ignored -> started)` checked before canceling. In test 1, `caller` is declared before `run`, `guardrailService` and `deliveryThread` are renamed, and a single `satisfiesExactly` checks both model calls (thread, tools, and the three messages of the second call).
- **7.** The internal table has one row per declaring type (nine, four and one methods), the counts say 14, and the evidence names the `JavacTask` and `TreePathScanner` check. I matched the table against `git diff upstream/main`: exactly 14 added `public @Internal` members, with the same erased parameter lists, and each is called from `service.tool.loop` (`DefaultToolLoopRunner`, `ToolLoopExecutionProfile` or `CanceledRunCleanup`). No other `public` member was added to an existing file except the `executeAsync` override on the private `ToolSearchExecutor`.
- **8.** The five sites use `createMemoryWithUserMessage()`. `MessageWindowChatMemory.withMaxMessages(10)` followed by `add(USER)` is left only in `ScriptedModel`. The other `withMaxMessages` calls use another size or add no user message. The remaining `MessageWindowChatMemory` and `USER` imports are all still used.
- **Bookkeeping.** 03g and Task 03 are checked in PLAN.md and `task-03-build-shared-driver.md`, both Outcome headings say "(complete)", and every Done-when item in the task file is checked. The "Affected areas" line now names the loop tests, the loop Javadoc and `ToolService.executeTools`. The Task 03 summary anchor `#task-03g--framework-proof-and-wrap-up-complete` resolves.

Evidence: after a fresh fetch, the branch is 15 ahead of and 0 behind `upstream/main` (`f73fb3d60`), and 0/0 against the fork (`577cceeea`). The whole module (`./mvnw -B -ntp -pl langchain4j -o -Dspotless.skip=true test`) passed inside the sandbox this time: 4,731 tests, 19 skipped, 0 failures, 0 errors, including 2 in `FrameworkToolLoopRunnerTest`, 36 in `ToolLoopExecutionTest`, 51 in `ToolLoopRunnerTest`, 14 in `ToolLoopAsyncTest` and 18 in `ToolRoundGatekeeperTest`. `spotless:check` (no apply) passes on the 43 Java files added since upstream. `javadoc -Xdoclint:all,-missing -Werror --release 17` over the loop package, `ToolService`, `ToolExecutionRound` and `CompensatedToolExecution` passes. The generated pages show 31 public types (29 in the loop package and 2 for `CompensatedToolExecution`), which matches the Outcome. No uncommitted line is longer than 120 characters (but see finding 14).

There are no correctness bugs in the 03g changes. Finding 9 corrects my first-review analysis of finding 1 and needs a decision. The rest are Javadoc, test and plan nits.

### New findings

9. **Reused tools keep the original run's tool guardrails, so "no service, no guardrails" is wrong for a reprompt (low to medium, needs a decision).**
   - The new promises say that without a service no tool guardrails run: the accessor ("When empty, no tool guardrails run"), `package-info.java` ("Tool guardrails run only when the configuration has a tool guardrail service"), the PLAN.md Tool inputs row ("including those declared on resolved, reused and dynamic-provider tools") and the PR note. My first review's finding 1 said reused tools are skipped too. That is wrong.
   - Mechanics: `bindResolvedTools` stores the run's service and guardrail keys in the `ToolServiceContext` (`ToolService` lines 1313 and 1322). `InitialTools` keeps that context, and a run with `reusingToolsOf` starts from it (`DefaultToolLoopRunner` line 93 and `initializeTools`). `withOwnGuardrailService` (line 4280) returns a context that already has a service unchanged, and it does the same when the new run's `ToolService` has none. The round reads the context's service (`ToolExecutionRound` line 1381), and the dynamic refresh binds new tools with it too (`ToolService` line 4087).
   - Confirmed with a throwaway probe in the scratchpad, not in the repo, using `ScriptedModel` on the sync profile:
     - The original run has a service and the reprompt has none: the reprompt still runs the output guardrail (two calls in total), and the result is `"sanitized"`.
     - The original run has no service and the reprompt has one: the guardrail never runs, and the result is `"rain"`.
   - So in a reprompt, the guardrails come from the run whose tools it reuses, and the reprompt's own `toolGuardrailService` has no effect on those tools. Tool search works the same way: the reused search wins over the config's `toolSearchStrategy` (line 94). Core is not affected, because both runs use the same config (built once per AI service). A framework hits this only if it gives the reprompt a different config, which the plan already says not to do ("Service-level instances ... built and validated once per AI service, then shared").
   - No public Javadoc states this. `ToolLoopRequest.Builder.reusingToolsOf` says only "Reuses the tools available at the start of a previous run, excluding tools later discovered by search".
   - Options:
     - (a) Recommended: document the rule and pin it.
       - `reusingToolsOf`: add "The reused tools keep that run's tool guardrails and tool search. This run's guardrail service and tool search strategy do not apply to them."
       - The accessor: "Returns the service that runs tool guardrails. When empty, no tool guardrails run, except on tools reused from another run (see {@link ToolLoopRequest.Builder#reusingToolsOf})." Give the setter the same exception.
       - `package-info.java`: add "A reprompt that reuses tools keeps the guardrails of the run it reuses."
       - The PLAN.md row and the PR note: replace "resolved, reused and dynamic-provider tools" with "resolved and dynamic-provider tools". Add that a run that reuses tools keeps the guardrails of the run it reuses.
       - The 03g Outcome's "Guardrails without a service" paragraph: add the reuse case.
       - A test next to the reprompt tests in `ToolLoopRunnerTest`: the original run has a service and the reprompt has none, and the reused tool's guardrail still rewrites the result. Optionally, the reverse case too.
     - (b) Enforce one config. `InitialTools` records the original run's `ToolLoopConfig`, and `ToolLoopRequest.build()` rejects `reusingToolsOf` with a different instance (`IllegalArgumentException` naming `reusingToolsOf`). The rule becomes a check instead of a sentence, at the cost of a field and a check that core never trips. Javadoc and PLAN text still change, plus a request test.
     - (c) Rebind the reused tools with the reprompt's service: drop the reused context's service and keys and bind from its `tools()`. This changes reuse semantics away from the legacy reprompt, which always reuses a context bound by the same service. It is also more code in the runner, for a case core never has.
   - Decided by the user on 2026-12-15: **(a).** Recorded in the PLAN.md Tool inputs row as "Reused tools", and the PR note "Tool guardrails need the guardrail service (03g)" now has the reuse sentence. Both are already updated. The rest:
     - `ToolLoopRequest.Builder.reusingToolsOf` Javadoc: add "The reused tools keep that run's tool guardrails and tool search. This run's guardrail service and tool search strategy do not apply to them."
     - `ToolLoopConfig.toolGuardrailService()`: "Returns the service that runs tool guardrails. When empty, no tool guardrails run, except on tools reused from another run (see {@link ToolLoopRequest.Builder#reusingToolsOf})." The setter gets the same exception after its current text.
     - `package-info.java`: after the guardrail sentence, add "A reprompt that reuses tools keeps the guardrails of the run it reuses." Rewrap the paragraph (finding 13).
     - Test in `ToolLoopRunnerTest`, next to `a_reprompt_uses_the_initial_tools_with_a_fresh_round_budget_and_its_own_history`: the original run's config has a guardrail service and the reprompt's has none. The reused tool's output guardrail still runs, and the reprompt's tool execution and follow-up request carry the rewritten result. Add the reverse case (original without a service, reprompt with one: the guardrail never runs) in the same test or a second one, so both directions of the rule are pinned.
     - The 03g Outcome's "Guardrails without a service" paragraph: add the reuse case and the new test.
     - No production behavior changes.
   - **Caveat found while implementing (2026-12-15), confirmed on all three profiles.** When only the reprompt has a service, the guardrail set on the `AiServiceTool` stays inactive, but the reprompt service's guardrails for all tools run. `withOwnGuardrailService` gives the reused context the reprompt's service with no keys, so the tools are bound on demand, and `startRound`'s Javadoc says such a tool "gets at least the guardrails that apply to every tool". My probe tested only a guardrail on the tool, so the rule recorded above ("This run's guardrail service and tool search strategy do not apply to them") is wrong in that direction. The real behavior has two cases: when the reused run had a service, its guardrails apply and the reprompt's service is ignored; when it had none, the reprompt's service applies only its guardrails for all tools.
   - **Revised by the user on 2026-12-15: (b), narrowed to the guardrail service.** This supersedes the (a) decision and its bullets above, which stay as decided. Documenting the two cases would expose binding mechanics, against the black-box rule. With the check, the mixed cases can't happen, and finding 1's promise ("When empty, no tool guardrails run") holds without exceptions. Recorded in the PLAN.md Tool inputs row ("Reused tools", rewritten) and the PR note, both already updated.
     - `ToolLoopRequest.build()`: next to the existing `reusingToolsOf requires a result produced by the runner` check, reject with `ensureTrue` when the request config's `toolGuardrailService()` is not the same instance as the service the reused run's tool context carries, both empty counting as the same. Skip the check when the reused run had no tools (`ToolServiceContext.Empty`). The message names `reusingToolsOf` and the tool guardrail service. No new field: the reused `InitialTools` context already carries the service.
     - `ToolLoopRequest.Builder.reusingToolsOf` Javadoc: add "Requires the same tool guardrail service as the run that produced the result." `build()` already documents `IllegalArgumentException` for incompatible inputs.
     - The `ToolLoopConfig.toolGuardrailService` accessor and setter keep finding 1's text, without the reuse exception. `package-info.java` gets no reuse sentence. Finding 13 still rewraps its paragraph.
     - Tests in `ToolLoopRequestTest`, next to the existing `reusingToolsOf` checks: a reprompt is rejected with a different service, with a service when the reused run had none, and without one when the reused run had one. A reprompt with the same instance builds, and so does one reusing a run without tools. The two-direction reprompt test in `ToolLoopRunnerTest` is dropped; the existing reprompt tests keep working because they share one config.
     - The 03g Outcome's "Guardrails without a service" paragraph: add the reuse check and its tests.

10. **`ToolLoopModelInvoker.invoke` doesn't say the run can fail before the future completes (low, Javadoc gap).**
    - The new text tells a framework to watch `ToolLoopRequest#cancellation()` to stop the model call. But the run can also end with a failure while the model is still streaming. For example, a gatekeeper that throws in `decideOnAnnouncedCall` fails `response` (`ToolLoopRound` line 133), and the run fails without waiting for the model. The caller's cancellation future is not canceled then, so a framework that watches only `cancellation()` keeps streaming a response the runner will ignore.
    - Suggested addition after the cancellation sentence: "The run can also fail before this future completes, for example when a gatekeeper fails on an announced call. The runner then ignores the future's outcome, so stop the model call when the run's future completes as well."
    - Decided by the user on 2026-12-15: **fix as suggested.** Add the sentence after the cancellation sentence. No new test: `ToolLoopAnnouncementTest` already covers a gatekeeper failing on an announced call.

11. **Test 2 doesn't check that the tool ran on the tool executor (nit, test).**
    - The Outcome says "the tool starts on a separate executor", and finding 5 added `toolExecutor` for that. But nothing asserts it. The tool completes `started` with the call only.
    - Fix: have the announcement return its thread (`CompletableFuture.supplyAsync(() -> { firstCall.request().announce(0, CALL); return Thread.currentThread(); }, frameworkExecutor)`), have the tool record its thread, and assert that the tool thread is neither the caller nor the announcing thread. The alternative is naming both executors' threads with a `ThreadFactory` and asserting the tool thread's name.
    - Decided by the user on 2026-12-15: **fix as suggested**, with the first approach: the announcement returns its thread through `supplyAsync`, the tool records its thread, and one chained assertion checks that the tool thread is neither `caller` nor the announcing thread. Keep the existing `started` check of the call.

12. **The new guardrail test changes two things at once (nit, test).**
    - It builds `ToolLoopConfig.builder().build()` instead of the class's `config` without the service, so it also drops the `registrar` that the sibling guardrail tests use. The test then can't check the `ToolExecutedEvent` the other tests assert.
    - Fix: build the request with `config.toolGuardrailService(null).build()`, so the missing service is the only difference, and chain an `events` assertion (`singleElement().returns("rain", ToolExecutedEvent::resultText)`). Optional: the Javadoc also names dynamic-provider tools, which no test pins without a service. Add a dynamic-provider case here if you want both paths of the promise covered (`bindResolvedTools` and the refresh at `ToolService` line 4087).
    - Decided by the user on 2026-12-15: **fix, including the dynamic-provider case.** Build from `config.toolGuardrailService(null).build()`, chain the `events` assertion, and also cover a tool from a dynamic provider without a service (a second test or a parameter), with the same checks: the guardrail never runs, and the raw result reaches the execution, the event and the follow-up request.

13. **`package-info.java` line 15 breaks the paragraph's wrapping (nit, Javadoc).**
    - The sentence that follows the new one became a single 117-character line. The rest of the paragraph wraps at about 100. Rewrap it, together with finding 9's text if (a) is chosen.
    - Decided by the user on 2026-12-15: **fix.** Rewrap the paragraph at about 100 characters after adding finding 9's sentence.

14. **Two lines added on the branch exceed 120 characters (nit, from earlier steps).**
    - `ToolService.java` line 1305, `bindResolvedTools(..)` (122 characters, from 03b `0c1b40c40`). `AiServiceRoundTripLimitTest.java` line 404, a Javadoc line (124 characters, from 03e `74973c27b`). Neither is a 03g line, so my first review's line check (only the 03g files' new lines) missed them. Upstream `ToolService` already has 27 longer lines, but `AiServiceRoundTripLimitTest` has none on upstream.
    - Fix: wrap both. 03g is the Task 03 wrap-up, and the change is two lines. Otherwise add them to Task 06.
    - Decided by the user on 2026-12-15: **fix in 03g.** Put `bindResolvedTools(..)`'s parameters in `ToolService` one per line, as Palantir would, and wrap the `AiServiceRoundTripLimitTest` Javadoc line. Neither file is new since upstream, so wrap by hand without Spotless. Afterward, no line added on the branch is longer than 120 characters (check the added lines of `git diff upstream/main -- '*.java'`).

15. **One Outcome evidence line reads as if no existing file changed (nit, PLAN.md).**
    - "Checksums matched for all 489 existing Java and POM files" sits next to a step that changed `ToolService`, `ToolLoopConfig` and four loop tests. It means that Spotless left the files outside its list unchanged.
    - Suggested: "Spotless left the other 489 Java and POM files unchanged (checksums before and after)."
    - Decided by the user on 2026-12-15: **fix as suggested**, in the new verification paragraph after the second-review fixes (with the file count it then has). Also reword the existing line in the "Verification after the first review" paragraph.

Considered, no action:
- **Five separate `assertThat` statements in test 1 after the result.** Each has a different subject (delivery thread, tool threads, resolver threads, guardrail inputs, model calls), so they can't chain. Finding 6 asked only to merge the `modelCalls` assertions.
- **`ignored` as the unused lambda parameter in `thenCompose`.** The module targets Java 17, so `_` isn't available.
- **Determinism of the reworked test 2.** The first invoke runs inline on the JUnit thread, so `modelCalls.get(0)` is safe. The announcement and the tool start are awaited before canceling. Cancellation reaches `result` synchronously, and the rollback is awaited. No race.
- **The new test asserts three subjects in three statements.** The decision said "chained". Guardrail calls, executions and the follow-up request are different subjects, and the sibling guardrail tests use the same layout.
- **Single-line chains** (`assertThat(result).succeedsWithin(TIMEOUT).isInstanceOfSatisfying(..)` at line 95). Palantir output, as in the first review.

### Decisions

- Finding 9: **(a)**, decided 2026-12-15, then **revised to (b), narrowed to the guardrail service**, the same day after the implementing session found that the reprompt's guardrails for all tools run when only the reprompt has a service. Recorded in the PLAN.md Tool inputs row ("Reused tools") and the PR note. 03g is reopened: unchecked in PLAN.md and `task-03-build-shared-driver.md` (Task 03 too), both Outcome headings say "reopened 2026-12-15" (the Task 03 summary's anchor follows), and the task file has a new bullet and two unchecked Done-when items.
- Findings 10–15: **fix**, decided 2026-12-15. For 12, include the dynamic-provider case. For 14, fix in 03g rather than Task 06.

Every second-review finding is decided. Next: implement findings 9–15 in a separate session, uncommitted.

## Third review (2026-12-16)

### What was checked

Every second-review decision is in place:
- **9 (revised to b).** `ToolLoopRequest.Builder.build()` (line 524) rejects `reusingToolsOf` unless the config's guardrail service is the same instance as the one in the reused run's tool context, or both are empty. The check is skipped for a `ToolServiceContext.Empty` context. The message names `reusingToolsOf` and "tool guardrail service". `reusingToolsOf` has the required sentence and two more (see finding 17). The accessor, setter and `package-info.java` keep finding 1's text without a reuse exception. `ToolLoopRequestTest` has the five decided cases: a different instance, adding a service, removing it, the same instance through two different configs (with and without a service), and a run without tools. The two-direction reprompt test is not in `ToolLoopRunnerTest`. The Outcome has a "Reusing tools" paragraph. Core passes the check: `AiServiceContext.toolGuardrailService()` memoizes the service in an `AtomicReference`.
- **10.** The `ToolLoopModelInvoker.invoke` sentence is in place, after the cancellation sentence.
- **11.** Test 2 has a local `ToolStart` record. The announcement returns its thread through `supplyAsync`. One chain checks the call and that the tool thread is neither `caller` nor the announcing thread.
- **12.** The no-service test builds from `config.toolGuardrailService(null).build()`, chains the `ToolExecutedEvent` assertion and runs with a static resolver and a dynamic provider (`@ValueSource(booleans)`), on all three profiles. The dynamic case is not vacuous: `ToolLoopResumeTest` runs an input guardrail on a dynamic-provider tool when a service is set.
- **13.** `package-info.java` now starts each sentence on its own line, like lines 4–10 of the same paragraph. Line 14 is 106 characters because of the `{@link}`.
- **14.** No line added since the merge base `f73fb3d60` is longer than 120 characters, including the untracked framework test. But see finding 20 for the `bindResolvedTools` layout.
- **15.** Both verification paragraphs use the checksum wording.
- **Earlier findings.** `executeTools` has no hunk against `f73fb3d60` (the late hunks are `executeToolsAndCollectOutcome`, the `executeToolAsync` visibility from an earlier step and the 03e `isCancelled()` stop). The diff adds exactly 14 `public @Internal` members, matching the table. The five memory sites use `createMemoryWithUserMessage()`, and the remaining `USER` and `MessageWindowChatMemory` imports are still used.
- **Bookkeeping.** 03g and Task 03 are checked in PLAN.md and `task-03-build-shared-driver.md`, and every Done-when item in the task file is checked.

Evidence: `./mvnw -B -ntp -pl langchain4j -o -Dspotless.skip=true test` passed inside the sandbox: 4,739 tests, 19 skipped, 0 failures, 0 errors, including 526 loop tests, 45 framework tests, 23 in `ToolLoopRequestTest` and 39 in `ToolLoopExecutionTest`. This matches the Outcome. `spotless:check` (no apply) passes on the 43 Java files added since `f73fb3d60` and left the working tree unchanged. `javadoc -Xdoclint:all,-missing -Werror --release 17` over the loop package, `ToolService` and `CompensatedToolExecution` passes and generates 31 loop pages. Branch: 15 ahead of and **7 behind** `upstream/main` (now `0a9838896`), and 0/0 against the fork (`577cceeea`). See finding 24.

There are no correctness bugs in the 03g changes. Finding 16 is a gap next to finding 9 that needs a decision. The rest are Javadoc, code-quality, test and plan nits.

### New findings

16. **A reprompt that reuses tools silently ignores its own `dynamicToolProviders` and the config's tool search strategy (low to medium, needs a decision).**
    - This dates from 03c, but it is the same kind of gap as finding 9, and 03g's job included the Javadoc of every public member.
    - Mechanics: `request.dynamicToolProviders()` is read only in `buildInitialTools` (`DefaultToolLoopRunner` line 185). A reusing run never calls it (line 100). Instead, `withInvocationInputs` copies the reused context with `context.toBuilder()` (line 191), so the previous run's providers are the ones refreshed each round. For tool search, the reused run's search service wins over `config.toolSearchStrategy()` (line 94). When the reused run had no search, the reprompt's strategy builds a search service that is never applied to the reused context, so no search tool is advertised.
    - No Javadoc says this. `dynamicToolProviders` says "Sets the dynamic providers refreshed between rounds", and `reusingToolsOf` says only "Reuses the tools available at the start of a previous run".
    - Core is not affected. The reprompt copies the original request with `toBuilder()`, which carries the same providers, and the config is built once. A framework that builds the reprompt request from scratch with fresh providers gets the old ones without notice.
    - Options:
      - (a) Recommended: document it. On `reusingToolsOf`, add: "The run also keeps the previous run's dynamic tool providers and tool search. This request's dynamic tool providers and the configuration's tool search strategy do not apply." On `dynamicToolProviders` (setter and accessor), add: "Not used when reusing tools." Add a `ToolLoopRequestTest` or `ToolLoopRunnerTest` case that pins it: a reprompt with a different provider list does not call it.
      - (b) Fail fast for providers, as finding 9 does for the service. `build()` rejects `reusingToolsOf` with a provider list that is not equal to the reused run's (an equal list from `toBuilder()` passes), and (a) documents tool search. This needs the reused context's providers, which `InitialTools` already has.
      - (c) Defer to Task 06.
    - Added in the discussion (2026-12-16): **(b′) make the providers mutually exclusive with reuse.** (b)'s equality check is a poor test of "the same providers": providers are usually lambdas or per-invocation objects without `equals`, so a framework that rebuilds equivalent providers would be rejected, and a `toBuilder()` copy passes only because it is the same reference. Instead, `build()` rejects a non-empty `dynamicToolProviders` list together with `reusingToolsOf`, as it already does for `staticToolResolver`. Reuse then replaces both tool sources, and no input is silently ignored. A caller that copies the original request with `toBuilder()` already clears the static resolver and now clears the providers too.
    - Decided by the user on 2026-12-16: **(b′).** Recorded in the PLAN.md First request and static tools row as "Dynamic providers and tool search when reusing tools". No PR note: this is a rule of the new API, not a behavior change.
      - `ToolLoopRequest.build()`: next to the `staticToolResolver and reusingToolsOf are mutually exclusive` check, add `ensureTrue(dynamicToolProviders.isEmpty() || (reusingToolsOf == null), "dynamicToolProviders and reusingToolsOf are mutually exclusive")`. The default is `List.of()`, so a reprompt that sets no providers passes.
      - `ToolLoopRequest.Builder.reusingToolsOf` Javadoc: "Mutually exclusive with {@link #staticToolResolver} and a non-empty {@link #dynamicToolProviders} list. The run keeps refreshing the previous run's dynamic tool providers and uses its tool search. The configuration's tool search strategy does not apply." This replaces the current "Mutually exclusive with {@link #staticToolResolver}." sentence. The guardrail sentences stay (finding 17 may reword them).
      - `ToolLoopRequest.Builder.dynamicToolProviders` Javadoc: add "Mutually exclusive with {@link #reusingToolsOf}, which keeps the previous run's providers." The `dynamicToolProviders()` accessor: "Returns the dynamic providers refreshed between rounds, empty when reusing tools."
      - `ToolLoopRequestTest`: extend `rejects_two_tool_sources` or add a sibling test: a reprompt with a non-empty provider list and `reusingToolsOf` is rejected, with a message containing `dynamicToolProviders` and `reusingToolsOf`.
      - `ToolLoopRunnerTest.a_reprompt_reuses_initial_dynamic_tools_and_refreshes_them_only_after_execution`: add `.dynamicToolProviders(List.of())` to the reprompt builder, next to `.staticToolResolver(null)`. Its assertions stay and still pin that the previous run's providers are refreshed.
      - Tool search: the existing search reprompt test in `ToolLoopRunnerTest` shares one config, so nothing pins the documented rule. Add a case where the reprompt's config has no tool search strategy and the reused search tool is still advertised.
      - The 03g Outcome's "Reusing tools" paragraph: add the providers check and the tool search rule, with their tests.

17. **The `reusingToolsOf` exemption is broader in the Javadoc than in the check, and "same" doesn't say "instance" (low, Javadoc).**
    - "If the previous run had no tools to reuse, the service need not match." The check skips only `ToolServiceContext.Empty`, which `createContextForLoop` (`ToolService` line 1298) returns only when there are no static tools, no dynamic providers and no tool search. A previous run with a dynamic provider that returned no tools at the start, or with tool search and no tools, is still checked.
    - The check compares by identity (`orElse(null) ==`), and `ToolGuardrailService` does not override `equals`. PLAN.md says "the same tool guardrail service instance". The Javadoc says "the same tool guardrail service".
    - The PR note ("A reprompt that reuses tools must use the same guardrail service as the run it reuses") leaves out the exemption.
    - Suggested Javadoc: "Requires the same tool guardrail service instance as the run that produced the result, or none when that run had none. This does not apply when the previous run had no static tools, dynamic tool providers or tool search." Add "unless the reused run had no tools" to the PR note.

    - Decided by the user on 2026-12-16: **fix as suggested.** The final `reusingToolsOf` Javadoc, combining 16 and 17, is: "Reuses the tools available at the start of a previous run, excluding tools later discovered by search. The run keeps refreshing the previous run's dynamic tool providers and uses its tool search. The configuration's tool search strategy does not apply. Requires the same tool guardrail service instance as the run that produced the result, or none when that run had none. The service need not match when the previous run had no static tools, dynamic tool providers or tool search. A result built or copied by a caller has no reusable state. Mutually exclusive with {@link #staticToolResolver} and a non-empty {@link #dynamicToolProviders} list." The PR note "Tool guardrails need the guardrail service (03g)" gets "unless the reused run had no tools" after "the run it reuses".

18. **The check in the public `ToolLoopRequest.Builder.build()` digs into the internal tool context (low, code smell).**
    - `build()` (lines 524–535) unwraps `RunnerResult` to `InitialTools` to `ToolServiceContext`, tests `instanceof ToolServiceContext.Empty`, and compares two `orElse(null)` values. The public API file now imports the `@Internal` `ToolServiceContext` and knows about its `Empty` subtype. That goes against the black-box rule: the builder should ask, not reach in.
    - The same unwrap (`RunnerResult` to `initialTools()`) is in `DefaultToolLoopRunner` line 93, and the `Empty` test is also in `initializeTools` (line 108). The explicit `Optional<InitialTools>` type is there only because the ternary with `Optional.empty()` can't infer a type for `var`.
    - Suggested fix: give the package-private `InitialTools` record a method such as `boolean acceptsGuardrailService(Optional<ToolGuardrailService> service)`, with the `Empty` and identity logic, and give `RunnerResult` a static `initialToolsOf(ToolLoopResult)` that both `build()` and the runner use. `build()` then becomes:
      ```java
      if (reusingToolsOf != null) {
          var initialTools = RunnerResult.initialToolsOf(reusingToolsOf)
                  .orElseThrow(() -> illegalArgument("reusingToolsOf requires a result produced by the runner"));
          ensureTrue(
                  initialTools.acceptsGuardrailService(config.toolGuardrailService()),
                  "reusingToolsOf requires the same tool guardrail service as the original run");
      }
      ```
      Behavior doesn't change, and the existing tests cover it.

    - Decided by the user on 2026-12-16: **fix as suggested.** Add `acceptsGuardrailService(Optional<ToolGuardrailService>)` to `InitialTools` and a static `RunnerResult.initialToolsOf(ToolLoopResult)`. Use `initialToolsOf` in `build()` and in `DefaultToolLoopRunner` (line 93). `ToolLoopRequest.java` no longer imports `ToolServiceContext`. Keep the identity comparison inside the new method. Behavior doesn't change, so no new test.

19. **A resume that also sets `reusingToolsOf` can get the guardrail message instead of "A resume must resolve tools again" (nit).**
    - In `build()`, the reuse block (line 524) runs before the resume block (line 540). This order already existed for the "produced by the runner" check, but 03g adds a second, more specific message. A resume with a reused result that has tools and a different service is now told to match the service, when the real problem is that a resume can't reuse tools at all.
    - Fix: check `(resume == null) || (reusingToolsOf == null)` before the reuse block, next to the `staticToolResolver` exclusivity check, and drop it from the resume block.
    - Related test precision: `rejects_a_hand_built_result_and_a_copy_of_a_runner_result` (line 159) asserts only `withMessageContaining("reusingToolsOf")`. Both reuse messages contain that word, so the test can't tell which check fired. Assert "produced by the runner".

    - Decided by the user on 2026-12-16: **fix as suggested.** With finding 16, the exclusivity checks in `build()` come first, then the reuse check:
      1. Exactly one start mode.
      2. `staticToolResolver` and `reusingToolsOf`.
      3. `dynamicToolProviders` and `reusingToolsOf` (finding 16). A `null` list must still fail with the `dynamicToolProviders` message, not an NPE, so guard with `(dynamicToolProviders == null)` or run `ensureNoNullElements(dynamicToolProviders, ..)` first.
      4. `ensureTrue((resume == null) || (reusingToolsOf == null), "A resume must resolve tools again")`, removed from the resume block.
      5. The reuse block (finding 18), then the resume block (`chatMemory`, `parameters`).
    - Tests: `rejects_a_hand_built_result_and_a_copy_of_a_runner_result` asserts "produced by the runner". `a_resume_cannot_reuse_tools_even_from_a_runner_result` gets a case where the reused run had tools and a different guardrail service, and the message is still "resolve tools again".

20. **`bindResolvedTools` is wrapped one parameter per line, which is not Palantir's layout (nit).**
    - Checked in the scratchpad with palantir-java-format 2.89.0, the version in `langchain4j-parent/pom.xml`, in `--palantir` mode. Palantir puts both parameters on one continuation line:
      ```java
      private ToolServiceContext bindResolvedTools(
              List<AiServiceTool> resolvedTools, List<ToolProvider> dynamicProviders) {
      ```
      The neighbor `createContext` uses the same form. My second-review wording ("one per line, as Palantir would") was wrong, and the implementation followed it.
    - Fix: use the single continuation line. Otherwise the first Spotless pass over `ToolService` (the parent POM ratchets from `origin/main`) rewrites it.

    - Decided by the user on 2026-12-16: **fix as suggested.** Put both parameters on one continuation line, as palantir-java-format 2.89.0 does. Wrap by hand: `ToolService` is not a new file. Afterward, no added line is longer than 120 characters.

21. **The `ToolLoopModelInvoker.invoke` Javadoc is one ten-line block that mixes threading and lifecycle (nit, optional).**
    - Canceling `ToolLoopRequest.cancellation()` also cancels the run's future (documented on `cancellation()`), so "stop the model call when the run's future completes" already covers cancellation. The text now names two signals.
    - Suggested: split with `<p>`. Keep the threading sentences in the first paragraph. Second paragraph: "The runner never cancels this future. Stop the model call when the invocation is canceled ({@link ToolLoopRequest#cancellation()}) or when the future returned by {@link ToolLoopRunner#run} completes first, for example after a gatekeeper fails on an announced call. The runner then ignores this future's outcome." If you'd rather keep the decided 3 and 10 text, add only the `<p>`.

    - Decided by the user on 2026-12-16: **fix with the suggested text.** Split the Javadoc with `<p>`. The first paragraph keeps the threading sentences (through "the runner continues on the thread that called {@code invoke}."). The second paragraph replaces the cancellation and failure sentences from findings 3 and 10 with the suggested text. Test 2 keeps `assertThat(firstResponse).isNotDone()`.

22. **Test code smells (nit).**
    - `ToolLoopRequestTest.requestBuilder(ToolLoopConfig config)` (line 52) and `runWithWeatherTool(ToolLoopConfig config)` (line 219) shadow the `config` field. Rename the parameters, for example `serviceConfig`.
    - `FrameworkToolLoopRunnerTest` test 2 declares the local record `ToolStart` (line 137) between statements, while `ModelCall` is a private nested record at the end of the class (line 205). Move `ToolStart` next to `ModelCall`.

    - Decided by the user on 2026-12-16: **fix as suggested.** Rename the parameters of `requestBuilder(ToolLoopConfig)` and `runWithWeatherTool(ToolLoopConfig)` to `serviceConfig`. Move `ToolStart` to a private nested record next to `ModelCall`.

23. **The PLAN.md Tool inputs row has finding 1's last sentences after the "Reused tools" text (nit, plan).**
    - "A fail-fast check or a WARN was rejected. The runner can see only guardrails set on `AiServiceTool` ... The public Javadoc states this without naming internal mechanics such as binding, a loop test pins it, and the PR notes say so." These describe "Missing guardrail service", but they come after "Core passes the check: ...", the last sentence of "Reused tools". Move them back before "**Reused tools**".

    - Decided by the user on 2026-12-16: **fix as suggested.** Move the three sentences back before "**Reused tools**", without other changes.

24. **Upstream moved 7 commits, including the Spotless plugin bump from 2.46.1 to 3.12.0 (#7521) (information, before committing).**
    - None of the 7 commits touches the `langchain4j` module's sources. The Palantir version (2.89.0) is unchanged, but the plugin major version is new.
    - The sync routine says to rebase before the next task or step. After the rebase, run the Spotless command from "Spotless on new files only" again (check that `-DspotlessFiles` still selects the 43 files and whether formatting changes), and rerun the module. This is not a 03g defect.
    - Decided by the user on 2026-12-16: **handle it in the next 03g session, not Task 06.** The sync routine already rebases. The one-time check (the Spotless command still works with plugin 3.12.0, and any reformatting stays separate from the 16–23 changes and is noted in the Outcome) is in the task file's third-review bullet.

Considered, no action:
- **The `for` loop in `reusing_tools_accepts_different_configs_with_the_same_guardrail_service_or_none`.** It matches the class (`requires_exactly_one_start_mode`, `rejects_a_hand_built_result_and_a_copy_of_a_runner_result`).
- **`if (isDynamic)` in the new execution test.** The sibling `nonfatal_guardrail_errors_go_to_the_model_and_only_output_rejections_replace_results(boolean input)` branches the same way.
- **Identity comparison with `orElse(null) ==`.** Deliberate: the decision says "same instance". `Optional.equals` would give the same result today, since `ToolGuardrailService` doesn't override `equals`, but `==` states the intent.
- **`illegalArgument(String format, Object...)` with a constant message.** The message has no `%`.
- **`package-info.java` wrapping.** One sentence per line, like the start of the paragraph. All lines are within 120.
- **Four `assertThat` statements in the new execution test.** Different subjects, as in the sibling guardrail tests.
- **No positive check that the tool ran on `toolExecutor` in test 2.** The decision chose "neither caller nor announcing thread" (finding 11).

### Decisions

- Finding 16: **(b′)**, decided 2026-12-16. 03g is reopened: unchecked in PLAN.md and `task-03-build-shared-driver.md` (Task 03 too, and its "All seven steps" Done-when item), both Outcome headings say "reopened 2026-12-16" (the Task 03 summary's anchor follows), and the task file has a new bullet and two unchecked Done-when items.
- Findings 17–23: **fix**, decided 2026-12-16, as recorded under each finding. 21 uses the suggested text, not just the `<p>`. 24: the next 03g session checks Spotless 3.12.0 after its rebase (task-file bullet).

Every third-review finding is decided. Next: implement 16–23 in a separate session, uncommitted.

## Fourth review (2026-12-16)

### What was checked

Every third-review decision is in place:
- **16 (b′).** `ToolLoopRequest.Builder.build()` rejects a non-empty `dynamicToolProviders` list with `reusingToolsOf` ("dynamicToolProviders and reusingToolsOf are mutually exclusive"). The `reusingToolsOf` Javadoc has the tool search rule, the `dynamicToolProviders` setter has the exclusivity sentence and the accessor says "empty when reusing tools". `ToolLoopRequestTest.reusing_tools_rejects_dynamic_tool_providers` pins the check. `a_reprompt_reuses_initial_dynamic_tools_and_refreshes_them_only_after_execution` clears the providers and still sees three refreshes. Tool search has two cases: `a_reprompt_keeps_the_search_tool_but_discards_discoveries(hasSearchStrategy)` (the reused search tool is advertised and works without a configured strategy) and `a_reprompt_cannot_enable_search_when_reusing_tools_from_a_run_without_search`. Task 04's reprompt bullet now says to clear both tool sources.
- **17.** The `reusingToolsOf` Javadoc matches the decided text word for word. The PR note has "unless the reused run had no tools" (see finding 32 for its wording).
- **18.** `InitialTools.acceptsGuardrailService(Optional)` holds the `Empty` and identity logic. `RunnerResult.initialToolsOf(ToolLoopResult)` is used by `build()`, `DefaultToolLoopRunner` and the tests that used to cast. `ToolLoopRequest.java` no longer imports `ToolServiceContext`. But see finding 25: the runner change goes beyond `initialToolsOf`.
- **19.** `build()` runs the checks in the decided order: start mode, static resolver, `ensureNotNull(dynamicToolProviders)`, provider exclusivity, the resume rule, then the reuse block. `rejects_a_hand_built_result_and_a_copy_of_a_runner_result` asserts "produced by the runner". `a_resume_cannot_reuse_tools_even_from_a_runner_result` also covers a reused run with tools and a different service. `rejects_a_null_dynamic_tool_provider_list` pins the `IllegalArgumentException` for a null list.
- **20.** `bindResolvedTools` has both parameters on one continuation line.
- **21.** `ToolLoopModelInvoker.invoke` is split with `<p>`, and the second paragraph has the suggested text.
- **22.** `requestBuilder(ToolLoopConfig)` and `runWithWeatherTool(ToolLoopConfig)` take `serviceConfig`. `ToolStart` is a private nested record next to `ModelCall`.
- **23.** The three "Missing guardrail service" sentences come before "**Reused tools**" in the Tool inputs row.
- **24.** The branch was rebased onto `dc017ca97` (8 upstream commits since `f73fb3d60`, not 7: `dc017ca97` landed after the third review). The Outcome records that Spotless 3.12.0 reformatted none of the 43 files and that the command is unchanged. The upstream decision-model change (`isConfigurationError` in core) is why the module now has to be built with `-am`.
- **Earlier findings.** No Java or plan file calls `executeToolsOrThrow`. No line added since `upstream/main` is longer than 120 characters, including the untracked framework test.
- **Bookkeeping.** 03g and Task 03 are checked in PLAN.md and `task-03-build-shared-driver.md`, both Outcome headings say "(complete)", the Task 03 summary anchor resolves, and every Done-when item in the task file is checked.

Evidence: after a fresh fetch, the branch is 15 ahead of and 0 behind `upstream/main` (`dc017ca97`), and 0/0 against the fork (`0a08b41e8`). `./mvnw -B -ntp -pl langchain4j -am -o -Dspotless.skip=true test` passed inside the sandbox: the `langchain4j` module ran 4,768 tests, 19 skipped, 0 failures, 0 errors, including 26 in `ToolLoopRequestTest`, 57 in `ToolLoopRunnerTest`, 39 in `ToolLoopExecutionTest` and 2 in `FrameworkToolLoopRunnerTest`. This matches the Outcome. `spotless:check` (no apply) with the plan's file list selects 43 files, passes, and leaves the working tree unchanged. `javadoc -Xdoclint:all,-missing -Werror --release 17` over the loop package, `ToolService` and `CompensatedToolExecution` passes, with `langchain4j-core/target/classes` first on the classpath because the installed core jar predates the rebase. It generates 29 loop pages plus 2 for `CompensatedToolExecution`.

There are no correctness bugs in the 03g changes. Finding 25 is an unrecorded runner change with no behavior change, and finding 26 is a docs pointer for Task 06. The rest are test, Javadoc, code-quality and plan nits.

### New findings

25. **The runner's tool search selection changed beyond finding 18, and the change is not recorded (low, code and plan).**
    - Finding 18 asked only to use `RunnerResult.initialToolsOf` in `DefaultToolLoopRunner` line 93. The implementation also changed the search chain from `reused.flatMap(InitialTools::search).or(() -> config...)` to `reused.map(InitialTools::search).orElseGet(() -> config...).orElse(null)`. A reused run without search used to build an unused `ToolSearchService` from the config's strategy. Now it builds none.
    - There is no visible behavior change: the reused context has no search executors, so `isToolSearchExecutor` never matches, and `addFoundTools` finds no `FOUND_TOOLS_ATTRIBUTE`. So `a_reprompt_cannot_enable_search_when_reusing_tools_from_a_run_without_search` passes on both the old and the new code. It pins the documented rule, not this change. That is fine, but no Outcome or decision mentions the change.
    - Readability: `map` to an `Optional<Optional<ToolSearchService>>`, then `orElseGet`, then `orElse(null)` makes the reader work out that a reused run with no search wins over the config.
    - Suggested fix: keep the code, and add a one-line comment above it, such as "A reused run keeps its own tool search, even none. The configured strategy applies only to a fresh run." Add one sentence to the Outcome's "Reusing tools" paragraph: the runner no longer builds a search service from the configuration for a run that reuses tools, with no behavior change.

    - Decided by the user on 2026-12-16: **fix as suggested.** Keep the `map`/`orElseGet`/`orElse` chain, and add the comment above it in `DefaultToolLoopRunner`. Add the Outcome sentence to the "Reusing tools" paragraph, and say there that `a_reprompt_cannot_enable_search_when_reusing_tools_from_a_run_without_search` pins the documented rule, not the code change. No new test.

26. **The guardrail extension-points guide tells frameworks the opposite of the runner's rule, and Task 06 doesn't name it (low, docs pointer for Task 06).**
    - `docs/docs/tutorials/_guardrails-extension-points.mdx` line 23 tells a framework that builds its own `ToolServiceContext`: "A context built without a tool guardrail service uses the tool guardrail service of the AI Service ... so the tool guardrails of the AI Service are never skipped." With the runner, a framework that sets no `toolGuardrailService` gets no tool guardrails ("Missing guardrail service"). There is no AI Service to fall back to.
    - Task 06 has only a generic bullet ("Review public Javadoc and the ... guardrail guides"). Its "Quarkus reprompts" item says to confirm that the framework can use `firstResponse` and `reusingToolsOf`, but not the two new reuse rules (same guardrail service instance, no dynamic providers of its own).
    - Suggested fix: add a named Task 06 bullet: when the guides document the runner for frameworks, state next to that paragraph that the runner runs tool guardrails only with `ToolLoopConfig.toolGuardrailService`, and that a reprompt reusing tools needs the same service instance and passes no dynamic providers. Extend the "Quarkus reprompts" item with the two reuse rules. No 03g docs change: Task 06 owns the guides.

    - Decided by the user on 2026-12-16: **fix as suggested.** In `task-06-verify-and-document.md`, add a named bullet next to the guide review: when the guides document the runner for frameworks, `_guardrails-extension-points.mdx` (the paragraph that says the AI Service's tool guardrails are never skipped) states that the runner runs tool guardrails only with `ToolLoopConfig.toolGuardrailService`, and that a reprompt reusing tools needs the same service instance and passes no dynamic providers of its own. Extend the "Quarkus reprompts" item with the same two reuse rules. Don't change `docs/` in 03g.

27. **No test pins the tool-search-only case of the reuse exemption (nit, test).**
    - The `reusingToolsOf` Javadoc and the Outcome ("Only a run without static tools, dynamic providers or tool search is exempt") name three conditions. `ToolLoopRequestTest` covers static tools (`runWithWeatherTool`) and a provider that returns no tools. A run with only a tool search strategy (no static tools, no providers) gets a non-`Empty` context (`createContextForLoop` checks `toolSearchService == null`), so the check applies, but nothing pins it.
    - Fix: add a case where the original config has a tool search strategy and no tools, and the reprompt uses a different guardrail service and is rejected. For example, parameterize `a_provider_returning_no_tools_still_requires_the_same_guardrail_service` over "provider without tools" and "search only", and rename it to fit.

    - Decided by the user on 2026-12-16: **fix as suggested.** Parameterize the provider test over "provider without tools" and "search only" (the original config has a tool search strategy and no static tools or providers), assert the guardrail service mismatch for both, and rename it for both cases, for example `a_run_with_tools_from_a_provider_or_search_still_requires_the_same_guardrail_service`.

28. **The renamed search test lost half of its name (nit, test).**
    - `search_exposes_found_tools_only_on_subsequent_requests` became `a_reprompt_keeps_the_search_tool_but_discards_discoveries`. No decision asked for the rename. The test still checks the original run's discovery timing (`List.of(search), discovered, discovered`), and no other test name says that. `search_remains_available_without_static_tools_or_providers` covers a different case.
    - `a_reprompt_cannot_enable_search_when_reusing_tools_from_a_run_without_search` starts with `firstRequest` (the `ScriptedModel` default). A real reprompt starts with `firstResponse`, as the other reprompt tests do. The rule doesn't depend on it, but the name says "reprompt".
    - Fix: a name that covers both halves, for example `search_exposes_found_tools_on_later_requests_and_a_reprompt_keeps_only_the_search_tool`. Optionally, start the no-search reprompt from `firstResponse(ANSWER)` with `firstRequest(null)`.

    - Decided by the user on 2026-12-16: **fix both parts.** Rename the search test with the suggested name (or an equally descriptive one that covers the original run's discovery timing and the reprompt). Start the no-search reprompt from the class's `first` field (`responseWithToolCalls(toolCall("1", "weather"))`) with `firstRequest(null)`, as the other reprompt tests do:
      ```java
      var reprompt = model.requestBuilder(config, profile)
              .firstRequest(null)
              .firstResponse(first)
              .staticToolResolver(null)
              .reusingToolsOf(previous)
              .build();
      ```
      Keep `new ScriptedModel(ANSWER, ANSWER)` and the two-request assertion `containsExactly(tools, tools)`. Request 1 is the original run's. Request 2 is the reprompt's follow-up after the weather call, which is where a search tool would be advertised and found tools added. Capture the reprompt's result and chain a check that it ran the weather tool (`toolExecutions()` has a single element with result `"rain"`), so the test shows that request 2 came from the tool round.
    - **Corrected by the user on 2026-12-16.** The decision first said `firstResponse(ANSWER)`, as the suggestion above does. `ANSWER` has no tool calls, so the reprompt would end without a model request, the two-request assertion would fail, and nothing would check the tools a reprompt advertises. Use `firstResponse(first)` as above.

29. **`dynamicToolProviders` validation is now split three ways (nit, code smell).**
    - `build()` calls `ensureNotNull(dynamicToolProviders, ..)` near the top and `ensureNoNullElements(dynamicToolProviders, ..)` near the bottom. The record constructor dropped its `ensureNotNull` for providers but keeps it for `retrievedTextsForReview`. Each check is correct (`ensureNoNullElements` accepts a null collection, so the early `ensureNotNull` is needed), but the reader has to look in three places to learn what a valid list is, and the two list inputs are validated differently.
    - Fix: put both provider checks together at the top, for example `ensureNoNullElements(ensureNotNull(dynamicToolProviders, "dynamicToolProviders"), "dynamicToolProviders")`, and remove the later call. Move the `retrievedTextsForReview` null check from the record constructor into `build()` next to its `ensureNoNullElements`, so the constructor does no list validation. No behavior change. `rejects_a_null_dynamic_tool_provider_list` covers the provider path.

    - Decided by the user on 2026-12-16: **fix as suggested.** Validate `dynamicToolProviders` once, near the top of `build()`, with `ensureNoNullElements(ensureNotNull(dynamicToolProviders, ..), ..)` before the exclusivity check, and remove the later `ensureNoNullElements` call. Move the `retrievedTextsForReview` null check from the `DefaultToolLoopRequest` constructor into `build()`, next to its `ensureNoNullElements`. The constructor keeps only `List.copyOf`. No behavior change and no new test: `rejects_a_null_dynamic_tool_provider_list` and the existing null-element checks cover it.

30. **The guardrail service error message drops "instance" (nit, wording).**
    - Finding 17 added "instance" to the Javadoc. The message is still "reusingToolsOf requires the same tool guardrail service as the original run". A framework that builds two equivalent services gets a message that seems to say they match.
    - Fix: "reusingToolsOf requires the same tool guardrail service instance as the run it reuses". The tests assert "tool guardrail service", so they keep passing.

    - Decided by the user on 2026-12-16: **fix as suggested.** Use "reusingToolsOf requires the same tool guardrail service instance as the run it reuses". The `assertGuardrailServiceMismatch` assertion stays as is.

31. **`ToolLoopRequest.Builder` Javadoc wrapping and the providers setter's exclusivity (nit, Javadoc).**
    - The `reusingToolsOf` Javadoc wraps its first three sentences mid-sentence, then puts one sentence per line. Pick one style. `package-info.java` uses one sentence per line.
    - The `dynamicToolProviders` setter says "Mutually exclusive with {@link #reusingToolsOf}", but an empty list is allowed with it (and is the default). `reusingToolsOf` itself says "a non-empty ... list". Suggested: "A non-empty list is mutually exclusive with {@link #reusingToolsOf}, which keeps the previous run's providers."

    - Decided by the user on 2026-12-16: **fix both parts.** Put one sentence per line in the `reusingToolsOf` Javadoc, like `package-info.java`, without changing its words. Use the suggested `dynamicToolProviders` setter sentence.
    - **Clarified on 2026-12-16, after a question from the implementing session: sentences longer than one line.** At the builder's Javadoc indentation, two sentences don't fit within 120 characters: the guardrail sentence of `reusingToolsOf` (129) and the new `dynamicToolProviders` setter sentence (121). Start each sentence on its own line, and continue a sentence that is too long on the next line, breaking after the comma. Don't reword them. `package-info.java` lines 13–14 already wrap a long sentence this way.
      ```java
               * Requires the same tool guardrail service instance as the run that produced the result,
               * or none when that run had none.
      ```
      ```java
               * A non-empty list is mutually exclusive with {@link #reusingToolsOf},
               * which keeps the previous run's providers.
      ```

32. **The PR note's reuse sentences read awkwardly (nit, PLAN.md).**
    - "... as the run it reuses unless the reused run had no tools. The exemption requires no static tools, dynamic tool providers or tool search. Otherwise, `ToolLoopRequest.build()` rejects a different service." "Otherwise" follows the exemption sentence, so it reads as "when the exemption requires ...". The note also leaves out "or none when that run had none", which the Javadoc has.
    - Suggested: "A reprompt that reuses tools must use the same guardrail service instance as the run it reuses, or none when that run had none. `ToolLoopRequest.build()` rejects anything else, unless the reused run had no static tools, dynamic tool providers or tool search."

    - Decided by the user on 2026-12-16: **fix as suggested.** Replace the two reuse sentences of the PR note "Tool guardrails need the guardrail service (03g)" with the suggested text. Keep the note's other sentences.

33. **A builder named `request` in the new execution test (nit, test naming).**
    - `without_a_guardrail_service_the_runner_skips_the_output_guardrail_and_sends_the_raw_result` assigns `model.requestBuilder(..)` to `var request` and calls `request.build()`. The branch naming review renamed exactly this pattern to `requestBuilder`.
    - Fix: rename the local to `requestBuilder`.

    - Decided by the user on 2026-12-16: **fix as suggested.**

34. **The third-review verification doesn't mention finding 20, and the second-review sentence about it is now stale (nit, PLAN.md).**
    - The "Verification after the second review" paragraph says "After wrapping the `bindResolvedTools` parameters ... by hand". Finding 20 then changed that layout to Palantir's single continuation line. The third-review paragraph doesn't say so. Someone who reads the Outcome alone would think the one-per-line layout stands.
    - Fix: add to the third-review paragraph that `bindResolvedTools` now has both parameters on one continuation line, as palantir-java-format 2.89.0 formats it, wrapped by hand because `ToolService` is not a new file.

    - Decided by the user on 2026-12-16: **fix as suggested.** Leave the second-review sentence as history, and add the finding 20 sentence to the third-review verification paragraph (or to the new fourth-review verification paragraph).

Considered, no action:
- **Upstream `dc017ca97` (policies and approvers fail on configuration errors).** The runner calls policies through `ToolService` and doesn't catch their exceptions itself. The policy suites pass on the branch. No 03g change.
- **`acceptsGuardrailService(Optional<ToolGuardrailService>)`, an `Optional` parameter.** This is the signature finding 18 decided. The caller passes the config accessor's `Optional` straight through.
- **The `(RunnerResult) source` casts in the `ToolLoopResult` builders (lines 151, 313, 474).** They come from earlier steps and read `returnBehaviors` from a source already known to be a runner result. Out of scope for 03g.
- **A reprompt of a reprompt.** The reprompt's `InitialTools` is the first run's, so the check compares against the first run's service. This is consistent with the rule.
- **Task 05's `TokenStream` reprompt.** It goes through `ToolAwareRepromptExecutor.wrap`, which Task 04 wires with both tool sources cleared, so Task 05 needs no copy of the instruction.
- **Method-level `@ParameterizedTest` inside the `@ParameterizedClass` test classes.** This gives three profiles times two cases, matching the sibling tests.

### Decisions

- Findings 25–34: **fix all**, decided 2026-12-16, as recorded under each finding. For 26, the fix is the two Task 06 edits, not a `docs/` change. 03g is reopened: unchecked in PLAN.md and `task-03-build-shared-driver.md` (Task 03 too, and its "All seven steps" Done-when item), both Outcome headings say "reopened 2026-12-16" (the Task 03 summary's anchor follows), and the task file has a new bullet and two unchecked Done-when items.

Every fourth-review finding is decided. Next: implement 25–34 in a separate session, uncommitted.

## Fifth review (2026-12-16)

### What was checked

Every fourth-review decision is in place:
- **25.** `DefaultToolLoopRunner` keeps the `map`/`orElseGet`/`orElse` chain with a comment above it ("Reuse the original run's tool search, even if it had none. Only fresh runs use the configured strategy."), worded differently from the suggestion but with the same meaning. The "Reusing tools" Outcome paragraph says the runner no longer builds a search service when reusing tools, with no visible change, and that `a_reprompt_cannot_enable_search_when_reusing_tools_from_a_run_without_search` pins the rule and passes with either implementation.
- **26.** `task-06-verify-and-document.md` has a named bullet for `_guardrails-extension-points.mdx` (the relative link resolves), and the "Quarkus reprompts" item has both reuse rules. No `docs/` change. See finding 43 for the bullet's wording.
- **27.** `an_empty_provider_or_search_alone_still_requires_the_same_guardrail_service(isSearchOnly)` covers both cases, and the rejection proves that neither context is `Empty`. See finding 37.
- **28.** The search test is `search_exposes_found_tools_on_later_requests_and_a_reprompt_keeps_only_the_search_tool`. The no-search reprompt starts from `firstResponse(first)` with `firstRequest(null)`, keeps `containsExactly(tools, tools)` and checks the single `"rain"` execution.
- **29.** `build()` validates `dynamicToolProviders` once with `ensureNoNullElements(ensureNotNull(..))`, before the exclusivity check. `retrievedTextsForReview` is validated the same way next to `messages`. The `DefaultToolLoopRequest` constructor only copies both lists. See finding 36 for the tests.
- **30.** The message is "reusingToolsOf requires the same tool guardrail service instance as the run it reuses".
- **31.** `reusingToolsOf` has one sentence per line, words unchanged, with the guardrail sentence continued after the comma. The `dynamicToolProviders` setter has the "A non-empty list ..." sentence, wrapped the same way.
- **32.** The PR note has the suggested two sentences.
- **33.** The local in the no-service guardrail test is `requestBuilder`.
- **34.** The third-review verification paragraph says that `bindResolvedTools` has both parameters on one continuation line (see finding 42 for "we").
- **Earlier findings.** `ToolService.executeTools` has no hunk against `upstream/main`. The diff adds exactly nine `public @Internal` members to `ToolService`, which matches the table. `ToolLoopRequest.java` doesn't import `ToolServiceContext`. No Java file calls `executeToolsOrThrow`.
- **Bookkeeping.** 03g and Task 03 are checked in PLAN.md and `task-03-build-shared-driver.md` (including "All seven steps"), both Outcome headings say "(complete)", the Task 03 summary anchor resolves, and every Done-when item in the task file is checked.

Evidence: after a fresh fetch, the branch is 15 ahead of and 0 behind `upstream/main` (`dc017ca97`), and 0/0 against the fork (`0a08b41e8`). `./mvnw -B -ntp -pl langchain4j -am -o -Dspotless.skip=true test` passed inside the sandbox this time across all ten modules. The `langchain4j` module ran 4,769 tests, 19 skipped, 0 failures and 0 errors, including 536 loop tests, 45 framework tests, 27 in `ToolLoopRequestTest`, 57 in `ToolLoopRunnerTest`, 39 in `ToolLoopExecutionTest` and 2 in `FrameworkToolLoopRunnerTest`. This matches the Outcome. `spotless:check` (no apply) with the plan's file list selects 43 files, passes and leaves the working tree unchanged. `javadoc -Xdoclint:all,-missing -Werror --release 17` over the loop package, `ToolService`, `ToolExecutionRound` and `CompensatedToolExecution`, with `langchain4j-core/target/classes` first on the classpath, passes with no output. No Java line added since `upstream/main` is longer than 120 characters, including the untracked framework test (the longest new lines are 119).

There are no correctness bugs in the 03g changes. I also traced the reuse check for the two exempt-looking cases: `bindResolvedTools` records the guardrail service even when no tools are resolved, and `ToolSearchService.adjust` and `refreshDynamicProviders` copy the context with `toBuilder()`, so a provider-only or search-only run keeps its service and a same-instance reprompt is accepted. Findings 35–37 are a stale Task 06 item and two test gaps. The rest are Javadoc, plan and code-quality nits.

### New findings

35. **Task 06's "Line length" item still lists `bindResolvedTools` as a known case to fix (low, plan).**
    - `task-06-verify-and-document.md`, "Line length": "Known case: the `ToolService.bindResolvedTools` signature, added by Task 03b (`d1ca5f771`) and found in the fifth 03e review. Spotless does not wrap it, so wrap the parameters by hand." 03g already wrapped it (findings 14 and 20), so a Task 06 session would look for work that is done.
    - `d1ca5f771` is a pre-rebase hash. It is not on the branch. Task 03b is now `3e0957318`.
    - Fix: replace the two "Known case" sentences with "Task 03g wrapped the `ToolService.bindResolvedTools` signature by hand.", or delete them. Keep the rest of the item.
    - Decided by the user on 2026-12-16: **fix**, by replacing the two "Known case" sentences in Task 06's "Line length" item with "Task 03g wrapped the `ToolService.bindResolvedTools` signature by hand." Keep the rest of the item.

36. **Only one of the null checks that finding 29 moved has a test (low, test).**
    - Finding 29 was decided with "no new test: `rejects_a_null_dynamic_tool_provider_list` and the existing null-element checks cover it". No such request checks exist. `ToolLoopRequestTest` has only the null provider list test. The only null-element test in the package is `ToolLoopResumeTest.a_null_tool_list_or_element_fails_before_writing_memory`, which tests the static resolver's answer, not the builder. No test checks a null `retrievedTextsForReview` list, a null element in either list or a null element in `messages`.
    - The Outcome covers this with "A separate AssertJ check confirmed that null lists and null elements fail with the field name". That was a one-off check that isn't committed, so moving the checks again (Task 04 or 06) could break them without a failing test.
    - Fix: replace `rejects_a_null_dynamic_tool_provider_list` with one parameterized test in `ToolLoopRequestTest`, and name it in the Outcome instead of "a separate AssertJ check":
      ```java
      private static Stream<Arguments> nullListsAndElements() {
          return Stream.of(
                  arguments("dynamicToolProviders", named("null provider list", setInput(builder -> builder.dynamicToolProviders(null)))),
                  arguments("dynamicToolProviders", named("null provider", setInput(builder -> builder.dynamicToolProviders(Collections.singletonList(null))))),
                  arguments("retrievedTextsForReview", named("null text list", setInput(builder -> builder.retrievedTextsForReview(null)))),
                  arguments("retrievedTextsForReview", named("null text", setInput(builder -> builder.retrievedTextsForReview(Collections.singletonList(null))))),
                  arguments("messages", named("null message", setInput(builder -> builder.messages(Collections.singletonList(null))))));
      }

      private static Consumer<ToolLoopRequest.Builder> setInput(Consumer<ToolLoopRequest.Builder> setter) {
          return setter;
      }

      @ParameterizedTest(name = "{1}")
      @MethodSource("nullListsAndElements")
      void rejects_a_null_list_or_element(String field, Consumer<ToolLoopRequest.Builder> invalidInput) {
          var builder = requestBuilder().firstRequest(first);
          invalidInput.accept(builder);

          assertThatIllegalArgumentException().isThrownBy(builder::build).withMessageContaining(field);
      }
      ```
      Palantir reformats the long `arguments` lines. The `setInput` helper only gives the lambdas a target type. A cast `(Consumer<ToolLoopRequest.Builder>)` works too.
    - Decided by the user on 2026-12-16: **fix as suggested.** Replace `rejects_a_null_dynamic_tool_provider_list` with the parameterized `rejects_a_null_list_or_element` and its five cases: a null provider list, a null provider, a null text list, a null text and a null message. Each case asserts an `IllegalArgumentException` whose message names the field. Use the `setInput` helper or a cast, whichever reads better after Palantir. Finding 42 names the test in the Outcome.

37. **For provider-only and search-only runs, the exemption test checks only the rejection (low, test).**
    - `an_empty_provider_or_search_alone_still_requires_the_same_guardrail_service` gives the reprompt a different service and expects a rejection. That would also happen if those contexts lost the original service: the check would compare `null` with the new service. The accepting case, where the same instance builds, is tested only with static tools. `reusing_tools_accepts_different_configs_with_the_same_guardrail_service_or_none` uses `runWithWeatherTool`.
    - Today the service survives (see "What was checked"). But if `createContextForLoop` ever returned a context without the service for these runs, a same-instance reprompt would be rejected, and no request test would fail. That is core's normal case for an AI Service that uses only tool search or a dynamic provider.
    - Fix: in the same parameterized test, also build a reprompt with `originalConfig` and assert `reusingToolsOf()` `containsSame(previous)` before the mismatch assertion. Rename the test for both checks, for example `an_empty_provider_or_search_alone_requires_the_same_guardrail_service_instance`.
    - Decided by the user on 2026-12-16: **fix as suggested.** In the parameterized test, first build a reprompt with `originalConfig` (the same service instance) and assert that `reusingToolsOf()` `containsSame(previous)`, then keep the mismatch assertion. Rename the test to `an_empty_provider_or_search_alone_requires_the_same_guardrail_service_instance`. Mention the accepting case in the Outcome's "Reusing tools" paragraph.

38. **The PLAN.md "Reused tools" decision still says "unless the reused run had no tools" (nit, plan).**
    - Finding 17 fixed this wording in the Javadoc and the PR note: a run whose provider returned no tools, or that has only tool search, still gets the check. The Tool inputs row, which the Task 04–06 sessions read first, still says "`ToolLoopRequest.build()` rejects any other combination with an `IllegalArgumentException`, unless the reused run had no tools."
    - Fix: "... unless the reused run had no static tools, dynamic tool providers or tool search."
    - Decided by the user on 2026-12-16: **fix as suggested.** In the PLAN.md Tool inputs row ("Reused tools"), replace "unless the reused run had no tools" with "unless the reused run had no static tools, dynamic tool providers or tool search". No other change to the row.

39. **The `reusingToolsOf` Javadoc lists two exclusions but leaves out `resume` (nit, Javadoc).**
    - `build()` rejects `resume` with `reusingToolsOf` ("A resume must resolve tools again"), and finding 19 moved this check into the exclusivity block. The rewritten Javadoc ends with "Mutually exclusive with {@link #staticToolResolver} and a non-empty {@link #dynamicToolProviders} list." The `resume` setter doesn't mention it either. A reader of either method would assume the two combine.
    - Fix, continued after the comma as finding 31 decided, because one line would be 130 characters:
      ```java
               * Mutually exclusive with {@link #resume}, {@link #staticToolResolver}
               * and a non-empty {@link #dynamicToolProviders} list.
      ```
    - Decided by the user on 2026-12-16: **fix as suggested.** Replace the last sentence of the `reusingToolsOf` Javadoc with the two lines above, without other changes. The `resume` setter stays as is.

40. **Builder validation is still split between `build()` and the record constructor (nit, code smell, optional).**
    - After finding 29, `build()` checks `config`, the start mode, the exclusions, the resume inputs, the method key, the three lists and `executionProfile`. `DefaultToolLoopRequest`'s constructor still checks `invocationContext`, `modelInvoker` and `observer` with `ensureNotNull`. Finding 29 moved the list checks so the constructor would do no list validation. The same reasoning applies to these three: a reader has to look in two places to learn what `build()` requires. This dates from 03a.
    - Fix: move the three `ensureNotNull` calls into `build()`, next to `ensureNotNull(executionProfile, ..)`, so the constructor only maps. No behavior change. `requires_the_service_config_context_profile_and_invoker` covers it. Or leave it as is: it is correct.
    - Decided by the user on 2026-12-16: **fix.** Move `ensureNotNull(invocationContext, ..)`, `ensureNotNull(modelInvoker, ..)` and `ensureNotNull(observer, ..)` from the `DefaultToolLoopRequest` constructor into `build()`, next to `ensureNotNull(executionProfile, ..)`, keeping the field names in the messages. The constructor then only maps the builder. No behavior change and no new test: `requires_the_service_config_context_profile_and_invoker` covers it.

41. **The no-search reprompt test names its reprompt config `config` (nit, test naming).**
    - In `a_reprompt_cannot_enable_search_when_reusing_tools_from_a_run_without_search`, `var config` is the reprompt's config with a search strategy. The next test calls the same role `repromptConfig`, and there `config` is the original run's.
    - Fix: rename it to `repromptConfig`.
    - Decided by the user on 2026-12-16: **fix as suggested.**

42. **Wording in the Task 03g Outcome (nit, PLAN.md).**
    - "Fourth review" paragraph: "`ToolLoopRequest.Builder.build()` now checks each required list and its elements together". Both lists are optional and default to empty; they only must not be null. "A separate AssertJ check confirmed ..." doesn't say what ran, which is the same problem as finding 7. Suggested: "`ToolLoopRequest.Builder.build()` now checks in one place that `dynamicToolProviders` and `retrievedTextsForReview` are not null and hold no null elements, before the request copies them." Then name the test from finding 36.
    - Third-review verification: "we wrapped both `bindResolvedTools` parameters by hand" is the only first-person sentence in the Outcomes. Suggested: "Both `bindResolvedTools` parameters were wrapped by hand ...".
    - Decided by the user on 2026-12-16: **fix both parts as suggested.** Reword the "Fourth review" paragraph's list sentence and replace "A separate AssertJ check confirmed ..." with a sentence naming `rejects_a_null_list_or_element` (finding 36). Make the third-review sentence impersonal. Leave the other Outcome text as history.

43. **The new Task 06 guide bullet makes a conditional decision unconditional (nit, plan).**
    - Finding 26 decided "when the guides document the runner for frameworks, `_guardrails-extension-points.mdx` ... states that ...". The bullet says "document the runner next to the paragraph explaining why ...", which requires Task 06 to add runner documentation to that guide.
    - Fix: either restore the condition ("When the guides document the runner for frameworks, state next to the paragraph ...") or keep the stronger wording and record it as the user's intent. The second is reasonable, because that paragraph will be wrong for runner users once Quarkus migrates.
    - Decided by the user on 2026-12-16: **fix by restoring the condition.** In `task-06-verify-and-document.md`, start the guide bullet with "When the guides document the runner for frameworks, state next to the paragraph explaining why ...", and keep its two rules. The "Quarkus reprompts" item stays as is.

Considered, no action:
- **`rejects_two_tool_sources` became `reusing_tools_rejects_a_static_tool_resolver`.** No decision asked for the rename, but finding 16 allowed a sibling test, and the old name became inaccurate once providers got their own test.
- **The search test's reprompt starts from `firstRequest`, while finding 28 moved the other reprompt to `firstResponse`.** This is deliberate. Request 4 (`List.of(search)`) is the evidence that the reprompt drops the earlier discoveries. A reprompt that starts from a response would have no request showing its starting tools.
- **Mixed Javadoc styles in `ToolLoopRequest.Builder`.** `staticToolResolver`, `reusingToolsOf` and `dynamicToolProviders` use one sentence per line, while the other setters wrap mid-sentence. This follows from finding 31's decision, which covered only those members.
- **`config.toolGuardrailService(null)` changes the builder field in the no-service test.** Each JUnit test gets its own instance, as decided in finding 12.
- **`ToolLoopResult.java` imports `ToolGuardrailService`.** Only the package-private `InitialTools` uses it. No public signature exposes it.
- **The "Fourth review" Outcome paragraph lists changes by review, while earlier reviews' changes are grouped by topic.** It reads fine, and regrouping now would churn the history.
- **Public API counts.** `initialToolsOf` and `acceptsGuardrailService` are package-private, so the Outcome's 31 types and 188 methods still hold.

### Decisions

- Findings 35–43: **fix all**, decided 2026-12-16, as recorded under each finding. For 40, move the checks (not "leave it"). For 43, restore the condition. 03g is reopened: unchecked in PLAN.md and `task-03-build-shared-driver.md` (Task 03 too, and its "All seven steps" Done-when item), both Outcome headings say "reopened 2026-12-16" (the Task 03 summary's anchor follows), and the task file has a new bullet and two unchecked Done-when items.

Every fifth-review finding is decided. Next: implement 35–43 in a separate session, uncommitted.

## Sixth review (2026-12-16)

### What was checked

Every fifth-review decision is in place:
- **35.** Task 06's "Line length" item ends with "Task 03g wrapped the `ToolService.bindResolvedTools` signature by hand." The stale hash `d1ca5f771` now appears only in the review files.
- **36.** `ToolLoopRequestTest.rejects_a_null_list_or_element` replaces `rejects_a_null_dynamic_tool_provider_list`, with the five decided cases, each asserting an `IllegalArgumentException` naming the field. It uses the `setInput` helper (see finding 45). No Java or plan file outside the review files names the old test.
- **37.** `an_empty_provider_or_search_alone_requires_the_same_guardrail_service_instance(isSearchOnly)` first builds a same-instance reprompt (`containsSame(previous)`) and then asserts the mismatch. The "Reusing tools" Outcome paragraph mentions the accepting case.
- **38.** The PLAN.md "Reused tools" text says "unless the reused run had no static tools, dynamic tool providers or tool search".
- **39.** The last sentence of the `reusingToolsOf` Javadoc is the two decided lines.
- **40.** `build()` checks `invocationContext`, `modelInvoker` and `observer` next to `executionProfile`. The `DefaultToolLoopRequest` constructor only maps the builder. The required-input test also covers a null observer, which nothing tested before, and is renamed `requires_the_service_config_context_profile_invoker_and_observer`. The Outcome records the observer case but not the rename. See finding 44.
- **41.** The no-search reprompt test names its config `repromptConfig`.
- **42.** The "Fourth review" paragraph has the suggested list sentence and names `rejects_a_null_list_or_element`. The third-review verification says "were wrapped by hand".
- **43.** The Task 06 guide bullet starts with "When the guides document the runner for frameworks". See finding 47 for the rest of that sentence.
- **Earlier findings.** The diff against the merge base adds exactly 14 `public @Internal` members (nine in `ToolService`, four in `ToolExecutionRound`, one in `ToolApprovalMarker`), matching the table. `ToolLoopRequest.java` doesn't import `ToolServiceContext`. No Java or plan file calls `executeToolsOrThrow`.
- **Bookkeeping.** 03g and Task 03 are checked in PLAN.md and `task-03-build-shared-driver.md` (including "All seven steps"), both Outcome headings say "(complete)", and every Done-when item in the task file is checked. The Outcome counts add up: `ToolLoopRequestTest` went from 27 to 31 (one test removed, five cases added), the loop tests from 536 to 540 and the module from 4,769 to 4,773.

Evidence: after a fresh fetch, the branch is 15 ahead of and 0 behind `upstream/main` (`dc017ca97`), and 0/0 against the fork (`0a08b41e8`). `./mvnw -B -ntp -pl langchain4j -am -o -Dspotless.skip=true test` passed inside the sandbox across all ten modules. The `langchain4j` module ran 4,773 tests, 19 skipped, 0 failures and 0 errors, including 540 loop tests, 45 framework tests, 31 in `ToolLoopRequestTest`, 57 in `ToolLoopRunnerTest`, 39 in `ToolLoopExecutionTest` and 2 in `FrameworkToolLoopRunnerTest`. This matches the Outcome. `spotless:check` (no apply) with the plan's file list selects 43 files, passes and leaves the working tree unchanged. `javadoc -Xdoclint:all,-missing -Werror --release 17` over the loop package, `ToolService`, `ToolExecutionRound`, `CompensatedToolExecution` and `ToolApprovalMarker`, with `langchain4j-core/target/classes` first on the classpath, passes with no output. No Java line added since `upstream/main` is longer than 120 characters, including the untracked framework test.

There are no correctness bugs in the 03g changes. Finding 44 is about where the package's builders validate, which findings 29 and 40 changed for one builder only. The rest are test naming, Javadoc and plan nits.

### New findings

44. **After findings 29 and 40, `ToolLoopRequest` no longer follows the package's validation split, and `ToolLoopConfig` still splits its list check (low, code smell, needs a decision).**
    - The package's other public builders validate single fields in the record constructor that takes the builder. Six of them (`ToolLoopConfig` apart from one check, the three `ToolLoopResult` builders, `AnnouncedToolCall`, `ToolLoopModelRequest`, `CompensatedToolExecution`) have a `build()` that only calls the constructor. `ToolCallResponse.build()` checks only what its content rule needs (`response` not null, and `response must request tools`), and its constructor checks the rest. That is in line with the CLAUDE.md rule to validate in the record's constructor.
    - Before 29 and 40, `ToolLoopRequest` followed the same split: `build()` held the start mode, exclusion, resume and method key rules, and the constructor held the single-field checks. Finding 29 moved the provider list's null check into `build()`, which the new exclusivity rule needs. But 29 also moved the `retrievedTextsForReview` check, and 40 moved `invocationContext`, `modelInvoker` and `observer`, which no rule needs. Both were my recommendations, and I judged them against `ToolLoopRequest` alone. `ToolLoopRequest` is now the one builder whose single-field checks live in `build()`.
    - `ToolLoopConfig` has the split that finding 29 removed from `ToolLoopRequest`: `build()` runs `ensureNoNullElements(gatekeepers, ..)`, and the constructor runs `ensureNotNull(builder.gatekeepers, ..)` afterward. A null list passes the element check, which accepts null, and fails in the constructor. No rule needs the element check in `build()`. Nothing tests a null `gatekeepers` list, a null gatekeeper or `eventListenerRegistrar(null)`. `rejects_explicit_null_callbacks_when_building_the_config` covers only the transformer, the unknown-tool handler and the observer.
    - Options:
      - (a) Recommended: keep `ToolLoopRequest` as it is. It has by far the most rules, and one place is easier to read there. Add one sentence to the Outcome's "Fifth review" paragraph: `ToolLoopRequest.Builder.build()` holds all its checks because most of them span fields, while the other builders check single fields in their record constructors. In `ToolLoopConfig`, move the element check into the constructor (`List.copyOf(ensureNoNullElements(ensureNotNull(builder.gatekeepers, "gatekeepers"), "gatekeepers"))`), so `build()` only returns `new DefaultToolLoopConfig(this)`. Add a null `gatekeepers` list, a null gatekeeper and a null `eventListenerRegistrar` to the config null test.
      - (b) Restore the split in `ToolLoopRequest`: move the `invocationContext`, `modelInvoker` and `observer` checks (finding 40) and the `retrievedTextsForReview` checks (part of finding 29) back into the constructor. Keep `config` and the provider list in `build()`, because the rules need them. Then fix `ToolLoopConfig` and its tests as in (a). This revises a decision from the previous review.
      - (c) Leave the code. Add a named item to Task 06's checklist to choose one validation place for the package's builders.
    - Recommendation revised in the discussion (2026-12-16): (b). (a)'s reasons were not reversing finding 40 a review later and keeping `ToolLoopRequest`'s checks in one place. Neither holds up: nothing is committed, the move is about four checks, and the single-field checks don't relate to the rules beside them. (a) would also need a recorded exception while moving `ToolLoopConfig` the other way. With (b), every builder in the package follows one rule: `build()` checks what its rules need first, and the record constructor checks the rest.
    - Decided by the user on 2026-12-16: **(b).**
      - `ToolLoopRequest.Builder.build()` keeps `ensureNotNull(config, ..)`, the start-mode, exclusion, resume, reuse and method-key rules, and `ensureNoNullElements(ensureNotNull(dynamicToolProviders, ..), ..)`, which the exclusivity rule needs. It also keeps `ensureNotNull(executionProfile, ..)`, because `build()` passes `ToolLoopOperations.from(executionProfile)` to the constructor.
      - The `DefaultToolLoopRequest` constructor checks `invocationContext`, `modelInvoker` and `observer` with `ensureNotNull`, and `retrievedTextsForReview` with `List.copyOf(ensureNoNullElements(ensureNotNull(..), ..))`, so both checks of that list are in one place. `dynamicToolProviders` keeps a plain `List.copyOf`.
      - `messages` may be null (the first request's messages are then the default), and `initialMessages()` copies it with `List.copyOf`, which throws a `NullPointerException` on a null element. Move the element check into `initialMessages()`, before the copy (`List.copyOf(ensureNoNullElements(messages, "messages"))`), and remove it from `build()`.
      - `ToolLoopConfig`: move `ensureNoNullElements(gatekeepers, ..)` from `build()` into the `DefaultToolLoopConfig` constructor, together with its `ensureNotNull` (`List.copyOf(ensureNoNullElements(ensureNotNull(builder.gatekeepers, "gatekeepers"), "gatekeepers"))`). `build()` only returns `new DefaultToolLoopConfig(this)`.
      - Tests: `rejects_a_null_list_or_element` and `requires_the_service_config_context_profile_invoker_and_observer` keep passing unchanged (the messages still name the fields). Add a null `gatekeepers` list, a null gatekeeper and a null `eventListenerRegistrar` to `rejects_explicit_null_callbacks_when_building_the_config`, or to a parameterized sibling like `rejects_a_null_list_or_element`.
      - Outcome: say in the new sixth-review paragraph that finding 44 restored the split and why, and that this revises part of findings 29 and 40.

45. **The `setInput` test helper doesn't set anything (nit, test naming).**
    - `ToolLoopRequestTest.setInput(Consumer<ToolLoopRequest.Builder>)` returns its argument. It exists only to give each lambda a target type. The name reads as an action on a builder, which the CLAUDE.md naming rule asks to avoid. The name came from my fifth-review suggestion. The five cases also nest three calls deep (`arguments(.., named(.., setInput(..)))`), so Palantir spreads each over up to five lines.
    - The sibling `ToolLoopResumeTest.invalidToolResolutions` gives its lambdas a type through typed locals instead.
    - Fix: replace `setInput` with a helper that builds a whole case, so the parameter type gives the lambda its target type:
      ```java
      private static Arguments createNullInputCase(
              String field, String description, Consumer<ToolLoopRequest.Builder> setNullInput) {
          return arguments(field, named(description, setNullInput));
      }
      ```
      Each case then reads `createNullInputCase("dynamicToolProviders", "null provider list", builder -> builder.dynamicToolProviders(null))`. Behavior and display names stay the same.
    - Decided by the user on 2026-12-16: **fix as suggested.** Replace `setInput` with `createNullInputCase(String field, String description, Consumer<ToolLoopRequest.Builder> setNullInput)`, which returns `arguments(field, named(description, setNullInput))`, and build the five cases of `nullListsAndElements()` with it. The test method, its display names and its assertions stay the same.

46. **The `reusingToolsOf` Javadoc says a copied result "has no reusable state", but `build()` rejects it (nit, Javadoc).**
    - "A result built or copied by a caller has no reusable state." reads as if such a result were accepted and simply reused nothing. `build()` throws `IllegalArgumentException` ("reusingToolsOf requires a result produced by the runner"). The sentence dates from 03c. It was kept word for word in the text that finding 17 decided, and the 03g Javadoc review didn't catch it.
    - Fix: "A result built or copied by a caller has no reusable state, so it is rejected." No other change to the Javadoc.
    - Decided by the user on 2026-12-16: **fix as suggested.** Replace that sentence in the `reusingToolsOf` Javadoc with "A result built or copied by a caller has no reusable state, so it is rejected." Keep one sentence per line (finding 31).

47. **The restored Task 06 guide bullet reads as "guardrails that the runner requires" (nit, plan).**
    - "... state next to the paragraph explaining why a framework's `ToolServiceContext` never skips the AI Service's tool guardrails that the runner requires `ToolLoopConfig.toolGuardrailService` to run tool guardrails." The object of "state" comes after a long clause, so "tool guardrails that the runner requires" reads as one phrase. The Task 06 session could misread what to write.
    - Fix: "When the guides document the runner for frameworks, add a note next to the paragraph explaining why a framework's `ToolServiceContext` never skips the AI Service's tool guardrails. The note says that the runner runs tool guardrails only when `ToolLoopConfig.toolGuardrailService` is set, and that a reprompt reusing tools must use the same guardrail service instance as the original run (or none if it had none) and pass no dynamic providers of its own." Keep the link.
    - Decided by the user on 2026-12-16: **fix as suggested.** Replace the Task 06 guide bullet with the suggested two sentences and keep the link to `_guardrails-extension-points.mdx`. The "Quarkus reprompts" item stays as is.

48. **Three `ToolLoopRequest.Builder` setters accept `null` without `@Nullable` (nit, public API).**
    - `messages`, `parameters` and `cancellation` treat `null` as "use the default" (`initialMessages()`, `invocationParameters()` and `Optional.ofNullable(builder.cancellation)`). The 11 other setters that accept `null` are marked `@Nullable`, and the six that reject it are not. (`parameters` is rejected only on a resume, which its Javadoc already says.) So the annotation is the only nullness signal a framework gets, and for these three it is wrong. This dates from 03a, but 03g's job included the Javadoc of every public member.
    - The `cancellation` setter also doesn't say what happens when it isn't called. The framework test relies on the default: it cancels `request.cancellation()`.
    - Fix: mark the three parameters `@Nullable`. Add to the `cancellation` setter: "Defaults to a new future, available from {@link ToolLoopRequest#cancellation()}." No behavior change and no new test.
    - Decided by the user on 2026-12-16: **fix as suggested.** Mark the `messages`, `parameters` and `cancellation` setter parameters `@Nullable`, and add the default sentence to the `cancellation` setter Javadoc. No behavior change and no new test.

Considered, no action:
- **The "Fourth review" Outcome paragraph names a test added after the fourth-review verification.** Finding 42 decided that wording. The fifth-review verification counts include it.
- **The runner's `request.reusingToolsOf().flatMap(RunnerResult::initialToolsOf)` silently falls back to resolving tools for a result that isn't a runner result.** `build()` rejects such a result, and `DefaultToolLoopRequest` can be created only through `build()`, so the fallback can't run. Before finding 18 the cast would have thrown, which is equally unreachable.
- **`ensureNoNullElements(ensureNotNull(x, ..), ..)` repeats the field name.** Finding 29 decided this form.
- **The rename of the required-input test isn't in the Outcome.** The Task 06 naming review covers test names, and the Outcome already says what the test now covers.
- **`reusing_tools_accepts_different_configs_with_the_same_guardrail_service_or_none` loops over two configs.** As in the third review.
- **Mixed names for the earlier run in the `reusingToolsOf` Javadoc** ("a previous run", "the run that produced the result", "that run"). This is the text decided in finding 17. Each sentence is clear on its own.

### Decisions

- Finding 44: **(b)**, decided 2026-12-16 after the recommendation was revised in the discussion. 03g is reopened: unchecked in PLAN.md and `task-03-build-shared-driver.md` (Task 03 too, and its "All seven steps" Done-when item), both Outcome headings say "reopened 2026-12-16" (the Task 03 summary's anchor follows), and the task file has a new bullet and two unchecked Done-when items.
- Findings 45–48: **fix as suggested**, decided 2026-12-16, as recorded under each finding.

Every sixth-review finding is decided. Next: implement 44–48 in a separate session, uncommitted.

## Seventh review (2026-12-16)

### What was checked

Every sixth-review decision is in place:
- **44 (b).** `ToolLoopRequest.Builder.build()` keeps `ensureNotNull(config, ..)`, the start-mode, exclusion, resume, reuse and method-key rules, `ensureNoNullElements(ensureNotNull(dynamicToolProviders, ..), ..)` before the provider exclusivity check, and `ensureNotNull(executionProfile, ..)` before `ToolLoopOperations.from`. The `DefaultToolLoopRequest` constructor checks `invocationContext`, `modelInvoker` and `observer`, and both `retrievedTextsForReview` checks, and copies `dynamicToolProviders` with a plain `List.copyOf`. `Builder.initialMessages()` checks `messages` for null elements before its copy, and `build()` no longer does. `ToolLoopConfig.Builder.build()` only returns `new DefaultToolLoopConfig(this)`, and the constructor checks the `gatekeepers` list and its elements together. `rejects_explicit_null_callbacks_when_building_the_config` covers a null `gatekeepers` list, a null gatekeeper and a null `eventListenerRegistrar` (see finding 50). The sixth-review Outcome paragraph says that finding 44 restores the split and revises parts of findings 29 and 40.
- **45.** `createNullInputCase(String field, String description, Consumer<ToolLoopRequest.Builder> setNullInput)` builds the five cases. `setInput` is gone, and the test method, display names and assertions are unchanged.
- **46.** The `reusingToolsOf` Javadoc says "A result built or copied by a caller has no reusable state, so it is rejected." on its own line.
- **47.** The Task 06 guide bullet has the two decided sentences and keeps the link. The "Quarkus reprompts" item is unchanged.
- **48.** The `messages`, `parameters` and `cancellation` setter parameters are `@Nullable`, and the `cancellation` setter says "Defaults to a new future, available from {@link ToolLoopRequest#cancellation()}."
- **Earlier findings.** `ToolService.executeTools` has no hunk against `upstream/main`. No Java or plan file outside the review files names `executeToolsOrThrow` (except the decided history in PLAN.md), `setInput`, `rejects_a_null_dynamic_tool_provider_list`, `rejects_two_tool_sources` or `search_exposes_found_tools_only_on_subsequent_requests`.
- **Bookkeeping.** 03g and Task 03 are checked in PLAN.md and `task-03-build-shared-driver.md` (including "All seven steps"), both Outcome headings say "(complete)", and every Done-when item in the task file is checked. The Outcome counts still hold: the three config cases went into an existing test, so `ToolLoopRequestTest` stays at 31.

Evidence: after a fresh fetch, the branch is 15 ahead of and 0 behind `upstream/main` (`dc017ca97`), and 0/0 against the fork (`0a08b41e8`). `./mvnw -B -ntp -pl langchain4j -am -o -Dspotless.skip=true test` passed inside the sandbox across all ten modules. The `langchain4j` module ran 4,773 tests, 19 skipped, 0 failures and 0 errors, including 540 loop tests, 45 framework tests, 31 in `ToolLoopRequestTest`, 57 in `ToolLoopRunnerTest`, 39 in `ToolLoopExecutionTest` and 2 in `FrameworkToolLoopRunnerTest`. This matches the Outcome. `spotless:check` (no apply) with the plan's file list selects 43 files, passes and leaves the working tree unchanged. `javadoc -Xdoclint:all,-missing -Werror --release 17` over the loop package, `CompensatedToolExecution`, `ToolService` and `ToolExecutionRound`, with `langchain4j-core/target/classes` first on the classpath, passes with no output and generates 29 loop type pages. No Java line added since `upstream/main` is longer than 120 characters (the longest are exactly 120), including the untracked framework test. IntelliJ inspections over the changed main and test files report the warnings in finding 49 and the pre-existing ones listed under "Considered, no action".

There are no correctness bugs in the 03g changes. Findings 49 and 50 are a code-quality nit introduced by findings 29 and 44 and a test-structure nit introduced by finding 44. The user promoted 51 and 52 from "Considered, no action" after the review.

### New findings

49. **The new list checks add three IDE nullness warnings (nit, code quality).**
    - `ValidationUtils.ensureNoNullElements` is declared `<T extends Collection<?>> @Nullable T ensureNoNullElements(@Nullable T collection, String name)`: it accepts a null collection and returns it. Passing its result to `List.copyOf` makes IntelliJ report "Argument ... might be null" at three lines that 03g added:
      - `ToolLoopRequest.java` line 563, `List.copyOf(ensureNoNullElements(messages, "messages"))` in `initialMessages()` (finding 44).
      - `ToolLoopRequest.java` line 622, `List.copyOf(ensureNoNullElements(ensureNotNull(builder.retrievedTextsForReview, ..), ..))` in the `DefaultToolLoopRequest` constructor (findings 29 and 44).
      - `ToolLoopConfig.java` line 404, the same form for `gatekeepers` (finding 44).
    - The copies these lines replaced were `List.copyOf(ensureNotNull(..))`, which IntelliJ accepts, because `ensureNotNull` returns its unannotated `T`. The `dynamicToolProviders` check in `build()` is a statement whose result is unused, so it has no warning. Behavior is correct: none of the three values can be null at the copy.
    - Fix: swap the nesting so `ensureNotNull` is outermost, at the two constructor sites: `List.copyOf(ensureNotNull(ensureNoNullElements(builder.gatekeepers, "gatekeepers"), "gatekeepers"))`, and the same for `retrievedTextsForReview`. The checks and messages stay the same: `ensureNoNullElements` passes a null list through, `ensureNotNull` then throws "gatekeepers cannot be null", and a null element still throws "gatekeepers[0] cannot be null". For `initialMessages()`, the ternary already guarantees `messages != null`, so either use the same swapped form or check the elements in a statement before the `return`, which needs the ternary rewritten as an `if`/`else` with direct returns. For one form across the package, also swap the `build()` statement for `dynamicToolProviders`. No behavior change, and `rejects_a_null_list_or_element` and the config null test keep passing. Afterward, rerun the IntelliJ inspections on both files to confirm the warnings are gone.
    - Or leave it: the warnings are false positives, and `langchain4j` has no NullAway build check.
    - Decided by the user on 2026-12-16: **fix.** Put `ensureNotNull` outermost wherever a list is checked for both null and null elements, and keep the field names in the messages:
      - `DefaultToolLoopConfig` constructor: `List.copyOf(ensureNotNull(ensureNoNullElements(builder.gatekeepers, "gatekeepers"), "gatekeepers"))`.
      - `DefaultToolLoopRequest` constructor: the same form for `retrievedTextsForReview`.
      - `ToolLoopRequest.Builder.build()`: the same order for the `dynamicToolProviders` statement, `ensureNotNull(ensureNoNullElements(dynamicToolProviders, ..), ..)`, so the package uses one form.
      - `Builder.initialMessages()`: `messages` is already known to be non-null there, so don't add a redundant `ensureNotNull`. Rewrite the ternary as `if`/`else` with a direct return in each branch. The `if` branch checks the elements with `ensureNoNullElements(messages, "messages")` as a statement and returns `List.copyOf(messages)`. The `else` branch returns the first request's messages or `List.of()`, as now.
      - Rerun the IntelliJ inspections on `ToolLoopRequest.java` and `ToolLoopConfig.java`: the three "might be null" warnings are gone, and no new one appears. No behavior change and no new test: `rejects_a_null_list_or_element` and the config null test cover every check.

50. **The config null test's name and layout no longer fit what it checks (nit, test).**
    - `ToolLoopRequestTest.rejects_explicit_null_callbacks_when_building_the_config` now also covers a null `gatekeepers` list, a null gatekeeper and a null `eventListenerRegistrar`. None of these is a callback. The test also ends with a `ToolLoopModelRequest.builder().onAnnouncement(null)` check, which is not about the config. The name came from 03a, but 03g's additions make it inaccurate.
    - The test now mixes two layouts: the three older cases put the whole chain in the `isThrownBy` lambda, and the three new ones build the builder in a local (`builderWithNullGatekeeperList`, and so on) and pass `::build`. The new layout is the better one, because the exception can only come from `build()`, and it is the layout `rejects_a_null_list_or_element` uses.
    - Options:
      - (a) Recommended: parameterize the six config cases like `rejects_a_null_list_or_element`, with a `createNullConfigInputCase(String field, String description, Consumer<ToolLoopConfig.Builder> setNullInput)` helper and a test named `rejects_a_null_config_input` (display names such as "null gatekeeper list" and "null registrar"). Move the `onAnnouncement(null)` check into `requires_a_model_request_and_preserves_its_announcement_handler`, which already checks the model request's required `chatRequest`. The test count rises by five (six cases replace one test), so update the Outcome counts in the verification.
      - (b) Keep one test, rename it for its scope (for example `rejects_null_inputs_when_building_the_config`), move the `onAnnouncement(null)` check as in (a), and use the local-builder layout for all six cases. The test count rises by none.
      - (c) Leave it to Task 06's naming review.
    - Decided by the user on 2026-12-16: **(a).**
      - Replace the config cases of `rejects_explicit_null_callbacks_when_building_the_config` with a parameterized `rejects_a_null_config_input(String field, Consumer<ToolLoopConfig.Builder> invalidInput)`, `@ParameterizedTest(name = "{1}")` with a `@MethodSource`. A `createNullConfigInputCase(String field, String description, Consumer<ToolLoopConfig.Builder> setNullInput)` helper returns `arguments(field, named(description, setNullInput))`, as `createNullInputCase` does for the request. Six cases: a null `chatRequestTransformer`, `unknownToolHandler`, `toolExecutionObserver`, `gatekeepers` list, gatekeeper (`Collections.singletonList(null)`) and `eventListenerRegistrar`. Each case starts from `ToolLoopConfig.builder()`, applies the input, and asserts an `IllegalArgumentException` from `builder::build` whose message names the field.
      - Move the `ToolLoopModelRequest.builder().chatRequest(first).onAnnouncement(null)` check into `requires_a_model_request_and_preserves_its_announcement_handler`, in the build-first layout (a local builder, then `::build`), next to the existing `chatRequest` check. Delete `rejects_explicit_null_callbacks_when_building_the_config`.
      - Place the method source and helper next to the new test, as `nullListsAndElements()` and `createNullInputCase` sit next to `rejects_a_null_list_or_element`.
      - Counts: six cases replace one test, so `ToolLoopRequestTest` goes from 31 to 36. See the Decisions for the totals with finding 51.

51. **The `ToolLoopResult` builders throw `NullPointerException` for a null list element (low, promoted from "Considered, no action" by the user).**
    - `DefaultCompleted`, `DefaultReturnedImmediately` and `DefaultSuspended` copy their lists with `List.copyOf(ensureNotNull(..))` (and `ensureNotEmpty` for `lastRoundToolExecutions`). A null element reaches `List.copyOf`, which throws `NullPointerException` without naming the field. `ToolLoopRequest` and `ToolLoopConfig` throw `IllegalArgumentException` naming the field for the same input. This dates from 03a. Frameworks build results by hand, for example a copy with `toBuilder()` or a stub result in their own tests.
    - The lists: `intermediateResponses`, `toolExecutions` and `messages` (`Completed`); `intermediateResponses`, `toolExecutions` and `lastRoundToolExecutions` (`ReturnedImmediately`); `intermediateResponses`, `toolExecutions` and `messages` (`Suspended`).
    - Decided by the user on 2026-12-16: **fix.**
      - In the three record constructors, check every list for null elements, in finding 49's order: `List.copyOf(ensureNotNull(ensureNoNullElements(builder.toolExecutions, "toolExecutions"), "toolExecutions"))`, and `List.copyOf(ensureNotEmpty(ensureNoNullElements(builder.lastRoundToolExecutions, "lastRoundToolExecutions"), "lastRoundToolExecutions"))`. The checks stay in the constructors (finding 44's split), and each list is checked before the token usage is summed from `intermediateResponses`, as the arguments are evaluated in order.
      - Test in `ToolLoopResultTest`, next to `requires_the_fields_specific_to_each_ending`: a parameterized `rejects_a_null_list_element_or_map_entry(String field, ThrowingCallable buildResult)` (named for the map cases below), `@ParameterizedTest(name = "{1}")` with a `@MethodSource`, mirroring `rejects_a_null_list_or_element`. A `createNullEntryCase(String field, String description, ThrowingCallable buildResult)` helper returns `arguments(field, named(description, buildResult))`. Nine cases, one per list above, each building that ending with its required fields set and `Collections.singletonList(null)` for the list under test. The method source is static, so it builds the fixtures it needs (a response with a tool call, a text answer, an execution, an approval request) as locals instead of reading the instance fields. Each case asserts an `IllegalArgumentException` whose message names the field.
      - Counts: nine list cases plus the two map cases below, so `ToolLoopResultTest` goes from 8 to 19.
      - **Clarified on 2026-12-16, after a question from the implementing session: the `lastRoundToolExecutions` form.** The decided `ensureNotEmpty(ensureNoNullElements(..))` makes IntelliJ report "might be null" on the `ensureNotEmpty` argument, the warning finding 49 removes elsewhere. (The three finding 49 warnings did clear.) Use finding 49's form inside `ensureNotEmpty`:
        ```java
        List.copyOf(ensureNotEmpty(
                ensureNotNull(
                        ensureNoNullElements(builder.lastRoundToolExecutions, "lastRoundToolExecutions"),
                        "lastRoundToolExecutions"),
                "lastRoundToolExecutions"))
        ```
        Each check can fire: a null element first, then a null list (`ensureNotNull`), then an empty list (`ensureNotEmpty`). A null list's message becomes "lastRoundToolExecutions cannot be null" instead of "cannot be null or empty". Both name the field, so `requires_the_fields_specific_to_each_ending` keeps passing. Rejected: `ensureNotNull(ensureNoNullElements(ensureNotEmpty(..), ..), ..)`, whose outer `ensureNotNull` can never fire and exists only for the IDE, and a `RunnerResult` helper for one list. Confirm with the IntelliJ inspections that `ToolLoopResult.java` has no "might be null" warning on these lines. Let Palantir decide the wrapping.
      - **The `returnBehaviors` map (decided by the user on 2026-12-16, after the first decision left it out).** Cover it too, so every input of the three result builders follows the rule. Don't add a `ValidationUtils` helper: the branch doesn't touch `langchain4j-core`, and no other code in core or `langchain4j` would use a map-entry check. Instead:
        - Add a package-private static `copyReturnBehaviors(Map<String, ReturnBehavior> returnBehaviors)` to `RunnerResult`, next to `sumTokenUsage`. It checks the map with `ensureNotNull(.., "returnBehaviors")`, rejects null keys and values with `ensureTrue(returnBehaviors.entrySet().stream().noneMatch(entry -> (entry.getKey() == null) || (entry.getValue() == null)), "returnBehaviors cannot contain null keys or values")`, and returns `Map.copyOf(..)`. Iterate the entries: maps from `Map.of` throw `NullPointerException` on `containsKey(null)` and `containsValue(null)`. Don't reuse `ensureNoNullElements` on `keySet()` and `values()`: its "returnBehaviors[0]" message names a position, which means nothing in a map.
        - The three record constructors call it in place of `Map.copyOf(ensureNotNull(builder.returnBehaviors, "returnBehaviors"))`.
        - Test: add two cases, a null key and a null value (a `HashMap`, since `Map.of` rejects nulls), to the parameterized test, using one ending because the three constructors share the helper. Each asserts an `IllegalArgumentException` whose message names `returnBehaviors`. Rename the test to `rejects_a_null_list_element_or_map_entry` and the helper to `createNullEntryCase` to cover both.

52. **Only `ToolLoopRequest.Builder.build()` documents `@throws IllegalArgumentException` (nit, Javadoc, promoted from "Considered, no action" by the user).**
    - Every other public `build()` in the package and `CompensatedToolExecution.Builder.build()` also throws `IllegalArgumentException` for a missing or invalid input (a null required field, a negative round limit, a null list element, a response that requests no tools, an empty `lastRoundToolExecutions`), but says only "Validates the inputs and builds the value." or "Validates the required fields and creates the result."
    - Decided by the user on 2026-12-16: **fix.** Add `@throws IllegalArgumentException if a required input is missing or invalid` to the eight other `build()` methods: `ToolLoopConfig.Builder`, `ToolLoopModelRequest.Builder`, `AnnouncedToolCall.Builder`, `ToolCallResponse.Builder`, the three `ToolLoopResult` builders and `CompensatedToolExecution.Builder`. Use `ToolLoopRequest.Builder.build()`'s layout: a blank line, the `@throws` line, a blank line, then `@since`. Leave `ToolLoopRequest`'s own wording ("if inputs are missing or incompatible"). No behavior change and no new test. Rerun the Javadoc doclint check.

Considered, no action:
- **Pre-existing IntelliJ warnings in the changed files.** `DefaultToolLoopRunner` line 418 ("Argument 'stored' might be null"), `ToolLoopRunnerTest` line 505 (`new ArrayList<Object>()`) and the `Optional` parameters of `ToolLoopResult.withAggregateTokenUsage` and the three result record constructors come from earlier steps. `InitialTools.acceptsGuardrailService(Optional)` is the signature finding 18 decided.
- **The fourth- and fifth-review Outcome paragraphs now contain statements that finding 44 reverted** ("checks in one place ... `retrievedTextsForReview`", "The record constructor only maps the builder inputs"). The sixth-review paragraph says it revises findings 29 and 40, as decided, and other Outcomes already cite finding numbers the same way. The history stays, as with finding 34.
- **The `cancellation` default sentence and `toBuilder()`.** A copy keeps the source's future, which `resolves_defaults_per_invocation_without_resolving_tools_at_build_time` pins. `toBuilder()` says it is initialized with these values, so "Defaults to a new future" reads correctly for a fresh builder.
- **The Task 06 guide bullet and "Quarkus reprompts" item leave out the reuse exemption.** Core and Quarkus reuse one service, and the exemption is in the Javadoc and the PR note.
- **List validation now lives in three places in `ToolLoopRequest`** (`build()` for providers, the constructor for retrieved texts, `initialMessages()` for messages). This is the split finding 44 decided.

### Decisions

- Finding 49: **fix**, decided 2026-12-16, as recorded under the finding.
- Finding 50: **(a)**, decided 2026-12-16, as recorded under the finding.
- Findings 51 and 52: **fix**, decided 2026-12-16, after the user promoted them from "Considered, no action". Recorded under each finding. Finding 51 also covers the `returnBehaviors` map, with a local `RunnerResult.copyReturnBehaviors` helper rather than a `ValidationUtils` method.
- Counts after 50 and 51 together: `ToolLoopRequestTest` 36, `ToolLoopResultTest` 19, loop tests 556 (540 + 5 + 11), module 4,789. Record these in the Outcome's verification paragraph and the Task 03 summary.

03g is reopened: unchecked in PLAN.md and `task-03-build-shared-driver.md` (Task 03 too, and its "All seven steps" Done-when item), both Outcome headings say "reopened 2026-12-16" (the Task 03 summary's anchor follows), and the task file has a new bullet and two unchecked Done-when items. The remaining "Considered, no action" items stay as they are.

Every seventh-review finding is decided. Next: implement 49–52 in a separate session, uncommitted.

## Eighth review (2026-12-16)

### What was checked

Every seventh-review decision is in place:
- **49.** `ensureNotNull` is outermost at the `gatekeepers` (`DefaultToolLoopConfig`), `retrievedTextsForReview` (`DefaultToolLoopRequest`) and `dynamicToolProviders` (`ToolLoopRequest.Builder.build()`) checks. `Builder.initialMessages()` is an `if`/`else` with a direct return in each branch and the `messages` element check as a statement. IntelliJ reports no warning in `ToolLoopRequest.java` or `ToolLoopConfig.java`.
- **50.** `rejects_a_null_config_input` runs the six decided cases through `createNullConfigInputCase`, next to its `nullConfigInputs()` source. `rejects_explicit_null_callbacks_when_building_the_config` is gone. The `onAnnouncement(null)` check sits in `requires_a_model_request_and_preserves_its_announcement_handler`, built first and then passed as `::build`.
- **51.** The three result record constructors check every list with finding 49's form, and `lastRoundToolExecutions` with the clarified `ensureNotEmpty(ensureNotNull(ensureNoNullElements(..)))` form. `RunnerResult.copyReturnBehaviors` checks the map and its entries and returns `Map.copyOf`, and all three constructors call it. `rejects_a_null_list_element_or_map_entry` has the eleven cases through `createNullEntryCase`. IntelliJ reports no nullness warning in `ToolLoopResult.java`. See findings 53 and 54 for two changes beyond the decision.
- **52.** All nine public `build()` methods in the loop package and `CompensatedToolExecution` carry a `@throws IllegalArgumentException` tag, eight with the decided wording.
- **Bookkeeping.** 03g and Task 03 are checked in PLAN.md and `task-03-build-shared-driver.md` (including "All seven steps"), both Outcome headings say "(complete)", and every Done-when item in the task file is checked. The Outcome counts match the decision: `ToolLoopRequestTest` 36, `ToolLoopResultTest` 19, loop 556, module 4,789.

Evidence: after a fresh fetch, the branch is 15 ahead of and 0 behind `upstream/main` (`dc017ca97`), and 0/0 against the fork (`0a08b41e8`). `./mvnw -B -ntp -pl langchain4j -am -o -Dspotless.skip=true test` restricted to `dev.langchain4j.service.tool.loop` and `dev.langchain4j.service.tool.framework` passed inside the sandbox: 556 loop tests (36 in `ToolLoopRequestTest`, 19 in `ToolLoopResultTest`) and 45 framework tests (2 in `FrameworkToolLoopRunnerTest`), 0 failures and 0 errors. I did not rerun the whole module or the Javadoc doclint check this time. `spotless:check` (no apply) with the plan's file list selects 43 files, passes and leaves the working tree unchanged. No Java line added since the merge base is longer than 120 characters, including the untracked framework test. IntelliJ inspections over `ToolLoopResult`, `ToolLoopRequest`, `ToolLoopConfig`, `ToolLoopResultTest`, `ToolLoopRequestTest` and `FrameworkToolLoopRunnerTest` report only the pre-existing warnings listed under "Considered, no action".

There are no correctness bugs in the 03g changes. Finding 53 is a change the implementing session made from a sentence in my finding 51 decision, finding 54 is a test change beyond the decision, finding 55 is Outcome wording, finding 56 is test display names, and finding 57 is a pre-existing Javadoc gap in `toBuilder()` that the 03g Javadoc review missed.

### New findings

53. **The three result records moved `aggregateTokenUsage` to the end of their components, which nothing needs (nit, code smell, needs a decision).**
    - `DefaultCompleted`, `DefaultReturnedImmediately` and `DefaultSuspended` now declare `aggregateTokenUsage` second to last, just before `initialTools`. At HEAD it was the third component, matching the order of the `ToolLoopResult` accessors and the fields of all three builders. The move came from my finding 51 sentence "each list is checked before the token usage is summed from `intermediateResponses`, as the arguments are evaluated in order". I meant it as an observation that the existing order already does this, but it reads as an instruction.
    - The move protects nothing. `sumTokenUsage` reads only `intermediateResponses` and the final or suspended response. `intermediateResponses` is the first argument, so it was already checked before the sum at HEAD. `sumTokenUsage` filters out a null response, so an unchecked `finalResponse` can't make it throw. The other lists aren't read by the sum.
    - Cost: the record components no longer follow the interface and builder order, each constructor hunk is larger, and the Outcome sentence "All three result constructors validate their lists before summing token usage" implies the order matters. The records are package-private, nothing builds them positionally outside their own constructors, and the tests pass either way.
    - Options:
      - (a) Recommended: restore HEAD's component order (`aggregateTokenUsage` third) and its argument in each delegating constructor, keeping finding 51's checks. Replace the Outcome sentence with one saying that the constructors check every list for null elements and the map for null keys and values.
      - (b) Keep the order and say in the Outcome why the components moved.
    - Decided by the user on 2026-12-16: **(a).**
      - In `DefaultCompleted`, `DefaultReturnedImmediately` and `DefaultSuspended`, move the `aggregateTokenUsage` component back to third place, after `toolExecutions` and before `lastChatRequest`, as at HEAD. Move its argument (`Optional.ofNullable(builder.aggregateTokenUsage).or(() -> RunnerResult.sumTokenUsage(..))`) back to the same position in each delegating constructor.
      - Keep every finding 51 check as it is: the list checks, the `lastRoundToolExecutions` form and `RunnerResult.copyReturnBehaviors`.
      - In the seventh-review Outcome paragraph, replace "All three result constructors validate their lists before summing token usage." with "All three result constructors check every list for null elements, and `RunnerResult.copyReturnBehaviors` checks the map for null keys and values." Fold in the existing `copyReturnBehaviors` sentence so the paragraph doesn't say it twice.
      - No behavior change and no new test. `ToolLoopResultTest` and the runner tests keep passing.

54. **`requires_the_fields_specific_to_each_ending` gained an empty-list case with exact message assertions and an aliased builder (nit, test).**
    - The implementing session split the `lastRoundToolExecutions` check into a null case and a new empty-list case. The empty case is worth keeping: nothing else pins `ensureNotEmpty`. But both assertions use `withMessage(..)` with the full `ValidationUtils` text ("lastRoundToolExecutions cannot be null", "... cannot be null or empty"). This is the only exact-message assertion in the loop tests. Every other one uses `withMessageContaining(field)`, so a wording change in `ValidationUtils` would break only this test.
    - `var emptyLastRound = immediate.lastRoundToolExecutions(List.of());` returns the same mutable builder as `immediate`, so two names refer to one object and the second reads like a new builder.
    - The Outcome doesn't mention the change.
    - Fix: keep both cases. Build the empty case from its own chain (`ToolLoopResult.ReturnedImmediately.builder().finalResponse(tools).lastRoundToolExecutions(List.of())`), and assert `withMessageContaining("lastRoundToolExecutions")` for the null case and `withMessageContaining("empty")` for the empty case, so each case still tells which check fired. Add half a sentence to the seventh-review Outcome paragraph: the field test now also covers an empty `lastRoundToolExecutions` list.
    - Decided by the user on 2026-12-16: **fix as suggested.** In `requires_the_fields_specific_to_each_ending`, keep the null and empty `lastRoundToolExecutions` cases. Build the empty case from its own chain, `ToolLoopResult.ReturnedImmediately.builder().finalResponse(tools).lastRoundToolExecutions(List.of())`, so no second name refers to the `immediate` builder. Assert `withMessageContaining("lastRoundToolExecutions")` for the null case and `withMessageContaining("empty")` for the empty case. Say in the Outcome that the field test now also covers an empty `lastRoundToolExecutions` list. Test counts stay the same.

55. **The seventh-review Outcome paragraph describes finding 49 by its call order, not its purpose (nit, PLAN.md).**
    - "The request and config builders check list elements before checking the list itself." is true of the evaluation order, but it reads like a deliberate behavior rule, and it doesn't say why the order changed. Behavior and messages are the same in either order. The reason was to clear three IntelliJ "might be null" warnings. The result constructors use the same form, which the sentence leaves out.
    - Fix: "The request, config and result builders wrap each list check in `ensureNotNull`, which clears three IntelliJ nullness warnings without changing behavior or messages."
    - Decided by the user on 2026-12-16: **fix as suggested.** Replace the first sentence of the seventh-review Outcome paragraph with the suggested sentence. The two sentences after it, about `initialMessages()`, stay.

56. **Two display names in `nullResultEntries()` leave out the ending (nit, test).**
    - The nine list cases read "completed with a null message", "suspended with a null tool execution", and so on. The two map cases read "null tool name" and "null return behavior", although both build a `Completed` result.
    - Fix: "completed with a null tool name" and "completed with a null return behavior".
    - Decided by the user on 2026-12-16: **fix as suggested.** Rename the two display names in `nullResultEntries()`. The cases, the helper and the assertions stay the same.

57. **`ToolLoopRequest.toBuilder()` copies resolved defaults, so a copy that changes the start keeps the old conversation (low, Javadoc, pre-existing from 03a).**
    - `Builder(ToolLoopRequest source)` copies `source.messages()`, `source.parameters()` and `source.cancellation()`, which `build()` already resolved from the first request or set to a new future. After `request.toBuilder().firstRequest(other)`, `messages` is no longer null, so `initialMessages()` returns the old request's messages instead of `other`'s. The runner seeds its history from `request.messages()` (`DefaultToolLoopRunner` line 90), so follow-up requests without chat memory carry the old conversation. The first request uses `other` itself, so the mix-up shows only from round 2 on, silently. The same holds for `parameters`, and the copy shares the cancellation future with the original.
    - The `toBuilder()` Javadoc says only "Creates an independent builder initialized with these values." A framework reading it can't tell that "these values" are the resolved ones. Task 04's reprompt sets `messages` and `parameters` explicitly for `firstResponse`, as the setter's Javadoc asks, so core isn't affected. The seventh review's "Considered, no action" covered only the `cancellation` default.
    - Options:
      - (a) Recommended: add one sentence to `toBuilder()`: "The copy holds the resolved messages, parameters and cancellation future, so set them again when changing the start or starting another invocation." No behavior change and no new test.
      - (b) Make the copy keep only what the caller set, by storing explicit values separately from resolved ones. This changes behavior, and `resolves_defaults_per_invocation_without_resolving_tools_at_build_time` pins the current copy.
      - (c) Leave it to Task 06's Javadoc review.
    - Decided by the user on 2026-12-16: **(a).** Add the sentence to the `ToolLoopRequest.toBuilder()` Javadoc, after "Creates an independent builder initialized with these values.", one sentence per line: "The copy holds the resolved messages, parameters and cancellation future, so set them again when changing the start or starting another invocation." No behavior change and no new test. Rerun the Javadoc doclint check.

Considered, no action:
- **Pre-existing IntelliJ warnings.** The `Optional` parameters of `ToolLoopResult.withAggregateTokenUsage`, `InitialTools.acceptsGuardrailService` and the three result record constructors, as in the seventh review. `ToolLoopResultTest.shares_stateless_verdicts_and_preserves_the_failure_cause` calls `isSameAs` on the same factory twice on purpose, to pin that the verdicts are shared instances.
- **`copyReturnBehaviors` also validates, but its name says only "copy".** The user decided the name in finding 51, and `List.copyOf`'s own checks set the same expectation.
- **`RunnerResult` puts its static helpers between its abstract `initialTools()` and `returnBehaviors()`.** Finding 51 placed the helper next to `sumTokenUsage`, and the type is package-private.
- **Task 04's reprompt bullet doesn't say to clear `firstRequest` on the copy.** `build()` rejects two start modes with a clear message, and the `firstResponse` setter's Javadoc names what else to supply.
- **The record constructors run more checks for every runner result.** Each is a pass over a short list, once per run.

### Decisions

- Findings 53 and 57: **(a)**, decided 2026-12-16, as recorded under each finding.
- Findings 54–56: **fix as suggested**, decided 2026-12-16, as recorded under each finding.
- Counts stay the same: `ToolLoopRequestTest` 36, `ToolLoopResultTest` 19, loop tests 556, module 4,789.

03g is reopened: unchecked in PLAN.md and `task-03-build-shared-driver.md` (Task 03 too, and its "All seven steps" Done-when item), both Outcome headings say "reopened 2026-12-16" (the Task 03 summary's anchor follows), and the task file has a new bullet and two unchecked Done-when items. The "Considered, no action" items stay as they are.

Every eighth-review finding is decided. Next: implement 53–57 in a separate session, uncommitted.

## Ninth review (2026-12-16)

### What was checked

Every eighth-review decision is in place:
- **53 (a).** `DefaultCompleted`, `DefaultReturnedImmediately` and `DefaultSuspended` declare `aggregateTokenUsage` third again, and `git diff HEAD` has no hunk in the three record headers. Each delegating constructor passes the token usage third. Finding 51's checks are unchanged, including the `lastRoundToolExecutions` form and `RunnerResult.copyReturnBehaviors`. The seventh-review Outcome paragraph has the decided sentence about lists and the map, and states the `copyReturnBehaviors` check once.
- **54.** `requires_the_fields_specific_to_each_ending` builds the empty `lastRoundToolExecutions` case from its own chain and asserts `withMessageContaining("lastRoundToolExecutions")` for the null case and `withMessageContaining("empty")` for the empty case. No exact-message assertion is left in the loop tests. The seventh-review Outcome paragraph says the field test now also covers an empty list.
- **55.** The seventh-review Outcome paragraph starts with the decided sentence. The two `initialMessages()` sentences follow.
- **56.** The map cases read "completed with a null tool name" and "completed with a null return behavior".
- **57 (a).** The `ToolLoopRequest.toBuilder()` Javadoc has the decided sentence after "Creates an independent builder initialized with these values." On one line it would be over 120 characters, so it continues after the comma, as finding 31 did. See finding 59 for its wording.
- **Earlier findings.** The diff against `upstream/main` adds exactly 14 `public @Internal` members (nine in `ToolService`, four in `ToolExecutionRound`, one in `ToolApprovalMarker`), matching the table. `ToolService.executeTools` has no hunk against `upstream/main`. Every public builder setter in the loop package and `CompensatedToolExecution` that accepts `null` is `@Nullable`, and every one that rejects it is not (finding 48's rule, checked beyond `ToolLoopRequest`). The result endings are sealed, so the `(RunnerResult) source` casts in their builders can't fail.
- **Bookkeeping.** 03g and Task 03 are checked in PLAN.md and `task-03-build-shared-driver.md` (including "All seven steps"), both Outcome headings say "(complete)", the Task 03 summary anchor resolves, and every Done-when item in the task file is checked. The Outcome counts match: `ToolLoopRequestTest` 36, `ToolLoopResultTest` 19, loop 556, module 4,789.

Evidence: after a fresh fetch, the branch is 15 ahead of and 0 behind `upstream/main` (`dc017ca97`), and 0/0 against the fork (`0a08b41e8`). `./mvnw -B -ntp -pl langchain4j -am -o -Dspotless.skip=true test` passed across all ten modules. The `langchain4j` module ran 4,789 tests, 19 skipped, 0 failures and 0 errors, including 556 loop tests, 45 framework tests, 36 in `ToolLoopRequestTest`, 19 in `ToolLoopResultTest`, 57 in `ToolLoopRunnerTest`, 39 in `ToolLoopExecutionTest` and 2 in `FrameworkToolLoopRunnerTest`. This matches the Outcome. `spotless:check` (no apply) with the plan's file list selects 43 files, passes and leaves the working tree unchanged. `javadoc -Xdoclint:all,-missing -Werror --release 17` over the loop package, `CompensatedToolExecution`, `ToolService`, `ToolExecutionRound`, `ToolApprovalMarker` and `ToolSearchService`, with `langchain4j-core/target/classes` first on the classpath, passes with no output, and the `ToolLoopRequest` page has the finding 57 sentence. No Java line added since the merge base is longer than 120 characters, including the untracked framework test. IntelliJ inspections over `ToolLoopRequest`, `ToolLoopResult`, `ToolLoopConfig`, `DefaultToolLoopRunner`, `ToolLoopRequestTest`, `ToolLoopResultTest`, `ToolLoopRunnerTest`, `ToolLoopExecutionTest` and `FrameworkToolLoopRunnerTest` report only the pre-existing warnings listed under "Considered, no action".

There are no correctness bugs in the 03g code. Finding 58 is a gap in the Task 04 instructions that 03g added, which would lead Task 04 to store the reprompt conversation in chat memory. Finding 59 is the wording of finding 57's sentence, and 60 is a test that contradicts that sentence.

### New findings

58. **Task 04's reprompt bullet says to copy the original request but names only the tool sources to clear, so the copy keeps the chat memory and the original conversation (low to medium, plan, added in 03g).**
    - 03g added to Task 04: "When copying the original request, clear both tool sources with `staticToolResolver(null)` and `dynamicToolProviders(List.of())`." A copy made with `toBuilder()` also keeps `chatMemory`, `userMessageForModel`, the resolved `messages` and `firstRequest`.
    - The legacy reprompt (`ToolAwareRepromptExecutor.wrap`) passes the reprompt's own `chatMessages` as the conversation and `null` as the chat memory to `executeInferenceAndToolsLoop`. The First request and static tools row records the reason: "the reprompt conversation is not stored".
    - With the copied `chatMemory`, the runner writes the reprompt's AI messages and tool results to memory (`addToHistory`) and builds its follow-up requests from memory (`readHistory`), ignoring `messages`. `userMessageForModel` then also replaces the last user message in those requests. That stores the reprompt conversation, which legacy doesn't, and the model never sees the reprompt's messages after the first tool round. Without chat memory, the copied `messages` are the original conversation, not `chatMessages`. `firstRequest` is the only one `build()` catches (two start modes).
    - `OutputGuardrailChatRequestTest` may catch the wrong follow-up request, but I found no reprompt test, in the loop package or the AI Service suites, that checks chat memory after a reprompt that calls a tool. The runner's reprompt tests start from originals without chat memory.
    - Options:
      - (a) Recommended: spell out the copy in the Task 04 bullet: "Build the reprompt request from the original with `toBuilder()`: `firstRequest(null)`, `firstResponse(..)` with the reprompt response, `messages(chatMessages)`, `chatMemory(null)` and `userMessageForModel(null)`, because the reprompt conversation is not stored, and clear both tool sources with `staticToolResolver(null)` and `dynamicToolProviders(List.of())`. Keep `parameters` and the cancellation future, which belong to the same invocation." Add a Task 04 test that a reprompt calling a tool leaves chat memory as legacy does, in blocking and future. Also add one sentence to the `ToolLoopRequest.Builder.firstResponse` Javadoc, so frameworks get the same rule: "A reprompt's conversation is not stored, so leave chat memory unset."
      - (b) As (a), without the Javadoc sentence: the rule stays a core wiring detail, and Quarkus learns it from Task 06's "Quarkus reprompts" item, which would then need the same sentence.
      - (c) Tell Task 04 to build the reprompt with a fresh `ToolLoopRequest.builder(config)` and list what to carry over (invocation context, invoker, profile, parameters, observer, cancellation, method key, guardrail and review inputs). Nothing is inherited by accident, but the list is longer and drifts when the request gains a field.
      - (d) Added on 2026-12-16 after the user asked whether (a) was the only option: `ToolLoopRequest.Builder.build()` rejects `reusingToolsOf` together with `chatMemory`, as it rejects a non-empty `dynamicToolProviders` list (finding 16). `reusingToolsOf` exists only for reprompts, and a reprompt's conversation is never stored, so the check enforces the rule for core and frameworks instead of documenting it. Rejecting chat memory also covers `userMessageForModel`, which applies only to requests built from memory. Cost: a memory-backed reprompt becomes impossible, which no caller needs today, and the public builder gains a rule, a Javadoc line and a test. `build()` can't check `messages`, because it can't tell whether a conversation is the reprompt's own, so Task 04 still needs the spelled-out copy.
    - Recommendation revised on 2026-12-16: (d) together with (a)'s Task 04 text, without (a)'s `firstResponse` Javadoc sentence. The chat memory mistake silently changes stored data, and finding 16 already chose a check over documentation for the provider rule.
    - Decided by the user on 2026-12-16: **(d) with (a)'s Task 04 text.**
      - `ToolLoopRequest.Builder.build()`: after the resume rule (`A resume must resolve tools again`) and before the reuse block, add `ensureTrue((chatMemory == null) || (reusingToolsOf == null), "chatMemory and reusingToolsOf are mutually exclusive")`. The position keeps finding 19's order: a resume that also sets `reusingToolsOf` (and must have chat memory) still gets "A resume must resolve tools again", so `a_resume_cannot_reuse_tools_even_from_a_runner_result` keeps passing unchanged.
      - Javadoc, one sentence per line: in `reusingToolsOf`, add "A reprompt's conversation is not stored." before the exclusion sentence, and make the exclusion sentence "Mutually exclusive with {@link #resume}, {@link #staticToolResolver}, {@link #chatMemory} and a non-empty {@link #dynamicToolProviders} list." In the `chatMemory` setter, add "Mutually exclusive with {@link #reusingToolsOf}, because a reprompt's conversation is not stored." In the `ToolLoopRequest.chatMemory()` accessor, add ", empty when reusing tools" before the period, as the `dynamicToolProviders()` accessor says. No sentence on `firstResponse`.
      - Test in `ToolLoopRequestTest`, next to `reusing_tools_rejects_dynamic_tool_providers` and in its layout: `reusing_tools_rejects_chat_memory` runs `runWithWeatherTool(config)`, builds `requestBuilder().firstResponse(answer).chatMemory(MessageWindowChatMemory.withMaxMessages(10)).reusingToolsOf(previous)` and asserts an `IllegalArgumentException` from `::build` with `withMessageContainingAll("chatMemory", "reusingToolsOf")`. No existing test combines the two outside the resume test.
      - Task 04 reprompt bullet: replace the sentence "When copying the original request, clear both tool sources with `staticToolResolver(null)` and `dynamicToolProviders(List.of())`." with: "Build each reprompt request from the original with `toBuilder()`: `firstRequest(null)`, `firstResponse(..)` with the reprompt response, `messages(chatMessages)` with the reprompt's conversation, `chatMemory(null)` and `userMessageForModel(null)`, because the reprompt conversation is not stored (`build()` rejects chat memory with `reusingToolsOf` but can't check the messages), and clear both tool sources with `staticToolResolver(null)` and `dynamicToolProviders(List.of())`. Keep the parameters and the cancellation future, which belong to the same invocation." Keep "The reprompt reuses the original providers and tool search." Add a Task 04 test that a reprompt in which the model calls a tool leaves chat memory as legacy does, in blocking and future.
      - Task 06: in the guide bullet and the "Quarkus reprompts" item, extend "pass no dynamic providers of its own" to "pass no dynamic providers or chat memory of its own".
      - PLAN.md: recorded in this review session as "Chat memory when reusing tools" in the First request and static tools row, after finding 16's paragraph, and as one sentence in the "Tool guardrails need the guardrail service (03g)" PR note.
      - Counts: one new test, so `ToolLoopRequestTest` goes from 36 to 37, the loop tests from 556 to 557 and the module from 4,789 to 4,790.

59. **Finding 57's `toBuilder()` sentence tells a reprompt to replace the cancellation future (nit, Javadoc).**
    - "The copy holds the resolved messages, parameters and cancellation future, so set them again when changing the start or starting another invocation." A reprompt changes the start but belongs to the same invocation. Read literally, it should set the cancellation future again, and `cancellation(null)` gives it a new future: canceling the invocation then no longer stops the reprompt. Core's reprompt keeps the parameters too (legacy passes the invocation's `parameters`).
    - The class Javadoc already ties cancellation to the invocation ("so memory and cancellation belong to that invocation").
    - Fix: split the two cases, one sentence per line: "The copy holds the resolved messages and parameters, so set them again when changing the start." and "It shares this request's cancellation future, so set a new one for another invocation." No behavior change and no new test. Rerun the Javadoc doclint check. If finding 58 (a) is taken, its Task 04 text matches this.
    - Decided by the user on 2026-12-16: **fix as suggested.** In the `ToolLoopRequest.toBuilder()` Javadoc, replace finding 57's sentence with two lines after "Creates an independent builder initialized with these values.": "The copy holds the resolved messages and parameters, so set them again when changing the start." and "It shares this request's cancellation future, so set a new one for another invocation." Both fit within 120 characters. No behavior change and no new test. Rerun the Javadoc doclint check.

60. **`a_reprompt_reuses_initial_dynamic_tools_and_refreshes_them_only_after_execution` changes the start without setting the messages (nit, test).**
    - The test copies the original request, switches to `firstResponse(second)` and keeps the copied conversation (`FIRST`'s messages), which the `toBuilder()` Javadoc now says to set again. Its sibling `a_reprompt_uses_the_initial_tools_with_a_fresh_round_budget_and_its_own_history` sets `messages(List.of(retry))`. Task 04 is likely to copy one of these tests as the model for its wiring. The assertions (three refreshes, `"forecast 1"`) don't depend on the conversation.
    - Fix: add `.messages(List.of(UserMessage.from("Try again")))` to the copy, or a shared `retry` constant used by both tests. Behavior and counts stay the same.
    - Decided by the user on 2026-12-16: **fix as suggested**, with the local form: add `.messages(List.of(UserMessage.from("Try again")))` after `.firstResponse(second)` in the copy, as the sibling test does. No shared constant. Assertions and counts stay the same.

Considered, no action:
- **Pre-existing IntelliJ warnings.** The `Optional` parameters of `ToolLoopResult.withAggregateTokenUsage`, `InitialTools.acceptsGuardrailService` and the three result record constructors, `DefaultToolLoopRunner` line 418 ("Argument 'stored' might be null"), `ToolLoopRunnerTest` line 505 (`new ArrayList<Object>()`) and the deliberate `isSameAs` calls in `ToolLoopResultTest`, as in the seventh and eighth reviews. No other warning in the changed main and test files.
- **`requires_a_model_request_and_preserves_its_announcement_handler` builds its request from the `builder` it first asserted fails.** This predates 03g. Finding 50 added only the separate `builderWithNullHandler` before it.
- **The package page's reprompt sentence doesn't link `firstResponse` or `reusingToolsOf`.** Both setters carry the rules, and the page names other setters only where it adds guidance of its own. If finding 58 (a) adds the chat memory sentence to `firstResponse`, Task 06's Javadoc review can link it from the page.
- **A reprompt with tool approval enabled can end `Suspended`, while legacy fails with `ensureNotSuspended`.** That is Task 04's ending translation ("Translate each `ToolLoopResult` ending as today"), not 03g.

### Decisions

- Finding 58: **(d) with (a)'s Task 04 text**, decided 2026-12-16 after option (d) was added and the recommendation revised. Recorded under the finding. The decision is also recorded in PLAN.md ("Chat memory when reusing tools" in the First request and static tools row, and the "Tool guardrails need the guardrail service (03g)" PR note).
- Findings 59 and 60: **fix as suggested**, decided 2026-12-16, as recorded under each finding.
- Counts after 58: `ToolLoopRequestTest` 37, loop tests 557, module 4,790. Record these in the Outcome's verification paragraph and the Task 03 summary.

03g is reopened: unchecked in PLAN.md and `task-03-build-shared-driver.md` (Task 03 too, and its "All seven steps" Done-when item), both Outcome headings say "reopened 2026-12-16" (the Task 03 summary's anchor follows), and the task file has a new bullet and two unchecked Done-when items. The "Considered, no action" items stay as they are.

Every ninth-review finding is decided. Next: implement 58–60 in a separate session, uncommitted.

## Tenth review (2026-12-16)

### What was checked

No tracked file changed in this review. Everything from the ninth review is in place.
- **Tests.** The full module run (`./mvnw -B -ntp -o -pl langchain4j -am -Dspotless.skip=true test`) passed: 4,790 tests, 19 skipped, 0 failures, 0 errors. That includes 557 loop tests, 37 in `ToolLoopRequestTest`, 19 in `ToolLoopResultTest` and 45 framework tests (2 in `FrameworkToolLoopRunnerTest`). A focused run of the loop and framework packages had 602 tests and no failures.
- **Format and style.** `spotless:check` on the 43 new files passes and leaves the tree unchanged. `javadoc -Xdoclint:all,-missing -Werror --release 17` over the loop package and `CompensatedToolExecution` passes. No added Java line is over 120 characters. No unused imports. IntelliJ reports only the warnings under "Considered, no action".
- **Earlier decisions.** The diff adds 14 `public @Internal` members, as the table says. `ToolService.executeTools` is identical to `upstream/main`. All nine public `build()` methods carry `@throws IllegalArgumentException`. The Task 04 and Task 06 text matches finding 58. Markdown anchors in the plan resolve.
- **Negative control.** In a scratch clone I removed the chat memory, dynamic provider and guardrail service rules from `ToolLoopRequest.Builder.build()`. Seven `ToolLoopRequestTest` cases failed, so each rule is pinned. The clone is deleted.
- **Sync.** Local and fork are both at `0a08b41e8`, 15 ahead of `upstream/main`.
- **Not rerun.** The 100-run stability check, the 90-reference compiler check and the checksum claims in the Outcome.

There is no correctness bug in the 03g code.

### New findings

61. **A streaming reprompt probably sees different tools from the reuse rule (medium, plan, for Task 05).**
    - The plan says reuse carries the start-of-run tools, "so a reprompt can call what it can call today". That holds for the blocking path.
    - The legacy streaming reprompt is wrapped with the current round's `ToolServiceContext` (`AiServiceStreamingResponseHandler`, the `ToolAwareRepromptExecutor.wrap` call near line 948, and `currentToolContext` in `AiServiceStreamingEventPublisher`). That context is refreshed each round by `next.toolServiceContext()`.
    - If search or a dynamic provider added tools in an earlier round, the legacy streaming reprompt can call them. `reusingToolsOf` cannot, and a test pins that.
    - Not verified by running a streaming case.
    - Options: (a) add a Task 05 bullet to check this with a streaming test, and record the decision and a PR note if behavior changes (recommended); (b) add a runner option to reuse the latest tools; (c) accept the difference and say so in the PR notes.
    - Decided by the user on 2026-12-16: **(a).** Add a bullet to Task 05's reprompt item: write a streaming test in which search or a dynamic provider adds a tool in round 1, and the output-guardrail reprompt then calls it. Compare legacy and runner behavior. If they differ, bring the decision back to the user and add a PR note. Implemented (Task 05 bullet).

62. **CI's Spotless job fails on the existing upstream files this branch touches (medium, plan).**
    - `.github/workflows/main.yaml` runs `mvn -Pspotless validate`, which ratchets from `origin/main`.
    - In a scratch clone, `spotless:check` on the branch fails for nine touched upstream files: `ToolService`, `ToolExecutionRound`, `AiServices`, `ToolSearchService`, `ToolApprovalMarker`, `AiServiceStreamingResponseHandler`, `AiServiceStreamingEventPublisher`, `ToolServiceTest` and `ToolApprovalToolSourcesTest`.
    - The unmodified upstream versions pass, and adding one comment line to `ToolService`, `ToolExecutionRound` or `ToolSearchService` makes them fail. Applying Spotless to `ToolService` would change about 360 lines, mostly import order.
    - Decided by the user on 2026-12-16: **no action.** Spotless runs only on files #7218 creates, as the maintainer asked (the "Spotless on new files only" section of PLAN.md). Existing upstream files stay as they are.

63. **`upstream/main` moved by one commit (low, sync).**
    - `8cbf85452` (#7611, early failures) is not in the branch. It touches `AiServiceStreamingResponseHandler` (the new `notifyError`), `AiServiceTokenStream`, `DefaultAiServices`, `FailedTokenStream` and `ToolApprovalToolSourcesTest`. `git merge-tree` shows no conflicts.
    - Decided by the user on 2026-12-16: **noted.** The next iteration's sync handles it, including the "mirror fixes into the runner" check for the streaming handler.

64. **The nested list check is repeated in the three result constructors (nit, code smell, ValidationUtils).**
    - `List.copyOf(ensureNotNull(ensureNoNullElements(x, "x"), "x"))` appears nine times in `ToolLoopResult`, plus three or four more in `ToolLoopRequest` and `ToolLoopConfig`. Finding 49 chose the form so that IntelliJ reports no "might be null" warning, and finding 51 left `ValidationUtils` alone because only the map check was new.
    - Decided by the user on 2026-12-16: **add a helper to `ValidationUtils`.** Implemented. Decisions on its shape are below.
      - The branch has not touched `langchain4j-core` so far. This adds `ValidationUtils` and `ValidationUtilsTest` to the diff, with `@since 1.26.0`. The core module has its own jacoco gate and Revapi check. Decided by the user on 2026-12-16: **`ValidationUtils` in core is the right home**, because that is where the validation helpers belong.
      - `ValidationUtils` already exists upstream, so the new-files-only Spotless rule (finding 62) does not cover it.
      - Name and signature. Decided by the user on 2026-12-16: **`ensureNotNullAndNoNullElements`** (renamed from the first candidate `ensureNotNullOrNullElements`, which could be read as "not (null or null elements)"). It is a generic `Collection` helper placed next to `ensureNoNullElements`, and it returns the checked collection, so the call sites become `List.copyOf(ensureNotNullAndNoNullElements(x, "x"))`. Its return type must not be `@Nullable`, so IntelliJ reports no "might be null" warning at the call sites. Decided with it: (1) update the `ensureNoNullElements` Javadoc ("A null collection is accepted: use `ensureNotEmpty` to reject it too") to also link the new method, and say in the new Javadoc that an empty collection is valid, unlike `ensureNotEmpty`; (2) a `Collection` overload only, no array overload, since nothing here needs it. Rejected: a boolean flag on `ensureNoNullElements`, because the call sites would read badly and the existing method would change behavior.
      - Scope. Decided by the user on 2026-12-16: **the helper covers only the null list and null element checks.** `lastRoundToolExecutions` combines it with `ensureNotEmpty` at the call site: `List.copyOf(ensureNotEmpty(ensureNotNullAndNoNullElements(x, "x"), "x"))`. Confirm that IntelliJ reports no nullness warning there. The `returnBehaviors` map check stays in `RunnerResult.copyReturnBehaviors`.
      - The error message for a null list ("x cannot be null") and for a null element ("x[0] cannot be null") must stay as they are, because the loop tests assert the field name.
      - Suggested scope once decided: replace the call sites in `ToolLoopResult`, `ToolLoopRequest` and `ToolLoopConfig`, keep the IntelliJ inspections clean, and add `ValidationUtilsTest` cases for a null list, a null element and a valid list. The loop test counts do not change.

65. **The `reusingToolsOf` Javadoc puts "A reprompt's conversation is not stored." between unrelated sentences (nit, Javadoc).**
    - It sits after the rejected-copy sentence and before the exclusion list, and it explains only the `chatMemory` exclusion.
    - Decided by the user on 2026-12-16: **agreed.** Move the sentence next to the `chatMemory` exclusion. Implemented, and the Javadoc check was rerun after it.

### Questions answered

- **Public methods without Javadoc in package-private types.** My scan flagged `ToolLoopExecutionProfile` (the three profile enums), `ToolLoopRound`, `DefaultToolLoopRunner` and `DefaultToolLoopModelRequest`. I checked the declarations: each type is package-private (or a private nested type) and each flagged method implements an interface method. Interface methods are implicitly public, so an implementing method must be declared `public`. The modifier is required and not a smell. The Javadoc belongs on the interface (`ToolLoopRunner`, `ToolCallAnnouncer`, `ToolLoopModelRequest`, `ToolRoundGatekeeper`, `ToolLoopOperations`). I did not check that every `ToolLoopOperations` method has its own Javadoc, because that interface is package-private.

### Considered, no action

- **The `for` loops and the `if (isDynamic)` branch in the new tests.** Already decided in the third and fourth reviews.
- **The `Optional` parameters and the `isSameAs` warnings.** The known pre-existing ones from the earlier reviews.

### Decisions

- Finding 61: **(a).** Finding 62: **no action.** Finding 63: **noted.** Finding 64: **add to `ValidationUtils`** (shape decided above, implemented). Finding 65: **agreed.**
- Counts after finding 64: `ToolLoopRequestTest` 37, `ToolLoopResultTest` 19, loop tests 557, module 4,790.

03g is reopened (2026-12-16): unchecked in PLAN.md and `task-03-build-shared-driver.md` (Task 03 too, and its "A caller outside" and "All seven steps" Done-when items), both Outcome headings say "reopened 2026-12-16" (the Task 03 summary's anchor follows), and the task file has a new bullet and two unchecked Done-when items. Task 05 has the new bullet for finding 61. The "Considered, no action" items stay as they are.

Every tenth-review finding is decided and implemented (see the eleventh review).

## Eleventh review (2026-12-16)

### What was checked

No tracked file changed during the review itself. Every tenth-review decision is in place.
- **Tests.** `./mvnw -B -ntp -pl langchain4j -am -o -Dspotless.skip=true test` passed across all ten modules. The `langchain4j` module ran 4,822 tests, 19 skipped, 0 failures and 0 errors. Surefire reports show 557 loop tests, 45 framework tests, 37 in `ToolLoopRequestTest` and 19 in `ToolLoopResultTest`. Core ran 2,276 tests, 38 of them in `ValidationUtilsTest`.
- **Finding 64.** `ensureNotNullAndNoNullElements` is in `ValidationUtils` with `@since 1.26.0`, the empty-collection note and a link from `ensureNoNullElements`, and has four tests. All 12 call sites use it (one in `ToolLoopConfig`, two in `ToolLoopRequest`, nine in `ToolLoopResult`), `lastRoundToolExecutions` wraps it in `ensureNotEmpty`, and the messages are unchanged.
- **Findings 58–61, 65.** The chat memory rule, its test, the `toBuilder()` sentences, the test's `.messages(..)`, the Task 04, 05 and 06 text and the moved Javadoc sentence are all in place.
- **Other.** 14 `public @Internal` members, matching the table. No added Java line is over 120 characters. All markdown anchors in the plan folder resolve. The branch is 15 ahead of and 0 behind `upstream/main` (`8cbf85452`). `FrameworkToolLoopRunnerTest` uses public API only and I found no race or smell in it.
- **Not rerun.** The 100-run stability check, the 90-reference compiler check, the Javadoc doclint, the core coverage and API checks, the IntelliJ inspections and the checksum claims.

There is no correctness bug in the 03g code.

### New findings

66. **Task 05 does not say the migrated `TokenStream` must keep upstream #7611's error delivery (low to medium, plan).**
    - `8cbf85452` added `AiServiceStreamingResponseHandler.notifyError`: an exception thrown by `onError` on the thread that runs `start()` comes out of `start()`, and later or other-thread exceptions are logged. Failures before the model call also go to `onError`.
    - The runner has no logic to mirror, as the tenth Outcome says. But Task 05's adapter translates runner failures into `onError`, and no bullet requires it to use `notifyError`, so the migrated stream could silently lose this behavior.
    - Decided by the user on 2026-12-16: **(a).** Add a Task 05 bullet: every failure the runner reports reaches the application through `notifyError`, and a test shows that an `onError` that throws on the `start()` thread for a tool-loop failure comes out of `start()`, while a later or other-thread throw is only logged.

67. **Stale "not yet implemented" text in the tenth-review section and a stale count (nit, bookkeeping).**
    - Findings 61, 64 and 65 and the Decisions lines still read as open work, and the Task 03 summary in PLAN.md says core passed 2,272 tests, where the tenth verification paragraph says 2,276.
    - Decided by the user on 2026-12-16: **fix.** Done in this session: the tenth-review lines now say implemented, and the summary says 2,276.

### Considered, no action

- `ToolLoopRequest.Builder.build()` discards the result of its `dynamicToolProviders` check, and the record constructor copies the list unchecked. This is safe (package-private constructor, one caller) and follows finding 44's split.
- The six `ensureTrue` rules in `build()` are each tested and each has a negative control from the tenth review.
- The known `Optional` parameter warnings, the test `for` loops and the deliberate `isSameAs` calls.

### Decisions

- Finding 66: **(a).** Finding 67: **fix.**
- Counts unchanged: `ToolLoopRequestTest` 37, `ToolLoopResultTest` 19, loop tests 557, module 4,822, core 2,276.

03g stays closed. The Task 05 bullet and the bookkeeping fixes are the only edits, so no reopening and no checkbox changes. Every eleventh-review finding is decided and applied.
