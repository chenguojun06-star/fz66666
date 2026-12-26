# 全系统审计报告（UI 交互 · 全链路数据一致性 · 遗留未优化项）

> 审计日期：2026-12-25
> 审计对象：当前 HEAD `2c9552dcf`（D-929），已部署在新生产服务器 `159.75.161.237`
> 方法：代码静态审查 + 交叉核对 service 解包与调用方 + CI 36 个守护脚本实跑 + **直连新生产库 SQL 取证**
> 原则：只报有代码/数据证据的结论；疑似问题逐一核实，误报在文末「已排除项」中列出。

---

## 0. 总体结论

系统基础工程质量不低：CI 门禁（信封泄漏、TDZ、React.lazy 二次包裹、循环依赖、i18n、小程序副本同步、Flyway SQL/版本/实体一致性）全绿，`tsc` 0 错误，`vitest` 全量通过；危险按钮二次确认、扫码撤回原因与已结算锁定、定时器清理等基础交互纪律也已建立。

**当前最大的风险不在表面报错，而在「数据链路多套口径并存 + 冲销/回滚与汇总统计不兼容 + 对账结果无人可见」**：

1. **冲销（入库冲销 / 出库冲销）与库存、可出库量、订单完成量、库存重算完全不兼容**（生产目前 `REVERSED` 记录为 0，属于**未触发的地雷**）。
2. **出库单「删除」接口绕过冲销**，已冲销单据可再删一次造成**库存二次回补（凭空多库存）**。
3. **电商可售库存未在主出入库链路重算**，兜底任务只重算「已有预警」的 SKU，未预警 SKU 可能长期不更新 → **超卖风险**。
4. **用户体感层面**：弹窗越窄字越小（表格 9px、Tag 8px）、多码单价保存失败却弹「保存成功」（影响计件工资）——这两处**已在本地修复待推送**。

---

## 1. 基线实测数据

| 维度 | 实测结果 |
|---|---|
| 线上版本 | `BUILD_COMMIT:"2c9552dcf"`（D-929 已上线） |
| 类型检查 / 单测 | `tsc --noEmit` 0 错；`vitest` 76→77 文件，865→**868** 用例全过（本次新增 3 个回归测试） |
| CI 静态门禁 | 信封泄漏 0、TDZ 高危 0、lazy 二次包裹 0、循环依赖 0、i18n / 小程序引用 / 三副本同步 / Flyway 系列全 PASS |
| unwired（做了没接） | 未接线方法实测 **137 处**（原 baseline 140，本次已收紧 baseline 到 137）；空壳方法 0 |
| 前端代码质量存量 | `any` **2640 行**、`eslint-disable` **113 处**（均在棘轮内缓慢收敛） |
| 视觉硬编码 | tsx 内 **123 种不同 hex 色值、共 313 处**；全局 CSS 7 个文件共 **5913 行** |

---

## 2. P0 —— 数据正确性与资金安全（建议优先拍板口径后修）

### P0-1 入库冲销后，「合格入库量 / 可出库量 / 订单完成量 / 库存重算」不减反加（逻辑炸弹）

**证据**：
- 入库冲销实现 `FinishedWarehouseOperationOrchestrator.java:307~345`：
  - 原记录标 `reversalStatus='REVERSED'`，但 **`qualified_quantity` 保持原值**（如 100）；
  - 新建冲销行 `warehousing_type='reversal'`，**`qualified_quantity=0`**、`warehousing_quantity` 存正数（与出库冲销 D-800 改负数不同）。
- 合格入库汇总 `ProductWarehousingHelper.sumQualifiedByOrderId`（`production/service/impl/ProductWarehousingHelper.java:325-356`）：
  - 只 `eq(deleteFlag, 0)` 且只加 `q > 0`，**没有排除 `reversalStatus='REVERSED'`** → 原记录的 100 照样计入；
  - `catch { log.warn(...); return 0; }`：查询异常返回 0，调用方不区分「真 0」和「查询失败」。
