package com.fashion.supplychain.production.helper;
import java.math.BigDecimal;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.function.Supplier;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.fashion.supplychain.common.ParamUtils;
import com.fashion.supplychain.common.UserContext;
import com.fashion.supplychain.common.constant.MaterialConstants;
import com.fashion.supplychain.finance.orchestration.MaterialReconciliationOrchestrator;
import com.fashion.supplychain.production.entity.MaterialPurchase;
import com.fashion.supplychain.production.orchestration.MaterialPurchaseOrchestratorHelper;
import com.fashion.supplychain.production.orchestration.MaterialQualityIssueOrchestrator;
import com.fashion.supplychain.production.orchestration.ProductionOrderOrchestrator;
import com.fashion.supplychain.production.service.MaterialPurchaseService;
import com.fashion.supplychain.production.service.MaterialPickingService;
import com.fashion.supplychain.production.service.ProductionOrderScanRecordDomainService;
import com.fashion.supplychain.production.service.ProductionOrderService;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

@Component
@Slf4j
@RequiredArgsConstructor
public class MaterialPurchaseStatusHelper {

    private final MaterialPurchaseService materialPurchaseService;

    private final ProductionOrderService productionOrderService;

    private final ProductionOrderOrchestrator productionOrderOrchestrator;

    private final ProductionOrderScanRecordDomainService scanRecordDomainService;

    private final MaterialReconciliationOrchestrator materialReconciliationOrchestrator;

    private final MaterialPurchaseOrchestratorHelper helper;

    private final MaterialQualityIssueOrchestrator materialQualityIssueOrchestrator;

    private final MaterialPickingService materialPickingService;


    private final com.fashion.supplychain.production.service.SysNoticeService sysNoticeService;

    private final com.fashion.supplychain.production.orchestration.MaterialInboundOrchestrator materialInboundOrchestrator;

    private final com.fashion.supplychain.warehouse.orchestration.MaterialPickupOrchestrator materialPickupOrchestrator;

    private final com.fashion.supplychain.production.service.MaterialStockService materialStockService;

    private final MaterialPurchaseSyncHelper materialPurchaseSyncHelper;

    private final MaterialPurchaseLogAppendHelper logAppendHelper;

    public MaterialPurchase receive(Map<String, Object> body) {
        String purchaseId = body == null ? null
                : (body.get("purchaseId") == null ? null : String.valueOf(body.get("purchaseId")));
        String receiverIdValue = body == null ? null
                : (body.get("receiverId") == null ? null : String.valueOf(body.get("receiverId")));
        String receiverNameValue = body == null ? null
                : (body.get("receiverName") == null ? null : String.valueOf(body.get("receiverName")));

        if (!StringUtils.hasText(purchaseId)) {
            throw new IllegalArgumentException("参数错误");
        }
        if (!StringUtils.hasText(receiverIdValue) && !StringUtils.hasText(receiverNameValue)) {
            throw new IllegalArgumentException("领取人ID或姓名不能为空");
        }

        MaterialPurchase purchase = getPurchaseWithTenant(purchaseId);
        if (purchase == null || (purchase.getDeleteFlag() != null && purchase.getDeleteFlag() != 0)) {
            throw new NoSuchElementException("采购任务不存在");
        }

        // D-104：支持弹窗内编辑采购数量（可选 quantity，>0 且与原值不同时先更新再领取）
        java.math.BigDecimal editedQty = parseEditedQuantity(body);
        if (editedQty != null
                && (purchase.getPurchaseQuantity() == null || editedQty.compareTo(purchase.getPurchaseQuantity()) != 0)) {
            boolean updatedQty = materialPurchaseService.update(
                    new LambdaUpdateWrapper<MaterialPurchase>()
                            .set(MaterialPurchase::getPurchaseQuantity, editedQty)
                            .eq(MaterialPurchase::getId, purchaseId)
                            .eq(MaterialPurchase::getTenantId, UserContext.tenantId()));
            if (!updatedQty) {
                throw new IllegalStateException("采购数量更新失败");
            }
            purchase.setPurchaseQuantity(editedQty);
        }

        String rid = helper.safe(receiverIdValue);
        String rname = helper.safe(receiverNameValue);
        validateReceivePermission(purchase, rid, rname);

        boolean ok = this.receiveAndSync(purchaseId,
                StringUtils.hasText(rid) ? rid : null,
                StringUtils.hasText(rname) ? rname : null);
        if (!ok) {
            handleReceiveFailure(purchaseId, rid, rname);
        }

        MaterialPurchase updated = getPurchaseWithTenant(purchaseId);
        if (updated == null) {
            throw new IllegalStateException("领取失败");
        }
        if (updated.getUpdateTime() == null) {
            updated.setUpdateTime(LocalDateTime.now());
        }
        sendReceiveNotice(updated, rid, rname);
        try {
            logAppendHelper.appendReceive(purchaseId, rname);
        } catch (Exception e) {
            log.warn("[采购领取] 写日志失败（不阻断）: {}", e.getMessage());
        }
        return updated;
    }

    private void validateReceivePermission(MaterialPurchase purchase, String rid, String rname) {
        String status = purchase.getStatus() == null ? "" : purchase.getStatus().trim();
        String normalizedStatus = status.toLowerCase();
        if (MaterialConstants.STATUS_COMPLETED.equals(normalizedStatus) || MaterialConstants.STATUS_CANCELLED.equals(normalizedStatus)) {
            throw new IllegalStateException("该采购任务已结束，无法领取");
        }

        String existingReceiverId = purchase.getReceiverId() == null ? "" : purchase.getReceiverId().trim();
        String existingReceiverName = purchase.getReceiverName() == null ? "" : purchase.getReceiverName().trim();

        boolean alreadyReceived = !MaterialConstants.STATUS_PENDING.equals(normalizedStatus) && StringUtils.hasText(normalizedStatus);
        if (alreadyReceived) {
            boolean isSame = false;
            if (!rid.isEmpty() && !existingReceiverId.isEmpty()) {
                isSame = Objects.equals(rid, existingReceiverId);
            } else if (!rname.isEmpty() && !existingReceiverName.isEmpty()) {
                isSame = Objects.equals(rname, existingReceiverName);
            }
            if (!isSame) {
                String otherName = StringUtils.hasText(existingReceiverName) ? existingReceiverName : "他人";
                throw new IllegalStateException("该任务已被「" + otherName + "」领取，无法重复领取");
            }
        }
    }

