package dev.langchain4j.store.embedding.mongodb;

import static dev.langchain4j.store.embedding.filter.Filter.and;
import static dev.langchain4j.store.embedding.filter.Filter.not;
import static dev.langchain4j.store.embedding.filter.Filter.or;
import static dev.langchain4j.store.embedding.filter.MetadataFilterBuilder.metadataKey;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.mongodb.MongoClientSettings;
import dev.langchain4j.store.embedding.filter.Filter;
import dev.langchain4j.store.embedding.filter.comparison.ContainsString;
import dev.langchain4j.store.embedding.filter.comparison.IsEqualTo;
import java.util.Map;
import java.util.regex.Pattern;
import org.bson.BsonDocument;
import org.bson.conversions.Bson;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

class MongoDbMetadataFilterMapperTest {

    private static BsonDocument toBsonDocument(Bson bson) {
        return bson.toBsonDocument(BsonDocument.class, MongoClientSettings.getDefaultCodecRegistry());
    }

    @Test
    void should_map_contains_string_to_regex() {
        Bson bson = MongoDbMetadataFilterMapper.map(new ContainsString("name", "lang"));

        BsonDocument document = toBsonDocument(bson);
        assertThat(document.containsKey("metadata.name")).isTrue();
        assertThat(document.getRegularExpression("metadata.name").getPattern()).isEqualTo(Pattern.quote("lang"));
    }

    @Test
    void should_escape_regex_metacharacters_in_contains_string() {
        Bson bson = MongoDbMetadataFilterMapper.map(new ContainsString("name", "a.b*c"));

        BsonDocument document = toBsonDocument(bson);
        assertThat(document.getRegularExpression("metadata.name").getPattern())
                .isEqualTo(Pattern.quote("a.b*c"))
                .isEqualTo("\\Qa.b*c\\E");
    }

    @Test
    void should_map_equal_to_explicit_eq_operator() {
        Bson bson = MongoDbMetadataFilterMapper.map(new IsEqualTo("name", "lang"));

        assertThat(toBsonDocument(bson)).isEqualTo(BsonDocument.parse("{'metadata.name': {'$eq': 'lang'}}"));
    }

    @Test
    void should_not_interpret_map_value_as_operator() {
        Bson bson = MongoDbMetadataFilterMapper.map(unvalidatedIsEqualTo("tenant", Map.of("$ne", "x")));

        assertThat(toBsonDocument(bson))
                .isEqualTo(BsonDocument.parse("{'metadata.tenant': {'$eq': {'$ne': 'x'}}}"));
    }

    @Test
    void should_not_interpret_map_value_as_operator_when_negated() {
        Bson bson = MongoDbMetadataFilterMapper.map(Filter.not(unvalidatedIsEqualTo("tenant", Map.of("$eq", "a"))));

        assertThat(toBsonDocument(bson))
                .isEqualTo(BsonDocument.parse("{'metadata.tenant': {'$not': {'$eq': {'$eq': 'a'}}}}"));
    }

    // The filter classes reject values like these, so they are returned from the overridden accessor
    // to check that the store handles them safely on its own.
    private static IsEqualTo unvalidatedIsEqualTo(String key, Object value) {
        return new IsEqualTo(key, "placeholder") {
            @Override
            public Object comparisonValue() {
                return value;
            }
        };
    }

    @ParameterizedTest
    @MethodSource
    void should_reject_contains_string_in_vector_search_filter(Filter filter) {
        assertThatThrownBy(() -> MongoDbMetadataFilterMapper.mapVectorSearchFilter(filter))
                .isExactlyInstanceOf(UnsupportedOperationException.class)
                .hasMessageContaining("is not supported in search filters");
    }

    static Stream<Filter> should_reject_contains_string_in_vector_search_filter() {
        Filter contains = metadataKey("name").containsString("lang");
        Filter equal = metadataKey("userId").isEqualTo("alice");
        return Stream.of(
                contains,
                and(equal, contains),
                and(contains, equal),
                or(contains, equal),
                not(contains),
                and(equal, or(equal, not(contains))));
    }

    @Test
    void should_map_vector_search_filter_like_map() {
        Filter filter = and(
                metadataKey("userId").isEqualTo("alice"),
                or(metadataKey("age").isGreaterThan(18), not(metadataKey("city").isIn("Paris", "Rome"))));

        assertThat(toBsonDocument(MongoDbMetadataFilterMapper.mapVectorSearchFilter(filter)))
                .isEqualTo(toBsonDocument(MongoDbMetadataFilterMapper.map(filter)));
    }
}