- 被以下关键路径使用：
  - 出库可出库量校验 `ProductOutstockServiceImpl:118` `available = inboundQualified - alreadyOut` → **冲销后仍可出库**；
  - 订单完成量 `WarehousingWriteHelper.syncOrderCompletedQuantity`（直接 `setCompletedQuantity(qualifiedSum)`）→ **一次查询异常返回 0 就会把订单完成量清零**；入库冲销也不会降低完成量；
  - 财务口径 `ProductionOrderFinanceOrchestrator:140/278/358/396`、`QualityScanRecordFactory:227`。
- 「重算库存」`ProductSkuOrchestrator.recalculateSkuStock`（`style/orchestration/ProductSkuOrchestrator.java:592-628`）同样只加 `qualifiedQuantity` 不排除 `REVERSED` → **点「重算库存」会把已冲销入库重新刷回库存**，与冲销时已扣库存对冲打架。

**生产现状**：`t_product_warehousing` 中 `reversal_status='REVERSED'` 为 **0 条**（尚未触发）。
**修复建议**：统一「有效入库/有效出库」查询口径（排除 `reversal_status='REVERSED'` 及 `warehousing_type='reversal'`/`reversal` 行，或把原记录 `qualified_quantity` 置 0）；`sumQualifiedByOrderId` 查询异常**抛错**而不是返回 0；冲销与 `syncOrderCompletedQuantity` 加乐观锁/非零保护。

### P0-2 出库冲销与「删除」接口：库存可凭空翻倍，三处可出库量口径互相矛盾

**（a）删除绕过冲销（高危接口）**
- `ProductOutstockOrchestrator.delete`（`production/orchestration/ProductOutstockOrchestrator.java:288-345`）只校验记录存在和 `deleteFlag`，**不校验 `reversalStatus`、`approvalStatus`、`paymentStatus`、`receiveStatus`**。
- 已「冲销」记录（`reverse` 已回补过一次库存，原记录 `delete_flag` 仍为 0）再调 `DELETE /api/product/outstock/{id}` → `delete` 里又执行 `productSkuService.updateStock(skuCode, qty)`（line 311）→ **库存第二次回补（净增一份）**，且原单据被删。
- 已收款（`paymentStatus='paid'`）出库单可直接删；删除时反向账单失败只 `log.warn`（line 333）→ 账单未冲销但单据没了。
- 另外 `delete` 仅当 `orderId` 非空才回补库存（line 303），与保存/冲销口径不一致。
- **生产现状**：`payment_status='paid'` 的出库单已有 **4 条**（`free_outbound`）。前端页面当前主要走审核/冲销，但后端接口完全敞开。

**（b）出库冲销后三套「已出库量」互相矛盾**
| 位置 | 公式/过滤 | 冲销 100 件后的表现 |
|---|---|---|
| `sumOutstockByOrderId`（`ProductOutstockServiceImpl:76-92`，订单可出库校验） | 只加 `q > 0`，**不排除 `REVERSED` 原记录** | 原记录 +100 仍算已出库 → **可出库量没释放** |
| `EcStockCalculator.sumOutstockedByStyle`（`EcStockCalculator.java:82-88`，电商可售占用） | `outstock_type IN SALE_OUTSTOCK_TYPES`（排除冲销类型行） | 冲销负行被排除、原记录**仍占电商可售库存** |
| `DataConsistencyChecker.checkStockVsInboundMismatch`（`DataConsistencyChecker.java:384-417`） | 全部 `outstock_quantity` 直接相加，含调拨/报废 | +100 和 -100 数值上抵消，但又把调拨当出库 |

**（c）调拨/期初补单混入订单口径**
- `t_product_outstock` 现存类型：`shipment` 5 条/300 件、`free_outbound` 7 条/8 件、`damage_out` 1 条/1 件、`transfer_out` 5 条/110 件。
- `EcStockAlertReconcileJob` 注释自述调拨不算销量，但订单可出库量 `sumOutstockByOrderId` 与 `DataConsistencyChecker` 都**不按类型过滤** → 调拨出库占用生产订单可发货额度、报废出库占用可出库量。
- 生产实测 **10 个有出入库的款，SKU 库存与「合格入库−表内全部出库」全部不相等**（如 `BR24XQ0098E` 库存 300 / 入库 300 / 表内出库 300；`BV26Q2W1208B` 库存 220 / 入库 220 / 表内出库 110）；此外 `H0002` 库存 85（合格入库 83+2）、`hyy111111` 库存 45（合格 43+2）**库存里各含 2 件次品**（D-849 宣称次品不进库存，但历史数据未清净）。

