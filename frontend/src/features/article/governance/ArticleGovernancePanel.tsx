import type {JSONContent} from '@tiptap/core';
import {Alert, Button, Drawer, Input, Select, Space, Switch, Tabs, Tag,} from 'antd';
import {useEffect, useRef, useState} from 'react';
import {ArticleSnapshot} from '@/components/Article/ArticleSnapshot';
import {
  type Fixed,
  governanceRead,
  governanceWrite,
  type Links,
  type MaintenanceView,
  type Profile,
  type ReviewAction,
  type ReviewView,
  type Template,
  type WorkspaceTerms,
  type WritingSettings,
  writingSettings,
} from '@/services/arte-article/governance';
import {
  type ArticleSummary,
  type ArticleTarget,
  getWritingRevision,
  listWritingArticles,
} from '@/services/arte-article/writing';

import {ArticleInbox} from './ArticleInbox';

const reviewNames = {
  REQUESTED: '待审阅',
  CHANGES_REQUESTED: '需修改',
  APPROVED: '已批准',
  CANCELLED: '已取消',
};
const maintenanceNames = {
  UNVERIFIED: '未验证',
  VERIFIED: '已验证',
  NEEDS_UPDATE: '待复核',
  EXPIRED: '已过期',
};
const linkNames = {
  CURRENT: '固定引用',
  SOURCE_UPDATED: '源文已有新版本',
  ANCHOR_UNAVAILABLE: '当前版本锚点失效',
  UNAVAILABLE: '来源当前不可用',
};

function localDate(value: string | null | undefined) {
  if (!value) return '';
  const date = new Date(value);
  return new Date(date.getTime() - date.getTimezoneOffset() * 60_000)
    .toISOString()
    .slice(0, 16);
}

function findNode(node: JSONContent, id: string): JSONContent | undefined {
  if (node.attrs?.nodeId === id) return node;
  for (const child of node.content ?? []) {
    const match = findNode(child, id);
    if (match) return match;
  }
  return undefined;
}

