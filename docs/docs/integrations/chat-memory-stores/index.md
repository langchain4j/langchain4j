---
title: Comparison table of all supported Chat Memory Stores
hide_title: false
sidebar_position: 0
---

| Chat Memory Stores                                                        | Persistence |
|---------------------------------------------------------------------------|-------------|
| [In-memory](https://github.com/langchain4j/langchain4j/blob/main/langchain4j-core/src/test/java/dev/langchain4j/store/memory/chat/InMemoryChatMemoryStoreTest.java)                     |             |
| [Azure CosmosDB NoSQL](https://github.com/langchain4j/langchain4j/blob/main/langchain4j-azure-cosmos-nosql/src/test/java/dev/langchain4j/store/memory/azure/cosmos/nosql/AzureCosmosDBNoSqlMemoryStoreIT.java) | ✅            |
| [Cassandra](https://github.com/langchain4j/langchain4j/blob/main/langchain4j-cassandra/src/test/java/dev/langchain4j/store/memory/chat/cassandra/CassandraChatMemoryStoreDockerIT.java)                     | ✅           |
| [CockroachDB](https://github.com/langchain4j/langchain4j-community/blob/main/embedding-stores/langchain4j-community-cockroachdb/src/test/java/dev/langchain4j/community/store/memory/chat/cockroachdb/CockroachDbChatMemoryStoreIT.java) | ✅           |
| [Coherence](https://github.com/langchain4j/langchain4j/blob/main/langchain4j-coherence/src/test/java/dev/langchain4j/store/memory/chat/coherence/CoherenceChatMemoryStoreIT.java)                     | ✅           |
| [DuckDB](https://github.com/langchain4j/langchain4j-community/blob/main/embedding-stores/langchain4j-community-duckdb/src/test/java/dev/langchain4j/community/store/memory/chat/duckdb/DuckDBChatMemoryStoreIT.java) | ✅           |
| [Hazelcast (IMap)](https://github.com/langchain4j/langchain4j-community/blob/main/chat-memory-stores/langchain4j-community-hazelcast/src/test/java/dev/langchain4j/community/store/memory/chat/hazelcast/HazelcastChatMemoryStoreIT.java)                     | ✅           |
| [Hazelcast (CPMap)](https://github.com/langchain4j/langchain4j-community/blob/main/embedding-stores/langchain4j-community-hazelcast-enterprise/src/test/java/dev/langchain4j/community/store/memory/chat/hazelcast/HazelcastCPMapChatMemoryStoreIT.java)                     | ✅           |
| [Infinispan](https://github.com/langchain4j/langchain4j/blob/main/langchain4j-infinispan/src/test/java/dev/langchain4j/store/memory/chat/infinispan/InfinispanChatMemoryStoreIT.java)                     | ✅           |
| [MongoDB](https://github.com/langchain4j/langchain4j-community/blob/main/chat-memory-stores/langchain4j-community-mongodb/src/test/java/dev/langchain4j/community/store/memory/chat/mongodb/MongoDbChatMemoryStoreIT.java) | ✅           |
| [Neo4j](https://github.com/langchain4j/langchain4j-community/blob/main/embedding-stores/langchain4j-community-neo4j/src/test/java/dev/langchain4j/community/store/memory/chat/neo4j/Neo4jChatMemoryStoreIT.java)                             | ✅           |
| [Oracle](https://github.com/langchain4j/langchain4j/blob/main/langchain4j-oracle/src/test/java/dev/langchain4j/store/memory/chat/oracle/OracleChatMemoryStoreIT.java) | ✅            |
| [Redis](https://github.com/langchain4j/langchain4j-community/blob/main/embedding-stores/langchain4j-community-redis/src/test/java/dev/langchain4j/community/store/memory/chat/redis/RedisChatMemoryStoreIT.java)                             | ✅           |
| [SQL (H2, MySQL, PostgreSQL)](https://github.com/langchain4j/langchain4j-community/blob/main/chat-memory-stores/langchain4j-community-sql/src/test/java/dev/langchain4j/community/store/memory/chat/sql/SQLChatMemoryStoreIT.java) | ✅           |
| [Tablestore](https://github.com/langchain4j/langchain4j/blob/main/langchain4j-tablestore/src/test/java/dev/langchain4j/store/memory/chat/tablestore/TablestoreChatMemoryStoreIT.java)                   | ✅           |
| [YugabyteDB](https://github.com/langchain4j/langchain4j-community/blob/main/embedding-stores/langchain4j-community-yugabytedb/src/test/java/dev/langchain4j/community/store/memory/chat/yugabytedb/YugabyteDBChatMemoryStoreIT.java) | ✅           |

If you do not set a store, a chat memory keeps its messages in memory, for one conversation. To keep several conversations in memory, use `InMemoryChatMemoryStore`. To keep conversations after a restart, use one of the persistent stores above.
