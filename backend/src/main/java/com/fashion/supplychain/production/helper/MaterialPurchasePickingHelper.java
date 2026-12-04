package com.fashion.supplychain.production.helper;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fashion.supplychain.common.ParamUtils;
import com.fashion.supplychain.common.UserContext;
import com.fashion.supplychain.common.constant.MaterialConstants;
import com.fashion.supplychain.production.entity.MaterialOutboundLog;
import com.fashion.supplychain.production.entity.MaterialPicking;
import com.fashion.supplychain.production.entity.MaterialPickingItem;
import com.fashion.supplychain.production.entity.MaterialPurchase;
import com.fashion.supplychain.production.helper.picking.MaterialPurchasePickingSupport;
import com.fashion.supplychain.production.entity.MaterialStock;
import com.fashion.supplychain.production.entity.ProductionOrder;
import com.fashion.supplychain.production.mapper.MaterialOutboundLogMapper;
import com.fashion.supplychain.production.orchestration.MaterialPurchaseOrchestratorHelper;
import com.fashion.supplychain.production.orchestration.ProductionOrderOrchestrator;
import com.fashion.supplychain.production.service.MaterialPickingService;
import com.fashion.supplychain.production.mapper.MaterialPickingItemMapper;
import com.fashion.supplychain.production.service.MaterialPurchaseService;
import com.fashion.supplychain.production.service.MaterialStockService;
import com.fashion.supplychain.production.service.ProductionOrderService;
import com.fashion.supplychain.finance.orchestration.BillAggregationOrchestrator;
import com.fashion.supplychain.warehouse.entity.MaterialPickupRecord;
import com.fashion.supplychain.warehouse.mapper.MaterialPickupRecordMapper;
import com.fashion.supplychain.warehouse.orchestration.MaterialPickupOrchestrator;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

/**
 * 物料采购 — 领料/出库/仓库确认 相关方法
 * 从 MaterialPurchaseOrchestrator 拆分而来，减少主编排器行数
 */
@Component
@Slf4j
public class MaterialPurchasePickingHelper {

    @Autowired
    private MaterialPurchaseService materialPurchaseService;

    @Autowired
    private MaterialStockService materialStockService;

    @Autowired
    private MaterialPickingService materialPickingService;

    @Autowired
    private MaterialPickingItemMapper materialPickingItemMapper;

    @Autowired
    private MaterialOutboundLogMapper materialOutboundLogMapper;

    @Autowired
    private MaterialPickupOrchestrator materialPickupOrchestrator;

    @Autowired
    private MaterialPickupRecordMapper materialPickupRecordMapper;

    @Autowired
    private ProductionOrderService productionOrderService;

    @Autowired
    private MaterialPurchaseOrchestratorHelper helper;

    @Autowired
    private ProductionOrderOrchestrator productionOrderOrchestrator;

    @Autowired(required = false)
    private BillAggregationOrchestrator billAggregationOrchestrator;

    @Autowired
    private ExternalFactoryMaterialDeductionHelper externalFactoryDeductionHelper;

    @Autowired
    private MaterialPurchaseLogAppendHelper logAppendHelper;

    @Autowired
    private com.fashion.supplychain.production.helper.OrderRemarkHelper orderRemarkHelper;

    // ──────────────────────────────────────────────────────────────
    // 智能一键领取
    // ──────────────────────────────────────────────────────────────

    /**
     * 智能一键领取全部（优先使用库存，不足时创建采购）
     * @param body 包含 orderNo(订单号), receiverId, receiverName
     * @return 汇总结果 { outboundCount, purchaseCount, details }
     */
    // D-001 修复：移除 Helper 层 @Transactional（调用方 MaterialPurchaseOrchestrator.smartReceiveAll 已有事务保护）
    public Map<String, Object> smartReceiveAll(Map<String, Object> body) {
        String orderNo = body == null ? null
            : (body.get("orderNo") == null ? null : String.valueOf(body.get("orderNo")).trim());
        String receiverId = body == null ? null
            : (body.get("receiverId") == null ? null : String.valueOf(body.get("receiverId")).trim());
        String receiverName = body == null ? null
            : (body.get("receiverName") == null ? null : String.valueOf(body.get("receiverName")).trim());

        if (!StringUtils.hasText(orderNo)) {
            throw new IllegalArgumentException("订单号不能为空");
        }
        if (!StringUtils.hasText(receiverId) && !StringUtils.hasText(receiverName)) {
            throw new IllegalArgumentException("领取人ID或姓名不能为空");
        }

        List<MaterialPurchase> pendingPurchases = materialPurchaseService.lambdaQuery()
            .eq(MaterialPurchase::getOrderNo, orderNo)
            .eq(MaterialPurchase::getDeleteFlag, 0)
            .eq(MaterialPurchase::getStatus, MaterialConstants.STATUS_PENDING)
            .list();

        if (pendingPurchases.isEmpty()) {
            Map<String, Object> result = new java.util.LinkedHashMap<>();
            result.put("outboundCount", 0);
            result.put("purchaseCount", 0);
            result.put("message", "无待处理的采购任务");
            return result;
        }

        int outboundCount = 0;
        int purchaseCount = 0;
        int coveredCount = 0;
        int awaitingCount = 0;
        List<Map<String, Object>> details = new ArrayList<>();

        java.util.Map<String, List<MaterialStock>> stockCache = batchQueryStockByPurchases(pendingPurchases);

        // D-923：在途要从「该订单所有采购行」算，不能只看 pending 行——
        // 已经下过单（采购中/部分到货）的量正是要用来抵扣本次缺口的。
        java.util.Map<String, MaterialInTransitHelper.InTransit> inTransitMap = MaterialInTransitHelper.compute(
                materialPurchaseService.lambdaQuery()
                        .eq(MaterialPurchase::getOrderNo, orderNo)
                        .eq(MaterialPurchase::getDeleteFlag, 0)
                        .list());
        // D-926：已提交仓库、还没确认出库的量（外发领用走两步流）。这部分物料已经"名花有主"，
        // 不能当可领量再领一次；但也不能把采购单锁死（用户说「不卡」），
        // 所以只从可领量里扣掉，剩余部分仍然可以继续领。
        java.util.Map<String, BigDecimal> pendingOutboundMap = buildPendingOutboundMapByOrderNo(orderNo);

        for (MaterialPurchase purchase : pendingPurchases) {
            BigDecimal requiredQty = purchase.getPurchaseQuantity() != null ? purchase.getPurchaseQuantity() : BigDecimal.ZERO;
            String stockKey = stockCacheKey(purchase.getMaterialCode(), purchase.getColor(), purchase.getSize());
            List<MaterialStock> stockList = stockCache.getOrDefault(stockKey, java.util.Collections.emptyList());
            BigDecimal availableStock = calcAvailableStock(stockList);
            BigDecimal inTransitQty = MaterialInTransitHelper.qtyOf(inTransitMap, stockKey);

            Map<String, Object> detail = buildDetailBase(purchase, requiredQty, availableStock);
            detail.put("inTransitQty", inTransitQty);
            detail.put("inTransitEta", formatEta(MaterialInTransitHelper.etaOf(inTransitMap, stockKey)));

            // 可领量 = 采购量 − 已出库 − 已提交待确认，下限 0
            BigDecimal usedQty = purchase.getUsedQuantity() != null ? purchase.getUsedQuantity() : BigDecimal.ZERO;
            BigDecimal pendingOutbound = pendingOutboundMap.getOrDefault(purchase.getId(), BigDecimal.ZERO);
            BigDecimal remainingQty = requiredQty.subtract(usedQty).subtract(pendingOutbound).max(BigDecimal.ZERO);
            detail.put("pendingOutboundQty", pendingOutbound);
            detail.put("remainingPickupQty", remainingQty);

            if (remainingQty.compareTo(BigDecimal.ZERO) <= 0 && pendingOutbound.compareTo(BigDecimal.ZERO) > 0) {
                // 已经全部提交给仓库了，这次不用再动，但要说清楚原因，别让人以为漏处理
                detail.put("action", "awaiting_warehouse");
                detail.put("status", "awaiting_warehouse");
                detail.put("deficitQty", BigDecimal.ZERO);
                detail.put("message", String.format("已提交仓库出库 %s%s，等待仓库确认，无需重复提交",
                        pendingOutbound.stripTrailingZeros().toPlainString(),
                        purchase.getUnit() != null ? purchase.getUnit() : ""));
                awaitingCount++;
                details.add(detail);
                continue;
            }
            if (remainingQty.compareTo(BigDecimal.ZERO) <= 0) {
                detail.put("action", "covered");
                detail.put("status", "covered");
                detail.put("deficitQty", BigDecimal.ZERO);
                detail.put("message", "该采购任务已领取完毕，无需重复领取");
                coveredCount++;
                details.add(detail);
                continue;
            }

            dispatchPurchase(purchase, receiverId, receiverName, stockList, remainingQty, availableStock, inTransitQty, detail);

            if ("outbound".equals(detail.get("action")) || "partial".equals(detail.get("action"))) {
                outboundCount++;
            }
            // D-923：partial 只有真的产生了补采缺口才算「走采购」，
            // 缺口被在途覆盖时不建补采单，计数也不能算进去（否则提示"N 项走采购"但实际一张单都没建）
            boolean hasDeficit = detail.get("deficitQty") instanceof BigDecimal
                    && ((BigDecimal) detail.get("deficitQty")).compareTo(BigDecimal.ZERO) > 0;
            if ("purchase".equals(detail.get("action")) || ("partial".equals(detail.get("action")) && hasDeficit)) {
                purchaseCount++;
            }
            // D-923：已被在途覆盖、本次无需下单的项单独计数，避免用户以为"漏处理了"
            if ("covered".equals(detail.get("action"))) {
                coveredCount++;
            }
            details.add(detail);
        }

        Map<String, Object> result = new java.util.LinkedHashMap<>();
        result.put("outboundCount", outboundCount);
        result.put("purchaseCount", purchaseCount);
        result.put("coveredCount", coveredCount);
        result.put("awaitingCount", awaitingCount);
        result.put("totalCount", pendingPurchases.size());
        result.put("message", String.format("处理完成：%d项走出库，%d项走采购，%d项已有在途无需下单，%d项等待仓库确认",
                outboundCount, purchaseCount, coveredCount, awaitingCount));
        result.put("details", details);

        log.info("✅ 智能一键领取完成: orderNo={}, 出库={}, 采购={}, 在途覆盖={}, 待仓库确认={}",
                orderNo, outboundCount, purchaseCount, coveredCount, awaitingCount);
        try {
            logAppendHelper.appendSmartReceiveByOrderNo(orderNo, outboundCount + purchaseCount);
        } catch (Exception e) {
            log.warn("[智能领取] 写日志失败（不阻断）: {}", e.getMessage());
        }
        return result;
    }

