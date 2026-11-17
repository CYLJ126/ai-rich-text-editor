import ArticleTooltip from '@/components/Article/components/ArticleTooltip';
import {
  DownOutlined,
  FileTextOutlined,
  FolderOpenOutlined,
  FolderOutlined,
  RightOutlined,
  SearchOutlined
} from '@ant-design/icons';
import {useInfiniteQuery, useQuery, useQueryClient} from '@tanstack/react-query';
import {Button, Input} from 'antd';
import {type ReactNode, useCallback, useEffect, useRef, useState} from 'react';
import type {WorkspaceSelection} from '@/components/Workspace';
import {sameScope} from '@/features/ainew/storage';
import {useWorkspaceDirectory} from '@/features/workspace/useWorkspace';
import {AiApiError} from '@/services/arte-ai/request';
import {readAddress} from '@/services/arte-article/collaboration';
import type {ArticleScope} from '@/services/arte-article/contract';
import {
  articleFolderPageSize,
  type Folder,
  listDetachedCatalog,
  listFolders
} from '@/services/arte-article/organization';
import {searchPublicArticles} from '@/services/arte-article/search';
import type {ArticleSummary, ArticleTarget} from '@/services/arte-article/writing';
import {getWorkspace} from '@/services/platform/workspace';
import {i18nText} from '@/utils/i18n';
import type {ArticleSearchFolder} from '../../ArticleSearchFolderPicker';
import {getVisibleFolderPath} from '../../getVisibleFolderPath';
import {
  ArticleCatalogActions,
  CatalogActionMenu,
  type CatalogChange,
  type CatalogRequest
} from './ArticleCatalogActions';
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
  canChangeArticle?: (article: ArticleTarget) => boolean;
  currentArticleVersion?: (article: ArticleTarget) => number | undefined;
  onArticleChanged?: (change: CatalogChange) => void;
}

const homeLabel = (id: string) => i18nText(`app.article.article.articlehome.${id}`);
const detachedLabel = () => i18nText('app.article.sidebar.catalog.detached');
const publicLabel = (id: string) => i18nText(`app.article.sidebar.catalog.public.${id}`);
const detachedKey = (userId: string) => ['article-catalog', userId, 'detached'];
const scopeKey = ({tenantId, workspaceId}: ArticleScope) => JSON.stringify([tenantId, workspaceId]);
const branchKey = (scope: ArticleScope, id: string | null) => JSON.stringify([scope.tenantId, scope.workspaceId, id]);
const isHidden = (error: unknown) => error instanceof AiApiError &&
  ([403, 404].includes(error.httpStatus) || error.code === 'NOT_FOUND');

