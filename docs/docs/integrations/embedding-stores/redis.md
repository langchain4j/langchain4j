---
sidebar_position: 22
---

# Redis

https://redis.io/


## Maven Dependency

You can use Redis with LangChain4j in plain Java or Spring Boot applications.

### Plain Java

:::note
Since `1.0.0-beta1`, `langchain4j-redis` has migrated to `langchain4j-community` and is renamed to
`langchain4j-community-redis`.
:::

```xml

<dependency>
    <groupId>dev.langchain4j</groupId>
    <artifactId>langchain4j-community-redis</artifactId>
    <version>1.25.0-beta35</version>
</dependency>
```

### Spring Boot

:::note
Since `1.0.0-beta1`, `langchain4j-redis-spring-boot-starter` has migrated to `langchain4j-community` and is renamed
to `langchain4j-community-redis-spring-boot-starter`.
:::

```xml

<dependency>
    <groupId>dev.langchain4j</groupId>
    <artifactId>langchain4j-community-redis-spring-boot-starter</artifactId>
    <version>1.25.0-beta35</version>
</dependency>
```

Or, you can use BOM to manage dependencies consistently:

```xml

<dependencyManagement>
    <dependencies>
        <dependency>
            <groupId>dev.langchain4j</groupId>
            <artifactId>langchain4j-community-bom</artifactId>
            <version>1.25.0-beta35</version>
            <type>pom</type>
            <scope>import</scope>
        </dependency>
    </dependencies>
</dependencyManagement>
```


## APIs

- `RedisEmbeddingStore`


## Examples

- [RedisEmbeddingStoreExample](https://github.com/langchain4j/langchain4j-examples/blob/main/redis-example/src/main/java/RedisEmbeddingStoreExample.java)