**修复建议**：出库单下掉/收紧硬删除，统一走 `reverse`（保留历史）；`reverse`/`delete` 加状态白名单（已收款/已收货/已审核必须走红冲且不允许重复）；三套「已出库量」收敛为一个共享查询函数，明确「哪些类型算订单出库占用、哪些算电商可售占用」，并用单测锁死。

### P0-3 对账巡检「结果黑洞」：每天跑完没人能看到

**证据**：
- `DataConsistencyChecker`（`common/monitor/DataConsistencyChecker.java`）有 `@Scheduled dailyConsistencyCheck` 每天 2 点跑，但全后端**没有任何其它类引用它**，`lastResult` 是私有内存字段（重启即丢）。
- 结果**不落库、不发通知、没有 Controller 暴露给前端**（全仓 grep `performFullCheck` 外部调用为 0）。线上跑完只打一行 `log.warn("发现数据问题，建议人工检查并修复")`。
- 巡检本身逻辑也有漏：只遍历 `stock_quantity > 0` 的 SKU 款号（`DataConsistencyChecker.java:375`），库存为 0 但账不平的款永不报告（生产 `BR25CQ0573B` 库存 0、有出库 1 即被漏掉）。

**建议**：给「数据健康看板 / 库存对账页」一个只读端点读取 `performFullCheck` 结果（或落库表），展示最近巡检时间与差异清单，差异项带跳转修复入口；先修巡检公式再开放，避免把口径错报当成真问题。

### P0-4 电商可售库存主链路不重算（超卖窗口）+ 定时对账是空壳

**证据**：
- `EcStockAlertReconcileJob` 类注释（`integration/ecommerce/job/EcStockAlertReconcileJob.java:30-37`）作者自述：「成品入库主流程 `ProductWarehousingOrchestrator`、仓库入库/出库操作 `FinishedWarehouseOperationOrchestrator` 都没有触发重算」，且该兜底任务「**只处理有未解决预警的 SKU，不做全量重算**」。
  → 后果比「滞后 15 分钟」更重：**从未触发过预警的 SKU，连 15 分钟兜底都不给它重算**，只能等下次出别的业务动作碰巧重算 → 店铺/电商可售库存长期失真。
- `EcSyncJob.ecommerceReconciliationJob`（`integration/sync/job/EcSyncJob.java:188-203`）：循环 `syncConfigService.list()` 打印「平台=X 对账完成」，**循环体里没有任何对账代码** → 空壳定时任务，制造「每天在做电商对账」的假象。

**建议**：主出入库与订单发货链路统一发布 `StockChangeEvent`（`StockChangePublisher` 已存在），异步消费者增量重算受影响 SKU；`ecommerceReconciliationJob` 要么补真实对账逻辑，要么明确标注/移除调度，不保留空壳。

### P0-5 出库应收「双账本」与审核推账单静默失败

**证据**：
- 两条保存路径各走一套应收：
  - `POST /api/product/outstock`（`ProductOutstockOrchestrator.save:158-163`）→ `OutstockReceivableHelper.createForShipment` → 写 **`t_receivable`（应收表）**，且 `approval_status` 留 `NULL`（生产 `OS2026102310413801` 就是 `approval_status=NULL`）。
  - 前端对非 `approved` 一律显示「待审核」 → 用户点「审核」走 `FinishedOutstockHelper.approveOutstock:877-913` → `pushOutstockBill` → 写 **`BillAggregationOrchestrator` 账单聚合**（`sourceType='PRODUCT_OUTSTOCK'`）。
