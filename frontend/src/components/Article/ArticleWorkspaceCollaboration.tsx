import {AiApiError} from '@/services/arte-ai/request';
import {articleRandomId} from '@/services/arte-article/browserCrypto';
import {Alert, Button, Drawer, Input, InputNumber, Select, Space, Switch, Typography} from 'antd';
import {useEffect, useRef, useState} from 'react';
import {
  type BatchImportPreview,
  cancelMarkdownArchive,
  collaborationWrite,
  commitImport,
  type FileFormat,
  formats,
  type ImportedArticle,
  importMarkdownArchive,
  type ImportPreview,
  previewImport,
  previewMarkdownArchive
} from '@/services/arte-article/collaboration';
import type {ArticleScope} from '@/services/arte-article/contract';
import {articlePost, type ArticleSummary, listArticleCreationFolders} from '@/services/arte-article/writing';
import {i18nText} from '@/utils/i18n';
import {ArticleSnapshot} from './ArticleSnapshot';
import {DistributedMarkdownImport} from './DistributedMarkdownImport';
import {MarkdownArchiveReview} from './MarkdownArchiveReview';
import {errorText} from './ArticleDiscussionPanel';

export type WorkspaceArticlePanel = 'import' | 'trash' | 'policy';

export function ArticleWorkspaceCollaboration({kind, scope, close, onOpen, onImported, panelTitle, distributedImport, targetFolderId, targetFolderLabel}: {
  kind: WorkspaceArticlePanel;
  scope: ArticleScope;
  close: () => void;
  onOpen: (id: string) => void;
  onImported?: () => void;
  panelTitle?: string;
  distributedImport?: boolean;
  targetFolderId?: string;
  targetFolderLabel?: string;
}) {
  const title = {import: '导入文章', trash: '文章回收站', policy: '文章交付政策'}[kind];
  return <Drawer open title={panelTitle ?? title} onClose={close} width={520}>
    {kind === 'import' ? <ImportArticle scope={scope} onOpen={onOpen} onImported={onImported} distributedImport={distributedImport}
        targetFolderId={targetFolderId} targetFolderLabel={targetFolderLabel}/>
      : kind === 'trash' ? <Trash scope={scope}/> : <Policy scope={scope}/>}
  </Drawer>;
}

