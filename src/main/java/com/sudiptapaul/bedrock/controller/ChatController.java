package com.sudiptapaul.bedrock.controller;

import com.sudiptapaul.bedrock.audit.AuditService;
import com.sudiptapaul.bedrock.model.AuditLog;
import com.sudiptapaul.bedrock.model.ChatMessage;
import com.sudiptapaul.bedrock.model.ChatRequest;
import com.sudiptapaul.bedrock.model.ChatResponse;
import com.sudiptapaul.bedrock.model.GuardrailResult;
import com.sudiptapaul.bedrock.service.ChatService;
import com.sudiptapaul.bedrock.service.GuardrailService;
import com.sudiptapaul.bedrock.service.RagService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import software.amazon.awssdk.services.bedrockagentruntime.model.KnowledgeBaseRetrievalResult;

import java.io.IOException;
import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Slf4j
@RestController
@RequestMapping("/api")
@RequiredArgsConstructor
public class ChatController {

    private final RagService       ragService;
    private final ChatService      chatService;
    private final GuardrailService guardrailService;
    private final AuditService     auditService;

    @PostMapping("/rag/ask")
    public ResponseEntity<ChatResponse> ask(@RequestBody ChatRequest request) {
        String sessionId = resolveSessionId(request.sessionId());
        log.info("Processing /rag/ask request, sessionId={}, traceId={}", sessionId, MDC.get("traceId"));

        GuardrailResult inputCheck = guardrailService.checkInput(request.message());
        if (inputCheck.isBlocked()) {
            auditService.logGuardrailTrigger(buildAuditLog(
                    sessionId, inputCheck, request.message(), "BLOCKED_INPUT"));
            return ResponseEntity.ok(new ChatResponse(
                    "Your request was blocked by the content policy.",
                    Collections.emptyList(), sessionId, true, inputCheck.getTriggerType(), null));
        }

        String safeInput = inputCheck.getMaskedText();
        List<KnowledgeBaseRetrievalResult> chunks = ragService.retrieve(safeInput);

        if (chunks.isEmpty()) {
            return ResponseEntity.ok(new ChatResponse(
                    "I couldn't find relevant information in the knowledge base.",
                    Collections.emptyList(), sessionId, false, null, null));
        }

        List<String> chunkTexts = ragService.extractChunkTexts(chunks);
        List<ChatMessage> history = chatService.getHistory(sessionId);
        ChatService.ChatServiceResponse modelResponse = chatService.invoke(safeInput, chunkTexts, history);

        GuardrailResult outputCheck = guardrailService.checkOutput(modelResponse.answer());
        if (outputCheck.isBlocked()) {
            auditService.logGuardrailTrigger(buildAuditLog(
                    sessionId, outputCheck, modelResponse.answer(), "BLOCKED_OUTPUT"));
            return ResponseEntity.ok(new ChatResponse(
                    "I found information but cannot share it due to content policy.",
                    Collections.emptyList(), sessionId, true, outputCheck.getTriggerType(), null));
        }

        List<String> scoredSources = ragService.extractWithScores(chunks).stream()
                .map(Map.Entry::getKey)
                .toList();

        // persist chat history
        String now = Instant.now().toString();
        chatService.saveMessage(sessionId, new ChatMessage("user",      request.message(),          now));
        chatService.saveMessage(sessionId, new ChatMessage("assistant", modelResponse.answer(),      Instant.now().toString()));

        // audit every successful request
        auditService.logGuardrailTrigger(AuditLog.builder()
                .sessionId(sessionId)
                .timestamp(Instant.now().toString())
                .triggerType("NONE")
                .originalInput(request.message())
                .maskedInput(safeInput)
                .action("ANSWERED")
                .userId("anonymous")
                .build());

        return ResponseEntity.ok(new ChatResponse(
                modelResponse.answer(), scoredSources, sessionId,
                false, null, modelResponse.tokenUsage()));
    }

