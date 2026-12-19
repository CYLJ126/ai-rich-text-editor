import {articleRandomId} from '@/services/arte-article/browserCrypto';
import {ReadOutlined} from '@ant-design/icons';
import {Alert, Button, Card, Drawer, Empty, Input, Modal, Segmented, Select, Space, Spin, Typography} from 'antd';
import {useEffect, useRef, useState} from 'react';
import {ArticleInbox} from '@/features/article/governance/ArticleInbox';
import ArticleTemplatePicker from '@/features/article/governance/ArticleTemplatePicker';
import {useWorkspaceManagement} from '@/features/workspace/useWorkspace';
import {readWorkspaceSelection, rememberWorkspaceSelection} from '@/features/workspace/workspaceSelection';
import {useDefaultWorkspace} from '@/features/workspace/useDefaultWorkspace';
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
import {type FeedView, getJoinPreview, listOrganizedArticles, resource} from '@/services/arte-article/organization';
import {ArticleWorkspaceCollaboration, type WorkspaceArticlePanel} from './ArticleWorkspaceCollaboration';
import {type ArticleMatch, searchArticles, type SearchMode} from '@/services/arte-article/search';
import {ArticleProjectionPanel} from './ArticleProjectionPanel';
import {ArticleOrganizationPanel} from './ArticleOrganizationPanel';
import {describeRecipient} from './ArticleSharingPanel';
import {ArticleAttachmentCover} from './ArticleAttachmentCover';
import {ArticleWorkspacePicker} from './ArticleWorkspacePicker';

interface Creation {
  key: string;
  scope: ArticleScope;
  title: string;
  nodeId: string;
  folderId?: string;
  sharingConfirmation?: string;
}

