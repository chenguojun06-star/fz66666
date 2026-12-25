import React from 'react';

import { Button, Col, Drawer, Form, FormInstance, Input, Row, Select, Space, Tag, Tooltip } from 'antd';
import dayjs from 'dayjs';
import { UnifiedDatePicker } from '@/components/common/UnifiedDatePicker';
import CustomerSelect from '@/components/common/CustomerSelect';
import { StyleInfo } from '@/types/style';
import type { FieldConfigItem } from '@/hooks/useFieldConfig';
import OrderFactorySelector from './OrderFactorySelector';
import OrderPricingMaterialPanel from './OrderPricingMaterialPanel';
import OrderLearningInsightCard from './OrderLearningInsightCard';
import MultiColorOrderEditor from './MultiColorOrderEditor';
import InlineField from './InlineField';
import OrderCreateModalSidebar from './OrderCreateModalSidebar';
import { ExtFieldsSection } from '@/components/common/SchemaForm/ExtFieldsSection';
import { OrderLine } from '../types';

export interface OrderCreateModalProps {
  visible: boolean;
  onClose: () => void;
  onSubmit: () => void;
  submitLoading: boolean;
  createdOrder: any;
  selectedStyle: StyleInfo | null;
  isMobile: boolean;
  form: FormInstance;
  factoryMode: 'INTERNAL' | 'EXTERNAL';
  setFactoryMode: (m: 'INTERNAL' | 'EXTERNAL') => void;
  factories: any[];
  departments: any[];
  users: any[];
  selectedFactoryStat: any;
  watchedFactoryId?: string;
  watchedOrgUnitId?: string;
  schedulingLoading: boolean;
  schedulingPlans: any;
  tooltipTheme: any;
  categoryOptions: any[];
  selectableColors: string[];
  selectableSizes: string[];
  orderLines: OrderLine[];
  setOrderLines: (lines: OrderLine[]) => void;
  totalOrderQuantity: number;
  sizePriceLoading: boolean;
  sizePriceCount: number;
  processBasedUnitPrice: number;
  sizeBasedUnitPrice: number;
  totalCostUnitPrice: number;
  quotationUnitPrice: number;
  suggestedQuotationUnitPrice: number;
  watchedPricingMode: any;
  resolvedOrderUnitPrice: number;
  setPricingModeTouched: (v: boolean) => void;
  orderOrchestration: any;
  orderLearningLoading: boolean;
  orderLearningRecommendation: any;
  deliverySuggestion: any;
  suggestionLoading: boolean;
  generateOrderNo: () => void;
  customFields: FieldConfigItem[];
}

