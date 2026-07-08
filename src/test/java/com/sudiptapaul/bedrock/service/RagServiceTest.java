package com.sudiptapaul.bedrock.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;
import software.amazon.awssdk.services.bedrockagentruntime.BedrockAgentRuntimeClient;
import software.amazon.awssdk.services.bedrockagentruntime.model.KnowledgeBaseRetrievalResult;
import software.amazon.awssdk.services.bedrockagentruntime.model.RetrievalResultContent;
import software.amazon.awssdk.services.bedrockagentruntime.model.RetrieveRequest;
import software.amazon.awssdk.services.bedrockagentruntime.model.RetrieveResponse;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class RagServiceTest {

    @Mock
    BedrockAgentRuntimeClient agentRuntimeClient;

    @InjectMocks
    RagService ragService;

    @BeforeEach
    void setUp() {
        ReflectionTestUtils.setField(ragService, "knowledgeBaseId", "test-kb-id");
    }

    @Test
    void retrieve_shouldReturnChunks_whenKBResponds() {
        RetrieveResponse fakeResponse = RetrieveResponse.builder()
                .retrievalResults(List.of(
                        buildResult("Chunk about channel packages", 0.95),
                        buildResult("Chunk about pricing tiers",    0.88),
                        buildResult("Chunk about installation",     0.72)))
                .build();
        when(agentRuntimeClient.retrieve(any(RetrieveRequest.class))).thenReturn(fakeResponse);

        List<KnowledgeBaseRetrievalResult> results = ragService.retrieve("What is included in the basic package?");

        assertThat(results).hasSize(3);
        verify(agentRuntimeClient, times(1)).retrieve(any(RetrieveRequest.class));
    }

    @Test
    void retrieve_shouldReturnEmptyList_whenCircuitBreakerOpen() {
        // Integration test note: in a full integration test we would configure
        // Resilience4j to force the circuit open and verify the fallback path
        // is invoked. In this unit test we call retrieveFallback() directly
        // to confirm it always returns an empty list regardless of cause.
        RuntimeException simulatedOpen = new RuntimeException("Circuit breaker is OPEN");

        List<KnowledgeBaseRetrievalResult> fallbackResult =
                ragService.retrieveFallback("any question", simulatedOpen);

        assertThat(fallbackResult).isEmpty();
    }

    @Test
    void extractChunkTexts_shouldFilterNulls() {
        RetrievalResultContent blankContent = mock(RetrievalResultContent.class);
        when(blankContent.text()).thenReturn("   ");

        KnowledgeBaseRetrievalResult nullContentResult  = mock(KnowledgeBaseRetrievalResult.class);
        KnowledgeBaseRetrievalResult blankContentResult = mock(KnowledgeBaseRetrievalResult.class);
        KnowledgeBaseRetrievalResult validResult        = mock(KnowledgeBaseRetrievalResult.class);
        RetrievalResultContent       validContent       = mock(RetrievalResultContent.class);

        when(nullContentResult.content()).thenReturn(null);
        when(blankContentResult.content()).thenReturn(blankContent);
        when(validContent.text()).thenReturn("Relevant information about the service.");
        when(validResult.content()).thenReturn(validContent);

        List<String> texts = ragService.extractChunkTexts(
                List.of(nullContentResult, blankContentResult, validResult));

        assertThat(texts).hasSize(1);
        assertThat(texts.get(0)).isEqualTo("Relevant information about the service.");
    }

    // ── Helpers ──────────────────────────────────────────────────────────────

    private KnowledgeBaseRetrievalResult buildResult(String text, double score) {
        return KnowledgeBaseRetrievalResult.builder()
                .content(RetrievalResultContent.builder().text(text).build())
                .score(score)
                .build();
    }
}
