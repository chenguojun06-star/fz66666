package com.fashion.supplychain.production.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.baomidou.mybatisplus.annotation.Version;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import lombok.Data;

/**
 * 生产订单实体类
 */
@Data
@TableName("t_production_order")
public class ProductionOrder {

    /**
     * 主键ID
     */
    @TableId(type = IdType.ASSIGN_UUID)
    private String id;

    /**
     * 订单号
     */
    private String orderNo;

    private String qrCode;

    private String color;

    private String size;

    /**
     * SKU 编号（款号+颜色+尺码组合）
     */
    private String sku;

    /**
     * 是否自动生成 SKU（默认 false，由用户控制）
     * true=裁剪/样衣创建时系统自动生成 SKU-前缀；false=只走颜色尺码，SKU 留空让用户自己填
     */
    @TableField("sku_auto_generate")
    private Boolean skuAutoGenerate;

    @TableField("order_details")
    private String orderDetails;

    @TableField(exist = false)
    private String operationRemark;

    @TableField("progress_workflow_json")
    private String progressWorkflowJson;

    @TableField("progress_workflow_locked")
    private Integer progressWorkflowLocked;

    @TableField("progress_workflow_locked_at")
    private LocalDateTime progressWorkflowLockedAt;

    @TableField("progress_workflow_locked_by")
    private String progressWorkflowLockedBy;

    @TableField("progress_workflow_locked_by_name")
    private String progressWorkflowLockedByName;

    /**
     * 转厂操作历史日志（JSON 数组）
     * 每次转厂追加一条记录，支持撤回（最近一条 status=active 的记录可以 undo）
     * 结构：[{"seq":1,"timestamp":"...","operator":"...","oldFactoryId":"...","oldFactoryName":"...","newFactoryId":"...","newFactoryName":"...","isFullTransfer":true,"transferQuantity":null,"colorSizeLines":null,"reason":"...","status":"active"}]
     */
    @TableField("transfer_log_json")
    private String transferLogJson;

    /**
     * 款号ID
     */
    private String styleId;

    /**
     * SKC
     */
    private String skc;

    /**
     * 款号
     */
    private String styleNo;

    /**
     * 款名
     */
    private String styleName;

    /**
     * 加工厂ID
     */
    private String factoryId;

    /**
     * 加工厂名称
     */
    private String factoryName;

    /**
     * 生产组织节点ID快照
     */
    private String orgUnitId;

    /**
     * 归属部门节点ID快照
     */
    private String parentOrgUnitId;

    /**
     * 归属部门名称快照
     */
    private String parentOrgUnitName;

    /**
     * 组织路径快照
     */
    private String orgPath;

    /**
     * 工厂内外标签快照
     */
    private String factoryType;

    /**
     * 加工厂联系人
     */
    private String factoryContactPerson;

    /**
     * 加工厂联系电话
     */
    private String factoryContactPhone;

    /**
     * 跟单员（从样衣开发带入，可修改）
     */
    @TableField("merchandiser")
    private String merchandiser;

    /**
     * D-938：跟单员用户ID（与 merchandiser 姓名双写过渡）
     */
    @TableField("merchandiser_id")
    private Long merchandiserId;

    /**
     * CRM客户ID（关联t_customer.id，映射customer_id列）
     */
    @TableField("customer_id")
    private String customerId;

    /**
     * 客户公司名称（冗余快照，从样衣开发带入或CRM选择带入）
     */
    private String company;

    /**
     * CRM客户名称（快照，从Customer.companyName带入，优先于company显示）
     */
    @TableField("customer_name")
    private String customerName;

    /**
     * 销售渠道：天猫/抖音/京东/拼多多/线下门店/私域/定制/其他（从样衣开发带入）
     */
    @TableField("sales_channel")
    private String salesChannel;

    /**
     * 客户联系人（从样衣开发带入）
     */
    @TableField("customer_contact")
    private String customerContact;

    /**
     * 客户联系电话（从样衣开发带入）
     */
    @TableField("customer_phone")
    private String customerPhone;

    /**
     * 客户收货地址（从样衣开发带入，用于打印单据）
     */
    @TableField("customer_address")
    private String customerAddress;

    /**
     * 品类（从样衣开发带入，可修改）
     */
    @TableField("product_category")
    private String productCategory;