    private void handleReceiveFailure(String purchaseId, String rid, String rname) {
        MaterialPurchase latest = getPurchaseWithTenant(purchaseId);
        if (latest != null) {
            String latestReceiverName = helper.safe(latest.getReceiverName());
            String latestReceiverId = helper.safe(latest.getReceiverId());
            boolean isSameNow = false;
            if (!rid.isEmpty() && !latestReceiverId.isEmpty()) {
                isSameNow = Objects.equals(rid, latestReceiverId);
            } else if (!rname.isEmpty() && !latestReceiverName.isEmpty()) {
                isSameNow = Objects.equals(rname, latestReceiverName);
            }
            if (!isSameNow && !latestReceiverName.isEmpty()) {
                throw new IllegalStateException("该任务已被「" + latestReceiverName + "」领取，无法重复领取");
            }
        }
        throw new IllegalStateException("领取失败");
    }

    private void sendReceiveNotice(MaterialPurchase updated, String rid, String rname) {
        try {
            Long tenantId = UserContext.tenantId();
            String orderNo = updated.getOrderNo() != null ? updated.getOrderNo() : "";
            String materialName = updated.getMaterialName() != null ? updated.getMaterialName() : "物料";
            String receiver = rname != null && !rname.isEmpty() ? rname : rid;
            String toName = receiver;
            if (StringUtils.hasText(updated.getOrderId())) {
                com.fashion.supplychain.production.entity.ProductionOrder order = productionOrderService.getById(updated.getOrderId());
                if (order != null && StringUtils.hasText(order.getMerchandiser())) {
                    toName = order.getMerchandiser();
                }
            }
            com.fashion.supplychain.production.entity.SysNotice notice = new com.fashion.supplychain.production.entity.SysNotice();
            notice.setTenantId(tenantId);
            notice.setToName(toName);
            notice.setFromName(receiver);
            notice.setOrderNo(orderNo);
            notice.setTitle("📦 采购已领取 — " + materialName);
            notice.setContent(String.format("%s 已领取采购任务「%s」%s，请及时跟进到货进度。",
                receiver, materialName, orderNo.isEmpty() ? "" : "（订单 " + orderNo + "）"));
            notice.setNoticeType("procurement_received");
            notice.setIsRead(0);
            notice.setCreatedAt(LocalDateTime.now());
            sysNoticeService.save(notice);
        } catch (Exception e) {
            log.warn("[采购领取] 发送通知失败: {}", e.getMessage());
        }
    }

    /**
     * 批量领取采购任务（合并采购一键领取）
     * @param body 包含 purchaseIds(数组), receiverId, receiverName
     * @return 领取结果
     */
    public Map<String, Object> batchReceive(Map<String, Object> body) {
        List<String> purchaseIds = helper.coerceStringList(body == null ? null : body.get("purchaseIds"));
        String receiverId = body == null ? null
                : (body.get("receiverId") == null ? null : String.valueOf(body.get("receiverId")));
        String receiverName = body == null ? null
                : (body.get("receiverName") == null ? null : String.valueOf(body.get("receiverName")));

        if (purchaseIds.isEmpty()) {
            throw new IllegalArgumentException("采购任务ID列表不能为空");
        }
        if (!StringUtils.hasText(receiverId) && !StringUtils.hasText(receiverName)) {
            throw new IllegalArgumentException("领取人ID或姓名不能为空");
        }

        String rid = helper.safe(receiverId);
        String rname = helper.safe(receiverName);

        int successCount = 0;
        int skipCount = 0;
        List<String> failMessages = new ArrayList<>();

        List<String> validIds = purchaseIds.stream()
                .filter(id -> StringUtils.hasText(id))
                .map(String::trim)
                .distinct()
                .toList();
        Map<String, MaterialPurchase> purchaseMap = validIds.isEmpty()
                ? Map.of()
                : materialPurchaseService.listByIds(validIds).stream()
                        .collect(java.util.stream.Collectors.toMap(p -> String.valueOf(p.getId()).trim(), p -> p, (a, b) -> a));

        for (String pid : validIds) {
            try {
                String outcome = processBatchReceiveItem(pid, purchaseMap.get(pid), rid, rname);
                if ("success".equals(outcome)) {
                    successCount++;
                } else if ("skip".equals(outcome)) {
                    skipCount++;
                }
            } catch (Exception e) {
                failMessages.add("采购单 " + pid + ": " + (e.getMessage() != null ? e.getMessage() : "领取失败"));
            }
        }

        Map<String, Object> result = new java.util.LinkedHashMap<>();
        result.put("successCount", successCount);
        result.put("skipCount", skipCount);
        result.put("failCount", failMessages.size());
        result.put("failMessages", failMessages);
        result.put("totalRequested", purchaseIds.size());
        try {
            logAppendHelper.appendBatchReceive(validIds, rname, successCount, skipCount);
        } catch (Exception e) {
            log.warn("[批量领取] 写日志失败（不阻断）: {}", e.getMessage());
        }
        return result;
    }

