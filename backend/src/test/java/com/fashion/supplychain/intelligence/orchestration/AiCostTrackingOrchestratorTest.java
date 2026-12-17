package com.fashion.supplychain.intelligence.orchestration;

import com.fashion.supplychain.common.UserContext;
import com.fashion.supplychain.intelligence.dto.IntelligenceInferenceResult;
import com.fashion.supplychain.intelligence.entity.AiCostTracking;
import com.fashion.supplychain.intelligence.mapper.AiCostTrackingMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verify;

/**
 * AI 成本记账空模型回归守护。
 *
 * <p>线上现象：{@code AiCostTrackingOrchestrator} 持续报
 * {@code Cannot invoke "Object.equals(Object)" because "<parameter1>" is null}。
 * 根因：失败/配额结果既没有 model 也没有 provider，{@code MODEL_PRICING} 是
 * {@code Map.of(...)} 不可变 Map，{@code getOrDefault(null, ...)} 会直接抛 NPE，
 * 于是成本记账整条路径静默失败。测试同时锁定：
 * <ul>
 *   <li>空 model/provider 归一成 {@code unknown}，不掉异常；</li>
 *   <li>缓存口径与总 token 仍正确落库（未知模型走默认单价）；</li>
 *   <li>已知模型保持配置单价。</li>
 * </ul>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("AiCostTrackingOrchestrator - 空模型不 NPE")
class AiCostTrackingOrchestratorTest {

    @Mock
    private AiCostTrackingMapper costTrackingMapper;

    @InjectMocks
    private AiCostTrackingOrchestrator orchestrator;

    @BeforeEach
    void setUp() {
        // 其他测试类可能残留 UserContext，先清理以保证无租户时归系统桶 tenant 0 的断言稳定
        UserContext.clear();
    }

    @AfterEach
    void tearDown() {
        UserContext.clear();
    }

    @Test
    @DisplayName("model 为 null 时 recordAsync 不抛异常，模型归一为 unknown 并走默认单价")
    void recordAsyncWithNullModelNormalizesToUnknown() {
        orchestrator.recordAsync(new AiCostTrackingOrchestrator.InferenceCost(
                null, null, 100, 50, 0, 0, 25, false, "quota exceeded"));

        ArgumentCaptor<AiCostTracking> captor = ArgumentCaptor.forClass(AiCostTracking.class);
        verify(costTrackingMapper).insert(captor.capture());
        AiCostTracking record = captor.getValue();

        assertThat(record.getModelName()).isEqualTo("unknown");
        assertThat(record.getScene()).isEqualTo("unknown");
        assertThat(record.getTenantId()).as("无 UserContext 时归到系统桶 tenant 0").isEqualTo(0L);
        assertThat(record.getTotalTokens()).isEqualTo(150);
        // 150 tokens * 0.00020 / 1000 = 0.00003
        assertThat(record.getEstimatedCostUsd()).isEqualByComparingTo("0.00003");
    }

    @Test
    @DisplayName("InferenceCost.of：model 缺失回退 provider，两者都缺失归 unknown")
    void inferenceCostOfFallsBackToProviderThenUnknown() {
        IntelligenceInferenceResult result = new IntelligenceInferenceResult();
        result.setProvider("legacy");
        result.setPromptTokens(12);
        result.setCompletionTokens(8);
        result.setLatencyMs(33);
        result.setSuccess(false);

        AiCostTrackingOrchestrator.InferenceCost fromProvider =
                AiCostTrackingOrchestrator.InferenceCost.of(result, "chat");
        assertThat(fromProvider.modelName()).isEqualTo("legacy");
        assertThat(fromProvider.promptTokens()).isEqualTo(12);
        assertThat(fromProvider.latencyMs()).isEqualTo(33);

        result.setProvider(null);
        AiCostTrackingOrchestrator.InferenceCost fallback =
                AiCostTrackingOrchestrator.InferenceCost.of(result, "chat");
        assertThat(fallback.modelName()).isEqualTo("unknown");

        result.setModel("   ");
        AiCostTrackingOrchestrator.InferenceCost blankModel =
                AiCostTrackingOrchestrator.InferenceCost.of(result, "chat");
        assertThat(blankModel.modelName()).isEqualTo("unknown");

        result.setProvider("direct");
        AiCostTrackingOrchestrator.InferenceCost blankModelWithProvider =
                AiCostTrackingOrchestrator.InferenceCost.of(result, "chat");
        assertThat(blankModelWithProvider.modelName()).isEqualTo("direct");
    }

    @Test
    @DisplayName("已知模型 deepseek-flash 保持配置单价")
    void knownModelKeepsConfiguredPrice() {
        orchestrator.recordAsync(new AiCostTrackingOrchestrator.InferenceCost(
                "deepseek-flash", "daily-brief", 600, 400, 0, 0, 10, true, null));

        ArgumentCaptor<AiCostTracking> captor = ArgumentCaptor.forClass(AiCostTracking.class);
        verify(costTrackingMapper).insert(captor.capture());
        AiCostTracking record = captor.getValue();

        assertThat(record.getModelName()).isEqualTo("deepseek-flash");
        assertThat(record.getTotalTokens()).isEqualTo(1000);
        // 1000 tokens * 0.00014 / 1000 = 0.00014
        assertThat(record.getEstimatedCostUsd()).isEqualByComparingTo(new BigDecimal("0.00014"));
    }
}
