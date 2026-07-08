package com.sudiptapaul.bedrock.controller;

import com.sudiptapaul.bedrock.audit.AuditService;
import com.sudiptapaul.bedrock.config.RateLimitConfig;
import com.sudiptapaul.bedrock.exception.GlobalExceptionHandler;
import com.sudiptapaul.bedrock.model.ChatMessage;
import com.sudiptapaul.bedrock.model.GuardrailResult;
import com.sudiptapaul.bedrock.service.ChatService;
import com.sudiptapaul.bedrock.service.GuardrailService;
import com.sudiptapaul.bedrock.service.RagService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import software.amazon.awssdk.services.bedrockagentruntime.model.KnowledgeBaseRetrievalResult;
import software.amazon.awssdk.services.bedrockagentruntime.model.RetrievalResultContent;

import java.util.List;
import java.util.Map;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@ExtendWith(MockitoExtension.class)
class ChatControllerTest {

    @Mock RagService       ragService;
    @Mock ChatService      chatService;
    @Mock GuardrailService guardrailService;
    @Mock AuditService     auditService;

    MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        ChatController controller = new ChatController(ragService, chatService, guardrailService, auditService);
        mockMvc = MockMvcBuilders
                .standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    @Test
    void askEndpoint_shouldReturnBlockedResponse_whenGuardrailIntervenes() throws Exception {
        when(guardrailService.checkInput(anyString()))
                .thenReturn(GuardrailResult.builder()
                        .blocked(true)
                        .triggerType("PII")
                        .maskedText("[REDACTED]")
                        .triggerReason("EMAIL")
                        .build());
        doNothing().when(auditService).logGuardrailTrigger(any());

        mockMvc.perform(post("/api/rag/ask")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"my email is test@example.com\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.blocked").value(true));
    }

    @Test
    void askEndpoint_shouldReturnAnswer_whenCleanRequest() throws Exception {
        KnowledgeBaseRetrievalResult chunk = KnowledgeBaseRetrievalResult.builder()
                .content(RetrievalResultContent.builder().text("Context retrieved from knowledge base.").build())
                .score(0.93)
                .build();

        when(guardrailService.checkInput(anyString()))
                .thenReturn(GuardrailResult.builder().blocked(false)
                        .maskedText("what is the basic package?").triggerType("NONE").build());
        when(ragService.retrieve(anyString())).thenReturn(List.of(chunk));
        when(ragService.extractChunkTexts(anyList())).thenReturn(List.of("Context retrieved from knowledge base."));
        when(ragService.extractWithScores(anyList())).thenReturn(List.of(Map.entry("Context retrieved from knowledge base.", 0.93)));
        when(chatService.getHistory(anyString())).thenReturn(List.of());
        when(chatService.invoke(anyString(), anyList(), anyList()))
                .thenReturn(new ChatService.ChatServiceResponse("The basic package includes standard channels.", null));
        when(guardrailService.checkOutput(anyString()))
                .thenReturn(GuardrailResult.builder().blocked(false)
                        .maskedText("The basic package includes standard channels.").triggerType("NONE").build());

        mockMvc.perform(post("/api/rag/ask")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"what is the basic package?\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.blocked").value(false))
                .andExpect(jsonPath("$.answer").value("The basic package includes standard channels."))
                .andExpect(jsonPath("$.sources[0]").value("Context retrieved from knowledge base."));
    }

    @Test
    void historyEndpoint_shouldReturnMessages() throws Exception {
        when(chatService.getHistory("test-session")).thenReturn(List.of(
                new ChatMessage("user",      "What is the basic package?",    "2026-06-12T10:00:00Z"),
                new ChatMessage("assistant", "The basic package includes...", "2026-06-12T10:00:01Z"),
                new ChatMessage("user",      "How much does it cost?",        "2026-06-12T10:00:05Z")));

        mockMvc.perform(get("/api/chat/test-session/history"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(3));
    }
}