    /**
     * 纸样师（从样衣开发带入，可修改）
     */
    @TableField("pattern_maker")
    private String patternMaker;

    /**
     * 订单数量
     */
    private Integer orderQuantity;

    /**
     * 完成数量
     */
    private Integer completedQuantity;

    /**
     * 物料到位率(%)
     */
    @TableField("material_arrival_rate")
    private Integer materialArrivalRate;

    /**
     * 采购人工确认完成(0=未确认, 1=已确认)
     * 用于物料到货率≥50%但<100%时，人为确认采购完成
     */
    @TableField("procurement_manually_completed")
    private Integer procurementManuallyCompleted;

    /**
     * 采购确认人ID
     */
    @TableField("procurement_confirmed_by")
    private String procurementConfirmedBy;

    /**
     * 采购确认人姓名
     */
    @TableField("procurement_confirmed_by_name")
    private String procurementConfirmedByName;

    /**
     * 采购确认时间
     */
    @TableField("procurement_confirmed_at")
    private LocalDateTime procurementConfirmedAt;

    /**
     * 采购确认备注（说明为什么物料未到齐就确认）
     */
    @TableField("procurement_confirm_remark")
    private String procurementConfirmRemark;

    /**
     * 生产进度(%)
     */
    @TableField("production_progress")
    private Integer productionProgress;

    /**
     * 状态(pending:待生产, production:生产中, completed:已完成, delayed:已逾期,
     * scrapped:已报废, cancelled:已取消, closed:已关单, archived:已归档,
     * paused:已暂停, returned:已退回)
     */
    private String status;

    /** D-310：限制外发工厂自主发货（1=禁止；订单异常时由管理方在订单上单独锁定） */
    private Integer factoryShipLocked;

    /**
     * 紧急程度(urgent:急单, normal:普通，默认普通)
     */
    @TableField("urgency_level")
    private String urgencyLevel;

    @TableField("urge_count")
    private Integer urgeCount;

    @TableField("last_urge_time")
    private LocalDateTime lastUrgeTime;

    /**
     * 订单类型(FIRST:首单, REORDER:翻单，默认FIRST)
     */
    @TableField("plate_type")
    private String plateType;

    private Boolean isQuickResponse;

    private Integer standardDeliveryDays;

    private Integer actualDeliveryDays;

    private String deliverySlaStatus;

    /**
     * 计划开始日期
     */
    private LocalDateTime plannedStartDate;

    /**
     * 计划完成日期
     */
    private LocalDateTime plannedEndDate;

    /**
     * 实际开始日期
     */
    private LocalDateTime actualStartDate;

    /**
     * 实际完成日期
     */
    private LocalDateTime actualEndDate;

    /**
     * 创建时间
     */
    private LocalDateTime createTime;

    /**
     * 更新时间
     */
    private LocalDateTime updateTime;

    /**
     * 删除标志(0:正常,1:删除)
     */
    private Integer deleteFlag;

    @TableField(exist = false)
    private String styleCover;

    @TableField(exist = false)
    private String coverImage;

    @TableField(exist = false)
    private String styleImage;

    @TableField(exist = false)
    private Integer cuttingQuantity;

    @TableField(exist = false)
    private Integer cuttingBundleCount;

    @TableField(exist = false)
    private Map<String, Integer> stageScannedBundleCount;

    /** 每工序已扫码件数（SUM quantity），手机端扫码后件数与扫码联动 */
    @TableField(exist = false)
    private Map<String, Integer> stageScannedBundleQty;

    /**
     * 裁剪任务详情（用于判断裁剪是否真正完成）
     * 包含 receivedTime, bundledTime, status 等字段
     */
    @TableField(exist = false)
    private CuttingTask cuttingTask;

    @TableField(exist = false)
    private String currentProcessName;

    @TableField(exist = false)
    private Integer warehousingQualifiedQuantity;

    @TableField(exist = false)
    private Integer outstockQuantity;

    @TableField(exist = false)
    private Integer inStockQuantity;

    @TableField("factory_unit_price")
    private BigDecimal factoryUnitPrice;

    @TableField("order_unit_price")
    private BigDecimal orderUnitPrice;

    @TableField("order_unit_price_type")
    private String orderUnitPriceType;

    @TableField(exist = false)
    private BigDecimal quotationUnitPrice;

    @TableField(exist = false)
    private LocalDateTime orderStartTime;

