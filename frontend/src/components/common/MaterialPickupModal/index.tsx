import React, { useEffect } from 'react';
import { Modal, Form, InputNumber, Input, Descriptions, Tag, App, Alert, Button } from 'antd';
import api from '@/utils/api';
import { useUser } from '@/utils/AuthContext';

export interface MaterialPickupRecord {
  materialId?: string;
  materialCode: string;
  materialName: string;
  color?: string;
  size?: string;
  unit?: string;
  /** 默认领取数量（来自BOM用量或采购数量） */
  defaultQuantity?: number;
  /** 可用库存数量 */
  availableStock?: number;
  /** 库存状态 */
  stockStatus?: string;
  /** D-926：已采购在途（已下单未到货）数量，用于无库存时提示"货在路上" */
  inTransitQty?: number;
  /** D-926：在途最早预计到货日（yyyy-MM-dd） */
  inTransitEta?: string;
  /** D-926：剩余可领（采购量 − 已出库），用于给数量上限 */
  remainingPickupQty?: number;
  /**
   * D-920：来源采购单 ID。
   *
   * <p>从「物料采购列表」发起领取时必须带上——后端 confirmPickingOutbound 靠
   * picking.purchaseId 定位采购单，回写 usedQuantity / 采购状态 / 订单到料率。
   * 不传的话领了料采购单毫无变化（已领完判断失效、可以无限重复领取）。
   * 后端另有按「订单 + 物料编码」反查兜底，但显式传值才是准确口径。
   */
  purchaseId?: string;
}

export interface MaterialPickupModalProps {
  open: boolean;
  record: MaterialPickupRecord | null;
  /** 领取场景 */
  usageType: 'PATTERN' | 'SAMPLE' | 'BULK';
  /** 款式ID */
  styleId?: string | number;
  /** 款号 */
  styleNo?: string;
  /** 订单ID（大货采购场景） */
  orderId?: string;
  /** 订单号（大货采购场景） */
  orderNo?: string;
  /** 工厂类型：INTERNAL / EXTERNAL */
  factoryType?: string;
  /**
   * D-921：仓库无库存时的「去面辅料采购」跳转。
   * 不传则不渲染该按钮（例如调用方本身就在采购页，跳转没有意义）。
   */
  onGoPurchase?: () => void;
  onCancel: () => void;
  onSuccess?: () => void;
}

const USAGE_LABELS: Record<string, string> = {
  PATTERN: '纸样开发',
  SAMPLE: '样衣采购',
  BULK: '大货生产',
};

/**
 * 通用物料领取弹窗 — 可编辑数量
 *
 * 三个环节统一使用：纸样开发(PATTERN) / 样衣采购(SAMPLE) / 大货采购(BULK)
 */
