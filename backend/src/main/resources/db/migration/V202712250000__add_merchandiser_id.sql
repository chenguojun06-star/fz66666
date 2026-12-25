-- ============================================================
-- D-938：跟单员 userId 双写过渡（P1-2）
--
-- 背景：StyleInfo.orderType 与 ProductionOrder.merchandiser 历史复用存「跟单员姓名」，
-- 人员改名/同名时任务分配会错位。本迁移新增 merchandiser_id 列，
-- 姓名列原样保留（打印/历史单据/前端展示全部不受影响），后续双写过渡。
--
-- 回填策略：仅在同租户内按 name 或 username 唯一匹配 t_user 时写入；
-- 匹配不到或存在同名歧义时保持 NULL，绝不猜错人。
-- 幂等：先查 INFORMATION_SCHEMA 再决定是否 ADD COLUMN，云端已存在列也不报错；
-- 动态 SQL 字符串内不写 COMMENT / DEFAULT NULL（Flyway 解析器与 MySQL 8.0 铁律）。
-- ============================================================

-- t_style_info.merchandiser_id — 跟单员用户ID
SET @s = IF(
    (SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS
     WHERE TABLE_SCHEMA = DATABASE()
       AND TABLE_NAME = 't_style_info'
       AND COLUMN_NAME = 'merchandiser_id') = 0,
    'ALTER TABLE `t_style_info` ADD COLUMN `merchandiser_id` BIGINT',
    'SELECT 1'
);
PREPARE stmt FROM @s; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- t_production_order.merchandiser_id — 跟单员用户ID
SET @s = IF(
    (SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS
     WHERE TABLE_SCHEMA = DATABASE()
       AND TABLE_NAME = 't_production_order'
       AND COLUMN_NAME = 'merchandiser_id') = 0,
    'ALTER TABLE `t_production_order` ADD COLUMN `merchandiser_id` BIGINT',
    'SELECT 1'
);
PREPARE stmt FROM @s; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- 回填 t_style_info：同租户唯一匹配才写 ID
UPDATE t_style_info s
SET s.merchandiser_id = (
    SELECT CASE WHEN COUNT(*) = 1 THEN MIN(u.id) ELSE NULL END
    FROM t_user u
    WHERE u.tenant_id = s.tenant_id
      AND (u.name = s.order_type OR u.username = s.order_type)
)
WHERE s.merchandiser_id IS NULL
  AND s.order_type IS NOT NULL
  AND s.order_type <> '';

-- 回填 t_production_order：同租户唯一匹配才写 ID
UPDATE t_production_order o
SET o.merchandiser_id = (
    SELECT CASE WHEN COUNT(*) = 1 THEN MIN(u.id) ELSE NULL END
    FROM t_user u
    WHERE u.tenant_id = o.tenant_id
      AND (u.name = o.merchandiser OR u.username = o.merchandiser)
)
WHERE o.merchandiser_id IS NULL
  AND o.merchandiser IS NOT NULL
  AND o.merchandiser <> '';