function ImportArticle({scope, onOpen, onImported, distributedImport, targetFolderId, targetFolderLabel}: {
  scope: ArticleScope;
  onOpen: (id: string) => void;
  onImported?: () => void;
  distributedImport?: boolean;
  targetFolderId?: string;
  targetFolderLabel?: string;
}) {
  const [startInHistory, setStartInHistory] = useState(false);
  const [format, setFormat] = useState<FileFormat | 'MARKDOWN_ARCHIVE'>('ZIP');
  const [file, setFile] = useState<File>();
  const [preview, setPreview] = useState<ImportPreview>();
  const [archivePreview, setArchivePreview] = useState<BatchImportPreview>();
  const [imported, setImported] = useState<ImportedArticle[]>();
  const [title, setTitle] = useState('');
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const fileInput = useRef<HTMLInputElement>(null);
  const operation = useRef<{ title: string; digest: string; key: string } | undefined>(undefined);
  const archiveRequest = useRef<AbortController | undefined>(undefined);
  const submittedUpload = useRef<string | undefined>(undefined);
  const {tenantId, workspaceId} = scope;
  const uploadId = archivePreview?.uploadId;
  useEffect(() => () => archiveRequest.current?.abort(), []);
  useEffect(() => {
    if (!uploadId) return;
    return () => {
      if (submittedUpload.current !== uploadId) {
        void cancelMarkdownArchive({tenantId, workspaceId}, uploadId).catch(() => undefined);
      }
    };
  }, [tenantId, workspaceId, uploadId]);

  const run = async (commit: boolean, compatible = false) => {
    if (!file) return;
    setBusy(true);
    setError('');
    try {
      if (format === 'MARKDOWN_ARCHIVE') {
        if (!commit) {
          const request = new AbortController();
          archiveRequest.current = request;
          const result = await previewMarkdownArchive(scope, file, request.signal);
          if (request.signal.aborted) {
            void cancelMarkdownArchive(scope, result.uploadId).catch(() => undefined);
            return;
          }
          setArchivePreview(result);
        } else if (archivePreview) {
          const {uploadId, digest} = archivePreview;
          const mode = compatible ? 'compatible' : 'standard';
          if (operation.current?.digest !== digest || operation.current?.title !== mode) {
            operation.current = {title: mode, digest, key: articleRandomId()};
          }
          submittedUpload.current = uploadId;
          const receipt = await importMarkdownArchive(scope, uploadId, digest, operation.current.key, compatible);
          setArchivePreview(undefined);
          setImported(receipt.value.articles);
          onImported?.();
        }
        return;
      }
      if (!commit || !preview) {
        const result = await previewImport(scope, file, format);
        setTitle(result.title === '导入文章' ? file.name.replace(/\.[^.]+$/, '') : result.title);
        setPreview(result);
      } else {
        if (operation.current?.title !== title || operation.current.digest !== preview.digest) {
          operation.current = {title, digest: preview.digest, key: articleRandomId()};
        }
        const receipt = await commitImport(scope, file, format, preview.digest, title, operation.current.key);
        onOpen(receipt.value.articleId);
      }
    } catch (failure) {
      if (archiveRequest.current?.signal.aborted) return;
      if (commit) submittedUpload.current = undefined;
      if (failure instanceof AiApiError && failure.code === 'MARKDOWN_IMPORT_EXPIRED') {
        setArchivePreview(undefined);
      }
      setError(errorText(failure));
    } finally {
      archiveRequest.current = undefined;
      setBusy(false);
    }
  };
  if (imported) return <Space direction="vertical" className="w-full">
    <Alert type="success" showIcon title={`已导入 ${imported.length} 篇文章`}/>
    <ul className="max-h-80 overflow-auto">
      {imported.map(item => <li key={item.articleId}>
        <Button type="link" onClick={() => onOpen(item.articleId)}>{item.path}</Button>
      </li>)}
    </ul>
  </Space>;

  return <Space direction="vertical" className="w-full">
    {error && <Alert type="warning" title={error} showIcon/>}
    <Select value={format} options={[...formats, {value: 'MARKDOWN_ARCHIVE', label: '批量 Markdown（ZIP）'}]}
            disabled={busy} onChange={value => {
      setStartInHistory(false);
      setFormat(value);
      setPreview(undefined);
      setArchivePreview(undefined);
    }}
            className="w-full"/>
    {distributedImport && format === 'MARKDOWN_ARCHIVE'
      ? <DistributedMarkdownImport key={`${tenantId}/${workspaceId}`} scope={scope} targetFolderId={targetFolderId}
          targetFolderLabel={targetFolderLabel} startInHistory={startInHistory} onOpen={onOpen} onImported={onImported}/>
      : <>
    {distributedImport && <Button onClick={() => {
      setStartInHistory(true);
      setFormat('MARKDOWN_ARCHIVE');
      setPreview(undefined);
    }}>导入记录</Button>}
    <div className="flex min-w-0 flex-wrap items-center gap-2">
      <Button variant="outlined" color="default" disabled={busy} onClick={() => fileInput.current?.click()}>
        {archivePreview ? '替换 ZIP' : i18nText('app.article.article.articlehome.importChooseFile')}
      </Button>
      <span className="min-w-0 break-all text-sm text-gray-500" aria-live="polite">
        {file?.name ?? i18nText('app.article.article.articlehome.importNoFile')}
      </span>
      <input ref={fileInput} type="file" hidden aria-label="选择导入文件" disabled={busy}
             onChange={event => {
               const selected = event.currentTarget.files?.[0];
               if (!selected) return;
               setFile(selected);
               setPreview(undefined);
               setArchivePreview(undefined);
               event.currentTarget.value = '';
             }}/>
    </div>
    {!archivePreview && <Button disabled={!file} loading={busy} onClick={() => void run(false)}>校验并预览</Button>}
    {archivePreview && <MarkdownArchiveReview key={archivePreview.uploadId} preview={archivePreview} busy={busy}
                                             onConfirm={compatible => void run(true, compatible)}/>}
    {preview && <>
      <Input aria-label="导入文章标题" value={title} onChange={event => setTitle(event.target.value)} maxLength={200}
             placeholder="文章标题"/>
      {preview.warnings.map(warning => <Alert key={warning} type="info" title={warning}/>)}
      <div className="max-h-80 overflow-auto rounded border p-3"><ArticleSnapshot canonical={preview.canonicalJson}/>
      </div>
      <Typography.Text>附件 {preview.attachmentCount} 个 · 新文章保存到工作空间根目录</Typography.Text>
      <Button type="primary" loading={busy} onClick={() => void run(true)}>确认导入</Button>
    </>}
    </>}
  </Space>;
}

