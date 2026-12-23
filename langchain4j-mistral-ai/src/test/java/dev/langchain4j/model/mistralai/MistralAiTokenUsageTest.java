package dev.langchain4j.model.mistralai;

import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.model.output.TokenUsage;
import org.junit.jupiter.api.Test;

class MistralAiTokenUsageTest {

    @Test
    void should_add_cached_tokens() {
        MistralAiTokenUsage tokenUsage1 = MistralAiTokenUsage.builder()
                .inputTokenCount(10)
                .outputTokenCount(20)
                .totalTokenCount(30)
                .cachedTokens(5)
                .build();

        MistralAiTokenUsage tokenUsage2 = MistralAiTokenUsage.builder()
                .inputTokenCount(1)
                .outputTokenCount(2)
                .totalTokenCount(3)
                .cachedTokens(4)
                .build();

        MistralAiTokenUsage result = tokenUsage1.add(tokenUsage2);

        assertThat(result.inputTokenCount()).isEqualTo(11);
        assertThat(result.outputTokenCount()).isEqualTo(22);
        assertThat(result.totalTokenCount()).isEqualTo(33);
        assertThat(result.cachedTokens()).isEqualTo(9);
    }

    @Test
    void should_keep_cached_tokens_reported_on_one_side_only() {
        MistralAiTokenUsage tokenUsage1 = MistralAiTokenUsage.builder()
                .inputTokenCount(10)
                .outputTokenCount(20)
                .totalTokenCount(30)
                .build();

        MistralAiTokenUsage tokenUsage2 = MistralAiTokenUsage.builder()
                .inputTokenCount(1)
                .outputTokenCount(2)
                .totalTokenCount(3)
                .cachedTokens(4)
                .build();

        assertThat(tokenUsage1.add(tokenUsage2).cachedTokens()).isEqualTo(4);
        assertThat(tokenUsage2.add(tokenUsage1).cachedTokens()).isEqualTo(4);
    }

    @Test
    void should_keep_cached_tokens_when_adding_plain_token_usage() {
        MistralAiTokenUsage mistralAiTokenUsage = MistralAiTokenUsage.builder()
                .inputTokenCount(10)
                .outputTokenCount(20)
                .totalTokenCount(30)
                .cachedTokens(5)
                .build();
        TokenUsage tokenUsage = new TokenUsage(1, 2, 3);

        TokenUsage result = TokenUsage.sum(tokenUsage, mistralAiTokenUsage);

        assertThat(result).isInstanceOf(MistralAiTokenUsage.class);
        assertThat(result.inputTokenCount()).isEqualTo(11);
        assertThat(result.outputTokenCount()).isEqualTo(22);
        assertThat(result.totalTokenCount()).isEqualTo(33);
        assertThat(((MistralAiTokenUsage) result).cachedTokens()).isEqualTo(5);
    }

    @Test
    void should_return_same_instance_when_adding_null() {
        MistralAiTokenUsage tokenUsage = MistralAiTokenUsage.builder()
                .inputTokenCount(10)
                .outputTokenCount(20)
                .totalTokenCount(30)
                .cachedTokens(5)
                .build();

        assertThat(tokenUsage.add(null)).isSameAs(tokenUsage);
    }
}
