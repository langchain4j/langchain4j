package dev.langchain4j.model.googleai;

import static org.mockito.Mockito.verifyNoInteractions;
import static dev.langchain4j.model.batch.BatchState.CANCELLED;
import static dev.langchain4j.model.batch.BatchState.FAILED;
import static dev.langchain4j.model.batch.BatchState.PENDING;
import static dev.langchain4j.model.batch.BatchState.RUNNING;
import static dev.langchain4j.model.batch.BatchState.SUCCEEDED;
import static dev.langchain4j.model.googleai.GeminiService.BatchOperationType.BATCH_GENERATE_CONTENT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.http.client.MockHttpClient;
import dev.langchain4j.http.client.MockHttpClientBuilder;
import dev.langchain4j.http.client.SuccessfulHttpResponse;
import dev.langchain4j.model.batch.BatchError;
import dev.langchain4j.model.batch.BatchPage;
import dev.langchain4j.model.batch.BatchPagination;
import dev.langchain4j.model.batch.BatchState;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.googleai.BatchRequestResponse.BatchCreateFileRequest;
import dev.langchain4j.model.googleai.BatchRequestResponse.BatchCreateRequest;
import dev.langchain4j.model.googleai.BatchRequestResponse.BatchCreateResponse;
import dev.langchain4j.model.googleai.BatchRequestResponse.BatchFileRequest;
import dev.langchain4j.model.googleai.BatchRequestResponse.ListOperationsResponse;
import dev.langchain4j.model.googleai.BatchRequestResponse.Operation;
import dev.langchain4j.model.googleai.GeminiContent.GeminiPart;
import dev.langchain4j.model.googleai.GeminiFiles.GeminiFile;
import dev.langchain4j.model.googleai.GeminiGenerateContentResponse.GeminiCandidate;
import dev.langchain4j.model.googleai.GeminiGenerateContentResponse.GeminiCandidate.GeminiFinishReason;
import dev.langchain4j.model.googleai.GeminiGenerateContentResponse.GeminiUsageMetadata;
import dev.langchain4j.model.googleai.jsonl.JsonLinesWriters;
import dev.langchain4j.model.output.FinishReason;
import java.io.BufferedReader;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import org.mockito.Captor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import dev.langchain4j.exception.UnsupportedFeatureException;
import dev.langchain4j.model.chat.request.ChatRequestParameters;
import dev.langchain4j.http.HttpParameters;

@ExtendWith(MockitoExtension.class)
class GoogleAiGeminiBatchChatModelTest {

    private static final String MODEL_NAME = "gemini-2.5-flash-lite";

    @Mock
    private GeminiService mockGeminiService;

    @Captor
    private ArgumentCaptor<BatchCreateRequest<GeminiGenerateContentRequest>> batchRequestCaptor;

    private GoogleAiGeminiBatchChatModel subject;

    @BeforeEach
    void setUp() {
        subject = createSubject();
    }

    @Nested
    class Submit {
        @Test
        void should_submit_with_valid_requests() {
            // given
            var displayName = "Test Batch";
            var priority = 1L;
            var requests = List.of(
                    createChatRequest(MODEL_NAME, "What is the capital of France?"),
                    createChatRequest(MODEL_NAME, "What is the capital of Finland?"),
                    createChatRequest(MODEL_NAME, "What is the capital of Germany?"));
            var expectedOperation = createPendingOperation("batches/test-123", PENDING);
            when(mockGeminiService.<GeminiGenerateContentRequest, GeminiGenerateContentResponse>batchCreate(
                            any(),
                            ArgumentMatchers.<BatchCreateRequest<GeminiGenerateContentRequest>>any(),
                            eq(BATCH_GENERATE_CONTENT)))
                    .thenReturn(expectedOperation);

            // when
            var result = subject.submit(GeminiBatchRequest.from(requests, displayName, priority));

            // then
            assertThat(result.state().isTerminal()).isFalse();
            assertThat(result.batchId()).isEqualTo("batches/test-123");
            assertThat(result.state()).isEqualTo(PENDING);

            verify(mockGeminiService)
                    .batchCreate(eq(MODEL_NAME), batchRequestCaptor.capture(), eq(BATCH_GENERATE_CONTENT));

            var capturedRequest = batchRequestCaptor.getValue();
            assertThat(capturedRequest.batch().displayName()).isEqualTo(displayName);
            assertThat(capturedRequest.batch().priority()).isEqualTo(priority);
            assertThat(capturedRequest.batch().inputConfig().requests().requests())
                    .hasSize(3);
        }

        @Test
        void should_submit_with_null_priority_defaulting_to_zero() {
            // given
            var displayName = "Test Batch";
            var requests = List.of(ChatRequest.builder()
                    .messages(UserMessage.from("What is the capital of Italy?"))
                    .build());
            var expectedOperation = createPendingOperation("batches/test-456", PENDING);
            when(mockGeminiService.<GeminiGenerateContentRequest, GeminiGenerateContentResponse>batchCreate(
                            any(),
                            ArgumentMatchers.<BatchCreateRequest<GeminiGenerateContentRequest>>any(),
                            eq(BATCH_GENERATE_CONTENT)))
                    .thenReturn(expectedOperation);

            // when
            var result = subject.submit(GeminiBatchRequest.from(requests, displayName));

            // then
            assertThat(result.state().isTerminal()).isFalse();
            assertThat(result.batchId()).isEqualTo("batches/test-456");
            assertThat(result.state()).isEqualTo(PENDING);

            verify(mockGeminiService)
                    .batchCreate(eq(MODEL_NAME), batchRequestCaptor.capture(), eq(BATCH_GENERATE_CONTENT));

            var capturedRequest = batchRequestCaptor.getValue();
            assertThat(capturedRequest.batch().displayName()).isEqualTo(displayName);
            assertThat(capturedRequest.batch().priority()).isZero();
        }

        @Test
        void should_submit_with_single_request() {
            // given
            var displayName = "Single Request Batch";
            var priority = 5L;
            var requests = List.of(createChatRequest(MODEL_NAME, "Explain quantum computing"));
            var expectedOperation = createPendingOperation("batches/test-789", PENDING);
            when(mockGeminiService.<GeminiGenerateContentRequest, GeminiGenerateContentResponse>batchCreate(
                            any(),
                            ArgumentMatchers.<BatchCreateRequest<GeminiGenerateContentRequest>>any(),
                            eq(BATCH_GENERATE_CONTENT)))
                    .thenReturn(expectedOperation);

            // when
            var result = subject.submit(GeminiBatchRequest.from(requests, displayName, priority));

            // then
            assertThat(result.state().isTerminal()).isFalse();
            assertThat(result.batchId()).isEqualTo("batches/test-789");
            assertThat(result.state()).isEqualTo(PENDING);

            verify(mockGeminiService)
                    .batchCreate(eq(MODEL_NAME), batchRequestCaptor.capture(), eq(BATCH_GENERATE_CONTENT));

            var capturedRequest = batchRequestCaptor.getValue();
            assertThat(capturedRequest.batch().inputConfig().requests().requests())
                    .hasSize(1);
        }

