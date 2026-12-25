import React from 'react';
import { describe, it, expect, vi } from 'vitest';
import { render, screen, fireEvent } from '@testing-library/react';
import PieChartCard from '@/components/PieChartCard';
import { COCKPIT_PAGE_SIZE } from '@/modules/intelligence/pages/Cockpit/components/cockpitConstants';

describe('D-934 驾驶舱错误态与截断提示回归', () => {
  const segments = [
    { key: 'inProgress', label: '进行中', count: 3, color: 'var(--color-secondary)' },
    { key: 'completed', label: '已完成', count: 7, color: 'var(--color-emerald-600)' },
  ];

  it('加载失败时展示明确错误态与重试按钮，不与「暂无数据」混淆', () => {
    const onRetry = vi.fn();
    render(<PieChartCard title="订单" mode="sidebar" total={10} inProgress={3} completed={7} segments={segments} error onRetry={onRetry} />);

    expect(screen.getByText('数据加载失败（不是没有数据）')).toBeTruthy();
    expect(screen.queryByText('暂无数据')).toBeNull();
    fireEvent.click(screen.getByText('重新加载'));
    expect(onRetry).toHaveBeenCalledTimes(1);
  });

  it('数据被截断时显式提示，避免占比静默失真', () => {
    render(<PieChartCard title="订单" mode="sidebar" total={10} inProgress={3} completed={7} segments={segments} truncated />);
    expect(screen.getByText('数据量超过单页加载上限，占比可能不完整')).toBeTruthy();
  });

  it('正常数据既不显示错误态也不显示截断提示', () => {
    render(<PieChartCard title="订单" mode="sidebar" total={10} inProgress={3} completed={7} segments={segments} />);
    expect(screen.queryByText('数据加载失败（不是没有数据）')).toBeNull();
    expect(screen.queryByText('数据量超过单页加载上限，占比可能不完整')).toBeNull();
  });

  it('驾驶舱单页上限与后端 PageSizeLimitFilter 保持一致', () => {
    expect(COCKPIT_PAGE_SIZE).toBe(10000);
  });
});
