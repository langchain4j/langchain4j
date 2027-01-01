package dev.langchain4j.data.message;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.audio.Audio;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.assertj.core.api.WithAssertions;
import org.junit.jupiter.api.Test;

class AiMessageTest implements WithAssertions {
    @Test
    void accessors() {
        {
            AiMessage m = new AiMessage("text");
            assertThat(m.type()).isEqualTo(ChatMessageType.AI);
            assertThat(m.text()).isEqualTo("text");
            assertThat(m.toolExecutionRequests()).isEmpty();
            assertThat(m.hasToolExecutionRequests()).isFalse();

            assertThat(m)
                    .hasToString(
                            "AiMessage { text = \"text\", thinking = null, toolExecutionRequests = [], attributes = {} }");
        }
        {
            AiMessage m = new AiMessage(Arrays.asList(
                    ToolExecutionRequest.builder().id("foo").build(),
                    ToolExecutionRequest.builder().id("bar").build()));
            assertThat(m.type()).isEqualTo(ChatMessageType.AI);
            assertThat(m.text()).isNull();
            assertThat(m.toolExecutionRequests()).hasSize(2);
            assertThat(m.hasToolExecutionRequests()).isTrue();

            assertThat(m)
                    .hasToString(
                            "AiMessage { text = null, thinking = null, toolExecutionRequests = [ToolExecutionRequest { id = \"foo\", name = null, arguments = null }, ToolExecutionRequest { id = \"bar\", name = null, arguments = null }], attributes = {} }");
        }
    }

    @Test
    void should_defensively_copy_tool_execution_requests() {
        ToolExecutionRequest request = ToolExecutionRequest.builder().id("foo").build();
        List<ToolExecutionRequest> requests = new ArrayList<>(List.of(request));
        AiMessage message = new AiMessage(requests);
        AiMessage expected = new AiMessage(List.of(request));
        int originalHashCode = message.hashCode();
        Set<AiMessage> messages = new HashSet<>();
        messages.add(message);

        requests.clear();

        assertThat(message.toolExecutionRequests()).containsExactly(request);
        assertThat(message).isEqualTo(expected);
        assertThat(message.hashCode()).isEqualTo(originalHashCode);
        assertThat(messages.contains(message)).isTrue();
    }

    @Test
    void should_fail_when_tool_execution_requests_are_null_or_empty() {
        assertThatThrownBy(() -> new AiMessage((List<ToolExecutionRequest>) null))
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("toolExecutionRequests cannot be null or empty");
        assertThatThrownBy(() -> new AiMessage(List.of()))
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("toolExecutionRequests cannot be null or empty");
    }

    @Test
    void equals_and_hash_code() {
        AiMessage m1 = new AiMessage("text");
        AiMessage m2 = new AiMessage("text");
        assertThat(m1)
                .isEqualTo(m1)
                .isNotEqualTo(null)
                .isNotEqualTo(new Object())
                .isEqualTo(m2)
                .hasSameHashCodeAs(m2);

        AiMessage m3 = new AiMessage("different");
        assertThat(m1).isNotEqualTo(m3).doesNotHaveSameHashCodeAs(m3);

        AiMessage m4 = AiMessage.from(
                ToolExecutionRequest.builder().id("foo").build(),
                ToolExecutionRequest.builder().id("bar").build());
        AiMessage m5 = AiMessage.from(
                ToolExecutionRequest.builder().id("foo").build(),
                ToolExecutionRequest.builder().id("bar").build());

        assertThat(m4)
                .isNotEqualTo(m1)
                .doesNotHaveSameHashCodeAs(m1)
                .isEqualTo(m5)
                .hasSameHashCodeAs(m5);
    }

    @Test
    void from() {
        ToolExecutionRequest[] requests = new ToolExecutionRequest[] {
            ToolExecutionRequest.builder().id("foo").build(),
            ToolExecutionRequest.builder().id("bar").build()
        };

        {
            AiMessage m = AiMessage.from(requests);
            assertThat(m.text()).isNull();
            assertThat(m.toolExecutionRequests()).containsOnly(requests);
        }
        {
            AiMessage m = AiMessage.aiMessage(requests);
            assertThat(m.text()).isNull();
            assertThat(m.toolExecutionRequests()).containsOnly(requests);
        }
        {
            AiMessage m = AiMessage.from(Arrays.asList(requests));
            assertThat(m.text()).isNull();
            assertThat(m.toolExecutionRequests()).containsOnly(requests);
        }
        {
            AiMessage m = AiMessage.aiMessage(Arrays.asList(requests));
            assertThat(m.text()).isNull();
            assertThat(m.toolExecutionRequests()).containsOnly(requests);
        }

        {
            AiMessage m = AiMessage.from("text");
            assertThat(m.text()).isEqualTo("text");
            assertThat(m.toolExecutionRequests()).isEmpty();
        }
        {
            AiMessage m = AiMessage.aiMessage("text");
            assertThat(m.text()).isEqualTo("text");
            assertThat(m.toolExecutionRequests()).isEmpty();
        }
    }

    @Test
    void should_allow_blank_content() {
        assertThat(AiMessage.from("").text()).isEqualTo("");
        assertThat(AiMessage.from(" ").text()).isEqualTo(" ");
    }

    @Test
    void should_fail_when_text_is_null() {
        assertThatThrownBy(() -> AiMessage.from((String) null))
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("text cannot be null");
    }

    @Test
    void should_return_generated_audio() {
        Audio audio = Audio.builder().base64Data("AAEC").mimeType("audio/wav").build();

        AiMessage message = AiMessage.builder()
                .text("text")
                .attributes(Map.of(AiMessage.GENERATED_AUDIO_KEY, List.of(audio)))
                .build();

        assertThat(message.audios()).containsExactly(audio);
    }

    @Test
    void should_return_empty_list_when_no_generated_audio() {
        assertThat(AiMessage.from("text").audios()).isEmpty();
    }

    @Test
    void should_return_attribute_by_key() {
        AiMessage message = AiMessage.builder().text("text")
                .attributes(Map.of("number", 5))
                .build();

        assertThat(message.attribute("number", Integer.class)).isEqualTo(5);
        int primitive = message.attribute("number", int.class);
        assertThat(primitive).isEqualTo(5);
        assertThat(message.attribute("missing", String.class)).isNull();
        assertThatThrownBy(() -> {
                    Long wrongType = message.attribute("number", Long.class);
                })
                .isInstanceOf(ClassCastException.class);
    }
}
