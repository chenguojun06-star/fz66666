package com.fashion.supplychain.style.orchestration;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.fashion.supplychain.common.Result;
import com.fashion.supplychain.common.UserContext;
import com.fashion.supplychain.common.tenant.TenantAssert;
import com.fashion.supplychain.production.entity.ProductWarehousing;
import com.fashion.supplychain.production.entity.ProductionOrder;
import com.fashion.supplychain.production.mapper.ProductionOrderMapper;
import com.fashion.supplychain.production.service.ProductWarehousingService;
import com.fashion.supplychain.style.entity.ProductSku;
import com.fashion.supplychain.style.entity.StyleInfo;
import com.fashion.supplychain.style.service.StyleInfoService;
import com.fashion.supplychain.style.mapper.ProductSkuMapper;
import com.fashion.supplychain.style.mapper.StyleInfoMapper;
import com.fashion.supplychain.style.service.ProductSkuService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

@Service
@Slf4j
public class ProductSkuOrchestrator {

    @Autowired
    private ProductSkuService productSkuService;

    @Autowired
    private StyleInfoMapper styleInfoMapper;

    @Autowired
    private ProductionOrderMapper productionOrderMapper;

    @Autowired
    private StyleInfoService styleInfoService;

    @Autowired
    private ProductSkuMapper productSkuMapper;

    @Autowired
    private ProductWarehousingService productWarehousingService;

    @Autowired
    private com.fashion.supplychain.warehouse.service.StockChangeLogService stockChangeLogService;

    /** D-849：库存重算必须扣减出库（原实现只算入库，会把已发货的货刷回在库） */
    @Autowired
    private com.fashion.supplychain.production.service.ProductOutstockService productOutstockService;

    public List<ProductSku> listByStyleId(Long styleId) {
        if (styleId == null) {
            throw new IllegalArgumentException("styleId不能为空");
        }
        Long tenantId = UserContext.tenantId();
        List<ProductSku> skus = productSkuService.lambdaQuery()
                .eq(ProductSku::getStyleId, styleId)
                .eq(ProductSku::getTenantId, tenantId)
                .list();
        if (skus.isEmpty()) {
            tryAutoGenerateOnEmptyList(styleId);
            skus = productSkuService.lambdaQuery()
                    .eq(ProductSku::getStyleId, styleId)
                    .eq(ProductSku::getTenantId, tenantId)
                    .list();
        }
        return skus;
    }

    /** 单次批量解析上限：列表页一页通常 20~100 行，500 足够且能防住恶意大请求 */
    private static final int BRIEF_MAX_CODES = 500;

