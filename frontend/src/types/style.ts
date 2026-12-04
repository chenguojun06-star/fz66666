// 样衣开发模块类型定义

export interface StyleInfo extends Record<string, unknown> {
  id?: string | number;
  styleNo: string;
  skc?: string;
  skuMode?: 'AUTO' | 'MANUAL';
  styleName: string;
  category: string;
  price: number;
  tagPrice?: number;
  salesPrice?: number;
  cycle: number;
  description?: string;
  year?: number;
  month?: number;
  season?: string;
  color?: string;
  size?: string;
  sampleQuantity?: number;
  deliveryDate?: string;
  /** 交付时间（旧字段名，与 deliveryDate 二选一使用） */
  deliveryTime?: string;
  cover?: string;
  status?: 'ENABLED' | 'DISABLED' | 'SCRAPPED' | string;
  createTime?: string;
  updateTime?: string;
  updateBy?: string;
  deleteFlag?: number;

  // ===== D-686：款式开发工作台用（预算工时/生产制单行/二次工序数）=====
  bomBudgetHours?: number;
  patternBudgetHours?: number;
  processBudgetHours?: number;
  productionBudgetHours?: number;
  secondaryBudgetHours?: number;
  /** 生产制单行（工作台编辑用） */
  productionReqRows?: string[];
  /** 二次工序数量 */
  secondaryProcessCount?: number;
  quantity?: number;
  progressNode?: string;
  completedTime?: string;
  latestOrderNo?: string;
  latestOrderStatus?: string;
  latestProductionProgress?: number;
  latestPatternStatus?: string;

  patternStatus?: string;
  patternStartTime?: string;
  patternCompletedTime?: string;
  sampleStatus?: string;
  sampleProgress?: number;
  sampleStartTime?: string;
  sampleCompletedTime?: string;

  // ===== 各开发阶段负责人 / 起止时间（D-677 补齐：StyleInfoTabs 等可去掉 as any）=====
  bomStatus?: string;
  bomAssignee?: string;
  bomStartTime?: string;
  bomCompletedTime?: string;
  patternAssignee?: string;
  sizeAssignee?: string;
  sizeStartTime?: string;
  sizeCompletedTime?: string;
  productionAssignee?: string;
  productionStartTime?: string;
  productionCompletedTime?: string;
  secondaryAssignee?: string;
  secondaryStartTime?: string;
  secondaryCompletedTime?: string;
  processAssignee?: string;
  processStartTime?: string;
  processCompletedTime?: string;
  sampleReviewStatus?: string;
  sampleReviewComment?: string;
  sampleReviewer?: string;
  sampleReviewTime?: string;
  /** 生产制单文本（生产 tab 初始化用） */
  productionRequirements?: string;
  /** SKU 前缀开关（SKU tab 用） */
  useSkuPrefix?: boolean;

  // ===== 旧版单值码数/颜色/数量字段（sizeColorConfig 之前的 legacy 结构，读取兼容用）=====
  size1?: string;
  size2?: string;
  size3?: string;
  size4?: string;
  size5?: string;
  color1?: string;
  color2?: string;
  color3?: string;
  color4?: string;
  color5?: string;
  qty1?: number;
  qty2?: number;
  qty3?: number;
  qty4?: number;
  qty5?: number;
  developmentSourceType?: 'SELF_DEVELOPED' | 'SELECTION_CENTER' | string;
  developmentSourceDetail?: string;

  // 销售渠道与客户信息
  salesChannel?: string;
  customerId?: string;
  customerName?: string;
  customerContact?: string;
  customerPhone?: string;
  customerAddress?: string;

  maintenanceTime?: string;
  maintenanceMan?: string;
  maintenanceRemark?: string;

  orderCount?: number;
  totalOrderQuantity?: number;
  latestOrderTime?: string;
  latestOrderCreator?: string;
  firstOrderTime?: string;
  scrapQuantity?: number;
  totalWarehousedQuantity?: number;
  stockQuantity?: number;
  /**
   * 采购进度（0-100，基于 t_material_purchase 表 status 聚合：completed/total*100）
   * 行业标准：采购是供应链模块（数据驱动），不属于生产工序配置
   */
  procurementProgress?: number;
  /**
   * 采购开始时间：取该款式下最早一笔采购单的创建时间（MIN(create_time)）
   * 用于样衣详情页/列表页 stages 视图"物料采购"节点开始时间显示
   */
  procurementStartTime?: string;
  /**
   * 采购完成时间：取该款式下最晚一笔采购单的到货时间（MAX(received_time)）
   * 仅当 procurementProgress=100（全部采购单已完成）时后端填充
   */
  procurementCompletedTime?: string;
  pushedToOrder?: number | boolean;
  pushedToOrderTime?: string;

  // 码数颜色配置（JSON字符串）
  sizeColorConfig?: string;

  // 扩展字段（JSON字符串或对象）
  extJson?: string | Record<string, unknown> | null;

