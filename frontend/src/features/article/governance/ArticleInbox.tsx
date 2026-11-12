import {Alert, Button, Tag} from 'antd';
import {useEffect, useState} from 'react';
import type {ArticleScope} from '@/services/arte-article/contract';
import {governanceRead, type NoticeView,} from '@/services/arte-article/governance';

const noticeNames: Record<NoticeView['kind'], string> = {
  REVIEW_REQUEST: '审阅邀请',
  REVIEW_UPDATE: '审阅更新',
  REVIEW_REASSIGNED: '审阅接替',
  MAINTENANCE_DUE: '复查已到期',
  SOURCE_CHANGED: '内容待复核',
  MENTION: '评论提及',
  COMMENT_REPLY: '评论回复',
  ACCESS_REQUEST: '访问申请',
};

export function ArticleInbox({
                               scope,
                               subjectId,
                               muted,
                               currentArticleId,
                               onOpenArticle,
                             }: {
  scope: ArticleScope;
  subjectId: string;
  muted?: boolean;
  currentArticleId?: string;
  onOpenArticle?(id: string): void;
}) {
  const [notices, setNotices] = useState<NoticeView[]>();
  const [error, setError] = useState('');
  const [reload, setReload] = useState(0);
  const [marking, setMarking] = useState<string>();
  const {tenantId, workspaceId} = scope;

  useEffect(() => {
    setNotices(undefined);
    setError('');
    const controller = new AbortController();
    void governanceRead<NoticeView[]>(
      'inbox/list',
      {tenantId, workspaceId},
      controller.signal,
    )
      .then((value) => {
        if (!controller.signal.aborted) setNotices(value);
      })
      .catch((failure) => {
        if (!controller.signal.aborted)
          setError(failure instanceof Error ? failure.message : '通知读取失败');
      });
    return () => controller.abort();
  }, [tenantId, workspaceId, subjectId, reload, muted]);

  async function markRead(id: string) {
    setMarking(id);
    setError('');
    try {
      await governanceRead('inbox/read', {scope, id});
      setReload((value) => value + 1);
    } catch (failure) {
      setError(failure instanceof Error ? failure.message : '通知更新失败');
    } finally {
      setMarking(undefined);
    }
  }

  return (
    <div className="space-y-2">
      {error && <Alert type="error" title={error}/>}
      <Button onClick={() => setReload((value) => value + 1)}>刷新通知</Button>
      {notices?.map((value) => (
        <div key={value.id} className="flex flex-wrap items-center gap-2">
          {!value.readAt && <Tag color="blue">未读</Tag>}
          <span>
            {noticeNames[value.kind]} · {value.title}
          </span>
          {value.kind === 'ACCESS_REQUEST' && (
            <span>申请人 {value.referenceId}</span>
          )}
          {value.target.articleId !== currentArticleId && onOpenArticle && (
            <Button
              size="small"
              onClick={() => onOpenArticle(value.target.articleId)}
            >
              打开文章
            </Button>
          )}
          {!value.readAt && (
            <Button
              size="small"
              loading={marking === value.id}
              disabled={!!marking}
              onClick={() => void markRead(value.id)}
            >
              标为已读
            </Button>
          )}
        </div>
      ))}
      {notices?.length === 0 && (
        <div>{muted ? '站内通知已静默。' : '暂无可见通知。'}</div>
      )}
    </div>
  );
}
