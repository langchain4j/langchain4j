package dev.langchain4j.model.typesafe;

import static dev.langchain4j.internal.ValidationUtils.ensureNotNull;
import static dev.langchain4j.internal.ValidationUtils.ensureTrue;

import dev.langchain4j.Experimental;
import dev.langchain4j.model.decision.response.DecisionAnswer;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * The answer to a {@link TypeSafeBoxQuestion}: the smallest box around the target, given as its four edges.
 * <p>
 * Each edge is a fraction of the image's size, measured from the top-left corner: {@link #left()} and
 * {@link #right()} are fractions of the width, {@link #top()} and {@link #bottom()} fractions of the height. To get
 * pixels, multiply them by the image's width or height.
 *
 * @since 1.26.0
 */
@Experimental
public final class TypeSafeBoxAnswer implements DecisionAnswer {

    private final double top;
    private final double bottom;
    private final double left;
    private final double right;
    private final @Nullable Double confidence;

    private TypeSafeBoxAnswer(Builder builder) {
        this.top = ensureFraction(builder.top, "top");
        this.bottom = ensureFraction(builder.bottom, "bottom");
        this.left = ensureFraction(builder.left, "left");
        this.right = ensureFraction(builder.right, "right");
        ensureTrue(top < bottom, "top must be less than bottom, but top is " + top + " and bottom is " + bottom);
        ensureTrue(left < right, "left must be less than right, but left is " + left + " and right is " + right);
        this.confidence = builder.confidence == null ? null : ensureFraction(builder.confidence, "confidence");
    }

    private static double ensureFraction(Double value, String name) {
        ensureNotNull(value, name);
        ensureTrue(value >= 0 && value <= 1, name + " must be between 0 and 1, but is " + value);
        return value;
    }

    /**
     * The top edge, as a fraction of the image's height, from 0 to 1.
     */
    public double top() {
        return top;
    }

    /**
     * The bottom edge, as a fraction of the image's height, from 0 to 1.
     */
    public double bottom() {
        return bottom;
    }

    /**
     * The left edge, as a fraction of the image's width, from 0 to 1.
     */
    public double left() {
        return left;
    }

    /**
     * The right edge, as a fraction of the image's width, from 0 to 1.
     */
    public double right() {
        return right;
    }

    /**
     * How sure the model is of the box, from 0 to 1, or {@code null} if not reported.
     */
    public @Nullable Double confidence() {
        return confidence;
    }

    public static Builder builder() {
        return new Builder();
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof TypeSafeBoxAnswer that)) return false;
        return Double.compare(top, that.top) == 0
                && Double.compare(bottom, that.bottom) == 0
                && Double.compare(left, that.left) == 0
                && Double.compare(right, that.right) == 0
                && Objects.equals(confidence, that.confidence);
    }

    @Override
    public int hashCode() {
        return Objects.hash(top, bottom, left, right, confidence);
    }

    @Override
    public String toString() {
        return "TypeSafeBoxAnswer{top=" + top + ", bottom=" + bottom + ", left=" + left + ", right=" + right
                + ", confidence=" + confidence + '}';
    }

    public static final class Builder {

        private Double top;
        private Double bottom;
        private Double left;
        private Double right;
        private @Nullable Double confidence;

        /**
         * The top edge, as a fraction of the image's height, from 0 to 1. Required, and must be less than the bottom
         * edge.
         */
        public Builder top(Double top) {
            this.top = top;
            return this;
        }

        /**
         * The bottom edge, as a fraction of the image's height, from 0 to 1. Required, and must be greater than the top
         * edge.
         */
        public Builder bottom(Double bottom) {
            this.bottom = bottom;
            return this;
        }

        /**
         * The left edge, as a fraction of the image's width, from 0 to 1. Required, and must be less than the right
         * edge.
         */
        public Builder left(Double left) {
            this.left = left;
            return this;
        }

        /**
         * The right edge, as a fraction of the image's width, from 0 to 1. Required, and must be greater than the left
         * edge.
         */
        public Builder right(Double right) {
            this.right = right;
            return this;
        }

        /**
         * How sure the model is of the box, from 0 to 1, or {@code null} (the default) if not reported.
         */
        public Builder confidence(@Nullable Double confidence) {
            this.confidence = confidence;
            return this;
        }

        /**
         * Builds the answer.
         *
         * @throws IllegalArgumentException if an edge is missing or not between 0 and 1, if the top edge is not less
         *                                  than the bottom edge, if the left edge is not less than the right edge, or
         *                                  if the confidence is not between 0 and 1
         */
        public TypeSafeBoxAnswer build() {
            return new TypeSafeBoxAnswer(this);
        }
    }
}
