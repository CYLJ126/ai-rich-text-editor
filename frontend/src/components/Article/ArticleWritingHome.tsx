import {ReadOutlined} from '@ant-design/icons';
import {Alert, Button, Card, Empty, Input, Select, Space, Spin, Typography} from 'antd';
import {useEffect, useRef, useState} from 'react';
import {AiApiError, currentAiCredential} from '@/services/arte-ai/request';
import {allAccessibleArticles, ARTICLE_SCHEMA, type ArticleScope} from '@/services/arte-article/contract';
import {
  type ArticleSummary,
  createWritingArticle,
  getArticleWriteReceipt,
  listArticleCreationFolders,
  listWritingArticles,
  type SaveReceipt,
} from '@/services/arte-article/writing';
import {browseAccessibleWorkspaces, type WorkspaceSummary} from '@/services/platform/workspace';
import {renderCover} from './components/article/ArticleCard';

interface Creation {
  key: string;
  scope: ArticleScope;
  title: string;
  nodeId: string;
  folderId?: string;
}

const scopeKey = (scope: ArticleScope) => JSON.stringify([scope.tenantId, scope.workspaceId]);

function recoverCreation(key: string): Creation | undefined {
  try {
    const value = JSON.parse(localStorage.getItem(key) ?? 'null') as Creation | null;
    if (typeof value?.key === 'string' && typeof value.nodeId === 'string'
      && typeof value.title === 'string' && typeof value.scope?.tenantId === 'string'
      && typeof value.scope.workspaceId === 'string') return value;
  } catch { /* Browser storage may be unavailable. */
  }
  return undefined;
}

