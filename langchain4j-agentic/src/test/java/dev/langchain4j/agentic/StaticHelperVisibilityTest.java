package dev.langchain4j.agentic;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.langchain4j.agentic.AgenticServices.AgentConfigurator;
import dev.langchain4j.agentic.declarative.ActivationCondition;
import dev.langchain4j.agentic.declarative.BeforeCall;
import dev.langchain4j.agentic.declarative.ChatModelSupplier;
import dev.langchain4j.agentic.declarative.ConditionalAgent;
import dev.langchain4j.agentic.declarative.ExitCondition;
import dev.langchain4j.agentic.declarative.HumanInTheLoop;
import dev.langchain4j.agentic.declarative.LoopAgent;
import dev.langchain4j.agentic.declarative.Output;
import dev.langchain4j.agentic.declarative.SequenceAgent;
import dev.langchain4j.agentic.planner.AgenticSystemConfigurationException;
import dev.langchain4j.agentic.scope.AgenticScope;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.service.UserMessage;
import dev.langchain4j.service.V;
import dev.langchain4j.test.mock.MockChatModel;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Tests that a static helper method of an agent type is used whatever its visibility, on a class or on an interface,
 * declared by the type or inherited: a static helper that was not public used to be ignored silently. A static helper
 * declared by a type hides the inherited ones with the same annotation.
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

    static final MockChatModel PRIVATE_MODEL = MockChatModel.thatResponds("private").thenRepeats();

    public interface PrivatelySuppliedTranslator {

        @UserMessage("Translate {{text}}")
        @Agent(outputKey = "translation")
        String translate(@V("text") String text);

        @ChatModelSupplier
        private static ChatModel chatModel() {
            return PRIVATE_MODEL;
        }
    }

    public interface PrivatelySuppliedTranslation {

        @SequenceAgent(outputKey = "translation", subAgents = PrivatelySuppliedTranslator.class)
        String run(@V("text") String text);
    }

    @Test
    void private_static_chat_model_supplier_of_an_ai_agent_interface_is_used() {
        MockChatModel systemModel = MockChatModel.thatResponds("system");

        PrivatelySuppliedTranslation translation =
                AgenticServices.createAgenticSystem(PrivatelySuppliedTranslation.class, systemModel);

        assertThat(translation.run("ciao")).isEqualTo("private");
        assertThat(systemModel.requests()).isEmpty();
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

    // ── A static helper hides the ones with the same annotation of the supertypes of its declaring type ──

    /**
     * Runs the given loop type from 0, as the only subagent of a sequence, and returns the count it stopped at: 2
     * with the exit condition of {@link ExitRule}, 4 without any.
     */
    static Object count(Class<?> loopType) {
        UntypedAgent sequence = AgenticServices.sequenceBuilder()
                .subAgents(loopType)
                .outputKey("count")
                .build();
        return sequence.invoke(Map.of("count", 0));
    }

    public interface LoopReplacingExitWithAnotherName extends ExitRule {

        @LoopAgent(outputKey = "count", maxIterations = 4, subAgents = Counter.class)
        int count(@V("count") int count);

        @ExitCondition(description = "the count reached 3")
        static boolean enough(@V("count") int count) {
            return count >= 3;
        }
    }

    public interface LoopReplacingExitWithOtherParameters extends ExitRule {

        @LoopAgent(outputKey = "count", maxIterations = 4, subAgents = Counter.class)
        int count(@V("count") int count);

        @ExitCondition(description = "the count reached 3")
        static boolean reached(AgenticScope agenticScope) {
            return agenticScope.readState("count", 0) >= 3;
        }
    }

    public interface LoopReplacingExitWithTheSameSignature extends ExitRule {

        @LoopAgent(outputKey = "count", maxIterations = 4, subAgents = Counter.class)
        int count(@V("count") int count);

        @ExitCondition(description = "the count reached 3")
        static boolean reached(@V("count") int count) {
            return count >= 3;
        }
    }

    public interface PrivateExitRule {

        @ExitCondition(description = "the count reached 2")
        private static boolean reached(@V("count") int count) {
            return count >= 2;
        }
    }

    public interface LoopReplacingPrivateExit extends PrivateExitRule {

        @LoopAgent(outputKey = "count", maxIterations = 4, subAgents = Counter.class)
        int count(@V("count") int count);

        @ExitCondition(description = "the count reached 3")
        private static boolean reached(@V("count") int count) {
            return count >= 3;
        }
    }

    public interface StricterExitRule extends ExitRule {

        @ExitCondition(description = "the count reached 3")
        static boolean enough(@V("count") int count) {
            return count >= 3;
        }
    }

    /**
     * Declares no exit condition, and lists {@link ExitRule} before the {@link StricterExitRule} hiding it.
     */
    public interface LoopInheritingStricterExit extends ExitRule, StricterExitRule {

        @LoopAgent(outputKey = "count", maxIterations = 4, subAgents = Counter.class)
        int count(@V("count") int count);
    }

    public interface OtherExitRule {

        @ExitCondition(description = "the count reached 1")
        static boolean reached(@V("count") int count) {
            return count >= 1;
        }
    }

    /**
     * Its exit condition hides the two inherited from unrelated types, which conflict without it.
     */
    public interface LoopSettlingTwoExits extends ExitRule, OtherExitRule {

        @LoopAgent(outputKey = "count", maxIterations = 4, subAgents = Counter.class)
        int count(@V("count") int count);

        @ExitCondition(description = "the count reached 3")
        static boolean enough(@V("count") int count) {
            return count >= 3;
        }
    }

    @ParameterizedTest
    @ValueSource(
            classes = {
                LoopReplacingExitWithAnotherName.class,
                LoopReplacingExitWithOtherParameters.class,
                LoopReplacingExitWithTheSameSignature.class,
                LoopReplacingPrivateExit.class,
                LoopInheritingStricterExit.class,
                LoopSettlingTwoExits.class
            })
    void static_helper_hides_the_ones_of_the_supertypes_of_its_declaring_type(Class<?> loopType) {
        assertThat(count(loopType)).isEqualTo(3);
    }

    public static class GreeterReplacingCondition extends PoliteBase {

        @Agent(outputKey = "greeting")
        public static String greet(@V("name") String name) {
            return "Hello " + name;
        }

        @ActivationCondition(description = "the user is rude")
        static boolean rude(@V("polite") boolean polite) {
            return !polite;
        }
    }

    @Test
    void static_activation_condition_of_a_class_hides_the_one_of_its_superclass() {
        assertThat(greet(GreeterReplacingCondition.class, false)).isEqualTo("Hello Mario");
        assertThat(greet(GreeterReplacingCondition.class, true)).isNull();
    }

    public static class Shouter {

        @Agent(outputKey = "greeting")
        public static String shout(@V("name") String name) {
            return name.toUpperCase() + "!";
        }
    }

    public interface GreetingRules {

        @ActivationCondition(value = Greeter.class, description = "the user is polite")
        static boolean polite(@V("polite") boolean polite) {
            return polite;
        }

        @ActivationCondition(value = Shouter.class, description = "the user is rude")
        static boolean rude(@V("polite") boolean polite) {
            return !polite;
        }
    }

    public interface GreetingNeverShouting extends GreetingRules {

        @ConditionalAgent(
                outputKey = "greeting",
                subAgents = {Greeter.class, Shouter.class})
        String greet(@V("name") String name, @V("polite") boolean polite);

        @ActivationCondition(value = Shouter.class, description = "never")
        static boolean never(@V("polite") boolean polite) {
            return false;
        }
    }

    @Test
    void static_activation_condition_hides_only_the_inherited_one_naming_the_same_subagent() {
        GreetingNeverShouting greeting = AgenticServices.createAgenticSystem(GreetingNeverShouting.class);

        assertThat(greeting.greet("Mario", true)).isEqualTo("Hello Mario");
        assertThat(greeting.greet("Mario", false)).isNull();
    }

    public interface PoliteRule {

        @ActivationCondition(description = "the user is polite")
        static boolean polite(@V("polite") boolean polite) {
            return polite;
        }
    }

    public interface GreetingInheritingConditionWithoutValue extends PoliteRule {

        @ConditionalAgent(outputKey = "greeting", subAgents = Greeter.class)
        String greet(@V("name") String name, @V("polite") boolean polite);

        @ActivationCondition(Greeter.class)
        static boolean always(@V("polite") boolean polite) {
            return true;
        }
    }

    @Test
    void static_activation_condition_with_a_value_does_not_hide_an_inherited_one_without_value() {
        assertThatThrownBy(() -> AgenticServices.createAgenticSystem(GreetingInheritingConditionWithoutValue.class))
                .isInstanceOf(AgenticSystemConfigurationException.class)
                .hasMessageContaining(PoliteRule.class.getName() + ".polite")
                .hasMessageContaining("has no value");
    }

    public interface PoliteRoute {

        @ActivationCondition(value = Greeter.class, description = "the user is polite")
        static boolean enabled(@V("polite") boolean polite) {
            return polite;
        }
    }

    public interface RudeRoute {

        @ActivationCondition(value = Shouter.class, description = "the user is rude")
        static boolean enabled(@V("polite") boolean polite) {
            return !polite;
        }
    }

    public interface RoutedGreeting extends PoliteRoute, RudeRoute {

        @ConditionalAgent(
                outputKey = "greeting",
                subAgents = {Greeter.class, Shouter.class})
        String greet(@V("name") String name, @V("polite") boolean polite);
    }

    @Test
    void same_signature_conditions_of_two_unrelated_superinterfaces_both_apply() {
        RoutedGreeting greeting = AgenticServices.createAgenticSystem(RoutedGreeting.class);

        assertThat(greeting.greet("Mario", true)).isEqualTo("Hello Mario");
        assertThat(greeting.greet("Mario", false)).isEqualTo("MARIO!");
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
                .hasMessageContaining(PublicAndPrivateExitLoop.class.getName() + ".enough")
                .hasMessageContaining("keep only one of them");
    }

    public interface LoopInheritingTwoExits extends ExitRule, OtherExitRule {

        @LoopAgent(outputKey = "count", maxIterations = 4, subAgents = Counter.class)
        int count(@V("count") int count);
    }

    @Test
    void static_helpers_inherited_from_two_unrelated_types_are_rejected_even_with_the_same_signature() {
        assertThatThrownBy(() -> AgenticServices.createAgenticSystem(LoopInheritingTwoExits.class))
                .isInstanceOf(AgenticSystemConfigurationException.class)
                .hasMessageContaining("has two @ExitCondition helpers")
                .hasMessageContaining(ExitRule.class.getName() + ".reached")
                .hasMessageContaining(OtherExitRule.class.getName() + ".reached")
                .hasMessageContaining("declare one in " + LoopInheritingTwoExits.class.getName());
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
