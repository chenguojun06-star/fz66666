package com.fashion.supplychain.config;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * D-217：存量数据一次性回填（幂等，随启动执行，无差异时 0 行更新空转）。
 * 背景：D-216 把商品编码改为无分隔直拼、D-215/D-217 打通款号变更联动，但存量行仍是
 * 老款号快照/带"-"老编码——用户要求"全部一起同步一致"，此处按 style_id 关联款式档案统一刷平：
 *  1) t_product_sku.sku_code        → 款号+颜色+尺码直拼（useSkuPrefix=1 保留 SKU- 前缀；手动编辑的不动）
 *  2) t_pattern_production          → 样衣生产单 style_no
 *  3) t_pattern_scan_record         → 样衣扫码记录 style_no
 *  4) t_scan_record(pattern)        → 扫码镜像 style_no + order_no（冗余款号），顺带补 style_id
 *  5) t_production_order            → 生产订单 style_no
 *  6) t_cutting_bundle              → 裁剪菲号 style_no
 * 每条独立 try/catch：单条失败只记日志，不阻断启动、不影响其余修复。
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class StyleSnapshotBackfillRunner implements ApplicationRunner {

    private final JdbcTemplate jdbcTemplate;

    /** D-939：与 ProductSkuOrchestrator.recalculateSkuStock 同口径的启动自愈 SQL（排除冲销、次品不进库存） */
    static final String SQL_STOCK_RECONCILE =
            "UPDATE t_product_sku sku "
            + "LEFT JOIN (SELECT sku_code, tenant_id, SUM(IFNULL(qualified_quantity,0)) qin "
            + "      FROM t_product_warehousing WHERE delete_flag = 0 "
            + "        AND IFNULL(reversal_status,'') <> 'REVERSED' "
            + "        AND IFNULL(warehousing_type,'') <> 'reversal' "
            + "      GROUP BY sku_code, tenant_id) i "
            + "  ON i.sku_code = sku.sku_code AND i.tenant_id = sku.tenant_id "
            + "LEFT JOIN (SELECT sku_code, tenant_id, SUM(IFNULL(outstock_quantity,0)) qout "
            + "      FROM t_product_outstock WHERE delete_flag = 0 "
            + "        AND IFNULL(reversal_status,'') <> 'REVERSED' "
            + "      GROUP BY sku_code, tenant_id) o "
            + "  ON o.sku_code = sku.sku_code AND o.tenant_id = sku.tenant_id "
            + "SET sku.stock_quantity = GREATEST(0, IFNULL(i.qin,0) - IFNULL(o.qout,0)) "
            + "WHERE sku.stock_quantity <> GREATEST(0, IFNULL(i.qin,0) - IFNULL(o.qout,0))";

    /** D-939：补建缺失 SKU 时，起点库存同样按「合格入库 − 有效出库」计算 */
    static final String SQL_CREATE_MISSING_SKU =
            "INSERT INTO t_product_sku (sku_code, style_id, style_no, color, size, stock_quantity, status, tenant_id, create_time, update_time) "
            + "SELECT w.sku_code, MAX(s.id), w.style_no, w.color, w.size, "
            + "       GREATEST(0, w.qin - IFNULL(o.qout,0)), 'ENABLED', w.tenant_id, NOW(), NOW() "
            + "FROM (SELECT pw.sku_code, pw.tenant_id, MAX(pw.style_no) style_no, "
            + "             MAX(cb.color) color, MAX(cb.size) size, "
            + "             SUM(IFNULL(pw.qualified_quantity,0)) qin "
            + "      FROM t_product_warehousing pw "
            + "      JOIN t_cutting_bundle cb ON cb.id = pw.cutting_bundle_id "
            + "      WHERE pw.delete_flag = 0 "
            + "        AND IFNULL(pw.reversal_status,'') <> 'REVERSED' "
            + "        AND IFNULL(pw.warehousing_type,'') <> 'reversal' "
            + "        AND IFNULL(pw.style_no,'') <> '' AND IFNULL(pw.sku_code,'') <> '' "
            + "        AND IFNULL(cb.color,'') <> '' AND IFNULL(cb.size,'') <> '' "
            + "      GROUP BY pw.sku_code, pw.tenant_id) w "
            + "LEFT JOIN (SELECT sku_code, tenant_id, SUM(IFNULL(outstock_quantity,0)) qout "
            + "      FROM t_product_outstock WHERE delete_flag = 0 "
            + "        AND IFNULL(reversal_status,'') <> 'REVERSED' "
            + "      GROUP BY sku_code, tenant_id) o "
            + "  ON o.sku_code = w.sku_code AND o.tenant_id = w.tenant_id "
            + "JOIN t_style_info s ON s.style_no = w.style_no AND s.tenant_id = w.tenant_id "
            + "WHERE NOT EXISTS (SELECT 1 FROM t_product_sku e WHERE e.sku_code = w.sku_code) "
            + "AND NOT EXISTS (SELECT 1 FROM t_product_sku e2 WHERE e2.style_id = s.id "
            + "AND e2.color = w.color AND e2.size = w.size AND e2.tenant_id = w.tenant_id) "
            + "GROUP BY w.sku_code, w.tenant_id, w.style_no, w.color, w.size, w.qin, o.qout";

    @Override
    public void run(ApplicationArguments args) {
        Thread worker = new Thread(() -> {
            try {
                Thread.sleep(15_000); // 避开启动高峰，等 Flyway/缓存预热完成
                backfill();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (Exception e) {
                log.warn("[StyleSnapshotBackfill] 执行异常中断: {}", e.getMessage());
            }
        }, "style-snapshot-backfill");
        worker.setDaemon(true);
        worker.start();
    }

    private void backfill() {
        // 1) SKU 编码统一为直拼格式（新格式与 old 不同才会被更新，天然幂等）
        exec("回填SKU编码",
                "UPDATE t_product_sku sku "
                + "JOIN t_style_info s ON sku.style_id = s.id AND sku.tenant_id = s.tenant_id "
                + "SET sku.sku_code = CONCAT(IF(s.use_sku_prefix = 1, 'SKU-', ''), IFNULL(s.style_no, ''), IFNULL(sku.color, ''), IFNULL(sku.size, '')) "
                + "WHERE (sku.manually_edited IS NULL OR sku.manually_edited <> 1) "
                + "AND sku.sku_code <> CONCAT(IF(s.use_sku_prefix = 1, 'SKU-', ''), IFNULL(s.style_no, ''), IFNULL(sku.color, ''), IFNULL(sku.size, ''))");

        // 2) 样衣生产单
        exec("回填样衣生产单款号",
                "UPDATE t_pattern_production pp JOIN t_style_info s ON pp.style_id = s.id AND pp.tenant_id = s.tenant_id "
                + "SET pp.style_no = s.style_no WHERE pp.delete_flag = 0 AND pp.style_no <> s.style_no");

        // 3) 样衣扫码记录
        exec("回填样衣扫码记录款号",
                "UPDATE t_pattern_scan_record r JOIN t_style_info s ON r.style_id = s.id AND r.tenant_id = s.tenant_id "
                + "SET r.style_no = s.style_no WHERE r.delete_flag = 0 AND r.style_no <> s.style_no");

        // 4) 扫码镜像（style_id 关联为主，order_no=老款号的存量行顺带补 style_id）
        exec("回填扫码镜像款号(style_id)",
                "UPDATE t_scan_record r JOIN t_style_info s ON r.style_id = s.id AND r.tenant_id = s.tenant_id "
                + "SET r.style_no = s.style_no, r.order_no = s.style_no "
                + "WHERE r.scan_type = 'pattern' AND (r.style_no <> s.style_no OR r.order_no <> s.style_no)");
        exec("回填扫码镜像款号(order_no补style_id)",
                "UPDATE t_scan_record r JOIN t_style_info s ON r.order_no = s.style_no AND r.tenant_id = s.tenant_id "
                + "SET r.style_no = s.style_no, r.order_no = s.style_no, r.style_id = s.id "
                + "WHERE r.scan_type = 'pattern' AND (r.style_id IS NULL OR r.style_id = '' OR r.style_no <> s.style_no)");

        // 5) 生产订单
        exec("回填生产订单款号",
                "UPDATE t_production_order o JOIN t_style_info s ON o.style_id = s.id AND o.tenant_id = s.tenant_id "
                + "SET o.style_no = s.style_no WHERE o.delete_flag = 0 AND o.style_no <> s.style_no");

        // 6) 裁剪菲号
        exec("回填裁剪菲号款号",
                "UPDATE t_cutting_bundle cb JOIN t_style_info s ON cb.style_id = s.id AND cb.tenant_id = s.tenant_id "
                + "SET cb.style_no = s.style_no WHERE cb.style_no <> s.style_no");

        // 6.5) D-224b：重建被截断的入库明细编码——明细行存有颜色/尺码时，
        // 编码与 款号+颜色+尺码 不符（塌缩成同款同色一个码）的行自动重建，后续校准步骤按码数拆回
        // D-227：原条件 `pw.sku_code <> CONCAT(...)` 在 sku_code IS NULL 时结果为 NULL（不成立），
        // 手工/质检入库的 sku_code 全是 NULL，永远不重建——必须用 IFNULL 比较
        // D-228：⚠️ t_product_warehousing 根本没有 color/size 列（实体里是 @TableField(exist=false) 内存字段），
        // 原 SQL 直接引用 pw.color/pw.size → 线上执行必报 Unknown column，被 exec() 的 try-catch 吞掉只记 warn，
        // 自愈从未真正生效。颜色/尺码的权威来源是 t_cutting_bundle（菲号），必须 JOIN 取得。
        exec("重建入库明细编码",
                "UPDATE t_product_warehousing pw "
                + "JOIN t_cutting_bundle cb ON cb.id = pw.cutting_bundle_id "
                + "SET pw.sku_code = CONCAT(TRIM(IFNULL(pw.style_no,'')), TRIM(IFNULL(cb.color,'')), TRIM(IFNULL(cb.size,''))) "
                + "WHERE pw.delete_flag = 0 AND IFNULL(pw.style_no,'') <> '' "
                + "AND IFNULL(cb.color,'') <> '' AND IFNULL(cb.size,'') <> '' "
                + "AND IFNULL(pw.sku_code,'') <> CONCAT(TRIM(IFNULL(pw.style_no,'')), TRIM(IFNULL(cb.color,'')), TRIM(IFNULL(cb.size,'')))");

        // 6.6) D-224c：SKU 编码归一化——行内存有颜色/尺码、且编码与直拼格式仅差分隔符（含 SKU- 前缀）的，
        // 统一为直拼格式，保证后续对账 JOIN（入库编码已直拼）能命中。手动编辑过的行不动。
        exec("归一化SKU编码分隔符",
                "UPDATE t_product_sku sku "
                + "SET sku.sku_code = CONCAT(IF(sku.sku_code LIKE 'SKU-%', 'SKU-', ''), "
                + "TRIM(IFNULL(sku.style_no,'')), TRIM(IFNULL(sku.color,'')), TRIM(IFNULL(sku.size,''))) "
                + "WHERE (sku.manually_edited IS NULL OR sku.manually_edited <> 1) "
                + "AND IFNULL(sku.color,'') <> '' AND IFNULL(sku.size,'') <> '' AND IFNULL(sku.style_no,'') <> '' "
                + "AND REPLACE(sku.sku_code, '-', '') <> CONCAT(IF(sku.sku_code LIKE 'SKU-%', 'SKU-', ''), "
                + "TRIM(IFNULL(sku.style_no,'')), TRIM(IFNULL(sku.color,'')), TRIM(IFNULL(sku.size,''))) "
                + "AND sku.sku_code <> CONCAT(IF(sku.sku_code LIKE 'SKU-%', 'SKU-', ''), "
                + "TRIM(IFNULL(sku.style_no,'')), TRIM(IFNULL(sku.color,'')), TRIM(IFNULL(sku.size,'')))");

        // 7) D-224 / D-939：成品库存对账自愈——必须与 ProductSkuOrchestrator.recalculateSkuStock
        // 和 DataConsistencyChecker 完全同口径：期望库存 = max(0, 合格入库 − 有效出库)，
        // 排除已冲销入库/出库，次品不进库存（只取 qualified_quantity，不取 warehousing_quantity）。
        // 历史缺陷：原实现「入库 warehousing_quantity 合计」完全不减出库，每次后端启动 15 秒后
        // 把已扣的出库库存全部刷回（2026-10-23 21:30、2026-12-26 15:31 两次线上覆写实证）。
        exec("成品库存对账校准", SQL_STOCK_RECONCILE);

        // 8) D-224c：入库记录有但 SKU 行缺失的自动补建——直接用入库明细行内的款号/颜色/尺码组装
        // （不再依赖编码里的"-"分隔符：D-224b 已把入库编码重建为直拼格式，旧版按横线数>=2 判断的条件永远不成立，
        //  导致 BR26X1K0651A 这类款入库明细存在但 SKU 行永远补不出来、成品仓库列表不显示）
        // 约束防护：style_id NOT NULL → INNER JOIN 款式档案（档案缺失的跳过不建）；
        // uk_sku_code 全局唯一 → 编码任意租户已存在则跳过；uk_style_color_size → 同款同色同码已有行则跳过
        // D-228：同上，color/size 必须 JOIN t_cutting_bundle 取，不能用不存在的 pw.color/pw.size
        exec("补建缺失成品SKU", SQL_CREATE_MISSING_SKU);

        // 9) D-277：样衣库存同SKU重复行自愈——手机端入库长期不传 sample_type，入库防重闸门
        // eq(sample_type, null) 生成 `sample_type = NULL` 永不匹配被整体架空 → 同款同色同码插出多行，
        // 扫码查库 selectOne 直接 "found: 2" 500。防重口径已收敛为 款号+颜色+尺码，此处合并存量：
        // 数量/借出数并入最早一行 → 空缺字段回填 → 借调单重指向 → 其余行软删。
        // 四步共用同一重复组子查询（HAVING COUNT(*)>1），合并后空转，天然幂等
        String sampleDupGroup = "(SELECT tenant_id, IFNULL(style_no,'') style_no, IFNULL(color,'') color, IFNULL(size,'') size, "
                + "MIN(id) keep_id, SUM(IFNULL(quantity,0)) total_qty, SUM(IFNULL(loaned_quantity,0)) total_loan "
                + "FROM t_sample_stock WHERE delete_flag = 0 "
                + "GROUP BY tenant_id, IFNULL(style_no,''), IFNULL(color,''), IFNULL(size,'') HAVING COUNT(*) > 1)";
        exec("样衣库存重复行数量合并",
                "UPDATE t_sample_stock k JOIN " + sampleDupGroup + " d ON d.keep_id = k.id "
                + "SET k.quantity = d.total_qty, k.loaned_quantity = d.total_loan, k.update_time = NOW()");
        // 空缺字段回填/借调单重指向必须在软删前做（重复行还须 delete_flag=0 才能命中）
        exec("样衣库存幸存行空缺字段回填",
                "UPDATE t_sample_stock k JOIN " + sampleDupGroup + " d ON d.keep_id = k.id "
                + "JOIN t_sample_stock x ON x.tenant_id = d.tenant_id "
                + "AND IFNULL(x.style_no,'') = d.style_no AND IFNULL(x.color,'') = d.color AND IFNULL(x.size,'') = d.size "
                + "AND x.delete_flag = 0 AND x.id <> d.keep_id "
                + "SET k.sample_type = COALESCE(k.sample_type, x.sample_type), "
                + "k.image_url = COALESCE(k.image_url, x.image_url), "
                + "k.warehouse_area_id = COALESCE(k.warehouse_area_id, x.warehouse_area_id), "
                + "k.warehouse_area_name = COALESCE(k.warehouse_area_name, x.warehouse_area_name), "
                + "k.location = COALESCE(k.location, x.location), "
                + "k.update_time = NOW()");
        exec("样衣借调单重指向幸存行",
                "UPDATE t_sample_loan l "
                + "JOIN t_sample_stock s ON s.id = l.sample_stock_id AND s.delete_flag = 0 "
                + "JOIN " + sampleDupGroup + " d ON s.tenant_id = d.tenant_id "
                + "AND IFNULL(s.style_no,'') = d.style_no AND IFNULL(s.color,'') = d.color AND IFNULL(s.size,'') = d.size "
                + "AND s.id <> d.keep_id "
                + "SET l.sample_stock_id = d.keep_id WHERE l.delete_flag = 0");
        exec("样衣库存重复行软删",
                "UPDATE t_sample_stock s JOIN " + sampleDupGroup + " d ON s.tenant_id = d.tenant_id "
                + "AND IFNULL(s.style_no,'') = d.style_no AND IFNULL(s.color,'') = d.color AND IFNULL(s.size,'') = d.size "
                + "SET s.delete_flag = 1, s.update_time = NOW() "
                + "WHERE s.delete_flag = 0 AND s.id <> d.keep_id");

        // 10) D-281：报废/作废单被历史漏洞翻成 completed 的存量回归——真实完成的订单必有入库合格数
        // （markOrderCompleted 写 completed_quantity>0），completed 且完成数为 0 的行均为脏数据，统一翻回 scrapped。
        // 关单链路的翻转入口已同步加守卫（ProductionOrderFinanceOrchestrator.closeOrder）
        exec("报废单状态回归",
                "UPDATE t_production_order SET status='scrapped', update_time=NOW() "
                + "WHERE delete_flag=0 AND status='completed' AND IFNULL(completed_quantity,0)=0");

        // 11) D-430：样衣入库状态补推进——存量样衣有 WAREHOUSE_IN 入库扫码记录、但状态停在
        // PRODUCTION_COMPLETED（早期入库路径未执行 handleWarehouseIn 的状态推进），导致 PC/手机端
        // 状态不一致、手机端仍显示入库按钮。推进到 COMPLETED 并补 complete_time/review_status，
        // 与 handleWarehouseIn 的写入口径完全一致；按扫描记录 EXISTS 判定，天然幂等
        exec("样衣入库状态补推进",
                "UPDATE t_pattern_production pp "
                + "SET pp.status = 'COMPLETED', "
                + "pp.complete_time = COALESCE(pp.complete_time, NOW()), "
                + "pp.review_status = COALESCE(pp.review_status, 'PENDING'), "
                + "pp.update_time = NOW() "
                + "WHERE pp.delete_flag = 0 AND pp.status = 'PRODUCTION_COMPLETED' "
                + "AND EXISTS (SELECT 1 FROM t_pattern_scan_record r "
                + "WHERE r.pattern_production_id = pp.id AND r.delete_flag = 0 "
                + "AND r.operation_type = 'WAREHOUSE_IN')");

        log.info("[StyleSnapshotBackfill] 存量款号/编码一致性回填完成");
    }

    private void exec(String label, String sql) {
        try {
            int rows = jdbcTemplate.update(sql);
            log.info("[StyleSnapshotBackfill] {}: 更新 {} 行", label, rows);
        } catch (Exception e) {
            log.warn("[StyleSnapshotBackfill] {} 失败（不阻断）: {}", label, e.getMessage());
        }
    }
}
