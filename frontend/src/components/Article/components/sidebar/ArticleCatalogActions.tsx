import {EllipsisOutlined} from '@ant-design/icons';
import {Alert, Button, Dropdown, Form, Input, InputNumber, type InputRef, Modal, Select, Spin} from 'antd';
import {useEffect, useRef, useState} from 'react';
import {ARTICLE_SCHEMA, type ArticleScope} from '@/services/arte-article/contract';
import {articleRandomId} from '@/services/arte-article/browserCrypto';
import {type Folder, getJoinPreview, getPosition, type Position, resource} from '@/services/arte-article/organization';
import {articlePost, type ArticleSummary, type ArticleTarget, type SaveReceipt} from '@/services/arte-article/writing';
import {i18nText} from '@/utils/i18n';
import {errorText} from '../../ArticleDiscussionPanel';
import {describeRecipient} from '../../ArticleSharingPanel';
import {useArticleOrganizationCommand} from '../../useArticleOrganizationCommand';
import styles from './ArticleCatalogSidebar.module.css';

export type CatalogItem = { kind: 'workspace'; scope: ArticleScope; name: string }
  | { kind: 'folder'; folder: Folder } | { kind: 'article'; article: ArticleSummary };
export type CatalogAction = 'create' | 'createArticle' | 'rename' | 'move' | 'reorder' | 'copy' | 'trash';
export type CatalogRequest = { item: CatalogItem; action: CatalogAction };
export type CatalogChange = { kind: 'move' | 'trash'; target: ArticleTarget; previous: number };

const labels = {
  rename: '重命名', move: '移动', reorder: '调整排序', trash: '移入回收站',
};
const actionLabel = (action: CatalogAction) => action === 'create' || action === 'createArticle' || action === 'copy'
  ? i18nText(`app.article.sidebar.catalog.${action}`) : labels[action];

export function CatalogActionMenu({item, actions, open}: {
  item: CatalogItem;
  actions: CatalogAction[];
  open: (request: CatalogRequest) => void;
}) {
  if (!actions.length) return null;
  const name = item.kind === 'workspace' ? item.name : item.kind === 'folder' ? item.folder.name : item.article.title;
  const menuLabel = `操作 · ${name || '未命名文章'}`;
  return <Dropdown trigger={['click']} destroyOnHidden menu={{
    'aria-label': menuLabel,
    items: actions.map(action => ({key: action, label: actionLabel(action), danger: action === 'trash'})),
    onClick: ({key}) => {
      const action = actions.find(candidate => candidate === key);
      if (action) open({item, action});
    },
  }}>
    <button type="button" className={styles.search} aria-label={menuLabel} aria-haspopup="menu">
      <EllipsisOutlined aria-hidden/>
    </button>
  </Dropdown>;
}

type DestinationPage = { items: { id: string; name: string }[]; nextCursor: string | null };

