import { productionScanApi, materialPurchaseApi, processParentMappingApi } from '@/services/production/productionApi';
import type { ProductionOrder, ScanRecord } from '@/types/production';
import type { ProgressNode } from '../types';
import { getRecordStageName, stageNameMatches, getDynamicParentMapping, setDynamicParentMapping } from '../utils';
import { useProductionBoardStore } from '@/stores/productionBoardStore';

/**
 * boardStats 缓存 TTL：2 分钟后自动过期重新拉取。
 * 解决悬停卡/进度球在工厂扫码后数据不自动更新的问题。
 */
const BOARD_STATS_TTL_MS = 30 * 1000;

/** 模块级时间戳缓存（不放 store 内，避免触发无关 re-render） */
const fetchTimestamps = new Map<string, number>();

/** 正在静默刷新（TTL 过期后台重拉）的订单 ID，防并发用，不触发 loading 重渲染 */
const silentRefreshInProgress = new Set<string>();

/** 清空时间戳缓存 — 在调用 clearAllBoardCache() 时同步调用 */
export const clearBoardStatsTimestamps = () => fetchTimestamps.clear();

export const invalidateBoardStatsTimestamp = (orderId: string) => {
  const oid = String(orderId || '').trim();
  if (oid) fetchTimestamps.delete(oid);
};

interface EnsureBoardStatsArgs {
  order: ProductionOrder;
  nodes: ProgressNode[];
  /** 每个父节点下期望的子工序数量，用于正确平均计算（如 { "尾部": 3, "车缝": 1 }） */
  childProcessCountByNode?: Record<string, number>;
  boardStatsByOrder: Record<string, Record<string, number> | null>;
  boardStatsLoadingByOrder: Record<string, boolean>;
  mergeBoardStatsForOrder: (orderId: string, stats: Record<string, number> | null) => void;
  mergeBoardTimesForOrder?: (orderId: string, times: Record<string, string>) => void;
  setBoardLoadingForOrder: (orderId: string, loading: boolean) => void;
  /** 可选：按 processName 聚合子工序粒度数据 */
  mergeProcessDataForOrder?: (
    orderId: string,
    stats: Record<string, number>,
    groups: Record<string, string[]>,
    times: Record<string, string>,
    workerCounts: Record<string, number>,
    workerNames: Record<string, string[]>,
  ) => void;
}

const loadAllOrderScans = async (orderId: string): Promise<ScanRecord[]> => {
  const pageSize = 500;
  const maxPages = 50;
  const all: ScanRecord[] = [];
  let page = 1;

  while (page <= maxPages) {
    // service 已解包：兼容分页对象 / 裸数组
    const res = await productionScanApi.listByOrderId(orderId, { page, pageSize });
    const pageRecords = (res as { records?: ScanRecord[] } | null)?.records;
    const records: ScanRecord[] = Array.isArray(pageRecords) ? pageRecords : (Array.isArray(res) ? res as ScanRecord[] : []);

    if (!records.length) break;
    all.push(...records);

    if (records.length < pageSize) break;
    page += 1;
  }

  return all;
};

/**
 * D-892：匹配扫码记录到节点（同时检查 progressStage 父节点和 processName 子工序名）。
 * 从 ensureBoardStatsForOrder 内部提取为模块级导出，供节点扫码时间线弹窗复用，保证口径一致。
 */
export const recordMatchesNode = (node: ProgressNode, r: Record<string, unknown>) => {
  const nName = String(node?.name || '').trim();
  const rStageName = getRecordStageName(r);
  const rProcessName = String(r?.processName || '').trim();
  const nodeParent = String(node?.progressStage || '').trim();

  if (nodeParent && nodeParent !== nName && rProcessName) {
    return rProcessName === nName;
  }

  if (nodeParent && nodeParent !== nName && !rProcessName) {
    if (stageNameMatches(nName, rStageName)) return true;
    return false;
  }

  if (stageNameMatches(nName, rStageName)) return true;
  if (rProcessName && rProcessName === nName) return true;
  if (nodeParent && stageNameMatches(nodeParent, rStageName)) {
    if (stageNameMatches(nName, rProcessName) || rProcessName === nName) return true;
  }
  return false;
};

