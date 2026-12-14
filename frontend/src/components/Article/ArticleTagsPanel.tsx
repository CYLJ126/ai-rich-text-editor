import {CloseOutlined} from '@ant-design/icons';
import {Alert, Button, Empty, Select, Spin, Tag} from 'antd';
import {useCallback, useEffect, useRef, useState} from 'react';
import {currentAiCredential} from '@/services/arte-ai/request';
import {type ArticleTags, getTags} from '@/services/arte-article/organization';
import type {ArticleTarget} from '@/services/arte-article/writing';
import {useArticleOrganizationCommand} from './useArticleOrganizationCommand';

export function ArticleTagsPanel({target, active, editable, clean, version, onChanged}: {
  target: ArticleTarget;
  active: boolean;
  editable: boolean;
  clean: boolean;
  version: number;
  onChanged: (previous: number, next: number) => void;
}) {
  const {articleId, scope: {tenantId, workspaceId}} = target;
  const command = useArticleOrganizationCommand();
  const [tags, setTags] = useState<ArticleTags>();
  const [draft, setDraft] = useState<{ names: string[]; base: ArticleTags }>();
  const [loading, setLoading] = useState(false);
  const [readError, setReadError] = useState('');
  const request = useRef<AbortController>(null);

  const load = useCallback(async () => {
    request.current?.abort();
    const controller = new AbortController();
    const credential = currentAiCredential();
    const current = () => !controller.signal.aborted && credential === currentAiCredential();
    request.current = controller;
    setLoading(true);
    setReadError('');
    try {
      const result = await getTags({articleId, scope: {tenantId, workspaceId}}, controller.signal);
      if (current()) setTags(result);
    } catch (failure) {
      if (!current()) return;
      setTags(undefined);
      setReadError(failure instanceof Error ? failure.message : '无法读取文章标签');
    } finally {
      if (current()) setLoading(false);
    }
  }, [articleId, tenantId, workspaceId]);

  useEffect(() => {
    if (active) void load();
  }, [active, load, version]);

  useEffect(() => () => request.current?.abort(), [load]);

  const blocked = loading || command.busy || command.pending;
  const changed = !!draft && (draft.base.names.length !== draft.names.length
    || draft.names.some(name => !draft.base.names.includes(name)));
  const invalidName = draft?.names.some(name => name.length > 100 || name.normalize('NFKC').toLowerCase().length > 100);
  const save = () => {
    if (!editable || !clean || blocked || !tags || !draft || !changed || invalidName) return;
    const expectedVersion = draft.base.articleVersion;
    command.run<ArticleTags>('tags/set', {target, expectedVersion, names: draft.names}, result => {
      request.current?.abort();
      setLoading(false);
      setReadError('');
      setTags(result);
      setDraft(undefined);
      onChanged(expectedVersion, result.articleVersion);
    }, async failure => {
      if (failure.code === 'VERSION_CONFLICT') {
        setDraft(undefined);
        command.setError('标签或文章版本已变化。请核对最新标签后重新编辑。');
        await load();
      } else if ([401, 403, 404].includes(failure.httpStatus)) {
        await load();
      }
    });
  };

  return <section aria-label="文章标签" className="flex h-full min-h-0 flex-col gap-3 overflow-auto p-3">
    {loading && !tags && <Spin size="small"/>}
    {readError && <Alert type="warning" showIcon title={readError}
                         action={<Button size="small" onClick={() => void load()}>重试</Button>}/>}
    {command.error && <Alert type="warning" showIcon title={command.error}
                             action={command.pending && editable &&
                               <Button size="small" loading={command.busy}
                                       onClick={command.retry}>重试原操作</Button>}/>}
    {tags && (editable ? <>
      <Select<string[]> aria-label="编辑文章标签" mode="tags" className="w-full"
                        value={draft?.names ?? tags.names} maxCount={50}
                        disabled={blocked || !clean} tokenSeparators={[',', '，']}
                        placeholder="输入标签后按回车"
                        tagRender={({label, value, closable, onClose}) => <Tag
                          className="m-0 whitespace-normal break-all"
                          closeIcon={closable ? <span aria-label={`移除标签 ${value}`}><CloseOutlined/></span> : false}
                          onClose={event => {
                            event.preventDefault();
                            onClose(event);
                          }}>
                          {label}
                        </Tag>}
                        onChange={names => {
                          setDraft({
                            names: [...new Set(names.map(name => name.trim()).filter(Boolean))],
                            base: draft?.base ?? tags
                          });
                          command.setError('');
                        }}/>
      {invalidName && <Alert type="warning" title="单个标签最多 100 个字符"/>}
      {!clean && <span className="text-xs text-[var(--ant-color-text-secondary)]">请先保存正文，再编辑标签。</span>}
      <div className="flex flex-wrap justify-end gap-2">
        {changed && <Button size="small" disabled={blocked} onClick={() => {
          setDraft(undefined);
          command.setError('');
        }}>取消</Button>}
        <Button size="small" type="primary" aria-label="保存标签" loading={command.busy} onClick={save}
                disabled={!clean || blocked || !changed || invalidName}>保存标签</Button>
      </div>
    </> : tags.names.length ? <div className="flex flex-wrap gap-2">
      {tags.names.map(name => <Tag className="m-0 whitespace-normal break-all" key={name}>{name}</Tag>)}
    </div> : <div className="flex flex-1 items-center justify-center">
      <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description="暂无标签"/>
    </div>)}
  </section>;
}
