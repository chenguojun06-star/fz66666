package com.fashion.supplychain.production.orchestration;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.fashion.supplychain.common.UserContext;
import com.fashion.supplychain.integration.ecommerce.entity.EcommerceOrder;
import com.fashion.supplychain.integration.ecommerce.entity.EcUniversalStock;
import com.fashion.supplychain.integration.ecommerce.service.EcommerceOrderService;
import com.fashion.supplychain.integration.ecommerce.orchestration.EcUniversalStockOrchestrator;
import com.fashion.supplychain.production.entity.ProductionOrder;
import com.fashion.supplychain.production.service.ProductionOrderService;
import com.fashion.supplychain.style.entity.ProductSku;
import com.fashion.supplychain.style.entity.StyleInfo;
import com.fashion.supplychain.style.entity.StyleProcess;
import com.fashion.supplychain.style.helper.StyleLogHelper;
import com.fashion.supplychain.style.orchestration.StyleAttachmentOrchestrator;
import com.fashion.supplychain.style.service.ProductSkuService;
import com.fashion.supplychain.style.service.StyleInfoService;
import com.fashion.supplychain.style.service.StyleProcessService;
import com.fashion.supplychain.template.orchestration.TemplateLibraryOrchestrator;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 下单管理编排器
 * 负责款式推送到下单管理的跨域业务逻辑
 */
@Slf4j
@Service
public class OrderManagementOrchestrator {

    @Autowired
    private StyleInfoService styleInfoService;

    @Autowired(required = false)
    private com.fashion.supplychain.style.helper.MerchandiserSyncHelper merchandiserSyncHelper;

    @Autowired
    private StyleProcessService styleProcessService;

    @Autowired
    private StyleAttachmentOrchestrator styleAttachmentOrchestrator;

    @Autowired
    private TemplateLibraryOrchestrator templateLibraryOrchestrator;

    @Autowired
    private ProductionOrderService productionOrderService;

    @Autowired(required = false)
    private ProductSkuService productSkuService;

    @Autowired(required = false)
    private EcUniversalStockOrchestrator ecUniversalStockService;

    @Autowired(required = false)
    private EcommerceOrderService ecommerceOrderService;

    @Autowired
    private StyleLogHelper styleLogHelper;

    /**
     * 自注入代理：createFromStyle → persistPushState 必须经代理调用，
     * this. 直调会绕过 @Transactional 切面（P1 自调用失效修复）
     */
    @Autowired
    @Lazy
    private OrderManagementOrchestrator self;