    private String processBatchReceiveItem(String pid, MaterialPurchase purchase, String rid, String rname) {
        if (purchase == null || (purchase.getDeleteFlag() != null && purchase.getDeleteFlag() != 0)) {
            return "skip";
        }
        String st = purchase.getStatus() == null ? "" : purchase.getStatus().trim().toLowerCase();
        if (MaterialConstants.STATUS_COMPLETED.equals(st) || MaterialConstants.STATUS_CANCELLED.equals(st)) {
            return "skip";
        }
        if (!MaterialConstants.STATUS_PENDING.equals(st) && StringUtils.hasText(st)) {
            String existingRid = helper.safe(purchase.getReceiverId());
            String existingRname = helper.safe(purchase.getReceiverName());
            boolean isSame = false;
            if (!rid.isEmpty() && !existingRid.isEmpty()) {
                isSame = Objects.equals(rid, existingRid);
            } else if (!rname.isEmpty() && !existingRname.isEmpty()) {
                isSame = Objects.equals(rname, existingRname);
            }
            if (!isSame) {
                return "skip";
            }
        }
        boolean ok = this.receiveAndSync(pid,
                StringUtils.hasText(rid) ? rid : null,
                StringUtils.hasText(rname) ? rname : null);
        if (!ok) {
            throw new IllegalStateException("采购单 " + (purchase.getPurchaseNo() != null ? purchase.getPurchaseNo() : pid) + " 领取失败");
        }
        return "success";
    }

    // D-001 修复：移除 Helper 层 @Transactional（调用方 MaterialPurchaseOrchestrator.returnConfirm 已有事务保护）
    public MaterialPurchase returnConfirm(Map<String, Object> body) {
        String purchaseId = body == null ? null
                : (body.get("purchaseId") == null ? null : String.valueOf(body.get("purchaseId")));
        String confirmerId = body == null ? null
                : (body.get("confirmerId") == null ? null : String.valueOf(body.get("confirmerId")));
        String confirmerName = body == null ? null
                : (body.get("confirmerName") == null ? null : String.valueOf(body.get("confirmerName")));
        java.math.BigDecimal returnQuantity = helper.coerceBigDecimal(body == null ? null : body.get("returnQuantity"));

        if (!StringUtils.hasText(purchaseId)) {
            throw new IllegalArgumentException("参数错误");
        }

        MaterialPurchase purchase = validateReturnConfirm(purchaseId, returnQuantity);
        saveEvidenceImages(purchaseId, body);

        boolean ok = this.returnConfirmAndSync(purchaseId, confirmerId, confirmerName, returnQuantity);
        if (!ok) {
            throw new IllegalStateException("回料确认失败");
        }

        MaterialPurchase updated = fetchUpdatedWithFallback(purchaseId, () -> {
            MaterialPurchase fallback = queryPurchaseSafeFields(purchaseId);
            if (fallback != null) {
                fallback.setReturnConfirmed(1);
                fallback.setReturnQuantity(returnQuantity);
                fallback.setReturnConfirmerId(confirmerId);
                fallback.setReturnConfirmerName(confirmerName);
                fallback.setReturnConfirmTime(LocalDateTime.now());
                fallback.setUpdateTime(LocalDateTime.now());
            }
            return fallback;
        });
        if (updated == null) {
            throw new IllegalStateException("回料确认失败");
        }
        if (updated.getUpdateTime() == null) {
            updated.setUpdateTime(LocalDateTime.now());
        }
        return updated;
    }

    private MaterialPurchase validateReturnConfirm(String purchaseId, java.math.BigDecimal returnQuantity) {
        MaterialPurchase purchase = materialPurchaseService.getOne(
                new LambdaQueryWrapper<MaterialPurchase>()
                        .select(MaterialPurchase::getId, MaterialPurchase::getDeleteFlag,
                                MaterialPurchase::getStatus)
                        .eq(MaterialPurchase::getId, purchaseId));
        if (purchase == null || (purchase.getDeleteFlag() != null && purchase.getDeleteFlag() != 0)) {
            throw new NoSuchElementException("采购任务不存在");
        }

        if (materialQualityIssueOrchestrator.hasOpenIssue(purchaseId)) {
            throw new IllegalStateException("当前采购仍有未处理的品质异常，处理完成后才能确认回料");
        }

        String status = purchase.getStatus() == null ? "" : purchase.getStatus().trim();
        if (MaterialConstants.STATUS_CANCELLED.equals(status)) {
            throw new IllegalStateException("该采购任务已取消，无法回料确认");
        }

        if (returnQuantity == null) {
            throw new IllegalArgumentException("请填写实际回料数量");
        }
        if (returnQuantity.compareTo(java.math.BigDecimal.ZERO) < 0) {
            throw new IllegalArgumentException("实际回料数量不能小于0");
        }
        return purchase;
    }

    private void saveEvidenceImages(String purchaseId, Map<String, Object> body) {
        Object rawUrls = body == null ? null : body.get("evidenceImageUrls");
        if (rawUrls != null) {
            String urls = String.valueOf(rawUrls).trim();
            if (!urls.isEmpty()) {
                try {
                    MaterialPurchase toUpdate = new MaterialPurchase();
                    toUpdate.setId(purchaseId);
                    toUpdate.setEvidenceImageUrls(urls);
                    materialPurchaseService.updateById(toUpdate);
                } catch (Exception e) {
                    log.warn("[returnConfirm] 保存凭证图片失败(列可能缺失): {}", e.getMessage());
                }
            }
        }
    }

    public Map<String, Object> batchReturnConfirm(Map<String, Object> body) {
        if (body == null) throw new IllegalArgumentException("参数错误");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> items = (List<Map<String, Object>>) body.get("items");
        String confirmerId = body.get("confirmerId") == null ? null : String.valueOf(body.get("confirmerId"));
        String confirmerName = body.get("confirmerName") == null ? null : String.valueOf(body.get("confirmerName"));
        String evidenceImageUrls = body.get("evidenceImageUrls") == null ? null : String.valueOf(body.get("evidenceImageUrls")).trim();

        if (items == null || items.isEmpty()) throw new IllegalArgumentException("没有可回料确认的采购任务");
        if (!StringUtils.hasText(confirmerName)) throw new IllegalArgumentException("缺少确认人信息");

        int successCount = 0;
        int failCount = 0;
        List<String> errors = new ArrayList<>();

        for (Map<String, Object> item : items) {
            String purchaseId = item.get("purchaseId") == null ? null : String.valueOf(item.get("purchaseId"));
            java.math.BigDecimal returnQuantity = helper.coerceBigDecimal(item.get("returnQuantity"));
            if (!StringUtils.hasText(purchaseId)) { failCount++; errors.add("缺少purchaseId"); continue; }

            try {
                Map<String, Object> singleBody = new java.util.HashMap<>();
                singleBody.put("purchaseId", purchaseId);
                singleBody.put("confirmerId", confirmerId);
                singleBody.put("confirmerName", confirmerName);
                singleBody.put("returnQuantity", returnQuantity);
                if (StringUtils.hasText(evidenceImageUrls)) singleBody.put("evidenceImageUrls", evidenceImageUrls);
                this.returnConfirm(singleBody);
                successCount++;
            } catch (Exception e) {
                failCount++;
                errors.add(purchaseId + ": " + e.getMessage());
            }
        }

        Map<String, Object> result = new java.util.HashMap<>();
        result.put("successCount", successCount);
        result.put("failCount", failCount);
        result.put("errors", errors);
        return result;
    }

