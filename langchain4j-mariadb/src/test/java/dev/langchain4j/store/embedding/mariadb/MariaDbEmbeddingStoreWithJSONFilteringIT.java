package dev.langchain4j.store.embedding.mariadb;

import java.util.Collections;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class MariaDbEmbeddingStoreWithJSONFilteringIT extends MariaDbEmbeddingStoreConfigIT {
    @BeforeAll
    static void beforeAllTests() {
        MetadataStorageConfig config = DefaultMetadataStorageConfig.builder()
                .storageMode(MetadataStorageMode.COMBINED_JSON)
                .columnDefinitions(Collections.singletonList("metadata JSON NULL"))
                .build();
        configureStore(config);
    }

    @Test
    void should_match_metadata_keys_with_json_path_characters_as_plain_keys() {
        JsonPathMetadataKeys.assertKeysAreMatchedAsPlainKeys(embeddingStore(), embeddingModel());
    }
}
