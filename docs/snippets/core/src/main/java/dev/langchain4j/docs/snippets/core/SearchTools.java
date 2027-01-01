package dev.langchain4j.docs.snippets.core;

import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.invocation.InvocationContext;
import java.util.function.Function;

// tag::search[]
public class SearchTools {

    private final Function<String, String> searchIndex;

    public SearchTools(Function<String, String> searchIndex) {
        this.searchIndex = searchIndex;
    }

    @Tool("Search the index using the user's full question")
    public String search(InvocationContext context) {
        return searchIndex.apply(context.originalUserMessage().singleText());
    }
}
// end::search[]
