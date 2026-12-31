package dev.langchain4j.classinstance.spring;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.Application;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.guardrail.ToolInputGuardrail;
import dev.langchain4j.guardrail.ToolInputGuardrailRequest;
import dev.langchain4j.guardrail.ToolInputGuardrailResult;
import dev.langchain4j.guardrail.ToolOutputGuardrail;
import dev.langchain4j.guardrail.ToolOutputGuardrailRequest;
import dev.langchain4j.guardrail.ToolOutputGuardrailResult;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.guardrail.ToolInputGuardrails;
import dev.langchain4j.service.guardrail.ToolOutputGuardrails;
import dev.langchain4j.test.mock.MockChatModel;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.aopalliance.intercept.MethodInterceptor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.aop.framework.autoproxy.BeanNameAutoProxyCreator;
import org.springframework.aop.support.AopUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Tool guardrail annotations on Spring beans that Spring wraps in an AOP proxy, as it does for {@code @Transactional}
 * or {@code @Cacheable}: a CGLIB proxy, which subclasses the class of the bean, and a JDK dynamic proxy, which only
 * implements its interfaces. The tools are called through the proxy, and both the class and the method annotations
 * apply.
 */
@SpringBootTest(classes = {Application.class, SpringProxiedToolGuardrailsTests.ProxyConfiguration.class})
class SpringProxiedToolGuardrailsTests {

    /** What ran, in order: the guardrails, the proxy and the tool. */
    static final List<String> CALLS = new CopyOnWriteArrayList<>();

    interface Assistant {

        String chat(String message);
    }

    @ToolInputGuardrails(ClassInputGuardrail.class)
    public static class CglibProxiedTools {

        @Tool("Searches")
        @ToolOutputGuardrails(MethodOutputGuardrail.class)
        public String search(@P(name = "q") String q) {
            CALLS.add("tool " + q);
            return "found " + q;
        }
    }

    /** With a JDK proxy, the annotations of the tool are read from the interface that declares the tool method. */
    @ToolInputGuardrails(ClassInputGuardrail.class)
    public interface JdkProxiedToolsApi {

        @Tool("Searches")
        @ToolOutputGuardrails(MethodOutputGuardrail.class)
        String search(@P(name = "q") String q);
    }

    public static class JdkProxiedTools implements JdkProxiedToolsApi {

        @Override
        public String search(String q) {
            CALLS.add("tool " + q);
            return "found " + q;
        }
    }

    public static class ClassInputGuardrail implements ToolInputGuardrail {

        @Override
        public ToolInputGuardrailResult validate(ToolInputGuardrailRequest request) {
            CALLS.add("class input guardrail");
            return successWithArguments(Map.of("q", request.toolArgumentsAsMap().get("q") + "-checked"));
        }
    }

    public static class MethodOutputGuardrail implements ToolOutputGuardrail {

        @Override
        public ToolOutputGuardrailResult validate(ToolOutputGuardrailRequest request) {
            CALLS.add("method output guardrail");
            return successWith(request.text() + " (redacted)");
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class ProxyConfiguration {

        @Bean
        CglibProxiedTools cglibProxiedTools() {
            return new CglibProxiedTools();
        }

        @Bean
        JdkProxiedToolsApi jdkProxiedTools() {
            return new JdkProxiedTools();
        }

        @Bean
        static MethodInterceptor recordingInterceptor() {
            return invocation -> {
                CALLS.add("proxy " + invocation.getMethod().getName());
                return invocation.proceed();
            };
        }

        @Bean
        static BeanNameAutoProxyCreator cglibProxyCreator() {
            var creator = new BeanNameAutoProxyCreator();
            creator.setBeanNames("cglibProxiedTools");
            creator.setInterceptorNames("recordingInterceptor");
            creator.setProxyTargetClass(true);
            return creator;
        }

        @Bean
        static BeanNameAutoProxyCreator jdkProxyCreator() {
            var creator = new BeanNameAutoProxyCreator();
            creator.setBeanNames("jdkProxiedTools");
            creator.setInterceptorNames("recordingInterceptor");
            creator.setProxyTargetClass(false);
            return creator;
        }
    }

    @Autowired
    CglibProxiedTools cglibProxiedTools;

    @Autowired
    JdkProxiedToolsApi jdkProxiedTools;

    @BeforeEach
    void clearCalls() {
        CALLS.clear();
    }

    @Test
    void the_class_and_method_guardrails_of_a_cglib_proxied_bean_apply() {
        assertThat(AopUtils.isCglibProxy(cglibProxiedTools)).isTrue();

        var model = callingSearch();

        assistant(model, cglibProxiedTools).chat("find cats");

        assertGuardedThroughTheProxy(model);
    }

    @Test
    void the_class_and_method_guardrails_of_a_jdk_proxied_bean_apply() {
        assertThat(AopUtils.isJdkDynamicProxy(jdkProxiedTools)).isTrue();

        var model = callingSearch();

        assistant(model, jdkProxiedTools).chat("find cats");

        assertGuardedThroughTheProxy(model);
    }

    private static MockChatModel callingSearch() {
        return MockChatModel.thatCallsTool("search", Map.of("q", "cats")).thenResponds("done");
    }

    private static Assistant assistant(MockChatModel model, Object tools) {
        return AiServices.builder(Assistant.class).chatModel(model).tools(tools).build();
    }

    private static void assertGuardedThroughTheProxy(MockChatModel model) {
        assertThat(CALLS)
                .containsExactly(
                        "class input guardrail", "proxy search", "tool cats-checked", "method output guardrail");
        assertThat(model.requests().get(1).messages())
                .filteredOn(ToolExecutionResultMessage.class::isInstance)
                .map(ToolExecutionResultMessage.class::cast)
                .singleElement()
                .extracting(ToolExecutionResultMessage::text)
                .asString()
                .endsWith("found cats-checked (redacted)");
    }
}
