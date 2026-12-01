package dev.langchain4j.agentic;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.agentic.AgenticServices.AgentConfigurator;
import dev.langchain4j.agentic.declarative.ActivationCondition;
import dev.langchain4j.agentic.declarative.BeforeCall;
import dev.langchain4j.agentic.declarative.ExitCondition;
import dev.langchain4j.agentic.declarative.HumanInTheLoop;
import dev.langchain4j.agentic.declarative.LoopAgent;
import dev.langchain4j.agentic.declarative.Output;
import dev.langchain4j.agentic.declarative.SequenceAgent;
import dev.langchain4j.agentic.planner.AgenticSystemConfigurationException;
import dev.langchain4j.agentic.scope.AgenticScope;
import dev.langchain4j.service.V;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Tests that a static helper method of an agent type is used whatever its visibility, on a class or on an interface,
 * declared by the type or inherited: a static helper that was not public used to be ignored silently.
 */
class StaticHelperVisibilityTest {

    /**
     * Invokes the given agent type as the only subagent of a sequence, which is where its activation condition is
     * evaluated, and returns its greeting, or {@code null} when the agent was skipped.
     */
    static Object greet(Class<?> greeterType, boolean polite) {
        UntypedAgent sequence = AgenticServices.sequenceBuilder()
                .subAgents(greeterType)
                .outputKey("greeting")
                .build();
        return sequence.invoke(Map.of("name", "Mario", "polite", polite));
    }

    public static class Greeter {

        @Agent(outputKey = "greeting")
        public static String greet(@V("name") String name) {
            return "Hello " + name;
        }
    }

    public static class Counter {

        @Agent(outputKey = "count")
        public static int increment(@V("count") int count) {
            return count + 1;
        }
    }

    // ── @ActivationCondition, selected among all the conditions of the type ──

    public static class PackagePrivateConditionGreeter {

        @Agent(outputKey = "greeting")
        public static String greet(@V("name") String name) {
            return "Hello " + name;
        }

        @ActivationCondition(description = "the user is polite")
        static boolean polite(@V("polite") boolean polite) {
            return polite;
        }
    }

    @Test
    void package_private_static_activation_condition_of_a_non_ai_agent_class_is_used() {
        assertThat(greet(PackagePrivateConditionGreeter.class, true)).isEqualTo("Hello Mario");
        assertThat(greet(PackagePrivateConditionGreeter.class, false)).isNull();
    }

    public static class PackagePrivateConditionConfirmation {

        @HumanInTheLoop(description = "Asks a confirmation", outputKey = "greeting")
        public static String ask(@V("name") String name) {
            return name + " confirmed";
        }

        @ActivationCondition(description = "the user is polite")
        static boolean polite(@V("polite") boolean polite) {
            return polite;
        }
    }

    @Test
    void package_private_static_activation_condition_of_a_human_in_the_loop_class_is_used() {
        assertThat(greet(PackagePrivateConditionConfirmation.class, true)).isEqualTo("Mario confirmed");
        assertThat(greet(PackagePrivateConditionConfirmation.class, false)).isNull();
    }

    public interface PrivateConditionSequence {

        @SequenceAgent(outputKey = "greeting", subAgents = Greeter.class)
        String greet(@V("name") String name);

        @ActivationCondition(description = "the user is polite")
        private static boolean polite(@V("polite") boolean polite) {
            return polite;
        }
    }

    @Test
    void private_static_activation_condition_of_a_workflow_interface_is_used() {
        assertThat(greet(PrivateConditionSequence.class, true)).isEqualTo("Hello Mario");
        assertThat(greet(PrivateConditionSequence.class, false)).isNull();
    }

    // ── The helpers allowed once on an agent ──

    public interface PrivateExitLoop {

        @LoopAgent(outputKey = "count", maxIterations = 4, subAgents = Counter.class)
        int count(@V("count") int count);

        @ExitCondition(description = "the count reached 2")
        private static boolean reached(@V("count") int count) {
            return count >= 2;
        }
    }

    @Test
    void private_static_exit_condition_of_a_loop_interface_is_used() {
        PrivateExitLoop loop = AgenticServices.createAgenticSystem(PrivateExitLoop.class);

        // without its exit condition the loop would run 4 times
        assertThat(loop.count(0)).isEqualTo(2);
    }

    public static class TopicWriter {

        @Agent(outputKey = "story")
        public static String write(@V("topic") String topic) {
            return "A story about " + topic;
        }
    }

    public interface PrivateHelpersStory {

        @SequenceAgent(outputKey = "story", subAgents = TopicWriter.class)
        String write();

        @BeforeCall
        private static void defaultTopic(AgenticScope agenticScope) {
            agenticScope.writeState("topic", "dragons");
        }

        @Output
        private static String output(@V("story") String story) {
            return story.toUpperCase();
        }
    }

    @Test
    void private_static_before_call_and_output_of_a_workflow_interface_are_used() {
        PrivateHelpersStory story = AgenticServices.createAgenticSystem(PrivateHelpersStory.class);

        assertThat(story.write()).isEqualTo("A STORY ABOUT DRAGONS");
    }