const MaterialPickupModal: React.FC<MaterialPickupModalProps> = ({
  open,
  record,
  usageType,
  styleId,
  styleNo,
  orderId,
  orderNo,
  factoryType,
  onGoPurchase,
  onCancel,
  onSuccess,
}) => {
  const [form] = Form.useForm();
  const { message } = App.useApp();
  const { user } = useUser();
  const [loading, setLoading] = React.useState(false);

  const usageLabel = USAGE_LABELS[usageType] || '物料领取';
  const defaultQty = record?.defaultQuantity ?? 0;
  // D-926：上限取「可用库存」和「剩余可领」的较小值，避免填超了提交才被打回
  const maxQty = record
    ? Math.min(
        Number(record.availableStock ?? 0),
        Number(record.remainingPickupQty ?? record.availableStock ?? 0),
      )
    : undefined;

  useEffect(() => {
    if (open && record) {
      form.setFieldsValue({
        quantity: record.defaultQuantity ?? 1,
        remark: '',
      });
    }
  }, [open, record, form]);

  const handleOk = async () => {
    if (!record) return;
    try {
      const values = await form.validateFields();
      const qty = Number(values.quantity);
      if (!qty || qty <= 0) {
        message.error('领取数量必须大于 0');
        return;
      }
      if (maxQty != null && qty > maxQty) {
        message.warning(`领取数量不能超过可用库存 ${maxQty}${record.unit || ''}`);
        return;
      }
      // 前置拦截：后端 /picking/pending 要求至少一个归属锚点（orderId/styleNo），
      // 缺失时直接提示，避免提交后才收到 400
      if (!styleNo && !orderNo && !orderId) {
        message.error('缺少归属款号/订单号，无法领取，请刷新页面后重试');
        return;
      }

      setLoading(true);
      await api.post('/production/picking/pending', {
        picking: {
          styleId: String(styleId || ''),
          styleNo: styleNo || '',
          orderNo: orderNo || '',
          orderId: String(orderId || ''),
          // D-920：带上采购单，出库时才能回写 usedQuantity / 采购状态 / 到料率
          purchaseId: record.purchaseId || '',
          pickerId: String(user?.id || ''),
          pickerName: String(user?.name || user?.username || ''),
          pickupType: factoryType === 'EXTERNAL' ? 'EXTERNAL' : 'INTERNAL',
          usageType,
          remark: values.remark ? `${usageLabel}领取: ${values.remark}` : `${usageLabel}领取`,
        },
        items: [{
          materialId: record.materialId,
          materialCode: record.materialCode,
          materialName: record.materialName,
          color: record.color ?? '',
          size: record.size ?? '',
          quantity: qty,
          unit: record.unit ?? '',
        }],
      });
      message.success(factoryType === 'EXTERNAL' ? '外发领用已提交，待仓库确认出库' : '领取成功，库存已扣减并生成出库记录');
      onSuccess?.();
      onCancel();
    } catch (error: unknown) {
      if (error instanceof Error && error.message.includes('validateFields')) return;
      const raw = error instanceof Error ? error.message : '请求错误';
      // D-921：后端库存不足是原子扣减失败（整体回滚），这里翻译成用户能执行的下一步
      if (raw.includes('库存不足') || raw.includes('库存记录不存在') || raw.includes('未找到对应的库存记录')) {
        message.error('仓库库存不足，无法领取。请先完成面辅料采购入库后再领取。');
      } else {
        message.error(`领取失败：${raw}`);
      }
    } finally {
      setLoading(false);
    }
  };

  if (!record) return null;

  return (
    <Modal
      title={`${usageLabel} · 领取面辅料`}
      open={open}
      onOk={handleOk}
      onCancel={onCancel}
      confirmLoading={loading}
      okText="确认领取"
      cancelText="取消"
      okButtonProps={{ disabled: maxQty != null && maxQty <= 0 }}
      width={460}
      destroyOnClose
    >
      <Descriptions column={1} size="small" style={{ marginBottom: 16 }}>
        <Descriptions.Item label="物料编码">{record.materialCode}</Descriptions.Item>
        <Descriptions.Item label="物料名称">{record.materialName}</Descriptions.Item>
        {record.color && <Descriptions.Item label="颜色">{record.color}</Descriptions.Item>}
        {record.size && <Descriptions.Item label="尺码">{record.size}</Descriptions.Item>}
        <Descriptions.Item label="可用库存">
          {maxQty != null ? (
            <Tag color={record.stockStatus === 'sufficient' ? 'success' : 'warning'}>
              {maxQty}{record.unit || ''}
            </Tag>
          ) : '未知'}
        </Descriptions.Item>
        <Descriptions.Item label="建议用量">
          {defaultQty}{record.unit || ''}
        </Descriptions.Item>
      </Descriptions>

      {/* D-921：仓库无库存时明确拦下来，并给出去采购的出口。
          原来只弹一句"领取数量不能超过可用库存 0"，用户不知道下一步该干什么。 */}
      {maxQty != null && maxQty <= 0 && (() => {
        // D-926：有在途时优先告诉人"货已经在路上、预计哪天到"，
        // 别让他以为还得再下一单。
        const inTransit = Number(record?.inTransitQty || 0);
        const eta = record?.inTransitEta;
        const hasTransit = inTransit > 0;
        return (
        <Alert
          type={hasTransit ? 'info' : 'warning'}
          showIcon
          style={{ marginBottom: 12 }}
          message={hasTransit
            ? `仓库暂无可用库存，但有在途 ${inTransit}${record?.unit || ''}`
            : '仓库暂无可用库存，无法领取'}
          description={hasTransit
            ? `该物料已向供应商下单${eta ? `，预计 ${eta} 到货` : ''}，到货入库后即可领取。`
            : '需先完成面辅料采购入库，库存到账后再来领取。'}
          action={
            onGoPurchase ? (
              <Button size="small" type="primary" ghost onClick={onGoPurchase}>
                {hasTransit ? '查看采购单' : '去面辅料采购'}
              </Button>
            ) : undefined
          }
        />
        );
      })()}

      <Form form={form} layout="vertical">
        <Form.Item
          name="quantity"
          label="领取数量"
          rules={[{ required: true, message: '请输入领取数量' }]}
        >
          <InputNumber
            min={0.01}
            max={maxQty}
            step={0.1}
            precision={2}
            style={{ width: '100%' }}
            addonAfter={record.unit || ''}
            disabled={maxQty != null && maxQty <= 0}
          />
        </Form.Item>
        <Form.Item name="remark" label="备注（可选）">
          <Input.TextArea rows={3} placeholder="如有特殊说明请填写" />
        </Form.Item>
      </Form>
    </Modal>
  );
};

export default MaterialPickupModal;