export function ArticleWritingHome({onOpen, subjectId, filter, onFilter}: {
  onOpen: (articleId: string) => void;
  subjectId: string;
  filter?: ArticleScope;
  onFilter: (scope?: ArticleScope) => void;
}) {
  const createKey = `arte-article-create:v1:${JSON.stringify(subjectId)}`;
  const [recovered] = useState(() => recoverCreation(createKey));
  const pendingCreate = useRef(recovered);
  const credential = useRef(currentAiCredential());
  const [workspaces, setWorkspaces] = useState<WorkspaceSummary[]>([]);
  const [workspaceCursor, setWorkspaceCursor] = useState<string | null>(null);
  const [createScope, setCreateScope] = useState(recovered ? scopeKey(recovered.scope) : undefined);
  const [title, setTitle] = useState(recovered?.title ?? '');
  const [folderId, setFolderId] = useState(recovered?.folderId);
  const [folders, setFolders] = useState<{ id: string; name: string }[]>([]);
  const [folderCursor, setFolderCursor] = useState<string | null>(null);
  const [folderLoading, setFolderLoading] = useState(false);
  const [folderError, setFolderError] = useState('');
  const [items, setItems] = useState<ArticleSummary[]>([]);
  const [cursor, setCursor] = useState<string | null>(null);
  const [loading, setLoading] = useState(true);
  const [creating, setCreating] = useState(false);
  const [error, setError] = useState('');
  const createInFlight = useRef(false);
  const work = useRef<AbortController | undefined>(undefined);
  const folderWork = useRef<AbortController | undefined>(undefined);
  const alive = useRef(true);

  useEffect(() => {
    alive.current = true;
    const controller = new AbortController();
    browseAccessibleWorkspaces(null, '', {signal: controller.signal}).then(({body}) => {
      if (controller.signal.aborted) return;
      const page = body.data;
      if (!page) throw new Error('缺少工作空间列表');
      setWorkspaces(page.records);
      setWorkspaceCursor(page.nextCursor);
    }).catch(() => {
      if (!controller.signal.aborted) setError('无法读取可用工作空间');
    });
    return () => {
      alive.current = false;
      controller.abort();
      work.current?.abort();
      folderWork.current?.abort();
    };
  }, []);

  const load = (next?: string) => {
    work.current?.abort();
    const controller = new AbortController();
    work.current = controller;
    setLoading(true);
    setError('');
    listWritingArticles({
      ...allAccessibleArticles(),
      workspaceFilters: filter ? [filter] : [],
      cursor: next,
    }, controller.signal).then(result => {
      if (controller.signal.aborted) return;
      setItems(current => next ? [...current, ...result.items] : result.items);
      setCursor(result.nextCursor);
    }).catch(error => {
      if (!controller.signal.aborted) setError(error instanceof Error ? error.message : '文章加载失败');
    }).finally(() => {
      if (!controller.signal.aborted) setLoading(false);
    });
  };

  useEffect(() => {
    setItems([]);
    setCursor(null);
    load();
    return () => work.current?.abort();
    // The selected scope is identified by its stable key.
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [filter]);

  const loadFolders = (scope: ArticleScope, next?: string) => {
    folderWork.current?.abort();
    const controller = new AbortController();
    folderWork.current = controller;
    setFolderLoading(true);
    setFolderError('');
    listArticleCreationFolders(scope, next, controller.signal).then(page => {
      if (controller.signal.aborted) return;
      setFolders(current => next ? [...current, ...page.items] : page.items);
      setFolderCursor(page.nextCursor);
    }).catch(error => {
      if (!controller.signal.aborted) setFolderError(error instanceof Error ? error.message : '无法读取目标目录');
    }).finally(() => {
      if (!controller.signal.aborted) setFolderLoading(false);
    });
  };

  const selectDestination = (key: string) => {
    const workspace = workspaces.find(item => scopeKey(item.scope) === key);
    setCreateScope(key);
    setFolderId(undefined);
    setFolders([]);
    setFolderCursor(null);
    if (workspace) loadFolders(workspace.scope);
  };

  const create = async () => {
    if (createInFlight.current || credential.current !== currentAiCredential()) return;
    const workspace = workspaces.find(item => scopeKey(item.scope) === createScope);
    const retrying = !!pendingCreate.current;
    const pending = pendingCreate.current ?? (workspace && {
      scope: workspace.scope, title, folderId, key: crypto.randomUUID(), nodeId: crypto.randomUUID(),
    });
    if (!pending) return;
    pendingCreate.current = pending;
    try {
      localStorage.setItem(createKey, JSON.stringify(pending));
    } catch { /* Keep it in memory. */
    }
    createInFlight.current = true;
    setCreating(true);
    setError('');
    try {
      let result;
      if (retrying) {
        try {
          result = await getArticleWriteReceipt<SaveReceipt>(pending.scope,
            {path: 'articles/create', type: 'article:create', key: pending.key, body: {}});
        } catch (error) {
          if (!(error instanceof AiApiError) || error.httpStatus !== 404) throw error;
        }
      }
      if (credential.current !== currentAiCredential()) return;
      result ??= await createWritingArticle(pending.scope, pending.title, {
        schemaVersion: ARTICLE_SCHEMA.schemaVersion,
        json: {type: 'doc', content: [{type: 'paragraph', attrs: {nodeId: pending.nodeId}}]},
      }, pending.key, pending.folderId);
      pendingCreate.current = undefined;
      try {
        localStorage.removeItem(createKey);
      } catch { /* Storage was unavailable. */
      }
      if (alive.current && credential.current === currentAiCredential()) onOpen(result.value.articleId);
    } catch (error) {
      const rejected = error instanceof AiApiError && error.httpStatus >= 400 && error.httpStatus < 500
        && error.httpStatus !== 429;
      if (rejected) {
        pendingCreate.current = undefined;
        try {
          localStorage.removeItem(createKey);
        } catch { /* Storage was unavailable. */
        }
      }
      if (alive.current) setError(rejected ? error.message : '创建结果待确认，请用原请求重试');
    } finally {
      createInFlight.current = false;
      if (alive.current) setCreating(false);
    }
  };

  const options = workspaces.map(item => ({
    value: scopeKey(item.scope),
    label: [item.identity?.tenantName, item.name].filter(Boolean).join(' / '), disabled: false
  }));
  return <div className="flex h-full min-h-0 w-full flex-col gap-4 p-5">
    <Typography.Title level={2}><ReadOutlined className="mr-2"/>文章主页</Typography.Title>
    {error && <Alert type="error" title={error} showIcon/>}
    <Space wrap>
      <Select placeholder="全部可读工作空间" allowClear value={filter && scopeKey(filter)}
              onChange={key => onFilter(workspaces.find(w => scopeKey(w.scope) === key)?.scope)}
              options={filter && !options.some(option => option.value === scopeKey(filter))
                ? [...options, {label: filter.workspaceId, value: scopeKey(filter), disabled: false}] : options}
              style={{minWidth: 200}}/>
      <Button onClick={() => load()} disabled={loading}>刷新</Button>
      {workspaceCursor && <Button onClick={async () => {
        const current = workspaceCursor;
        setWorkspaceCursor(null);
        try {
          const {body} = await browseAccessibleWorkspaces(current);
          const page = body.data;
          if (!page) throw new Error();
          if (!alive.current) return;
          setWorkspaces(prior => [...prior, ...page.records.filter(item => !prior.some(w => scopeKey(w.scope) === scopeKey(item.scope)))]);
          setWorkspaceCursor(page.nextCursor);
        } catch {
          if (!alive.current) return;
          setWorkspaceCursor(current);
          setError('加载更多工作空间失败');
        }
      }}>更多工作空间</Button>}
    </Space>
    <Space wrap>
      <Select placeholder="选择新文章的工作空间" value={createScope} onChange={selectDestination}
              disabled={creating || !!pendingCreate.current} style={{minWidth: 200}}
              options={options.filter(option => workspaces.some(w => scopeKey(w.scope) === option.value && w.state === 0))}/>
      <Select aria-label="新文章目标目录" value={folderId} placeholder="工作空间根目录" allowClear
              loading={folderLoading}
              disabled={!createScope || creating || !!pendingCreate.current} onChange={setFolderId}
              style={{minWidth: 170}}
              options={folders.map(folder => ({value: folder.id, label: folder.name}))}/>
      {folderCursor && <Button disabled={folderLoading || creating || !!pendingCreate.current} onClick={() => {
        const workspace = workspaces.find(w => scopeKey(w.scope) === createScope);
        if (workspace) loadFolders(workspace.scope, folderCursor);
      }}>更多目录</Button>}
      <Input placeholder="文章标题" maxLength={500} value={title} onChange={event => setTitle(event.target.value)}
             disabled={creating || !!pendingCreate.current}/>
      <Button type="primary" loading={creating} disabled={!createScope && !pendingCreate.current}
              onClick={() => void create()}>{pendingCreate.current ? '用原请求重试' : '新建文章'}</Button>
    </Space>
    {folderError && <Alert type="warning" title={folderError} showIcon/>}
    <div className="min-h-0 flex-1 overflow-y-auto">
      <div className="flex flex-wrap gap-4">
        {items.map(article => <Card key={article.articleId} hoverable style={{width: 240}}
                                    cover={renderCover(article.cover ?? undefined, article.title)}>
          <Button type="link" onClick={() => onOpen(article.articleId)}>{article.title || '未命名文章'}</Button>
          <div className="text-xs text-gray-500">
            {options.find(option => option.value === scopeKey(article.scope))?.label ?? article.scope.workspaceId}
          </div>
        </Card>)}
      </div>
      {!loading && items.length === 0 && <Empty description="本页没有可读文章"/>}
      {loading && <Spin/>}
      {cursor && <Button disabled={loading} onClick={() => load(cursor)}>加载更多</Button>}
    </div>
  </div>;
}
