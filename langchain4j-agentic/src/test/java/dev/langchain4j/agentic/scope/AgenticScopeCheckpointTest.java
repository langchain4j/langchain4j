package dev.langchain4j.agentic.scope;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.agentic.scope.AgenticScopeCheckpoint.Event;
import dev.langchain4j.agentic.scope.AgenticScopeCheckpoint.Source;
import java.time.Instant;
import org.junit.jupiter.api.Test;

/** A store of another module creates checkpoints again from what it saved of them. */
class AgenticScopeCheckpointTest {

    private static final Instant CREATED_AT = Instant.parse("2026-12-15T10:15:30Z");

    private static AgenticScopeCheckpoint.Builder complete() {
        return AgenticScopeCheckpoint.builder()
                .id(7)
                .event(Event.ROLLED_BACK)
                .name("name")
                .agentName("agent")
                .agentId("agent$0")
                .source(Source.from("memory", 2))
                .compensatedSince(4L)
                .createdAt(CREATED_AT);
    }

    @Test
    void has_what_it_was_built_with() {
        AgenticScopeCheckpoint checkpoint = complete().build();

        assertThat(checkpoint.id()).isEqualTo(7);
        assertThat(checkpoint.event()).isEqualTo(Event.ROLLED_BACK);
        assertThat(checkpoint.name()).isEqualTo("name");
        assertThat(checkpoint.agentName()).isEqualTo("agent");
        assertThat(checkpoint.agentId()).isEqualTo("agent$0");
        assertThat(checkpoint.source().memoryId()).isEqualTo("memory");
        assertThat(checkpoint.source().checkpointId()).isEqualTo(2);
        assertThat(checkpoint.compensatedSince()).isEqualTo(4);
        assertThat(checkpoint.createdAt()).isEqualTo(CREATED_AT);
    }

    @Test
    void is_equal_to_another_one_with_the_same_values() {
        assertThat(complete().build()).isEqualTo(complete().build()).hasSameHashCodeAs(complete().build());
        assertThat(complete().build()).isNotEqualTo(complete().id(8).build());
        assertThat(complete().build())
                .isNotEqualTo(complete().source(Source.from("memory", 3)).build());
        assertThat(complete().build())
                .isNotEqualTo(complete().compensatedSince(null).build());
        assertThat(complete().build()).hasToString(complete().build().toString());
    }

    @Test
    void needs_an_id_an_event_and_an_instant_only() {
        AgenticScopeCheckpoint checkpoint = AgenticScopeCheckpoint.builder()
                .id(1)
                .event(Event.CREATED)
                .createdAt(CREATED_AT)
                .build();
        assertThat(checkpoint.name()).isNull();
        assertThat(checkpoint.agentName()).isNull();
        assertThat(checkpoint.agentId()).isNull();
        assertThat(checkpoint.source()).isNull();
        assertThat(checkpoint.compensatedSince()).isNull();

        assertThatThrownBy(() -> AgenticScopeCheckpoint.builder()
                        .event(Event.CREATED)
                        .createdAt(CREATED_AT)
                        .build())
                .hasMessageContaining("id");
        assertThatThrownBy(() -> complete().event(null).build()).hasMessageContaining("event");
        assertThatThrownBy(() -> complete().createdAt(null).build()).hasMessageContaining("createdAt");
        assertThatThrownBy(() -> Source.from(null, 1)).hasMessageContaining("memoryId");
    }
}