    /**
     * 从样衣开发推送到下单管理
     * 只更新款式状态为"可下单"，不会直接创建大货订单
     *
     * @param styleId     款式ID
     * @param targetTypes 推送目标类型列表
     * @return 推送结果
     */
    public Map<String, Object> createFromStyle(Long styleId, List<String> targetTypes, String remark) {
        if (styleId == null) {
            throw new IllegalArgumentException("缺少styleId");
        }

        // ====== 阶段1：核心推送逻辑（独立事务） ======
        // 只做款式状态更新，不掺杂任何可能抛异常的同步逻辑，确保推送主流程稳定提交
        // 经 self 代理调用使 @Transactional 生效（this. 直调绕过切面）
        StyleInfo style = self.persistPushState(styleId, targetTypes);

        // ====== 阶段1.5：推送备注落库 ======
        // 前端弹窗的备注原先传了但被直接丢弃；写入款式操作日志（备注时间线可见，不阻塞主流程）
        if (StringUtils.hasText(remark)) {
            styleLogHelper.saveLog(styleId, "PUSH_ORDER", "推送下单管理", remark.trim());
        }

        // ====== 阶段2：非事务同步（推送成功后再做，失败不影响主流程） ======
        // 背景：flowPatternToDataCenter 带有 @Transactional，如果在主事务内调用，
        // 子事务抛异常会把主事务标记为 rollback-only，导致推送也被回滚（幽灵 ERROR）。
        // 改为推送事务提交后再执行同步，彻底隔离。
        java.util.List<String> syncWarnings = new java.util.ArrayList<>();
        if (targetTypes != null && !targetTypes.isEmpty()) {
            try {
                syncToTemplateLibrary(style, targetTypes, syncWarnings);
            } catch (Exception e) {
                syncWarnings.add("单价维护同步异常: " + e.getMessage());
                log.warn("推送到下单管理时同步单价维护异常（不影响推送）: styleId={}, error={}",
                        styleId, e.getMessage());
            }
            try {
                syncToDataCenter(style, styleId, targetTypes, syncWarnings);
            } catch (Exception e) {
                syncWarnings.add("资料中心同步异常: " + e.getMessage());
                log.warn("推送到下单管理时同步资料中心异常（不影响推送）: styleId={}, error={}",
                        styleId, e.getMessage());
            }
        }

        // 返回成功数据
        Map<String, Object> data = new HashMap<>();
        data.put("styleId", styleId);
        data.put("styleNo", style.getStyleNo());
        data.put("status", "ready_for_order");
        data.put("message", "已推送到下单管理，请在下单管理页面创建订单");
        // 同步警告（资料中心/模板库同步失败时透传给前端，但不影响推送主流程）
        if (!syncWarnings.isEmpty()) {
            data.put("syncWarnings", syncWarnings);
        }
        // 返回客户信息（用于下单时带入）
        if (style.getCustomerId() != null) {
            data.put("salesChannel", style.getSalesChannel());
            data.put("customerId", style.getCustomerId());
            data.put("customerName", style.getCustomerName());
            data.put("customerContact", style.getCustomerContact());
            data.put("customerPhone", style.getCustomerPhone());
            data.put("customerAddress", style.getCustomerAddress());
        }
        return data;
    }

    /**
     * 核心推送逻辑：更新款式状态为"可下单"，标记已推送。
     * 独立事务，与后续同步逻辑隔离，确保推送本身一定能成功提交。
     */
    @Transactional(rollbackFor = Exception.class)
    public StyleInfo persistPushState(Long styleId, List<String> targetTypes) {
        // P0铁律4：getById 增补 tenantId 过滤，防止跨租户访问款式
        Long currentTenantId = com.fashion.supplychain.common.tenant.TenantAssert.requireTenantId();
        StyleInfo style = styleInfoService.lambdaQuery()
                .eq(StyleInfo::getId, styleId)
                .eq(StyleInfo::getTenantId, currentTenantId)
                .one();
        if (style == null) {
            throw new IllegalArgumentException("款号不存在");
        }

        // 已推送过则禁止重复推送
        if (Integer.valueOf(1).equals(style.getPushedToOrder())) {
            throw new IllegalStateException("该款已推送到下单管理，无需重复推送");
        }

        // 样衣未完成禁止推送：下单管理列表按 sampleStatus=COMPLETED 过滤、建单接口同样校验，
        // 未完成就推送会出现"已推送但列表不可见、建单被拒"的半卡死态（与前端按钮条件对齐）
        if (!"COMPLETED".equalsIgnoreCase(String.valueOf(style.getSampleStatus() == null ? "" : style.getSampleStatus()))) {
            throw new IllegalStateException("样衣尚未完成开发，请先在样衣详情标记「开发完成」后再推送");
        }
        // 已报废/停用款式禁止推送（报废与推送状态机互不感知会产生可见不可用条目）
        String styleStatus = style.getStatus() == null ? "" : style.getStatus().trim().toUpperCase();
        if ("SCRAPPED".equals(styleStatus)) {
            throw new IllegalStateException("该款已报废，无法推送到下单管理");
        }

        // 检查是否有工序单价配置
        List<StyleProcess> processList = styleProcessService.listByStyleId(styleId);
        if (processList == null || processList.isEmpty()) {
            log.warn("样衣无工序单价数据，但仍允许推送: styleId={}", styleId);
        }

        // 单次 update 原子写入全部推送字段：原先两次 updateById 分开提交，
        // 第二次失败会产生 progressNode=样衣完成但 pushedToOrder=0 的不一致中间态
        String currentProgressNode = style.getProgressNode();
        if (!"样衣完成".equals(currentProgressNode)) {
            style.setProgressNode("样衣完成");
            log.info("更新款式状态为可下单: styleId={}, styleNo={}, 原状态={}",
                    styleId, style.getStyleNo(), currentProgressNode);
        }

        String currentUser = UserContext.username();
        style.setPushedToOrder(1);
        style.setPushedToOrderTime(LocalDateTime.now());
        style.setPushedByName(StringUtils.hasText(currentUser) ? currentUser.trim() : null);
        if (StringUtils.hasText(currentUser) && !StringUtils.hasText(style.getOrderType())) {
            style.setOrderType(currentUser.trim());
            if (merchandiserSyncHelper != null) {
                style.setMerchandiserId(merchandiserSyncHelper.resolveUserIdByName(
                        style.getTenantId(), currentUser.trim()));
            }
        }
        styleInfoService.updateById(style);
        return style;
    }

