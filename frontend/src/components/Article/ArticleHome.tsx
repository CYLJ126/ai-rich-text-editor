import {articleRandomId} from '@/services/arte-article/browserCrypto';
import {DownOutlined, ImportOutlined, PlusOutlined, ReadOutlined, SearchOutlined, SnippetsOutlined, UpOutlined} from '@ant-design/icons';
import {useInfiniteQuery, useQuery, useQueryClient} from '@tanstack/react-query';
import {Alert, Button, Empty, Input, Row, Segmented, Spin, Typography} from 'antd';
import {type Ref, useEffect, useImperativeHandle, useLayoutEffect, useMemo, useRef, useState} from 'react';
import {toast} from 'sonner';
import {IcpFiling} from '@/components/Footer';
import {WorkspaceDropdown, type WorkspaceSelection} from '@/components/Workspace';
import {readValue, removeValue, sameScope, storageKey, writeValue} from '@/features/ai/storage';
import ArticleTemplatePicker from '@/features/article/governance/ArticleTemplatePicker';
import {useWorkspaceDirectory} from '@/features/workspace/useWorkspace';
import {readWorkspaceSelection, rememberWorkspaceSelection} from '@/features/workspace/workspaceSelection';
import {useDefaultWorkspace} from '@/features/workspace/useDefaultWorkspace';
import {AiApiError, currentAiCredential} from '@/services/arte-ai/request';
import {allAccessibleArticles, ARTICLE_SCHEMA, type ArticleScope} from '@/services/arte-article/contract';
import {type FeedView, listOrganizedArticles} from '@/services/arte-article/organization';
import {getTagNode, type TagSelection} from '@/services/platform/resourceTags';
import {ArticleHomeTagPicker} from './ArticleHomeTagPicker';
import {
  type ArticleAuthorOption,
  type ArticleMatch,
  type ArticleSearchFilters,
  type ArticleSearchPage,
  listArticleAuthors,
  searchArticles,
  searchPublicArticles
} from '@/services/arte-article/search';
import {
  type ArticleTarget,
  createWritingArticle,
  getWritingCapabilities,
  getWritingSession,
  listWritingArticles
} from '@/services/arte-article/writing';
import {i18nText} from '@/utils/i18n';
import {ArticleAttachmentCover} from './ArticleAttachmentCover';
import {ArticleCardPreview} from './components/article/ArticleCard';
import ArticleHomeFilters from './ArticleHomeFilters';
import ArticleHomeManagement from './ArticleHomeManagement';
import ArticleHomeToolbar, {type ArticleHomeToolbarAction} from './ArticleHomeToolbar';
import ArticleSearchFolderPicker, {type ArticleSearchFolder} from './ArticleSearchFolderPicker';
import {ArticleWorkspaceCollaboration} from './ArticleWorkspaceCollaboration';
import {ArticleWorkspacePicker} from './ArticleWorkspacePicker';
import ArticleSkeleton from './components/article/ArticleSkeleton';

export type ArticleHomeSelection = ArticleTarget & {nodeId?: string};

export interface ArticleHomeRef {
  searchInFolder: (selection: ArticleSearchFolder, workspace: WorkspaceSelection) => void;
}

interface ArticleHomeProps {
  userId: string;
  ref?: Ref<ArticleHomeRef>;
  onArticleSelect?: (selection: ArticleHomeSelection) => void;
  onArticleCreated?: (article: ArticleTarget) => void;
  onPublicArticleSelect?: (publicationId: string, articleId: string) => void;
  readingPublicArticle?: boolean;
  tagSelection?: TagSelection;
  onTagSelection?: (tag?: TagSelection) => void;
  readingArticle?: boolean;
}

const {Title} = Typography;
const MAX_WORKSPACE_FILTERS = 100;
const FEED_VIEWS = ['ALL', 'CREATED', 'SHARED', 'RECENT', 'FAVORITES'] as const satisfies readonly FeedView[];
type CreateAttempt = {key: string; nodeId: string};
type ImportRequest = { workspace?: WorkspaceSelection; credential: string | null };
type ScopeNotice = 'folderOutOfScope' | 'folderUnavailable' | 'authorOutOfScope';

export function useArticleHomeCapabilities(userId: string) {
  return useQuery({
    queryKey: ['article-home-capabilities', userId],
    enabled: !!userId,
    queryFn: async ({signal}) => {
      const result = await getWritingCapabilities(signal);
      const capabilities = result.data?.capabilities;
      if (!result.success || typeof capabilities?.writing !== 'boolean') {
        throw new Error('Invalid article capabilities');
      }
      return capabilities;
    },
    retry: false,
    gcTime: 0,
  });
}

