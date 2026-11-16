import {Alert, Button, Checkbox, Drawer, Empty, Input, Modal, Segmented, Select, Space, Tag, Typography} from 'antd';
import {useEffect, useState} from 'react';
import {allAccessibleArticles, type ArticleScope} from '@/services/arte-article/contract';
import {
  type CollectionView,
  type Container,
  type Folder,
  getJoinPreview,
  getPosition,
  listCollectionItems,
  listCollections,
  listFolders,
  type MemberPage,
  type Page,
  resource,
} from '@/services/arte-article/organization';
import {
  articlePost,
  type ArticleSummary,
  type ArticleTarget,
  listWritingArticles
} from '@/services/arte-article/writing';
import {ArticleDeliveryPanel} from './ArticleDeliveryPanel';
import {type Channel, collaborationWrite, downloadMarkdownBatch} from '@/services/arte-article/collaboration';
import {ArticleSharingPanel, describeRecipient} from './ArticleSharingPanel';
import {useArticleOrganizationCommand} from './useArticleOrganizationCommand';

interface ContainerForm {
  kind: 'folder' | 'collection';
  mode: 'create' | 'edit' | 'copy' | 'move' | 'reorder';
  name: string;
  description: string;
  cover: string;
  parent?: string | null;
  rank?: number;
  folder?: Folder;
  collection?: CollectionView;
}