    /**
     * 批量解析 SKU 摘要（款号 / 颜色 / 尺码 / 图片 / 价格），供电商各列表的「款式图」「款号」列使用。
     *
     * <p><b>为什么必须由后端解析，而不是前端从 skuCode 里切字符串：</b>
     * 真实 SKU 编码是「<b>款号直接拼颜色尺码、没有分隔符</b>」，
     * 例如 {@code BR24XQ0098E草绿色L(170/84A)}（款号 {@code BR24XQ0098E}）。
     * 前端任何 {@code split('-')[0]} / {@code indexOf('-')} 都恒不命中，
     * 表现就是「款号列显示整串编码、款式图列永远空白」——这正是电商列表"看不出是什么订单"的根因。
     * 此处以 {@code t_product_sku} 为权威口径（sku_code → style_id / style_no / color / sku_color_image），
     * 款图用 {@code t_style_info.cover} 兜底。
     *
     * @param skuCodes 待解析的商品编码，可含 null/空串（会被过滤），去重后最多 {@value #BRIEF_MAX_CODES} 个
     * @return skuCode → { skuCode, skuId, styleId, styleNo, color, size, imageUrl, salesPrice, costPrice }
     *         查不到的编码不会出现在结果里（**不编造默认值**，前端据此显示占位）
     */
    public Map<String, Map<String, Object>> briefBySkuCodes(Collection<String> skuCodes) {
        if (skuCodes == null || skuCodes.isEmpty()) {
            return Map.of();
        }
        Long tenantId = UserContext.tenantId();
        if (tenantId == null) {
            throw new IllegalArgumentException("缺少租户上下文，无法解析 SKU 摘要");
        }
        List<String> codes = skuCodes.stream()
                .filter(StringUtils::hasText)
                .map(String::trim)
                .distinct()
                .limit(BRIEF_MAX_CODES)
                .collect(Collectors.toList());
        if (codes.isEmpty()) {
            return Map.of();
        }

        List<ProductSku> skus = productSkuService.lambdaQuery()
                .eq(ProductSku::getTenantId, tenantId)
                .in(ProductSku::getSkuCode, codes)
                .list();
        if (skus.isEmpty()) {
            return Map.of();
        }

        // 款图兜底：SKU 没有颜色图时用款级封面
        Set<Long> styleIds = skus.stream()
                .map(ProductSku::getStyleId)
                .filter(java.util.Objects::nonNull)
                .collect(Collectors.toSet());
        Map<Long, StyleInfo> styleById = styleIds.isEmpty()
                ? Map.of()
                : styleInfoService.listByIds(styleIds).stream()
                        .collect(Collectors.toMap(StyleInfo::getId, s -> s, (a, b) -> a));

        Map<String, Map<String, Object>> result = new HashMap<>();
        for (ProductSku sku : skus) {
            StyleInfo style = sku.getStyleId() == null ? null : styleById.get(sku.getStyleId());
            Map<String, Object> brief = new HashMap<>();
            brief.put("skuCode", sku.getSkuCode());
            brief.put("skuId", sku.getId());
            brief.put("styleId", sku.getStyleId());
            brief.put("styleNo", StringUtils.hasText(sku.getStyleNo())
                    ? sku.getStyleNo()
                    : (style != null ? style.getStyleNo() : null));
            brief.put("color", sku.getColor());
            brief.put("size", sku.getSize());
            // 颜色图优先（订单买的正是这个颜色），没有则退回款图
            brief.put("imageUrl", StringUtils.hasText(sku.getSkuColorImage())
                    ? sku.getSkuColorImage()
                    : (style != null ? style.getCover() : null));
            brief.put("salesPrice", sku.getSalesPrice());
            brief.put("costPrice", sku.getCostPrice());
            result.put(sku.getSkuCode(), brief);
        }
        log.debug("[SkuBrief] 解析 {} 个编码，命中 {} 条", codes.size(), result.size());
        return result;
    }

    /**
     * 按 skuId 批量解析 SKU 摘要。
     *
     * <p>有些列表只存了 {@code sku_id}（例如智能定价建议），要显示款号/款式图就得先换出 skuCode。
     * 复用 {@link #briefBySkuCodes} 的口径，保证两处结果一致。
     *
     * @param skuIds 主键集合，null/空返回空 Map
     * @return skuId → 同 {@link #briefBySkuCodes} 的摘要结构
     */
    public Map<Long, Map<String, Object>> briefBySkuIds(Collection<Long> skuIds) {
        if (skuIds == null || skuIds.isEmpty()) {
            return Map.of();
        }
        Long tenantId = UserContext.tenantId();
        if (tenantId == null) {
            throw new IllegalArgumentException("缺少租户上下文，无法解析 SKU 摘要");
        }
        List<Long> ids = skuIds.stream()
                .filter(java.util.Objects::nonNull)
                .distinct()
                .limit(BRIEF_MAX_CODES)
                .collect(Collectors.toList());
        if (ids.isEmpty()) {
            return Map.of();
        }
        List<ProductSku> skus = productSkuService.lambdaQuery()
                .eq(ProductSku::getTenantId, tenantId)
                .in(ProductSku::getId, ids)
                .list();
        if (skus.isEmpty()) {
            return Map.of();
        }
        Map<String, Map<String, Object>> byCode = briefBySkuCodes(
                skus.stream().map(ProductSku::getSkuCode).collect(Collectors.toList()));
        Map<Long, Map<String, Object>> byId = new HashMap<>();
        for (ProductSku sku : skus) {
            Map<String, Object> brief = byCode.get(sku.getSkuCode());
            if (brief != null) {
                byId.put(sku.getId(), brief);
            }
        }
        return byId;
    }

    private void tryAutoGenerateOnEmptyList(Long styleId) {
        try {
            StyleInfo style = styleInfoMapper.selectById(styleId);
            if (style == null) {
                return;
            }
            String mode = style.getSkuMode();
            if (mode == null) {
                mode = "AUTO";
            }
            if (!"AUTO".equals(mode)) {
                return;
            }
            if (!StringUtils.hasText(style.getSizeColorConfig())) {
                return;
            }
            productSkuService.generateSkusForStyle(styleId);
            log.info("Auto-generated SKUs on first load: styleId={}", styleId);
        } catch (Exception e) {
            log.warn("Failed to auto-generate SKUs on first load: styleId={}", styleId, e);
        }
    }

