import type { CSSProperties } from 'react';
import React from 'react';
import { Badge, Button, Popover, Tag, Tooltip } from 'antd';
import { ExclamationCircleOutlined } from '@ant-design/icons';
import type { DeliveryRiskItem } from '@/services/intelligence/intelligenceApi';
import OrderInfoGrid from '@/components/common/OrderInfoGrid';
import { SMART_CARD_OVERLAY_WIDTH } from '@/components/common/DecisionInsightCard';
import CardCoverSwitcher from '@/components/common/CardCoverSwitcher';
import SmartOrderHoverCard from '../components/SmartOrderHoverCard';
import { displayOrderStatus, displayDate } from '@/utils/display';
import { getRemainingDaysDisplay } from '@/utils/progressColor';
import FactoryTypeTag from '@/components/common/FactoryTypeTag';
import SupplierNameTooltip from '@/components/common/SupplierNameTooltip';
import { ProductionOrder } from '@/types/production';
import { getOrderShipTime } from '../utils';
import { calcHealthScore } from './cellRendererHelpers';

export interface OrderSummaryContext {
  stagnantOrderIds?: Map<string, number>;
  openRemarkModal: (orderNo: string, merchandiser?: string) => void;
  deliveryRiskMap?: Map<string, DeliveryRiskItem>;
  /** D-920：打开该订单的面辅料领取抽屉（不传则不渲染该行） */
  onOpenMaterialPickup?: (order: ProductionOrder) => void;
}

