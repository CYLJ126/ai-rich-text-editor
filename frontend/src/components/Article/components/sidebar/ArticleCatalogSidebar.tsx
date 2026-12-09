import ArticleTooltip from '@/components/Article/components/ArticleTooltip';
import {
  DownOutlined,
  FileTextOutlined,
  FolderOpenOutlined,
  FolderOutlined,
  GlobalOutlined,
  LockOutlined,
  RightOutlined,
  SearchOutlined,
  ShareAltOutlined,
  TeamOutlined,
} from '@ant-design/icons';
import {infiniteQueryOptions, type InfiniteData, useInfiniteQuery, useQuery, useQueryClient} from '@tanstack/react-query';
import {Button, Input, Tag} from 'antd';
import {type ReactNode, useCallback, useEffect, useId, useRef, useState} from 'react';
import type {WorkspaceSelection} from '@/components/Workspace';
import {sameScope} from '@/features/ai/storage';
import {useWorkspaceDirectory} from '@/features/workspace/useWorkspace';
import {AiApiError} from '@/services/arte-ai/request';
import {readAddress} from '@/services/arte-article/collaboration';
import type {ArticleScope} from '@/services/arte-article/contract';
import {
  articleFolderPageSize,
  type Folder,
  getFolderPath,
  listDetachedCatalog,
  listFolders
} from '@/services/arte-article/organization';
import {searchPublicArticles} from '@/services/arte-article/search';
import type {ArticleSummary, ArticleTarget} from '@/services/arte-article/writing';
import {getWorkspace, type WorkspaceView} from '@/services/platform/workspace';
import {i18nText} from '@/utils/i18n';
import type {ArticleSearchFolder} from '../../ArticleSearchFolderPicker';
import {useCatalogTitle} from '../../ArticleSidebarLayout';
import {
  ArticleCatalogActions,
  type CatalogAction,
  CatalogActionMenu,
  type CatalogChange,
  type CatalogItem,
  type CatalogRequest
} from './ArticleCatalogActions';
import {
  articleTarget,
  catalogPermission,
  entryChecks,
  folderTarget,
  rootChecks,
  useCatalogAccess,
  workspaceTarget
} from './catalogAccess';
import {type CatalogDragItem, useArticleCatalogDrag} from './useArticleCatalogDrag';
import styles from './ArticleCatalogSidebar.module.css';

type SearchFolder = (selection: ArticleSearchFolder, workspace: WorkspaceSelection) => void;

interface Props {
  userId: string;
  active: boolean;
  currentArticle?: ArticleTarget;
  onOpenArticle: (article: ArticleTarget) => void;
  onSearchFolder?: SearchFolder;
  collaboration?: boolean;
  governance?: boolean;
  canChangeArticle?: (article: ArticleTarget) => boolean;
  currentArticleVersion?: (article: ArticleTarget) => number | undefined;
  onArticleChanged?: (change: CatalogChange) => void;
}

const homeLabel = (id: string) => i18nText(`app.article.article.articlehome.${id}`);
const catalogLabel = (id: string, values?: Record<string, string>) => i18nText(`app.article.sidebar.catalog.${id}`, values);
const detachedLabel = () => catalogLabel('detached');
const publicLabel = (id: string) => i18nText(`app.article.sidebar.catalog.public.${id}`);
const detachedKey = (userId: string) => ['article-catalog', userId, 'detached'];
const scopeKey = ({tenantId, workspaceId}: ArticleScope) => JSON.stringify([tenantId, workspaceId]);
const branchKey = (scope: ArticleScope, id: string | null) => JSON.stringify([scope.tenantId, scope.workspaceId, id]);
const isHidden = (error: unknown) => error instanceof AiApiError &&
  ([403, 404].includes(error.httpStatus) || error.code === 'NOT_FOUND');
const loginExpired = (error: unknown) => error instanceof AiApiError && error.httpStatus === 401;
const collaboratorsKey = 'collaborators';
type Allows = ReturnType<typeof useCatalogAccess>['allows'];

function catalogBranchQuery(userId: string, scope: ArticleScope, id: string | null) {
  return infiniteQueryOptions({
    queryKey: ['article-catalog', userId, branchKey(scope, id)],
    initialPageParam: 1,
    queryFn: ({pageParam, signal}) => listFolders(scope, id, pageParam, signal),
    getNextPageParam: (last, _pages, page) =>
      last.folders.length === articleFolderPageSize || last.articles.length === articleFolderPageSize ? page + 1 : undefined,
    staleTime: 15_000,
    refetchOnWindowFocus: 'always',
    retry: false,
  });
}