export function ArticleOrganizationPanel({scope, article, onOpen, onClose, collaboration, panelTitle}: {
  scope: ArticleScope;
  article?: ArticleTarget;
  collaboration?: boolean;
  panelTitle?: string;
  onOpen: (articleId: string) => void;
  onClose: () => void;
}) {
  const command = useArticleOrganizationCommand();
  const [modal, modalContext] = Modal.useModal();
  const [tab, setTab] = useState<'folders' | 'collections'>(article ? 'collections' : 'folders');
  const [parents, setParents] = useState<Folder[]>([]);
  const [folders, setFolders] = useState<Folder[]>([]);
  const [folderArticles, setFolderArticles] = useState<ArticleSummary[]>([]);
  const [collections, setCollections] = useState<Page<CollectionView>>();
  const [selected, setSelected] = useState<CollectionView>();
  const [members, setMembers] = useState<MemberPage>();
  const [memberTitles, setMemberTitles] = useState<Record<string, string>>({});
  const [candidates, setCandidates] = useState<ArticleSummary[]>();
  const [candidateCursor, setCandidateCursor] = useState<string | null>(null);
  const [checked, setChecked] = useState<string[]>([]);
  const [folderOptions, setFolderOptions] = useState<{ id: string; name: string }[]>([]);
  const [form, setForm] = useState<ContainerForm>();
  const [copyItems, setCopyItems] = useState<{
    version: number;
    options: { value: string; label: string }[];
    page: number;
    more: boolean
  }>();
  const [copySelection, setCopySelection] = useState<string[]>([]);
  const [folderCopy, setFolderCopy] = useState<{ items: ArticleSummary[]; page: number; more: boolean }>();
  const [selectedArticles, setSelectedArticles] = useState<string[]>([]);
  const [exporting, setExporting] = useState(false);
  const [batchFolder, setBatchFolder] = useState<string>();
  const [folderOptionCursor, setFolderOptionCursor] = useState<string | null>(null);
  const [delivery, setDelivery] = useState<{ source: Container; channel: Channel }>();
  const [sharing, setSharing] = useState<Container>();
  const [page, setPage] = useState(1);
  const [memberPage, setMemberPage] = useState(1);
  const [reload, setReload] = useState(0);
  const [loading, setLoading] = useState(true);
  const [trashed, setTrashed] = useState(false);
  const [preparing, setPreparing] = useState(false);
  const parent = parents.at(-1);
  const collectionId = selected?.collection.resource.resourceId;
  const blocked = preparing || command.busy || command.pending;
  const refresh = () => setReload(value => value + 1);
  const report = (failure: unknown) => command.setError(failure instanceof Error ? failure.message : '操作未完成');

  useEffect(() => {
    const controller = new AbortController();
    setLoading(true);
    const load = async () => {
      try {
        if (tab === 'folders') {
          const result = trashed
            ? await articlePost<{ folders: Folder[]; articles: ArticleSummary[] }>('folders/trashed', {
              scope,
              page: {current: page, size: 30}
            }, controller.signal)
            : await listFolders(scope, parent?.id ?? null, page, controller.signal);
          if (!controller.signal.aborted) {
            setFolders(result.folders);
            setFolderArticles(result.articles);
          }
        } else {
          const result = trashed
            ? await articlePost<Page<CollectionView>>('collections/trashed', {
              scope,
              page: {current: page, size: 30}
            }, controller.signal)
            : await listCollections(scope, page, controller.signal);
          if (!controller.signal.aborted) setCollections(result);
        }
      } catch (failure) {
        if (!controller.signal.aborted) report(failure);
      } finally {
        if (!controller.signal.aborted) setLoading(false);
      }
    };
    void load();
    return () => controller.abort();
  }, [scope, tab, parent?.id, page, reload, trashed]);

  useEffect(() => {
    const controller = new AbortController();
    if (!collectionId) return () => controller.abort();
    const target = resource(scope, 'collection', collectionId);
    listCollectionItems(target, memberPage, controller.signal).then(async result => {
      if (controller.signal.aborted) return;
      setMembers(result);
      const titles = await articlePost<Record<string, string>>('collections/memberTitles',
        {target, page: {current: memberPage, size: 30}}, controller.signal);
      if (!controller.signal.aborted) setMemberTitles(titles);
    }).catch(failure => {
      if (!controller.signal.aborted) report(failure);
    });
    return () => controller.abort();
  }, [scope, collectionId, memberPage, reload]);

  const openCandidates = async (next?: string) => {
    try {
      const result = await listWritingArticles({...allAccessibleArticles(), workspaceFilters: [scope], cursor: next});
      setCandidates(current => next ? [...(current ?? []), ...result.items] : result.items);
      setCandidateCursor(result.nextCursor);
    } catch (failure) {
      report(failure);
    }
  };

  const joinConfirmation = async (target: Container) => {
    const preview = await getJoinPreview(target);
    if (!preview.recipients.length) return undefined;
    const approved = await modal.confirm({
      title: '确认可能新增的读者',
      content: preview.recipients.map(describeRecipient).join('、'),
      okText: '确认加入',
    });
    return approved ? preview.confirmation : null;
  };

  const changeMembers = async (kind: 'addItems' | 'removeItems' | 'reorder', ids: string[]) => {
    if (!selected || !members || blocked) return;
    setPreparing(true);
    try {
      const target = resource(scope, 'collection', selected.collection.resource.resourceId);
      const sharingConfirmation = kind === 'addItems' ? await joinConfirmation(target) : undefined;
      if (sharingConfirmation === null) return;
      command.run(`collections/${kind}`, {
        target, articleIds: ids, expectedMembershipVersion: members.membershipVersion, sharingConfirmation,
      }, () => {
        setCandidates(undefined);
        setChecked([]);
        refresh();
      });
    } catch (failure) {
      report(failure);
    } finally {
      setPreparing(false);
    }
  };

  const updateForm = (fields: Partial<ContainerForm>) => setForm(value => value && {...value, ...fields});
  const completeForm = () => {
    setForm(undefined);
    setCopyItems(undefined);
    setFolderCopy(undefined);
    setCopySelection([]);
    refresh();
  };

  const submitForm = () => {
    if (!form) return;
    if (form.kind === 'folder') {
      const {folder, name, parent: parentId, rank} = form;
      const operation = form.mode === 'edit' ? 'rename' : form.mode;
      command.run(`folders/${operation}`, {
        scope, id: folder?.id, expectedVersion: folder?.version,
        name, parentId, rank, articles: form.mode === 'copy' ? folderCopy?.items
          .filter(item => copySelection.includes(item.articleId)).map(({articleId, revisionNo}) => ({
            articleId,
            revisionNo
          })) : undefined
      }, completeForm);
    } else {
      const value = form.collection?.collection;
      const target = value && resource(scope, 'collection', value.resource.resourceId);
      const path = form.mode === 'edit' ? 'update' : form.mode;
      command.run(`collections/${path}`, {
        scope,
        target,
        expectedVersion: value?.version,
        expectedMembershipVersion: copyItems?.version ?? value?.membershipVersion,
        name: form.name,
        description: form.description,
        cover: form.cover || null,
        articleIds: form.mode === 'copy' ? copySelection : undefined
      }, completeForm);
    }
  };

  const loadCopyMembers = async (source: CollectionView, current: number) => {
    const target = resource(scope, 'collection', source.collection.resource.resourceId);
    const [value, titles] = await Promise.all([
      listCollectionItems(target, current),
      articlePost<Record<string, string>>('collections/memberTitles', {target, page: {current, size: 30}}),
    ]);
    if (current > 1 && copyItems?.version !== value.membershipVersion) {
      throw new Error('集合成员已变化，请重新选择要复制的成员。');
    }
    const options = value.members.records.map(member => ({
      value: member.resourceId,
      label: titles[member.resourceId] || '未命名文章'
    }));
    setCopyItems({
      version: value.membershipVersion, options: current === 1 ? options : [...(copyItems?.options ?? []), ...options],
      page: current, more: current * value.members.size < value.members.total
    });
  };

  const openCopy = async (source: CollectionView) => {
    try {
      setCopySelection([]);
      await loadCopyMembers(source, 1);
      setForm({
        kind: 'collection', mode: 'copy', name: `${source.collection.name}（副本）`,
        description: source.collection.description, cover: source.cover ?? '', collection: source
      });
    } catch (failure) {
      report(failure);
    }
  };

  const loadFolderCopy = async (folder: Folder, current: number) => {
    const result = await listFolders(scope, folder.id, current);
    setFolderCopy({
      items: current === 1 ? result.articles : [...(folderCopy?.items ?? []), ...result.articles],
      page: current, more: result.articles.length === 30
    });
  };

  const openFolderCopy = async (folder: Folder) => {
    try {
      setCopySelection([]);
      await loadFolderCopy(folder, 1);
      setForm({
        kind: 'folder', mode: 'copy', name: `${folder.name}（副本）`,
        description: '', cover: '', folder, parent: parent?.id
      });
    } catch (failure) {
      report(failure);
    }
  };

  const loadDestinations = async (cursor?: string) => {
    const found = await articlePost<{ items: { id: string; name: string }[]; nextCursor: string | null }>(
      'folders/destinations', {scope, cursor});
    setFolderOptions(current => cursor ? [...current, ...found.items] : found.items);
    setFolderOptionCursor(found.nextCursor);
  };

  const moveFolder = async (folder: Folder) => {
    try {
      await loadDestinations();
      setForm({
        kind: 'folder', mode: 'move', name: folder.name, description: '', cover: '',
        folder, parent: folder.parentId
      });
    } catch (failure) {
      report(failure);
    }
  };

  const exportSelected = async () => {
    const selected = new Map(folderArticles.map(article => [article.articleId, article]));
    const items = selectedArticles.flatMap(articleId => {
      const article = selected.get(articleId);
      return article ? [{articleId, revisionNo: article.revisionNo}] : [];
    });
    if (!items.length) return;
    setExporting(true);
    try {
      await downloadMarkdownBatch(scope, items);
    } catch (failure) {
      report(failure);
    } finally {
      setExporting(false);
    }
  };

  const submitBatchMove = async () => {
    if (batchFolder === undefined || blocked) return;
    const articles = folderArticles.filter(article => selectedArticles.includes(article.articleId));
    setPreparing(true);
    try {
      const positions = await Promise.all(articles.map(article => getPosition({scope, articleId: article.articleId})));
      const sharingConfirmation = batchFolder ? await joinConfirmation(resource(scope, 'article-folder', batchFolder)) : undefined;
      if (sharingConfirmation === null) return;
      command.run('articles/batchMove', {
        scope, folderId: batchFolder || null, sharingConfirmation,
        items: articles.map((article, index) => ({
          articleId: article.articleId, articleVersion: article.articleVersion,
          positionVersion: positions[index].version
        })),
      }, () => {
        setBatchFolder(undefined);
        setSelectedArticles([]);
        refresh();
      });
    } catch (failure) {
      report(failure);
    } finally {
      setPreparing(false);
    }
  };

  const switchPage = (value: number) => {
    setPage(value);
    setSelected(undefined);
    setMembers(undefined);
    setSelectedArticles([]);
  };

  const hasNext = tab === 'folders' ? folders.length === 30 || folderArticles.length === 30
    : !!collections && collections.current * collections.size < collections.total;

  return <Drawer open title={panelTitle ?? '目录与集合'} onClose={onClose} width={720}>
    {modalContext}
    {command.error && <Alert className="mb-3" type="warning" title={command.error}
                             action={command.pending &&
                               <Button loading={command.busy} onClick={command.retry}>重试原操作</Button>}/>}
    <Space wrap className="mb-4">
      <Segmented<'folders' | 'collections'> value={tab} options={[{value: 'folders', label: '目录'}, {
        value: 'collections',
        label: '集合'
      }]}
                                            onChange={value => {
                                              setTab(value);
                                              switchPage(1);
                                              setTrashed(false);
                                            }}/>
      <Button onClick={() => {
        setTrashed(value => !value);
        switchPage(1);
      }}>{trashed ? '查看正常项目' : '查看已移除项目'}</Button>
      {!trashed && <Button type="primary" disabled={blocked} onClick={() => setForm({
        kind: tab === 'folders' ? 'folder' : 'collection',
        mode: 'create',
        name: '',
        description: '',
        cover: '',
        parent: parent?.id,
      })}>{tab === 'folders' ? '新建目录' : '新建集合'}</Button>}
    </Space>
    {tab === 'folders' && <>
      {!trashed && <Space wrap className="mb-3">
        <Button type="link" onClick={() => {
          setParents([]);
          switchPage(1);
        }}>根目录</Button>
        {parents.map((folder, index) => <Button key={folder.id} type="link" onClick={() => {
          setParents(value => value.slice(0, index + 1));
          switchPage(1);
        }}>{folder.name}</Button>)}
      </Space>}
      {folders.map(folder => <div key={folder.id} className="mb-2 flex flex-wrap items-center gap-2">
        <Button type="link" disabled={trashed} onClick={() => {
          setParents(value => [...value, folder]);
          switchPage(1);
        }}>{folder.name}</Button>
        {trashed ? <Button size="small" disabled={blocked} onClick={() => command.run('folders/restore',
            {scope, id: folder.id, expectedVersion: folder.version, parentId: null}, refresh)}>恢复到根目录</Button> :
          <Space wrap>
            <Button size="small" disabled={blocked} onClick={() => setForm({
              kind: 'folder', mode: 'edit',
              name: folder.name, description: '', cover: '', folder
            })}>重命名</Button>
            <Button size="small" disabled={blocked} onClick={() => void moveFolder(folder)}>移动</Button>
            <Button size="small" disabled={blocked} onClick={() => setForm({
              kind: 'folder', mode: 'reorder',
              name: folder.name, description: '', cover: '', folder, rank: folder.rank
            })}>排序</Button>
            <Button size="small" disabled={blocked} onClick={() => void openFolderCopy(folder)}>复制目录</Button>
            <Button size="small" onClick={() => setSharing(resource(scope, 'article-folder', folder.id))}>共享</Button>
            {collaboration && <>
              <Button size="small" onClick={() => setDelivery({
                source: resource(scope, 'article-folder', folder.id),
                channel: 'publication'
              })}>公开发布</Button>
              <Button size="small" onClick={() => setDelivery({
                source: resource(scope, 'article-folder', folder.id),
                channel: 'sharing/links'
              })}>免登录链接</Button>
            </>}
            <Button size="small" danger disabled={blocked} onClick={() => modal.confirm({
              title: '移除此目录？', content: '只可移除空目录。',
              onOk: () => command.run('folders/trash', {
                scope,
                id: folder.id,
                expectedVersion: folder.version
              }, refresh),
            })}>移除</Button>
          </Space>}
      </div>)}
      {folderArticles.length > 0 && <div className="mt-3">
        <Button disabled={blocked || !selectedArticles.length} onClick={() => void loadDestinations()
          .then(() => setBatchFolder('')).catch(report)}>移动所选文章</Button>
        {collaboration &&
          <Button loading={exporting} disabled={blocked || !selectedArticles.length || selectedArticles.length > 50}
                  onClick={() => void exportSelected()}>合并导出 Markdown</Button>}
        {collaboration && <Button danger disabled={blocked || !selectedArticles.length || selectedArticles.length > 50}
                                  onClick={() => modal.confirm({
                                    title: '将所选文章移入回收站？', content: '所选文章的公开发布和免登录链接会撤回。',
                                    onOk: () => collaborationWrite('articles/batchTrash', {
                                      scope, items: folderArticles
                                        .filter(item => selectedArticles.includes(item.articleId))
                                        .map(item => ({
                                          articleId: item.articleId,
                                          expectedVersion: item.articleVersion
                                        }))
                                    })
                                      .then(() => {
                                        setSelectedArticles([]);
                                        refresh();
                                      }).catch(report),
                                  })}>所选文章移入回收站</Button>}
        <Checkbox.Group className="mt-2 flex flex-col gap-2" value={selectedArticles}
                        onChange={values => setSelectedArticles(values.map(String))}>
          {folderArticles.map(item => <div key={item.articleId} className="flex items-center">
            <Checkbox value={item.articleId} aria-label={`选择 ${item.title || '未命名文章'}`}/>
            <Button type="link" onClick={() => onOpen(item.articleId)}>{item.title || '未命名文章'}</Button>
          </div>)}
        </Checkbox.Group>
      </div>}
      {!loading && folders.length === 0 && folderArticles.length === 0 && <Empty description="没有可读项目"/>}
    </>}
    {tab === 'collections' && <>
      {collections?.records.map(item => {
        const value = item.collection;
        const id = value.resource.resourceId;
        const target = resource(scope, 'collection', id);
        return <div key={id} className="mb-2 flex flex-wrap items-center gap-2">
          <Button type="link" disabled={trashed} onClick={() => {
            setSelected(item);
            setMembers(undefined);
            setMemberPage(1);
          }}>
            {value.name}
          </Button>
          {trashed ? <Button size="small" disabled={blocked} onClick={() => command.run('collections/restore',
              {target, expectedVersion: value.version}, refresh)}>恢复</Button> :
            <Space wrap>
              <Button size="small" disabled={blocked} onClick={() => setForm({
                kind: 'collection', mode: 'edit',
                name: value.name, description: value.description, cover: item.cover ?? '', collection: item
              })}>属性</Button>
              <Button size="small" disabled={blocked} onClick={() => void openCopy(item)}>复制集合</Button>
              <Button size="small" onClick={() => setSharing(target)}>共享</Button>
              <Button size="small" danger disabled={blocked} onClick={() => modal.confirm({
                title: '移除此集合？',
                onOk: () => command.run('collections/trash', {target, expectedVersion: value.version}, () => {
                  setSelected(undefined);
                  refresh();
                }),
              })}>移除</Button>
            </Space>}
        </div>;
      })}
      {!loading && !collections?.records.length && <Empty description="没有可读集合"/>}
      {selected && members && !trashed && <section className="mt-4 border-t pt-3">
        <Typography.Title level={5}>{selected.collection.name} · {members.members.total} 篇可读文章</Typography.Title>
        {selected.collection.description && <p>{selected.collection.description}</p>}
        <Space wrap>
          <Button disabled={blocked} onClick={() => void openCandidates()}>选择文章加入</Button>
          {collaboration && <>
            <Button onClick={() => setDelivery({
              source: resource(scope, 'collection', selected.collection.resource.resourceId),
              channel: 'publication'
            })}>公开发布</Button>
            <Button onClick={() => setDelivery({
              source: resource(scope, 'collection', selected.collection.resource.resourceId),
              channel: 'sharing/links'
            })}>免登录链接</Button>
          </>}
          {article && <Button type="primary" disabled={blocked}
                              onClick={() => void changeMembers('addItems', [article.articleId])}>加入当前文章</Button>}
        </Space>
        {members.members.records.map((item, index, rows) => <div key={item.resourceId}
                                                                 className="mt-2 flex items-center gap-2">
          <Button type="link"
                  onClick={() => onOpen(item.resourceId)}>{memberTitles[item.resourceId] || '未命名文章'}</Button>
          <Button size="small" disabled={index === 0 || blocked} onClick={() =>
            void changeMembers('reorder', [item.resourceId, rows[index - 1].resourceId])}>上移</Button>
          <Button size="small" disabled={index === rows.length - 1 || blocked} onClick={() =>
            void changeMembers('reorder', [rows[index + 1].resourceId, item.resourceId])}>下移</Button>
          <Button size="small" disabled={blocked}
                  onClick={() => void changeMembers('removeItems', [item.resourceId])}>移出</Button>
        </div>)}
        <Space className="mt-2">
          {memberPage > 1 && <Button onClick={() => setMemberPage(value => value - 1)}>上一页成员</Button>}
          {memberPage * members.members.size < members.members.total &&
            <Button onClick={() => setMemberPage(value => value + 1)}>下一页成员</Button>}
        </Space>
      </section>}
    </>}
    <Space className="mt-3">
      {page > 1 && <Button onClick={() => switchPage(page - 1)}>上一页</Button>}
      {hasNext && <Button onClick={() => switchPage(page + 1)}>下一页</Button>}
      {loading && <Tag>加载中</Tag>}
    </Space>
    <Modal open={!!form} title={form?.kind === 'folder' ? '目录设置' : '集合设置'} onCancel={() => setForm(undefined)}
           onOk={submitForm} confirmLoading={command.busy} okButtonProps={{disabled: blocked || !form?.name.trim()}}>
      <Space direction="vertical" className="w-full">
        {form?.mode !== 'move' && form?.mode !== 'reorder' && <Input aria-label="名称" value={form?.name}
                                                                     maxLength={100}
                                                                     onChange={event => updateForm({name: event.target.value})}/>}
        {form?.mode === 'move' && <Select aria-label="目标目录" className="w-full"
                                          value={form.parent ?? ''}
                                          onChange={value => updateForm({parent: value || null})}
                                          options={[{
                                            value: '',
                                            label: '根目录'
                                          }, ...folderOptions.filter(folder => folder.id !== form.folder?.id)
                                            .map(folder => ({value: folder.id, label: folder.name}))]}/>}
        {form?.mode === 'move' && folderOptionCursor && <Button onClick={() =>
          void loadDestinations(folderOptionCursor).catch(report)}>更多目录</Button>}
        {form?.mode === 'reorder' && <Input aria-label="排序位置" type="number" min={0}
                                            value={form.rank}
                                            onChange={event => updateForm({rank: Number(event.target.value)})}/>}
        {form?.kind === 'folder' && form.mode === 'copy' && <Select aria-label="随目录复制的直属文章"
                                                                    placeholder="选择要复制的直属文章" mode="multiple"
                                                                    className="w-full" showSearch
                                                                    optionFilterProp="label"
                                                                    maxCount={96} value={copySelection}
                                                                    onChange={setCopySelection}
                                                                    options={folderCopy?.items.map(item => ({
                                                                      value: item.articleId,
                                                                      label: item.title || '未命名文章'
                                                                    })) ?? []}/>}
        {form?.kind === 'folder' && form.mode === 'copy' && form.folder && folderCopy?.more && <Button onClick={() => {
          if (form.folder) void loadFolderCopy(form.folder, folderCopy.page + 1).catch(report);
        }}>更多直属文章</Button>}
        {form?.kind === 'collection' && <>
          <Input.TextArea aria-label="集合描述" placeholder="描述" value={form.description} maxLength={1000}
                          onChange={event => updateForm({description: event.target.value})}/>
          <Input aria-label="集合封面" placeholder="HTTPS 封面地址" value={form.cover}
                 onChange={event => updateForm({cover: event.target.value})}/>
          {form.mode === 'copy' && <Select aria-label="保留的集合成员" placeholder="选择要保留的成员" mode="multiple"
                                           className="w-full" showSearch optionFilterProp="label" maxCount={98}
                                           options={copyItems?.options ?? []}
                                           value={copySelection} onChange={setCopySelection}/>}
          {form.mode === 'copy' && form.collection && copyItems?.more && <Button onClick={() => {
            if (form.collection) void loadCopyMembers(form.collection, copyItems.page + 1).catch(report);
          }}>更多成员</Button>}
        </>}
      </Space>
      {command.error && <Alert type="warning" title={command.error}
                               action={command.pending && <Button onClick={command.retry}>重试原操作</Button>}/>}
    </Modal>
    <Modal open={batchFolder !== undefined} title="移动所选文章" onCancel={() => setBatchFolder(undefined)}
           onOk={() => void submitBatchMove()} okButtonProps={{disabled: blocked || selectedArticles.length === 0}}>
      <Select aria-label="批量移动目标目录" value={batchFolder} onChange={setBatchFolder} className="w-full"
              options={[{value: '', label: '根目录'}, ...folderOptions.map(folder => ({
                value: folder.id,
                label: folder.name
              }))]}/>
      {folderOptionCursor &&
        <Button onClick={() => void loadDestinations(folderOptionCursor).catch(report)}>更多目录</Button>}
    </Modal>
    <Modal open={!!candidates} title="加入文章" onCancel={() => {
      setCandidates(undefined);
      setChecked([]);
    }}
           onOk={() => void changeMembers('addItems', checked)}
           okButtonProps={{disabled: blocked || checked.length === 0}}>
      <Select aria-label="选择文章" mode="multiple" showSearch optionFilterProp="label" className="w-full"
              value={checked} onChange={setChecked} maxCount={99}
              options={candidates?.map(item => ({value: item.articleId, label: item.title || '未命名文章'}))}/>
      {candidateCursor &&
        <Button className="mt-2" onClick={() => void openCandidates(candidateCursor)}>加载更多文章</Button>}
    </Modal>
    {delivery && <ArticleDeliveryPanel source={delivery.source} channel={delivery.channel} open
                                       close={() => setDelivery(undefined)}/>}
    {sharing && <ArticleSharingPanel target={sharing} onClose={() => setSharing(undefined)}/>}
  </Drawer>;
}
