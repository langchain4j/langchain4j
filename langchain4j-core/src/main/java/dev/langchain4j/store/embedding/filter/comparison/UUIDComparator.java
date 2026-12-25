package dev.langchain4j.store.embedding.filter.comparison;

import dev.langchain4j.Internal;
import java.util.Collection;
import java.util.UUID;

@Internal
class UUIDComparator {

    static boolean containsAsUUID(Object actualUUID, Collection<?> comparisonUUIDs) {
        UUID uuid = tryToUUID(actualUUID);
        if (uuid == null) {
            return false;
        }
        return comparisonUUIDs.stream()
                .map(UUIDComparator::toUUID)
                .anyMatch(comparisonUUID -> comparisonUUID.compareTo(uuid) == 0);
    }

    private static UUID tryToUUID(Object value) {
        if (value instanceof String stringValue) {
            try {
                return UUID.fromString(stringValue);
            } catch (IllegalArgumentException e) {
                return null;
            }
        }
        return toUUID(value);
    }

    private static UUID toUUID(Object actualUUID) {
        if (actualUUID instanceof String) {
            return UUID.fromString(actualUUID.toString());
        } else if (actualUUID instanceof UUID iD) {
            return iD;
        }

        throw new IllegalArgumentException(
                "Unsupported type: " + actualUUID.getClass().getName());
    }
}
