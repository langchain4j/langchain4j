---
sidebar_position: 12.6
toc_max_heading_level: 4
---

# Tool Approval

:::note
Tool approval is an experimental feature. Its API and behavior might change in future versions.
:::

:::caution
Quarkus LangChain4j builds AI Services through its own integration. Approval support depends on the extension
version and the kind of tool. Check the extension's documentation and verify that a call requiring approval
suspends before relying on it. Older versions can run the tool without asking for approval.
:::

With [tools](/tutorials/tools), the LLM decides which tools to call and with which arguments. Some calls are
harmless (looking up the weather), others are not (transferring money, deleting files, sending emails). Tool approval
lets your application decide, before a call runs, whether it may run, must not run, or must first be approved, for
example by the user:

- **Mark the tools** whose calls must be approved: `@Tool(requiresApproval = true)`.
- Or configure a [**tool call policy**](#tool-call-policies) that decides for each call, for example by tool name,
  by argument, by how often a tool was called, or with a [model](#letting-a-model-decide).

A call can be approved in two places:

- automatically, by a [**tool call approver**](#tool-call-approvers): an automatic approver, where your code or a
  model approves or rejects the call without a person, inside the invocation, or escalates it to your application;
- by **your application**, for example by asking the user.

Only approval by your application suspends the invocation. When a call must be approved by your application, the
[AI Service](/tutorials/ai-services) does not run any call of that LLM response. It **suspends**: the invocation ends and returns a `ToolApprovalRequest` with the calls to approve. Your application
shows them to the user (or decides itself), then **resumes** the invocation with the answers. The approved calls run,
the rejected ones do not, and the conversation continues as if it had never stopped.

Tool approval covers the tool calls that the AI Service runs: `@Tool` methods, tools of tool providers (also MCP tools)
and programmatic tools. Tools that the model provider runs on its own servers (for example a web search built into the
provider's API) run before the AI Service gets the response, so they cannot be suspended or approved.

This is not the suspension of [agentic systems](/tutorials/agents#agenticscope-and-agentic-systems-recoverability),
where a human-in-the-loop step returns a `SuspendedResponse` to wait for any input at a step of a workflow. Tool
approval suspends one AI Service invocation so that the tool calls of an LLM response can be approved or rejected.

The types on this page are in the package `dev.langchain4j.service.tool.policy`, and the model-based policies and
approvers in its subpackages `dev.langchain4j.service.tool.policy.chat` and
`dev.langchain4j.service.tool.policy.decision`.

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
        boolean approved = askTheUser("Run " + call.toolName() + " with " + call.toolArguments() + "?");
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

To try this without a real model, see [Testing](#testing): it has a runnable example with a `MockChatModel`.

<details>
<summary>Complete example: a console application</summary>

This console application asks the user about each call that waits for approval:

- It shows the arguments of the call one by one, read with `toolArgumentsAsMap()`, and the reason, if the policy gave
  one.
- It accepts `y` or `n`, and asks again after any other answer. When the input ends (for example with Ctrl+D), the
  call is rejected.
- When the LLM wrote arguments that are not a JSON object, `toolArgumentsAsMap()` throws a `ToolArgumentsException`.
  Nobody can judge such a call, so it is rejected without asking the user.

To run it without an API key, it uses a `MockChatModel` of the `langchain4j-test` module (see [Testing](#testing)),
which plays the LLM: it calls `transferMoney` twice, the second time with arguments that are cut off. Replace it with
your chat model.

```java
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.exception.ToolArgumentsException;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.Result;
import dev.langchain4j.service.tool.policy.PendingToolCall;
import dev.langchain4j.service.tool.policy.ToolApprovalDecision;
import dev.langchain4j.service.tool.policy.ToolApprovalRequest;
import dev.langchain4j.service.tool.policy.ToolApprovalResponse;
import dev.langchain4j.test.mock.MockChatModel;
import java.util.Map;
import java.util.Scanner;

public class ConsoleApprovalExample {

    interface Assistant {

        Result<String> chat(String userMessage);

        Result<String> resume(ToolApprovalResponse response);
    }

    static class BankTools {

        @Tool("Returns the balance of the account")
        String getBalance() {
            return "1,250 EUR";
        }

        @Tool(description = "Transfers money to another account", requiresApproval = true)
        String transferMoney(@P(name = "recipient", value = "the recipient") String recipient,
                             @P(name = "amount", value = "the amount in EUR") int amount) {
            return "Transferred " + amount + " EUR to " + recipient;
        }
    }

    // Asks the user about one call: y or n. Any other answer is asked again; the end of the input counts as a no.
    static ToolApprovalDecision askTheUser(PendingToolCall call, Scanner input) {
        Map<String, Object> arguments;
        try {
            arguments = call.toolArgumentsAsMap();
        } catch (ToolArgumentsException e) {
            // the LLM wrote arguments that are not a JSON object: nobody can judge them, so the call does not run
            return ToolApprovalDecision.reject("The arguments of the call could not be read. Call the tool again.");
        }
        System.out.println("The assistant wants to call " + call.toolName() + ":");
        arguments.forEach((name, value) -> System.out.println("  " + name + ": " + value));
        if (call.approvalRequiredReason() != null) {
            System.out.println("  Why you are asked: " + call.approvalRequiredReason());
        }
        while (true) {
            System.out.print("Run it? [y/n] ");
            if (!input.hasNextLine()) {
                System.out.println();
                return ToolApprovalDecision.reject("The user did not answer.");
            }
            String answer = input.nextLine().strip().toLowerCase();
            if (answer.equals("y") || answer.equals("yes")) {
                return ToolApprovalDecision.approve();
            }
            if (answer.equals("n") || answer.equals("no")) {
                return ToolApprovalDecision.reject("The user did not approve this call.");
            }
            System.out.println("Please answer y or n.");
        }
    }

    public static void main(String[] args) {
        // plays the LLM, so that the example runs without an API key: use your own chat model instead
        ChatModel chatModel = MockChatModel.thatResponds(AiMessage.from(
                        MockChatModel.toolCall("transferMoney", Map.of("recipient", "Bob", "amount", 50)),
                        MockChatModel.toolCall("transferMoney", "{\"recipient\": \"Eve\", \"amount\": ")))
                .thenResponds("I sent 50 EUR to Bob. The second transfer did not run.");

        Assistant assistant = AiServices.builder(Assistant.class)
                .chatModel(chatModel)
                .chatMemory(MessageWindowChatMemory.withMaxMessages(20))
                .tools(new BankTools())
                .build();

        Scanner input = new Scanner(System.in);
        Result<String> result = assistant.chat("Send 50 EUR to Bob and 70 EUR to Eve");
        while (result.toolApprovalRequest() != null) {
            ToolApprovalRequest request = result.toolApprovalRequest();
            result = assistant.resume(request.decide(call -> askTheUser(call, input)));
        }
        System.out.println(result.content());
    }
}
```

With the answer `y`, the first transfer runs, and the second one is rejected without a question.

</details>

## How a suspension works

![Tool approval in an AI Service. The tool calls of an LLM response go through the tool input guardrails (pass or block), the tool call policy (allow, deny, require approval, or require approval by the application, which skips the automatic tool call approver) and the automatic tool call approver (approve, reject or escalate, without a person and without suspending). Blocked, denied and rejected calls do not run: the LLM gets the reason as the tool result. Allowed and approved calls can run, but only when no call of the LLM response waits for a person. If a call waits for a person, the invocation suspends and no call runs yet; your application asks a person, who approves or rejects. Then the calls run, and the next request to the LLM has the output of each call that ran and the reason for each call that did not. The LLM answers, or calls more tools.](/img/tool-approval.svg)

When the LLM responds with tool calls, the AI Service decides about **all calls of that response at once**, before
any of them runs:

1. The [tool input guardrails](/tutorials/tool-guardrails) run for each call. A call they block is not asked about.
2. The tool call policy decides about each remaining call (see [below](#tool-call-policies)). Calls of tools marked
   with `requiresApproval = true` must be approved, unless the policy denies them. The policy can also leave a call to
   [your application alone](#only-the-application-decides), which skips the automatic tool call approver. Calls of a
   [tool search](/tutorials/tools#tool-search)'s own search tool are not decided; the tools it finds are.
3. If you set an automatic [tool call approver](#tool-call-approvers), it approves or rejects the calls that must be
   approved, without a person and without suspending, or escalates them to a person. It does not decide about the calls
   that the policy leaves to your application alone.
4. If no call waits for a person, the calls run as usual. Otherwise, the invocation suspends: **no call of the response
   runs**, not even the ones that need no approval, so the user can see and judge the whole plan.

What each step sees and decides:

| Step | Sees | Decides about | Answers |
|---|---|---|---|
| Tool input guardrails | One call at a time, with its arguments | That call | Let it through (also with changed arguments), or block it |
| Tool call policy | Every call of the LLM response, except the calls a guardrail blocked and the calls of a tool search's own search tool | Every call it sees | Allow, deny, or require approval (also by your application alone, which skips the automatic tool call approver) |
| Tool call approver (automatic) | Every call of the LLM response, with what was decided about it so far (also the calls a guardrail blocked) | Only the calls that must be approved | Approve, reject, or escalate to a person |
| Your application (for example, a person) | Every call of the LLM response, with what was decided about it so far | Only the calls that are still waiting | Approve or reject |

Section [Policies or approvers?](#policies-or-approvers) explains when to use which, with examples.

On a suspension, the result has:

- `toolApprovalRequest()`: the request. `toolCalls()` lists every call of the LLM response, in the order of the LLM,
  as a `ToolCallWithStatus`. Each call is one of two kinds:
  - a `PendingToolCall`: the call waits for an answer. Its `status()` is `APPROVAL_REQUIRED`, and it has an optional
    `approvalRequiredReason()` to show to the user. `pendingToolCalls()` lists only these calls.
  - a `DecidedToolCall`: the call was already decided. Its `status()` is `ALLOWED` (by the policy) or `APPROVED` (by
    the automatic tool call approver; both run on resume, they have not run yet), `DENIED` (by the policy), `REJECTED` (by the approver)
    or `BLOCKED_BY_GUARDRAIL` (these three do not run; `toolResultText()` says why). `decidedToolCalls()` lists only
    these calls.

  Each call also has `toolName()`, `toolArguments()` (the arguments as a JSON string, the ones the call will run with;
  `null` when the call has none) and `toolArgumentsAsMap()` (the same arguments parsed into a read-only map; it throws a `ToolArgumentsException` if
  the LLM wrote arguments that are not a JSON object).

  To show the whole plan, check the kind of each call:

  ```java
  for (ToolCallWithStatus call : request.toolCalls()) {
      if (call instanceof PendingToolCall pending) {
          System.out.println("Waits for you: " + pending.toolName() + " " + pending.toolArguments()
                  + " (" + pending.approvalRequiredReason() + ")");
      } else if (call instanceof DecidedToolCall decided) {
          System.out.println(decided.status() + ": " + decided.toolName() + " " + decided.toolArguments());
      }
  }
  ```
- `content()` and `finalResponse()`: `null`, since there is no answer yet. `intermediateResponses()` ends with the
  LLM response that holds the calls, and `finishReason()` is `TOOL_EXECUTION`.
- `toolExecutions()`: the calls that ran in earlier rounds of the invocation. The calls of the suspended LLM response
  are not in it, not even the allowed ones: they run on resume.

To answer, create a `ToolApprovalResponse` from the request with `decide(...)` (it calls your function once for each
call of `pendingToolCalls()`, in that order),
`approveAll()` or `rejectAll(toolResultText)`, and pass it to the resume method. On resume, the approved and allowed calls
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

Canceling before the claim leaves the suspension available. If a resume fails or you cancel it after
the AI Service removes the suspension but before tool execution begins, the service tries to store
"The call was not completed: the invocation failed or was cancelled" for each unanswered call in chat memory.
Once execution begins, [cancellation cleanup](/tutorials/tools#enabling-compensation)
tries to save the recorded outcomes even if compensation is disabled. A tool error that ends the resume follows
the rules in [When a Tool Error Ends the Call](/tutorials/tools#when-a-tool-error-ends-the-call).
If the application stops during the resume, the calls stay without results. Remove the LLM response
with the calls from chat memory, as shown below.

What was decided is what runs, also when your application changed in the meantime, for example after a deploy. A resume
does not ask the tool call policy or the automatic tool call approver again about the calls of the suspended round: the
decisions made when the invocation was suspended still apply to the calls that were allowed or approved then. To stop a
call that waits for approval, reject it in the response. A resume only checks that the tool of a call is still the same:

- A call that waited for approval and that you approve runs only with a tool from the same source as when the
  invocation was suspended. If its tool now comes from another source (for example another MCP server under the same
  name), did not exist then, or no longer exists, the resume fails with a `ToolApprovalStateException` before anything
  runs. Its `toolApprovalRequest()` holds the suspended calls: reject that call instead.
- A call that the policy allowed or the automatic tool call approver approved does not run when its tool changed since:
  the call was allowed and its tool requires approval now, or the tool comes from another source, or the tool is gone.
  The LLM gets "The tool was not called: it changed since the call was decided" as its result, a `ToolCallDecidedEvent`
  with the outcome `DENIED`, decided by the `POLICY`, reports it, and the resume goes on with the other calls.

The source of a tool is what the AI Service compares. Nothing else about the tool is compared, such as its description
or its parameters:

- For a local tool (a `@Tool` method), the source is the method: its class, name and parameter types.
- For an MCP tool, it is the keys of its MCP servers, for example `DefaultMcpClient.builder().key("github")` (see
  [MCP](/tutorials/mcp#guarding-mcp-tools)). A client without such a key gets a random one that changes at every start,
  so the AI Service does not use it: the tools of that client count as tools of an MCP server, without telling which
  one. A resume after a restart then still works, but a tool that moved to another MCP server without a key is not
  noticed. Set a stable key on each MCP client to tell the servers apart.
- For a programmatic tool (for example one registered with `tools(Map)`), and for a kind of source that your
  application defines, it is only the kind of source.

So a programmatic tool that was replaced by another one under the same name is not noticed. Neither is an MCP tool
that a changed tool name mapper of the `McpToolProvider` now maps to another tool of the same MCP server.

The [hints](#approval-by-what-a-tool-does-tool-hints) of a tool are not compared either. A call that the policy allowed
because of the hints of its tool still runs when the tool lost these hints in the meantime, for example because the
MCP client no longer trusts the hints of its server. The new hints apply from the next round of tool calls.

If the AI Service no longer has the method that suspended (for example after a deploy that renamed it), the resume method
takes its place: its return type, response format and output guardrails apply.

While calls wait for approval, the conversation cannot go on: a new user message to the same chat memory fails with a
`ToolApprovalStateException` whose `kind()` is `CALLS_WAIT_FOR_APPROVAL`. Its `toolApprovalRequest()` holds the
suspended calls, so you can still answer them, for example to drop the suspension when the user moved on:

```java
Result<String> result;
try {
    result = assistant.chat(userMessage);
} catch (ToolApprovalStateException e) {
    if (e.kind() != ToolApprovalStateException.Kind.CALLS_WAIT_FOR_APPROVAL) {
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

The `kind()` of a `ToolApprovalStateException` tells what does not fit, so that your application can react to each
case:

| `kind()` | What happened | `toolApprovalRequest()` | What to do |
|---|---|---|---|
| `CALLS_WAIT_FOR_APPROVAL` | A new message was sent while calls wait for approval. | the suspended calls | Resume first, for example with `rejectAll(...)` as above. |
| `NOTHING_TO_RESUME` | A resume found nothing that waits for approval, for example because it was sent twice, or because it uses another memory id than the suspended invocation. | `null` | Nothing: the calls were answered already. |
| `RESPONSE_DOES_NOT_MATCH` | The `ToolApprovalResponse` does not answer the calls that wait for approval, for example because it was made from the request of an earlier suspension. | the suspended calls | Resume with the request of the suspended invocation, unchanged. |
| `RESUME_IN_PROGRESS` | Another resume of the same suspension is running, for example after a double click. | `null` | Wait for the other resume: its result answers the user. |
| `TOOL_SOURCE_CHANGED` | An approved call would run another tool than when the invocation was suspended (see above). | the suspended calls | Reject the call, for example with `rejectAll(...)`. |
| `CHAT_MEMORY_CHANGED` | The calls that wait for approval are not the calls of the suspended LLM response any more: the chat memory was changed. | `null` | Remove the suspended LLM response, see below. |
| `SUSPENSION_UNREADABLE` | The suspended calls cannot be read, for example because another version of LangChain4j wrote them. | `null` | Remove the suspended LLM response, see below. |

More kinds may be added in later versions, so give a `switch` over `kind()` a `default` branch.

Only for `CHAT_MEMORY_CHANGED` and `SUSPENSION_UNREADABLE`, remove the suspended LLM response from the chat memory to go
on with the conversation, for example through [`ChatMemoryAccess`](/tutorials/ai-services#chat-memory). Remove the last message only when it is the
LLM response with the tool calls, and no answer follows it:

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

For a tool, the annotation `@Tool(requiresApproval = true)` and `requireApprovalFor(...)` have the same effect
(`transferMoney` has both here): use the annotation for a tool whose calls always need approval, and a policy for
rules that depend on the call, the user or the conversation.

For each call, a policy returns one of four `ToolCallPolicyDecision`s:

| Decision | Effect |
|---|---|
| `allow()` | The call runs, unless its tool is marked with `requiresApproval = true`: such a call still must be approved. |
| `deny(toolResultText)` | The call does not run. The LLM gets `toolResultText` as the tool result of the call, instead of running it. |
| `requireApproval()`, `requireApproval(reason)` | The call must be approved; the reason is shown with it. |
| `requireApplicationApproval()`, `requireApplicationApproval(reason)` | The call must be approved by your application, and the automatic [tool call approver](#tool-call-approvers) does not decide about it (see [Only the application decides](#only-the-application-decides)). Without an approver, it works like `requireApproval()`. |

A policy never approves a call. A call that must be approved goes to the automatic
[tool call approver](#tool-call-approvers), if you configured one, and then to your application. Without a policy, an
approver and marked tools, AI Services work as before.

Policies name tools by the name the LLM sees: the `name` of `@Tool`, or the method name when it has none. Names are
matched exactly. When `requireApprovalFor(...)`, `requireApplicationApprovalFor(...)` or `limitCalls(...)` (also inside `strictest(...)`) names a tool that
the AI Service does not have, for example because of a typo or a renamed tool, building the AI Service fails with an
`IllegalConfigurationException` that names the unknown tool and the tools the AI Service has. With a tool provider,
the names are not checked, because its tools are known only when the AI Service runs. Your own policies are not
checked either.

### Built-in policies

| Policy | What it does |
|---|---|
| `ToolCallPolicy.requireApprovalFor("a", "b")` | Calls of the named tools must be approved; others are allowed. |
| `ToolCallPolicy.requireApplicationApprovalFor("a", "b")` | Calls of the named tools must be approved by your application, without a decision of the automatic tool call approver; others are allowed (see [Only the application decides](#only-the-application-decides)). |
| `ToolCallPolicy.requireApprovalForAll()` | Every call must be approved. |
| `ToolCallPolicy.limitCalls("searchWeb", 3)` | The LLM can call `searchWeb` at most 3 times per user message. Later calls are denied with a message naming the limit. Use `limitCalls(name, max, toolResultText)` to customize the message. The count includes denied and rejected calls and survives memory eviction during the invocation, even if a static or dynamic provider returns no tools. A resume can recover only the earlier calls still in memory. A call limit never requires approval, so an AI Service whose only policy is a call limit needs no resume method. |
| `ToolCallPolicy.forEachToolCall((call, request) -> ...)` | Your own decision for each call (see [below](#your-own-policy)). |
| `ToolCallPolicy.strictest(p1, p2, ...)` | Combines policies: for each call, the strictest decision wins (deny, then require approval by the application only, then require approval, then allow). When several policies give the strictest decision for a call, the decision of the first of them (in the order given) is used, with its tool result text or approval reason and its attributes. |
| `ToolCallPolicy.requireApprovalForSideEffects()` | Calls must be approved unless the [hints](#approval-by-what-a-tool-does-tool-hints) of the tool say that it only reads, or that it only adds data and stays inside a closed world. A tool without hints is the worst case, so its calls must be approved. |
| `ToolCallPolicy.requireApprovalUnlessAll(ToolHint.READ_ONLY, ToolHint.CLOSED_WORLD)` | Calls must be approved unless the tool has **all** the given [hints](#approval-by-what-a-tool-does-tool-hints). |

For example, to ask before transfers and allow at most 5 web searches per question:

```java
ToolCallPolicy policy = ToolCallPolicy.strictest(
        ToolCallPolicy.requireApprovalFor("transferMoney"),
        ToolCallPolicy.limitCalls("searchWeb", 5));
```

### Approval by what a tool does: tool hints

Naming every tool that needs approval works for a few tools. With many tools, or with tools that come from an
[MCP](/tutorials/mcp) server, it is easier to say what a tool does, and let a policy decide by that. A tool says it with
**hints**:

```java
class BankTools {

    private final BankService bank; // your own service

    BankTools(BankService bank) {
        this.bank = bank;
    }

    @Tool(description = "Returns the balance of an account", hints = {ToolHint.READ_ONLY, ToolHint.CLOSED_WORLD})
    double getBalance(String accountId) {
        return bank.balance(accountId);
    }

    @Tool(description = "Adds a note to an account", hints = {ToolHint.NON_DESTRUCTIVE, ToolHint.CLOSED_WORLD})
    void addNote(String accountId, String note) {
        bank.addNote(accountId, note);
    }

    @Tool("Transfers money between two accounts")
    void transferMoney(String fromAccountId, String toAccountId, double amount) {
        bank.transfer(fromAccountId, toAccountId, amount);
    }
}

Assistant assistant = AiServices.builder(Assistant.class)
        .chatModel(chatModel)
        .chatMemory(MessageWindowChatMemory.withMaxMessages(20))
        .tools(new BankTools(bank))
        .toolCallPolicy(ToolCallPolicy.requireApprovalForSideEffects())
        .build();
```

Here `getBalance` and `addNote` run without approval, and every call of `transferMoney` must be approved.

Hints work the other way round from `@Tool(requiresApproval = true)` and `requireApprovalFor(...)`:

| | You mark... | A tool you did not mark... |
|---|---|---|
| `requiresApproval = true`, `requireApprovalFor(...)` | the tools whose calls must be approved | runs without approval |
| hints, with `requireApprovalForSideEffects()` or `requireApprovalUnlessAll(...)` | the tools that are safe | must be approved |

So with hints, a tool that you forget to mark, or a new tool, must be approved; with `requiresApproval`, it runs.
Mark the risky tools when only a few known tools need approval. Use hints when most tools need approval, or when the
tools are not known in advance, for example tools from an MCP server or a tool provider.

Hints alone change nothing: only a policy that reads them, such as `requireApprovalForSideEffects()`, uses them.
Without such a policy, a tool with hints runs like any other tool. Both ways can be used together: a tool with
`requiresApproval = true` must always be approved, whatever its hints say.

There are three hints. They are the same three facts as the tool annotations of MCP:

| `ToolHint` | The tool... | MCP tool annotation | MCP default |
|---|---|---|---|
| `READ_ONLY` | does not modify its environment: it only reads or computes. For example, a tool that returns a balance or searches the web. | `readOnlyHint: true` | `false` |
| `NON_DESTRUCTIVE` | performs only additive updates: it may add data, but never deletes or overwrites anything. For example, a tool that adds a note. An overwrite is destructive, also of one value: a tool that sets a status or changes an address is not `NON_DESTRUCTIVE`. | `destructiveHint: false` | `true` |
| `CLOSED_WORLD` | has a closed domain of interaction: it does not interact with an open world of external entities. For example, the world of a web search tool is open, whereas that of a memory tool is not. | `openWorldHint: false` | `true` |

Each hint is a **safe claim**: it says that the tool is safe in one way. A tool without hints is the worst case: it
may change, delete or overwrite data, and may reach the outside world. So a hint you forget leads to more approvals,
never to fewer. MCP works the same way: a missing annotation means its default, which is the worst case. This is why
the names of the hints are the safe side of the MCP annotations: `NON_DESTRUCTIVE` is `destructiveHint: false`, and
`CLOSED_WORLD` is `openWorldHint: false`.

A tool with `READ_ONLY` also has `NON_DESTRUCTIVE`: a tool that changes nothing does not delete or overwrite anything
either. `AiServiceTool.hints()` returns the hints of a tool, with `NON_DESTRUCTIVE` added in this case.

LangChain4j does not check the hints: a tool marked `READ_ONLY` that deletes data still deletes it. Give a hint only
when it is true for every call of the tool, whatever its arguments. Not destructive does not mean harmless: sharing a
document, granting a role or placing an order only adds data. The hints are not sent to the LLM.

For a tool that is not a `@Tool` method, set the hints on the builder. Hints set there replace the hints of the
`@Tool` method that the tool runs:

```java
AiServiceTool tool = AiServiceTool.builder()
        .toolSpecification(toolSpecification)
        .toolExecutor(toolExecutor)
        .hints(ToolHint.READ_ONLY)
        .build();
```

The tools of an `McpToolProvider` get their hints from the tool annotations of their MCP server, but only when the
client trusts the hints of its server (see [Approving MCP tool calls](/tutorials/mcp#approving-mcp-tool-calls)).

Two policies decide by the hints:

- `ToolCallPolicy.requireApprovalForSideEffects()`: a call runs without approval when its tool is `READ_ONLY`, or both
  `NON_DESTRUCTIVE` and `CLOSED_WORLD`. Every other call must be approved. This follows the meaning of the MCP
  annotations: a read-only tool changes nothing, and a non-destructive tool of a closed world only adds to data inside
  its own domain.
- `ToolCallPolicy.requireApprovalUnlessAll(hints...)`: a call runs without approval only when its tool has **all** the
  given hints. For example, `requireApprovalUnlessAll(ToolHint.READ_ONLY, ToolHint.CLOSED_WORLD)` lets only the tools
  that read and stay inside a closed world run. Each hint in the list makes the policy stricter: removing one lets more
  calls run without approval. The list cannot be empty.

| Hints of the tool | `requireApprovalForSideEffects()` | `requireApprovalUnlessAll(READ_ONLY, CLOSED_WORLD)` |
|---|---|---|
| `READ_ONLY`, `CLOSED_WORLD` (a balance) | runs | runs |
| `READ_ONLY` (a web search) | runs | must be approved |
| `NON_DESTRUCTIVE`, `CLOSED_WORLD` (adding a note) | runs | must be approved |
| `NON_DESTRUCTIVE` (sending an email) | must be approved | must be approved |
| none (a transfer) | must be approved | must be approved |

The approval reason says what the tool may do, for example "The tool may change data (no READ_ONLY hint) and may reach
the outside world (no CLOSED_WORLD hint)."

:::caution
Under `requireApprovalForSideEffects()`, a read-only tool runs without approval also when it reaches the outside
world, as a web search or fetching a URL does. It changes nothing, but its arguments can carry data from the
conversation to a third party, and what it returns can contain instructions for the LLM. To require approval for these
calls too, use the stricter policy:

```java
ToolCallPolicy policy = ToolCallPolicy.requireApprovalUnlessAll(ToolHint.NON_DESTRUCTIVE, ToolHint.CLOSED_WORLD);
```

Or add the tool by name:

```java
ToolCallPolicy policy = ToolCallPolicy.strictest(
        ToolCallPolicy.requireApprovalForSideEffects(),
        ToolCallPolicy.requireApprovalFor("searchWeb"));
```
:::

A call of a tool that the AI Service does not know (the LLM made up its name) is allowed by both policies: there is
no tool to run, so the AI Service handles it as every call of an unknown tool.

Your own policy can read the hints too, from `call.tool().hints()`. Each hint is a safe claim, so check that the hint
is **missing** before you require approval:

```java
ToolCallPolicy policy = ToolCallPolicy.forEachToolCall((call, request) -> {
    AiServiceTool tool = call.tool();
    if (tool == null || tool.hints().contains(ToolHint.CLOSED_WORLD)) {
        return ToolCallPolicyDecision.allow();
    }
    return ToolCallPolicyDecision.requireApproval("The tool may reach the outside world");
});
```

### Your own policy

The simplest way to write your own policy is to decide each call on its own with `ToolCallPolicy.forEachToolCall(...)`:

```java
ToolCallPolicy policy = ToolCallPolicy.forEachToolCall((call, request) ->
        call.toolName().equals("transferMoney")
                && !(call.toolArgumentsAsMap().get("amount") instanceof Number amount && amount.doubleValue() <= 1_000)
                ? ToolCallPolicyDecision.requireApproval("Large transfer, or an amount that cannot be read")
                : ToolCallPolicyDecision.allow());
```

The `call` is a `RequestedToolCall`: a call the LLM requested in its response, before any decision about it. It has
`toolName()`, `toolArguments()` (the arguments as a JSON string, `null` when the call has none), `toolArgumentsAsMap()`
(the same arguments parsed into a read-only map, empty when the call has none) and `tool()` (the tool, or `null` when the LLM made up a tool name). The arguments come from the LLM:
a value can be missing or have another type, so the policy above requires approval for an amount that is not a
number. Never search the JSON string. `toolArgumentsAsMap()` throws a `ToolArgumentsException` when the LLM wrote arguments
that are not a JSON object, and a policy that throws fails the invocation (see below). A tool input guardrail is the
place to validate or rewrite one call; a policy decides what may run, also by looking at several calls or at the
conversation.

The second argument is the `ToolCallPolicyRequest` of the whole LLM response: the calls (`toolCalls()`),
the tools (`toolByName(name)`), the LLM response (`aiMessage()`), the conversation before it (`messages()`) and the
context of the invocation (`invocationContext()`, with the memory id and the `InvocationParameters`). Use the
invocation parameters to decide by user, for example to let only administrators delete accounts:

```java
ToolCallPolicy policy = ToolCallPolicy.forEachToolCall((call, request) ->
        call.toolName().equals("deleteAccount")
                && !"admin".equals(request.invocationContext().invocationParameters().get("role"))
                ? ToolCallPolicyDecision.deny("Only administrators can delete accounts.")
                : ToolCallPolicyDecision.allow());
```

This policy only allows or denies calls, but a `forEachToolCall(...)` policy counts as a policy that can require approval
(`canRequireApproval()` returns `true`). So the AI Service needs everything a suspension needs, such as a chat memory
and a resume method (see [Requirements and limitations](#requirements-and-limitations)). A policy that only allows or
denies can implement `ToolCallPolicy` and return `false` from `canRequireApproval()` instead (see below).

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

One policy instance serves every invocation of the AI Service, also several at the same time, so a policy must be
thread-safe. Do not keep the state of one invocation in its fields: use the `InvocationParameters` of the invocation
(`request.invocationContext().invocationParameters()`) instead. The same applies to an automatic tool call approver.

For audits, a decision can carry attributes, which the `ToolCallDecidedEvent` of the call reports (or the
`ToolCallEscalatedEvent`, for a decision that requires approval; see
[Observability](#observability)):

```java
ToolCallPolicyDecision.deny("Only administrators can delete accounts.").withAttributes(Map.of("rule", "admins only"));
```

## Tool call approvers

A `ToolCallApprover` is an automatic approver: your code or a model approves or rejects the calls that must be
approved, without a person and without suspending the invocation, or escalates them to your application. Only a call
that it escalates goes to your application, and then the AI Service suspends. It decides only about these calls: the calls the policy requires approval for (except the
calls it leaves to [your application alone](#only-the-application-decides)), and the calls of marked tools. To let it decide every call, set `ToolCallPolicy.requireApprovalForAll()` as the policy. An approver
that no call can ever reach fails the build of the AI Service: without a tool provider, a policy and the marked tools
must leave at least one call to it, not only to your application alone. For each call, it returns one of three `ToolCallApproverDecision`s:

| Decision | Effect |
|---|---|
| `approve()` | The call runs, without asking anyone. |
| `reject(toolResultText)` | The call does not run. The LLM gets `toolResultText` as the tool result of the call, instead of running it. |
| `escalate()`, `escalate(reason)` | A person decides: the AI Service suspends, as without an approver. The reason replaces the one of the policy. |

The order is always the same: tool input guardrails, then the policy, then the automatic tool call approver, then your
application. So an approver can never let through a call that the policy denied. For example, to approve transfers up to
50 EUR and ask a person about the others:

```java
Assistant assistant = AiServices.builder(Assistant.class)
        .chatModel(chatModel)
        .chatMemory(MessageWindowChatMemory.withMaxMessages(20))
        .tools(new BankTools())
        .toolCallPolicy(ToolCallPolicy.requireApprovalFor("transferMoney"))
        .toolCallApprover(ToolCallApprover.forEachToolCall((call, request) ->
                call.toolArgumentsAsMap().get("amount") instanceof Number amount && amount.doubleValue() <= 50
                        ? ToolCallApproverDecision.approve()
                        : ToolCallApproverDecision.escalate("Transfer over 50 EUR, or of an unknown amount")))
        .build();
```

The arguments come from the LLM, so this approver approves only a transfer with an amount it could read: a missing
amount, or one that is not a number, goes to a person. `toolArgumentsAsMap()` throws a `ToolArgumentsException` when the
LLM wrote arguments that are not a JSON object, and an approver that throws fails the invocation.

The call is a `PendingToolCall`, the same type your application gets in a `ToolApprovalRequest`, so the code that
approves calls automatically and the code that shows them to a person read calls the same way. The second argument,
a `ToolCallApproverRequest`, has the calls to decide about (`pendingToolCalls()`), the calls that were already
decided (`decidedToolCalls()`, also the calls a guardrail blocked), every call of the LLM response with its status so
far (`toolCalls()`: the same calls your application gets in a `ToolApprovalRequest`, also the calls that only your
application decides), the tools, the conversation and the context of the invocation.

To decide about the calls together, implement `ToolCallApprover` itself: `decide(request)` returns one decision per
call of `pendingToolCalls()`, in the same order, as a `ToolCallApproverResult` (`ToolCallApproverResult.from(...)`).
As for a policy, an approver that throws, returns `null`, or returns a different number of decisions fails the
invocation, and one approver instance serves every invocation, so it must be thread-safe.

The `ToolCallDecidedEvent` of a call the approver approved or rejected says `DecidedBy.APPROVER`, with the attributes
of the approver's decision. A call it rejected next to calls that wait for a person is in the `ToolApprovalRequest`
as a `DecidedToolCall` with the status `REJECTED`.

### Only the application decides

Sometimes an automatic tool call approver may decide about most calls that need approval, but never about some of them:
a person, or your application, must decide. A policy says so with `requireApplicationApproval()`, or, by tool name, with
`ToolCallPolicy.requireApplicationApprovalFor(...)`. For example, with a `deleteAccount` tool added to `BankTools`, a
reviewer LLM decides about transfers, and nobody but the application decides about deleting an account:

```java
Assistant assistant = AiServices.builder(Assistant.class)
        .chatModel(chatModel)
        .chatMemory(MessageWindowChatMemory.withMaxMessages(20))
        .tools(new BankTools())
        .toolCallPolicy(ToolCallPolicy.strictest(
                ToolCallPolicy.requireApprovalFor("transferMoney"),
                ToolCallPolicy.requireApplicationApprovalFor("deleteAccount")))
        .toolCallApprover(new ChatModelToolCallApprover(reviewerModel))
        .build();
```

The reviewer decides about `transferMoney`. A call of `deleteAccount` always suspends the AI Service and goes to your
application, as if the automatic tool call approver had escalated it. For your own rules, return the decision from a policy of your own:

```java
ToolCallPolicy policy = ToolCallPolicy.forEachToolCall((call, request) ->
        call.toolName().equals("deleteAccount")
                ? ToolCallPolicyDecision.requireApplicationApproval("Only the account owner may delete the account")
                : ToolCallPolicyDecision.allow());
```

The approver still sees such a call in `ToolCallApproverRequest.toolCalls()`, as a `PendingToolCall` with the reason,
so that it can take it into account when it decides about the other calls. But the call is neither in
`pendingToolCalls()` nor in `decidedToolCalls()`, and the approver gives no decision for it: an approver that returns a decision for it
returns too many decisions, and the invocation fails. When the AI Service has no approver, `requireApplicationApproval()`
works like `requireApproval()`.

The call of a marked tool (`@Tool(requiresApproval = true)`) can be decided by the automatic tool call approver, unless a policy leaves it
to your application alone: then only your application decides. The `ToolApprovalRequest` your application gets, and its
JSON, are the same as for any other call that waits for approval. The `ToolCallEscalatedEvent` says
`ToolCallEscalatedEvent.EscalatedBy.POLICY`, as for a call that requires approval when there is no approver.

## Asynchronous, streaming and reactive AI Services

Asynchronous (`CompletableFuture`), streaming (`TokenStream`) and reactive (`Flow.Publisher`) AI Services call
`decideAsync(...)`, which must not block. The built-in policies implement it, `forEachToolCall(...)` included, and so does
`ToolCallApprover.forEachToolCall(...)`. A lambda does not: by default,
`decideAsync(...)` fails with an `AsyncNotSupportedException`, so the invocation fails instead of blocking. A policy
that does no blocking I/O can implement it with its `decide(...)`:

```java
class LargeTransferPolicy implements ToolCallPolicy {

    @Override
    public ToolCallPolicyResult decide(ToolCallPolicyRequest request) {
        return ToolCallPolicyResult.from(request.toolCalls().stream()
                .map(call -> call.toolName().equals("transferMoney")
                        && !(call.toolArgumentsAsMap().get("amount") instanceof Number amount
                                && amount.doubleValue() <= 1_000)
                        ? ToolCallPolicyDecision.requireApproval("Large transfer, or an amount that cannot be read")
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

An approver works the same way, with its own `decide(...)` and `decideAsync(...)`. Take extra care with an approver:
the AI Service asks it only when a call must be approved, so an approver without `decideAsync(...)` fails only on the
first such call, which can be rare. Building the AI Service does not detect it. Use
`ToolCallApprover.forEachToolCall(...)`, or implement `decideAsync(...)`, and test at least one call that needs
approval.

When the invocation is cancelled (for example with `cancel(true)` on its future) while a policy or an approver is
still deciding, the future that their `decideAsync(...)` returned is cancelled too, so an implementation that calls a
model or a remote service can stop that work. No call of that LLM response runs, and nothing waits for approval.

The [tool input guardrails](/tutorials/tool-guardrails) run before the policy decides, so that it sees the arguments
as the guardrails let them through. These AI Services run them without blocking too, with `validateAsync(...)`: also
a `TokenStream`, which otherwise uses `validate(...)`. So with a `TokenStream` and a policy, or a tool marked with
`requiresApproval = true`, an input guardrail that implements only `validate(...)` fails the invocation (see
[Non-blocking and reactive modes](/tutorials/tool-guardrails#non-blocking-and-reactive-modes)).

## Letting a model decide

Asking a person for every risky call can be tiresome. Four built-in classes let a model take part: two policies
decide which calls need a person, and two automatic tool call approvers approve calls on behalf of a person.

| Class | The model answers | Typical use |
|---|---|---|
| `DecisionModelToolCallPolicy` | "Should a person confirm this call?" | Send only the risky calls to a person; the others run. |
| `ChatModelToolCallPolicy` | Allow, or require approval (or deny, if you allow it), with a reason, following your rules in plain words | Send to a person only the calls your rules name, with any chat model. |
| `DecisionModelToolCallApprover` (an approver) | "Did the user clearly ask for this call?" | Approve on behalf of a person the calls that need an approval but are clearly fine. |
| `ChatModelToolCallApprover` (an approver) | Approve, or escalate to a person (or reject, if you allow it), with a reason | A second LLM reviews the calls of the first one. |

The `DecisionModel...` classes use a [decision model](/tutorials/decision-models): a model that answers yes/no
questions with a probability, fast and at a low cost. The `ChatModel...` classes use any
[chat model](/tutorials/chat-and-language-models) and give a reason for each call, but they are slower and cost more.

For each class, the constructor `new X(model)` uses all the defaults, for example
`new DecisionModelToolCallPolicy(decisionModel)`. To change them, use `X.builder()`, for example
`DecisionModelToolCallPolicy.builder()`.

:::caution
A model can be wrong, and an attacker can try to talk it into a decision, for example with instructions hidden in an
email or a web page that the LLM reads. These policies and approvers reduce how often a person is asked; they are not
a security boundary. Approve automatically only calls whose mistakes you can afford, and keep the permissions of your
tools as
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
put to it as a question and waits for approval. The conversation still holds the arguments the LLM sent for every
call of the response, also for a call that a guardrail blocked or changed (see [Security notes](#security-notes)).
With [RAG](/tutorials/rag), the user message is sent as the user wrote it, followed by the retrieved content
inside `<retrieved_content>` tags, with a note that the user did not write it, so that a document does not speak as
the user; the user's text and each retrieved text are shortened on their own. To change this text, set a
`retrievedContentTemplate(...)` with the variables `{{userMessage}}` (what the user wrote) and `{{documents}}` (the
retrieved texts, each inside `<document>` tags). With `markRetrievedContent(false)`, the user message is sent as it
is stored in the chat memory, with the retrieved content not marked; a `retrievedContentTemplate(...)` is then not
used, so building the policy fails when it is set. If the decision model fails, every call
of the response waits for approval; with `fallbackStrategy(DecisionModelToolCallPolicy.FallbackStrategy.FAIL)`, the invocation fails instead. An
error in the configuration of the decision model, such as an invalid API key, an unknown model or a missing model
name, always fails the invocation, so that it does not go unnoticed
(see [which errors](/tutorials/decision-models#when-the-decision-model-fails)). The
policy can also deny calls that go against what the user asked, with a second question: set a `denyThreshold(...)`
(the question and the text the LLM gets can be changed too).

The number of messages (`maxMessages(...)`), their length (`maxMessageLength(...)`) and which messages are sent
(`messageFilter(...)`) can be changed, on all four classes. Two things to know about what the reviewing model gets:

- It does not see the text of the LLM's replies, only their tool calls, also from earlier turns. A plan that the LLM
  wrote in text and the user confirmed with "yes" is not visible to it, so such a call goes to a person.
- The reviewed part of the conversation (the system messages and up to `maxMessages` messages) is sent to the provider
  of the reviewing model. For stable decisions, set a low temperature on the reviewing model.

### Your rules in plain words: `ChatModelToolCallPolicy`

```java
ToolCallPolicy policy = ChatModelToolCallPolicy.builder()
        .chatModel(checkingModel)
        .instructions("A person must confirm a call that sends an email outside example.com"
                + " or moves more than 100 EUR. Every other call may run.")
        .build();
```

A chat model checks every call of the LLM response against your instructions and answers for each call: allow (the
call runs), or require approval (the call waits for a person, with the chat model's reason as `approvalRequiredReason()`).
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
arguments a tool input guardrail restructured is not put to it as a question and waits for approval, and a call of a
tool marked with `requiresApproval = true` waits for approval even when the chat model allows it. If the chat model
fails or its
answer cannot be read, every call of the response waits for approval; with `fallbackStrategy(ChatModelToolCallPolicy.FallbackStrategy.FAIL)`,
the invocation fails instead. An error in the configuration of the chat model, such as an invalid API key or an
unknown model, always fails the invocation. The user message, the line that shows each call, the user message with retrieved
content and the text for a denied call (`denyToolResultTemplate(...)`) can be changed, as for the
`ChatModelToolCallApprover` below.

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
0.8 (set another value with `approveThreshold(...)`); when the approver is not sure, a person decides. A person also decides a call whose arguments a tool input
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
`approvalRequiredReason()`). The reviewer can also answer `DENY`, in its own reply format. The approver rejects such a call
only with `rejectCalls(true)`; otherwise a person decides, since the reviewer can be wrong. To let it reject calls on
its own (the call does not run, and the LLM of the AI Service gets the reviewer's reason as the result), enable it:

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
the user message with retrieved content (`retrievedContentTemplate(...)` and `markRetrievedContent(...)`, as above) and the text for a rejected call
(`rejectToolResultTemplate(...)`, used with `rejectCalls(true)`) can be changed. If the reviewer fails or its answer
cannot be read, the calls wait for a person; with `fallbackStrategy(ChatModelToolCallApprover.FallbackStrategy.FAIL)`, the invocation fails
instead. An error in the configuration of the chat model, such as an invalid API key or an unknown model, always
fails the invocation. The same applies to the `DecisionModelToolCallApprover` when its decision model fails.
Use a capable model, other than the one of the AI Service if you can.

Each decision of these policies and approvers carries what the model said, for audits, in its attributes: the
probability of the
answer (`DecisionModelToolCallPolicy.REQUIRE_APPROVAL_PROBABILITY_ATTRIBUTE` and, with a `denyThreshold(...)`,
`DecisionModelToolCallPolicy.DENY_PROBABILITY_ATTRIBUTE`; `DecisionModelToolCallApprover.APPROVE_PROBABILITY_ATTRIBUTE`
and, with a `rejectThreshold(...)`, `DecisionModelToolCallApprover.REJECT_PROBABILITY_ATTRIBUTE`) or the reason the chat model gave
(`ChatModelToolCallPolicy.MODEL_REASON_ATTRIBUTE`, `ChatModelToolCallApprover.MODEL_REASON_ATTRIBUTE`). When the
check with the model failed and the policy or approver fell back, its decisions carry the class name of the failure
instead (`MODEL_FAILURE_ATTRIBUTE` of each of the four classes, for example
`"dev.langchain4j.exception.TimeoutException"`), so that an audit can tell these calls from the others. A call that
waits for approval because the check of a policy failed gets the approval reason "The call could not be checked
automatically: the check with the model failed."; a call that an approver escalates because its check failed keeps the
approval reason of the policy. The `ToolCallDecidedEvent` of an allowed, denied, approved or rejected call reports the
attributes, and the `ToolCallEscalatedEvent` of a call the policy requires approval for or the approver escalates.

All four work with every kind of AI Service; asynchronous, streaming (`TokenStream`) and reactive AI Services call
the model without blocking, which the model must support (see the providers in
[Non-blocking AI Services](/tutorials/non-blocking)): `decideAsync(...)` for the decision models, and `chatAsync(...)`
for the chat models of `ChatModelToolCallPolicy` and `ChatModelToolCallApprover`. With a model that does not support
it, the invocation fails with an `AsyncNotSupportedException` instead of leaving the calls to a person. Each makes at
least one more request to its model per LLM response with tool calls (two with both a triage policy and an approver, and more when
`maxToolCallsPerDecisionRequest` of the `DecisionModel...` classes splits the calls); their tokens are reported to the listeners of that model, not in `Result.tokenUsage()`. In
asynchronous, streaming and reactive AI Services, a policy can run on another thread than the one that called the AI
Service, without your thread-bound context (such as a security context): pass what it needs with
`InvocationParameters`. The default thresholds were measured with one decision model: check them with yours.

An approver changes nothing on its own when no call must be approved: without a policy that requires approval and
without marked tools, every call runs. The chat model policies and approvers send images, audio, video and PDF files
of the conversation only as markers such as `[image 1]`.

### Texts you can replace

Every text that these policies and approvers send to their model, and every text the LLM of the AI Service gets for a
call they deny or reject, can be replaced on their builder. The defaults are public constants, so you can read them,
or extend them instead of writing your own from scratch:

| Class | Builder method | Variables | Default |
|---|---|---|---|
| `DecisionModelToolCallPolicy` | `requireApprovalQuestion(...)` | `{{call}}`, `{{name}}`, `{{id}}`, `{{position}}`, `{{description}}` | `DEFAULT_REQUIRE_APPROVAL_QUESTION` |
| | `denyQuestion(...)`, only with `denyThreshold(...)` | the same | `DEFAULT_DENY_QUESTION` |
| | `denyToolResultText(...)`, only with `denyThreshold(...)` | | `DEFAULT_DENY_TOOL_RESULT_TEXT` |
| | `retrievedContentTemplate(...)` | `{{userMessage}}`, `{{documents}}` | `DEFAULT_RETRIEVED_CONTENT_TEMPLATE` |
| `DecisionModelToolCallApprover` | `approveQuestion(...)` | `{{call}}`, `{{name}}`, `{{id}}`, `{{position}}`, `{{description}}` | `DEFAULT_APPROVE_QUESTION` |
| | `rejectQuestion(...)`, only with `rejectThreshold(...)` | the same | `DEFAULT_REJECT_QUESTION` |
| | `rejectToolResultText(...)`, only with `rejectThreshold(...)` | | `DEFAULT_REJECT_TOOL_RESULT_TEXT` |
| | `retrievedContentTemplate(...)` | `{{userMessage}}`, `{{documents}}` | `DEFAULT_RETRIEVED_CONTENT_TEMPLATE` |
| `ChatModelToolCallPolicy` | `instructions(...)` | | `DEFAULT_INSTRUCTIONS` |
| | `userMessageTemplate(...)` | `{{conversation}}`, `{{toolCalls}}` | `DEFAULT_USER_MESSAGE_TEMPLATE` |
| | `toolCallTemplate(...)` | `{{number}}`, `{{name}}`, `{{description}}`, `{{arguments}}` | `DEFAULT_TOOL_CALL_TEMPLATE` |
| | `denyToolResultTemplate(...)`, only with `denyCalls(true)` | `{{reason}}` | `DEFAULT_DENY_TOOL_RESULT_TEMPLATE` |
| | `retrievedContentTemplate(...)` | `{{userMessage}}`, `{{documents}}` | `DEFAULT_RETRIEVED_CONTENT_TEMPLATE` |
| `ChatModelToolCallApprover` | `instructions(...)` | | `DEFAULT_INSTRUCTIONS` |
| | `userMessageTemplate(...)` | `{{conversation}}`, `{{toolCalls}}` | `DEFAULT_USER_MESSAGE_TEMPLATE` |
| | `toolCallTemplate(...)` | `{{number}}`, `{{name}}`, `{{description}}`, `{{arguments}}` | `DEFAULT_TOOL_CALL_TEMPLATE` |
| | `rejectToolResultTemplate(...)`, only with `rejectCalls(true)` | `{{reason}}` | `DEFAULT_REJECT_TOOL_RESULT_TEMPLATE` |
| | `retrievedContentTemplate(...)` | `{{userMessage}}`, `{{documents}}` | `DEFAULT_RETRIEVED_CONTENT_TEMPLATE` |

The constants are in the class of the row, unless the row names another class. A text marked "only with" fails the
build without that setting, since it would never be used. The builder methods of each class explain in their Javadoc
which variables a text must contain.

Two texts that the LLM can get as a tool result cannot be replaced. Both are for rare cases after a suspension:
"The tool was not called: it changed since the call was decided", when an allowed or approved call does not run on
resume because its tool changed, and "The call was not completed: the invocation failed or was cancelled", for each call
without a result after a resume that failed or was cancelled.

## Policies or approvers?

A policy and an automatic tool call approver answer different questions:

- The **policy** answers "may this call run, must it not run, or must it be approved?". It is the gate: it decides
  every call, and it can make a call wait for approval or stop it, but it can never approve a call.
- The **automatic tool call approver** answers "can I approve this call, so that no person needs to?". It acts for the
  person: it decides only about the calls that must be approved, and it can let them run, stop them, or leave them to a
  person.

| | Tool call policy | Automatic tool call approver |
|---|---|---|
| Question | Does this call need approval? | Can I approve this call instead of a person? |
| Decides about | Every call of the LLM response (except calls a guardrail blocked and the calls of a tool search's own search tool) | Only the calls that must be approved, except the calls a policy leaves to your application alone |
| Sees | The calls it decides about, as `RequestedToolCall` | Every call of the LLM response with what was decided about it so far, as `ToolCallWithStatus` (`PendingToolCall` or `DecidedToolCall`) |
| Answers | `allow()`, `deny(toolResultText)`, `requireApproval(reason)`, `requireApplicationApproval(reason)` | `approve()`, `reject(toolResultText)`, `escalate(reason)` |
| Can make a call run without a person | Only a call that needs no approval (not a call of a marked tool) | Yes: that is its purpose |
| Can stop a call | Yes (`deny`) | Yes (`reject`), only a call that must be approved |
| When it is not sure | Requires approval | Escalates to a person |
| Without it | Only the calls of marked tools must be approved | Every call that must be approved goes to your application |
| Combine several | `ToolCallPolicy.strictest(...)`: the strictest decision wins, so a combination can only be stricter | One approver per AI Service; combine the logic in your own approver |

Recommendations:

- **Start simple.** Mark the tools that always need approval (`@Tool(requiresApproval = true)`), or name them with
  `ToolCallPolicy.requireApprovalFor(...)`. Add more only when the people who approve are asked too often or too
  rarely.
- **Put hard rules in a policy, in plain code.** "Only administrators may delete accounts", "at most 5 web searches per
  question": these are rules, not judgements, so deny such calls in a policy. A deny of the policy is final: no
  automatic tool call approver and no person can let the call run.
- **Use a policy to decide what needs a person, and an automatic tool call approver to decide what a person can skip.**
  If too many calls reach a person and most of them are clearly fine, add an approver for these calls, rather than
  allowing more in the policy: the policy still marks the risky calls, and the approver takes only the clear cases.
- **To let through some calls that another policy requires approval for, use an approver.** `strictest(...)` can only
  make a combination stricter, so a policy cannot loosen a built-in policy such as
  `ToolCallPolicy.requireApprovalForSideEffects()`.
- **An automatic tool call approver acts in the name of a person, so make it at least as careful as that person.**
  Approve only what you could check: a known amount, a known recipient, a tool that is safe in your application.
  Escalate everything else.
- **A model does not replace a rule.** Models can be wrong or talked into an answer. Use the model-based policies and
  approvers to reduce how often a person is asked, next to a policy with your hard rules, never instead of it.

Common combinations:

| Combination | Who decides | Good for |
|---|---|---|
| Marked tools only, or `requireApprovalFor(...)` | A person decides every call of these tools | Few risky tools, and a person who is always there |
| A policy with rules in code | The policy denies or requires approval by tool, argument, user or count; a person decides the rest | Rules that you can write down |
| A policy and an approver with rules in code | The policy marks the risky calls; the approver approves the clear cases; a person decides the rest | Many calls that need approval, most of them clearly fine |
| `DecisionModelToolCallPolicy` or `ChatModelToolCallPolicy` | A model picks the calls a person must see | Many tools, where marking each one is too coarse |
| `requireApprovalForAll()` and `ChatModelToolCallApprover` | A second LLM reviews every call; a person decides what it escalates | A reviewer for every call, with a person as a backup |
| `requireApprovalFor(...)` with `requireApplicationApprovalFor(...)`, and an approver | The approver decides about the first tools; the application alone decides about the others | A few tools that nobody but a person may approve |
| A model-based policy and a model-based approver | One model picks the risky calls, the other approves the ones the user clearly asked for | The fewest questions to a person, if mistakes are affordable |

### Examples

The examples below use a `BankTools` class with tools named `getBalance`, `transferMoney`, `deleteAccount`,
`searchWeb` and `sendEmail` (a policy that names a tool the AI Service does not have fails the build of the AI
Service). Some examples decide by who the user is: the application passes this in `InvocationParameters`, to the
method that starts the invocation and again to the resume method (see [The resume method](#the-resume-method)):

```java
interface Assistant {

    Result<String> chat(@UserMessage String userMessage, InvocationParameters parameters);

    Result<String> resume(ToolApprovalResponse response, InvocationParameters parameters);
}
```

<details>
<summary>1. Ask before transfers, and let only administrators delete accounts (a policy only)</summary>

Both rules are hard rules, so a policy decides them. The role comes from the `InvocationParameters` of the invocation,
which your application sets, for example from the signed-in user:

```java
ToolCallPolicy policy = ToolCallPolicy.forEachToolCall((call, request) -> {
    String role = request.invocationContext().invocationParameters().get("role");
    if (call.toolName().equals("deleteAccount") && !"admin".equals(role)) {
        return ToolCallPolicyDecision.deny("Only administrators can delete accounts.");
    }
    if (call.toolName().equals("transferMoney")) {
        return ToolCallPolicyDecision.requireApproval("Transfers are confirmed by the account owner");
    }
    return ToolCallPolicyDecision.allow();
});

Assistant assistant = AiServices.builder(Assistant.class)
        .chatModel(chatModel)
        .chatMemory(MessageWindowChatMemory.withMaxMessages(20))
        .tools(new BankTools())
        .toolCallPolicy(policy)
        .build();

Result<String> result = assistant.chat("Delete my account", InvocationParameters.from(Map.of("role", "customer")));
```

The LLM gets "Only administrators can delete accounts." as the result of `deleteAccount`, and can tell the user.
No person is asked about it.

</details>

<details>
<summary>2. Limit web searches and ask before emails (built-in policies)</summary>

```java
ToolCallPolicy policy = ToolCallPolicy.strictest(
        ToolCallPolicy.limitCalls("searchWeb", 5),
        ToolCallPolicy.requireApprovalFor("sendEmail"));
```

The sixth search of one user message is denied, and every email waits for a person. Without the
`requireApprovalFor(...)` part and without marked tools, no call could ever wait for approval, and the AI Service
would not need a resume method.

</details>

<details>
<summary>3. Approve small transfers to saved payees without asking (a policy and an approver)</summary>

Every transfer must be approved, but the approver approves the clear cases: a payee the user saved before, and an
amount of at most 100 EUR. The application passes the saved payees in the `InvocationParameters`:

```java
ToolCallApprover approver = ToolCallApprover.forEachToolCall((call, request) -> {
    Set<String> savedPayees =
            request.invocationContext().invocationParameters().getOrDefault("savedPayees", Set.of());
    Map<String, Object> arguments = call.toolArgumentsAsMap();
    boolean savedPayee = arguments.get("recipient") instanceof String recipient && savedPayees.contains(recipient);
    boolean small = arguments.get("amount") instanceof Number amount && amount.doubleValue() <= 100;
    return savedPayee && small
            ? ToolCallApproverDecision.approve()
            : ToolCallApproverDecision.escalate("A new payee, or more than 100 EUR");
});

Assistant assistant = AiServices.builder(Assistant.class)
        .chatModel(chatModel)
        .chatMemory(MessageWindowChatMemory.withMaxMessages(20))
        .tools(new BankTools())
        .toolCallPolicy(ToolCallPolicy.requireApprovalFor("transferMoney"))
        .toolCallApprover(approver)
        .build();

Result<String> result = assistant.chat(
        "Send 20 EUR to Bob", InvocationParameters.from(Map.of("savedPayees", Set.of("Bob", "Alice"))));
```

Why not a policy that allows these transfers? If `transferMoney` is marked with `@Tool(requiresApproval = true)`, a
policy cannot let its calls run: only an automatic tool call approver or a person can approve them. Also, the approver
keeps the two questions apart: the policy says which calls need approval, the approver says which of them a person can
skip. The `ToolCallDecidedEvent` of each call then says who let it run (`DecidedBy.APPROVER`), which helps in audits.

</details>

<details>
<summary>4. Escalate when something else in the same response looks wrong (an approver that sees every call)</summary>

The approver sees every call of the LLM response, also the calls that need no approval and the calls a tool input
guardrail blocked. Here, it approves small transfers, but not when a guardrail blocked another call of the same
response, because such a response can come from instructions hidden in a document or an email:

```java
ToolCallApprover approver = ToolCallApprover.forEachToolCall((call, request) -> {
    boolean anotherCallWasBlocked = request.toolCalls().stream()
            .anyMatch(other -> other.status() == ToolCallWithStatus.Status.BLOCKED_BY_GUARDRAIL);
    if (anotherCallWasBlocked) {
        return ToolCallApproverDecision.escalate("A guardrail blocked another call of the same response");
    }
    return call.toolArgumentsAsMap().get("amount") instanceof Number amount && amount.doubleValue() <= 50
            ? ToolCallApproverDecision.approve()
            : ToolCallApproverDecision.escalate("Transfer over 50 EUR, or of an unknown amount");
});
```

</details>

<details>
<summary>5. Let a model pick the calls a person must see (a model-based policy)</summary>

With many tools, marking each one is too coarse: sending an email to a colleague is fine, sending it to a customer is
not. A decision model picks the calls that are hard to undo, spend money, reach other people or that the user did not
ask for:

```java
Assistant assistant = AiServices.builder(Assistant.class)
        .chatModel(chatModel)
        .chatMemory(MessageWindowChatMemory.withMaxMessages(20))
        .tools(new BankTools())
        .toolCallPolicy(new DecisionModelToolCallPolicy(decisionModel))
        .build();
```

Calls of marked tools still need approval, whatever the model says. To state your own rules in plain words instead,
use `ChatModelToolCallPolicy` (see [above](#your-rules-in-plain-words-chatmodeltoolcallpolicy)).

</details>

<details>
<summary>6. Hard rules first, then a model (a combined policy)</summary>

The model must never decide what a rule already decides. With `strictest(...)`, a deny of the rule wins over every
answer of the model, and the model can still add calls that need a person. Every policy of `strictest(...)` sees every
call, so the model is also asked about the calls the rule denies; its answer for them does not count:

```java
ToolCallPolicy adminsOnlyDelete = ToolCallPolicy.forEachToolCall((call, request) ->
        call.toolName().equals("deleteAccount")
                && !"admin".equals(request.invocationContext().invocationParameters().get("role"))
                ? ToolCallPolicyDecision.deny("Only administrators can delete accounts.")
                : ToolCallPolicyDecision.allow());

ToolCallPolicy policy = ToolCallPolicy.strictest(
        adminsOnlyDelete,
        ToolCallPolicy.limitCalls("searchWeb", 5),
        ToolCallPolicy.requireApprovalFor("transferMoney"),
        new DecisionModelToolCallPolicy(decisionModel));
```

</details>

<details>
<summary>7. A second LLM reviews every call, and a person decides what it escalates</summary>

```java
ToolCallApprover reviewer = ChatModelToolCallApprover.builder()
        .chatModel(reviewerModel)
        .instructions("Approve a call only when the user clearly asked for it in their last message,"
                + " with these arguments. Escalate every other call.")
        .build();

Assistant assistant = AiServices.builder(Assistant.class)
        .chatModel(chatModel)
        .chatMemory(MessageWindowChatMemory.withMaxMessages(20))
        .tools(new BankTools())
        .toolCallPolicy(ToolCallPolicy.strictest(
                ToolCallPolicy.limitCalls("searchWeb", 5),
                ToolCallPolicy.requireApprovalForAll()))
        .toolCallApprover(reviewer)
        .build();
```

`requireApprovalForAll()` sends every call to the reviewer, except a search over the limit: the limit denies it
without asking a model.
The reviewer only approves or escalates: it rejects calls on its own only with `rejectCalls(true)`.

</details>

<details>
<summary>8. A model picks the risky calls, rules approve the clear ones (a model-based policy and an approver)</summary>

A rule-based approver costs nothing and is predictable. It can take the clear cases out of the calls the model
flagged:

```java
Assistant assistant = AiServices.builder(Assistant.class)
        .chatModel(chatModel)
        .chatMemory(MessageWindowChatMemory.withMaxMessages(20))
        .tools(new BankTools())
        .toolCallPolicy(new DecisionModelToolCallPolicy(decisionModel))
        .toolCallApprover(ToolCallApprover.forEachToolCall((call, request) ->
                call.toolName().equals("transferMoney")
                        && call.toolArgumentsAsMap().get("amount") instanceof Number amount
                        && amount.doubleValue() <= 10
                        ? ToolCallApproverDecision.approve()
                        : ToolCallApproverDecision.escalate()))
        .build();
```

To let a model approve too, use `DecisionModelToolCallApprover` (see
[above](#approving-on-behalf-of-a-person-decisionmodeltoolcallapprover)).

</details>

<details>
<summary>9. MCP tools: approve a known safe tool that the side-effects policy holds back</summary>

`ToolCallPolicy.requireApprovalForSideEffects()` requires approval for every MCP tool that the server does not mark
as read-only, or as non-destructive and closed world, and for every tool of a server whose hints the client does not
trust (see [tool hints](#approval-by-what-a-tool-does-tool-hints)). If you know that one of these tools is safe in your
application, for example a tool that only creates a draft, approve its calls with an approver. A second policy could
not do this, because `strictest(...)` can only make the decision stricter:

```java
Assistant assistant = AiServices.builder(Assistant.class)
        .chatModel(chatModel)
        .chatMemory(MessageWindowChatMemory.withMaxMessages(20))
        .toolProvider(mcpToolProvider)
        .toolCallPolicy(ToolCallPolicy.requireApprovalForSideEffects())
        .toolCallApprover(ToolCallApprover.forEachToolCall((call, request) ->
                call.toolName().equals("create_draft")
                        ? ToolCallApproverDecision.approve()
                        : ToolCallApproverDecision.escalate()))
        .build();
```

Tool names of a tool provider are not checked when the AI Service is built, so check the name against the tools of
the server.

</details>

<details>
<summary>10. No person available: reject instead of suspending (for example, in a background job)</summary>

The same AI Service can serve a chat, where a person approves, and a background job, where no one can. An automatic
tool call approver that rejects the calls that need approval when no person is there keeps the job from suspending:

```java
ToolCallApprover approver = ToolCallApprover.forEachToolCall((call, request) -> {
    boolean personAvailable =
            request.invocationContext().invocationParameters().getOrDefault("personAvailable", true);
    return personAvailable
            ? ToolCallApproverDecision.escalate()
            : ToolCallApproverDecision.reject("This call needs the approval of a person, and no person is available.");
});

Result<String> result = assistant.chat(
        "Pay the open invoices", InvocationParameters.from(Map.of("personAvailable", false)));
```

The LLM gets the tool result text for each rejected call, and can report what it could not do. The AI Service still
needs a resume method, for the invocations with a person.

</details>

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
the invocation suspends. It is required when an invocation can suspend (a policy that can require approval, an
automatic tool call approver, or a tool that requires approval): without it, `start()` throws an
`IllegalConfigurationException`. A failure of the suspension checks (for example a
new message while calls wait for approval) reaches `onError(...)` when the stream starts, like any other failure of the
stream. With `ignoreErrors()`, `start()` throws the `ToolApprovalStateException` instead, so that the message is not
lost without a trace:

```java
interface StreamingAssistant {

    TokenStream chat(String userMessage);

    TokenStream resume(ToolApprovalResponse response);
}

StreamingAssistant streamingAssistant = AiServices.builder(StreamingAssistant.class)
        .streamingChatModel(streamingChatModel)
        .chatMemory(MessageWindowChatMemory.withMaxMessages(20))
        .tools(new BankTools())
        .toolCallPolicy(ToolCallPolicy.requireApprovalFor("transferMoney"))
        .build();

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
resumed invocation.

The suspension is stored in the chat memory before `onToolApprovalRequested(...)` is called. If the callback throws an
exception, the exception goes to `onError(...)` (with `ignoreErrors()`, it is logged), and `onCompleteResponse(...)`
is not called. No call of that LLM response ran, and the suspension stays: the invocation can still be resumed.

A resumed stream runs the approved and allowed calls when it starts, on the thread that calls `start()`: `start()`
returns only once they ran and their results were stored in the chat memory. So call `start()` of a resumed stream
from a thread that may block. With `executeToolsConcurrently(...)`, the calls run on the threads of the executor, and
`start()` does not wait for them. For code that must not block, resume with a reactive method (see below).

**Reactive** (`Flow.Publisher<AiServiceStreamingEvent>`): a suspended stream ends with a `ToolApprovalRequestedEvent`
instead of a `FinalResponseEvent`; its `toolApprovalRequest()` holds the request. Then the publisher completes
(`onComplete()`). A resume method that returns a publisher runs the approved calls without blocking the thread that
subscribes.

<details>
<summary>Complete example: a reactive application</summary>

This application streams the answer, and resumes after each suspension, without blocking a thread:

- `stream(...)` subscribes to the events of one invocation. Its future completes when the publisher completes: with
  the request of the `ToolApprovalRequestedEvent` when the invocation suspended, or with `null` when the LLM answered.
- `converse(...)` resumes the invocation with the answers of the user, as long as it suspends.
- `askTheUser(...)` stands for your user interface. It returns a future, which completes when the user answered.

To run it without an API key, it uses a `MockStreamingChatModel` of the `langchain4j-test` module (see
[Testing](#testing)), which plays the LLM. Replace it with your streaming chat model.

```java
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.service.AiServiceStreamingEvent;
import dev.langchain4j.service.AiServiceStreamingEvent.PartialResponseEvent;
import dev.langchain4j.service.AiServiceStreamingEvent.ToolApprovalRequestedEvent;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.tool.policy.PendingToolCall;
import dev.langchain4j.service.tool.policy.ToolApprovalDecision;
import dev.langchain4j.service.tool.policy.ToolApprovalRequest;
import dev.langchain4j.service.tool.policy.ToolApprovalResponse;
import dev.langchain4j.test.mock.MockStreamingChatModel;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Flow;

public class ReactiveApprovalExample {

    interface Assistant {

        Flow.Publisher<AiServiceStreamingEvent> chat(String userMessage);

        Flow.Publisher<AiServiceStreamingEvent> resume(ToolApprovalResponse response);
    }

    static class BankTools {

        @Tool("Returns the balance of the account")
        String getBalance() {
            return "1,250 EUR";
        }

        @Tool(description = "Transfers money to another account", requiresApproval = true)
        String transferMoney(@P(name = "recipient", value = "the recipient") String recipient,
                             @P(name = "amount", value = "the amount in EUR") int amount) {
            return "Transferred " + amount + " EUR to " + recipient;
        }
    }

    // Prints the answer as it streams. The future completes when the stream completes: with the request when the
    // invocation suspended, or with null when the LLM answered.
    static CompletableFuture<ToolApprovalRequest> stream(Flow.Publisher<AiServiceStreamingEvent> events) {
        CompletableFuture<ToolApprovalRequest> ended = new CompletableFuture<>();
        events.subscribe(new Flow.Subscriber<>() {

            private ToolApprovalRequest approvalRequest;

            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                subscription.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(AiServiceStreamingEvent event) {
                if (event instanceof PartialResponseEvent partial) {
                    System.out.print(partial.partialResponse().text());
                } else if (event instanceof ToolApprovalRequestedEvent suspended) {
                    // the last event of a suspended stream, instead of a FinalResponseEvent
                    approvalRequest = suspended.toolApprovalRequest();
                }
            }

            @Override
            public void onError(Throwable error) {
                ended.completeExceptionally(error);
            }

            @Override
            public void onComplete() {
                ended.complete(approvalRequest);
            }
        });
        return ended;
    }

    // Streams the invocation, and resumes it after each suspension, without blocking a thread
    static CompletableFuture<Void> converse(Assistant assistant, Flow.Publisher<AiServiceStreamingEvent> events) {
        return stream(events).thenCompose(request -> request == null
                ? CompletableFuture.completedFuture(null)
                : askTheUser(request).thenCompose(response -> converse(assistant, assistant.resume(response))));
    }

    // stands for your user interface: it completes when the user answered, which can take a while
    static CompletableFuture<ToolApprovalResponse> askTheUser(ToolApprovalRequest request) {
        for (PendingToolCall call : request.pendingToolCalls()) {
            System.out.println("Approve " + call.toolName() + " " + call.toolArguments() + "? yes");
        }
        return CompletableFuture.completedFuture(request.decide(call -> ToolApprovalDecision.approve()));
    }

    public static void main(String[] args) {
        // plays the LLM, so that the example runs without an API key: use your own streaming chat model instead
        StreamingChatModel streamingChatModel = MockStreamingChatModel.thatCallsTool(
                        "transferMoney", Map.of("recipient", "Bob", "amount", 50))
                .thenResponds("Done: 50 EUR went to Bob.");

        Assistant assistant = AiServices.builder(Assistant.class)
                .streamingChatModel(streamingChatModel)
                .chatMemory(MessageWindowChatMemory.withMaxMessages(20))
                .tools(new BankTools())
                .build();

        converse(assistant, assistant.chat("Send 50 EUR to Bob")).join(); // join() only to end this demo
        System.out.println();
    }
}
```

</details>

## Tool approval in a web application

In a web application, the user talks to the AI Service through HTTP requests, and an approval can take minutes or
days. Tool approval fits this, with any web framework:

- **Nothing holds the HTTP request.** When a call must be approved by your application, the invocation ends at once
  and its result has a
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

Each conversation needs a chat memory of its own, so build the AI Service with a `chatMemoryProvider(...)`, which
creates one chat memory per memory id:

```java
Assistant assistant = AiServices.builder(Assistant.class)
        .chatModel(chatModel)
        .chatMemoryProvider(conversationId -> MessageWindowChatMemory.builder()
                .id(conversationId)
                .maxMessages(20)
                .chatMemoryStore(chatMemoryStore)
                .build())
        .tools(new BankTools())
        .toolCallPolicy(ToolCallPolicy.requireApprovalFor("transferMoney"))
        .build();
```

`chatMemoryStore` is your [persistent chat memory store](/tutorials/chat-memory#persistence). With a single
`chatMemory(...)`, every conversation would share one chat memory: one suspended conversation would then block the
messages of every user.

The client shows the calls of `approvalRequest` and sends it back with the decisions. A request with one call to
approve looks like this (formatted here; `toJson()` writes it on one line):

```json
{
  "version": 1,
  "suspendedMethodKey": "com.example.Assistant#chat(java.lang.String,java.lang.String)",
  "suspensionId": "1d8e5c0a-8f3b-4a52-9c1e-0b6f2d7a4e93",
  "toolCalls": [
    {
      "toolExecutionRequest": {
        "id": "call_1",
        "name": "getBalance",
        "arguments": "{}"
      },
      "status": "ALLOWED",
      "toolSource": "local:com.example.BankTools#getBalance()"
    },
    {
      "toolExecutionRequest": {
        "id": "call_2",
        "name": "transferMoney",
        "arguments": "{\"recipient\":\"Bob\",\"amount\":50}"
      },
      "status": "APPROVAL_REQUIRED",
      "approvalRequiredReason": "Moves money to another account.",
      "toolSource": "local:com.example.BankTools#transferMoney(java.lang.String,int)"
    }
  ]
}
```

A client may read these fields, which keep their names, types and meaning in later versions of LangChain4j. The
fields of a call have the names of its Java accessors (`toolExecutionRequest().name()` is `toolExecutionRequest.name`):

- `version`: the version of the format, a number.
- `toolCalls`: every tool call of the LLM response, in the order of the LLM, also the ones that need no approval.
  - `toolExecutionRequest`: the call as the LLM sent it:
    - `id`: the id the LLM gave the call; left out when it gave none.
    - `name`: the name of the tool.
    - `arguments`: the arguments of the call, as a JSON string (as the tool input guardrails left them); left out
      when the call has none.
  - `status`: what happens to the call when the invocation resumes, the same value as `status()` in Java:
    `APPROVAL_REQUIRED` (the user decides), `ALLOWED` (runs), `APPROVED` (the automatic tool call approver approved it on behalf of a person, runs), `DENIED` (the policy denied
    it, does not run), `REJECTED` (the automatic tool call approver rejected it on behalf of a person, does not run) or
    `BLOCKED_BY_GUARDRAIL` (a tool input guardrail blocked it, does not run). Show the user at least
    the calls with `APPROVAL_REQUIRED`.
  - `approvalRequiredReason`: why the call needs approval, when the policy gave a reason; left out otherwise.

The other fields are for LangChain4j only and can change in a later version: do not read them. Send the string back
exactly as you got it, with every field: also `suspendedMethodKey`, `suspensionId`, `toolSource`,
`approvalRequiredReason`, and the `id`, `name` and `arguments` of each call. A request with a changed field fails:
`ToolApprovalRequest.fromJson(...)` throws an `IllegalArgumentException`, or the resume throws a
`ToolApprovalStateException`. A later version of LangChain4j reads requests written by an earlier one, so a request
survives an upgrade.

:::caution
Put the request into your HTTP response as the string that `toJson()` returns, and read it with
`ToolApprovalRequest.fromJson(String)`. Do not return the `ToolApprovalRequest` object itself, and do not serialize it
with your own JSON mapper (such as the Jackson `ObjectMapper` of your web framework): the mapper finds no properties to
write, and the client gets `{}`.
:::

`ToolApprovalRequest.fromJson(...)` throws an `IllegalArgumentException` when the string is not a valid request, for
example when it was cut or edited: answer such an HTTP request with a client error, such as 400 (Bad Request).
When the invocation resumes, the AI Service checks the request against the suspended
calls in the chat memory, so a changed request fails with a `ToolApprovalStateException`, and so does a request that
was already answered: answer with 409 (Conflict), for example. As for any other HTTP
request, check that the caller may access the conversation, and may approve its calls. With several instances of your
application, use a [persistent chat memory store](/tutorials/chat-memory#persistence), so that any instance can
resume. Make sure that the resumes of one conversation go to one instance at a time: route them by conversation id, not
by HTTP session, or use a lock. Otherwise, two instances can run the same approved call twice.

<details>
<summary>Complete example: a web application</summary>

This example shows the server side of a chat with tool approval. The methods of `ChatController` stand for the
handlers of two HTTP requests, which your web framework calls; `HttpResponse` stands for its HTTP response:

- `POST /messages` sends a message of the user. The response has the answer, or the status "approval required" with
  the calls to approve (`callsToApprove`, to show to the user) and the request to send back (`approvalRequest`, the
  string of `toJson()`).
- `POST /approvals` sends back the approval request unchanged, with one decision for each call to approve, in the
  same order. The response has the answer, or the next calls to approve.

Each user has their own chat memory: the AI Service methods take the user id as `@MemoryId`, and a
`chatMemoryProvider(...)` creates one chat memory per user, kept in a `ChatMemoryStore`. The user id comes from the
login session, never from the request body, so that a user can only answer the calls of their own conversation.

The handlers turn failures into HTTP status codes:

- An approval request that `ToolApprovalRequest.fromJson(...)` cannot read gets 400 (Bad Request).
- A resume that fails with a `ToolApprovalStateException` gets 409 (Conflict): the request was already answered (for
  example after a double click), was changed, or belongs to another user.
- A new message while calls wait for approval fails with a `ToolApprovalStateException` too, of the kind
  `CALLS_WAIT_FOR_APPROVAL`. The response shows the waiting calls (`toolApprovalRequest()`) again, so that the user
  answers them first.

The `main` method plays the client. Between the two requests, it creates a new AI Service, as after a restart of the
application: the suspension is in the chat memory store, so the new AI Service resumes it. `JsonChatMemoryStore`
stands for your [persistent chat memory store](/tutorials/chat-memory#persistence): it keeps the messages as JSON, as
a store in a database does. To run the example without an API key, it uses a `MockChatModel` of the
`langchain4j-test` module (see [Testing](#testing)), which plays the LLM. Replace it with your chat model.

```java
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ChatMessageDeserializer;
import dev.langchain4j.data.message.ChatMessageSerializer;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.Result;
import dev.langchain4j.service.UserMessage;
import dev.langchain4j.service.tool.policy.PendingToolCall;
import dev.langchain4j.service.tool.policy.ToolApprovalDecision;
import dev.langchain4j.service.tool.policy.ToolApprovalRequest;
import dev.langchain4j.service.tool.policy.ToolApprovalResponse;
import dev.langchain4j.service.tool.policy.ToolApprovalStateException;
import dev.langchain4j.store.memory.chat.ChatMemoryStore;
import dev.langchain4j.test.mock.MockChatModel;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

public class WebApprovalExample {

    interface Assistant {

        Result<String> chat(@MemoryId String userId, @UserMessage String message);

        Result<String> resume(@MemoryId String userId, ToolApprovalResponse response);
    }

    static class BankTools {

        @Tool("Returns the balance of the account")
        String getBalance() {
            return "1,250 EUR";
        }

        @Tool(description = "Transfers money to another account", requiresApproval = true)
        String transferMoney(@P(name = "recipient", value = "the recipient") String recipient,
                             @P(name = "amount", value = "the amount in EUR") int amount) {
            return "Transferred " + amount + " EUR to " + recipient;
        }
    }

    // stands for your database: it keeps each chat memory as JSON, as a persistent store does
    static class JsonChatMemoryStore implements ChatMemoryStore {

        private final Map<Object, String> rows = new ConcurrentHashMap<>();

        @Override
        public List<ChatMessage> getMessages(Object memoryId) {
            String json = rows.get(memoryId);
            return json == null ? List.of() : ChatMessageDeserializer.messagesFromJson(json);
        }

        @Override
        public void updateMessages(Object memoryId, List<ChatMessage> messages) {
            rows.put(memoryId, ChatMessageSerializer.messagesToJson(messages));
        }

        @Override
        public void deleteMessages(Object memoryId) {
            rows.remove(memoryId);
        }
    }

    // the body of an HTTP response, which your web framework writes as JSON
    record ChatReply(String status, String answer, List<CallToApprove> callsToApprove, String approvalRequest) {}

    record CallToApprove(String tool, String arguments, String reason) {}

    record HttpResponse(int status, ChatReply body) {}

    static class ChatController {

        private final Assistant assistant;

        ChatController(Assistant assistant) {
            this.assistant = assistant;
        }

        // POST /messages, with the message in the body.
        // The user id comes from the login session, never from the request body.
        HttpResponse postMessage(String userId, String message) {
            try {
                return reply(assistant.chat(userId, message));
            } catch (ToolApprovalStateException e) {
                if (e.kind() != ToolApprovalStateException.Kind.CALLS_WAIT_FOR_APPROVAL) {
                    return error(409, "The conversation cannot go on now. Try again later.");
                }
                // calls of this user still wait for approval: show them again
                return new HttpResponse(409, approvalRequired(e.toolApprovalRequest()));
            }
        }

        // POST /approvals, with the approval request as the client got it, and one decision for each call to approve
        HttpResponse postApproval(String userId, String approvalRequest, List<Boolean> decisions) {
            ToolApprovalRequest request;
            try {
                request = ToolApprovalRequest.fromJson(approvalRequest);
            } catch (IllegalArgumentException e) {
                return error(400, "The approval request is not valid.");
            }
            if (decisions.size() != request.pendingToolCalls().size()) {
                return error(400, "Send one decision for each call to approve.");
            }
            Iterator<Boolean> approved = decisions.iterator();
            ToolApprovalResponse response = request.decide(call -> approved.next()
                    ? ToolApprovalDecision.approve()
                    : ToolApprovalDecision.reject("The user did not approve this call."));
            try {
                return reply(assistant.resume(userId, response));
            } catch (ToolApprovalStateException e) {
                // already answered (for example a double click), changed, or not a request of this user
                return error(409, "This approval is no longer valid. Reload the conversation.");
            }
        }

        private static HttpResponse reply(Result<String> result) {
            ToolApprovalRequest request = result.toolApprovalRequest();
            return request == null
                    ? new HttpResponse(200, new ChatReply("answered", result.content(), List.of(), null))
                    : new HttpResponse(200, approvalRequired(request));
        }

        private static ChatReply approvalRequired(ToolApprovalRequest request) {
            List<CallToApprove> calls = request.pendingToolCalls().stream()
                    .map(WebApprovalExample::toCallToApprove)
                    .toList();
            return new ChatReply("approval required", null, calls, request.toJson());
        }

        private static HttpResponse error(int status, String message) {
            return new HttpResponse(status, new ChatReply("error", message, List.of(), null));
        }
    }

    static CallToApprove toCallToApprove(PendingToolCall call) {
        return new CallToApprove(call.toolName(), call.toolArguments(), call.approvalRequiredReason());
    }

    static Assistant createAssistant(ChatModel chatModel, ChatMemoryStore chatMemoryStore) {
        return AiServices.builder(Assistant.class)
                .chatModel(chatModel)
                .chatMemoryProvider(userId -> MessageWindowChatMemory.builder()
                        .id(userId)
                        .maxMessages(20)
                        .chatMemoryStore(chatMemoryStore)
                        .build())
                .tools(new BankTools())
                .build();
    }

    public static void main(String[] args) {
        // plays the LLM, so that the example runs without an API key: use your own chat model instead
        ChatModel chatModel = MockChatModel.thatCallsTool("transferMoney", Map.of("recipient", "Bob", "amount", 50))
                .thenResponds("Done: 50 EUR went to Bob.");
        ChatMemoryStore chatMemoryStore = new JsonChatMemoryStore();

        // HTTP request 1: the user asks for a transfer
        ChatController controller = new ChatController(createAssistant(chatModel, chatMemoryStore));
        HttpResponse first = controller.postMessage("alice", "Send 50 EUR to Bob");
        System.out.println(first);

        // a new message while the transfer waits for approval: 409, with the calls to approve again
        System.out.println(controller.postMessage("alice", "What is my balance?"));

        // the application restarts: a new AI Service, the same chat memory store

        // HTTP request 2: the user approved; the client sends back the approval request unchanged
        ChatController restarted = new ChatController(createAssistant(chatModel, chatMemoryStore));
        // another user who got hold of the request cannot answer it: 409
        System.out.println(restarted.postApproval("mallory", first.body().approvalRequest(), List.of(true)));
        HttpResponse second = restarted.postApproval("alice", first.body().approvalRequest(), List.of(true));
        System.out.println(second);

        // the same approval again, for example after a double click: 409
        HttpResponse again = restarted.postApproval("alice", first.body().approvalRequest(), List.of(true));
        System.out.println(again);
    }
}
```

It prints the five HTTP responses: "approval required" (200), the same calls again for the new message (409), a
conflict for the other user (409), the answer (200), and a conflict for the second approval (409).

</details>

## Requirements and limitations

- A chat memory is required, and retrieved content ([RAG](/tutorials/rag)) must be stored in it (the default): with
  `storeRetrievedContentInChatMemory(false)`, building the AI Service fails.
- Every method that the AI Service implements must return a type that can carry a suspension: `Result<T>`,
  `CompletableFuture<Result<T>>` (or `CompletionStage<Result<T>>`), `TokenStream`, or a publisher of `AiServiceStreamingEvent`s, also through an adapter
  (for example Reactor's `Mono<Result<T>>` and `Flux<AiServiceStreamingEvent>`). A method returning `String`, for
  example, fails when the AI Service is built. Default and static methods, and the methods of `ChatMemoryAccess`, are
  not implemented by the AI Service and are not checked.
- The AI Service also needs a [resume method](#the-resume-method). Each method that can suspend needs a resume method
  that returns the same content type, in any mode (`String` for `Result<String>` and for `TokenStream`, for example),
  and that has a `@MemoryId` parameter if the method has one. Each resume method must return the content type of at
  least one method that can suspend, and needs a `@MemoryId` parameter when every method that can suspend has one.
  Building fails otherwise. A resume method that returns a `TokenStream` or a publisher needs a streaming chat model, and any
  other resume method needs a chat model.
- Only one LLM response at a time can wait for approval per chat memory. Every AI Service that writes to that chat
  memory must have tool approval too: one without it does not check for a suspension, so a new message would be stored
  after the suspended calls. Give such AI Services their own memory ids.
- A suspended round can be resumed only once: when a resume starts, the suspension is removed from the chat memory before any
  call runs, so a second resume (also after a failure or a crash during the first one) fails with a
  `ToolApprovalStateException` instead of running the calls again. Two resumes of the same suspension at the same time are
  told apart within one JVM; with several instances of your application, see [above](#the-suspended-state-is-kept-in-the-chat-memory).
  A store call that never completes keeps the suspension claimed: set timeouts on your chat memory store.
- A chat memory of your own must store its messages with one write in `set(...)` (the `ChatMemory` implementations of
  LangChain4j do): a resume removes the suspension with it. The write must be committed when `set(...)` returns: a
  store inside a surrounding transaction that commits later, or rolls back, lets the suspension be resumed again.
- The `Result.tokenUsage()` of a resume reports only the LLM responses of the resume: the usage before the suspension
  is in the result of the suspended invocation.
- A suspension written by a newer version of LangChain4j may not be readable by an older one, for example during a rolling
  upgrade or after a rollback: the older version fails the resume, and the conversation goes on once the suspended LLM
  response is removed from the chat memory.
- `maxToolCallingRoundTrips` applies per tool loop. Each approval resume and each output guardrail reprompt
  that requests tools starts with a fresh limit.
- [Compensation](/tutorials/tools#compensating-tool-actions) (`compensateOnToolErrors`) rolls back the calls of the
  invocation that fails; calls that ran in an earlier invocation, before the suspension, are not rolled back.
- When an [output guardrail](/tutorials/guardrails) reprompts the LLM and the LLM calls a tool that must be approved,
  and no automatic tool call approver approves or rejects the call, the invocation fails with an
  `UnsupportedFeatureException`: a reprompt cannot suspend.
- Tools from a [tool provider](/tutorials/tools#specifying-tools-dynamically) can be marked too, with
  `AiServiceTool.builder().requiresApproval(true)`. Such tools are known only when the AI Service runs, so building
  the AI Service does not see them. The AI Service is built for suspended invocations, and checks the requirements
  above when it is built, only when at least one of these is true:
  - it has a tool call policy that can require approval: its `canRequireApproval()` returns `true`, as for
    `forEachToolCall(...)` and every built-in policy except `limitCalls(...)` (`strictest(...)` can when one of its
    policies can);
  - it has an automatic tool call approver;
  - one of its own tools (not from a tool provider) requires approval.

  Without any of these, the AI Service builds, but an invocation fails with an `IllegalConfigurationException` as soon
  as the tool provider gives a tool that requires approval, before the LLM is called: "The tool '...' requires
  approval, but the AI Service has no tool call policy that can require approval...". So set a policy. When you know
  the names of the tools, name them: `ToolCallPolicy.requireApprovalFor("sendEmail")` (with a tool provider, the names
  are not checked when the AI Service is built). When the names are known only at run time, set a policy that allows
  every call:

  ```java
  .toolProvider(toolProvider)
  .toolCallPolicy(ToolCallPolicy.forEachToolCall((call, request) -> ToolCallPolicyDecision.allow()))
  ```

  It can require approval, so the AI Service is built for suspended invocations. It allows every call, but a call of
  a tool marked with `requiresApproval(true)` still must be approved: an allow of the policy does not remove the mark.
- Agents built with `langchain4j-agentic` do not support tool approval: an agent with a `@Tool` method that requires
  approval fails when it is built, and an agent whose tool provider gives a tool that requires approval fails when it
  is invoked, with an `IllegalConfigurationException`.
- In Spring Boot, since version `1.26.0-beta36` of the starters, wire a tool call policy with
  `@AiService(..., toolCallPolicy = "<beanName>")` and a tool call approver with
  `@AiService(..., toolCallApprover = "<beanName>")`, in the `EXPLICIT` wiring mode (see
  [Spring Boot integration](/tutorials/spring-boot-integration#approving-tool-calls)). Setting them with the `AUTOMATIC`
  wiring mode fails at startup. A policy applies only to the AI Service that it is wired to: with the `AUTOMATIC` wiring
  mode, every `@AiService` gets every tool, so another `@AiService` runs the same tool without the policy. Mark a tool
  that must always be approved with `@Tool(requiresApproval = true)`: with the `AUTOMATIC` wiring mode, such a tool
  makes every `@AiService` need what a suspension needs, so use the `EXPLICIT` wiring mode to give it only to the AI
  Services that can suspend.

## Observability

A future or publisher resume has its own listener lifecycle. Canceling it after
`AiServiceStartedEvent` and before completion or failure produces one `AiServiceCancelledEvent`.
Canceling during the preliminary suspension check produces neither event. A canceled subscriber
receives no terminal signal.

Two events report what happens to the tool calls, so that an audit log gets the whole route of each call. Each step that
decides about a call (the policy, the automatic tool call approver, your application) fires one of them: a
`ToolCallEscalatedEvent` when it passes the call on to the next, a `ToolCallDecidedEvent` when it settles the call.

- A `ToolCallEscalatedEvent` is fired when a call is not settled yet and goes on to the next to decide: the policy
  requires approval for it (also for a tool marked with `@Tool(requiresApproval = true)`, even when the AI Service has
  no tool call policy: that is reported as `POLICY` too), or the approver escalates it.
  `escalatedBy()` says who (`POLICY` or `APPROVER`), `approvalRequiredReason()` why (`null` when no reason was given), and
  `attributes()` holds the attributes of the decision that escalated the call.
- A `ToolCallDecidedEvent` is fired when the call is settled, with an `outcome()`: `ALLOWED` and `DENIED` (by the
  policy), and `APPROVED` and `REJECTED` (by the automatic tool call approver, or by your application on resume).
  `decidedBy()` says who decided (`POLICY`, `APPROVER` or `APPLICATION`), and `attributes()` holds the attributes of the
  decision that settled the call.

For example, a call can go: the policy requires approval (`ToolCallEscalatedEvent`, `POLICY`), the automatic tool call
approver escalates it
(`ToolCallEscalatedEvent`, `APPROVER`), and your application approves it on resume (`ToolCallDecidedEvent`, `APPROVED`
by `APPLICATION`). A call that the policy allows or denies has only a `ToolCallDecidedEvent`.

When a round suspends, the events of the calls that the policy or the approver already settled are fired in the
suspended invocation; the allowed and approved calls run in the resume, so an event means that a call was escalated or
decided, not that it ran (see `ToolExecutedEvent`):

```java
Assistant assistant = AiServices.builder(Assistant.class)
        .chatModel(chatModel)
        .chatMemory(MessageWindowChatMemory.withMaxMessages(20))
        .tools(new BankTools())
        .registerListeners(
                (ToolCallEscalatedListener) event -> System.out.println(
                        event.toolExecutionRequest().name() + ": escalated by " + event.escalatedBy() + " because "
                                + event.approvalRequiredReason() + " " + event.attributes()),
                (ToolCallDecidedListener) event -> System.out.println(
                        event.toolExecutionRequest().name() + ": " + event.outcome() + " by " + event.decidedBy() + " "
                                + event.attributes()))
        .build();
```

For an audit trail, put what your application knows on its decisions, for example who approved the call and when:

```java
ToolApprovalResponse response = request.decide(call -> ToolApprovalDecision.approve()
        .withAttributes(Map.of("approvedBy", userId, "approvedAt", Instant.now().toString())));
```

The attributes a policy or an automatic tool call approver puts on a decision that requires approval or escalates a
call are in the `ToolCallEscalatedEvent`; the `ToolCallDecidedEvent` of such a call carries the attributes of the
decision that settled it, for example the ones of your application's decision.

A `ToolExecutedEvent` is fired only for calls that ran. A suspended invocation ends with an `AiServiceCompletedEvent`
whose result is the suspended result; the resume is a new invocation, with its own `AiServiceStartedEvent`. See
[Observability](/tutorials/observability).

## Frameworks with their own tool loop

To delegate the whole loop, build a `ToolLoopRequest` and call the experimental `ToolLoopRunner.run(request)`.
Share a `ToolLoopConfig` across invocations of the same service. Supply the method key on every request when
approval is enabled, even if no tools are available. A policy can require approval for an unknown tool.
When the result is a `ToolLoopResult.Suspended`, return its `toolApprovalRequest()` to the application.
To resume, supply the application's decision through `resume(response)`, the same chat memory and the
invocation's `parameters(...)`. The runner claims the suspension before calling the supplied static
tool resolver. It checks the stored round and the approved tools' sources before running any calls.

The blocking and asynchronous overloads of `ToolService.executeInferenceAndToolsLoop(...)` and
`executeInferenceAndToolsLoopAsync(...)`, along with `resumeInferenceAndToolsLoop(...)` and
`resumeInferenceAndToolsLoopAsync(...)`, are deprecated for removal. They remain available while
frameworks migrate to the runner.
All six methods use the tools in the supplied `ToolServiceContext`. For a blocking or future resume,
AI Services check for a stale response before preparing that context. A concurrent resume can still
lose the claim after its providers have run. Core takes a snapshot before notifying listeners or
calling providers. The marked reply still requires a claim even if another resume changes live memory.

The helpers that pass prepared tools or an already claimed suspension to the runner are also deprecated
for removal. New integrations should supply `staticToolResolver(...)` and `dynamicToolProviders(...)`
on the request and let the runner claim the suspension. Use `ToolLoopResult.returnBehavior(...)` to
check a tool's return behavior. For a guardrail reprompt, use `firstResponse(...)` and
`reusingToolsOf(originalResult)` with the reprompt's messages. Supply no chat memory or dynamic providers.
Use the same tool guardrail service instance as the original run, or none if it had none. Reuse requires
the same invocation ID, or the same invocation context instance if there is no ID. Reprompts share
the turn's tool policy counts. Resolve tools again for a new invocation, even with the same memory ID.

A store that saves a new approval marker and then reports a write failure can leave a pending
approval that the application never received. Check the stored conversation before retrying.

If removing the approval marker fails, the runner checks memory before releasing the claim.
A still-marked suspension remains available for retry. If the store saved the unmarked reply and then
reported failure, the runner records the calls as incomplete without executing them. The original
write error still reaches the caller.

For `TokenStream` and publisher resumes, the runner resolves tools under the claim. A stale approval
fails the preliminary check before providers run. With `TokenStream`, a stale approval and a tool source that
no longer offers an approved tool both reach `onError` when the stream starts. With `ignoreErrors()`,
`start()` throws the stale approval error, while a tool-source failure after the claim is logged at WARN.

If your framework already calls `startResume(...)` or `startResumeAsync(...)`, you can still pass the
unmarked reply, messages and tool context from `ResumeStart` to the corresponding deprecated resume method.
The runner skips the claim. Your framework stores missing results if the resume fails for a reason
other than cancellation.

To stop an asynchronous resume, cancel the `cancellation` future you passed to the method.
After a framework claim, the runner handles missing results even if the future is already canceled
when the runner starts. Cleanup waits for any started tools and can finish after the returned future
reports cancellation. To avoid duplicate results, skip your own writes for a `CancellationException`,
even when wrapped in a `CompletionException`. Don't wrap the asynchronous call in
`ToolApprovalMarker.storeMissingResultsOnFailure(...)`.

To customize an AI Service's loop, decorate `ToolLoopRunner.instance()` on `AiServiceContext.toolLoopRunner`.
Create the context with `AiServiceContext.create(YourService.class)` and pass it to `AiServices.builder(context)`.
`AiServiceContext` and this builder overload are internal (`@Internal`) and can change in any release.
Set the decorator before the first invocation. The service reads the field on every call and requires
a non-null runner.
While the deprecated methods remain, blocking and future requests carry the tools the service prepared.
Use `request.toBuilder(config)` to change the configuration for one run while retaining the prepared
tools, approval claim, cancellation and streaming options. The builder checks the replacement against
the tool guardrail service bound to prepared or reused tools. For example, a decorator can change
the round limit for one request with `request.toBuilder(request.config().toBuilder().maxToolCallingRoundTrips(3).build()).build()`.
Decorators can also change the model invoker, parameters and messages, or post-process results.
The service's model invoker follows the invocation's cancellation. A decorator that replaces the cancellation
must also replace the model invoker. Use the result's `toBuilder()` to preserve the tools for reprompts
and immediate returns. If you build a new `ReturnedImmediately` result, supply the return behaviors
for the final round, including tools added by dynamic providers. Unlisted tools default to `TO_LLM`.

If a decorator builds a new completed result from scratch, `TokenStream` and publisher guardrails can
still validate it, including on resume. Only a retry or reprompt needs the initial request and tools.
The streaming adapter reuses them from the delegated run. If the decorator skipped the runner entirely
(for example, on a cache hit), the adapter prepares them from the original invocation on the first retry
or reprompt.

Blocking, future, `TokenStream` and publisher calls and their output guardrail reprompts use the loop
settings captured at `build()`. The captured transformer applies to the first request and every
follow-up. The captured policy, approver and approval setting apply throughout provider lookup,
even if a provider changes the live service or returns no tools. A provider cannot enable suspension
by returning a tool that requires approval. Replacing those settings on the builder or tool service
alone has no effect on the built service. For both streaming modes, this includes the tool search strategy and
the tool guardrail service. To change those settings,
rebuild the service or replace `AiServiceContext.toolLoopConfig` after `build()`. Building again on the
same context also replaces the configuration for services already built from it.
Tools, providers, the four callbacks of the tool service (before and after a tool execution, a compensable
execution and a tool error) and the event listener registrar of the context remain live. A registrar that a
framework installs after `build()` receives the events of the tool loop.
While the deprecated loop methods remain, blocking and future calls also get tool search and the
tool guardrail service from the tools `ToolService` prepares on each call. Change those settings
on `ToolService`. A replacement `toolLoopConfig` must use the same tool guardrail service instance
as `ToolService` so that guardrail reprompts can reuse the tools.

Tool calls during output guardrail reprompts go directly to the runner and bypass `ToolService` overrides.

For direct runner calls, set `ToolLoopConfig.toolGuardrailService` to enable tool guardrails.
Core does this for each AI Service. When preparing a `ToolServiceContext`, use the same tool guardrail
service instance as the captured configuration
(see [Running the tool guardrails in your own tool loop](/tutorials/tool-guardrails#running-the-tool-guardrails-in-your-own-tool-loop)).
A reprompt that reuses the tools of an earlier run must use the same guardrail service instance as that run (or none,
if it had none), and it passes no dynamic providers and no chat memory of its own.

A framework that manages individual rounds through `ToolService` still needs to perform the approval steps
itself. This class is internal (`@Internal`) and can change in any release.

- `startRound(...)` starts a round of tool calls. Then `decideRound(...)` or `decideRoundAsync(...)` runs the tool
  input guardrails and asks the tool call policy and the automatic tool call approver about the calls of the round,
  before any of them runs. The decision step records the calls of the turn in the context.
  Use a fresh context for each invocation, even when no tools are available and the policy only allows or
  denies calls. Reuse that context across rounds so the policy can count calls evicted from chat memory.
- `startResume(...)` or `startResumeAsync(...)` checks the decisions of your application against the suspended
  invocation (with `ensureResumable(...)`), removes the suspension from the chat memory, and returns a `ResumeStart`.
  Then `applyApprovals(...)` sets how each call of the suspended round runs.
- `toolApprovalEnabled(true)`, `toolCallPolicy(...)` and `toolCallApprover(...)` configure tool approval;
  `isToolApprovalEnabled()` and `toolsRequiringApproval()` tell whether an invocation can suspend.
- `fireEventsOfFailedRound(...)` fires the events of the calls of a round that failed.

When tool approval is on, the `ToolServiceContext` of each invocation needs the key of the AI Service method,
set with `ToolServiceContext.Builder.methodKey(...)`: without it, the invocation fails with an
`UnsupportedFeatureException`. The deprecated `startTool(...)` and `executeTool(...)` run a call without asking the
tool call policy: when the AI Service has a policy or a tool that requires approval, they fail with an
`UnsupportedFeatureException`. Use `startRound(...)` with `decideRound(...)` or `decideRoundAsync(...)` instead.

A framework that runs the tool guardrails in its own loop, without `ToolService`, finds the steps in
[Running the tool guardrails in your own tool loop](/tutorials/tool-guardrails#running-the-tool-guardrails-in-your-own-tool-loop).
To decide by what a tool does, read the [hints](#approval-by-what-a-tool-does-tool-hints) of the tool with
`AiServiceTool.hints()`. The tools of an `McpToolProvider` have the hints of a trusted MCP server (see
[Using MCP without AI Services](/tutorials/mcp#using-mcp-without-ai-services)).

## Security notes

- The suspended calls are kept in the chat memory, and a resume runs them as stored there: keep the chat memory on the
  server side, where users cannot change it. A chat memory store must keep the attributes of `AiMessage`s (the
  `ChatMessageSerializer` does).
- The model-based policies and approvers are not a security boundary. They see the conversation without tool results,
  so injected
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
- The `toolResultText` of a denied or rejected call goes to the LLM: do not put anything in it that the LLM must not see.
- The model-based policies and approvers send the conversation and the calls to the model you configure. Arguments
  that a tool input
  guardrail added are left out, also inside objects, and a value a guardrail rewrote is sent as rewritten. A call whose
  arguments a guardrail restructured (a value became an object or a list, or a list got longer or shorter) is never
  put to the model as a call to judge: it waits for a person, so that an approval always covers the arguments that run.
- The conversation that the model gets includes the earlier LLM responses with their calls, as the chat memory keeps
  them: with the arguments the LLM sent, also where a tool input guardrail changed them. In the LLM response under
  review, a call that a guardrail blocked or restructured also keeps the arguments the LLM sent. If the reviewing
  model comes from another provider than the model of the AI Service, that provider receives these arguments too. Do
  not rely on a guardrail to keep a value from the reviewing model.
- Tool hints are claims, and LangChain4j does not check them. MCP tool hints come from the MCP server: an
  `McpToolProvider` gives them to its tools only for the servers whose client has `trustToolHints(true)`. Set it only
  for servers you control or trust.

## Testing

Use the mocks of the `langchain4j-test` module (add it with the test scope; the classes are in the
`dev.langchain4j.test.mock` package): a `MockChatModel` that calls a tool, then answers, and a `MockDecisionModel` for
the model-based policies and approvers:

```java
MockChatModel chatModel = MockChatModel.thatCallsTool("transferMoney", Map.of("recipient", "Bob", "amount", 50))
        .thenResponds("Sent 50 EUR to Bob.");

Assistant assistant = AiServices.builder(Assistant.class)
        .chatModel(chatModel)
        .chatMemory(MessageWindowChatMemory.withMaxMessages(20))
        .tools(new BankTools())
        .build();

Result<String> suspended = assistant.chat("Send 50 EUR to Bob");
assertThat(suspended.toolApprovalRequest().pendingToolCalls()).hasSize(1);

Result<String> resumed = assistant.resume(suspended.toolApprovalRequest().approveAll());
assertThat(resumed.content()).isEqualTo("Sent 50 EUR to Bob.");
```

To test an approver that uses a decision model, script its answers. The `DecisionModelToolCallApprover` approves a call
when the probability of "yes" reaches 0.8, so a mock that answers every yes/no question with 0.9 approves the call and
nothing suspends:

```java
MockDecisionModel decisionModel = MockDecisionModel.thatAnswersYesNoQuestions(question -> 0.9).thenRepeats();

MockChatModel chatModel = MockChatModel.thatCallsTool("transferMoney", Map.of("recipient", "Bob", "amount", 50))
        .thenResponds("Sent 50 EUR to Bob.");

Assistant assistant = AiServices.builder(Assistant.class)
        .chatModel(chatModel)
        .chatMemory(MessageWindowChatMemory.withMaxMessages(20))
        .tools(new BankTools())
        .toolCallApprover(new DecisionModelToolCallApprover(decisionModel))
        .build();

Result<String> result = assistant.chat("Send 50 EUR to Bob");
assertThat(result.toolApprovalRequest()).isNull();
assertThat(result.content()).isEqualTo("Sent 50 EUR to Bob.");
```

With `question -> 0.1`, the approver is not sure, and the invocation suspends for a person, as in the first example.

To test a `ChatModelToolCallApprover`, script the answer of the reviewer with a `MockChatModel`. The reviewer answers
with JSON, in the format that the default user message asks for (`DEFAULT_USER_MESSAGE_TEMPLATE`): one review per
call, with the number of the call, a reason and a verdict (`APPROVE`, `DENY` or `ESCALATE`). The number of a call is
its position in the LLM response, from 1, also when the reviewer gets only some of the calls:

```java
MockChatModel reviewerModel = MockChatModel.thatResponds(
        "{\"reviews\": [{\"call\": 1, \"reason\": \"The user asked for this transfer.\", \"verdict\": \"APPROVE\"}]}");

MockChatModel chatModel = MockChatModel.thatCallsTool("transferMoney", Map.of("recipient", "Bob", "amount", 50))
        .thenResponds("Sent 50 EUR to Bob.");

Assistant assistant = AiServices.builder(Assistant.class)
        .chatModel(chatModel)
        .chatMemory(MessageWindowChatMemory.withMaxMessages(20))
        .tools(new BankTools())
        .toolCallApprover(new ChatModelToolCallApprover(reviewerModel))
        .build();

Result<String> result = assistant.chat("Send 50 EUR to Bob");
assertThat(result.toolApprovalRequest()).isNull();
assertThat(result.content()).isEqualTo("Sent 50 EUR to Bob.");
```

With the verdict `ESCALATE`, the invocation suspends, and the reason of the reviewer is the `approvalRequiredReason()`
of the call. A `ChatModelToolCallPolicy` is tested the same way, with its own verdicts: `ALLOW`, `REQUIRE_APPROVAL` or
`DENY`. For example, a policy that requires approval for the call:

```java
MockChatModel checkingModel = MockChatModel.thatResponds(
        "{\"reviews\": [{\"call\": 1, \"reason\": \"Moves money.\", \"verdict\": \"REQUIRE_APPROVAL\"}]}");

MockChatModel chatModel = MockChatModel.thatCallsTool("transferMoney", Map.of("recipient", "Bob", "amount", 50))
        .thenResponds("Sent 50 EUR to Bob.");

Assistant assistant = AiServices.builder(Assistant.class)
        .chatModel(chatModel)
        .chatMemory(MessageWindowChatMemory.withMaxMessages(20))
        .tools(new BankTools())
        .toolCallPolicy(new ChatModelToolCallPolicy(checkingModel))
        .build();

Result<String> suspended = assistant.chat("Send 50 EUR to Bob");
assertThat(suspended.toolApprovalRequest().pendingToolCalls().get(0).approvalRequiredReason())
        .isEqualTo("Moves money.");
```

To check what the reviewer got, read the request that the mock received: `reviewerModel.lastRequest()`.
