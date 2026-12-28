package dev.langchain4j.data.message;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import org.assertj.core.api.WithAssertions;
import org.junit.jupiter.api.Test;

class UserMessageTest implements WithAssertions {

    @Test
    void toBuilder() {
        UserMessage message1 = UserMessage.from(TextContent.from("one"));
        UserMessage message2 =
                message1.toBuilder().addContent(TextContent.from("two")).build();
        assertThat(message1.contents()).containsExactly(TextContent.from("one"));
        assertThat(message2.contents()).containsExactly(TextContent.from("one"), TextContent.from("two"));
    }

    @Test
    void builder_can_add_content_after_immutable_contents() {
        Content one = TextContent.from("one");
        Content two = TextContent.from("two");

        UserMessage message =
                UserMessage.builder().contents(List.of(one)).addContent(two).build();

        assertThat(message.contents()).containsExactly(one, two);
    }

    @Test
    void builder_does_not_modify_the_source_list_when_adding_content() {
        Content one = TextContent.from("one");
        Content two = TextContent.from("two");
        List<Content> contents = new ArrayList<>(List.of(one));

        UserMessage message =
                UserMessage.builder().contents(contents).addContent(two).build();

        assertThat(contents).containsExactly(one);
        assertThat(message.contents()).containsExactly(one, two);
    }

    @Test
    void builder_rejects_null_or_empty_contents_on_build() {
        UserMessage.Builder withNull = UserMessage.builder().contents(null);
        UserMessage.Builder withEmpty = UserMessage.builder().contents(List.of());

        assertThatIllegalArgumentException()
                .isThrownBy(withNull::build)
                .withMessage("contents cannot be null or empty");
        assertThatIllegalArgumentException()
                .isThrownBy(withEmpty::build)
                .withMessage("contents cannot be null or empty");
    }

    @Test
    void accessors() {
        UserMessage m = new UserMessage("name", "text");
        assertThat(m.type()).isEqualTo(ChatMessageType.USER);
        assertThat(m.singleText()).isEqualTo("text");
        assertThat(m.contents()).containsExactly(TextContent.from("text"));
        assertThat(m.name()).isEqualTo("name");
        assertThat(m)
                .hasToString(
                        "UserMessage { name = \"name\", contents = [TextContent { text = \"text\" }], attributes = {} }");
    }

    @Test
    void contents_are_not_affected_by_mutations_of_the_source_list() {
        List<Content> contents = new ArrayList<>();
        contents.add(TextContent.from("one"));

        UserMessage message = UserMessage.from(contents);
        int hashCodeBeforeMutation = message.hashCode();

        contents.add(TextContent.from("two"));

        assertThat(message.contents()).containsExactly(TextContent.from("one"));
        assertThat(message.hashCode()).isEqualTo(hashCodeBeforeMutation);
    }

    @Test
    void equals_hash_code() {
        UserMessage m1 = new UserMessage("name", "text");
        UserMessage m2 = new UserMessage("name", "text");
        UserMessage m3 = new UserMessage("text");
        UserMessage m4 = new UserMessage("text");

        assertThat(m1)
                .isEqualTo(m1)
                .isNotEqualTo(null)
                .isNotEqualTo(new Object())
                .isEqualTo(m2)
                .hasSameHashCodeAs(m2)
                .isNotEqualTo(m3)
                .doesNotHaveSameHashCodeAs(m3)
                .isNotEqualTo(new UserMessage("foo", "text"))
                .isNotEqualTo(new UserMessage("name", "foo"));

        assertThat(m3)
                .isEqualTo(m3)
                .isNotEqualTo(null)
                .isNotEqualTo(new Object())
                .isEqualTo(m4)
                .hasSameHashCodeAs(m4);
    }

    @SafeVarargs
    public static <T> List<T> listOf(T... elements) {
        return Collections.unmodifiableList(new ArrayList<>(Arrays.asList(elements)));
    }

    @Test
    void has_single_text() {
        assertThat(new UserMessage("text").hasSingleText()).isTrue();
        assertThat(new UserMessage("name", "text").hasSingleText()).isTrue();
        assertThat(new UserMessage("name", listOf(new TextContent("text"))).hasSingleText())
                .isTrue();
        assertThat(new UserMessage("name", listOf(new TextContent("abc"), new TextContent("def"))).hasSingleText())
                .isFalse();
        assertThat(new UserMessage(listOf(new TextContent("text"))).hasSingleText())
                .isTrue();
        assertThat(new UserMessage(listOf(new TextContent("abc"), new TextContent("def"))).hasSingleText())
                .isFalse();

        assertThat(new UserMessage("text").singleText()).isEqualTo("text");

        assertThatExceptionOfType(RuntimeException.class)
                .isThrownBy(() ->
                        new UserMessage("name", listOf(new TextContent("abc"), new TextContent("def"))).singleText())
                .withMessageContaining("Expecting single text content, but got:");
    }