  // 洗水唛 / 标签字段
  fabricComposition?: string;
  /** 多部位面料成分（JSON），格式：[{part, materials}]，用于两件套/拼接款 */
  fabricCompositionParts?: string;
  washInstructions?: string;
  uCode?: string;
  washTempCode?: string;
  bleachCode?: string;
  tumbleDryCode?: string;
  ironCode?: string;
  dryCleanCode?: string;
  /** 洗涤护理图标代码（JSON数组），格式：["wash_W30","bleach_NO"]，优先于旧5字段 */
  careIconCodes?: string;

  // ===== D-440：参考竞品"编辑商品(款)"字段集 =====
  /** 商品品牌 */
  brand?: string;
  /** 虚拟分类 */
  virtualCategory?: string;
  /** 供应商款号 */
  supplierStyleNo?: string;
  /** 成本价（款级默认） */
  costPrice?: number | null;
  /** 重量(kg) */
  weightKg?: number | null;
  /** 单位（如：件） */
  unit?: string;
  /** 商品属性（历史遗留列：成品/半成品/原材料/包材；与 productType 语义重复，2026-09 起不再提供编辑入口） */
  productNature?: string;
  lengthCm?: number | null;
  widthCm?: number | null;
  heightCm?: number | null;
  /** 备注 */
  remark?: string;
  /** 是否里布 */
  hasLining?: boolean | null;
  /** 打板尺码（样衣详情页与颜色码数矩阵联动：矩阵码数列自动带出） */
  printSize?: string;
  /** 标签（历史遗留列：自由文本无消费方，2026-09 起不再提供编辑入口） */
  styleTags?: string;
  /** 数量（样衣详情页与颜色码数矩阵联动：等于矩阵总数量） */
  attrQuantity?: string;

  // 退回编辑锁定字段
  descriptionLocked?: number;
  descriptionReturnComment?: string;
  descriptionReturnBy?: string;
  descriptionReturnTime?: string;
  patternRevLocked?: number;
  patternRevReturnComment?: string;
  patternRevReturnBy?: string;
  patternRevReturnTime?: string;

  // 基础信息扩展字段（按样衣详情页-基础信息 Tab 重构）
  /** 商品类型：FINISHED=成品，SEMI_FINISHED=半成品 */
  productType?: 'FINISHED' | 'SEMI_FINISHED' | string;
  /** 商品品牌（字典 dict_type='style_theme'，原"商品主题"更名） */
  theme?: string;
  /** 设计师（独立字段，原 sampleNo 保留向后兼容） */
  designer?: string;
  /** 供应商名称 */
  supplier?: string;
  /** 供应商ID（关联 t_factory.id） */
  supplierId?: string;
  /** 供应商联系人 */
  supplierContactPerson?: string;
  /** 供应商联系电话 */
  supplierContactPhone?: string;
}

export interface StyleBom extends Record<string, unknown> {
  id?: string | number;
  styleId: string | number;
  materialType?:
  | 'fabric'
  | 'fabricA'
  | 'fabricB'
  | 'fabricC'
  | 'fabricD'
  | 'fabricE'
  | 'lining'
  | 'liningA'
  | 'liningB'
  | 'liningC'
  | 'liningD'
  | 'liningE'
  | 'accessory'
  | 'accessoryA'
  | 'accessoryB'
  | 'accessoryC'
  | 'accessoryD'
  | 'accessoryE';
  materialCode: string;
  materialName: string;
  /** 分组名称（已废弃：保留字段，向后兼容，新逻辑请使用 partCode/partName） */
  groupName?: string;
  /** 部位编码（引用词典 garment_part，如 GARMENT_PART_UPPER 表示上装；默认 GARMENT_PART_WHOLE 整件） */
  partCode?: string;
  /** 部位名称（冗余字段，便于展示，如：上装、下装、马甲、里布） */
  partName?: string;
  /** 子部位名称（如：袖口、领子、门襟、下摆、口袋；为空表示主部位整件使用） */
  subPartName?: string;
  fabricComposition?: string;
  color: string;
  specification?: string;
  size: string;
  unit: string;
  /** 开发用量（开发阶段预估用量，输入后自动带入单件用量） */
  devUsageAmount?: number;
  usageAmount: number;
  /** 纸样各码实际用量（JSON，格式：{"S":1.5,"M":1.6}；为空则用统一 usageAmount） */
  sizeUsageMap?: string;
  /** 纸样录入各码实际用量（原始单位） */
  patternSizeUsageMap?: string;
  /** 各码规格尺寸（JSON，常用于拉链长度cm） */
  sizeSpecMap?: string;
  /** 纸样录入单位 */
  patternUnit?: string;
  /** 米重换算值：每公斤对应的米数（米/公斤） */
  conversionRate?: number;
  lossRate: number;
  unitPrice?: number;
  totalPrice?: number;
  supplier: string; // 保留向后兼容
  supplierId?: string; // 供应商ID（关联t_factory）
  supplierContactPerson?: string; // 供应商联系人
  supplierContactPhone?: string; // 供应商联系电话
  remark?: string;

