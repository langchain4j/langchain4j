package dev.langchain4j.store.embedding.qdrant;

import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.store.embedding.filter.Filter;
import dev.langchain4j.store.embedding.filter.comparison.*;
import io.qdrant.client.grpc.Common;
import java.math.BigDecimal;
import java.util.Arrays;
import java.util.Collections;
import org.junit.jupiter.api.Test;

class QdrantFilterConverterTest {

    @Test
    void containsFilter() {
        Filter filter = new ContainsString("string-value", "contains");
        Common.Filter convertedFilter = QdrantFilterConverter.convertExpression(filter);
        assertThat(convertedFilter).isNotNull();
        assertThat(convertedFilter.getMustCount()).isEqualTo(1);
        assertThat(convertedFilter.getMust(0).getField().getKey()).isEqualTo("string-value");
        assertThat(convertedFilter.getMust(0).getField().getMatch().getText()).isEqualTo("contains");
    }

    @Test
    void isEqualToFilter() {
        Filter filter = new IsEqualTo("num-value", 5);
        Common.Filter convertedFilter = QdrantFilterConverter.convertExpression(filter);
        assertThat(convertedFilter).isNotNull();
        assertThat(convertedFilter.getMustCount()).isEqualTo(1);
        assertThat(convertedFilter.getMust(0).getField().getKey()).isEqualTo("num-value");
        assertThat(convertedFilter.getMust(0).getField().getMatch().getInteger())
                .isEqualTo(5);

        filter = new IsEqualTo("str-value", "value");
        convertedFilter = QdrantFilterConverter.convertExpression(filter);
        assertThat(convertedFilter).isNotNull();
        assertThat(convertedFilter.getMustCount()).isEqualTo(1);
        assertThat(convertedFilter.getMust(0).getField().getKey()).isEqualTo("str-value");
        assertThat(convertedFilter.getMust(0).getField().getMatch().getKeyword())
                .isEqualTo("value");

        filter = new IsEqualTo("bool-value", true);
        convertedFilter = QdrantFilterConverter.convertExpression(filter);
        assertThat(convertedFilter).isNotNull();
        assertThat(convertedFilter.getMustCount()).isEqualTo(1);
        assertThat(convertedFilter.getMust(0).getField().getKey()).isEqualTo("bool-value");
        assertThat(convertedFilter.getMust(0).getField().getMatch().getBoolean())
                .isEqualTo(true);

        filter = new IsEqualTo("double-value", 9.99);
        convertedFilter = QdrantFilterConverter.convertExpression(filter);
        assertThat(convertedFilter).isNotNull();
        assertThat(convertedFilter.getMustCount()).isEqualTo(1);
        assertThat(convertedFilter.getMust(0).getField().getKey()).isEqualTo("double-value");
        assertThat(convertedFilter.getMust(0).getField().getRange().getGte()).isEqualTo(9.99);
        assertThat(convertedFilter.getMust(0).getField().getRange().getLte()).isEqualTo(9.99);

        filter = new IsEqualTo("float-value", 1.5f);
        convertedFilter = QdrantFilterConverter.convertExpression(filter);
        assertThat(convertedFilter).isNotNull();
        assertThat(convertedFilter.getMustCount()).isEqualTo(1);
        assertThat(convertedFilter.getMust(0).getField().getKey()).isEqualTo("float-value");
        assertThat(convertedFilter.getMust(0).getField().getRange().getGte()).isEqualTo(1.5);
        assertThat(convertedFilter.getMust(0).getField().getRange().getLte()).isEqualTo(1.5);
    }