    /**
     * D-212：把 sizeColorConfig 中"已无任何 SKU"的码数移除（新格式 {colors,sizes,matrixRows}）。
     * matrixRows.quantities 与 sizes 按索引对齐，删码时同步删各颜色行的数量位。
     */
    private void syncRemoveSizesFromConfig(StyleInfo style, Long styleId, Long tenantId) {
        try {
            String configJson = style.getSizeColorConfig();
            if (!org.springframework.util.StringUtils.hasText(configJson)
                    || configJson.trim().startsWith("[")) {
                return; // 旧格式（颜色分组数组）结构不同，跳过
            }
            com.fasterxml.jackson.databind.ObjectMapper mapper = new com.fasterxml.jackson.databind.ObjectMapper();
            java.util.Map<String, Object> config = mapper.readValue(configJson,
                    new com.fasterxml.jackson.core.type.TypeReference<java.util.Map<String, Object>>() {
                    });
            List<String> configSizes = new java.util.ArrayList<>();
            Object sizesObj = config.get("sizes");
            if (sizesObj instanceof List) {
                for (Object o : (List<?>) sizesObj) {
                    if (o != null) configSizes.add(String.valueOf(o).trim());
                }
            }
            if (configSizes.isEmpty()) {
                return;
            }
            // 剩余 SKU 的码数集合（删除后查询）
            java.util.Set<String> remainingSizes = new java.util.HashSet<>();
            for (ProductSku sku : productSkuService.lambdaQuery()
                    .eq(ProductSku::getStyleId, styleId)
                    .eq(ProductSku::getTenantId, tenantId)
                    .list()) {
                if (org.springframework.util.StringUtils.hasText(sku.getSize())) {
                    remainingSizes.add(sku.getSize().trim());
                }
            }
            List<Integer> removeIdx = new java.util.ArrayList<>();
            for (int i = 0; i < configSizes.size(); i++) {
                if (!remainingSizes.contains(configSizes.get(i))) {
                    removeIdx.add(i);
                }
            }
            if (removeIdx.isEmpty()) {
                return;
            }
            List<String> newSizes = new java.util.ArrayList<>();
            for (int i = 0; i < configSizes.size(); i++) {
                if (!removeIdx.contains(i)) {
                    newSizes.add(configSizes.get(i));
                }
            }
            config.put("sizes", newSizes);
            // matrixRows.quantities 同步删位
            Object matrixObj = config.get("matrixRows");
            if (matrixObj instanceof List) {
                for (Object rowObj : (List<?>) matrixObj) {
                    if (rowObj instanceof Map) {
                        Object qtyObj = ((Map<?, ?>) rowObj).get("quantities");
                        if (qtyObj instanceof List) {
                            List<?> qty = (List<?>) qtyObj;
                            List<Object> newQty = new java.util.ArrayList<>();
                            for (int i = 0; i < qty.size(); i++) {
                                if (!removeIdx.contains(i)) {
                                    newQty.add(qty.get(i));
                                }
                            }
                            ((java.util.Map<String, Object>) rowObj).put("quantities", newQty);
                        }
                    }
                }
            }
            styleInfoService.updateSizeColorConfigOnly(styleId, mapper.writeValueAsString(config));
        } catch (Exception e) {
            // 联动失败不阻断删除主流程
            log.warn("syncRemoveSizesFromConfig failed: styleId={}, err={}", styleId, e.getMessage());
        }
    }