- `pushOutstockBill`（`FinishedOutstockHelper.java:927-953`）异常只 `log.error` **吞掉**，`approveOutstock` 仍提交事务并把状态改成 `approved` → 页面显示「已审核」，账单可能没生成。
- `ProductOutstockOrchestrator.saveAndSync`（lines 193-236）里 `ensureFinanceRecordsForOrder` / `ensureShipmentReconciliationForOrder` 失败只 `log.warn`（虽写 `insertOrchestrationFailure` 表，但前端无提示）。

**建议**：明确唯一的应收账本与幂等键（`sourceType+sourceId`），避免两套应收并存；审核推账单失败要么回滚状态并明确提示失败原因，要么进入前端可见的「账单推送失败待重试」队列，不能静默标成功。

---

## 3. P1 —— 生产 / 开发 / 出入库口径与源头治理

### P1-1 订单 `completed_quantity` 被两种公式来回覆盖
- 入库后 `WarehousingWriteHelper.syncOrderCompletedQuantity`（`WarehousingWriteHelper.java:220-230`）：写「累计合格入库数」，不封顶、失败只 warn；
- 每 30 分钟 `ProductionDataConsistencyJob` → `ProductionOrderProgressRecomputeHelper`（`ProductionOrderProgressRecomputeHelper.java:330-355`）：写「末道工序完成数（封顶 orderQty）」。
- 同一订单的完成量在「入库量」和「扫码末道量」之间随事件/时间跳变。建议：明确 `completed_quantity` 的唯一业务定义（生产口径通常取末道合格数，入库进度单列 `warehoused_quantity`），或单一入口计算。

### P1-2 开发 → 下单源头门禁偏松 + 主数据遗留
- `OrderManagementOrchestrator.pushToOrder`（`production/orchestration/OrderManagementOrchestrator.java:186-189`）：无工序单价只 `log.warn` 仍允许推送（已校验样衣完成、非报废、未重复推送，这两点做得好）。生产库当前 `pushed_without_process=0`、`pushed_without_bom=0`（现无脏数据），建议改为「无工序单价需二次确认提示/或拦截」。
- `t_style_info.order_type` 复用存「跟单员姓名」（注释已标明复用），只存姓名无 `userId`（D-313 遗留：`merchandiser` / 各 `xxxAssignee` 只存姓名）。人员改名/同名时任务分配会错位，建议补 `merchandiser_id` 列双写过渡。
- 迁移纪律：`V202710230005` 直接 `INSERT t_product_outstock` 绕过业务逻辑（虽生产上 tenant_id/delete_flag 落到了默认值无 NULL，但 `approval_status/creator_name` 为 NULL）；`V202710230004` 库位订正子查询未带 `l.tenant_id = w.tenant_id`（activeContext 已列隐患）。

### P1-3 小云跨会话「无记忆」
- `AdvisorSessionOrchestrator.loadSessionContext`（`intelligence/orchestration/AdvisorSessionOrchestrator.java:36`）全后端**零调用方** → 主对话链路虽有历史落库（D-871），但不会把历史会话上下文注入 prompt 记忆（用户感觉「小云记不住我们前面聊的」）。属 activeContext 已知排期待办。

### P1-4 unwired 存量 137 处
- 实测 137（本次 baseline 140 → 137）。主要是预留方法与外部适配接口，**建议不要机械删除**（与之前 D-877 结论一致），而是对 137 条按「业务预留 / 外部接口实现 / 死代码」加显式 `@Deprecated` 或注释说明（注意不要在注释里写未接线方法全名，避免门禁假绿）。
- 小程序侧已知待拍板项（从 `progress.md` 核实仍在）：跟单员/外发 assignee 无 ID；部分页面 `orderType` 跟单员分配同名歧义；小程序交互需真机验收项在 D-285~D-906 记录中仍有约 10 条 `[ ]` 复选框未勾（多为「待真机验收/待确认」而非代码未写）。

---

## 4. UI 显示与操作交互体验

### 本次已在本地修复（未提交/未推送，待确认上线）