    @Test
    void builders() {
        assertThat(new UserMessage("text"))
                .isEqualTo(UserMessage.from("text"))
                .isEqualTo(UserMessage.from(new TextContent("text")))
                .isEqualTo(UserMessage.from(listOf(new TextContent("text"))))
                .isEqualTo(UserMessage.userMessage("text"))
                .isEqualTo(UserMessage.userMessage(new TextContent("text")))
                .isEqualTo(UserMessage.userMessage(listOf(new TextContent("text"))));

        assertThat(new UserMessage("name", "text"))
                .isEqualTo(UserMessage.from("name", "text"))
                .isEqualTo(UserMessage.from("name", new TextContent("text")))
                .isEqualTo(UserMessage.from("name", listOf(new TextContent("text"))))
                .isEqualTo(UserMessage.userMessage("name", "text"))
                .isEqualTo(UserMessage.userMessage("name", new TextContent("text")))
                .isEqualTo(UserMessage.userMessage("name", listOf(new TextContent("text"))));

        assertThat(new UserMessage("name", listOf(new TextContent("abc"), new TextContent("def"))))
                .isEqualTo(UserMessage.from("name", listOf(new TextContent("abc"), new TextContent("def"))))
                .isEqualTo(UserMessage.from("name", new TextContent("abc"), new TextContent("def")))
                .isEqualTo(UserMessage.userMessage("name", listOf(new TextContent("abc"), new TextContent("def"))))
                .isEqualTo(UserMessage.userMessage("name", new TextContent("abc"), new TextContent("def")));

        assertThat(new UserMessage(listOf(new TextContent("abc"), new TextContent("def"))))
                .isEqualTo(UserMessage.from(listOf(new TextContent("abc"), new TextContent("def"))))
                .isEqualTo(UserMessage.from(new TextContent("abc"), new TextContent("def")))
                .isEqualTo(UserMessage.userMessage(listOf(new TextContent("abc"), new TextContent("def"))))
                .isEqualTo(UserMessage.userMessage(new TextContent("abc"), new TextContent("def")));
    }

    @Test
    void findLast_should_return_last_user_message() {
        UserMessage first = UserMessage.from("first");
        UserMessage second = UserMessage.from("second");
        List<ChatMessage> messages = List.of(first, AiMessage.from("ai"), second);

        Optional<UserMessage> result = UserMessage.findLast(messages);

        assertThat(result).contains(second);
    }

    @Test
    void findLast_should_return_empty_when_no_user_messages() {
        List<ChatMessage> messages = List.of(AiMessage.from("ai"), SystemMessage.from("system"));

        Optional<UserMessage> result = UserMessage.findLast(messages);

        assertThat(result).isEmpty();
    }

    @Test
    void findLast_should_return_empty_for_empty_list() {
        Optional<UserMessage> result = UserMessage.findLast(List.of());

        assertThat(result).isEmpty();
    }

    @Test
    void findLast_should_return_single_user_message() {
        UserMessage only = UserMessage.from("only");
        List<ChatMessage> messages = List.of(SystemMessage.from("system"), only, AiMessage.from("ai"));

        Optional<UserMessage> result = UserMessage.findLast(messages);

        assertThat(result).contains(only);
    }

    @Test
    void replaceLast_should_replace_last_user_message_when_different() {
        UserMessage original = UserMessage.from("original");
        UserMessage replacement = UserMessage.from("replacement");
        List<ChatMessage> messages = List.of(SystemMessage.from("system"), original, AiMessage.from("ai"));

        List<ChatMessage> result = UserMessage.replaceLast(messages, replacement);

        assertThat(result).containsExactly(SystemMessage.from("system"), replacement, AiMessage.from("ai"));
        assertThat(result).isNotSameAs(messages);
    }

    @Test
    void replaceLast_should_return_same_list_when_replacement_matches() {
        UserMessage message = UserMessage.from("hello");
        List<ChatMessage> messages = List.of(SystemMessage.from("system"), message, AiMessage.from("ai"));

        List<ChatMessage> result = UserMessage.replaceLast(messages, UserMessage.from("hello"));

        assertThat(result).isSameAs(messages);
    }

    @Test
    void replaceLast_should_return_same_list_when_replacement_is_null() {
        List<ChatMessage> messages = List.of(UserMessage.from("hello"));

        List<ChatMessage> result = UserMessage.replaceLast(messages, null);

        assertThat(result).isSameAs(messages);
    }

    @Test
    void replaceLast_should_return_same_list_when_no_user_message_found() {
        List<ChatMessage> messages = List.of(SystemMessage.from("system"), AiMessage.from("ai"));

        List<ChatMessage> result = UserMessage.replaceLast(messages, UserMessage.from("replacement"));

        assertThat(result).isSameAs(messages);
    }

    @Test
    void replaceLast_should_replace_only_last_user_message() {
        UserMessage first = UserMessage.from("first");
        UserMessage second = UserMessage.from("second");
        UserMessage replacement = UserMessage.from("replacement");
        List<ChatMessage> messages = List.of(first, AiMessage.from("ai"), second);

        List<ChatMessage> result = UserMessage.replaceLast(messages, replacement);

        assertThat(result).containsExactly(first, AiMessage.from("ai"), replacement);
    }

    @Test
    void replaceLast_should_return_same_list_for_empty_list() {
        List<ChatMessage> messages = List.of();

        List<ChatMessage> result = UserMessage.replaceLast(messages, UserMessage.from("replacement"));

        assertThat(result).isSameAs(messages);
    }
}
