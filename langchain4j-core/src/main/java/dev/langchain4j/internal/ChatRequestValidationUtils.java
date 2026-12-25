package dev.langchain4j.internal;

import dev.langchain4j.Internal;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.Content;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.exception.UnsupportedFeatureException;
import dev.langchain4j.model.chat.request.ChatRequestParameters;
import dev.langchain4j.model.chat.request.ResponseFormat;
import dev.langchain4j.model.chat.request.ResponseFormatType;
import dev.langchain4j.model.chat.request.ToolChoice;

import java.util.List;
import java.util.Locale;

import static dev.langchain4j.data.message.ContentType.TEXT;
import static dev.langchain4j.internal.CustomHeadersUtils.customHeadersOf;
import static dev.langchain4j.internal.Utils.isNullOrEmpty;
import static dev.langchain4j.model.chat.request.ToolChoice.AUTO;

@Internal
public class ChatRequestValidationUtils {

    public static void validateMessages(List<ChatMessage> messages) {
        for (ChatMessage message : messages) {
            if (message instanceof UserMessage userMessage) {
                for (Content content : userMessage.contents()) {
                    if (content.type() != TEXT) {
                        throw new UnsupportedFeatureException(String.format(
                                "Content of type %s is not supported yet by this model provider",
                                content.type().toString().toLowerCase(Locale.ROOT)));
                    }
                }
            }
        }
    }

    public static void validateParameters(ChatRequestParameters parameters) {
        String errorTemplate = "%s is not supported yet by this model provider";

        if (parameters.modelName() != null) {
            throw new UnsupportedFeatureException(String.format(errorTemplate, "'modelName' parameter"));
        }
        if (parameters.temperature() != null) {
            throw new UnsupportedFeatureException(String.format(errorTemplate, "'temperature' parameter"));
        }
        if (parameters.topP() != null) {
            throw new UnsupportedFeatureException(String.format(errorTemplate, "'topP' parameter"));
        }
        if (parameters.topK() != null) {
            throw new UnsupportedFeatureException(String.format(errorTemplate, "'topK' parameter"));
        }
        if (parameters.frequencyPenalty() != null) {
            throw new UnsupportedFeatureException(String.format(errorTemplate, "'frequencyPenalty' parameter"));
        }
        if (parameters.presencePenalty() != null) {
            throw new UnsupportedFeatureException(String.format(errorTemplate, "'presencePenalty' parameter"));
        }
        if (parameters.maxOutputTokens() != null) {
            throw new UnsupportedFeatureException(String.format(errorTemplate, "'maxOutputTokens' parameter"));
        }
        if (!parameters.stopSequences().isEmpty()) {
            throw new UnsupportedFeatureException(String.format(errorTemplate, "'stopSequences' parameter"));
        }
        validateNoHttpParameters(parameters);
    }

    /**
     * Fails if {@link ChatRequestParameters#httpParameters()} contain something to send
     * (for example custom HTTP headers). For model integrations that cannot send them.
     */
    public static void validateNoHttpParameters(ChatRequestParameters parameters) {
        if (!customHeadersOf(parameters).isEmpty()) {
            throw new UnsupportedFeatureException("'httpParameters' (per-request custom HTTP headers) are not supported"
                    + " by this model integration. Headers that are the same for every request can be set with"
                    + " customHeaders(...) on the model builder, if it has that option.");
        }
    }

    /**
     * Fails if {@link ChatRequestParameters#httpParameters()} contain something to send.
     * For batch chat models, which send many requests as one batch job instead of one HTTP call per request.
     */
    public static void validateNoHttpParametersInBatch(ChatRequestParameters parameters) {
        if (!customHeadersOf(parameters).isEmpty()) {
            throw new UnsupportedFeatureException("'httpParameters' (per-request custom HTTP headers) are not supported"
                    + " by batch chat models, as the requests of a batch are not sent as separate HTTP calls. Headers can be set with"
                    + " customHeaders(...) on the batch model builder, if it has that option.");
        }
    }

    public static void validate(List<ToolSpecification> toolSpecifications) {
        if (!isNullOrEmpty(toolSpecifications)) {
            throw new UnsupportedFeatureException("tools are not supported yet by this model provider");
        }
    }

    public static void validate(ToolChoice toolChoice) {
        if (toolChoice != null && toolChoice != AUTO) {
            throw new UnsupportedFeatureException(String.format("%s.%s is not supported yet by this model provider",
                    ToolChoice.class.getSimpleName(), toolChoice));
        }
    }

    public static void validate(ResponseFormat responseFormat) {
        String errorTemplate = "%s is not supported yet by this model provider";
        if (responseFormat != null && responseFormat.type() == ResponseFormatType.JSON) {
            throw new UnsupportedFeatureException(String.format(errorTemplate, "JSON response format"));
        }
    }
}
