import { productionCuttingApi, productionScanApi } from '@/services/production/productionApi';
import { styleProcessApi } from '@/services/style/styleApi';
import type { CuttingBundle, ProductionOrder, ScanRecord } from '@/types/production';
import type { StyleProcess } from '@/types/style';

interface MessageLike {
  error: (content: string) => void;
}

export const fetchScanHistory = async (args: {
  order: ProductionOrder;
  setScanHistory: (records: ScanRecord[]) => void;
  message: MessageLike;
  options?: { silent?: boolean };
}): Promise<ScanRecord[]> => {
  const { order, setScanHistory, message, options } = args;
  const silent = options?.silent === true;
  if (!order.id) {
    setScanHistory([]);
    return [];
  }
  try {
    // service 已解包：后端返回分页对象 { records, total }（兼容裸数组）；失败会抛错进 catch
    const response = await productionScanApi.listByOrderId(String(order.id), { page: 1, pageSize: 1000 });
    const pageRecords = (response as { records?: unknown[] } | null)?.records;
    const records = (Array.isArray(pageRecords) ? pageRecords : Array.isArray(response) ? response : []) as ScanRecord[];
    setScanHistory(records);
    return records;
  } catch {
    if (!silent) {
      message.error('获取扫码记录失败');
    }
  }
  return [];
};

export const fetchCuttingBundles = async (args: {
  order: ProductionOrder;
  setCuttingBundles: (records: CuttingBundle[]) => void;
  setCuttingBundlesLoading: (loading: boolean) => void;
  message: MessageLike;
}): Promise<CuttingBundle[]> => {
  const { order, setCuttingBundles, setCuttingBundlesLoading, message } = args;
  const orderNo = String(order?.orderNo || '').trim();
  const orderId = String(order?.id || '').trim();
  if (!orderNo && !orderId) {
    setCuttingBundles([]);
    return [];
  }
  setCuttingBundlesLoading(true);
  try {
    // service 已解包：直接返回 { records, total }（兼容裸数组）；失败会抛错进 catch
    const res = await productionCuttingApi.list({
      page: 1,
      pageSize: 500,
      productionOrderId: orderId || undefined,
      productionOrderNo: orderNo || undefined,
    });
    const data = res as unknown as { records?: unknown[]; list?: unknown[] } | unknown[] | null;
    const records = (Array.isArray(data)
      ? data
      : Array.isArray(data?.records)
        ? data.records
        : Array.isArray(data?.list)
          ? data.list
          : []) as CuttingBundle[];
    records.sort((a, b) => (Number(a?.bundleNo) || 0) - (Number(b?.bundleNo) || 0));
    setCuttingBundles(records);
    return records;
  } catch (e: unknown) {
    message.error(e instanceof Error ? e.message : '获取扎号列表失败');
  } finally {
    setCuttingBundlesLoading(false);
  }
  setCuttingBundles([]);
  return [];
};

export const fetchPricingProcesses = async (args: {
  order: ProductionOrder;
  setPricingProcesses: (records: StyleProcess[]) => void;
  setPricingProcessLoading: (loading: boolean) => void;
}): Promise<StyleProcess[]> => {
  const { order, setPricingProcesses, setPricingProcessLoading } = args;
  const styleId = String((order as any)?.styleId || '').trim();
  if (!styleId) {
    setPricingProcesses([]);
    return [];
  }
  setPricingProcessLoading(true);
  try {
    const list = await styleProcessApi.listByStyleId(styleId);
    setPricingProcesses(list);
    return list;
  } catch {
    setPricingProcesses([]);
    return [];
  } finally {
    setPricingProcessLoading(false);
  }
};
