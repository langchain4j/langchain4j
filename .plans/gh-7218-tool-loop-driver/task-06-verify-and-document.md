# Task 06 — Remove obsolete internals and verify compatibility

## Goal

Finish with one tool-loop driver and evidence for both behavior corrections and API compatibility.

## What to do

- Verify the intended Quarkus integration from outside the driver package. Exercise a model requesting a tool, a framework-supplied tool invoker guarded by core, and the follow-up model answer. Check that the guardrail and tool each run once and the driver initiates the follow-up. Record which downstream integration points the check covers.
- Search repository-wide callers before removing duplicate loops or narrowing obsolete public `@Internal` step methods and outcome overloads. Check framework and extension callers of retained entry points.
- Review public Javadoc and the AI Services, tools, tool approval, and guardrail guides. Update descriptions affected by the corrections or stale references to the old loops.
- Run the relevant unit and integration suites, including the streaming concurrency, compensation, approval, guardrail, memory, and error-handler tests. Run Revapi and inspect any reported member removals. Record results and remaining verification gaps in PLAN.md.
- Describe both behavior changes in the PR body. Blocking and future services accept a final answer at the budget boundary. Streaming services decline eager execution in an over-budget round while preserving announcement delivery and limit-error timing.

## Affected areas

`langchain4j` module, `langchain4j/revapi.json`, API Javadoc, and `docs/docs/tutorials/`.

## Done when

- [ ] The PR describes the entry point Quarkus can use and gives evidence for whole-loop delegation. Link the downstream migration issue.
- [ ] All four return styles use the shared driver and the relevant suites pass.
- [ ] Revapi confirms supported API compatibility, with any removed internal members accounted for.
- [ ] Documentation and PR notes reflect the two approved corrections.

[Return to the task plan](PLAN.md)
