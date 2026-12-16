import { articleRandomId } from '@/services/arte-article/browserCrypto';
import type { ArticleScope } from '@/services/arte-article/contract';
import {
  cancelImportTask,
  confirmImportTask,
  createImportTask,
  getImportTask,
  type ImportTask,
  type ImportTaskReview,
  type ImportTaskState,
  listImportTasks,
  reviewImportTask,
  uploadImportTask,
} from '@/services/arte-article/importTasks';
import { Alert, Button, Space, Typography } from 'antd';
import { useEffect, useRef, useState } from 'react';
import { errorText } from './ArticleDiscussionPanel';
import { MarkdownArchiveReview } from './MarkdownArchiveReview';

const labels: Record<ImportTaskState, string> = {
  WAITING_UPLOAD: '等待上传',
  UPLOADING: '正在暂存 ZIP',
  SCAN_PENDING: '等待校验',
  SCANNING: '正在校验',
  PREVIEW_READY: '待确认',
  IMPORT_PENDING: '等待导入',
  IMPORTING: '正在准备导入',
  COMMITTING: '正在提交',
  SUCCEEDED: '已导入',
  FAILED: '导入失败',
  CANCELLED: '已取消',
  EXPIRED: '已过期',
};

const active = new Set<ImportTaskState>([
  'UPLOADING',
  'SCAN_PENDING',
  'SCANNING',
  'IMPORT_PENDING',
  'IMPORTING',
  'COMMITTING',
]);