    @PostMapping("/chat/{sessionId}")
    public ResponseEntity<ChatResponse> chat(
            @PathVariable String sessionId,
            @RequestBody ChatRequest request) {
        log.info("Processing /chat/{} request, traceId={}", sessionId, MDC.get("traceId"));

        GuardrailResult inputCheck = guardrailService.checkInput(request.message());
        if (inputCheck.isBlocked()) {
            auditService.logGuardrailTrigger(buildAuditLog(
                    sessionId, inputCheck, request.message(), "BLOCKED_INPUT"));
            return ResponseEntity.ok(new ChatResponse(
                    "Your request was blocked by the content policy.",
                    Collections.emptyList(), sessionId, true, inputCheck.getTriggerType(), null));
        }

        String safeInput = inputCheck.getMaskedText();
        List<ChatMessage> history = chatService.getHistory(sessionId);
        List<KnowledgeBaseRetrievalResult> chunks = ragService.retrieve(safeInput);
        List<String> chunkTexts = chunks.isEmpty() ? Collections.emptyList() : ragService.extractChunkTexts(chunks);

        ChatService.ChatServiceResponse modelResponse = chatService.invoke(safeInput, chunkTexts, history);

        GuardrailResult outputCheck = guardrailService.checkOutput(modelResponse.answer());
        if (outputCheck.isBlocked()) {
            auditService.logGuardrailTrigger(buildAuditLog(
                    sessionId, outputCheck, modelResponse.answer(), "BLOCKED_OUTPUT"));
            return ResponseEntity.ok(new ChatResponse(
                    "I found information but cannot share it due to content policy.",
                    Collections.emptyList(), sessionId, true, outputCheck.getTriggerType(), null));
        }

        chatService.saveMessage(sessionId, new ChatMessage("user",      request.message(),     Instant.now().toString()));
        chatService.saveMessage(sessionId, new ChatMessage("assistant", modelResponse.answer(), Instant.now().toString()));

        List<String> scoredSources = chunks.isEmpty() ? Collections.emptyList()
                : ragService.extractWithScores(chunks).stream().map(Map.Entry::getKey).toList();

        return ResponseEntity.ok(new ChatResponse(
                modelResponse.answer(), scoredSources, sessionId,
                false, null, modelResponse.tokenUsage()));
    }

    @GetMapping("/chat/{sessionId}/history")
    public ResponseEntity<List<ChatMessage>> getHistory(@PathVariable String sessionId) {
        log.info("Processing /chat/{}/history request, traceId={}", sessionId, MDC.get("traceId"));
        return ResponseEntity.ok(chatService.getHistory(sessionId));
    }

    @DeleteMapping("/chat/{sessionId}")
    public ResponseEntity<Void> clearHistory(@PathVariable String sessionId) {
        log.info("Processing DELETE /chat/{} request, traceId={}", sessionId, MDC.get("traceId"));
        chatService.clearHistory(sessionId);
        return ResponseEntity.noContent().build();
    }

    // ── Endpoint: streaming RAG Q&A ───────────────────────────────────────────