    @Test
    void isNotEqualToFilter() {
        Filter filter = new IsNotEqualTo("num-value", 5);
        Common.Filter convertedFilter = QdrantFilterConverter.convertExpression(filter);
        assertThat(convertedFilter).isNotNull();
        assertThat(convertedFilter.getMustCount()).isEqualTo(1);
        assertThat(convertedFilter
                        .getMust(0)
                        .getFilter()
                        .getMustNot(0)
                        .getField()
                        .getKey())
                .isEqualTo("num-value");
        assertThat(convertedFilter
                        .getMust(0)
                        .getFilter()
                        .getMustNot(0)
                        .getField()
                        .getMatch()
                        .getInteger())
                .isEqualTo(5);

        filter = new IsNotEqualTo("str-value", "value");
        convertedFilter = QdrantFilterConverter.convertExpression(filter);
        assertThat(convertedFilter).isNotNull();
        assertThat(convertedFilter.getMustCount()).isEqualTo(1);
        assertThat(convertedFilter
                        .getMust(0)
                        .getFilter()
                        .getMustNot(0)
                        .getField()
                        .getKey())
                .isEqualTo("str-value");
        assertThat(convertedFilter
                        .getMust(0)
                        .getFilter()
                        .getMustNot(0)
                        .getField()
                        .getMatch()
                        .getKeyword())
                .isEqualTo("value");

        filter = new IsNotEqualTo("bool-value", true);
        convertedFilter = QdrantFilterConverter.convertExpression(filter);
        assertThat(convertedFilter).isNotNull();
        assertThat(convertedFilter.getMustCount()).isEqualTo(1);
        assertThat(convertedFilter
                        .getMust(0)
                        .getFilter()
                        .getMustNot(0)
                        .getField()
                        .getKey())
                .isEqualTo("bool-value");
        assertThat(convertedFilter
                        .getMust(0)
                        .getFilter()
                        .getMustNot(0)
                        .getField()
                        .getMatch()
                        .getBoolean())
                .isEqualTo(true);

        filter = new IsNotEqualTo("double-value", 9.99);
        convertedFilter = QdrantFilterConverter.convertExpression(filter);
        assertThat(convertedFilter).isNotNull();
        assertThat(convertedFilter.getMustCount()).isEqualTo(1);
        assertThat(convertedFilter
                        .getMust(0)
                        .getFilter()
                        .getMustNot(0)
                        .getField()
                        .getKey())
                .isEqualTo("double-value");
        assertThat(convertedFilter
                        .getMust(0)
                        .getFilter()
                        .getMustNot(0)
                        .getField()
                        .getRange()
                        .getGte())
                .isEqualTo(9.99);
        assertThat(convertedFilter
                        .getMust(0)
                        .getFilter()
                        .getMustNot(0)
                        .getField()
                        .getRange()
                        .getLte())
                .isEqualTo(9.99);

        filter = new IsNotEqualTo("float-value", 1.5f);
        convertedFilter = QdrantFilterConverter.convertExpression(filter);
        assertThat(convertedFilter).isNotNull();
        assertThat(convertedFilter.getMustCount()).isEqualTo(1);
        assertThat(convertedFilter
                        .getMust(0)
                        .getFilter()
                        .getMustNot(0)
                        .getField()
                        .getRange()
                        .getGte())
                .isEqualTo(1.5);
        assertThat(convertedFilter
                        .getMust(0)
                        .getFilter()
                        .getMustNot(0)
                        .getField()
                        .getRange()
                        .getLte())
                .isEqualTo(1.5);
    }

    @Test
    void isGreaterThanFilter() {
        Filter filter = new IsGreaterThan("key", 1);
        Common.Filter convertedFilter = QdrantFilterConverter.convertExpression(filter);

        assertThat(convertedFilter).isNotNull();
        assertThat(convertedFilter.getMustCount()).isEqualTo(1);
        assertThat(convertedFilter.getMust(0).getField().getRange().getGt()).isEqualTo(1);
    }

    @Test
    void isLessThanFilter() {
        Filter filter = new IsLessThan("key", 10);
        Common.Filter convertedFilter = QdrantFilterConverter.convertExpression(filter);

        assertThat(convertedFilter).isNotNull();
        assertThat(convertedFilter.getMustCount()).isEqualTo(1);
        assertThat(convertedFilter.getMust(0).getField().getRange().getLt()).isEqualTo(10);
    }

    @Test
    void isGreaterThanOrEqualToFilter() {
        Filter filter = new IsGreaterThanOrEqualTo("key", 1);
        Common.Filter convertedFilter = QdrantFilterConverter.convertExpression(filter);

        assertThat(convertedFilter).isNotNull();
        assertThat(convertedFilter.getMustCount()).isEqualTo(1);
        assertThat(convertedFilter.getMust(0).getField().getRange().getGte()).isEqualTo(1);
    }

    @Test
    void isLessThanOrEqualToFilter() {
        Filter filter = new IsLessThanOrEqualTo("key", 10);
        Common.Filter convertedFilter = QdrantFilterConverter.convertExpression(filter);

        assertThat(convertedFilter).isNotNull();
        assertThat(convertedFilter.getMustCount()).isEqualTo(1);
        assertThat(convertedFilter.getMust(0).getField().getRange().getLte()).isEqualTo(10);
    }