export function DistributedMarkdownImport({
  scope,
  targetFolderId,
  targetFolderLabel,
  startInHistory = false,
  onOpen,
  onImported,
}: {
  scope: ArticleScope;
  targetFolderId?: string;
  targetFolderLabel?: string;
  startInHistory?: boolean;
  onOpen: (id: string) => void;
  onImported?: () => void;
}) {
  const [history, setHistory] = useState(startInHistory);
  const [list, setList] = useState<{
    items: ImportTask[];
    next?: string;
    accepting: boolean;
  }>();
  const [cursor, setCursor] = useState<string>();
  const [task, setTask] = useState<ImportTask>();
  const [review, setReview] = useState<ImportTaskReview>();
  const [offset, setOffset] = useState(0);
  const [file, setFile] = useState<File>();
  const [percent, setPercent] = useState<number>();
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const [reload, setReload] = useState(0);
  const input = useRef<HTMLInputElement>(null);
  const pending = useRef<
    { key: string; taskId?: string; controller: AbortController } | undefined
  >(undefined);
  const { tenantId, workspaceId } = scope;
  const taskId = task?.id;
  const state = task?.state;
  const onImportedRef = useRef(onImported);
  onImportedRef.current = onImported;

  useEffect(() => () => pending.current?.controller.abort(), []);
  useEffect(() => {
    if (taskId) return;
    const controller = new AbortController();
    listImportTasks({ tenantId, workspaceId }, controller.signal, cursor)
      .then(setList)
      .catch((failure) => {
        if (!controller.signal.aborted) setError(errorText(failure));
      });
    return () => controller.abort();
  }, [tenantId, workspaceId, cursor, history, taskId, reload]);

  useEffect(() => {
    if (!taskId || !state || !active.has(state)) return;
    const controller = new AbortController();
    let timer: ReturnType<typeof setTimeout> | undefined;
    let fetching = false;
    const update = async () => {
      if (fetching || controller.signal.aborted) return;
      fetching = true;
      try {
        const updated = await getImportTask(taskId, controller.signal);
        if (controller.signal.aborted) return;
        setTask((current) =>
          current?.id === taskId && current.state === state ? updated : current,
        );
        if (updated.state === 'SUCCEEDED') onImportedRef.current?.();
      } catch (failure) {
        if (!controller.signal.aborted) setError(errorText(failure));
      } finally {
        fetching = false;
        if (!controller.signal.aborted)
          timer = setTimeout(
            () => void update(),
            document.hidden ? 15000 : 3000,
          );
      }
    };
    const visible = () => {
      if (document.hidden) return;
      clearTimeout(timer);
      void update();
    };
    timer = setTimeout(() => void update(), 1000);
    document.addEventListener('visibilitychange', visible);
    return () => {
      clearTimeout(timer);
      controller.abort();
      document.removeEventListener('visibilitychange', visible);
    };
  }, [taskId, state]);

  useEffect(() => {
    if (!taskId || state !== 'PREVIEW_READY') return;
    const controller = new AbortController();
    reviewImportTask(taskId, offset, controller.signal)
      .then(setReview)
      .catch((failure) => {
        if (!controller.signal.aborted) setError(errorText(failure));
      });
    return () => controller.abort();
  }, [taskId, state, offset, reload]);

  function open(next?: ImportTask) {
    setTask(next);
    setReview(undefined);
    setOffset(0);
    setError('');
  }

  async function start() {
    if (!file) return;
    setBusy(true);
    setError('');
    setPercent(0);
    const operation = pending.current ?? {
      key: articleRandomId(),
      controller: new AbortController(),
    };
    pending.current = operation;
    try {
      const id = task?.id ?? operation.taskId;
      const created = id
        ? await getImportTask(id, operation.controller.signal)
        : await createImportTask(scope, file, operation.key, targetFolderId);
      operation.controller.signal.throwIfAborted();
      operation.taskId = created.id;
      open(created);
      if (created.state !== 'WAITING_UPLOAD') return;
      if (created.size !== file.size || created.fileName !== file.name) {
        throw new Error('请选择该任务原来的 ZIP。导入其他 ZIP 时请新建任务。');
      }
      const accepted = await uploadImportTask(
        created.id,
        file,
        operation.controller.signal,
        setPercent,
      );
      open(accepted);
      setFile(undefined);
      pending.current = undefined;
    } catch (failure) {
      if (operation.controller.signal.aborted) return;
      setError(errorText(failure));
      if (operation.taskId) {
        const current = await getImportTask(
          operation.taskId,
          operation.controller.signal,
        ).catch(() => undefined);
        if (current) setTask(current);
      }
    } finally {
      if (!operation.controller.signal.aborted) {
        setPercent(undefined);
        setBusy(false);
      }
    }
  }

  async function changeStatus(send: () => Promise<ImportTask>) {
    setBusy(true);
    setError('');
    try {
      open(await send());
    } catch (failure) {
      setError(errorText(failure));
      if (taskId) {
        const current = await getImportTask(taskId).catch(() => undefined);
        if (current) setTask(current);
      }
    } finally {
      setBusy(false);
    }
  }

  function switchView(showHistory: boolean) {
    setHistory(showHistory);
    setCursor(undefined);
    setFile(undefined);
    pending.current = undefined;
    open();
  }

  const choose = (!task && !history) || state === 'WAITING_UPLOAD';
  const preview = state === 'PREVIEW_READY' ? task?.preview : undefined;
  return (
    <Space vertical className="w-full">
      <Space>
        {history && task ? (
          <Button onClick={() => open()} disabled={busy}>
            返回记录
          </Button>
        ) : (
          !history && (
            <Button onClick={() => switchView(true)} disabled={busy}>
              导入记录
            </Button>
          )
        )}
        {(history ||
          task?.state === 'FAILED' ||
          task?.state === 'CANCELLED' ||
          task?.state === 'EXPIRED' ||
          task?.state === 'SUCCEEDED' ||
          preview) && (
          <Button
            onClick={() => switchView(false)}
            disabled={busy || list?.accepting === false}
          >
            新建导入
          </Button>
        )}
        {history && !task && (
          <Button onClick={() => setReload((value) => value + 1)}>刷新</Button>
        )}
      </Space>
      {error && <Alert showIcon type="warning" title={error} />}
      {history && !task && (
        <>
          {list?.items.length === 0 && (
            <Typography.Text type="secondary">暂无导入记录</Typography.Text>
          )}
          <ul className="m-0 list-none space-y-2 p-0">
            {list?.items.map((item) => (
              <li key={item.id}>
                <button
                  type="button"
                  className="w-full rounded border border-solid border-gray-300 px-3 py-2 text-left"
                  onClick={() => open(item)}
                >
                  <span className="block break-all">{item.fileName}</span>
                  <span className="text-sm text-gray-500">
                    {labels[item.state]} ·{' '}
                    {new Date(item.createdAt).toLocaleString()}
                  </span>
                </button>
              </li>
            ))}
          </ul>
          <Space>
            {cursor && (
              <Button onClick={() => setCursor(undefined)}>返回第一页</Button>
            )}
            {list?.next && (
              <Button onClick={() => setCursor(list.next)}>下一页</Button>
            )}
          </Space>
        </>
      )}
      {task && (
        <Typography.Text className="break-all">{task.fileName}</Typography.Text>
      )}
      {choose && (
        <>
          {!task && <Typography.Text type="secondary">保存到 {targetFolderLabel ?? '工作空间根目录'}</Typography.Text>}
          <div className="flex flex-wrap items-center gap-2">
            <Button disabled={busy} onClick={() => input.current?.click()}>
              选择文件
            </Button>
            <span className="break-all text-gray-500">
              {file?.name ?? '请选择 ZIP'}
            </span>
            <input
              ref={input}
              type="file"
              accept=".zip,application/zip"
              hidden
              aria-label="选择导入文件"
              onChange={(event) => {
                const selected = event.currentTarget.files?.[0];
                if (selected) {
                  setFile(selected);
                  if (!task) pending.current = undefined;
                }
                event.currentTarget.value = '';
              }}
            />
          </div>
          <Button
            disabled={!file || (list?.accepting === false && !task)}
            loading={busy}
            onClick={() => void start()}
          >
            {task ? '重新上传' : '校验并预览'}
          </Button>
        </>
      )}
      {task && task.state !== 'PREVIEW_READY' && (
        <Alert
          showIcon
          type={
            task.state === 'SUCCEEDED'
              ? 'success'
              : task.state === 'FAILED' || task.state === 'EXPIRED'
                ? 'warning'
                : 'info'
          }
          title={
            task.state === 'SUCCEEDED'
              ? `已导入 ${task.result?.articles.length ?? 0} 篇文章`
              : labels[task.state]
          }
          description={
            task.errorMessage ??
            (active.has(task.state)
              ? '可以关闭抽屉，稍后在导入记录中查看。'
              : undefined)
          }
        />
      )}
      {percent !== undefined && (
        <Typography.Text aria-live="polite" type="secondary">
          {percent === 100
            ? '文件已发送，等待服务器暂存 ZIP'
            : `已上传 ${percent}%`}
        </Typography.Text>
      )}
      {preview && task && (
        <>
          {task.confirmDeadlineAt && (
            <Typography.Text type="secondary">
              请在 {new Date(task.confirmDeadlineAt).toLocaleString()} 前确认
            </Typography.Text>
          )}
          <MarkdownArchiveReview
            key={`${task.id}-${offset}`}
            preview={{
              uploadId: task.id,
              digest: preview.planSha256,
              paths: [],
              warnings: review?.warnings ?? [],
              reviews: review?.reviews ?? [],
              attachmentCount: preview.attachmentCount,
            }}
            summary={preview}
            busy={busy || !review}
            onConfirm={(compatible) =>
              void changeStatus(() =>
                confirmImportTask(task, compatible ? 'COMPATIBLE' : 'STANDARD'),
              )
            }
          />
          <Space>
            {offset > 0 && (
              <Button
                onClick={() => {
                  setReview(undefined);
                  setOffset(Math.max(0, offset - 5));
                }}
              >
                上一页
              </Button>
            )}
            {review?.next != null && (
              <Button
                onClick={() => {
                  setOffset(review.next ?? 0);
                  setReview(undefined);
                }}
              >
                下一页
              </Button>
            )}
            {!review && error && (
              <Button onClick={() => setReload((value) => value + 1)}>
                重新加载明细
              </Button>
            )}
          </Space>
        </>
      )}
      {task?.result && (
        <ul className="max-h-80 overflow-auto">
          {task.result.articles.map((item) => (
            <li key={item.articleId}>
              <Button type="link" onClick={() => onOpen(item.articleId)}>
                {item.path}
              </Button>
            </li>
          ))}
        </ul>
      )}
      {task?.actions.includes('CANCEL') && (
        <Button
          danger
          disabled={busy && percent === undefined}
          onClick={() => {
            pending.current?.controller.abort();
            pending.current = undefined;
            setPercent(undefined);
            void changeStatus(() => cancelImportTask(task.id));
          }}
        >
          取消任务
        </Button>
      )}
    </Space>
  );
}
