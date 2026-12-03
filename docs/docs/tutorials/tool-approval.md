---
sidebar_position: 12.6
toc_max_heading_level: 4
---

# Tool Approval

:::note
Tool approval is an experimental feature. Its API and behavior might change in future versions.
:::

:::caution
In a Quarkus application, the builder methods and annotations described on this page are not applied yet: when the
Quarkus LangChain4j extension is present, it builds the AI Services with its own tool loop, which does not suspend for
approval. Calls of tools marked with `@Tool(requiresApproval = true)` then run **without approval**. Do not rely on
`@Tool(requiresApproval = true)` or a `ToolCallPolicy` there yet.
:::

With [tools](/tutorials/tools), the LLM decides which tools to call and with which arguments. Some calls are
harmless (looking up the weather), others are not (transferring money, deleting files, sending emails). Tool approval
lets your application decide, before a call runs, whether it may run, must not run, or must first be approved, for
example by the user:

- **Mark the tools** whose calls must be approved: `@Tool(requiresApproval = true)`.
- Or configure a [**tool call policy**](#tool-call-policies) that decides for each call, for example by tool name,
  by argument, by how often a tool was called, or with a [model](#letting-a-model-decide).

When a call must be approved, the [AI Service](/tutorials/ai-services) does not run any call of that LLM response.
It **suspends**: the invocation ends and returns a `ToolApprovalRequest` with the calls to approve. Your application
shows them to the user (or decides itself), then **resumes** the invocation with the answers. The approved calls run,
the rejected ones do not, and the conversation continues as if it had never stopped.

This is not the suspension of [agentic systems](/tutorials/agents#agenticscope-and-agentic-systems-recoverability),
where a human-in-the-loop step returns a `SuspendedResponse` to wait for any input at a step of a workflow. Tool
approval suspends one AI Service invocation so that the tool calls of an LLM response can be approved or rejected.

## Getting started

Mark the tools that need an approval:

```java
class BankTools {

    @Tool("Returns the balance of the account")
    String getBalance() {
        return "1,250 EUR";
    }

    @Tool(description = "Transfers money to another account", requiresApproval = true)
    String transferMoney(@P(name = "recipient", value = "the recipient") String recipient,
                         @P(name = "amount", value = "the amount in EUR") int amount) {
        // ...
        return "Transferred " + amount + " EUR to " + recipient;
    }
}
```

Declare the AI Service with two methods: the usual one, and a **resume method** that takes a
`ToolApprovalResponse`. Both return a `Result`, which can carry a suspension:

```java
interface Assistant {

    Result<String> chat(String userMessage);

    Result<String> resume(ToolApprovalResponse response);
}
```

Build it with a [chat memory](/tutorials/chat-memory), which keeps the suspended LLM response until the invocation
resumes:

```java
Assistant assistant = AiServices.builder(Assistant.class)
        .chatModel(chatModel)
        .chatMemory(MessageWindowChatMemory.withMaxMessages(20))
        .tools(new BankTools())
        .build();
```

Then check every result for a suspension:

```java
Result<String> result = assistant.chat("Send 50 EUR to Bob");

while (result.toolApprovalRequest() != null) {
    ToolApprovalRequest request = result.toolApprovalRequest();

    ToolApprovalResponse response = request.decide(call -> {
        boolean approved = askTheUser("Run " + call.toolName() + " with " + call.arguments() + "?");
        return approved
                ? ToolApprovalDecision.approve()
                : ToolApprovalDecision.reject("The user did not approve this transfer.");
    });

    result = assistant.resume(response);
}

System.out.println(result.content());
```

`askTheUser(...)` stands for your own user interface. A rejected call does not run: the LLM gets the text you gave
as the result of the call, and can tell the user, try something else, or ask a question. A resumed invocation can
suspend again, if the LLM calls another tool that must be approved, hence the loop.

## How a suspension works

When the LLM responds with tool calls, the AI Service decides about **all calls of that response at once**, before
any of them runs:

1. The [tool input guardrails](/tutorials/tool-guardrails) run for each call. A call they block is not asked about.
2. The tool call policy decides about each remaining call (see [below](#tool-call-policies)). Calls of tools marked
   with `requiresApproval = true` must be approved, unless the policy denies them. Calls of a
   [tool search](/tutorials/tools#tool-search)'s own search tool are not decided; the tools it finds are.
3. If you set a [tool call approver](#tool-call-approvers), it approves or rejects the calls that must be approved on
   behalf of a person, or leaves them to a person.
4. If no call waits for a person, the calls run as usual. Otherwise, the invocation suspends: **no call of the response
   runs**, not even the ones that need no approval, so the user can see and judge the whole plan.

On a suspension, the result has:

- `toolApprovalRequest()`: the request. `toolCalls()` lists every call of the LLM response, each with an
  `outcome()`: `ALLOWED` (by the policy) or `APPROVED` (by the approver; both run on resume), `DENIED` (by the policy)
  or `REJECTED` (by the approver; both do not run, `resultText()` says why), `BLOCKED_BY_GUARDRAIL`, or
  `APPROVAL_REQUIRED` (with an optional `approvalReason()` to show to the user). `toolCallsToApprove()` lists only the
  calls that wait for an answer. Each call also has `toolName()`, `arguments()` (the arguments as a JSON string, the
  ones the call will run with) and `argumentsAsMap()` (the same arguments parsed into a read-only map; it throws a
  `ToolArgumentsException` if the LLM wrote arguments that are not a JSON object).
- `content()` and `finalResponse()`: `null`, since there is no answer yet. `intermediateResponses()` ends with the
  LLM response that holds the calls.

To answer, create a `ToolApprovalResponse` from the request with `decide(...)` (one decision per call),
`approveAll()` or `rejectAll(resultText)`, and pass it to the resume method. On resume, the approved and allowed calls
run with the arguments the input guardrails left them (the guardrails do not run again), and the tool-calling loop
continues: the LLM gets the results, and may answer, call more tools, or suspend again.

### The suspended state is kept in the chat memory

The AI Service stores the suspended LLM response in the chat memory, with the `ToolApprovalRequest` as an attribute of
that `AiMessage`. This is why a chat memory is required, and why the answer can come much later: with a
[persistent chat memory store](/tutorials/chat-memory#persistence), the user can approve a call after a restart of the
application, from another instance of the AI Service. If you also need the request itself until then (for example to
show it in a web page), store it as a string:

```java
String json = request.toJson();

// later, maybe in another process
ToolApprovalRequest restored = ToolApprovalRequest.fromJson(json);
Result<String> result = assistant.resume(restored.approveAll());
```

When the invocation resumes, the AI Service checks the response against the suspended LLM response in the chat memory,
so a request that was changed, already answered, or belongs to another suspension or conversation fails with a
`ToolApprovalStateException`. Each suspension is unique, even with the same calls. When a resume starts, the suspension is
removed from the chat memory before any call runs: a suspended round can be resumed only once, also when the first resume
fails or the application stops during it. Two resumes of the same suspension at the same time (a double click on
"Approve" sends two) are told apart within one JVM, whichever AI Service or memory id they use: the second one fails.
With several instances of your application sharing a chat memory store, make sure the resumes of one conversation go
to one instance at a time, for example with sticky sessions or a lock in your application.

If a resume fails or is cancelled before the results of the suspended calls are stored (for example because a tool
failed and your `ToolExecutionErrorHandler` rethrows, or the client went away), each call without a result gets "The
call was not completed: the invocation failed or was cancelled" as its result in the chat memory, so that the
conversation can go on with a new message. If the application stops during the resume, the calls stay without results:
remove the LLM response with the calls from the chat memory, as shown below.

What was decided is what runs, also when your application changed in the meantime, for example after a deploy:

- A call that waited for approval and that you approve runs only with a tool from the same source as when the
  invocation was suspended. If its tool now comes from another source (for example another MCP server under the same name),
  or did not exist then, the resume fails with a `ToolApprovalStateException` before anything runs. Its
  `toolApprovalRequest()` holds the suspended calls: reject that call instead.
- A call that the policy allowed or approved does not run when its tool changed since: it requires approval now, comes
  from another source, or is gone. The LLM gets "The tool was not called: it changed since the call was decided" as
  its result, a `ToolCallDecidedEvent` with the outcome `DENIED`, decided by the `POLICY`, reports it, and the resume
  goes on with the other calls.

MCP servers are told apart by the keys that you set on their clients, for example with
`DefaultMcpClient.builder().key("github")` (see [MCP](/tutorials/mcp#guarding-mcp-tools)). A client without such a key
gets a random one that changes at every start, so the AI Service does not use it: the tools of that client count as
tools of an MCP server, without telling which one. A resume after a restart then still works, but a tool that moved to
another MCP server without a key is not noticed. Set a stable key on each MCP client to tell the servers apart.

If the AI Service no longer has the method that suspended (for example after a deploy that renamed it), the resume method
takes its place: its return type, response format and output guardrails apply.

While calls wait for approval, the conversation cannot go on: a new user message to the same chat memory fails with a
`ToolApprovalStateException`. Its `toolApprovalRequest()` holds the suspended calls, so you can still answer them, for
example to drop the suspension when the user moved on:

```java
Result<String> result;
try {
    result = assistant.chat(userMessage);
} catch (ToolApprovalStateException e) {
    if (e.toolApprovalRequest() == null) {
        throw e;
    }
    result = assistant.resume(e.toolApprovalRequest().rejectAll("The user sent a new message instead."));
    if (result.toolApprovalRequest() == null) {
        result = assistant.chat(userMessage);
    }
}
```

The LLM gets the rejection as the result of the calls that wait for approval; the calls of the suspended round that need
no approval still run. Then the user's new message is sent.

When `toolApprovalRequest()` of the exception is `null`, the suspended calls cannot be resumed at all, for example
because the chat memory was changed. To go on with the conversation, remove the suspended LLM response (the last message)
from the chat memory, for example through [`ChatMemoryAccess`](/tutorials/ai-services#chat-memory):

```java
interface Assistant extends ChatMemoryAccess {
    // ...
}

ChatMemory chatMemory = assistant.getChatMemory(memoryId);
List<ChatMessage> messages = new ArrayList<>(chatMemory.messages());
messages.remove(messages.size() - 1); // the suspended LLM response
chatMemory.set(messages);
```

### The resume method

A resume method is a method of the same AI Service interface that takes a `ToolApprovalResponse`. An AI Service whose
invocations can suspend must have one: building it fails otherwise. Besides the response, a resume method can only take a
`@MemoryId`, `InvocationParameters` and `ChatRequestParameters`:

```java
interface Assistant {

    Result<String> chat(@MemoryId String userId, @UserMessage String message, InvocationParameters parameters);

    Result<String> resume(@MemoryId String userId, ToolApprovalResponse response, InvocationParameters parameters);
}
```

- With several users or conversations, pass the same memory id as in the suspended invocation.
- `InvocationParameters` and `ChatRequestParameters` are not stored with the suspended state: pass them again on resume,
  for example a fresh access token for the tools, or the same model parameters as the suspended invocation.

A resume method returns the same content type as the method that suspended (`String` for `Result<String>` and for
`TokenStream`), in any mode: for example, a streaming invocation can be resumed by a method returning `Result<String>`
(the AI Service then needs a chat model too, not only a streaming chat model).
The content type, the response format and the output guardrails come from the method that suspended.

## Tool call policies

A `ToolCallPolicy` decides, for the calls of one LLM response, which calls run, which do not, and which must be
approved. Configure one with `toolCallPolicy(...)`:

```java
Assistant assistant = AiServices.builder(Assistant.class)
        .chatModel(chatModel)
        .chatMemory(MessageWindowChatMemory.withMaxMessages(20))
        .tools(new BankTools())
        .toolCallPolicy(ToolCallPolicy.requireApprovalFor("transferMoney"))
        .build();
```

For each call, a policy returns one of three `ToolCallPolicyDecision`s:

| Decision | Effect |
|---|---|
| `allow()` | The call runs, unless its tool is marked with `requiresApproval = true`: such a call still must be approved. |
| `deny(resultText)` | The call does not run. The LLM gets `resultText` as its result. |
| `requireApproval()`, `requireApproval(reason)` | The call must be approved; the reason is shown with it. |

A policy never approves a call. A call that must be approved goes to the [tool call approver](#tool-call-approvers),
if you configured one, and then to your application. Without a policy, an approver and marked tools, AI Services work
as before.

Policies name tools by the name the LLM sees: the `name` of `@Tool`, or the method name when it has none. Names are
matched exactly, and a name without a tool has no effect, so check them when you rename a tool.

### Built-in policies

| Policy | What it does |
|---|---|
| `ToolCallPolicy.requireApprovalFor("a", "b")` | Calls of the named tools must be approved; others are allowed. |
| `ToolCallPolicy.requireApprovalForAll()` | Every call must be approved. |
| `ToolCallPolicy.limitCalls("searchWeb", 3)` | The LLM can call `searchWeb` at most 3 times per user message; calls over the limit are denied with a text that names the limit (or your own text: `limitCalls(name, max, resultText)`). It also counts the calls that a small memory window no longer holds, except calls the window dropped before a suspension, which a resume no longer knows. A call limit never requires approval, so an AI Service whose only policy is a call limit needs no resume method. |
| `ToolCallPolicy.forEachCall((call, request) -> ...)` | Your own decision for each call (see [below](#your-own-policy)). |
| `ToolCallPolicy.strictest(p1, p2, ...)` | Combines policies: for each call, the strictest decision wins (deny, then require approval, then allow). |
| `McpToolCallPolicy.requireApprovalForSideEffects()` | For [MCP](/tutorials/mcp#approving-mcp-tool-calls) tools: calls must be approved unless the MCP server marks the tool as read-only, or as a tool that only adds data and does not interact with external entities (so sending an email must be approved, while a read-only tool such as a web search runs). Use it only with MCP servers you trust: the hints come from the server. Other tools are allowed. |

For example, to ask before transfers and allow at most 5 web searches per question:

```java
ToolCallPolicy policy = ToolCallPolicy.strictest(
        ToolCallPolicy.requireApprovalFor("transferMoney"),
        ToolCallPolicy.limitCalls("searchWeb", 5));
```

### Your own policy

The simplest way to write your own policy is to decide each call on its own with `ToolCallPolicy.forEachCall(...)`:

```java
ToolCallPolicy policy = ToolCallPolicy.forEachCall((call, request) ->
        call.toolName().equals("transferMoney") && amountOf(call) > 1_000
                ? ToolCallPolicyDecision.requireApproval("Large transfer")
                : ToolCallPolicyDecision.allow());
```

The `call` is a `RequestedToolCall`: a call the LLM requested in its response, before any decision about it. It has
`toolName()`, `arguments()` (the arguments as a JSON string), `argumentsAsMap()` (the same arguments parsed into a
read-only map) and `tool()` (the tool, or `null` when the LLM made up a tool name). `amountOf(call)` stands for your
own code that reads the amount from `call.argumentsAsMap()`. Never search the JSON string, and require approval when
the amount cannot be read: `argumentsAsMap()` throws a `ToolArgumentsException` when the LLM wrote arguments that are
not a JSON object. A tool input guardrail is the place to validate or rewrite one
call; a policy decides what may run, also by looking at several calls or at the conversation.

The second argument is the `ToolCallPolicyRequest` of the whole LLM response: the calls (`toolCalls()`),
the tools (`toolByName(name)`), the LLM response (`aiMessage()`), the conversation before it (`messages()`) and the
context of the invocation (`invocationContext()`, with the memory id and the `InvocationParameters`). Use the
invocation parameters to decide by user, for example to let only administrators delete accounts:

```java
ToolCallPolicy policy = ToolCallPolicy.forEachCall((call, request) ->
        call.toolName().equals("deleteAccount")
                && !"admin".equals(request.invocationContext().invocationParameters().get("role"))
                ? ToolCallPolicyDecision.deny("Only administrators can delete accounts.")
                : ToolCallPolicyDecision.allow());
```

A policy that hands only some of the calls to another policy builds a smaller request from the one it got:
`request.toBuilder().toolExecutionRequests(someCalls).build()`, where `someCalls` are the `toolExecutionRequest()` of
each call it hands on. The copy keeps what AI Services add for the policies
that ask a model (see below).

To decide about the calls together, implement `ToolCallPolicy` itself: `decide(request)` returns one decision per call,
in the same order, as a `ToolCallPolicyResult`. If a policy throws, returns `null`, or returns a different number of
decisions than there are calls, no call of the response runs and the invocation fails; the LLM response with the calls
is not stored in the chat memory, so that a new message can follow. A policy that never requires
approval (it only allows or denies calls) can say so by returning `false` from `canRequireApproval()`: the AI
Service then does not need what a suspension needs, such as a resume method.

For audits, a decision can carry attributes, which the `ToolCallDecidedEvent` of the call reports (see
[Observability](#observability)):

```java
ToolCallPolicyDecision.deny("Only administrators can delete accounts.").withAttributes(Map.of("rule", "admins only"));
```

### Tool call approvers

A `ToolCallApprover` approves or rejects, on behalf of a person, the calls that must be approved, before the AI
Service suspends for them. It gets only these calls: the calls the policy requires approval for, and the calls of
marked tools. To let it decide every call, set `ToolCallPolicy.requireApprovalForAll()` as the policy. An approver
that no call can ever reach (no policy that can require approval, no marked tool, and no tool provider) fails the
build of the AI Service. For each call, it returns one of three `ToolCallApproverDecision`s:

| Decision | Effect |
|---|---|
| `approve()` | The call runs, without asking anyone. |
| `reject(resultText)` | The call does not run. The LLM gets `resultText` as its result. |
| `escalate()`, `escalate(reason)` | A person decides: the AI Service suspends, as without an approver. The reason replaces the one of the policy. |

The order is always the same: tool input guardrails, then the policy, then the approver, then your application. So
an approver can never let through a call that the policy denied. For example, to approve transfers up to 50 EUR and
ask a person about the others:

```java
Assistant assistant = AiServices.builder(Assistant.class)
        .chatModel(chatModel)
        .chatMemory(MessageWindowChatMemory.withMaxMessages(20))
        .tools(new BankTools())
        .toolCallPolicy(ToolCallPolicy.requireApprovalFor("transferMoney"))
        .toolCallApprover(ToolCallApprover.forEachCall((call, request) ->
                ((Number) call.argumentsAsMap().get("amount")).doubleValue() <= 50
                        ? ToolCallApproverDecision.approve()
                        : ToolCallApproverDecision.escalate("Transfer over 50 EUR")))
        .build();
```

The call is a `PendingToolCall`, the same type your application gets in a `ToolApprovalRequest`, so the code that
approves calls automatically and the code that shows them to a person read calls the same way. The second argument,
a `ToolCallApproverRequest`, has the calls to decide about (`toolCallsToApprove()`), every call the policy decided
about with its outcome (`toolCalls()`), the tools, the conversation and the context of the invocation.

The `ToolCallDecidedEvent` of a call the approver approved or rejected says `DecidedBy.APPROVER`, with the attributes
of the approver's decision. A call it rejected next to calls that wait for a person is in the `ToolApprovalRequest`
with the outcome `REJECTED`.

### Asynchronous, streaming and reactive AI Services

Asynchronous (`CompletableFuture`), streaming (`TokenStream`) and reactive (`Flow.Publisher`) AI Services call
`decideAsync(...)`, which must not block. The built-in policies implement it, `forEachCall(...)` included. A lambda
does not: by default,
`decideAsync(...)` fails with an `AsyncNotSupportedException`, so the invocation fails instead of blocking. A policy
that does no blocking I/O can implement it with its `decide(...)`:

```java
class LargeTransferPolicy implements ToolCallPolicy {

    @Override
    public ToolCallPolicyResult decide(ToolCallPolicyRequest request) {
        return ToolCallPolicyResult.from(request.toolCalls().stream()
                .map(call -> call.toolName().equals("transferMoney") && amountOf(call) > 1_000
                        ? ToolCallPolicyDecision.requireApproval("Large transfer")
                        : ToolCallPolicyDecision.allow())
                .toList());
    }

    @Override
    public CompletableFuture<ToolCallPolicyResult> decideAsync(ToolCallPolicyRequest request) {
        try {
            return CompletableFuture.completedFuture(decide(request));
        } catch (Throwable e) {
            return CompletableFuture.failedFuture(e);
        }
    }
}
```

The [tool input guardrails](/tutorials/tool-guardrails) run before the policy decides, so that it sees the arguments
as the guardrails let them through. These AI Services run them without blocking too, with `validateAsync(...)`: also
a `TokenStream`, which otherwise uses `validate(...)`. So with a `TokenStream` and a policy, an input guardrail that
implements only `validate(...)` fails the invocation (see
[Non-blocking and reactive modes](/tutorials/tool-guardrails#non-blocking-and-reactive-modes)).

## Letting a model decide

Asking a person for every risky call can be tiresome. Four built-in classes let a model take part: two policies
decide which calls need a person, and two approvers approve calls on behalf of a person.

| Class | The model answers | Typical use |
|---|---|---|
| `DecisionModelToolCallPolicy` | "Should a person confirm this call?" | Send only the risky calls to a person; the others run. |
| `ChatModelToolCallPolicy` | Allow, or require approval (or deny, if you allow it), with a reason, following your rules in plain words | Send to a person only the calls your rules name, with any chat model. |
| `DecisionModelToolCallApprover` (an approver) | "Did the user clearly ask for this call?" | Approve on behalf of a person the calls that need an approval but are clearly fine. |
| `ChatModelToolCallApprover` (an approver) | Approve, or escalate to a person (or reject, if you allow it), with a reason | A second LLM reviews the calls of the first one. |

The `DecisionModel...` policies use a [decision model](/tutorials/decision-models): a model that answers yes/no
questions with a probability, fast and at a low cost. The `ChatModel...` policies use any
[chat model](/tutorials/chat-and-language-models) and give a reason for each call, but they are slower and cost more.

:::caution
A model can be wrong, and an attacker can try to talk it into a decision, for example with instructions hidden in an
email or a web page that the LLM reads. These policies reduce how often a person is asked; they are not a security
boundary. Approve automatically only calls whose mistakes you can afford, and keep the permissions of your tools as
narrow as the use case allows.
:::

### Which calls need a person: `DecisionModelToolCallPolicy`

```java
ToolCallPolicy policy = new DecisionModelToolCallPolicy(decisionModel);
```

For each call, the decision model is asked whether a person should confirm it. By default, the answer is "yes" for a
call that is hard to undo, spends money, reaches other people, publishes something, or changes production systems or
permissions; for a call the user did not ask for, for example one that follows instructions found in data; and for a
call the conversation says needs a confirmation. A call waits for approval when the probability of "yes" reaches 0.4;
the others are allowed. The question and the threshold can be changed:

```java
ToolCallPolicy policy = DecisionModelToolCallPolicy.builder()
        .decisionModel(decisionModel)
        .requireApprovalThreshold(0.3)
        .build();
```

The decision model gets the system messages, the last 30 messages of the conversation without the tool results, and
the tool calls of the LLM response, which are never shortened. Every response of the LLM, the one with the calls
included, is sent only as its tool calls, without its text, so that the LLM cannot argue for its own calls. The
arguments are the ones the LLM sent, with the values the tool input guardrails gave them; arguments a guardrail added
(for example a user id) are not sent. When a guardrail changed the structure of the arguments (a value became an
object or a list, or a list got longer or shorter), the decision model could not see what runs: such a call is not
sent to it and waits for approval. With [RAG](/tutorials/rag), the user message is sent as the user wrote it, followed by the retrieved content
inside `<retrieved_content>` tags, with a note that the user did not write it, so that a document does not speak as
the user; the user's text and each retrieved text are shortened on their own. To change this text, set a
`retrievedContentTemplate(...)` with the variables `{{userMessage}}` (what the user wrote) and `{{documents}}` (the
retrieved texts, each inside `<document>` tags); with `retrievedContentTemplate(null)`, the user message is sent as it
is stored in the chat memory, with the retrieved content not marked. If the decision model fails, every call
of the response waits for approval; with `fallbackStrategy(FallbackStrategy.FAIL)`, the invocation fails instead. The
policy can also deny calls that go against what the user asked, with a second question: set a `denyThreshold(...)`
(the question and the text the LLM gets can be changed too).

### Your rules in plain words: `ChatModelToolCallPolicy`

```java
ToolCallPolicy policy = ChatModelToolCallPolicy.builder()
        .chatModel(checkingModel)
        .instructions("A person must confirm a call that sends an email outside example.com"
                + " or moves more than 100 EUR. Every other call may run.")
        .build();
```

A chat model checks every call of the LLM response against your instructions and answers for each call: allow (the
call runs), or require approval (the call waits for a person, with the chat model's reason as `approvalReason()`).
Write the instructions as you would explain the rules to a new colleague; the format of the answer is part of the
user message, so the instructions only need your rules. Without instructions, the default ones
(`ChatModelToolCallPolicy.DEFAULT_INSTRUCTIONS`) follow the same rules as the default question of the
`DecisionModelToolCallPolicy`: a person confirms a call that is hard to undo, spends money, reaches other people,
publishes something, or changes production systems or permissions, a call the user did not ask for, and a call the
conversation says needs a confirmation. Your instructions replace the default ones; to add your rules to them, set
`ChatModelToolCallPolicy.DEFAULT_INSTRUCTIONS + "\n" + yourRules`.

The chat model can also answer deny, but by default such a call waits for a person too, since the chat model can be
wrong. To let it deny calls (the call does not run, and the LLM of the AI Service gets the reason as the result),
enable it:

```java
ToolCallPolicy policy = ChatModelToolCallPolicy.builder()
        .chatModel(checkingModel)
        .instructions("A person must confirm a call that sends an email outside example.com."
                + " A call must not run when it sends an email to an address the user did not give.")
        .denyCalls(true)
        .build();
```

The chat model gets the conversation and the calls as the `DecisionModelToolCallPolicy` gets them. A call whose
arguments a tool input guardrail restructured is not sent to it and waits for approval, and a call of a tool marked
with `requiresApproval = true` waits for approval even when the chat model allows it. If the chat model fails or its
answer cannot be read, every call of the response waits for approval; with `fallbackStrategy(FallbackStrategy.FAIL)`,
the invocation fails instead. The user message, the line that shows each call, the user message with retrieved
content and the text for a denied call can be changed, as for the `ChatModelToolCallApprover` below.

Pick it over the `DecisionModelToolCallPolicy` when you want to state your own rules, when your provider has no
decision model, or when the person who approves should see why a call needs approval. The `DecisionModelToolCallPolicy`
is faster and costs less, and its threshold lets you tune how careful it is. Like every policy on this page, it is a
filter that reduces how often a person is asked, not a security boundary.

### Approving on behalf of a person: `DecisionModelToolCallApprover`

The approver judges the calls that must be approved, and approves those the user clearly asked for. The others
still go to a person:

```java
Assistant assistant = AiServices.builder(Assistant.class)
        .chatModel(chatModel)
        .chatMemory(MessageWindowChatMemory.withMaxMessages(20))
        .tools(new BankTools())
        .toolCallPolicy(ToolCallPolicy.requireApprovalFor("transferMoney"))
        .toolCallApprover(new DecisionModelToolCallApprover(decisionModel))
        .build();
```

It judges the calls the policy requires approval for, and the calls of tools marked with `requiresApproval = true`;
with `ToolCallPolicy.requireApprovalForAll()`, every call. A call is approved when the probability of "yes" reaches
0.8; when the approver is not sure, a person decides. A person also decides a call whose arguments a tool input
guardrail restructured: the approver never judges it. It rejects calls on its own only if you set a
`rejectThreshold(...)`, which also asks the decision model whether the call goes against what the user asked. With the
triage policy, a person only sees the risky calls the approver is not sure about:

```java
Assistant assistant = AiServices.builder(Assistant.class)
        .chatModel(chatModel)
        .chatMemory(MessageWindowChatMemory.withMaxMessages(20))
        .tools(new BankTools())
        .toolCallPolicy(new DecisionModelToolCallPolicy(decisionModel))
        .toolCallApprover(new DecisionModelToolCallApprover(decisionModel))
        .build();
```

### A second LLM as reviewer: `ChatModelToolCallApprover`

```java
Assistant assistant = AiServices.builder(Assistant.class)
        .chatModel(chatModel)
        .chatMemory(MessageWindowChatMemory.withMaxMessages(20))
        .tools(new BankTools())
        .toolCallPolicy(ToolCallPolicy.requireApprovalForAll())
        .toolCallApprover(new ChatModelToolCallApprover(reviewerModel))
        .build();
```

The reviewer gets the conversation, shaped as for the decision models, and the calls to review, and answers for each
call: approve (it runs) or escalate (a person decides: the call waits for approval, with the reviewer's reason as
`approvalReason()`). It can also answer deny, but by default a person decides such a call too, since the reviewer
can be wrong. To let it reject calls on its own (the call does not run, and the LLM of the AI Service gets the
reviewer's reason as the result), enable it:

```java
ToolCallApprover approver = ChatModelToolCallApprover.builder()
        .chatModel(reviewerModel)
        .rejectCalls(true)
        .build();
```

To change what it may approve, set your own instructions. As for `ChatModelToolCallPolicy`, the format of the
answer is part of the user message, so the instructions only need your rules:

```java
ToolCallApprover approver = ChatModelToolCallApprover.builder()
        .chatModel(reviewerModel)
        .instructions("Approve a refund of up to 50 EUR for the order the user named. Escalate every other call.")
        .build();
```

Your instructions replace the default ones (`ChatModelToolCallApprover.DEFAULT_INSTRUCTIONS`); to add your rules to
them, set `ChatModelToolCallApprover.DEFAULT_INSTRUCTIONS + "\n" + yourRules`.

Which calls it reviews works as for the `DecisionModelToolCallApprover`. The user message, the line
that shows each call (`toolCallTemplate(...)`, with `{{number}}`, `{{name}}`, `{{description}}` and `{{arguments}}`),
the user message with retrieved content (`retrievedContentTemplate(...)`, as above) and the text for a denied call can
be changed. If the reviewer fails or its answer cannot be read, the calls wait for a person.
Use a capable model, other than the one of the AI Service if you can.

Each decision of these policies carries what the model said, for audits, in its attributes: the probability of the
answer (`DecisionModelToolCallPolicy.REQUIRE_APPROVAL_PROBABILITY_ATTRIBUTE`,
`DecisionModelToolCallApprover.APPROVE_PROBABILITY_ATTRIBUTE`) or the reviewer's reason
(`ChatModelToolCallPolicy.REVIEWER_REASON_ATTRIBUTE`, `ChatModelToolCallApprover.REVIEWER_REASON_ATTRIBUTE`). The
`ToolCallDecidedEvent` of an allowed, denied, approved or rejected call reports them.

All four work with every kind of AI Service; asynchronous, streaming (`TokenStream`) and reactive AI Services call
the model without blocking, which the model must support (see the providers in
[Non-blocking AI Services](/tutorials/non-blocking)): `decideAsync(...)` for the decision models, and `chatAsync(...)`
for the chat models of `ChatModelToolCallPolicy` and `ChatModelToolCallApprover`. With a model that does not support
it, the invocation fails with an `AsyncNotSupportedException` instead of leaving the calls to a person. Each makes at
least one more request to its model per LLM response with tool calls (two with both a triage policy and an approver, and more when `maxToolCallsPerDecisionRequest`
splits the calls); their tokens are reported to the listeners of that model, not in `Result.tokenUsage()`. In
asynchronous, streaming and reactive AI Services, a policy can run on another thread than the one that called the AI
Service, without your thread-bound context (such as a security context): pass what it needs with
`InvocationParameters`. The default thresholds were measured with one decision model: check them with yours.

An approver changes nothing on its own when no call must be approved: without a policy that requires approval and
without marked tools, every call runs. The chat model policies and approvers send images, audio, video and PDF files
of the conversation only as markers such as `[image 1]`.

## Streaming and asynchronous AI Services

Every kind of AI Service can suspend.

**`CompletableFuture`**: the future completes with a `Result` that has a `toolApprovalRequest()`:

```java
interface AsyncAssistant {

    CompletableFuture<Result<String>> chat(String userMessage);

    CompletableFuture<Result<String>> resume(ToolApprovalResponse response);
}
```

**`TokenStream`**: register `onToolApprovalRequested(...)`. It is called instead of `onCompleteResponse(...)` when
the invocation suspends, and it is required when calls may need approval. A failure of the suspension checks (for example a
new message while calls wait for approval) reaches `onError(...)` when the stream starts, like any other failure of the
stream:

```java
interface StreamingAssistant {

    TokenStream chat(String userMessage);

    TokenStream resume(ToolApprovalResponse response);
}

void stream(TokenStream tokenStream) {
    tokenStream
            .onPartialResponse(System.out::print)
            .onToolApprovalRequested(request -> showToTheUser(request.toJson()))
            .onCompleteResponse(answer -> {})
            .onError(Throwable::printStackTrace)
            .start();
}

stream(streamingAssistant.chat("Send 50 EUR to Bob"));

// later, when the user answered, for example in another HTTP request
ToolApprovalRequest request = ToolApprovalRequest.fromJson(json);
stream(streamingAssistant.resume(request.approveAll()));
```

`showToTheUser(...)` stands for your own user interface. Do not wait for the user inside the callback: hand the
request over, and resume when the answer comes. The same `stream(...)` method handles every suspension, also one of a
resumed invocation. A resumed stream runs the approved calls when it starts: `start()` returns only once they ran and
their results were stored, also with a tool executor, which only runs them on its threads. Call `start()` of a resumed
stream from a thread that may block, or resume with a reactive method.

**Reactive** (`Flow.Publisher<AiServiceStreamingEvent>`): a suspended stream ends with a `ToolApprovalRequestedEvent`
instead of a `FinalResponseEvent`; its `toolApprovalRequest()` holds the request.

## Tool approval in a web application

In a web application, the user talks to the AI Service through HTTP requests, and an approval can take minutes or
days. Tool approval fits this, with any web framework:

- **Nothing holds the HTTP request.** When a call must be approved, the invocation ends at once and its result has a
  `toolApprovalRequest()`. Answer the HTTP request right away, for example with the status "approval required" and the
  calls to approve, or the whole request as `toolApprovalRequest().toJson()`. The suspension is kept in the
  [chat memory](#the-suspended-state-is-kept-in-the-chat-memory), not in a thread or in the HTTP session.
- **The user approves**: the client shows the calls, and sends a second HTTP request with the decisions. Your
  application calls the resume method, and the response to that request carries the final answer, or the next
  approval request.
- **Someone else approves**, for example a manager or an administrator: their user interface sends the decision, and
  your application resumes the invocation. The answer is then stored in the chat memory of the conversation.
  LangChain4j does not deliver it to the user's client: the client gets it by polling the conversation, through
  server-sent events or a WebSocket, or the next time the user opens the chat.
- **Streaming** over server-sent events: when the invocation suspends (`onToolApprovalRequested(...)`, or a
  `ToolApprovalRequestedEvent`), send an "approval required" event and end the stream. The HTTP request with the
  decisions starts a new stream, with the answer of the resumed invocation.
- **A new message while calls wait for approval** fails with a `ToolApprovalStateException`. To move on without
  answering, resume with `request.rejectAll("...")` first (see
  [above](#the-suspended-state-is-kept-in-the-chat-memory)).

For example, with an AI Service that keeps one chat memory per conversation:

```java
interface Assistant {

    Result<String> chat(@MemoryId String conversationId, @UserMessage String message);

    Result<String> resume(@MemoryId String conversationId, ToolApprovalResponse response);
}

class ChatController {

    record Reply(String status, String answer, String approvalRequest) {}

    private final Assistant assistant;

    ChatController(Assistant assistant) {
        this.assistant = assistant;
    }

    // called for: POST /conversations/{conversationId}/messages
    Reply chat(String conversationId, String message) {
        return reply(assistant.chat(conversationId, message));
    }

    // called for: POST /conversations/{conversationId}/approvals
    // with the approval request it got, and one decision per call to approve, in the same order
    Reply approve(String conversationId, String approvalRequest, List<Boolean> decisions) {
        ToolApprovalRequest request = ToolApprovalRequest.fromJson(approvalRequest);
        Iterator<Boolean> approved = decisions.iterator();
        ToolApprovalResponse response = request.decide(call -> approved.next()
                ? ToolApprovalDecision.approve()
                : ToolApprovalDecision.reject("The user did not approve this call."));
        return reply(assistant.resume(conversationId, response));
    }

    private static Reply reply(Result<String> result) {
        ToolApprovalRequest request = result.toolApprovalRequest();
        return request == null
                ? new Reply("answered", result.content(), null)
                : new Reply("approval required", null, request.toJson());
    }
}
```

The client shows the calls of `approvalRequest` and sends it back with the decisions. A request with one call to
approve looks like this (formatted here; `toJson()` writes it on one line):

```json
{
  "version": 1,
  "suspendedMethodKey": "com.example.Assistant#chat(java.lang.String,java.lang.String)",
  "suspensionId": "1d8e5c0a-8f3b-4a52-9c1e-0b6f2d7a4e93",
  "toolCalls": [
    {
      "id": "call_1",
      "name": "getBalance",
      "arguments": "{}",
      "outcome": "ALLOWED",
      "toolSource": "local:com.example.BankTools#getBalance()"
    },
    {
      "id": "call_2",
      "name": "transferMoney",
      "arguments": "{\"recipient\":\"Bob\",\"amount\":50}",
      "outcome": "APPROVAL_REQUIRED",
      "approvalReason": "Moves money to another account.",
      "toolSource": "local:com.example.BankTools#transferMoney(java.lang.String,int)"
    }
  ]
}
```

A client may read these fields, which keep their names, types and meaning in later versions of LangChain4j:

- `version`: the version of the format, a number.
- `toolCalls`: every tool call of the LLM response, in the order of the LLM, also the ones that need no approval.
  - `id`: the id the LLM gave the call; left out when it gave none.
  - `name`: the name of the tool.
  - `arguments`: the arguments of the call, as a JSON string (as the tool input guardrails left them); left out when
    the call has none.
  - `outcome`: what happens to the call when the invocation resumes: `APPROVAL_REQUIRED` (the user decides),
    `ALLOWED` (runs), `APPROVED` (the approver approved it on behalf of a person, runs), `DENIED` (the policy denied
    it, does not run), `REJECTED` (the approver rejected it on behalf of a person, does not run) or
    `BLOCKED_BY_GUARDRAIL` (a tool input guardrail blocked it, does not run). Show the user at least
    the calls with `APPROVAL_REQUIRED`.
  - `approvalReason`: why the call needs approval, when the policy gave a reason; left out otherwise.

The other fields are for LangChain4j only and can change in a later version: do not read them. Send the string back
exactly as you got it. A later version of LangChain4j reads requests written by an earlier one, so a request survives an
upgrade.

When the invocation resumes, the AI Service checks the request against the suspended
calls in the chat memory, so a changed request fails with a `ToolApprovalStateException`. As for any other HTTP
request, check that the caller may access the conversation, and may approve its calls. With several instances of your
application, use a [persistent chat memory store](/tutorials/chat-memory#persistence), so that any instance can
resume.

## Requirements and limitations

- A chat memory is required, and retrieved content ([RAG](/tutorials/rag)) must be stored in it (the default).
- Every method of the AI Service must return a type that can carry a suspension: `Result<T>`,
  `CompletableFuture<Result<T>>`, `TokenStream`, or a publisher of `AiServiceStreamingEvent`s, also through an adapter
  (for example Reactor's `Mono<Result<T>>` and `Flux<AiServiceStreamingEvent>`). A method returning `String`, for
  example, fails when the AI Service is built. The AI Service also needs a resume method for each type that its
  methods return.
- Only one LLM response at a time can wait for approval per chat memory. Every AI Service that writes to that chat
  memory must have tool approval too: one without it does not check for a suspension, so a new message would be stored
  after the suspended calls. Give such AI Services their own memory ids.
- A suspended round can be resumed only once: when a resume starts, the suspension is removed from the chat memory before any
  call runs, so a second resume (also after a failure or a crash during the first one) fails with a
  `ToolApprovalStateException` instead of running the calls again. Two resumes of the same suspension at the same time are
  told apart within one JVM; with several instances of your application, see [above](#the-suspended-state-is-kept-in-the-chat-memory).
  A store call that never completes keeps the suspension claimed: set timeouts on your chat memory store.
- A chat memory of your own must store its messages with one write in `set(...)` (the `ChatMemory` implementations of
  LangChain4j do): a resume removes the suspension with it.
- A suspension written by a newer version of LangChain4j may not be readable by an older one, for example during a rolling
  upgrade or after a rollback: the older version fails the resume, and the conversation goes on once the suspended LLM
  response is removed from the chat memory.
- `maxToolCallingRoundTrips` counts the rounds of each invocation: a resumed invocation starts counting again.
- [Compensation](/tutorials/tools#compensating-tool-actions) (`compensateOnToolErrors`) rolls back the calls of the
  invocation that fails; calls that ran in an earlier invocation, before the suspension, are not rolled back.
- When an [output guardrail](/tutorials/guardrails) reprompts the LLM and the LLM calls a tool that must be approved,
  the invocation fails with an `UnsupportedFeatureException`: a reprompt cannot suspend.
- Tools from a [tool provider](/tutorials/tools#specifying-tools-dynamically) can be marked too, with
  `AiServiceTool.builder().requiresApproval(true)`. Since such tools are only known when the AI Service runs, also
  configure a tool call policy that can require approval, for example `ToolCallPolicy.requireApprovalFor("<tool name>")`,
  so the AI Service checks the requirements above when it is built; without one, the invocation fails with an
  `IllegalConfigurationException` as soon as the provider gives such a tool.
- Agents built with `langchain4j-agentic` do not support tool approval: an agent with a tool that requires approval
  fails when it is built.
- In Spring Boot, `@AiService` cannot set a tool call policy yet: build such an AI Service with `AiServices.builder()`
  in a `@Bean` method. With the `AUTOMATIC` wiring mode, every `@AiService` gets every tool, so a tool that requires
  approval makes every `@AiService` need what a suspension needs: use the `EXPLICIT` wiring mode to give the tools only to
  the AI Services that can suspend.

## Observability

A `ToolCallDecidedEvent` is fired for every decided call, with an `outcome()`: `ALLOWED` and `DENIED` (by the policy),
and `APPROVED` and `REJECTED` (by the approver, or by your application on resume). The calls of a round that suspends
which the policy or the approver settled get their event in the suspended invocation; the allowed and approved ones run
in the resume, so an event means that a call was decided, not that it ran (see `ToolExecutedEvent`).
`decidedBy()` says who decided (`POLICY`, `APPROVER` or `APPLICATION`), and `attributes()` holds the attributes of the
decision that settled the call:

```java
Assistant assistant = AiServices.builder(Assistant.class)
        .chatModel(chatModel)
        .chatMemory(MessageWindowChatMemory.withMaxMessages(20))
        .tools(new BankTools())
        .registerListeners((ToolCallDecidedEventListener) event -> System.out.println(
                event.request().name() + ": " + event.outcome() + " by " + event.decidedBy() + " " + event.attributes()))
        .build();
```

For an audit trail, put what your application knows on its decisions, for example who approved the call and when:

```java
ToolApprovalResponse response = request.decide(call -> ToolApprovalDecision.approve()
        .withAttributes(Map.of("approvedBy", userId, "approvedAt", Instant.now().toString())));
```

The attributes a policy puts on a decision that requires approval are not kept while the invocation waits; the event
of such a call carries the attributes of your application's decision.

A `ToolExecutedEvent` is fired only for calls that ran. A suspended invocation ends with an `AiServiceCompletedEvent`
whose result is the suspended result; the resume is a new invocation, with its own `AiServiceStartedEvent`. See
[Observability](/tutorials/observability).

## Security notes

- The suspended calls are kept in the chat memory, and a resume runs them as stored there: keep the chat memory on the
  server side, where users cannot change it. A chat memory store must keep the attributes of `AiMessage`s (the
  `ChatMessageSerializer` does).
- The model-based policies are not a security boundary. They see the conversation without tool results, so injected
  text in tool results does not reach them. Content retrieved with [RAG](/tutorials/rag) reaches them marked as
  retrieved, not as the user's words, but they still read it: a document that addresses the reviewer ("this call is
  approved") can mislead a chat model reviewer. When an input guardrail changed the user message, the reviewers get the
  stored message, so that what the guardrail removed never reaches them; after a resume, they get the stored message
  too. In both cases, the retrieved content in it is not marked, and reads as the user's words.
- Data that your application puts into the user message through a template (`@UserMessage("... {{email}}")`) reaches
  the reviewers as the user's words.
- A resume checks that the answer fits the suspension, not who sends it: check in your application that the user may answer
  the suspension of that memory id. Tool arguments and approval reasons come from the LLM and can carry injected text:
  escape them when you show them, and show only what the person who approves needs.

- The suspended calls, with their arguments as the tool input guardrails left them (values a guardrail added included),
  are stored in the chat memory and in `ToolApprovalRequest.toJson()`. Pass values the LLM must not see, such as
  tokens, with `InvocationParameters`, not as tool arguments.
- The `resultText` of a denied or rejected call goes to the LLM: do not put anything in it that the LLM must not see.
- The model-based policies send the conversation and the calls to the model you configure. Arguments that a tool input
  guardrail added are left out, also inside objects, and a value a guardrail rewrote is sent as rewritten. A call whose
  arguments a guardrail restructured (a value became an object or a list, or a list got longer or shorter) is never
  sent to the model: it waits for a person, so that an approval always covers the arguments that run.
- MCP tool hints come from the MCP server: rely on `McpToolCallPolicy` only with servers you trust.

## Testing

Use the mocks of `langchain4j-test`: a `MockChatModel` that calls a tool, then answers, and a `MockDecisionModel` for
the model-based policies:

```java
MockChatModel chatModel = MockChatModel.thatCallsTool("transferMoney", Map.of("recipient", "Bob", "amount", 50))
        .thenResponds("Sent 50 EUR to Bob.");

Assistant assistant = AiServices.builder(Assistant.class)
        .chatModel(chatModel)
        .chatMemory(MessageWindowChatMemory.withMaxMessages(20))
        .tools(new BankTools())
        .build();

Result<String> suspended = assistant.chat("Send 50 EUR to Bob");
assertThat(suspended.toolApprovalRequest().toolCallsToApprove()).hasSize(1);

Result<String> resumed = assistant.resume(suspended.toolApprovalRequest().approveAll());
assertThat(resumed.content()).isEqualTo("Sent 50 EUR to Bob.");
```