    // D-001 修复：移除 Helper 层 @Transactional（调用方 MaterialPurchaseOrchestrator.resetReturnConfirm 已有事务保护）
    public MaterialPurchase resetReturnConfirm(Map<String, Object> body) {
        String purchaseId = body == null ? null
                : (body.get("purchaseId") == null ? null : String.valueOf(body.get("purchaseId")));
        String reason = body == null ? null : (body.get("reason") == null ? null : String.valueOf(body.get("reason")));

        if (!StringUtils.hasText(purchaseId)) {
            throw new IllegalArgumentException("参数错误");
        }
        if (!StringUtils.hasText(reason)) {
            throw new IllegalArgumentException("退回原因不能为空");
        }

        if (!UserContext.isSupervisorOrAbove()) {
            throw new AccessDeniedException("仅主管级别及以上可执行退回");
        }

        // 只查验证所需字段，避免未迁移列导致全字段SELECT 500
        MaterialPurchase purchase = materialPurchaseService.getOne(
                new LambdaQueryWrapper<MaterialPurchase>()
                        .select(MaterialPurchase::getId, MaterialPurchase::getDeleteFlag,
                                MaterialPurchase::getOrderId, MaterialPurchase::getOrderNo,
                                MaterialPurchase::getStyleId, MaterialPurchase::getStyleNo)
                        .eq(MaterialPurchase::getId, purchaseId));
        if (purchase == null || (purchase.getDeleteFlag() != null && purchase.getDeleteFlag() != 0)) {
            throw new NoSuchElementException("采购任务不存在");
        }

        UserContext ctx = UserContext.get();
        String operatorId = ctx == null ? null : ctx.getUserId();
        String operatorName = ctx == null ? null : ctx.getUsername();

        boolean ok = materialPurchaseService.resetReturnConfirm(purchaseId, reason, operatorId, operatorName);
        if (!ok) {
            throw new IllegalStateException("退回处理失败");
        }

        syncAfterResetReturnConfirm(purchaseId, purchase);
        logOrchestrationFailureAfterReset(purchaseId, purchase);

        MaterialPurchase updated = fetchUpdatedWithFallback(purchaseId, () -> {
            MaterialPurchase fallback = queryPurchaseResetSafeFields(purchaseId);
            if (fallback != null) {
                fallback.setReturnConfirmed(0);
                fallback.setUpdateTime(LocalDateTime.now());
            }
            return fallback;
        });
        if (updated == null) {
            throw new IllegalStateException("退回处理失败");
        }
        if (updated.getUpdateTime() == null) {
            updated.setUpdateTime(LocalDateTime.now());
        }
        return updated;
    }

    private void syncAfterResetReturnConfirm(String purchaseId, MaterialPurchase purchase) {
        materialPurchaseSyncHelper.syncAfterResetReturnConfirm(purchaseId, purchase);
    }

    private void logOrchestrationFailureAfterReset(String purchaseId, MaterialPurchase purchase) {
        try {
            MaterialPurchase current = getPurchaseWithTenant(purchaseId);
            if (current != null && StringUtils.hasText(current.getOrderId())) {
                helper.ensureOrderStatusProduction(current.getOrderId());
                helper.recomputeAndUpdateMaterialArrivalRate(current.getOrderId(), productionOrderOrchestrator);
            }
        } catch (Exception e) {
            log.warn("Failed to sync order state after return confirm reset: purchaseId={}", purchaseId, e);
            scanRecordDomainService.insertOrchestrationFailure(
                    purchase.getOrderId(), purchase.getOrderNo(),
                    purchase.getStyleId(), purchase.getStyleNo(),
                    "syncOrderStateAfterReturnConfirmReset",
                    e == null ? "sync order state after return confirm reset failed"
                            : ("sync order state after return confirm reset failed: " + e.getMessage()),
                    LocalDateTime.now());
        }
    }

    private MaterialPurchase queryPurchaseResetSafeFields(String purchaseId) {
        return materialPurchaseService.getOne(
                new LambdaQueryWrapper<MaterialPurchase>()
                        .select(MaterialPurchase::getId, MaterialPurchase::getPurchaseNo,
                                MaterialPurchase::getMaterialId, MaterialPurchase::getMaterialCode,
                                MaterialPurchase::getMaterialName, MaterialPurchase::getStatus,
                                MaterialPurchase::getOrderId, MaterialPurchase::getOrderNo,
                                MaterialPurchase::getStyleId, MaterialPurchase::getStyleNo,
                                MaterialPurchase::getCreateTime, MaterialPurchase::getUpdateTime,
                                MaterialPurchase::getDeleteFlag, MaterialPurchase::getTenantId)
                        .eq(MaterialPurchase::getId, purchaseId));
    }