        @Test
        void should_submit_with_negative_priority() {
            // given
            var displayName = "Low Priority Batch";
            var priority = -10L;
            var requests = List.of(createChatRequest(MODEL_NAME, "What is AI?"));
            var expectedOperation = createPendingOperation("batches/test-negative", PENDING);
            when(mockGeminiService.<GeminiGenerateContentRequest, GeminiGenerateContentResponse>batchCreate(
                            any(),
                            ArgumentMatchers.<BatchCreateRequest<GeminiGenerateContentRequest>>any(),
                            eq(BATCH_GENERATE_CONTENT)))
                    .thenReturn(expectedOperation);

            // when
            var result = subject.submit(GeminiBatchRequest.from(requests, displayName, priority));

            // then
            assertThat(result.state().isTerminal()).isFalse();
            assertThat(result.batchId()).isEqualTo("batches/test-negative");
            assertThat(result.state()).isEqualTo(PENDING);

            verify(mockGeminiService)
                    .batchCreate(eq(MODEL_NAME), batchRequestCaptor.capture(), eq(BATCH_GENERATE_CONTENT));

            var capturedRequest = batchRequestCaptor.getValue();
            assertThat(capturedRequest.batch().priority()).isEqualTo(-10L);
        }

        @Test
        void should_extract_correct_model_name_from_requests() {
            // given
            var displayName = "Model Extraction Test";
            var priority = 1L;
            var requests = List.of(
                    createChatRequest(MODEL_NAME, "Question 1"),
                    createChatRequest(MODEL_NAME, "Question 2"),
                    createChatRequest(MODEL_NAME, "Question 3"));
            var expectedOperation = createPendingOperation("batches/test-model", PENDING);
            when(mockGeminiService.<GeminiGenerateContentRequest, GeminiGenerateContentResponse>batchCreate(
                            any(),
                            ArgumentMatchers.<BatchCreateRequest<GeminiGenerateContentRequest>>any(),
                            eq(BATCH_GENERATE_CONTENT)))
                    .thenReturn(expectedOperation);

            // when
            var result = subject.submit(GeminiBatchRequest.from(requests, displayName, priority));

            // then
            assertThat(result.state().isTerminal()).isFalse();

            verify(mockGeminiService)
                    .batchCreate(
                            eq(MODEL_NAME),
                            ArgumentMatchers.<BatchCreateRequest<GeminiGenerateContentRequest>>any(),
                            eq(BATCH_GENERATE_CONTENT));
        }

        @Test
        void should_wrap_requests_in_inlined_request_with_empty_metadata() {
            // given
            var displayName = "Metadata Test";
            var priority = 1L;
            var requests = List.of(createChatRequest(MODEL_NAME, "Test message"));
            var expectedOperation = createPendingOperation("batches/test-metadata", PENDING);
            when(mockGeminiService.<GeminiGenerateContentRequest, GeminiGenerateContentResponse>batchCreate(
                            any(),
                            ArgumentMatchers.<BatchCreateRequest<GeminiGenerateContentRequest>>any(),
                            eq(BATCH_GENERATE_CONTENT)))
                    .thenReturn(expectedOperation);

            // when
            var result = subject.submit(GeminiBatchRequest.from(requests, displayName, priority));

            // then
            assertThat(result.state().isTerminal()).isFalse();

            verify(mockGeminiService).batchCreate(any(), batchRequestCaptor.capture(), eq(BATCH_GENERATE_CONTENT));

            var capturedRequest = batchRequestCaptor.getValue();
            var inlinedRequests =
                    capturedRequest.batch().inputConfig().requests().requests();
            assertThat(inlinedRequests).hasSize(1);
            assertThat(inlinedRequests.get(0).metadata()).isEmpty();
        }

        @Test
        void should_submit_with_multiple_requests() {
            // given
            var displayName = "Multiple Requests Batch";
            var priority = 2L;
            var requests = List.of(
                    createChatRequest(MODEL_NAME, "Question 1"),
                    createChatRequest(MODEL_NAME, "Question 2"),
                    createChatRequest(MODEL_NAME, "Question 3"),
                    createChatRequest(MODEL_NAME, "Question 4"),
                    createChatRequest(MODEL_NAME, "Question 5"));
            var expectedOperation = createPendingOperation("batches/test-multiple", PENDING);
            when(mockGeminiService.<GeminiGenerateContentRequest, GeminiGenerateContentResponse>batchCreate(
                            any(),
                            ArgumentMatchers.<BatchCreateRequest<GeminiGenerateContentRequest>>any(),
                            eq(BATCH_GENERATE_CONTENT)))
                    .thenReturn(expectedOperation);

            // when
            var result = subject.submit(GeminiBatchRequest.from(requests, displayName, priority));

            // then
            assertThat(result.state().isTerminal()).isFalse();
            assertThat(result.batchId()).isEqualTo("batches/test-multiple");
            assertThat(result.state()).isEqualTo(PENDING);

            verify(mockGeminiService)
                    .batchCreate(eq(MODEL_NAME), batchRequestCaptor.capture(), eq(BATCH_GENERATE_CONTENT));

            var capturedRequest = batchRequestCaptor.getValue();
            assertThat(capturedRequest.batch().inputConfig().requests().requests())
                    .hasSize(5);
        }

        @Test
        void should_submit_using_interface_method() {
            // given
            var requests = List.of(createChatRequest(MODEL_NAME, "What is AI?"));
            var expectedOperation = createPendingOperation("batches/test-interface", PENDING);
            when(mockGeminiService.<GeminiGenerateContentRequest, GeminiGenerateContentResponse>batchCreate(
                            any(),
                            ArgumentMatchers.<BatchCreateRequest<GeminiGenerateContentRequest>>any(),
                            eq(BATCH_GENERATE_CONTENT)))
                    .thenReturn(expectedOperation);

            // when
            var result = subject.submit(GeminiBatchRequest.from(requests));

            // then
            assertThat(result.state().isTerminal()).isFalse();
            assertThat(result.batchId()).isEqualTo("batches/test-interface");

            verify(mockGeminiService)
                    .batchCreate(eq(MODEL_NAME), batchRequestCaptor.capture(), eq(BATCH_GENERATE_CONTENT));

            var capturedRequest = batchRequestCaptor.getValue();
            assertThat(capturedRequest.batch().priority()).isZero();
        }

        @Test
        void should_reject_requests_with_per_request_http_headers() {
            // given
            var requests = List.of(ChatRequest.builder()
                    .messages(UserMessage.from("What is the capital of Italy?"))
                    .customHeaders(Map.of("X-Correlation-Id", "123"))
                    .build());

            // when-then
            assertThatThrownBy(() -> subject.submit(GeminiBatchRequest.from(requests, "Test Batch")))
                    .isExactlyInstanceOf(UnsupportedFeatureException.class)
                    .hasMessageContaining("httpParameters")
                    .hasMessageContaining("batch");
            verifyNoInteractions(mockGeminiService);
        }

        @Test
        void should_reject_per_request_http_headers_in_default_request_parameters_at_build() {
            // when-then
            assertThatThrownBy(() -> new GoogleAiGeminiBatchChatModel(
                            GoogleAiGeminiBatchChatModel.builder()
                                    .apiKey("does not matter")
                                    .modelName(MODEL_NAME)
                                    .defaultRequestParameters(ChatRequestParameters.builder()
                                            .httpParameters(HttpParameters.builder()
                                                    .customHeaders(Map.of("X-Correlation-Id", "123"))
                                                    .build())
                                            .build()),
                            mockGeminiService))
                    .isExactlyInstanceOf(UnsupportedFeatureException.class)
                    .hasMessageContaining("httpParameters")
                    .hasMessageContaining("batch");
            verifyNoInteractions(mockGeminiService);
        }
    }

