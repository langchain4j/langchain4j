package dev.langchain4j.model.typesafe;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class TypeSafeBoxAnswerTest {

    @Test
    void should_build_answer_without_confidence() {

        TypeSafeBoxAnswer answer = TypeSafeBoxAnswer.builder()
                .top(0.0)
                .bottom(1.0)
                .left(0.2)
                .right(0.4)
                .build();

        assertThat(answer.top()).isEqualTo(0.0);
        assertThat(answer.bottom()).isEqualTo(1.0);
        assertThat(answer.left()).isEqualTo(0.2);
        assertThat(answer.right()).isEqualTo(0.4);
        assertThat(answer.confidence()).isNull();
    }

    @Test
    void should_reject_missing_edges() {

        assertThatThrownBy(() -> TypeSafeBoxAnswer.builder()
                        .top(0.1)
                        .bottom(0.9)
                        .left(0.1)
                        .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("right cannot be null");
    }

    @Test
    void should_reject_edges_outside_of_the_image() {

        assertThatThrownBy(() -> TypeSafeBoxAnswer.builder()
                        .top(-0.1)
                        .bottom(0.9)
                        .left(0.1)
                        .right(0.9)
                        .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("top must be between 0 and 1, but is -0.1");
    }

    @Test
    void should_reject_boxes_without_area() {

        assertThatThrownBy(() -> TypeSafeBoxAnswer.builder()
                        .top(0.5)
                        .bottom(0.5)
                        .left(0.1)
                        .right(0.9)
                        .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("top must be less than bottom, but top is 0.5 and bottom is 0.5");
        assertThatThrownBy(() -> TypeSafeBoxAnswer.builder()
                        .top(0.1)
                        .bottom(0.9)
                        .left(0.6)
                        .right(0.4)
                        .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("left must be less than right, but left is 0.6 and right is 0.4");
    }

    @Test
    void should_reject_confidence_that_is_not_a_probability() {

        assertThatThrownBy(() -> TypeSafeBoxAnswer.builder()
                        .top(0.1)
                        .bottom(0.9)
                        .left(0.1)
                        .right(0.9)
                        .confidence(Double.NaN)
                        .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("confidence must be between 0 and 1, but is NaN");
    }
}
