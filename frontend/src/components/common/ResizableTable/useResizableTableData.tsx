import React, { useRef, useState, useCallback } from 'react';
import type { TableProps } from 'antd';
import { Empty, Button, Space } from 'antd';
import { PlusOutlined } from '@ant-design/icons';
import {
  useSensor,
  useSensors,
  PointerSensor,
  KeyboardSensor,
  type DragEndEvent,
} from '@dnd-kit/core';
import { arrayMove } from '@dnd-kit/sortable';
import { buildPageSizeStorageKey } from '@/utils/pageSizeStore';
import {
  hashString,
  buildColumnsSignature,
  readArrayStorage,
  writeArrayStorage,
  uniqueStrings,
} from './utils';
import {
  buildMergedPagination,
  prepareColumns,
  reorderColumnsByOrder,
  applyColumnIdTransforms,
} from './resizableTableHelpers';
import SortableHeaderCell from './SortableHeaderCell';

interface UseResizableTableDataParams<T> {
  columns: TableProps<T>['columns'];
  components: TableProps<T>['components'];
  scroll: TableProps<T>['scroll'];
  tableLayout: TableProps<T>['tableLayout'];
  pagination: TableProps<T>['pagination'];
  storageKeyProp?: string;
  allowFixedColumns: boolean;
  reorderableColumns: boolean;
  stickyFooterProp?: boolean;
  stickyHeaderProp?: boolean | { offsetHeader?: number };
  showIndex: boolean;
  responsiveSize: boolean;
  className?: string;
  sizeProp?: 'small' | 'middle' | 'large';
  rowKey?: TableProps<T>['rowKey'];
  emptyDescription?: string;
  emptyActionText?: string;
  onEmptyAction?: () => void;
  emptySecondaryActionText?: string;
  onEmptySecondaryAction?: () => void;
  localeProp?: Record<string, any>;
  /** 关闭 U-1 填充模式：不注入 scroll.y，表格按内容自然撑开、无内部上下滚动 */
  disableFillScrollY?: boolean;
}