function workspaceLabel(workspace: WorkspaceView, mine: boolean) {
  const {identity} = workspace;
  const host = identity?.personalHostName;
  const systemName = workspace.name === '个人空间';
  if (mine) return systemName ? catalogLabel('myPersonal') : workspace.name;
  if (identity?.systemPersonalWorkspace && systemName && host) return catalogLabel('theirPersonal', {host});
  return workspace.name;
}

function workspaceDetails(workspace: WorkspaceView, name: string, mine: boolean) {
  const {identity} = workspace;
  const organization = identity?.tenantType === 1 ? identity.tenantName : undefined;
  const role = mine ? undefined : catalogLabel(`role.${workspace.currentRole}`);
  let ownership = organization;
  if (mine) {
    const personal = catalogLabel('myPersonal');
    ownership = name !== personal ? personal : undefined;
  } else if (identity?.hostedByMe) ownership = catalogLabel('hostedByMe');
  else if (identity?.tenantType === 0) {
    const host = identity.personalHostName;
    if (!host) ownership = catalogLabel('unknownHost');
    else if (name === workspace.name) ownership = catalogLabel('hostedBy', {host});
  }
  const description = [ownership, role, workspace.state !== 0 ? catalogLabel('readOnly') : undefined]
    .filter(Boolean).join(' · ');
  return {organization, role, description};
}

