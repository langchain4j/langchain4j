package dev.langchain4j.service;

/** Controls direct {@link TokenStream} methods when RAG returns no content. */
public enum EmptyRetrievalPolicy {
    /** Pass the augmented message through unchanged (default). */
    CONTINUE,
    /** Append an instruction to the user message and call the model. */
    INFORM_AND_CONTINUE,
    /** Complete the stream with a fixed reply without calling the streaming model. */
    SKIP_GENERATION
}
