import { useState } from 'react';
import { App, Input, Modal, Divider, Tag } from 'antd';
import { ShopOutlined, SendOutlined, ExclamationCircleOutlined } from '@ant-design/icons';
import api from '@/utils/api';
import type { MaterialItem, PickingRecord } from '../smartReceiveTypes';
import { getMaterialTypeName, getMaterialTypeColor } from '../smartReceiveHelpers';

const renderPurchaseItemsTable = (items: MaterialItem[], showStockColumn = true) => (
  <div className="u-ov-auto u-m-8px0 u-br-4" style={{ maxHeight: 320, border: '1px solid var(--color-border)' }}>
    <table className="u-w-full u-fs-13" style={{ borderCollapse: 'collapse' }}>
      <thead>
        <tr className="u-ta-left" style={{ background: 'var(--color-bg-container)' }}>
          <th className="u-p-8px10px u-fw-600" style={{ width: 90 }}>物料类型</th>
          <th className="u-p-8px10px u-fw-600">物料名称 / 编号</th>
          <th className="u-p-8px10px u-fw-600" style={{ width: 100 }}>颜色 / 规格</th>
          <th className="u-p-8px10px u-fw-600 u-ta-center" style={{ width: 80 }}>需求量</th>
          {showStockColumn && <th className="u-p-8px10px u-fw-600 u-ta-center" style={{ width: 70 }}>库存</th>}
          <th className="u-p-8px10px u-fw-600 u-ta-center" style={{ width: 70 }}>在途</th>
          <th className="u-p-8px10px u-fw-600 u-ta-center" style={{ width: 80 }}>待采购</th>
        </tr>
      </thead>
      <tbody>
        {items.map((item) => {
          // D-923：待采购要扣掉在途，否则确认框里显示的数量比实际需要下单的多
          const purchaseQty = Math.max(0, item.requiredQty - (showStockColumn ? item.availableStock : 0) - Number(item.inTransitQty || 0));
          return (
            <tr key={item.purchaseId} style={{ borderTop: '1px solid var(--color-border)' }}>
              <td className="u-p-8px10px">
                <Tag color={getMaterialTypeColor(item.materialType)} style={{ margin: 0 }}>
                  {getMaterialTypeName(item.materialType) || '-'}
                </Tag>
              </td>
              <td className="u-p-8px10px">
                <div className="u-fw-500">{item.materialName || '无'}</div>
                <div className="u-fs-12" style={{ color: 'var(--color-text-tertiary)', fontFamily: 'monospace' }}>
                  {item.materialCode || '-'}
                </div>
              </td>
              <td className="u-p-8px10px" style={{ color: 'var(--color-text-secondary)' }}>
                {item.color || '-'} / {item.size || '-'}
              </td>
              <td className="u-p-8px10px u-ta-center u-fw-600">
                {item.requiredQty} {item.unit}
              </td>
              {showStockColumn && (
                <td style={{ padding: '8px 10px', textAlign: 'center', color: item.availableStock > 0 ? 'var(--color-warning)' : 'var(--color-danger)', fontWeight: 600 }}>
                  {item.availableStock}
                </td>
              )}
              <td className="u-p-8px10px u-ta-center" style={{ color: Number(item.inTransitQty || 0) > 0 ? 'var(--color-primary)' : 'var(--color-text-tertiary)', fontWeight: 600 }}>
                {Number(item.inTransitQty || 0) > 0 ? `${item.inTransitQty}` : '-'}
              </td>
              <td className="u-p-8px10px u-ta-center u-fw-600" style={{ color: 'var(--color-warning)' }}>
                {purchaseQty} {item.unit}
              </td>
            </tr>
          );
        })}
      </tbody>
    </table>
  </div>
);