    @TableField(exist = false)
    private LocalDateTime orderEndTime;

    /**
     * 创建人ID（数据库字段）
     */
    private String createdById;

    /**
     * 创建人姓名（数据库字段）
     */
    private String createdByName;

    @TableField(exist = false)
    private String orderOperatorName;

    @TableField(exist = false)
    private Integer orderCompletionRate;

    @TableField(exist = false)
    private LocalDateTime procurementStartTime;

    @TableField(exist = false)
    private LocalDateTime procurementEndTime;

    @TableField(exist = false)
    private String procurementOperatorName;

    @TableField(exist = false)
    private Integer procurementCompletionRate;

    @TableField(exist = false)
    private LocalDateTime cuttingStartTime;

    @TableField(exist = false)
    private LocalDateTime cuttingEndTime;

    @TableField(exist = false)
    private String cuttingOperatorName;

    @TableField(exist = false)
    private Integer cuttingCompletionRate;

    @TableField(exist = false)
    private LocalDateTime sewingStartTime;

    @TableField(exist = false)
    private LocalDateTime sewingEndTime;

    @TableField(exist = false)
    private String sewingOperatorName;

    @TableField(exist = false)
    private Integer sewingCompletionRate;

    @TableField(exist = false)
    private LocalDateTime qualityStartTime;

    @TableField(exist = false)
    private LocalDateTime qualityEndTime;

    @TableField(exist = false)
    private String qualityOperatorName;

    @TableField(exist = false)
    private Integer qualityCompletionRate;

    @TableField(exist = false)
    private LocalDateTime warehousingStartTime;

    @TableField(exist = false)
    private LocalDateTime warehousingEndTime;

    @TableField(exist = false)
    private String warehousingOperatorName;

    @TableField(exist = false)
    private Integer warehousingCompletionRate;

    // ==================== 车缝环节字段（新增）====================

    /**
     * 车缝开始时间
     */
    @TableField(exist = false)
    private LocalDateTime carSewingStartTime;

    /**
     * 车缝完成时间
     */
    @TableField(exist = false)
    private LocalDateTime carSewingEndTime;

    /**
     * 车缝员姓名
     */
    @TableField(exist = false)
    private String carSewingOperatorName;

    /**
     * 车缝完成率(%)
     */
    @TableField(exist = false)
    private Integer carSewingCompletionRate;

    // ==================== 大烫环节字段（新增）====================

    /**
     * 大烫开始时间
     */
    @TableField(exist = false)
    private LocalDateTime ironingStartTime;

    /**
     * 大烫完成时间
     */
    @TableField(exist = false)
    private LocalDateTime ironingEndTime;

    /**
     * 大烫员姓名
     */
    @TableField(exist = false)
    private String ironingOperatorName;

    /**
     * 大烫完成率(%)
     */
    @TableField(exist = false)
    private Integer ironingCompletionRate;

    // ==================== 二次工艺环节字段（新增）====================

    /**
     * 二次工艺开始时间
     */
    @TableField(exist = false)
    private LocalDateTime secondaryProcessStartTime;

    /**
     * 二次工艺完成时间
     */
    @TableField(exist = false)
    private LocalDateTime secondaryProcessEndTime;

    /**
     * 二次工艺操作员姓名
     */
    @TableField(exist = false)
    private String secondaryProcessOperatorName;

    /**
     * 二次工艺完成率(%)
     */
    @TableField(exist = false)
    private Integer secondaryProcessCompletionRate;

    /**
     * 二次工艺完成率别名（前端列表页使用 secondaryProcessRate）
     */
    @TableField(exist = false)
    private Integer secondaryProcessRate;

    /**
     * 尾部工序完成率(%，如剪线，前端列表页使用 tailProcessRate）
     */
    @TableField(exist = false)
    private Integer tailProcessRate;

    /**
     * 款式是否配置了二次工艺（用于前端判断是否显示二次工艺进度列）
     */
    @TableField(exist = false)
    private Boolean hasSecondaryProcess;

    // ==================== 包装环节字段（新增）====================

    /**
     * 包装开始时间
     */
    @TableField(exist = false)
    private LocalDateTime packagingStartTime;

    /**
     * 包装完成时间
     */
    @TableField(exist = false)
    private LocalDateTime packagingEndTime;

    /**
     * 包装员姓名
     */
    @TableField(exist = false)
    private String packagingOperatorName;