export default function ArticleCatalogSidebar(props: Props) {
  const {userId, active, currentArticle} = props;
  const client = useQueryClient();
  const [operation, setOperation] = useState<CatalogRequest>();
  const directory = useWorkspaceDirectory(userId);
  const scope = currentArticle?.scope;
  const personalScope = directory.preference?.defaultScope ?? directory.records.find(workspace => workspace.defaultWorkspace)?.scope;
  const workspaces = new Map<string, WorkspaceView>(directory.records.map(workspace => [scopeKey(workspace.scope), workspace]));
  if (directory.current) {
    const key = scopeKey(directory.current.scope);
    const listed = workspaces.get(key);
    if (!listed || directory.current.version > listed.version) workspaces.set(key, directory.current);
  }
  const personalKey = personalScope && scopeKey(personalScope);
  const currentKey = scope && scopeKey(scope);
  const [recentOutsidePage, setRecentOutsidePage] = useState<ArticleScope>();
  const outsidePage = !!currentKey && currentKey !== personalKey && !workspaces.has(currentKey);
  useEffect(() => {
    if (active && outsidePage && scope) setRecentOutsidePage(scope);
  }, [active, outsidePage, scope]);
  const locatedScope = outsidePage ? scope : recentOutsidePage;
  const locatedKey = locatedScope && scopeKey(locatedScope);
  const ownWorkspace = useCatalogWorkspace(userId, personalScope, active && !!personalKey && !workspaces.has(personalKey));
  const articleWorkspace = useCatalogWorkspace(userId, locatedScope,
    active && !!locatedKey && locatedKey !== personalKey && !workspaces.has(locatedKey));
  for (const query of [ownWorkspace, articleWorkspace]) {
    if (query.isSuccess && !workspaces.has(scopeKey(query.data.scope))) workspaces.set(scopeKey(query.data.scope), query.data);
  }
  const own = [...workspaces.values()].filter(workspace =>
    sameScope(workspace.scope, personalScope) || workspace.identity?.hostedByMe)
    .sort((a, b) => Number(sameScope(b.scope, personalScope)) - Number(sameScope(a.scope, personalScope)));
  const collaborators = [...workspaces.values()].filter(workspace =>
    !sameScope(workspace.scope, personalScope) && !workspace.identity?.hostedByMe);
  const inCollaboration = !!scope && collaborators.some(workspace => sameScope(workspace.scope, scope));
  const rootAccess = useCatalogAccess(userId, active, [[...workspaces.values()]
    .filter(workspace => workspace.state === 0).flatMap(workspace => rootChecks(workspace.scope))]);
  const location = useQuery({
    queryKey: ['article-catalog-position', userId, scope && scopeKey(scope), currentArticle?.articleId],
    enabled: active && !!currentArticle,
    queryFn: async ({signal}) => {
      if (!currentArticle) throw new Error('Missing current article');
      const path = await getFolderPath(currentArticle, signal);
      const ids = [null, ...path.map(folder => folder.id)];
      for (let start = 0; start < ids.length; start += 4) {
        signal.throwIfAborted();
        await Promise.all(ids.slice(start, start + 4).map(id =>
          client.prefetchInfiniteQuery(catalogBranchQuery(userId, currentArticle.scope, id))));
      }
      signal.throwIfAborted();
      return path;
    },
    retry: false,
  });
  const [opened, setOpened] = useState<ReadonlyMap<string, boolean>>(new Map());
  const [detachedOpen, setDetachedOpen] = useState(false);
  const toggle = useCallback((key: string, open: boolean) => {
    setOpened(previous => {
      if (previous.get(key) === open) return previous;
      return new Map(previous).set(key, open);
    });
  }, []);

  function refreshCatalog(change?: CatalogChange) {
    if (change) props.onArticleChanged?.(change);
    for (const key of ['article-catalog', 'article-catalog-access', 'article-catalog-position', 'article-home']) {
      void client.invalidateQueries({queryKey: [key, userId]});
    }
  }

  const drag = useArticleCatalogDrag({
    canChangeArticle: props.canChangeArticle, currentArticleVersion: props.currentArticleVersion,
    onChanged: refreshCatalog,
    onArticleReordered: (target, {parentId, side, anchorId}) => {
      const query = {queryKey: ['article-catalog', userId, branchKey(target.scope, parentId)], exact: true};
      // A read started before the write may still contain the previous order.
      void client.cancelQueries(query, {revert: false});
      type Contents = Awaited<ReturnType<typeof listFolders>>;
      const data = client.getQueryData<InfiniteData<Contents>>(query.queryKey);
      const articles = data?.pages.flatMap(page => page.articles) ?? [];
      const source = articles.find(article => article.articleId === target.articleId);
      const siblings = articles.filter(article => article.articleId !== target.articleId);
      const anchor = siblings.findIndex(article => article.articleId === anchorId);
      const lastPage = data?.pages.at(-1);
      // Dropping onto the folder appends at the end, which can be outside the loaded pages.
      if (!data || !source || (side === 'INSIDE'
        ? lastPage?.articles.length === articleFolderPageSize : anchor < 0)) {
        void client.invalidateQueries(query);
        return;
      }
      const index = side === 'INSIDE' ? siblings.length : anchor + Number(side === 'AFTER');
      siblings.splice(index, 0, source);
      let offset = 0;
      const pages = data.pages.map(page => {
        const start = offset;
        offset += page.articles.length;
        return {...page, articles: siblings.slice(start, offset)};
      });
      client.setQueryData(query.queryKey, {...data, pages});
      void client.invalidateQueries({...query, refetchType: 'none'});
      void client.invalidateQueries({queryKey: ['article-home', userId]});
    },
    onOpenFolder: (scope, folderId) => toggle(branchKey(scope, folderId), true)
  });

  const autoPath = location.isError ? undefined : location.data;
  const workspaceKey = scope && branchKey(scope, null);
  useEffect(() => {
    if (!active || !workspaceKey || !autoPath?.length) return;
    setOpened(previous => {
      const next = new Map(previous).set(workspaceKey, true);
      for (const folder of autoPath) next.set(branchKey(folder.scope, folder.id), true);
      return next;
    });
  }, [active, autoPath, workspaceKey]);
  useEffect(() => {
    if (inCollaboration) toggle(collaboratorsKey, true);
  }, [inCollaboration, currentKey, toggle]);

  const renderWorkspace = (workspace: WorkspaceView) => {
    const mine = sameScope(workspace.scope, personalScope);
    const name = workspaceLabel(workspace, mine);
    return <CatalogBranch key={scopeKey(workspace.scope)} {...props} scope={workspace.scope} workspace={workspace}
                          workspaceName={name} details={workspaceDetails(workspace, name, mine)}
                          defaultExpanded={mine} rootAllows={rootAccess.allows}
                          dragRow={workspace.state === 0 ? drag.rowProps : undefined}
                          onAction={setOperation} path={[]} opened={opened} onToggle={toggle}
                          autoPath={sameScope(workspace.scope, scope) ? autoPath : undefined}/>;
  };
  const collaborationOpen = opened.get(collaboratorsKey) ?? false;

  return <nav className={styles.catalog} aria-label={i18nText('app.article.basicwriting.373c02f4')}>
    {drag.holder}
    {drag.error && <div className={styles.status} role="alert">
      {drag.error}
      {drag.pending && <button className={styles.statusButton} type="button" onClick={drag.retry}>重试原操作</button>}
    </div>}
    <ul className={styles.list}>
      {own.map(renderWorkspace)}
    </ul>
    {!!collaborators.length && <CatalogGroup name={catalogLabel('collaborators')} icon={<TeamOutlined/>}
                                              open={collaborationOpen} onToggle={() => toggle(collaboratorsKey, !collaborationOpen)}>
      <ul className={styles.children}>{collaborators.map(renderWorkspace)}</ul>
    </CatalogGroup>}
    {rootAccess.failed && <AccessRetry retry={rootAccess.retry}/>}
    {directory.loading && <div className={styles.status} role="status">{homeLabel('searchOptionsLoading')}</div>}
    {!directory.loading && !!directory.error &&
      <CatalogLoadError error={directory.error} retry={() => void directory.load()} workspace/>}
    {!directory.loading && !directory.error && directory.nextCursor &&
      <button type="button" className={styles.statusButton}
              onClick={() => void directory.loadMore()}>{homeLabel('moreWorkspaces')}</button>}
    {personalKey && !workspaces.has(personalKey) && ownWorkspace.isError &&
      <CatalogLoadError error={ownWorkspace.error} retry={() => void ownWorkspace.refetch()} workspace/>}
    {!workspaces.size && !directory.loading && !directory.error && !directory.nextCursor &&
      !ownWorkspace.isFetching && !ownWorkspace.isError &&
      <div className={styles.status}>{catalogLabel('noWorkspaces')}</div>}
    <DetachedCatalog {...props} open={detachedOpen} onToggleOpen={() => setDetachedOpen(value => !value)}
                     opened={opened} onToggle={toggle} autoPath={autoPath} onAction={setOperation}/>
    <PublicCatalog/>
    {operation && <ArticleCatalogActions request={operation} close={() => setOperation(undefined)}
                                         canChangeArticle={props.canChangeArticle} onCopy={props.onOpenArticle}
                                         onChanged={refreshCatalog}/>}
  </nav>;
}

