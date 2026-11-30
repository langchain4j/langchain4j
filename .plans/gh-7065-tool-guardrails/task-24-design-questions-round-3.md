# Task 24: Answer the Round 3 Design Questions

**Type:** Discussion first, then code (no code until the user says so)

> **Why:** @dliubarskyi asked 18 design questions in round 3 on PR #7202: 5 API questions at the end of his review
> ([comment 7216319925](https://github.com/langchain4j/langchain4j/pull/7202#issuecomment-7216319925), "From a look at
> the whole core API", called A1-A5 here) and 13 numbered design questions
> ([comment 7220640809](https://github.com/langchain4j/langchain4j/pull/7202#issuecomment-7220640809), called Q1-Q13
> here, his numbers). He asked us to pick an option for each, or suggest another one. We replied that we would answer
> after the Thanksgiving holiday, on Monday 2026-11-30, in one comment
> ([7221980681](https://github.com/langchain4j/langchain4j/pull/7202#issuecomment-7221980681),
> [7222814885](https://github.com/langchain4j/langchain4j/pull/7202#issuecomment-7222814885)).
>
> **How (same process as task 21):** each item is evaluated in its own context: the question, his options, other
> alternatives, a recommendation, then the user's decision is recorded here and the context stops. Read the earlier
> notes first: some items depend on others. No code until the user says so; the answers go to Dmytro in one comment.

## Status (2026-11-30)

All 18 items decided (2026-11-29). The reply was posted on 2026-11-29 as
[comment 7262126467](https://github.com/langchain4j/langchain4j/pull/7202#issuecomment-7262126467); it asked Dmytro to
decide items 5 (`ToolSource`, we proposed a `non-sealed` `ToolSource.Custom`), 6 (keep the guardrail types sealed), 10
(Q1, B or A) and 13 (Q6, default or abstract), and to confirm the rest.

Dmytro answered on 2026-11-30 ([comment 7274827399](https://github.com/langchain4j/langchain4j/pull/7202#issuecomment-7274827399),
see [Dmytro's Answer](#dmytros-answer-2026-11-30)). Items 1-17 are implemented and UNCOMMITTED (see
[Implementation](#implementation-2026-11-30)); item 18 (the rename) is done in the working tree on top of them, to be
its own commit.

## Dmytro's Answer (2026-11-30)

"Go ahead with all of them as you wrote them", with these calls:

- Item 5 (A1, `ToolSource`): **a plain interface, without `Custom`**. With `Custom`, each kind LangChain4j adds later
  (A2A agents, OpenAPI tools) would be a Breaking Changes entry in a minor release. Add the Javadoc (later versions may
  add kinds; a security check should treat a kind it does not know as untrusted); `Local`, `Mcp` and `Programmatic`
  stay sealed to their implementations. This is the item's first decision, not the revised one.
- Item 6 (A2): **keep the six guardrail types sealed**, with the Javadoc about new kinds (the abstract-methods argument
  convinced him).
- Item 10 (Q1): **A**, keep the behavior. The proxy list, and a class that gets different guardrails in a unit test and
  in Spring or Quarkus, cost more than B gives. The docs stop citing Spring and Jakarta as the precedent, since here a
  subclass's class annotation also applies to the tools it inherits. (So the WARN and the proxy detection of B are
  dropped.)
- Item 1 (Q3): A, no note. Item 13 (Q6): the default method, not abstract. Item 17 (Q7): the reshaped A, with
  `toBuilder()`. Item 15 (Q9): B (he checked the mapper table).
- The rest as written, including the template check at `build()` (item 2) and the rename as the last commit, on its
  own (item 18).

## Implementation (2026-11-30)

Implemented items 1-17 per the notes below, UNCOMMITTED (the user's goal: implement everything, stop before
committing). Not synced: `upstream/main` is 7 commits ahead (docs and Anthropic; it touches `guardrails.md`,
`mcp.md`, `non-blocking.md` and `tools.md`), and merging it would be a commit.

- Item 1: `changedArguments` has no fallback; the test is `when_the_arguments_of_the_llm_cannot_be_parsed_no_note_is_added`.
- Item 2: `PromptTemplate` getter, setter and `DEFAULT_ARGUMENTS_REWRITE_NOTE_TEMPLATE`; the placeholder constants are
  gone. The variable names, the rendering and the check live in the `@Internal` core class
  `dev.langchain4j.internal.ArgumentsRewriteNoteTemplates` (`render`, `ensureValid`, which renders a probe). Checked in
  the default builder's setter and in `ToolGuardrailChainResolver`'s constructor (only while the note is enabled, so a
  disabled note with any template is accepted). `DefaultToolInputGuardrailsConfig` and the note record compare
  `template()` strings (`PromptTemplate` has no `equals`).
- Item 3: `bind(AiServiceTool)`; `ToolService` keeps the registered `AiServiceTool`s (the `GuardedTool` record is gone).
- Item 4: the `GuardedToolExecution` class Javadoc.
- Item 5: `ToolSource` is a plain interface with the Javadoc Dmytro asked for; `LocalToolSource`, `McpToolSource` and
  `ProgrammaticToolSource` are package-private records (`toString` kept). Tests: a custom record source in core
  (`ToolSourceTest`) and end to end (`AiServiceToolSourceTest`); docs in `tool-guardrails.md` and `tools.md`.
- Item 6: a "sealed: later versions may permit more, an exhaustive switch then needs the new cases" paragraph on the six
  types.
- Item 7: `ToolExecution.isResultRewritten()` and `Builder.resultRewritten(boolean)` public `@Experimental`; the flag is
  in `equals` / `hashCode` / `toString`. Revapi of `langchain4j` to check (adding methods to a final class).
- Item 8: `toolExecutionRequest()` on both exceptions; the attaching is in `AbstractToolGuardrailExecutor`
  (`throwIfFatal`, `validate`, `validateAsync`, plus the input's invalid rewrite), the message is prefixed with
  `Tool '<name>': `. `ToolRound.rejectedRequest` uses the exception's call. End-to-end ITs with two calls of one tool.
- Item 9: `AiServiceTool.toString` shows the guardrails' class names; equality tests in `AiServiceToolSourceTest`.
- Item 10 (A): no code change; Javadoc of the two annotations and the tutorial say a subclass's class annotation also
  applies to inherited tools, and contrast (not cite) Spring / Jakarta EE.
- Item 11: `ToolGuardrailChainResolver.outputChain(..)` (own levels reversed, global last, a duplicate of a global class
  at the global position); unit tests, ITs and agentic tests flipped; docs and Javadoc state both orders.
- Item 12: recursive `changedValues` / `isChanged` / `changedValue` in `ToolGuardrailService`; five new tests.
- Item 13: `ClassMetadataProviderFactory.getDeclaredAnnotation` (default delegates, `@implSpec`);
  `ReflectionBasedClassMetadataProviderFactory` and the two example factories override it; core test for the default
  (jacoco gate of `spi.classloading`), order tests in `ToolGuardrailClassMetadataTest`, hierarchy tests in both example
  modules (the Spring factory does search the interface before the superclass); stale README links fixed.
- Item 14: `ToolRound.completeOnToolThread(..)`; `startOn` records the executor thread as the tool thread (otherwise a
  call canceled in the queue would hop again). Tests: `ToolRoundCompletionThreadTest`; docs in `tool-guardrails.md`
  and `non-blocking.md`.
- Item 15: the note as its own stripped `TextContent`, first; the WARN and `ToolArgumentsRewriteNoteWarningTest` are
  gone.
- Item 16: `ToolGuardrailAnnotationNotice` (package `dev.langchain4j.service`, a `ClassValue` per class, never fails
  `build()`), called from `DefaultAiServices.build()`; tests for the places and for the log line.
- Item 17: `resultContentsForLlm(List<Content>)` in `DefaultGuardedToolExecution` (the only copy of the rule),
  `toBuilder()`; `ToolService`, `ToolRoundCall` and `CompensableToolExecution` use it; the recipe gets `attributes`.
- After the sync (merge of upstream/main `4a6ee4739`, pushed): the user applied IntelliJ quick fixes (inferable type
  arguments, a redundant cast, import order, `log` -> `LOG`), and the inferable type arguments on this branch were
  removed (`ToolGuardrailChainResolver`, `AiServiceToolSourceTest`, `ToolGuardrailBindFailureTest`,
  `AgentToolGuardrailsTest`). `ToolGuardrailAnnotationNotice` does the `compareAndSet` first (the user's review: the
  get-then-CAS was safe but computed the places again on every build of a class with nothing to report).
- The javadoc build failed on `@implSpec` (an unregistered tag; the earlier builds skipped javadoc). At the user's
  call, the JDK tags `@apiNote`, `@implSpec` and `@implNote` are registered in the javadoc plugin configuration of
  `langchain4j-parent` and of the root `pom.xml` (the aggregated javadoc), and `getDeclaredAnnotation` keeps its
  `@implSpec`.
- Not done (outward-facing, waits for the user): the PR description (Compatibility line for item 9, the order, the
  rename, `isResultRewritten`, `toolExecutionRequest()`, the Spring / Jakarta wording) and the reply to Dmytro.

## Decisions

Items are numbered in the order they are discussed: dependencies first, the rename last.

| # | Dmytro's | Topic | Decision | Notes |
|---|---|---|---|---|
| 1 | Q3 | Note for unparseable LLM arguments that an input guardrail repaired | **A: no note** (user 2026-11-29) | Decides what the task 23 item 1 test expects |
| 2 | A3 | The rewrite note template as a `PromptTemplate`, + validating the effective config once | **Accept, checked at `build()`; no `String` overload** (user 2026-11-29) | |
| 3 | Q11 | `bind(Class, AiServiceTool)` parameter and the public `GuardedToolExecution.Builder` | **A: `bind(AiServiceTool)`, keep the builder** (user 2026-11-29) | Together with item 4 |
| 4 | A4 | `GuardedToolExecution` Javadoc ("a tool execution through its tool guardrails") | **His framing, reworded for a rejected call** (user 2026-11-29) | |
| 5 | A1 | `ToolSource`: plain top-level interface instead of sealed | **Revised: another option, `ToolSource` stays sealed and permits a `non-sealed` `ToolSource.Custom` for application kinds; plain interface offered as fine too; Dmytro decides** (user 2026-11-29) | Bears on item 6 |
| 6 | A2 | Unseal the sealed guardrail types in this PR | **B: keep them sealed; the reply argues against unsealing and leaves the call to Dmytro** (user 2026-11-29) | Contrast with item 5 |
| 7 | Q5 | `ToolExecution.isResultRewritten()` as public API, or an internal channel | **A, with the builder setter public too** (user 2026-11-29) | Quarkus builds its own `ToolExecution` |
| 8 | Q10 | Which call a fatal tool guardrail exception stopped | **B: `toolExecutionRequest()` on both exceptions; the message names the tool, not the arguments** (user 2026-11-29) | |
| 9 | Q13 | Tool source and guardrails in `AiServiceTool` `equals` / `hashCode` | **A: keep them, with a Compatibility line; `toString` shows the guardrails' class names, not the objects** (user 2026-11-29) | |
| 10 | Q1 | A subclass's class annotation on inherited tool methods (Spring / Jakarta rule) | **B: follow Spring / Jakarta; the reply spells out the drawbacks (proxy detection, a subclass annotation that silently skips inherited tools) and the user can go either way if Dmytro prefers A** (user 2026-11-29) | |
| 11 | Q2 | Level order of the output guardrails (global first or last) | **B: reverse the levels for output only; list order within a level and the dedupe at the builder position kept** (user 2026-11-29) | |
| 12 | Q4 | The note for object arguments: top-level or recursive comparison | **B: compare recursively, show a trimmed nested object of the changed values the LLM sent; lists compared as a whole** (user 2026-11-29) | Builds on item 1 |
| 13 | Q6 | `ClassMetadataProviderFactory` that searches supertypes | **C: a new default `getDeclaredAnnotation(Class, Class)` that core's walk calls, delegating to `getAnnotation`; the reply offers an abstract method and leaves the revapi break to Dmytro** (user 2026-11-29) | Method side goes with #7214 |
| 14 | Q8 | Thread after an async guardrail completes on another thread | **A: hop back to the tool executor (captured context restored); a rejected hop runs on the current thread (caller-runs)** (user 2026-11-29) | Async `ToolExecutor`s keep their thread, as on `main` |
| 15 | Q9 | The note for a result without text | **B: the note as its own text content, first; no WARN; the reply shows the mapper check (no in-repo mapper takes image-only but rejects image + text)** (user 2026-11-29) | Bears on item 17 |
| 16 | Q12 | Tool guardrail annotations on an AI service interface | **A, narrowed: WARN only where the annotation cannot reach a `@Tool` method, once per AI service class; the reply offers giving the annotation a meaning on an AI service (option C) as a future follow-up** (user 2026-11-29) | Builds on item 10 (fail-open argument) |
| 17 | Q7 | A public helper for frameworks with their own tool loop | **A reshaped: `resultContentsForLlm(List<Content>)` replaces `resultTextForLlm(String)` and holds the only copy of the rule; `toBuilder()` that keeps the note instead of a public note setter** (user 2026-11-29) | Builds on items 3, 12, 15 |
| 18 | A5 | Rename `ToolRound` to `ToolExecutionRound` | **A: rename the family (`ToolExecutionRoundCall`, `DefaultToolExecutionRoundOutcome`, the tests), last, in a commit of its own** (user 2026-11-29) | Last: it touches the files the other items change |

## The Questions

### Item 1 (Q3): the note for unparseable arguments that an input guardrail repaired

When the LLM's arguments cannot be parsed and an input guardrail repaired them, the `changedArguments` fallback puts
every argument the tool ran with into the note, including arguments a guardrail added (a tenant id, a token): the case
the note avoids for parseable arguments.

- **A:** no note. Nothing leaks, but the LLM is not told that its (broken) call was changed.
- **B:** a note without values (`{{arguments}}` as `{}`). Nothing leaks and the LLM learns the call was changed; a
  slightly odd text.

Decision: **A, no note** (user 2026-11-29). Notes:

- Why: it follows the documented rule. The note shows the top-level arguments the LLM sent whose values changed;
  arguments that cannot be parsed give nothing to compare, so the set is empty, and an empty set already means no note
  (a guardrail that only adds a `tenantId` to valid arguments gets no note either).
- Why not B: `{{arguments}}` as `{}` would be the only case of an empty object in the note, and the default template
  then reads as "changed to nothing"; it would also differ from the add-only case, which is just as much a change.
- Rejected alternative: show only the arguments that are parameters of the `ToolSpecification`. A guardrail that
  fills a schema parameter the LLM left out (a forced `userId`) would show it, weaker than the parseable case.
- The case is narrow: it needs an input guardrail that repairs the raw text with `successWithArguments(..)`; one that
  calls `argumentsAsMap()` sends the call to the `ToolArgumentsErrorHandler` instead.
- Code (later): `ToolGuardrailService.changedArguments(..)` drops the `.orElse(executedArguments)` fallback (empty
  instead) and its Javadoc says "When the arguments of the LLM cannot be parsed, none changed, so the call gets no
  note."; `ToolArgumentsRewriteNoteTest.when_the_arguments_of_the_llm_cannot_be_parsed_the_note_shows_all_the_arguments_the_tool_ran_with`
  becomes `when_the_arguments_of_the_llm_cannot_be_parsed_no_note_is_added`, expecting `"Transfer done"` (the task 23
  item 1 test); `tool-guardrails.md`, the bullet on what the note shows, adds "Arguments of the LLM that cannot be
  parsed, and arguments a guardrail only added, give no note."

### Item 2 (A3): the rewrite note template as a `PromptTemplate`

Make the template a `PromptTemplate` (getter, setter, default), like the other user-overridable texts
(`DefaultContentInjector.DEFAULT_PROMPT_TEMPLATE`, the query transformers and routers, the decision model components),
drop the two placeholder constants and name the variables in the Javadoc. `PromptTemplate` fills its variables in one
pass, so a result containing `{{arguments}}` is still not expanded. With it: a custom `ToolInputGuardrailsConfig`
(for example from a framework factory) is not validated today, so check the effective config once, to catch a
template without the result variable before a tool runs.

Decision: **accept: `PromptTemplate` getter, setter and default; the effective config is checked once at `build()`; no
`String` overload on the builder** (user 2026-11-29). Notes:

- Checked: `DefaultPromptTemplateFactory.render` fills in one pass (`appendReplacement` with `quoteReplacement`), so a
  result or arguments containing `{{arguments}}` / `{{result}}` stay as they are, like today's regex.
- Why the check: `PromptTemplate` throws `IllegalArgumentException` ("Value for the variable 'x' is missing") for any
  variable it is not given, and the note is rendered after the tool ran, so a bad template (`{{tenant}}`, a typo) would
  fail the invocation after the tool's side effect. Today an unknown `{{x}}` stays as literal text. And only
  `DefaultToolInputGuardrailsConfig.Builder` checks the template today: a config from a framework's builder factory or
  a hand-written implementation is never checked.
- How: one `@Internal` helper in core renders a probe once, `template.apply(Map.of("arguments", "{}", "result",
  probe))`, and requires the output to contain `probe`: it catches a missing `{{result}}`, unknown variables and a
  factory's syntax errors, with any `PromptTemplateFactory` (a regex on `template()` would only match the default
  syntax). On failure an `IllegalArgumentException` that names the allowed variables. Used by the default builder's
  setter (fail fast) and by `ToolGuardrailChainResolver`'s constructor on the effective config, which
  `DefaultAiServices.build()` builds eagerly, so any config fails at `build()`, before a tool runs. A custom
  `ToolGuardrailService` implementation returns its own config, its own responsibility.
- No `String` overload: `DefaultContentInjector`'s builder has none; callers write `PromptTemplate.from(..)`.
- Side effects to mention: `{{ result }}` with spaces and the date variables (`{{current_date}}`, ..) now work; the note
  goes through the `PromptTemplateFactory` SPI (Quarkus's factory renders it there, as it already does the core
  defaults).
- Code (later): `ToolInputGuardrailsConfig`: `PromptTemplate DEFAULT_ARGUMENTS_REWRITE_NOTE_TEMPLATE`, drop
  `ARGUMENTS_PLACEHOLDER` / `RESULT_PLACEHOLDER` (variables named in the Javadoc), `PromptTemplate
  argumentsRewriteNoteTemplate()`, builder setter takes a `PromptTemplate`; `DefaultToolInputGuardrailsConfig`
  `equals` / `hashCode` / `toString` use `template().template()` (`PromptTemplate` has no `equals`);
  `GuardedToolExecution.Builder.argumentsRewriteNote(PromptTemplate, String)`; `DefaultGuardedToolExecution` renders
  with `apply(..)` and drops its regex; `ToolGuardrailChainResolver` checks `effectiveInputConfig`. Tests:
  `ToolGuardrailsConfigTest` (default, custom, missing `{{result}}`, unknown variable), `ToolArgumentsRewriteNoteTest`
  (custom template, a config that skips the builder fails at `build()`); docs: `tool-guardrails.md` example
  (`PromptTemplate.from(..)`), the `AiServices` / `AgentBuilder` Javadoc that mentions the template.

### Item 3 (Q11): `bind(..)` and `GuardedToolExecution.Builder`

`bind(@Nullable Class<?> toolClass, AiServiceTool tool)`: LangChain4j passes a class only for `tools(Object...)`,
where it equals what the resolver derives anyway, and the Javadoc tells frameworks to pass `null`. Separately,
`GuardedToolExecution.Builder` is public for one internal caller.

- **A:** `bind(AiServiceTool)`, keep the builder. Drops a parameter that is always `null` or redundant; a framework
  can no longer name a class whose class annotations should be read (none does today).
- **B:** A, and replace the builder with `GuardedToolExecution.from(request, result[, failedStage])`. The smallest
  API; a new field later means another overload.
- **C:** keep both. No churn; a redundant parameter in 1.25.0.

Decision: **A: `bind(AiServiceTool)`, keep the builder** (user 2026-11-29). Notes:

- Checked, the parameter is redundant: only `ToolService.tools(Collection<Object>)` passes a class,
  `objectWithTools.getClass()`, and the `DefaultToolExecutor` of each of those tools is built with
  `.object(objectWithTools)`, so it equals `DefaultToolExecutor.targetClass()`; the resolver passes either through the
  same `annotatedClass(..)` (CGLIB / JDK proxy handling), so the chain is the same. `tools(Map)`,
  `tools(List<AiServiceTool>)`, `ToolRound.bindOnDemand` and the framework recipe (Javadoc, `tool-guardrails.md`) pass
  `null`. The only extra a class gives: class annotations for a tool whose executor is not a `DefaultToolExecutor`;
  the Javadoc already tells frameworks to pass `null` and give those guardrails on the `AiServiceTool`.
- Why not C: adding a `bind(Class, AiServiceTool)` default overload later is not breaking; removing the parameter
  after 1.25.0 is.
- The builder is not public for one internal caller only: `executeGuardrails` / `executeGuardrailsAsync` are
  overridable default methods returning a sealed type, so an implementation that overrides them needs a public way
  to create a `GuardedToolExecution`. Internal callers: `ToolGuardrailService`'s private methods (same package) and
  `ToolRound.unguarded(..)` (`service.tool`, needs it public). Say so in the reply.
- Why not B: it conflicts with item 17 (A there makes the note settable: one more builder setter, but a fourth
  factory overload with the template and the changed arguments); `ToolExecution` and `ToolExecutionResult` next to it
  use builders.
- Code (later): `ToolGuardrailService.bind(AiServiceTool)` (the `toolClass` Javadoc folded into the method
  description: the class of a `DefaultToolExecutor`'s object, the declaring class for a JDK proxy, otherwise no class
  annotation); `DefaultToolGuardrailService.bind`, `ToolGuardrailChainResolver.resolve(owner, tool)`; `ToolService`
  (the `GuardedTool` record and `registerGuardedTool` drop the class, the `ensureKey` message says
  `bind(AiServiceTool)`); `ToolRound.bindOnDemand`; every `{@link #bind(Class, AiServiceTool)}` (about 10), the
  `ToolInputGuardrails` / `ToolOutputGuardrails` Javadoc, `tool-guardrails.md` (`bind(null, ..)`). Tests: about 25
  `bind(null, ..)` calls; `ToolGuardrailClassMetadataTest` binds tools built on instances of its classes instead of
  passing the classes; the delegating test services (`TestToolGuardrailServiceBuilderFactory`,
  `ToolGuardrailServiceExecuteGuardrailsTest`, `ToolGuardrailBindFailureTest`).

### Item 4 (A4): the `GuardedToolExecution` Javadoc

It calls the type "the outcome of a tool call". Since it mirrors `ToolExecution`, he suggests: "a tool execution
through its tool guardrails: the call as executed and its guarded result".

Decision: **his framing, reworded so that it holds for a rejected call** (user 2026-11-29). Notes:

- New first sentence: "A tool call run through its tool guardrails by `executeGuardrails(..)`: the call as the input
  guardrails left it, and the result the LLM gets." It matches the `request()` and `result()` Javadoc.
- Why not his exact words: for a call an input guardrail rejected, the tool never ran; `request()` is the arguments
  as the guardrails before the rejection left them and `result()` is the failure message, so "the call as executed"
  is wrong there. The reply says we took his suggestion with that one change.
- Code (later): the class Javadoc of `GuardedToolExecution`; the rest of the class Javadoc stays.

### Item 5 (A1): `ToolSource` not sealed at the top

New kinds are likely (A2A agents, OpenAPI tools); with a sealed top-level interface each new kind breaks a guardrail
that switches over the kinds exhaustively. `Local`, `Mcp` and `Programmatic` stay sealed to their implementations, and
the docs say that a guardrail should expect other kinds.

Decision: **accept: `ToolSource` becomes a plain interface, `Local`, `Mcp` and `Programmatic` stay sealed to their
implementations; the reason we give is that applications can then define their own kinds** (user 2026-11-29).
**The reply also calls out the security argument as a major downside of unsealing, says that in the user's opinion
forcing users to think about each new kind is a good thing, and leaves the decision to Dmytro** (user 2026-11-29).
**Revised while drafting the reply (user 2026-11-29): the reply proposes another option, which the user prefers.
`ToolSource` stays sealed and permits a fourth kind, `non-sealed interface ToolSource.Custom extends ToolSource`, which
applications implement (`record A2aToolSource(String agentUrl) implements ToolSource.Custom {}`). It keeps both
benefits: applications can define their own kinds, and every kind LangChain4j adds later is still a compile error in an
exhaustive `switch` (one `case ToolSource.Custom c ->` branch covers all application kinds), so the application has to
decide about each new kind. It does not avoid Dmytro's break (each new LangChain4j kind still breaks exhaustive
switches). The reply says a plain interface is fine too, and Dmytro decides.** Code (later), with `Custom`: add it to
`permits` with Javadoc (implementations immutable, value `equals` / `hashCode`, `toString`; a record), the
`tool-guardrails.md` table and the "can only be created with" paragraph name it, `tools.md` the same; test in
`AiServiceToolSourceTest` with a `Custom` record. The notes below are from the first decision (plain interface).

Notes:

- For the reply, the downside in short: with sealed, every kind LangChain4j adds is a compile error in each
  exhaustive switch over `ToolSource`, so each guardrail that makes a security decision on the source has to decide
  about the new kind; unsealed, a `default` branch decides for it, and a `default -> trusted` silently trusts the new
  kind (for example A2A agents). A user who does not want the break can add a `default` themselves; unsealed, nobody
  can ask the compiler for exhaustiveness. The cost of sealed: no application-defined kinds, and each new kind is a
  source change in a minor release (a Breaking Changes entry). If he keeps it sealed, the code changes below are
  dropped, except the records.

- Why (the reply's reasoning): an application can define a kind LangChain4j does not have (for example
  `record A2aToolSource(String agentUrl) implements ToolSource {}`), set it with `toolSource(..)` on
  `AiServiceTool.builder()` (`tools(List<AiServiceTool>)` or a custom `ToolProvider`), and a guardrail checks it with
  `instanceof`. With sealed it cannot: such tools stay `Programmatic` and a guardrail tells them apart by
  `toolName()` (names a `ToolProvider` or MCP server can collide with); `ToolSpecification.metadata()` is untrusted.
  Nothing in the main code depends on the three kinds: requests carry the source as given, and
  `DefaultToolGuardrailService.ensureMatches` and `AiServiceTool` equality use `equals`.
- Weighed against it (the user's point, and the case for keeping sealed): the compile error on a new kind is useful,
  it forces a guardrail to decide about the new kind (a `default -> trusted` would silently trust it), and a user who
  does not want it can add a `default`. But it only reaches exhaustive pattern switches (Java 21+), not the
  `instanceof` chains of the docs; the break is source-only (widening `permits` is binary compatible; an old jar
  gets a `MatchException`, which `AbstractGuardrailExecutor.validate` turns into a guardrail exception, so it fails
  closed). Unsealing later would itself break exhaustive switches, so the choice is made now.
- Security: `instanceof ToolSource.Mcp` / `Local` still only matches LangChain4j's implementations built by the
  factories, so a custom kind cannot pass as one; a custom kind is trusted like the others because the application
  sets it at registration, never from remote data.
- Code (later): `ToolSource` drops `sealed` / `permits`; class Javadoc: the list becomes the kinds LangChain4j sets,
  later versions may add kinds, a guardrail (a guardrail library in particular) should handle a kind it does not
  know and a security check should treat it as untrusted, an application or framework can define its own kind,
  whose implementation should be immutable with value `equals` / `hashCode` and a `toString` (a record).
  `tool-guardrails.md`: "which is one of" before the table, and the "can only be created with" paragraph
  (~line 705); `tools.md` ~line 1242 (same sentence). Test: `AiServiceToolSourceTest`, a custom `ToolSource` set
  with `toolSource(..)` reaches the guardrail request unchanged.
- Code (later, internal, not in the reply): `LocalToolSource` and `McpToolSource` become package-private records
  (components named like the interface accessors; `List.copyOf` in the compact constructor; the MCP keys stay the
  factory's unmodifiable `LinkedHashSet`, not `Set.copyOf`, which loses the order; `toString` overridden to keep
  `ToolSource.Local{..}` / `ToolSource.Mcp{..}`, pinned by `ToolSourceTest`); `ProgrammaticToolSource` an empty
  record with the `INSTANCE` constant (its `equals` is by type, so one instance is a convention only).

### Item 6 (A2): unseal the guardrail types in this PR

`GuardrailRequest`, `GuardrailResult` and its `Failure`, `GuardrailException`, `GuardrailExecutedListener`,
`GuardrailExecutorBuilderFactory`. Adding the tool types to their `permits` already breaks an exhaustive `switch`;
unsealing them in the same release avoids that break for every later kind (unsealing later would break such switches
a second time). `AbstractGuardrailExecutor` and `AbstractToolGuardrailExecutor` (`@Internal`) stay sealed. The
Breaking Changes entry would say that these types are no longer sealed.

Decision: **B: keep them sealed. The reply argues against unsealing, for the reasons below, and leaves the call to
Dmytro** (user 2026-11-29). Notes:

- Checked: all six were already sealed in 1.24.0 (this PR only widens `permits`); removing `sealed` is binary
  compatible, the source break is an exhaustive `switch` that then needs a `default`. Nothing in LangChain4j switches
  over them (the main code only uses `instanceof` on the tool exceptions, in `ToolRound`), and a GitHub code search
  found no code outside langchain4j that switches over, implements or extends them.
- The reply's lead argument, evolution: sealing is what lets LangChain4j add abstract methods to these interfaces
  (`withText` / `requestParams` on the request, `result` / `failures` / `successfulText` on the result, the `Failure`
  accessors). Core's `revapi.json` already relies on it: the justification for `GuardrailExecutor.executeAsync` is
  "sealed … so no external code can implement it". Once unsealed, every later method must be a `default`, for good.
- Unsealing enables nothing, unlike `ToolSource` (item 5, where a custom kind reaches the guardrail and the top-level
  interface has no abstract methods): a custom `GuardrailRequest` / `GuardrailResult` kind cannot run through
  anything (the executors are sealed `@Internal`, the services are typed per kind), and a direct
  `GuardrailExecutorBuilderFactory` is never loaded (`ServiceLoader` looks up the four subinterfaces).
- The switch break is small either way, and the reply says so: pattern switches need Java 21, while LangChain4j and
  the frameworks (Quarkus 3, Spring Boot 3 / 4, Micronaut 4) target 17 and use `instanceof` chains, which sealing
  does not affect. The realistic case is a Java 21+ application switching over `GuardrailException` (an
  `@ExceptionHandler` / `ExceptionMapper`); `GuardrailResult` / `GuardrailRequest` only in code that handles every
  kind in one place (an observability integration); nobody switches over `GuardrailExecutedListener` or the factory.
  For that application, being told about a new kind is the point (with an unsealed type, a `default` would send it to
  a 500 silently), the user's item 5 argument.
- Unsealing would not avoid the 1.25.0 break either: those switches change in 1.25.0 anyway (new cases or a
  `default`), and `CompensationReason`'s two new constants keep the Breaking Changes entry.
- Rejected: C, unsealing only `GuardrailException` (a class, so no cost for adding methods). It is the one type an
  application would switch over, so C puts the silent `default` exactly there.
- Fact, points his way: `GuardrailExecutedEvent` is not sealed today; `GuardrailExecutor` is sealed and not in his
  list (it stays sealed in any case; the revapi justification needs it).
- Code (later), if he keeps them sealed: the class Javadoc of each of the six types says that later versions may
  permit more kinds, and that an exhaustive `switch` then needs the new cases; the Breaking Changes entry stays as
  it is. If he unseals them: drop `sealed` / `permits` from the six (the `non-sealed` modifiers on their subtypes go
  too), the `GuardrailExecutorBuilderFactory` Javadoc sentence "This interface is sealed …" goes, and the Breaking
  Changes entry says that they are no longer sealed.

### Item 7 (Q5): telling an output rewrite from a tool's own `null`

After an output rewrite, `ToolExecution.resultObject()` is `null`, and only the `@Internal`
`ToolExecution.isResultRewritten()` tells that apart from a tool that returned `null`. Users read `ToolExecution` from
`Result.toolExecutions()`, `afterToolExecution` and events; the Quarkus extension needs the same signal for its
immediate return.

- **A:** make `isResultRewritten()` `@Experimental` public API (`@since 1.25.0`), and document the `null` on
  `resultObject()`. Users and frameworks can explain the `null`; one more public method on a released class.
- **B:** move the flag off `ToolExecution` (an internal channel to `DefaultAiServices`), and document the `null`. No
  new public API; nobody outside LangChain4j can tell a rewrite from the tool's own `null`.

Decision: **A, and the builder setter becomes public too: `@Experimental` `isResultRewritten()` and
`Builder.resultRewritten(boolean)`, `@since 1.25.0`** (user 2026-11-29). Notes:

- Checked, why the setter: the Quarkus extension builds its own `ToolExecution`
  (`AiServiceMethodImplementationSupport.java:629`, quarkus-langchain4j `ed5ad62bc`) and its immediate return reads
  `execution.resultObject() != null` from that list (`:865-881`). With only the getter public, its executions always
  say `false`, and A's pro ("frameworks can explain the `null`") does not hold. With the setter, Quarkus sets the flag
  in its loop and reads it in its immediate return, the shape of core's `DefaultAiServices.immediateResult`. Say so
  in the reply.
- What the flag means (Javadoc): `true` when a tool output guardrail replaced the result of a tool that ran, a rewrite
  or a non-fatal failure (its message is the result); `false` when no guardrail replaced it, when the tool failed on
  its own, and when an input guardrail rejected the call (the tool did not run; `hasFailed()` is `true`). A fatal
  failure gives no execution. This is today's `ToolRoundCall.isResultRewritten()` (`toolResult != null && result !=
  toolResult`).
- Why A: the flag explains a `null` that users read in three public places (`Result.toolExecutions()`,
  `afterToolExecution`, events); adding a getter and a builder setter to a class with a private constructor is binary
  compatible; today's public `@Internal` method is visible anyway. In task 21 (item 4) we chose an internal flag to
  avoid new public API; Dmytro asked again, and the Quarkus case decides it.
- His B con, made precise (not in the reply as a correction, just context): a framework with its own loop could tell
  from its own state (its tool result against `GuardedToolExecution.result()`, by an undocumented identity rule, as
  `ToolRoundCall` does), and users could see rewrites in `ToolOutputGuardrailExecutedListener`, but not tied to the
  `ToolExecution` they read.
- Rejected: the flag on `ToolExecutionResult` (frameworks would get it for free, but tools build and return that type
  themselves, so "not what the tool returned" does not belong there); keeping the tool's object after a rewrite
  (reverses the task 21 item 4 rule: returning it would bypass the rewrite).
- Code (later): `ToolExecution`: drop `@Internal`, add `@Experimental` and `@since 1.25.0` on the getter, Javadoc as
  above; `Builder.resultRewritten(boolean)` public, `@Experimental`, `@since 1.25.0`; the flag in `equals`, `hashCode`
  and `toString`; the `resultObject()` `@return` points to `isResultRewritten()`. Tests (`ToolGuardrailExecutionTest`
  next to line 1163): `false` without guardrails and for a tool that returned `null`, `true` for a non-fatal output
  failure, `false` for an input rejection; a `ToolExecution` builder test (setter, `equals`, `toString`). Docs:
  `tool-guardrails.md` (~line 320, the return-type list: how to tell a dropped object from the tool's `null`),
  `tools.md` (~line 1133, same); revapi: check whether the two new methods on `ToolExecution` need an entry (adding
  methods to a non-final class with a private constructor).

### Item 8 (Q10): which call a fatal tool guardrail exception stopped

`ToolInputGuardrailException` has only `arguments()`, `ToolOutputGuardrailException` nothing, and the message does not
name the tool. With parallel calls or a builder-level guardrail, a caller of `assistant.chat(..)` cannot tell.

- **A:** add the tool name to the message. Small, no API change; callers still cannot read the call.
- **B:** replace `arguments()` with `Optional<ToolExecutionRequest> toolExecutionRequest()` on both exceptions (id,
  name, the arguments as validated), and name the tool in the message. One accessor for both stages; `ToolRound`
  changes one line.

Decision: **B: `Optional<ToolExecutionRequest> toolExecutionRequest()` on both exceptions, replacing `arguments()`;
the message names the tool, not its arguments** (user 2026-11-29). Notes:

- Both exceptions are new in this PR, so replacing `arguments()` breaks nobody.
- What the request is: for the input stage, the call as the failing guardrail validated it (after the rewrites
  before it; what `arguments()` gives today, plus id and name); for the output stage, the call the tool was executed
  with. Empty only for an exception not created by the executors (the public constructors).
- Today: the message is `GuardrailResult.Failure.asString()` ("The guardrail X failed with this message: ..."), which
  names the guardrail class only; `arguments()` is set by the package-private `withArguments(..)` from three places
  in `ToolInputGuardrailExecutor` (a fatal result in `throwIfFatal`, a throwing guardrail in `validate` /
  `validateAsync`, an invalid rewrite in `ensureValidRewrite`); the output exception carries nothing.
- Why B: with two parallel calls of the same tool the name alone does not tell them apart; the request carries id,
  name and arguments in one accessor named like `ToolInputGuardrailRequest.toolExecutionRequest()`; `Optional`, not
  `@Nullable`, as `arguments()` today.
- For the reply: the message names the tool but not the arguments (messages end up in logs, arguments can hold user
  data; the accessor still gives them). The attaching moves into the `@Internal` sealed `AbstractToolGuardrailExecutor`
  so the output stage gets the same three paths without copying the input overrides. A non-`Serializable` field on an
  exception has precedent (`OutputGuardrailException` holds an `OutputGuardrailResult`, `ModerationException` a
  `Moderation`) and the build does not enable `-Xlint:serial`.
- Rejected: separate `toolName()` / `id()` accessors (splits one call across methods); the call id in the message
  (LLM-generated noise in a log line; the accessor has it).
- Code (later): `ToolInputGuardrailException` / `ToolOutputGuardrailException`: `toolExecutionRequest()` and a
  package-private `withToolExecutionRequest(..)` copy (same message, cause, stack trace, suppressed), dropping
  `arguments()` / `withArguments(..)`; `AbstractToolGuardrailExecutor`: attach the request on a fatal result, a
  throwing guardrail (sync and async) and, for the input, an invalid rewrite, with the tool name in the message;
  `ToolRound.rejectedRequest` (`ToolRound.java:697-701`) returns `inputFailure.toolExecutionRequest()`, and the
  `reportedRequest` Javadoc points to it. Tests: `ToolGuardrailExecutorTest` (~300-330, from `arguments` to
  `toolExecutionRequest`, plus the output stage: fatal result, throwing guardrail, sync and async); end to end in
  `ToolInputGuardrailTests` / `ToolOutputGuardrailTests`: two parallel calls of one tool, the message names the tool
  and the exception has the id of the stopped call. Docs: `tool-guardrails.md:400` (the accessor, for both
  exceptions).

### Item 9 (Q13): `AiServiceTool` equality

`AiServiceTool` now includes the tool source and the guardrails in `equals`, `hashCode` and `toString`. Tools that
compared equal before (an MCP-discovered tool and one rebuilt from the same specification, executor and return
behavior) now differ, and `toString` changes.

- **A:** keep them, and list it under Compatibility in the PR description. Tools with different guardrails or sources
  are different tools; a lookup keyed by `AiServiceTool` can miss.
- **B:** leave the source and the guardrails out of `equals` / `hashCode` (keep them in `toString`). Equality as
  released; equal tools can have different guardrails.

Decision: **A: keep the source and the guardrails in `equals` / `hashCode`, and list the change under
Compatibility in the PR description** (user 2026-11-29). **Follow-up, `toString` (user 2026-11-29): it keeps the
source but shows the guardrails as their class names (`Class::getName`, like `GuardrailResult.Failure.asString()`),
for example `toolInputGuardrails=[com.example.TenantGuardrail]`, not each guardrail's own `toString`.** Notes:

- Checked: 1.24.x compares the specification, the executor and the return behavior. `DefaultToolExecutor`,
  `McpToolExecutor` and typical guardrails do not override `equals`, so tools were only ever equal when they shared
  one executor instance.
- What actually changes: before 1.25.0 no tool had guardrails or a source, so without the new API the only pair that
  was equal and no longer is: a tool `McpToolProvider` builds (now with `ToolSource.mcp(..)`) and a copy rebuilt by
  hand with `AiServiceTool.builder()` and the same executor (it is `programmatic`). `toBuilder()` keeps the explicit
  source, so its copy stays equal. Pinned by `AiServiceToolSourceTest` (~lines 124-126).
- Nobody found relies on the equality: LangChain4j's main code (`ToolService`, `ToolRound`, `ToolProviderResult`,
  MCP, skills, agentic) and the Quarkus extension (`DynamicToolProviders`, `ed5ad62bc`) key tools by name; a GitHub
  code search found no outside code that puts `AiServiceTool` in a `Set`, a `Map` key or a `distinct()`.
- Why A (the reply's lead argument, security): with B, a tool with guardrails and an unguarded copy compare equal,
  so a `Set` or `distinct()` that deduplicates tools keeps whichever comes first, silently dropping the guardrails
  or swapping an MCP source for a `programmatic` one that a guardrail trusts. Tools that guardrails treat
  differently are different tools.
- `toString` changes under both options (B keeps the new fields there too), so it is not a reason for B.
- Why class names in `toString` (the user asked whether the guardrails belong there at all): `toString` does not
  have to mirror `equals`. Guardrails rarely override `toString` (`TenantGuardrail@5e9f23b4`, a lambda
  `Foo$$Lambda/0x..@..`), a guardrail written as a record that holds a token or an API key would print it into
  logs, and this PR's `DefaultToolKey.toString()` already leaves the guardrail objects out (`hasInputGuardrails` /
  `hasOutputGuardrails`). Class names still tell which guardrails a tool has. Rejected: booleans like
  `DefaultToolKey` (safe, but they do not say which guardrails), leaving them out, the objects (today's code). The
  source stays: a small value type with its own `toString`.
- Rejected: the source only, without the guardrails (the same dedup problem for the guardrails); identity equality
  (breaks the released behavior for no gain).
- Code (later): `AiServiceTool.toString()` maps both guardrail lists to `guardrail.getClass().getName()` (a
  stream, one operation per line); `equals` / `hashCode` unchanged. Tests: guardrail cases next to the source case
  in `AiServiceToolSourceTest` (or a new `AiServiceToolTest`): the same guardrail instances are equal with the same
  `hashCode`, different guardrail lists (input, output) are not, a `toBuilder()` copy with guardrails is equal;
  `toString` contains the class names of the guardrails and not their own `toString` (a guardrail whose `toString`
  returns a marker such as `"secret"`). PR description, Compatibility: "`AiServiceTool` `equals` / `hashCode`
  include the tool source and the guardrails, and `toString` the source and the class names of the guardrails; a
  tool rebuilt by hand with `AiServiceTool.builder()` from an MCP tool (instead of `toBuilder()`) is no longer equal
  to it."

### Item 10 (Q1): a subclass's class annotation and inherited tool methods

The class lookup starts at the runtime class, so a subclass's class-level `@ToolInputGuardrails` /
`@ToolOutputGuardrails` also applies to tool methods it only inherits. The tutorial cites Spring's `@Transactional`
and Jakarta's `@RolesAllowed`, but both work the other way for inherited methods (Spring looks at the class that
declares the most specific method; Jakarta Annotations 2.1 §3.1: class-level annotations never affect a member
declared by a superclass). In the tutorial's `TrustedTools extends AuditedTools {}`, `({})` removes the guardrails
from every inherited tool; under the Spring / Jakarta rules it would do nothing.

- **A:** keep the behavior, fix the docs, Javadoc and PR description ("unlike Spring, a subclass's class annotation
  also applies to inherited tool methods"). No code change; a subclass annotation replaces the parent's guardrails on
  every inherited tool.
- **B:** follow Spring and Jakarta: start the class lookup at the class that declares the most specific
  implementation of the tool method, skipping generated proxy classes. The convention the docs cite; a subclass must
  redeclare a method to change its class-level guardrails; the example and a test flip.

Decision: **B: follow Spring and Jakarta. The class lookup starts at the class that declares the most specific
non-proxy implementation of the tool method. The reply gives B as our preference, spells out its drawbacks (mostly
1 and 2 below) so that Dmytro sees the cost, and says that the user can go either way if he prefers A** (user
2026-11-29). Notes:

- Today: `ToolGuardrailChainResolver.annotatedClass(..)` starts at the runtime class, except for a JDK proxy. A
  subclass's class annotation covers every tool it inherits. Pinned by
  `an_empty_class_annotation_on_a_subclass_removes_the_guardrails_of_its_parent` and
  `a_map_tool_gets_the_class_annotations_of_the_runtime_class_of_its_target`. The tutorial (`tool-guardrails.md`,
  "Class hierarchies and overrides") wrongly cites `@Transactional` / `@RolesAllowed` for this rule.
- Why B (the reply's lead argument, security):
  - With A, a subclass can remove guardrails the parent's author put on tools the subclass never touches, and only a
    DEBUG line shows it.
  - With B, removing them takes an override of each tool, which shows up in code review.
  - B's own surprise (a guardrail added on a subclass doesn't reach inherited tools) is a missed addition, not a
    guardrail that the parent counted on disappearing.
  - B makes the class level follow the declaration, like the method level already does (the override chain): "the
    code that declares the tool says which guardrails it has".
  - It is the rule of the conventions the docs cite and most users know (Spring, Jakarta Annotations / EJB).
- Precedents for A, to mention in fairness:
  - LangChain4j's AI service guardrails: `GuardrailServiceBuilder` applies the class-level `@InputGuardrails` of the
    interface given to the builder to every method from `getMethods()`, inherited ones included.
  - CDI interceptor bindings: a class-level binding applies to all business methods, inherited ones included. Only
    seen in snippets of the CDI 1.0 spec and an EJB expert-group thread; check before citing it.
  - Not a precedent: quarkus-langchain4j's own tool guardrails, which the core ones will replace.
- **Drawback 1 (spell out in the reply): core must recognize generated proxies.**
  - A CGLIB, Byte Buddy, ArC (`_Subclass`, `_ClientProxy`), Weld or Micronaut (`$Intercepted`) proxy overrides every
    method, so the most specific implementation is always the proxy's.
  - Proposed detection, one private method, checked by name (no new dependencies):
    - marker interfaces: Spring `org.springframework.aop.SpringProxy`, ArC `io.quarkus.arc.Subclass` /
      `io.quarkus.arc.ClientProxy`, Micronaut `io.micronaut.aop.Intercepted`, Hibernate
      `org.hibernate.proxy.HibernateProxy`, Weld `org.jboss.weld.proxy.WeldConstruct`;
    - Spring's `$$` class-name rule (like `ClassUtils.getUserClass`) for plain CGLIB and Byte Buddy, which have no
      marker.
    - **Check these names against the libraries' current sources before coding.**
  - A proxy the detection misses falls back to A's behavior for that bean. Not a security hole (the walk still reaches
    the user's classes), but the same class can get different guardrails in a unit test and in Spring / Quarkus. That
    only happens in the narrow case of a subclass annotation, an inherited tool and an unrecognized proxy.
  - The list needs maintaining, with a test per known shape.
  - With A, none of this exists: a proxied bean gets the same guardrails as its class.
- **Drawback 2 (spell out in the reply): a subclass annotation silently skips the inherited tools.**
  - `@ToolInputGuardrails(TenantCheck.class) class TenantTools extends BaseTools` does not check BaseTools' tools.
    Someone who expects every tool of `TenantTools` to be checked gets unchecked tools: a fail-open for the
    guardrail they added.
  - Mitigations:
    - document the redeclaration rule prominently: a plain delegating override is enough, since the class lookup
      then starts at the subclass;
    - log, once per tool, when a class between the runtime class and the declaring class carries the annotation (it
      applies to nothing on that tool). Proposed level WARN (usually a mistake), at the cost of one line per inherited
      tool at startup for a team that uses the rule on purpose. DEBUG would match the existing "hides" message but is
      easy to miss. Level: **WARN** (user 2026-11-29).
  - Redeclaring is also the only way, under B, to drop a parent's class guardrails for a subclass.
- Smaller drawbacks:
  - AI service guardrails keep the other rule. Explain it in the docs: an AI service is the one interface you build;
    tools are classes whose code is inherited.
  - A tool whose most specific implementation is an interface default method starts the lookup at that interface, so
    the implementing class's annotation does not apply to it. Document and test it.
  - Churn in this PR (nothing released, so no compatibility issue).
- Code (later):
  - `annotatedClass(..)` finds the declaring class of the most specific non-proxy implementation, reusing
    `sameMethodIn` so generic bridges keep working; the JDK proxy case stays.
  - Tests that flip: the two named above. Tests that stay: `class_annotation_is_found_on_interfaces_and_superclasses`
    and `a_class_annotation_on_a_subclass_hides_the_ones_of_its_parents` (their methods are declared on the annotated
    class).
  - New tests: a subclass annotation does not apply to an inherited tool; a delegating override picks it up; fake
    subclass proxies with each marker interface and with a `$$` name; a default method; the log line.
- Docs (later):
  - the tutorial's "Class hierarchies and overrides" section and the `TrustedTools` example (it becomes overriding
    the tools);
  - the `ToolInputGuardrails` / `ToolOutputGuardrails` and resolver Javadoc;
  - the PR description.
  - Cite Spring / Jakarta correctly ("inherited tools must be redeclared to get a subclass's class annotation").

### Item 11 (Q2): level order of the output guardrails

Output guardrails run in the same level order as input guardrails: builder (global), class, method, `AiServiceTool`.
A global output check (for example prompt injection) sees the raw tool output, and a per-tool rewrite reaches the LLM
without that check. quarkus-mcp-server's `@GlobalGuardrail`, Pydantic AI and LangChain's middleware reverse the order
for results; Google ADK runs its plugins first in both directions.

- **A:** keep global-first for output, and document that builder guardrails never see rewrites made by lower levels.
  A global redactor protects per-tool guardrails that call external services; the last check before the LLM is the
  most specific one.
- **B:** reverse the level order for output only (`AiServiceTool`, method, class, builder), keeping the list order
  within a level and the dedupe at the builder position. The global check sees exactly what the LLM gets; a global
  redactor no longer runs before per-tool output guardrails; docs and tests change.

Decision: **B: reverse the level order for output only (`AiServiceTool`, method, class, builder). The order within a
level stays (including the builder's instances before classes), and a duplicate still runs at the builder position,
now last** (user 2026-11-29). Notes:

- Rejected alternatives: a config switch for the order (a security property shouldn't be a toggle, and it is more
  API); keeping A and adding the raw result to `ToolOutputGuardrailRequest` (later rewrites still go unchecked);
  reversing within each level too (a full onion): guardrails are steps, not around-interceptors, so
  `@ToolOutputGuardrails({A.class, B.class})` running B first would surprise, and it breaks "cheap first" within a
  level.
- Why B (the reply's arguments):
  - The application has the last word on what reaches the LLM. The builder is the application's own; class and method
    annotations can come from a third-party tool library, `AiServiceTool` guardrails from a `ToolProvider`. Under A,
    any of them can add content the application's injection check never sees.
  - The levels nest around the tool, the builder level outermost (the LLM side): first to see the LLM's raw arguments,
    last to see the final result. The usual interceptor model (Servlet filters, Jakarta interceptors; Spring AI
    advisors: first on the request, last on the response) and Dmytro's precedents (quarkus-mcp-server, Pydantic AI,
    LangChain middleware). Our MCP docs already describe `toolWrapper` this way (`mcp.md`, "Guarding MCP tools").
  - A's pro turns around: whichever level runs first protects the later ones. The tutorial's main global example is an
    `InjectionOutputGuardrail`, often an LLM judge or external service; under B a per-tool redactor (the tool author
    knows its output carries account numbers) protects it, under A it can't. B puts redaction with the tool author
    (who knows the data) and the final check with the application (which owns the policy).
- B's costs, to state in the reply:
  - No global redactor before per-tool output guardrails; redeclaring it on a tool doesn't move it earlier (the dedupe
    keeps the builder position). To redact first: put it on the tool level only, or redact in the per-tool guardrail.
  - A global `fatal(..)` on output runs after the per-tool guardrails, so a costly per-tool guardrail still runs
    before the global one can abort.
  - The two directions are no longer symmetric; the docs state both orders.
- Code (later): an output variant of `ToolGuardrailChainResolver.chain(..)` (own levels reversed, global last, the
  dedupe keeping the global position); the shared global-only executor is unaffected.
- Javadoc (later): the resolver class Javadoc, `ToolGuardrailService` (line ~725, "run first"),
  `ToolGuardrailServiceBuilder` (class Javadoc, "run before"), the four `AgentBuilder` tool guardrail setters ("run
  first").
- Docs (later): the tutorial's "Resolution order: the levels add up" (one list per direction) and the "The guardrails
  given to the builder always run first" line in "Failures are error results for the LLM"; the PR description.
- Tests (later): flip `global_guardrail_and_method_annotation_both_run_global_first` and
  `the_same_guardrail_class_at_several_levels_runs_once_in_its_first_position` (`ToolGuardrailResolutionTest`); add
  that a per-tool output rewrite reaches the builder guardrail, that the input order is unchanged, and the
  within-level order for output. Check `ToolGuardrailServiceFrameworkReuseTest` and the agentic tests for output-order
  assertions.

### Item 12 (Q4): the note for object arguments

The note compares top-level arguments only. For a tool that takes one object (`transfer(TransferRequest request)`,
arguments `{"request": {...}}`), a guardrail that adds `tenantId` or a token inside `request` makes the whole new
`request`, with the added value, show up in the note and in chat memory. The docs say added values never do.

- **A:** keep the top-level comparison; the docs and Javadoc say a changed object or list argument is shown whole,
  and the warning covers values added inside an argument. No code change; the leak stays for single-object tools,
  which are common.
- **B:** compare recursively and show only the paths the LLM sent whose values changed (lists compared as a whole).
  Added fields never appear; more code, and a changed list is still shown whole.

Decision: **B, compare recursively** (user 2026-11-29). Notes:

- Not pre-existing: upstream `main` has no rewrite note; this PR added it (fece3c4dc, round 2, at Dmytro's request),
  and nothing is released, so the leak is fixed now rather than documented.
- Format: the same JSON object as today, trimmed to the changed values the LLM sent, nested where they are nested:
  `{"request": {"amount": 1000}}`. At depth 1 it is today's output, so flat tools, the template, the docs example and
  the existing tests stay as they are. Same rule at every depth: unchanged values left out, a removed one as `null`,
  an added one never.
- Same as item 1 at depth: a guardrail that only adds fields inside an object changes nothing the LLM sent, so no
  note. A value the LLM sent that is not an object and that a guardrail turned into one is a changed value, shown
  whole.
- Lists compared as a whole (Dmytro's wording); a changed list is shown whole. The remaining leak is a guardrail that
  adds a field to every element of a list, which is rare.
- Rejected: comparing lists by index (an inserted or removed element makes every later index look changed; a pruned
  list cannot keep positions in JSON); showing the whole changed object minus the added keys (shows unchanged
  siblings, unlike the top-level rule); a guardrail API to mark arguments as hidden (new public API; the docs already
  point secrets to `InvocationParameters`).
- Code (later): the private `ToolGuardrailService.changedArguments(Map, Map)` recurses for maps only: when the LLM's
  value and the executed value are both maps, put the nested result only if it is not empty; otherwise compare with
  `Objects.equals` as today. Its Javadoc says an object argument is compared field by field and a list as a whole.
  Docs: `tool-guardrails.md`, the bullet on what the note shows and the warning ("values a guardrail adds, at any
  depth, never appear in it, except inside a list that changed, which is shown whole"). Tests in
  `ToolArgumentsRewriteNoteTest`: only the changed nested field is shown; a field added inside an object gives no
  note; a removed nested field shows as `null`; a changed list is shown whole.

### Item 13 (Q6): a `ClassMetadataProviderFactory` that searches supertypes

The resolver walks the class hierarchy itself and asks `ClassMetadataProviderFactory` about each class, keeping the
first answer. That is only right if a factory returns annotations declared on that exact class. Spring's
`AnnotationUtils.findAnnotation`, used by the example factory in `integration-tests-class-metadata-provider-spring`,
searches a class's interfaces before its superclass, so with such a factory the documented order changes silently.

- **A:** say in the SPI Javadoc, for the tool guardrail annotations, that a factory returns only an annotation
  declared on the queried class itself (like `getDeclaredAnnotation`); fix the Spring example factory and add a test
  for the order. The documented order holds for every factory; a new rule on a released SPI (new annotation types
  only).
- **B:** leave the SPI as it is. No change; a factory that searches supertypes changes which tool guardrails run.

Decision: **C: a new default method `getDeclaredAnnotation(Class<?>, Class<T>)` on the SPI, for every annotation type; core's hierarchy walk calls only it; the default delegates to `getAnnotation(Class, ..)`. The reply offers making it abstract (forcing implementors to decide) and leaves that break to Dmytro** (user 2026-11-29). Notes:

- Partly pre-existing (the user asked, 2026-11-29):
  - Pre-existing: the SPI has never said whether `getAnnotation(Class, ..)` returns only an annotation declared on
    the class or searches its supertypes, and the two factories on `main` already disagree. The default uses
    `Class.getAnnotation`, which is declared-only here because no guardrail annotation is `@Inherited`. The Spring
    example uses `AnnotationUtils.findAnnotation`, which also searches meta-annotations, interfaces, then superclasses.
    On `main`, `interface Assistant extends BaseAssistant` with `@InputGuardrails` on `BaseAssistant` gets the
    guardrails with the Spring factory and not with the default one.
  - New in this PR: on `main` nothing walks the hierarchy around the factory. `GuardrailServiceBuilder` asks once for
    the AI service class (and once per method) and takes whatever comes back, so there is no core-defined order for a
    factory to break. `ToolGuardrailChainResolver.findClassAnnotation` walks class, superclasses, then interfaces and
    reads each answer as "declared on this class". A searching factory answers the first query (the tool class) with
    an interface's annotation before the superclass is asked, so the documented order changes silently. That is
    Dmytro's point, and the PR introduced it.
- A as Dmytro wrote it rejected (user 2026-11-29): a rule on an existing method that applies only to certain
  annotations makes no sense for an SPI.
- Proposed instead (option C): a new default method whose name carries the contract for every annotation type,
  `ClassMetadataProviderFactory#getDeclaredAnnotation(Class<?>, Class<T>)` ("declared on this class itself, like
  `Class.getDeclaredAnnotation`"). Core's hierarchy walk calls only this method; `getAnnotation(Class, ..)` keeps its
  meaning (whatever the framework considers present) for the AI service lookup, so nothing released changes.
  - Default: delegate to `getAnnotation(Class, ..)`. Existing factories behave the same, and the factory still has
    the final say (task 17 item 7). A factory that searches supertypes overrides it; the Spring example does
    (`clazz.getDeclaredAnnotation`, or `MergedAnnotations` with `SearchStrategy.DIRECT` to keep composed annotations).
  - Rejected defaults: reflection (bypasses a framework factory, contradicts "the factory wins", flips the existing
    factory-returns-empty test); `Optional.empty()` (breaks class-level tool annotations for every existing factory).
  - Rejected: no walk, ask the factory once and let it define the order (the default factory is declared-only, so
    annotations on superclasses and interfaces would stop working; changing it would change AI service behavior).
  - Same pattern as `resolveMethodKey` in PR #7214 (a new default method on this SPI). The method side meets the
    same problem once it goes through the factory (Spring's `findAnnotation(Method, ..)` searches overridden methods),
    so a matching `getDeclaredAnnotation(MethodKey, ..)` belongs with #7214, not here.
- Abstract instead of default (the user asked; the reply offers it, Dmytro decides):
  - For: implementors must decide; the only external one (Quarkus) has to change its factory anyway (#3162).
  - Against: a factory compiled against an older core throws `AbstractMethodError` on the first call, which comes for
    every class of every bound tool, so `AiServices.build()` fails for any app with tools (the app developer sees it,
    not the implementor); revapi `java.method.addedToInterface` on a stable (not `@Experimental`) SPI; a one-line
    override for every factory that already answers per class, where delegating is already right.
  - With the default, prompt implementors instead: an `@implSpec` (delegates; a factory whose `getAnnotation`
    searches supertypes must override), the PR's compatibility summary and `_guardrails-extension-points.mdx`, and an
    item on quarkus-langchain4j#3162.
- Code (later):
  - Core: the method and its Javadoc (`@implSpec`) on `ClassMetadataProviderFactory`; the existing paragraph about
    tool classes points to it. `ToolGuardrailChainResolver.findClassAnnotation` calls it; its Javadoc and the
    tutorial's order text unchanged. `ReflectionBasedClassMetadataProviderFactory` overrides it with
    `clazz.getDeclaredAnnotation` (its `getAnnotation` follows `@Inherited`, so delegating would not keep the
    contract for an `@Inherited` annotation). The SPI's core test covers the default (jacoco gate of
    `dev.langchain4j.spi.classloading`, as for `resolveMethodKey`).
  - `integration-tests-class-metadata-provider-spring`: `SpringClassMetadataProviderFactory` overrides it with
    `clazz.getDeclaredAnnotation` (its `getAnnotation` keeps `AnnotationUtils.findAnnotation`). Not `MergedAnnotations`
    with `SearchStrategy.DIRECT`: composed annotations would then work with this factory and not with the default
    one, the same kind of factory disagreement. `ClassMetadataProviderTests`: a hierarchy (a subclass of an annotated
    superclass that also implements an annotated interface): `getAnnotation` on the subclass finds the interface's
    annotation, `getDeclaredAnnotation` finds none on the subclass and each parent's own. Fix the README's stale link
    (it points to `langchain4j-core/.../classinstance/ClassMetadataProvider.java`; the class is
    `langchain4j/.../classloading/ClassMetadataProvider.java`).
  - `integration-tests-class-metadata-provider` (generic): `GenericClassMetadataProviderFactory` overrides it the same
    way, plus a test; fix the same stale README link.
  - Core order test (langchain4j module): a test factory whose `getAnnotation` searches interfaces before the
    superclass and overrides `getDeclaredAnnotation`; a tool class with both annotated parents gets the superclass's
    guardrails. A second factory that does not override shows the delegating default (the interface's), pinning what
    the `@implSpec` says.
  - Revapi: a default method is not `addedToInterface` (task 12); check that no entry is needed.
- Not reopening: going through the factory for tool classes at all (task 17 item 7, agreed with Dmytro), and the
  known `QuarkusClassMetadataProviderFactory` throw, already recorded on quarkus-langchain4j#3162.
- This PR doesn't touch `integration-tests-class-metadata-provider`. Check what its Spring test asserts before
  changing the example factory.

### Item 14 (Q8): the thread after an async guardrail

When an async tool guardrail's `validateAsync` completes on another thread, the rest of the round runs on that
thread: `afterToolExecution`, listeners, `@CompensateFor` methods, chat memory and the setup of the next model call,
without the invocation's captured context (MDC, tracing, security). The input side already hops back to the tool
executor before the tool runs; async `ToolExecutor`s on `main` behave the same way after the tool.

- **A:** hop back to the tool executor after an async guardrail completed on another thread (one extra dispatch, only
  for those calls), with the captured context restored. Blocking user code never runs on an event loop thread.
- **B:** document which thread the rest of the round runs on. No change; with Netty or Vert.x clients, blocking
  callbacks can run on the event loop.

Decision: **A: hop back to the tool executor when the guarded execution completes on another thread, with the
captured context restored; when the executor rejects the hop, the rest runs on the current thread, without the
context (caller-runs)** (user 2026-11-29). Notes:

- Scope: only the `CompletableFuture` and reactive modes (`ToolRound.executeAsync`); a `TokenStream` and the
  blocking modes use the blocking `validate`.
- Today: `ToolService.startTool` starts every call on the tool executor (already `CapturedContextSupport.restoringIn`,
  in `startTools` and in `AiServiceStreamingEventPublisher`), and `ToolRound.executeAsync` starts the tool through
  `startOn(executor, ..)` when an input guardrail completed on another thread. Nothing hops after the guardrails: the
  `afterToolExecution` callback (the `handle` in `internalExecuteToolAsync`), then `completeAsync` →
  `afterToolsExecuted` (`ToolExecutedEvent` listeners, the rollback and `@CompensateFor`, the setup of the next model
  call) run on the thread that completed the guardrail future. Two cases: an async output guardrail, and an async
  input guardrail that rejects the call non-fatally (no tool runs, so nothing hops at all). Without an async
  guardrail, a `@Tool` completes on the executor thread, so all of that runs there with the context.
- B's downside is smaller than the question suggests: chat memory goes through `addAsync` in this mode; on `main`
  the model-answer continuation and the continuation after the AI service async guardrails already run on the I/O
  thread (`non-blocking.md`: "Work that LangChain4j does not offload … runs on whichever thread is current"), and
  `tools.md` already says compensating actions do not get the captured context.
- Why A (lead of the reply): guardrails are a black box. Adding an async guardrail (a moderation call over HTTP, an
  MCP-backed check) must not move the application's listeners, `afterToolExecution` callbacks and compensating
  actions onto an HTTP client thread and drop their MDC / tracing context; with B the docs would have to explain
  guardrail mechanics to users who wrote none. Symmetric with the input-side hop this PR already has. Unchanged from
  `main`: an async `ToolExecutor` keeps its thread (the tool chose it), and the model-answer continuation is
  untouched. The rule becomes "a guardrail never decides which thread your code runs on".
- Cost: one dispatch, only when a guardrail really completes on another thread; most guardrails return
  `completedFuture(validate(..))` and never trigger it.
- Rejected hop (bounded queue, shutdown): caller-runs, like `ThreadPoolExecutor.CallerRunsPolicy`: the tool has
  already run, only the continuation moves. Failing the call (as `startOn` does for a tool that has not started)
  was rejected: it would roll back a call whose tool succeeded over a dispatch problem.
- Code (later):
  - `ToolRound.executeAsync`: record the thread the result of the tool completed on (for a call without a tool, the
    starting thread while starting); hop the guarded execution to `executor` when it completes on neither. Cancellation
    propagates through the hop (`propagateCancellation`); `cancelUnlessToolRuns` is unchanged (the result of the tool
    is recorded before the output guardrails). A `RejectedExecutionException` (restore the interrupt flag as in
    `startOn`) completes inline.
  - Tests (pattern of `AiServicesContextPropagationTest`, an `ExecutorProvider` with `captureContext()`): an output
    guardrail whose `validateAsync` completes on its own named thread: `afterToolExecution`, the `ToolExecutedEvent`
    listener and the rollback run on a tool executor thread with the captured value; the same for an async input
    guardrail that rejects the call; a guardrail that completes synchronously adds no dispatch; a rejecting executor
    for the hop completes the call on the guardrail's thread.
  - Docs: the "Non-blocking and reactive modes" section of `tool-guardrails.md` (the rest of the round runs on the tool
    executor, unless the tool itself is asynchronous), and the "Work that LangChain4j does not offload" note of
    `non-blocking.md`.

### Item 15 (Q9): the note for a result without text

A result without text gets no note and a WARN once per tool, because a second content breaks the OpenAI Chat
Completions mapper. The single-text mappers (OpenAI Chat Completions, Mistral, Ollama) already reject image-only tool
results, while the Anthropic and Gemini mappers accept an extra text content.

- **A:** keep it (no note, WARN). No risk for integrations that were not checked (Bedrock, Azure, watsonx, others);
  the LLM is not told.
- **B:** add the note as its own text content when the result has no text. The LLM is told; an integration that
  accepts an image-only result but not image plus text would start failing.

Decision: **B: the note as its own `TextContent`, first (in front of the other contents), when the result has no
text; the WARN goes away** (user 2026-11-29). Notes:

- Not pre-existing: the note is this PR's (fece3c4dc, round 2), nothing released.
- B's con checked against every in-repo mapper (lead of the reply, as a table): none accepts an image-only tool result
  but rejects image plus one text.
  - Single text only (`hasSingleText()` check, `UnsupportedFeatureException` either way): OpenAI Chat Completions,
    OpenAI Official, Azure OpenAI, Mistral, Ollama, watsonx, Vertex AI Gemini, Vertex AI Anthropic, Jlama, Workers AI.
    JitLLM calls `toolResult.text()`, which throws `IllegalStateException` either way. They already reject the
    image-only result, so the extra text changes nothing for them.
  - Several contents accepted, image-only and image + text alike: Anthropic, Bedrock, OpenAI Responses (a block per
    content); Google AI Gemini and Google GenAI (the text into the `functionResponse`, the image as its own part).
  - What remains: integrations outside this repo (langchain4j-community, the Quarkus extension's own providers),
    where a mapper that loops over the contents but cannot take a `TextContent` would be odd.
- Why B: guardrails are a black box; an image-only tool (a receipt scanner whose arguments a guardrail capped) should
  not be the one case where the LLM is not told.
- Position: first, like the default template (note, then result); the Gemini mappers move the text into the function
  response anyway.
- Text: the template filled with `{{result}}` as `""`, then `strip()`ped (the default template would leave a trailing
  `\n`, a custom one starting with `{{result}}` a leading one).
- Rejected: a model capability flag for multi-content tool results (new public API on every model; core has no such
  signal); the note as a message of its own after the result (breaks the call/result adjacency several providers
  enforce).
- Bears on item 17: the rule a framework copies becomes "the first text content, or a new text content first when
  there is none".
- Code (later):
  - `ToolService.withTextForLlm`: when there is no text content and the note is not empty, prepend
    `TextContent.from(textForLlm.apply("").strip())`; remove the WARN and the `toolsWithoutTextForTheNote` set; update
    its Javadoc and that of `toResultMessage`.
  - Tests: `ToolArgumentsRewriteNoteTest` (the image-only test, around line 248) expects `[TextContent(note),
    ImageContent]`, the note without a trailing newline; `ToolArgumentsRewriteNoteWarningTest` removed (or turned into
    "no WARN", whichever leaves the class meaningful); a custom template starting with `{{result}}` gives no leading
    whitespace.
  - Docs: `tool-guardrails.md` (the bullet at "The note is in the **text** of the result"): a result without text gets
    the note as its own text content, in front of the other contents; no WARN. Check `GuardedToolExecution` /
    `ToolGuardrailService` Javadoc and `_guardrails-extension-points.mdx` for the old rule.

### Item 16 (Q12): tool guardrail annotations on an AI service interface

`@ToolInputGuardrails` / `@ToolOutputGuardrails` can be put on an AI service interface (`@Target` allows it), but
there they guard nothing unless the interface is itself used as a tool, and nothing is logged. Spring Boot
`@AiService` users have no builder, so the interface is where they will try.

- **A:** log a WARN once at `build()` when the AI service class or one of its methods carries them. The silent no-op
  becomes visible; one more log line.
- **B:** docs and Javadoc only. No new log line; it stays silent.

Decision: **A, narrowed: log a WARN only where the annotation cannot reach any tool through `@Tool`, once per AI
service class, in one line listing every such place. The reply explains why it is narrower than his wording, and
offers option C below (a meaning for the annotation on an AI service) as a possible follow-up, not in this PR** (user
2026-11-29). Notes:

- Today:
  - The tutorial already says it (`tool-guardrails.md`, the note at the end of "Annotations": on an AI Service
    interface or its methods they do not guard the tools of that AI Service), so B is already done; nothing is logged.
  - The annotations do work on an AI service in one documented case, "AI services as tools for other AI services"
    (`tools.md`): `MedicalExpert` with a `@Tool` method passed to `RouterAgent`'s `tools(..)`. `findTools` scans the
    JDK proxy, and `annotatedClass(..)` uses the declaring interface for a JDK proxy, so the interface's class
    annotation guards that tool. This is the Javadoc's "each annotation keeps its own meaning".
  - A rarer second case: a map tool built as `new DefaultToolExecutor(proxy, method)` gets the class annotations even
    for a method without `@Tool` (pinned by `a_map_tool_gets_the_class_annotations_of_the_runtime_class_of_its_target`).
  - Who hits it: Spring Boot `@AiService` users (Dmytro's point) and declarative agents of `langchain4j-agentic`
    (no builder in user code). Both go through `AiServices.build()` (`AgentBuilder` calls it), so the WARN reaches
    them.
- Why narrowed (the reply's argument): A as written ("the AI service class or one of its methods carries them") warns
  on the documented AI-service-as-tool pattern, where the annotation works: a false positive in a pattern the docs
  teach. Why A at all: a security annotation that a Spring Boot user puts on the interface and believes active is a
  fail-open, the same argument as item 10; the docs note alone is not read by that user.
- The narrowed rule:
  - a class annotation (on the AI service interface, found the way the resolver walks: the interface, then its
    superinterfaces) when no method of the interface (`getMethods()`, `Object` excluded) has `@Tool` in its override
    chain;
  - a method annotation on a method without `@Tool` in its override chain.
  - Read the annotations with the resolver's own lookup (the `ClassMetadataProviderFactory`, through the item 13
    `getDeclaredAnnotation`, for the class; reflection for the methods), so the WARN agrees with what resolution
    would do.
  - The map-tool case can still trigger it: harmless; the wording covers it ("unless a method of this interface is
    used as a tool").
  - Once per AI service class per JVM (a `ClassValue`, so no class leak on redeploy), not once per `build()`: some
    apps build a service per request. One line listing every place (class and methods).
  - Message (draft): the AI service carries `@ToolInputGuardrails` / `@ToolOutputGuardrails` on (places); these
    guard only tools, not the tools this AI service calls, unless a method of this interface is used as a tool; put
    them on the tool classes or methods, on the `AiServiceTool`, or on the `AiServices` / `AgentBuilder` builder.
- Rejected:
  - D, fail `build()` with an `IllegalConfigurationException` (like `@Moderate` without a moderation model): fails
    closed, but breaks the legitimate map-tool case. `@Moderate` throws for a setup that can never work; this one
    almost never does.
  - B alone: stays a silent fail-open.
- Offered for later (option C, in the reply): give the annotation a meaning on an AI service, "guard every tool this
  AI service calls" (the builder level, declaratively), which is what Spring Boot and declarative agent users want.
  It clashes with the AI-service-as-tool meaning on the same interface (a class annotation on `MedicalExpert` would
  mean both "guards `MedicalExpert` as a tool" and "guards the tools `MedicalExpert` calls"), so it needs its own
  annotation or attribute: new API, a follow-up if users ask, not this PR.
- Code (later):
  - Where: next to `AiServiceValidation.validate` (called by `build()`), or a small package-private class like
    `ToolErrorHandlingNotice`, with its own logger.
  - Reuse the `@Tool` override-chain helper (`getAnnotatedMethod`) and the resolver's class walk; no new public API.
  - Tests (log capture, like `ToolErrorHandlingNoticeLoggingTest`): class annotation on an interface without `@Tool`
    warns; on an AI service used as a tool (a `@Tool` method) does not; method annotation on a non-`@Tool` method
    warns, on a `@Tool` method does not; a superinterface's class annotation; logged once for two `build()` calls of
    the same class; one line for several places; nothing logged without annotations.
- Docs (later): the tutorial note at the end of "Annotations" mentions the WARN; the `ToolInputGuardrails` /
  `ToolOutputGuardrails` Javadoc says the same in one sentence; the PR description.

### Item 17 (Q7): a helper for frameworks with their own tool loop

A framework that runs its own tool loop only has `GuardedToolExecution.resultTextForLlm(String)` to apply the note.
Where the note goes (the first text content, the rolled-back text, not the events) is private `ToolService` code, and
a service that overrides `executeGuardrails` cannot set the note on the builder.

- **A:** add a public helper now (for example `resultContentsForLlm(List<Content>)` on `GuardedToolExecution`) and
  make the note settable on the builder. Frameworks do not copy LangChain4j internals; new public API before anyone
  uses it.
- **B:** document the rules now (the extension points page and the `executeGuardrails` Javadoc), and add the helper
  when the Quarkus extension adopts the core tool guardrails
  ([quarkiverse/quarkus-langchain4j#3162](https://github.com/quarkiverse/quarkus-langchain4j/issues/3162)). No API
  until it is needed, and adding it later is not breaking; until then a framework copies a few lines.

Decision: **A, reshaped: `List<Content> resultContentsForLlm(List<Content> contents)` replaces
`resultTextForLlm(String)` and is the only implementation of the rule (core's `ToolService` calls it too); instead of a
public note setter, a `default Builder toBuilder()` that keeps the note** (user 2026-11-29). Notes:

- Today: `ToolRound` is `@Internal`, so a framework's loop has only `ToolGuardrailService` and
  `resultTextForLlm(String)`; the rule is in private `ToolService.withTextForLlm`, and the tutorial recipe
  (`tool-guardrails.md`, "Running the tool guardrails in your own tool loop", `contentsForLlm`) copies it.
- Why A (the reply's argument, the black-box rule): after item 15 the rule has branches (the first text content, or
  a new stripped text content first when there is none), and the only public way to know whether there is a note is
  `resultTextForLlm("")` being non-empty, a hack every framework would copy. A copy freezes the rule: if core changes
  it, every copy diverges silently. The consumer is known (Quarkus, quarkiverse/quarkus-langchain4j#3162), not
  hypothetical; with B it copies now and switches later. `@Experimental` lowers the cost of API before use.
- Evidence that copies drift: the recipe's `ToolExecutionResultMessage` leaves out
  `.attributes(execution.result().attributes())`, which `ToolService.toResultMessage` copies. Fixed with this item
  regardless.
- The method: Dmytro's name and signature. One method for both uses: the result
  (`resultContentsForLlm(execution.result().resultContents())`) and a rollback
  (`resultContentsForLlm(List.of(TextContent.from(text)))`). `resultTextForLlm(String)` goes away (not released, no
  break): two methods would have to agree. Events keep getting `request()` / `result()` without the note, unchanged.
- Why not a public note setter (his second half): `argumentsRewriteNote(template, changedArguments)` needs the
  changed-arguments JSON, item 12's recursive trimmed diff, which is private; an override that builds its execution
  from scratch would have to reimplement it (mechanics leak again). The realistic override decorates: it calls
  `ToolGuardrailService.super.executeGuardrails(..)` (or a delegate) and adjusts the execution; `toBuilder()` carries
  the note across. It is also the builder convention (`builder()` + `toBuilder()`). The setter stays package-private
  (it takes the `PromptTemplate` from item 2).
- `toBuilder()` with a different `request(..)`: the note is kept as is; the Javadoc says it describes what the input
  guardrails changed in the call of the LLM.
- Rejected: `resultMessageForLlm()` building the whole `ToolExecutionResultMessage` (message assembly is not a
  guardrail mechanic, and a rollback would need a second variant); B (a framework copies the rule).
- Code (later):
  - `GuardedToolExecution`: `resultContentsForLlm(List<Content>)` (Javadoc: the contents the LLM gets for contents of
    a result of this call: as is, or with the note in the first text content, or the note as a text content of its
    own, first, when there is none; apply it to the result and to the text that replaces it on a rollback);
    `default Builder toBuilder()` and the private `Builder(GuardedToolExecution)` constructor copying request, result,
    failed stage and note; drop `resultTextForLlm(String)`.
  - `DefaultGuardedToolExecution`: the item 15 rule moves here from `ToolService.withTextForLlm` (first text content,
    or `TextContent.from(note-filled-with-"".strip())` prepended; contents unchanged without a note).
  - `ToolService`: `toResultMessage(ToolRoundCall)` and `rolledBackResultMessage` call it; `withTextForLlm` goes
    away; `CompensableToolExecution.resultTextForLlm` becomes a `UnaryOperator<List<Content>>` (or holds the
    `GuardedToolExecution`); `ToolRoundCall` delegates.
  - `ToolGuardrailService.withArgumentsRewriteNote` can use `execution.toBuilder()`.
  - Tests: `ToolGuardrailServiceFrameworkReuseTest` (contents with a note, without a note, image-only, a rollback
    text, disabled note; `toBuilder()` keeps the note, `equals` of a copy); `ToolArgumentsRewriteNoteTest` keeps
    covering the core loop.
  - Docs: the recipe in `tool-guardrails.md` becomes one call (and gets `attributes`), `_guardrails-extension-points.mdx`
    (the "passes the text of its first text content" sentence), the `executeGuardrails` Javadoc ("One thing is left
    to the caller"), `toolInputGuardrailsConfig()` Javadoc, the PR description.

### Item 18 (A5): `ToolRound` to `ToolExecutionRound`

Rename `ToolRound` to `ToolExecutionRound`, to match the `ToolExecution*` names. Discussed last: the rename touches
the files that the other items change.

Decision: **A: rename the whole family, last, in a commit of its own** (user 2026-11-29). Notes:

- Free to rename: `ToolRound` is new in this PR (unreleased) and `@Internal`; it is `public` only for the
  `dev.langchain4j.service` streaming classes. The docs never name it; the PR description does (about 6 times).
- Why: the `service.tool` package already has `ToolExecution`, `ToolExecutionResult`, `ToolExecutionErrorHandler`
  (and `ToolExecutionRequest`); the class Javadoc already says "One round of tool execution".
- Rejected: B (rename only `ToolRound`: `ToolRoundCall` / `DefaultToolRoundOutcome` keep the old prefix, two names for
  one idea); C (`ToolCallingRound`, after `maxToolCallingRoundTrips`: he asked for the `ToolExecution*` family, and an
  internal type's name is not worth a debate).
- The reply (one line): yes, renamed with its companions (`ToolExecutionRoundCall`,
  `DefaultToolExecutionRoundOutcome`, the tests), in a commit of its own.
- Code (later, after the code of items 1-17, IntelliJ rename refactoring):
  - `ToolRound` -> `ToolExecutionRound` (its nested `Outcome` keeps its name), `ToolRoundCall` ->
    `ToolExecutionRoundCall`, `DefaultToolRoundOutcome` -> `DefaultToolExecutionRoundOutcome`.
  - Tests: `ToolRoundAsyncFailuresTest` -> `ToolExecutionRoundAsyncFailuresTest`,
    `ToolRoundExecutorHopCancellationTest` -> `ToolExecutionRoundExecutorHopCancellationTest`, the IT class
    `ToolGuardrailToolRoundTests` -> `ToolGuardrailToolExecutionRoundTests`.
  - Kept: `startRound(..)` and the other `*Round*` methods and locals ("round" as a word), `main`'s
    `withToolRoundCompletionGate` test helper, `InflightRound` / `maxToolCallingRoundTrips`.
  - Javadoc and comments that name the type (`{@link ToolRound...}`), the PR description. The older `.plans` task
    files stay as they are (history).