export default function ArticleGovernancePanel({
                                                 target,
                                                 revisionNo,
                                                 subjectId,
                                                 editable,
                                                 clean,
                                                 onClose,
                                                 onOpenArticle,
                                               }: {
  target: ArticleTarget;
  revisionNo: number;
  subjectId: string;
  editable: boolean;
  clean: boolean;
  onClose(): void;
  onOpenArticle?(id: string): void;
}) {
  const scope = target.scope;
  const fixed = {target, revisionNo};
  const [links, setLinks] = useState<Links>({incoming: [], outgoing: []});
  const [templates, setTemplates] = useState<Template[]>([]);
  const [reviews, setReviews] = useState<ReviewView[]>([]);
  const [reviewers, setReviewers] = useState<string[]>([]);
  const [maintenance, setMaintenance] = useState<MaintenanceView | null>(null);
  const [settings, setSettings] = useState<WritingSettings>();
  const [articles, setArticles] = useState<ArticleSummary[]>([]);
  const [templateName, setTemplateName] = useState('');
  const [sourceId, setSourceId] = useState<string>();
  const [sourceNode, setSourceNode] = useState('');
  const [originNode, setOriginNode] = useState('');
  const [reviewer, setReviewer] = useState<string>();
  const [instruction, setInstruction] = useState('');
  const [note, setNote] = useState('');
  const [owner, setOwner] = useState(subjectId);
  const [applicability, setApplicability] = useState('');
  const [due, setDue] = useState('');
  const [personal, setPersonal] = useState<Profile>();
  const [terms, setTerms] = useState<WorkspaceTerms>();
  const [preview, setPreview] = useState<{
    title: string;
    canonical: string;
  }>();
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);
  const [reload, setReload] = useState(0);
  const mutation = useRef(false);

  useEffect(() => {
    const controller = new AbortController();
    const signal = controller.signal;
    const load = <T, >(result: Promise<T>, receive: (value: T) => void) => {
      void result
        .then((value) => {
          if (!signal.aborted) receive(value);
        })
        .catch((failure) => {
          if (!signal.aborted)
            setError(
              failure instanceof Error ? failure.message : '治理资料读取失败',
            );
        });
    };
    load(governanceRead<Links>('references/list', target, signal), setLinks);
    load(
      governanceRead<Template[]>('templates/list', scope, signal),
      setTemplates,
    );
    load(
      governanceRead<ReviewView[]>('reviews/list', target, signal),
      setReviews,
    );
    load(
      governanceRead<string[]>(
        'reviews/reviewers',
        {target, page: 1},
        signal,
      ),
      setReviewers,
    );
    load(
      governanceRead<MaintenanceView | null>('maintenance/get', target, signal),
      (value) => {
        setMaintenance(value ?? null);
        setOwner(value?.plan.owner ?? subjectId);
        setApplicability(value?.plan.applicability ?? '');
        setDue(localDate(value?.plan.dueAt));
      },
    );
    load(writingSettings(scope, signal), (value) => {
      setSettings(value);
      setPersonal(value.personal);
      setTerms(value.terms);
    });
    load(
      listWritingArticles({workspaceFilters: [scope], limit: 50}, signal),
      (value) =>
        setArticles(
          value.items.filter((item) => item.articleId !== target.articleId),
        ),
    );
    return () => controller.abort();
  }, [target.articleId, scope.tenantId, scope.workspaceId, subjectId, reload]);

  async function run(work: () => Promise<void>, refresh = true) {
    if (mutation.current) return;
    mutation.current = true;
    setBusy(true);
    setError('');
    try {
      await work();
      if (refresh) setReload((value) => value + 1);
    } catch (failure) {
      setError(
        failure instanceof Error
          ? failure.message
          : '操作失败，可按原参数重试。',
      );
    } finally {
      mutation.current = false;
      setBusy(false);
    }
  }

  function change(path: string, body: object) {
    void run(async () => {
      await governanceWrite(subjectId, path, body);
    });
  }

  function openVersion(value: Fixed) {
    void run(async () => {
      const result = await getWritingRevision(value.target, value.revisionNo);
      let canonical = result.document.canonicalJson;
      if (value.nodeId) {
        const node = findNode(JSON.parse(canonical), value.nodeId);
        if (!node) throw new Error('固定版本中的锚点不可用');
        canonical = JSON.stringify(node);
      }
      setPreview({
        title: `${result.summary.title} · 修订 ${value.revisionNo}`,
        canonical,
      });
    }, false);
  }

  function updateReview(item: ReviewView, action: ReviewAction) {
    change('reviews/update', {
      target,
      id: item.review.id,
      version: item.review.version,
      action,
      reviewer: action === 'REASSIGN' ? reviewer : undefined,
      note: note.trim() || undefined,
    });
  }

  const candidates = reviewers
    .filter((value) => value !== subjectId)
    .map((value) => ({value, label: value}));
  const source = articles.find((item) => item.articleId === sourceId);
  const items = [
    {
      key: 'templates',
      label: '模板',
      children: (
        <div className="space-y-3">
          {editable && (
            <Space wrap>
              <Input
                aria-label="模板名称"
                placeholder="模板名称"
                maxLength={120}
                value={templateName}
                onChange={(event) => setTemplateName(event.target.value)}
              />
              <Button
                disabled={!clean || busy || !templateName.trim()}
                onClick={() =>
                  change('templates/create', {
                    source: fixed,
                    name: templateName.trim(),
                  })
                }
              >
                将修订 {revisionNo} 登记为模板
              </Button>
              <div>模板允许有读取及导出资格的成员创建独立私有副本。</div>
            </Space>
          )}
          {templates.map((item) => (
            <div key={item.id} className="space-x-2">
              <span>
                {item.name} · 修订 {item.source.revisionNo}
              </span>
              <Button
                size="small"
                disabled={busy}
                onClick={() => openVersion(item.source)}
              >
                查看固定正文
              </Button>
              {editable &&
                item.source.target.articleId === target.articleId && (
                  <Button
                    size="small"
                    disabled={busy}
                    onClick={() =>
                      change('templates/disable', {
                        scope,
                        id: item.id,
                        version: item.version,
                      })
                    }
                  >
                    停用
                  </Button>
                )}
            </div>
          ))}
          {!templates.length && <div>当前空间没有可见模板。</div>}
        </div>
      ),
    },
    {
      key: 'links',
      label: '引用与反链',
      children: (
        <div className="space-y-3">
          {editable && (
            <div className="space-y-2">
              <Select
                aria-label="引用来源文章"
                className="w-full"
                placeholder="选择同空间文章"
                value={sourceId}
                onChange={setSourceId}
                options={articles.map((item) => ({
                  value: item.articleId,
                  label: `${item.title} · 修订 ${item.revisionNo}`,
                }))}
              />
              <Space wrap>
                <Input
                  aria-label="发起节点 ID"
                  placeholder="发起节点 ID（可选）"
                  maxLength={64}
                  value={originNode}
                  onChange={(event) => setOriginNode(event.target.value)}
                />
                <Input
                  aria-label="来源节点 ID"
                  placeholder="来源节点 ID（可选）"
                  maxLength={64}
                  value={sourceNode}
                  onChange={(event) => setSourceNode(event.target.value)}
                />
              </Space>
              <Button
                disabled={!source || !clean || busy}
                onClick={() =>
                  source &&
                  change('references/create', {
                    article: {
                      ...fixed,
                      nodeId: originNode.trim() || undefined,
                    },
                    source: {
                      target: {scope, articleId: source.articleId},
                      revisionNo: source.revisionNo,
                      nodeId: sourceNode.trim() || undefined,
                    },
                  })
                }
              >
                添加固定引用
              </Button>
            </div>
          )}
          <div>引用</div>
          {links.outgoing.map((item) => (
            <div key={item.id} className="space-x-2">
              <span>{item.otherTitle ?? '不可见来源'}</span>
              <Tag>{linkNames[item.state]}</Tag>
              {item.source && (
                <Button
                  size="small"
                  disabled={busy}
                  onClick={() => item.source && openVersion(item.source)}
                >
                  打开来源
                </Button>
              )}
              {editable && (
                <Button
                  size="small"
                  disabled={busy}
                  onClick={() =>
                    change('references/delete', {target, id: item.id})
                  }
                >
                  移除
                </Button>
              )}
            </div>
          ))}
          {!links.outgoing.length && <div>暂无引用。</div>}
          <div>可见反链</div>
          {links.incoming.map((item) => (
            <div key={item.id} className="space-x-2">
              <span>{item.otherTitle}</span>
              <Tag>{linkNames[item.state]}</Tag>
              <Button
                size="small"
                disabled={busy}
                onClick={() => openVersion(item.article)}
              >
                打开引用文章
              </Button>
            </div>
          ))}
          {!links.incoming.length && <div>暂无可见反链。</div>}
        </div>
      ),
    },
    {
      key: 'reviews',
      label: '审阅',
      children: (
        <div className="space-y-3">
          {editable && (
            <div className="space-y-2">
              <Select
                aria-label="审阅人"
                className="w-full"
                placeholder="选择可读且可评论的成员"
                value={reviewer}
                onChange={setReviewer}
                options={candidates}
              />
              <Input.TextArea
                aria-label="审阅要求"
                placeholder="审阅要求"
                maxLength={1000}
                value={instruction}
                onChange={(event) => setInstruction(event.target.value)}
              />
              <Button
                disabled={!reviewer || !clean || busy}
                onClick={() =>
                  change('reviews/create', {fixed, reviewer, instruction})
                }
              >
                发起修订 {revisionNo} 的审阅
              </Button>
            </div>
          )}
          {reviews.length > 0 && (
            <Input.TextArea
              aria-label="审阅留言"
              placeholder="审阅留言或修改原因"
              maxLength={2000}
              value={note}
              onChange={(event) => setNote(event.target.value)}
            />
          )}
          {reviews.map((item) => {
            const review = item.review;
            const pending =
              review.state === 'REQUESTED' ||
              review.state === 'CHANGES_REQUESTED';
            const participant =
              review.reviewer === subjectId || review.requester === subjectId;
            return (
              <section
                key={review.id}
                className="space-y-2 rounded border p-2"
                aria-label={`修订 ${review.fixed.revisionNo} 的审阅`}
              >
                <Space wrap>
                  <Tag>{reviewNames[review.state]}</Tag>
                  <Tag>
                    {item.currentRevision
                      ? '当前修订'
                      : `历史修订 ${review.fixed.revisionNo}`}
                  </Tag>
                  {!item.reviewerAvailable && <Tag>审阅人当前不可用</Tag>}
                  <Button
                    size="small"
                    disabled={busy}
                    onClick={() => openVersion(review.fixed)}
                  >
                    查看审阅版本
                  </Button>
                </Space>
                <div>审阅人 {review.reviewer}</div>
                {review.instruction && (
                  <div className="whitespace-pre-wrap">
                    {review.instruction}
                  </div>
                )}
                {item.notes.map((entry) => (
                  <div key={entry.id} className="whitespace-pre-wrap">
                    {entry.author} · {entry.body}
                  </div>
                ))}
                <Space wrap>
                  {participant && review.state !== 'CANCELLED' && (
                    <Button
                      size="small"
                      disabled={busy || !note.trim()}
                      onClick={() => updateReview(item, 'COMMENT')}
                    >
                      留言
                    </Button>
                  )}
                  {pending && review.reviewer === subjectId && (
                    <>
                      <Button
                        size="small"
                        disabled={busy || !note.trim()}
                        onClick={() => updateReview(item, 'REQUEST_CHANGES')}
                      >
                        请求修改
                      </Button>
                      <Button
                        size="small"
                        disabled={busy}
                        onClick={() => updateReview(item, 'APPROVE')}
                      >
                        批准修订 {review.fixed.revisionNo}
                      </Button>
                    </>
                  )}
                  {pending && editable && (
                    <>
                      <Button
                        size="small"
                        disabled={
                          busy || !reviewer || reviewer === review.reviewer
                        }
                        onClick={() => updateReview(item, 'REASSIGN')}
                      >
                        转给所选审阅人
                      </Button>
                      <Button
                        size="small"
                        disabled={busy}
                        onClick={() => updateReview(item, 'CANCEL')}
                      >
                        取消审阅
                      </Button>
                    </>
                  )}
                </Space>
              </section>
            );
          })}
          {!reviews.length && <div>暂无可见审阅。</div>}
        </div>
      ),
    },
    {
      key: 'maintenance',
      label: '维护',
      children: (
        <div className="space-y-3">
          <div>
            <Tag>
              {maintenance ? maintenanceNames[maintenance.state] : '未设置'}
            </Tag>
            {maintenance?.plan.verifiedRevision && (
              <span>已验证修订 {maintenance.plan.verifiedRevision}</span>
            )}
            {maintenance?.sourceChanged && <span> · 来源变化待复核</span>}
          </div>
          {editable && (
            <div className="space-y-2">
              <Select
                aria-label="维护负责人"
                className="w-full"
                value={owner}
                onChange={setOwner}
                options={[...new Set([subjectId, owner, ...reviewers])].map(
                  (value) => ({value, label: value}),
                )}
              />
              <Input.TextArea
                aria-label="适用范围"
                placeholder="适用范围"
                maxLength={1000}
                value={applicability}
                onChange={(event) => setApplicability(event.target.value)}
              />
              <label className="block" htmlFor="article-maintenance-due">
                复查时间（本地）
                <Input
                  id="article-maintenance-due"
                  aria-label="复查时间"
                  type="datetime-local"
                  value={due}
                  onChange={(event) => setDue(event.target.value)}
                />
              </label>
              <Space wrap>
                {[false, true].map((verify) => (
                  <Button
                    key={String(verify)}
                    disabled={busy || !owner || (verify && !clean)}
                    onClick={() =>
                      change('maintenance/save', {
                        target,
                        owner,
                        applicability,
                        version: maintenance?.plan.version ?? 0,
                        dueAt: due ? new Date(due).toISOString() : null,
                        verifyRevision: verify ? revisionNo : undefined,
                      })
                    }
                  >
                    {verify ? `标记修订 ${revisionNo} 已验证` : '保存维护计划'}
                  </Button>
                ))}
              </Space>
            </div>
          )}
          {!editable && maintenance && (
            <div className="whitespace-pre-wrap">
              {maintenance.plan.applicability}
            </div>
          )}
        </div>
      ),
    },
    {
      key: 'inbox',
      label: '站内通知',
      children: (
        <ArticleInbox
          scope={scope}
          subjectId={subjectId}
          currentArticleId={target.articleId}
          muted={settings?.personal.muted}
          onOpenArticle={onOpenArticle}
        />
      ),
    },
    {
      key: 'settings',
      label: '写作偏好',
      children:
        settings && personal && terms ? (
          <div className="space-y-3">
            <Space wrap>
              <label htmlFor="article-personal-preferences">
                个人偏好{' '}
                <Switch
                  id="article-personal-preferences"
                  checked={personal.enabled}
                  onChange={(enabled) => setPersonal({...personal, enabled})}
                />
              </label>
              <label htmlFor="article-inbox-mute">
                静默站内通知{' '}
                <Switch
                  id="article-inbox-mute"
                  checked={personal.muted}
                  onChange={(muted) => setPersonal({...personal, muted})}
                />
              </label>
            </Space>
            {(
              [
                ['tone', '语气', 100],
                ['language', '语言', 60],
                ['length', '篇幅', 80],
                ['terminology', '个人术语', 240],
                ['preserve', '个人保留项', 240],
              ] as const
            ).map(([key, label, max]) => (
              <label
                key={key}
                className="block"
                htmlFor={`article-profile-${key}`}
              >
                {label}
                <Input
                  id={`article-profile-${key}`}
                  aria-label={label}
                  maxLength={max}
                  value={personal[key]}
                  onChange={(event) =>
                    setPersonal({...personal, [key]: event.target.value})
                  }
                />
              </label>
            ))}
            <Button
              disabled={busy}
              onClick={() =>
                change('writing/profile', {
                  scope,
                  version: settings.personalVersion,
                  profile: personal,
                })
              }
            >
              保存个人偏好
            </Button>
            <div>
              空间术语优先于个人术语。个人偏好须在文章 AI 中为本次任务选用。
            </div>
            {settings.canManageTerms ? (
              <div className="space-y-2">
                <label htmlFor="article-workspace-terms">
                  启用空间术语{' '}
                  <Switch
                    id="article-workspace-terms"
                    checked={terms.enabled}
                    onChange={(enabled) => setTerms({...terms, enabled})}
                  />
                </label>
                <label className="block" htmlFor="article-public-review">
                  公开发布须通过固定版本审阅{' '}
                  <Switch
                    id="article-public-review"
                    checked={terms.requireApprovedPublicRevision}
                    onChange={(requireApprovedPublicRevision) =>
                      setTerms({...terms, requireApprovedPublicRevision})
                    }
                  />
                </label>
                {(
                  [
                    ['terminology', '空间术语'],
                    ['preserve', '空间保留项'],
                    ['sensitivityNotice', '敏感内容提示'],
                  ] as const
                ).map(([key, label]) => (
                  <label
                    key={key}
                    className="block"
                    htmlFor={`article-terms-${key}`}
                  >
                    {label}
                    <Input
                      id={`article-terms-${key}`}
                      aria-label={label}
                      maxLength={240}
                      value={terms[key]}
                      onChange={(event) =>
                        setTerms({...terms, [key]: event.target.value})
                      }
                    />
                  </label>
                ))}
                <Button
                  disabled={busy}
                  onClick={() =>
                    change('writing/terms', {
                      scope,
                      version: settings.termsVersion,
                      terms,
                    })
                  }
                >
                  保存空间规则
                </Button>
              </div>
            ) : (
              terms.enabled && (
                <div className="space-y-1">
                  <div>空间术语 {terms.terminology}</div>
                  <div>保留 {terms.preserve}</div>
                  {terms.sensitivityNotice && (
                    <Alert type="info" title={terms.sensitivityNotice}/>
                  )}
                </div>
              )
            )}
          </div>
        ) : null,
    },
  ];

  return (
    <Drawer
      title="知识治理"
      open
      size="large"
      onClose={busy ? undefined : onClose}
    >
      {error && <Alert type="error" title={error}/>}
      <Tabs items={items}/>
      {preview && (
        <section className="mt-4 rounded border p-3">
          <Space>
            <span>{preview.title}</span>
            <Button size="small" onClick={() => setPreview(undefined)}>
              关闭固定版本
            </Button>
          </Space>
          <ArticleSnapshot canonical={preview.canonical}/>
        </section>
      )}
    </Drawer>
  );
}
