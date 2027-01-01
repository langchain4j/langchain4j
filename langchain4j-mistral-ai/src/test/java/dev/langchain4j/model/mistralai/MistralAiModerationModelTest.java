package dev.langchain4j.model.mistralai;

import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.http.client.MockHttpClient;
import dev.langchain4j.http.client.MockHttpClientBuilder;
import dev.langchain4j.http.client.SuccessfulHttpResponse;
import dev.langchain4j.model.moderation.Moderation;
import dev.langchain4j.model.moderation.ModerationModel;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class MistralAiModerationModelTest {

    private static final List<String> CATEGORIES = List.of(
            "sexual",
            "hate_and_discrimination",
            "violence_and_threats",
            "dangerous_and_criminal_content",
            "selfharm",
            "health",
            "financial",
            "law",
            "pii",
            "jailbreaking");

    @ParameterizedTest
    @ValueSource(
            strings = {
                "sexual",
                "hate_and_discrimination",
                "violence_and_threats",
                "dangerous_and_criminal_content",
                "selfharm",
                "health",
                "financial",
                "law",
                "pii",
                "jailbreaking"
            })
    void should_flag_when_only_one_category_is_flagged(String flaggedCategory) {

        // given
        ModerationModel model = modelRespondingWith(moderationResponse(flaggedCategory));

        // when
        Moderation moderation = model.moderate("some text").content();

        // then
        assertThat(moderation.flagged()).isTrue();
        assertThat(moderation.flaggedText()).isEqualTo("some text");
    }

    @Test
    void should_not_flag_when_no_category_is_flagged() {

        // given
        ModerationModel model = modelRespondingWith(moderationResponse(null));

        // when
        Moderation moderation = model.moderate("some text").content();

        // then
        assertThat(moderation.flagged()).isFalse();
    }

    private static ModerationModel modelRespondingWith(String jsonResponse) {
        MockHttpClient mockHttpClient = MockHttpClient.thatAlwaysResponds(SuccessfulHttpResponse.builder()
                .statusCode(200)
                .body(jsonResponse)
                .build());

        return new MistralAiModerationModel.Builder()
                .httpClientBuilder(new MockHttpClientBuilder(mockHttpClient))
                .apiKey("test-api-key")
                .modelName("mistral-moderation-latest")
                .build();
    }

    private static String moderationResponse(String flaggedCategory) {
        StringBuilder categories = new StringBuilder();
        StringBuilder categoryScores = new StringBuilder();
        for (String category : CATEGORIES) {
            boolean flagged = category.equals(flaggedCategory);
            if (categories.length() > 0) {
                categories.append(", ");
                categoryScores.append(", ");
            }
            categories.append('"').append(category).append("\": ").append(flagged);
            categoryScores.append('"').append(category).append("\": ").append(flagged ? 0.97 : 0.0001);
        }
        return """
                {
                    "id": "203503b5360d41dfb978108b9f785ac8",
                    "model": "mistral-moderation-latest",
                    "results": [
                        {
                            "categories": {%s},
                            "category_scores": {%s}
                        }
                    ]
                }
                """.formatted(categories, categoryScores);
    }
}