    /**
     * 包装完成率(%)
     */
    @TableField(exist = false)
    private Integer packagingCompletionRate;

    // ==================== 质量统计字段（新增）====================

    /**
     * 次品数量
     */
    @TableField(exist = false)
    private Integer unqualifiedQuantity;

    /**
     * 返修数量
     */
    @TableField(exist = false)
    private Integer repairQuantity;

    /**
     * 备注
     */
    private String remarks;

    /**
     * 节点操作记录(委派工厂/指定领取人/备注等)
     * JSON格式存储各节点的操作信息
     */
    @TableField("node_operations")
    private String nodeOperations;

    /**
     * 预计出货日期（客户交期，精确到小时分钟）
     */
    private LocalDateTime expectedShipDate;

    /** 采购预算工时（小时） */
    private Integer procurementBudgetHours;

    /** 裁剪预算工时（小时） */
    private Integer cuttingBudgetHours;

    /** 二次工艺预算工时（小时） */
    private Integer secondaryProcessBudgetHours;

    /** 车缝预算工时（小时） */
    private Integer carSewingBudgetHours;

    /** 大烫预算工时（小时） */
    private Integer ironingBudgetHours;

    /** 包装预算工时（小时） */
    private Integer packagingBudgetHours;

    /** 质检预算工时（小时） */
    private Integer qualityBudgetHours;

    /** 入库预算工时（小时） */
    private Integer warehousingBudgetHours;

    /**
     * SKU 明细列表（用于扫码场景）
     * 从 orderDetails JSON 字段解析而来
     */
    @TableField(exist = false)
    private List<Map<String, Object>> items;

    /**
     * 工序节点单价列表（虚拟字段，从 progressWorkflowJson.nodes 解析而来）
     * 格式：[{"id":"07","name":"裁剪","unitPrice":0.5,...}, ...]
     */
    @TableField(exist = false)
    private List<Object> progressNodeUnitPrices;

    /**
     * 关联电商单号（虚拟字段，来自 t_ecommerce_order.order_no，出库后回写 or 批量关联）
     * 仅在列表查询时由 Orchestrator 批量填充
     */
    @TableField(exist = false)
    private String ecOrderNo;

    /**
     * 关联电商平台（虚拟字段，与 ecOrderNo 同批次填充）
     * 如 TB/JD/PDD/DY
     */
    @TableField(exist = false)
    private String ecPlatform;

    /**
     * 平台代码（持久化字段，从EC订单同步）
     * 如 TB/JD/PDD/DY/XHS/WC/SFY/SY/JST
     */
    @TableField("platform_code")
    private String platformCode;

    /**
     * 下单业务类型：FOB=离岸价交货, ODM=原创设计制造, OEM=代工贴牌, CMT=纯加工
     */
    private String orderBizType;

    /**
     * 订单业务来源类型（来自样衣、电商平台等）
     */
    @TableField("source_biz_type")
    private String sourceBizType;

    /**
     * 是否已推送至订单系统（1=已推送，0=未推送）
     */
    @TableField("pushed_to_order")
    private Integer pushedToOrder;

    /**
     * 下单单价模式：PROCESS=工序单价，SIZE=尺码单价，MANUAL=手动单价
     */
    @TableField("pricing_mode")
    private String pricingMode;

    /**
     * 散剪单价模式：FOLLOW_ORDER=跟随下单单价，MANUAL=手动散剪单价
     */
    @TableField("scatter_pricing_mode")
    private String scatterPricingMode;

    /**
     * 散剪单价快照（元/件）
     */
    @TableField("scatter_cutting_unit_price")
    private BigDecimal scatterCuttingUnitPrice;

    /**
     * 乐观锁版本号（并发状态更新防覆盖）
     */
    @Version
    private Integer version;

    @TableField(fill = FieldFill.INSERT)
    private Long tenantId;

    /**
     * 扩展字段JSON（租户自定义字段值的存储载体）
     * 由 t_field_config 定义字段元数据，ext_json 存储字段值
     */
    private String extJson;

    // ==================== 成本汇总字段（新增）====================

    /**
     * 面辅料成本汇总（内部工厂采购成本）
     */
    @TableField("material_cost")
    private BigDecimal materialCost;

    /**
     * 订单总成本 = 加工费 + 面辅料成本
     */
    @TableField("total_cost")
    private BigDecimal totalCost;
}