export default function ArticleHome({
                                      userId, ref, onArticleSelect, onArticleCreated, onPublicArticleSelect,
                                      readingPublicArticle = false, tagSelection, onTagSelection, readingArticle = false
                                    }: ArticleHomeProps) {
  const directory = useWorkspaceDirectory(userId);
  const current = directory.current;
  const filterPurpose = 'article-home-filter-scope';
  const candidates = current && !directory.records.some(item => sameScope(item.scope, current.scope))
    ? [...directory.records, current] : directory.records;
  const [selectedWorkspaces, setSelectedWorkspaces] = useState<WorkspaceSelection[]>();
  const workspace = useDefaultWorkspace({userId, available: candidates, preference: directory.preference,
    recent: [readWorkspaceSelection(userId, filterPurpose), current?.scope, directory.preference?.lastScope],
    readOutsideDirectory: selectedWorkspaces === undefined && directory.loaded});
  const workspaces = selectedWorkspaces ?? (workspace ? [workspace] : []);
  const workspaceFilters = workspaces.map(item => item.scope);
  const workspaceFilterKey = JSON.stringify(workspaceFilters.map(({tenantId, workspaceId}) => [tenantId, workspaceId]));
  const creationWorkspace = workspaces.length === 1 ? workspaces[0] : undefined;
  const [keywordInput, setKeywordInput] = useState('');
  const [submittedKeyword, setKeyword] = useState('');
  const [tagInput, setTagInput] = useState('');
  const [submittedTag, setTag] = useState('');
  const [tagPicker, setTagPicker] = useState(false);
  const [titleOnly, setTitleOnly] = useState(false);
  const [semanticSearch, setSemanticSearch] = useState(false);
  const [folder, setFolder] = useState<ArticleSearchFolder>();
  const [folderPickerOpen, setFolderPickerOpen] = useState(false);
  const [author, setAuthor] = useState<{ option: ArticleAuthorOption; scopeKey: string }>();
  const [scopeNotices, setScopeNotices] = useState<ScopeNotice[]>([]);
  const [characterCount, setCharacterCount] = useState<Pick<ArticleSearchFilters, 'minCharacterCount' | 'maxCharacterCount'>>({});
  const [selectedView, setView] = useState<FeedView>('ALL');
  const [publicView, setPublicView] = useState(readingPublicArticle);
  const [publicInput, setPublicInput] = useState('');
  const [publicKeyword, setPublicKeyword] = useState('');
  const [conditionsExpanded, setConditionsExpanded] = useState(false);
  const [creating, setCreating] = useState(false);
  const [importRequest, setImportRequest] = useState<ImportRequest>();
  const currentImport = useRef<ImportRequest>(undefined);
  const [templateRequest, setTemplateRequest] = useState<{scope: ArticleScope; credential: string | null}>();
  const createInFlight = useRef(false);
  const pendingCreates = useRef(new Map<string, CreateAttempt>());
  const mounted = useRef(false);
  const queryClient = useQueryClient();
  const scroll = useRef<HTMLDivElement>(null);
  const publicScroll = useRef<number>(undefined);
  const sentinel = useRef<HTMLDivElement>(null);
  const [feedOpened, setFeedOpened] = useState(!readingArticle);
  useEffect(() => {
    if (!readingArticle) setFeedOpened(true);
  }, [readingArticle]);

  const capabilities = useArticleHomeCapabilities(userId);
  const writing = capabilities.data?.writing === true;
  const keywordSearch = writing && capabilities.data?.keywordSearch === true;
  const canSearchSemantically = keywordSearch && capabilities.data?.semanticSearch === true;
  const searchMode = canSearchSemantically && semanticSearch && !titleOnly ? 'HYBRID'
    : capabilities.data?.esProjection ? 'INDEXED' : 'SQL';
  const organization = writing && capabilities.data?.organization === true;
  const publicTags = organization && capabilities.data?.publicTags === true;
  const activeTag = publicTags ? tagSelection : undefined;
  const savedTag = useQuery({
    queryKey: ['article-saved-tag', userId, activeTag],
    enabled: !publicView && !readingArticle && !!activeTag,
    queryFn: ({signal}) => getTagNode(activeTag!.scope, activeTag!.tagId, {signal}),
    retry: false, gcTime: 0, refetchOnWindowFocus: 'always',
  });
  const applyFolder = (selection: ArticleSearchFolder) => {
    setFolder(selection);
    setFolderPickerOpen(false);
    setScopeNotices([]);
  };
  useImperativeHandle(ref, () => ({
    searchInFolder(selection, directoryWorkspace) {
      if (!organization || !keywordSearch) return;
      setPublicView(false);
      if (workspaces.length && !workspaces.some(item => sameScope(item.scope, selection.folder.scope))) {
        setSelectedWorkspaces([directoryWorkspace]);
      }
      setConditionsExpanded(true);
      applyFolder(selection);
    },
  }));
  const view = organization ? selectedView : 'ALL';
  const keyword = keywordSearch ? submittedKeyword : '';
  const tag = organization && !activeTag ? submittedTag : '';
  const applyTagName = (value: string) => {
    const submitted = value.trim();
    if (submitted && activeTag) onTagSelection?.(undefined);
    setTagInput(submitted);
    setTag(submitted);
  };
  const folderOutsideWorkspace = !!folder && workspaces.length > 0
    && !workspaces.some(item => sameScope(item.scope, folder.folder.scope));
  const selectedFolder = organization && keywordSearch && !folderOutsideWorkspace ? folder : undefined;
  const catalogId = selectedFolder?.folder.id;
  const searchWorkspaceFilters = activeTag ? [activeTag.scope] : selectedFolder ? [selectedFolder.folder.scope] : workspaceFilters;
  const folderConflictsWithTag = !!activeTag && !!selectedFolder && !sameScope(activeTag.scope, selectedFolder.folder.scope);
  useEffect(() => {
    if (folderConflictsWithTag) {
      setFolder(undefined);
      setScopeNotices(['folderOutOfScope']);
    }
  }, [folderConflictsWithTag]);
  useEffect(() => {
    if (activeTag && !readingArticle) void savedTag.refetch();
  }, [activeTag?.tagId, activeTag?.scope.tenantId, activeTag?.scope.workspaceId, readingArticle]);
  const authorScopeKey = JSON.stringify([searchWorkspaceFilters.map(({tenantId, workspaceId}) =>
    JSON.stringify([tenantId, workspaceId])).sort(), catalogId ?? null]);
  const authorNeedsValidation = keywordSearch && !!author && author.scopeKey !== authorScopeKey;
  const authorValidation = useQuery({
    queryKey: ['article-search-author-validation', userId, authorScopeKey, author?.option.value],
    enabled: !publicView && authorNeedsValidation,
    queryFn: ({signal}) => listArticleAuthors({
      workspaceFilters: searchWorkspaceFilters, catalogId, author: author?.option.value, limit: 1,
    }, signal),
    retry: false,
    gcTime: 0,
  });
  useEffect(() => {
    if (publicView || !folderOutsideWorkspace) return;
    setFolder(undefined);
    setScopeNotices(['folderOutOfScope']);
  }, [publicView, folderOutsideWorkspace]);
  useEffect(() => {
    if (publicView || !authorNeedsValidation || !authorValidation.isSuccess || authorValidation.isFetching) return;
    const selected = authorValidation.data.items[0];
    setAuthor(selected ? {option: selected, scopeKey: authorScopeKey} : undefined);
    if (!selected) setScopeNotices(notices => [...notices, 'authorOutOfScope']);
  }, [publicView, authorNeedsValidation, authorScopeKey, authorValidation.data, authorValidation.isFetching, authorValidation.isSuccess]);
  const filters = useMemo(() => {
    const values: ArticleSearchFilters = {author: author?.option.value, catalogId, ...characterCount};
    return keywordSearch && Object.values(values).some(value => value !== undefined) ? values : undefined;
  }, [keywordSearch, author?.option.value, catalogId, characterCount]);
  const showCards = !keyword && !tag && !activeTag && !filters;
  const effectiveMode = keyword ? searchMode : 'SQL';
  const restrictToTitle = !!keyword && titleOnly;
  const canCreate = writing && creationWorkspace?.state === 0;
  const canImport = writing && capabilities.data?.collaboration === true;
  const activeImport = canImport && importRequest?.credential === currentAiCredential() ? importRequest : undefined;
  const importWorkspace = activeImport?.workspace;
  const templatesEnabled = writing && capabilities.data?.governance === true;
  const templateSession = useQuery({
    queryKey: ['article-home-template-session', userId],
    enabled: !!templateRequest,
    queryFn: async ({signal}) => {
      const session = await getWritingSession(signal);
      if (!session.success || !session.data?.subjectId) throw new Error('Missing article subject');
      return session.data.subjectId;
    },
    retry: false,
    gcTime: 0,
  });
  useEffect(() => {
    mounted.current = true;
    return () => { mounted.current = false; };
  }, []);

  function articleCreated(article: ArticleTarget) {
    void queryClient.invalidateQueries({queryKey: ['article-home', userId]});
    void queryClient.invalidateQueries({queryKey: ['article-catalog', userId]});
    if (mounted.current) {
      toast.success(i18nText('app.article.article.articlehome.created'));
      onArticleCreated?.(article);
    }
  }

  function setImport(request?: ImportRequest) {
    currentImport.current = request;
    setImportRequest(request);
  }

  async function createArticle() {
    const scope = creationWorkspace?.scope;
    if (!scope || !canCreate || createInFlight.current) return;
    createInFlight.current = true;
    setCreating(true);
    const credential = currentAiCredential();
    const recoveryKey = storageKey({userId, scope}, 'article-home-create');
    const stillCurrent = () => mounted.current && currentAiCredential() === credential;
    const clearAttempt = () => {
      pendingCreates.current.delete(recoveryKey);
      removeValue(recoveryKey);
    };
    let created: ArticleTarget;
    try {
      const stored = readValue<CreateAttempt>(recoveryKey).value;
      const attempt = pendingCreates.current.get(recoveryKey)
        ?? (typeof stored?.key === 'string' && typeof stored.nodeId === 'string' ? stored
          : {key: articleRandomId(), nodeId: articleRandomId()});
      pendingCreates.current.set(recoveryKey, attempt);
      writeValue(recoveryKey, attempt);
      const receipt = await createWritingArticle(scope, '', {
        schemaVersion: ARTICLE_SCHEMA.schemaVersion,
        json: {type: 'doc', content: [{type: 'paragraph', attrs: {nodeId: attempt.nodeId}}]},
      }, attempt.key);
      if (!receipt.value?.articleId) throw new Error('Missing article ID');
      created = {scope, articleId: receipt.value.articleId};
      clearAttempt();
    } catch (error) {
      const rejected = error instanceof AiApiError && error.httpStatus >= 400 && error.httpStatus < 500
        && error.httpStatus !== 408 && error.httpStatus !== 429;
      if (rejected) clearAttempt();
      if (stillCurrent()) toast.error(rejected
        ? error.message : i18nText('app.article.article.articlehome.createUnconfirmed'));
      return;
    } finally {
      createInFlight.current = false;
      if (mounted.current) setCreating(false);
    }
    if (currentAiCredential() !== credential) return;
    articleCreated(created);
  }

  const feed = useInfiniteQuery({
    queryKey: ['article-home', userId, workspaceFilterKey, view, keyword, tag, effectiveMode, restrictToTitle, filters, activeTag],
    enabled: !publicView && (!readingArticle || feedOpened) && writing && !authorNeedsValidation && !folderConflictsWithTag && (!activeTag || savedTag.isSuccess && !savedTag.isError),
    initialPageParam: undefined as string | undefined,
    queryFn: async ({pageParam: cursor, signal}): Promise<Pick<ArticleSearchPage, 'items' | 'nextCursor'> &
      Partial<Pick<ArticleSearchPage, 'mode' | 'scanLimited'>>> => {
      const query = {
        ...allAccessibleArticles(), workspaceFilters: searchWorkspaceFilters,
        limit: showCards ? 40 : 10, cursor
      };
      if (keyword || filters) return searchArticles({
        ...query, keyword, tag: tag || undefined, mode: effectiveMode, view,
        titleOnly: restrictToTitle || undefined, filters, ...(activeTag ? {tagSelection: activeTag} : {}),
      }, signal);
      const page = tag || activeTag || view !== 'ALL'
        ? await (activeTag ? listOrganizedArticles(query, view, undefined, signal, activeTag)
          : listOrganizedArticles(query, view, tag || undefined, signal))
        : await listWritingArticles(query, signal);
      return {...page, items: page.items.map((article): ArticleMatch => ({article}))};
    },
    getNextPageParam: page => page.nextCursor ?? undefined,
    retry: false,
    gcTime: 0,
  });
  const {hasNextPage, isFetching, isFetchNextPageError, fetchNextPage} = feed;
  const publicFeed = useInfiniteQuery({
    queryKey: ['article-home-public', publicKeyword],
    enabled: publicView,
    initialPageParam: undefined as string | undefined,
    queryFn: ({pageParam, signal}) => searchPublicArticles(publicKeyword, pageParam, signal),
    getNextPageParam: page => page.nextCursor ?? undefined,
    refetchOnWindowFocus: false,
    retry: false,
  });
  const publicResults = new Map(publicFeed.data?.pages.flatMap(page => page.items).map(item => [item.publicationId, item]));
  const folderUnavailable = !!catalogId && [feed.error, authorValidation.error]
    .some(error => error instanceof AiApiError && error.code === 'NOT_FOUND');
  useEffect(() => {
    if (publicView || !folderUnavailable) return;
    setFolder(undefined);
    setScopeNotices(notices => [...notices, 'folderUnavailable']);
  }, [publicView, folderUnavailable]);
  const tagReady = !activeTag || savedTag.isSuccess && !savedTag.isError;
  const data = !publicView && writing && !authorNeedsValidation && tagReady ? feed.data : undefined;
  const pageCount = data?.pages.length ?? 0;
  useLayoutEffect(() => {
    if (readingPublicArticle || publicScroll.current === undefined || !scroll.current) return;
    scroll.current.scrollTop = publicScroll.current;
    publicScroll.current = undefined;
  }, [readingPublicArticle]);
  useEffect(() => {
    if (scroll.current) scroll.current.scrollTop = 0;
  }, [publicView, publicKeyword, workspaceFilterKey, view, keyword, tag, effectiveMode, restrictToTitle, filters, activeTag?.tagId]);
  useEffect(() => {
    const root = scroll.current;
    const target = sentinel.current;
    if (publicView || !writing || authorNeedsValidation || !root || !target || !hasNextPage || isFetching || feed.isError) return;
    const observer = new IntersectionObserver(([entry]) => {
      if (entry?.isIntersecting) void fetchNextPage({cancelRefetch: false});
    }, {root, rootMargin: '0px 0px 100px 0px'});
    observer.observe(target);
    return () => observer.disconnect();
  }, [publicView, authorNeedsValidation, feed.isError, fetchNextPage, hasNextPage, isFetching, pageCount, writing]);

  const articles = new Map<string, ArticleMatch>();
  for (const page of data?.pages ?? []) {
    for (const match of page.items) {
      const {scope, articleId} = match.article;
      articles.set(JSON.stringify([scope.tenantId, scope.workspaceId, articleId]), match);
    }
  }

  const loading = capabilities.isLoading || feed.isLoading || (authorNeedsValidation && !authorValidation.isError);
  const unavailable = capabilities.isSuccess && !writing;
  const failed = capabilities.isError || (!authorNeedsValidation && feed.isError);
  const semanticUnavailable = searchMode === 'HYBRID' && !!keyword
    && feed.error instanceof AiApiError && feed.error.code === 'INDEX_NOT_READY';
  const retry = () => {
    if (capabilities.isError) void capabilities.refetch();
    else if (isFetchNextPageError) void fetchNextPage({cancelRefetch: false});
    else void feed.refetch();
  };
  const toolbarActions: ArticleHomeToolbarAction[] = [
    ...(canImport ? [{
      label: i18nText('app.article.article.articlehome.import'),
      icon: <ImportOutlined aria-hidden/>,
      autoInsertSpace: false,
      disabled: publicView || creating || !!templateRequest || !!activeImport,
      onClick: () => setImport({workspace: creationWorkspace, credential: currentAiCredential()}),
    }] : []),
    {
      label: i18nText('app.article.article.articlehome.createFromTemplate'),
      icon: <SnippetsOutlined aria-hidden/>,
      disabled: publicView || !canCreate || !templatesEnabled || creating || !!templateRequest,
      onClick: () => {
        if (creationWorkspace) setTemplateRequest({scope: creationWorkspace.scope, credential: currentAiCredential()});
      },
    },
    {
      label: i18nText('app.article.article.articlehome.create'),
      icon: <PlusOutlined aria-hidden/>,
      hint: workspaces.length !== 1 ? i18nText('app.article.article.articlehome.createSelectWorkspace') : undefined,
      type: 'primary',
      disabled: publicView || !canCreate || !!templateRequest,
      loading: creating,
      onClick: () => void createArticle(),
    },
  ];

  return (
    <div className="h-full w-full flex flex-col px-5 pt-5 pb-2 overflow-hidden">
      <div className="mt-2.5 mb-5 text-center">
        <Title level={2}>
          <ReadOutlined className="mr-2"/>
          {i18nText('app.article.article.articlehome.327a85a5')}
        </Title>
      </div>
      <div className={`mx-auto flex w-4/5 min-w-0 flex-col gap-3 ${showCards || publicView ? 'mb-7.5' : ''}`}>
        <ArticleHomeToolbar actions={toolbarActions} filtersLabel={i18nText('app.article.article.articlehome.toolbarFilters')}>
          <WorkspaceDropdown userId={userId} disabled={publicView} allowClear multiple
                             maxSelected={MAX_WORKSPACE_FILTERS}
                             value={workspaces} onChange={next => {
            if (next.length === 1) rememberWorkspaceSelection(userId, filterPurpose, next[0].scope);
            setSelectedWorkspaces(next);
            setScopeNotices([]);
          }}/>
          <Segmented<FeedView | 'PUBLIC'> value={publicView ? 'PUBLIC' : view} onChange={next => {
            setPublicView(next === 'PUBLIC');
            if (next !== 'PUBLIC') setView(next);
          }} options={[
            ...FEED_VIEWS.map(value => ({
              value, disabled: !organization && !(publicView && value === 'ALL'),
              label: i18nText(`app.article.article.articlehome.view.${value}`)
            })),
            ...(onPublicArticleSelect ? [{
              value: 'PUBLIC' as const,
              className: 'before:absolute before:inset-y-1 before:-left-0.5 before:border-l before:border-[var(--ant-color-border)]',
              label: i18nText('app.article.sidebar.catalog.public.title')
            }] : []),
          ]}/>
          {(organization || keywordSearch) && <Button aria-expanded={conditionsExpanded}
                  icon={conditionsExpanded ? <UpOutlined aria-hidden/> : <DownOutlined aria-hidden/>}
                                                      onClick={() => setConditionsExpanded(!conditionsExpanded)}>
            {i18nText(conditionsExpanded ? 'app.article.article.articlehome.collapseConditions' : 'app.article.article.articlehome.expandConditions')}
          </Button>}
          {writing && <ArticleHomeManagement userId={userId} workspaces={workspaces} disabled={publicView}
                                             enabled={{
                                               organization,
                                               inbox: capabilities.data?.governance === true,
                                               trash: capabilities.data?.collaboration === true,
                                               projection: capabilities.data?.esProjection === true,
                                               policy: capabilities.data?.collaboration === true,
                                             }}
                                             onOpen={onArticleSelect}
                                             onRefresh={() => {
                                               void queryClient.invalidateQueries({queryKey: ['article-home', userId]});
                                               void queryClient.invalidateQueries({queryKey: ['article-search-authors', userId]});
                                               void queryClient.invalidateQueries({queryKey: ['article-search-folders', userId]});
                                               void queryClient.invalidateQueries({queryKey: ['article-catalog', userId]});
                                               void queryClient.invalidateQueries({queryKey: ['article-catalog-position', userId]});
                                             }}/>}
        </ArticleHomeToolbar>
        <Input.Search placeholder={i18nText('app.article.article.articlesearch.73e5f0c2')}
                      enterButton={<SearchOutlined/>} size="large" value={publicView ? publicInput : keywordInput}
                      maxLength={100}
                      allowClear disabled={!publicView && !keywordSearch && !organization}
                      readOnly={!publicView && !keywordSearch}
                      onChange={event => {
                        if (publicView) {
                          setPublicInput(event.target.value);
                          if (!event.target.value.trim()) setPublicKeyword('');
                          return;
                        }
          setKeywordInput(event.target.value);
          if (!event.target.value) setKeyword('');
                      }} onSearch={(value, _event, info) => {
          if (info?.source === 'clear') return;
          if (publicView) {
            const next = value.trim();
            if (next === publicKeyword) void publicFeed.refetch();
            else setPublicKeyword(next);
            return;
          }
          setKeyword(value.trim());
          applyTagName(tagInput);
        }}/>
        {!publicView && activeTag && <div className="flex flex-wrap items-center gap-2">
          {savedTag.isError ? <Alert type="warning" title="当前标签筛选不可用，请重试或清除筛选"
                                     action={<Button size="small"
                                                     onClick={() => void savedTag.refetch()}>重试</Button>}/>
            : savedTag.data ? <Typography.Text>
              {savedTag.data.path.map(item => item.name).concat(savedTag.data.name).join(' / ')}
              {savedTag.data.state === 'ARCHIVED' && ' · 已归档'}
            </Typography.Text> : <span role="status">正在读取筛选标签…</span>}
          <Button size="small" onClick={() => {
            setTag('');
            setTagInput('');
            onTagSelection?.(undefined);
          }}>清除标签筛选</Button>
        </div>}
        {!publicView && selectedFolder && <Typography.Text type="secondary">
          {i18nText('app.article.article.articlehome.folderSearchScope', {path: selectedFolder.path})}
        </Typography.Text>}
        {!publicView && scopeNotices.length > 0 && <Typography.Text type="secondary" role="status">
          {scopeNotices.map(notice => i18nText(`app.article.article.articlehome.${notice}`)).join(' ')}
        </Typography.Text>}
        {!publicView && authorNeedsValidation && authorValidation.isError && <Alert type="warning"
                                                                     title={i18nText('app.article.article.articlehome.authorValidationFailed')}
                                                                     action={<div className="flex gap-2">
                                                                       <Button size="small"
                                                                               onClick={() => void authorValidation.refetch()}>{i18nText('app.article.article.articlehome.retry')}</Button>
                                                                       <Button size="small"
                                                                               onClick={() => setAuthor(undefined)}>{i18nText('app.article.article.articlehome.clearAuthor')}</Button>
                                                                     </div>}/>}
        {conditionsExpanded && publicTags && !publicView && onTagSelection &&
          <Button onClick={() => setTagPicker(true)}>从标签树选择</Button>}
        {conditionsExpanded &&
          <ArticleHomeFilters userId={userId} disabled={publicView} workspaceFilters={searchWorkspaceFilters}
                              catalogId={catalogId}
                              tag={tagInput} tagSearch={organization} onTag={setTagInput}
                              onApplyTag={publicTags ? applyTagName : undefined}
                                                   keywordSearch={keywordSearch}
                                                   titleOnly={titleOnly} onTitleOnly={value => {
          setTitleOnly(value);
          if (value) setSemanticSearch(false);
        }} semanticSearch={searchMode === 'HYBRID'}
                                                   onSemanticSearch={canSearchSemantically ? setSemanticSearch : undefined}
                              folderName={selectedFolder?.folder.name}
                                                   onChooseFolder={organization && keywordSearch ? () => setFolderPickerOpen(true) : undefined}
                              onClearFolder={() => {
                                setFolder(undefined);
                                setScopeNotices([]);
                              }} author={author?.option}
                              onAuthor={option => {
                                setAuthor(option ? {option, scopeKey: authorScopeKey} : undefined);
                                setScopeNotices([]);
                              }}
                                                   characterCount={characterCount}
                                                   onCharacterCount={setCharacterCount}/>}
        {!publicView && !conditionsExpanded && (tag || filters || restrictToTitle || effectiveMode === 'HYBRID') &&
          <Typography.Text
            type="secondary">{i18nText('app.article.article.articlehome.filtersActive')}</Typography.Text>}
      </div>

      {tagPicker && <ArticleHomeTagPicker key={workspaceFilterKey} userId={userId} preference={directory.preference}
                                          workspaces={workspaces} onClose={() => setTagPicker(false)}
                                          onSelect={selection => {
                                            setTagInput('');
                                            setTag('');
                                            setTagPicker(false);
                                            onTagSelection?.(selection);
                                          }}/>}
      {folderPickerOpen && <ArticleSearchFolderPicker key={workspaceFilterKey} userId={userId} workspaces={workspaces}
                                                      onClose={() => setFolderPickerOpen(false)}
                                                      onSelect={applyFolder}/>}

      {activeImport && !activeImport.workspace && <ArticleWorkspacePicker userId={userId} workspaces={workspaces}
                                                                          purpose="article-import-scope"
                                                                          title={i18nText('app.article.article.articlehome.importWorkspace')}
                                                                          onClose={() => setImport()}
                                                                          onSelect={workspace => setImport({
                                                                            ...activeImport,
                                                                            workspace
                                                                          })}/>}
      {activeImport && importWorkspace && <ArticleWorkspaceCollaboration kind="import" scope={importWorkspace.scope}
                                                                         distributedImport={capabilities.data?.distributedImport === true}
                                                                         targetFolderId={selectedFolder && sameScope(selectedFolder.folder.scope, importWorkspace.scope)
                                                                           ? selectedFolder.folder.id : undefined}
                                                                         targetFolderLabel={selectedFolder && sameScope(selectedFolder.folder.scope, importWorkspace.scope)
                                                                           ? selectedFolder.path : undefined}
                                                                         panelTitle={i18nText('app.article.article.articlehome.importTitle', {workspace: importWorkspace.name})}
                                                                         close={() => setImport()}
                                                                         onImported={() => {
                                                                           void queryClient.invalidateQueries({queryKey: ['article-home', userId]});
                                                                           void queryClient.invalidateQueries({queryKey: ['article-catalog', userId]});
                                                                         }}
                                                                         onOpen={articleId => {
                                                                           if (!mounted.current || activeImport.credential !== currentAiCredential()) return;
                                                                           if (currentImport.current === activeImport) {
                                                                             setImport();
                                                                             articleCreated({
                                                                               scope: importWorkspace.scope,
                                                                               articleId
                                                                             });
                                                                           } else {
                                                                             void queryClient.invalidateQueries({queryKey: ['article-home', userId]});
                                                                             void queryClient.invalidateQueries({queryKey: ['article-catalog', userId]});
                                                                           }
                                                                         }}/>}

      {templateRequest && templateRequest.credential === currentAiCredential() && (templateSession.data
        ? <ArticleTemplatePicker scope={templateRequest.scope} subjectId={templateSession.data} initialTitle=""
                                 onClose={() => setTemplateRequest(undefined)} onCreate={articleId => {
          if (!mounted.current || templateRequest.credential !== currentAiCredential()) return;
          setTemplateRequest(undefined);
          articleCreated({scope: templateRequest.scope, articleId});
        }}/>
        : <Alert type={templateSession.isError ? 'error' : 'info'} showIcon className="mx-auto mb-3 w-[80%]"
                 title={i18nText(templateSession.isError ? 'app.article.article.articlehome.templateSessionFailed' : 'app.article.article.articlehome.templateSessionLoading')}
                 closable={{onClose: () => setTemplateRequest(undefined)}}
                 action={templateSession.isError && <Button size="small" onClick={() => void templateSession.refetch()}>
                   {i18nText('app.article.article.articlehome.retry')}
                 </Button>}/>)}

      {!publicView && failed && <Alert type="error" showIcon className="mx-auto mb-3 w-[80%]"
                        title={i18nText(semanticUnavailable ? 'app.article.article.articlehome.semanticUnavailable'
                          : 'app.article.article.articlehome.loadFailed')}
                        action={<Button size="small" onClick={retry}>{i18nText('app.article.article.articlehome.retry')}</Button>}/>}
      {!publicView && unavailable && <Alert type="info" showIcon className="mx-auto mb-3 w-[80%]"
        title={i18nText('app.article.article.articlehome.unavailable')}/>}
      {searchMode === 'HYBRID' && data?.pages[0]?.mode === 'HYBRID' &&
        <Typography.Text type="secondary" className="ml-[10%] mb-3">
          {i18nText('app.article.article.articlehome.hybridCoverage')}
        </Typography.Text>}

      {data?.pages.some(page => page.scanLimited) && <Typography.Text type="secondary" className="ml-[10%] mb-3">
        {i18nText('app.article.article.articlehome.searchLimited')}
      </Typography.Text>}

      {!publicView && loading && (showCards ?
        <Row gutter={[16, 16]} className="mx-24"><ArticleSkeleton showType="cards"/></Row>
        : <div className="ml-[10%] w-[80%]"><ArticleSkeleton showType="list"/></div>)}

      {!publicView && writing && !authorNeedsValidation && tagReady && feed.isSuccess && !hasNextPage && articles.size === 0 &&
        <Empty description={i18nText('app.article.article.articlehome.da627558')}/>}

      {!showCards && articles.size > 0 && <div className="ml-[10%] mb-3 text-[#8c8c8c]">
        {i18nText(hasNextPage || data?.pages.some(page => page.scanLimited)
          ? 'app.article.article.articlehome.loaded' : 'app.article.article.articlehome.c9824fab')}{' '}
        {articles.size} {i18nText('app.article.article.articlehome.fff6d41f')}
      </div>}

      <div ref={scroll} className="flex-1 min-h-0 overflow-y-auto scrollbar-none">
        {publicView ? <>
          {publicFeed.isLoading && <div className="mx-auto w-4/5"><ArticleSkeleton showType="list"/></div>}
          {publicFeed.isSuccess && !publicFeed.hasNextPage && !publicResults.size &&
            <Empty description={i18nText('app.article.sidebar.catalog.public.empty')}/>}
          {publicFeed.data?.pages.at(-1)?.scanLimited && <Typography.Text type="secondary" className="ml-[10%] mb-3">
            {i18nText('app.article.article.articlehome.searchLimited')}
          </Typography.Text>}
          <div className="flex flex-wrap justify-center gap-3.75">
            {[...publicResults.values()].map(item => <button key={item.publicationId} type="button"
                                                             className="w-4/5 cursor-pointer rounded-lg border border-[var(--ant-color-border-secondary)] bg-[var(--ant-color-bg-container)] px-4 py-3 text-start hover:border-[var(--ant-color-primary)]"
                                                             onClick={() => {
                                                               publicScroll.current = scroll.current?.scrollTop;
                                                               onPublicArticleSelect?.(item.publicationId, item.articleId);
                                                             }}>
              <span
                className="block truncate font-semibold">{item.title || i18nText('app.article.sidebar.spacetree.f817a1f4')}</span>
              {item.excerpt &&
                <span className="mt-1 line-clamp-2 text-[var(--ant-color-text-secondary)]">{item.excerpt}</span>}
            </button>)}
          </div>
          {(publicFeed.isError || publicFeed.hasNextPage) && <div className="py-4 text-center">
            <Button loading={publicFeed.isFetching} onClick={() => {
              if (publicFeed.isError) void publicFeed.refetch();
              else void publicFeed.fetchNextPage({cancelRefetch: false});
            }}>{i18nText(`app.article.sidebar.catalog.public.${publicFeed.isError ? 'retry' : 'more'}`)}</Button>
          </div>}
        </> : <>
          <div className={`flex flex-wrap gap-3.75 ${!showCards ? 'justify-center' : ''}`}>
            {Array.from(articles, ([key, {article, excerpt, nodeId}]) => (
              <ArticleCardPreview
                key={key}
                showType={showCards ? 'card' : 'list'}
                title={article.title}
                cover={article.cover ?? undefined}
                coverContent={article.coverAttachmentId ? <ArticleAttachmentCover article={article}/> : undefined}
                summary={article.summary ?? undefined}
                content={excerpt || article.summary || undefined}
                keyword={keyword}
                onClick={() => onArticleSelect?.({
                  scope: article.scope,
                  articleId: article.articleId,
                  nodeId: nodeId ?? undefined
                })}
              />
            ))}
          </div>
          <div ref={sentinel} className="h-px"/>
          {feed.isFetchingNextPage && <div className="py-4 text-center">
            <Spin size="small"/>
            <span className="ml-2 text-[#8c8c8c]">{i18nText('app.article.article.articlehome.be8b77fe')}</span>
          </div>}
        </>}
      </div>
      <IcpFiling/>
    </div>
  );
}
