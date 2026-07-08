package com.sudiptapaul.bedrock.service;

import com.sudiptapaul.bedrock.model.GuardrailResult;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;
import software.amazon.awssdk.services.bedrockruntime.BedrockRuntimeClient;
import software.amazon.awssdk.services.bedrockruntime.model.ApplyGuardrailRequest;
import software.amazon.awssdk.services.bedrockruntime.model.ApplyGuardrailResponse;
import software.amazon.awssdk.services.bedrockruntime.model.GuardrailAction;
import software.amazon.awssdk.services.bedrockruntime.model.GuardrailAssessment;
import software.amazon.awssdk.services.bedrockruntime.model.GuardrailOutputContent;
import software.amazon.awssdk.services.bedrockruntime.model.GuardrailSensitiveInformationPolicyAssessment;

import java.util.Collections;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class GuardrailServiceTest {

    @Mock
    BedrockRuntimeClient bedrockRuntimeClient;

    @InjectMocks
    GuardrailService guardrailService;

    @BeforeEach
    void setUp() {
        ReflectionTestUtils.setField(guardrailService, "guardrailId",     "test-guardrail-id");
        ReflectionTestUtils.setField(guardrailService, "guardrailVersion", "1");
    }

    @Test
    void checkInput_shouldReturnBlocked_whenPIIDetected() {
        GuardrailSensitiveInformationPolicyAssessment sensitivePolicy =
                mock(GuardrailSensitiveInformationPolicyAssessment.class);
        when(sensitivePolicy.hasPiiEntities()).thenReturn(true);
        // hasPiiEntities() short-circuits the OR — hasRegexes() is never evaluated, so not stubbed
        when(sensitivePolicy.piiEntities()).thenReturn(Collections.emptyList());

        GuardrailAssessment assessment = mock(GuardrailAssessment.class);
        when(assessment.topicPolicy()).thenReturn(null);
        when(assessment.contentPolicy()).thenReturn(null);
        when(assessment.wordPolicy()).thenReturn(null);
        when(assessment.sensitiveInformationPolicy()).thenReturn(sensitivePolicy);

        GuardrailOutputContent output = mock(GuardrailOutputContent.class);
        when(output.text()).thenReturn("my email is [PII]");

        ApplyGuardrailResponse response = mock(ApplyGuardrailResponse.class);
        when(response.action()).thenReturn(GuardrailAction.GUARDRAIL_INTERVENED);
        when(response.assessments()).thenReturn(List.of(assessment));
        when(response.hasOutputs()).thenReturn(true);
        when(response.outputs()).thenReturn(List.of(output));

        when(bedrockRuntimeClient.applyGuardrail(any(ApplyGuardrailRequest.class))).thenReturn(response);

        GuardrailResult result = guardrailService.checkInput("my email is test@example.com");

        assertThat(result.isBlocked()).isTrue();
        assertThat(result.getTriggerType()).isEqualTo("PII");
    }

    @Test
    void checkInput_shouldReturnUnblocked_whenClean() {
        ApplyGuardrailResponse response = mock(ApplyGuardrailResponse.class);
        when(response.action()).thenReturn(GuardrailAction.NONE);
        when(bedrockRuntimeClient.applyGuardrail(any(ApplyGuardrailRequest.class))).thenReturn(response);

        String originalInput = "What channels are in the sports package?";
        GuardrailResult result = guardrailService.checkInput(originalInput);

        assertThat(result.isBlocked()).isFalse();
        assertThat(result.getMaskedText()).isEqualTo(originalInput);
    }
}
