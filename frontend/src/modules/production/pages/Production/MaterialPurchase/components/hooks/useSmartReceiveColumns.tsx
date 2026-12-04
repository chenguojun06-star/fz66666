import { useMemo } from 'react';
import { Button, InputNumber, Space, Tag, Tooltip } from 'antd';
import { ShopOutlined, SendOutlined, UndoOutlined } from '@ant-design/icons';
import { MATERIAL_PURCHASE_STATUS } from '@/constants/business';
import type { MaterialItem, PickingRecord } from '../smartReceiveTypes';
import { getMaterialTypeName, getMaterialTypeColor } from '../smartReceiveHelpers';

type UseSmartReceiveColumnsParams = {
  actionLoading: Record<string, boolean>;
  isSupervisorOrAbove: boolean;
  updatePickQty: (purchaseId: string, value: number | null) => void;
  handleWarehousePick: (item: MaterialItem) => void;
  handlePurchaseOnly: (item: MaterialItem) => void;
  handleCancelPicking: (record: PickingRecord) => void;
};

const renderStatusTag = (status: string, item: MaterialItem) => {
  if (status === 'completed' || status === 'received') return <Tag color="success">已完成</Tag>;
  if (status === 'partial') return <Tag color="orange">部分到货</Tag>;
  if (status === 'cancelled') return <Tag color="default">已取消</Tag>;
  if (status === MATERIAL_PURCHASE_STATUS.WAREHOUSE_PENDING) return <Tag color="blue">待仓库出库</Tag>;
  if (status === 'purchasing' || status === 'procurement') return <Tag color="purple">采购中</Tag>;
  if (status === 'material_preparation') return <Tag color="cyan">备料中</Tag>;
  if (item.availableStock <= 0) {
    // D-926：库存为 0 但已下单在途时，不能只丢一个「无库存」让人以为必须马上买
    const inTransit = Number(item.inTransitQty || 0);
    if (inTransit > 0) {
      return <Tag color="processing">无库存 · 在途 {inTransit}</Tag>;
    }
    return <Tag color="red">无库存</Tag>;
  }
  if (item.availableStock >= item.requiredQty) return <Tag color="green">库存充足</Tag>;
  return <Tag color="orange">部分有货</Tag>;
};