export function ArticleCatalogActions({request, close, canChangeArticle, onChanged, onCopy}: {
  request: CatalogRequest;
  close: () => void;
  canChangeArticle?: (target: ArticleTarget) => boolean;
  onChanged: (change?: CatalogChange) => void;
  onCopy: (target: ArticleTarget) => void;
}) {
  const {item, action} = request;
  const scope = item.kind === 'workspace' ? item.scope : item.kind === 'folder' ? item.folder.scope : item.article.scope;
  const folder = item.kind === 'folder' ? item.folder : undefined;
  const article = item.kind === 'article' ? item.article : undefined;
  const isCreating = action === 'create' || action === 'createArticle';
  const chooseDestination = action === 'move' || action === 'copy';
  const needsPosition = !!article && (action === 'move' || action === 'reorder');
  const needsName = action === 'create' || action === 'rename' || action === 'copy';
  const [name, setName] = useState(action === 'copy' ? `${article?.title || '未命名文章'}（副本）`.slice(0, 500)
    : action === 'rename' ? folder?.name ?? '' : '');
  const [rank, setRank] = useState<number | null>(folder?.rank ?? null);
  const [position, setPosition] = useState<Position>();
  const [destination, setDestination] = useState<string>();
  const [destinations, setDestinations] = useState<DestinationPage>();
  const [loadingMore, setLoadingMore] = useState(false);
  const [loadAttempt, setLoadAttempt] = useState(0);
  const [loadError, setLoadError] = useState('');
  const [preparing, setPreparing] = useState(false);
  const nameInput = useRef<InputRef>(null);
  const preparation = useRef(false);
  const command = useArticleOrganizationCommand();
  const [confirm, confirmContext] = Modal.useModal();
  const {tenantId, workspaceId} = scope;
  const articleId = article?.articleId;

  useEffect(() => {
    const controller = new AbortController();
    const current = {tenantId, workspaceId};
    const load = async () => {
      setLoadError('');
      try {
        const [found, page] = await Promise.all([
          needsPosition && articleId ? getPosition({scope: current, articleId}, controller.signal) : undefined,
          chooseDestination ? articlePost<DestinationPage>('folders/destinations', {scope: current}, controller.signal) : undefined,
        ]);
        if (controller.signal.aborted) return;
        if (found) {
          setPosition(found);
          setRank(found.rank);
        }
        if (page) {
          setDestinations(page);
          setDestination((action === 'move' ? found?.folderId ?? folder?.parentId : null) ?? '');
        }
      } catch (failure) {
        if (!controller.signal.aborted) setLoadError(errorText(failure));
      }
    };
    void load();
    return () => controller.abort();
  }, [action, articleId, chooseDestination, folder?.parentId, loadAttempt, needsPosition, tenantId, workspaceId]);

  async function moreDestinations() {
    if (!destinations?.nextCursor || loadingMore) return;
    setLoadingMore(true);
    command.setError('');
    try {
      const page = await articlePost<DestinationPage>('folders/destinations', {scope, cursor: destinations.nextCursor});
      setDestinations({items: [...destinations.items, ...page.items], nextCursor: page.nextCursor});
    } catch (failure) {
      command.setError(errorText(failure));
    } finally {
      setLoadingMore(false);
    }
  }

  const blocked = command.busy || command.pending || preparing;
  const ready = !loadError && (!needsPosition || !!position) && (!chooseDestination || !!destinations)
    && (!needsName || !!name.trim()) && (action !== 'reorder' || (rank !== null && Number.isSafeInteger(rank) && rank >= 0));

  async function submit() {
    if (blocked || !ready || preparation.current) return;
    if (article && (action === 'move' || action === 'trash') && canChangeArticle?.(article) === false) {
      command.setError('请先处理当前文章的修改或退出私有草稿，再继续此操作。');
      return;
    }
    const done = (change?: CatalogChange) => {
      onChanged(change);
      close();
    };
    const refresh = async () => onChanged();
    const folderId = destination || null;
    if (item.kind !== 'article') {
      if (action === 'createArticle') {
        preparation.current = true;
        setPreparing(true);
        command.setError('');
        try {
          let sharingConfirmation: string | undefined;
          if (folder) {
            const impact = await getJoinPreview(resource(scope, 'article-folder', folder.id));
            if (impact.recipients.length) {
              const approved = await confirm.confirm({
                title: '确认可能新增的读者',
                content: impact.recipients.map(describeRecipient).join('、'), okText: '确认新建'
              });
              if (!approved) return;
              sharingConfirmation = impact.confirmation;
            }
          }
          command.run<SaveReceipt>('articles/create', {
            scope, title: name.trim(), folderId: folder?.id, sharingConfirmation,
            document: {
              schemaVersion: ARTICLE_SCHEMA.schemaVersion,
              json: {type: 'doc', content: [{type: 'paragraph', attrs: {nodeId: articleRandomId()}}]}
            },
          }, receipt => {
            done();
            onCopy({scope, articleId: receipt.articleId});
          }, refresh);
        } catch (failure) {
          command.setError(errorText(failure));
        } finally {
          preparation.current = false;
          setPreparing(false);
        }
      } else if (action === 'create') {
        command.run('folders/create', {scope, parentId: folder?.id ?? null, name: name.trim()}, () => done(), refresh);
      } else if (folder) {
        command.run(`folders/${action}`, {
          scope, id: folder.id, expectedVersion: folder.version,
          ...(action === 'rename' ? {name: name.trim()} : {}),
          ...(action === 'reorder' ? {rank} : {}),
          ...(action === 'move' ? {parentId: folderId} : {}),
        }, () => done(), refresh);
      }
      return;
    }
    const target = {scope, articleId: item.article.articleId};
    const previous = item.article.articleVersion;
    if (action === 'trash') {
      command.run('articles/trash', {scope, items: [{articleId: target.articleId, expectedVersion: previous}]},
        () => done({kind: 'trash', target, previous}), refresh);
      return;
    }
    preparation.current = true;
    setPreparing(true);
    command.setError('');
    try {
      let sharingConfirmation: string | undefined;
      if (folderId && (action === 'copy' || action === 'move' && folderId !== position?.folderId)) {
        const impact = await getJoinPreview(resource(scope, 'article-folder', folderId));
        if (impact.recipients.length) {
          const confirmed = await confirm.confirm({
            title: '确认目标目录的共享范围',
            content: impact.recipients.map(describeRecipient).join('、'),
            okText: '继续',
          });
          if (!confirmed) return;
        }
        sharingConfirmation = impact.confirmation;
      }
      if (action === 'move' && canChangeArticle?.(target) === false) {
        command.setError('请先处理当前文章的修改或退出私有草稿，再继续此操作。');
        return;
      }
      if (action === 'copy') {
        command.run<SaveReceipt>('articles/copy', {
          source: target, revisionNo: item.article.revisionNo, title: name.trim(), folderId, sharingConfirmation,
        }, receipt => {
          done();
          onCopy({scope, articleId: receipt.articleId});
        }, refresh);
      } else if (position) {
        const path = action === 'reorder' ? 'articles/reorder' : 'articles/move';
        command.run<Position>(path, {
            target, expectedArticleVersion: previous, expectedPositionVersion: position.version,
            folderId: action === 'reorder' ? position.folderId : folderId,
            rank: action === 'reorder' ? rank : position.rank,
            sharingConfirmation,
          }, value => done(action === 'move' && value.version !== position.version ? {
            kind: 'move',
            target,
            previous
          } : undefined),
          refresh);
      }
    } catch (failure) {
      command.setError(errorText(failure));
    } finally {
      preparation.current = false;
      setPreparing(false);
    }
  }

  const targetName = folder?.name ?? article?.title;
  const title = targetName ? `${actionLabel(action)} · ${targetName}` : actionLabel(action);
  return <>
    {confirmContext}
    <Modal open title={title} okText={action === 'trash' ? '移入回收站' : '确认'}
           okButtonProps={{danger: action === 'trash', disabled: !ready || blocked}}
           confirmLoading={command.busy || preparing} cancelButtonProps={{disabled: blocked}}
           closable={!blocked} mask={{closable: !blocked}} keyboard={!blocked}
           afterOpenChange={open => {
             if (open && isCreating) nameInput.current?.focus({preventScroll: true});
           }}
           onCancel={close} onOk={() => void submit()}>
      {loadError && <Alert showIcon type="error" title={loadError}
                           action={<Button size="small"
                                           onClick={() => setLoadAttempt(value => value + 1)}>重试</Button>}/>}
      {!loadError && ((needsPosition && !position) || (chooseDestination && !destinations)) && <Spin/>}
      {command.error && <Alert className="mb-3" showIcon type="warning" title={command.error}
                               action={command.pending &&
                                 <Button size="small" loading={command.busy}
                                         onClick={command.retry}>重试原操作</Button>}/>}
      {action === 'trash' && <p>{folder ? '空目录可移入回收站。' : '文章的公开发布和免登录链接将撤回。'}</p>}
      {isCreating &&
        <p>将在{folder ? `目录「${folder.name}」` : '当前空间根目录'}中新建{action === 'create' ? '目录' : '空白文章'}。</p>}
      {action === 'copy' && <p>{i18nText('app.article.sidebar.catalog.copyHint')}</p>}
      <Form layout="vertical">
        {(needsName || action === 'createArticle') &&
          <Form.Item label={action === 'createArticle' ? '文章标题' : article ? '副本标题' : '目录名称'}
                     htmlFor="article-catalog-name">
            <Input ref={nameInput} id="article-catalog-name" value={name}
                   maxLength={article || action === 'createArticle' ? 500 : 100}
                 disabled={blocked} onChange={event => setName(event.target.value)}/>
        </Form.Item>}
        {action === 'reorder' && <Form.Item label="排序位置" htmlFor="article-catalog-rank" extra="序号越小越靠前。">
          <InputNumber id="article-catalog-rank" min={0} max={Number.MAX_SAFE_INTEGER} precision={0}
                       disabled={blocked} value={rank} onChange={setRank}/>
        </Form.Item>}
        {chooseDestination && destinations && <Form.Item label="目标目录" htmlFor="article-catalog-destination">
          <Select id="article-catalog-destination" value={destination} disabled={blocked}
                  options={[{value: '', label: '根目录'}, ...destinations.items.filter(row => row.id !== folder?.id)
                    .map(row => ({value: row.id, label: row.name}))]} onChange={setDestination}/>
          {destinations.nextCursor && <Button size="small" type="link" disabled={blocked}
                                              loading={loadingMore}
                                              onClick={() => void moreDestinations()}>更多目录</Button>}
        </Form.Item>}
      </Form>
    </Modal>
  </>;
}