    /**
     * 撤回采购领取（到货登记）操作
     * 将已领取/已到货的采购任务恢复为待处理状态，清空到货数量和领取人信息
     * @param body { purchaseId, reason }
     */
    public Map<String, Object> cancelReceive(Map<String, Object> body) {
        String purchaseId = ParamUtils.toTrimmedString(body == null ? null : body.get("purchaseId"));
        String reason = ParamUtils.toTrimmedString(body == null ? null : body.get("reason"));

        if (!org.springframework.util.StringUtils.hasText(purchaseId)) {
            throw new IllegalArgumentException("采购单ID不能为空");
        }
        if (!org.springframework.util.StringUtils.hasText(reason)) {
            throw new IllegalArgumentException("撤回原因不能为空");
        }

        MaterialPurchase purchase = getPurchaseWithTenant(purchaseId);
        if (purchase == null || (purchase.getDeleteFlag() != null && purchase.getDeleteFlag() == 1)) {
            throw new NoSuchElementException("采购单不存在或已删除");
        }

        String currentStatus = purchase.getStatus() == null ? "" : purchase.getStatus().trim();
        if (MaterialConstants.STATUS_PENDING.equals(currentStatus)) {
            throw new IllegalStateException("该采购单尚未领取，无需撤回");
        }
        if (MaterialConstants.STATUS_CANCELLED.equals(currentStatus)) {
            throw new IllegalStateException("该采购单已取消，不可操作");
        }
        if (purchase.getReturnConfirmed() != null && purchase.getReturnConfirmed() == 1) {
            throw new IllegalStateException("该采购单已回料确认，请走退回流程");
        }

        // 样衣采购不涉及出库单流程，跳过 MaterialPicking 查询
        if (!"sample".equals(purchase.getSourceType())) {
            // P0-2: 检查已出库的领料单（status=completed），已出库则不能撤回
            // P1-4: 用 purchaseId 查询而非 orderNo，避免同订单其他采购单的 picking 误判
            com.fashion.supplychain.production.entity.MaterialPicking completedPicking = materialPickingService.getOne(
                    new LambdaQueryWrapper<com.fashion.supplychain.production.entity.MaterialPicking>()
                            .eq(com.fashion.supplychain.production.entity.MaterialPicking::getPurchaseId, purchaseId)
                            .eq(com.fashion.supplychain.production.entity.MaterialPicking::getStatus, "completed")
                            .eq(com.fashion.supplychain.production.entity.MaterialPicking::getDeleteFlag, 0)
                            .last("LIMIT 1"), false);
            if (completedPicking != null) {
                throw new IllegalStateException("该采购单已出库（" + completedPicking.getPickingNo() + "），请先撤销出库单");
            }

            com.fashion.supplychain.production.entity.MaterialPicking pendingPicking = materialPickingService.getOne(
                    new LambdaQueryWrapper<com.fashion.supplychain.production.entity.MaterialPicking>()
                            .eq(com.fashion.supplychain.production.entity.MaterialPicking::getPurchaseId, purchaseId)
                            .eq(com.fashion.supplychain.production.entity.MaterialPicking::getStatus, "pending")
                            .eq(com.fashion.supplychain.production.entity.MaterialPicking::getDeleteFlag, 0)
                            .orderByDesc(com.fashion.supplychain.production.entity.MaterialPicking::getCreateTime)
                            .last("LIMIT 1"), false);
            if (pendingPicking != null) {
                throw new IllegalStateException("该采购单存在待确认出库单（" + pendingPicking.getPickingNo() + "），请先撤销出库单");
            }
        }

        String operator = UserContext.username();
        String existingRemark = purchase.getRemark() != null ? purchase.getRemark() : "";
        String newRemark = "【撤回采购】" + reason + " | 操作人: " + operator + (existingRemark.isEmpty() ? "" : " | 原备注: " + existingRemark);

        LambdaUpdateWrapper<MaterialPurchase> uw = new LambdaUpdateWrapper<>();
        uw.eq(MaterialPurchase::getId, purchaseId)
          .set(MaterialPurchase::getStatus, MaterialConstants.STATUS_PENDING)
          .set(MaterialPurchase::getArrivedQuantity, 0)
          .set(MaterialPurchase::getReceiverId, null)
          .set(MaterialPurchase::getReceiverName, null)
          .set(MaterialPurchase::getReceivedTime, null)
          .set(MaterialPurchase::getReturnConfirmed, 0)
          .set(MaterialPurchase::getReturnQuantity, null)
          .set(MaterialPurchase::getReturnConfirmerId, null)
          .set(MaterialPurchase::getReturnConfirmerName, null)
          .set(MaterialPurchase::getReturnConfirmTime, null)
          .set(MaterialPurchase::getRemark, newRemark)
          .set(MaterialPurchase::getUpdateTime, LocalDateTime.now());
        materialPurchaseService.update(uw);

        rollbackStockIfNeeded(purchase, purchaseId);
        syncAfterCancelReceive(purchaseId, purchase);

        Map<String, Object> result = new java.util.LinkedHashMap<>();
        result.put("purchaseId", purchaseId);
        result.put("purchaseNo", purchase.getPurchaseNo());
        result.put("materialName", purchase.getMaterialName());
        result.put("status", MaterialConstants.STATUS_PENDING);
        result.put("reason", reason);
        log.info("采购已撤回: purchaseId={}, purchaseNo={}, operator={}, reason={}",
                purchaseId, purchase.getPurchaseNo(), operator, reason);
        try {
            logAppendHelper.appendCancelReceive(purchaseId, reason);
        } catch (Exception e) {
            log.warn("[采购撤回] 写日志失败（不阻断）: {}", e.getMessage());
        }
        return result;
    }

    private void rollbackStockIfNeeded(MaterialPurchase purchase, String purchaseId) {
        BigDecimal arrivedQty = purchase.getArrivedQuantity() != null ? purchase.getArrivedQuantity() : BigDecimal.ZERO;
        if (arrivedQty.compareTo(BigDecimal.ZERO) > 0) {
            // P1-5 说明：仅 order（大货订单）/ sample（样衣采购）视为订单驱动，
            // 此处不回退库存（由订单状态机处理）；batch/stock/manual 不涉及订单库存，需回退。
            String sourceType = purchase.getSourceType();
            boolean isOrderDriven = "order".equals(sourceType) || "sample".equals(sourceType);
            if (!isOrderDriven) {
                materialStockService.decreaseStockForCancelReceive(purchase, arrivedQty);
                log.info("cancelReceive 已回退库存: purchaseId={}, qty={}", purchaseId, arrivedQty);
            }
        }
    }