const OrderCreateModal: React.FC<OrderCreateModalProps> = (p) => {
  const {
    visible, onClose, onSubmit, submitLoading, createdOrder, selectedStyle,
    isMobile, form,
    factoryMode, setFactoryMode, factories, departments, users,
    selectedFactoryStat, watchedFactoryId, watchedOrgUnitId,
    schedulingLoading, schedulingPlans, tooltipTheme, categoryOptions,
    selectableColors, selectableSizes, orderLines, setOrderLines, totalOrderQuantity,
    sizePriceLoading, sizePriceCount, processBasedUnitPrice, sizeBasedUnitPrice,
    totalCostUnitPrice, quotationUnitPrice, suggestedQuotationUnitPrice,
    watchedPricingMode, resolvedOrderUnitPrice, setPricingModeTouched,
    orderOrchestration, orderLearningLoading, orderLearningRecommendation,
    deliverySuggestion, suggestionLoading, generateOrderNo, customFields,
  } = p;



  return (
    <Drawer
      open={visible}
      title={selectedStyle ? `下单(${selectedStyle.styleNo})` : '下单'}
      onClose={onClose}
      size="large"
      placement="right"
      styles={{ wrapper: { width: isMobile ? '96vw' : '85%' }, body: { padding: '16px 24px', display: 'flex', flexDirection: 'column', overflow: 'auto' } }}
      footer={
        <div className="u-d-flex u-jc-end u-gap-8">
          <Button onClick={onClose} disabled={submitLoading}>关闭</Button>
          <Button type="primary" onClick={onSubmit} loading={submitLoading} disabled={!!createdOrder}>下单</Button>
        </div>
      }
    >
      {/* D-357 标签排版对齐无资料下单：13px 灰字、行高 20、紧跟输入框 */}
      <style>{`.order-create-form .ant-form-item-label > label { font-size: 13px; color: rgba(0,0,0,0.65); line-height: 20px; height: auto; } .order-create-form .ant-form-item-label { padding-bottom: 4px; } .order-create-form .ant-form-item { margin-bottom: 0; }`}</style>
      <Form form={form} layout="vertical" className="order-create-form" style={{ minWidth: 0, width: '100%' }}>
        <div
          style={isMobile
            ? { display: 'flex', flexDirection: 'column', gap: 16, minWidth: 0, width: '100%', maxWidth: '100%' }
            : { display: 'flex', gap: 20, minWidth: 0, width: '100%', maxWidth: '100%' }}
        >
          <OrderCreateModalSidebar
            isMobile={isMobile}
            form={form}
            selectedStyle={selectedStyle}
            factoryMode={factoryMode}
            setFactoryMode={setFactoryMode}
            factories={factories}
            departments={departments}
            watchedFactoryId={watchedFactoryId}
            watchedOrgUnitId={watchedOrgUnitId}
            selectedFactoryStat={selectedFactoryStat}
            schedulingLoading={schedulingLoading}
            schedulingPlans={schedulingPlans}
            createdOrder={createdOrder}
          />

          <div
            style={{
              minWidth: 0, flex: isMobile ? '1 1 100%' : '1 1 72%', maxWidth: '100%',
              overflow: 'hidden',
              borderLeft: isMobile ? 'none' : '1px solid var(--color-border-light)',
              paddingLeft: isMobile ? 0 : 20,
            }}
          >
            <Row gutter={[16, 12]}>
              <Col xs={24} sm={12}>
                <div className="u-mb-4 u-fw-600">订单号 <span style={{ color: 'var(--color-danger)' }}>*</span></div>
                <Form.Item name="orderNo" rules={[{ required: true, message: '请输入订单号' }]} style={{ marginBottom: 0 }}>
                  <Space.Compact style={{ width: '100%' }}>
                    <Input placeholder="例如:PO20260513143025" />
                    <Button onClick={generateOrderNo}>自动生成</Button>
                  </Space.Compact>
                </Form.Item>
              </Col>
              <Col xs={24} sm={12}>
                <OrderFactorySelector
                  factoryMode={factoryMode}
                  setFactoryMode={setFactoryMode}
                  form={form}
                  departments={departments}
                  factories={factories}
                  selectedFactoryStat={selectedFactoryStat}
                  tooltipTheme={tooltipTheme}
                />
              </Col>
            </Row>
            <Row gutter={[16, 12]}>
              <Col xs={24} sm={8}>
                <InlineField label={<>下单时间 <span style={{ color: 'var(--color-danger)' }}>*</span></>}>
                  <Form.Item name="plannedStartDate" rules={[{ required: true, message: '请选择下单时间' }]} style={{ marginBottom: 0 }}>
                    <UnifiedDatePicker showTime style={{ width: '100%' }} />
                  </Form.Item>
                </InlineField>
              </Col>
              <Col xs={24} sm={8}>
                <InlineField label={<>订单交期 <span style={{ color: 'var(--color-danger)' }}>*</span>{deliverySuggestion && !suggestionLoading && (
                  <Tooltip title={deliverySuggestion.reason}>
                    <Tag
                      color="blue"
                      style={{ marginLeft: 4, cursor: 'pointer' }}
                      onClick={() => {
                        const d = dayjs().add(deliverySuggestion.recommendedDays, 'day').hour(18).minute(0).second(0);
                        form.setFieldValue('plannedEndDate', d);
                      }}
                    >建议</Tag>
                  </Tooltip>
                )}</>}>
                  <Form.Item name="plannedEndDate" rules={[{ required: true, message: '请选择订单交期' }]} style={{ marginBottom: 0 }}>
                    <UnifiedDatePicker showTime style={{ width: '100%' }} />
                  </Form.Item>
                </InlineField>
              </Col>
              <Col xs={24} sm={8}>
                <InlineField label="急单">
                  <Form.Item name="urgencyLevel" initialValue="normal" style={{ marginBottom: 0 }}>
                    <Select
                      placeholder="普通"
                      allowClear
                      options={[
                        { label: ' 急单', value: 'urgent' },
                        { label: '普通', value: 'normal' },
                      ]}
                    />
                  </Form.Item>
                </InlineField>
              </Col>
            </Row>
            <Row gutter={[16, 12]}>
              <Col xs={24} sm={8}>
                <InlineField label="客户">
                  <Form.Item name="company" style={{ marginBottom: 0 }}>
                    <CustomerSelect
                      placeholder="选填"
                      allowClear
                      onChange={(_value: string, option?: { customerId: string; customer: any }) => {
                        if (option?.customerId) {
                          form.setFieldsValue({
                            customerId: option.customerId,
                            customerName: option.customer?.companyName || _value || undefined,
                          });
                        } else {
                          form.setFieldsValue({ customerId: undefined, customerName: undefined });
                        }
                      }}
                    />
                  </Form.Item>
                  <Form.Item name="customerId" hidden><Input /></Form.Item>
                  <Form.Item name="customerName" hidden><Input /></Form.Item>
                </InlineField>
              </Col>
              <Col xs={24} sm={8}>
                <InlineField label="品类">
                  <Form.Item name="productCategory" style={{ marginBottom: 0 }}>
                    <Select placeholder="选填" allowClear showSearch optionFilterProp="label" style={{ width: '100%' }} options={categoryOptions} />
                  </Form.Item>
                </InlineField>
              </Col>
              <Col xs={24} sm={8}>
                <InlineField label="首翻单">
                  <Form.Item name="plateType" style={{ marginBottom: 0 }}>
                    <Select placeholder="不填自动判断" allowClear options={[{ label: '首单', value: 'FIRST' }, { label: '翻单', value: 'REORDER' }]} />
                  </Form.Item>
                </InlineField>
              </Col>
            </Row>
            <Row gutter={[16, 12]}>
              <Col xs={24} sm={8}>
                <InlineField label="下单类型">
                  <Form.Item name="orderBizType" style={{ marginBottom: 0 }}>
                    <Select placeholder="选填" allowClear options={[
                      { label: 'FOB 离岸价', value: 'FOB' },
                      { label: 'ODM 原厂设计', value: 'ODM' },
                      { label: 'OEM 代工生产', value: 'OEM' },
                      { label: 'CMT 来料加工', value: 'CMT' },
                    ]} />
                  </Form.Item>
                </InlineField>
              </Col>
              <Col xs={24} sm={8}>
                <InlineField label="纸样师">
                  <Form.Item name="patternMaker" style={{ marginBottom: 0 }}>
                    <Select placeholder="选填" allowClear showSearch optionFilterProp="label"
                      options={users.filter(u => u.name || u.username).map(u => ({ value: u.name || u.username, label: u.name || u.username }))} />
                  </Form.Item>
                </InlineField>
              </Col>
              <Col xs={24} sm={8}>
                <InlineField label="跟单员">
                  <Form.Item name="merchandiser" style={{ marginBottom: 0 }}>
                    <Select placeholder="选填" allowClear showSearch optionFilterProp="label"
                      onChange={(name?: string) => {
                        const matched = users.find(u => (u.name || u.username) === name);
                        form.setFieldValue('merchandiserId', matched?.id ?? null);
                      }}
                      options={users.filter(u => u.name || u.username).map(u => ({ value: u.name || u.username, label: u.name || u.username }))} />
                  </Form.Item>
                  <Form.Item name="merchandiserId" hidden><Input /></Form.Item>
                </InlineField>
              </Col>
            </Row>

            <div className="u-mb-12">
              <div className="u-mb-8"><span className="u-fw-600"> 下单数量</span></div>
              <MultiColorOrderEditor
                styleId={selectedStyle?.id ?? null}
                styleNo={selectedStyle?.styleNo ?? null}
                availableColors={selectableColors}
                availableSizes={selectableSizes}
                orderLines={orderLines}
                totalQuantity={totalOrderQuantity}
                isMobile={isMobile}
                onChange={setOrderLines}
              />
            </div>

            <OrderPricingMaterialPanel
              sizePriceLoading={sizePriceLoading}
              sizePriceCount={sizePriceCount}
              processBasedUnitPrice={processBasedUnitPrice}
              sizeBasedUnitPrice={sizeBasedUnitPrice}
              totalCostUnitPrice={totalCostUnitPrice}
              quotationUnitPrice={quotationUnitPrice}
              suggestedQuotationUnitPrice={suggestedQuotationUnitPrice}
              factoryMode={factoryMode}
              watchedPricingMode={watchedPricingMode}
              resolvedOrderUnitPrice={resolvedOrderUnitPrice}
              onPricingModeChange={() => setPricingModeTouched(true)}
              orchestration={orderOrchestration}
            />

            <OrderLearningInsightCard
              loading={orderLearningLoading}
              data={orderLearningRecommendation}
            />

            {customFields.length > 0 && (
              <div className="u-mt-16" style={{ paddingTop: 16, borderTop: '1px solid var(--color-border-light)' }}>
                <div className="u-fw-600 u-mb-12 u-fs-14">扩展字段</div>
                <ExtFieldsSection fields={customFields} />
              </div>
            )}
          </div>
        </div>

      </Form>
    </Drawer>
  );
};

export default OrderCreateModal;
