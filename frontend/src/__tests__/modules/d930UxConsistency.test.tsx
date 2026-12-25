import React from 'react';
import { describe, it, expect, vi, beforeEach } from 'vitest';
import { render, renderHook, act } from '@testing-library/react';
import { App } from 'antd';

const hoisted = vi.hoisted(() => ({
  messageError: vi.fn(),
  messageSuccess: vi.fn(),
  apiPost: vi.fn(),
  apiPut: vi.fn(),
  apiDelete: vi.fn(),
}));

vi.mock('@/utils/api', async (importOriginal) => {
  const actual = await importOriginal<typeof import('@/utils/api')>();
  return {
    ...actual,
    default: {
      post: hoisted.apiPost,
      put: hoisted.apiPut,
      delete: hoisted.apiDelete,
      get: vi.fn(),
    },
  };
});

vi.mock('antd', async (importOriginal) => {
  const actual = await importOriginal<typeof import('antd')>();
  const WrappedApp = Object.assign(actual.App, {
    useApp: () => ({
      message: { error: hoisted.messageError, success: hoisted.messageSuccess, warning: vi.fn() },
      modal: {},
      notification: {},
    }),
  });
  return { ...actual, App: WrappedApp };
});

import ResizableModal from '@/components/common/ResizableModal';
import { useStyleProcessActions } from '@/modules/basic/pages/StyleInfo/components/hooks/useStyleProcessActions';

describe('D-930 UI/交互一致性回归', () => {
  beforeEach(() => {
    vi.clearAllMocks();
  });

  const getModalCss = () =>
    Array.from(document.querySelectorAll('style'))
      .map((el) => el.textContent || '')
      .find((s) => s.includes('[data-resizable-modal-root]')) || '';

  it('窄弹窗与宽弹窗的字号规则一致，不再出现 8px/9px 小字', () => {
    const narrow = render(<ResizableModal open title="窄" width={600}><div>x</div></ResizableModal>);
    const narrowCss = getModalCss();
    narrow.unmount();

    const wide = render(<ResizableModal open title="宽" width={1200}><div>x</div></ResizableModal>);
    const wideCss = getModalCss();
    wide.unmount();

    expect(narrowCss).toContain('.ant-table{font-size:13px!important;}');
    expect(narrowCss).toContain('.ant-tag{font-size:12px!important;}');
    expect(narrowCss).not.toContain('8px!important');
    expect(narrowCss).not.toContain('9px!important');
    expect(narrowCss).toBe(wideCss);
  });

  it('多码单价保存失败时不弹假成功、保留编辑态并给出明确错误', async () => {
    hoisted.apiPut.mockResolvedValue({ code: 200 });
    hoisted.apiPost.mockRejectedValue(new Error('网络超时'));

    const setEditMode = vi.fn();
    const params: Parameters<typeof useStyleProcessActions>[0] = {
      styleId: 1,
      readOnly: false,
      processStartTime: '2026-12-25 10:00:00',
      data: [{ id: 1, styleId: 1, processCode: '01', processName: '裁剪', machineType: '', standardTime: 1, sortOrder: 1, price: 10, sizePrices: { S: 12 } }],
      setData: vi.fn(),
      sizes: ['S'],
      setSizes: vi.fn(),
      fetchProcess: vi.fn().mockResolvedValue(undefined),
      editMode: true,
      setEditMode,
      deletedIds: [],
      setDeletedIds: vi.fn(),
      snapshotRef: { current: null },
      enterEdit: vi.fn(),
    };

    const { result } = renderHook(() => useStyleProcessActions(params));
    await act(async () => {
      await result.current.saveAll();
    });

    expect(hoisted.messageSuccess).not.toHaveBeenCalled();
    expect(hoisted.messageError).toHaveBeenCalledTimes(1);
    expect(String(hoisted.messageError.mock.calls[0][0])).toContain('多码单价保存失败');
    expect(setEditMode).not.toHaveBeenCalledWith(false);
  });

  it('多码单价与基础单价都成功时才提示保存成功并退出编辑', async () => {
    hoisted.apiPut.mockResolvedValue({ code: 200 });
    hoisted.apiPost.mockResolvedValue({ code: 200 });

    const setEditMode = vi.fn();
    const params: Parameters<typeof useStyleProcessActions>[0] = {
      styleId: 1,
      readOnly: false,
      processStartTime: '2026-12-25 10:00:00',
      data: [{ id: 1, styleId: 1, processCode: '01', processName: '裁剪', machineType: '', standardTime: 1, sortOrder: 1, price: 10, sizePrices: { S: 12 } }],
      setData: vi.fn(),
      sizes: ['S'],
      setSizes: vi.fn(),
      fetchProcess: vi.fn().mockResolvedValue(undefined),
      editMode: true,
      setEditMode,
      deletedIds: [],
      setDeletedIds: vi.fn(),
      snapshotRef: { current: null },
      enterEdit: vi.fn(),
    };

    const { result } = renderHook(() => useStyleProcessActions(params));
    await act(async () => {
      await result.current.saveAll();
    });

    expect(hoisted.messageError).not.toHaveBeenCalled();
    expect(hoisted.messageSuccess).toHaveBeenCalledTimes(1);
    expect(setEditMode).toHaveBeenCalledWith(false);
  });
});