    private void syncAfterCancelReceive(String purchaseId, MaterialPurchase purchase) {
        materialPurchaseSyncHelper.syncAfterCancelReceive(purchaseId, purchase);
    }

    /**
     * 确认采购完成
     * 将待确认完成(awaiting_confirm)状态的采购任务标记为已完成(completed)
     * 幂等语义：已是 completed 的直接返回成功（重复点击/网关超时重试不报错）
     * @param body { purchaseId }
     */
    // D-321b: 加事务——movementAction（入库/直用）失败时连同完成状态一起回滚，杜绝"完成了但没登记"的半截状态
    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> confirmComplete(Map<String, Object> body) {
        String purchaseId = ParamUtils.toTrimmedString(body == null ? null : body.get("purchaseId"));

        if (!org.springframework.util.StringUtils.hasText(purchaseId)) {
            throw new IllegalArgumentException("采购单ID不能为空");
        }

        MaterialPurchase purchase = getPurchaseWithTenant(purchaseId);
        if (purchase == null || (purchase.getDeleteFlag() != null && purchase.getDeleteFlag() == 1)) {
            throw new NoSuchElementException("采购单不存在或已删除");
        }

        String currentStatus = purchase.getStatus() == null ? "" : purchase.getStatus().trim();
        if (MaterialConstants.STATUS_COMPLETED.equals(currentStatus)) {
            // 幂等：已完成的直接返回成功，避免网关超时重试/重复点击报错
            Map<String, Object> skipped = new java.util.LinkedHashMap<>();
            skipped.put("purchaseId", purchaseId);
            skipped.put("purchaseNo", purchase.getPurchaseNo());
            skipped.put("materialName", purchase.getMaterialName());
            skipped.put("status", MaterialConstants.STATUS_COMPLETED);
            skipped.put("alreadyCompleted", true);
            return skipped;
        }
        if (MaterialConstants.STATUS_CANCELLED.equals(currentStatus)) {
            throw new IllegalStateException("该采购单已取消，无法确认完成");
        }
        // D-321b/D-890：movementAction 必须提前到状态门控之前解析。
        // 「登记到货→直采使用」的行状态通常是 received/partial/partial_arrival（未到齐），
        // 旧门控只放行 awaiting_confirm → 直采使用在刚领取的行上必报
        // "仅待确认状态可确认完成"（单条与批量同源的隐性缺陷）。
        // 放宽仅限 movementAction=direct_use（到货登记流）；不带 movementAction 的旧
        // 「确认完成」入口（小程序 / 确认完成按钮 / movementAction=none 不下发）维持严格口径。
        String movementAction = ParamUtils.toTrimmedString(body == null ? null : body.get("movementAction"));
        boolean directUseFromArrival = "direct_use".equals(movementAction)
                && (MaterialConstants.STATUS_RECEIVED.equals(currentStatus)
                    || MaterialConstants.STATUS_PARTIAL.equals(currentStatus)
                    || MaterialConstants.STATUS_PARTIAL_ARRIVAL.equals(currentStatus));
        if (!MaterialConstants.STATUS_AWAITING_CONFIRM.equals(currentStatus) && !directUseFromArrival) {
            throw new IllegalStateException("仅待确认状态可确认完成，当前状态: " + currentStatus);
        }

        String operator = UserContext.username();

        LambdaUpdateWrapper<MaterialPurchase> uw = new LambdaUpdateWrapper<>();
        uw.eq(MaterialPurchase::getId, purchaseId)
          .eq(MaterialPurchase::getStatus, currentStatus)
          .set(MaterialPurchase::getStatus, MaterialConstants.STATUS_COMPLETED)
          .set(MaterialPurchase::getUpdateTime, LocalDateTime.now());
        // D-273：确认完成 = 人工背书"这批货齐了"。到货量为 0 时按采购数量回写——
        // 新采购流（购物车/智能采购）不走入库登记，arrivedQuantity 一直是 0，
        // 对账按"有效到货量>0"判定会把这批完成单全部挡在账外。
        java.math.BigDecimal pq = purchase.getPurchaseQuantity();
        BigDecimal currentArrived = purchase.getArrivedQuantity() == null ? BigDecimal.ZERO : purchase.getArrivedQuantity();
        // D-890：直采使用的登记到货带 movementQuantity = 本次实际到货量，
        // 大于已到货量时精确回写（否则 2.04 米只到货 2 米却被 D-273 兜底成"全到齐"）；
        // 未带数量或不大于已到货量时维持 D-273 兜底口径。
        BigDecimal directUseQty = directUseFromArrival ? parseMovementQuantity(body) : null;
        // D-925：已有实物证据（到货量或已领用量）时，确认完成**不得把到货量虚增到采购量**。
        // 仓库路径下 arrivedQuantity 恒为 0、usedQuantity 才是实物事实，旧逻辑「arrived=0 就
        // 回写 pq」会把「领了 1 米」的采购单记成「到货 100 米」：成本按 100 米算、
        // 到货率 100%、对账金额虚高。改为按 max(到货, 已领用) 回写真实数量。
        // 只有到货量与已领用量都为 0（纯人工背书、无任何实物登记）时才沿用 D-273 口径。
        BigDecimal currentUsed = purchase.getUsedQuantity() == null ? BigDecimal.ZERO : purchase.getUsedQuantity();
        BigDecimal evidence = currentArrived.max(currentUsed).max(BigDecimal.ZERO);
        if (directUseQty != null && directUseQty.compareTo(evidence) > 0) {
            uw.set(MaterialPurchase::getArrivedQuantity, directUseQty);
            uw.set(MaterialPurchase::getActualArrivalDate, LocalDateTime.now());
        } else if (evidence.compareTo(BigDecimal.ZERO) > 0) {
            if (evidence.compareTo(currentArrived) != 0) {
                uw.set(MaterialPurchase::getArrivedQuantity, evidence);
            }
            uw.set(MaterialPurchase::getActualArrivalDate, LocalDateTime.now());
        } else if (pq != null && pq.compareTo(BigDecimal.ZERO) > 0) {
            uw.set(MaterialPurchase::getArrivedQuantity, pq);
            uw.set(MaterialPurchase::getActualArrivalDate, LocalDateTime.now());
        }
        materialPurchaseService.update(uw);

        MaterialPurchase updated = getPurchaseWithTenant(purchaseId);
        if (updated != null) {
            syncAfterPurchaseChanged(updated);
            tryMarkOrderProcurementComplete(updated);
        }

        Map<String, Object> result = new java.util.LinkedHashMap<>();
        result.put("purchaseId", purchaseId);
        result.put("purchaseNo", purchase.getPurchaseNo());
        result.put("materialName", purchase.getMaterialName());
        result.put("status", MaterialConstants.STATUS_COMPLETED);
        log.info("采购已确认完成: purchaseId={}, purchaseNo={}, operator={}",
                purchaseId, purchase.getPurchaseNo(), operator);
        try {
            logAppendHelper.appendConfirmComplete(purchaseId);
        } catch (Exception e) {
            log.warn("[采购确认完成] 写日志失败（不阻断）: {}", e.getMessage());
        }
        // D-321b: 物料去向选择——入库到仓库 / 直接使用，均写入物料仓储出入库流水；
        // 不传 movementAction 时维持原行为（仅完成，向后兼容小程序等旧调用方）。
        // movementAction 已在状态门控前解析（D-890）：movementAction=inbound 时，下面的
        // inboundOnComplete 会触发 syncFromInbound 自动生成物料对账，这里再 upsertFromPurchaseId
        // 会同一次入库记两条对账（重复根因）。

        // D-264：确认完成即生成/更新物料对账——对账编排器此前只注入未调用，
        // 内部工厂采购完成后从不入对账，全靠手动"补生成"兜底（用户："最近都没有进去"）
        // 注意：仅当不走「入库」时才在此生成；走「入库」时由入库同步（syncFromInbound）统一记对账，
        // 避免同一入库事件被双路径各记一条、导致物料对账多行。
        if (!"inbound".equals(movementAction)) {
            try {
                materialReconciliationOrchestrator.upsertFromPurchaseId(purchaseId);
            } catch (Exception e) {
                log.warn("[采购确认完成] 生成物料对账失败（不阻断，可用补生成兜底）: purchaseId={}, error={}",
                        purchaseId, e.getMessage());
            }
        }
        if (StringUtils.hasText(movementAction)) {
            applyMovementAction(fetchUpdatedWithFallback(purchaseId,
                    () -> queryPurchaseSafeFields(purchaseId)), movementAction, body, result);
        }
        return result;
    }