| 编号 | 问题与证据 | 修改内容 |
|---|---|---|
| **FIX-1** | **`ResizableModal` 弹窗越窄字越小**：`index.tsx:63` 原按 `width/900` 缩放（最低 0.75），`utils.ts:60-65` 用 `!important` 把表格压到 **9px**、Tag 压到 **8px**、输入框压到 **11px**，拖拽缩窗字也跟着缩 | 固定字号为 `13/13/12/14`（对齐全局 D-516），只让布局自适应宽度，字号不再随弹窗大小变化 |
| **FIX-2** | **深色模式表格字比浅色小**：`AppProviders.tsx` `isDark` Table 写死 `fontSize: 12, headerFontSize: 12`（浅色全局 13） | 改为引用 `baseToken.fontSize`（13），深浅色表格字号一致 |
| **FIX-3** | **多码单价假成功（计件工资风险）**：`useStyleProcessActions.ts:222` `/style/size-price/batch-save` 失败只 `console.error` 吞掉，随后照常 `message.success('保存成功…')` 并退出编辑态 | 改为抛出明确错误交外层 `message.error` 提示，不弹成功、不退出编辑态，用户可直接重试 |
| **FIX-4** | **颜色图同步失败无提示**：`useColorImages.ts` 上传/清除颜色图调 `/style/sku/color-images` 失败只 `console.error`，本地先显示了新图，刷新即丢 | 增加 `App.useApp().message.error` 明确提示失败的颜色与动作 |

验证：`tsc --noEmit` 0 错、改动文件 eslint 0 错、新增 `src/__tests__/modules/d930UxConsistency.test.tsx` 3 个用例 + 全量 vitest **77 文件 868 用例全绿**。

### 待处理的体验项（建议下一批做）

1. **驾驶舱 Cockpit 图表失败被吞成「空数据」**：`OrderPieChart`、`WarehousePieChart`、`ProductionPieChart`、`ProcurementPieChart`、`SamplePieChart`、`OverviewChart`、`InsightCard` 加载失败只 `console.error`（页面上与「今天没数据」长得一样）；且各图表写死 `pageSize: 500` 拉单据统计，超过 500 条**静默截断导致占比失真**。
   - 建议：加统一错误态卡片 + 「重试」按钮；饼图占比改由后端聚合接口按 SQL `GROUP BY` 计算，不再拉 500 行到前端算。
2. **表格默认横向滚动依赖固定列**：`ResizableTable/useResizableTableData.tsx:365` 只在 `hasFixedColumn` 时补 `x='max-content'`；无固定列且未传 `scroll` 的表格 `tableLayout='fixed'`，列宽被均分压缩、文字换行挤压。全项目 242 个含 Table 文件中有 95 个未显式配 `scroll`（部分是小弹窗窄表合理，建议抽查多列业务列表）。
   - 建议：`ResizableTable` 默认统一给 `scroll.x`（或最小列宽保护），避免「无固定列就被挤扁」。
3. **视觉色板与 CSS 覆盖链收敛（让人看着更舒服的中期项）**：
   - 123 种硬编码 hex 色值：AntD 蓝 `#1677ff` 与 Tailwind 蓝 `#2563eb`/`#3b82f6` 混用，AntD 灰 `#8c8c8c`/`#595959` 与 Tailwind 灰 `#9ca3af`/`#6b7280` 混用 → 不同模块标签、按钮、边框色调不一；
   - 全局 CSS 5913 行互相覆盖（`global.css` 2534 行、`design-system.css` 1361 行、另有 `button-override.css` 242 行专门覆盖按钮）→ 改一处常被更高优先级样式盖掉；
   - 13 处内联硬编码 `#fff`/`#fafafa` 背景在深色模式下形成白色块（打印相关 `StylePrintModal`/`TicketModal` 属合理，业务表单如 `StyleSkuTab/index.tsx:276`、`ProductionRequirementsSection.tsx` 建议改 CSS 变量 `var(--color-bg-container)`）。
   - 建议：先做「色值映射表」把 3 套蓝归一到 `colorPrimary`、灰阶归一到 token（不改业务行为，小步替换并截图核对）；新页面禁止再写裸 hex。
