import type {Editor} from '@tiptap/core';
import {Alert, Button, Drawer, Input, Modal, Select, Space, Tag, Typography} from 'antd';
import {useCallback, useEffect, useState} from 'react';
import {type Anchor, collaborationWrite, type Comment, type Discussion} from '@/services/arte-article/collaboration';
import {governanceRead} from '@/services/arte-article/governance';
import {articlePost, type ArticleTarget} from '@/services/arte-article/writing';
import {markDiscussions, showDiscussion} from './extension/articleCommentAnchors';

export function useArticleDiscussions(editor: Editor | null, target: ArticleTarget, revision: number, enabled: boolean, clean: boolean) {
  const {articleId, scope: {tenantId, workspaceId}} = target;
  const [items, setItems] = useState<Discussion[]>([]);
  const [error, setError] = useState('');
  const [threadPage, setThreadPage] = useState(1);
  const [more, setMore] = useState(false);
  const reload = useCallback(async (signal?: AbortSignal, size = 20) => {
    if (!enabled) return;
    try {
      const page = await articlePost<Discussion[]>('comments/listThreads', {
        target: {articleId, scope: {tenantId, workspaceId}}, page: {current: 1, size},
      }, signal);
      if (!signal?.aborted) {
        setItems(page);
        setMore(page.length === size && size < 100);
        setError('');
      }
    } catch (failure) {
      if (!signal?.aborted) setError(errorText(failure));
    }
  }, [articleId, tenantId, workspaceId, enabled]);
  useEffect(() => {
    const controller = new AbortController();
    void reload(controller.signal, threadPage * 20);
    return () => controller.abort();
  }, [reload, revision, threadPage]);
  useEffect(() => {
    if (editor && enabled) markDiscussions(editor, clean ? items : []);
  }, [editor, enabled, clean, items]);
  return {
    items,
    error,
    reload: () => reload(undefined, threadPage * 20),
    more,
    next: () => setThreadPage(value => value + 1)
  };
}

