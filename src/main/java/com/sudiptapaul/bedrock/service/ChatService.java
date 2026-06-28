package com.sudiptapaul.bedrock.service;

import com.sudiptapaul.bedrock.model.ChatMessage;
import com.sudiptapaul.bedrock.model.TokenUsage;
import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker;
import io.github.resilience4j.retry.annotation.Retry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import software.amazon.awssdk.services.bedrockruntime.BedrockRuntimeAsyncClient;
import software.amazon.awssdk.services.bedrockruntime.BedrockRuntimeClient;
import software.amazon.awssdk.services.bedrockruntime.model.ContentBlock;
import software.amazon.awssdk.services.bedrockruntime.model.ConversationRole;
import software.amazon.awssdk.services.bedrockruntime.model.ConverseRequest;
import software.amazon.awssdk.services.bedrockruntime.model.ConverseResponse;
import software.amazon.awssdk.services.bedrockruntime.model.ConverseStreamRequest;
import software.amazon.awssdk.services.bedrockruntime.model.ConverseStreamResponseHandler;
import software.amazon.awssdk.services.bedrockruntime.model.InferenceConfiguration;
import software.amazon.awssdk.services.bedrockruntime.model.Message;
import software.amazon.awssdk.services.bedrockruntime.model.SystemContentBlock;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.BatchWriteItemRequest;
import software.amazon.awssdk.services.dynamodb.model.DeleteRequest;
import software.amazon.awssdk.services.dynamodb.model.PutItemRequest;
import software.amazon.awssdk.services.dynamodb.model.QueryRequest;
import software.amazon.awssdk.services.dynamodb.model.WriteRequest;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletionException;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/**
 * Orchestration service for the RAG chat pipeline.
 *
 * <p>Uses the Bedrock Converse API for both sync and streaming invocation.
 * System instruction, conversation history, and KB context are passed as
 * typed SDK objects — not as a flat concatenated string.
 */
@Slf4j
@Service
public class ChatService {

    // ── Constants ─────────────────────────────────────────────────────────────

    private static final String STATIC_FALLBACK_RESPONSE =
            "I'm temporarily unable to process your request. Please try again shortly.";

    /** Recent history turns included in each request. */
    private static final int MAX_HISTORY_FOR_PROMPT = 5;

    /** Maximum messages fetched from DynamoDB per session. */
    private static final int MAX_HISTORY_QUERY = 10;

    /** DynamoDB BatchWriteItem hard limit per request. */
    private static final int DYNAMO_BATCH_SIZE = 25;

    /** Max tokens in the model response. */
    private static final int MAX_TOKENS = 1024;

    // ── Inner record ──────────────────────────────────────────────────────────

    /**
     * Carries both the model's text answer and token usage metadata
     * back to the calling orchestrator.
     */
    public record ChatServiceResponse(String answer, TokenUsage tokenUsage) {}

    // ── Dependencies ──────────────────────────────────────────────────────────

    private final BedrockRuntimeClient      bedrockRuntimeClient;
    private final BedrockRuntimeAsyncClient bedrockRuntimeAsyncClient;
    private final DynamoDbClient            dynamoDbClient;
    private final TokenTrackingService      tokenTrackingService;

    @Value("${bedrock.system-instruction}")
    private String systemInstruction;

    @Value("${bedrock.model.primary:amazon.nova-lite-v1:0}")
    private String primaryModelId;

    @Value("${bedrock.model.fallback:amazon.nova-micro-v1:0}")
    private String fallbackModelId;

    @Value("${dynamodb.table.chat-history}")
    private String chatHistoryTable;

    public ChatService(BedrockRuntimeClient bedrockRuntimeClient,
                       BedrockRuntimeAsyncClient bedrockRuntimeAsyncClient,
                       DynamoDbClient dynamoDbClient,
                       TokenTrackingService tokenTrackingService) {
        this.bedrockRuntimeClient      = bedrockRuntimeClient;
        this.bedrockRuntimeAsyncClient = bedrockRuntimeAsyncClient;
        this.dynamoDbClient            = dynamoDbClient;
        this.tokenTrackingService      = tokenTrackingService;
    }

    // ── Model invocation (sync) ───────────────────────────────────────────────

    /**
     * Invokes the primary model via the Bedrock Converse API.
     *
     * <p>The request is structured as:
     * <ul>
     *   <li>A dedicated {@code system} field for the persona/instruction</li>
     *   <li>Typed {@code Message} objects for each history turn</li>
     *   <li>A final user {@code Message} containing KB context + current question</li>
     * </ul>
     *
     * <p>Protected by {@code @CircuitBreaker} and {@code @Retry} (instance {@code bedrock}).
     *
     * @param question the user's question (after guardrail masking)
     * @param chunks   KB context chunks to ground the answer
     * @param history  recent conversation turns from DynamoDB
     * @return {@link ChatServiceResponse} with the answer and token usage
     */
    @CircuitBreaker(name = "bedrock", fallbackMethod = "invokeFallback")
    @Retry(name = "bedrock")
    public ChatServiceResponse invoke(String question, List<String> chunks, List<ChatMessage> history) {
        return invokeWithModel(question, chunks, history, primaryModelId);
    }