4. **宽弹窗固定像素**：4 处原生 Modal `width` 固定 920~1000px（`StyleSkuTab:445` 960、`SmartPurchasePreviewModal:137` 920、`WageSlipPrintModal:490` 1000、`BatchPurchaseModal:147` ResizableModal 960），建议改 `width: min(960, '92vw')` 或统一 `ResizableModal`，小屏笔记本更宽松。

---

## 5. 核实后确认「不是问题 / 已完成」的项（避免重复立项）

1. **信封误判（D-927/D-928 那类 `res.code===200`）**：扫描全部 39 个 service 对象共 316 个含 `unwrapApiData` 的方法并反查调用方，**未发现新的调用方误判 `res.code`**；剩下的 `.code===200` 都是直接 `api.get/axios` 原始信封调用（如 `useAlertData` 简报、`expenseReimbursementApi`、`PatternManageDrawer`），属正确用法。
2. **MemoryNudge 提醒响应入口**：`MemoryNudgeSection` 已在 `SmartAlertBell.tsx:120` 挂载（D-912 完成）；`activeContext.md` 里「5 条 PENDING 无入口」是 10-25 的旧记录，已过时。
3. **危险操作与定时器**：`ScanRecordManage` 撤回有原因弹窗+已结算锁定+日志；`ScanRecordManage/index.tsx:226` 的 danger 按钮实为打开确认弹窗；含 `setInterval` 的文件均配了 `clearInterval`。
4. **定时任务缺租户上下文**：55 个 `@Scheduled` 方法体内未直接写 `bindTenantForTask`，抽查 `ProductionDataConsistencyJob` / `FinanceDataConsistencyJob` / `SmartNotifyJob` / `EcStockAlertReconcileJob` 均在内部 helper 里遍历活跃租户绑定上下文（属脚本未追踪 helper 调用的误报）。
5. **`orderType` 写用户名**：初看像字段写错，核实实体注释与前端表单确认 `StyleInfo.orderType` 明确复用为「跟单员」（前端 label 就是「跟单员」），不是 bug；遗留问题只是缺 `userId`。
6. **出库单号多行相同 / `tenant_id` NULL**：`t_product_outstock` / `t_product_warehousing` 单号共用属批次单据多 SKU 行的设计；生产三张表 `tenant_id IS NULL` 均为 **0 条**。
7. **`check-mp-invalid-this.js` 报 71 处**：抽查均为 `.bind(this)` 场景，脚本未识别 `.bind`（且该脚本不在 CI 门禁中），属误报。
8. **仓库/商品资料缺失**:`pushed_without_process=0`、`pushed_without_bom=0`，当前已推送款式都有工序和 BOM。

---

## 6. 建议执行顺序（按投入产出比）

