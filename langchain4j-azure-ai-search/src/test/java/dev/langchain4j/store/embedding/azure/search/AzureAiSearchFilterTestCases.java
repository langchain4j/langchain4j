package dev.langchain4j.store.embedding.azure.search;

import dev.langchain4j.data.document.Metadata;
import dev.langchain4j.store.embedding.filter.Filter;
import dev.langchain4j.store.embedding.filter.comparison.IsGreaterThan;
import dev.langchain4j.store.embedding.filter.comparison.IsGreaterThanOrEqualTo;
import dev.langchain4j.store.embedding.filter.comparison.IsLessThan;
import dev.langchain4j.store.embedding.filter.comparison.IsLessThanOrEqualTo;
import java.util.List;
import java.util.function.IntPredicate;
import java.util.stream.Stream;
import org.junit.jupiter.params.provider.Arguments;

/**
 * With the default index, metadata values are stored as text, so Azure AI Search compares them as text.
 * A document whose number satisfies an ordering filter only as a number (for example, the value {@code 10}
 * for {@code isGreaterThan(2)}, because {@code "10"} is smaller than {@code "2"} as text) is not returned,
 * and the check of the results in the application cannot add it back.
 * See "Metadata filters on numbers" in the Azure AI Search documentation.
 */
public final class AzureAiSearchFilterTestCases {

    private AzureAiSearchFilterTestCases() {}

    /**
     * Removes the {@code should_filter_by_metadata} cases with a matching document that a text comparison misses.
     */
    public static Stream<Arguments> withoutTextComparisonMisses(Stream<Arguments> cases) {
        return cases.filter(arguments -> !missedByTextComparison(arguments));
    }

    @SuppressWarnings("unchecked")
    private static boolean missedByTextComparison(Arguments arguments) {
        Filter filter = (Filter) arguments.get()[0];
        List<Metadata> matchingMetadatas = (List<Metadata>) arguments.get()[1];

        String key;
        Object comparisonValue;
        IntPredicate textComparisonMatches;
        if (filter instanceof IsGreaterThan isGreaterThan) {
            key = isGreaterThan.key();
            comparisonValue = isGreaterThan.comparisonValue();
            textComparisonMatches = result -> result > 0;
        } else if (filter instanceof IsGreaterThanOrEqualTo isGreaterThanOrEqualTo) {
            key = isGreaterThanOrEqualTo.key();
            comparisonValue = isGreaterThanOrEqualTo.comparisonValue();
            textComparisonMatches = result -> result >= 0;
        } else if (filter instanceof IsLessThan isLessThan) {
            key = isLessThan.key();
            comparisonValue = isLessThan.comparisonValue();
            textComparisonMatches = result -> result < 0;
        } else if (filter instanceof IsLessThanOrEqualTo isLessThanOrEqualTo) {
            key = isLessThanOrEqualTo.key();
            comparisonValue = isLessThanOrEqualTo.comparisonValue();
            textComparisonMatches = result -> result <= 0;
        } else {
            return false;
        }

        if (!(comparisonValue instanceof Number)) {
            return false;
        }

        return matchingMetadatas.stream()
                .filter(metadata -> metadata.containsKey(key))
                .map(metadata -> metadata.toMap().get(key).toString())
                .anyMatch(value -> !textComparisonMatches.test(value.compareTo(comparisonValue.toString())));
    }
}
