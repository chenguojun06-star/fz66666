/**
 * ⌘K 全局搜索弹窗
 * 特性：
 *   • ⌘K / Ctrl+K 快捷键触发
 *   • 输入即搜（300ms debounce）
 *   • 支持拼音首字母/全拼模糊匹配（后端处理）
 *   • 结果分三组：订单 / 款式 / 工人
 *   • 点击结果跳转对应页面
 *   • 深空主题，与太空舱风格一致
 */
import React, { useState, useEffect, useRef, useCallback } from 'react';
import { Input, Empty } from 'antd';
import type { InputRef } from 'antd';
import { BrandLoader } from '@/components/common/loading';
import {
  SearchOutlined, FileTextOutlined, AppstoreOutlined,
  UserOutlined, RightOutlined, PlusCircleOutlined,
  ClockCircleOutlined, WarningOutlined, QuestionCircleOutlined, HomeOutlined,
  RobotOutlined,
} from '@ant-design/icons';
import { useNavigate } from 'react-router-dom';
import {
  globalSearchApi,
  GlobalSearchResult,
  GlobalSearchOrderItem,
  GlobalSearchStyleItem,
  GlobalSearchWorkerItem,
} from '@/services/production/productionApi';

interface Props {
  open: boolean;
  onClose: () => void;
}

const STATUS_COLOR: Record<string, string> = {
  CREATED: 'var(--color-blue-300)',
  IN_PROGRESS: 'var(--color-accent-cyan-bright)',
  COMPLETED: 'var(--color-accent-neon)',
  CANCELLED: 'var(--color-slate-500)',
  PAUSED: 'var(--color-warning-deep)',
};

const COMMANDS = [
  { key: 'create-order', icon: <PlusCircleOutlined />, label: '创建订单', action: 'navigate:/production?openCreate=true' },
  { key: 'overdue', icon: <ClockCircleOutlined />, label: '查看逾期订单', action: 'navigate:/production?filter=overdue' },
  { key: 'anomaly', icon: <WarningOutlined />, label: '查看今日异常', action: 'navigate:/production?filter=behind' },
  { key: 'dashboard', icon: <HomeOutlined />, label: '返回首页', action: 'navigate:/dashboard' },
  { key: 'help', icon: <QuestionCircleOutlined />, label: '问小云', action: 'ai-help' },
];