    @Nested
    class SubmitFile {
        @Captor
        private ArgumentCaptor<BatchCreateFileRequest> batchRequestCaptor;

        @Mock
        private GeminiFile mockGeminiFile;

        @Test
        void should_submit_from_file_with_valid_parameters() {
            // given
            String displayName = "Batch from File";
            when(mockGeminiFile.name()).thenReturn("files/test-file-123");
            var expectedOperation = createPendingOperation("batches/chat-file-test-123", PENDING);
            when(mockGeminiService.<GeminiGenerateContentRequest, GeminiGenerateContentResponse>batchCreate(
                            eq(MODEL_NAME), any(BatchCreateFileRequest.class), eq(BATCH_GENERATE_CONTENT)))
                    .thenReturn(expectedOperation);

            // when
            var result = subject.submit(displayName, mockGeminiFile);

            // then
            assertThat(result.state().isTerminal()).isFalse();
            assertThat(result.batchId()).isEqualTo("batches/chat-file-test-123");
            assertThat(result.state()).isEqualTo(PENDING);

            verify(mockGeminiService)
                    .<GeminiGenerateContentRequest, GeminiGenerateContentResponse>batchCreate(
                            eq(MODEL_NAME), batchRequestCaptor.capture(), eq(BATCH_GENERATE_CONTENT));

            var capturedRequest = batchRequestCaptor.getValue();
            assertThat(capturedRequest.batch().displayName()).isEqualTo(displayName);
            assertThat(capturedRequest.batch().inputConfig().fileName()).isEqualTo("files/test-file-123");
        }

        @Test
        void should_submit_from_file_with_null_priority() {
            // given
            String displayName = "Batch from File with Null Priority";
            when(mockGeminiFile.name()).thenReturn("files/test-file-456");
            var expectedOperation = createPendingOperation("batches/chat-file-test-456", PENDING);
            when(mockGeminiService.<GeminiGenerateContentRequest, GeminiGenerateContentResponse>batchCreate(
                            eq(MODEL_NAME), any(BatchCreateFileRequest.class), eq(BATCH_GENERATE_CONTENT)))
                    .thenReturn(expectedOperation);

            // when
            var result = subject.submit(displayName, mockGeminiFile);

            // then
            assertThat(result.state().isTerminal()).isFalse();
            assertThat(result.batchId()).isEqualTo("batches/chat-file-test-456");
            assertThat(result.state()).isEqualTo(PENDING);

            verify(mockGeminiService)
                    .<GeminiGenerateContentRequest, GeminiGenerateContentResponse>batchCreate(
                            eq(MODEL_NAME), batchRequestCaptor.capture(), eq(BATCH_GENERATE_CONTENT));

            var capturedRequest = batchRequestCaptor.getValue();
            assertThat(capturedRequest.batch().displayName()).isEqualTo(displayName);
            assertThat(capturedRequest.batch().inputConfig().fileName()).isEqualTo("files/test-file-456");
        }

        @Test
        void should_throw_exception_when_creating_batch_from_file_fails() {
            // given
            String displayName = "Batch from File";
            when(mockGeminiFile.name()).thenReturn("files/test-file-error");
            when(mockGeminiService.<GeminiGenerateContentRequest, GeminiGenerateContentResponse>batchCreate(
                            eq(MODEL_NAME), any(BatchCreateFileRequest.class), eq(BATCH_GENERATE_CONTENT)))
                    .thenThrow(new RuntimeException("Error creating batch from file"));

            // when & then
            assertThatThrownBy(() -> subject.submit(displayName, mockGeminiFile))
                    .isInstanceOf(RuntimeException.class)
                    .hasMessageContaining("Error creating batch from file");
        }

        @Test
        void should_use_correct_model_name_when_creating_batch_from_file() {
            // given
            String displayName = "Model Name Test";
            when(mockGeminiFile.name()).thenReturn("files/test-file-model");
            var expectedOperation = createPendingOperation("batches/chat-file-model", PENDING);
            when(mockGeminiService.<GeminiGenerateContentRequest, GeminiGenerateContentResponse>batchCreate(
                            eq(MODEL_NAME), any(BatchCreateFileRequest.class), eq(BATCH_GENERATE_CONTENT)))
                    .thenReturn(expectedOperation);

            // when
            subject.submit(displayName, mockGeminiFile);

            // then
            verify(mockGeminiService)
                    .<GeminiGenerateContentRequest, GeminiGenerateContentResponse>batchCreate(
                            eq(MODEL_NAME), any(BatchCreateFileRequest.class), eq(BATCH_GENERATE_CONTENT));
        }
    }

    @Nested
    class WriteBatchToFile {
        private Path tempFile;

        @BeforeEach
        void setUp() throws IOException {
            tempFile = Files.createTempFile("testBatchFile", ".jsonl");
        }

        @AfterEach
        void tearDown() throws IOException {
            Files.deleteIfExists(tempFile);
        }

        @Test
        void should_write_single_request_to_file() throws Exception {
            // given
            var chatRequest = createChatRequest(MODEL_NAME, "Sample question");
            var request = new BatchFileRequest<>("key-1", chatRequest);
            var requests = List.of(request);

            // when
            try (var writer = JsonLinesWriters.streaming(tempFile)) {
                subject.writeBatchToFile(writer, requests);
            }

            // then
            List<GeminiGenerateContentRequest> writtenRequests = readRequestsFromFile(tempFile);
            var capturedRequest = writtenRequests.get(0);
            assertThat(capturedRequest.contents()).hasSize(1);
            assertThat(capturedRequest.contents().get(0).parts().get(0).text()).isEqualTo("Sample question");
        }

        @Test
        void should_write_multiple_requests_to_file() throws Exception {
            // given
            var chatRequest1 = createChatRequest(MODEL_NAME, "First question");
            var chatRequest2 = createChatRequest(MODEL_NAME, "Second question");
            var chatRequest3 = createChatRequest(MODEL_NAME, "Third question");
            var requests = List.of(
                    new BatchFileRequest<>("key-1", chatRequest1),
                    new BatchFileRequest<>("key-2", chatRequest2),
                    new BatchFileRequest<>("key-3", chatRequest3));

            // when
            try (var writer = JsonLinesWriters.streaming(tempFile)) {
                subject.writeBatchToFile(writer, requests);
            }

            // then
            List<GeminiGenerateContentRequest> writtenRequests = readRequestsFromFile(tempFile);
            assertThat(writtenRequests).hasSize(3);
            assertThat(writtenRequests.get(0).contents().get(0).parts().get(0).text())
                    .isEqualTo("First question");
            assertThat(writtenRequests.get(1).contents().get(0).parts().get(0).text())
                    .isEqualTo("Second question");
            assertThat(writtenRequests.get(2).contents().get(0).parts().get(0).text())
                    .isEqualTo("Third question");
        }

        @Test
        void should_handle_empty_requests_list() throws Exception {
            // given
            List<BatchFileRequest<ChatRequest>> requests = List.of();

            // when
            try (var writer = JsonLinesWriters.streaming(tempFile)) {
                subject.writeBatchToFile(writer, requests);
            }

            // then
            List<GeminiGenerateContentRequest> writtenRequests = readRequestsFromFile(tempFile);
            assertThat(writtenRequests).isEmpty();
        }

