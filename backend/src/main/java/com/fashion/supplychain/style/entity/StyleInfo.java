package com.fashion.supplychain.style.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.FieldFill;
import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonAlias;
import java.time.LocalDateTime;
import java.math.BigDecimal;
import lombok.Data;

/**
 * 款号资料实体类
 */
@Data
@TableName("t_style_info")
public class StyleInfo {

    /**
     * 主键ID
     */
    @TableId(type = IdType.AUTO)
    private Long id;

    /**
     * 款号
     * 支持多种字段名别名
     */
    @JsonAlias({"style_no", "styleCode"})
    private String styleNo;

    /**
     * SKC统编号
     */
    private String skc;

    private String skuMode;

    /**
     * 是否使用SKU前缀：1=加SKU，0=不加
     */
    private Integer useSkuPrefix;

    /**
     * 款名
     * 支持多种前端字段名: styleName, styleNameCN, style_name
     */
    @JsonAlias({"styleNameCN", "style_name", "name"})
    private String styleName;

    /**
     * 品类
     */
    private String category;

    /**
     * 单价
     */
    private BigDecimal price;

    /**
     * 吊牌价（选填）
     */
    @TableField("tag_price")
    private BigDecimal tagPrice;

    /**
     * 销售价（选填）
     */
    @TableField("sales_price")
    private BigDecimal salesPrice;

    /**
     * 生产周期(天)
     */
    private Integer cycle;

    /**
     * 描述
     */
    private String description;

    /**
     * 年份
     */
    private Integer year;

    /**
     * 月份
     */
    private Integer month;

    /**
     * 季节
     */
    private String season;

    /**
     * 颜色
     */
    private String color;

    /**
     * 码数
     */
    private String size;

    /**
     * 样板数
     */
    private Integer sampleQuantity;

    /**
     * 封面图片
     */
    private String cover;

    /**
     * D-800：主图组（JSON 数组，最多 5 张，第 1 张为主图）。
     *
     * <p>淘宝 / 拼多多 / 天猫商品主图均为 5 张，第 1 张作为搜索结果展示图，
     * 原 {@code cover} 是单值只能放 1 张。
     *
     * <p><b>与 {@code cover} 的关系</b>：不废弃 cover —— C 端列表卡片、商品列表
     * 缩略图、款式图列工厂（styleImageColumns）都在读它，改它等于全链路返工。
     * 约定 <b>coverGroup[0] === cover</b>，由后端写入时保证同步；
     * 为空（历史数据）时前端与 C 端一律回退读 cover。
     */
    private String coverGroup;

    /** D-763：是否上架 C 端店铺（仅上架款式在店铺可见，价格/库存以服务端为准） */
    private Integer shopListed;

    /** D-763：上架时间 */
    private LocalDateTime shopListingTime;

    /**
     * AI视觉图像分析摘要（豆包Vision识别结果，用于持久化缓存，避免重复调用AI）
     */
    @TableField("image_insight")
    private String imageInsight;

    /**
     * Agnes视觉模型原始识别描述（未经DeepSeek加工，用于前端展示工艺识别详情）
     */
    @TableField("vision_raw")
    private String visionRaw;

    /** AI难度评分 1-10 */
    @TableField("difficulty_score")
    private Integer difficultyScore;

    /** AI难度级别：SIMPLE / MEDIUM / COMPLEX / HIGH_END */
    @TableField("difficulty_level")
    private String difficultyLevel;

    /** AI难度中文标签：简单款 / 中等难度 / 工艺复杂 / 高定级 */
    @TableField("difficulty_label")
    private String difficultyLabel;

    /** AI难度定价倍率（如 1.00 / 1.15 / 1.35 / 1.60） */
    @TableField("pricing_multiplier")
    private BigDecimal pricingMultiplier;

    /**
     * 状态：ENABLED-启用，DISABLED-禁用
     */
    private String status;

    /**
     * 创建时间
     */
    @JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss")
    private LocalDateTime createTime;

    /**
     * 交板日期
     */
    @JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss")
    private LocalDateTime deliveryDate;

    /**
     * 更新时间
     */
    @JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss")
    private LocalDateTime updateTime;

    /**
     * 最后维护人
     */
    @TableField("update_by")
    private String updateBy;

    private String patternStatus;

    @JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss")
    private LocalDateTime patternStartTime;

    @JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss")
    private LocalDateTime patternCompletedTime;

    /**
     * 纸样领取人
     */
    private String patternAssignee;

    /**
     * BOM领取人
     */
    private String bomAssignee;

