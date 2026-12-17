package com.fashion.supplychain.production.orchestration;

import com.fashion.supplychain.common.UserContext;
import com.fashion.supplychain.production.entity.ProductionOrder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 关单来源校验回归守护：self_healing 只能由内部专用入口使用，
 * 外部 closeOrder(...) 仍只接受 myOrders / productionProgress。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("ProductionOrderOrchestrator - 关单来源白名单")
class ProductionOrderOrchestratorCloseSourceTest {

    @Mock
    private ProductionOrderQueryOrchestrator productionOrderQueryService;

    @Mock
    private ProductionOrderFinanceOrchestrator financeOrchestrationService;

    private ProductionOrderOrchestrator orchestrator;

    @BeforeEach
    void setUp() {
        orchestrator = new ProductionOrderOrchestrator();
        ReflectionTestUtils.setField(orchestrator, "productionOrderQueryService", productionOrderQueryService);
        ReflectionTestUtils.setField(orchestrator, "financeOrchestrationService", financeOrchestrationService);
        UserContext ctx = new UserContext();
        ctx.setTenantId(2L);
        UserContext.set(ctx);
    }

    @AfterEach
    void tearDown() {
        UserContext.clear();
    }

    @Test
    @DisplayName("外部 closeOrder 传 self_healing 仍被拒绝，不触碰财务关单")
    void externalCloseRejectsSelfHealingSource() {
        when(productionOrderQueryService.getDetailById("order-1")).thenReturn(null);

        assertThatThrownBy(() -> orchestrator.closeOrder("order-1", "self_healing", "自愈修复", false))
                .isInstanceOf(AccessDeniedException.class)
                .hasMessageContaining("我的订单或工序跟进");

        verifyNoInteractions(financeOrchestrationService);
    }

    @Test
    @DisplayName("内部 closeOrderForSelfHealing 允许执行关单")
    void selfHealingEntryIsAllowed() {
        when(productionOrderQueryService.getDetailById("order-1")).thenReturn(null);
        when(financeOrchestrationService.closeOrder("order-1", false)).thenReturn(null);

        ProductionOrder result = orchestrator.closeOrderForSelfHealing("order-1", "自愈修复-完工自动关单");

        assertThat(result).isNull();
        verify(financeOrchestrationService).closeOrder("order-1", false);
    }
}