/** 拉取订单全部有效扫码记录（success + qty>0 + 非 orchestration），供看板聚合与时间线弹窗复用 */
export const loadValidOrderScans = async (orderId: string): Promise<ScanRecord[]> => {
  const records = await loadAllOrderScans(orderId);
  return records
    .filter((r) => String(r?.scanResult || '').trim() === 'success')
    .filter((r) => (Number(r?.quantity) || 0) > 0)
    .filter((r) => String(r?.scanType || '').trim() !== 'orchestration');
};

export const ensureBoardStatsForOrder = async ({
  order,
  nodes,
  childProcessCountByNode,
  boardStatsByOrder,
  boardStatsLoadingByOrder,
  mergeBoardStatsForOrder,
  mergeBoardTimesForOrder,
  setBoardLoadingForOrder,
  mergeProcessDataForOrder,
}: EnsureBoardStatsArgs) => {
  const oid = String(order?.id || '').trim();
  if (!oid) return;

  // ── 懒加载动态映射（全局只请求一次） ──
  if (!getDynamicParentMapping()) {
    try {
      // service 已解包：直接是映射对象
      const data = await processParentMappingApi.list();
      if (data && typeof data === 'object') {
        setDynamicParentMapping(data);
      }
    } catch { /* 加载失败不影响功能，静态匹配仍然生效 */ }
  }

  const existing = boardStatsByOrder[oid];
  // null = 已请求但 API 失败；有数据且含全部节点 = 缓存命中
  //  TTL 检查：超过 2 分钟的缓存视为过期，允许重新拉取（解决数据不动态更新）
  const fetchTs = fetchTimestamps.get(oid) ?? 0;
  const isExpired = Date.now() - fetchTs >= BOARD_STATS_TTL_MS;
  if (existing === null && !isExpired) return;
  if (existing && !isExpired && nodes.every((n) => {
    const name = String(n?.name || '').trim();
    return !name || Object.prototype.hasOwnProperty.call(existing, name);
  })) {
    return;
  }
  //  静默刷新：有真实缓存数据时（TTL 过期）不调用 setBoardLoadingForOrder(true)，
  //   避免进度球/悬停卡因 loading 状态切换而闪烁消失。
  //   仅首次加载（existing=undefined）或 API 失败重试（existing=null）才显示 loading。
  const isSilentRefresh = existing != null; // null/undefined 均视为"无真实数据"
  if (isSilentRefresh) {
    if (silentRefreshInProgress.has(oid)) return;
    silentRefreshInProgress.add(oid);
  } else {
    if (boardStatsLoadingByOrder[oid]) return;
    setBoardLoadingForOrder(oid, true);
  }
  try {
    const valid = await loadValidOrderScans(oid);
    const stats: Record<string, number> = {};
    const hasScanByNode: Record<string, boolean> = {};
    const parentChildMap = new Map<string, string[]>();
    for (const n of nodes || []) {
      const parent = String(n?.progressStage || '').trim();
      const childName = String(n?.name || '').trim();
      if (parent && childName && parent !== childName) {
        if (!parentChildMap.has(parent)) parentChildMap.set(parent, []);
        parentChildMap.get(parent)!.push(childName);
      }
    }
    const childDoneByProcess = new Map<string, Map<string, number>>();
    for (const n of nodes || []) {
      const nodeName = String(n?.name || '').trim();
      if (!nodeName) continue;
      const nodeParent = String(n?.progressStage || '').trim();
      const isSubProcess = nodeParent && nodeParent !== nodeName;
      const matchingRecords = valid.filter((r) => recordMatchesNode(n as ProgressNode, r));
      const byProcess = new Map<string, typeof matchingRecords>();
      for (const r of matchingRecords) {
        const procName = String(r?.processName || '').trim() || '__self__';
        if (!byProcess.has(procName)) byProcess.set(procName, []);
        byProcess.get(procName)!.push(r);
      }
      let nodeDone = 0;
      for (const [, procRecords] of byProcess) {
        const maxByBundle = new Map<string, number>();
        let procNonBundleSum = 0;
        for (const r of procRecords) {
          const bundleId = String(r?.cuttingBundleId || '').trim();
          const qty = Number(r?.quantity) || 0;
          if (bundleId) {
            const prev = maxByBundle.get(bundleId) ?? 0;
            if (qty > prev) maxByBundle.set(bundleId, qty);
          } else {
            procNonBundleSum += qty;
          }
        }
        let procDone = procNonBundleSum;
        maxByBundle.forEach((q) => { procDone += q; });
        if (isSubProcess) {
          nodeDone = procDone;
          if (!childDoneByProcess.has(nodeParent)) childDoneByProcess.set(nodeParent, new Map());
          childDoneByProcess.get(nodeParent)!.set(nodeName, procDone);
        } else {
          nodeDone += procDone;
        }
      }
      if (!isSubProcess) {
        const expectedCount = childProcessCountByNode?.[nodeName]
          || Math.max(1, byProcess.size);
        if (expectedCount > 1) {
          nodeDone = Math.round(nodeDone / expectedCount);
        }
      }
      stats[nodeName] = nodeDone;
      hasScanByNode[nodeName] = matchingRecords.length > 0;
    }
    for (const [parentName, children] of parentChildMap) {
      if (stats[parentName] !== undefined) continue;
      const childDones = childDoneByProcess.get(parentName);
      if (!childDones || childDones.size === 0) {
        stats[parentName] = 0;
        continue;
      }
      let parentDone = 0;
      const allChildren = children.filter(c => childDones.has(c));
      if (allChildren.length === children.length) {
        for (const childName of allChildren) {
          const done = childDones.get(childName) || 0;
          parentDone = parentDone === 0 ? done : Math.min(parentDone, done);
        }
      } else {
        parentDone = 0;
      }
      stats[parentName] = parentDone;
      hasScanByNode[parentName] = childDones.size > 0;
    }

    // === 采购节点：从采购模块获取真实到货数据 ===
    // 宽松匹配：精确名称 + 含「采购/物料/备料/辅料/面料」关键词（覆盖自定义节点名）
    const PROCUREMENT_NODE_NAMES = new Set(['采购', '物料', '备料']);
    const isProcureNodeName = (name: string) =>
      PROCUREMENT_NODE_NAMES.has(name)
      || /采购|物料|备料|辅料|面料/.test(name);
    const hasProcureNode = (nodes || []).some((n) => isProcureNodeName(String(n?.name || '').trim()));
    let procureArrived = 0;
    let procureArrivalTime = '';
    const orderNo = String((order as any)?.orderNo || '').trim();
    //  无论模板是否配了采购节点，只要有 orderNo 就查采购接口
    // 这样即使模板用不同名称（如"面料到货"）或根本没配采购节点，也能拿到到货时间
    if (orderNo) {
      try {
        const purchaseRes = await materialPurchaseApi.listByOrderNo(orderNo);
        // service 已解包：直接是分页对象 { records, total }（兼容旧信封）
        const rawPurchaseRecords = (purchaseRes as any)?.records ?? (purchaseRes as any)?.data?.records;
        const purchaseRecords: unknown[] = Array.isArray(rawPurchaseRecords) ? rawPurchaseRecords : [];
        for (const pr of purchaseRecords) {
          procureArrived += Number((pr as any)?.arrivedQuantity) || 0;
          // actualArrivalDate 全部到货时写入；部分到货时用 receivedTime（领取时间）兑雅
          const at = String((pr as any)?.actualArrivalDate || (pr as any)?.receivedTime || '').trim();
          if (at && (!procureArrivalTime || at > procureArrivalTime)) procureArrivalTime = at;
        }
      } catch { /* 采购接口失败，保持扫码数据不变 */ }
    }
    // 将采购到货数写入 stats（扫码记录有数据优先，宽松匹配节点名）
    for (const n of nodes || []) {
      const nodeName = String(n?.name || '').trim();
      if (!isProcureNodeName(nodeName)) continue;
      if (!hasScanByNode[nodeName] && procureArrived > 0) {
        stats[nodeName] = procureArrived;
      }
    }
    //  模板无采购节点但有到货数据 → 写入哨兵键，供悬停卡/弹窗消费
    if (!hasProcureNode && procureArrived > 0) {
      stats['__procurement__'] = procureArrived;
    }

    mergeBoardStatsForOrder(oid, stats);
    fetchTimestamps.set(oid, Date.now()); // 记录拉取时间戳，用于 TTL 过期判断

    // 计算每个工序节点的最后完成时间（用于进度球下方显示）
    if (mergeBoardTimesForOrder) {
      const timeStats: Record<string, string> = {};
      // D-892：同步聚合每个节点的首次扫码时间（= 节点开始时间），
      // 修复「节点卡片没有开始时间 → 未完成节点算不出已耗时/超期」的问题
      const startStats: Record<string, string> = {};
      for (const n of nodes || []) {
        const nodeName = String(n?.name || '').trim();
        if (!nodeName) continue;
        const matchingRecords = valid.filter((r) => recordMatchesNode(n as ProgressNode, r));
        // 找到最大的 scanTime（即最后一次扫码时间 = 完成时间）
        //  Bug5修复：scanTime 可能为 null（旧数据），兜底读 createTime
        let maxTime = '';
        let minTime = '';
        for (const r of matchingRecords) {
          const t = String(r?.scanTime || r?.createTime || '');
          if (t && (!maxTime || t > maxTime)) maxTime = t;
          if (t && (!minTime || t < minTime)) minTime = t;
        }
        // 采购节点时间：无扫码时用 actualArrivalDate（宽松匹配节点名）
        if (!maxTime && isProcureNodeName(nodeName) && procureArrivalTime) {
          maxTime = procureArrivalTime;
        }
        if (maxTime) timeStats[nodeName] = maxTime;
        if (minTime) startStats[nodeName] = minTime;
      }
      //  模板无采购节点但有到货时间 → 写入哨兵键，供悬停卡/详情弹窗消费
      if (!hasProcureNode && procureArrivalTime) {
        timeStats['__procurement__'] = procureArrivalTime;
      }
      mergeBoardTimesForOrder(oid, timeStats);
      // D-892：开始时间直接写全局 store（4 个调用点统一生效，不逐个透传参数）
      useProductionBoardStore.getState().mergeBoardStartTimesForOrder(oid, startStats);
    }

    // 额外聚合：按 processName 建子工序维度（悬停卡展示真实扫码工序，不依赖节点配置）
    if (mergeProcessDataForOrder) {
      const pStats: Record<string, number> = {};
      const pGroups: Record<string, string[]> = {};  // progressStage → processName[]
      const pTimes: Record<string, string> = {};
      // 每个 processName 对应的操作人 Set（统计 distinct 人数）
      const pWorkerSets: Record<string, Set<string>> = {};
      const pWorkerNameSets: Record<string, Set<string>> = {};
      for (const r of valid) {
        const pName = String(r?.processName || '').trim();
        if (!pName) continue;
        const pStage = String(r?.progressStage || getRecordStageName(r)).trim();
        pStats[pName] = (pStats[pName] || 0) + (Number(r?.quantity) || 0);
        if (pStage) {
          if (!pGroups[pStage]) pGroups[pStage] = [];
          if (!pGroups[pStage].includes(pName)) pGroups[pStage].push(pName);
        }
        const t = String(r?.scanTime || r?.createTime || '').trim();
        if (t && (!pTimes[pName] || t > pTimes[pName])) pTimes[pName] = t;
        // 统计操作人（distinct operatorId，为空时用 operatorName 兜底）
        const opId = String(r?.operatorId || r?.operatorName || '').trim();
        if (opId) {
          if (!pWorkerSets[pName]) pWorkerSets[pName] = new Set();
          pWorkerSets[pName].add(opId);
        }
        const opName = String(r?.operatorName || '').trim();
        if (opName) {
          if (!pWorkerNameSets[pName]) pWorkerNameSets[pName] = new Set();
          pWorkerNameSets[pName].add(opName);
        }
      }
      // Set → 数字
      const pWorkers: Record<string, number> = {};
      for (const [pName, idSet] of Object.entries(pWorkerSets)) {
        pWorkers[pName] = idSet.size;
      }
      // Set → 姓名列表
      const pWorkerNames: Record<string, string[]> = {};
      for (const [pName, nameSet] of Object.entries(pWorkerNameSets)) {
        pWorkerNames[pName] = [...nameSet];
      }
      mergeProcessDataForOrder(oid, pStats, pGroups, pTimes, pWorkers, pWorkerNames);
    }
  } catch {
    if (isSilentRefresh) {
      // 静默刷新失败：保留旧缓存数据，更新时间戳避免立即重试（等下一个 TTL 周期）
      fetchTimestamps.set(oid, Date.now());
    } else {
      // 首次加载或 API 失败重试：写 null 标记，等 TTL 过期后允许重试
      mergeBoardStatsForOrder(oid, null);
      fetchTimestamps.set(oid, Date.now());
    }
  } finally {
    if (isSilentRefresh) {
      silentRefreshInProgress.delete(oid);
    } else {
      setBoardLoadingForOrder(oid, false);
    }
  }
};