    /**
     * BOM开始时间
     */
    @JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss")
    private LocalDateTime bomStartTime;

    /**
     * BOM完成时间
     */
    @JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss")
    private LocalDateTime bomCompletedTime;

    /**
     * 尺码领取人
     */
    private String sizeAssignee;

    /**
     * 尺码开始时间
     */
    @JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss")
    private LocalDateTime sizeStartTime;

    /**
     * 尺码完成时间
     */
    @JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss")
    private LocalDateTime sizeCompletedTime;

    /**
     * 工序领取人
     */
    private String processAssignee;

    /**
     * 工序开始时间
     */
    @JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss")
    private LocalDateTime processStartTime;

    /**
     * 工序完成时间
     */
    @JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss")
    private LocalDateTime processCompletedTime;

    /**
     * 生产制单领取人
     */
    private String productionAssignee;

    /**
     * 生产制单开始时间
     */
    @JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss")
    private LocalDateTime productionStartTime;

    /**
     * 生产制单完成时间
     */
    @JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss")
    private LocalDateTime productionCompletedTime;

    /**
     * 二次工艺领取人
     */
    private String secondaryAssignee;

    /**
     * 二次工艺开始时间
     */
    @JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss")
    private LocalDateTime secondaryStartTime;

    /**
     * 二次工艺完成时间
     */
    @JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss")
    private LocalDateTime secondaryCompletedTime;

    /**
     * 码数单价配置人
     */
    private String sizePriceAssignee;

    /**
     * 码数单价开始时间
     */
    @JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss")
    private LocalDateTime sizePriceStartTime;

    /**
     * 码数单价完成时间
     */
    @JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss")
    private LocalDateTime sizePriceCompletedTime;

    /** BOM清单预算工时（小时） */
    private Integer bomBudgetHours;

    /** 纸样开发预算工时（小时） */
    private Integer patternBudgetHours;

    /** 尺寸表预算工时（小时） */
    private Integer sizeBudgetHours;

    /** 工序单价预算工时（小时） */
    private Integer processBudgetHours;

    /** 生产制单预算工时（小时） */
    private Integer productionBudgetHours;

    /** 二次工艺预算工时（小时） */
    private Integer secondaryBudgetHours;

    /** 码数单价预算工时（小时） */
    private Integer sizePriceBudgetHours;

    private String sampleStatus;

    private Integer sampleProgress;

    @JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss")
    private LocalDateTime sampleStartTime;

    @JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss")
    private LocalDateTime sampleCompletedTime;

    /** 样衣审核状态：PASS / REWORK / REJECT，null 表示未审核 */
    private String sampleReviewStatus;

    /** 样衣审核评语（选填） */
    private String sampleReviewComment;

    /** 样衣审核人 */
    private String sampleReviewer;

    @JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss")
    private LocalDateTime sampleReviewTime;

    /** 样衣审核图片（JSON数组格式，存储图片URL列表） */
    @TableField("sample_review_images")
    private String sampleReviewImages;

    /** 开发来源类型：SELF_DEVELOPED / SELECTION_CENTER */
    private String developmentSourceType;

    /** 开发来源明细：自主开发 / 外部市场 / 供应商 / 客户定制 / 内部选品 */
    private String developmentSourceDetail;

    // ==================== 销售渠道与客户信息 ====================

    /** 销售渠道：天猫/抖音/京东/拼多多/线下门店/私域/定制/其他 */
    @TableField("sales_channel")
    private String salesChannel;

    /** 客户ID，关联客户资料表 */
    @TableField("customer_id")
    private String customerId;

    /** 客户名称（冗余存储，用于打印和展示） */
    @TableField("customer_name")
    private String customerName;

    /** 客户联系人 */
    @TableField("customer_contact")
    private String customerContact;

    /** 客户联系电话 */
    @TableField("customer_phone")
    private String customerPhone;

    /** 客户收货地址（用于打印单据） */
    @TableField("customer_address")
    private String customerAddress;

    @TableField(exist = false)
    private String progressNode;

    @TableField(exist = false)
    @JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss")
    private LocalDateTime completedTime;

    @TableField(exist = false)
    private String latestOrderNo;

    @TableField(exist = false)
    private String latestOrderStatus;

    @TableField(exist = false)
    @JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss")
    private LocalDateTime latestOrderTime;

    @TableField(exist = false)
    private Integer latestProductionProgress;

    @TableField(exist = false)
    private String latestPatternStatus;

    @TableField(exist = false)
    @JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss")
    private LocalDateTime maintenanceTime;

    @TableField(exist = false)
    private String maintenanceMan;

