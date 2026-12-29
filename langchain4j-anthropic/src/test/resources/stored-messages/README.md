# Stored messages

Users keep chat messages in a `ChatMemoryStore`, serialized with `ChatMessageSerializer`.
Each file here is such a conversation, stored by the LangChain4j version in the directory name.
`AnthropicStoredMessagesCompatibilityTest` checks that the current code still sends these messages back correctly.

Rules:

- Never change or regenerate a file here. It shows what users already have in their stores.
- When the stored format changes, add a new directory for the version that writes the new format, and keep the old ones.
- The test lists every file by name. When you add files, add them to the tests: the read-and-store-again test,
  the send-back tests for the new format, and the write-side test (it always checks the newest format).
  Keep the tests of the older files.

How the files were made:

- Each conversation comes from a real call to the Anthropic API with `claude-haiku-4-5-20251001`,
  with thinking enabled (`thinkingType("enabled")`, `thinkingBudgetTokens(1024)`, `returnThinking(true)`,
  `sendThinking(true)`), serialized with `ChatMessageSerializer.messagesToJson(...)`.
- `1.25.0`: made with the released `langchain4j-anthropic` 1.25.0.
- `1.26.0`: made with `main` at commit `73bd5eb86`, before the 1.26.0 release.
- `thinking-and-tool-call.json`: a tool call with thinking, followed by the tool result.
- `redacted-thinking.json`: a response with a redacted thinking block.
- `thinking-and-web-search.json`: the `web_search_20250305` server tool with `returnServerToolResults(true)`.
- Every conversation was sent back to the real API by `main` at commit `73bd5eb86`, and the API accepted it.
- After that, the opaque values were replaced with synthetic ones, because they contain account data:
  thinking signatures (`signature-N`), redacted thinking data (`redacted-thinking-data-N`) and the encrypted parts
  of web search results (`encrypted-content-N`, `encrypted-index-N`). The same original value got the same
  replacement everywhere in a file. Everything else is as the API returned it.
  Because of this, the files cannot be sent to the real API again.
