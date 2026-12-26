package dev.langchain4j.service;

import static dev.langchain4j.data.message.SystemMessage.systemMessage;
import static dev.langchain4j.data.message.UserMessage.userMessage;
import static dev.langchain4j.model.chat.Capability.RESPONSE_FORMAT_JSON_SCHEMA;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import dev.langchain4j.memory.ChatMemory;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.service.memory.ChatMemoryAccess;
import dev.langchain4j.test.mock.MockChatModel;
import org.junit.jupiter.api.Test;

class AiServicesTest {

    interface Assistant {

        String chat(String message);

        default int getInt() {
            return 42;
        }

        default int getException() {
            throw new RuntimeException("oops");
        }
    }

    private final ChatModel chatModel = mock(ChatModel.class);

    private final Assistant assistant =
            AiServices.builder(Assistant.class).chatModel(chatModel).build();

    @Test
    void should_not_call_chatModel_when_Object_methods_are_called() throws Exception {

        // when
        assistant.getClass();
        assistant.hashCode();
        assistant.equals(assistant);
        assistant.toString();
        synchronized (assistant) {
            assistant.notify();
            assistant.notifyAll();
        }

        // then
        verifyNoInteractions(chatModel);
    }

    @Test
    void test_default_method() {
        assertThat(assistant.getInt()).isEqualTo(42);
        verifyNoInteractions(chatModel);
    }

    @Test
    void test_default_method_throwing_exception() {
        assertThatThrownBy(() -> assistant.getException())
                .isExactlyInstanceOf(RuntimeException.class)
                .hasMessage("oops");
        verifyNoInteractions(chatModel);
    }

    interface AssistantWithMemoryAccess extends ChatMemoryAccess {

        String chat(@MemoryId String memoryId, @UserMessage String message);
    }

    @Test
    void should_not_call_chatModel_when_ChatMemoryAccess_methods_are_called() {

        // given
        ChatModel chatModel = spy(MockChatModel.thatResponds("Hi"));
        AssistantWithMemoryAccess assistant = AiServices.builder(AssistantWithMemoryAccess.class)
                .chatModel(chatModel)
                .chatMemoryProvider(memoryId -> MessageWindowChatMemory.withMaxMessages(10))
                .build();
        assistant.chat("known", "Hello");

        // when
        ChatMemory knownMemory = assistant.getChatMemory("known");
        boolean knownEvicted = assistant.evictChatMemory("known");

        // then
        assertThat(knownMemory.messages()).hasSize(2);
        assertThat(knownEvicted).isTrue();
        assertThat(assistant.getChatMemory("known")).isNull();
        assertThat(assistant.evictChatMemory("unknown")).isFalse();
        verify(chatModel, times(1)).chat(any(ChatRequest.class));
    }

    @Test
    void should_seed_chat_memory_before_the_first_invocation() {
        MockChatModel model = MockChatModel.thatResponds("Hi");
        AssistantWithMemoryAccess assistant = AiServices.builder(AssistantWithMemoryAccess.class)
                .chatModel(model)
                .chatMemoryProvider(id -> MessageWindowChatMemory.withMaxMessages(10))
                .build();

        assertThat(assistant.getChatMemory("new")).isNull();
        ChatMemory memory = assistant.getOrCreateChatMemory("new");
        memory.add(userMessage("My name is Alice"));
        assertThat(assistant.getOrCreateChatMemory("new")).isSameAs(memory);
        assertThat(assistant.getChatMemory("other")).isNull();
        assertThat(model.requests()).isEmpty();

        assistant.chat("new", "Hello");

        assertThat(model.requests())
                .singleElement()
                .satisfies(request -> assertThat(request.messages())
                        .containsExactly(userMessage("My name is Alice"), userMessage("Hello")));
        assertThat(assistant.getChatMemory("new")).isSameAs(memory);
        assertThat(assistant.evictChatMemory("new")).isTrue();
        assertThat(assistant.getOrCreateChatMemory("new")).isNotSameAs(memory);
    }

