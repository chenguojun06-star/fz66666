import { App, Form } from 'antd';
import type { FormInstance } from 'antd/es/form';
import { useCallback, useEffect, useState } from 'react';
import { useNavigate } from 'react-router-dom';
import { StyleBom, TemplateLibrary } from '@/types/style';
import api from '@/utils/api';
import { isSupervisorOrAboveUser, useUser } from '@/utils/AuthContext';
import useStyleBomActions from './useStyleBomActions';
import { useBomColumns } from './useBomColumns';
import useStyleBomData from './useStyleBomData';
import useStyleBomEditing from './useStyleBomEditing';
import useStyleBomMaterials, { type StyleBomMaterialTab } from './useStyleBomMaterials';
import useStyleBomMutations from './useStyleBomMutations';
import useBomMaterialFill from './useBomMaterialFill';
import useBomCompletionHandlers from './useBomCompletionHandlers';
import type { BomRecognizedItem } from './bomTypes';
import {
  buildSizeSpecMap as buildSizeSpecMapHelper,
  buildSizeUsageMap as buildSizeUsageMapHelper,
  calcTotalPrice as calcTotalPriceHelper,
  extractSpecLength as extractSpecLengthHelper,
  isTempId as isTempIdHelper,
  normalizeUniqueValues as normalizeUniqueValuesHelper,
  parseNumberMap as parseNumberMapHelper,
  resolvePatternUnit as resolvePatternUnitHelper,
  sortBomRows as sortBomRowsHelper,
} from '../styleBom/helpers';

export interface UseStyleBomTabDataOptions {
  styleId: string | number;
  readOnly?: boolean;
  onCartAdded?: () => void;
  onApplyPickup?: (record: StyleBom) => void;
  sizeColorConfig?: {
    sizes?: string[];
    colors?: string[];
    matrixRows?: Array<{ color: string; quantities: number[]; imageUrl?: string }>;
  };
}

/** 兼容旧引用路径：类型已移至 ./bomTypes（避免 hooks 循环依赖） */
export type { BomRecognizedItem } from './bomTypes';

export interface UseStyleBomTabDataResult {
  // 派生
  activeSizes: string[];
  activeColors: string[];
  locked: boolean;
  isSupervisorOrAbove: boolean;
  // state
  editingKey: string;
  tableEditable: boolean;
  bomTemplateId: string | undefined;
  checkingStock: boolean;
  // form
  form: FormInstance;
  // data
  data: StyleBom[];
  loading: boolean;
  bomTemplates: TemplateLibrary[];
  templateLoading: boolean;
  // material modal
  materialCreateForm: FormInstance;
  materialModalOpen: boolean;
  materialTab: StyleBomMaterialTab;
  materialKeyword: string;
  materialLoading: boolean;
  materialList: Record<string, unknown>[];
  materialTotal: number;
  materialPage: number;
  materialPageSize: number;
  // setters
  setMaterialModalOpen: (open: boolean) => void;
  setMaterialTab: (tab: StyleBomMaterialTab) => void;
  setMaterialKeyword: (keyword: string) => void;
  setBomTemplateId: (id: string | undefined) => void;
  // data fetchers
  fetchBom: () => Promise<StyleBom[]>;
  fetchBomTemplates: (sourceStyleNo?: string) => Promise<void>;
  fetchMaterials: (page: number, keyword?: string, pageSizeOverride?: number) => Promise<void>;
  // material handlers
  handleMaterialPageChange: (page: number, pageSize: number) => void;
  handleUseMaterial: (record: Record<string, unknown>) => Promise<void>;
  handleCreateMaterial: (values: Record<string, unknown>) => Promise<void>;
  // editing
  enterTableEdit: (rows?: StyleBom[]) => void;
  exitTableEdit: () => Promise<void>;
  saveAll: () => Promise<void>;
  handleAddRows: (count?: number) => void;
  // mutations
  applyBomTemplate: (mode: unknown) => Promise<void>;
  appendCopiedBomRows: (rows: StyleBom[]) => Promise<void>;
  // actions
  handleGeneratePurchase: () => Promise<void> | void;
  /** D-360 缺料分析弹窗内的「生成全部」（免二次确认，保留重新生成警示） */
  generatePurchaseConfirmed: () => Promise<void> | void;
  /** D-360 缺料分析弹窗内的「仅缺料加入采购车」 */
  handleAddShortageToCart: (shortageRows: any[]) => Promise<void>;
  handleCheckStock: () => Promise<void> | void;
  // 样衣采购生成状态（已生成→按钮变"重新生成"，防止重复生成）
  purchaseStatus: import('./useStyleBomActions').SamplePurchaseStatus;
  fetchPurchaseStatus: () => Promise<void>;
  buildPickupRecord: (record: StyleBom) => import('@/components/common/MaterialPickupModal').MaterialPickupRecord;
  handleDelete: (id: string | number) => Promise<void>;
  handleAddToPurchaseCart: () => Promise<void> | void;
  handleAddCartWithCallback: () => Promise<void>;
  /** 当前款号（生成采购弹窗标题用） */
  currentStyleNo: string;
  handleBomRecognized: (items: BomRecognizedItem[]) => void;
  // columns
  columns: ReturnType<typeof useBomColumns>;
  // 状态控制栏完成前回调
  onBeforeComplete: () => Promise<boolean>;
}

