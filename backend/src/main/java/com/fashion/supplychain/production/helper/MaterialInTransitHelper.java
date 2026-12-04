package com.fashion.supplychain.production.helper;

import com.fashion.supplychain.common.constant.MaterialConstants;
import com.fashion.supplychain.production.entity.MaterialPurchase;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * D-926：在途（已下单未到货）的唯一计算口径。
 *
 * <p>采购列表、智能领取预览、样衣 BOM、采购详情都要显示「在途」，
 * 以前每处各算各的，出现了三种公式（只减到货 / 减到货和已领用的较大值 / 干脆不算）。
 * 这里收口成一处，谁要显示在途就调这里，禁止再各写一遍。
 *
 * <p>口径：
 * <ul>
 *   <li>在途 = 采购量 − max(到货量, 已领用量)，下限 0。
 *       仓库路径（自由入库 + 领料出库）不更新 arrivedQuantity，实物事实在 usedQuantity
 *       （与 D-513 的 actualArrived 一致），只减 arrived 会把已领走的量永远算成在途。</li>
 *   <li>排除 pending（还没下单，它本身就是要不要下单的那一行）、completed、cancelled。</li>
 *   <li>预计到货日取同物料在途行里最早的 expectedArrivalDate（为空则不展示）。</li>
 * </ul>
 */
public final class MaterialInTransitHelper {

    private MaterialInTransitHelper() {
    }

    /** 在途聚合结果：数量 + 最早预计到货日。 */
    public static class InTransit {
        private final BigDecimal qty;
        private final LocalDate eta;

        InTransit(BigDecimal qty, LocalDate eta) {
            this.qty = qty == null ? BigDecimal.ZERO : qty;
            this.eta = eta;
        }

        public BigDecimal getQty() {
            return qty;
        }

        public LocalDate getEta() {
            return eta;
        }
    }

    /** 物料键：编码|颜色|尺码，与库存匹配口径保持一致。 */
    public static String stockKey(String materialCode, String color, String size) {
        return nz(materialCode) + "|" + nz(color) + "|" + nz(size);
    }

    private static String nz(String v) {
        return v == null ? "" : v.trim();
    }

    /**
     * 按「物料键」聚合在途数量与最早预计到货日。
     *
     * @param purchases 同一归属（订单/款号/样衣任务）下的全部采购行
     */
    public static Map<String, InTransit> compute(List<MaterialPurchase> purchases) {
        Map<String, BigDecimal> qtyMap = new HashMap<>();
        Map<String, LocalDate> etaMap = new HashMap<>();
        if (purchases == null || purchases.isEmpty()) {
            return new HashMap<>();
        }
        for (MaterialPurchase p : purchases) {
            if (p == null) {
                continue;
            }
            String status = p.getStatus() == null ? "" : p.getStatus().trim();
            if (!StringUtils.hasText(status)) {
                continue;
            }
            if (MaterialConstants.STATUS_PENDING.equalsIgnoreCase(status)
                    || MaterialConstants.STATUS_COMPLETED.equalsIgnoreCase(status)
                    || MaterialConstants.STATUS_CANCELLED.equalsIgnoreCase(status)) {
                continue;
            }
            BigDecimal pq = p.getPurchaseQuantity() == null ? BigDecimal.ZERO : p.getPurchaseQuantity();
            BigDecimal arrived = p.getArrivedQuantity() == null ? BigDecimal.ZERO : p.getArrivedQuantity();
            BigDecimal used = p.getUsedQuantity() == null ? BigDecimal.ZERO : p.getUsedQuantity();
            BigDecimal actualArrived = arrived.max(used).max(BigDecimal.ZERO);
            BigDecimal inTransit = pq.subtract(actualArrived).max(BigDecimal.ZERO);
            if (inTransit.compareTo(BigDecimal.ZERO) <= 0) {
                continue;
            }
            String key = stockKey(p.getMaterialCode(), p.getColor(), p.getSize());
            qtyMap.merge(key, inTransit, BigDecimal::add);
            LocalDate eta = resolveEta(p);
            if (eta != null) {
                etaMap.merge(key, eta, (a, b) -> a.isBefore(b) ? a : b);
            }
        }
        Map<String, InTransit> out = new HashMap<>();
        for (Map.Entry<String, BigDecimal> e : qtyMap.entrySet()) {
            out.put(e.getKey(), new InTransit(e.getValue(), etaMap.get(e.getKey())));
        }
        return out;
    }

    /** 取预计到货日；只有 expectedArrivalDate 有效时才返回。 */
    private static LocalDate resolveEta(MaterialPurchase p) {
        if (p.getExpectedArrivalDate() != null) {
            return p.getExpectedArrivalDate().toLocalDate();
        }
        return p.getExpectedShipDate();
    }

    /** 便捷读取：没有该物料时返回 0。 */
    public static BigDecimal qtyOf(Map<String, InTransit> map, String key) {
        if (map == null) {
            return BigDecimal.ZERO;
        }
        InTransit it = map.get(key);
        return it == null ? BigDecimal.ZERO : it.getQty();
    }

    /** 便捷读取：没有该物料或没有预计日期时返回 null。 */
    public static LocalDate etaOf(Map<String, InTransit> map, String key) {
        if (map == null) {
            return null;
        }
        InTransit it = map.get(key);
        return it == null ? null : it.getEta();
    }
}