    /**
     * D-321b: 确认完成后的物料去向落账。
     * inbound: 登记入库单+库存+流水（复用 MaterialInboundOrchestrator，自动按剩余可入库量封顶）；
     * direct_use: 不经过仓库，记一条 OUTBOUND 采购直用流水（库存不动，台账留痕）。
     */
    private void applyMovementAction(MaterialPurchase purchase, String movementAction,
                                     Map<String, Object> body, Map<String, Object> result) {
        if (purchase == null) {
            throw new IllegalStateException("采购单查询失败，无法登记物料去向");
        }
        java.math.BigDecimal requested = parseMovementQuantity(body);
        String operatorId = UserContext.userId();
        String operatorName = UserContext.username();

        if ("inbound".equals(movementAction)) {
            String warehouseLocation = ParamUtils.toTrimmedString(body.get("warehouseLocation"));
            Map<String, Object> inboundResult = materialInboundOrchestrator.inboundOnComplete(
                    purchase,
                    requested,
                    warehouseLocation, operatorId, operatorName, "采购确认完成时登记入库");
            result.put("movementAction", "inbound");
            result.put("inbound", inboundResult);
            return;
        }
        if (!"direct_use".equals(movementAction)) {
            throw new IllegalArgumentException("不支持的物料去向: " + movementAction);
        }

        java.math.BigDecimal quantity = requested != null ? requested : purchase.getPurchaseQuantity();
        if (quantity == null || quantity.compareTo(java.math.BigDecimal.ZERO) <= 0) {
            throw new IllegalArgumentException("直用数量必须大于0");
        }
        Map<String, Object> movement = new java.util.LinkedHashMap<>();
        movement.put("pickupType", "INTERNAL");
        movement.put("movementType", "OUTBOUND");
        movement.put("sourceType", "PURCHASE_DIRECT_USE");
        movement.put("usageType", resolveUsageTypeForMovement(purchase));
        movement.put("sourceRecordId", purchase.getId());
        movement.put("sourceDocumentNo", purchase.getPurchaseNo());
        movement.put("orderNo", purchase.getOrderNo());
        movement.put("styleNo", purchase.getStyleNo());
        movement.put("materialId", purchase.getMaterialId());
        movement.put("materialCode", purchase.getMaterialCode());
        movement.put("materialName", purchase.getMaterialName());
        movement.put("materialType", purchase.getMaterialType());
        movement.put("color", purchase.getColor());
        movement.put("specification", purchase.getSpecifications());
        movement.put("fabricComposition", purchase.getFabricComposition());
        movement.put("quantity", quantity);
        movement.put("unit", purchase.getUnit());
        movement.put("unitPrice", purchase.getUnitPrice());
        movement.put("warehouseLocation", "采购直用");
        movement.put("auditStatus", "APPROVED");
        movement.put("financeStatus", "SETTLED");
        movement.put("remark", "采购完成直拨使用，未入库存");
        String rid = ParamUtils.toTrimmedString(body.get("receiverId"));
        String rname = ParamUtils.toTrimmedString(body.get("receiverName"));
        if (StringUtils.hasText(rid)) movement.put("receiverId", rid);
        if (StringUtils.hasText(rname)) movement.put("receiverName", rname);
        com.fashion.supplychain.warehouse.entity.MaterialPickupRecord record = materialPickupOrchestrator.create(movement);
        log.info("[采购直用] purchaseId={}, pickupNo={}, quantity={}, receiver={}",
                purchase.getId(), record.getPickupNo(), quantity, record.getReceiverName());
        result.put("movementAction", "direct_use");
        result.put("pickupNo", record.getPickupNo());
    }