    public interface PublicExitLoop {

        @LoopAgent(outputKey = "count", maxIterations = 4, subAgents = Counter.class)
        int count(@V("count") int count);

        @ExitCondition(description = "the count reached 2")
        static boolean reached(@V("count") int count) {
            return count >= 2;
        }
    }

    @Test
    void public_static_helper_is_used_as_before() {
        PublicExitLoop loop = AgenticServices.createAgenticSystem(PublicExitLoop.class);

        assertThat(loop.count(0)).isEqualTo(2);
    }

    // ── Inherited static helpers ──

    public interface ExitRule {

        @ExitCondition(description = "the count reached 2")
        static boolean reached(@V("count") int count) {
            return count >= 2;
        }
    }

    public interface LoopInheritingExit extends ExitRule {

        @LoopAgent(outputKey = "count", maxIterations = 4, subAgents = Counter.class)
        int count(@V("count") int count);
    }

    @Test
    void static_helper_of_a_superinterface_is_used() {
        LoopInheritingExit loop = AgenticServices.createAgenticSystem(LoopInheritingExit.class);

        assertThat(loop.count(0)).isEqualTo(2);
    }

    public static class PoliteBase {

        @ActivationCondition(description = "the user is polite")
        public static boolean polite(@V("polite") boolean polite) {
            return polite;
        }
    }

    public static class GreeterInheritingCondition extends PoliteBase {

        @Agent(outputKey = "greeting")
        public static String greet(@V("name") String name) {
            return "Hello " + name;
        }
    }

    @Test
    void static_helper_of_a_superclass_is_used() {
        assertThat(greet(GreeterInheritingCondition.class, true)).isEqualTo("Hello Mario");
        assertThat(greet(GreeterInheritingCondition.class, false)).isNull();
    }

    public static class ProtectedPoliteBase {

        @ActivationCondition(description = "the user is polite")
        protected static boolean polite(@V("polite") boolean polite) {
            return polite;
        }
    }

    public static class GreeterInheritingProtectedCondition extends ProtectedPoliteBase {

        @Agent(outputKey = "greeting")
        public static String greet(@V("name") String name) {
            return "Hello " + name;
        }
    }

    @Test
    void protected_static_helper_of_a_superclass_is_used() {
        assertThat(greet(GreeterInheritingProtectedCondition.class, true)).isEqualTo("Hello Mario");
        assertThat(greet(GreeterInheritingProtectedCondition.class, false)).isNull();
    }

    // ── Conflicts ──

    public interface PublicAndPrivateExitLoop {

        @LoopAgent(outputKey = "count", maxIterations = 4, subAgents = Counter.class)
        int count(@V("count") int count);

        @ExitCondition(description = "the count reached 2")
        static boolean reached(@V("count") int count) {
            return count >= 2;
        }

        @ExitCondition(description = "the count reached 3")
        private static boolean enough(@V("count") int count) {
            return count >= 3;
        }
    }

    @Test
    void public_and_private_static_helpers_of_the_same_annotation_are_rejected() {
        assertThatThrownBy(() -> AgenticServices.createAgenticSystem(PublicAndPrivateExitLoop.class))
                .isInstanceOf(AgenticSystemConfigurationException.class)
                .hasMessageContaining("has two @ExitCondition helpers")
                .hasMessageContaining(PublicAndPrivateExitLoop.class.getName() + ".reached")
                .hasMessageContaining(PublicAndPrivateExitLoop.class.getName() + ".enough");
    }


    public static class LoopHelpers {

        @ExitCondition(description = "the count reached 3")
        boolean enough(@V("count") int count) {
            return count >= 3;
        }
    }

    static AgentConfigurator loopHelpers(Class<?> loopType) {
        return AgentConfigurator.builder()
                .helperObjectsResolver(type -> type == loopType ? List.of(new LoopHelpers()) : List.of())
                .build();
    }

    @Test
    void public_static_and_instance_helpers_of_the_same_annotation_are_rejected() {
        assertThatThrownBy(() ->
                        AgenticServices.createAgenticSystem(PublicExitLoop.class, loopHelpers(PublicExitLoop.class)))
                .isInstanceOf(AgenticSystemConfigurationException.class)
                .hasMessageContaining("has two @ExitCondition helpers")
                .hasMessageContaining(PublicExitLoop.class.getName() + ".reached")
                .hasMessageContaining(LoopHelpers.class.getName() + ".enough");
    }

    @Test
    void private_static_and_instance_helpers_of_the_same_annotation_are_rejected() {
        assertThatThrownBy(() ->
                        AgenticServices.createAgenticSystem(PrivateExitLoop.class, loopHelpers(PrivateExitLoop.class)))
                .isInstanceOf(AgenticSystemConfigurationException.class)
                .hasMessageContaining("has two @ExitCondition helpers")
                .hasMessageContaining(PrivateExitLoop.class.getName() + ".reached")
                .hasMessageContaining(LoopHelpers.class.getName() + ".enough");
    }
}
