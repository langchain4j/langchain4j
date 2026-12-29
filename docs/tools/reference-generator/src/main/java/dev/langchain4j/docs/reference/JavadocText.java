package dev.langchain4j.docs.reference;

import com.sun.source.doctree.DocCommentTree;
import com.sun.source.doctree.DocTree;
import com.sun.source.doctree.EntityTree;
import com.sun.source.doctree.LinkTree;
import com.sun.source.doctree.LiteralTree;
import com.sun.source.doctree.TextTree;
import com.sun.source.doctree.EndElementTree;
import com.sun.source.doctree.StartElementTree;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Turns Javadoc trees into plain text. */
final class JavadocText {

    private static final Pattern ENDS_WITH_ABBREVIATION = Pattern.compile("\\b(?:e\\.g|i\\.e|etc|vs|approx|incl)\\.$");
    private static final Pattern SENTENCE_END = Pattern.compile("[.!?](?=\\s|$)");
    private static final Set<String> INLINE_ELEMENTS = Set.of("a", "b", "code", "em", "i", "span", "strong", "tt");

    private JavadocText() {}

    /** Plain text of Javadoc: tags become their text, HTML elements are dropped. */
    static String render(List<? extends DocTree> trees) {
        StringBuilder out = new StringBuilder();
        for (DocTree tree : trees) {
            switch (tree.getKind()) {
                case TEXT -> out.append(((TextTree) tree).getBody());
                case CODE, LITERAL -> out.append(((LiteralTree) tree).getBody().getBody());
                case LINK, LINK_PLAIN -> {
                    LinkTree link = (LinkTree) tree;
                    String label = render(link.getLabel());
                    String reference = link.getReference().getSignature();
                    out.append(label.isEmpty() ? referenceText(reference) : label);
                }
                case ENTITY -> out.append(entity(((EntityTree) tree).getName().toString()));
                case START_ELEMENT -> out.append(separator(((StartElementTree) tree).getName().toString()));
                case END_ELEMENT -> out.append(separator(((EndElementTree) tree).getName().toString()));
                default -> out.append(tree);
            }
        }
        return out.toString().replaceAll("\\s+", " ").trim();
    }

    /**
     * The first sentence of a comment as plain text. The Javadoc tool ends it at the first period followed by a space,
     * also after "e.g." and "i.e.": then the sentence goes on to the next period.
     */
    static String firstSentence(DocCommentTree comment) {
        String sentence = render(comment.getFirstSentence());
        String body = render(comment.getFullBody());
        while (ENDS_WITH_ABBREVIATION.matcher(sentence).find() && body.startsWith(sentence) && body.length() > sentence.length()) {
            Matcher end = SENTENCE_END.matcher(body);
            sentence = end.find(sentence.length()) ? body.substring(0, end.end()) : body;
        }
        return sentence;
    }

    /**
     * {@code Type#method(String)} reads as {@code Type.method(String)}, and {@code #method()} as {@code method()}.
     * Package names are dropped: {@code dev.langchain4j.data.message.AiMessage} reads as {@code AiMessage}.
     */
    private static String referenceText(String reference) {
        String text = reference.startsWith("#") ? reference.substring(1) : reference.replace('#', '.');
        return ReferenceDoclet.simpleTypeName(text);
    }

    private static String separator(String element) {
        return INLINE_ELEMENTS.contains(element.toLowerCase(Locale.ROOT)) ? "" : " ";
    }

    private static String entity(String name) {
        return switch (name) {
            case "lt" -> "<";
            case "gt" -> ">";
            case "amp" -> "&";
            case "quot" -> "\"";
            case "nbsp" -> " ";
            default -> "&" + name + ";";
        };
    }
}
