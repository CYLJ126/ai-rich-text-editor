import {articleRandomId} from '@/services/arte-article/browserCrypto';
import ArticleTooltip from '@/components/Article/components/ArticleTooltip';
import type {Editor} from '@tiptap/core';
import {Alert, Button, Drawer, Empty, Input, Modal, Segmented, Select, Spin, Tag, Typography} from 'antd';
import type {TextAreaRef} from 'antd/es/input/TextArea';
import {useCallback, useEffect, useRef, useState} from 'react';
import {AiApiError} from '@/services/arte-ai/request';
import {collaborationWrite, type Comment, type Discussion} from '@/services/arte-article/collaboration';
import {governanceRead} from '@/services/arte-article/governance';
import {articlePost, type ArticleTarget} from '@/services/arte-article/writing';
import {
  canLocateDiscussion,
  type CommentSelection,
  discussionLocationCount,
  markDiscussions
} from './extension/articleCommentAnchors';

const threadPageSize = 20;
const replyPageSize = 50;

export function useArticleDiscussions(editor: Editor | null, target: ArticleTarget, revision: number, enabled: boolean,
                                      clean: boolean, selectedThreadId?: string) {
  const {articleId, scope: {tenantId, workspaceId}} = target;
  const [items, setItems] = useState<Discussion[]>([]);
  const [error, setError] = useState('');
  const [loading, setLoading] = useState(false);
  const [more, setMore] = useState(false);
  const loadedPage = useRef(0);
  const request = useRef<AbortController>(null);
  const pinnedThread = useRef<string>(undefined);
  const load = useCallback(async (append: boolean) => {
    if (!enabled || (append && request.current)) return;
    request.current?.abort();
    const controller = new AbortController();
    request.current = controller;
    const first = append ? loadedPage.current + 1 : 1;
    const last = append ? first : Math.max(1, loadedPage.current);
    setLoading(true);
    setError('');
    try {
      const next: Discussion[] = [];
      let page = first;
      let hasMore = false;
      for (; page <= last; page++) {
        const records = await articlePost<Discussion[]>('comments/listThreads', {
          target: {articleId, scope: {tenantId, workspaceId}}, page: {current: page, size: threadPageSize},
        }, controller.signal);
        if (controller.signal.aborted) return;
        next.push(...records);
        if (pinnedThread.current && records.some(item => item.thread.id === pinnedThread.current)) {
          pinnedThread.current = undefined;
        }
        hasMore = records.length === threadPageSize;
        if (!hasMore) break;
      }
      const pinned = pinnedThread.current;
      if (!append && pinned && !next.some(item => item.thread.id === pinned)) {
        try {
          const records = await articlePost<Discussion[]>('comments/listThreads', {
            target: {articleId, scope: {tenantId, workspaceId}}, threadId: pinned,
          }, controller.signal);
          if (controller.signal.aborted) return;
          next.push(...records);
        } catch (failure) {
          if (controller.signal.aborted) return;
          if (!(failure instanceof AiApiError) || failure.httpStatus !== 404) throw failure;
          if (pinnedThread.current === pinned) pinnedThread.current = undefined;
        }
      }
      loadedPage.current = Math.min(page, last);
      setItems(previous => {
        const existing = append ? previous : [];
        return Array.from(new Map([...existing, ...next].map(item => [item.thread.id, item])).values());
      });
      setMore(hasMore);
    } catch (failure) {
      if (controller.signal.aborted) return;
      if (failure instanceof AiApiError && [401, 403, 404].includes(failure.httpStatus)) {
        loadedPage.current = 0;
        pinnedThread.current = undefined;
        setItems([]);
        setMore(false);
      }
      setError(errorText(failure));
    } finally {
      if (request.current === controller) {
        request.current = null;
        setLoading(false);
      }
    }
  }, [articleId, tenantId, workspaceId, enabled]);

  useEffect(() => {
    if (enabled) void load(false);
    else {
      loadedPage.current = 0;
      pinnedThread.current = undefined;
      setItems([]);
      setMore(false);
      setLoading(false);
      setError('');
    }
    return () => {
      request.current?.abort();
      request.current = null;
    };
  }, [load, revision, enabled]);

  useEffect(() => {
    if (editor) markDiscussions(editor, enabled && clean ? items : [], revision, selectedThreadId);
  }, [editor, enabled, clean, items, revision, selectedThreadId]);

  return {
    items, error, loading, more, reload: (threadId?: string) => {
      if (threadId) pinnedThread.current = threadId;
      return load(false);
    }, next: () => load(true)
  };
}