    /** 直用/入库数量（可选，非法或非正值返回 null 走默认口径） */
    private java.math.BigDecimal parseMovementQuantity(Map<String, Object> body) {
        if (body == null || body.get("movementQuantity") == null) return null;
        try {
            java.math.BigDecimal q = new java.math.BigDecimal(String.valueOf(body.get("movementQuantity")));
            return q.compareTo(java.math.BigDecimal.ZERO) > 0 ? q : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** 与 MaterialInboundOrchestrator.resolveUsageType 同口径：样衣SAMPLE/备料STOCK/大货BULK */
    private String resolveUsageTypeForMovement(MaterialPurchase purchase) {
        if (purchase == null || !StringUtils.hasText(purchase.getSourceType())) {
            return "STOCK";
        }
        String sourceType = purchase.getSourceType().trim().toLowerCase();
        if ("sample".equals(sourceType)) return "SAMPLE";
        if ("stock".equals(sourceType)) return "STOCK";
        return "BULK";
    }

    /**
     * 确认完成后，检查该订单是否所有采购单均已 completed 或 cancelled。
     * 若是，则将生产订单的 procurement_manually_completed 置为 1，同时记录确认人与时间。
     * 这使得 OrderFlowStageFillHelper.fillProcurementDisplay() 能在订单列表响应中写入
     * procurementEndTime，前端进度球下方才能显示采购完成时间。
     * 此方法设计为不抛出异常，失败只记录 warn 日志，不影响主流程。
     */
    private void tryMarkOrderProcurementComplete(MaterialPurchase purchase) {
        materialPurchaseSyncHelper.tryMarkOrderProcurementComplete(purchase);
    }

    private LocalDateTime queryMaxPurchaseUpdateTime(String orderId) {
        return materialPurchaseSyncHelper.queryMaxPurchaseUpdateTime(orderId);
    }

    public boolean receiveAndSync(String purchaseId, String receiverId, String receiverName) {
        return materialPurchaseSyncHelper.receiveAndSync(purchaseId, receiverId, receiverName);
    }

    public boolean returnConfirmAndSync(String purchaseId, String confirmerId, String confirmerName,
            java.math.BigDecimal returnQuantity) {
        return materialPurchaseSyncHelper.returnConfirmAndSync(purchaseId, confirmerId, confirmerName, returnQuantity);
    }

    public void syncAfterPurchaseChanged(MaterialPurchase purchase) {
        materialPurchaseSyncHelper.syncAfterPurchaseChanged(purchase);
    }

    private boolean isInternalOrderPurchase(MaterialPurchase purchase) {
        return materialPurchaseSyncHelper.isInternalOrderPurchase(purchase);
    }

    private MaterialPurchase fetchUpdatedWithFallback(String purchaseId, Supplier<MaterialPurchase> fallbackSupplier) {
        try {
            return getPurchaseWithTenant(purchaseId);
        } catch (Exception e) {
            log.warn("[fetchUpdatedWithFallback] 全字段查询失败(schema漂移)，降级安全查询: {}", e.getMessage());
            return fallbackSupplier.get();
        }
    }

    private MaterialPurchase queryPurchaseSafeFields(String purchaseId) {
        return materialPurchaseService.getOne(
                new LambdaQueryWrapper<MaterialPurchase>()
                        .select(MaterialPurchase::getId, MaterialPurchase::getPurchaseNo,
                                MaterialPurchase::getMaterialId, MaterialPurchase::getMaterialCode,
                                MaterialPurchase::getMaterialName, MaterialPurchase::getMaterialType,
                                MaterialPurchase::getSpecifications, MaterialPurchase::getUnit,
                                MaterialPurchase::getPurchaseQuantity, MaterialPurchase::getArrivedQuantity,
                                MaterialPurchase::getInboundRecordId, MaterialPurchase::getSupplierId,
                                MaterialPurchase::getSupplierName, MaterialPurchase::getUnitPrice,
                                MaterialPurchase::getTotalAmount, MaterialPurchase::getReceiverId,
                                MaterialPurchase::getReceiverName, MaterialPurchase::getReceivedTime,
                                MaterialPurchase::getRemark, MaterialPurchase::getOrderId,
                                MaterialPurchase::getOrderNo, MaterialPurchase::getStyleId,
                                MaterialPurchase::getStyleNo, MaterialPurchase::getStyleName,
                                MaterialPurchase::getColor, MaterialPurchase::getSize,
                                MaterialPurchase::getStatus, MaterialPurchase::getCreateTime,
                                MaterialPurchase::getUpdateTime, MaterialPurchase::getDeleteFlag,
                                MaterialPurchase::getCreatorId, MaterialPurchase::getCreatorName,
                                MaterialPurchase::getUpdaterId, MaterialPurchase::getUpdaterName,
                                MaterialPurchase::getExpectedArrivalDate, MaterialPurchase::getActualArrivalDate,
                                MaterialPurchase::getTenantId)
                        .eq(MaterialPurchase::getId, purchaseId));
    }

    private MaterialPurchase getPurchaseWithTenant(String purchaseId) {
        return materialPurchaseService.lambdaQuery()
                .eq(MaterialPurchase::getId, purchaseId)
                .eq(MaterialPurchase::getTenantId, com.fashion.supplychain.common.UserContext.tenantId())
                .eq(MaterialPurchase::getDeleteFlag, 0)
                .one();
    }

    /** D-104：解析弹窗编辑后的采购数量（可选，非法/非正值返回 null 表示不修改） */
    private java.math.BigDecimal parseEditedQuantity(Map<String, Object> body) {
        if (body == null || body.get("quantity") == null) {
            return null;
        }
        try {
            java.math.BigDecimal qty = new java.math.BigDecimal(String.valueOf(body.get("quantity")));
            return qty.compareTo(java.math.BigDecimal.ZERO) > 0 ? qty : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