    @Transactional(rollbackFor = Exception.class)
    public void batchUpdateSkus(Long styleId, List<ProductSku> skuList, List<Long> deletedIds) {
        if (styleId == null) {
            throw new IllegalArgumentException("styleId不能为空");
        }
        Long tenantId = UserContext.tenantId();
        StyleInfo style = styleInfoMapper.selectOne(new LambdaQueryWrapper<StyleInfo>()
                .eq(StyleInfo::getId, styleId)
                .eq(StyleInfo::getTenantId, tenantId));
        if (style == null) {
            throw new IllegalArgumentException("款式不存在: " + styleId);
        }

        if (deletedIds != null && !deletedIds.isEmpty()) {
            // 批量查询待删除的 SKU（保留 tenantId 过滤，P0 #4 多租户隔离）
            List<ProductSku> toDelete = productSkuService.lambdaQuery()
                    .in(ProductSku::getId, deletedIds)
                    .eq(ProductSku::getTenantId, tenantId)
                    .list();
            // 保留 styleId 过滤
            List<ProductSku> removable = toDelete.stream()
                    .filter(sku -> styleId.equals(sku.getStyleId()))
                    .collect(Collectors.toList());
            if (!removable.isEmpty()) {
                List<Long> idsToRemove = removable.stream()
                        .map(ProductSku::getId)
                        .collect(Collectors.toList());
                productSkuService.removeByIds(idsToRemove);
                for (ProductSku sku : removable) {
                    log.info("Deleted SKU id={}, skuCode={}", sku.getId(), sku.getSkuCode());
                }
            }
        }

        // D-212：删除 SKU 行后，同步把"已无任何 SKU"的码数从 sizeColorConfig 中移除——
        // 否则下次配置保存时 generateSkusForStyle 会按旧 config 把删除的行重建回来（"删了又复活"根因）
        if (deletedIds != null && !deletedIds.isEmpty()) {
            syncRemoveSizesFromConfig(style, styleId, tenantId);
        }

        if (skuList != null && !skuList.isEmpty()) {
            productSkuService.batchUpdateSkus(styleId, skuList);
        }
    }

    @Transactional(rollbackFor = Exception.class)
    public void updateSkuMode(Long styleId, String skuMode) {
        if (styleId == null) {
            throw new IllegalArgumentException("styleId不能为空");
        }
        if (!"AUTO".equals(skuMode) && !"MANUAL".equals(skuMode)) {
            throw new IllegalArgumentException("skuMode must be AUTO or MANUAL");
        }
        TenantAssert.assertTenantContext();
        Long tenantId = UserContext.tenantId();
        StyleInfo style = styleInfoMapper.selectOne(new LambdaQueryWrapper<StyleInfo>()
                .eq(StyleInfo::getId, styleId)
                .eq(StyleInfo::getTenantId, tenantId));
        if (style == null) {
            throw new IllegalArgumentException("款式不存在: " + styleId);
        }
        productSkuService.updateSkuMode(styleId, skuMode);
        if ("AUTO".equals(skuMode)) {
            productSkuService.syncSkusToProduction(styleId);
            log.info("Auto-synced SKUs to production after switching to AUTO mode: styleId={}", styleId);
        }
    }

    @Transactional(rollbackFor = Exception.class)
    public void syncSkusToProduction(Long styleId) {
        if (styleId == null) {
            throw new IllegalArgumentException("styleId不能为空");
        }
        TenantAssert.assertTenantContext();
        productSkuService.syncSkusToProduction(styleId);
    }

    @Transactional(rollbackFor = Exception.class)
    public void syncSkus(Long styleId) {
        if (styleId == null) {
            throw new IllegalArgumentException("styleId不能为空");
        }
        TenantAssert.assertTenantContext();
        productSkuService.generateSkusForStyle(styleId);
    }

    @Transactional(rollbackFor = Exception.class)
    public void updateSkc(Long styleId, String newSkc) {
        if (styleId == null) {
            throw new IllegalArgumentException("styleId不能为空");
        }
        if (!StringUtils.hasText(newSkc)) {
            throw new IllegalArgumentException("SKC不能为空");
        }
        Long tenantId = UserContext.tenantId();
        StyleInfo style = styleInfoMapper.selectOne(new LambdaQueryWrapper<StyleInfo>()
                .eq(StyleInfo::getId, styleId)
                .eq(StyleInfo::getTenantId, tenantId));
        if (style == null) {
            throw new IllegalArgumentException("款式不存在: " + styleId);
        }

        String oldSkc = style.getSkc();
        if (newSkc.equals(oldSkc)) {
            return;
        }

        style.setSkc(newSkc.trim());
        styleInfoMapper.updateById(style);
        log.info("Updated SKC for styleId={}: {} -> {}", styleId, oldSkc, newSkc);

        int syncCount = productionOrderMapper.update(null,
                new LambdaUpdateWrapper<ProductionOrder>()
                        .eq(ProductionOrder::getStyleNo, style.getStyleNo())
                        .eq(ProductionOrder::getTenantId, style.getTenantId())
                        .ne(ProductionOrder::getSkc, newSkc.trim())
                        .set(ProductionOrder::getSkc, newSkc.trim()));
        if (syncCount > 0) {
            log.info("Synced SKC to {} production orders for styleNo={}", syncCount, style.getStyleNo());
        }
    }