    @Test
    void should_propagate_provider_failures_without_creating_a_memory_or_calling_the_model() {
        MockChatModel model = MockChatModel.thatResponds("Hi");
        IllegalStateException failure = new IllegalStateException("Cannot load conversation");
        AssistantWithMemoryAccess assistant = AiServices.builder(AssistantWithMemoryAccess.class)
                .chatModel(model)
                .chatMemoryProvider(id -> {
                    throw failure;
                })
                .build();

        assertThatThrownBy(() -> assistant.getOrCreateChatMemory("new")).isSameAs(failure);
        assertThat(assistant.getChatMemory("new")).isNull();
        assertThat(model.requests()).isEmpty();
    }

    interface AssistantWithSingleMemoryAccess extends ChatMemoryAccess {

        String chat(String message);
    }

    @Test
    void should_return_the_shared_chat_memory_for_any_id() {
        ChatMemory memory = MessageWindowChatMemory.withMaxMessages(10);
        AssistantWithSingleMemoryAccess assistant = AiServices.builder(AssistantWithSingleMemoryAccess.class)
                .chatModel(MockChatModel.thatResponds("Hi"))
                .chatMemory(memory)
                .build();

        assertThat(assistant.getOrCreateChatMemory("any")).isSameAs(memory);
        assertThat(assistant.getChatMemory("any")).isNull();
    }

    @Test
    void should_fail_with_a_clear_error_when_evicting_the_single_chat_memory_of_an_AI_service() {

        // given
        ChatMemory chatMemory = MessageWindowChatMemory.withMaxMessages(10);
        AssistantWithSingleMemoryAccess assistant = AiServices.builder(AssistantWithSingleMemoryAccess.class)
                .chatModel(MockChatModel.thatResponds("Hi"))
                .chatMemory(chatMemory)
                .build();
        assistant.chat("Hello");

        // when-then
        assertThatThrownBy(() -> assistant.evictChatMemory("default"))
                .isExactlyInstanceOf(UnsupportedOperationException.class)
                .hasMessage("Cannot evict the chat memory of the memory id 'default': this AI service has a single"
                        + " chat memory, shared by all the memory ids. Configure it with chatMemoryProvider(...)"
                        + " instead of chatMemory(...) to have a chat memory for each memory id, which can be"
                        + " evicted.");
        assertThat(chatMemory.messages()).hasSize(2);
    }

    @Test
    void test_getClass() {
        // dynamic proxies don't intercept final methods
        assertThat(assistant.getClass()).isNotEqualTo(Assistant.class);
    }

    @Test
    void test_hashCode() {
        assertThat(assistant.hashCode())
                .isNotZero()
                .isEqualTo(assistant.hashCode())
                .isEqualTo(System.identityHashCode(assistant))
                .isEqualTo(System.identityHashCode(assistant))
                .isNotEqualTo(AiServices.create(Assistant.class, chatModel).hashCode());
    }

    @Test
    void test_equals() throws Exception {
        assertThat(assistant.equals(assistant)).isTrue();
        assertThat(assistant.equals(new Object())).isFalse();
        assertThat(assistant.equals(AiServices.create(Assistant.class, chatModel)))
                .isFalse();
    }

    @Test
    void test_toString() throws Exception {
        assertThat(assistant.toString()).startsWith("dev.langchain4j.service.AiServicesTest$Assistant@");
    }

    @Test
    void should_handle_null_chat_model() {
        assertThatThrownBy(() ->
                        AiServices.builder(Assistant.class).chatModel(null).build())
                .isInstanceOf(IllegalConfigurationException.class)
                .hasMessageContaining("chatModel");
    }

    @Test
    void should_handle_non_interface_class() {
        assertThatThrownBy(() ->
                        AiServices.builder(String.class).chatModel(chatModel).build())
                .isInstanceOf(IllegalConfigurationException.class);
    }

    @Test
    void should_create_different_instances_for_same_interface() {
        Assistant assistant1 =
                AiServices.builder(Assistant.class).chatModel(chatModel).build();

        Assistant assistant2 =
                AiServices.builder(Assistant.class).chatModel(chatModel).build();

        assertThat(assistant1).isNotSameAs(assistant2);
        assertThat(assistant1.equals(assistant2)).isFalse();
        assertThat(assistant1.hashCode()).isNotEqualTo(assistant2.hashCode());
    }

    @Test
    void should_preserve_interface_type() {
        assertThat(assistant).isInstanceOf(Assistant.class);
        assertThat(Assistant.class.isAssignableFrom(assistant.getClass())).isTrue();
    }