interface DiscussionPanelProps {
  target: ArticleTarget;
  subjectId: string;
  loginName?: string | null;
  state: ReturnType<typeof useArticleDiscussions>;
  selection?: CommentSelection;
  clearSelection: () => void;
  captureSelection: () => Promise<CommentSelection>;
  clean: boolean;
  revision: number;
  active: boolean;
  canComment: boolean;
  canEditArticle: boolean;
  selectedThreadId?: string;
  onSelectThread: (id: string) => void;
  onLocate: (discussion: Discussion) => void;
  governance?: boolean;
}

export function ArticleDiscussionDrawer({active, close, ...props}: DiscussionPanelProps & { close: () => void }) {
  return <Drawer open={active} onClose={close} title="文章批注" width={460}>
    <ArticleDiscussionPanel {...props} active={active}/>
  </Drawer>;
}

type Composer = { kind: 'reply'; threadId: string } | { kind: 'edit'; threadId: string; comment: Comment };
type Operation = 'createThread' | 'reply' | 'edit' | 'delete' | 'resolve' | 'reopen' | 'reanchor' | 'deleteThread';

export function ArticleDiscussionPanel({
                                         target,
                                         subjectId,
                                         loginName,
                                         active,
                                         state,
                                         selection,
                                         clearSelection,
                                         captureSelection,
                                         clean,
                                         revision,
                                         canComment,
                                         canEditArticle,
                                         selectedThreadId,
                                         onSelectThread,
                                         onLocate,
                                         governance,
                                       }: DiscussionPanelProps) {
  const [filter, setFilter] = useState<'OPEN' | 'RESOLVED'>('OPEN');
  const [text, setText] = useState('');
  const [composer, setComposer] = useState<Composer>();
  const [replies, setReplies] = useState<Record<string, { items: Comment[]; page: number; more: boolean }>>({});
  const [loadingReplies, setLoadingReplies] = useState<string>();
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const [mentionSubjects, setMentionSubjects] = useState<string[]>([]);
  const [confirm, context] = Modal.useModal();
  const input = useRef<TextAreaRef>(null);
  const previousSelection = useRef<CommentSelection>(undefined);
  const threadList = useRef<HTMLDivElement>(null);
  const write = useRef<{ payload: string; key: string }>(null);
  const inFlight = useRef(false);
  const replyRequest = useRef<AbortController>(null);
  const {items, reload} = state;
  const {articleId, scope: {tenantId, workspaceId}} = target;
  const selected = items.find(item => item.thread.id === selectedThreadId);
  const pendingAnchor = clean && selection?.anchor.revisionNo === revision ? selection.anchor : undefined;
  const composerThread = composer && items.find(({thread}) => thread.id === composer.threadId);

  useEffect(() => {
    setMentionSubjects([]);
    if (!active || !canComment || !governance) return;
    const controller = new AbortController();
    void governanceRead<string[]>('reviews/reviewers', {
      target: {articleId, scope: {tenantId, workspaceId}}, page: 1,
    }, controller.signal)
      .then(value => {
        if (!controller.signal.aborted) setMentionSubjects(value.filter(id => id !== subjectId));
      })
      .catch(() => {
      });
    return () => controller.abort();
  }, [active, canComment, articleId, governance, subjectId, tenantId, workspaceId]);

  useEffect(() => {
    setReplies({});
    setLoadingReplies(undefined);
    return () => replyRequest.current?.abort();
  }, [items]);

  useEffect(() => {
    if (selected?.thread.state === 'OPEN' || selected?.thread.state === 'RESOLVED') {
      setFilter(selected.thread.state);
    }
  }, [selected?.thread.id, selected?.thread.state]);

  useEffect(() => {
    if (!active || !selectedThreadId) return;
    const card = Array.from(threadList.current?.children ?? [])
      .find(element => (element as HTMLElement).dataset.threadId === selectedThreadId);
    card?.scrollIntoView?.({block: 'nearest'});
  }, [active, selected?.thread.id, filter]);

  useEffect(() => {
    const changed = previousSelection.current !== selection;
    previousSelection.current = selection;
    if (!selection || !changed) return;
    if (composer) {
      setText('');
      setComposer(undefined);
    }
    setError('');
  }, [selection, composer]);

  useEffect(() => {
    if (active && canComment && (pendingAnchor || composer)) input.current?.focus();
  }, [active, canComment, pendingAnchor, composer]);

  const clearComposer = () => {
    setText('');
    setComposer(undefined);
    clearSelection();
  };

  const execute = async (operation: Operation, fields: object, onSuccess?: (id: string) => void) => {
    if (inFlight.current) return;
    const body = {target, ...fields};
    const payload = JSON.stringify([operation, body]);
    const key = write.current?.payload === payload ? write.current.key : articleRandomId();
    write.current = {payload, key};
    inFlight.current = true;
    setBusy(true);
    setError('');
    try {
      const receipt = await collaborationWrite<{ id: string }>(`comments/${operation}`, body, key);
      write.current = null;
      onSuccess?.(receipt.value.id);
      await reload(operation === 'createThread' ? receipt.value.id : undefined);
    } catch (failure) {
      if (failure instanceof AiApiError) {
        if (failure.code === 'STALE_ANCHOR') {
          setError('正式正文已变化。请打开最新版本并重新选中文字。');
        } else if (failure.httpStatus === 409) {
          setError('批注已变化，已请求最新状态。请核对后重试。');
        } else {
          setError(errorText(failure));
        }
        if ([401, 403, 404, 409].includes(failure.httpStatus)) await reload();
      } else {
        setError(errorText(failure));
      }
    } finally {
      inFlight.current = false;
      setBusy(false);
    }
  };

  const submit = () => {
    const body = text.trim();
    if (!canComment || !body) return;
    if (composer?.kind === 'edit') {
      const {threadId, comment} = composer;
      void execute('edit', {threadId, commentId: comment.id, body, expectedVersion: comment.version}, clearComposer);
    } else if (composer?.kind === 'reply') {
      const thread = items.find(item => item.thread.id === composer.threadId)?.thread;
      if (thread?.state === 'OPEN') {
        void execute('reply', {threadId: thread.id, body, expectedVersion: thread.version}, clearComposer);
      }
    } else if (pendingAnchor) {
      void execute('createThread', {anchor: pendingAnchor, body}, id => {
        clearComposer();
        onSelectThread(id);
        setFilter('OPEN');
      });
    }
  };

  const loadReplies = async (threadId: string) => {
    if (replyRequest.current && !replyRequest.current.signal.aborted) return;
    const controller = new AbortController();
    replyRequest.current = controller;
    setLoadingReplies(threadId);
    try {
      const previous = replies[threadId];
      const page = (previous?.page ?? 1) + 1;
      const next = await articlePost<Comment[]>('comments/listReplies', {
        target, threadId, page: {current: page, size: replyPageSize},
      }, controller.signal);
      if (!controller.signal.aborted) {
        setReplies(current => ({
          ...current, [threadId]: {
            items: [...(previous?.items ?? []), ...next], page, more: next.length === replyPageSize,
          }
        }));
      }
    } catch (failure) {
      if (!controller.signal.aborted) setError(errorText(failure));
    } finally {
      if (replyRequest.current === controller) {
        replyRequest.current = null;
        setLoadingReplies(undefined);
      }
    }
  };

  const reanchor = async (thread: Discussion['thread']) => {
    setError('');
    try {
      const next = await captureSelection();
      confirm.confirm({
        title: '将批注定位到这段文字？',
        content: <blockquote
          className="max-h-32 overflow-auto whitespace-pre-wrap break-words">{next.text}</blockquote>,
        onOk: () => execute('reanchor', {
          threadId: thread.id, expectedVersion: thread.version, anchor: next.anchor,
        }, clearSelection),
      });
    } catch (failure) {
      setError(errorText(failure));
    }
  };

  const filtered = items.filter(({thread}) => thread.state === filter);
  const showEmpty = !state.loading && !state.error && filtered.length === 0;
  const centerEmpty = showEmpty && !state.more;
  const composing = canComment && (composer || selection);
  const composerCanSubmit = composer?.kind === 'reply'
    ? composerThread?.thread.state === 'OPEN'
    : composer?.kind === 'edit'
      ? !!composerThread
      : !!pendingAnchor;

  return <section aria-label="文章批注" className="flex h-full min-h-0 flex-col">
    {context}
    <div className="space-y-3 border-b border-[var(--ant-color-border-secondary)] p-3">
      <Segmented<'OPEN' | 'RESOLVED'> block size="small"
                                      options={[{value: 'OPEN', label: '未解决'}, {value: 'RESOLVED', label: '已解决'}]}
                                      value={filter} onChange={value => {
        setFilter(value);
        onSelectThread('');
      }}/>
      {(error || state.error) && <Alert type="warning" title={error || state.error} showIcon/>}
      {state.error && <Button size="small" onClick={() => void reload()} loading={state.loading}>重试加载批注</Button>}
      {composing ? <div className="space-y-2">
        {!composer && selection && <blockquote
          className="max-h-24 overflow-auto whitespace-pre-wrap break-words border-l-2 border-[var(--ant-color-border)] pl-2 text-sm">
          {selection.text}
        </blockquote>}
        <Input.TextArea ref={input} value={text} onChange={event => setText(event.target.value)}
                        aria-label={composer?.kind === 'edit' ? '编辑评论' : composer ? '回复线程' : '添加选区批注'}
                        placeholder={composer?.kind === 'edit' ? '编辑评论' : composer ? '回复线程' : '对当前选区添加批注'}
                        autoSize={{minRows: 2, maxRows: 5}} maxLength={8000} disabled={busy}/>
        {composer?.kind !== 'edit' && mentionSubjects.length > 0 &&
          <Select className="w-full" aria-label="提及文章协作者"
                  placeholder="@ 提及协作者" showSearch value={undefined} disabled={busy}
                  options={mentionSubjects.map(id => ({value: id, label: id}))}
                  onChange={id => setText(previous => {
                    const mention = `@{${id}}`;
                    if (previous.includes(mention) || previous.length + mention.length + 2 > 8000) return previous;
                    return `${previous.trimEnd()} ${mention} `.trimStart();
                  })}/>}
        {!composerCanSubmit && <Typography.Text type="secondary">
          {composer ? '该线程已变化，请选择可操作的评论。' : '请在已保存的正文中重新选择文字。'}
        </Typography.Text>}
        <div className="flex flex-wrap justify-end gap-2">
          <Button size="small" onClick={clearComposer} disabled={busy}>取消</Button>
          <Button size="small" type="primary" onClick={submit} loading={busy}
                  disabled={!text.trim() || !composerCanSubmit}>提交</Button>
        </div>
      </div> : canComment && <Typography.Text type="secondary">
        {clean ? '选中正文文字后，点击「添加批注」。' : '保存正文后可添加选区批注。'}
      </Typography.Text>}
    </div>

    <div className={`min-h-0 flex-1 overflow-auto p-3${centerEmpty ? ' flex flex-col' : ''}`}>
      {state.loading && items.length === 0 && <Spin/>}
      {showEmpty && <div className={centerEmpty ? 'flex flex-1 items-center justify-center' : 'contents'}>
        <Empty image={Empty.PRESENTED_IMAGE_SIMPLE}
               description={state.more ? '已加载的批注中没有此状态的线程' : filter === 'OPEN' ? '暂无未解决的批注' : '暂无已解决的批注'}/>
      </div>}
      <div ref={threadList} className="space-y-3">
        {filtered.map(discussion => {
          const {thread, comments} = discussion;
          const expanded = selectedThreadId === thread.id;
          const canLocate = clean && canLocateDiscussion(discussion, revision);
          const located = discussionLocationCount(discussion);
          const sections = (thread.anchor.additionalSegments?.length ?? 0) + 1;
          const valid = new Set(discussion.validSegments);
          const missing = located && located < sections
            ? Array.from({length: sections}, (_unused, index) => index + 1).filter(index => !valid.has(index - 1))
            : [];
          const canManage = thread.creator === subjectId ? canComment : canEditArticle;
          const visible = expanded ? [...comments, ...(replies[thread.id]?.items ?? [])] : comments.slice(0, 1);
          const hasMore = replies[thread.id]?.more ?? comments.length === replyPageSize;
          return <section key={thread.id} data-thread-id={thread.id}
                          className={`space-y-2 rounded border p-3 ${expanded ? 'border-[var(--ant-color-primary)]' : 'border-[var(--ant-color-border-secondary)]'}`}>
            <div className="flex flex-wrap items-center gap-1">
              <Button size="small" type="link" aria-expanded={expanded} onClick={() => {
                onSelectThread(expanded ? '' : thread.id);
                if (!expanded && canLocate) onLocate(discussion);
              }}>{expanded ? '收起线程' : '查看线程'}</Button>
              {sections > 1 && <Tag>{sections} 处选区</Tag>}
              {thread.anchorNeedsConfirmation ? <ArticleTooltip title={missing.length
                  ? `第 ${missing.slice(0, 8).join('、')}${missing.length > 8 ? ' 等' : ''} 处锚点需确认` : undefined}>
                  <Tag color="warning">{located ? `${sections - located} 处锚点需确认` : '锚点需确认'}</Tag>
                </ArticleTooltip> :
                <Tag>修订 {thread.anchor.revisionNo}</Tag>}
            </div>
            {visible.map(item => {
              const own = item.author === subjectId;
              const canEdit = own && canComment;
              return <div key={item.id} className="rounded bg-[var(--ant-color-fill-quaternary)] p-2">
                <div className="flex flex-wrap items-baseline justify-between gap-1 break-all text-xs">
                  <Typography.Text strong>{own && loginName ? loginName : item.author}</Typography.Text>
                  {item.createdAt && <Typography.Text type="secondary">
                    <time dateTime={item.createdAt}>{new Date(item.createdAt).toLocaleString()}</time>
                  </Typography.Text>}
                </div>
                <p className="m-0 whitespace-pre-wrap break-words">{item.body}</p>
                {expanded && <div className="flex flex-wrap justify-end">
                  {canEdit && <Button size="small" type="link" disabled={busy} onClick={() => {
                    clearSelection();
                    setComposer({kind: 'edit', threadId: thread.id, comment: item});
                    setText(item.body);
                  }}>编辑评论</Button>}
                  {(own ? canComment : canEditArticle) && <Button size="small" danger type="link" disabled={busy}
                                                                  onClick={() => confirm.confirm({
                                                                    title: '删除这条评论？',
                                                                    onOk: () => execute('delete', {
                                                                      threadId: thread.id,
                                                                      commentId: item.id,
                                                                      expectedVersion: item.version,
                                                                    }, () => {
                                                                      if (composer?.kind === 'edit' && composer.comment.id === item.id) clearComposer();
                                                                    }),
                                                                  })}>删除评论</Button>}
                </div>}
              </div>;
            })}
            {!comments.length && <Typography.Text type="secondary">此线程暂无可见评论</Typography.Text>}
            {!expanded && comments.length > 1 &&
              <Typography.Text type="secondary">{comments.length - 1}{hasMore ? '+' : ''} 条回复</Typography.Text>}
            {expanded && <div className="flex flex-wrap gap-1">
              {hasMore && <Button size="small" type="link" loading={loadingReplies === thread.id}
                                  onClick={() => void loadReplies(thread.id)}>更多回复</Button>}
              {canLocate && <Button size="small" type="link" onClick={() => onLocate(discussion)}>定位选区</Button>}
              {canComment && thread.state === 'OPEN' && <Button size="small" disabled={busy} onClick={() => {
                clearSelection();
                setComposer({kind: 'reply', threadId: thread.id});
                setText('');
              }}>回复</Button>}
              {canManage && <>
                <Button size="small" disabled={busy}
                        onClick={() => void execute(thread.state === 'OPEN' ? 'resolve' : 'reopen', {
                          threadId: thread.id, expectedVersion: thread.version,
                        })}>{thread.state === 'OPEN' ? '解决' : '重开'}</Button>
                {clean && thread.anchorNeedsConfirmation && <Button size="small" disabled={busy}
                                                                    onMouseDown={event => event.preventDefault()}
                                                                    onClick={() => void reanchor(thread)}>重定位到当前选区</Button>}
                <Button size="small" danger disabled={busy} onClick={() => confirm.confirm({
                  title: '删除整个批注线程？', content: '该线程及其中的回复将从文章中移除。',
                  onOk: () => execute('deleteThread', {threadId: thread.id, expectedVersion: thread.version}, () => {
                    onSelectThread('');
                    if (composer?.threadId === thread.id) clearComposer();
                  }),
                })}>删除线程</Button>
              </>}
            </div>}
          </section>;
        })}
      </div>
      {state.more && <Button block className="mt-3" size="small" loading={state.loading}
                             onClick={() => void state.next()}>更多批注</Button>}
    </div>
  </section>;
}

export function errorText(failure: unknown): string {
  return failure instanceof Error ? failure.message : '操作未完成';
}