    @Transactional(rollbackFor = Exception.class)
    public void saveRollbackRemark(Long styleId, String remark) {
        if (styleId == null) {
            throw new IllegalArgumentException("styleId不能为空");
        }
        StyleInfo style = styleInfoMapper.selectById(styleId);
        if (style == null) {
            throw new IllegalArgumentException("款式不存在: " + styleId);
        }
        if (!StringUtils.hasText(remark)) {
            return;
        }
        Long tenantId = UserContext.tenantId();
        int rows = productSkuMapper.update(null,
                new LambdaUpdateWrapper<ProductSku>()
                        .eq(ProductSku::getStyleId, styleId)
                        .eq(tenantId != null, ProductSku::getTenantId, tenantId)
                        .set(ProductSku::getRemark, remark.trim()));
        log.info("Saved rollback remark for styleId={}, affected {} SKUs", styleId, rows);
    }

    @Transactional(rollbackFor = Exception.class)
    public void updateStock(String skuCode, int quantity) {
        TenantAssert.assertTenantContext();
        Long tenantId = UserContext.tenantId();
        ProductSku existing = productSkuService.lambdaQuery()
                .eq(ProductSku::getSkuCode, skuCode)
                .eq(ProductSku::getTenantId, tenantId)
                .one();
        if (existing == null) {
            throw new IllegalArgumentException("SKU不存在: " + skuCode);
        }
        int oldStock = existing.getStockQuantity() != null ? existing.getStockQuantity() : 0;
        productSkuService.updateStock(skuCode, quantity);
        // D-841：库存改动必须留痕。2026-10-23 事故排查：一批 SKU 库存被批量改写，
        // 但操作日志与库存流水均为空，无法回答「谁、什么时候、从多少改到多少」。
        // updateStock 是库存改动单点入口（增量语义），在此统一记账；
        // 入库/出库联动走 Service 层另一路径，有对应单据，不会重复记。
        com.fashion.supplychain.common.OperationLogAppendUtil.writeLog(
                "成品库存", "库存调整",
                String.format("商品编码: %s；款号: %s；库存: %d → %d（%+d）",
                        skuCode, existing.getStyleNo(), oldStock, oldStock + quantity, quantity),
                skuCode, skuCode);

        // D-845：同一入口补写「库存流水」——此前只有入库/出库写 t_stock_change_log，
        // 手工调整（建款/上架页直改）是流水盲区，账面永远无法用流水复算。
        // 失败不阻断主流程（流水是审计副产物，不能反过来卡住业务）。
        try {
            com.fashion.supplychain.warehouse.entity.StockChangeLog scl =
                    new com.fashion.supplychain.warehouse.entity.StockChangeLog();
            scl.setId(java.util.UUID.randomUUID().toString().replace("-", ""));
            scl.setChangeNo("SC" + java.time.LocalDateTime.now()
                    .format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMddHHmmss"))
                    + Integer.toHexString(java.util.concurrent.ThreadLocalRandom.current()
                    .nextInt(0x1000, 0x10000)).toUpperCase());
            scl.setChangeType("ADJUST");
            scl.setStockType("FINISHED");
            scl.setStyleNo(existing.getStyleNo());
            scl.setColor(existing.getColor());
            scl.setSize(existing.getSize());
            scl.setBeforeQuantity(java.math.BigDecimal.valueOf(oldStock));
            scl.setChangeQuantity(java.math.BigDecimal.valueOf(quantity));
            scl.setAfterQuantity(java.math.BigDecimal.valueOf(oldStock + quantity));
            scl.setBizType("manual_adjust");
            scl.setBizId(skuCode);
            scl.setBizNo(skuCode);
            scl.setOperatorId(UserContext.userId());
            scl.setOperatorName(UserContext.username());
            scl.setRemark("手工库存调整（建款/上架编辑页）");
            scl.setTenantId(tenantId);
            scl.setCreateTime(java.time.LocalDateTime.now());
            stockChangeLogService.save(scl);
        } catch (Exception e) {
            log.warn("记录库存流水失败（不阻断库存调整）: skuCode={}, err={}", skuCode, e.getMessage());
        }
    }