function useCatalogWorkspace(userId: string, scope: ArticleScope | undefined, enabled: boolean) {
  return useQuery({
    queryKey: ['article-catalog-workspace', userId, scope && scopeKey(scope)],
    enabled, retry: false,
    queryFn: async ({signal}) => {
      if (!scope) throw new Error('Missing workspace scope');
      const {body} = await getWorkspace(scope, {signal});
      if (!sameScope(scope, body.data.scope)) throw new Error('Catalog workspace does not match the requested scope');
      return body.data;
    },
  });
}

interface BranchProps extends Props {
  scope: ArticleScope;
  workspace?: WorkspaceView;
  workspaceName?: string;
  details?: ReturnType<typeof workspaceDetails>;
  defaultExpanded?: boolean;
  rootAllows: Allows;
  entryAllows?: Allows;
  parentEditable?: boolean;
  path: Folder[];
  opened: ReadonlyMap<string, boolean>;
  onToggle: (key: string, open: boolean) => void;
  onAction: (request: CatalogRequest) => void;
  autoPath?: Folder[];
  dragRow?: ReturnType<typeof useArticleCatalogDrag>['rowProps'];
}

function CatalogGroup({name, icon, open, onToggle, children}: {
  name: string;
  icon: ReactNode;
  open: boolean;
  onToggle: () => void;
  children: ReactNode;
}) {
  return <div className={styles.group}>
    <button type="button" className={styles.node} aria-expanded={open} onClick={onToggle}>
      <span className={styles.arrow} aria-hidden>{open ? <DownOutlined/> : <RightOutlined/>}</span>
      <span className={styles.folderIcon} aria-hidden>{icon}</span>
      <span className={styles.name}>{name}</span>
    </button>
    {open && children}
  </div>;
}

function AccessRetry({retry}: {retry: () => void}) {
  return <button className={styles.statusButton} type="button" onClick={retry}>{catalogLabel('accessCheckFailed')}</button>;
}

