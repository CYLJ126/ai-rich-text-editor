import {Alert, Button, Input, Modal, Select, Space, Tag} from 'antd';
import {useEffect, useMemo, useState} from 'react';
import {
  type ArticleTags,
  getJoinPreview,
  getPersonal,
  getPosition,
  getTags,
  type Personal,
  type Position,
  resource,
} from '@/services/arte-article/organization';
import {articlePost, type ArticleTarget, type SaveReceipt} from '@/services/arte-article/writing';
import {ArticleOrganizationPanel} from './ArticleOrganizationPanel';
import {ArticleSharingPanel, describeRecipient} from './ArticleSharingPanel';
import {useArticleOrganizationCommand} from './useArticleOrganizationCommand';

export function ArticleOrganizationControls({target, title, version, revision, editable, clean, onOpen, onChanged}: {
  target: ArticleTarget;
  title: string;
  version: number;
  revision: number;
  editable: boolean;
  clean: boolean;
  onOpen: (articleId: string) => void;
  onChanged: (previous: number, next: number) => void;
}) {
  const command = useArticleOrganizationCommand();
  const [confirm, confirmationContext] = Modal.useModal();
  const [personal, setPersonal] = useState<Personal>();
  const [tags, setTags] = useState<ArticleTags>();
  const [tagEdit, setTagEdit] = useState<string[]>();
  const [position, setPosition] = useState<Position>();
  const [move, setMove] = useState<{ folderId: string; rank: number }>();
  const [destinations, setDestinations] = useState<{ id: string; name: string }[]>([]);
  const [destinationCursor, setDestinationCursor] = useState<string | null>(null);
  const [preparing, setPreparing] = useState(false);
  const [copyTitle, setCopyTitle] = useState<string>();
  const [collections, setCollections] = useState(false);
  const [sharing, setSharing] = useState(false);
  const ref = useMemo(() => resource(target.scope, 'article', target.articleId), [target.scope, target.articleId]);
  const blocked = command.busy || command.pending || preparing;
  const report = (failure: unknown) => command.setError(failure instanceof Error ? failure.message : '操作未完成');

  useEffect(() => {
    const controller = new AbortController();
    void getPersonal(target, controller.signal).then(value => {
      if (!controller.signal.aborted) setPersonal(value);
    }).catch(failure => {
      if (!controller.signal.aborted) report(failure);
    });
    void getTags(target, controller.signal).then(value => {
      if (!controller.signal.aborted) setTags(value);
    }).catch(failure => {
      if (!controller.signal.aborted) report(failure);
    });
    return () => controller.abort();
  }, [target.scope, target.articleId]);

  const readDestinations = async (cursor?: string) => {
    const result = await articlePost<{
      items: { id: string; name: string }[];
      nextCursor: string | null
    }>('folders/destinations',
      {scope: target.scope, cursor});
    setDestinations(current => cursor ? [...current, ...result.items] : result.items);
    setDestinationCursor(result.nextCursor);
  };

  const openMove = async () => {
    try {
      const [value] = await Promise.all([getPosition(target), readDestinations()]);
      setPosition(value);
      setMove({folderId: value.folderId ?? '', rank: value.rank});
    } catch (failure) {
      report(failure);
    }
  };

  const submitMove = async () => {
    if (!position || !move || blocked) return;
    setPreparing(true);
    try {
      let sharingConfirmation: string | undefined;
      if (move.folderId && move.folderId !== position.folderId) {
        const impact = await getJoinPreview(resource(target.scope, 'article-folder', move.folderId));
        if (impact.recipients.length) {
          const approved = await confirm.confirm({
            title: '确认可能新增的读者',
            content: impact.recipients.map(describeRecipient).join('、'),
            okText: '确认移动',
          });
          if (!approved) return;
          sharingConfirmation = impact.confirmation;
        }
      }
      command.run<Position>('articles/move', {
        target, expectedArticleVersion: version, expectedPositionVersion: position.version,
        folderId: move.folderId || null, rank: move.rank, sharingConfirmation,
      }, value => {
        setPosition(value);
        setMove(undefined);
      });
    } catch (failure) {
      report(failure);
    } finally {
      setPreparing(false);
    }
  };

  return <>
    {confirmationContext}
    <Space wrap>
      <Button size="small" disabled={blocked || !personal}
              onClick={() => command.run<Personal>('favorites/set', {
                target,
                favorite: !personal?.favoriteAt
              }, setPersonal)}>
        {personal?.favoriteAt ? '取消收藏' : '收藏'}
      </Button>
      <Button size="small" disabled={!clean} onClick={() => setSharing(true)}>管理访问</Button>
      <Button size="small" disabled={!clean} onClick={() => setCollections(true)}>加入集合</Button>
      <Button size="small" disabled={!clean || blocked}
              onClick={() => setCopyTitle(title ? `${title}（副本）` : '')}>复制正式修订</Button>
      {editable && <Button size="small" disabled={!clean || blocked} onClick={() => void openMove()}>移动文章</Button>}
      {editable && <Button size="small" disabled={!clean || blocked || !tags}
                           onClick={() => setTagEdit(tags?.names ?? [])}>编辑标签</Button>}
      {tags?.names.map(name => <Tag key={name}>{name}</Tag>)}
    </Space>
    {command.error && <Alert type="warning" title={command.error}
                             action={command.pending &&
                               <Button loading={command.busy} onClick={command.retry}>重试原操作</Button>}/>}
    <Modal open={tagEdit !== undefined} title="编辑标签" onCancel={() => setTagEdit(undefined)}
           okButtonProps={{disabled: blocked || !clean}} onOk={() => {
      const expectedVersion = version;
      command.run<ArticleTags>('tags/set', {target, expectedVersion, names: tagEdit ?? []}, result => {
        setTags(result);
        setTagEdit(undefined);
        onChanged(expectedVersion, result.articleVersion);
      });
    }}>
      <Select aria-label="文章标签" mode="tags" className="w-full" maxCount={50}
              value={tagEdit} onChange={setTagEdit} tokenSeparators={[',', '，']} placeholder="输入标签后按回车"/>
    </Modal>
    <Modal open={!!move} title="移动到同空间目录" onCancel={() => setMove(undefined)}
           okButtonProps={{disabled: blocked || !clean}} onOk={() => void submitMove()}>
      <Space direction="vertical" className="w-full">
        <Select aria-label="目标目录" className="w-full" value={move?.folderId}
                onChange={folderId => setMove(value => value && {...value, folderId})}
                options={[{value: '', label: '根目录'}, ...destinations.map(item => ({
                  value: item.id,
                  label: item.name
                }))]}/>
        {destinationCursor &&
          <Button onClick={() => void readDestinations(destinationCursor).catch(report)}>更多目录</Button>}
        <Input aria-label="排序位置" type="number" min={0} value={move?.rank}
               onChange={event => setMove(value => value && {...value, rank: Number(event.target.value)})}/>
      </Space>
    </Modal>
    <Modal open={copyTitle !== undefined} title="复制到当前空间根目录" onCancel={() => setCopyTitle(undefined)}
           okButtonProps={{disabled: blocked || !clean}} onOk={() => command.run<SaveReceipt>('articles/copy',
      {source: target, revisionNo: revision, title: copyTitle}, receipt => onOpen(receipt.articleId))}>
      <Input aria-label="副本标题" value={copyTitle} onChange={event => setCopyTitle(event.target.value)}
             maxLength={500}/>
    </Modal>
    {collections && <ArticleOrganizationPanel scope={target.scope} article={target} onOpen={onOpen}
                                              onClose={() => setCollections(false)}/>}
    {sharing && <ArticleSharingPanel target={ref} onClose={() => setSharing(false)} onChanged={onChanged}/>}
  </>;
}
