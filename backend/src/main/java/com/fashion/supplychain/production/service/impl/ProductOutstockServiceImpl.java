package com.fashion.supplychain.production.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.fashion.supplychain.common.ParamUtils;
import com.fashion.supplychain.production.entity.ProductOutstock;
import com.fashion.supplychain.production.entity.ProductionOrder;
import com.fashion.supplychain.production.mapper.ProductOutstockMapper;
import com.fashion.supplychain.production.service.ProductOutstockService;
import com.fashion.supplychain.production.service.ProductWarehousingService;
import com.fashion.supplychain.production.service.ProductionOrderService;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.concurrent.ThreadLocalRandom;
import lombok.extern.slf4j.Slf4j;
import com.fashion.supplychain.style.service.ProductSkuService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

@Service
@Slf4j
public class ProductOutstockServiceImpl extends ServiceImpl<ProductOutstockMapper, ProductOutstock>
        implements ProductOutstockService {

    @Autowired
    private ProductionOrderService productionOrderService;

    @Autowired
    private ProductWarehousingService productWarehousingService;

    @Autowired
    private ProductSkuService productSkuService;

    @Override
    public IPage<ProductOutstock> queryPage(Map<String, Object> params) {
        Integer page = ParamUtils.getPage(params);
        Integer pageSize = ParamUtils.getPageSize(params);

        Page<ProductOutstock> pageInfo = new Page<>(page, pageSize);

        String outstockNo = (String) params.getOrDefault("outstockNo", "");
        String orderNo = (String) params.getOrDefault("orderNo", "");
        String styleNo = (String) params.getOrDefault("styleNo", "");
        String warehouse = (String) params.getOrDefault("warehouse", "");
        String outstockType = (String) params.getOrDefault("outstockType", "");

        Long tenantId = com.fashion.supplychain.common.UserContext.tenantId();
        LambdaQueryWrapper<ProductOutstock> wrapper = new LambdaQueryWrapper<ProductOutstock>()
                .eq(ProductOutstock::getDeleteFlag, 0)
                .eq(ProductOutstock::getTenantId, tenantId)
                .like(StringUtils.hasText(outstockNo), ProductOutstock::getOutstockNo, outstockNo)
                .like(StringUtils.hasText(orderNo), ProductOutstock::getOrderNo, orderNo)
                .like(StringUtils.hasText(styleNo), ProductOutstock::getStyleNo, styleNo)
                .eq(StringUtils.hasText(warehouse), ProductOutstock::getWarehouse, warehouse)
                .eq(StringUtils.hasText(outstockType), ProductOutstock::getOutstockType, outstockType)
                .orderByDesc(ProductOutstock::getCreateTime);

        return baseMapper.selectPage(pageInfo, wrapper);
    }

    @Override
    public int sumOutstockByOrderId(String orderId) {
        String oid = StringUtils.hasText(orderId) ? orderId.trim() : null;
        if (!StringUtils.hasText(oid)) {
            return 0;
        }
        try {
            Long tenantId = com.fashion.supplychain.common.UserContext.tenantId();
            java.util.List<ProductOutstock> list = this.list(new LambdaQueryWrapper<ProductOutstock>()
                    .eq(ProductOutstock::getOrderId, oid)
                    .eq(ProductOutstock::getTenantId, tenantId)
                    .eq(ProductOutstock::getDeleteFlag, 0)
                    // D-931：冲销后原记录不算已出库（否则可出库量不释放）；
                    // 冲销红字行、调拨出库（仓间挪货）均不占用订单可发给客户的额度。
                    .and(w -> w.isNull(ProductOutstock::getReversalStatus)
                            .or().ne(ProductOutstock::getReversalStatus, "REVERSED"))
                    .and(w -> w.isNull(ProductOutstock::getOutstockType)
                            .or().ne(ProductOutstock::getOutstockType, "transfer_out"))
                    .and(w -> w.isNull(ProductOutstock::getOutstockType)
                            .or().ne(ProductOutstock::getOutstockType, "reversal")));
            long sum = 0;
            if (list != null) {
                for (ProductOutstock o : list) {
                    if (o == null) {
                        continue;
                    }
                    int q = o.getOutstockQuantity() == null ? 0 : o.getOutstockQuantity();
                    if (q > 0) {
                        sum += q;
                    }
                }
            }
            return (int) Math.min(Integer.MAX_VALUE, Math.max(0, sum));
        } catch (Exception e) {
            log.warn("[出库统计] 查询出库数量失败: orderId={}", oid, e);
            return 0;
        }
    }

    @Override
    public boolean saveOutstockAndValidate(ProductOutstock outstock) {
        LocalDateTime now = LocalDateTime.now();

        if (outstock == null || !StringUtils.hasText(outstock.getOrderId())) {
            throw new IllegalArgumentException("订单ID不能为空");
        }
        String oid = outstock.getOrderId().trim();

        ProductionOrder order = productionOrderService.getById(oid);
        if (order == null || order.getDeleteFlag() == null || order.getDeleteFlag() != 0) {
            throw new NoSuchElementException("订单不存在");
        }

        int qty = outstock.getOutstockQuantity() == null ? 0 : outstock.getOutstockQuantity();
        if (qty <= 0) {
            throw new IllegalArgumentException("出库数量必须大于0");
        }

        int inboundQualified = productWarehousingService.sumQualifiedByOrderId(oid);
        int alreadyOut = sumOutstockByOrderId(oid);
        int available = Math.max(0, inboundQualified - alreadyOut);
        if (qty > available) {
            throw new IllegalStateException("可用库存不足");
        }

        if (!StringUtils.hasText(outstock.getOrderNo())) {
            outstock.setOrderNo(order.getOrderNo());
        }
        if (!StringUtils.hasText(outstock.getStyleId())) {
            outstock.setStyleId(order.getStyleId());
        }
        if (!StringUtils.hasText(outstock.getStyleNo())) {
            outstock.setStyleNo(order.getStyleNo());
        }
        if (!StringUtils.hasText(outstock.getStyleName())) {
            outstock.setStyleName(order.getStyleName());
        }
        if (!StringUtils.hasText(outstock.getOutstockNo())) {
            outstock.setOutstockNo(buildOutstockNo(now));
        }
        if (!StringUtils.hasText(outstock.getOutstockType())) {
            outstock.setOutstockType("shipment");
        }

        outstock.setCreateTime(now);
        outstock.setUpdateTime(now);
        outstock.setDeleteFlag(0);

        boolean saved = this.save(outstock);
        if (saved) {
            try {
                // D-931：优先用调用方传入的 sku_code；缺省才按「款号+颜色+尺码」直拼
                String skuCode = outstock.getSkuCode();
                if (!StringUtils.hasText(skuCode)) {
                    String styleNo = outstock.getStyleNo();
                    String color = outstock.getColor();
                    String size = outstock.getSize();
                    if (StringUtils.hasText(styleNo) && StringUtils.hasText(color) && StringUtils.hasText(size)) {
                        skuCode = styleNo.trim() + color.trim() + size.trim();
                        outstock.setSkuCode(skuCode);
                        this.updateById(outstock);
                    }
                }
                if (StringUtils.hasText(skuCode)) {
                    productSkuService.updateStock(skuCode.trim(), -qty);
                } else {
                    log.warn("[出库] 出库记录缺少商品编码与color/size，跳过SKU库存扣减: id={}, styleNo={}, color={}, size={}",
                            outstock.getId(), outstock.getStyleNo(), outstock.getColor(), outstock.getSize());
                }
            } catch (Exception e) {
                log.error("Failed to decrement stock for outstock: id={}, error={}", outstock.getId(), e.getMessage());
                throw new RuntimeException("库存扣减失败", e);
            }
        }
        return saved;
    }

    @Override
    public boolean softDeleteByOrderId(String orderId) {
        if (!StringUtils.hasText(orderId)) {
            return false;
        }
        Long tenantId = com.fashion.supplychain.common.UserContext.tenantId();
        java.util.List<ProductOutstock> outstocks = this.list(new LambdaQueryWrapper<ProductOutstock>()
                .eq(ProductOutstock::getOrderId, orderId.trim())
                .eq(ProductOutstock::getTenantId, tenantId)
                .eq(ProductOutstock::getDeleteFlag, 0));
        if (outstocks == null || outstocks.isEmpty()) {
            return true;
        }
        for (ProductOutstock o : outstocks) {
            int qty = o.getOutstockQuantity() != null ? o.getOutstockQuantity() : 0;
            if (qty > 0) {
                // D-931：优先 sku_code（color/size 为空的补录单也能回补）
                String skuCode = o.getSkuCode();
                if (!StringUtils.hasText(skuCode)) {
                    String styleNo = o.getStyleNo();
                    String color = o.getColor();
                    String size = o.getSize();
                    if (StringUtils.hasText(styleNo) && StringUtils.hasText(color) && StringUtils.hasText(size)) {
                        skuCode = styleNo.trim() + color.trim() + size.trim();
                    }
                }
                if (StringUtils.hasText(skuCode)) {
                    try {
                        productSkuService.updateStock(skuCode.trim(), qty);
                    } catch (Exception e) {
                        log.warn("[softDeleteByOrderId] SKU库存恢复失败: skuCode={}, qty={}, error={}", skuCode, qty, e.getMessage());
                    }
                }
            }
        }
        // D-363d：逻辑删除空操作修复——实体 update 的 SET 不含 delete_flag，必须 setSql 显式落列
        return this.update(new LambdaUpdateWrapper<ProductOutstock>()
                .eq(ProductOutstock::getOrderId, orderId.trim())
                .eq(ProductOutstock::getTenantId, tenantId)
                .eq(ProductOutstock::getDeleteFlag, 0)
                .setSql("delete_flag = 1, update_time = NOW()"));
    }

    private String buildOutstockNo(LocalDateTime now) {
        String ts = now.format(DateTimeFormatter.ofPattern("yyyyMMddHHmmss"));
        int rand = (int) (ThreadLocalRandom.current().nextDouble() * 900) + 100;
        return "OS" + ts + rand;
    }

    @Override
    public int atomicAddPaidAmount(String id, BigDecimal delta, Long tenantId) {
        return baseMapper.atomicAddPaidAmount(id, delta, tenantId);
    }
}
