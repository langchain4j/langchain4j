package dev.langchain4j.service;

/**
 * A test type that an AI Service method can return instead of a {@link TokenStream}, through
 * {@link TokenStreamBoxAdapter}.
 */
public record TokenStreamBox(TokenStream tokenStream) {}