> **执行状态（2026-12-26 更新）**：D-930（`d258a93b8`）、D-931（`f6ed830eb`）、D-932（`445c4e1e1`）、D-933（`beafb550b`）、D-934~D-937、D-938（跟单员 userId 双写）、D-939、D-940（启动自愈刷回库存真凶修复）已完成验证并提交推送。
> **D-932 / D-933 验证结果**：
> - D-932（后端）：`FinishedWarehouseOperationOrchestrator` 三处（自由入库/回退/自由出库）补发 `StockChangeEvent`；`FinishedOutstockHelper.transferInbound` 补发 INBOUND；`ProductOutstockOrchestrator` 保存/冲销/删除补发事件；`pushOutstockBill` 失败不再吞掉（抛错让审核回滚可见）；`WarehousingWriteHelper.syncOrderCompletedQuantity` 与 `ProductWarehousingPostActionHelper.updateOrderCompletedQuantity` 统一改为 `productionOrderService.recomputeProgressFromRecords`（末道扫码口径）。后端全量 `mvn -o test` 通过（151 suites / 1159 tests，0 failures / 0 errors）；`ProductOutstockOrchestratorGuardTest` 6 用例通过（含事件断言）。
> - D-933（前端）：`PieChartCard` 新增 `error/onRetry` 错误态（与「暂无数据」区分）；Order/Sample/Production/Procurement/Warehouse 五个驾驶舱图表接入 `loadError + reloadKey` 重试（统一 AntD Button）；3 处固定宽弹窗（960/920/1000）改 `width="92vw" style={{ maxWidth }}`。`npx tsc --noEmit`、`npx eslint`、`npx vitest run`（77 files / 868 tests）全绿。
> 已修复：FIX-1~4（弹窗字号/深色字号/多码单价假成功/颜色图提示）、P0-1 入库冲销汇总兼容（`sumQualifiedByOrderId` 排除 REVERSED/reversal、异常改抛错；`recalculateSkuStock` 排除 REVERSED 并按 sku_code 归集修复 NULL 色码漏减）、P0-2(a) 出库删除/冲销闸门（REVERSED/approved/paid/received 禁删、paid 禁冲销、删除回补不再依赖 orderId 且优先 sku_code）、P0-2(b) 出库已出库量口径（`sumOutstockByOrderId` 排除 REVERSED/transfer_out/reversal；`EcStockCalculator` 排除 REVERSED；`DataConsistencyChecker` 排除 REVERSED/reversal 入库并纳入库存为 0 的款）、P0-3 对账结果可见（新增 `GET /api/system/status/data-consistency?refresh=`，`runNow()`）、P0-4 电商定时对账实装（`EcSyncJob.ecommerceReconciliationJob` 按租户绑定后调 `EcBillReconciliationOrchestrator.reconcile`，替代原空壳）。
> - D-934~D-937（界面观感 + 小云记忆）：`OverviewChart` / `InsightCard` 补齐失败态与重试；驾驶舱单页上限统一 `COCKPIT_PAGE_SIZE=10000` 并用 `total > records.length` 显式提示截断（后端 `PageSizeLimitFilter.MAX_PAGE_SIZE=10000`）；`PieChartCard` 加 `truncated` 提示；新增 4 个回归用例（`d934CockpitStates.test.tsx`）。`ResizableTable` 无固定列时按列宽总和 ≥1000 兜底 `scroll.x`；5 处业务表单内联白底改 `var(--color-bg-container)`；7 处 DOM 裸写蓝/灰改 `var(--color-primary)` / `var(--color-text-tertiary)`（核实其余 hex 均为 `var()` 兜底、ECharts canvas 或打印模板必需值）；`AiAgentOrchestrator` 主对话（流式+非流式）接线 `AdvisorSessionOrchestrator.loadSessionContext(chat-{userId})`，小云跨会话记忆生效，unwired 137→136。后端 `mvn -o test` 1159 用例全绿，前端 `tsc` + `vitest run` 78 文件 872 用例全绿。
> - D-938（跟单员 userId 双写过渡，用户拍板「要加ID」）：Flyway `V202612250000__add_merchandiser_id.sql` 幂等加 `t_style_info.merchandiser_id` / `t_production_order.merchandiser_id`，并按「同租户 name/username 唯一匹配」回填历史（歧义/无匹配留 NULL，姓名列完整保留）；`MerchandiserSyncHelper` 在款式保存/更新/复制、BOM 默认跟单员、可下单推送、生产订单保存/复制全链路双写；前端 `StaffSelect` 扩展 `onStaffChange` 回传姓名+userId（同名歧义不绑定 ID），款式基础信息、下单弹窗随表单提交 `merchandiserId`。后端 `MerchandiserSyncHelperTest` 5 用例 + 前端 `d938MerchandiserId.test.tsx` 3 用例全绿；全量 `mvn -o test` 1164 用例、`vitest run` 79 文件 875 用例全绿。
> - D-939（出入库库存一致性根因修复，2026-12-26）：生产库 18 个 SKU 共 422 件差异，根因链路为 ① 2026-09-11 `BR24XQ0098E` 300 件误用「质检直发」跳过扣库存、2026-09-12 `BV26Q2W1208B` 调拨出库 110 件未扣、7 笔自由出库共 8 件；② 2026-10-23 21:30:13 一次批量重算按「只算入库」把已扣库存全部刷回（当时 `t_stock_change_log` 已记录 OUTBOUND_FIX/OUTSTOCK 扣减，但 SKU 表被覆盖）；③ 2026-03 早期入库按 `warehousing_quantity` 而非 `qualified_quantity` 加库存，导致 H0002/hyy111111 共 4 件次品混入库存；④ 活漏洞 `ProductSkuServiceImpl.batchUpdateSkus` 直接用款式 SKU 编辑表单带回的 `stockQuantity` 覆盖数据库库存。修复：移除表单覆盖库存（新建 SKU 恒为 0）、补 `ProductSkuServiceImplStockGuardTest` 回归、成品库存页补超管「重算库存」按钮（对应教程承诺）；生产库备份 `t_product_sku` 后按系统口径校正 18 个 SKU（-422），实测 221 个 SKU 差异归零。后端 153 suites / 1165 tests 全绿。
> - D-940（启动自愈任务真凶，2026-12-26）：D-939 校正生产库后重启后端，18 个 SKU 差异在 15:31:36 原样复发。定位到 `StyleSnapshotBackfillRunner`（每次后端启动 15 秒后执行）第 7 步「成品库存对账校准」用 `SUM(warehousing_quantity)` 直接覆盖 `sku.stock_quantity`，完全不减出库、还把次品算进库存——10-23 21:30 与 12-26 15:31 两次覆写都是它。同步修正第 7 步与第 8 步（补建缺失 SKU 初始库存）为统一口径 `max(0, 合格入库 − 有效出库)`，排除冲销；新增 `StyleSnapshotBackfillRunnerTest` 2 用例 + `ProductSkuServiceImplStockGuardTest` 1 用例锁死三条库存口径（启动自愈 / 重算库存 / 定时巡检）一致。
> 仍待做（非代码缺陷，需业务决策或真机验收）：生产真机跑一遍小云对话验证提速埋点 `[Perf]` 与跨会话记忆；POS 商户号配置（`t_payment_config` 为空）；小程序真机验收约 10 项；unwired 存量 136 处多为预留/运维/框架调用而非半接线缺口。

