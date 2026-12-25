package com.fashion.supplychain.production.orchestration;

import com.baomidou.mybatisplus.extension.conditions.query.LambdaQueryChainWrapper;
import com.fashion.supplychain.common.UserContext;
import com.fashion.supplychain.integration.sync.event.StockChangePublisher;
import com.fashion.supplychain.production.entity.ProductOutstock;
import com.fashion.supplychain.production.service.ProductOutstockService;
import com.fashion.supplychain.style.service.ProductSkuService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * D-931：出库单删除/冲销安全闸门。
 *
 * <p>背景：原 delete 只校验记录存在性 → 已冲销单再删会二次回补库存（库存凭空翻倍），
 * 已审核/已收款/已收货单被删则账实两空。本测试锁死这些闸门。
 */
@ExtendWith(MockitoExtension.class)
class ProductOutstockOrchestratorGuardTest {

    @Mock
    private ProductOutstockService productOutstockService;
    @Mock
    private ProductSkuService productSkuService;
    @Mock
    private StockChangePublisher stockChangePublisher;

    @InjectMocks
    private ProductOutstockOrchestrator orchestrator;

    @BeforeEach
    void setUp() {
        UserContext ctx = new UserContext();
        ctx.setTenantId(2L);
        ctx.setUserId("1");
        ctx.setUsername("tester");
        UserContext.set(ctx);
    }

    @AfterEach
    void tearDown() {
        UserContext.clear();
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private void stubCurrent(ProductOutstock current) {
        LambdaQueryChainWrapper<ProductOutstock> wrapper =
                (LambdaQueryChainWrapper<ProductOutstock>) mock(LambdaQueryChainWrapper.class);
        doReturn(wrapper).when(wrapper).eq(any(), any());
        when(wrapper.one()).thenReturn(current);
        when(productOutstockService.lambdaQuery()).thenReturn(wrapper);
    }

    private ProductOutstock outstock(String statusField, String statusValue) {
        ProductOutstock o = new ProductOutstock();
        o.setId("os-1");
        o.setTenantId(2L);
        o.setOutstockNo("OS20261225001");
        o.setOutstockQuantity(10);
        o.setStyleNo("ST001");
        o.setColor("白");
        o.setSize("M");
        o.setDeleteFlag(0);
        switch (statusField) {
            case "reversal" -> o.setReversalStatus(statusValue);
            case "approval" -> o.setApprovalStatus(statusValue);
            case "payment" -> o.setPaymentStatus(statusValue);
            case "receive" -> o.setReceiveStatus(statusValue);
            default -> { }
        }
        return o;
    }

    @Test
    @DisplayName("已冲销出库单禁止删除（防库存二次回补）")
    void deleteRejectsReversed() {
        stubCurrent(outstock("reversal", "REVERSED"));
        assertThatThrownBy(() -> orchestrator.delete("os-1"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("已冲销");
        verify(productOutstockService, never()).removeById(anyString());
        verify(productSkuService, never()).updateStock(anyString(), anyInt());
    }

    @Test
    @DisplayName("已审核出库单禁止删除")
    void deleteRejectsApproved() {
        stubCurrent(outstock("approval", "approved"));
        assertThatThrownBy(() -> orchestrator.delete("os-1"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("已审核");
        verify(productOutstockService, never()).removeById(anyString());
    }

    @Test
    @DisplayName("已收款出库单禁止删除")
    void deleteRejectsPaid() {
        stubCurrent(outstock("payment", "paid"));
        assertThatThrownBy(() -> orchestrator.delete("os-1"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("已收款");
        verify(productOutstockService, never()).removeById(anyString());
    }

    @Test
    @DisplayName("已收货出库单禁止删除")
    void deleteRejectsReceived() {
        stubCurrent(outstock("receive", "received"));
        assertThatThrownBy(() -> orchestrator.delete("os-1"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("已收货");
        verify(productOutstockService, never()).removeById(anyString());
    }

    @Test
    @DisplayName("草稿出库单（pending/unpaid）可删除并回补库存一次")
    void deleteAllowsDraft() {
        ProductOutstock draft = outstock("approval", "pending");
        draft.setPaymentStatus("unpaid");
        stubCurrent(draft);
        when(productOutstockService.removeById("os-1")).thenReturn(true);

        boolean ok = orchestrator.delete("os-1");

        assertThat(ok).isTrue();
        verify(productSkuService, times(1)).updateStock("ST001白M", 10);
        verify(productOutstockService, times(1)).removeById("os-1");
        // D-932：恢复库存后必须发 INBOUND 事件通知电商可售库存重算
        verify(stockChangePublisher, times(1)).publishAfterCommit(2L, "ST001白M", "INBOUND");
    }

    @Test
    @DisplayName("已收款出库单禁止直接冲销")
    void reverseRejectsPaid() {
        stubCurrent(outstock("payment", "paid"));
        assertThatThrownBy(() -> orchestrator.reverse("os-1", "test"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("已收款");
        verify(productSkuService, never()).updateStock(anyString(), anyInt());
    }
}