    private java.util.Map<String, List<MaterialStock>> batchQueryStockByPurchases(List<MaterialPurchase> purchases) {
        java.util.Set<String> materialCodes = purchases.stream()
                .map(MaterialPurchase::getMaterialCode)
                .filter(StringUtils::hasText)
                .collect(java.util.stream.Collectors.toSet());
        if (materialCodes.isEmpty()) return java.util.Collections.emptyMap();
        List<MaterialStock> allStocks = materialStockService.list(new LambdaQueryWrapper<MaterialStock>()
                .in(MaterialStock::getMaterialCode, materialCodes));
        return allStocks.stream()
                .collect(java.util.stream.Collectors.groupingBy(
                        s -> stockCacheKey(s.getMaterialCode(), s.getColor(), s.getSize())));
    }

    /**
     * D-414：把请求里的数量解析为 BigDecimal（走字符串，避免 double 精度毛刺）。
     * 解析不出合法数字时返回 0（调用方统一按「<=0 非法」拦截）。
     */
    private static BigDecimal toDecimal(Object raw) {
        if (raw == null) return BigDecimal.ZERO;
        if (raw instanceof BigDecimal) return ((BigDecimal) raw).setScale(4, java.math.RoundingMode.HALF_UP);
        try {
            return new BigDecimal(String.valueOf(raw).trim()).setScale(4, java.math.RoundingMode.HALF_UP);
        } catch (NumberFormatException e) {
            return BigDecimal.ZERO;
        }
    }

    private String stockCacheKey(String materialCode, String color, String size) {
        return (materialCode == null ? "" : materialCode) + "|" + (color == null ? "" : color) + "|" + (size == null ? "" : size);
    }

