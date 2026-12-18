package dev.langchain4j.service;

import dev.langchain4j.data.message.UserMessage;
import java.util.List;

/**
 * What the model-based tool call policies review instead of the stored user message, when retrieved content was
 * added to it.
 *
 * @param userMessage the user message as the user wrote it
 * @param retrievedTexts the retrieved texts, which the policies mark as not written by the user
 */
record ToolApprovalReviewInput(UserMessage userMessage, List<String> retrievedTexts) {}