export function createOrderSummaryRender(ctx: OrderSummaryContext) {
  const { stagnantOrderIds, openRemarkModal, deliveryRiskMap, onOpenMaterialPickup } = ctx;
  return (_: any, record: ProductionOrder) => {
    const status = displayOrderStatus(record.status);
    const stagnantDays = stagnantOrderIds?.get(String(record.id));
    const shipTimeValue = getOrderShipTime(record);
    const shipDate = displayDate(shipTimeValue, 'date');
    const quantity = Number(record.orderQuantity || 0);
    const { text, color } = getRemainingDaysDisplay(record.plannedEndDate, record.createTime, record.actualEndDate, record.status);
    const aiRisk = deliveryRiskMap?.get(String(record.orderNo || ''));
    const merchandiserName = String((record as Record<string, unknown>).merchandiser || '').trim();
    const customerName = String((record as Record<string, unknown>).company || '').trim();
    const factoryName = String(record.factoryName || '').trim();
    const remark = String((record as Record<string, unknown>).remarks || '').trim();
    const softTagBaseStyle: CSSProperties = {
      margin: 0,
      fontSize: 13,
      border: 'none',
    };
    const softTagStyle = (background: string, foreground: string): CSSProperties => ({
      ...softTagBaseStyle,
      background,
      color: foreground,
    });
    const metaLabelStyle: CSSProperties = {
      color: 'var(--neutral-text-light, var(--color-slate-400))',
      whiteSpace: 'nowrap',
    };
    const metaValueStyle: CSSProperties = {
      color: 'var(--neutral-text, var(--color-slate-900))',
      fontWeight: 600,
      textAlign: 'left',
      whiteSpace: 'nowrap',
    };
    return (
      <div className="u-d-flex u-ai-center u-gap-10 u-ta-left" style={{ minHeight: 168, paddingRight: 6, paddingTop: 6, paddingBottom: 6 }}>
          <div className="u-d-flex u-fd-column u-jc-center u-ai-start u-gap-6" style={{ width: 162, minWidth: 162 }}>
            <div className="u-pos-relative u-ov-hidden" style={{ width: 148, height: 148, borderRadius: 14 }}>
              <CardCoverSwitcher
                styleId={record.styleId}
                styleNo={record.styleNo}
                src={(record as any).styleCover || null}
                fit="contain"
              />
            </div>
          </div>
          <div className="u-d-flex u-fd-column u-gap-6 u-ta-left" style={{ minWidth: 0, paddingTop: 2 }}>
            <OrderInfoGrid
              fontSize={13}
              column={1}
              items={[
                {
                  label: '订单号',
                  value: (
                    <Popover
                      content={<SmartOrderHoverCard order={record} />}
                      trigger="hover"
                      placement="rightTop"
                      mouseEnterDelay={0.3}
                      styles={{ root: { width: SMART_CARD_OVERLAY_WIDTH, maxWidth: SMART_CARD_OVERLAY_WIDTH } }}
                    >
                      <span style={{ ...metaValueStyle, cursor: 'pointer' }}>{String(record.orderNo || '').trim() || '-'}</span>
                    </Popover>
                  ),
                  labelStyle: metaLabelStyle,
                  valueStyle: metaValueStyle,
                },
                // D-920：进度详情页直接领面料（此前要回订单列表翻「更多」才能领）
                ...(onOpenMaterialPickup ? [{
                  label: '面料',
                  value: (
                    <Tooltip title="查看该订单的面辅料采购/库存并领取（含一键智能领取）">
                      <Button
                        type="link"
                        size="small"
                        style={{ padding: 0, height: 'auto', fontSize: 13, fontWeight: 600 }}
                        onClick={(event) => {
                          event.stopPropagation();
                          onOpenMaterialPickup(record);
                        }}
                      >
                        领取 / 出库
                      </Button>
                    </Tooltip>
                  ),
                  labelStyle: metaLabelStyle,
                  valueStyle: metaValueStyle,
                }] : []),
                ...(factoryName ? [{
                  label: '加工厂',
                  value: (
                    <span className="u-d-inline-flex u-ai-center u-gap-4">
                      <SupplierNameTooltip
                        name={factoryName}
                        contactPerson={(record as Record<string, unknown>).factoryContactPerson}
                        contactPhone={(record as Record<string, unknown>).factoryContactPhone}
                        label="工厂"
                        style={metaValueStyle}
                      />
                      {record.factoryType ? <FactoryTypeTag factoryType={record.factoryType} softStyle /> : null}
                    </span>
                  ),
                  labelStyle: metaLabelStyle,
                  valueStyle: metaValueStyle,
                }] : []),
                ...(merchandiserName ? [{
                  label: '跟单员',
                  value: (
                    <div
                      className="u-d-inline-flex u-ai-center u-gap-4 u-cur-pointer"
                      onClick={(event) => {
                        event.stopPropagation();
                        openRemarkModal(String(record.orderNo || ''), record.merchandiser);
                      }}
                    >
                      <span style={metaValueStyle}>{merchandiserName}</span>
                      {remark ? (
                        <Badge dot color="var(--color-danger)" offset={[-2, 2]}>
                          <ExclamationCircleOutlined style={{ fontSize: 13, color: 'var(--color-danger)' }} />
                        </Badge>
                      ) : null}
                    </div>
                  ),
                  labelStyle: metaLabelStyle,
                  valueStyle: metaValueStyle,
                }] : []),
                ...(customerName ? [{
                  label: '客户',
                  value: customerName,
                  labelStyle: metaLabelStyle,
                  valueStyle: metaValueStyle,
                }] : []),
                {
                  label: '总数',
                  value: `${quantity}件`,
                  labelStyle: metaLabelStyle,
                  valueStyle: metaValueStyle,
                },
                {
                  label: '交期',
                  value: (
                    <span className="u-d-inline-flex u-ai-center u-gap-6">
                      <span style={metaValueStyle}>{shipDate}</span>
                      {text && text !== '已完成' && text !== '已报废' && text !== '已关单' && text !== '已取消' ? <span style={{ color, fontWeight: 600, fontSize: 13 }}>{text}</span> : null}
                    </span>
                  ),
                  labelStyle: { ...metaLabelStyle, fontWeight: 500 },
                },
              ]}
            />
            <div className="u-d-flex u-ai-center u-gap-6 u-fwrap-wrap">
              <Tag color={status.color} style={{ margin: 0, fontSize: 13 }}>{status.text}</Tag>
              {record.urgencyLevel === 'urgent' && <Tag color="red" style={{ margin: 0, fontSize: 13 }}>急单</Tag>}
              {String(record.plateType || '').toUpperCase() === 'FIRST' && <Tag color="blue" style={{ margin: 0, fontSize: 13 }}>首单</Tag>}
              {String(record.plateType || '').toUpperCase() === 'REORDER' && <Tag color="gold" style={{ margin: 0, fontSize: 13 }}>翻单</Tag>}
              {(() => {
                const { score, level } = calcHealthScore(record);
                if (level === 'good') return null;
                return <Tag color={level === 'warn' ? 'orange' : 'red'} style={{ margin: 0, fontSize: 13 }}>{level === 'warn' ? `关注 ${score}` : `风险 ${score}`}</Tag>;
              })()}
              {stagnantDays !== undefined ? <Tag color="orange" style={{ margin: 0, fontSize: 13 }}>停滞 {stagnantDays} 天</Tag> : null}
              {aiRisk ? (
                <Tooltip title={[aiRisk.riskDescription, aiRisk.predictedEndDate ? `预测完成：${aiRisk.predictedEndDate}` : ''].filter(Boolean).join(' · ')}>
                  <Tag color={aiRisk.riskLevel === 'overdue' ? 'error' : aiRisk.riskLevel === 'danger' ? 'volcano' : aiRisk.riskLevel === 'warning' ? 'warning' : 'success'} style={aiRisk.riskLevel === 'overdue' ? softTagStyle('var(--color-rose-50)', 'var(--color-rose-300)') : aiRisk.riskLevel === 'danger' ? softTagStyle('var(--color-orange-50)', 'var(--color-amber-300)') : aiRisk.riskLevel === 'warning' ? softTagStyle('var(--color-amber-50)', 'var(--color-amber-300)') : softTagStyle('var(--color-emerald-50)', 'var(--color-emerald-600)')}>
                    {aiRisk.riskLevel === 'overdue' ? 'AI预测逾期' : aiRisk.riskLevel === 'danger' ? 'AI预测偏慢' : aiRisk.riskLevel === 'warning' ? 'AI需关注' : 'AI按时'}
                  </Tag>
                </Tooltip>
              ) : null}
            </div>
          </div>
        </div>
    );
  };
}