export const useSmartReceiveActions = (
  loadPreview: () => void,
  onSuccess: () => void,
  userId?: number,
  userName?: string,
) => {
  const { message } = App.useApp();
  const [actionLoading, setActionLoading] = useState<Record<string, boolean>>({});

  const handleWarehousePick = (item: MaterialItem) => {
    const pickQty = item.userPickQty || 0;
    if (pickQty <= 0) { message.warning('请输入领取数量'); return; }
    if (pickQty > item.availableStock) { message.error(`库存不足，最多可领取 ${item.availableStock}`); return; }
    const remainQty = item.requiredQty - pickQty;
    const confirmMsg = remainQty > 0 ? `从仓库领取 ${pickQty}，剩余 ${remainQty} 将自动生成采购单` : `从仓库领取 ${pickQty}，全部满足`;

    Modal.confirm({
      width: '30vw', title: `确认仓库领取 - ${item.materialName}`, icon: <ShopOutlined style={{ color: 'var(--color-primary)' }} />,
      content: (<div><p>物料：<strong>{item.materialName}</strong> {item.color ? `(${item.color})` : ''}</p><p>需求数量：<strong>{item.requiredQty}</strong></p><p>仓库库存：<strong>{item.availableStock}</strong></p><p style={{ color: remainQty > 0 ? 'var(--color-warning)' : 'var(--color-success)', fontWeight: 600 }}>{confirmMsg}</p></div>),
      okText: '确认领取', cancelText: '取消',
      onOk: async () => {
        setActionLoading((prev) => ({ ...prev, [item.purchaseId]: true }));
        try {
          const res = await api.post<{ code: number; message?: string }>('/production/purchase/warehouse-pick', { purchaseId: item.purchaseId, pickQty, receiverId: userId, receiverName: userName });
          if (res.code === 200) { message.success(`${item.materialName} 仓库领取成功，已出库 ${pickQty}${remainQty > 0 ? `，剩余 ${remainQty} 待采购` : ''}`); loadPreview(); onSuccess(); }
          else { message.error(res.message || '领取失败'); }
        } catch (e: unknown) { message.error(e instanceof Error ? e.message : '领取失败'); }
        finally { setActionLoading((prev) => ({ ...prev, [item.purchaseId]: false })); }
      },
    });
  };

  const handlePurchaseOnly = (item: MaterialItem) => {
    Modal.confirm({
      width: '30vw', title: `确认采购 - ${item.materialName}`, icon: <SendOutlined style={{ color: 'var(--color-primary)' }} />,
      content: (<div><p>物料编号：<strong>{item.materialCode}</strong></p><p>物料名称：<strong>{item.materialName}</strong>（{getMaterialTypeName(item.materialType)}）</p><p>需求数量：<strong>{item.requiredQty} {item.unit}</strong></p><p>仓库库存：<span className="u-fw-600" style={{ color: 'var(--color-danger)' }}>0（无库存）</span></p><Divider style={{ margin: '8px 0' }} /><p className="u-fw-600" style={{ color: 'var(--color-primary)' }}>确认后将标记为"采购中"，请联系供应商进行采购。</p></div>),
      okText: '确认采购', cancelText: '取消',
      onOk: async () => {
        setActionLoading((prev) => ({ ...prev, [item.purchaseId]: true }));
        try {
          const res = await api.post<{ code: number; message?: string }>('/production/purchase/receive', { purchaseId: item.purchaseId, receiverId: userId, receiverName: userName });
          if (res.code === 200) { message.success(`${item.materialName} 已确认采购，请联系供应商`); loadPreview(); onSuccess(); }
          else { message.error(res.message || '操作失败'); }
        } catch (e: unknown) { message.error(e instanceof Error ? e.message : '操作失败'); }
        finally { setActionLoading((prev) => ({ ...prev, [item.purchaseId]: false })); }
      },
    });
  };

  const handleCancelPicking = (record: PickingRecord) => {
    let reason = '';
    Modal.confirm({
      width: '30vw', title: '撤销出库单', icon: <ExclamationCircleOutlined />,
      content: (<div><p>出库单号：<strong>{record.pickingNo}</strong></p><p>领料人：{record.pickerName}</p><p className="u-mb-8">撤销后将回退库存并恢复采购任务状态。</p><Input.TextArea placeholder="请填写撤销原因（必填）" rows={3} onChange={(e) => { reason = e.target.value; }} /></div>),
      okText: '确认撤销', okButtonProps: { danger: true, type: 'default' }, cancelText: '取消',
      onOk: async () => {
        if (!reason.trim()) { message.error('请填写撤销原因'); throw new Error('请填写撤销原因'); }
        try {
          const res = await api.post<{ code: number; message?: string }>('/production/purchase/cancel-picking', { pickingId: record.pickingId, reason: reason.trim() });
          if (res.code === 200) { message.success('出库单撤销成功，库存已回退'); loadPreview(); onSuccess(); }
          else { message.error(res.message || '撤销失败'); }
        } catch (e: unknown) { message.error(e instanceof Error ? e.message : '撤销失败'); }
      },
    });
  };

  const handleBatchPurchaseAll = (materials: MaterialItem[]) => {
    // D-923：已经被在途覆盖的行不能再标「采购中」——否则同一笔料会被重复下单。
    // 判定与表格「需采购」列保持一致：库存为 0 且 需求 − 在途 > 0 才需要真正下单。
    const needPurchaseItems = materials.filter(
      (m) => m.purchaseStatus === 'pending'
        && m.availableStock <= 0
        && m.requiredQty - Number(m.inTransitQty || 0) > 0,
    );
    if (needPurchaseItems.length === 0) { message.info('没有需要采购的物料'); return; }

    Modal.confirm({
      width: '60vw', title: '确认批量采购', icon: <SendOutlined style={{ color: 'var(--color-primary)' }} />,
      content: (
        <div>
          <p className="u-mb-4">以下 <strong>{needPurchaseItems.length}</strong> 项无库存物料将标记为"采购中"：</p>
          {renderPurchaseItemsTable(needPurchaseItems, true)}
          <Divider style={{ margin: '8px 0' }} />
          <p className="u-fs-13 u-mb-4" style={{ color: 'var(--color-text-secondary)' }}>
            采购数量按 <strong>需求数量</strong> 自动登记，确认后请前往
            <strong style={{ color: 'var(--color-primary)' }}> 采购单管理</strong>
            创建采购单（含供应商 / 单价 / 到货时间）。
          </p>
        </div>
      ),
      okText: `确认采购 ${needPurchaseItems.length} 项`, cancelText: '取消',
      onOk: async () => {
        setActionLoading((prev) => ({ ...prev, _batchPurchase: true }));
        let successCount = 0; let failCount = 0;
        try {
          for (const item of needPurchaseItems) {
            try {
              const res = await api.post<{ code: number; message?: string }>('/production/purchase/receive', { purchaseId: item.purchaseId, receiverId: userId, receiverName: userName });
              if (res.code === 200) successCount++; else failCount++;
            } catch { failCount++; }
          }
          if (successCount > 0) message.success(`已确认采购 ${successCount} 项${failCount > 0 ? `，${failCount} 项失败` : ''}`);
          else message.error('批量采购全部失败');
          loadPreview(); onSuccess();
        } finally { setActionLoading((prev) => ({ ...prev, _batchPurchase: false })); }
      },
    });
  };

  const handleForcePurchaseAll = (materials: MaterialItem[]) => {
    const allPendingItems = materials.filter((m) => m.purchaseStatus === 'pending');
    if (allPendingItems.length === 0) { message.info('没有待处理的采购任务'); return; }
    const hasStockCount = allPendingItems.filter((m) => m.availableStock > 0).length;
    // D-923：外采是显式覆盖动作，但仍要提示哪些行已有在途，避免重复下单
    const coveredByTransit = allPendingItems.filter(
      (m) => m.availableStock <= 0 && Number(m.inTransitQty || 0) >= m.requiredQty,
    ).length;
    Modal.confirm({
      width: '60vw', title: '确认跳过库存全部外采', icon: <ExclamationCircleOutlined style={{ color: 'var(--color-warning)' }} />,
      content: (
        <div>
          {hasStockCount > 0 && (
            <p className="u-fw-600 u-mb-4" style={{ color: 'var(--color-warning)' }}>
              有 {hasStockCount} 项物料存在可用库存，确认后将跳过仓库直接外采。
            </p>
          )}
          {coveredByTransit > 0 && (
            <p className="u-fw-600 u-mb-4" style={{ color: 'var(--color-danger)' }}>
              其中 {coveredByTransit} 项已由在途采购覆盖，继续外采会造成重复下单，建议先排除。
            </p>
          )}
          <p className="u-mb-4">以下 <strong>{allPendingItems.length}</strong> 项物料将全部标记为"采购中"：</p>
          {renderPurchaseItemsTable(allPendingItems, true)}
          <Divider style={{ margin: '8px 0' }} />
          <p className="u-fw-600" style={{ color: 'var(--color-warning)' }}>
            确认后将跳过仓库库存，全部按需求量登记为外采，请前往采购单管理创建采购单。
          </p>
        </div>
      ),
      okText: `确认外采 ${allPendingItems.length} 项`, cancelText: '取消',
      onOk: async () => {
        setActionLoading((prev) => ({ ...prev, _forcePurchase: true }));
        let successCount = 0; let failCount = 0;
        try {
          for (const item of allPendingItems) {
            try { const res = await api.post<{ code: number; message?: string }>('/production/purchase/receive', { purchaseId: item.purchaseId, receiverId: userId, receiverName: userName }); if (res.code === 200) successCount++; else failCount++; } catch { failCount++; }
          }
          if (failCount === 0) message.success(`全部外采完成：${successCount} 项已标记为采购中`);
          else message.warning(`外采完成：${successCount} 项成功，${failCount} 项失败`);
          loadPreview(); onSuccess();
        } finally { setActionLoading((prev) => ({ ...prev, _forcePurchase: false })); }
      },
    });
  };

  const handleSmartReceiveAll = (orderNo: string, pendingCount: number) => {
    if (pendingCount === 0) { message.info('没有待处理的采购任务'); return; }
    setActionLoading((prev) => ({ ...prev, _all: true }));
    api.post<{ code: number; message?: string; data: Record<string, unknown> }>('/production/purchase/smart-receive-all', { orderNo, receiverId: userId, receiverName: userName })
      .then((res) => {
        if (res.code === 200) {
          const data = res.data || {};
          const outCount = Number(data.outboundCount || 0);
          const purCount = Number(data.purchaseCount || 0);
          // D-923：已被在途覆盖、本次无需下单的项
          const coveredCount = Number(data.coveredCount || 0);
          // D-926：已提交仓库、等确认的量单列，避免被误判成"没处理"
          const awaitingCount = Number(data.awaitingCount || 0);
          const tips: string[] = [];
          if (coveredCount > 0) tips.push(`${coveredCount} 项已有在途，未重复下单`);
          if (awaitingCount > 0) tips.push(`${awaitingCount} 项已提交仓库，等待确认出库`);
          const tipText = tips.length > 0 ? `；${tips.join('；')}` : '';
          if (outCount > 0 && purCount === 0) message.success(`已提交 ${outCount} 项出库申请，等待仓库确认出库${tipText}`);
          else if (outCount > 0 && purCount > 0) message.info(`${outCount} 项已提交出库申请；${purCount} 项库存不足，需先完成采购入库后再领取${tipText}`);
          else if (purCount > 0) message.warning(`${purCount} 项物料库存不足，请先完成采购入库后再领取${tipText}`);
          else if (coveredCount > 0 || awaitingCount > 0) message.info(`本次无需下单：${tips.join('；')}`);
          else message.info('本次没有可执行的动作');
          loadPreview(); onSuccess();
        } else { message.error(res.message || '智能领取失败'); }
      })
      .catch((e: unknown) => { message.error(e instanceof Error ? e.message : '智能领取失败'); })
      .finally(() => { setActionLoading((prev) => ({ ...prev, _all: false })); });
  };

  return { actionLoading, handleWarehousePick, handlePurchaseOnly, handleCancelPicking, handleBatchPurchaseAll, handleForcePurchaseAll, handleSmartReceiveAll };
};
