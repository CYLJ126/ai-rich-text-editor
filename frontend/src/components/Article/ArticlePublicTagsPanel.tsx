import {articleRandomId} from '@/services/arte-article/browserCrypto';
import ArticleTooltip from '@/components/Article/components/ArticleTooltip';
import {Alert, Button, Tag} from 'antd';
import {type Ref, useCallback, useEffect, useImperativeHandle, useMemo, useRef, useState} from 'react';
import {workspaceConfigurationLocation} from '@/features/configuration/configurationLocation';
import WorkspaceTagsPanel from '@/features/workspace/WorkspaceTagsPanel';
import {AiApiError, currentAiCredential} from '@/services/arte-ai/request';
import {
  type ArticleTagBindings,
  getArticleTagBindings,
  type ResourceTagNode,
  setArticleTagBindings,
  type TagSelection,
} from '@/services/platform/resourceTags';
import {membershipCapabilities} from '@/services/platform/membership';
import type {ArticleTarget} from '@/services/arte-article/writing';
import {getColorByIndex} from '@/utils/colorUtil';

type Save = { ids: string[]; version: number; key: string };

export interface ArticleTagWrites {
  locked(): boolean;
}

export function ArticlePublicTagsPanel({
                                         target, active, editable, version, onChanged, onFilter, accountId,
                                         writeRef, bindingDisabled, acquireBindingWrite
                                       }: {
  target: ArticleTarget;
  active: boolean;
  editable: boolean;
  version: number;
  accountId: string;
  writeRef?: Ref<ArticleTagWrites>;
  bindingDisabled?: string;
  acquireBindingWrite?: () => (() => void) | undefined;
  onChanged: (previous: number, next: number) => Promise<void> | void;
  onFilter?: (tag: TagSelection) => void;
}) {
  const [binding, setBinding] = useState<ArticleTagBindings>();
  const [treePaths, setTreePaths] = useState<ResourceTagNode[]>([]);
  const [error, setError] = useState('');
  const [readError, setReadError] = useState('');
  const [loading, setLoading] = useState(false);
  const [busy, setBusy] = useState(false);
  const [treeRevision, setTreeRevision] = useState(0);
  const [dictionaryLocked, setDictionaryLocked] = useState(false);
  const [maySeeMembers, setMaySeeMembers] = useState(false);
  const {articleId, scope: {tenantId, workspaceId}} = target;
  const scope = useMemo(() => ({tenantId, workspaceId}), [tenantId, workspaceId]);
  const recoveryKey = `arte-article-tag-command:v1:${JSON.stringify([accountId, tenantId, workspaceId, articleId])}`;
  const [pending, setPending] = useState<Save | undefined>(() => {
    try {
      const saved = sessionStorage.getItem(recoveryKey);
      if (!saved) return undefined;
      const value = JSON.parse(saved) as Save;
      return Array.isArray(value.ids) && value.ids.every(id => typeof id === 'string')
      && Number.isSafeInteger(value.version) && value.version >= 0 && typeof value.key === 'string' ? value : undefined;
    } catch {
      return undefined;
    }
  });
  const issuing = useRef(false);
  const confirmedVersion = useRef<number>(undefined);
  const releaseWrite = useRef<() => void>(undefined);
  const request = useRef<AbortController>(null);
  const credential = useRef(currentAiCredential());
  const live = useRef(true);
  const authorizedSession = useCallback(() => live.current && credential.current === currentAiCredential(), []);

  const load = useCallback(async (updatePaths = true) => {
    request.current?.abort();
    const controller = new AbortController();
    request.current = controller;
    const applies = () => !controller.signal.aborted && authorizedSession();
    setLoading(true);
    setReadError('');
    try {
      const result = await getArticleTagBindings(scope, articleId, controller.signal);
      if (applies()) {
        confirmedVersion.current = result.resourceVersion;
        setBinding(result);
        if (updatePaths) setTreePaths(result.tags);
      }
    } catch (failure) {
      if (!applies()) return;
      if (failure instanceof AiApiError && [401, 403, 404].includes(failure.httpStatus)) setBinding(undefined);
      setReadError('无法读取最新文章标签，请重试。');
    } finally {
      if (applies()) setLoading(false);
    }
  }, [scope, articleId, authorizedSession]);
  const lastRead = useRef<{ active: boolean; version: number; load: typeof load }>(undefined);

  useEffect(() => {
    live.current = true;
    return () => {
      live.current = false;
      request.current?.abort();
      releaseWrite.current?.();
    };
  }, []);
  useEffect(() => {
    const previous = lastRead.current;
    lastRead.current = {active, version, load};
    if (!active || issuing.current) return;
    const opening = !previous?.active || previous.load !== load;
    if (opening || (version !== previous.version && version !== confirmedVersion.current)) void load(opening);
  }, [active, version, load]);
  useEffect(() => {
    if (!active || !editable) return;
    const controller = new AbortController();
    void membershipCapabilities({tenantId: scope.tenantId, scope}, {signal: controller.signal}).then(value => {
      if (!controller.signal.aborted && authorizedSession()) setMaySeeMembers(value.manage || value.leave);
    }).catch(() => {
      if (!controller.signal.aborted) setMaySeeMembers(false);
    });
    return () => controller.abort();
  }, [scope, active, editable, authorizedSession]);
  useEffect(() => {
    if (!busy && !pending) return;
    const warn = (event: BeforeUnloadEvent) => {
      event.preventDefault();
    };
    window.addEventListener('beforeunload', warn);
    return () => window.removeEventListener('beforeunload', warn);
  }, [busy, pending]);

  useImperativeHandle(writeRef, () => ({locked: () => issuing.current || !!pending || dictionaryLocked}));

  function clearPending() {
    try {
      sessionStorage.removeItem(recoveryKey);
    } catch { /* unavailable session storage */
    }
    setPending(undefined);
  }

  async function save(operation: Save, replay = false) {
    if (issuing.current || !authorizedSession() || loading || !editable || dictionaryLocked || bindingDisabled) return;
    const release = releaseWrite.current ?? acquireBindingWrite?.();
    if (acquireBindingWrite && !release) {
      setError('正文操作尚未完成，请稍后重试标签操作。');
      return;
    }
    releaseWrite.current = release;
    issuing.current = true;
    setBusy(true);
    setError('');
    let sessionPending = false;
    try {
      try {
        sessionStorage.setItem(recoveryKey, JSON.stringify(operation));
      } catch { /* unavailable session storage */
      }
      const receipt = await setArticleTagBindings(scope, articleId, operation.ids, operation.version, operation.key);
      if (!authorizedSession()) return;
      clearPending();
      confirmedVersion.current = receipt.value.resourceVersion;
      setBinding(receipt.value);
      try {
        await onChanged(operation.version, receipt.value.resourceVersion);
      } catch {
        setError('标签已保存，无法同步编辑器版本。请重新打开文章核对。');
      }
      if (replay && authorizedSession()) await load(false);
    } catch (failure) {
      if (!authorizedSession()) return;
      if (failure instanceof AiApiError && [400, 401, 403, 404, 409].includes(failure.httpStatus)) {
        clearPending();
        const message = failure.code === 'PLATFORM_VERSION_CONFLICT' ? '文章版本或标签已变化，已重新读取。请核对后重新勾选。'
          : failure.code === 'PLATFORM_TAG_ARCHIVED' ? '标签已归档，无法添加。'
            : failure.desc || '标签更新失败。';
        setError(message);
        if (failure.code === 'PLATFORM_TAG_ARCHIVED') setTreeRevision(value => value + 1);
        await load(false);
      } else {
        sessionPending = true;
        setPending(operation);
        setError('标签更新结果待确认，请重试原操作。');
      }
    } finally {
      if (!authorizedSession() || !sessionPending) {
        release?.();
        releaseWrite.current = undefined;
      }
      issuing.current = false;
      if (authorizedSession()) setBusy(false);
    }
  }

  const blocked = loading || busy || !!pending || !!readError;
  const selected = new Set(binding?.tags.map(tag => tag.id));

  function toggle(tag: ResourceTagNode, checked: boolean) {
    if (!binding || blocked || dictionaryLocked || bindingDisabled || selected.has(tag.id) === checked
      || (checked && tag.state === 'ARCHIVED')) return;
    const ids = new Set(selected);
    if (checked) ids.add(tag.id); else ids.delete(tag.id);
    void save({ids: [...ids], version: binding.resourceVersion, key: articleRandomId()});
  }

  return <section aria-label="文章标签" className="flex h-full min-h-0 flex-col gap-2 overflow-auto p-3">
    {readError &&
      <Alert type="warning" title={readError} action={<Button size="small" onClick={() => void load()}>重试</Button>}/>}
    {(error || pending) &&
      <Alert type="warning" title={error || '标签更新结果待确认，请重试原操作。'} action={pending && editable &&
        <Button size="small" loading={busy} disabled={loading || !!bindingDisabled}
                onClick={() => void save(pending, true)}>重试原操作</Button>}/>}
    {loading && !binding && <span role="status">正在读取文章标签…</span>}
    {binding && <>
      <section aria-label="已选标签"
               className="flex min-h-10 shrink-0 flex-wrap gap-1 rounded-md border border-[var(--ant-color-border-secondary)] bg-[var(--ant-color-fill-quaternary)] p-2">
        {binding.tags.map((tag, index) =>
          <ArticleTooltip key={tag.id} title={tag.path.map(item => item.name).join(' / ')}>
            <Tag variant="solid" color={getColorByIndex(index)} className="m-0 max-w-full break-all"
                 style={{whiteSpace: 'normal'}}>
              {onFilter ? <button type="button" disabled={busy || !!pending}
                                  className="max-w-full cursor-pointer break-all border-0 bg-transparent p-0 text-inherit"
                                  onClick={() => onFilter({scope, tagId: tag.id})}>{tag.name}</button> : tag.name}
              {tag.path.length > 0 && !editable && <small> · {tag.path.map(item => item.name).join(' / ')}</small>}
              {tag.state === 'ARCHIVED' && ' · 已归档'}
              {editable && <button type="button" aria-label={`移除标签 ${tag.name}`}
                                   className="ml-1 cursor-pointer border-0 bg-transparent p-0 text-inherit disabled:opacity-50"
                                   disabled={blocked || dictionaryLocked || !!bindingDisabled}
                                   onClick={() => toggle(tag, false)}>×</button>}
            </Tag>
          </ArticleTooltip>)}
      </section>
      {editable && bindingDisabled && <span>{bindingDisabled}</span>}
      {editable && <WorkspaceTagsPanel scope={scope} authorityRevision={`${accountId}:${treeRevision}`} active={active}
                                       binding={{
                                         selected, paths: treePaths, disabled: blocked,
                                         checkboxDisabled: !!bindingDisabled, onToggle: toggle
                                       }}
                                       onDictionaryChange={() => void load()} onWriteStatusChange={setDictionaryLocked}
                                       onMembers={maySeeMembers ? () => window.open(workspaceConfigurationLocation(accountId, scope, 'members'), '_blank', 'noopener,noreferrer') : undefined}/>}
    </>}
  </section>;
}