function Trash({scope}: { scope: ArticleScope }) {
  const [items, setItems] = useState<ArticleSummary[]>([]);
  const [folders, setFolders] = useState<{ id: string; name: string }[]>([]);
  const [folder, setFolder] = useState<string>();
  const [folderCursor, setFolderCursor] = useState<string>();
  const [page, setPage] = useState(1);
  const [reload, setReload] = useState(0);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const {tenantId, workspaceId} = scope;
  useEffect(() => {
    const controller = new AbortController();
    const scope = {tenantId, workspaceId};
    void articlePost<ArticleSummary[]>('articles/trashed', {scope, page: {current: page, size: 20}}, controller.signal)
      .then(setItems).catch(failure => {
        if (!controller.signal.aborted) setError(errorText(failure));
      });
    void listArticleCreationFolders(scope, undefined, controller.signal).then(result => {
      setFolders(result.items);
      setFolderCursor(result.nextCursor ?? undefined);
    }).catch(() => undefined);
    return () => controller.abort();
  }, [tenantId, workspaceId, page, reload]);
  const restore = async (article: ArticleSummary) => {
    setBusy(true);
    try {
      await collaborationWrite('articles/restore', {
        target: {scope, articleId: article.articleId},
        expectedVersion: article.articleVersion, folderId: folder
      });
      setReload(value => value + 1);
      setError('');
    } catch (failure) {
      setError(errorText(failure));
    } finally {
      setBusy(false);
    }
  };
  return <Space direction="vertical" className="w-full">
    {error && <Alert type="warning" title={error} showIcon/>}
    <Typography.Text type="secondary">恢复会保留文章和修订，已经撤回的公开与免登录链接继续失效。</Typography.Text>
    <Select allowClear value={folder} onChange={setFolder} className="w-full"
            placeholder="恢复到根目录" options={folders.map(item => ({value: item.id, label: item.name}))}/>
    {folderCursor && <Button onClick={() => void listArticleCreationFolders(scope, folderCursor).then(result => {
      setFolders(previous => [...previous, ...result.items]);
      setFolderCursor(result.nextCursor ?? undefined);
    }).catch(failure => setError(errorText(failure)))}>更多目标目录</Button>}
    {!items.length && <Typography.Text>此页没有可恢复的文章。</Typography.Text>}
    {items.map(article => <div key={article.articleId}
                               className="flex items-center justify-between gap-4 border-b py-2">
      <Typography.Text>{article.title || '未命名文章'}</Typography.Text>
      <Button disabled={busy} onClick={() => void restore(article)}>恢复</Button>
    </div>)}
    <Space>
      {page > 1 && <Button onClick={() => setPage(value => value - 1)}>上一页</Button>}
      {items.length === 20 && <Button onClick={() => setPage(value => value + 1)}>下一页</Button>}
    </Space>
  </Space>;
}

type Rule = {
  version: number;
  publicPublication: boolean;
  publicFollowLatest: boolean;
  shareLinks?: { maxLifetime: string | number; allowNoExpiry: boolean; followLatest: boolean };
  remoteImageHosts: string[]
};
type PolicyView = { tenant: Rule | null; workspace: Rule | null };
const defaultRules = {
  publication: false,
  follow: false,
  link: false,
  hours: 168,
  noExpiry: false,
  linkFollow: false,
  hosts: ''
};

