package dev.langchain4j.rag.content.retriever.azure.search;

import static java.lang.String.format;

import dev.langchain4j.store.embedding.filter.*;
import dev.langchain4j.store.embedding.filter.comparison.*;
import dev.langchain4j.store.embedding.filter.logical.And;
import dev.langchain4j.store.embedding.filter.logical.Not;
import dev.langchain4j.store.embedding.filter.logical.Or;
import java.util.BitSet;
import java.util.List;
import java.util.stream.IntStream;

/**
 * Maps {@link Filter} objects to Azure AI Search filter strings.
 * Use the default structure of the Azure AI Search Index.
 * <p>
 * {@code isIn} and {@code isNotIn} are mapped to {@code search.in} with a delimiter that none of the values contains,
 * so a value that contains a space or a comma is compared as a whole.
 */
public class DefaultAzureAiSearchFilterMapper implements AzureAiSearchFilterMapper {

    private static final String SEARCH_IN_DELIMITER_CANDIDATES = "|~^#;";

    public DefaultAzureAiSearchFilterMapper() {}

    public String map(Filter filter) {
        if (filter == null) return "";

        if (isLogicalOperator(filter)) {
            return mapLogicalOperator(filter);
        } else {
            return mapComparisonFilter(filter);
        }
    }

    private String mapLogicalOperator(Filter operator) {
        if (operator instanceof And)
            return format(getLogicalFormat(operator), map(((And) operator).left()), map(((And) operator).right()));
        if (operator instanceof Or)
            return format(getLogicalFormat(operator), map(((Or) operator).left()), map(((Or) operator).right()));
        if (operator instanceof Not) return format(getLogicalFormat(operator), map(((Not) operator).expression()));
        throw new UnsupportedOperationException(
                "Unsupported filter type: " + operator.getClass().getName());
    }

    private boolean isLogicalOperator(Filter filter) {
        return filter instanceof And || filter instanceof Or || filter instanceof Not;
    }

    private String mapComparisonFilter(Filter filter) {
        if (filter instanceof IsEqualTo) return mapIsEqualTo((IsEqualTo) filter);
        if (filter instanceof IsNotEqualTo) return mapIsNotEqualTo((IsNotEqualTo) filter);
        if (filter instanceof IsGreaterThan) return mapIsGreaterThan((IsGreaterThan) filter);
        if (filter instanceof IsGreaterThanOrEqualTo) return mapIsGreaterThanOrEqualTo((IsGreaterThanOrEqualTo) filter);
        if (filter instanceof IsLessThan) return mapIsLessThan((IsLessThan) filter);
        if (filter instanceof IsLessThanOrEqualTo) return mapIsLessThanOrEqualTo((IsLessThanOrEqualTo) filter);
        if (filter instanceof IsIn) return mapIsIn((IsIn) filter);
        if (filter instanceof IsNotIn) return mapIsNotIn((IsNotIn) filter);
        throw new UnsupportedOperationException(
                "Unsupported filter type: " + filter.getClass().getName());
    }

    private String getLogicalFormat(Filter filter) {
        if (filter instanceof And) return "(%s and %s)";
        if (filter instanceof Or) return "(%s or %s)";
        if (filter instanceof Not) return "(not %s)";
        throw new UnsupportedOperationException(
                "Unsupported filter type: " + filter.getClass().getName());
    }

    private String getComparisonFormat(Filter filter) {
        if (filter instanceof IsEqualTo) return "k/value eq '%s'";
        // not use, it raplace by Not ( isEqualTo )
        //        if (filter instanceof IsNotEqualTo) return "k/value ne '%s'";
        if (filter instanceof IsGreaterThan) return "k/value gt '%s'";
        if (filter instanceof IsGreaterThanOrEqualTo) return "k/value ge '%s'";
        if (filter instanceof IsLessThan) return "k/value lt '%s'";
        if (filter instanceof IsLessThanOrEqualTo) return "k/value le '%s'";
        throw new UnsupportedOperationException(
                "Unsupported filter type: " + filter.getClass().getName());
    }

    private String mapIsNotIn(IsNotIn filter) {
        return map(Filter.not(new IsIn(filter.key(), filter.comparisonValues())));
    }

    private String mapIsIn(IsIn filter) {
        List<String> values = filter.comparisonValues().stream()
                .map(Object::toString)
                .sorted()
                .toList();
        String delimiter = delimiterNotContainedIn(values);
        return format(
                "metadata/attributes/any(k: k/key eq '%s' and search.in(k/value, '%s', '%s'))",
                escape(filter.key()),
                escape(String.join(delimiter, values)),
                delimiter);
    }

    private static String delimiterNotContainedIn(List<String> values) {
        BitSet containedCharacters = new BitSet();
        values.forEach(value -> value.chars().forEach(containedCharacters::set));
        return IntStream.concat(SEARCH_IN_DELIMITER_CANDIDATES.chars(), IntStream.rangeClosed('\uE000', '\uF8FF'))
                .filter(candidate -> !containedCharacters.get(candidate))
                .mapToObj(candidate -> String.valueOf((char) candidate))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException(
                        "Cannot find a delimiter for search.in that is not contained in the values"));
    }

    private String mapIsLessThanOrEqualTo(IsLessThanOrEqualTo filter) {
        return formatComparisonFilter(filter.key(), filter.comparisonValue().toString(), getComparisonFormat(filter));
    }

    private String mapIsLessThan(IsLessThan filter) {
        return formatComparisonFilter(filter.key(), filter.comparisonValue().toString(), getComparisonFormat(filter));
    }

    private String mapIsGreaterThanOrEqualTo(IsGreaterThanOrEqualTo filter) {
        return formatComparisonFilter(filter.key(), filter.comparisonValue().toString(), getComparisonFormat(filter));
    }

    private String mapIsGreaterThan(IsGreaterThan filter) {
        return formatComparisonFilter(filter.key(), filter.comparisonValue().toString(), getComparisonFormat(filter));
    }

    private String mapIsEqualTo(IsEqualTo filter) {
        return formatComparisonFilter(filter.key(), filter.comparisonValue().toString(), getComparisonFormat(filter));
    }

    private String mapIsNotEqualTo(IsNotEqualTo filter) {
        return map(Filter.not(new IsEqualTo(filter.key(), filter.comparisonValue())));
    }

    private String formatComparisonFilter(String key, String value, String format) {
        return format("metadata/attributes/any(k: k/key eq '%s' and " + format + ")", escape(key), escape(value));
    }

    /**
     * Escapes single quotes in an OData string literal by doubling them,
     * as required by the Azure AI Search OData syntax.
     */
    private static String escape(String value) {
        return value.replace("'", "''");
    }
}