export interface ArticleFeedBookmark {
  queryKey: string;
  pages: number;
  scrollTop: number;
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

export function ArticleWritingHome({
                                     onOpen,
                                     subjectId,
                                     userId,
                                     filter: selectedFilter,
                                     onFilter,
                                     organization,
                                     governance,
                                     collaboration,
                                     distributedImport,
                                     keywordSearch,
                                     esProjection,
                                     keyword = '',
                                     onKeyword,
                                     searchMode = 'SQL',
                                     onSearchMode,
                                     view,
                                     onView,
                                     tag,
                                     onTag,
                                     bookmark,
                                     onBookmark
                                   }: {
  onOpen: (articleId: string, nodeId?: string) => void;
  subjectId: string;
  userId: string;
  filter?: ArticleScope | null;
  onFilter: (scope: ArticleScope | null) => void;
  organization: boolean;
  governance?: boolean;
  collaboration?: boolean;
  distributedImport?: boolean;
  keywordSearch?: boolean;
  esProjection?: boolean;
  keyword?: string;
  onKeyword?: (keyword: string) => void;
  searchMode?: SearchMode;
  onSearchMode?: (mode: SearchMode) => void;
  view: FeedView;
  onView: (view: FeedView) => void;
  tag?: string;
  onTag: (tag?: string) => void;
  bookmark?: ArticleFeedBookmark;
  onBookmark: (value: ArticleFeedBookmark) => void;
}) {
  const [workspacePanel, setWorkspacePanel] = useState<WorkspaceArticlePanel | 'projection'>();
  const [panelScope, setPanelScope] = useState<ArticleScope>();
  const [modal, modalContext] = Modal.useModal();
  const createKey = `arte-article-create:v1:${JSON.stringify(subjectId)}`;
  const [recovered] = useState(() => recoverCreation(createKey));
  const pendingCreate = useRef(recovered);
  const credential = useRef(currentAiCredential());
  const directory = useWorkspaceManagement(userId);
  const filterPurpose = 'article-writing-filter-scope';
  const creationPurpose = 'article-writing-create-scope';
  const notificationPurpose = 'article-writing-notification-scope';
  const recentScope = readWorkspaceSelection(userId, 'recentWorkspace') ?? directory.preference?.lastScope;
  const filterDefault = useDefaultWorkspace({userId, available: directory.records, preference: directory.preference,
    recent: [readWorkspaceSelection(userId, filterPurpose), recentScope],
    readOutsideDirectory: selectedFilter === undefined && directory.loaded});
  const filter = selectedFilter === null ? undefined : selectedFilter ?? filterDefault?.scope;
  const [createScope, setCreateScope] = useState(recovered ? scopeKey(recovered.scope) : undefined);
  const createDefault = useDefaultWorkspace({userId, available: directory.records, preference: directory.preference,
    recent: [readWorkspaceSelection(userId, creationPurpose), recentScope], writableOnly: true, readOutsideDirectory: directory.loaded});
  const defaultCreateScope = createDefault?.scope;
  const [title, setTitle] = useState(recovered?.title ?? '');
  const [folderId, setFolderId] = useState(recovered?.folderId);
  const [folders, setFolders] = useState<{ id: string; name: string }[]>([]);
  const [folderCursor, setFolderCursor] = useState<string | null>(null);
  const [folderLoading, setFolderLoading] = useState(false);
  const [folderError, setFolderError] = useState('');
  const [searchInput, setSearchInput] = useState(keyword);
  const [matches, setMatches] = useState<Record<string, ArticleMatch>>({});
  const [scanLimited, setScanLimited] = useState(false);
  const [usedMode, setUsedMode] = useState<SearchMode>();
  const [items, setItems] = useState<ArticleSummary[]>([]);
  const [cursor, setCursor] = useState<string | null>(null);
  const [loading, setLoading] = useState(true);
  const [creating, setCreating] = useState(false);
  const [error, setError] = useState('');
  const [tagInput, setTagInput] = useState(tag ?? '');
  const [templateScope, setTemplateScope] = useState<ArticleScope>();
  const [inboxOpen, setInboxOpen] = useState(false);
  const [inboxScope, setInboxScope] = useState<ArticleScope>();
  const noticeDefault = useDefaultWorkspace({userId, available: directory.records, preference: directory.preference,
    recent: [readWorkspaceSelection(userId, notificationPurpose), recentScope], readOutsideDirectory: inboxOpen && directory.loaded});
  const noticeScope = inboxScope ?? noticeDefault?.scope;
  const workspaces = [...new Map([...directory.records, ...[filterDefault, createDefault, noticeDefault].filter(item => item !== undefined)]
    .map(item => [scopeKey(item.scope), item])).values()];
  const [organizeScope, setOrganizeScope] = useState<ArticleScope>();
  const [selectOrganization, setSelectOrganization] = useState(false);
  const createInFlight = useRef(false);
  const work = useRef<AbortController | undefined>(undefined);
  const folderWork = useRef<AbortController | undefined>(undefined);
  const alive = useRef(true);
  const pages = useRef(0);
  const scroll = useRef<HTMLDivElement | null>(null);
  const queryKey = JSON.stringify([filter, view, tag, keyword, searchMode]);
  const restore = useRef(bookmark);
  const restoreTop = useRef<number | undefined>(undefined);

  useEffect(() => {
    alive.current = true;
    return () => {
      alive.current = false;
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
    const position = !next && restore.current?.queryKey === queryKey ? restore.current : undefined;
    const read = async (cursor?: string) => {
      const query = {...allAccessibleArticles(), workspaceFilters: filter ? [filter] : [], cursor};
      if (keywordSearch && keyword) {
        const result = await searchArticles({...query, keyword, mode: searchMode, view, tag}, controller.signal);
        return {...result, items: result.items.map(item => item.article), matches: result.items};
      }
      const result = await (organization ? listOrganizedArticles(query, view, tag, controller.signal)
        : listWritingArticles(query, controller.signal));
      return {...result, matches: [], scanLimited: false, mode: undefined};
    };
    const collect = async () => {
      const records: ArticleSummary[] = [];
      let cursor: string | null = next ?? null;
      let count = 0;
      let scanLimited = false;
      let mode: SearchMode | undefined;
      const found: Record<string, ArticleMatch> = {};
      do {
        const result = await read(cursor ?? undefined);
        records.push(...result.items);
        result.matches.forEach(item => {
          found[item.article.articleId] = item;
        });
        scanLimited = result.scanLimited;
        mode = result.mode;
        cursor = result.nextCursor;
        count++;
      } while (cursor && position && count < position.pages && !controller.signal.aborted);
      return {records, cursor, count, found, scanLimited, mode};
    };
    collect().then(result => {
      if (controller.signal.aborted) return;
      if (!next) restore.current = undefined;
      pages.current = next ? pages.current + result.count : result.count;
      restoreTop.current = position?.scrollTop;
      setItems(current => next ? [...current, ...result.records] : result.records);
      setCursor(result.cursor);
      setMatches(current => next ? {...current, ...result.found} : result.found);
      setScanLimited(result.scanLimited);
      setUsedMode(result.mode);
    }).catch(error => {
      if (!controller.signal.aborted) setError(error instanceof Error ? error.message : '文章加载失败');
    }).finally(() => {
      if (!controller.signal.aborted) setLoading(false);
    });
  };

  useEffect(() => {
    if (scroll.current && restoreTop.current !== undefined) {
      scroll.current.scrollTop = restoreTop.current;
      restoreTop.current = undefined;
    }
  }, [items]);

  const openArticle = (id: string, nodeId?: string) => {
    onBookmark({queryKey, pages: pages.current, scrollTop: scroll.current?.scrollTop ?? 0});
    onOpen(id, nodeId);
  };

  useEffect(() => {
    setItems([]);
    setCursor(null);
    load();
    return () => work.current?.abort();
    // The selected scope is identified by its stable key.
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [filter, organization, view, tag, keywordSearch, keyword, searchMode]);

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
    if (!workspace || workspace.state !== 0) return;
    setCreateScope(key);
    setFolderId(undefined);
    setFolders([]);
    setFolderCursor(null);
    rememberWorkspaceSelection(userId, creationPurpose, workspace.scope);
    loadFolders(workspace.scope);
  };

  const defaultCreateKey = defaultCreateScope && scopeKey(defaultCreateScope);
  useEffect(() => {
    if (directory.loaded && !createScope && !pendingCreate.current && defaultCreateKey) selectDestination(defaultCreateKey);
  }, [createScope, defaultCreateKey, directory.loaded]);

  const create = async () => {
    if (createInFlight.current || credential.current !== currentAiCredential()) return;
    const workspace = workspaces.find(item => scopeKey(item.scope) === createScope);
    const retrying = !!pendingCreate.current;
    const pending: Creation | undefined = pendingCreate.current ?? (workspace && {
      scope: workspace.scope, title, folderId, key: articleRandomId(), nodeId: articleRandomId(),
    });
    if (!pending) return;
    if (!retrying && organization && pending.folderId) {
      createInFlight.current = true;
      setCreating(true);
      try {
        const impact = await getJoinPreview(resource(pending.scope, 'article-folder', pending.folderId));
        if (impact.recipients.length) {
          const approved = await modal.confirm({
            title: '确认可能新增的读者',
            content: impact.recipients.map(describeRecipient).join('、'),
            okText: '确认新建',
          });
          if (!approved) return;
          pending.sharingConfirmation = impact.confirmation;
        }
      } catch (failure) {
        if (alive.current) setError(failure instanceof Error ? failure.message : '无法确认目录共享规则');
        return;
      } finally {
        createInFlight.current = false;
        if (alive.current) setCreating(false);
      }
      if (!alive.current || credential.current !== currentAiCredential()) return;
    }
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
      }, pending.key, pending.folderId, pending.sharingConfirmation);
      pendingCreate.current = undefined;
      try {
        localStorage.removeItem(createKey);
      } catch { /* Storage was unavailable. */
      }
      if (alive.current && credential.current === currentAiCredential()) openArticle(result.value.articleId);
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
    {modalContext}
    <Typography.Title level={2}><ReadOutlined className="mr-2"/>文章主页</Typography.Title>
    {error && <Alert type="error" title={error} showIcon/>}
    <Space wrap>
      <Select placeholder="全部空间" allowClear value={filter && scopeKey(filter)}
              onChange={key => {
                const selected = workspaces.find(workspace => scopeKey(workspace.scope) === key);
                if (selected) rememberWorkspaceSelection(userId, filterPurpose, selected.scope);
                onFilter(selected?.scope ?? null);
              }}
              options={filter && !options.some(option => option.value === scopeKey(filter))
                ? [...options, {label: filter.workspaceId, value: scopeKey(filter), disabled: false}] : options}
              style={{minWidth: 200}}/>
      <Button onClick={() => load()} disabled={loading}>刷新</Button>
      {keywordSearch && <>
        <Input.Search aria-label="搜索文章标题和正文" placeholder="搜索标题和正文" maxLength={100} allowClear
                      value={searchInput} onChange={event => {
          setSearchInput(event.target.value);
          if (!event.target.value) onKeyword?.('');
        }} onSearch={value => onKeyword?.(value.trim())} style={{width: 250}}/>
        {esProjection && <Select aria-label="文章检索方式" value={searchMode} onChange={onSearchMode}
                                 options={[{value: 'SQL', label: '数据库检索'}, {
                                   value: 'INDEXED',
                                   label: '索引检索'
                                 }]}/>}
        {esProjection && <Button onClick={() => {
          setPanelScope(filter);
          setWorkspacePanel('projection');
        }}>索引管理</Button>}
      </>}
      {organization &&
        <Button onClick={() => filter ? setOrganizeScope(filter) : setSelectOrganization(true)}>目录与集合</Button>}
      {governance && <Button onClick={() => {
        setInboxScope(filter);
        setInboxOpen(true);
      }}>文章通知</Button>}
      {collaboration && <>
        <Button onClick={() => {
          setPanelScope(filter);
          setWorkspacePanel('import');
        }}>导入</Button>
        <Button onClick={() => {
          setPanelScope(filter);
          setWorkspacePanel('trash');
        }}>文章回收站</Button>
        <Button onClick={() => {
          setPanelScope(filter);
          setWorkspacePanel('policy');
        }}>交付政策</Button>
      </>}
      {directory.nextCursor && !directory.cursorExpired && <Button loading={directory.loading}
        onClick={() => void directory.loadMore()}>更多工作空间</Button>}
      {(directory.error != null || directory.cursorExpired) && <Button onClick={() => void directory.load()}>重新读取工作空间</Button>}
    </Space>
    {organization && <Space wrap>
      <Segmented value={view} onChange={onView}
                 options={[{value: 'ALL', label: '全部'}, {value: 'CREATED', label: '我的创建'},
                   {value: 'SHARED', label: '与我共享'}, {value: 'RECENT', label: '最近阅读'},
                   {value: 'FAVORITES', label: '收藏'}]}/>
      <Input.Search placeholder="按标签筛选" allowClear value={tagInput} onChange={event => {
        setTagInput(event.target.value);
        if (!event.target.value) onTag(undefined);
      }} onSearch={value => onTag(value.trim() || undefined)} maxLength={100}/>
    </Space>}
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
      {governance && <Button disabled={!createScope || creating || !!pendingCreate.current} onClick={() => {
        const selected = workspaces.find(item => scopeKey(item.scope) === createScope);
        if (selected) setTemplateScope(selected.scope);
      }}>从模板新建</Button>}
      {templateScope && <ArticleTemplatePicker scope={templateScope} subjectId={subjectId} initialTitle={title}
                                               onClose={() => setTemplateScope(undefined)} onCreate={id => {
        setTemplateScope(undefined);
        openArticle(id);
      }}/>}
    </Space>
    {folderError && <Alert type="warning" title={folderError} showIcon/>}
    <div ref={scroll} className="min-h-0 flex-1 overflow-y-auto">
      <div className="flex flex-wrap gap-4">
        {items.map(article => <Card key={article.articleId} hoverable style={{width: 240}}
                                    cover={<ArticleAttachmentCover article={article}/>}>
          <Button type="link"
                  onClick={() => openArticle(article.articleId, matches[article.articleId]?.nodeId ?? undefined)}>{article.title || '未命名文章'}</Button>
          <div className="text-xs text-gray-500">
            {options.find(option => option.value === scopeKey(article.scope))?.label ?? article.scope.workspaceId}
          </div>
          {matches[article.articleId]?.excerpt &&
            <p className="mt-2 line-clamp-3 text-sm">{matches[article.articleId].excerpt}</p>}
        </Card>)}
      </div>
      {!loading && items.length === 0 && !cursor &&
        <Empty description={keyword ? '没有匹配的可读文章' : '没有可读文章'}/>}
      {loading && <Spin/>}
      {scanLimited && <Typography.Text type="secondary">已达到本页扫描范围，可继续查找。</Typography.Text>}
      {keyword && usedMode === 'SQL' && searchMode === 'INDEXED' &&
        <Typography.Text type="secondary">索引暂不可用，已使用数据库检索。</Typography.Text>}
      {cursor && <Button disabled={loading} onClick={() => load(cursor)}>加载更多</Button>}
    </div>
    {selectOrganization && <ArticleWorkspacePicker userId={userId} workspaces={[]} title="选择要管理的工作空间"
      purpose="article-writing-organization-scope" onClose={() => setSelectOrganization(false)} onSelect={workspace => {
        setOrganizeScope(workspace.scope);
        setSelectOrganization(false);
      }}/>}
    {organizeScope && <ArticleOrganizationPanel scope={organizeScope} onOpen={openArticle}
                                                collaboration={collaboration}
                                                onClose={() => setOrganizeScope(undefined)}/>}
    {inboxOpen && <Drawer open title="文章通知" onClose={() => setInboxOpen(false)}>
      <Space vertical className="w-full">
        <Select className="w-full" aria-label="通知工作空间" placeholder="选择通知工作空间" options={options}
                value={noticeScope && scopeKey(noticeScope)} onChange={key => {
                  const workspace = workspaces.find(item => scopeKey(item.scope) === key);
                  if (workspace) {
                    rememberWorkspaceSelection(userId, notificationPurpose, workspace.scope);
                    setInboxScope(workspace.scope);
                  }
                }}/>
        {noticeScope &&
          <ArticleInbox key={scopeKey(noticeScope)} scope={noticeScope} subjectId={subjectId} onOpenArticle={id => {
            setInboxOpen(false);
            openArticle(id);
          }}/>}
      </Space>
    </Drawer>}
    {workspacePanel && !panelScope &&
      <ArticleWorkspacePicker userId={userId} workspaces={[]} title="选择工作空间" purpose={`article-writing-${workspacePanel}-scope`}
                              onClose={() => setWorkspacePanel(undefined)} onSelect={workspace => setPanelScope(workspace.scope)}/>}
    {workspacePanel === 'projection' && panelScope &&
      <ArticleProjectionPanel scope={panelScope} onClose={() => setWorkspacePanel(undefined)}/>}
    {workspacePanel && workspacePanel !== 'projection' && panelScope &&
      <ArticleWorkspaceCollaboration kind={workspacePanel} scope={panelScope}
                                                                    distributedImport={distributedImport}
                                                                    close={() => {
                                                                      setWorkspacePanel(undefined);
                                                                      if (workspacePanel === 'trash') load();
                                                                    }} onImported={load} onOpen={id => {
      setWorkspacePanel(undefined);
      openArticle(id);
    }}/>}
  </div>;
}
