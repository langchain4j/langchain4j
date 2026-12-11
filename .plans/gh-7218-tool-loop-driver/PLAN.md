# Issue #7218 — One tool-loop driver for AI Services

## Mission

Consolidate the blocking, `CompletableFuture`, `TokenStream`, and `Flow.Publisher` tool loops into one asynchronous driver in `dev.langchain4j.service.tool`. Include approval resume and tool-aware output-guardrail reprompts. Preserve the supported public API and existing observable behavior except for the two round-limit corrections below. [Issue #7218](https://github.com/langchain4j/langchain4j/issues/7218)

Quarkus LangChain4j is an intended consumer. Its generated AI Services should be able to delegate the entire tool loop to this same driver, keeping build-time metadata, CDI wiring, and generated tool invokers in the extension. The downstream guardrail migration is related work. [Quarkus LangChain4j #3162](https://github.com/quarkiverse/quarkus-langchain4j/issues/3162)

## Before each task

Before starting any task below, rebase the feature branch onto the latest `main` from `langchain4j/langchain4j`. Begin the task once the rebase completes.

```sh
git switch gh-7218-tool-loop-driver
git fetch upstream main
git rebase upstream/main
```

## Task plan

- [ ] [01 · Establish the behavior baseline](task-01-establish-baseline.md)
- [ ] [02 · Correct and test round-limit behavior](task-02-correct-round-limits.md)
- [ ] [03 · Build the shared asynchronous driver](task-03-build-shared-driver.md)
- [ ] [04 · Migrate blocking and future invocations](task-04-migrate-blocking-and-future.md)
- [ ] [05 · Migrate TokenStream and publisher adapters](task-05-migrate-streaming-adapters.md)
- [ ] [06 · Remove obsolete internals and verify compatibility](task-06-verify-and-document.md)

Start with the behavior baseline. Carry the boundary tests through the refactor. Both adapter migrations use the shared driver, and final verification covers all four styles. Mark each task complete after checking its criteria and recording the evidence under Outcomes.

Keep the plan and task updates on the single feature branch `gh-7218-tool-loop-driver` alongside the implementation. When the PR is ready to merge, remove `.plans/gh-7218-tool-loop-driver/` from the branch in a cleanup commit, following the workflow used for [PR #7202](https://github.com/langchain4j/langchain4j/pull/7202).

## Agreed decisions

| Area | Implementation contract |
|---|---|
| Round ownership | The driver owns registration before dispatch, deduplication by tool-call position, completion, cancellation, and compensation. A streaming adapter requests an eager start through an internal handle. The driver can settle the round even if the complete model response never arrives. |
| Execution | The driver selects policy, tool execution, and memory operations once per invocation. The adapter supplies the model invoker, including for reprompts. Preserve each style’s existing hooks, threads, context, and exception behavior. TokenStream uses asynchronous policy decisions and synchronous memory. |
| Events | Adapters deliver model-stream events directly. The driver reports events arising from round execution. Adapters deliver those notifications through their existing callbacks or publisher. A publisher subscriber may see an announcement and cancel before the tool starts. |
| Round counting | Each response containing one or more tool calls consumes one round. A final text answer consumes none. Blocking and future invocations will now accept that answer after exactly the allowed number of rounds. |
| Eager starts at the limit | Decline each eager start belonging to a round beyond the budget. Preserve announcement delivery and report the existing limit error when the full response arrives. All otherwise-eligible positions in the last permitted round may start. |

## Shared context

The planning baseline was `1d11759a0`. The prerequisite guardrail PR merged, and its round type on this baseline is `ToolExecutionRound`. The documented limit counts model responses containing tool calls. Tasks 02 and 06 cover the two approved behavior changes in this PR. [Guardrail PR #7202](https://github.com/langchain4j/langchain4j/pull/7202) · [Round-limit Javadoc](../../langchain4j/src/main/java/dev/langchain4j/service/AiServices.java)

## Discussion and scope

Task 01 must establish whether an existing entry point can serve an external framework. If Quarkus needs an additional API or SPI, discuss its shape, visibility, and compatibility commitment before implementing it. Round lifecycle ownership stays private to the driver. Use the downstream investigation as a starting point and verify it against current source. [Quarkus integration notes](https://github.com/quarkiverse/quarkus-langchain4j/issues/3162#issuecomment-7041587374)

If characterization uncovers another observable difference, record the reproducing scenario and discuss it before changing the behavior. Handling truncated tool calls and the async cancellation bug remain separate work. [Issue #7169](https://github.com/langchain4j/langchain4j/issues/7169) · [Issue #6711](https://github.com/langchain4j/langchain4j/issues/6711)

## Outcomes

Implementation pending. Record each completed task’s result and verification evidence here.
