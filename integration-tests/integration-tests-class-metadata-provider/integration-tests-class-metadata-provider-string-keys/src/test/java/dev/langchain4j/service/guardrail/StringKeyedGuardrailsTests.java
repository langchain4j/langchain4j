package dev.langchain4j.service.guardrail;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.StringKeyedClassMetadataProviderFactory;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.classloading.ClassMetadataProvider;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.guardrail.InputGuardrail;
import dev.langchain4j.guardrail.InputGuardrailRequest;
import dev.langchain4j.guardrail.InputGuardrailResult;
import dev.langchain4j.guardrail.OutputGuardrail;
import dev.langchain4j.guardrail.OutputGuardrailRequest;
import dev.langchain4j.guardrail.OutputGuardrailResult;
import dev.langchain4j.guardrail.ToolInputGuardrail;
import dev.langchain4j.guardrail.ToolInputGuardrailRequest;
import dev.langchain4j.guardrail.ToolInputGuardrailResult;
import dev.langchain4j.guardrail.ToolOutputGuardrail;
import dev.langchain4j.guardrail.ToolOutputGuardrailRequest;
import dev.langchain4j.guardrail.ToolOutputGuardrailResult;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.TokenStream;
import dev.langchain4j.service.UserMessage;
import dev.langchain4j.test.mock.MockChatModel;
import dev.langchain4j.test.mock.MockStreamingChatModel;
import java.lang.reflect.Method;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * The guardrails of an AI service are found, and run, when the method keys of the {@code ClassMetadataProviderFactory}
 * are not {@link Method}s, in the blocking and in the non-blocking modes: input and output guardrails,
 * declared on the method or on the class, and for AI services that inherit the same method.
 */
class StringKeyedGuardrailsTests {
    static final AtomicInteger KO_RUNS = new AtomicInteger();

    public interface MyAiService {
        @UserMessage("Say Hi!")
        @InputGuardrails(OKGuardrail.class)
        String hi();

        @UserMessage("Say Hi!")
        @InputGuardrails(KOGuardrail.class)
        String ko();

        @UserMessage("Say Hi!")
        @InputGuardrails(KOGuardrail.class)
        CompletableFuture<String> koAsync();

        @UserMessage("Say Hi!")
        CompletableFuture<String> noGuardrailsAsync();

        @UserMessage("Say Hi!")
        @OutputGuardrails(RewritingGuardrail.class)
        String rewritten();

        @UserMessage("Say Hi!")
        @OutputGuardrails(RewritingGuardrail.class)
        CompletableFuture<String> rewrittenAsync();
    }

    public interface MyStreamingAiService {
        @UserMessage("Say Hi!")
        @OutputGuardrails(RewritingGuardrail.class)
        TokenStream rewritten();

        @UserMessage("Say Hi!")
        @OutputGuardrails(RewritingGuardrail.class)
        Flow.Publisher<String> rewrittenReactive();

        @UserMessage("Say Hi!")
        @InputGuardrails(KOGuardrail.class)
        Flow.Publisher<String> koReactive();
    }

    public interface NoAnnotationsAiService {
        @UserMessage("Say Hi!")
        String hi();
    }

    @InputGuardrails(KOGuardrail.class)
    public interface ClassLevelAiService {
        @UserMessage("Say Hi!")
        String hi();
    }

    public interface BaseAiService {
        @UserMessage("Say Hi!")
        String hi();
    }

    @InputGuardrails(KOGuardrail.class)
    public interface GuardedAiService extends BaseAiService {}

    public interface UnguardedAiService extends BaseAiService {}

    public static class OKGuardrail implements InputGuardrail {
        @Override
        public InputGuardrailResult validate(dev.langchain4j.data.message.UserMessage userMessage) {
            return success();
        }

        @Override
        public CompletableFuture<InputGuardrailResult> validateAsync(InputGuardrailRequest request) {
            return CompletableFuture.completedFuture(success());
        }
    }

    public static class KOGuardrail implements InputGuardrail {
        @Override
        public InputGuardrailResult validate(dev.langchain4j.data.message.UserMessage userMessage) {
            KO_RUNS.incrementAndGet();
            return failure("KO");
        }

        @Override
        public CompletableFuture<InputGuardrailResult> validateAsync(InputGuardrailRequest request) {
            return CompletableFuture.completedFuture(validate(request.userMessage()));
        }
    }

    public static class RewritingGuardrail implements OutputGuardrail {
        @Override
        public OutputGuardrailResult validate(AiMessage responseFromLLM) {
            return successWith("Rewritten!");
        }

        @Override
        public CompletableFuture<OutputGuardrailResult> validateAsync(OutputGuardrailRequest request) {
            return CompletableFuture.completedFuture(validate(request));
        }
    }

    private static final ChatModel CHAT_MODEL =
            MockChatModel.thatResponds("Hi!").thenRepeats();

    private final MyAiService aiService =
            AiServices.builder(MyAiService.class).chatModel(CHAT_MODEL).build();

    @Test
    void theFactoryWithStringKeysIsTheOneInUse() {
        assertThat(ClassMetadataProvider.getClassMetadataProviderFactory())
                .isInstanceOf(StringKeyedClassMetadataProviderFactory.class);
    }

    @Test
    void guardrailsAreFoundAndRunWhenInvokingBlocking() {
        var before = KO_RUNS.get();

        assertThat(aiService.hi()).isEqualTo("Hi!");
        assertThatThrownBy(aiService::ko).hasMessageContaining("KO");
        assertThat(KO_RUNS.get()).isEqualTo(before + 1);
    }

