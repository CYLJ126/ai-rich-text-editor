import {articleRandomId} from '@/services/arte-article/browserCrypto';
import {Alert, Button, Drawer, Space, Tag, Typography} from 'antd';
import {useEffect, useRef, useState} from 'react';
import type {ArticleScope} from '@/services/arte-article/contract';
import {
  articleProjectionStatus,
  type ArticleProjectionStatus,
  manageArticleProjection
} from '@/services/arte-article/search';

const names = {
  READY: '就绪', BUILDING: '重建中', PAUSED: '已暂停', FAILED: '重建失败', CANCELLED: '已取消',
};
const phases = {PRIVATE: '私有文章', PUBLIC: '公开快照', VERIFY: '校验并切换'};

export function ArticleProjectionPanel({scope, onClose, panelTitle}: {
  scope: ArticleScope; onClose: () => void; panelTitle?: string;
}) {
  const [status, setStatus] = useState<ArticleProjectionStatus>();
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);
  const [reload, setReload] = useState(0);
  const pending = useRef<{ action: string; version: number; key: string } | null>(null);
  const {tenantId, workspaceId} = scope;
  useEffect(() => {
    const controller = new AbortController();
    const load = () => articleProjectionStatus({tenantId, workspaceId}, controller.signal).then(value => {
      if (!controller.signal.aborted) setStatus(value);
    }).catch(() => {
      if (!controller.signal.aborted) setError('无法读取此工作空间的索引状态');
    });
    void load();
    const timer = window.setInterval(() => void load(), 5000);
    return () => {
      controller.abort();
      window.clearInterval(timer);
    };
  }, [tenantId, workspaceId, reload]);

  const run = async (action: string) => {
    if (!status) return;
    const version = status.rebuild.version;
    if (pending.current?.action !== action || pending.current.version !== version) {
      pending.current = {action, version, key: articleRandomId()};
    }
    setError('');
    setBusy(true);
    try {
      await manageArticleProjection(scope, action, version, pending.current.key);
      pending.current = null;
      setReload(value => value + 1);
    } catch (failure) {
      setError(failure instanceof Error ? failure.message : '未能登记索引操作');
    } finally {
      setBusy(false);
    }
  };

  return <Drawer open title={panelTitle ?? '文章索引'} onClose={onClose}>
    {error && <Alert type="warning" title={error} showIcon/>}
    {status && <Space direction="vertical" className="w-full">
      <Space><Tag>{names[status.rebuild.state]}</Tag><span>在线代次 {status.rebuild.activeGeneration}</span></Space>
      <Typography.Text>已投影 {status.indexed} · 待处理 {status.pending} · 失败 {status.failed}</Typography.Text>
      {status.oldestPendingAt && <Typography.Text type="secondary">
        最早待处理时间 {new Date(status.oldestPendingAt).toLocaleString()}
      </Typography.Text>}
      {status.rebuild.buildGeneration && <Typography.Text>
        {phases[status.rebuild.phase]} · 本轮已处理 {status.rebuild.indexedCount}
      </Typography.Text>}
      {status.rebuild.errorCode && <Typography.Text type="warning">{status.rebuild.errorCode}</Typography.Text>}
      <Space wrap>
        {!status.rebuild.buildGeneration && <Button type="primary" disabled={!status.indexAvailable || busy}
                                                    onClick={() => void run('start')}>重建当前工作空间索引</Button>}
        {status.rebuild.state === 'BUILDING' && <Button disabled={busy} onClick={() => void run('pause')}>暂停</Button>}
        {(status.rebuild.state === 'PAUSED' || status.rebuild.state === 'FAILED') &&
          <Button disabled={busy} onClick={() => void run('resume')}>继续</Button>}
        {status.rebuild.buildGeneration &&
          <Button danger disabled={busy} onClick={() => void run('cancel')}>取消本次重建</Button>}
      </Space>
    </Space>}
  </Drawer>;
}
