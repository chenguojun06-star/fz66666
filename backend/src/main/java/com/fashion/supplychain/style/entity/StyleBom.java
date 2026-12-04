package com.fashion.supplychain.style.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.TableField;
import lombok.Data;
import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 款号BOM表实体类
 */
@Data
@TableName("t_style_bom")
public class StyleBom {

    @TableId(type = IdType.ASSIGN_UUID)
    private String id;

    /**
     * 关联款号ID
     */
    private Long styleId;

    /**
     * 物料编码
     */
    private String materialCode;

    /**
     * 物料名称
     */
    private String materialName;

    /**
     * 物料成分（优先从面辅料资料带入）
     */
    private String fabricComposition;

    /**
     * 克重（面料专属）
     */
    private String fabricWeight;

    private String materialType;

    /**
     * 分组名称（已废弃：保留字段，向后兼容，新逻辑请使用 partCode/partName）
     */
    private String groupName;

    /**
     * 部位编码（引用 t_dict.dict_type=garment_part，如 GARMENT_PART_UPPER 表示上装）
     * 默认 GARMENT_PART_WHOLE（整件），套装/亲子装/拼接款按部位区分
     */
    private String partCode;

    /**
     * 部位名称（冗余字段，便于展示，如：上装、下装、马甲、里布）
     */
    private String partName;

    /**
     * 子部位名称（如：袖口、领子、门襟、下摆、口袋；为空表示主部位整件使用）
     * 与 part_code 配合形成两级部位，支持多面料拼接款精细化管理
     */
    private String subPartName;

    /**
     * 颜色
     */
    private String color;

    private String specification;

    /**
     * 尺码/规格
     */
    private String size;

    /**
     * 单位
     */
    private String unit;

    /**
     * 单件用量
     */
    private BigDecimal usageAmount;

    /**
     * 开发用量（开发阶段预估用量，输入后自动带入单件用量）
     */
    private BigDecimal devUsageAmount;

    /**
     * 码数用量配比（JSON，格式：{"S":1.5,"M":1.6,"L":1.7}，为空则统一用 usageAmount）
     */
    private String sizeUsageMap;

    /**
     * 纸样录入各码用量（原始单位）
     */
    private String patternSizeUsageMap;

    /**
     * 各码规格尺寸（JSON，常用于拉链长度cm）
     */
    private String sizeSpecMap;

    /**
     * 纸样录入单位
     */
    private String patternUnit;

    /**
     * 米重换算值：每公斤对应的米数（米/公斤）
     */
    private BigDecimal conversionRate;

    /**
     * 损耗率(%)
     */
    private BigDecimal lossRate;

    private BigDecimal unitPrice;

    private BigDecimal totalPrice;

    /**
     * 供应商（旧字段，兼容保留）
     */
    private String supplier;

    /**
     * 供应商ID（关联t_factory表）
     */
    private String supplierId;

    /**
     * 供应商联系人
     */
    private String supplierContactPerson;

    /**
     * 供应商联系电话
     */
    private String supplierContactPhone;

    /**
     * 备注
     */
    private String remark;

    /**
     * 库存状态：sufficient=充足, insufficient=不足, none=无库存, unchecked=未检查
     */
    private String stockStatus;

    /**
     * 可用库存数量（quantity - locked_quantity）
     */
    private Integer availableStock;

    /**
     * 需采购数量（需求量 - 可用库存 - 在途，最小为0）
     */
    private Integer requiredPurchase;

    /**
     * D-926：在途数量（已下单未到货），仅展示不落库。
     * 有在途时即使库存为 0 也不该催着再下单。
     */
    @TableField(exist = false)
    private Integer inTransitQty;

    /**
     * D-926：在途最早预计到货日（yyyy-MM-dd），仅展示不落库。
     */
    @TableField(exist = false)
    private String inTransitEta;

    /**
     * 领取人
     */
    private String assignee;

    /**
     * 开始时间
     */
    private LocalDateTime startTime;

    /**
     * 完成时间
     */
    private LocalDateTime completedTime;

    private LocalDateTime createTime;
    private LocalDateTime updateTime;

    /**
     * 物料图片URLs（JSON数组字符串，例如：["https://...","https://..."]）
     * 自动从面辅料资料带出，也可手动上传
     */
    private String imageUrls;

    @TableField(fill = FieldFill.INSERT)
    private Long tenantId;
}