function DetachedCatalog({open, onToggleOpen, opened, onToggle, autoPath, ...props}: Props & {
  open: boolean;
  onToggleOpen: () => void;
  opened: BranchProps['opened'];
  onToggle: BranchProps['onToggle'];
  onAction: BranchProps['onAction'];
  autoPath?: Folder[];
}) {
  const client = useQueryClient();
  const pages = useInfiniteQuery({
    queryKey: detachedKey(props.userId),
    enabled: props.active && open,
    initialPageParam: undefined as string | undefined,
    queryFn: ({pageParam, signal}) => listDetachedCatalog(pageParam, signal),
    getNextPageParam: last => last.nextCursor ?? undefined,
    retry: false,
  });
  const data = pages.isError && (isHidden(pages.error) || loginExpired(pages.error)) ? [] : pages.data?.pages ?? [];
  const folders = new Map(data.flatMap(page => page.folders).map(folder => [branchKey(folder.scope, folder.id), folder]));
  const articles = new Map(data.flatMap(page => page.articles).map(article => [branchKey(article.scope, article.articleId), article]));
  const first = autoPath?.[0];
  const scopes = new Map([...folders.values(), ...articles.values()].map(item => [scopeKey(item.scope), item.scope]));
  const access = useCatalogAccess(props.userId, props.active && open, [
    [...scopes.values()].flatMap(rootChecks),
    ...data.map(page => entryChecks(page, !!props.collaboration, !!props.governance)),
  ]);

  return <CatalogGroup name={detachedLabel()} icon={<ShareAltOutlined/>} open={open} onToggle={onToggleOpen}>
    <ul className={styles.children}>
      {[...folders].map(([key, folder]) => <CatalogBranch key={key} {...props} scope={folder.scope}
                                                          path={[folder]} opened={opened} onToggle={onToggle}
                                                          entryAllows={access.allows} rootAllows={access.allows}
                                                          autoPath={first?.id === folder.id && sameScope(first.scope, folder.scope) ? autoPath : undefined}/>)}
      {[...articles].map(([key, article]) => <CatalogArticleRow key={key} article={article} active={props.active}
                                                                currentArticle={props.currentArticle}
                                                                onOpenArticle={props.onOpenArticle}
                                                                onAction={props.onAction}
                                                                rootAllows={access.allows} entryAllows={access.allows}
                                                                governance={props.governance}/>)}
      {pages.isFetching && !data.length &&
        <li className={styles.status} role="status">{homeLabel('searchOptionsLoading')}</li>}
      {pages.isError && <li><CatalogLoadError error={pages.error} retry={() => {
          // A continuation can expire while the sidebar stays open. Restart the list on a failed next page.
          void client.resetQueries({queryKey: detachedKey(props.userId), exact: true});
        }}/></li>}
      {access.failed && <li><AccessRetry retry={access.retry}/></li>}
      {!pages.isError && pages.hasNextPage && <li>
        <button type="button" className={styles.statusButton}
                disabled={pages.isFetching} onClick={() => void pages.fetchNextPage({cancelRefetch: false})}>
          {homeLabel(pages.isFetching ? 'searchOptionsLoading' : 'moreFolders')}
        </button>
      </li>}
      {pages.isSuccess && !pages.hasNextPage && !folders.size && !articles.size &&
        <li className={styles.status} role="status">{catalogLabel('noDetached')}</li>}
    </ul>
  </CatalogGroup>;
}

function PublicCatalog() {
  const [open, setOpen] = useState(false);
  const [input, setInput] = useState('');
  const [keyword, setKeyword] = useState('');
  const pages = useInfiniteQuery({
    queryKey: ['public-article-catalog', keyword],
    enabled: !!keyword,
    initialPageParam: undefined as string | undefined,
    queryFn: ({pageParam, signal}) => searchPublicArticles(keyword, pageParam, signal),
    getNextPageParam: page => page.nextCursor ?? undefined,
    refetchOnWindowFocus: false,
    retry: false,
  });
  const results = new Map(pages.data?.pages.flatMap(page => page.items).map(item => [item.publicationId, item]));
  const searchLabel = publicLabel('search');

  return <CatalogGroup name={publicLabel('title')} icon={<GlobalOutlined/>} open={open} onToggle={() => setOpen(value => !value)}>
    <div className={styles.publicContent}>
      <Input.Search size="small" aria-label={searchLabel} placeholder={searchLabel} maxLength={100} allowClear
                    value={input} onChange={event => setInput(event.target.value)}
                    enterButton={<Button aria-label={searchLabel} icon={<SearchOutlined/>}/>}
                    onSearch={value => {
                      const next = value.trim();
                      if (next && next === keyword) void pages.refetch({cancelRefetch: false});
                      else setKeyword(next);
                    }}/>
      {keyword && <>
        <ul className={styles.list}>
          {[...results.values()].map(item => <li key={item.publicationId}>
            <a className={`${styles.node} ${styles.publicResult}`} href={readAddress('publication', item.publicationId)}
               target="_blank" rel="noopener noreferrer">
              <span className={styles.name}>{item.title || i18nText('app.article.sidebar.spacetree.f817a1f4')}</span>
              {item.excerpt && <span className={styles.publicExcerpt}>{item.excerpt}</span>}
            </a>
          </li>)}
        </ul>
        {pages.isFetching && <div className={styles.status} role="status">{homeLabel('searchOptionsLoading')}</div>}
        {pages.isError && <button type="button" className={styles.statusButton} onClick={() => void pages.refetch()}>
          {publicLabel('retry')}
        </button>}
        {pages.isSuccess && !pages.hasNextPage && !results.size &&
          <div className={styles.status} role="status">{publicLabel('empty')}</div>}
        {pages.isSuccess && pages.data.pages.at(-1)?.scanLimited &&
          <div className={styles.status} role="status">{homeLabel('searchLimited')}</div>}
        {!pages.isError && pages.hasNextPage && <button type="button" className={styles.statusButton}
                                                        disabled={pages.isFetching}
                                                        onClick={() => void pages.fetchNextPage({cancelRefetch: false})}>
          {publicLabel('more')}
        </button>}
      </>}
    </div>
  </CatalogGroup>;
}