    private void syncToTemplateLibrary(StyleInfo style, List<String> targetTypes, java.util.List<String> warnings) {
        try {
            if (StringUtils.hasText(style.getStyleNo())) {
                List<String> templateTypes = new ArrayList<>();
                if (targetTypes.contains("bom")) {
                    templateTypes.add("bom");
                }
                if (targetTypes.contains("size") || targetTypes.contains("pattern")) {
                    templateTypes.add("size");
                }
                if (targetTypes.contains("process") || targetTypes.contains("sizePrice")) {
                    templateTypes.add("process");
                }
                if (targetTypes.contains("process_price")) {
                    templateTypes.add("process_price");
                }
                if (targetTypes.contains("progress")) {
                    templateTypes.add("progress");
                }

                if (!templateTypes.isEmpty()) {
                    Map<String, Object> body = new HashMap<>();
                    body.put("sourceStyleNo", style.getStyleNo());
                    body.put("templateTypes", templateTypes);
                    templateLibraryOrchestrator.createFromStyle(body);
                    log.info("推送到下单管理时同步单价维护成功: styleId={}, styleNo={}, types={}",
                            style.getId(), style.getStyleNo(), templateTypes);
                }
            }
        } catch (Exception e) {
            String msg = "单价维护同步失败: " + e.getMessage();
            warnings.add(msg);
            log.warn("推送到下单管理时同步单价维护失败，但不影响推送操作: styleId={}, error={}",
                    style.getId(), e.getMessage());
        }
    }

    private void syncToDataCenter(StyleInfo style, Long styleId, List<String> targetTypes, java.util.List<String> warnings) {
        try {
            if (targetTypes.contains("pattern")) {
                styleAttachmentOrchestrator.flowPatternToDataCenter(String.valueOf(styleId));
            }
        } catch (Exception e) {
            String msg = "资料中心同步失败: " + e.getMessage();
            warnings.add(msg);
            log.warn("推送到下单管理时同步资料中心失败，但不影响推送操作: styleId={}, error={}",
                    styleId, e.getMessage());
        }
    }