export const useStyleBomTabData = ({
  styleId,
  readOnly,
  onCartAdded,
  onApplyPickup,
  sizeColorConfig,
}: UseStyleBomTabDataOptions): UseStyleBomTabDataResult => {
  const { user } = useUser();
  const { message } = App.useApp();
  const navigate = useNavigate();
  const [editingKey, setEditingKey] = useState('');
  const [tableEditable, setTableEditable] = useState(false);
  const [form] = Form.useForm();
  const [bomTemplateId, setBomTemplateId] = useState<string | undefined>(undefined);
  const [checkingStock, setCheckingStock] = useState(false);

  const activeSizes = normalizeUniqueValuesHelper(sizeColorConfig?.sizes);
  const activeColors = normalizeUniqueValuesHelper(sizeColorConfig?.colors);

  const parseNumberMap = useCallback((value?: string) => parseNumberMapHelper(value), []);
  const extractSpecLength = useCallback((value?: string) => extractSpecLengthHelper(value), []);
  const buildSizeUsageMap = useCallback(
    (usageAmount: number, existing?: string) => buildSizeUsageMapHelper(activeSizes, usageAmount, existing),
    [activeSizes]
  );
  const buildSizeSpecMap = useCallback(
    (specification?: string, existing?: string) => buildSizeSpecMapHelper(activeSizes, extractSpecLength, specification, existing),
    [activeSizes, extractSpecLength]
  );

  const locked = Boolean(readOnly);
  const isSupervisorOrAbove = isSupervisorOrAboveUser(user);

  const {
    data,
    setData,
    loading,
    setLoading,
    bomTemplates,
    templateLoading,
    currentStyleNo,
    fetchBom,
    fetchBomTemplates,
    fetchCurrentStyleNo,
  } = useStyleBomData({
    styleId,
    form,
    sortBomRows: sortBomRowsHelper,
    onAfterFetchBom: () => {
      setEditingKey('');
    },
  });

  const { fillRowFromMaterial } = useBomMaterialFill({
    form,
    setData,
    message,
    buildSizeSpecMap,
  });

  const {
    materialCreateForm,
    materialModalOpen,
    setMaterialModalOpen,
    materialTab,
    setMaterialTab,
    materialLoading,
    materialList,
    materialTotal,
    materialPage,
    materialPageSize,
    materialKeyword,
    setMaterialKeyword,
    setMaterialTargetRowId,
    fetchMaterials,
    handleMaterialPageChange,
    handleUseMaterial,
    handleCreateMaterial,
  } = useStyleBomMaterials({
    currentStyleNo,
    fillRowFromMaterial,
  });

  useEffect(() => {
    fetchBom();
    fetchCurrentStyleNo();
  // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [styleId]);

  useEffect(() => {
    fetchBomTemplates('');
  // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);

  useEffect(() => {
    if (!locked) return;
    if (editingKey) setEditingKey('');
    if (tableEditable) setTableEditable(false);
  }, [editingKey, locked, tableEditable]);

  const {
    isEditing,
    rowName,
    enterTableEdit,
    exitTableEdit,
    edit,
    cancel,
    handleAddRows,
  } = useStyleBomEditing({
    locked,
    styleId,
    editingKey,
    data,
    form,
    activeSizes,
    activeColors,
    setData,
    setEditingKey,
    setTableEditable,
    fetchBom,
    sortBomRows: sortBomRowsHelper,
    parseNumberMap,
    buildSizeUsageMap,
    buildSizeSpecMap,
    isTempId: isTempIdHelper,
  });

  const {
    save,
    saveAll,
    applyBomTemplate,
  } = useStyleBomMutations({
    locked,
    styleId,
    data,
    bomTemplateId,
    form,
    activeSizes,
    setLoading,
    setEditingKey,
    setTableEditable,
    setBomTemplateId,
    fetchBom,
    enterTableEdit,
    rowName,
    parseNumberMap,
    extractSpecLength,
    calcTotalPrice: calcTotalPriceHelper,
    resolvePatternUnit: resolvePatternUnitHelper,
    isTempId: isTempIdHelper,
  });

  const {
    handleGeneratePurchase,
    generatePurchaseConfirmed,
    handleCheckStock,
    buildPickupRecord,
    handleDelete,
    handleAddToPurchaseCart,
    handleAddShortageToCart,
    purchaseStatus,
    fetchPurchaseStatus,
  } = useStyleBomActions({
    locked,
    styleId,
    currentStyleNo,
    data,
    tableEditable,
    user,
    form,
    setLoading,
    setCheckingStock,
    setData,
    fetchBom,
    isTempId: isTempIdHelper,
    sortBomRows: sortBomRowsHelper,
  });

  const {
    handleAddCartWithCallback,
    handleBomRecognized,
    onBeforeComplete,
  } = useBomCompletionHandlers({
    form,
    setData,
    message,
    data,
    styleId,
    tableEditable,
    handleAddToPurchaseCart,
    onCartAdded,
  });

  // D-336 拷贝其他款物料：把勾选的源 BOM 行按当前款尺码重算用量后逐行落库
  const appendCopiedBomRows = useCallback(async (rows: StyleBom[]) => {
    if (locked) {
      message.error('已完成，无法操作');
      return;
    }
    if (!rows?.length) {
      message.warning('请先勾选要拷贝的物料');
      return;
    }
    const sid = Number(styleId);
    if (!Number.isFinite(sid) || sid <= 0) {
      message.error('styleId不合法');
      return;
    }

    setLoading(true);
    try {
      for (const row of rows) {
        const {
          id: _id, tenantId: _tenantId, createTime: _createTime, updateTime: _updateTime,
          createBy: _createBy, updateBy: _updateBy, ...payload
        } = row as Record<string, any>;
        payload.styleId = sid;
        // 源款尺码可能与本款不同：用量按本款尺码表重算，规格截长同样重算
        const usage = Number(payload.usageAmount ?? 0) || 0;
        payload.usageAmount = usage;
        payload.sizeUsageMap = buildSizeUsageMap(usage);
        payload.patternSizeUsageMap = payload.sizeUsageMap;
        payload.sizeSpecMap = buildSizeSpecMap(payload.specification);
        payload.totalPrice = calcTotalPriceHelper(payload as StyleBom);
        const res = await api.post('/style/bom', payload) as Record<string, unknown>;
        if (res.code !== 200) {
          message.error(String(res.message || '拷贝失败'));
          return;
        }
      }
      message.success(`已拷贝 ${rows.length} 项物料，可编辑调整后保存`);
      const next = await fetchBom();
      if (Array.isArray(next) && next.length) {
        enterTableEdit(next);
      }
    } catch (error: unknown) {
      message.error(error instanceof Error ? error.message : '拷贝失败');
    } finally {
      setLoading(false);
    }
  }, [buildSizeSpecMap, buildSizeUsageMap, enterTableEdit, fetchBom, locked, message, setLoading, styleId]);

  // D-922：库存不足时跳到该款式的样衣采购节点（/production/material/:styleNo）
  const handleGoSamplePurchase = useCallback(() => {
    const no = String(currentStyleNo || '').trim();
    if (!no) {
      message.warning('缺少款号，无法跳转采购');
      return;
    }
    navigate(`/production/material/${encodeURIComponent(no)}`);
  }, [currentStyleNo, message, navigate]);

  // 列定义
  const columns = useBomColumns({
    locked,
    tableEditable,
    editingKey,
    data,
    form,
    isEditing,
    rowName,
    save,
    cancel,
    edit,
    handleDelete,
    isTempId: isTempIdHelper,
    fetchMaterials,
    materialCreateForm,
    calcTotalPrice: calcTotalPriceHelper,
    isSupervisorOrAbove,
    setMaterialKeyword,
    setMaterialModalOpen,
    setMaterialTab,
    setMaterialTargetRowId,
    onApplyPickup: onApplyPickup,
    onGoPurchase: handleGoSamplePurchase,
    activeSizes,
  });

  return {
    activeSizes,
    activeColors,
    locked,
    isSupervisorOrAbove,
    editingKey,
    tableEditable,
    currentStyleNo,
    bomTemplateId,
    checkingStock,
    form,
    data,
    loading,
    bomTemplates,
    templateLoading,
    materialCreateForm,
    materialModalOpen,
    materialTab,
    materialKeyword,
    materialLoading,
    materialList,
    materialTotal,
    materialPage,
    materialPageSize,
    setMaterialModalOpen,
    setMaterialTab,
    setMaterialKeyword,
    setBomTemplateId,
    fetchBom,
    fetchBomTemplates,
    fetchMaterials,
    handleMaterialPageChange,
    handleUseMaterial,
    handleCreateMaterial,
    enterTableEdit,
    exitTableEdit,
    saveAll,
    handleAddRows,
    applyBomTemplate,
    handleGeneratePurchase,
    generatePurchaseConfirmed,
    handleCheckStock,
    buildPickupRecord,
    handleDelete,
    handleAddToPurchaseCart,
    handleAddShortageToCart,
    handleAddCartWithCallback,
    handleBomRecognized,
    purchaseStatus,
    fetchPurchaseStatus,
    columns,
    onBeforeComplete,
    appendCopiedBomRows,
  };
};

export default useStyleBomTabData;
