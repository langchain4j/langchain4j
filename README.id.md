# LangChain4j

[![Build Status](https://img.shields.io/github/actions/workflow/status/langchain4j/langchain4j/main.yaml?branch=main&style=for-the-badge&label=CI%20BUILD&logo=github)](https://github.com/langchain4j/langchain4j/actions/workflows/main.yaml)
[![Maven Version](https://img.shields.io/maven-central/v/dev.langchain4j/langchain4j?logo=apachemaven&style=for-the-badge)](https://central.sonatype.com/artifact/dev.langchain4j/langchain4j)
[![License](https://img.shields.io/github/license/langchain4j/langchain4j?style=for-the-badge)](https://github.com/langchain4j/langchain4j/blob/main/LICENSE)

[![Discord](https://img.shields.io/discord/1156626270772269217?logo=discord&style=for-the-badge)](https://discord.gg/JzTFvyjG6R)
[![BlueSky](https://img.shields.io/badge/@langchain4j-follow-blue?logo=bluesky&style=for-the-badge)](https://bsky.app/profile/langchain4j.dev)
[![X](https://img.shields.io/badge/@langchain4j-follow-blue?logo=x&style=for-the-badge)](https://x.com/langchain4j)
LangChain4j adalah pustaka Java sumber terbuka untuk membangun aplikasi dan agen yang didukung oleh model bahasa besar
(LLM).

Quarkus, Helidon, Micronaut, Apache Camel, Camunda, Kestra, dan WildFly [membangun di atas LangChain4j](#built-on-langchain4j).
[![GitHub stars](https://img.shields.io/github/stars/langchain4j/langchain4j?style=flat&label=GitHub%20stars)](https://github.com/langchain4j/langchain4j/stargazers)
[![Contributors](https://img.shields.io/github/contributors/langchain4j/langchain4j?style=flat&label=contributors)](https://github.com/langchain4j/langchain4j/graphs/contributors)
· [Rilis baru sekitar setiap tiga minggu](https://github.com/langchain4j/langchain4j/releases).

- **Satu API untuk banyak penyedia:** 20+ penyedia LLM dan 40+ penyimpanan embedding (vektor). Beralih di antara mereka tanpa
  menulis ulang kode Anda.
- **Blok penyusun yang terasa seperti Java biasa:** AI Services, alat, MCP, RAG, agen, guardrails, output terstruktur,
memori chat, observabilitas, dan dukungan pengujian.
- **Berjalan di tempat kode Anda berjalan:** Java biasa, Quarkus, Spring Boot, Helidon, Micronaut, dan Jakarta EE.

## Mulai cepat

Tambahkan dependensi (Java 17 atau lebih baru):

```xml
<dependency>
    <groupId>dev.langchain4j</groupId>
    <artifactId>langchain4j</artifactId>
    <version>1.26.0</version>
</dependency>
<dependency>
    <groupId>dev.langchain4j</groupId>
    <artifactId>langchain4j-open-ai</artifactId>
    <version>1.26.0</version>
</dependency>
```

Jelaskan apa yang Anda butuhkan sebagai antarmuka Java, beri model sebuah alat, dan biarkan LangChain4

LangChain4j implements the `Assistant` interface for you. It sends the message to the model, runs `getOrderStatus`
when the model asks for it, and returns the model's final answer. To use another provider, such as a local model with
Ollama, you add its dependency and change how `model` is created. The model and its integration need to support the
features you use, such as tool calling: see the [comparison table](https://docs.langchain4j.dev/integrations/language-models/).

Continue with the [Get Started guide](https://docs.langchain4j.dev/get-started), which also shows the complete
program, and the [AI Services tutorial](https://docs.langchain4j.dev/tutorials/ai-services).
Using Quarkus, Spring Boot, Helidon or Micronaut? See [Frameworks](#frameworks).

## Features

- [AI Services](https://docs.langchain4j.dev/tutorials/ai-services): declare a Java interface and LangChain4j
  implements it. Methods can return text, your own classes and records, or a stream of tokens.
- [Tools](https://docs.langchain4j.dev/tutorials/tools) dan [MCP](https://docs.langchain4j.dev/tutorials/mcp): biarkan model memanggil metode Java Anda dan alat dari server Model Context Protocol.
- [RAG (retrieval-augmented generation)](https://docs.langchain4j.dev/tutorials/rag): muat, pisahkan, sematkan, dan ambil dokumen Anda, dari beberapa baris "Easy RAG" hingga pipeline yang sepenuhnya disesuaikan.
- [Agents](https://docs.langchain4j.dev/tutorials/ai-agents-in-java): alur kerja (urutan, loop, paralel, kondisional), agen supervisor, lebih banyak pola agentic, langkah human-in-the-loop, A2A, dan eksekusi yang dapat ditangguhkan, dipersistenkan, dan dilanjutkan ([panduan lengkap](https://docs.langchain4j.dev/tutorials/agents)).
- [Structured outputs](https://docs.langchain4j.dev/tutorials/structured-outputs): dapatkan jawaban sebagai objek Java.
- [Chat memory](https://docs.langchain4j.dev/tutorials/chat-memory): pertahankan percakapan, di memori atau di penyimpanan.
- [Guardrails](https://docs.langchain
beberapa opsi) melalui antarmuka Java biasa.

Tidak yakin harus mulai dari mana? [Kapan menggunakan apa](https://docs.langchain4j.dev/when-to-use-what) membandingkan AI Services,
agen, API tingkat rendah, dan integrasi framework.

## Integrasi

- **Penyedia LLM:** OpenAI, Anthropic, Google Gemini, Amazon Bedrock, Azure OpenAI, Mistral AI, Ollama dan
  [banyak lagi](https://docs.langchain4j.dev/integrations/language
[model re-ranking](https://docs.langchain4j.dev/category/scoring-reranking-models),
  [model gambar](https://docs.langchain4j.dev/category/image-models),
  [mesin pencari web](https://docs.langchain4j.dev/category/web-search-engines) dan lainnya.

Banyak integrasi dikelola oleh komunitas di repositori
[langchain4j-community](https://github.com/langchain4j/langchain4j-community).

## Framework

- **Quarkus:** [ekstensi Quarkus LangChain4j](https://docs.quarkiverse.io/quarkus-langchain4j/dev/index.html)
  ([contoh](https://github.com/quarkiverse/quarkus-langchain4j/tree/main/samples)).
- **Spring Boot:** [starter Spring Boot](https://docs.langchain4j.dev/tutorials/spring-boot-integration) untuk Spring
  Boot 3.5+ dan 4.
- **Helidon:** [integrasi Helidon](https://docs.langchain4j.dev/tutorials/helidon-integration).
- **Micronaut:** [Micronaut LangChain4j](https://micronaut-projects.github.io/micronaut-langchain4j/latest/guide/).
- **Jakarta EE:** [LangChain4j CDI](https://github.com/langchain4j/langchain4j-cdi).
- **Kotlin:** [dukungan coroutine](https://docs.langchain4j.dev/tutorials/kotlin).

## Dibangun di atas LangChain4j

Proyek yang dikelola oleh sebuah yayasan atau perusahaan terkenal yang menggunakan LangChain4j dalam versi rilis:

- [Quarkus](https://docs.quarkiverse.io/quarkus-langchain4j/dev/index.html),
  [Helidon](https://github.com/helidon-io/helidon-extensions/blob/main/extensions/langchain4j/docs/README.md) dan
  [Micronaut](https://micronaut-projects
Konektor AI Agent untuk orkestrasi proses.
- [Kestra](https://github.com/kestra-io/plugin-ai): plugin AI untuk orkestrasi alur kerja.
- [WildFly](https://github.com/wildfly-extras/wildfly-ai-feature-pack): paket fitur AI.

## Versi dan kompatibilitas

- LangChain4j memerlukan Java 17 atau yang lebih baru.
- [Catatan rilis](https://github.com/langchain4j/langchain4j/releases) untuk setiap versi.
- Gunakan `langchain4j-bom` untuk menjaga versi modul-modul LangChain4j tetap selaras, termasuk starter Spring Boot. Integrasi komunitas memiliki `langchain4j-community-bom` sendiri. [Panduan Memulai](https://docs.langchain4j.dev/get-started) menunjukkan caranya. Dengan Quarkus, gunakan versi LangChain4j yang disediakan oleh platform Quarkus.
- Modul dengan versi `-beta` (misalnya `1.26.0-beta36`) dan API yang ditandai `@Experimental` masih dapat berubah pada rilis mendatang.
- [Stabilitas dan versi](https://docs.langchain4j.dev/stability-and-versioning) menjelaskan apa itu stabil, `-beta`, dan
`@Experimental` berarti,
keamanan tipe, POJO, anotasi, antarmuka, injeksi dependensi, dan API fluent. API, bagian internal, dan siklus rilisnya independen dari proyek Python.

## Dapatkan bantuan

Tanyakan di [Discord](https://discord.gg/JzTFvyjG6R) atau di
[GitHub Discussions](https://github.com/langchain4j/langchain4j/discussions).
Untuk meminta fitur atau melaporkan bug, [buka issue](https://github.com/langchain4j/langchain4j/issues/new/choose).
Untuk melaporkan kerentanan keamanan, ikuti [SECURITY.md](https://github.com/langchain4j/langchain4j/blob/main/SECURITY.md)
dan jangan membuka issue publik.

## Berkontribusi

Lihat [pedoman kontribusi](https://github.com/langchain4j/langchain4j/blob/main/CONTRIBUTING.md).

## Lisensi

LangChain4j dirilis di bawah [Apache License 2.0](https://github.com/langchain4j/langchain4j/blob/main/LICENSE).