    /**
     * Fallback when the primary model fails or the circuit breaker opens.
     * Tries the fallback model; returns a static message if that also fails.
     *
     * <p>Resilience4j requires the fallback signature to match {@link #invoke}
     * exactly, with {@link Throwable} appended as the last parameter.
     */
    public ChatServiceResponse invokeFallback(String question, List<String> chunks,
                                              List<ChatMessage> history, Throwable t) {
        log.warn("Primary model failed, trying fallback: {}", t.getMessage());
        try {
            return invokeWithModel(question, chunks, history, fallbackModelId);
        } catch (Exception e) {
            log.error("Fallback model also failed — returning static response. error={}", e.getMessage());
            return new ChatServiceResponse(STATIC_FALLBACK_RESPONSE, null);
        }
    }

    // ── Model invocation (streaming) ──────────────────────────────────────────

    /**
     * Streams the model response token by token via {@code converseStream}.
     *
     * <p>Passes the same structured request format as {@link #invoke} — system
     * prompt in its own field, history as typed Messages, context in the final
     * user message — so both paths are fully consistent.
     *
     * <p>Runs on a virtual thread (Java 21). {@code .join()} blocks until the
     * stream completes without holding a real OS thread.
     *
     * @param question the user's question
     * @param chunks   KB context chunks
     * @param history  recent conversation turns
     * @param onToken  callback fired for each text delta from the model
     */
    public void streamInvoke(String question, List<String> chunks,
                             List<ChatMessage> history, Consumer<String> onToken,
                             Consumer<TokenUsage> onUsage) {
        try {
            ConverseStreamRequest request = ConverseStreamRequest.builder()
                    .modelId(primaryModelId)
                    .system(SystemContentBlock.fromText(systemInstruction))
                    .messages(buildMessages(question, chunks, history))
                    .inferenceConfig(InferenceConfiguration.builder()
                            .maxTokens(MAX_TOKENS)
                            .build())
                    .build();

            bedrockRuntimeAsyncClient.converseStream(
                    request,
                    ConverseStreamResponseHandler.builder()
                            .subscriber(ConverseStreamResponseHandler.Visitor.builder()
                                    .onContentBlockDelta(event -> {
                                        if (event.delta() != null && event.delta().text() != null) {
                                            String text = event.delta().text();
                                            if (!text.isEmpty()) onToken.accept(text);
                                        }
                                    })
                                    .onMetadata(event -> {
                                        if (event.usage() != null) {
                                            TokenUsage usage = tokenTrackingService.track(
                                                    primaryModelId,
                                                    event.usage().inputTokens(),
                                                    event.usage().outputTokens());
                                            onUsage.accept(usage);
                                        }
                                    })
                                    .build())
                            .build())
                    .join();

        } catch (CompletionException e) {
            throw new RuntimeException(
                    "Streaming failed for modelId=" + primaryModelId + ": " + e.getCause().getMessage(), e.getCause());
        } catch (Exception e) {
            throw new RuntimeException(
                    "Streaming failed for modelId=" + primaryModelId + ": " + e.getMessage(), e);
        }
    }

    // ── DynamoDB: chat history ────────────────────────────────────────────────

    /**
     * Persists a single chat message to DynamoDB.
     * Errors are swallowed — history failure must never break the main flow.
     */
    public void saveMessage(String sessionId, ChatMessage message) {
        try {
            Map<String, AttributeValue> item = new HashMap<>();
            item.put("sessionId", AttributeValue.fromS(sessionId));
            item.put("timestamp", AttributeValue.fromS(message.timestamp()));
            item.put("role",      AttributeValue.fromS(message.role()));
            item.put("content",   AttributeValue.fromS(message.content()));

            dynamoDbClient.putItem(PutItemRequest.builder()
                    .tableName(chatHistoryTable)
                    .item(item)
                    .build());

            log.debug("Saved message. sessionId={}, role={}", sessionId, message.role());

        } catch (Exception e) {
            log.error("Failed to save message. sessionId={}, role={}, error={}",
                    sessionId, message.role(), e.getMessage(), e);
        }
    }

    /**
     * Returns the most recent {@value MAX_HISTORY_QUERY} messages for a session,
     * in chronological order. Returns empty list on any error.
     */
    public List<ChatMessage> getHistory(String sessionId) {
        try {
            QueryRequest queryRequest = QueryRequest.builder()
                    .tableName(chatHistoryTable)
                    .keyConditionExpression("sessionId = :sid")
                    .expressionAttributeValues(Map.of(":sid", AttributeValue.fromS(sessionId)))
                    .scanIndexForward(true)
                    .limit(MAX_HISTORY_QUERY)
                    .build();

            return dynamoDbClient.query(queryRequest).items().stream()
                    .map(item -> new ChatMessage(
                            item.get("role").s(),
                            item.get("content").s(),
                            item.get("timestamp").s()))
                    .collect(Collectors.toList());

        } catch (Exception e) {
            log.error("Failed to retrieve history. sessionId={}, error={}", sessionId, e.getMessage(), e);
            return Collections.emptyList();
        }
    }