function CatalogLoadError({error, retry, workspace}: {error: unknown; retry: () => void; workspace?: boolean}) {
  if (loginExpired(error)) return <span className={styles.status} role="status">{catalogLabel('loginExpired')}</span>;
  if (isHidden(error)) return <span className={styles.status} role="status">{catalogLabel('unavailable')}</span>;
  return <button type="button" className={styles.statusButton} onClick={retry}>
    {catalogLabel(workspace ? 'workspaceLoadFailed' : 'loadFailed')}
  </button>;
}

function ReadOnlyMark() {
  return <ArticleTooltip title={catalogLabel('readOnly')}>
    <span className={styles.readOnly} role="img" aria-label={catalogLabel('readOnly')}><LockOutlined aria-hidden/></span>
  </ArticleTooltip>;
}

function CatalogBranch({
                         userId, active, currentArticle, onOpenArticle, onSearchFolder, scope, workspace, workspaceName,
                         details, defaultExpanded, rootAllows, entryAllows, parentEditable, path, opened,
                         onToggle, autoPath, onAction, collaboration, governance, dragRow
                       }: BranchProps) {
  const folder = path.at(-1);
  const describeId = useId();
  const id = folder?.id ?? null;
  const key = branchKey(scope, id);
  const expanded = opened.get(key) ?? !!defaultExpanded;
  const autoChild = autoPath?.[path.length];
  const soughtArticle = autoPath && autoPath.length === path.length ? currentArticle?.articleId : undefined;
  // A null position can also represent a restricted folder. Verify root membership before expanding it.
  const checkingRoot = !folder && !!soughtArticle;
  const pages = useInfiniteQuery({
    ...catalogBranchQuery(userId, scope, id),
    enabled: active && (expanded || checkingRoot),
  });
  const unavailable = pages.isError && (isHidden(pages.error) || loginExpired(pages.error));
  const rows = unavailable ? [] : pages.data?.pages ?? [];
  const access = useCatalogAccess(userId, active && expanded, rows.map(page => entryChecks(page, !!collaboration, !!governance)));
  const folders = new Map(rows.flatMap(page => page.folders).map(item => [item.id, item]));
  const articles = new Map(rows.flatMap(page => page.articles).map(item => [item.articleId, item]));
  const locating = !!((autoChild && !folders.has(autoChild.id)) || (soughtArticle && !articles.has(soughtArticle)));
  const selectedId = currentArticle && sameScope(currentArticle.scope, scope) && articles.has(currentArticle.articleId)
    ? currentArticle.articleId : undefined;
  useEffect(() => {
    if (active && (expanded || checkingRoot) && locating && pages.hasNextPage && !pages.isFetching && !pages.isError) {
      void pages.fetchNextPage({cancelRefetch: false});
    }
  }, [active, expanded, checkingRoot, locating, pages.hasNextPage, pages.isFetching, pages.isError, pages.fetchNextPage]);
  useEffect(() => {
    if (checkingRoot && selectedId) onToggle(key, true);
    // Expand once when the current article is verified; the user can collapse it again afterwards.
  }, [checkingRoot, selectedId, key, onToggle]);
  const name = folder?.name ?? workspaceName;
  const fullPath = [workspaceName ?? detachedLabel(), ...path.map(item => item.name)].join(' / ');
  const editFolder = folder && entryAllows?.(folderTarget(folder), catalogPermission.editFolder);
  const deleteFolder = folder && entryAllows?.(folderTarget(folder), catalogPermission.deleteFolder);
  const createFolder = rootAllows(workspaceTarget(scope), catalogPermission.createFolder);
  const item: CatalogItem = folder ? {kind: 'folder', folder} : {kind: 'workspace', scope, name: name ?? ''};
  const actions: CatalogAction[] = [];
  if (!unavailable) {
    if (rootAllows(workspaceTarget(scope), catalogPermission.createArticle) && (!folder || editFolder)) actions.push('createArticle');
    if (createFolder && (!folder || editFolder)) actions.push('create');
    if (editFolder) actions.push('rename', 'move', 'reorder');
    if (deleteFolder) actions.push('trash');
  }
  const dragItem: CatalogDragItem = folder
    ? {kind: 'folder', folder, ancestors: path.slice(0, -1).map(branch => branch.id)} : {kind: 'root', scope};
  const dropInside = !unavailable && (!folder || editFolder === true);
  const description = details?.description;
  const tooltip = description ? `${fullPath} · ${description}` : fullPath;
  const dragging = unavailable ? undefined : dragRow;
  return <li>
    <div className={styles.row}>
      <ArticleTooltip title={tooltip}>
        <button type="button" className={styles.node} aria-expanded={expanded}
                aria-label={description ? name : undefined} aria-describedby={description ? describeId : undefined}
                onClick={() => onToggle(key, !expanded)}
                {...dragging?.(dragItem, {drag: editFolder, inside: dropInside, beside: parentEditable})}>
          <span className={styles.arrow} aria-hidden>{expanded ? <DownOutlined/> : <RightOutlined/>}</span>
          <span className={styles.folderIcon} aria-hidden>{expanded ? <FolderOpenOutlined/> : <FolderOutlined/>}</span>
          {details?.organization || details?.role ? <span className={styles.workspaceText}>
            <span className={styles.name}>{name}</span>
            {details.organization && <>
              <span aria-hidden>·</span>
              <Tag color="blue" variant="filled" className={`${styles.workspaceTag} ${styles.organization}`}>{details.organization}</Tag>
            </>}
            {details.role && <>
              <span aria-hidden>·</span>
              <Tag color="green" variant="filled" className={styles.workspaceTag}>{details.role}</Tag>
            </>}
          </span> : <span className={styles.name}>{name}</span>}
          {description && <span id={describeId} hidden>{description}</span>}
        </button>
      </ArticleTooltip>
      {!unavailable && editFolder === false && deleteFolder === false && <ReadOnlyMark/>}
      {folder && workspace && onSearchFolder && !unavailable &&
        <ArticleTooltip label={homeLabel('searchInFolder')}>
          <button type="button" className={styles.search}
                  aria-label={`${homeLabel('searchInFolder')} · ${fullPath}`}
                  onClick={() => onSearchFolder({folder, path: fullPath}, {...workspace, name: workspaceName ?? workspace.name})}>
            <SearchOutlined aria-hidden/>
          </button>
        </ArticleTooltip>}
      <CatalogActionMenu item={item} actions={actions} open={onAction}/>
    </div>
    {expanded && <ul className={styles.children}>
      {[...folders.values()].map(child => <CatalogBranch key={child.id} userId={userId} active={active}
                                                         currentArticle={currentArticle} onOpenArticle={onOpenArticle}
                                                         onSearchFolder={onSearchFolder} scope={scope}
                                                         workspace={workspace} workspaceName={workspaceName}
                                                         rootAllows={rootAllows} entryAllows={access.allows} parentEditable={dropInside}
                                                         path={[...path, child]} opened={opened} onToggle={onToggle}
                                                         onAction={onAction} collaboration={collaboration} governance={governance}
                                                         dragRow={dragging}
                                                         autoPath={autoChild?.id === child.id ? autoPath : undefined}/>)}
      {[...articles.values()].map(article => <CatalogArticleRow key={article.articleId} article={article}
                                                                active={active}
                                                                currentArticle={currentArticle}
                                                                onOpenArticle={onOpenArticle}
                                                                onAction={onAction} rootAllows={rootAllows}
                                                                entryAllows={access.allows} governance={governance}
                                                                dragRow={dragging} parentId={id} parentEditable={dropInside}/>)}
      {pages.isFetching && !rows.length &&
        <li className={styles.status} role="status">{homeLabel('searchOptionsLoading')}</li>}
      {pages.isError && <li><CatalogLoadError error={pages.error} retry={() => {
        void (pages.isFetchNextPageError ? pages.fetchNextPage() : pages.refetch());
      }}/></li>}
      {access.failed && <li><AccessRetry retry={access.retry}/></li>}
      {!pages.isError && pages.hasNextPage && <li>
        <button type="button" className={styles.statusButton}
                disabled={pages.isFetching} onClick={() => void pages.fetchNextPage({cancelRefetch: false})}>
          {homeLabel(pages.isFetching ? 'searchOptionsLoading' : 'moreFolders')}
        </button>
      </li>}
      {pages.isSuccess && !pages.isFetching && !pages.hasNextPage && !folders.size && !articles.size &&
        <li>
          <span className={styles.status} role="status" {...dragging?.(dragItem, {empty: true, inside: dropInside})}>
            {catalogLabel(folder ? 'noFolderEntries' : 'noWorkspaceEntries')}
          </span>
          {actions.includes('create') && <button className={styles.statusButton} type="button"
                                                onClick={() => onAction({action: 'create', item})}>{catalogLabel('create')}</button>}
        </li>}
    </ul>}
  </li>;
}