    interface ChefAssistant {

        @SystemMessage("You are a professional chef.")
        String answer(String question);
    }

    @Test
    void should_transform_system_message() {

        // given
        ChatModel chatModel = spy(MockChatModel.thatResponds("Grill for 30 minutes."));

        ChefAssistant chef = AiServices.builder(ChefAssistant.class)
                .chatModel(chatModel)
                .systemMessageTransformer(msg -> msg + " Keep your answer to one sentence.")
                .build();

        // when
        chef.answer("How long should I grill chicken?");

        // then
        verify(chatModel)
                .chat(ChatRequest.builder()
                        .messages(
                                systemMessage("You are a professional chef. Keep your answer to one sentence."),
                                userMessage("How long should I grill chicken?"))
                        .build());
    }

    @Test
    void should_transform_system_message_with_invocation_context() {

        // given
        ChatModel chatModel = spy(MockChatModel.thatResponds("Grill for 30 minutes."));

        ChefAssistant chef = AiServices.builder(ChefAssistant.class)
                .chatModel(chatModel)
                .systemMessageTransformer((msg, ctx) -> msg + " Method: " + ctx.methodName() + ".")
                .build();

        // when
        chef.answer("How long should I grill chicken?");

        // then
        verify(chatModel)
                .chat(ChatRequest.builder()
                        .messages(
                                systemMessage("You are a professional chef. Method: answer."),
                                userMessage("How long should I grill chicken?"))
                        .build());
    }

    @Test
    void should_add_system_message_via_transformer_when_none_is_configured() {

        // given
        ChatModel chatModel = spy(MockChatModel.thatResponds("4"));

        Assistant assistant = AiServices.builder(Assistant.class)
                .chatModel(chatModel)
                .systemMessageTransformer(msg -> "You are a helpful assistant.")
                .build();

        // when
        assistant.chat("What is 2 + 2?");

        // then
        verify(chatModel)
                .chat(ChatRequest.builder()
                        .messages(systemMessage("You are a helpful assistant."), userMessage("What is 2 + 2?"))
                        .build());
    }

    @Test
    void should_transform_system_message_from_system_message_provider() {

        // given
        ChatModel chatModel = spy(MockChatModel.thatResponds("4"));

        Assistant assistant = AiServices.builder(Assistant.class)
                .chatModel(chatModel)
                .systemMessageProvider(memoryId -> "You are a helpful assistant.")
                .systemMessageTransformer(msg -> msg + " Always be concise.")
                .build();

        // when
        assistant.chat("What is 2 + 2?");

        // then
        verify(chatModel)
                .chat(ChatRequest.builder()
                        .messages(
                                systemMessage("You are a helpful assistant. Always be concise."),
                                userMessage("What is 2 + 2?"))
                        .build());
    }

    interface ChatResponseAssistant {

        ChatResponse chat(String message);
    }

    @Test
    void should_not_append_output_format_instructions_when_return_type_is_ChatResponse() {

        // given
        ChatModel chatModel = spy(MockChatModel.thatResponds("Hi"));

        ChatResponseAssistant assistant = AiServices.builder(ChatResponseAssistant.class)
                .chatModel(chatModel)
                .build();

        // when
        ChatResponse chatResponse = assistant.chat("Hello");

        // then
        assertThat(chatResponse.aiMessage().text()).isEqualTo("Hi");
        verify(chatModel)
                .chat(ChatRequest.builder().messages(userMessage("Hello")).build());
    }

    @Test
    void should_not_send_json_schema_when_return_type_is_ChatResponse() {

        // given
        ChatModel chatModel =
                spy(MockChatModel.thatResponds("Hi").withSupportedCapabilities(RESPONSE_FORMAT_JSON_SCHEMA));

        ChatResponseAssistant assistant = AiServices.builder(ChatResponseAssistant.class)
                .chatModel(chatModel)
                .build();

        // when
        ChatResponse chatResponse = assistant.chat("Hello");

        // then
        assertThat(chatResponse.aiMessage().text()).isEqualTo("Hi");
        verify(chatModel)
                .chat(ChatRequest.builder().messages(userMessage("Hello")).build());
    }
}