        @Test
        void should_write_requests_with_different_text_lengths() throws Exception {
            // given
            var shortRequest = createChatRequest(MODEL_NAME, "Short");
            var mediumRequest = createChatRequest(MODEL_NAME, "This is a medium length question for testing");
            var longRequest = createChatRequest(
                    MODEL_NAME,
                    "This is a very long question that contains much more content "
                            + "and is designed to test how the writer handles larger text inputs "
                            + "with multiple sentences and various punctuation marks.");
            var requests = List.of(
                    new BatchFileRequest<>("key-1", shortRequest),
                    new BatchFileRequest<>("key-2", mediumRequest),
                    new BatchFileRequest<>("key-3", longRequest));

            // when
            try (var writer = JsonLinesWriters.streaming(tempFile)) {
                subject.writeBatchToFile(writer, requests);
            }

            // then
            List<GeminiGenerateContentRequest> writtenRequests = readRequestsFromFile(tempFile);
            assertThat(writtenRequests).hasSize(3);
            assertThat(writtenRequests.get(0).contents().get(0).parts().get(0).text())
                    .isEqualTo("Short");
            assertThat(writtenRequests.get(1).contents().get(0).parts().get(0).text())
                    .isEqualTo("This is a medium length question for testing");
            assertThat(writtenRequests.get(2).contents().get(0).parts().get(0).text())
                    .contains("very long question");
        }

        private List<GeminiGenerateContentRequest> readRequestsFromFile(Path file) throws IOException {
            List<GeminiGenerateContentRequest> requests = new ArrayList<>();
            ObjectMapper testMapper = new ObjectMapper();

            try (BufferedReader reader = Files.newBufferedReader(file)) {
                String line;
                while ((line = reader.readLine()) != null) {
                    BatchFileRequest<GeminiGenerateContentRequest> batchRequest =
                            testMapper.readValue(line, new TypeReference<>() {});

                    requests.add(batchRequest.request());
                }
            }
            return requests;
        }
    }

    @Nested
    class Retrieve {

        @Test
        void should_return_incomplete_when_batch_is_still_processing() {
            // given
            var batchId = "batches/test-pending";
            var pendingOperation = createPendingOperation("batches/test-pending", PENDING);
            when(mockGeminiService.<GeminiGenerateContentResponse>batchRetrieveBatch(batchId))
                    .thenReturn(pendingOperation);

            // when
            var result = subject.retrieve(batchId);

            // then
            assertThat(result.state().isTerminal()).isFalse();
            assertThat(result.batchId()).isEqualTo(batchId);
            assertThat(result.state()).isEqualTo(PENDING);
        }

        @Test
        void should_return_incomplete_when_batch_is_running() {
            // given
            var batchId = "batches/test-running";
            var runningOperation = createPendingOperation("batches/test-running", RUNNING);
            when(mockGeminiService.<GeminiGenerateContentResponse>batchRetrieveBatch(batchId))
                    .thenReturn(runningOperation);

            // when
            var result = subject.retrieve(batchId);

            // then
            assertThat(result.state().isTerminal()).isFalse();
            assertThat(result.batchId()).isEqualTo(batchId);
            assertThat(result.state()).isEqualTo(RUNNING);
        }

        @Test
        void should_return_success_when_batch_processing_is_completed() {
            // given
            var batchId = "batches/test-success";
            var chatResponses = List.of(createChatResponse("Response 1"), createChatResponse("Response 2"));
            var successOperation = createSuccessOperation("batches/test-success", chatResponses);
            when(mockGeminiService.<GeminiGenerateContentResponse>batchRetrieveBatch(batchId))
                    .thenReturn(successOperation);

            // when
            var result = subject.retrieve(batchId);

            // then
            assertThat(result.state()).isEqualTo(SUCCEEDED);
            assertThat(result.batchId()).isEqualTo(batchId);
            assertThat(result.responses()).isEqualTo(chatResponses);
        }

        @Test
        void should_return_success_with_errors_when_batch_processing_has_individual_failures() {
            // given
            var batchId = "batches/test-partial-success";
            var chatResponses = List.of(createChatResponse("Response 1"), createChatResponse("Response 2"));
            var error = new BatchRequestResponse.Operation.Status(
                    4, "Deadline expired before operation could complete.", null);
            var successOperation =
                    createSuccessOperationWithError("batches/test-partial-success", chatResponses, error);
            when(mockGeminiService.<GeminiGenerateContentResponse>batchRetrieveBatch(batchId))
                    .thenReturn(successOperation);

            // when
            var result = subject.retrieve(batchId);

            // then
            assertThat(result.batchId()).isEqualTo(batchId);
            assertThat(result.responses()).hasSize(2);
            assertThat(result.responses().get(0).aiMessage().text()).isEqualTo("Response 1");
            assertThat(result.responses().get(1).aiMessage().text()).isEqualTo("Response 2");

            assertThat(result.errors()).hasSize(1);
            assertThat(result.errors().get(0).code()).isEqualTo(4);
            assertThat(result.errors().get(0).message()).isEqualTo("Deadline expired before operation could complete.");
        }

        @Test
        void should_return_success_with_empty_responses_when_response_is_null() {
            // given
            var batchId = "batches/test-empty";
            var successOperation = createSuccessOperationWithNullResponse("batches/test-empty");
            when(mockGeminiService.<GeminiGenerateContentResponse>batchRetrieveBatch(batchId))
                    .thenReturn(successOperation);

            // when
            var result = subject.retrieve(batchId);

            // then
            assertThat(result.state()).isEqualTo(SUCCEEDED);
            assertThat(result.batchId()).isEqualTo(batchId);
            assertThat(result.responses()).isEmpty();
        }

        @Test
        void should_return_error_when_batch_processing_is_cancelled() {
            // given
            var batchId = "batches/test-error";
            var errorOperation =
                    createCancelledOperation("batches/test-error", "batches/test-error failed without error");
            when(mockGeminiService.<GeminiGenerateContentResponse>batchRetrieveBatch(batchId))
                    .thenReturn(errorOperation);

            // when
            var result = subject.retrieve(batchId);

            // then
            assertThat(result.state()).isEqualTo(FAILED);
            assertThat(result.errors())
                    .containsExactly(new BatchError(13, "batches/test-error failed without error", List.of()));
        }

        @Test
        void should_preserve_terminal_state_when_done_without_top_level_error() {
            // given
            var batchId = "batches/test-cancelled-no-error";
            // A done operation whose metadata reports CANCELLED but carries no top-level error
            // must be reported as CANCELLED, not SUCCEEDED.
            var operation = new Operation<GeminiGenerateContentResponse>(
                    batchId, Map.of("state", CANCELLED.name()), true, null, null);
            when(mockGeminiService.<GeminiGenerateContentResponse>batchRetrieveBatch(batchId))
                    .thenReturn(operation);

            // when
            var result = subject.retrieve(batchId);

            // then
            assertThat(result.state()).isEqualTo(CANCELLED);
            assertThat(result.state()).isNotEqualTo(SUCCEEDED);
            assertThat(result.state().isTerminal()).isTrue();
        }