    /**
     * Deletes all messages for a session. Errors are swallowed.
     */
    public void clearHistory(String sessionId) {
        try {
            QueryRequest queryRequest = QueryRequest.builder()
                    .tableName(chatHistoryTable)
                    .keyConditionExpression("sessionId = :sid")
                    .expressionAttributeValues(Map.of(":sid", AttributeValue.fromS(sessionId)))
                    .projectionExpression("sessionId, #ts")
                    .expressionAttributeNames(Map.of("#ts", "timestamp"))
                    .build();

            List<Map<String, AttributeValue>> items = dynamoDbClient.query(queryRequest).items();

            for (int i = 0; i < items.size(); i += DYNAMO_BATCH_SIZE) {
                List<WriteRequest> deleteRequests =
                        items.subList(i, Math.min(i + DYNAMO_BATCH_SIZE, items.size()))
                                .stream()
                                .map(item -> WriteRequest.builder()
                                        .deleteRequest(DeleteRequest.builder()
                                                .key(Map.of(
                                                        "sessionId", item.get("sessionId"),
                                                        "timestamp", item.get("timestamp")))
                                                .build())
                                        .build())
                                .collect(Collectors.toList());

                dynamoDbClient.batchWriteItem(BatchWriteItemRequest.builder()
                        .requestItems(Map.of(chatHistoryTable, deleteRequests))
                        .build());
            }

            log.info("Cleared {} messages for sessionId={}", items.size(), sessionId);

        } catch (Exception e) {
            log.error("Failed to clear history. sessionId={}, error={}", sessionId, e.getMessage(), e);
        }
    }

    // ── Private helpers ───────────────────────────────────────────────────────

    /**
     * Core Converse API invocation shared by {@link #invoke} and {@link #invokeFallback}.
     *
     * <p>Request structure sent to Bedrock:
     * <pre>
     * system:   [ { text: "You are an AWS assistant..." } ]
     * messages: [
     *   { role: USER,      content: "previous question" },
     *   { role: ASSISTANT, content: "previous answer"   },
     *   { role: USER,      content: "### Context:\n...\n\n### Question:\ncurrent question" }
     * ]
     * </pre>
     *
     * <p>Token usage is read directly from the typed {@link ConverseResponse#usage()}
     * — no JSON parsing required.
     */
    private ChatServiceResponse invokeWithModel(String question, List<String> chunks,
                                                List<ChatMessage> history, String modelId) {
        try {
            ConverseRequest request = ConverseRequest.builder()
                    .modelId(modelId)
                    .system(SystemContentBlock.fromText(systemInstruction))
                    .messages(buildMessages(question, chunks, history))
                    .inferenceConfig(InferenceConfiguration.builder()
                            .maxTokens(MAX_TOKENS)
                            .build())
                    .build();

            ConverseResponse response = bedrockRuntimeClient.converse(request);

            String answer      = response.output().message().content().get(0).text();
            int    inputTokens = response.usage().inputTokens();
            int    outputTokens = response.usage().outputTokens();

            TokenUsage tokenUsage = tokenTrackingService.track(modelId, inputTokens, outputTokens);

            log.debug("Model={} answered. inputTokens={}, outputTokens={}", modelId, inputTokens, outputTokens);

            return new ChatServiceResponse(answer, tokenUsage);

        } catch (Exception e) {
            throw new RuntimeException(
                    "Model invocation failed for modelId=" + modelId + ": " + e.getMessage(), e);
        }
    }

    /**
     * Builds the ordered {@link Message} list for the Converse API.
     *
     * <p>History turns are passed as typed USER/ASSISTANT messages.
     * The current question is the final USER message, with KB context
     * prepended if chunks are available.
     *
     * <p>Only the most recent {@value MAX_HISTORY_FOR_PROMPT} turns are included
     * to stay within the model's context window budget.
     */
    private List<Message> buildMessages(String question, List<String> chunks, List<ChatMessage> history) {
        List<Message> messages = new ArrayList<>();

        List<ChatMessage> recentHistory = history.size() > MAX_HISTORY_FOR_PROMPT
                ? history.subList(history.size() - MAX_HISTORY_FOR_PROMPT, history.size())
                : history;

        for (ChatMessage msg : recentHistory) {
            ConversationRole role = "user".equalsIgnoreCase(msg.role())
                    ? ConversationRole.USER
                    : ConversationRole.ASSISTANT;
            messages.add(Message.builder()
                    .role(role)
                    .content(ContentBlock.fromText(msg.content()))
                    .build());
        }

        String userContent = chunks.isEmpty()
                ? question
                : "### Context:\n" + String.join("\n---\n", chunks) + "\n\n### Question:\n" + question;

        messages.add(Message.builder()
                .role(ConversationRole.USER)
                .content(ContentBlock.fromText(userContent))
                .build());

        log.debug("Built {} messages for Converse API — historyTurns={}, contextChunks={}",
                messages.size(), recentHistory.size(), chunks.size());

        return messages;
    }
}