    @TableField(exist = false)
    private String maintenanceRemark;

    @TableField(exist = false)
    private Integer orderCount;

    /**
     * 下单总件数
     */
    @TableField(exist = false)
    private Integer totalOrderQuantity;

    /**
     * 最近下单人
     */
    @TableField(exist = false)
    private String latestOrderCreator;

    /**
     * 报废数量（来自入库质检报废记录聚合）
     */
    @TableField(exist = false)
    private Integer scrapQuantity;

    /**
     * 入库总数量（来自 t_product_warehousing.qualified_quantity 聚合）
     */
    @TableField(exist = false)
    private Integer totalWarehousedQuantity;

    @TableField(exist = false)
    private Integer stockQuantity;

    /**
     * 采购进度（0-100，基于 MaterialPurchase 表状态聚合：completed/total*100）
     * 行业标准：采购是供应链模块（数据驱动），不属于生产工序配置
     */
    @TableField(exist = false)
    private Integer procurementProgress;

    /**
     * 采购开始时间：取该款式下最早一笔采购单的创建时间（MIN(create_time)）
     * 用于样衣详情页 stages 视图物料采购节点显示开始日期
     */
    @TableField(exist = false)
    private LocalDateTime procurementStartTime;

    /**
     * 采购完成时间：取该款式下最晚一笔采购单的到货时间（MAX(received_time)）
     * 仅当 procurementProgress=100（全部采购单已完成）时填充
     */
    @TableField(exist = false)
    private LocalDateTime procurementCompletedTime;

    /**
     * 码数颜色配置（JSON格式）
     * 存储样板的尺码、颜色、数量配置信息
     */
    private String sizeColorConfig;

    /**
     * 设计师（复用sampleNo字段）
     */
    private String sampleNo;

    /**
     * 设计号（复用vehicleSupplier字段）
     */
    private String vehicleSupplier;

    /**
     * 纸样师（复用sampleSupplier字段）
     */
    private String sampleSupplier;

    /**
     * 纸样号
     */
    private String patternNo;

    /**
     * 车板师
     */
    private String plateWorker;

    /**
     * 板类（首单/复板/公司版等）
     */
    private String plateType;

    /**
     * 跟单员（复用orderType字段，保留姓名供展示/打印/历史单据）
     */
    private String orderType;

    /**
     * D-938：跟单员用户ID（与 orderType 姓名双写过渡，避免改名/同名导致分配错位）
     */
    private Long merchandiserId;

    /**
     * 是否已推送到下单管理：0-未推送，1-已推送
     */
    private Integer pushedToOrder;

    /**
     * 推送到下单管理时间
     */
    @JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss")
    private LocalDateTime pushedToOrderTime;

    /**
     * 推送人姓名
     */
    private String pushedByName;

    /**
     * 客户
     */
    private String customer;

    /**
     * 订单号（关联的最新订单号）
     */
    private String orderNo;

    /**
     * 面料成分（洗水唛标签专用）
     * 如：70%棉 30%涤纶
     */
    private String fabricComposition;

    /**
     * 洗涤说明（洗水唛标签专用）
     * 如：30°C水洗，不可漂白，低温烘干
     */
    private String washInstructions;

    /**
     * U编码（品质追溯码）
     * 用于吊牌/洗水唛的品质追溯唯一编码
     */
    private String uCode;

    /**
     * 洗涤温度代码（洗水唛图标）
     * 枚举：W30/W40/W60/W95/HAND/NO
     */
    @TableField("wash_temp_code")
    private String washTempCode;

    /**
     * 漂白代码（洗水唛图标）
     * 枚举：ANY/NON_CHL/NO
     */
    @TableField("bleach_code")
    private String bleachCode;

    /**
     * 烘干代码（洗水唛图标）
     * 枚举：NORMAL/LOW/NO
     */
    @TableField("tumble_dry_code")
    private String tumbleDryCode;

    /**
     * 熨烫代码（洗水唛图标）
     * 枚举：LOW/MED/HIGH/NO
     */
    @TableField("iron_code")
    private String ironCode;

    /**
     * 干洗代码（洗水唛图标）
     * 枚举：YES/NO
     */
    @TableField("dry_clean_code")
    private String dryCleanCode;

    /**
     * 多部位面料成分（JSON字符串）
     * 格式：[{"part":"Lower","materials":"91.00% Polyester\n9.00% Spandex"},...]
     * 用于两件套/拼接款分部位标注成分，对应洗水唛打印
     */
    @TableField("fabric_composition_parts")
    private String fabricCompositionParts;