    /**
     * D-849：期望库存口径——合格入库 − 出库（下限 0）。
     *
     * <p><b>次品不参与</b>：系统设计上次品不进库存（WarehousingWriteHelper 入库时
     * 只 updateSkuStock 合格数，次品仅记录在入库单 unqualified_quantity）。
     * 2026-10-23 实证：H0002/hyy111111 历史库存被误加了次品（85=83+2、45=43+2），
     * 按「再减次品」的口径会把这种数据误判成差 4 件。
     *
     * <p>三处必须永远同口径：本重算、DataConsistencyChecker 巡检、check-stock-reconcile.sql。
     */
    static int computeExpectedStock(int inboundQualified, int outstock) {
        return Math.max(0, inboundQualified - outstock);
    }

    /** D-931：库存重算的归集键——优先 sku_code（唯一且不依赖 color/size 非空），缺省回落色码组合。 */
    private static String stockAggKey(String skuCode, String styleNo, String color, String size) {
        if (skuCode != null && !skuCode.trim().isEmpty()) {
            return "SKU:" + skuCode.trim();
        }
        return "SKS:" + (styleNo == null ? "" : styleNo.trim())
                + "|" + (color == null ? "" : color.trim())
                + "|" + (size == null ? "" : size.trim());
    }

    /**
     * 批量更新SKU颜色图片（按款号+颜色匹配）
     * @param styleId 款式ID
     * @param colorImageMap Map<颜色, 图片URL>
     */
    @Transactional(rollbackFor = Exception.class)
    public void updateSkuColorImages(Long styleId, java.util.Map<String, String> colorImageMap) {
        if (styleId == null) {
            throw new IllegalArgumentException("styleId不能为空");
        }
        if (colorImageMap == null || colorImageMap.isEmpty()) {
            return;
        }
        StyleInfo style = styleInfoMapper.selectById(styleId);
        if (style == null) {
            throw new IllegalArgumentException("款式不存在: " + styleId);
        }
        TenantAssert.assertBelongsToCurrentTenant(style.getTenantId(), "款式");
        Long tenantId = UserContext.tenantId();
        int updatedCount = 0;
        for (java.util.Map.Entry<String, String> entry : colorImageMap.entrySet()) {
            String color = entry.getKey();
            String imageUrl = entry.getValue();
            if (!StringUtils.hasText(color)) {
                continue;
            }
            int rows = productSkuMapper.update(null,
                    new LambdaUpdateWrapper<ProductSku>()
                            .eq(ProductSku::getStyleId, styleId)
                            .eq(tenantId != null, ProductSku::getTenantId, tenantId)
                            .eq(ProductSku::getColor, color.trim())
                            .set(StringUtils.hasText(imageUrl), ProductSku::getSkuColorImage, imageUrl.trim())
                            .set(!StringUtils.hasText(imageUrl), ProductSku::getSkuColorImage, (String) null));
            updatedCount += rows;
        }
        log.info("Updated SKU color images for styleId={}, updated {} SKUs", styleId, updatedCount);
    }