export const useResizableTableData = <T extends object>(params: UseResizableTableDataParams<T>) => {
  const {
    columns,
    components,
    scroll,
    pagination: paginationProp,
    storageKeyProp,
    allowFixedColumns,
    reorderableColumns,
    stickyFooterProp,
    stickyHeaderProp,
    showIndex,
    responsiveSize,
    className,
    sizeProp,
    rowKey,
    emptyDescription,
    emptyActionText,
    onEmptyAction,
    emptySecondaryActionText,
    onEmptySecondaryAction,
    localeProp,
    disableFillScrollY = false,
  } = params;

  const hasEmptyAction = Boolean(emptyActionText && onEmptyAction);
  const hasEmptySecondaryAction = Boolean(emptySecondaryActionText && onEmptySecondaryAction);

  const mergedLocale = React.useMemo(() => {
    if (!hasEmptyAction && !hasEmptySecondaryAction && !emptyDescription) {
      return localeProp;
    }
    const emptyNode = (
      <Empty
        description={emptyDescription || '暂无数据'}
        style={{ padding: '48px 0' }}
      >
        {(hasEmptyAction || hasEmptySecondaryAction) && (
          <Space>
            {hasEmptySecondaryAction && (
              <Button onClick={onEmptySecondaryAction}>
                {emptySecondaryActionText}
              </Button>
            )}
            {hasEmptyAction && (
              <Button type="primary" icon={<PlusOutlined />} onClick={onEmptyAction}>
                {emptyActionText}
              </Button>
            )}
          </Space>
        )}
      </Empty>
    );
    return {
      ...localeProp,
      emptyText: emptyNode,
    };
  }, [localeProp, emptyDescription, emptyActionText, onEmptyAction, emptySecondaryActionText, onEmptySecondaryAction, hasEmptyAction, hasEmptySecondaryAction]);

  const shellRef = useRef<HTMLDivElement>(null);
  const [isScrollable, setIsScrollable] = useState(false);
  const lastScrollableRef = useRef<boolean>(false);
  const scrollRafRef = useRef<number | null>(null);

  const checkScrollable = useCallback(() => {
    const shell = shellRef.current;
    if (!shell) return;
    const tableBody = shell.querySelector('.ant-table-body') as HTMLElement | null;
    if (!tableBody) return;
    // 读取布局属性后，延迟 setState 到下一帧，避免 Forced reflow
    const next = tableBody.scrollWidth > tableBody.clientWidth + 2;
    if (lastScrollableRef.current === next) return;
    lastScrollableRef.current = next;
    // 用 microtask 延迟 setState，让浏览器先完成当前帧的布局计算
    Promise.resolve().then(() => setIsScrollable(next));
  }, []);

  const responsiveTableSize = React.useMemo(() => {
    if (!responsiveSize || sizeProp) return sizeProp;
    if (typeof window === 'undefined') return undefined;
    return window.innerWidth < 768 ? 'small' : undefined;
  }, [responsiveSize, sizeProp]);

  const resolvedStorageKey = React.useMemo(() => {
    if (storageKeyProp) return storageKeyProp;
    if (typeof window === 'undefined') return undefined;
    const pathname = window.location?.pathname || 'unknown';
    const rowKeyText = typeof rowKey === 'string' ? rowKey : '';
    const colsSig = hashString(buildColumnsSignature(columns));
    return `resizableTable:${pathname}:${rowKeyText}:${colsSig}`;
  }, [columns, rowKey, storageKeyProp]);

  const stickyFooter = stickyFooterProp ?? false;

  // ── U-1 填充模式：在 PageLayout 全高布局内自动计算 scroll.y ──────────────
  // 表头 + 分页钉死，仅表体内部滚动（App 式布局）。
  // 仅当：调用方未显式传 scroll.y，且表格在填充型容器（.page-layout-body 或填满它的 Tabs 内容区）内时启用；
  // D-281：从"直接子元素"放宽为"容器内任意深度"——Card/筛选栏包裹的表格同样吸底（用户反馈全站只有订单管理吸底）。
  // Modal / Drawer / 折叠面板内保持自然高度（弹层有自己的滚动容器，注入填充反而破坏布局）。
  const [fillScrollY, setFillScrollY] = useState<number | undefined>(undefined);
  const lastFillYRef = useRef<number>(0);
  const computeFillYRef = useRef<(() => void) | null>(null);

  React.useEffect(() => {
    const shell = shellRef.current;
    if (!shell) return;
    // D-360w：页签（Tabs）内的表格一律平铺——填充注入会把详情页内嵌表格截断成内部滚动条，
    // 用户明确要求：详情页/页签内的表格全部自然撑开（哪怕一行也留白），禁止内部截断
    let holderEl: HTMLElement | null = shell;
    let tabHolderCount = 0;
    while (holderEl) {
      if (holderEl.classList?.contains('ant-tabs-content-holder')) tabHolderCount++;
      holderEl = holderEl.parentElement;
    }
    if (tabHolderCount > 0) return;
    let container: HTMLElement | null = shell.closest<HTMLElement>('.page-layout-body');
    if (!container) {
      // 页签页：Tabs 自身已占满 page-layout-body 时，以签内容区为填充容器
      const holder = shell.closest<HTMLElement>('.ant-tabs-content-holder');
      if (holder && holder.closest('.page-layout-body')) container = holder;
    }
    if (!container) {
      // D-282：裸 Card 旧页（质检入库等）——兜底到全局滚动区，同样获得吸底填充
      container = shell.closest<HTMLElement>('.layout-content');
    }
    if (!container) return;
    if (shell.closest('.ant-modal, .ant-drawer, .ant-collapse-item')) return;

    const compute = () => {
      const headerEl = shell.querySelector('.ant-table-header') as HTMLElement | null;
      const paginationEl = shell.querySelector('.ant-pagination') as HTMLElement | null;
      const exportEl = shell.querySelector('.resizable-table-export-row') as HTMLElement | null;
      const chrome = (headerEl?.offsetHeight || 0)
        + (paginationEl?.offsetHeight || 0)
        + (paginationEl ? 16 : 0)
        + (exportEl?.offsetHeight || 0);
      // D-282 修复：底边锚定——shell 底边贴到填充容器底边（留 4px）。
      // 不可用"容器底-当前底"扣减：表格短时剩余空间被当成占位，自锁到最小高度（裁剪管理只剩一条）。
      // 填充容器是固定高滚动区（flex+min-height:0），底边不随内容增长，无自指。
      const containerRect = container!.getBoundingClientRect();
      const shellRect = shell.getBoundingClientRect();
      const available = containerRect.bottom - shellRect.top - 4;
      const next = Math.max(80, Math.floor(available - chrome));
      if (Math.abs(next - lastFillYRef.current) > 1) {
        lastFillYRef.current = next;
        Promise.resolve().then(() => setFillScrollY(next));
      }
    };
    computeFillYRef.current = compute;
    compute();

    const ro = new ResizeObserver(() => compute());
    ro.observe(container);
    ro.observe(shell);
    // 容器子节点变化（筛选栏收起/展开、提示条消失）会改变表格顶部占位，同步重算
    const mo = new MutationObserver(() => compute());
    mo.observe(container, { childList: true, subtree: false });
    window.addEventListener('resize', compute);
    // scroll.y 注入后 antd 才会渲染独立表头，下一帧再精算一次收敛
    const raf = requestAnimationFrame(() => compute());
    return () => {
      ro.disconnect();
      mo.disconnect();
      window.removeEventListener('resize', compute);
      cancelAnimationFrame(raf);
      computeFillYRef.current = null;
    };
  }, []);

  // scroll.y 注入引起表头/分页出现后，再精算一次
  React.useEffect(() => {
    if (fillScrollY === undefined) return;
    const raf = requestAnimationFrame(() => computeFillYRef.current?.());
    return () => cancelAnimationFrame(raf);
  }, [fillScrollY]);

  const pageSizeStorageKey = React.useMemo(() => (
    resolvedStorageKey ? buildPageSizeStorageKey(resolvedStorageKey) : undefined
  ), [resolvedStorageKey]);

  const mergedPagination = React.useMemo(
    () => buildMergedPagination(paginationProp, pageSizeStorageKey),
    [pageSizeStorageKey, paginationProp],
  );

  const orderStorageKey = React.useMemo(() => {
    if (!resolvedStorageKey) return null;
    return `${resolvedStorageKey}:order`;
  }, [resolvedStorageKey]);

  const [columnOrder, setColumnOrder] = useState<string[]>(() => {
    if (typeof window === 'undefined') return [];
    if (!orderStorageKey) return [];
    return readArrayStorage(orderStorageKey) || [];
  });

  React.useEffect(() => {
    if (typeof window === 'undefined') return;
    if (!orderStorageKey) {
      setColumnOrder([]);
      return;
    }
    const nextOrder = readArrayStorage(`${orderStorageKey}`) || [];
    setColumnOrder(nextOrder);
  }, [orderStorageKey]);

  React.useEffect(() => {
    if (!orderStorageKey) return;
    writeArrayStorage(orderStorageKey, uniqueStrings(columnOrder));
  }, [columnOrder, orderStorageKey]);

  const preparedColumns = React.useMemo(
    () => prepareColumns(columns, allowFixedColumns, showIndex),
    [columns, allowFixedColumns, showIndex],
  );

  const orderedColumns = React.useMemo(
    () => reorderColumnsByOrder(preparedColumns, columnOrder, showIndex),
    [preparedColumns, columnOrder, showIndex],
  );

  const finalColumns = React.useMemo(
    () => applyColumnIdTransforms(orderedColumns, mergedPagination),
    [orderedColumns, mergedPagination],
  );

  React.useEffect(() => {
    checkScrollable();
    const shell = shellRef.current;
    if (!shell) return;
    const tableBody = shell.querySelector('.ant-table-body') as HTMLElement | null;
    if (!tableBody) return;

    const ro = new ResizeObserver(() => {
      if (scrollRafRef.current !== null) return;
      scrollRafRef.current = window.requestAnimationFrame(() => {
        scrollRafRef.current = null;
        checkScrollable();
      });
    });
    ro.observe(tableBody);
    const onScroll = () => {
      if (scrollRafRef.current !== null) return;
      scrollRafRef.current = window.requestAnimationFrame(() => {
        scrollRafRef.current = null;
        checkScrollable();
      });
    };
    tableBody.addEventListener('scroll', onScroll, { passive: true });
    return () => {
      ro.disconnect();
      tableBody.removeEventListener('scroll', onScroll);
      if (scrollRafRef.current !== null) {
        window.cancelAnimationFrame(scrollRafRef.current);
        scrollRafRef.current = null;
      }
    };
  }, [checkScrollable, finalColumns]);

  const dndSensors = useSensors(
    useSensor(PointerSensor, {
      activationConstraint: { distance: 8 },
    }),
    useSensor(KeyboardSensor),
  );

  const sortableColumnIds = React.useMemo(() => {
    if (!orderedColumns || !reorderableColumns) return [];
    return (orderedColumns as any[])
      .filter((col: any) => col.colId && col.colId !== '__index__')
      .map((col: any) => col.colId);
  }, [orderedColumns, reorderableColumns]);

  const handleDragEnd = (event: DragEndEvent) => {
    const { active, over } = event;
    if (!over || active.id === over.id) return;

    const currentIds = (orderedColumns as any[]).map((col: any) => col.colId);
    const oldIndex = currentIds.indexOf(String(active.id));
    const newIndex = currentIds.indexOf(String(over.id));
    if (oldIndex === -1 || newIndex === -1) return;

    const nextOrder = arrayMove(currentIds, oldIndex, newIndex);
    setColumnOrder(uniqueStrings(nextOrder));
  };

  const getTablePopupContainer = useCallback((triggerNode?: HTMLElement) => {
    if (triggerNode) {
      const modal = triggerNode.closest?.('.ant-modal-body') as HTMLElement | null;
      if (modal) return modal;
      const drawer = triggerNode.closest?.('.ant-drawer-content') as HTMLElement | null;
      if (drawer) return drawer;
    }
    return document.body;
  }, []);

  // 检测 finalColumns 中是否存在 fixed:'left' 或 fixed:'right' 的列。
  // allowFixedColumns=true（默认）时，操作列（key/dataIndex 包含 'action/actions/操作' 等）
  // 会被自动设为 fixed:'right'。若存在固定列却没有 scroll，antd 会出现表头/体错位问题。
  // 因此：只要有固定列，且调用方未显式传 scroll，就自动兜底 { x: 'max-content' }。
  const hasFixedColumn = React.useMemo(() => {
    if (!finalColumns) return false;
    return (finalColumns as any[]).some(
      (col: any) => col.fixed === 'left' || col.fixed === 'right',
    );
  }, [finalColumns]);

  // D-935：无固定列（showIndex=false / allowFixedColumns=false）且未显式传 scroll 时，
  // 按列宽总和提供横向滚动兜底，避免 tableLayout='fixed' 把多列业务表均分压扁。
  // 阈值以下（多为小弹窗窄表）保持原样，让列自适应铺满容器。
  const totalColumnWidth = React.useMemo(() => {
    if (!finalColumns) return 0;
    const walk = (cols: any[]): number => cols.reduce((sum, col) => {
      if (Array.isArray(col?.children)) return sum + walk(col.children);
      const w = typeof col?.width === 'number' && col.width > 0 ? col.width : 100;
      return sum + w;
    }, 0);
    return walk(finalColumns as any[]);
  }, [finalColumns]);

  const mergedScroll = React.useMemo(() => {
    const callerY = typeof scroll === 'object' && scroll !== null ? (scroll as any).y : undefined;
    const base: any = typeof scroll === 'object' && scroll !== null ? { ...scroll } : {};
    if (!scroll) {
      if (hasFixedColumn) base.x = 'max-content';
      else if (totalColumnWidth >= 1000) base.x = totalColumnWidth;
    }
    // U-1：调用方未指定 scroll.y 且处于全高布局时，注入测得的填充高度
    // D-29x：disableFillScrollY=true 时关闭注入，表格按内容自然撑开、无内部上下滚动
    if (!disableFillScrollY && callerY === undefined && fillScrollY !== undefined) {
      base.y = fillScrollY;
    }
    return Object.keys(base).length > 0 ? base : undefined;
  }, [scroll, hasFixedColumn, totalColumnWidth, fillScrollY, disableFillScrollY]);

  const mergedComponents = React.useMemo(() => {
    const baseComponents = typeof components === 'object' && components !== null ? (components as any) : {};

    if (!reorderableColumns) return baseComponents;

    return {
      ...baseComponents,
      header: {
        ...(typeof baseComponents.header === 'object' && baseComponents.header !== null
          ? baseComponents.header
          : {}),
        cell: SortableHeaderCell,
      },
    } as any;
  }, [components, reorderableColumns]);

  const wrapperClassName = React.useMemo(() => {
    const next = [
      'resizable-table-shell',
      isScrollable ? 'resizable-table-shell--scrollable' : '',
      className,
      stickyFooter ? 'resizable-table-shell-sticky-footer' : '',
      fillScrollY !== undefined ? 'resizable-table-fill' : '',
    ]
      .filter(Boolean)
      .join(' ');
    return next;
  }, [className, stickyFooter, isScrollable, fillScrollY]);

  return {
    mergedLocale,
    shellRef,
    isScrollable,
    responsiveTableSize,
    stickyFooter,
    mergedPagination,
    finalColumns,
    dndSensors,
    sortableColumnIds,
    handleDragEnd,
    getTablePopupContainer,
    mergedScroll,
    mergedComponents,
    wrapperClassName,
    stickyHeaderProp,
  };
};

export default useResizableTableData;
