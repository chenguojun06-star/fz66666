-- 修复两处历史数据一致性缺口（幂等）：
-- ① D-844（V202710230005）补报废出库单时漏了 tenant_id，导致 OS2026102310413801 tenant_id=NULL；
--    按款号所属租户回填。
-- ② D-811 加 t_shop_order_item.style_id 后，D-763 的店铺下单代码未写入 style_id；
--    按 sku_id 关联 t_product_sku 回填。
-- 均只更新 NULL 行，不覆盖已有值；可重复执行。

UPDATE t_product_outstock o
JOIN t_style_info si
  ON si.style_no = o.style_no
 AND si.tenant_id IS NOT NULL
SET o.tenant_id = si.tenant_id
WHERE o.tenant_id IS NULL
  AND o.outstock_type = 'damage_out'
  AND o.style_no = 'BR25CQ0573B';

UPDATE t_shop_order_item oi
JOIN t_product_sku ps
  ON ps.id = oi.sku_id
 AND ps.tenant_id = oi.tenant_id
SET oi.style_id = ps.style_id
WHERE oi.style_id IS NULL
  AND ps.style_id IS NOT NULL;
