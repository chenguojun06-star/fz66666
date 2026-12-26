package com.fashion.supplychain.style.service.impl;

import com.fashion.supplychain.common.UserContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fashion.supplychain.production.mapper.ProductionOrderMapper;
import com.fashion.supplychain.style.entity.ProductSku;
import com.fashion.supplychain.style.entity.StyleInfo;
import com.fashion.supplychain.style.mapper.ProductSkuMapper;
import com.fashion.supplychain.style.mapper.StyleInfoMapper;
import java.math.BigDecimal;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * D-939：款式 SKU 编辑不得覆盖库存的回归测试。
 *
 * <p>生产事故（2026-10-23 21:30:13）：18 个 SKU 的库存被批量刷回「合格入库」，
 * 已扣的 422 件出库全部丢失。除旧版重算只算入账外，batchUpdateSkus 直接用表单
 * 自带的 stockQuantity 覆盖数据库库存，是随时会再次发作的活漏洞。
 */
@ExtendWith(MockitoExtension.class)
class ProductSkuServiceImplStockGuardTest {

    @Mock
    private ProductSkuMapper productSkuMapper;
    @Mock
    private StyleInfoMapper styleInfoMapper;
    @Mock
    private ProductionOrderMapper productionOrderMapper;
    @Mock
    private ObjectMapper objectMapper;

    @InjectMocks
    private ProductSkuServiceImpl service;

    @BeforeEach
    void setUp() {
        // 全量测试同 JVM 下其它用例可能遗留 UserContext ThreadLocal，不清会导致 tenantId 校验跳过本用例
        UserContext.clear();
        ReflectionTestUtils.setField(service, "baseMapper", productSkuMapper);
    }

    @AfterEach
    void tearDown() {
        UserContext.clear();
    }

    @Test
    @DisplayName("编辑颜色/尺码/价格时，即使表单带回旧库存，也绝不覆盖数据库真实库存")
    void batchUpdateSkusMustNotOverwriteStock() {
        StyleInfo style = new StyleInfo();
        style.setId(1L);
        style.setStyleNo("ST001");
        style.setSizeColorConfig(null);
        when(styleInfoMapper.selectById(1L)).thenReturn(style);

        ProductSku dbSku = new ProductSku();
        dbSku.setId(10L);
        dbSku.setStyleId(1L);
        dbSku.setSkuCode("ST001白M");
        dbSku.setStockQuantity(28); // 已扣 2 件出库后的真实库存
        when(service.listByIds(any())).thenReturn(Collections.singletonList(dbSku));

        ProductSku form = new ProductSku();
        form.setId(10L);
        form.setSkuCode("ST001白M");
        form.setColor("白");
        form.setSize("M");
        form.setStockQuantity(30); // 表单加载的旧值
        form.setSalesPrice(new BigDecimal("99.00"));

        ProductSkuServiceImpl spyService = spy(service);
        doReturn(true).when(spyService).updateBatchById(anyList());
        spyService.batchUpdateSkus(1L, Collections.singletonList(form));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ProductSku>> captor = ArgumentCaptor.forClass(List.class);
        verify(spyService).updateBatchById(captor.capture());
        ProductSku saved = captor.getValue().get(0);
        assertEquals(28, saved.getStockQuantity(), "SKU 编辑绝不能把已扣的出库库存刷回去");
        assertEquals(new BigDecimal("99.00"), saved.getSalesPrice(), "价格等其他字段照常保存");
    }
}
