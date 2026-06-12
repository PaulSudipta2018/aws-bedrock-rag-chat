package com.sudiptapaul.bedrock.controller;

// Phase 2 will add: POST /api/chat/{sessionId}, GET /api/chat/{sessionId}/history, DELETE /api/chat/{sessionId}

import com.sudiptapaul.bedrock.audit.AuditService;
import com.sudiptapaul.bedrock.model.AuditLog;
import com.sudiptapaul.bedrock.model.ChatRequest;
import com.sudiptapaul.bedrock.model.ChatResponse;
import com.sudiptapaul.bedrock.model.GuardrailResult;
import com.sudiptapaul.bedrock.service.ChatService;
import com.sudiptapaul.bedrock.service.GuardrailService;
import com.sudiptapaul.bedrock.service.RagService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import software.amazon.awssdk.services.bedrockagentruntime.model.KnowledgeBaseRetrievalResult;

import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.Map;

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
        log.info("Processing /rag/ask request, traceId={}", MDC.get("traceId"));

        GuardrailResult inputCheck = guardrailService.checkInput(request.message());

        if (inputCheck.isBlocked()) {
            auditService.logGuardrailTrigger(AuditLog.builder()
                    .sessionId(MDC.get("traceId"))
                    .timestamp(Instant.now().toString())
                    .triggerType(inputCheck.getTriggerType())
                    .originalInput(request.message())
                    .maskedInput(inputCheck.getMaskedText())
                    .action("BLOCKED_INPUT")
                    .userId("anonymous")
                    .build());
            return ResponseEntity.ok(new ChatResponse(
                    "Your request was blocked by the content policy.",
                    Collections.emptyList(), null, true,
                    inputCheck.getTriggerType(), null));
        }

        String safeInput = inputCheck.getMaskedText();
        List<KnowledgeBaseRetrievalResult> chunks = ragService.retrieve(safeInput);

        if (chunks.isEmpty()) {
            return ResponseEntity.ok(new ChatResponse(
                    "No relevant information found.",
                    Collections.emptyList(), null, false, null, null));
        }

        List<String> chunkTexts = ragService.extractChunkTexts(chunks);
        String prompt = chatService.buildPrompt(safeInput, chunkTexts, Collections.emptyList());
        ChatService.ChatServiceResponse modelResponse = chatService.invoke(prompt);

        GuardrailResult outputCheck = guardrailService.checkOutput(modelResponse.answer());
        if (outputCheck.isBlocked()) {
            return ResponseEntity.ok(new ChatResponse(
                    "I found information but cannot share it due to content policy.",
                    Collections.emptyList(), null, true,
                    outputCheck.getTriggerType(), null));
        }

        return ResponseEntity.ok(new ChatResponse(
                modelResponse.answer(), chunkTexts, null,
                false, null, modelResponse.tokenUsage()));
    }

    @GetMapping("/health/guardrail")
    public ResponseEntity<Map<String, Boolean>> guardrailHealth() {
        log.info("Processing /health/guardrail request, traceId={}", MDC.get("traceId"));
        return ResponseEntity.ok(Map.of("guardrailAvailable", guardrailService.isAvailable()));
    }
}