        @Test
        void should_return_error_when_batch_processing_fails() {
            // given
            var batchId = "batches/test-error";
            var errorOperation = createErrorOperation("batches/test-error", 404, "Not Found", List.of());
            when(mockGeminiService.<GeminiGenerateContentResponse>batchRetrieveBatch(batchId))
                    .thenReturn(errorOperation);

            // when
            var result = subject.retrieve(batchId);

            // then
            assertThat(result.state()).isEqualTo(FAILED);
            assertThat(result.batchId()).isEqualTo(batchId);
            assertThat(result.state()).isEqualTo(FAILED);
        }

        @Test
        void should_return_error_with_details_when_batch_processing_fails_with_details() {
            // given
            var batchId = "batches/test-error-details";
            List<Map<String, Object>> errorDetails = List.of(
                    Map.of("@type", "type.googleapis.com/google.rpc.ErrorInfo", "reason", "INVALID_ARGUMENT"),
                    Map.of("@type", "type.googleapis.com/google.rpc.BadRequest", "field", "model"));
            var errorOperation = createErrorOperation("batches/test-error-details", 400, "Bad Request", errorDetails);
            when(mockGeminiService.<GeminiGenerateContentResponse>batchRetrieveBatch(batchId))
                    .thenReturn(errorOperation);

            // when
            var result = subject.retrieve(batchId);

            // then
            assertThat(result.state()).isEqualTo(FAILED);
            assertThat(result.errors()).containsExactly(new BatchError(400, "Bad Request", errorDetails));
        }

        @Test
        void should_return_incomplete_with_unspecified_state_when_metadata_is_null() {
            // given
            var batchId = "batches/test-no-metadata";
            var operation =
                    new Operation<GeminiGenerateContentResponse>("batches/test-no-metadata", null, false, null, null);
            when(mockGeminiService.<GeminiGenerateContentResponse>batchRetrieveBatch(batchId))
                    .thenReturn(operation);

            // when
            var result = subject.retrieve(batchId);

            // then
            assertThat(result.state().isTerminal()).isFalse();
            assertThat(result.batchId()).isEqualTo(batchId);
            assertThat(result.state()).isEqualTo(BatchState.UNSPECIFIED);
        }

        @Test
        void should_return_incomplete_with_unspecified_state_when_state_is_missing_from_metadata() {
            // given
            var batchId = "batches/test-no-state";
            var operation = new Operation<GeminiGenerateContentResponse>(
                    "batches/test-no-state", Map.of("createTime", "2025-10-23T09:26:30Z"), false, null, null);
            when(mockGeminiService.<GeminiGenerateContentResponse>batchRetrieveBatch(batchId))
                    .thenReturn(operation);

            // when
            var result = subject.retrieve(batchId);

            // then
            assertThat(result.state().isTerminal()).isFalse();
            assertThat(result.batchId()).isEqualTo(batchId);
            assertThat(result.state()).isEqualTo(BatchState.UNSPECIFIED);
        }

        @Test
        void should_return_success_with_single_response() {
            // given
            var batchId = "batches/test-single";
            var chatResponses = List.of(createChatResponse("Single responses"));
            var successOperation = createSuccessOperation("batches/test-single", chatResponses);
            when(mockGeminiService.<GeminiGenerateContentResponse>batchRetrieveBatch(batchId))
                    .thenReturn(successOperation);

            // when
            var result = subject.retrieve(batchId);

            // then
            assertThat(result.state()).isEqualTo(SUCCEEDED);
            assertThat(result.batchId()).isEqualTo(batchId);
            assertThat(result.responses()).isEqualTo(chatResponses);
        }

        @Test
        void should_return_success_with_multiple_responses() {
            // given
            var batchId = "batches/test-multiple";
            var chatResponses = List.of(
                    createChatResponse("Response 1"),
                    createChatResponse("Response 2"),
                    createChatResponse("Response 3"),
                    createChatResponse("Response 4"),
                    createChatResponse("Response 5"));
            var successOperation = createSuccessOperation("batches/test-multiple", chatResponses);
            when(mockGeminiService.<GeminiGenerateContentResponse>batchRetrieveBatch(batchId))
                    .thenReturn(successOperation);

            // when
            var result = subject.retrieve(batchId);

            // then
            assertThat(result.state()).isEqualTo(SUCCEEDED);
            assertThat(result.batchId()).isEqualTo(batchId);
            assertThat(result.responses()).isEqualTo(chatResponses);
        }
    }

    @Nested
    class Cancel {
        @ParameterizedTest
        @CsvSource({
            "batches/test-cannot-cancel, Batch cannot be cancelled because it has already completed",
            "batches/test-already-cancelled, Batch is already in CANCELLED state",
            "batches/non-existent, Batch not found"
        })
        void should_throw_exception_when_batch_cancellation_fails(String batchIdValue, String errorMessage) {
            // given
            var batchId = batchIdValue;
            when(mockGeminiService.batchCancelBatch(batchId)).thenThrow(new RuntimeException(errorMessage));

            // when & then
            assertThatThrownBy(() -> subject.cancel(batchId))
                    .isInstanceOf(RuntimeException.class)
                    .hasMessageContaining(errorMessage);
        }

        @Test
        void should_cancel_pending_batch() {
            // given
            var batchId = "batches/test-pending-cancel";

            // when
            subject.cancel(batchId);

            // then
            verify(mockGeminiService).batchCancelBatch("batches/test-pending-cancel");
        }

        @Test
        void should_cancel_running_batch() {
            // given
            var batchId = "batches/test-running-cancel";

            // when
            subject.cancel(batchId);

            // then
            verify(mockGeminiService).batchCancelBatch("batches/test-running-cancel");
        }
    }

    @Nested
    class Delete {

        @Test
        void should_delete_batch() {
            // given
            var batchId = "batches/test-completed-delete";

            // when
            subject.deleteBatchJob(batchId);

            // then
            verify(mockGeminiService).batchDeleteBatch("batches/test-completed-delete");
        }

        @ParameterizedTest
        @CsvSource({
            "batches/test-cannot-delete, Batch cannot be deleted due to server error",
            "batches/non-existent, Batch not found",
            "batches/invalid-name, Invalid batch name format"
        })
        void should_throw_exception_when_batch_deletion_fails(String batchIdValue, String errorMessage) {
            // given
            var batchId = batchIdValue;
            when(mockGeminiService.batchDeleteBatch(batchId)).thenThrow(new RuntimeException(errorMessage));

            // when & then
            assertThatThrownBy(() -> subject.deleteBatchJob(batchId))
                    .isInstanceOf(RuntimeException.class)
                    .hasMessageContaining(errorMessage);
        }
    }

    @Nested
    class ListBatches {
        @Test
        void should_return_empty_list_when_none_available() {
            // given
            when(mockGeminiService.<GeminiGenerateContentResponse>batchListBatches(null, null))
                    .thenReturn(new ListOperationsResponse<>(null, null));

            // when
            var result = subject.list(null);

            // then
            assertThat(result.batches()).isEmpty();
        }

        @Test
        void should_list_batch_jobs_with_default_parameters() {
            // given
            var operation1 = createMockOperation("batches/batch-1", BatchState.SUCCEEDED);
            var operation2 = createMockOperation("batches/batch-2", BatchState.RUNNING);
            var listResponse = new ListOperationsResponse<>(List.of(operation1, operation2), null);

            when(mockGeminiService.<GeminiGenerateContentResponse>batchListBatches(null, null))
                    .thenReturn(listResponse);

            // when
            BatchPage<ChatResponse> result = subject.list(null);

            // then
            assertThat(result.batches()).hasSize(2);
            verify(mockGeminiService).batchListBatches(null, null);
        }