function Policy({scope}: { scope: ArticleScope }) {
  const [level, setLevel] = useState<'workspace' | 'tenant'>('workspace');
  const [view, setView] = useState<PolicyView>();
  const [draft, setDraft] = useState(defaultRules);
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);
  const {tenantId, workspaceId} = scope;
  const load = (signal?: AbortSignal) => articlePost<PolicyView>('delivery/policy/get', {tenantId, workspaceId}, signal)
    .then(setView).catch(failure => {
      if (!signal?.aborted) setError(errorText(failure));
    });
  useEffect(() => {
    const controller = new AbortController();
    void load(controller.signal);
    return () => controller.abort();
  }, [tenantId, workspaceId]);
  const rule = view?.[level];
  useEffect(() => {
    if (!rule) {
      setDraft(defaultRules);
      return;
    }
    const duration = rule.shareLinks?.maxLifetime;
    const parts = typeof duration === 'string' ? /^(?:P(\d+)D)?(?:T(?:(\d+)H)?(?:(\d+)M)?(?:(\d+(?:\.\d+)?)S)?)?$/.exec(duration) : null;
    const hours = typeof duration === 'number' ? duration / 3600 : parts
      ? Number(parts[1] ?? 0) * 24 + Number(parts[2] ?? 0) + Number(parts[3] ?? 0) / 60 + Number(parts[4] ?? 0) / 3600 : 168;
    setDraft({
      publication: rule.publicPublication,
      follow: rule.publicFollowLatest,
      link: !!rule.shareLinks,
      hours,
      noExpiry: rule.shareLinks?.allowNoExpiry ?? false,
      linkFollow: rule.shareLinks?.followLatest ?? false,
      hosts: rule.remoteImageHosts.join('\n')
    });
  }, [level, rule]);
  const submit = async () => {
    setBusy(true);
    setError('');
    try {
      await collaborationWrite('delivery/policy/update', {
        scope, tenant: level === 'tenant', expectedVersion: rule?.version ?? 0,
        publicPublication: draft.publication, publicFollowLatest: draft.publication && draft.follow,
        shareLinks: draft.link ? {
          maxLifetime: `PT${Math.round(draft.hours * 3600)}S`,
          allowNoExpiry: draft.noExpiry,
          followLatest: draft.linkFollow
        } : null,
        remoteImageHosts: draft.hosts.split(/[\s,，]+/).filter(Boolean)
      });
      await load();
    } catch (failure) {
      setError(errorText(failure));
    } finally {
      setBusy(false);
    }
  };
  return <Space direction="vertical" className="w-full">
    {error && <Alert type="warning" title={error} showIcon/>}
    {view && <>
      <Select value={level} onChange={next => {
        setLevel(next);
        setError('');
      }} className="w-full"
              options={[{value: 'workspace', label: '空间政策'}, {value: 'tenant', label: '租户上限'}]}/>
      <Typography.Text type="secondary">公开发布与免登录链接分别配置。租户和空间均允许时生效。</Typography.Text>
      <Space><Switch aria-label="允许公开发布" checked={draft.publication}
                     onChange={publication => setDraft({...draft, publication})}/>允许公开发布</Space>
      <Space><Switch aria-label="允许公开跟随" disabled={!draft.publication} checked={draft.follow}
                     onChange={follow => setDraft({...draft, follow})}/>允许公开发布跟随最新</Space>
      <Space><Switch aria-label="允许免登录链接" checked={draft.link} onChange={link => setDraft({...draft, link})}/>允许免登录链接</Space>
      <Space><InputNumber aria-label="链接有效期上限" value={draft.hours} min={1} max={8760} disabled={!draft.link}
                          onChange={hours => setDraft({...draft, hours: hours ?? 168})}/>有效期上限（小时）</Space>
      <Space><Switch aria-label="允许无到期链接" disabled={!draft.link} checked={draft.noExpiry}
                     onChange={noExpiry => setDraft({...draft, noExpiry})}/>允许无到期链接</Space>
      <Space><Switch aria-label="允许链接跟随" disabled={!draft.link} checked={draft.linkFollow}
                     onChange={linkFollow => setDraft({...draft, linkFollow})}/>允许链接跟随最新</Space>
      <Input.TextArea value={draft.hosts} aria-label="允许远程图片主机" placeholder="允许远程导入的 HTTPS 主机，每行一个"
                      onChange={event => setDraft({...draft, hosts: event.target.value})}/>
      <Button type="primary" loading={busy} onClick={() => void submit()}>保存政策</Button>
    </>}
  </Space>;
}