    /**
     * 重新计算所有SKU的库存（根据入库-出库-次品进行修正）
     *
     * <p>⚠️ D-849 修正口径：原实现**只按入库单汇总**，不减出库、不减次品——
     * 2026-10-23 实证：BR24XQ0098E 出库 300 件已 approved，本方法会把库存
     * 从 0 刷回 300（入库总量），等于把已发货的货重新记成在库，对账永远不平。
     * 现改为与巡检/前端同款口径：<b>期望库存 = 合格入库 − 出库 − 次品</b>。
     *
     * @return 修正结果汇总
     */
    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> recalculateSkuStock() {
        TenantAssert.assertTenantContext();
        Long tenantId = UserContext.tenantId();
        List<ProductSku> allSkus = productSkuService.lambdaQuery()
                .eq(ProductSku::getTenantId, tenantId)
                .last("LIMIT 5000")
                .list();
        int fixed = 0;
        int unchanged = 0;
        List<Map<String, Object>> details = new ArrayList<>();

        // 批量预加载所有相关入库记录（修复 N+1 查询）：按 styleNo IN 一次查询
        Set<String> styleNos = allSkus.stream()
                .map(ProductSku::getStyleNo)
                .filter(s -> s != null && !s.isEmpty())
                .collect(Collectors.toSet());
        Map<String, List<ProductWarehousing>> recordMap = new HashMap<>();
        Map<String, Integer> outstockMap = new HashMap<>();
        if (!styleNos.isEmpty()) {
            List<ProductWarehousing> allRecords = productWarehousingService.lambdaQuery()
                    .in(ProductWarehousing::getStyleNo, styleNos)
                    .eq(ProductWarehousing::getDeleteFlag, 0)
                    .eq(ProductWarehousing::getTenantId, tenantId)
                    .list();
            // D-931：按 sku_code 归集（色码缺失时回落 styleNo|color|size），并排除已冲销入库
            recordMap = allRecords.stream()
                    .filter(r -> !"REVERSED".equals(r.getReversalStatus()))
                    .filter(r -> !"reversal".equals(r.getWarehousingType()))
                    .collect(Collectors.groupingBy(r -> stockAggKey(r.getSkuCode(), r.getStyleNo(), r.getColor(), r.getSize())));

            // D-849：出库也要参与重算（冲销用负数记录，SUM 自然抵消）
            List<com.fashion.supplychain.production.entity.ProductOutstock> outRecords =
                    productOutstockService.lambdaQuery()
                            .in(com.fashion.supplychain.production.entity.ProductOutstock::getStyleNo, styleNos)
                            .eq(com.fashion.supplychain.production.entity.ProductOutstock::getDeleteFlag, 0)
                            .eq(com.fashion.supplychain.production.entity.ProductOutstock::getTenantId, tenantId)
                            .list();
            for (com.fashion.supplychain.production.entity.ProductOutstock o : outRecords) {
                // D-931：已冲销的原记录不计（冲销红字行照常计入，净额正确）；按 sku_code 归集，
                // 修复 color/size 为 NULL 的出库单（如迁移补录单）按色码匹配时被漏减的问题
                if ("REVERSED".equals(o.getReversalStatus())) {
                    continue;
                }
                String k = stockAggKey(o.getSkuCode(), o.getStyleNo(), o.getColor(), o.getSize());
                outstockMap.merge(k, o.getOutstockQuantity() == null ? 0 : o.getOutstockQuantity(), Integer::sum);
            }
        }

        List<ProductSku> toUpdate = new ArrayList<>();
        for (ProductSku sku : allSkus) {
            int inboundTotal = 0;
            int defectTotal = 0;
            int outTotal = 0;
            if (sku.getStyleNo() != null && sku.getColor() != null && sku.getSize() != null) {
                String key = stockAggKey(sku.getSkuCode(), sku.getStyleNo(), sku.getColor(), sku.getSize());
                List<ProductWarehousing> inboundRecords = recordMap.get(key);
                if (inboundRecords != null) {
                    for (ProductWarehousing pw : inboundRecords) {
                        if (pw.getQualifiedQuantity() != null && pw.getQualifiedQuantity() > 0) {
                            inboundTotal += pw.getQualifiedQuantity();
                        }
                        if (pw.getUnqualifiedQuantity() != null && pw.getUnqualifiedQuantity() > 0) {
                            defectTotal += pw.getUnqualifiedQuantity();
                        }
                    }
                }
                outTotal = outstockMap.getOrDefault(key, 0);
            }
            // D-849：期望库存 = 合格入库 − 出库（次品不进库存，不参与；与巡检同口径）
            int expectedStock = computeExpectedStock(inboundTotal, outTotal);

            int oldStock = sku.getStockQuantity() != null ? sku.getStockQuantity() : 0;
            if (oldStock != expectedStock) {
                sku.setStockQuantity(expectedStock);
                toUpdate.add(sku);
                fixed++;
                Map<String, Object> d = new HashMap<>();
                d.put("skuCode", sku.getSkuCode());
                d.put("styleNo", sku.getStyleNo());
                d.put("color", sku.getColor());
                d.put("size", sku.getSize());
                d.put("oldStock", oldStock);
                d.put("newStock", expectedStock);
                d.put("inbound", inboundTotal);
                d.put("outstock", outTotal);
                d.put("defect", defectTotal);
                details.add(d);
                log.info("[ProductSkuOrchestrator] SKU库存修正: {} {} {} {} {} -> {}（合格入库{}-出库{}，次品{}不参与）",
                        sku.getSkuCode(), sku.getStyleNo(), sku.getColor(), sku.getSize(),
                        oldStock, expectedStock, inboundTotal, outTotal, defectTotal);
            } else {
                unchanged++;
            }
        }

        // 批量更新（修复 N+1 更新）
        if (!toUpdate.isEmpty()) {
            productSkuService.updateBatchById(toUpdate);
        }

        Map<String, Object> result = new HashMap<>();
        result.put("totalSkus", allSkus.size());
        result.put("fixed", fixed);
        result.put("unchanged", unchanged);
        result.put("details", details);
        log.info("[ProductSkuOrchestrator] SKU库存重新计算完成：共{}个SKU，修正{}个，未变{}个",
                allSkus.size(), fixed, unchanged);
        return result;
    }