export function ArticleDiscussionPanel({editor, target, subjectId, open, close, state, anchor, clean, governance}:
                                       {
                                         editor: Editor | null;
                                         target: ArticleTarget;
                                         subjectId: string;
                                         open: boolean;
                                         close: () => void;
                                         state: ReturnType<typeof useArticleDiscussions>;
                                         anchor: Anchor | undefined;
                                         clean: boolean;
                                         governance?: boolean
                                       }) {
  const [text, setText] = useState('');
  const [threadId, setThreadId] = useState('');
  const [comment, setComment] = useState<Comment>();
  const [extraReplies, setExtraReplies] = useState<Record<string, Comment[]>>({});
  const [replyPages, setReplyPages] = useState<Record<string, number>>({});
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const [mentionSubjects, setMentionSubjects] = useState<string[]>([]);
  const [confirm, context] = Modal.useModal();
  const {articleId, scope: {tenantId, workspaceId}} = target;

  useEffect(() => {
    setMentionSubjects([]);
    if (!open || !governance) return;
    const controller = new AbortController();
    void governanceRead<string[]>('reviews/reviewers', {
      target: {articleId, scope: {tenantId, workspaceId}},
      page: 1
    }, controller.signal)
      .then(value => {
        if (!controller.signal.aborted) setMentionSubjects(value.filter(id => id !== subjectId));
      })
      .catch(failure => {
        if (!controller.signal.aborted) setError(errorText(failure));
      });
    return () => controller.abort();
  }, [articleId, governance, open, subjectId, tenantId, workspaceId]);

  const execute = async (operation: string, fields: object) => {
    setBusy(true);
    setError('');
    try {
      await collaborationWrite(`comments/${operation}`, {target, ...fields});
      setText('');
      setComment(undefined);
      setExtraReplies({});
      setReplyPages({});
      await state.reload();
    } catch (failure) {
      setError(errorText(failure));
    } finally {
      setBusy(false);
    }
  };

  const submit = () => {
    const body = text.trim();
    if (!body) return;
    if (comment) void execute('edit', {threadId, commentId: comment.id, body, expectedVersion: comment.version});
    else if (threadId) {
      const thread = state.items.find(item => item.thread.id === threadId)?.thread;
      if (thread) void execute('reply', {threadId, body, expectedVersion: thread.version});
    } else if (clean && anchor) void execute('createThread', {anchor, body});
  };

  return <Drawer open={open} onClose={close} title="文章批注" width={460}>
    {context}
    <Space direction="vertical" className="w-full" size="large">
      {(error || state.error) && <Alert type="warning" title={error || state.error} showIcon/>}
      {state.items.map(({thread, comments}) => <section key={thread.id} className="space-y-2 border-b pb-3">
        <Space wrap>
          <Tag>{thread.state === 'RESOLVED' ? '已解决' : '讨论中'}</Tag>
          <Tag color={thread.anchorNeedsConfirmation ? 'warning' : 'default'}>
            {thread.anchorNeedsConfirmation ? '锚点需确认' : `修订 ${thread.anchor.revisionNo}`}
          </Tag>
          {clean && editor && !thread.anchorNeedsConfirmation &&
            <Button type="link" size="small" onClick={() => {
              close();
              showDiscussion(editor, thread.anchor);
            }}>定位选区</Button>}
        </Space>
        {[...comments, ...(extraReplies[thread.id] ?? [])].map(item => <div key={item.id}>
          <Typography.Text type="secondary">{item.author}</Typography.Text>
          <p className="whitespace-pre-wrap break-words">{item.state === 'DELETED' ? '此评论已删除' : item.body}</p>
          {item.state === 'ACTIVE' && <Space>
            {item.author === subjectId && <Button size="small" type="link" onClick={() => {
              setThreadId(thread.id);
              setComment(item);
              setText(item.body);
            }}>编辑</Button>}
            <Button size="small" danger type="link" onClick={() => confirm.confirm({
              title: '删除这条评论？',
              onOk: () => execute('delete', {threadId: thread.id, commentId: item.id, expectedVersion: item.version}),
            })}>删除</Button>
          </Space>}
        </div>)}
        {comments.length === 50 && (extraReplies[thread.id]?.length ?? 0) % 50 === 0 &&
          <Button type="link" size="small" onClick={async () => {
            try {
              const current = (replyPages[thread.id] ?? 1) + 1;
              const next = await articlePost<Comment[]>('comments/listReplies', {
                target,
                threadId: thread.id,
                page: {current, size: 50}
              });
              setReplyPages(values => ({...values, [thread.id]: current}));
              setExtraReplies(values => ({...values, [thread.id]: [...(values[thread.id] ?? []), ...next]}));
            } catch (failure) {
              setError(errorText(failure));
            }
          }}>更多回复</Button>}
        <Space wrap>
          {thread.state === 'OPEN' && <Button size="small" onClick={() => {
            setThreadId(thread.id);
            setComment(undefined);
            setText('');
          }}>回复</Button>}
          <Button size="small" disabled={busy}
                  onClick={() => void execute(thread.state === 'OPEN' ? 'resolve' : 'reopen',
                    {
                      threadId: thread.id,
                      expectedVersion: thread.version
                    })}>{thread.state === 'OPEN' ? '解决' : '重开'}</Button>
          {clean && anchor && thread.anchorNeedsConfirmation &&
            <Button size="small" disabled={busy} onClick={() => void execute('reanchor',
              {threadId: thread.id, expectedVersion: thread.version, anchor})}>重定位到当前选区</Button>}
        </Space>
      </section>)}
      {state.more && <Button onClick={state.next}>更多批注</Button>}
      {(threadId || (clean && anchor)) ? <Space direction="vertical" className="w-full">
        <Input.TextArea value={text} onChange={event => setText(event.target.value)} maxLength={4000} showCount
                        placeholder={comment ? '编辑评论' : threadId ? '回复线程' : '对当前选区添加批注'}/>
        {!comment && mentionSubjects.length > 0 && <Select aria-label="提及文章协作者" placeholder="@ 提及协作者"
                                                           showSearch value={undefined} disabled={busy}
                                                           options={mentionSubjects.map(id => ({value: id, label: id}))}
                                                           onChange={id => setText(previous => {
                                                             const mention = `@{${id}}`;
                                                             if (previous.includes(mention) || previous.length + mention.length + 2 > 4000) return previous;
                                                             return `${previous.trimEnd()} ${mention} `.trimStart();
                                                           })}/>}
        <Space>
          <Button type="primary" onClick={submit} loading={busy} disabled={!text.trim()}>提交</Button>
          {threadId && <Button onClick={() => {
            setThreadId('');
            setComment(undefined);
            setText('');
          }}>取消</Button>}
        </Space>
      </Space> : <Typography.Text type="secondary">在已保存的正文段落中选中文字，再打开批注。</Typography.Text>}
    </Space>
  </Drawer>;
}

export function errorText(failure: unknown): string {
  return failure instanceof Error ? failure.message : '操作未完成';
}
