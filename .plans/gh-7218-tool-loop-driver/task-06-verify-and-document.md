# Task 06 — Remove obsolete internals and verify compatibility

## Goal

Finish with one tool-loop driver and evidence for both behavior corrections and API compatibility.

## What to do

- Verify the intended Quarkus integration from outside the driver package. Exercise a model requesting a tool, a framework-supplied tool invoker guarded by core, and the follow-up model answer. Check that the guardrail and tool each run once and the driver initiates the follow-up. Record which downstream integration points the check covers.
- Search repository-wide callers before removing duplicate loops or narrowing obsolete public `@Internal` step methods and outcome overloads. Check framework and extension callers of retained entry points.
- Keep the members Quarkus LangChain4j calls today as temporary adapters over the driver. Include only members that core no longer needs. Expected: `ToolService.executeInferenceAndToolsLoop(.., Function)` and the leftover `AiServiceTokenStreamParameters` setters, but not `AiServiceTokenStream` itself. Mark each one `@Deprecated(since = "1.26.0", forRemoval = true)`. In its Javadoc, state that it is a temporary bridge, link the framework entry point, and say it will be removed once frameworks move to that entry point, linking [Quarkus LangChain4j #3162](https://github.com/quarkiverse/quarkus-langchain4j/issues/3162). Note the deprecations in the PR body.
- Review public Javadoc and the AI Services, tools, tool approval, and guardrail guides. Update descriptions affected by the corrections or stale references to the old loops.
- Run the relevant unit and integration suites, including the streaming concurrency, compensation, approval, guardrail, memory, and error-handler tests. Run Revapi and inspect any reported member removals. Record results and remaining verification gaps in PLAN.md.
- Document on `AiServices.maxToolCallingRoundTrips` that the limit applies per tool loop: each approval resume and each output-guardrail reprompt that requests tools gets its own budget. Check the AI Services and guardrail guides for the same point.
- Carry every item of [PR notes for reviewers](PLAN.md#pr-notes-for-reviewers) into the PR body, including the design question it raises.
- Describe both behavior changes in the PR body. Blocking and future services accept a final answer at the budget boundary. Streaming services decline eager execution in an over-budget round while preserving announcement delivery and limit-error timing. Also state that the round budget is unchanged: it applies per tool loop, each output-guardrail reprompt gets a fresh one, and a budget for the whole AI Service call would need its own issue.

## Reverify before removing the plan

Run these checks against the migrated adapters. Record the tests, downstream revision and any remaining gaps in the Task 06 outcome. Review [follow-ups](PLAN.md#follow-ups) against the finished work and existing issues. Keep an issue link or the reason for dropping each candidate.

- [ ] **Quarkus approvals.** [Quarkus #3368](https://github.com/quarkiverse/quarkus-langchain4j/pull/3368) added approval support after Task 01. Check current callers of `ToolService.startResume`, `ResumeStart`, `resumeInferenceAndToolsLoop`, `ensureResumable`, `recordCallsOfTheTurn`, `ToolApprovalMarker` and the streaming parameters before narrowing any of them. Verify that a resume claims the stored suspension once, runs the approved arguments without repeating input guardrails, and leaves no unanswered calls on failure.
- [ ] **Quarkus reprompts.** Check whether a blocking output-guardrail reprompt that requests a tool still bypasses the loop through a plain `ChatExecutor`. Confirm the framework can use `firstResponse` and `reusingToolsOf` with a fresh round budget. Track any remaining Quarkus wiring downstream.
- [ ] **Cancellation and compensation.** Withhold the complete response after an eager start. Verify one rollback and no follow-up model call. Check observer failure ordering across threads, including cleanup that outlives the run future, against the Task 03e decision. Verify late cross-agent registration and that each undo finishes before the next starts in reverse order.
- [ ] **Async search and guardrails.** Verify ordinary and eager search run off the model delivery thread with both configured and default tool executors where supported. For `TokenStream`, verify input guardrails use `validateAsync` only when a policy or approval requirement triggers a decision. Output guardrails still use `validate`.
- [ ] **Memory and approval.** With retrieved content excluded from memory, verify follow-up model requests replay the augmented message while memory keeps the original. Check reprompts and confirm resume uses the stored message. Compare no provider with an empty provider for suspension, method key, review inputs and call history. Repeat a stream to check invocation isolation.
- [ ] **Resume errors.** Verify a stale `TokenStream` resume throws before streaming and a changed tool source reaches `onError` at start. Revisit the SSE `409` question in the [PR notes](PLAN.md#pr-notes-for-reviewers) with reviewers.

## Affected areas

`langchain4j` module, `langchain4j/revapi.json`, API Javadoc, and `docs/docs/tutorials/`.

## Session rules

- Before starting, run the routine in [Before each task and step](PLAN.md#before-each-task-and-step).
- Leave all work uncommitted for the user's review. No PR until the user asks. Raise any conflict with a recorded decision instead of changing it.
- [Run Spotless on new files only](PLAN.md#spotless-on-new-files-only).

## Done when

- [ ] The PR describes the entry point Quarkus can use and gives evidence for whole-loop delegation. Link the downstream migration issue.
- [ ] All four return styles use the shared driver and the relevant suites pass.
- [ ] Revapi confirms supported API compatibility, with any removed internal members accounted for.
- [ ] The temporary adapters are deprecated for removal, and their Javadoc states their purpose, the replacement, and the removal condition.
- [ ] Documentation and PR notes reflect the two approved corrections.
- [ ] The Javadoc and the PR body state that the round budget applies per tool loop, including a fresh budget for each output-guardrail reprompt.

[Return to the task plan](PLAN.md)
