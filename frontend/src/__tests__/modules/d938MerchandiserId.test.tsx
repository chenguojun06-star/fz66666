import React from 'react';
import { describe, it, expect, vi, beforeEach } from 'vitest';
import { render, screen, fireEvent, waitFor } from '@testing-library/react';

const hoisted = vi.hoisted(() => ({
  userList: vi.fn(),
  listSubAccounts: vi.fn(),
}));

vi.mock('@/utils/api', () => ({
  default: { get: hoisted.userList },
}));

vi.mock('@/services/tenantService', () => ({
  default: { listSubAccounts: hoisted.listSubAccounts },
}));

vi.mock('@/utils/AuthContext', () => ({
  useUser: () => ({ isSuperAdmin: false, user: { id: 999, name: '当前登录人', username: 'me' } }),
}));

// 用原生 select 替代 antd Select，专注验证 StaffSelect 的选项构建与 onStaffChange 回传逻辑
vi.mock('antd', () => ({
  Select: ({ value, onChange, options }: any) => (
    <select
      aria-label="staff"
      value={value ?? ''}
      onChange={(e) => onChange?.(e.target.value || undefined)}
    >
      <option value="">--</option>
      {(options || []).map((o: any) => <option key={o.value} value={o.value}>{o.label}</option>)}
    </select>
  ),
}));

import StaffSelect from '@/components/common/StaffSelect';

describe('D-938 跟单员姓名+userId 双写回归', () => {
  beforeEach(() => {
    vi.clearAllMocks();
    hoisted.listSubAccounts.mockResolvedValue({ code: 200, data: { records: [] } });
  });

  it('选择唯一匹配人员时回传姓名与 userId', async () => {
    hoisted.listSubAccounts.mockResolvedValue({
      code: 200,
      data: { records: [{ id: 1005, name: '李老板', username: 'lilb' }] },
    });
    const onStaffChange = vi.fn();
    render(<StaffSelect value="" onStaffChange={onStaffChange} />);

    await waitFor(() => expect(screen.getByText('李老板')).toBeTruthy());
    fireEvent.change(screen.getByLabelText('staff'), { target: { value: '李老板' } });

    expect(onStaffChange).toHaveBeenCalledWith({ name: '李老板', userId: '1005' });
  });

  it('同租户同名歧义时不绑定 userId，避免错派任务', async () => {
    hoisted.listSubAccounts.mockResolvedValue({
      code: 200,
      data: {
        records: [
          { id: 1005, name: '小张', username: 'zhang1' },
          { id: 1006, name: '小张', username: 'zhang2' },
        ],
      },
    });
    const onStaffChange = vi.fn();
    render(<StaffSelect value="" onStaffChange={onStaffChange} />);

    await waitFor(() => expect(screen.getByText('小张')).toBeTruthy());
    fireEvent.change(screen.getByLabelText('staff'), { target: { value: '小张' } });

    expect(onStaffChange).toHaveBeenCalledWith({ name: '小张', userId: null });
  });

  it('清空选择时回传 null，便于同步清空 merchandiserId', async () => {
    const onStaffChange = vi.fn();
    render(<StaffSelect value="李老板" onStaffChange={onStaffChange} />);

    fireEvent.change(screen.getByLabelText('staff'), { target: { value: '' } });

    expect(onStaffChange).toHaveBeenCalledWith(null);
  });
});