    /**
     * Streaming variant of {@code /rag/ask}. Returns an SSE stream where each
     * event is a JSON object:
     * <ul>
     *   <li>{@code {"type":"token","text":"..."}} — one text delta per model token</li>
     *   <li>{@code {"type":"sources","sources":[...]}} — KB chunks after generation</li>
     *   <li>{@code {"type":"done","sessionId":"..."}} — stream complete</li>
     *   <li>{@code {"type":"blocked","message":"..."}} — guardrail intervened</li>
     *   <li>{@code {"type":"error","message":"..."}} — server-side failure</li>
     * </ul>
     *
     * <p>Uses virtual threads (Java 21) so the blocking Bedrock SDK streaming call
     * does not occupy a Tomcat request thread.
     */
    @PostMapping(value = "/rag/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter streamAsk(@RequestBody ChatRequest request) {
        String sessionId = resolveSessionId(request.sessionId());
        log.info("Processing /rag/stream request, sessionId={}, traceId={}", sessionId, MDC.get("traceId"));

        SseEmitter emitter = new SseEmitter(60_000L);

        Thread.ofVirtual().start(() -> {
            try {
                // ── guardrail input check ─────────────────────────────────────
                GuardrailResult inputCheck = guardrailService.checkInput(request.message());
                if (inputCheck.isBlocked()) {
                    auditService.logGuardrailTrigger(buildAuditLog(
                            sessionId, inputCheck, request.message(), "BLOCKED_INPUT"));
                    emitter.send(SseEmitter.event().data(
                            Map.of("type", "blocked",
                                   "message", "Your request was blocked by the content policy.",
                                   "triggerType", inputCheck.getTriggerType()),
                            MediaType.APPLICATION_JSON));
                    emitter.complete();
                    return;
                }

                String safeInput = inputCheck.getMaskedText();

                // ── KB retrieval ──────────────────────────────────────────────
                List<KnowledgeBaseRetrievalResult> chunks = ragService.retrieve(safeInput);
                List<String> chunkTexts = chunks.isEmpty()
                        ? Collections.emptyList()
                        : ragService.extractChunkTexts(chunks);

                if (chunks.isEmpty()) {
                    emitter.send(SseEmitter.event().data(
                            Map.of("type", "token",
                                   "text", "I couldn't find relevant information in the knowledge base."),
                            MediaType.APPLICATION_JSON));
                    emitter.send(SseEmitter.event().data(
                            Map.of("type", "done", "sessionId", sessionId),
                            MediaType.APPLICATION_JSON));
                    emitter.complete();
                    return;
                }

                // ── stream model tokens ───────────────────────────────────────
                List<ChatMessage> history = chatService.getHistory(sessionId);
                StringBuilder fullAnswer = new StringBuilder();

                chatService.streamInvoke(safeInput, chunkTexts, history,
                        token -> {
                            fullAnswer.append(token);
                            try {
                                emitter.send(SseEmitter.event().data(
                                        Map.of("type", "token", "text", token),
                                        MediaType.APPLICATION_JSON));
                            } catch (IOException e) {
                                throw new RuntimeException("Client disconnected", e);
                            }
                        },
                        usage -> {
                            try {
                                emitter.send(SseEmitter.event().data(
                                        Map.of("type", "usage",
                                               "inputTokens",     usage.inputTokens(),
                                               "outputTokens",    usage.outputTokens(),
                                               "estimatedCostUsd", usage.estimatedCostUsd()),
                                        MediaType.APPLICATION_JSON));
                            } catch (IOException e) {
                                throw new RuntimeException("Client disconnected", e);
                            }
                        });

                // ── guardrail output check ────────────────────────────────────
                GuardrailResult outputCheck = guardrailService.checkOutput(fullAnswer.toString());
                if (outputCheck.isBlocked()) {
                    auditService.logGuardrailTrigger(buildAuditLog(
                            sessionId, outputCheck, fullAnswer.toString(), "BLOCKED_OUTPUT"));
                    emitter.send(SseEmitter.event().data(
                            Map.of("type", "blocked",
                                   "message", "I found information but cannot share it due to content policy."),
                            MediaType.APPLICATION_JSON));
                    emitter.complete();
                    return;
                }

                // ── save history + audit ──────────────────────────────────────
                String now = Instant.now().toString();
                chatService.saveMessage(sessionId, new ChatMessage("user",      request.message(),     now));
                chatService.saveMessage(sessionId, new ChatMessage("assistant", fullAnswer.toString(),  Instant.now().toString()));
                auditService.logGuardrailTrigger(AuditLog.builder()
                        .sessionId(sessionId).timestamp(Instant.now().toString())
                        .triggerType("NONE").originalInput(request.message())
                        .maskedInput(safeInput).action("ANSWERED").userId("anonymous")
                        .build());

                // ── send sources then done ────────────────────────────────────
                List<String> sources = ragService.extractWithScores(chunks).stream()
                        .map(Map.Entry::getKey).toList();

                emitter.send(SseEmitter.event().data(
                        Map.of("type", "sources", "sources", sources),
                        MediaType.APPLICATION_JSON));

                emitter.send(SseEmitter.event().data(
                        Map.of("type", "done", "sessionId", sessionId),
                        MediaType.APPLICATION_JSON));

                emitter.complete();

            } catch (Exception e) {
                log.error("Streaming error. sessionId={}", sessionId, e);
                try {
                    emitter.send(SseEmitter.event().data(
                            Map.of("type", "error", "message", "Streaming failed. Please try again."),
                            MediaType.APPLICATION_JSON));
                } catch (IOException ignored) { }
                emitter.completeWithError(e);
            }
        });

        return emitter;
    }

    @GetMapping("/health/guardrail")
    public ResponseEntity<Map<String, Boolean>> guardrailHealth() {
        log.info("Processing /health/guardrail request, traceId={}", MDC.get("traceId"));
        return ResponseEntity.ok(Map.of("guardrailAvailable", guardrailService.isAvailable()));
    }

    /**
     * Uses the client-supplied sessionId if present, otherwise generates a new UUID.
     * Server always owns session ID creation — clients may optionally supply one
     * to continue a known session.
     */
    private String resolveSessionId(String requestSessionId) {
        return (requestSessionId != null && !requestSessionId.isBlank())
                ? requestSessionId
                : UUID.randomUUID().toString();
    }

    private AuditLog buildAuditLog(String sessionId, GuardrailResult result,
                                   String originalInput, String action) {
        return AuditLog.builder()
                .sessionId(sessionId != null ? sessionId : "unknown")
                .timestamp(Instant.now().toString())
                .triggerType(result.getTriggerType())
                .originalInput(originalInput)
                .maskedInput(result.getMaskedText())
                .action(action)
                .userId("anonymous")
                .build();
    }
}