        @Test
        void should_list_batch_jobs_with_page_size() {
            // given
            Integer pageSize = 10;
            var operation = createMockOperation("batches/batch-1", BatchState.SUCCEEDED);
            var listResponse = new ListOperationsResponse<>(List.of(operation), "next-page-token");

            when(mockGeminiService.<GeminiGenerateContentResponse>batchListBatches(pageSize, null))
                    .thenReturn(listResponse);

            // when
            BatchPage<ChatResponse> result = subject.list(new BatchPagination(pageSize, null));

            // then
            assertThat(result.batches()).hasSize(1);
            assertThat(result.nextPageToken()).isEqualTo("next-page-token");
            verify(mockGeminiService).batchListBatches(pageSize, null);
        }

        @Test
        void should_list_batch_jobs_with_page_token() {
            // given
            String pageToken = "token-123";
            var operation = createMockOperation("batches/batch-1", BatchState.SUCCEEDED);
            var listResponse = new ListOperationsResponse<>(List.of(operation), null);

            when(mockGeminiService.<GeminiGenerateContentResponse>batchListBatches(null, pageToken))
                    .thenReturn(listResponse);

            // when
            BatchPage<ChatResponse> result = subject.list(new BatchPagination(null, pageToken));

            // then
            assertThat(result.batches()).hasSize(1);
            verify(mockGeminiService).batchListBatches(null, pageToken);
        }

        @Test
        void should_list_batch_jobs_with_both_page_size_and_token() {
            // given
            Integer pageSize = 5;
            String pageToken = "token-456";
            var operation = createMockOperation("batches/batch-1", BatchState.PENDING);
            var listResponse = new ListOperationsResponse<>(List.of(operation), "next-token");

            when(mockGeminiService.<GeminiGenerateContentResponse>batchListBatches(pageSize, pageToken))
                    .thenReturn(listResponse);

            // when
            BatchPage<ChatResponse> result = subject.list(new BatchPagination(pageSize, pageToken));

            // then
            assertThat(result.batches()).hasSize(1);
            verify(mockGeminiService).batchListBatches(pageSize, pageToken);
        }

        @Test
        void should_return_empty_list_when_no_batch_jobs_exist() {
            // given
            var listResponse = new ListOperationsResponse<GeminiGenerateContentResponse>(List.of(), null);

            when(mockGeminiService.<GeminiGenerateContentResponse>batchListBatches(null, null))
                    .thenReturn(listResponse);

            // when
            BatchPage<ChatResponse> result = subject.list(null);

            // then
            assertThat(result.batches()).isEmpty();
            verify(mockGeminiService).batchListBatches(null, null);
        }

        @Test
        void should_handle_multiple_batch_jobs_with_different_states() {
            // given
            var operation1 = createMockOperation("batches/batch-1", BatchState.SUCCEEDED);
            var operation2 = createMockOperation("batches/batch-2", BatchState.FAILED);
            var operation3 = createMockOperation("batches/batch-3", CANCELLED);
            var listResponse = new ListOperationsResponse<>(List.of(operation1, operation2, operation3), null);

            when(mockGeminiService.<GeminiGenerateContentResponse>batchListBatches(null, null))
                    .thenReturn(listResponse);

            // when
            BatchPage<ChatResponse> result = subject.list(null);

            // then
            assertThat(result.batches()).hasSize(3);
            verify(mockGeminiService).batchListBatches(null, null);
        }

        @Test
        void should_throw_exception_when_listing_fails() {
            // given
            when(mockGeminiService.<GeminiGenerateContentResponse>batchListBatches(null, null))
                    .thenThrow(new RuntimeException("Server error"));

            // when & then
            assertThatThrownBy(() -> subject.list(null))
                    .isInstanceOf(RuntimeException.class)
                    .hasMessageContaining("Server error");
        }

        @ParameterizedTest
        @CsvSource({"1, Invalid page size", "100, Invalid page size", "1000, Invalid page size"})
        void should_throw_exception_when_invalid_page_size(Integer pageSize, String errorMessage) {
            // given
            when(mockGeminiService.<List<GeminiGenerateContentResponse>>batchListBatches(pageSize, null))
                    .thenThrow(new RuntimeException(errorMessage));

            // when & then
            assertThatThrownBy(() -> subject.list(new BatchPagination(pageSize, null)))
                    .isInstanceOf(RuntimeException.class)
                    .hasMessageContaining(errorMessage);
        }

        @Test
        void should_throw_exception_when_invalid_page_token() {
            // given
            String invalidToken = "invalid-token";
            when(mockGeminiService.<List<GeminiGenerateContentResponse>>batchListBatches(null, invalidToken))
                    .thenThrow(new RuntimeException("Invalid page token"));

            // when & then
            assertThatThrownBy(() -> subject.list(new BatchPagination(null, invalidToken)))
                    .isInstanceOf(RuntimeException.class)
                    .hasMessageContaining("Invalid page token");
        }

        private Operation<GeminiGenerateContentResponse> createMockOperation(String name, BatchState state) {
            return new Operation<>(name, Map.of("state", state), false, null, null);
        }
    }

    @Nested
    class BatchChatSerialization {
        private static final String PENDING_RESPONSE = """
                        {
                          "name": "batches/tti3ik8qob66dxcvynlg5swnutyntbi926ac",
                          "metadata": {
                            "@type": "type.googleapis.com/google.ai.generativelanguage.v1main.GenerateContentBatch",
                            "model": "models/gemini-2.5-flash-lite",
                            "displayName": "capitals-batch",
                            "createTime": "2025-12-03T17:23:06.004734302Z",
                            "updateTime": "2025-12-03T17:23:06.004734302Z",
                            "batchStats": {
                              "requestCount": "3",
                              "pendingRequestCount": "3"
                            },
                            "state": "BATCH_STATE_PENDING",
                            "name": "batches/tti3ik8qob66dxcvynlg5swnutyntbi926ac"
                          }
                        }
                        """;