    /** D-414：可用库存按 BigDecimal 汇总（此前 intValue 会把 375.5 米算成 375） */
    private BigDecimal calcAvailableStock(List<MaterialStock> stockList) {
        return stockList.stream()
            .map(stock -> {
                BigDecimal qty = stock.getQuantity() != null ? stock.getQuantity() : BigDecimal.ZERO;
                int locked = stock.getLockedQuantity() != null ? stock.getLockedQuantity() : 0;
                return qty.subtract(BigDecimal.valueOf(locked)).max(BigDecimal.ZERO);
            })
            .reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    private Map<String, Object> buildDetailBase(MaterialPurchase purchase, BigDecimal requiredQty, BigDecimal availableStock) {
        Map<String, Object> detail = new java.util.LinkedHashMap<>();
        detail.put("materialCode", purchase.getMaterialCode());
        detail.put("materialName", purchase.getMaterialName());
        detail.put("color", purchase.getColor());
        detail.put("size", purchase.getSize());
        detail.put("requiredQty", requiredQty);
        detail.put("availableStock", availableStock);
        return detail;
    }

    private void dispatchPurchase(MaterialPurchase purchase, String receiverId, String receiverName,
                                   List<MaterialStock> stockList, BigDecimal requiredQty, BigDecimal availableStock,
                                   BigDecimal inTransitQty, Map<String, Object> detail) {
        BigDecimal inTransit = inTransitQty == null ? BigDecimal.ZERO : inTransitQty;
        if (availableStock.compareTo(requiredQty) >= 0 && !stockList.isEmpty()) {
            dispatchFullOutbound(purchase, receiverId, receiverName, stockList, detail);
        } else if (availableStock.compareTo(BigDecimal.ZERO) > 0 && !stockList.isEmpty()) {
            dispatchPartialOutbound(purchase, receiverId, receiverName, stockList, requiredQty, availableStock, inTransit, detail);
        } else {
            // D-923：库存为 0 时先看有没有在途——已有在途覆盖就不该再下一单
            BigDecimal netShortage = requiredQty.subtract(inTransit).max(BigDecimal.ZERO);
            if (netShortage.compareTo(BigDecimal.ZERO) <= 0) {
                detail.put("action", "covered");
                detail.put("status", "covered");
                detail.put("deficitQty", BigDecimal.ZERO);
                detail.put("message", String.format("已有在途 %s%s，无需重复采购",
                        inTransit.stripTrailingZeros().toPlainString(),
                        purchase.getUnit() != null ? purchase.getUnit() : ""));
            } else {
                detail.put("action", "purchase");
                detail.put("status", "pending");
                detail.put("deficitQty", netShortage);
                detail.put("message", inTransit.compareTo(BigDecimal.ZERO) > 0
                        ? String.format("库存不足，已有在途 %s%s，仍需采购 %s%s",
                            inTransit.stripTrailingZeros().toPlainString(),
                            purchase.getUnit() != null ? purchase.getUnit() : "",
                            netShortage.stripTrailingZeros().toPlainString(),
                            purchase.getUnit() != null ? purchase.getUnit() : "")
                        : "库存不足，等待采购");
            }
        }
    }

    private void dispatchFullOutbound(MaterialPurchase purchase, String receiverId, String receiverName,
                                       List<MaterialStock> stockList, Map<String, Object> detail) {
        try {
            createOutboundPicking(purchase, receiverId, receiverName, stockList);
            detail.put("action", "outbound");
            detail.put("status", "success");
        } catch (Exception e) {
            log.error("创建出库单失败: materialCode={}, error={}", purchase.getMaterialCode(), e.getMessage());
            detail.put("action", "outbound");
            detail.put("status", "failed");
            detail.put("error", e.getMessage());
        }
    }

    private void dispatchPartialOutbound(MaterialPurchase purchase, String receiverId, String receiverName,
                                          List<MaterialStock> stockList, BigDecimal requiredQty, BigDecimal availableStock,
                                          BigDecimal inTransitQty, Map<String, Object> detail) {
        try {
            createOutboundPicking(purchase, receiverId, receiverName, stockList, availableStock);
            // D-414：缺口按小数计算，375.5 - 375.2 = 0.3，不再被抹成 0
            // D-923：缺口要扣掉在途，已在路上的量不再重复下单
            BigDecimal inTransit = inTransitQty == null ? BigDecimal.ZERO : inTransitQty;
            BigDecimal deficitQty = requiredQty.subtract(availableStock).subtract(inTransit).max(BigDecimal.ZERO);
            if (deficitQty.compareTo(BigDecimal.ZERO) > 0) {
                createDeficitPurchase(purchase, deficitQty, receiverId);
            }
            detail.put("action", "partial");
            detail.put("pickedQty", availableStock);
            detail.put("deficitQty", deficitQty);
            detail.put("status", "partial");
            detail.put("message", deficitQty.compareTo(BigDecimal.ZERO) > 0
                ? String.format("部分出库 %s%s，缺口 %s%s 已创建采购任务",
                    availableStock.stripTrailingZeros().toPlainString(), purchase.getUnit() != null ? purchase.getUnit() : "",
                    deficitQty.stripTrailingZeros().toPlainString(), purchase.getUnit() != null ? purchase.getUnit() : "")
                : String.format("部分出库 %s%s，剩余缺口已由在途 %s%s 覆盖，无需重复采购",
                    availableStock.stripTrailingZeros().toPlainString(), purchase.getUnit() != null ? purchase.getUnit() : "",
                    inTransit.stripTrailingZeros().toPlainString(), purchase.getUnit() != null ? purchase.getUnit() : ""));
        } catch (Exception e) {
            log.error("创建部分出库单失败: materialCode={}, error={}", purchase.getMaterialCode(), e.getMessage());
            detail.put("action", "purchase");
            detail.put("status", "pending");
            detail.put("message", "部分出库失败，保持采购状态");
        }
    }

    private void createDeficitPurchase(MaterialPurchase original, BigDecimal deficitQty, String receiverId) {
        MaterialPurchase deficitPurchase = new MaterialPurchase();
        deficitPurchase.setOrderId(original.getOrderId());
        deficitPurchase.setOrderNo(original.getOrderNo());
        deficitPurchase.setStyleId(original.getStyleId());
        deficitPurchase.setStyleNo(original.getStyleNo());
        deficitPurchase.setStyleName(original.getStyleName());
        deficitPurchase.setMaterialId(original.getMaterialId());
        deficitPurchase.setMaterialCode(original.getMaterialCode());
        deficitPurchase.setMaterialName(original.getMaterialName());
        deficitPurchase.setMaterialType(original.getMaterialType());
        deficitPurchase.setColor(original.getColor());
        deficitPurchase.setSize(original.getSize());
        deficitPurchase.setUnit(original.getUnit());
        deficitPurchase.setSpecifications(original.getSpecifications());
        deficitPurchase.setPurchaseQuantity(deficitQty);
        deficitPurchase.setStatus("pending");
        deficitPurchase.setRemark("部分领取补采|原任务ID=" + original.getId() + "|缺口=" + deficitQty);
        deficitPurchase.setTenantId(original.getTenantId());
        deficitPurchase.setCreatorId(receiverId);
        deficitPurchase.setCreateTime(LocalDateTime.now());
        deficitPurchase.setUpdateTime(LocalDateTime.now());
        deficitPurchase.setDeleteFlag(0);
        // 补齐统一保存所需字段：purchaseNo/sourceType/价格——缺失会导致
        // rollbackStockIfNeeded 误判非订单驱动而错误扣减库存
        if (!StringUtils.hasText(deficitPurchase.getPurchaseNo())) {
            deficitPurchase.setPurchaseNo("MP-DEF-" + System.currentTimeMillis());
        }
        if (!StringUtils.hasText(deficitPurchase.getSourceType())) {
            deficitPurchase.setSourceType(original.getSourceType() != null ? original.getSourceType() : "order");
        }
        if (original.getUnitPrice() != null) {
            deficitPurchase.setUnitPrice(original.getUnitPrice());
            // D-464：补采单尚未到货 → 金额 0（口径唯一：实际到货数量 × 单价）
            deficitPurchase.setTotalAmount(
                    com.fashion.supplychain.production.service.helper.MaterialPurchaseHelper
                            .calcTotalAmountByArrived(deficitPurchase));
        }
        materialPurchaseService.savePurchaseAndUpdateOrder(deficitPurchase);
    }

    // ──────────────────────────────────────────────────────────────
    // 创建领料出库单
    // ──────────────────────────────────────────────────────────────

    /**
     * 创建领料出库单并扣减库存
     */
    private void createOutboundPicking(MaterialPurchase purchase, String receiverId, String receiverName,
                                       List<MaterialStock> stockList) {
        createOutboundPicking(purchase, receiverId, receiverName, stockList,
                purchase.getPurchaseQuantity() != null ? purchase.getPurchaseQuantity() : BigDecimal.ZERO);
    }

    private void createOutboundPicking(MaterialPurchase purchase, String receiverId, String receiverName,
                                       List<MaterialStock> stockList, BigDecimal pickQty) {
        // 1. 创建主表（MaterialPicking）—— status="pending"，等待仓库确认后再扣库存
        MaterialPicking picking = new MaterialPicking();
        picking.setPickingNo("PICK-" + System.currentTimeMillis());
        picking.setOrderId(purchase.getOrderId());
        picking.setOrderNo(purchase.getOrderNo());
        picking.setStyleId(purchase.getStyleId());
        picking.setStyleNo(purchase.getStyleNo());
        picking.setPickerId(receiverId);
        picking.setPickerName(receiverName);
        picking.setPickupType(resolvePickupType(purchase));
        picking.setUsageType(resolveUsageType(purchase));
        picking.setPickTime(LocalDateTime.now());
        picking.setStatus("pending");  // 仓库待确认出库
        picking.setPurchaseId(purchase.getId() != null ? purchase.getId() : "");
        picking.setRemark("采购到货出库｜采购单：" + (purchase.getId() != null ? purchase.getId() : ""));
        picking.setCreateTime(LocalDateTime.now());
        picking.setUpdateTime(LocalDateTime.now());
        picking.setDeleteFlag(0);

        List<MaterialPickingItem> items = new ArrayList<>();

        // 2. 仅准备明细（不扣库存，仓库确认出库时再扣）
        // D-414：领料数量已支持小数，分批次配货全程按小数计算（此前 intValue 会把 1.32 米截成 1）
        BigDecimal remainingQty = pickQty == null ? BigDecimal.ZERO : pickQty;
        for (MaterialStock stock : stockList) {
            if (remainingQty.compareTo(BigDecimal.ZERO) <= 0) break;

            BigDecimal stockAvailable = (stock.getQuantity() != null ? stock.getQuantity() : BigDecimal.ZERO)
                .subtract(BigDecimal.valueOf(stock.getLockedQuantity() != null ? stock.getLockedQuantity() : 0))
                .max(BigDecimal.ZERO);

            if (stockAvailable.compareTo(BigDecimal.ZERO) <= 0) continue;

            BigDecimal pickFromThis = remainingQty.min(stockAvailable);

            MaterialPickingItem item = new MaterialPickingItem();
            item.setMaterialStockId(stock.getId());
            item.setMaterialId(stock.getMaterialId());
            item.setMaterialCode(stock.getMaterialCode());
            item.setMaterialName(stock.getMaterialName());
            item.setColor(stock.getColor());
            item.setSize(stock.getSize());
            item.setQuantity(pickFromThis);
            item.setUnit(stock.getUnit());
            item.setUnitPrice(stock.getUnitPrice() != null ? stock.getUnitPrice() : purchase.getUnitPrice());
            item.setSpecification(stock.getSpecifications() != null ? stock.getSpecifications() : purchase.getSpecifications());
            item.setSupplierName(stock.getSupplierName());
            item.setMaterialType(stock.getMaterialType() != null ? stock.getMaterialType() : purchase.getMaterialType());
            item.setWarehouseLocation(stock.getLocation());
            item.setCreateTime(LocalDateTime.now());
            items.add(item);

            materialStockService.lockStock(stock.getId(), pickFromThis);

            remainingQty = remainingQty.subtract(pickFromThis);
        }

        // 3. 保存待出库单（不扣库存，但已锁定）
        String pickingId = materialPickingService.savePendingPicking(picking, items);

        // 4. 更新采购任务状态为「仓库待出库」（尚未完成，等仓库出库后变 completed）
        purchase.setStatus(MaterialConstants.STATUS_WAREHOUSE_PENDING);
        purchase.setReceiverId(receiverId);
        purchase.setReceiverName(receiverName);
        purchase.setUpdateTime(LocalDateTime.now());
        materialPurchaseService.updateById(purchase);

        log.info("✅ 智能一键领取出库单完成：pickingId={}, materialCode={}, qty={}, 已推送仓库系统",
            pickingId, purchase.getMaterialCode(), pickQty);
    }

    // ──────────────────────────────────────────────────────────────
    // 智能领取预览
    // ──────────────────────────────────────────────────────────────

    /**
     * 智能领取预览（不执行，仅查询库存状态）
     * 返回该订单所有物料采购任务的需求数量、仓库可用数量和当前状态，供前端显示表格
     */
    public Map<String, Object> previewSmartReceive(String orderNo, String styleNo) {
        boolean byOrderNo = StringUtils.hasText(orderNo) && !"-".equals(orderNo.trim());
        boolean byStyleNo = !byOrderNo && StringUtils.hasText(styleNo) && !"-".equals(styleNo.trim());
        if (!byOrderNo && !byStyleNo) {
            throw new IllegalArgumentException("订单号或款号不能同时为空");
        }

        LambdaQueryWrapper<MaterialPurchase> purchaseWrapper = buildPurchaseQueryWrapper(byOrderNo, orderNo, byStyleNo, styleNo);
        List<MaterialPurchase> allPurchases = materialPurchaseService.list(purchaseWrapper);

        List<Map<String, Object>> items = new ArrayList<>();
        int pendingCount = 0;
        java.util.Map<String, List<MaterialStock>> stockCache = batchQueryStockByPurchases(allPurchases);
        // D-923：已采购在途（已下单未到货）——同一订单/款号下该物料所有「已下单」行的未到量之和。
        // 缺货判定必须把在途算进去，否则「已经下过单了」还会被提示再采购一遍。
        java.util.Map<String, MaterialInTransitHelper.InTransit> inTransitMap = MaterialInTransitHelper.compute(allPurchases);
        // D-926：已提交仓库、待确认出库的量，从可领量里扣掉（不锁死采购单，剩余仍可继续领）
        java.util.Map<String, BigDecimal> pendingOutboundMap = byOrderNo
                ? buildPendingOutboundMapByOrderNo(orderNo.trim())
                : buildPendingOutboundMapByStyleNo(styleNo.trim());
        for (MaterialPurchase purchase : allPurchases) {
            Map<String, Object> item = buildPurchasePreviewItem(purchase, stockCache, inTransitMap, pendingOutboundMap);
            items.add(item);
            String status = purchase.getStatus() != null ? purchase.getStatus() : "";
            if (MaterialConstants.STATUS_PENDING.equals(status) || MaterialConstants.STATUS_WAREHOUSE_PENDING.equals(status)) {
                pendingCount++;
            }
        }

        List<Map<String, Object>> pickingRecords = queryExistingPickingRecords(byOrderNo, orderNo, byStyleNo, styleNo);

        Map<String, Object> result = new java.util.LinkedHashMap<>();
        result.put("orderNo", byOrderNo ? orderNo.trim() : "");
        result.put("styleNo", byStyleNo ? styleNo.trim() : "");
        // P1-3 修复：使用真实枚举值 "order"（大货订单），原 "bulk" 不在枚举内会导致前端误判
        result.put("sourceType", byStyleNo ? "sample" : "order");
        result.put("materials", items);
        result.put("pickingRecords", pickingRecords);
        // 修复 ClassCastException：requiredQty/availableStock 是 BigDecimal（D-414 小数口径），
        // 直接 (int) 强转 Object 会在有采购数据时必崩 500。
        result.put("totalRequired", items.stream()
                .map(i -> i.get("requiredQty") instanceof BigDecimal ? (BigDecimal) i.get("requiredQty") : BigDecimal.ZERO)
                .reduce(BigDecimal.ZERO, BigDecimal::add));
        result.put("totalAvailable", items.stream()
                .map(i -> i.get("availableStock") instanceof BigDecimal ? (BigDecimal) i.get("availableStock") : BigDecimal.ZERO)
                .reduce(BigDecimal.ZERO, BigDecimal::add));
        result.put("pendingCount", pendingCount);
        result.put("totalCount", items.size());
        return result;
    }

    private LambdaQueryWrapper<MaterialPurchase> buildPurchaseQueryWrapper(boolean byOrderNo, String orderNo, boolean byStyleNo, String styleNo) {
        LambdaQueryWrapper<MaterialPurchase> purchaseWrapper = new LambdaQueryWrapper<>();
        purchaseWrapper.select(
                MaterialPurchase::getId, MaterialPurchase::getMaterialCode, MaterialPurchase::getMaterialName,
                MaterialPurchase::getMaterialType, MaterialPurchase::getColor, MaterialPurchase::getSize,
                MaterialPurchase::getPurchaseQuantity, MaterialPurchase::getStatus, MaterialPurchase::getUnit,
                MaterialPurchase::getArrivedQuantity, MaterialPurchase::getSourceType,
                MaterialPurchase::getUsedQuantity,
                MaterialPurchase::getExpectedArrivalDate, MaterialPurchase::getExpectedShipDate,
                MaterialPurchase::getOrderNo, MaterialPurchase::getStyleNo);
        if (byOrderNo) {
            purchaseWrapper.eq(MaterialPurchase::getOrderNo, orderNo.trim());
        } else {
            purchaseWrapper.eq(MaterialPurchase::getStyleNo, styleNo.trim()).eq(MaterialPurchase::getSourceType, "sample");
        }
        purchaseWrapper.eq(MaterialPurchase::getDeleteFlag, 0);
        return purchaseWrapper;
    }

    /**
     * D-923：统计「已采购在途」——同一物料（编码+颜色+尺码）所有已下单行的未到货量之和。
     *
     * <p>口径：状态属于「已下单未到齐」的才计入 = purchaseQuantity − arrivedQuantity（下限 0）。
     * 排除 pending（还没下单）、completed（已到齐）、cancelled（已取消）——
     * pending 行本身就是要不要下单的那一行，把它算进在途会让缺口恒为 0。
     */
    /**
     * D-926：已提交仓库、待确认出库的领料量，按 purchaseId 汇总。
     *
     * <p>外发领用是两步流：先建 pending 领料单、仓库确认后才扣库存并累加 usedQuantity。
     * 这段时间里物料已经"名花有主"，若仍按全额可领，就会出现同一笔采购被领两次。
     * 但也不能把采购单锁死（用户明确要求「不卡」），所以只从可领量里扣掉这部分。
     */
    private java.util.Map<String, BigDecimal> buildPendingOutboundMapByOrderNo(String orderNo) {
        if (!StringUtils.hasText(orderNo)) {
            return java.util.Collections.emptyMap();
        }
        return buildPendingOutboundMap(materialPickingService.lambdaQuery()
                .eq(MaterialPicking::getOrderNo, orderNo)
                .eq(MaterialPicking::getDeleteFlag, 0)
                .eq(MaterialPicking::getStatus, "pending")
                .list());
    }

    private java.util.Map<String, BigDecimal> buildPendingOutboundMapByStyleNo(String styleNo) {
        if (!StringUtils.hasText(styleNo)) {
            return java.util.Collections.emptyMap();
        }
        return buildPendingOutboundMap(materialPickingService.lambdaQuery()
                .eq(MaterialPicking::getStyleNo, styleNo)
                .eq(MaterialPicking::getDeleteFlag, 0)
                .eq(MaterialPicking::getStatus, "pending")
                .list());
    }

    private java.util.Map<String, BigDecimal> buildPendingOutboundMap(List<MaterialPicking> pickings) {
        if (pickings == null || pickings.isEmpty()) {
            return java.util.Collections.emptyMap();
        }
        java.util.Map<String, String> pickingToPurchase = new java.util.HashMap<>();
        for (MaterialPicking p : pickings) {
            if (p == null || !StringUtils.hasText(p.getPurchaseId())) {
                continue;
            }
            pickingToPurchase.put(p.getId(), p.getPurchaseId());
        }
        if (pickingToPurchase.isEmpty()) {
            return java.util.Collections.emptyMap();
        }
        List<MaterialPickingItem> items = materialPickingItemMapper.selectList(
                new LambdaQueryWrapper<MaterialPickingItem>()
                        .in(MaterialPickingItem::getPickingId, pickingToPurchase.keySet()));
        java.util.Map<String, BigDecimal> map = new java.util.HashMap<>();
        for (MaterialPickingItem it : items) {
            if (it == null || it.getQuantity() == null) {
                continue;
            }
            String purchaseId = pickingToPurchase.get(it.getPickingId());
            if (!StringUtils.hasText(purchaseId)) {
                continue;
            }
            map.merge(purchaseId, it.getQuantity(), BigDecimal::add);
        }
        return map;
    }

    /** 预计到货日展示格式：yyyy-MM-dd，空值返回空串（前端据此决定是否显示）。 */
    private String formatEta(java.time.LocalDate eta) {
        return eta == null ? "" : eta.toString();
    }

    private Map<String, Object> buildPurchasePreviewItem(MaterialPurchase purchase,
            java.util.Map<String, List<MaterialStock>> stockCache,
            java.util.Map<String, MaterialInTransitHelper.InTransit> inTransitMap,
            java.util.Map<String, BigDecimal> pendingOutboundMap) {
        String materialCode = purchase.getMaterialCode();
        String color = purchase.getColor();
        String size = purchase.getSize();
        // D-414：预览口径同步改小数（采购 375.5 米不再被显示成 375）
        BigDecimal requiredQty = purchase.getPurchaseQuantity() != null ? purchase.getPurchaseQuantity() : BigDecimal.ZERO;
        String status = purchase.getStatus() != null ? purchase.getStatus() : "";
        String stockKey = stockCacheKey(materialCode, color, size);
        BigDecimal availableStock = calcAvailableStock(stockCache.getOrDefault(stockKey, java.util.Collections.emptyList()));
        boolean isPending = MaterialConstants.STATUS_PENDING.equals(status);
        // D-923：在途 = 该物料已下单未到货的合计（不含本行 pending 身份）
        BigDecimal inTransitQty = MaterialInTransitHelper.qtyOf(inTransitMap, stockKey);
        String inTransitEta = formatEta(MaterialInTransitHelper.etaOf(inTransitMap, stockKey));
        // D-926：已提交仓库待确认的量，从可领量里扣掉（不锁死采购单，剩余仍可继续领）
        BigDecimal usedQty = purchase.getUsedQuantity() != null ? purchase.getUsedQuantity() : BigDecimal.ZERO;
        BigDecimal pendingOutboundQty = pendingOutboundMap == null
                ? BigDecimal.ZERO
                : pendingOutboundMap.getOrDefault(purchase.getId(), BigDecimal.ZERO);
        BigDecimal remainingPickupQty = requiredQty.subtract(usedQty).subtract(pendingOutboundQty).max(BigDecimal.ZERO);
        BigDecimal canPickQty = isPending ? remainingPickupQty.min(availableStock) : BigDecimal.ZERO;
        // 净缺口 = 剩余可领 − 可用库存 − 在途；这才是真正还需要下单的数量
        BigDecimal netShortageQty = remainingPickupQty.subtract(availableStock).subtract(inTransitQty).max(BigDecimal.ZERO);
        BigDecimal needPurchaseQty = isPending ? netShortageQty : BigDecimal.ZERO;

        Map<String, Object> item = new java.util.LinkedHashMap<>();
        item.put("purchaseId", purchase.getId());
        item.put("materialCode", materialCode);
        item.put("materialName", purchase.getMaterialName());
        item.put("materialType", purchase.getMaterialType());
        item.put("color", color != null ? color : "");
        item.put("size", size != null ? size : "");
        item.put("requiredQty", requiredQty);
        item.put("availableStock", availableStock);
        item.put("inTransitQty", inTransitQty);
        item.put("inTransitEta", inTransitEta);
        item.put("netShortageQty", netShortageQty);
        item.put("purchaseStatus", status);
        item.put("canPickQty", canPickQty);
        item.put("needPurchaseQty", needPurchaseQty);
        item.put("unit", purchase.getUnit());
        item.put("arrivedQuantity", purchase.getArrivedQuantity() != null ? purchase.getArrivedQuantity() : BigDecimal.ZERO);
        // D-363b：领取终点口径——剩余可领 = 采购量 - 已领取出库量 - 已提交待确认
        item.put("usedQuantity", usedQty);
        item.put("pendingOutboundQty", pendingOutboundQty);
        item.put("remainingPickupQty", remainingPickupQty);
        return item;
    }

    private BigDecimal calcAvailableStock(String materialCode, String color, String size) {
        LambdaQueryWrapper<MaterialStock> stockWrapper = new LambdaQueryWrapper<>();
        stockWrapper.eq(MaterialStock::getMaterialCode, materialCode);
        if (StringUtils.hasText(color)) stockWrapper.eq(MaterialStock::getColor, color);
        if (StringUtils.hasText(size)) stockWrapper.eq(MaterialStock::getSize, size);
        List<MaterialStock> stockList = materialStockService.list(stockWrapper);
        return calcAvailableStock(stockList);
    }

    private List<Map<String, Object>> queryExistingPickingRecords(boolean byOrderNo, String orderNo, boolean byStyleNo, String styleNo) {
        LambdaQueryWrapper<MaterialPicking> pickingWrapper = new LambdaQueryWrapper<>();
        pickingWrapper.select(MaterialPicking::getId, MaterialPicking::getPickingNo,
                MaterialPicking::getStatus, MaterialPicking::getPickerName,
                MaterialPicking::getPickTime, MaterialPicking::getRemark);
        if (byOrderNo) {
            pickingWrapper.eq(MaterialPicking::getOrderNo, orderNo.trim());
        } else {
            pickingWrapper.eq(MaterialPicking::getStyleNo, styleNo.trim());
        }
        pickingWrapper.eq(MaterialPicking::getDeleteFlag, 0).orderByDesc(MaterialPicking::getCreateTime);
        List<MaterialPicking> existingPickings = materialPickingService.list(pickingWrapper);

        List<Map<String, Object>> pickingRecords = new ArrayList<>();
        if (!existingPickings.isEmpty()) {
            java.util.List<String> pickingIds = existingPickings.stream()
                    .map(MaterialPicking::getId).filter(StringUtils::hasText).collect(java.util.stream.Collectors.toList());
            java.util.Map<String, java.util.List<MaterialPickingItem>> itemsByPicking = java.util.Collections.emptyMap();
            if (!pickingIds.isEmpty()) {
                itemsByPicking = materialPickingItemMapper.selectList(
                        new LambdaQueryWrapper<MaterialPickingItem>()
                                .in(MaterialPickingItem::getPickingId, pickingIds))
                        .stream()
                        .collect(java.util.stream.Collectors.groupingBy(MaterialPickingItem::getPickingId));
            }
            for (MaterialPicking picking : existingPickings) {
                Map<String, Object> record = new java.util.LinkedHashMap<>();
                record.put("pickingId", picking.getId());
                record.put("pickingNo", picking.getPickingNo());
                record.put("status", picking.getStatus());
                record.put("pickerName", picking.getPickerName());
                record.put("pickTime", picking.getPickTime());
                record.put("remark", picking.getRemark());
                record.put("items", itemsByPicking.getOrDefault(picking.getId(), java.util.Collections.emptyList()));
                pickingRecords.add(record);
            }
        }
        return pickingRecords;
    }

    // ──────────────────────────────────────────────────────────────
    // 单项仓库领取
    // ──────────────────────────────────────────────────────────────

    /**
     * 执行单项仓库领取（从仓库出库指定物料指定数量）
     * @param body { purchaseId, pickQty, receiverId, receiverName }
     */
    // D-001 修复：移除 Helper 层 @Transactional（调用方 MaterialPurchaseOrchestrator.warehousePickSingle 已有事务保护）
    public Map<String, Object> warehousePickSingle(Map<String, Object> body) {
        String purchaseId = ParamUtils.toTrimmedString(body == null ? null : body.get("purchaseId"));
        // D-414：领取数量支持小数（此前 toIntSafe 会把用户填的 1.32 米截成 1）
        BigDecimal pickQty = toDecimal(body == null ? null : body.get("pickQty"));
        String receiverId = ParamUtils.toTrimmedString(body == null ? null : body.get("receiverId"));
        String receiverName = ParamUtils.toTrimmedString(body == null ? null : body.get("receiverName"));

        if (!StringUtils.hasText(purchaseId)) throw new IllegalArgumentException("采购任务ID不能为空");
        if (pickQty == null || pickQty.compareTo(BigDecimal.ZERO) <= 0) throw new IllegalArgumentException("领取数量必须大于0");

        MaterialPurchase purchase = materialPurchaseService.lambdaQuery()
                .eq(MaterialPurchase::getId, purchaseId)
                .eq(MaterialPurchase::getTenantId, UserContext.tenantId())
                .one();
        if (purchase == null) throw new NoSuchElementException("采购任务不存在");
        if (MaterialConstants.STATUS_WAREHOUSE_PENDING.equals(purchase.getStatus())) {
            throw new IllegalStateException("该物料已提交仓库出库申请（待仓库确认），请勿重复提交");
        }

        // D-363b：领取终点——已领取出库量(usedQuantity)达到采购量即封口，杜绝反复领取出库
        BigDecimal requiredQty = purchase.getPurchaseQuantity() != null ? purchase.getPurchaseQuantity() : BigDecimal.ZERO;
        BigDecimal usedQty = purchase.getUsedQuantity() != null ? purchase.getUsedQuantity() : BigDecimal.ZERO;
        BigDecimal remainingQty = requiredQty.subtract(usedQty).max(BigDecimal.ZERO);
        if (requiredQty.compareTo(BigDecimal.ZERO) > 0 && remainingQty.compareTo(BigDecimal.ZERO) <= 0) {
            throw new IllegalStateException("该采购任务已完成领取出库（共" + usedQty.stripTrailingZeros().toPlainString() + "件），无剩余可领数量");
        }
        if (requiredQty.compareTo(BigDecimal.ZERO) > 0 && pickQty.compareTo(remainingQty) > 0) {
            pickQty = remainingQty;
        }

        String materialCode = purchase.getMaterialCode();
        BigDecimal availableStock = calcAvailableStock(materialCode, purchase.getColor(), purchase.getSize());
        if (availableStock.compareTo(pickQty) < 0) {
            throw new IllegalArgumentException("仓库库存不足，可用库存: " + availableStock + "，需领取: " + pickQty);
        }

        List<MaterialStock> stockList = queryStockList(materialCode, purchase.getColor(), purchase.getSize());
        String pickingId = createPendingPicking(purchase, stockList, pickQty, receiverId, receiverName);

        purchase.setStatus(MaterialConstants.STATUS_WAREHOUSE_PENDING);
        purchase.setReceiverId(receiverId);
        purchase.setReceiverName(receiverName);
        purchase.setUpdateTime(LocalDateTime.now());
        materialPurchaseService.updateById(purchase);

        Map<String, Object> result = new java.util.LinkedHashMap<>();
        result.put("pickingId", pickingId);
        result.put("pickingNo", "PICK-" + System.currentTimeMillis());
        result.put("pickedQty", pickQty);
        result.put("remainingPickupQty", remainingQty.subtract(pickQty).max(BigDecimal.ZERO));
        result.put("materialCode", materialCode);
        result.put("materialName", purchase.getMaterialName());
        log.info("✅ 仓库单项领取成功: pickingId={}, materialCode={}, qty={}", pickingId, materialCode, pickQty);
        return result;
    }

    private List<MaterialStock> queryStockList(String materialCode, String color, String size) {
        LambdaQueryWrapper<MaterialStock> stockWrapper = new LambdaQueryWrapper<>();
        stockWrapper.eq(MaterialStock::getMaterialCode, materialCode);
        if (StringUtils.hasText(color)) stockWrapper.eq(MaterialStock::getColor, color);
        if (StringUtils.hasText(size)) stockWrapper.eq(MaterialStock::getSize, size);
        return materialStockService.list(stockWrapper);
    }

    private String createPendingPicking(MaterialPurchase purchase, List<MaterialStock> stockList,
                                         BigDecimal pickQty, String receiverId, String receiverName) {
        MaterialPicking picking = new MaterialPicking();
        picking.setPickingNo("PICK-" + System.currentTimeMillis());
        picking.setOrderId(purchase.getOrderId());
        picking.setOrderNo(purchase.getOrderNo());
        picking.setStyleId(purchase.getStyleId());
        picking.setStyleNo(purchase.getStyleNo());
        picking.setPickerId(receiverId);
        picking.setPickerName(receiverName);
        picking.setPickupType(resolvePickupType(purchase));
        picking.setUsageType(resolveUsageType(purchase));
        picking.setPickTime(LocalDateTime.now());
        picking.setStatus("pending");
        picking.setPurchaseId(purchase.getId());
        picking.setRemark("采购到货出库｜采购单：" + purchase.getId());
        picking.setCreateTime(LocalDateTime.now());
        picking.setUpdateTime(LocalDateTime.now());
        picking.setDeleteFlag(0);

        List<MaterialPickingItem> items = new ArrayList<>();
        // D-414：与上面的分配逻辑一致，全程按小数计算
        BigDecimal remainingQty = pickQty == null ? BigDecimal.ZERO : pickQty;
        for (MaterialStock stock : stockList) {
            if (remainingQty.compareTo(BigDecimal.ZERO) <= 0) break;
            BigDecimal stockAvailable = (stock.getQuantity() != null ? stock.getQuantity() : BigDecimal.ZERO)
                .subtract(BigDecimal.valueOf(stock.getLockedQuantity() != null ? stock.getLockedQuantity() : 0))
                .max(BigDecimal.ZERO);
            if (stockAvailable.compareTo(BigDecimal.ZERO) <= 0) continue;
            BigDecimal pickFromThis = remainingQty.min(stockAvailable);

            MaterialPickingItem item = new MaterialPickingItem();
            item.setMaterialStockId(stock.getId());
            item.setMaterialId(stock.getMaterialId());
            item.setMaterialCode(stock.getMaterialCode());
            item.setMaterialName(stock.getMaterialName());
            item.setColor(stock.getColor());
            item.setSize(stock.getSize());
            item.setQuantity(pickFromThis);
            item.setUnit(stock.getUnit());
            item.setCreateTime(LocalDateTime.now());
            items.add(item);
            materialStockService.lockStock(stock.getId(), pickFromThis);
            remainingQty = remainingQty.subtract(pickFromThis);
        }
        return materialPickingService.savePendingPicking(picking, items);
    }

    // ──────────────────────────────────────────────────────────────
    // 仓库确认出库
    // ──────────────────────────────────────────────────────────────

    /**
     * 仓库确认出库（两步流第二步）
     * 实际扣减库存 + picking 状态改为 completed + 关联采购单改为 completed
     * @param pickingId 待出库单ID（status=pending 的 MaterialPicking）
     */
    // D-001 修复：移除 Helper 层 @Transactional（调用方 MaterialPurchaseOrchestrator.confirmPickingOutbound 已有事务保护）
    public void confirmPickingOutbound(String pickingId) {
        if (!StringUtils.hasText(pickingId)) throw new IllegalArgumentException("出库单ID不能为空");
        MaterialPicking picking = materialPickingService.getById(pickingId);
        if (picking == null || (picking.getDeleteFlag() != null && picking.getDeleteFlag() != 0)) {
            throw new java.util.NoSuchElementException("出库单不存在");
        }
        com.fashion.supplychain.common.tenant.TenantAssert.assertBelongsToCurrentTenant(picking.getTenantId(), "领料出库单");
        if (!"pending".equalsIgnoreCase(picking.getStatus())) {
            throw new IllegalStateException("该出库单状态不是待出库，当前状态: " + picking.getStatus());
        }

        List<com.fashion.supplychain.production.entity.MaterialPickingItem> items =
                materialPickingService.getItemsByPickingId(pickingId);
        BigDecimal pickedTotalQty = deductStockForOutboundItems(picking, items);

        picking.setStatus("completed");
        picking.setUpdateTime(LocalDateTime.now());
        materialPickingService.updateById(picking);

        MaterialPurchase purchase = updatePurchaseAfterOutbound(picking, pickedTotalQty);

        syncPickupRecordAfterOutbound(picking, purchase, items, pickedTotalQty);

        MaterialPurchasePickingSupport.FactorySnapshot factorySnapshot = resolveFactorySnapshot(purchase, picking);
        if ("EXTERNAL".equalsIgnoreCase(factorySnapshot.factoryType)) {
            externalFactoryDeductionHelper.applyMaterialDeduction(picking, purchase, items, factorySnapshot);
        }

        log.info("✅ 仓库确认出库完成: pickingId={}, itemCount={}", pickingId, items.size());

        // 写订单备注时间线：仓库确认出库
        try {
            String orderNo = picking.getOrderNo();
            if (StringUtils.hasText(orderNo)) {
                ProductionOrder order = productionOrderService.lambdaQuery()
                        .eq(ProductionOrder::getOrderNo, orderNo)
                        .eq(ProductionOrder::getDeleteFlag, 0)
                        .last("LIMIT 1")
                        .one();
                if (order != null) {
                    String detail = "出库单：" + pickingId + "，物料项数：" + items.size() + "，总数：" + pickedTotalQty;
                    orderRemarkHelper.append(order, "仓库确认出库", detail);
                }
            }
        } catch (Exception e) {
            log.warn("[仓库确认出库] 写订单备注失败（不阻断）: pickingId={}, err={}", pickingId, e.getMessage());
        }
    }

    private BigDecimal deductStockForOutboundItems(MaterialPicking picking, List<com.fashion.supplychain.production.entity.MaterialPickingItem> items) {
        LocalDateTime outboundTime = LocalDateTime.now();
        // D-414：领料数量已是 BigDecimal，累计也按小数（返回值仍为 int，供状态判断/日志使用）
        BigDecimal pickedTotal = BigDecimal.ZERO;
        List<String> stockIds = items.stream()
                .map(com.fashion.supplychain.production.entity.MaterialPickingItem::getMaterialStockId)
                .filter(id -> id != null).distinct().toList();
        Map<String, MaterialStock> stockMap = stockIds.isEmpty()
                ? Map.of()
                : materialStockService.listByIds(stockIds).stream()
                        .collect(java.util.stream.Collectors.toMap(MaterialStock::getId, s -> s, (a, b) -> a));
        for (com.fashion.supplychain.production.entity.MaterialPickingItem item : items) {
            if (item.getQuantity() != null && item.getQuantity().compareTo(BigDecimal.ZERO) > 0) {
                pickedTotal = pickedTotal.add(item.getQuantity());
                MaterialStock stock = null;
                if (item.getMaterialStockId() != null) {
                    stock = stockMap.get(item.getMaterialStockId());
                    if (stock != null) {
                        materialStockService.decreaseStockAndUnlock(item.getMaterialStockId(), item.getQuantity());
                    } else {
                        // D-070: 库存记录已不存在时必须失败回滚，禁止"只写出库日志不扣库存"造成账实不符
                        throw new IllegalStateException("领料明细关联的库存记录不存在，无法出库: itemId="
                                + item.getId() + ", stockId=" + item.getMaterialStockId());
                    }
                } else {
                    materialStockService.decreaseStock(
                            item.getMaterialId(), item.getColor(), item.getSize(), item.getQuantity());
                }
                recordOutboundLog(picking, item, stock, outboundTime);
            }
        }
        return pickedTotal;
    }

    private MaterialPurchase updatePurchaseAfterOutbound(MaterialPicking picking, BigDecimal pickedTotalQty) {
        MaterialPurchase purchase = null;
        String associatedPurchaseId = picking.getPurchaseId();
        if (!StringUtils.hasText(associatedPurchaseId)) {
            String remark = picking.getRemark();
            if (StringUtils.hasText(remark) && remark.contains("purchaseId=")) {
                associatedPurchaseId = remark.substring(remark.indexOf("purchaseId=") + "purchaseId=".length()).trim();
            }
        }
        if (StringUtils.hasText(associatedPurchaseId)) {
            purchase = materialPurchaseService.lambdaQuery()
                    .eq(MaterialPurchase::getId, associatedPurchaseId)
                    .eq(MaterialPurchase::getTenantId, UserContext.tenantId())
                    .one();
            if (purchase != null) {
                purchase.setStatus(MaterialConstants.STATUS_AWAITING_CONFIRM);
                purchase.setReceivedTime(LocalDateTime.now());
                purchase.setUpdateTime(LocalDateTime.now());
                // P2-5（D-076）：仓库确认出库 = 物料已实物领出，累加 usedQuantity。
                // 到货率口径 eff = min(pq, max(arrived, used))，仓库路径（自由入库+领料出库）
                // 不再导致到货率恒 0、订单卡在采购阶段。不动 arrivedQuantity（入库侧事实）。
                // D-414：已领用数量按小数累加（1.32 米不再只记 1）
                //
                // D-920：这里**保持**无条件置 awaiting_confirm，不做「按数量改 partial_arrival」。
                // 原因：awaiting_confirm 被 MaterialPurchaseQueryHelper 的「全部到货」分桶
                // 和 MaterialPurchaseStatusHelper 的阶段推进直接依赖，改成 partial_arrival
                // 会让部分领用的采购单掉出「已到货」口径、订单阶段回退，副作用面不可控。
                // 已知不精确：只领一部分也会显示「待确认」。这是既有行为，改动需先梳理上述两处消费方。
                if (pickedTotalQty != null && pickedTotalQty.compareTo(java.math.BigDecimal.ZERO) > 0) {
                    java.math.BigDecimal used = purchase.getUsedQuantity() != null
                            ? purchase.getUsedQuantity() : java.math.BigDecimal.ZERO;
                    purchase.setUsedQuantity(used.add(pickedTotalQty));
                }
                materialPurchaseService.updateById(purchase);
                try {
                    if (StringUtils.hasText(purchase.getOrderId())) {
                        helper.recomputeAndUpdateMaterialArrivalRate(purchase.getOrderId(), productionOrderOrchestrator);
                    }
                } catch (Exception e) {
                    log.warn("confirmPickingOutbound: 同步订单面料到货率失败, purchaseId={}", associatedPurchaseId, e);
                }
            }
        }
        return purchase;
    }

    // ──────────────────────────────────────────────────────────────
    // 撤销出库单
    // ──────────────────────────────────────────────────────────────

    /**
     * 撤销出库单（主管以上权限）
     * 回退库存，恢复采购任务状态，需填写备注原因
     * @param body { pickingId, reason }
     */
    // D-001 修复：移除 Helper 层 @Transactional（调用方 MaterialPurchaseOrchestrator.cancelPicking 已有事务保护）
    public Map<String, Object> cancelPicking(Map<String, Object> body) {
        String pickingId = ParamUtils.toTrimmedString(body == null ? null : body.get("pickingId"));
        String reason = ParamUtils.toTrimmedString(body == null ? null : body.get("reason"));

        if (!StringUtils.hasText(pickingId)) throw new IllegalArgumentException("出库单ID不能为空");
        if (!StringUtils.hasText(reason)) throw new IllegalArgumentException("撤销原因不能为空");

        String currentRole = UserContext.role();
        if (currentRole == null || (!currentRole.contains("admin") && !currentRole.contains("supervisor")
                && !currentRole.contains("manager") && !currentRole.contains("主管") && !currentRole.contains("管理员"))) {
            log.warn("用户 {} 尝试撤销出库单，角色: {}", UserContext.username(), currentRole);
        }

        MaterialPicking picking = materialPickingService.getById(pickingId);
        if (picking == null || picking.getDeleteFlag() != null && picking.getDeleteFlag() == 1) {
            throw new NoSuchElementException("出库单不存在或已被删除");
        }
        com.fashion.supplychain.common.tenant.TenantAssert.assertBelongsToCurrentTenant(picking.getTenantId(), "领料出库单");
        if ("cancelled".equals(picking.getStatus())) throw new IllegalStateException("出库单已撤销，不可重复操作");

        List<MaterialPickingItem> items = materialPickingService.getItemsByPickingId(pickingId);
        boolean wasCompleted = "completed".equalsIgnoreCase(picking.getStatus());

        restoreStockForItems(items, wasCompleted);

        picking.setStatus(MaterialConstants.STATUS_CANCELLED);
        // 操作日志统一写入 t_operation_log，备注保持人工备注不变（P0：备注与操作日志分离）
        com.fashion.supplychain.common.OperationLogAppendUtil.writeLog(
                "领料出库", "撤销出库", "原因：" + reason, picking.getId(), picking.getPickingNo());
        picking.setUpdateTime(LocalDateTime.now());
        materialPickingService.updateById(picking);

        if (wasCompleted) externalFactoryDeductionHelper.rollbackMaterialDeduction(pickingId);

        // P0 财务闭环修复：撤销已完成的出库单时，反向关联的物料出库账单（MATERIAL_OUTBOUND）
        // 仅 wasCompleted=true 时才需反向（pending 状态未扣库存、未推送账单）
        if (wasCompleted) {
            reverseMaterialOutboundBills(pickingId, reason);
        }

        restoreRelatedPurchaseStatus(picking.getOrderNo(), items);

        // P2-5（D-076）：撤销已完成的出库单时回退 usedQuantity（出库确认时曾累加）
        if (wasCompleted) {
            rollbackUsedQuantityAfterCancel(picking, items);
        }

        Map<String, Object> result = new java.util.LinkedHashMap<>();
        result.put("pickingId", pickingId);
        result.put("pickingNo", picking.getPickingNo());
        result.put("status", "cancelled");
        result.put("reason", reason);
        result.put("restoredItems", items.size());
        log.info("✅ 出库单已撤销: pickingNo={}, reason={}, 回退{}项物料", picking.getPickingNo(), reason, items.size());
        return result;
    }

    private void restoreStockForItems(List<MaterialPickingItem> items, boolean wasCompleted) {
        for (MaterialPickingItem item : items) {
            if (item.getMaterialStockId() != null) {
                if (wasCompleted) {
                    materialStockService.updateStockQuantity(item.getMaterialStockId(), item.getQuantity());
                } else {
                    materialStockService.unlockStock(item.getMaterialStockId(), item.getQuantity());
                }
            }
        }
    }

    /**
     * P0 财务闭环修复：反向撤销出库单关联的物料出库账单
     * <p>
     * 出库确认时 pushMaterialOutboundBill 以 sourceType=MATERIAL_OUTBOUND、sourceId=outboundLog.id 推送账单，
     * 此处按 pickingId 反查所有关联的 MaterialOutboundLog，逐条反向账单。
     * 失败不阻塞主流程（账务异常走人工对账）。
     *
     * @param pickingId 出库单ID
     * @param reason    撤销原因
     */
    private void reverseMaterialOutboundBills(String pickingId, String reason) {
        if (billAggregationOrchestrator == null || !StringUtils.hasText(pickingId)) {
            return;
        }
        try {
            List<MaterialOutboundLog> outboundLogs = materialOutboundLogMapper.selectList(
                    new LambdaQueryWrapper<MaterialOutboundLog>()
                            .eq(MaterialOutboundLog::getPickingId, pickingId));
            if (outboundLogs == null || outboundLogs.isEmpty()) {
                log.info("[cancelPicking] 未找到关联出库日志，跳过账单反向: pickingId={}", pickingId);
                return;
            }
            String reverseReason = "取消采购领取: " + reason;
            int reversed = 0;
            for (MaterialOutboundLog outboundLog : outboundLogs) {
                if (outboundLog.getId() == null) continue;
                try {
                    billAggregationOrchestrator.reverseBySource("MATERIAL_OUTBOUND", outboundLog.getId(), reverseReason);
                    reversed++;
                } catch (Exception e) {
                    // 单条失败不中断后续反向（已结清账单需手动冲账）
                    log.warn("[cancelPicking] 账单反向失败（不阻塞主流程）: outboundLogId={}, err={}",
                            outboundLog.getId(), e.getMessage());
                }
            }
            log.info("[cancelPicking] 物料出库账单反向完成: pickingId={}, total={}, reversed={}",
                    pickingId, outboundLogs.size(), reversed);
        } catch (Exception e) {
            log.warn("[cancelPicking] 查询出库日志失败（不阻塞主流程）: pickingId={}, err={}",
                    pickingId, e.getMessage());
        }
    }

    private void restoreRelatedPurchaseStatus(String orderNo, List<MaterialPickingItem> items) {
        if (!StringUtils.hasText(orderNo)) return;
        java.util.Set<String> materialCodes = items.stream()
                .map(MaterialPickingItem::getMaterialCode)
                .filter(StringUtils::hasText)
                .collect(java.util.stream.Collectors.toSet());
        if (materialCodes.isEmpty()) return;
        materialPurchaseService.lambdaUpdate()
                .eq(MaterialPurchase::getOrderNo, orderNo)
                .in(MaterialPurchase::getMaterialCode, materialCodes)
                .eq(MaterialPurchase::getDeleteFlag, 0)
                .in(MaterialPurchase::getStatus, MaterialConstants.STATUS_COMPLETED, MaterialConstants.STATUS_AWAITING_CONFIRM,
                        MaterialConstants.STATUS_PARTIAL, MaterialConstants.STATUS_PARTIAL_ARRIVAL,
                        MaterialConstants.STATUS_WAREHOUSE_PENDING)
                .set(MaterialPurchase::getStatus, MaterialConstants.STATUS_PENDING)
                .set(MaterialPurchase::getReceivedTime, null)
                .set(MaterialPurchase::getReceiverId, null)
                .set(MaterialPurchase::getReceiverName, null)
                .set(MaterialPurchase::getUpdateTime, LocalDateTime.now())
                .update();
        // 注意：不清零 arrivedQuantity —— 到货量是入库侧的事实记录，
        // 撤销领料出库不应破坏真实到货数据（旧逻辑按 orderNo+materialCode 批量清零，
        // 会误伤 smartReceiveAll 产生的同物料补采单）
    }

    /**
     * P2-5（D-076）：撤销出库单时回退出库确认时累加的 usedQuantity。
     * 按 picking.purchaseId 精确定位（不按 orderNo+materialCode，防误伤同物料补采单），
     * 下限 0，失败不阻断主流程。
     */
    private void rollbackUsedQuantityAfterCancel(MaterialPicking picking, List<MaterialPickingItem> items) {
        try {
            String purchaseId = picking.getPurchaseId();
            if (!StringUtils.hasText(purchaseId) && StringUtils.hasText(picking.getRemark())
                    && picking.getRemark().contains("purchaseId=")) {
                purchaseId = picking.getRemark().substring(
                        picking.getRemark().indexOf("purchaseId=") + "purchaseId=".length()).trim();
            }
            if (!StringUtils.hasText(purchaseId)) return;
            // D-414：领料数量已是 BigDecimal，按小数汇总
            java.math.BigDecimal pickedQty = items.stream()
                    .map(MaterialPickingItem::getQuantity)
                    .filter(q -> q != null && q.compareTo(java.math.BigDecimal.ZERO) > 0)
                    .reduce(java.math.BigDecimal.ZERO, java.math.BigDecimal::add);
            if (pickedQty.compareTo(java.math.BigDecimal.ZERO) <= 0) return;
            MaterialPurchase purchase = materialPurchaseService.lambdaQuery()
                    .eq(MaterialPurchase::getId, purchaseId)
                    .eq(MaterialPurchase::getTenantId, UserContext.tenantId())
                    .one();
            if (purchase == null) return;
            java.math.BigDecimal used = purchase.getUsedQuantity() != null
                    ? purchase.getUsedQuantity() : java.math.BigDecimal.ZERO;
            java.math.BigDecimal next = used.subtract(pickedQty).max(java.math.BigDecimal.ZERO);
            if (next.compareTo(used) != 0) {
                materialPurchaseService.lambdaUpdate()
                        .eq(MaterialPurchase::getId, purchaseId)
                        .set(MaterialPurchase::getUsedQuantity, next)
                        .set(MaterialPurchase::getUpdateTime, LocalDateTime.now())
                        .update();
                if (StringUtils.hasText(purchase.getOrderId())) {
                    helper.recomputeAndUpdateMaterialArrivalRate(purchase.getOrderId(), productionOrderOrchestrator);
                }
                log.info("[cancelPicking] 已回退领料量: purchaseId={}, used {} -> {}", purchaseId, used, next);
            }
        } catch (Exception e) {
            log.warn("[cancelPicking] 回退 usedQuantity 失败（不阻塞主流程）: pickingId={}, err={}",
                    picking.getId(), e.getMessage());
        }
    }

    // ──────────────────────────────────────────────────────────────
    // 内部辅助方法
    // ──────────────────────────────────────────────────────────────

    private void syncPickupRecordAfterOutbound(
            MaterialPicking picking,
            MaterialPurchase purchase,
            List<MaterialPickingItem> items,
            BigDecimal pickedTotalQty) {
        if (picking == null || pickedTotalQty == null || pickedTotalQty.compareTo(BigDecimal.ZERO) <= 0
                || items == null || items.isEmpty()) {
            return;
        }

        MaterialPurchasePickingSupport.FactorySnapshot factorySnapshot = resolveFactorySnapshot(purchase, picking);

        for (MaterialPickingItem item : items) {
            String itemSyncRemark = buildPickupRemark(picking, purchase) + "|itemId=" + item.getId();
            if (existsAutoSyncedPickupRecord(itemSyncRemark)) {
                log.info("syncPickupRecordAfterOutbound: 跳过重复同步, pickingId={}, itemId={}",
                        picking.getId(), item.getId());
                continue;
            }

            BigDecimal unitPrice = item.getUnitPrice() != null ? item.getUnitPrice()
                    : (purchase != null ? purchase.getUnitPrice() : null);

            Map<String, Object> body = new LinkedHashMap<>();
            body.put("pickupType", resolvePickupType(purchase, picking));
            body.put("movementType", "OUTBOUND");
            body.put("sourceType", "PICKING_OUTBOUND");
            body.put("usageType", resolveUsageType(purchase, picking));
            body.put("sourceRecordId", picking.getId());
            body.put("sourceDocumentNo", picking.getPickingNo());
            body.put("factoryId", factorySnapshot.factoryId);
            body.put("factoryName", factorySnapshot.factoryName);
            body.put("factoryType", factorySnapshot.factoryType);
            body.put("orderNo", purchase != null ? purchase.getOrderNo() : picking.getOrderNo());
            body.put("styleNo", purchase != null ? purchase.getStyleNo() : picking.getStyleNo());
            body.put("materialId", item.getMaterialId() != null ? item.getMaterialId()
                    : (purchase != null ? purchase.getMaterialId() : null));
            body.put("materialCode", item.getMaterialCode() != null ? item.getMaterialCode()
                    : (purchase != null ? purchase.getMaterialCode() : null));
            body.put("materialName", item.getMaterialName() != null ? item.getMaterialName()
                    : (purchase != null ? purchase.getMaterialName() : null));
            body.put("materialType", item.getMaterialType() != null ? item.getMaterialType()
                    : (purchase != null ? purchase.getMaterialType() : null));
            body.put("color", item.getColor() != null ? item.getColor()
                    : (purchase != null ? purchase.getColor() : null));
            body.put("specification", item.getSpecification() != null ? item.getSpecification()
                    : (purchase != null ? purchase.getSpecifications() : null));
            body.put("fabricComposition", item.getFabricComposition() != null ? item.getFabricComposition()
                    : (purchase != null ? purchase.getFabricComposition() : null));
            body.put("fabricWidth", item.getFabricWidth() != null ? item.getFabricWidth()
                    : (purchase != null ? purchase.getFabricWidth() : null));
                body.put("fabricWeight", purchase != null ? purchase.getFabricWeight() : null);
            body.put("unit", item.getUnit() != null ? item.getUnit()
                    : (purchase != null ? purchase.getUnit() : null));
            body.put("quantity", item.getQuantity() != null ? item.getQuantity() : 0);
            body.put("unitPrice", unitPrice);
            body.put("receiverId", picking.getPickerId());
            body.put("receiverName", picking.getPickerName());
            body.put("issuerId", UserContext.userId());
            body.put("issuerName", UserContext.username());
            body.put("warehouseLocation", item.getWarehouseLocation());
            body.put("remark", itemSyncRemark);

            try {
                materialPickupOrchestrator.create(body);
            } catch (Exception e) {
                log.warn("syncPickupRecordAfterOutbound: 同步item失败, itemId={}, error={}", item.getId(), e.getMessage());
            }
        }
    }

    private boolean existsAutoSyncedPickupRecord(String syncRemark) {
        if (!StringUtils.hasText(syncRemark)) {
            return false;
        }
        Long count = materialPickupRecordMapper.selectCount(new LambdaQueryWrapper<MaterialPickupRecord>()
                .eq(MaterialPickupRecord::getDeleteFlag, 0)
                .eq(MaterialPickupRecord::getRemark, syncRemark)
                .last("LIMIT 1"));
        return count != null && count > 0;
    }

    private String resolvePickupType(MaterialPurchase purchase, MaterialPicking picking) {
        if (picking != null && StringUtils.hasText(picking.getPickupType())) {
            return picking.getPickupType().trim();
        }
        if (purchase == null) {
            return "INTERNAL";
        }

        String factoryType = purchase.getFactoryType();
        if (!StringUtils.hasText(factoryType) && StringUtils.hasText(purchase.getOrderId())) {
            ProductionOrder order = productionOrderService.getById(purchase.getOrderId().trim());
            if (order != null) {
                factoryType = order.getFactoryType();
            }
        }

        return StringUtils.hasText(factoryType) && "EXTERNAL".equalsIgnoreCase(factoryType.trim())
                ? "EXTERNAL"
                : "INTERNAL";
    }

    private String resolvePickupType(MaterialPurchase purchase) {
        return resolvePickupType(purchase, null);
    }

    private String resolveUsageType(MaterialPurchase purchase, MaterialPicking picking) {
        if (picking != null && StringUtils.hasText(picking.getUsageType())) {
            return picking.getUsageType().trim();
        }
        if (purchase == null || !StringUtils.hasText(purchase.getSourceType())) {
            return "BULK";
        }
        String sourceType = purchase.getSourceType().trim().toLowerCase();
        if ("sample".equals(sourceType)) {
            return "SAMPLE";
        }
        if ("stock".equals(sourceType)) {
            return "STOCK";
        }
        return "BULK";
    }

    private String resolveUsageType(MaterialPurchase purchase) {
        return resolveUsageType(purchase, null);
    }

    private String buildPickupRemark(MaterialPicking picking, MaterialPurchase purchase) {
        String sourceType = purchase == null ? null : purchase.getSourceType();
        String factoryType = purchase == null ? null : purchase.getFactoryType();
        String orderBizType = purchase == null ? null : purchase.getOrderBizType();

        if ((!StringUtils.hasText(factoryType) || !StringUtils.hasText(orderBizType))
                && purchase != null && StringUtils.hasText(purchase.getOrderId())) {
            ProductionOrder order = productionOrderService.getById(purchase.getOrderId().trim());
            if (order != null) {
                if (!StringUtils.hasText(factoryType)) {
                    factoryType = order.getFactoryType();
                }
                if (!StringUtils.hasText(orderBizType)) {
                    orderBizType = order.getOrderBizType();
                }
            }
        }

        return "AUTO_PICKUP_SYNC"
                + "|sourceType=" + (StringUtils.hasText(sourceType) ? sourceType.trim() : "unknown")
                + "|factoryType=" + (StringUtils.hasText(factoryType) ? factoryType.trim() : "unknown")
                + "|orderBizType=" + (StringUtils.hasText(orderBizType) ? orderBizType.trim() : "unknown")
                + "|purchaseId=" + (purchase != null && StringUtils.hasText(purchase.getId()) ? purchase.getId().trim() : "")
                + "|purchaseNo=" + (purchase != null && StringUtils.hasText(purchase.getPurchaseNo()) ? purchase.getPurchaseNo().trim() : "")
                + "|pickingId=" + (picking != null && StringUtils.hasText(picking.getId()) ? picking.getId().trim() : "")
                + "|pickingNo=" + (picking != null && StringUtils.hasText(picking.getPickingNo()) ? picking.getPickingNo().trim() : "");
    }

    private void recordOutboundLog(MaterialPicking picking, MaterialPickingItem item, MaterialStock stock, LocalDateTime outboundTime) {
        MaterialPurchasePickingSupport.FactorySnapshot factorySnapshot = resolveFactorySnapshot(null, picking);
        MaterialOutboundLog outboundLog = new MaterialOutboundLog();
        outboundLog.setStockId(stock != null ? stock.getId() : item.getMaterialStockId());
        outboundLog.setOutboundNo(picking.getPickingNo());
        outboundLog.setSourceType("PICKING_OUTBOUND");
        outboundLog.setPickupType(resolvePickupType(null, picking));
        outboundLog.setUsageType(resolveUsageType(null, picking));
        outboundLog.setOrderId(picking.getOrderId());
        outboundLog.setOrderNo(picking.getOrderNo());
        outboundLog.setStyleId(picking.getStyleId());
        outboundLog.setStyleNo(picking.getStyleNo());
        outboundLog.setFactoryId(factorySnapshot.factoryId);
        outboundLog.setFactoryName(factorySnapshot.factoryName);
        outboundLog.setFactoryType(factorySnapshot.factoryType);
        outboundLog.setPickingId(picking.getId());
        outboundLog.setPickingNo(picking.getPickingNo());
        outboundLog.setMaterialCode(stock != null ? stock.getMaterialCode() : item.getMaterialCode());
        outboundLog.setMaterialName(stock != null ? stock.getMaterialName() : item.getMaterialName());
        outboundLog.setQuantity(item.getQuantity());
        outboundLog.setOperatorId(StringUtils.hasText(UserContext.userId()) ? UserContext.userId() : picking.getPickerId());
        outboundLog.setOperatorName(StringUtils.hasText(UserContext.username()) ? UserContext.username() : picking.getPickerName());
        outboundLog.setReceiverId(picking.getPickerId());
        outboundLog.setReceiverName(picking.getPickerName());
        outboundLog.setWarehouseLocation(stock != null ? stock.getLocation() : null);
        outboundLog.setRemark("仓库确认出库|pickingNo=" + picking.getPickingNo());
        outboundLog.setOutboundTime(outboundTime);
        outboundLog.setCreateTime(outboundTime);
        outboundLog.setDeleteFlag(0);
        materialOutboundLogMapper.insert(outboundLog);
        pushMaterialOutboundBill(outboundLog, stock, item, picking);

        if (stock != null && StringUtils.hasText(stock.getId())) {
            MaterialStock patch = new MaterialStock();
            patch.setId(stock.getId());
            patch.setLastOutboundDate(outboundTime);
            patch.setUpdateTime(outboundTime);
            materialStockService.updateById(patch);
        }
    }

    private void pushMaterialOutboundBill(
            MaterialOutboundLog outboundLog,
            MaterialStock stock,
            MaterialPickingItem item,
            MaterialPicking picking) {
        // D-133：停用「物料出库自动推应付账单」——供应商的物料款已由 采购→入库→物料对账 链路统一产生应付，
        // 此处再推一笔会造成供应商重复付款；外发工厂的面料费按方案A走领料扣款（applyMaterialDeduction），
        // 不存在"应付工厂面料款"。保留方法与调用点仅作历史追溯说明。
        if (log.isInfoEnabled()) {
            log.info("[MaterialOutbound] 物料出库不再自动推应付账单(D-133 单一事实源收敛): outboundNo={}, material={}, qty={}",
                    outboundLog != null ? outboundLog.getOutboundNo() : null,
                    item != null ? item.getMaterialCode() : null,
                    item != null ? item.getQuantity() : null);
        }
    }

    private MaterialPurchasePickingSupport.FactorySnapshot resolveFactorySnapshot(MaterialPurchase purchase, MaterialPicking picking) {
        MaterialPurchasePickingSupport.FactorySnapshot snapshot = new MaterialPurchasePickingSupport.FactorySnapshot();
        if (purchase != null) {
            snapshot.factoryName = purchase.getFactoryName();
            snapshot.factoryType = purchase.getFactoryType();
        }
        String orderId = purchase != null ? purchase.getOrderId() : null;
        String orderNo = purchase != null ? purchase.getOrderNo() : null;
        if (picking != null) {
            if (!StringUtils.hasText(orderId)) {
                orderId = picking.getOrderId();
            }
            if (!StringUtils.hasText(orderNo)) {
                orderNo = picking.getOrderNo();
            }
        }
        ProductionOrder order = null;
        if (StringUtils.hasText(orderId)) {
            order = productionOrderService.getById(orderId.trim());
        }
        if (order == null && StringUtils.hasText(orderNo)) {
            order = productionOrderService.lambdaQuery()
                    .eq(ProductionOrder::getOrderNo, orderNo.trim())
                    .eq(ProductionOrder::getDeleteFlag, 0)
                    .last("LIMIT 1")
                    .one();
        }
        if (order != null) {
            snapshot.factoryId = order.getFactoryId();
            if (!StringUtils.hasText(snapshot.factoryName)) {
                snapshot.factoryName = order.getFactoryName();
            }
            if (!StringUtils.hasText(snapshot.factoryType)) {
                snapshot.factoryType = order.getFactoryType();
            }
        }
        if (!StringUtils.hasText(snapshot.factoryType) && purchase != null && StringUtils.hasText(purchase.getFactoryType())) {
            snapshot.factoryType = purchase.getFactoryType().trim();
        }
        if (!StringUtils.hasText(snapshot.factoryName) && purchase != null && StringUtils.hasText(purchase.getFactoryName())) {
            snapshot.factoryName = purchase.getFactoryName().trim();
        }
        return snapshot;
    }

}