export default function ArticleCatalogSidebar(props: Props) {
  const {userId, active, currentArticle} = props;
  const client = useQueryClient();
  const [operation, setOperation] = useState<CatalogRequest>();
  const directory = useWorkspaceDirectory(userId);
  const scope = currentArticle?.scope;
  const workspaces = new Map<string, WorkspaceSelection>(directory.records.map(workspace => [scopeKey(workspace.scope), workspace]));
  if (directory.current) workspaces.set(scopeKey(directory.current.scope), directory.current);
  const loadedWorkspace = scope && workspaces.get(scopeKey(scope));
  const articleWorkspace = useQuery({
    queryKey: ['article-catalog-workspace', userId, scope && scopeKey(scope)],
    enabled: active && !!scope && !loadedWorkspace,
    queryFn: async ({signal}) => {
      const {body} = await getWorkspace(scope!, {signal});
      return body.data;
    },
    retry: false,
  });
  const locatedWorkspace = articleWorkspace.isError ? undefined : articleWorkspace.data;
  const [locatedWorkspaces, setLocatedWorkspaces] = useState<WorkspaceSelection[]>([]);
  useEffect(() => {
    if (!locatedWorkspace) return;
    setLocatedWorkspaces(previous => [
      ...previous.filter(workspace => !sameScope(workspace.scope, locatedWorkspace.scope)), locatedWorkspace,
    ]);
  }, [locatedWorkspace]);
  for (const workspace of locatedWorkspaces) {
    if (!workspaces.has(scopeKey(workspace.scope))) workspaces.set(scopeKey(workspace.scope), workspace);
  }
  const personalScope = directory.preference?.defaultScope;
  const orderedWorkspaces = [...workspaces.values()].sort((a, b) =>
    Number(sameScope(b.scope, personalScope)) - Number(sameScope(a.scope, personalScope)));
  const location = useQuery({
    queryKey: ['article-catalog-position', userId, scope && scopeKey(scope), currentArticle?.articleId],
    enabled: active && !!currentArticle,
    queryFn: ({signal}) => getVisibleFolderPath(currentArticle!, signal),
    retry: false,
  });
  const [opened, setOpened] = useState<ReadonlySet<string>>(new Set());
  const [detachedOpen, setDetachedOpen] = useState(false);
  const toggle = useCallback((key: string, open: boolean) => {
    setOpened(previous => {
      if (previous.has(key) === open) return previous;
      const next = new Set(previous);
      if (open) next.add(key);
      else next.delete(key);
      return next;
    });
  }, []);

  function refreshCatalog(change?: CatalogChange) {
    if (change) props.onArticleChanged?.(change);
    for (const key of ['article-catalog', 'article-catalog-position', 'article-home']) {
      void client.invalidateQueries({queryKey: [key, userId]});
    }
  }

  const drag = useArticleCatalogDrag({
    canChangeArticle: props.canChangeArticle, currentArticleVersion: props.currentArticleVersion,
    onChanged: refreshCatalog,
    onOpenFolder: (scope, folderId) => toggle(branchKey(scope, folderId), true)
  });

  const autoPath = location.isError ? undefined : location.data;
  const workspaceKey = scope && branchKey(scope, null);
  useEffect(() => {
    if (!active || !workspaceKey || !autoPath?.length) return;
    setOpened(previous => new Set([...previous, workspaceKey, ...autoPath.map(folder => branchKey(folder.scope, folder.id))]));
  }, [active, autoPath, workspaceKey]);

  return <nav className={styles.catalog} aria-label={i18nText('app.article.basicwriting.373c02f4')}>
    {drag.holder}
    {drag.error && <div className={styles.status} role="alert">
      {drag.error}
      {drag.pending && <button className={styles.statusButton} type="button" onClick={drag.retry}>重试原操作</button>}
    </div>}
    <ul className={styles.list}>
      {orderedWorkspaces.map(workspace => <CatalogBranch key={scopeKey(workspace.scope)} {...props}
                                                         scope={workspace.scope} workspace={workspace}
                                                         dragRow={workspace.state === 0 ? drag.rowProps : undefined}
                                                         onAction={setOperation}
                                                         path={[]} opened={opened} onToggle={toggle}
                                                         autoPath={sameScope(workspace.scope, scope) ? autoPath : undefined}/>)}
    </ul>
    {directory.loading && <div className={styles.status} role="status">{homeLabel('searchOptionsLoading')}</div>}
    {!directory.loading && !!directory.error && <button type="button" className={styles.statusButton}
                                                        onClick={() => void directory.load()}>{homeLabel('folderLoadFailed')}</button>}
    {!directory.loading && !directory.error && directory.nextCursor &&
      <button type="button" className={styles.statusButton}
              onClick={() => void directory.loadMore()}>{homeLabel('moreWorkspaces')}</button>}
    {!orderedWorkspaces.length && !directory.loading && !directory.error &&
      <div className={styles.status}>{i18nText('app.common.noResults')}</div>}
    <DetachedCatalog {...props} open={detachedOpen} onToggleOpen={() => setDetachedOpen(value => !value)}
                     opened={opened} onToggle={toggle} autoPath={autoPath} onAction={setOperation}/>
    <PublicCatalog/>
    {operation && <ArticleCatalogActions request={operation} close={() => setOperation(undefined)}
                                         canChangeArticle={props.canChangeArticle} onCopy={props.onOpenArticle}
                                         onChanged={refreshCatalog}/>}
  </nav>;
}

interface BranchProps extends Props {
  scope: ArticleScope;
  workspace?: WorkspaceSelection;
  path: Folder[];
  opened: ReadonlySet<string>;
  onToggle: (key: string, open: boolean) => void;
  onAction: (request: CatalogRequest) => void;
  autoPath?: Folder[];
  dragRow?: ReturnType<typeof useArticleCatalogDrag>['rowProps'];
}