function CatalogArticleRow({
                             article,
                             active,
                             currentArticle,
                             onOpenArticle,
                             onAction,
                             rootAllows,
                             entryAllows,
                             governance,
                             dragRow,
                             parentEditable,
                             parentId = null
                           }: {
  article: ArticleSummary;
  parentId?: string | null;
} & Pick<BranchProps, 'active' | 'currentArticle' | 'onOpenArticle' | 'onAction' | 'rootAllows' | 'entryAllows'
  | 'governance' | 'dragRow' | 'parentEditable'>) {
  const selected = currentArticle?.articleId === article.articleId && sameScope(currentArticle.scope, article.scope);
  const catalogTitle = useCatalogTitle();
  const row = useRef<HTMLButtonElement>(null);
  useEffect(() => {
    if (!active || !selected) return;
    const element = row.current;
    const scroll = element?.closest('nav');
    if (!element || !scroll) return;
    const bounds = scroll.getBoundingClientRect();
    const position = element.getBoundingClientRect();
    if (position.top < bounds.top) scroll.scrollTop += position.top - bounds.top;
    else if (position.bottom > bounds.bottom) scroll.scrollTop += position.bottom - bounds.bottom;
  }, [active, selected]);
  const displayedTitle = catalogTitle?.target.articleId === article.articleId && sameScope(catalogTitle.target.scope, article.scope)
    ? catalogTitle.title : article.title;
  const title = displayedTitle || i18nText('app.article.sidebar.spacetree.f817a1f4');
  const target = articleTarget(article);
  const editable = entryAllows?.(target, catalogPermission.editArticle);
  const deletable = entryAllows?.(target, catalogPermission.deleteArticle);
  const copyable = rootAllows(workspaceTarget(article.scope), catalogPermission.createArticle)
    && (!governance || entryAllows?.(target, catalogPermission.exportArticle));
  const actions: CatalogAction[] = [];
  if (editable) actions.push('move', 'reorder');
  if (copyable) actions.push('copy');
  if (deletable) actions.push('trash');
  const drag = dragRow?.({kind: 'article', article, parentId}, {drag: editable, beside: parentEditable});
  return <li className={styles.row} data-drop-side={drag?.['data-drop-side']}
             onDragOver={drag?.onDragOver} onDragLeave={drag?.onDragLeave} onDrop={drag?.onDrop}>
    <ArticleTooltip title={title}>
      <button type="button" className={`${styles.node} ${styles.article}`} ref={row}
              aria-current={selected ? 'page' : undefined} onClick={() => onOpenArticle(article)}>
        <span className={styles.articleContent} draggable={drag?.draggable}
              onDragStart={drag?.onDragStart} onDragEnd={drag?.onDragEnd}>
          <FileTextOutlined aria-hidden/><span className={styles.name}>{title}</span>
        </span>
      </button>
    </ArticleTooltip>
    {editable === false && !deletable && <ReadOnlyMark/>}
    <CatalogActionMenu item={{kind: 'article', article}} actions={actions} open={onAction}/>
  </li>;
}