    @Test
    void guardrailsAreFoundAndRunWhenInvokingNonBlocking() {
        var before = KO_RUNS.get();

        assertThat(aiService.koAsync())
                .failsWithin(Duration.ofSeconds(10))
                .withThrowableThat()
                .withMessageContaining("KO");
        assertThat(KO_RUNS.get()).isEqualTo(before + 1);
        assertThat(aiService.noGuardrailsAsync())
                .succeedsWithin(Duration.ofSeconds(10))
                .isEqualTo("Hi!");
    }

    @Test
    void outputGuardrailsAreFoundAndRunWhenInvokingBlockingAndNonBlocking() {
        assertThat(aiService.rewritten()).isEqualTo("Rewritten!");
        assertThat(aiService.rewrittenAsync())
                .succeedsWithin(Duration.ofSeconds(10))
                .isEqualTo("Rewritten!");
    }

    @Test
    void classLevelGuardrailsAreFoundAndRun() {
        var before = KO_RUNS.get();
        var classLevelAiService = AiServices.builder(ClassLevelAiService.class)
                .chatModel(CHAT_MODEL)
                .build();

        assertThatThrownBy(classLevelAiService::hi).hasMessageContaining("KO");
        assertThat(KO_RUNS.get()).isEqualTo(before + 1);
    }

    @Test
    void servicesInheritingTheSameMethodRunTheirOwnGuardrails() {
        var before = KO_RUNS.get();
        var guardedAiService =
                AiServices.builder(GuardedAiService.class).chatModel(CHAT_MODEL).build();
        var unguardedAiService = AiServices.builder(UnguardedAiService.class)
                .chatModel(CHAT_MODEL)
                .build();

        assertThatThrownBy(guardedAiService::hi).hasMessageContaining("KO");
        assertThat(unguardedAiService.hi()).isEqualTo("Hi!");
        assertThat(KO_RUNS.get()).isEqualTo(before + 1);
    }

    @Test
    void guardrailsSetOnTheBuilderAreFoundAndRun() {
        var before = KO_RUNS.get();
        var builderLevelAiService = AiServices.builder(NoAnnotationsAiService.class)
                .chatModel(CHAT_MODEL)
                .inputGuardrails(new KOGuardrail())
                .build();

        assertThatThrownBy(builderLevelAiService::hi).hasMessageContaining("KO");
        assertThat(KO_RUNS.get()).isEqualTo(before + 1);
    }

    @Test
    void outputGuardrailsAreFoundAndRunWhenStreaming() {
        var response = new CompletableFuture<ChatResponse>();

        streamingAiService()
                .rewritten()
                .onPartialResponse(partialResponse -> {})
                .onCompleteResponse(response::complete)
                .onError(response::completeExceptionally)
                .start();

        assertThat(response)
                .succeedsWithin(Duration.ofSeconds(10))
                .extracting(completeResponse -> completeResponse.aiMessage().text())
                .isEqualTo("Rewritten!");
    }

    @Test
    void outputGuardrailsAreFoundAndRunWhenReactive() {
        assertThat(collect(streamingAiService().rewrittenReactive()))
                .succeedsWithin(Duration.ofSeconds(10))
                .isEqualTo(List.of("Rewritten!"));
    }

    @Test
    void inputGuardrailsAreFoundAndRunWhenReactive() {
        var before = KO_RUNS.get();

        assertThat(collect(streamingAiService().koReactive()))
                .failsWithin(Duration.ofSeconds(10))
                .withThrowableThat()
                .withMessageContaining("KO");
        assertThat(KO_RUNS.get()).isEqualTo(before + 1);
    }

    public interface BaseSearchTools {
        @Tool("Searches")
        @ToolOutputGuardrails(RedactingToolOutputGuardrail.class)
        String search(@P(name = "q") String q);
    }

    @ToolInputGuardrails(CheckingToolInputGuardrail.class)
    public static class SearchTools implements BaseSearchTools {
        @Override
        public String search(String q) {
            return "found " + q;
        }
    }

    public static class CheckingToolInputGuardrail implements ToolInputGuardrail {
        @Override
        public ToolInputGuardrailResult validate(ToolInputGuardrailRequest request) {
            return successWithArguments(Map.of("q", request.toolArgumentsAsMap().get("q") + "-checked"));
        }
    }

    public static class RedactingToolOutputGuardrail implements ToolOutputGuardrail {
        @Override
        public ToolOutputGuardrailResult validate(ToolOutputGuardrailRequest request) {
            return successWith(request.text() + " (redacted)");
        }
    }

    @Test
    void toolClassAndMethodGuardrailsAreFoundAndRun() {
        var model = MockChatModel.thatCallsTool("search", Map.of("q", "cats")).thenResponds("done");
        var assistant = AiServices.builder(NoAnnotationsAiService.class)
                .chatModel(model)
                .tools(new SearchTools())
                .build();

        assertThat(assistant.hi()).isEqualTo("done");
        assertThat(model.requests().get(1).messages())
                .filteredOn(ToolExecutionResultMessage.class::isInstance)
                .map(ToolExecutionResultMessage.class::cast)
                .singleElement()
                .extracting(ToolExecutionResultMessage::text)
                .asString()
                .endsWith("found cats-checked (redacted)");
    }

    private static MyStreamingAiService streamingAiService() {
        return AiServices.builder(MyStreamingAiService.class)
                .streamingChatModel(MockStreamingChatModel.thatResponds("Hi!"))
                .build();
    }

    private static CompletableFuture<List<String>> collect(Flow.Publisher<String> publisher) {
        var items = new ArrayList<String>();
        var result = new CompletableFuture<List<String>>();
        publisher.subscribe(new Flow.Subscriber<>() {
            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                subscription.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(String item) {
                items.add(item);
            }

            @Override
            public void onError(Throwable throwable) {
                result.completeExceptionally(throwable);
            }

            @Override
            public void onComplete() {
                result.complete(items);
            }
        });
        return result;
    }
}
