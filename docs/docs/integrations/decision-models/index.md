---
title: Comparison Table of all supported Decision Models
hide_title: false
sidebar_position: 0
---

| Provider                                                            | Module                         | Questions (yes/no, choice, scale) | Async (`decideAsync`) | Input                     | Probabilities and confidence | [Refusals](/tutorials/decision-models#refusals) | [Observability](/tutorials/observability) | [Customizable HTTP Client](/tutorials/customizable-http-client) | Local Deployment                                                                   | [Spring Boot](/tutorials/spring-boot-integration) |
|---------------------------------------------------------------------|--------------------------------|-----------------------------------|-----------------------|---------------------------|------------------------------|-------------------------------------------------|-------------------------------------------|-----------------------------------------------------------------|------------------------------------------------------------------------------------|---------------------------------------------------|
| [Elasticsearch](/integrations/decision-models/elasticsearch)       | `langchain4j-elasticsearch`    | ✅/✅/✅                             | ✅                     | text, structured, image, audio, video, PDF (one per call), conversation | ✅                            | ❌                                               | ✅                                         |                                                                 | ❌                                                                                  | 🆘                                                 |
| [Google AI Gemini](/integrations/decision-models/google-ai-gemini)  | `langchain4j-google-ai-gemini` | ✅/✅/✅                             | ✅                     | text, structured, image, audio, video, PDF, conversation | ✅                            | ✅                                               | ✅                                         | ✅                                                               | ❌                                                                                  | 🆘                                                 |
| [Google Gen AI](/integrations/decision-models/google-genai)         | `langchain4j-google-genai`     | ✅/✅/✅                             | ✅                     | text, structured, image, audio, video, PDF, conversation | ✅                            | ✅                                               | ✅                                         |                                                                 | ❌                                                                                  | 🆘                                                 |
| [Jina](/integrations/decision-models/jina)                          | `langchain4j-jina`             | ✅/✅/✅                             | ✅                     | text, structured, conversation | ✅                            | ❌                                               | ✅                                         | ✅                                                               | ❌                                                                                  | 🆘                                                 |
| [Ollama](/integrations/decision-models/ollama)                      | `langchain4j-ollama`           | ✅/✅/✅                             | ✅                     | text, structured, image, conversation | ✅                            | ❌                                               | ✅                                         | ✅                                                               | ✅                                                                                  | ✅                                                 |
| [OpenAI](/integrations/decision-models/open-ai)                     | `langchain4j-open-ai`          | ✅/✅/✅                             | ✅                     | text, structured, image, conversation | ✅                            | ✅                                               | ✅                                         | ✅                                                               | ❌                                                                                  | ✅                                                 |
| [OpenAI Official](/integrations/decision-models/open-ai)            | `langchain4j-open-ai-official` | ✅/✅/✅                             | ✅                     | text, structured, image, conversation | ✅                            | ✅                                               | ✅                                         |                                                                 | ❌                                                                                  | ✅                                                 |
| [TypeSafe](/integrations/decision-models/typesafe)                  | `langchain4j-typesafe`         | ✅/✅/✅                             | ✅                     | text, structured, image, conversation | ✅                            | ❌                                               | ✅                                         | ✅                                                               | ✅ (any server implementing the System One API, see [here](/integrations/decision-models/typesafe#other-servers)) | ✅                                                 |

Legend:

- ✅ means "supported"
- 🆘 means "not supported yet; please help us implement it"
- ❌ means "not supported by the provider"
- no mark means "not applicable" (Elasticsearch, Google Gen AI and OpenAI Official use the HTTP client of their official SDKs, configurable with `client(...)` / `openAIClient(...)`)

Notes:

- "structured" input is named fields (`inputFields(...)`). Elasticsearch, Google AI Gemini, Google Gen AI and OpenAI
  send them as text, Jina, TypeSafe and Ollama as a JSON object.
- "conversation" input is a list of `ChatMessage`s (`inputMessages(...)`), including tool calls and their results,
  sent as a JSON transcript (see [Conversations](/tutorials/decision-models#conversations)).
- Images on Ollama need a model with vision, such as Clef.
- Elasticsearch takes a single input per call, so a list of several contents is not supported. Which media types
  work depends on the model of the inference endpoint.
- [Instructions for all questions](/tutorials/decision-models#instructions-for-all-questions)
  (`instructions(...)`): OpenAI and OpenAI Official send them as a `developer` message in front of the input. The APIs
  of Elasticsearch, Google AI Gemini, Google Gen AI, Jina, Ollama and TypeSafe have no separate place for them, so they are added in front
  of the text of each question.
- Google AI Gemini and Google Gen AI refuse either the whole input or nothing: when they block the input, every
  question is refused.
- Every implementation reports token usage, except Elasticsearch. OpenAI also reports cached input tokens.