  /** 关联的面辅料档案 ID（MaterialStock.materialId，用于领料/库存扣减） */
  materialId?: string;
  fabricWidth?: string;    // 门幅
  fabricWeight?: string;   // 克重

  // 库存检查字段
  stockStatus?: 'sufficient' | 'insufficient' | 'none' | 'unchecked';
  availableStock?: number;
  requiredPurchase?: number;
  /** D-926：在途数量（该款式样衣采购已下单未到货），仅展示 */
  inTransitQty?: number;
  /** D-926：在途最早预计到货日（yyyy-MM-dd） */
  inTransitEta?: string;
  /** 物料图片URLs（JSON数组字符串，自动从面辅料资料带出，也可手动上传） */
  imageUrls?: string;
}

export interface StyleSize extends Record<string, unknown> {
  id?: string | number;
  styleId: string | number;
  sizeName: string;
  partName: string;
  groupName?: string;
  measureMethod?: string;
  baseSize?: string;
  standardValue: number;
  tolerance: string | number;
  sort: number;
  /** 部位参考图片URLs（JSON数组字符串） */
  imageUrls?: string;
  gradingRule?: string;
}

export interface StyleProcess extends Record<string, unknown> {
  id?: string | number;
  styleId: string | number;
  processCode: string;
  processName: string;
  progressStage?: string; // 进度节点：采购/裁剪/车缝/尾部/入库
  machineType: string;
  difficulty?: string; // 工序难度：易/中/难
  description?: string; // 工序描述
  standardTime: number;
  price: number;
  rateMultiplier?: number | null; // 工序倍率，null 或 1 表示不参与倍率计算
  sortOrder: number;
}

export interface StyleQuotation extends Record<string, unknown> {
  id?: string | number;
  styleId: string | number;
  materialCost: number;
  processCost: number;
  otherCost: number;
  profitRate: number;
  totalCost: number;
  totalPrice: number;
  currency?: string;
  version?: string;
  standardMaterialCost?: number;
  standardProcessCost?: number;
  standardOtherCost?: number;
  materialVariance?: number;
  processVariance?: number;
  totalVariance?: number;
  varianceRate?: number;
  overheadAllocationRate?: number;
  allocatedOverheadCost?: number;
}

export interface StyleAttachment extends Record<string, unknown> {
  id?: string | number;
  styleId: string | number;
  fileName: string;
  fileUrl: string;
  fileType: string;
  bizType?: string;
  fileSize: number;
  uploader: string;
  createTime: string;
  version?: number;
  status?: 'active' | 'archived';
  claimTime?: string;
  completeTime?: string;
  claimUser?: string;
}

export interface StyleQueryParams {
  styleNo?: string;
  styleNoExact?: string;
  styleName?: string;
  category?: string;
  keyword?: string;
  onlyCompleted?: boolean | number;
  onlyInProgress?: boolean | number;
  /** 已延期 Tab：未完成 + 交期已过（口径对齐 /style/info/stats） */
  onlyDelayed?: boolean | number;
  /** 排除报废款（status=ENABLED） */
  excludeScrapped?: boolean | number;
  /** 款式状态筛选（下单管理）：DISABLED=只看已停用；ALL=全部（含启用/停用/报废）；不传=默认（启用+报废） */
  statusFilter?: 'DISABLED' | 'ALL';
  pushedToOrderOnly?: boolean | number;
  progressNode?: string;
  page: number;
  pageSize: number;
}

export interface TemplateLibrary {
  id?: string;
  templateType: string;
  templateKey: string;
  templateName: string;
  sourceStyleNo?: string | null;
  templateContent: string;
  locked?: number;
  createTime?: string;
  updateTime?: string;
  operatorName?: string;
  styleCoverUrl?: string | null;
}

/** 样衣开发工作台可切换的 Tab 段落 */
export type WorkbenchSection = 'bom' | 'pattern' | 'size' | 'process' | 'sizePrice' | 'secondary' | 'progress' | 'production' | 'quotation' | 'files';

export interface ProductSku {
  id?: number;
  skuCode: string;
  styleId?: number;
  styleNo?: string;
  color: string;
  skuColorImage?: string | null;
  skuColorRemark?: string | null;
  size: string;
  barcode?: string;
  externalSkuId?: string;
  externalPlatform?: string;
  costPrice?: number;
  tagPrice?: number;
  salesPrice?: number;
  stockQuantity?: number;
  status?: string;
  skuMode?: 'AUTO' | 'MANUAL';
  manuallyEdited?: number;
  remark?: string;
  /** 自定义排序（0=未自定义，按尺码语义从小到大排序；>0 时按用户拖拽顺序） */
  sortOrder?: number;
  createTime?: string;
  updateTime?: string;
  tenantId?: number;
  version?: number;
}