        private static final String SUCCEEDED_RESPONSE = """
                        {
                          "name": "batches/tti3ik8qob66dxcvynlg5swnutyntbi926ac",
                          "metadata": {
                            "@type": "type.googleapis.com/google.ai.generativelanguage.v1main.GenerateContentBatch",
                            "model": "models/gemini-2.5-flash-lite",
                            "displayName": "capitals-batch",
                            "createTime": "2025-12-03T17:23:06.004734302Z",
                            "endTime": "2025-12-03T17:24:41.850709659Z",
                            "updateTime": "2025-12-03T17:24:41.850709619Z",
                            "batchStats": {
                              "requestCount": "3",
                              "successfulRequestCount": "3"
                            },
                            "state": "BATCH_STATE_SUCCEEDED",
                            "name": "batches/tti3ik8qob66dxcvynlg5swnutyntbi926ac"
                          },
                          "done": true,
                          "response": {
                            "@type": "type.googleapis.com/google.ai.generativelanguage.v1main.GenerateContentBatchOutput",
                            "inlinedResponses": {
                              "inlinedResponses": [
                                {
                                  "response": {
                                    "candidates": [
                                      {
                                        "content": {
                                          "parts": [
                                            {
                                              "text": "The capital of France is **Paris**."
                                            }
                                          ],
                                          "role": "model"
                                        },
                                        "finishReason": "STOP",
                                        "index": 0
                                      }
                                    ],
                                    "usageMetadata": {
                                      "promptTokenCount": 8,
                                      "candidatesTokenCount": 8,
                                      "totalTokenCount": 16
                                    },
                                    "modelVersion": "gemini-2.5-flash-lite"
                                  }
                                },
                                {
                                  "response": {
                                    "candidates": [
                                      {
                                        "content": {
                                          "parts": [
                                            {
                                              "text": "The capital of Japan is **Tokyo**."
                                            }
                                          ],
                                          "role": "model"
                                        },
                                        "finishReason": "STOP",
                                        "index": 0
                                      }
                                    ],
                                    "usageMetadata": {
                                      "promptTokenCount": 8,
                                      "candidatesTokenCount": 8,
                                      "totalTokenCount": 16
                                    },
                                    "modelVersion": "gemini-2.5-flash-lite"
                                  }
                                },
                                {
                                  "response": {
                                    "candidates": [
                                      {
                                        "content": {
                                          "parts": [
                                            {
                                              "text": "The capital of Brazil is **Brasília**."
                                            }
                                          ],
                                          "role": "model"
                                        },
                                        "finishReason": "STOP",
                                        "index": 0
                                      }
                                    ],
                                    "usageMetadata": {
                                      "promptTokenCount": 8,
                                      "candidatesTokenCount": 9,
                                      "totalTokenCount": 17
                                    },
                                    "modelVersion": "gemini-2.5-flash-lite"
                                  }
                                }
                              ]
                            }
                          }
                        }
                        """;

        private String ERROR_RESPONSE = """
                        {
                          "name": "batches/tti3ik8qob66dxcvynlg5swnutyntbi926ac",
                          "metadata": {
                            "@type": "type.googleapis.com/google.ai.generativelanguage.v1main.GenerateContentBatch",
                            "model": "models/gemini-3-flash-preview",
                            "displayName": "error-batch",
                            "createTime": "2025-12-03T17:23:06.004734302Z",
                            "endTime": "2025-12-03T17:24:41.850709659Z",
                            "updateTime": "2025-12-03T17:24:41.850709619Z",
                            "batchStats": {
                              "requestCount": "3",
                              "successfulRequestCount": "2",
                              "failedRequestCount": "1"
                            },
                            "state": "BATCH_STATE_SUCCEEDED",
                            "name": "batches/tti3ik8qob66dxcvynlg5swnutyntbi926ac"
                          },
                          "done": true,
                          "response": {
                            "@type": "type.googleapis.com/google.ai.generativelanguage.v1main.GenerateContentBatchOutput",
                            "inlinedResponses": {
                              "inlinedResponses": [
                                {
                                  "response": {
                                    "candidates": [
                                      {
                                        "content": {
                                          "parts": [
                                            {
                                              "text": "{some json}"
                                            }
                                          ],
                                          "role": "model"
                                        },
                                        "finishReason": "STOP",
                                        "index": 0
                                      }
                                    ],
                                    "usageMetadata": {
                                      "promptTokenCount": 13469,
                                      "candidatesTokenCount": 281,
                                      "totalTokenCount": 16109
                                    },
                                    "modelVersion": "gemini-3-flash-preview"
                                  }
                                },
                                {
                                  "error": {
                                    "code": 4,
                                    "message": "Deadline expired before operation could complete."
                                  }
                                },
                                {
                                  "response": {
                                    "candidates": [
                                      {
                                        "content": {
                                          "parts": [
                                            {
                                              "text": "{...}"
                                            }
                                          ],
                                          "role": "model"
                                        },
                                        "finishReason": "STOP",
                                        "index": 0
                                      }
                                    ],
                                    "usageMetadata": {
                                      "promptTokenCount": 6021,
                                      "candidatesTokenCount": 449,
                                      "totalTokenCount": 9070
                                    },
                                    "modelVersion": "gemini-3-flash-preview"
                                  }
                                }
                              ]
                            }
                          }
                        }
                        """;

        @Test
        void should_deserialize_batch_response_with_error() {
            // given
            var mockHttpClient = MockHttpClient.thatAlwaysResponds(SuccessfulHttpResponse.builder()
                    .body(ERROR_RESPONSE)
                    .statusCode(200)
                    .build());
            var subject = GoogleAiGeminiBatchChatModel.builder()
                    .apiKey("does not matter")
                    .modelName("does not matter")
                    .httpClientBuilder(new MockHttpClientBuilder(mockHttpClient))
                    .build();
            var batchId = "batches/tti3ik8qob66dxcvynlg5swnutyntbi926ac";

            // when
            var result = subject.retrieve(batchId);

            // then
            assertThat(result.batchId()).isEqualTo("batches/tti3ik8qob66dxcvynlg5swnutyntbi926ac");

            assertThat(result.responses()).hasSize(2);
            assertThat(result.responses().get(0).aiMessage().text()).isEqualTo("{some json}");

            // Second responses - error (check how your model represents this)
            assertThat(result.errors()).hasSize(1);
            assertThat(result.errors().get(0).code()).isEqualTo(4);
            assertThat(result.errors().get(0).message()).isEqualTo("Deadline expired before operation could complete.");
        }

        @Test
        void should_deserialize_pending_batch_response() {
            // given
            var mockHttpClient = MockHttpClient.thatAlwaysResponds(SuccessfulHttpResponse.builder()
                    .body(PENDING_RESPONSE)
                    .statusCode(200)
                    .build());
            var subject = GoogleAiGeminiBatchChatModel.builder()
                    .apiKey("does not matter")
                    .modelName("does not matter")
                    .httpClientBuilder(new MockHttpClientBuilder(mockHttpClient))
                    .build();

            var requests = List.of(
                    ChatRequest.builder()
                            .messages(UserMessage.from("What is the capital of France?"))
                            .build(),
                    ChatRequest.builder()
                            .messages(UserMessage.from("What is the capital of Japan?"))
                            .build(),
                    ChatRequest.builder()
                            .messages(UserMessage.from("What is the capital of Brazil?"))
                            .build());

            // when
            var result = subject.submit(GeminiBatchRequest.from(requests, "capitals-batch", 0L));

            // then
            assertThat(result.state().isTerminal()).isFalse();
            assertThat(result.batchId()).isEqualTo("batches/tti3ik8qob66dxcvynlg5swnutyntbi926ac");
            assertThat(result.state()).isEqualTo(PENDING);
        }

        @Test
        void should_deserialize_succeeded_batch_response_with_chat_results() {
            // given
            var mockHttpClient = MockHttpClient.thatAlwaysResponds(SuccessfulHttpResponse.builder()
                    .body(SUCCEEDED_RESPONSE)
                    .statusCode(200)
                    .build());
            var subject = GoogleAiGeminiBatchChatModel.builder()
                    .apiKey("does not matter")
                    .modelName("does not matter")
                    .httpClientBuilder(new MockHttpClientBuilder(mockHttpClient))
                    .build();
            var batchId = "batches/tti3ik8qob66dxcvynlg5swnutyntbi926ac";

            // when
            var result = subject.retrieve(batchId);

            // then
            assertThat(result.state()).isEqualTo(SUCCEEDED);
            assertThat(result.batchId()).isEqualTo("batches/tti3ik8qob66dxcvynlg5swnutyntbi926ac");

            var results = result.responses();
            assertThat(results).hasSize(3);

            assertThat(results.get(0).aiMessage().text()).isEqualTo("The capital of France is **Paris**.");
            assertThat(results.get(1).aiMessage().text()).isEqualTo("The capital of Japan is **Tokyo**.");
            assertThat(results.get(2).aiMessage().text()).isEqualTo("The capital of Brazil is **Brasília**.");
        }

