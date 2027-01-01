package dev.langchain4j.store.embedding.mongodb;

import com.mongodb.client.model.Filters;
import dev.langchain4j.store.embedding.filter.Filter;
import dev.langchain4j.store.embedding.filter.comparison.ContainsString;
import dev.langchain4j.store.embedding.filter.comparison.IsEqualTo;
import dev.langchain4j.store.embedding.filter.comparison.IsGreaterThan;
import dev.langchain4j.store.embedding.filter.comparison.IsGreaterThanOrEqualTo;
import dev.langchain4j.store.embedding.filter.comparison.IsIn;
import dev.langchain4j.store.embedding.filter.comparison.IsLessThan;
import dev.langchain4j.store.embedding.filter.comparison.IsLessThanOrEqualTo;
import dev.langchain4j.store.embedding.filter.comparison.IsNotEqualTo;
import dev.langchain4j.store.embedding.filter.comparison.IsNotIn;
import dev.langchain4j.store.embedding.filter.logical.And;
import dev.langchain4j.store.embedding.filter.logical.Not;
import dev.langchain4j.store.embedding.filter.logical.Or;
import java.util.regex.Pattern;
import org.bson.Document;
import org.bson.conversions.Bson;

class MongoDbMetadataFilterMapper {

    static Bson mapVectorSearchFilter(Filter filter) {
        ensureNoContainsString(filter);
        return map(filter);
    }

    private static void ensureNoContainsString(Filter filter) {
        if (filter instanceof ContainsString containsString) {
            throw new UnsupportedOperationException("ContainsString (metadata key '" + containsString.key()
                    + "') is not supported in search filters of MongoDbEmbeddingStore, because MongoDB Atlas "
                    + "Vector Search does not support it as a pre-filter. "
                    + "For exact matches, use IsEqualTo or IsIn instead.");
        } else if (filter instanceof And and) {
            ensureNoContainsString(and.left());
            ensureNoContainsString(and.right());
        } else if (filter instanceof Or or) {
            ensureNoContainsString(or.left());
            ensureNoContainsString(or.right());
        } else if (filter instanceof Not not) {
            ensureNoContainsString(not.expression());
        }
    }

    public static Bson map(Filter filter) {
        if (filter instanceof IsEqualTo) {
            return mapEqual((IsEqualTo) filter);
        } else if (filter instanceof IsNotEqualTo) {
            return mapNotEqual((IsNotEqualTo) filter);
        } else if (filter instanceof IsGreaterThan) {
            return mapGreaterThan((IsGreaterThan) filter);
        } else if (filter instanceof IsGreaterThanOrEqualTo) {
            return mapGreaterThanOrEqual((IsGreaterThanOrEqualTo) filter);
        } else if (filter instanceof IsLessThan) {
            return mapLessThan((IsLessThan) filter);
        } else if (filter instanceof IsLessThanOrEqualTo) {
            return mapLessThanOrEqual((IsLessThanOrEqualTo) filter);
        } else if (filter instanceof IsIn) {
            return mapIn((IsIn) filter);
        } else if (filter instanceof IsNotIn) {
            return mapNotIn((IsNotIn) filter);
        } else if (filter instanceof And) {
            return mapAnd((And) filter);
        } else if (filter instanceof Or) {
            return mapOr((Or) filter);
        } else if (filter instanceof Not) {
            return mapNot((Not) filter);
        } else if (filter instanceof ContainsString) {
            return mapContains((ContainsString) filter);
        } else {
            throw new UnsupportedOperationException(
                    "Unsupported filter type: " + filter.getClass().getName());
        }
    }

    private static String getFieldName(String key) {
        return "metadata." + key;
    }

    private static Bson mapEqual(IsEqualTo filter) {
        // Filters.eq writes {field: value}, where a document value would be read as query operators
        return new Document(getFieldName(filter.key()), new Document("$eq", filter.comparisonValue()));
    }

    private static Bson mapNotEqual(IsNotEqualTo filter) {
        return Filters.ne(getFieldName(filter.key()), filter.comparisonValue());
    }

    private static Bson mapGreaterThan(IsGreaterThan filter) {
        return Filters.gt(getFieldName(filter.key()), filter.comparisonValue());
    }

    private static Bson mapGreaterThanOrEqual(IsGreaterThanOrEqualTo filter) {
        return Filters.gte(getFieldName(filter.key()), filter.comparisonValue());
    }

    private static Bson mapLessThan(IsLessThan filter) {
        return Filters.lt(getFieldName(filter.key()), filter.comparisonValue());
    }

    private static Bson mapLessThanOrEqual(IsLessThanOrEqualTo filter) {
        return Filters.lte(getFieldName(filter.key()), filter.comparisonValue());
    }

    private static Bson mapIn(IsIn filter) {
        return Filters.in(getFieldName(filter.key()), filter.comparisonValues());
    }

    private static Bson mapNotIn(IsNotIn filter) {
        return Filters.nin(getFieldName(filter.key()), filter.comparisonValues());
    }

    private static Bson mapAnd(And filter) {
        return Filters.and(map(filter.left()), map(filter.right()));
    }

    private static Bson mapOr(Or filter) {
        return Filters.or(map(filter.left()), map(filter.right()));
    }

    private static Bson mapNot(Not filter) {
        Filter expression = filter.expression();
        if (expression instanceof And || expression instanceof Or || expression instanceof Not) {
            // $not can only negate a field condition, so MongoDB rejects it around $and, $or and $nor
            return Filters.nor(map(expression));
        }
        return Filters.not(map(expression));
    }

    private static Bson mapContains(ContainsString filter) {
        return Filters.regex(getFieldName(filter.key()), Pattern.quote(filter.comparisonValue()));
    }
}