    /**
     * 根据款式ID查询在途生产数量（按颜色x尺码分组）
     * 在途 = orderQuantity - completedQuantity，状态为非终态（未完成/未关单/未取消/未归档）
     *
     * @param styleId 款式ID
     * @return Map 结构: { matrix: { "颜色": { "尺码": 数量 } }, colors: ["颜色"], sizes: ["尺码"], totalInProduction: 总数 }
     */
    public Map<String, Object> getStyleInProductionQuantities(String styleId) {
        Map<String, Object> result = new HashMap<>();
        if (styleId == null || styleId.trim().isEmpty()) {
            result.put("matrix", new HashMap<String, Map<String, Integer>>());
            result.put("totalInProduction", 0);
            return result;
        }

        // 在途状态：pending待生产, production生产中, delayed已逾期, paused已暂停, returned已退回, scrapped待报废(不完全是在途，但为了防重复下单暂不算入)
        Set<String> inProgressStatuses = new HashSet<>();
        inProgressStatuses.add("pending");
        inProgressStatuses.add("production");
        inProgressStatuses.add("delayed");
        inProgressStatuses.add("paused");
        inProgressStatuses.add("returned");

        try {
            Long tid = UserContext.tenantId();
            QueryWrapper<ProductionOrder> query = new QueryWrapper<>();
            query.eq("style_id", styleId);
            query.in("status", inProgressStatuses);
            query.eq("delete_flag", 0);
            query.eq("tenant_id", tid);
            query.isNotNull("color");
            query.isNotNull("size");
            List<ProductionOrder> orders = productionOrderService.list(query);

            // 按 color + size 分组汇总（orderQuantity - completedQuantity）
            Map<String, Map<String, Integer>> matrix = new HashMap<>();
            Set<String> colors = new java.util.LinkedHashSet<>();
            Set<String> sizes = new java.util.LinkedHashSet<>();
            int total = 0;

            for (ProductionOrder order : orders) {
                String color = (order.getColor() == null) ? "" : order.getColor().trim();
                String size = (order.getSize() == null) ? "" : order.getSize().trim();
                if (color.isEmpty() || size.isEmpty()) continue;

                Integer orderQty = order.getOrderQuantity();
                Integer completedQty = order.getCompletedQuantity();
                int remaining = (orderQty == null ? 0 : orderQty) - (completedQty == null ? 0 : completedQty);
                if (remaining <= 0) continue;

                colors.add(color);
                sizes.add(size);

                matrix.computeIfAbsent(color, k -> new HashMap<>())
                      .merge(size, remaining, Integer::sum);
                total += remaining;
            }

            result.put("matrix", matrix);
            result.put("colors", new ArrayList<>(colors));
            result.put("sizes", new ArrayList<>(sizes));
            result.put("totalInProduction", total);
            result.put("orderCount", orders.size());
            log.info("[OrderManagement] 在途数量查询: styleId={}, tenantId={}, 匹配订单数={}, 在途总数={}",
                    styleId, tid, orders.size(), total);
        } catch (Exception e) {
            log.warn("[OrderManagement] 在途数量查询异常: styleId={}, {}", styleId, e.getMessage());
            result.put("matrix", new HashMap<String, Map<String, Integer>>());
            result.put("totalInProduction", 0);
            result.put("orderCount", 0);
        }
        return result;
    }

    /**
     * 综合查询：在途生产 + 库存 + 销售欠数（按颜色x尺码分组）
     * 用于下单时全面展示款式状态，避免超量或漏订
     *
     * @param styleId 款式ID
     * @return Map 结构: {
     *   matrix: { "颜色": { "尺码": { inProduction: N, stock: N, pendingSales: N } } },
     *   summary: { totalInProduction, totalStock, totalPendingSales },
     *   colors: ["颜色"], sizes: ["尺码"]
     * }
     */
    public Map<String, Object> getStyleFullAvailability(String styleId) {
        Map<String, Object> result = new HashMap<>();
        if (styleId == null || styleId.trim().isEmpty()) {
            result.put("matrix", new HashMap<>());
            result.put("summary", buildEmptySummary());
            return result;
        }

        Long tid = UserContext.tenantId();
        AvailabilityContext ctx = new AvailabilityContext();

        // 1. 在途生产数量（复用已有逻辑）
        mergeInProductionData(ctx, styleId);
        // 2. SKU库存（ProductSku.stockQuantity）
        mergeSkuStock(ctx, styleId, tid);
        // 3. 电商库存（EcUniversalStock.availableStock + pendingOrders）
        mergeEcUniversalStock(ctx, styleId, tid);
        // 4. 电商订单欠数（EcommerceOrder.status=1待发货，未关联生产订单的）
        mergeEcommercePendingOrders(ctx, tid, styleId);

        result.put("matrix", ctx.matrix);
        result.put("colors", new ArrayList<>(ctx.colors));
        result.put("sizes", new ArrayList<>(ctx.sizes));
        result.put("summary", buildSummary(ctx.totalInProd, ctx.totalStock, ctx.totalPending));
        log.info("[OrderManagement] 综合查询完成: styleId={}, 在途={}, 库存={}, 欠数={}, 颜色={}, 尺码={}",
                styleId, ctx.totalInProd, ctx.totalStock, ctx.totalPending, ctx.colors.size(), ctx.sizes.size());
        return result;
    }