function CatalogGroup({name, open, onToggle, children}: {
  name: string;
  open: boolean;
  onToggle: () => void;
  children: ReactNode;
}) {
  return <div className={styles.group}>
    <button type="button" className={styles.node} aria-expanded={open} onClick={onToggle}>
      <span className={styles.arrow} aria-hidden>{open ? <DownOutlined/> : <RightOutlined/>}</span>
      <span className={styles.folderIcon} aria-hidden>{open ? <FolderOpenOutlined/> : <FolderOutlined/>}</span>
      <span className={styles.name}>{name}</span>
    </button>
    {open && children}
  </div>;
}

function DetachedCatalog({open, onToggleOpen, opened, onToggle, autoPath, ...props}: Props & {
  open: boolean;
  onToggleOpen: () => void;
  opened: ReadonlySet<string>;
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
  const data = pages.isError ? [] : pages.data?.pages ?? [];
  const folders = new Map(data.flatMap(page => page.folders).map(folder => [branchKey(folder.scope, folder.id), folder]));
  const articles = new Map(data.flatMap(page => page.articles).map(article => [branchKey(article.scope, article.articleId), article]));
  const first = autoPath?.[0];

  return <CatalogGroup name={detachedLabel()} open={open} onToggle={onToggleOpen}>
    <ul className={styles.children}>
      {[...folders].map(([key, folder]) => <CatalogBranch key={key} {...props} scope={folder.scope}
                                                          path={[folder]} opened={opened} onToggle={onToggle}
                                                          autoPath={first?.id === folder.id && sameScope(first.scope, folder.scope) ? autoPath : undefined}/>)}
      {[...articles].map(([key, article]) => <CatalogArticleRow key={key} article={article} active={props.active}
                                                                currentArticle={props.currentArticle}
                                                                onOpenArticle={props.onOpenArticle}
                                                                onAction={props.onAction}
                                                                collaboration={props.collaboration}/>)}
      {pages.isFetching && !data.length &&
        <li className={styles.status} role="status">{homeLabel('searchOptionsLoading')}</li>}
      {pages.isError && <li>
        <button type="button" className={styles.statusButton} onClick={() => {
          // A continuation can expire while the sidebar stays open. Restart the list on a failed next page.
          void client.resetQueries({queryKey: detachedKey(props.userId), exact: true});
        }}>{homeLabel('folderLoadFailed')}</button>
      </li>}
      {!pages.isError && pages.hasNextPage && <li>
        <button type="button" className={styles.statusButton}
                disabled={pages.isFetching} onClick={() => void pages.fetchNextPage({cancelRefetch: false})}>
          {homeLabel(pages.isFetching ? 'searchOptionsLoading' : 'moreFolders')}
        </button>
      </li>}
      {pages.isSuccess && !pages.hasNextPage && !folders.size && !articles.size &&
        <li className={styles.status}>{i18nText('app.common.noResults')}</li>}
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

  return <CatalogGroup name={publicLabel('title')} open={open} onToggle={() => setOpen(value => !value)}>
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

function CatalogBranch({
                         userId, active, currentArticle, onOpenArticle, onSearchFolder, scope, workspace, path, opened,
                         onToggle, autoPath, onAction, collaboration, dragRow
                       }: BranchProps) {
  const folder = path.at(-1);
  const id = folder?.id ?? null;
  const key = branchKey(scope, id);
  const expanded = opened.has(key);
  const autoChild = autoPath?.[path.length];
  const soughtArticle = autoPath && autoPath.length === path.length ? currentArticle?.articleId : undefined;
  // A null position can also represent a restricted folder. Verify root membership before expanding it.
  const checkingRoot = !folder && !!soughtArticle;
  const pages = useInfiniteQuery({
    queryKey: ['article-catalog', userId, key],
    enabled: active && (expanded || checkingRoot),
    initialPageParam: 1,
    queryFn: ({pageParam, signal}) => listFolders(scope, id, pageParam, signal),
    getNextPageParam: (last, _pages, page) =>
      last.folders.length === articleFolderPageSize || last.articles.length === articleFolderPageSize ? page + 1 : undefined,
    retry: false,
  });
  const rows = pages.isError && isHidden(pages.error) ? [] : pages.data?.pages ?? [];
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
  const name = folder?.name ?? workspace?.name;
  const fullPath = [workspace?.name ?? detachedLabel(), ...path.map(item => item.name)].join(' / ');
  const dragItem: CatalogDragItem = folder
    ? {kind: 'folder', folder, ancestors: path.slice(0, -1).map(branch => branch.id)} : {kind: 'root', scope};
  return <li>
    <div className={styles.row}>
      <ArticleTooltip title={fullPath}>
        <button type="button" className={styles.node} aria-expanded={expanded}
                onClick={() => onToggle(key, !expanded)} {...dragRow?.(dragItem)}>
          <span className={styles.arrow} aria-hidden>{expanded ? <DownOutlined/> : <RightOutlined/>}</span>
          <span className={styles.folderIcon} aria-hidden>{expanded ? <FolderOpenOutlined/> : <FolderOutlined/>}</span>
          <span className={styles.name}>{name}</span>
        </button>
      </ArticleTooltip>
      {folder && workspace && onSearchFolder &&
        <ArticleTooltip label={homeLabel('searchInFolder')}>
          <button type="button" className={styles.search}
                  aria-label={`${homeLabel('searchInFolder')} · ${fullPath}`}
                  onClick={() => onSearchFolder({folder, path: fullPath}, workspace)}><SearchOutlined aria-hidden/>
          </button>
        </ArticleTooltip>}
      {(folder || workspace) && <CatalogActionMenu item={folder ? {kind: 'folder', folder}
        : {kind: 'workspace', scope, name: workspace!.name}} open={onAction}/>}
    </div>
    {expanded && <ul className={styles.children}>
      {[...folders.values()].map(child => <CatalogBranch key={child.id} userId={userId} active={active}
                                                         currentArticle={currentArticle} onOpenArticle={onOpenArticle}
                                                         onSearchFolder={onSearchFolder} scope={scope}
                                                         workspace={workspace}
                                                         path={[...path, child]} opened={opened} onToggle={onToggle}
                                                         onAction={onAction} collaboration={collaboration}
                                                         dragRow={dragRow}
                                                         autoPath={autoChild?.id === child.id ? autoPath : undefined}/>)}
      {[...articles.values()].map(article => <CatalogArticleRow key={article.articleId} article={article}
                                                                active={active}
                                                                currentArticle={currentArticle}
                                                                onOpenArticle={onOpenArticle}
                                                                onAction={onAction} collaboration={collaboration}
                                                                dragRow={dragRow} parentId={id}/>)}
      {pages.isFetching && !rows.length &&
        <li className={styles.status} role="status">{homeLabel('searchOptionsLoading')}</li>}
      {pages.isError && <li>
        <button type="button" className={styles.statusButton} onClick={() => {
          void (pages.isFetchNextPageError ? pages.fetchNextPage() : pages.refetch());
        }}>{homeLabel('folderLoadFailed')}</button>
      </li>}
      {!pages.isError && pages.hasNextPage && <li>
        <button type="button" className={styles.statusButton}
                disabled={pages.isFetching} onClick={() => void pages.fetchNextPage({cancelRefetch: false})}>
          {homeLabel(pages.isFetching ? 'searchOptionsLoading' : 'moreFolders')}
        </button>
      </li>}
      {pages.isSuccess && !folders.size && !articles.size &&
        <li className={styles.status} {...dragRow?.(dragItem, true)}>{i18nText('app.common.noResults')}</li>}
    </ul>}
  </li>;
}

function CatalogArticleRow({
                             article,
                             active,
                             currentArticle,
                             onOpenArticle,
                             onAction,
                             collaboration,
                             dragRow,
                             parentId = null
                           }: {
  article: ArticleSummary;
  parentId?: string | null;
} & Pick<BranchProps, 'active' | 'currentArticle' | 'onOpenArticle' | 'onAction' | 'collaboration' | 'dragRow'>) {
  const selected = currentArticle?.articleId === article.articleId && sameScope(currentArticle.scope, article.scope);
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
  const title = article.title || i18nText('app.article.sidebar.spacetree.f817a1f4');
  return <li className={styles.row}>
    <ArticleTooltip title={title}>
      <button type="button" className={`${styles.node} ${styles.article}`} ref={row}
              aria-current={selected ? 'page' : undefined} onClick={() => onOpenArticle(article)}
              {...dragRow?.({kind: 'article', article, parentId})}>
        <FileTextOutlined aria-hidden/><span className={styles.name}>{title}</span>
      </button>
    </ArticleTooltip>
    <CatalogActionMenu item={{kind: 'article', article}} collaboration={collaboration} open={onAction}/>
  </li>;
}
