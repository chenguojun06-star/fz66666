import React from 'react';
import { Tag, Space, Button, Tooltip } from 'antd';
import { StyleBom } from '@/types/style';
import RowActions from '@/components/common/RowActions';
import { getStockStatusConfig, type BomColumnsContext } from './bomColumnsHelpers';

/**
 * 渲染库存状态 + 可领取的库存数量
 * - 库存充足：显示绿色 Tag + 可点击的库存数量（点击触发领取）
 * - 库存不足：显示橙色 Tag + 可用数量（不可点击）
 * - 无库存：显示红色 Tag
 * - 未检查：显示灰色 Tag
 */
const StockStatusCell: React.FC<{
  record: StyleBom;
  onApplyPickup?: (record: StyleBom) => void;
  onGoPurchase?: (record: StyleBom) => void;
  disabled: boolean;
}> = ({ record, onApplyPickup, onGoPurchase, disabled }) => {
  const status = record.stockStatus;
  if (!status) {
    return <Tag color="default">未检查</Tag>;
  }
  const config = getStockStatusConfig(status);
  const stockNum = record.availableStock;
  const hasStockNum = stockNum != null && stockNum > 0;
  const stockText = hasStockNum ? `${stockNum}${record.unit || ''}` : '';
  const canPickup = status === 'sufficient' && !!onApplyPickup && !disabled && hasStockNum;

  if (canPickup) {
    return (
      <Space direction="vertical" size={2} style={{ lineHeight: 1.4 }}>
        <Tag color={config.color} style={{ margin: 0 }}>{config.text}</Tag>
        <Tooltip title="点击领取">
          <Button
            type="link"
            size="small"
            style={{ padding: 0, height: 'auto', fontSize: '13px', fontWeight: 500 }}
            onClick={() => onApplyPickup!(record)}
          >
            {stockText} · 领取
          </Button>
        </Tooltip>
      </Space>
    );
  }

  // D-926：在途提醒。库存不够但有在途时，要明确告诉人「已经在路上了」，
  // 否则只会看到一个红/橙色标签，误以为必须马上下单。
  const inTransit = Number((record as any).inTransitQty || 0);
  const eta = String((record as any).inTransitEta || '');
  const inTransitText = inTransit > 0
    ? `在途 ${inTransit}${record.unit || ''}${eta ? ` · 预计 ${eta}` : ''}`
    : '';

  // D-922：库存不足/无库存时给「去采购」出口。
  // D-926：但如果「需采购」已被在途覆盖（requiredPurchase = 0），就不再引导下单。
  const stillNeedPurchase = (record.requiredPurchase == null || Number(record.requiredPurchase) > 0);
  const needPurchase = (status === 'insufficient' || status === 'none')
    && !!onGoPurchase && !disabled && stillNeedPurchase;

  return (
    <Space direction="vertical" size={2} style={{ lineHeight: 1.4 }}>
      <Tag color={config.color} style={{ margin: 0 }}>{config.text}</Tag>
      {stockText && (
        <span className="u-fs-12px" style={{ color: 'var(--color-text-secondary)' }}>{stockText}</span>
      )}
      {inTransitText && (
        <Tooltip title="该款式的样衣采购已下单、尚未到货，到货后即可领取">
          <span className="u-fs-12px u-fw-500" style={{ color: 'var(--color-primary)' }}>{inTransitText}</span>
        </Tooltip>
      )}
      {needPurchase && (
        <Tooltip title="跳转到该款式的样衣采购，先采购入库再来领取">
          <Button
            type="link"
            size="small"
            danger={status === 'none'}
            style={{ padding: 0, height: 'auto', fontSize: '13px', fontWeight: 500 }}
            onClick={() => onGoPurchase!(record)}
          >
            去采购
          </Button>
        </Tooltip>
      )}
    </Space>
  );
};

/**
 * 状态与操作列：库存状态 / 操作
 */
export const buildStatusActionColumns = (ctx: BomColumnsContext) => {
  const {
    locked,
    tableEditable,
    editingKey,
    isEditing,
    isSupervisorOrAbove,
    isTempId,
    handleDelete,
    save,
    cancel,
    edit,
    onApplyPickup,
    onGoPurchase,
    modal,
  } = ctx;

  // 领取是否可用：编辑中禁用
  const pickupDisabled = editingKey !== '';

  return [
    {
      title: '库存状态',
      dataIndex: 'stockStatus',
      width: 130,
      render: (_: unknown, record: StyleBom) => (
        <StockStatusCell record={record} onApplyPickup={onApplyPickup} onGoPurchase={onGoPurchase} disabled={pickupDisabled} />
      ),
    },
    {
      title: '操作',
      dataIndex: 'operation',
      width: 150,
      resizable: false,
      render: (_: unknown, record: StyleBom) => {
        // locked（已完成）时不再显示操作按钮，领取入口在库存状态列
        if (locked) {
          return (
            <Space>
              <Tag color="success">已完成</Tag>
              <span style={{ color: 'var(--neutral-text-lighter)' }}>—</span>
            </Space>
          );
        }
        if (tableEditable) {
          return (
            <Button
              danger
              onClick={() => {
                if (isTempId(record.id)) {
                  handleDelete(record.id!);
                } else {
                  modal.confirm({
                    width: '30vw',
                    title: '确定删除?',
                    onOk: () => handleDelete(record.id!),
                  });
                }
              }}
            >
              删除
            </Button>
          );
        }
        if (!isSupervisorOrAbove) {
          return null;
        }
        const editable = isEditing(record);
        return editable ? (
          <RowActions
            maxInline={2}
            actions={[
              {
                key: 'save',
                label: '保存',
                title: '保存',
                onClick: () => save(String(record.id!)),
                primary: true,
              },
              {
                key: 'cancel',
                label: '取消',
                title: '取消',
                onClick: () => {
                  modal.confirm({
                    width: '30vw',
                    title: '确定取消?',
                    onOk: cancel,
                  });
                },
              },
            ]}
          />
        ) : (
          <RowActions
            maxInline={2}
            actions={[
              {
                key: 'edit',
                label: '编辑',
                title: '编辑',
                disabled: editingKey !== '',
                onClick: () => edit(record),
                primary: true,
              },
              {
                key: 'delete',
                label: '删除',
                title: '删除',
                danger: true,
                disabled: editingKey !== '',
                onClick: () => {
                  if (isTempId(record.id)) {
                    handleDelete(record.id!);
                  } else {
                    modal.confirm({
                      width: '30vw',
                      title: '确定删除?',
                      onOk: () => handleDelete(record.id!),
                    });
                  }
                },
              },
            ]}
          />
        );
      },
    },
  ];
};