    private void mergeInProductionData(AvailabilityContext ctx, String styleId) {
        Map<String, Object> inProdData = getStyleInProductionQuantities(styleId);
        @SuppressWarnings("unchecked")
        Map<String, Map<String, Integer>> inProdMatrix = (Map<String, Map<String, Integer>>) inProdData.getOrDefault("matrix", new HashMap<>());
        for (Map.Entry<String, Map<String, Integer>> colorEntry : inProdMatrix.entrySet()) {
            String color = normalizeKey(colorEntry.getKey());
            ctx.colors.add(color);
            for (Map.Entry<String, Integer> sizeEntry : colorEntry.getValue().entrySet()) {
                String size = normalizeKey(sizeEntry.getKey());
                ctx.sizes.add(size);
                int qty = sizeEntry.getValue();
                Map<String, Map<String, Integer>> colorMap = ctx.matrix.computeIfAbsent(color, k -> new HashMap<>());
                Map<String, Integer> sizeMap = colorMap.computeIfAbsent(size, k -> new HashMap<>());
                sizeMap.merge("inProduction", Integer.valueOf(qty), Integer::sum);
                ctx.totalInProd += qty;
            }
        }
    }

    private void mergeSkuStock(AvailabilityContext ctx, String styleId, Long tid) {
        if (productSkuService == null) return;
        try {
            List<ProductSku> skus = productSkuService.list(new LambdaQueryWrapper<ProductSku>()
                    .eq(ProductSku::getStyleId, Long.parseLong(styleId))
                    .eq(ProductSku::getTenantId, tid)
                    .gt(ProductSku::getStockQuantity, 0));
            for (ProductSku sku : skus) {
                String color = normalizeKey(sku.getColor());
                String size = normalizeKey(sku.getSize());
                if (color.isEmpty() || size.isEmpty()) continue;
                ctx.colors.add(color);
                ctx.sizes.add(size);
                int qty = sku.getStockQuantity() != null ? sku.getStockQuantity() : 0;
                Map<String, Map<String, Integer>> colorMap = ctx.matrix.computeIfAbsent(color, k -> new HashMap<>());
                Map<String, Integer> sizeMap = colorMap.computeIfAbsent(size, k -> new HashMap<>());
                sizeMap.merge("stock", Integer.valueOf(qty), Integer::sum);
                ctx.totalStock += qty;
            }
        } catch (Exception e) {
            log.warn("[OrderManagement] SKU库存查询异常: styleId={}, {}", styleId, e.getMessage());
        }
    }

