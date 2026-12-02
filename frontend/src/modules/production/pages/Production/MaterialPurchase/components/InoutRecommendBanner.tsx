/**
 * InoutRecommendBanner — 库存状态智能提示横幅
 *
 * 根据当前物料库存统计数据，本地计算并展示操作引导提示。
 * 不调用任何外部 API，数据全部来自父组件传入。
 *
 * D-921：缺货时不再只给「请先完成采购入库」这种没有出口的文案，
 * 直接在横幅里给出「去面辅料采购」入口（跳到该订单的采购节点）。
 */
import React from 'react';
import { Button } from 'antd';
import { InfoCircleOutlined, ArrowRightOutlined } from '@ant-design/icons';

interface Props {
  pendingCount: number;
  noStockCount: number;
  partialStockCount: number;
  /** D-923：无库存但已被在途采购覆盖的项数 */
  inTransitCoveredCount?: number;
  /** D-923：在途总量 */
  totalInTransitQty?: number;
  visible: boolean;
  /** 缺货时点击跳转到面辅料采购节点 */
  onGoPurchase?: () => void;
}

const InoutRecommendBanner: React.FC<Props> = ({
  pendingCount, noStockCount, partialStockCount, inTransitCoveredCount = 0, totalInTransitQty = 0,
  visible, onGoPurchase,
}) => {
  if (!visible || pendingCount === 0) return null;

  const fullStockCount = pendingCount - noStockCount - partialStockCount;
  const transitHint = totalInTransitQty > 0
    ? `；已采购在途 ${totalInTransitQty}${inTransitCoveredCount > 0 ? `（其中 ${inTransitCoveredCount} 项已被在途覆盖，无需重复下单）` : ''}`
    : '';

  let hint = '';

  if (noStockCount === 0 && partialStockCount === 0) {
    hint = `检测到 ${pendingCount} 项物料库存充足，点击「一键智能领取」即可提交出库申请`;
  } else if (fullStockCount === 0 && noStockCount === 0) {
    hint = `检测到 ${partialStockCount} 项物料库存不足，点击「一键智能领取」将自动领取现有库存，剩余缺口自动转采购任务`;
  } else if (fullStockCount === 0 && partialStockCount === 0) {
    hint = `当前 ${noStockCount} 项物料仓库均无库存，需先完成面辅料采购入库后才能领取`;
  } else if (partialStockCount > 0 && noStockCount > 0) {
    hint = `${partialStockCount} 项部分有货（自动领现有库存并补采缺口）、${noStockCount} 项完全缺货（需先采购入库）`;
  } else if (partialStockCount > 0) {
    hint = `${partialStockCount} 项物料库存不足，点击「一键智能领取」将领取现有库存，缺口自动转采购任务`;
  } else {
    hint = `${fullStockCount} 项库存充足可直接领取，${noStockCount} 项需先完成采购入库`;
  }

  const needPurchase = noStockCount > 0;

  return (
    <div style={{
      padding: '6px 12px', background: 'var(--color-primary-bg)', borderRadius: 6,
      marginBottom: 12, color: 'var(--color-primary)',
      display: 'flex', alignItems: 'center', gap: 8, flexWrap: 'wrap',
    }}>
      <InfoCircleOutlined style={{ flexShrink: 0 }} />
      <span>{hint}{transitHint}</span>
      {needPurchase && onGoPurchase && (
        <Button
          type="link"
          size="small"
          style={{ padding: 0, height: 'auto', fontWeight: 600 }}
          onClick={onGoPurchase}
        >
          去面辅料采购 <ArrowRightOutlined style={{ fontSize: 11 }} />
        </Button>
      )}
    </div>
  );
};

export default InoutRecommendBanner;
