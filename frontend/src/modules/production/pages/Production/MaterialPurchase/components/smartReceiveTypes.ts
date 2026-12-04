export interface MaterialItem {
  purchaseId: string;
  materialCode: string;
  materialName: string;
  materialType: string;
  color: string;
  size: string;
  requiredQty: number;
  availableStock: number;
  /** D-923：已采购在途（已下单未到货）数量 */
  inTransitQty?: number;
  /** D-926：在途最早预计到货日（yyyy-MM-dd），空串表示没有预计日期 */
  inTransitEta?: string;
  /** D-926：已提交仓库、待确认出库的数量（占用可领量，但不锁死采购单） */
  pendingOutboundQty?: number;
  /** D-926：剩余可领 = 采购量 − 已出库 − 已提交待确认 */
  remainingPickupQty?: number;
  /** D-923：净缺口 = 需求 − 可用库存 − 在途 */
  netShortageQty?: number;
  canPickQty: number;
  needPurchaseQty: number;
  unit: string;
  purchaseStatus: string;
  arrivedQuantity: number;
  userPickQty?: number;
}

export interface PickingRecord {
  pickingId: string;
  pickingNo: string;
  status: string;
  pickerName: string;
  pickTime: string;
  remark: string;
  items: Array<{
    materialCode: string;
    materialName: string;
    quantity: number;
    unit: string;
    color?: string;
  }>;
}

export interface SmartReceiveModalProps {
  open: boolean;
  orderNo: string;
  onCancel: () => void;
  onSuccess: () => void;
  isSupervisorOrAbove: boolean;
  userId?: string;
  userName?: string;
}
