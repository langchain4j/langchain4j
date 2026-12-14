# Task 03e — Eager starts and cancellation

## Goal

Let an adapter request eager starts without managing round state, and settle a round even if the complete response never arrives.

## What to do

- Implement `ToolLoopModelRequest.announce(..)` (Entry point shape and Round ownership rows): register the call before dispatch, start each position at most once, ask the gatekeepers (an announced call defaults to wait), and reject an announcement after the invoker's future completed.
- Let the profile decide whether an announcement can start eagerly at all (Execution profile row, eager-start capability): `async()` always, on the config's tool executor or the default one; `sync()` and `asyncDecisionsOnly()` only with a configured tool executor, otherwise the announcement waits.
- Reuse the async dispatch from 03d for eager calls. Test that an announced search starts on the configured or default tool executor, off the delivery thread, before the complete response arrives.
- Add the built-in policy gatekeeper (check sub-bullets in PLAN.md): after the round limit, it holds every announced call of a round that a policy decides.
- Fail the run with today's `IllegalStateException` and message when a call announced while streaming is missing from the complete response; reject an `announce(..)` after the invoker's future completed with `IllegalStateException` (exceptions sub-bullet in PLAN.md).
- Implement cancellation through the request's `cancellation` future: nothing starts after it; a tool that already started is compensated once, with no follow-up model call, also when the complete response never arrives.
- Verify cancellation at the returned future for both completed and pending stages. A dependent `thenCompose` can wrap `CancellationException` in `CompletionException` even when the runner never joins a canceled stage. Check `isCancelled()` and what callers observe on `join()`.
- Decide, document and test how to report `onToolCompensated` failures during cancellation, including when cleanup outlives the run future. [Decision 4b](PLAN.md#observer-failures) covers a failing invocation and a handled tool error. It leaves cancellation open.
- Extend the `ToolLoopObserver.onIntermediateResponse` Javadoc: a tool announced while the response streams may start, and report its execution events, before the response is reported ([Intermediate response notification](PLAN.md#task-03b--intermediate-response-notification-decided-2026-12-14)).

## Tests

Group 4, the announced-call parts of group 3 (an announced call defaults to wait, any wait holds it, the round limit starts within the budget), the policy gatekeeper (a decided round starts nothing eagerly, including a tool requiring approval added by a dynamic provider), the eager-start capability per profile, and the compensation-on-cancellation part of group 1. See the test groups in the Build strategy row of [PLAN.md](PLAN.md#agreed-decisions).

## Affected areas

`dev.langchain4j.service.tool.loop`, `ToolExecutionRound`.

## Session rules

- Before starting, run the routine in [Before each task and step](PLAN.md#before-each-task-and-step).
- Read [PLAN.md](PLAN.md) first, especially [Agreed decisions](PLAN.md#agreed-decisions) (the Naming row overrides placeholder names in other rows) and the check sub-bullets under Task 01, decision 2. Do not change a decision while implementing: raise any conflict for discussion.
- Leave all work uncommitted for the user's review; the user decides how it splits into commits. No PR.
- [Run Spotless on new files only](PLAN.md#spotless-on-new-files-only).
- Keep the existing loops untouched (Build strategy row): Tasks 04 and 05 migrate them.
- Run the `langchain4j` module tests before reporting the step done.

## Done when

- [ ] An adapter can request an eager start without managing round state or cleanup.
- [ ] The runner uses one eligibility rule for eager starts and complete responses.
- [ ] Cancellation cleanup succeeds when the complete response never arrives.

[Return to Task 03](task-03-build-shared-driver.md) · [Return to the task plan](PLAN.md)