    private void mergeEcUniversalStock(AvailabilityContext ctx, String styleId, Long tid) {
        if (ecUniversalStockService == null) return;
        try {
            List<EcUniversalStock> ecStocks = ecUniversalStockService.list(new LambdaQueryWrapper<EcUniversalStock>()
                    .eq(EcUniversalStock::getStyleId, Long.parseLong(styleId))
                    .eq(EcUniversalStock::getTenantId, tid));
            if (ecStocks.isEmpty() || productSkuService == null) return;

            List<Long> skuIds = ecStocks.stream()
                    .map(EcUniversalStock::getSkuId)
                    .filter(Objects::nonNull)
                    .distinct()
                    .collect(Collectors.toList());
            Map<Long, ProductSku> skuMap = productSkuService.listByIds(skuIds).stream()
                    .collect(Collectors.toMap(ProductSku::getId, s -> s));

            for (EcUniversalStock ec : ecStocks) {
                if (ec.getSkuId() == null) continue;
                ProductSku sku = skuMap.get(ec.getSkuId());
                if (sku == null) continue;
                String color = normalizeKey(sku.getColor());
                String size = normalizeKey(sku.getSize());
                if (color.isEmpty() || size.isEmpty()) continue;
                ctx.colors.add(color);
                ctx.sizes.add(size);
                Integer avail = ec.getAvailableStock() != null ? ec.getAvailableStock() : Integer.valueOf(0);
                Integer pending = ec.getPendingOrders() != null ? ec.getPendingOrders() : Integer.valueOf(0);
                Map<String, Integer> sizeMap = ctx.matrix.computeIfAbsent(color, k -> new HashMap<>())
                      .computeIfAbsent(size, k -> new HashMap<>());
                sizeMap.merge("ecAvailable", avail, Integer::sum);
                sizeMap.merge("pendingSales", pending, Integer::sum);
                ctx.totalPending += pending;
            }
        } catch (Exception e) {
            log.warn("[OrderManagement] 电商库存查询异常: styleId={}, {}", styleId, e.getMessage());
        }
    }

    private void mergeEcommercePendingOrders(AvailabilityContext ctx, Long tid, String styleId) {
        if (ecommerceOrderService == null) return;
        try {
            List<EcommerceOrder> pendingOrders = ecommerceOrderService.list(new LambdaQueryWrapper<EcommerceOrder>()
                    .eq(EcommerceOrder::getTenantId, tid)
                    .eq(EcommerceOrder::getStatus, 1) // 待发货
                    .isNull(EcommerceOrder::getProductionOrderId) // 未关联生产订单
                    .isNotNull(EcommerceOrder::getSkuCode));
            for (EcommerceOrder order : pendingOrders) {
                String skuCode = order.getSkuCode();
                if (skuCode == null || !skuCode.contains("-")) continue;
                // skuCode 格式: 款号-颜色-尺码
                String[] parts = skuCode.split("-");
                if (parts.length < 3) continue;
                String color = normalizeKey(parts[parts.length - 2]);
                String size = normalizeKey(parts[parts.length - 1]);
                ctx.colors.add(color);
                ctx.sizes.add(size);
                int qty = order.getQuantity() != null ? order.getQuantity() : 1;
                Map<String, Map<String, Integer>> colorMap = ctx.matrix.computeIfAbsent(color, k -> new HashMap<>());
                Map<String, Integer> sizeMap = colorMap.computeIfAbsent(size, k -> new HashMap<>());
                sizeMap.merge("pendingSales", Integer.valueOf(qty), Integer::sum);
                ctx.totalPending += qty;
            }
        } catch (Exception e) {
            log.warn("[OrderManagement] 电商订单欠数查询异常: styleId={}, {}", styleId, e.getMessage());
        }
    }

    /** 可用性查询的共享状态上下文（仅在 getStyleFullAvailability 拆薄内部使用） */
    private static class AvailabilityContext {
        final Map<String, Map<String, Map<String, Integer>>> matrix = new HashMap<>();
        final Set<String> colors = new java.util.LinkedHashSet<>();
        final Set<String> sizes = new java.util.LinkedHashSet<>();
        int totalInProd = 0;
        int totalStock = 0;
        int totalPending = 0;
    }

    private String normalizeKey(String value) {
        return value == null ? "" : value.trim().toLowerCase();
    }

    private Map<String, Integer> buildEmptySummary() {
        Map<String, Integer> s = new HashMap<>();
        s.put("totalInProduction", 0);
        s.put("totalStock", 0);
        s.put("totalPendingSales", 0);
        return s;
    }

    private Map<String, Integer> buildSummary(int inProd, int stock, int pending) {
        Map<String, Integer> s = new HashMap<>();
        s.put("totalInProduction", inProd);
        s.put("totalStock", stock);
        s.put("totalPendingSales", pending);
        return s;
    }
}
