import React, { useState } from 'react';
import { Alert, Button, Space, Tag } from 'antd';
import { PlusOutlined, ShopOutlined } from '@ant-design/icons';
import { useNavigate } from 'react-router-dom';
import ResizableTable from '@/components/common/ResizableTable';
import { getMaterialTypeLabel } from '@/utils/materialType';
import { compareSizeAsc } from '@/utils/api/size';
import { displayAmount } from '@/utils/display';
import { MATERIAL_PURCHASE_STATUS_MAP } from '@/constants/statusMaps';
import { t } from '@/i18n';
import { getBomColumns } from '../helpers/bomColumns';
import SmartPurchasePreviewModal from './SmartPurchasePreviewModal';
import SmartReceiveModal from '../../MaterialPurchase/components/SmartReceiveModal';
import { isSupervisorOrAboveUser, useUser } from '@/utils/AuthContext';
import { PurchaseGenerateDropdown, PURCHASE_ACTION_LABELS } from '@/components/common/purchase/PurchaseActionBar';

interface MaterialTabContentProps {
  orderId: string;
  orderNo: string;
  isFactoryUser: boolean;
  bomList: any[];
  materialPurchases: any[];
  generating: boolean;
  /** 弹出原因输入弹窗（保留给其它环节使用） */
  showReasonModal: (title: string, actionLabel: string, onConfirm: (reason: string) => void) => void;
  /** 记录操作到订单操作记录 */
  recordAction: (action: string, reason: string) => Promise<void>;
  /** 从物料清单生成采购（全部物料）；shortageOnly=true 时仅按净需求生成缺料部分 */
  handleGenerateFromBom: (reason: string, shortageOnly?: boolean) => Promise<void>;
}

/**
 * 面辅料 Tab 内容。
 *
 * 优先级：
 * 1. materialPurchases 非空 → 显示采购明细 + 「生成采购」「去采购管理」按钮
 * 2. bomList 非空 → 显示物料清单 + 「生成采购」按钮
 * 3. 都为空 → Alert 提示
 *
 * D-360 统一动作条：「生成采购」先弹缺料分析（净需求 = 用量×订单数量×(1+损耗) − 可用库存 − 在途），
 * 用户看清缺什么再选择「生成全部」或「仅缺料生成采购」；跳转统一叫「去采购管理」。
 */