export const useSmartReceiveColumns = ({
  actionLoading, isSupervisorOrAbove, updatePickQty,
  handleWarehousePick, handlePurchaseOnly, handleCancelPicking,
}: UseSmartReceiveColumnsParams) => {
  const materialColumns = useMemo(() => [
    { title: '物料编号', dataIndex: 'materialCode', key: 'materialCode', width: 110, render: (code: string) => <span style={{ fontFamily: 'monospace', color: 'var(--color-text-secondary)' }}>{code || '-'}</span> },
    { title: '物料名称', dataIndex: 'materialName', key: 'materialName', width: 160, render: (text: string, record: MaterialItem) => (<div><div className="u-fw-500">{text || '-'}</div>{record.materialType && <Tag color={getMaterialTypeColor(record.materialType)} style={{ marginTop: 2 }}>{getMaterialTypeName(record.materialType)}</Tag>}</div>) },
    { title: '颜色/尺码', key: 'colorSize', width: 110, render: (_: unknown, record: MaterialItem) => <span>{record.color || '-'} / {record.size || '-'}</span> },
    { title: '需求数量', dataIndex: 'requiredQty', key: 'requiredQty', width: 100, align: 'center' as const, render: (qty: number, record: MaterialItem) => <span className="u-fw-600" style={{ color: 'var(--color-text-primary)' }}>{qty ?? 0} {record.unit || ''}</span> },
    { title: '仓库库存', dataIndex: 'availableStock', key: 'availableStock', width: 90, align: 'center' as const, render: (stock: number, record: MaterialItem) => { if (record.purchaseStatus !== 'pending') return <span style={{ color: 'var(--color-text-tertiary)' }}>{stock ?? 0}</span>; const color = stock <= 0 ? 'var(--color-danger)' : stock < record.requiredQty ? 'var(--color-warning)' : 'var(--color-success)'; return <span style={{ fontWeight: 600, color }}>{stock ?? 0}</span>; } },
    { title: '领取数量', key: 'pickQty', width: 110, align: 'center' as const, render: (_: unknown, record: MaterialItem) => { if (record.purchaseStatus !== 'pending') return <span style={{ color: 'var(--color-text-tertiary)' }}>-</span>; const remaining = Number(record.remainingPickupQty ?? record.requiredQty);
  const maxQty = Math.min(record.availableStock, remaining); /* D-466：领取数量支持小数。未设 precision 时 antd 按 step(=1) 格式化，输入 0.3 米失焦被抹成 0 */
  return <InputNumber min={0} max={maxQty} precision={2} step={0.01} value={record.userPickQty} controls={false} onChange={(v) => updatePickQty(record.purchaseId, v)} style={{ width: 90 }} disabled={record.availableStock <= 0} placeholder={record.availableStock <= 0 ? '无库存' : '输入'} />; } },
    // D-923：已采购在途——已下单未到货的量，用来判断「还要不要再下单」
    // D-926：带上预计到货日，让人能判断「等不等得到」
    { title: '在途', dataIndex: 'inTransitQty', key: 'inTransitQty', width: 130, align: 'center' as const, render: (qty: number, record: MaterialItem) => {
      const v = Number(qty || 0);
      if (v <= 0) return <span style={{ color: 'var(--color-text-tertiary)' }}>0</span>;
      const eta = record.inTransitEta;
      return (
        <Tooltip title={eta ? `已向供应商下单、尚未到货；最早预计 ${eta} 到货` : '已向供应商下单、尚未到货的数量（采购中 / 部分到货的未到部分）'}>
          <div style={{ lineHeight: 1.3 }}>
            <div className="u-fw-600" style={{ color: 'var(--color-primary)' }}>{v} {record.unit || ''}</div>
            {eta && <div className="u-fs-12px" style={{ color: 'var(--color-text-tertiary)' }}>预计 {eta}</div>}
          </div>
        </Tooltip>
      );
    } },
    { title: '需采购', key: 'purchaseQty', width: 100, align: 'center' as const, render: (_: unknown, record: MaterialItem) => {
      if (record.purchaseStatus !== 'pending') return <span style={{ color: 'var(--color-text-tertiary)' }}>-</span>;
      // D-923/D-926：净缺口 = 剩余可领 − 已填领取量 − 在途
      // 剩余可领已经扣掉「已出库 + 已提交待确认」，避免把仓库在处理的量再算一遍
      const baseQty = Number(record.remainingPickupQty ?? record.requiredQty);
      const pQty = Math.max(0, baseQty - (record.userPickQty || 0) - Number(record.inTransitQty || 0));
      if (pQty === 0) {
        return Number(record.inTransitQty || 0) > 0
          ? <Tooltip title="缺口已被在途采购覆盖，无需重复下单"><span className="u-fw-600" style={{ color: 'var(--color-success)' }}>0（在途覆盖）</span></Tooltip>
          : <span className="u-fw-600" style={{ color: 'var(--color-success)' }}>0</span>;
      }
      return <span className="u-fw-600" style={{ color: 'var(--color-warning)' }}>{pQty}</span>;
    } },
    { title: '状态', key: 'status', width: 110, align: 'center' as const, render: (_: unknown, record: MaterialItem) => renderStatusTag(record.purchaseStatus, record) },
    { title: '操作', key: 'actions', width: 200, render: (_: unknown, record: MaterialItem) => {
      if (record.purchaseStatus === MATERIAL_PURCHASE_STATUS.WAREHOUSE_PENDING) return <span style={{ color: 'var(--color-primary)' }}>⏳ 待仓库出库确认</span>;
      if (record.purchaseStatus !== 'pending') return <span style={{ color: 'var(--color-text-tertiary)' }}>已处理</span>;
      const userPick = record.userPickQty || 0;
      const remainQty = record.requiredQty - userPick;
      // D-926：已全部提交仓库、等确认的，直接说清楚，别让人以为还能再领
      const pendingOutbound = Number(record.pendingOutboundQty || 0);
      const remaining = Number(record.remainingPickupQty ?? record.requiredQty);
      if (pendingOutbound > 0 && remaining <= 0) {
        return <Tooltip title={`已提交仓库出库 ${pendingOutbound}${record.unit || ''}，等待仓库确认出库`}>
          <Tag color="blue">待仓库确认 {pendingOutbound}{record.unit || ''}</Tag>
        </Tooltip>;
      }
      if (record.availableStock <= 0) {
        // D-923：无库存但已有在途覆盖 → 不引导重复下单
        const inTransit = Number(record.inTransitQty || 0);
        const coveredByTransit = Math.max(0, remaining - inTransit) <= 0;
        if (coveredByTransit) {
          const eta = record.inTransitEta;
          return <Tooltip title={`已下单在途 ${inTransit}${record.unit || ''}${eta ? `，预计 ${eta} 到货` : ''}，到货后即可领取`}>
            <Tag color="processing">在途已覆盖{eta ? ` · ${eta}` : ''}</Tag>
          </Tooltip>;
        }
        return <Button type="primary" ghost icon={<SendOutlined />} loading={actionLoading[record.purchaseId]} onClick={() => handlePurchaseOnly(record)}>一键采购</Button>;
      }
      return <Space size={4}><Tooltip title={userPick <= 0 ? '请先填写领取数量' : `领取 ${userPick}${remainQty > 0 ? `，差额 ${remainQty} 自动采购` : ''}`}><Button type="primary" icon={<ShopOutlined />} disabled={userPick <= 0} loading={actionLoading[record.purchaseId]} onClick={() => handleWarehousePick(record)}>仓库领取</Button></Tooltip></Space>;
    } },
  ], [actionLoading, updatePickQty, handleWarehousePick, handlePurchaseOnly]);

  const pickingColumns = useMemo(() => [
    { title: '出库单号', dataIndex: 'pickingNo', key: 'pickingNo', width: 160, render: (text: string) => <span className="u-fs-14" style={{ fontFamily: 'monospace' }}>{text}</span> },
    { title: '状态', dataIndex: 'status', key: 'status', width: 80, render: (status: string) => { if (status === 'cancelled') return <Tag color="red">已撤销</Tag>; if (status === 'pending') return <Tag color="blue">待仓库确认</Tag>; return <Tag color="green">已出库</Tag>; } },
    { title: '领料人', dataIndex: 'pickerName', key: 'pickerName', width: 80 },
    { title: '领料时间', dataIndex: 'pickTime', key: 'pickTime', width: 140, render: (t: string) => t ? new Date(t).toLocaleString('zh-CN') : '-' },
    { title: '物料明细', key: 'items', width: 200, render: (_: unknown, record: PickingRecord) => { const items = record.items || []; if (!items.length) return '-'; return <div>{items.map((item, i) => <div key={i} className="u-fs-14">{item.materialName} {item.color ? `(${item.color})` : ''} × {item.quantity}</div>)}</div>; } },
    { title: '备注', dataIndex: 'remark', key: 'remark', width: 120, ellipsis: true },
    ...(isSupervisorOrAbove ? [{ title: '操作', key: 'actions', width: 80, render: (_: unknown, record: PickingRecord) => record.status !== 'cancelled' ? <Button type="link" danger icon={<UndoOutlined />} onClick={() => handleCancelPicking(record)}>撤销</Button> : <span className="u-fs-14" style={{ color: 'var(--color-text-tertiary)' }}>已撤销</span> }] : []),
  ], [isSupervisorOrAbove, handleCancelPicking]);

  return { materialColumns, pickingColumns };
};
