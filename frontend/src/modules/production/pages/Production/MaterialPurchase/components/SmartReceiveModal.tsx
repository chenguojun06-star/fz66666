import React from 'react';
import { Button, Tag, Tooltip, Divider, Empty, Space, Drawer } from 'antd';
import { ShopOutlined, SendOutlined, ExclamationCircleOutlined, CheckCircleOutlined } from '@ant-design/icons';
import { useNavigate } from 'react-router-dom';
import ResizableTable from '@/components/common/ResizableTable';
import PageStatCards, { StatCard } from '@/components/common/PageStatCards';
import InoutRecommendBanner from './InoutRecommendBanner';
import type { SmartReceiveModalProps } from './smartReceiveTypes';
import { useSmartReceiveData } from './hooks/useSmartReceiveData';
import { useSmartReceiveActions } from './hooks/useSmartReceiveActions';
import { useSmartReceiveColumns } from './hooks/useSmartReceiveColumns';

const SmartReceiveModal: React.FC<SmartReceiveModalProps> = ({
  open, orderNo, onCancel, onSuccess, isSupervisorOrAbove, userId, userName,
}) => {
  const navigate = useNavigate();
  const { loading, materials, pickingRecords, pendingCount, loadPreview, updatePickQty } = useSmartReceiveData(orderNo, open);
  const { actionLoading, handleWarehousePick, handlePurchaseOnly, handleCancelPicking, handleBatchPurchaseAll, handleForcePurchaseAll, handleSmartReceiveAll } = useSmartReceiveActions(loadPreview, onSuccess, userId as any, userName);
  const { materialColumns, pickingColumns } = useSmartReceiveColumns({ actionLoading, isSupervisorOrAbove, updatePickQty, handleWarehousePick, handlePurchaseOnly, handleCancelPicking });

  const pendingMaterials = materials.filter((m) => m.purchaseStatus === 'pending');
  const inTransitOf = (m: { inTransitQty?: number }) => Number(m.inTransitQty || 0);
  // D-926：所有判断都基于「剩余可领」（已扣掉已出库和已提交待确认），
  // 否则已提交给仓库的量会被重复算成可领。
  const baseOf = (m: { remainingPickupQty?: number; requiredQty: number }) =>
    Number(m.remainingPickupQty ?? m.requiredQty);

  // D-923：库存 + 在途一起算，三个桶互斥且穷尽：
  //   充足 = 库存够 或 库存+在途够；部分 = 有库存但加起来仍不够；缺货 = 无库存且无在途
  const fullStockCount = pendingMaterials.filter(
    (m) => m.availableStock >= baseOf(m) || m.availableStock + inTransitOf(m) >= baseOf(m),
  ).length;
  const partialStockCount = pendingMaterials.filter(
    (m) => m.availableStock > 0 && m.availableStock + inTransitOf(m) < baseOf(m),
  ).length;
  const noStockCount = pendingMaterials.filter(
    (m) => m.availableStock <= 0 && inTransitOf(m) < baseOf(m),
  ).length;
  // 无库存但已被在途覆盖（到货即可领，不用再下单）
  const inTransitCoveredCount = pendingMaterials.filter(
    (m) => m.availableStock <= 0 && inTransitOf(m) >= baseOf(m),
  ).length;
  const totalInTransitQty = pendingMaterials.reduce((sum, m) => sum + inTransitOf(m), 0);
  // 本次真正可动作的行（有库存可领 或 仍有净缺口需下单）
  const actionableCount = pendingMaterials.filter(
    (m) => baseOf(m) > 0 && (m.availableStock > 0 || baseOf(m) - inTransitOf(m) > 0),
  ).length;

  const activePickings = pickingRecords.filter((p) => p.status !== 'cancelled');

  // D-921：缺货 → 跳转到该订单的面辅料采购节点（物料采购页按订单号过滤）
  const goToPurchase = () => {
    onCancel();
    navigate(`/production/material?orderNo=${encodeURIComponent(orderNo || '')}`);
  };

  const stockStatusText = pendingMaterials.length === 0
    ? '全部已处理'
    : fullStockCount === pendingMaterials.length ? (inTransitCoveredCount > 0 ? '全部可满足（含在途）' : '全部充足')
    : noStockCount === pendingMaterials.length ? '全部缺货'
    : noStockCount > 0 && partialStockCount > 0 ? `${noStockCount}项缺货 ${partialStockCount}项部分有货`
    : noStockCount > 0 ? `${noStockCount}项缺货`
    : `${partialStockCount}项部分有货`;

  const stockStatusColor = pendingMaterials.length === 0 || fullStockCount === pendingMaterials.length
    ? 'var(--color-success)'
    : noStockCount === pendingMaterials.length ? 'var(--color-danger)'
    : 'var(--color-warning)';

  return (
    <Drawer
      title={<Space><ShopOutlined /><span>智能领取 - {orderNo}</span></Space>}
      open={open}
      onClose={onCancel}
      placement="right"
      styles={{ wrapper: { width: '85%' }, body: { padding: '16px 24px', display: 'flex', flexDirection: 'column', overflow: 'auto' } }}
      footer={
        <div className="u-d-flex u-jc-end u-gap-8">
          <Button onClick={onCancel}>关闭</Button>
          {noStockCount > 0 && (
            <Button icon={<ShopOutlined />} onClick={goToPurchase}>
              去面辅料采购
            </Button>
          )}
          <Button icon={<SendOutlined />} loading={actionLoading._batchPurchase} disabled={noStockCount === 0} onClick={() => handleBatchPurchaseAll(materials)} style={{ borderColor: 'var(--color-primary)', color: 'var(--color-primary)' }}>一键采购全部{noStockCount > 0 ? `（${noStockCount}项）` : ''}</Button>
          <Tooltip title={pendingMaterials.filter((m) => m.availableStock > 0).length === 0 ? '当前所有待处理物料均无可用库存，无需跳过库存' : ''}>
            <Button icon={<ExclamationCircleOutlined />} loading={!!actionLoading._forcePurchase} disabled={pendingMaterials.filter((m) => m.availableStock > 0).length === 0 || !!actionLoading._forcePurchase} onClick={() => handleForcePurchaseAll(materials)} style={{ color: 'var(--color-warning)', borderColor: 'var(--color-warning)' }}>忽略库存全部外采（{pendingMaterials.length}项）</Button>
          </Tooltip>
          <Tooltip title={
            pendingMaterials.length === 0 ? ''
              : actionableCount === 0
                ? (inTransitCoveredCount > 0
                    ? `待处理物料已全部被在途采购覆盖（共 ${totalInTransitQty}），到货后即可领取，无需重复下单`
                    : `全部 ${noStockCount} 项物料库存为零且无在途，请先点"一键采购全部"完成采购入库后再领取`)
                : ''
          }>
            <Button type="primary" icon={<CheckCircleOutlined />} loading={actionLoading._all} disabled={pendingMaterials.length === 0 || actionableCount === 0 || actionLoading._all} onClick={() => handleSmartReceiveAll(orderNo, pendingCount)}>一键智能领取</Button>
          </Tooltip>
        </div>
      }
    >
      <InoutRecommendBanner
        pendingCount={pendingMaterials.length}
        noStockCount={noStockCount}
        partialStockCount={partialStockCount}
        inTransitCoveredCount={inTransitCoveredCount}
        totalInTransitQty={totalInTransitQty}
        visible={open}
        onGoPurchase={goToPurchase}
      />

      <PageStatCards
        cards={[
          { key: 'total', items: [
            { label: '面辅料需求', value: materials.length, unit: '项', color: 'var(--color-text-primary)' },
            { label: '待处理', value: pendingCount, unit: '项', color: pendingCount > 0 ? 'var(--color-warning)' : 'var(--color-success)' },
            // D-923：已采购在途（已下单未到货）总量，缺货判定已计入，避免重复下单
            { label: '已采购在途', value: totalInTransitQty, unit: '', color: totalInTransitQty > 0 ? 'var(--color-primary)' : 'var(--color-text-tertiary)' },
          ] },
          { key: 'stock', items: { label: '库存状态', value: stockStatusText, color: stockStatusColor }, activeColor: stockStatusColor },
          { key: 'picking', items: { label: '已出库记录', value: activePickings.length, unit: '单', color: 'var(--color-primary)' } },
        ] as StatCard[]}
        activeKey="stock"
      />

      <div className="u-mb-8">
        <span className="u-fw-600 u-fs-14"> 面辅料需求明细</span>
        {pendingCount === 0 && materials.length > 0 && <Tag color="green" style={{ marginLeft: 8 }}>全部已处理</Tag>}
      </div>

      {materials.length > 0 ? (
        <ResizableTable
          storageKey="smart-receive-materials" dataSource={materials} columns={materialColumns}
          rowKey="purchaseId" pagination={false} loading={loading}
          emptyDescription="暂无物料数据"
          scroll={{ x: 'max-content' }} style={{ marginBottom: 20 }}
          rowClassName={(record: any) => { if (record.purchaseStatus !== 'pending') return 'row-done'; if (record.availableStock <= 0) return 'row-no-stock'; if (record.availableStock < record.requiredQty) return 'row-partial'; return ''; }}
        />
      ) : (
        <Empty description={loading ? '加载中...' : '该订单暂无面辅料需求记录'} style={{ marginBottom: 20, padding: '20px 0' }} />
      )}

      {pickingRecords.length > 0 && (
        <>
          <Divider style={{ margin: '12px 0' }} />
          <div className="u-mb-8">
            <span className="u-fw-600 u-fs-14"> 出库单记录</span>
            {isSupervisorOrAbove && <span className="u-fs-14 u-ml-8" style={{ color: 'var(--color-text-tertiary)' }}>（主管以上可撤销）</span>}
          </div>
          <ResizableTable
            storageKey="smart-receive-picking" dataSource={pickingRecords} columns={pickingColumns}
            rowKey="pickingId" pagination={false} emptyDescription="暂无领料数据" scroll={{ x: 'max-content' }}
            rowClassName={(record: any) => (record.status === 'cancelled' ? 'row-cancelled' : '')}
          />
        </>
      )}

      <style>{`
        .row-no-stock { background: var(--color-success-bg, var(--status-success-bg)) !important; }
        .row-partial { background: var(--color-warning-bg, var(--status-warning-bg)) !important; }
        .row-done { background: var(--color-bg-disabled, var(--color-slate-50)) !important; }
        .row-cancelled { opacity: 0.5; }
        .row-no-stock:hover td, .row-partial:hover td, .row-done:hover td { background: inherit !important; }
      `}</style>
    </Drawer>
  );
};

export default SmartReceiveModal;
