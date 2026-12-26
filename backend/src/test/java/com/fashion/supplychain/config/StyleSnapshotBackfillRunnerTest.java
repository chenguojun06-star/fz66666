package com.fashion.supplychain.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * D-939：启动自愈 SQL 必须与全系统库存口径一致，防止「重启即刷回出库库存」事故复发。
 *
 * <p>2026-10-23 21:30 与 2026-12-26 15:31 两次线上事故：本 Runner 每次启动 15 秒后
 * 用 SUM(warehousing_quantity) 覆盖 SKU 库存，完全忽略出库与次品，把已扣的 422 件刷回。
 */
class StyleSnapshotBackfillRunnerTest {

    @Test
    @DisplayName("启动自愈 SQL 必须按合格入库减有效出库，且排除冲销")
    void stockReconcileUsesUnifiedFormula() {
        String sql = StyleSnapshotBackfillRunner.SQL_STOCK_RECONCILE;
        assertTrue(sql.contains("qualified_quantity"), "必须取合格数，不能取含次品的 warehousing_quantity");
        assertTrue(sql.contains("t_product_outstock") && sql.contains("outstock_quantity"), "必须扣减出库");
        assertTrue(sql.contains("GREATEST(0,"), "库存下限为 0");
        assertTrue(sql.contains("'REVERSED'"), "必须排除已冲销单据");
        assertFalse(sql.contains("SUM(IFNULL(warehousing_quantity"), "不得再按入库总数刷库存");
    }

    @Test
    @DisplayName("补建缺失 SKU 的初始库存同样按合格入库减有效出库")
    void createMissingSkuUsesUnifiedFormula() {
        String sql = StyleSnapshotBackfillRunner.SQL_CREATE_MISSING_SKU;
        assertTrue(sql.contains("qualified_quantity"));
        assertTrue(sql.contains("t_product_outstock") && sql.contains("outstock_quantity"));
        assertTrue(sql.contains("GREATEST(0, w.qin - IFNULL(o.qout,0))"));
        assertFalse(sql.contains("SUM(IFNULL(pw.warehousing_quantity"));
    }
}