    // ===== D-637：以下方法从 ProductSkuController 下沉 =====

    /**
     * 查询 SKU 库存 + 最近一次入库的库位信息。
     *
     * <p>原先在 {@code ProductSkuController#getInventory} 里同时依赖
     * {@code ProductSkuService} 与 {@code ProductWarehousingService}，属跨服务取数。
     * 租户上下文由本方法内部读取。
     */
    public Result<Map<String, Object>> getInventory(String skuCode) {
        Long tid = UserContext.tenantId();
        ProductSku sku = productSkuService.getOne(new LambdaQueryWrapper<ProductSku>()
                .eq(ProductSku::getSkuCode, skuCode)
                .eq(ProductSku::getTenantId, tid));
        if (sku == null) {
            return Result.fail("SKU not found");
        }
        Map<String, Object> result = new HashMap<>();
        result.put("stock", sku.getStockQuantity());

        ProductWarehousing latest = productWarehousingService.lambdaQuery()
                .eq(ProductWarehousing::getSkuCode, skuCode)
                .eq(ProductWarehousing::getTenantId, tid)
                .eq(ProductWarehousing::getDeleteFlag, 0)
                .orderByDesc(ProductWarehousing::getWarehousingEndTime)
                .last("LIMIT 1")
                .one();
        if (latest != null) {
            result.put("warehouseLocation", latest.getWarehouse());
            result.put("warehouseAreaId", latest.getWarehouseAreaId());
            result.put("warehouseAreaName", latest.getWarehouseAreaName());
        }
        return Result.success(result);
    }

    /** SKU 分页列表（按款号精确匹配 / 按 SKU 编码模糊匹配） */
    public Page<ProductSku> listSkus(int page, int pageSize, String styleNo, String skuCode) {
        Page<ProductSku> pageParam = new Page<>(page, pageSize);
        LambdaQueryWrapper<ProductSku> wrapper = new LambdaQueryWrapper<>();
        wrapper.eq(ProductSku::getTenantId, UserContext.tenantId());

        if (StringUtils.hasText(styleNo)) {
            wrapper.eq(ProductSku::getStyleNo, styleNo.trim());
        }
        if (StringUtils.hasText(skuCode)) {
            wrapper.like(ProductSku::getSkuCode, skuCode.trim());
        }

        wrapper.orderByDesc(ProductSku::getId);
        return productSkuService.page(pageParam, wrapper);
    }

    /**
     * 更新单个 SKU。
     *
     * <p>库存量/版本/编码/款号由后端以既有行为准，不接受前端覆盖
     * （库存改动只能走 {@link #updateStock}，否则会绕过库存流水）。
     */
    public Result<Boolean> updateSku(Long id, ProductSku sku) {
        Long tid = UserContext.tenantId();

        ProductSku existing = productSkuService.getById(id);
        if (existing == null) {
            return Result.fail("SKU不存在");
        }
        if (!tid.equals(existing.getTenantId())) {
            return Result.fail("无权操作其他租户数据");
        }

        sku.setId(id);
        sku.setTenantId(existing.getTenantId());
        sku.setStockQuantity(existing.getStockQuantity());
        sku.setVersion(existing.getVersion());
        sku.setSkuCode(existing.getSkuCode());
        sku.setStyleNo(existing.getStyleNo());

        return Result.success(productSkuService.updateById(sku));
    }

    /** 指定款号所有颜色的图片映射 */
    public Map<String, String> getStyleColorImages(String styleNo) {
        return productSkuService.getStyleColorImages(styleNo);
    }

    /** 按款号 + 颜色取单个 SKU 的颜色图片 */
    public String getSkuColorImage(String styleNo, String color) {
        return productSkuService.getSkuColorImage(styleNo, color);
    }
}
