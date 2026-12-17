package com.fashion.supplychain.intelligence.orchestration;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.fashion.supplychain.intelligence.dto.SelfHealingResponse.DiagnosisItem;
import com.fashion.supplychain.production.entity.ProductionOrder;
import com.fashion.supplychain.production.orchestration.ProductionOrderOrchestrator;
import com.fashion.supplychain.production.service.ProductionOrderService;
import com.fashion.supplychain.production.service.ScanRecordService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@code SelfHealingOrchestrator} 自愈修复回归守护。
 *
 * <p>事故背景：完工自愈直接调用带来源白名单的
 * {@code ProductionOrderOrchestrator.closeOrder(id, "self_healing", ...)}，
 * 而白名单只允许 myOrders / productionProgress → 每个完工订单都抛
 * {@code AccessDeniedException}，自愈永远修不动。修复后改走内部专用入口
 * {@code closeOrderForSelfHealing}，并且不再用单个大事务包住可容错的多订单循环
 * （避免 catch 后事务已被标记 rollback-only 导致已修项全部回滚）。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("SelfHealingOrchestrator - 自愈关单入口与失败处理")
class SelfHealingOrchestratorTest {

    @Mock
    private ProductionOrderService productionOrderService;

    @Mock
    private ScanRecordService scanRecordService;

    @Mock
    private ProductionOrderOrchestrator productionOrderOrchestrator;

    @InjectMocks
    private SelfHealingOrchestrator orchestrator;

    private ProductionOrder completedOrder() {
        ProductionOrder order = new ProductionOrder();
        order.setId("order-1");
        order.setOrderNo("PO-1");
        order.setOrderQuantity(100);
        order.setCompletedQuantity(100);
        return order;
    }

    @Test
    @DisplayName("完工订单走自愈专用入口，不调用外部来源白名单的 closeOrder")
    void statusRepairUsesSelfHealingEntryPoint() {
        ProductionOrder order = completedOrder();
        when(productionOrderService.list(any(QueryWrapper.class))).thenReturn(List.of(order));
        when(productionOrderOrchestrator.closeOrderForSelfHealing("order-1", "自愈修复-完工自动关单"))
                .thenReturn(order);

        DiagnosisItem item = ReflectionTestUtils.invokeMethod(
                orchestrator, "repairStatusConsistency", 2L);

        assertThat(item).isNotNull();
        assertThat(item.getResult()).isEqualTo("fixed");
        assertThat(item.getAffectedOrders()).isEqualTo(1);
        verify(productionOrderOrchestrator).closeOrderForSelfHealing("order-1", "自愈修复-完工自动关单");
        verify(productionOrderOrchestrator, never())
                .closeOrder(anyString(), anyString(), anyString(), anyBoolean());
    }

    @Test
    @DisplayName("关单条件不满足被跳过时结果必须为 warning 且不计入已修复")
    void skippedCloseIsNotCountedAsFixed() {
        ProductionOrder order = completedOrder();
        when(productionOrderService.list(any(QueryWrapper.class))).thenReturn(List.of(order));
        when(productionOrderOrchestrator.closeOrderForSelfHealing(anyString(), anyString()))
                .thenThrow(new IllegalStateException("订单未完成，无法关单"));

        DiagnosisItem item = ReflectionTestUtils.invokeMethod(
                orchestrator, "repairStatusConsistency", 2L);

        assertThat(item).isNotNull();
        assertThat(item.getResult()).isEqualTo("warning");
        assertThat(item.getAffectedOrders()).isZero();
        assertThat(item.getDescription()).contains("未满足关单条件");
    }

    @Test
    @DisplayName("repair 不得使用外层事务：否则单个关单异常会把事务标记 rollback-only 导致整体回滚")
    void repairIsNotWrappedInSingleTransaction() throws Exception {
        assertThat(SelfHealingOrchestrator.class.getMethod("repair")
                .isAnnotationPresent(Transactional.class)).isFalse();
    }

    @Test
    @DisplayName("进度诊断与 D-772 口径一致：入库反推下界低于进度（30/100×100% < 65%）不误报")
    void progressCheckDoesNotFlagLaggingWarehousingWhenProgressAhead() {
        ProductionOrder order = new ProductionOrder();
        order.setId("order-2");
        order.setOrderNo("PO-2");
        order.setOrderQuantity(165);
        order.setCompletedQuantity(33);
        order.setProductionProgress(65);
        when(productionOrderService.list(any(QueryWrapper.class))).thenReturn(List.of(order));

        DiagnosisItem item = ReflectionTestUtils.invokeMethod(
                orchestrator, "checkProgressConsistency", 2L);

        assertThat(item).isNotNull();
        assertThat(item.getResult()).isEqualTo("ok");
        assertThat(item.getAffectedOrders()).isZero();
    }

    @Test
    @DisplayName("进度诊断：completed=0 但工序已推进（D-772 明确说明属正常）不误报")
    void progressCheckSkipsZeroCompleted() {
        ProductionOrder order = new ProductionOrder();
        order.setId("order-3");
        order.setOrderNo("PO-3");
        order.setOrderQuantity(150);
        order.setCompletedQuantity(0);
        order.setProductionProgress(27);
        when(productionOrderService.list(any(QueryWrapper.class))).thenReturn(List.of(order));

        DiagnosisItem item = ReflectionTestUtils.invokeMethod(
                orchestrator, "checkProgressConsistency", 116L);

        assertThat(item).isNotNull();
        assertThat(item.getResult()).isEqualTo("ok");
    }

    @Test
    @DisplayName("进度诊断：入库反推下界明显高于当前进度时仍要报警")
    void progressCheckFlagsProgressBehindWarehousingLowerBound() {
        ProductionOrder order = new ProductionOrder();
        order.setId("order-4");
        order.setOrderNo("PO-4");
        order.setOrderQuantity(100);
        order.setCompletedQuantity(80);
        order.setProductionProgress(20);
        when(productionOrderService.list(any(QueryWrapper.class))).thenReturn(List.of(order));

        DiagnosisItem item = ReflectionTestUtils.invokeMethod(
                orchestrator, "checkProgressConsistency", 2L);

        assertThat(item).isNotNull();
        assertThat(item.getResult()).isEqualTo("warning");
        assertThat(item.getAffectedOrders()).isEqualTo(1);
    }
}