    @Test
    void inFilter() {
        Filter filter = new IsIn("key", Arrays.asList(1, 2, 3));
        Common.Filter convertedFilter = QdrantFilterConverter.convertExpression(filter);
        assertThat(convertedFilter).isNotNull();
        assertThat(convertedFilter.getMustCount()).isEqualTo(1);
        assertThat(convertedFilter
                        .getMust(0)
                        .getField()
                        .getMatch()
                        .getIntegers()
                        .getIntegersCount())
                .isEqualTo(3);

        filter = new IsIn("key", Arrays.asList("a", "b", "c"));
        convertedFilter = QdrantFilterConverter.convertExpression(filter);
        assertThat(convertedFilter).isNotNull();
        assertThat(convertedFilter.getMustCount()).isEqualTo(1);
        assertThat(convertedFilter
                        .getMust(0)
                        .getField()
                        .getMatch()
                        .getKeywords()
                        .getStringsCount())
                .isEqualTo(3);
    }

    @Test
    void nInFilter() {
        Filter filter = new IsNotIn("key", Arrays.asList(1, 2, 3, 4));
        Common.Filter convertedFilter = QdrantFilterConverter.convertExpression(filter);
        assertThat(convertedFilter).isNotNull();
        assertThat(convertedFilter.getMustCount()).isEqualTo(1);
        assertThat(convertedFilter
                        .getMust(0)
                        .getField()
                        .getMatch()
                        .getExceptIntegers()
                        .getIntegersCount())
                .isEqualTo(4);

        filter = new IsNotIn("key", Arrays.asList("a", "b", "c", "k"));
        convertedFilter = QdrantFilterConverter.convertExpression(filter);
        assertThat(convertedFilter).isNotNull();
        assertThat(convertedFilter.getMustCount()).isEqualTo(1);
        assertThat(convertedFilter
                        .getMust(0)
                        .getField()
                        .getMatch()
                        .getExceptKeywords()
                        .getStringsCount())
                .isEqualTo(4);
    }

    @Test
    void isEqualToFilter_floatValue_rangeBoundMustEqualStoredValue() {
        float value = 0.1f;

        // What Qdrant actually persists for metadata.put("k", 0.1f):
        double stored = ValueMapFactory.valueMap(Collections.singletonMap("k", value))
                .get("k")
                .getDoubleValue();

        // What the IsEqualTo filter searches for:
        Common.Filter convertedFilter = QdrantFilterConverter.convertExpression(new IsEqualTo("k", value));
        double searchedGte = convertedFilter.getMust(0).getField().getRange().getGte();

        assertThat(searchedGte)
                .as(
                        "equality range bound must equal the stored representation, otherwise IsEqualTo(0.1f) never matches a row stored with put(\"k\", 0.1f)")
                .isEqualTo(stored);
    }

    @Test
    void comparisonFilters_floatValue_rangeBoundMustEqualStoredValue() {
        float value = 1.1f;

        // What Qdrant actually persists for metadata.put("k", 1.1f):
        double stored = ValueMapFactory.valueMap(Collections.singletonMap("k", value))
                .get("k")
                .getDoubleValue();

        assertThat(rangeOf(new IsGreaterThan("k", value)).getGt()).isEqualTo(stored);
        assertThat(rangeOf(new IsGreaterThanOrEqualTo("k", value)).getGte()).isEqualTo(stored);
        assertThat(rangeOf(new IsLessThan("k", value)).getLt()).isEqualTo(stored);
        assertThat(rangeOf(new IsLessThanOrEqualTo("k", value)).getLte()).isEqualTo(stored);
    }

    @Test
    void comparisonFilters_otherNumberTypes_keepTheValue() {
        assertThat(rangeOf(new IsGreaterThan("k", 1.1d)).getGt()).isEqualTo(1.1d);
        assertThat(rangeOf(new IsGreaterThanOrEqualTo("k", 7)).getGte()).isEqualTo(7d);
        assertThat(rangeOf(new IsLessThan("k", 7L)).getLt()).isEqualTo(7d);
        assertThat(rangeOf(new IsLessThanOrEqualTo("k", new BigDecimal("1.1"))).getLte())
                .isEqualTo(1.1d);
    }

    private static Common.Range rangeOf(Filter filter) {
        return QdrantFilterConverter.convertExpression(filter)
                .getMust(0)
                .getField()
                .getRange();
    }
}
