package dev.langchain4j.rag.query.transformer;

import static dev.langchain4j.rag.query.transformer.TransformerTestModels.userMessageText;
import static java.util.Arrays.asList;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.input.PromptTemplate;
import dev.langchain4j.rag.query.Metadata;
import dev.langchain4j.rag.query.Query;
import dev.langchain4j.test.mock.MockChatModel;
import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.ExecutionException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ExpandingQueryTransformerTest {

    @ParameterizedTest
    @ValueSource(
            strings = {
                "query 1\nquery 2\nquery 3",
                "query 1\n\nquery 2\n\nquery 3",
                "query 1\r\nquery 2\r\nquery 3\r\n",
                "query 1\rquery 2\rquery 3"
            })
    void should_expand_query(String queriesString) {

        // given
        SystemMessage systemMessage = SystemMessage.from("Be polite");
        List<ChatMessage> chatMemory = asList(systemMessage, UserMessage.from("Hi"), AiMessage.from("Hello"));
        UserMessage userMessage = UserMessage.from("query");
        Metadata metadata = Metadata.from(userMessage, systemMessage, "default", chatMemory);

        Query query = Query.from(userMessage.singleText(), metadata);

        MockChatModel model = MockChatModel.thatResponds(queriesString);

        QueryTransformer transformer = new ExpandingQueryTransformer(model);

        // when
        Collection<Query> queries = transformer.transform(query);

        // then
        assertThat(queries)
                .containsExactly(
                        Query.from("query 1", metadata),
                        Query.from("query 2", metadata),
                        Query.from("query 3", metadata));
        assertThat(userMessageText(model)).isEqualTo("""
                Generate 3 different versions of a provided user query. \
                Each version should be worded differently, using synonyms or alternative sentence structures, \
                but they should all retain the original meaning. \
                These versions will be used to retrieve relevant documents. \
                It is very important to provide each query version on a separate line, \
                without enumerations, hyphens, or any additional formatting!
                User query: query""");
    }

    @Test
    void transformAsync_should_expand_query_over_chatAsync() throws Exception {

        SystemMessage systemMessage = SystemMessage.from("Be polite");
        List<ChatMessage> chatMemory = asList(systemMessage, UserMessage.from("Hi"), AiMessage.from("Hello"));
        UserMessage userMessage = UserMessage.from("query");
        Metadata metadata = Metadata.from(userMessage, systemMessage, "default", chatMemory);
        Query query = Query.from(userMessage.singleText(), metadata);

        MockChatModel model = MockChatModel.thatResponds("query 1\r\n\r\nquery 2\nquery 3");
        QueryTransformer transformer = new ExpandingQueryTransformer(model);

        assertThat(transformer.transformAsync(query).get(5, SECONDS))
                .containsExactly(
                        Query.from("query 1", metadata),
                        Query.from("query 2", metadata),
                        Query.from("query 3", metadata));
    }

    @Test
    void transformAsync_should_return_failed_future_when_prompt_cannot_be_created() {

        PromptTemplate promptTemplate = PromptTemplate.from("Generate variations of {{query}} in {{language}}");
        MockChatModel model = MockChatModel.thatResponds("does not matter");
        QueryTransformer transformer = new ExpandingQueryTransformer(model, promptTemplate);

        assertThat(transformer.transformAsync(Query.from("query")))
                .failsWithin(Duration.ofSeconds(1))
                .withThrowableOfType(ExecutionException.class)
                .havingCause()
                .isInstanceOf(IllegalArgumentException.class)
                .withMessageContaining("Value for the variable 'language' is missing");
        assertThat(model.requests()).isEmpty();
    }

    @Test
    void should_expand_query_with_custom_N() {

        // given
        int n = 5;

        MockChatModel model = MockChatModel.thatResponds("does not matter");

        QueryTransformer transformer = new ExpandingQueryTransformer(model, n);

        Query query = Query.from("query");

        // when
        transformer.transform(query);

        // then
        assertThat(userMessageText(model)).contains("Generate 5 different versions");
    }

    @Test
    void should_expand_query_with_custom_prompt_template() {

        // given
        PromptTemplate promptTemplate = PromptTemplate.from("Generate 7 variations of {{query}}");

        MockChatModel model = MockChatModel.thatResponds("does not matter");

        QueryTransformer transformer = new ExpandingQueryTransformer(model, promptTemplate);

        Query query = Query.from("query");

        // when
        transformer.transform(query);

        // then
        assertThat(userMessageText(model)).isEqualTo("Generate 7 variations of query");
    }

    @Test
    void should_expand_query_with_custom_prompt_template_and_n_builder() {

        // given
        PromptTemplate promptTemplate = PromptTemplate.from("Generate {{n}} variations of {{query}}");

        MockChatModel model = MockChatModel.thatResponds("does not matter");

        QueryTransformer transformer = ExpandingQueryTransformer.builder()
                .chatModel(model)
                .promptTemplate(promptTemplate)
                .n(7)
                .build();

        Query query = Query.from("query");

        // when
        transformer.transform(query);

        // then
        assertThat(userMessageText(model)).isEqualTo("Generate 7 variations of query");
    }
}