    /**
     * 洗涤护理图标代码（JSON数组字符串）
     * 格式：["wash_W30","bleach_NO","dry_NORMAL","iron_LOW","dryclean_A"]
     * 存储用户在洗水唛Tab中选择的护理图标代码列表
     * 优先于 washTempCode/bleachCode 等旧字段使用
     */
    @TableField("care_icon_codes")
    private String careIconCodes;

    @TableField("quality_grade")
    private String qualityGrade;

    @TableField("execute_standard")
    private String executeStandard;

    @TableField("safety_category")
    private String safetyCategory;

    @TableField("inspector")
    private String inspector;

    @TableField("inspection_date")
    private String inspectionDate;

    // ===== D-440：参考竞品"编辑商品(款)"字段集（V202709170100） =====

    /** 商品品牌 */
    private String brand;

    /** 虚拟分类 */
    private String virtualCategory;

    /** 供应商款号 */
    private String supplierStyleNo;

    /** 成本价（款级默认；SKU 级另有成本价） */
    private BigDecimal costPrice;

    /** 重量(kg) */
    private BigDecimal weightKg;

    /** 单位（如：件） */
    private String unit;

    /** 商品属性：finished成品/semi_finished半成品/raw_material原材料/packaging包材 */
    private String productNature;

    /** 长(cm) */
    private BigDecimal lengthCm;

    /** 宽(cm) */
    private BigDecimal widthCm;

    /** 高(cm) */
    private BigDecimal heightCm;

    /** 备注 */
    private String remark;

    /** 是否里布：true是/false否 */
    private Boolean hasLining;

    /** 打扮尺码 */
    private String printSize;

    /** 标签 */
    private String styleTags;

    /** 数量（类目属性自由数量） */
    private String attrQuantity;

    /**
     * 租户ID（多租户隔离，自动填充）
     */
    @TableField(fill = FieldFill.INSERT)
    private Long tenantId;

    /**
     * 删除标记
     */
    private Integer deleteFlag;

    // ==================== 生产制单编辑锁定字段 ====================

    /** 生产制单内容是否锁定：1=锁定（默认），0=已退回可编辑 */
    @TableField("description_locked")
    private Integer descriptionLocked;

    /** 生产制单退回备注 */
    @TableField("description_return_comment")
    private String descriptionReturnComment;

    /** 生产制单退回人 */
    @TableField("description_return_by")
    private String descriptionReturnBy;

    /** 生产制单退回时间 */
    @TableField("description_return_time")
    @JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss")
    private LocalDateTime descriptionReturnTime;

    // ==================== 纸样修改编辑锁定字段 ====================

    /** 纸样修改是否锁定：1=锁定（默认），0=已退回可编辑 */
    @TableField("pattern_rev_locked")
    private Integer patternRevLocked;

    /** 纸样修改退回备注 */
    @TableField("pattern_rev_return_comment")
    private String patternRevReturnComment;

    /** 纸样修改退回人 */
    @TableField("pattern_rev_return_by")
    private String patternRevReturnBy;

    /** 纸样修改退回时间 */
    @TableField("pattern_rev_return_time")
    @JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss")
    private LocalDateTime patternRevReturnTime;

    /**
     * 扩展字段 JSON（租户自定义字段值的存储载体）
     * 由 t_field_config 定义字段元数据，ext_json 存储字段值
     * 三端（PC/H5/小程序）共享同一份 ext_json
     */
    @TableField("ext_json")
    private String extJson;

    // ==================== 基础信息扩展字段（按样衣详情页-基础信息 Tab 重构新增） ====================

    /**
     * 商品类型：FINISHED=成品，SEMI_FINISHED=半成品
     * 对应前端"商品类型"单选按钮
     */
    @TableField("product_type")
    private String productType;

    /**
     * 商品主题（对应前端"商品主题"输入框，复用字典 dict_type='style_theme'）
     */
    @TableField("theme")
    private String theme;

    /**
     * 设计师（独立字段，原 sampleNo 字段保留向后兼容但前端表单改用 designer）
     */
    @TableField("designer")
    private String designer;

    /**
     * 供应商名称（冗余存储，用于展示和打印）
     * 对应前端"供应商"SupplierSelect 的 value
     */
    @TableField("supplier")
    private String supplier;

    /**
     * 供应商ID（关联 t_factory.id）
     */
    @TableField("supplier_id")
    private String supplierId;

    /**
     * 供应商联系人
     */
    @TableField("supplier_contact_person")
    private String supplierContactPerson;

    /**
     * 供应商联系电话
     */
    @TableField("supplier_contact_phone")
    private String supplierContactPhone;
}