        @Test
        void should_keep_the_parts_with_thought_signatures_of_batch_results() {
            // given
            var mockHttpClient = MockHttpClient.thatAlwaysResponds(SuccessfulHttpResponse.builder()
                    .body(
                            """
                            {
                              "name": "batches/1",
                              "done": true,
                              "metadata": {"state": "BATCH_STATE_SUCCEEDED", "name": "batches/1"},
                              "response": {
                                "inlinedResponses": {
                                  "inlinedResponses": [{
                                    "response": {
                                      "candidates": [{
                                        "content": {
                                          "role": "model",
                                          "parts": [{
                                            "functionCall": {"name": "get_weather", "args": {"city": "Paris"}},
                                            "thoughtSignature": "c2lnLWNhbGw="
                                          }]
                                        },
                                        "finishReason": "STOP"
                                      }],
                                      "usageMetadata": {"promptTokenCount": 8, "candidatesTokenCount": 8, "totalTokenCount": 16}
                                    }
                                  }]
                                }
                              }
                            }
                            """)
                    .statusCode(200)
                    .build());
            var subject = GoogleAiGeminiBatchChatModel.builder()
                    .apiKey("does not matter")
                    .modelName("does not matter")
                    .httpClientBuilder(new MockHttpClientBuilder(mockHttpClient))
                    .build();

            // when
            var result = subject.retrieve("batches/1");

            // then
            assertThat(result.responses().get(0).aiMessage().attributes())
                    .containsEntry(
                            PartsAndContentsMapper.CONTENT_PARTS_KEY,
                            List.of(Map.of(
                                    "functionCall",
                                    Map.of("name", "get_weather", "args", Map.of("city", "Paris")),
                                    "thoughtSignature",
                                    "c2lnLWNhbGw=")));
        }
    }

    private static Operation<GeminiGenerateContentResponse> createSuccessOperation(
            String operationName, List<ChatResponse> chatResponses) {
        var inlinedResponses = chatResponses.stream()
                .map(GoogleAiGeminiBatchChatModelTest::toGeminiResponse)
                .map(response -> new BatchCreateResponse.InlinedResponseWrapper<>(response, null))
                .toList();

        var response = new BatchCreateResponse<>(
                "type.googleapis.com/google.ai.generativelanguage.v1main.GenerateContentBatchOutput",
                new BatchCreateResponse.InlinedResponses<>(inlinedResponses));

        return new Operation<>(operationName, Map.of("state", SUCCEEDED.name()), true, null, response);
    }

    private static Operation<GeminiGenerateContentResponse> createSuccessOperationWithError(
            String operationName, List<ChatResponse> chatResponses, BatchRequestResponse.Operation.Status error) {
        List<BatchCreateResponse.InlinedResponseWrapper<GeminiGenerateContentResponse>> inlinedResponses =
                new ArrayList<>();

        // Add first successful responses
        if (!chatResponses.isEmpty()) {
            inlinedResponses.add(
                    new BatchCreateResponse.InlinedResponseWrapper<>(toGeminiResponse(chatResponses.get(0)), null));
        }

        // Add error
        inlinedResponses.add(new BatchCreateResponse.InlinedResponseWrapper<>(null, error));

        // Add remaining successful responses
        for (int i = 1; i < chatResponses.size(); i++) {
            inlinedResponses.add(
                    new BatchCreateResponse.InlinedResponseWrapper<>(toGeminiResponse(chatResponses.get(i)), null));
        }

        var response = new BatchCreateResponse<>(
                "type.googleapis.com/google.ai.generativelanguage.v1main.GenerateContentBatchOutput",
                new BatchCreateResponse.InlinedResponses<>(inlinedResponses));

        return new Operation<>(operationName, Map.of("state", SUCCEEDED.name()), true, null, response);
    }

    private static Operation<GeminiGenerateContentResponse> createSuccessOperationWithNullResponse(
            String operationName) {
        return new Operation<>(operationName, Map.of("state", SUCCEEDED.name()), true, null, null);
    }

    private static Operation<GeminiGenerateContentResponse> createErrorOperation(
            String operationName, int errorCode, String errorMessage, List<Map<String, Object>> errorDetails) {
        var errorStatus = new Operation.Status(errorCode, errorMessage, errorDetails);
        return new Operation<>(operationName, Map.of("state", FAILED.name()), true, errorStatus, null);
    }

    private static ChatResponse createChatResponse(String content) {
        return ChatResponse.builder()
                .aiMessage(AiMessage.from(content))
                .metadata(GoogleAiGeminiChatResponseMetadata.builder()
                        .id("responses-id-" + content.hashCode())
                        .modelName(MODEL_NAME)
                        .tokenUsage(GoogleAiGeminiTokenUsage.builder()
                                .inputTokenCount(10)
                                .outputTokenCount(5)
                                .totalTokenCount(15)
                                .build())
                        .finishReason(FinishReason.STOP)
                        .build())
                .build();
    }

    private static GeminiGenerateContentResponse toGeminiResponse(ChatResponse chatResponse) {
        var part = GeminiPart.builder().text(chatResponse.aiMessage().text()).build();
        var content = new GeminiContent(List.of(part), "model");
        var candidate = new GeminiCandidate(content, GeminiFinishReason.STOP, null, null, null);
        var usageMetadata = GeminiUsageMetadata.builder()
                .promptTokenCount(chatResponse.metadata().tokenUsage().inputTokenCount())
                .candidatesTokenCount(chatResponse.metadata().tokenUsage().outputTokenCount())
                .totalTokenCount(chatResponse.metadata().tokenUsage().totalTokenCount())
                .build();

        return new GeminiGenerateContentResponse(
                chatResponse.id(), chatResponse.metadata().modelName(), List.of(candidate), usageMetadata, null, null);
    }

    private GoogleAiGeminiBatchChatModel createSubject() {
        return new GoogleAiGeminiBatchChatModel(
                GoogleAiGeminiBatchChatModel.builder().apiKey("does not matter").modelName(MODEL_NAME),
                mockGeminiService);
    }

    private static ChatRequest createChatRequest(String modelName, String message) {
        return ChatRequest.builder()
                .modelName(modelName)
                .messages(UserMessage.from(message))
                .build();
    }

    private static Operation<GeminiGenerateContentResponse> createCancelledOperation(
            String operationName, String errorMessage) {
        var errorStatus = new Operation.Status(13, errorMessage, List.of());
        return new Operation<>(operationName, Map.of("state", CANCELLED.name()), true, errorStatus, null);
    }

    private static Operation<GeminiGenerateContentResponse> createPendingOperation(
            String operationName, BatchState state) {
        return new Operation<>(operationName, Map.of("state", state.name()), false, null, null);
    }
}
