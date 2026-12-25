import React, { useEffect, useMemo, useState } from 'react';
import { Select } from 'antd';
import api from '@/utils/api';
import tenantService from '@/services/tenantService';
import { useUser } from '@/utils/AuthContext';

export interface StaffOption {
  label: string;
  value: string;
  /** D-938：同租户唯一匹配的用户ID；同名歧义或历史姓名为 null/空 */
  userId?: string | null;
}

interface StaffSelectProps {
  value?: string;
  onChange?: (value: string) => void;
  /** D-938：选中人员时同步回传姓名+userId，供跟单员 ID 双写；不影响仅用姓名的调用方 */
  onStaffChange?: (staff: { name: string; userId: string | null } | null) => void;
  placeholder?: string;
  disabled?: boolean;
  id?: string;
  style?: React.CSSProperties;
  allowClear?: boolean;
}

/**
 * 内部人员选择器（跟单员/设计师等场景）
 *
 * 数据源（自动按身份切换）：
 * - 超级管理员：GET /system/user/list（全量用户，排除工厂工人）
 * - 租户用户：POST /system/tenant/sub/list（本租户子账号 + 租户主，排除工厂工人）
 *
 * 支持关键词搜索；接口失败时静默降级为至少可选"当前登录人"。
 */
const StaffSelect: React.FC<StaffSelectProps> = ({
  value,
  onChange,
  onStaffChange,
  placeholder = '搜索或选择人员',
  disabled,
  id,
  style,
  allowClear = true,
}) => {
  const { isSuperAdmin, user } = useUser();
  const [options, setOptions] = useState<StaffOption[]>([]);
  const [loading, setLoading] = useState(false);

  useEffect(() => {
    let mounted = true;
    const loadStaff = async () => {
      setLoading(true);
      try {
        let people: { name: string; userId: string | null }[] = [];
        if (isSuperAdmin) {
          const res: any = await api.get('/system/user/list', {
            params: { page: 1, pageSize: 500, excludeFactoryUsers: true },
          });
          if (res?.code === 200 && Array.isArray(res.data?.list)) {
            people = res.data.list
              .map((u: any) => ({ name: u.name || u.username, userId: u.id != null ? String(u.id) : null }))
              .filter((p: { name: string }) => p.name);
          }
        } else {
          const res: any = await tenantService.listSubAccounts({
            page: 1,
            pageSize: 500,
            excludeFactoryUsers: true,
          });
          if (res?.code === 200) {
            const records = res.data?.records || [];
            people = records
              .map((u: any) => ({ name: u.name || u.username, userId: u.id != null ? String(u.id) : null }))
              .filter((p: { name: string }) => p.name);
          }
        }
        // 接口不可用/权限不足时，至少保证当前登录人可选（跟单员常见为本人）
        const currentName = user?.name || user?.username || '';
        if (currentName && !people.some((p) => p.name === currentName)) {
          people.push({ name: currentName, userId: user?.id != null ? String(user.id) : null });
        }
        if (mounted) {
          const byName = new Map<string, StaffOption>();
          const ambiguous = new Set<string>();
          for (const p of people) {
            const prev = byName.get(p.name);
            if (!prev) {
              byName.set(p.name, { label: p.name, value: p.name, userId: p.userId });
            } else if (prev.userId !== p.userId) {
              ambiguous.add(p.name);
            }
          }
          setOptions([...byName.entries()].map(([name, opt]) => ({
            ...opt,
            userId: ambiguous.has(name) ? null : opt.userId,
          })));
        }
      } catch {
        const currentName = user?.name || user?.username || '';
        if (mounted) {
          setOptions(currentName
            ? [{ label: currentName, value: currentName, userId: user?.id != null ? String(user.id) : null }]
            : []);
        }
      } finally {
        if (mounted) setLoading(false);
      }
    };
    loadStaff();
    return () => {
      mounted = false;
    };
  }, [isSuperAdmin, user?.id, user?.name, user?.username]);

  // 当前值不在选项中（历史数据人名已离职等）时补进选项，避免 Select 显示裸 id/空
  const finalOptions = useMemo<StaffOption[]>(() => {
    if (value && !options.some((o) => o.value === value)) {
      return [{ label: value, value, userId: null }, ...options];
    }
    return options;
  }, [options, value]);

  const handleChange = (nextValue?: string) => {
    onChange?.(nextValue ?? '');
    if (!onStaffChange) return;
    if (!nextValue) {
      onStaffChange(null);
      return;
    }
    const matched = finalOptions.find((o) => o.value === nextValue);
    onStaffChange({ name: nextValue, userId: matched?.userId ?? null });
  };

  return (
    <Select
      id={id}
      value={value}
      onChange={handleChange}
      placeholder={placeholder}
      disabled={disabled}
      style={{ width: '100%', ...style }}
      showSearch
      allowClear={allowClear}
      loading={loading}
      optionFilterProp="label"
      options={finalOptions}
    />
  );
};

export default StaffSelect;