const MaterialTabContent: React.FC<MaterialTabContentProps> = ({
  orderNo,
  isFactoryUser,
  bomList,
  materialPurchases,
  generating,
  showReasonModal: _showReasonModal,
  recordAction,
  handleGenerateFromBom,
}) => {
  const navigate = useNavigate();
  const { user } = useUser();
  // D-924：原来这里直接写死 isSupervisorOrAbove，任何账号打开都会看到「撤销出库」。
  // 撤销是主管级动作，必须按真实角色判定。
  const isSupervisorOrAbove = isSupervisorOrAboveUser(user);
  const [previewOpen, setPreviewOpen] = useState(false);
  // D-920：面料领取抽屉
  const [receiveOpen, setReceiveOpen] = useState(false);

  const openPurchasePreview = () => setPreviewOpen(true);

  const goToPurchaseEntry = () => {
    void recordAction('去采购管理', '订单流程快捷入口');
    // D-360 修复：实际注册路由是 /production/material（原 /production/material-purchase 未注册是死链）
    navigate(`/production/material?orderNo=${encodeURIComponent(orderNo || '')}`);
  };

  if (materialPurchases.length > 0) {
    return (
      <>
        <div className="u-mb-12 u-d-flex u-jc-end">
          <Space>
            {bomList.length > 0 && (
              <PurchaseGenerateDropdown onAnalyze={openPurchasePreview} generating={generating} />
            )}
            {/* D-920：订单流程里直接领面料，不必再跳去物料采购页 */}
            <Button icon={<ShopOutlined />} onClick={() => setReceiveOpen(true)}>
              面料领取
            </Button>
            <Button
              type={bomList.length > 0 ? 'default' : 'primary'}
              icon={<PlusOutlined />}
              onClick={goToPurchaseEntry}
            >
              {PURCHASE_ACTION_LABELS.goPurchaseCenter}
            </Button>
          </Space>
        </div>
        <ResizableTable
          storageKey="order-flow-bom"
          size="small"
          dataSource={materialPurchases}
          rowKey={(r: any) => r.id || `mp-${Math.random()}`}
          showIndex
          emptyDescription="暂无采购明细"
          columns={[
            { title: '物料类型', dataIndex: 'materialType', key: 'materialType', width: 100, render: (v: any) => getMaterialTypeLabel(v) },
            { title: '物料编码', dataIndex: 'materialCode', key: 'materialCode', width: 120, render: (v: any) => v || '-' },
            { title: '物料名称', dataIndex: 'materialName', key: 'materialName', width: 180, ellipsis: true, render: (v: any) => v || '-' },
            { title: '规格/幅宽', dataIndex: 'specifications', key: 'specifications', width: 120, ellipsis: true, render: (v: any) => v || '-' },
            { title: '颜色', dataIndex: 'color', key: 'color', width: 80, render: (v: any) => v || '-' },
            {
              title: '尺码用量',
              key: 'sizeUsage',
              width: 220,
              render: (_: any, record: any) => {
                if (record.sizeUsageMap) {
                  try {
                    const map: Record<string, string> = JSON.parse(record.sizeUsageMap);
                    const entries = Object.entries(map).sort(([a], [b]) => compareSizeAsc(a, b));
                    if (entries.length > 0) {
                      return (
                        <div className="u-d-flex u-fwrap-wrap" style={{ gap: 2 }}>
                          {entries.map(([sz, usage]) => (
                            <span key={sz} className="u-fs-12 u-p-04px" style={{ background: 'var(--color-border-light)', borderRadius: 2 }}>
                              {sz}: {Number(usage).toFixed(2)}{record.unit || ''}
                            </span>
                          ))}
                        </div>
                      );
                    }
                  } catch { /* ignore */ }
                }
                return <span style={{ color: 'var(--color-text-tertiary)' }}>{record.size || '-'}</span>;
              },
            },
            { title: '采购数量', dataIndex: 'purchaseQuantity', key: 'purchaseQuantity', width: 120, align: 'right' as const, render: (v: any, record: any) => `${Number(v || 0).toFixed(2)} ${record.unit || ''}` },
            {
              title: '已到货',
              dataIndex: 'arrivedQuantity',
              key: 'arrivedQuantity',
              width: 120,
              align: 'right' as const,
              render: (v: any, record: any) => {
                const val = Number(v || 0);
                const ordered = Number(record.purchaseQuantity || 0);
                const color = val >= ordered && ordered > 0 ? 'var(--color-success)' : 'var(--color-warning)';
                return <span style={{ color }}>{val.toFixed(2)} {record.unit || ''}</span>;
              },
            },
            {
              // D-138：仓库领料出库路径不走到货登记，实物出库量记在 usedQuantity——
              // 没有这一列时"已到货 0 却已完成"会让用户以为采购数据没联动
              title: '已出库',
              dataIndex: 'usedQuantity',
              key: 'usedQuantity',
              width: 120,
              align: 'right' as const,
              render: (v: any, record: any) => {
                const val = Number(v || 0);
                return val > 0
                  ? <span style={{ color: 'var(--color-info)' }}>{val.toFixed(2)} {record.unit || ''}</span>
                  : <span style={{ color: 'var(--color-text-quaternary)' }}>0.00 {record.unit || ''}</span>;
              },
            },
            ...(!isFactoryUser ? [
              { title: '单价', dataIndex: 'unitPrice', key: 'unitPrice', width: 90, align: 'right' as const, render: (v: any) => v ? displayAmount(Number(v)) : '-' },
              {
                title: '总价',
                key: 'totalPrice',
                width: 100,
                align: 'right' as const,
                render: (_: any, record: any) => {
                  // D-410：总价按「实际到货数量 × 单价」——与打印单、CSV 导出、对账单结算口径统一。
                  // 此前用采购数量（或后端 totalAmount=采购量×单价），部分到货时金额虚高。
                  const total = Number(record.arrivedQuantity || 0) * Number(record.unitPrice || 0);
                  return total > 0 ? <strong style={{ color: 'var(--color-primary)' }}>{displayAmount(total)}</strong> : '-';
                },
              },
            ] : []),
            { title: '供应商', dataIndex: 'supplierName', key: 'supplierName', width: 120, ellipsis: true, render: (v: any) => v || '-' },
            {
              title: '状态',
              dataIndex: 'status',
              key: 'status',
              width: 100,
              // D-138：状态中文化（复用全系统统一的采购状态映射）
              render: (v: any) => {
                const item = MATERIAL_PURCHASE_STATUS_MAP[String(v || '').toLowerCase()];
                return item ? <Tag color={item.color} style={{ margin: 0 }}>{t(item.text)}</Tag> : (v || '-');
              },
            },
          ]}
          pagination={false}
          bordered
        />

        <SmartPurchasePreviewModal
          open={previewOpen}
          orderNo={orderNo}
          generating={generating}
          onClose={() => setPreviewOpen(false)}
          onGenerateAll={(reason) => { void handleGenerateFromBom(reason); }}
          onGenerateShortage={(reason) => { void handleGenerateFromBom(reason, true); }}
        />

        <SmartReceiveModal
          open={receiveOpen}
          orderNo={orderNo}
          isSupervisorOrAbove={isSupervisorOrAbove}
          userId={user?.id}
          userName={user?.name || user?.username}
          onCancel={() => setReceiveOpen(false)}
          onSuccess={() => setReceiveOpen(false)}
        />
      </>
    );
  }

  if (bomList.length > 0) {
    return (
      <>
        <div className="u-mb-12 u-d-flex u-jc-end">
          <Space>
            <PurchaseGenerateDropdown onAnalyze={openPurchasePreview} generating={generating} />
            <Button icon={<ShopOutlined />} onClick={() => setReceiveOpen(true)}>
              面料领取
            </Button>
          </Space>
        </div>
        <ResizableTable
          storageKey="order-flow-bom"
          size="small"
          dataSource={bomList}
          rowKey={(r: any) => r.id || `bom-${Math.random()}`}
          columns={getBomColumns(isFactoryUser)}
          showIndex
          emptyDescription="暂无物料"
          pagination={false}
          bordered
        />

        <SmartPurchasePreviewModal
          open={previewOpen}
          orderNo={orderNo}
          generating={generating}
          onClose={() => setPreviewOpen(false)}
          onGenerateAll={(reason) => { void handleGenerateFromBom(reason); }}
          onGenerateShortage={(reason) => { void handleGenerateFromBom(reason, true); }}
        />

        <SmartReceiveModal
          open={receiveOpen}
          orderNo={orderNo}
          isSupervisorOrAbove={isSupervisorOrAbove}
          userId={user?.id}
          userName={user?.name || user?.username}
          onCancel={() => setReceiveOpen(false)}
          onSuccess={() => setReceiveOpen(false)}
        />
      </>
    );
  }

  return (
    <Alert
      title="暂无面辅料信息"
      description="此订单尚未录入采购物料，关联的款号也未录入物料清单"
      type="info"
      showIcon
    />
  );
};

export default MaterialTabContent;
