package dev.langchain4j.classinstance.spring;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.Application;
import com.example.classes.AnnotatedInterface;
import com.example.classes.AnnotatedParent;
import com.example.classes.Child;
import com.example.classes.Class1;
import com.example.classes.SpringClassMetadataProviderFactory;
import dev.langchain4j.Experimental;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.classloading.ClassMetadataProvider;
import dev.langchain4j.guardrail.ToolInputGuardrail;
import dev.langchain4j.guardrail.ToolInputGuardrailRequest;
import dev.langchain4j.guardrail.ToolInputGuardrailResult;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.guardrail.ToolInputGuardrails;
import dev.langchain4j.test.mock.MockChatModel;
import java.lang.annotation.Target;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Collectors;
import java.util.stream.StreamSupport;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;

@SpringBootTest(classes = Application.class)
class ClassMetadataProviderTests {
    @Test
    void serviceLoaderFindsCorrectFactory() {
        assertThat(ClassMetadataProvider.getClassMetadataProviderFactory())
                .isInstanceOf(SpringClassMetadataProviderFactory.class);
    }

    @Test
    void loadsThingsCorrectly() {
        var factory = ClassMetadataProvider.<Method>getClassMetadataProviderFactory();

        assertThat(factory.getAnnotation(Class1.class, Experimental.class))
                .get()
                .extracting(Experimental::value)
                .isEqualTo("This is plain and boring!");

        assertThat(factory.getAnnotation(Class1.class, Target.class)).isEmpty();

        var methods = factory.getNonStaticMethodsOnClass(Class1.class);

        assertThat(methods).hasSize(2).extracting(Method::getName).containsExactlyInAnyOrder("hello", "goodbye");

        var methodsByName = StreamSupport.stream(methods.spliterator(), false)
                .collect(Collectors.toMap(Method::getName, method -> method));

        var helloMethod = methodsByName.get("hello");
        var goodbyeMethod = methodsByName.get("goodbye");

        assertThat(helloMethod).isNotNull();

        assertThat(goodbyeMethod).isNotNull();

        assertThat(factory.getAnnotation(goodbyeMethod, Experimental.class))
                .get()
                .extracting(Experimental::value)
                .isEqualTo("Just trying things out");

        assertThat(factory.getAnnotation(goodbyeMethod, Target.class)).isEmpty();

        assertThat(factory.getAnnotation(helloMethod, Experimental.class)).isEmpty();

        assertThat(factory.getAnnotation(helloMethod, Target.class)).isEmpty();
    }

    @Test
    void the_declared_lookup_only_finds_the_annotation_declared_on_the_class_itself() {
        var factory = ClassMetadataProvider.<Method>getClassMetadataProviderFactory();

        // AnnotationUtils.findAnnotation also searches the interfaces, before the superclass
        assertThat(factory.getAnnotation(Child.class, Experimental.class))
                .get()
                .extracting(Experimental::value)
                .isEqualTo("interface");

        assertThat(factory.getDeclaredAnnotation(Child.class, Experimental.class)).isEmpty();
        assertThat(factory.getDeclaredAnnotation(AnnotatedParent.class, Experimental.class))
                .get()
                .extracting(Experimental::value)
                .isEqualTo("parent");
        assertThat(factory.getDeclaredAnnotation(AnnotatedInterface.class, Experimental.class))
                .get()
                .extracting(Experimental::value)
                .isEqualTo("interface");
    }

    /** The guardrails that ran, by name. */
    static final List<String> GUARDRAILS_THAT_RAN = new CopyOnWriteArrayList<>();

    interface Assistant {

        String chat(String message);
    }

    @ToolInputGuardrails(InterfaceGuardrail.class)
    public interface GuardedInterface {}

    @ToolInputGuardrails(ParentGuardrail.class)
    public static class GuardedParent {}

    /** Not annotated itself: its superclass and its interface each declare tool input guardrails. */
    public static class GuardedChild extends GuardedParent implements GuardedInterface {

        @Tool("Searches")
        public String search(@P(name = "q") String q) {
            return "found " + q;
        }
    }

    public static class ParentGuardrail implements ToolInputGuardrail {

        @Override
        public ToolInputGuardrailResult validate(ToolInputGuardrailRequest request) {
            GUARDRAILS_THAT_RAN.add("parent");
            return success();
        }
    }

    public static class InterfaceGuardrail implements ToolInputGuardrail {

        @Override
        public ToolInputGuardrailResult validate(ToolInputGuardrailRequest request) {
            GUARDRAILS_THAT_RAN.add("interface");
            return success();
        }
    }

    @Test
    void an_ai_service_takes_the_class_guardrails_of_a_tool_from_its_superclass_before_its_interface() {
        GUARDRAILS_THAT_RAN.clear();
        var model = MockChatModel.thatCallsTool("search", Map.of("q", "cats")).thenResponds("done");

        var answer = AiServices.builder(Assistant.class)
                .chatModel(model)
                .tools(new GuardedChild())
                .build()
                .chat("find cats");

        // LangChain4j walks the hierarchy itself with getDeclaredAnnotation (class, superclasses, interfaces), so the
        // nearest declaration wins whatever the getAnnotation of the factory finds: here the interface one, since
        // AnnotationUtils.findAnnotation searches the interfaces before the superclass
        assertThat(ClassMetadataProvider.getClassMetadataProviderFactory()
                        .getAnnotation(GuardedChild.class, ToolInputGuardrails.class))
                .get()
                .extracting(guardrails -> List.of(guardrails.value()))
                .isEqualTo(List.of(InterfaceGuardrail.class));
        assertThat(answer).isEqualTo("done");
        assertThat(GUARDRAILS_THAT_RAN).containsExactly("parent");
    }
}