const GlobalSearchModal: React.FC<Props> = ({ open, onClose }) => {
  const navigate = useNavigate();
  const inputRef = useRef<InputRef>(null);
  const debounceRef = useRef<ReturnType<typeof setTimeout> | null>(null);

  const [query, setQuery] = useState('');
  const [loading, setLoading] = useState(false);
  const [result, setResult] = useState<GlobalSearchResult | null>(null);
  const [activeIdx, setActiveIdx] = useState(0); // 键盘导航

  // 打开时自动聚焦
  useEffect(() => {
    if (open) {
      setQuery('');
      setResult(null);
      setActiveIdx(0);
      setTimeout(() => inputRef.current?.focus(), 80);
    }
  }, [open]);

  // Esc 关闭
  useEffect(() => {
    const handler = (e: KeyboardEvent) => {
      if (e.key === 'Escape') onClose();
    };
    window.addEventListener('keydown', handler);
    return () => window.removeEventListener('keydown', handler);
  }, [onClose]);

  // 组件卸载时清理 debounce 定时器
  useEffect(() => {
    return () => {
      if (debounceRef.current) clearTimeout(debounceRef.current);
    };
  }, []);

  const doSearch = useCallback(async (q: string) => {
    if (!q || q.trim().length < 1) {
      setResult(null);
      return;
    }
    if (q.startsWith('/')) {
      setResult(null);
      return;
    }
    setLoading(true);
    try {
      const resp = await globalSearchApi.search(q.trim());
      // service 已解包：直接返回 GlobalSearchResult（兼容旧信封 .data/.data）
      const data = ((resp as any)?.data?.data ?? (resp as any)?.data ?? resp ?? null) as GlobalSearchResult | null;
      setResult(data);
      setActiveIdx(0);
    } catch {
      setResult(null);
    } finally {
      setLoading(false);
    }
  }, []);

  const isCommandMode = query.startsWith('/');
  const filteredCommands = isCommandMode
    ? COMMANDS.filter(c => {
        const cmd = query.slice(1).toLowerCase();
        if (!cmd) return true;
        return c.label.toLowerCase().includes(cmd) || c.key.toLowerCase().includes(cmd);
      })
    : [];

  const executeCommand = (action: string) => {
    onClose();
    if (action.startsWith('navigate:')) {
      navigate(action.slice(9));
    } else if (action === 'ai-help') {
      window.dispatchEvent(new CustomEvent('openAiChat', { detail: { query: query.slice(1) || '帮我' } }));
    }
  };

  const handleChange = (val: string) => {
    setQuery(val);
    if (debounceRef.current) clearTimeout(debounceRef.current);
    debounceRef.current = setTimeout(() => doSearch(val), 300);
  };

  // 扁平化结果列表，用于键盘导航
  const flatItems: Array<{ type: 'order' | 'style' | 'worker'; item: GlobalSearchOrderItem | GlobalSearchStyleItem | GlobalSearchWorkerItem }> = [];
  result?.orders.forEach(o => flatItems.push({ type: 'order', item: o }));
  result?.styles.forEach(s => flatItems.push({ type: 'style', item: s }));
  result?.workers.forEach(w => flatItems.push({ type: 'worker', item: w }));

  const handleKeyNav = (e: React.KeyboardEvent) => {
    if (e.key === 'ArrowDown') {
      e.preventDefault();
      const max = isCommandMode ? filteredCommands.length - 1 : flatItems.length - 1;
      setActiveIdx(i => Math.min(i + 1, max));
    } else if (e.key === 'ArrowUp') {
      e.preventDefault();
      setActiveIdx(i => Math.max(i - 1, 0));
    } else if (e.key === 'Enter') {
      if (isCommandMode && filteredCommands[activeIdx]) {
        executeCommand(filteredCommands[activeIdx].action);
      } else if (!isCommandMode && flatItems[activeIdx]) {
        handleSelect(flatItems[activeIdx].type, flatItems[activeIdx].item);
      }
    }
  };

  const handleSelect = (type: 'order' | 'style' | 'worker', item: GlobalSearchOrderItem | GlobalSearchStyleItem | GlobalSearchWorkerItem) => {
    onClose();
    if (type === 'order') {
      navigate(`/production?orderNo=${(item as GlobalSearchOrderItem).orderNo}`);
    } else if (type === 'style') {
      navigate(`/style-info?styleNo=${(item as GlobalSearchStyleItem).styleNo ?? ''}`);
    } else {
      navigate('/system/user');
    }
  };

  const totalCount = (result?.orders.length ?? 0) + (result?.styles.length ?? 0) + (result?.workers.length ?? 0);
  let globalIdx = 0;

  if (!open) return null;

  return (
    <div
      style={{
        position: 'fixed', inset: 0, zIndex: 9999,
        background: 'rgba(4,8,20,0.8)', backdropFilter: 'blur(6px)',
        display: 'flex', alignItems: 'flex-start', justifyContent: 'center',
        paddingTop: '12vh',
      }}
      onClick={(e) => e.target === e.currentTarget && onClose()}
    >
      <div
        style={{
          width: 640, maxWidth: 'calc(100vw - 40px)',
          background: 'linear-gradient(160deg,#0d1b35 0%,#081229 100%)',
          border: '1px solid rgba(0,229,255,0.25)',
          borderRadius: 14, boxShadow: '0 0 60px rgba(0,229,255,0.12), 0 24px 60px rgba(0,0,0,0.7)',
          overflow: 'hidden',
        }}
        onKeyDown={handleKeyNav}
      >
        {/* 搜索输入框 */}
        <div className="u-d-flex u-ai-center" style={{ padding: '14px 18px', borderBottom: '1px solid rgba(0,229,255,0.12)' }}>
          {loading
            ? <BrandLoader size={18} onColor style={{ marginRight: 12 }} />
            : <SearchOutlined style={{ color: 'var(--color-accent-cyan-bright)', fontSize: 15, marginRight: 12 }} />
          }
          <Input
            ref={inputRef}
            variant="borderless"
            placeholder="搜索订单号、款式名、工人姓名，或输入拼音首字母…"
            value={query}
            onChange={e => handleChange(e.target.value)}
            style={{
              flex: 1, background: 'transparent', color: 'var(--color-blue-100)',
              fontSize: 14, padding: 0,
            }}
          />
          <span className="u-fs-14 u-fshrink-0" style={{ color: 'var(--color-ocean-lighter)', letterSpacing: 0.5 }}>ESC 关闭</span>
        </div>

        {/* 空状态 */}
        {!query && !isCommandMode && (
          <div className="u-fs-14 u-lh-18" style={{ padding: '24px 20px', color: 'var(--color-ocean-lighter)' }}>
            <div className="u-mb-8 u-fw-600" style={{ color: 'var(--color-blue-400)' }}>搜索示例</div>
            {['PO2024001', 'hlq（红领桥 拼音首字母）', '张师傅', '风衣'].map(tip => (
              <div key={tip} className="u-d-inline-block u-cur-pointer" style={{ margin: '3px 4px', padding: '2px 10px', borderRadius: 20, background: 'rgba(0,229,255,0.05)', border: '1px solid rgba(0,229,255,0.12)', color: 'var(--color-blue-300)' }}
                onClick={() => handleChange(tip)}>
                {tip}
              </div>
            ))}
          </div>
        )}

        {/* 命令模式 */}
        {isCommandMode && (
          <div style={{ maxHeight: 460, overflowY: 'auto', padding: '6px 0 10px' }}>
            <div className="u-fs-14 u-fw-600" style={{ padding: '6px 18px 4px', color: 'var(--color-accent-cyan-bright)', letterSpacing: 1 }}>
              快捷命令
            </div>
            {filteredCommands.map((cmd, i) => (
              <div key={cmd.key}
                style={{
                  display: 'flex', alignItems: 'center', gap: 10, padding: '10px 18px',
                  cursor: 'pointer', transition: 'all 0.12s',
                  background: i === activeIdx ? 'rgba(0,229,255,0.06)' : 'transparent',
                  borderLeft: i === activeIdx ? '2px solid var(--color-accent-cyan-bright)' : '2px solid transparent',
                }}
                onClick={() => executeCommand(cmd.action)}
                onMouseEnter={() => setActiveIdx(i)}
              >
                <span className="u-fs-13" style={{ color: 'var(--color-accent-cyan-bright)' }}>{cmd.icon}</span>
                <span className="u-fw-500 u-fs-14" style={{ color: 'var(--color-blue-100)' }}>{cmd.label}</span>
                <RightOutlined style={{ color: 'var(--color-ocean-light)', fontSize: 13, marginLeft: 'auto' }} />
              </div>
            ))}
            {filteredCommands.length === 0 && (
              <div className="u-fs-14" style={{ padding: '16px 18px', color: 'var(--color-blue-400)' }}>无匹配命令</div>
            )}
          </div>
        )}

        {/* 结果列表 */}
        {!isCommandMode && totalCount === 0 && query && !loading && (
          <div className="u-ta-center" style={{ padding: '32px 0' }}>
            <Empty
              image={Empty.PRESENTED_IMAGE_SIMPLE}
              description={<span style={{ color: 'var(--color-ocean-lighter)' }}>没有找到 "{query}" 相关结果</span>}
            />
            <div
              style={{
                marginTop: 16, display: 'inline-flex', alignItems: 'center', gap: 6,
                padding: '8px 20px', borderRadius: 20, cursor: 'pointer',
                background: 'rgba(0,229,255,0.08)', border: '1px solid rgba(0,229,255,0.25)',
                color: 'var(--color-accent-cyan-bright)', fontSize: 15, fontWeight: 500, transition: 'all 0.2s',
              }}
              onClick={() => {
                onClose();
                window.dispatchEvent(new CustomEvent('openAiChat', { detail: { query } }));
              }}
              onMouseEnter={(e) => { e.currentTarget.style.background = 'rgba(0,229,255,0.16)'; }}
              onMouseLeave={(e) => { e.currentTarget.style.background = 'rgba(0,229,255,0.08)'; }}
            >
              <RobotOutlined /> 让小云帮你找
            </div>
          </div>
        )}

        {!isCommandMode && totalCount > 0 && (
          <div style={{ maxHeight: 460, overflowY: 'auto', padding: '6px 0 10px' }}>
            {/* 订单 */}
            {(result?.orders.length ?? 0) > 0 && (
              <section>
                <div className="u-fs-14 u-fw-600" style={{ padding: '6px 18px 4px', color: 'var(--color-ocean-lighter)', letterSpacing: 1 }}>
                  <FileTextOutlined style={{ marginRight: 5 }} />生产订单
                </div>
                {result!.orders.map(o => {
                  const idx = globalIdx++;
                  return (
                    <div key={o.id}
                      style={{
                        display: 'flex', alignItems: 'center', gap: 10,
                        padding: '9px 18px', cursor: 'pointer',
                        background: idx === activeIdx ? 'rgba(0,229,255,0.06)' : 'transparent',
                        borderLeft: idx === activeIdx ? '2px solid var(--color-accent-cyan-bright)' : '2px solid transparent',
                        transition: 'all 0.12s',
                      }}
                      onClick={() => handleSelect('order', o)}
                      onMouseEnter={() => setActiveIdx(idx)}>
                      <span className="u-fw-600 u-fs-14" style={{ color: 'var(--color-accent-cyan-bright)', minWidth: 120 }}>{o.orderNo}</span>
                      <span className="u-flex-1 u-fs-14 u-ov-hidden u-ws-nowrap" style={{ color: 'var(--color-blue-200)', textOverflow: 'ellipsis' }}>
                        {o.styleName || o.styleNo}
                      </span>
                      <span className="u-fs-14 u-fshrink-0" style={{ color: 'var(--color-blue-400)' }}>{o.factoryName}</span>
                      <span style={{ fontSize: 15, fontWeight: 600, padding: '1px 6px', borderRadius: 4, flexShrink: 0,
                        color: STATUS_COLOR[o.status] ?? 'var(--color-blue-300)',
                        border: `1px solid ${(STATUS_COLOR[o.status] ?? 'var(--color-blue-300)')}44`,
                        background: `${(STATUS_COLOR[o.status] ?? 'var(--color-blue-300)')}11`
                      }}>{o.statusLabel}</span>
                      {o.progress != null && (
                        <span className="u-fs-14 u-fshrink-0" style={{ color: 'var(--color-ocean-lighter)' }}>{o.progress}%</span>
                      )}
                      <RightOutlined style={{ color: 'var(--color-ocean-light)', fontSize: 13, flexShrink: 0 }} />
                    </div>
                  );
                })}
              </section>
            )}

            {/* 款式 */}
            {(result?.styles.length ?? 0) > 0 && (
              <section className="u-mt-4">
                <div className="u-fs-14 u-fw-600" style={{ padding: '6px 18px 4px', color: 'var(--color-ocean-lighter)', letterSpacing: 1 }}>
                  <AppstoreOutlined style={{ marginRight: 5 }} />款式
                </div>
                {result!.styles.map(s => {
                  const idx = globalIdx++;
                  return (
                    <div key={s.id}
                      style={{
                        display: 'flex', alignItems: 'center', gap: 10,
                        padding: '9px 18px', cursor: 'pointer',
                        background: idx === activeIdx ? 'rgba(167,139,250,0.06)' : 'transparent',
                        borderLeft: idx === activeIdx ? '2px solid var(--color-accent-purple)' : '2px solid transparent',
                        transition: 'all 0.12s',
                      }}
                      onClick={() => handleSelect('style', s)}
                      onMouseEnter={() => setActiveIdx(idx)}>
                      <span className="u-fw-600 u-fs-14" style={{ color: 'var(--color-accent-purple)', minWidth: 100 }}>{s.styleNo}</span>
                      <span className="u-flex-1 u-fs-14" style={{ color: 'var(--color-blue-200)' }}>{s.styleName}</span>
                      {s.category && <span className="u-fs-14 u-fshrink-0" style={{ color: 'var(--color-blue-400)' }}>{s.category}</span>}
                      <RightOutlined style={{ color: 'var(--color-ocean-light)', fontSize: 13, flexShrink: 0 }} />
                    </div>
                  );
                })}
              </section>
            )}

            {/* 工人 */}
            {(result?.workers.length ?? 0) > 0 && (
              <section className="u-mt-4">
                <div className="u-fs-14 u-fw-600" style={{ padding: '6px 18px 4px', color: 'var(--color-ocean-lighter)', letterSpacing: 1 }}>
                  <UserOutlined style={{ marginRight: 5 }} />工人 / 员工
                </div>
                {result!.workers.map(w => {
                  const idx = globalIdx++;
                  return (
                    <div key={w.id}
                      style={{
                        display: 'flex', alignItems: 'center', gap: 10,
                        padding: '9px 18px', cursor: 'pointer',
                        background: idx === activeIdx ? 'rgba(57,255,20,0.04)' : 'transparent',
                        borderLeft: idx === activeIdx ? '2px solid var(--color-accent-neon)' : '2px solid transparent',
                        transition: 'all 0.12s',
                      }}
                      onClick={() => handleSelect('worker', w)}
                      onMouseEnter={() => setActiveIdx(idx)}>
                      <UserOutlined style={{ color: 'var(--color-accent-neon)', fontSize: 13 }} />
                      <span className="u-fw-600 u-fs-14" style={{ color: 'var(--color-blue-100)', minWidth: 72 }}>{w.name}</span>
                      <span className="u-fs-14 u-flex-1" style={{ color: 'var(--color-blue-400)' }}>{w.factoryName}</span>
                      {w.role && <span className="u-fs-14" style={{ color: 'var(--color-ocean-lighter)' }}>{w.role}</span>}
                      <RightOutlined style={{ color: 'var(--color-ocean-light)', fontSize: 13, flexShrink: 0 }} />
                    </div>
                  );
                })}
              </section>
            )}
          </div>
        )}

        {/* 底部提示 */}
        <div className="u-d-flex u-gap-16 u-fs-14" style={{ padding: '8px 18px', borderTop: '1px solid rgba(0,229,255,0.08)', color: 'var(--color-ocean-light)' }}>
          <span>↑↓ 导航</span>
          <span>↵ 跳转</span>
          <span>Esc 关闭</span>
          {totalCount > 0 && <span className="u-ml-auto" style={{ color: 'var(--color-ocean-lighter)' }}>共 {totalCount} 条结果</span>}
        </div>
      </div>
    </div>
  );
};

export default GlobalSearchModal;