- **第一批（已完成代码，本地测试全绿，待确认推送）**：FIX-1~4（弹窗字号、深色字号、多码单价假成功、颜色图同步提示）+ unwired baseline 140→137。
- **第二批（纯数据正确性、无业务争议，建议立刻排）**：
  1. 堵 `ProductOutstockOrchestrator.delete`：禁止删除已审核/已收款/已冲销/已收货出库单，已冲销禁删；统一走冲销留痕。
  2. 修入库冲销汇总兼容：`sumQualifiedByOrderId` 与 `recalculateSkuStock` 排除 `reversal_status='REVERSED'`，异常不返回 0 改为抛错；出库 `sumOutstockByOrderId` 排除 `REVERSED`。
  3. 给每处加单测（尤其是「先冲销再重算」「先冲销再删除」「冲销后再出库」三条回归场景）。
- **第三批（需你拍板一个口径，半天内可改完）**：
  - 拍板 A：调拨出库（`transfer_out`）和报废（`damage_out`）**是否占用生产订单的可出库额度**（建议：不占用，只扣仓库 SKU 库存；按 `SALE_OUTSTOCK_TYPES` 统一）。
  - 拍板 B：出库应收统一走 `t_receivable` 还是 `BillAggregationOrchestrator` 账单（建议统一一个入口、一个幂等键，另一个只做同步或废弃读取）。
  - 拍板 C：订单 `completed_quantity` 统一用「末道工序合格数」还是「入库合格数」（建议前者，入库进度单列）。
- **第四批（电商库存主链路 + 对账可视化）**：出入库/发货主链路发 `StockChangeEvent` 即时重算电商可售；处理或下线空壳 `ecommerceReconciliationJob`；把 `DataConsistencyChecker` 修正公式后接一个小看板/告警入口，不再做黑洞巡检。
- **第五批（界面观感中期优化）**：驾驶舱图表错误态+后端聚合替代 500 行截断 → 色板 token 归一（3 套蓝/2 套灰合并）→ `ResizableTable` 默认横向滚动兜底 → 全局 CSS 优先级逐步去 `!important`。
