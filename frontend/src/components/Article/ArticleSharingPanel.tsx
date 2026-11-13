import {Alert, Button, Checkbox, Drawer, Empty, Input, Modal, Select, Space, Tag, Typography} from 'antd';
import {useEffect, useState} from 'react';
import {AiApiError} from '@/services/arte-ai/request';
import {
  type AccessView,
  type Container,
  type Exclusion,
  getAccess,
  getOwnGrants,
  getRestriction,
  getRuleStatus,
  type GrantView,
  listGrants,
  listIssuedGrants,
  listShareRules,
  previewRule,
  type Recipient,
  type Restriction,
  type RestrictionMode,
  type RuleStatus,
  type ShareItem,
  type ShareMode,
  type ShareResult,
  type ShareRule,
} from '@/services/arte-article/organization';
import {useArticleOrganizationCommand} from './useArticleOrganizationCommand';
import {listMembers} from '@/services/platform/membership';

const roles = [
  {value: 'OWNER', label: '负责人'}, {value: 'ADMIN', label: '管理员'},
  {value: 'MEMBER', label: '成员'}, {value: 'GUEST', label: '访客'},
];

export function describeRecipient(recipient: Recipient) {
  if (recipient.kind === 'SPACE') return '当前工作空间';
  if (recipient.kind === 'ROLE') return roles.find(role => role.value === recipient.value)?.label ?? recipient.value;
  return recipient.value;
}

const articlePermissions = [
  {value: 'READ', label: '阅读'}, {value: 'COMMENT', label: '阅读和批注'},
  {value: 'EDIT', label: '阅读、批注和编辑'}, {value: 'MANAGE', label: '完全控制'},
];

export function ArticleSharingPanel({target, onClose, onChanged, editorSharing = false}: {
  target: Container;
  onClose: () => void;
  onChanged?: (previous: number, version: number) => void;
  editorSharing?: boolean;
}) {
  const operation = useArticleOrganizationCommand();
  const [access, setAccess] = useState<AccessView>();
  const [manager, setManager] = useState(false);
  const [ownAcl, setOwnAcl] = useState<number>();
  const [grants, setGrants] = useState<GrantView[]>([]);
  const [grantsPage, setGrantsPage] = useState(1);
  const [moreGrants, setMoreGrants] = useState(false);
  const [rules, setRules] = useState<ShareRule[]>();
  const [status, setStatus] = useState<RuleStatus>();
  const [restriction, setRestriction] = useState<Restriction>();
  const [mode, setMode] = useState<RestrictionMode>('UNRESTRICTED');
  const [subjects, setSubjects] = useState<string[]>([]);
  const [recipient, setRecipient] = useState<Recipient>({kind: 'SUBJECT'});
  const [canEdit, setCanEdit] = useState(false);
  const [permission, setPermission] = useState('READ');
  const [members, setMembers] = useState<{ value: string; label: string }[]>();
  const [expiry, setExpiry] = useState('');
  const [shareMode, setShareMode] = useState<ShareMode>('FIXED');
  const [preview, setPreview] = useState<{ version: number; items: ShareItem[]; page: number; more: boolean }>();
  const [selected, setSelected] = useState<string[]>([]);
  const [results, setResults] = useState<ShareItem[]>();
  const [exclusions, setExclusions] = useState<Exclusion[]>([]);
  const [exceptionArticle, setExceptionArticle] = useState<string>();
  const [exceptionSubject, setExceptionSubject] = useState('');
  const [refresh, setRefresh] = useState(0);
  const [loading, setLoading] = useState(true);
  const type = target.resource.type;
  const article = {scope: target.scope, articleId: target.resource.resourceId};
  const blocked = operation.busy || operation.pending;
  const recipientReady = recipient.kind === 'SPACE' || !!recipient.value?.trim();
  const hasAccess = !!access;
  const reload = () => setRefresh(value => value + 1);

  useEffect(() => {
    if (!editorSharing || !hasAccess) return;
    const controller = new AbortController();
    const load = async () => {
      const result: { value: string; label: string }[] = [];
      for (let current = 1; !controller.signal.aborted; current++) {
        const page = await listMembers({tenantId: target.scope.tenantId, scope: target.scope}, current,
          {signal: controller.signal});
        result.push(...page.records.filter(item => item.state === 0).map(item => ({
          value: item.subjectId, label: item.displayName || item.subjectId,
        })));
        if (page.current * page.size >= page.total || page.records.length === 0) break;
      }
      if (!controller.signal.aborted && result.length) setMembers(result);
    };
    void load().catch(() => undefined);
    return () => controller.abort();
  }, [editorSharing, hasAccess, target.scope]);

  useEffect(() => {
    const controller = new AbortController();
    setLoading(true);
    const load = async () => {
      try {
        const root = await getAccess(target, controller.signal);
        let fullAccess = true;
        const page = await listGrants(target, grantsPage, controller.signal).catch(failure => {
          if (!(failure instanceof AiApiError) || ![403, 404].includes(failure.httpStatus)) throw failure;
          fullAccess = false;
          return listIssuedGrants(target, grantsPage, controller.signal);
        });
        if (controller.signal.aborted) return;
        setAccess(root);
        setManager(fullAccess);
        setGrants(page.records);
        setMoreGrants(page.current * page.size < page.total);
        if (type === 'article' && fullAccess && !editorSharing) {
          try {
            const state = await getRestriction(article, controller.signal);
            if (controller.signal.aborted) return;
            setRestriction(state);
            setMode(state.mode);
            setSubjects(state.subjects);
          } catch (failure) {
            if (!(failure instanceof AiApiError) || ![403, 404].includes(failure.httpStatus)) throw failure;
            if (!controller.signal.aborted) setRestriction(undefined);
          }
        }
      } catch (failure) {
        if (controller.signal.aborted) return;
        if (!(failure instanceof AiApiError) || ![403, 404].includes(failure.httpStatus)) {
          operation.setError(failure instanceof Error ? failure.message : '读取共享状态失败');
          return;
        }
        setAccess(undefined);
        setManager(false);
        setRestriction(undefined);
        try {
          const own = await getOwnGrants(target, controller.signal);
          if (controller.signal.aborted) return;
          setGrants(own.grants);
          setOwnAcl(own.aclVersion);
        } catch (error) {
          if (controller.signal.aborted) return;
          setGrants([]);
          if (!(error instanceof AiApiError) || ![403, 404].includes(error.httpStatus)) {
            operation.setError(error instanceof Error ? error.message : '读取本人授权失败');
          }
        }
      } finally {
        if (!controller.signal.aborted) setLoading(false);
      }
    };
    void load();
    if (type !== 'article') {
      void listShareRules(target, controller.signal).then(value => {
        if (!controller.signal.aborted) setRules(value);
      }).catch(failure => {
        if (!controller.signal.aborted && (!(failure instanceof AiApiError) || ![403, 404].includes(failure.httpStatus))) {
          operation.setError(failure instanceof Error ? failure.message : '读取共享规则失败');
        }
      });
    }
    return () => controller.abort();
  }, [target, type, grantsPage, refresh, editorSharing]);

  const readPreview = async (page: number) => {
    try {
      const value = await previewRule(target, page, {...recipient, value: recipient.value?.trim()},
        expiry ? new Date(expiry).toISOString() : null);
      if (page > 1 && preview?.version !== value.containerVersion) {
        setPreview(undefined);
        setSelected([]);
        operation.setError('容器已更新，请重新预览。');
        return;
      }
      const combined = page === 1 ? value.items : [...(preview?.items ?? []), ...value.items];
      setPreview({version: value.containerVersion, items: combined, page, more: value.items.length === 100});
      if (page === 1) setSelected(value.items.filter(item => item.shareable).map(item => item.articleId));
    } catch (failure) {
      operation.setError(failure instanceof Error ? failure.message : '无法预览共享');
    }
  };

  const submitDirect = () => {
    if (!access || !recipientReady) return;
    const to = {...recipient, value: recipient.value?.trim()};
    const actions = editorSharing ? [
      'article:read', ...(permission !== 'READ' ? ['article:comment'] : []),
      ...(['EDIT', 'MANAGE'].includes(permission) ? ['article:edit'] : []),
      ...(permission === 'MANAGE' ? ['article:share', 'article:delete', 'article:export',
        'article:restore', 'resource:access:manage'] : []),
    ] : [`${type}:read`, ...(canEdit ? [`${type}:edit`] : [])];
    const expiresAt = expiry ? new Date(expiry).toISOString() : null;
    const spaceShared = access.visibility === 'SPACE_SHARED' || access.visibility === 1;
    if (to.kind !== 'SUBJECT' && !spaceShared) {
      if (!manager) {
        operation.setError('当前资源需要由访问管理者启用空间共享。');
        return;
      }
      operation.run('sharing/visibility', {
        target, visibility: 'SPACE_SHARED', expectedAclVersion: access.aclVersion,
        grants: [{recipient: to, actions, expiresAt}],
      }, reload);
    } else {
      operation.run('sharing/grant', {
        target,
        recipient: to,
        actions,
        expiresAt,
        expectedAclVersion: access.aclVersion
      }, reload);
    }
  };

  const submitRule = () => {
    if (!preview || !recipientReady) return;
    const included = preview.items.filter(item => item.shareable && selected.includes(item.articleId))
      .map(({articleId, generation, articleVersion, aclVersion}) => ({
        articleId,
        generation,
        articleVersion,
        aclVersion
      }));
    operation.run<ShareResult>('sharing/rules/create', {
      container: target, recipient: {...recipient, value: recipient.value?.trim()}, mode: shareMode,
      expiresAt: expiry ? new Date(expiry).toISOString() : null,
      expectedContainerVersion: preview.version, selected: included, exclusions,
    }, value => {
      setResults(value.results);
      setPreview(undefined);
      setSelected([]);
      setExclusions([]);
      reload();
    });
  };

  const changeRule = (rule: ShareRule, mode: ShareMode, exceptions?: Exclusion[]) =>
    operation.run<ShareResult>('sharing/rules/update', {
      container: target, id: rule.id, expectedVersion: rule.version, mode, exclusions: exceptions,
    }, () => {
      setStatus(undefined);
      reload();
    });

  const addExclusion = () => {
    if (!exceptionArticle && !exceptionSubject.trim()) return;
    const candidate = {articleId: exceptionArticle, subjectId: exceptionSubject.trim() || undefined};
    setExclusions(value => value.some(item => item.articleId === candidate.articleId && item.subjectId === candidate.subjectId)
      ? value : [...value, candidate]);
    setExceptionArticle(undefined);
    setExceptionSubject('');
  };

  const changeRecipient = (value: Recipient) => {
    setRecipient(value);
    setPreview(undefined);
    setSelected([]);
  };

  const content = <>
    {operation.error && <Alert className="mb-3" type="warning" title={operation.error}
                               action={operation.pending &&
                                 <Button onClick={operation.retry} loading={operation.busy}>重试原操作</Button>}/>}
    {(access || rules) && <div className="mb-4">
      <Space wrap>
        <Select aria-label="接收对象类型" value={recipient.kind} onChange={kind => changeRecipient({kind})}
                options={[{value: 'SUBJECT', label: '指定成员'}, {
                  value: 'ROLE',
                  label: '空间角色'
                }, ...(!editorSharing ? [{
                  value: 'SPACE',
                  label: '整个空间'
                }] : [])]}/>
        {recipient.kind === 'SUBJECT' && (members ? <Select aria-label="选择空间成员" placeholder="选择空间成员"
                                                            showSearch optionFilterProp="label" options={members}
                                                            value={recipient.value} style={{minWidth: 160}}
                                                            onChange={value => changeRecipient({
                                                              kind: 'SUBJECT',
                                                              value
                                                            })}/> :
          <Input placeholder="成员主体 ID" value={recipient.value ?? ''}
                                                onChange={event => changeRecipient({
                                                  kind: 'SUBJECT',
                                                  value: event.target.value
                                                })}/>)}
        {recipient.kind === 'ROLE' && <Select aria-label="空间角色" placeholder="选择角色" value={recipient.value}
                                              onChange={value => changeRecipient({kind: 'ROLE', value})}
                                              options={roles}/>}
        {!editorSharing && <Input aria-label="共享到期时间" type="datetime-local" value={expiry} onChange={event => {
          setExpiry(event.target.value);
          setPreview(undefined);
          setSelected([]);
        }}/>}
      </Space>
    </div>}
    {access && <Space wrap className="mb-4">
      {editorSharing ? <Select aria-label="文章权限" value={permission} onChange={setPermission}
                               options={articlePermissions.map(item => ({
                                 ...item,
                                 disabled: item.value === 'MANAGE' && !manager
                               }))}/>
        : <Checkbox checked={canEdit} onChange={event => setCanEdit(event.target.checked)}>允许编辑</Checkbox>}
      <Button disabled={blocked || !recipientReady} onClick={submitDirect}>
        {recipient.kind !== 'SUBJECT' && access.visibility !== 'SPACE_SHARED' && access.visibility !== 1
          ? '启用空间共享并授予权限' : '授予当前资源权限'}
      </Button>
    </Space>}
    {grants.length > 0 && <div className="mb-4">
      <Typography.Text
        strong>{manager ? '当前资源的授权来源' : access ? '我授予的权限' : '我的授权来源'}</Typography.Text>
      {grants.map(grant => <div key={grant.id} className="mt-2 flex flex-wrap items-center gap-2">
        <Tag>{grant.action}</Tag>
        <span>{grant.recipient.subjectId ?? grant.recipient.role ?? '当前空间'}</span>
        <span>{grant.expiresAt ? new Date(grant.expiresAt).toLocaleString() : ''}</span>
        {grant.state !== 'REVOKED' && grant.state !== 1 && <Button size="small" disabled={blocked} onClick={() => {
          const expectedAclVersion = access?.aclVersion ?? ownAcl;
          operation.run(access ? 'sharing/revoke' : 'sharing/leave', {
            target, grantId: grant.id, expectedAclVersion, expectedGrantVersion: grant.version,
          }, reload);
        }}>{access ? '撤销此来源' : '退出此来源'}</Button>}
      </div>)}
      {access && <Space className="mt-2">
        {grantsPage > 1 && <Button onClick={() => setGrantsPage(value => value - 1)}>上一页</Button>}
        {moreGrants && <Button onClick={() => setGrantsPage(value => value + 1)}>下一页</Button>}
      </Space>}
    </div>}
    {restriction && <div className="mb-4">
      <Typography.Text strong>文章访问限制</Typography.Text>
      <Space direction="vertical" className="mt-2 w-full">
        <Select aria-label="限制模式" value={mode} onChange={setMode} className="w-full"
                options={[{value: 'UNRESTRICTED', label: '沿用现有授权'}, {value: 'DENY_LIST', label: '限制指定成员'},
                  {value: 'ALLOW_LIST', label: '仅保留指定成员'}]}/>
        {mode !== 'UNRESTRICTED' && <Select mode="tags" value={subjects} onChange={setSubjects}
                                            placeholder="输入稳定主体 ID 后按回车" tokenSeparators={[',', '，']}
                                            className="w-full"/>}
        {mode === 'UNRESTRICTED' && restriction.mode !== 'UNRESTRICTED' &&
          <Typography.Text type="secondary">解除限制后，仍有效的既有授权可能重新生效。</Typography.Text>}
        <Button disabled={blocked} onClick={() => operation.run<Restriction>('sharing/restrictions/update', {
          target: article, mode, subjects: mode === 'UNRESTRICTED' ? [] : subjects,
          expectedArticleVersion: restriction.articleVersion, expectedAclVersion: restriction.aclVersion,
        }, next => {
          onChanged?.(restriction.articleVersion, next.articleVersion);
          reload();
        })}>保存访问限制</Button>
      </Space>
    </div>}
    {rules && <div>
      <Typography.Text strong>容器文章分享</Typography.Text>
      <Space wrap className="my-2">
        <Select aria-label="容器分享方式" value={shareMode} onChange={setShareMode}
                options={[{value: 'FIXED', label: '仅共享所选文章'}, {value: 'AUTOMATIC', label: '自动共享新增文章'}]}/>
        <Button disabled={blocked || !recipientReady} onClick={() => void readPreview(1)}>预览可分享文章</Button>
      </Space>
      {preview && <div className="my-3 space-y-3">
        {preview.items.length === 0 && <Empty description="当前没有可选文章"/>}
        <Checkbox.Group className="flex flex-col gap-2" value={selected}
                        onChange={values => setSelected(values.map(String))}>
          {preview.items.map(item => <Checkbox key={item.articleId} value={item.articleId}
                                               disabled={!item.shareable || blocked}>{item.title || '未命名文章'}
            {item.shareable ? '' : ' · 当前无法授予'}
            {item.alreadyReadable ? ' · 此成员已可阅读' : ''}</Checkbox>)}
        </Checkbox.Group>
        {preview.more &&
          <Button disabled={blocked} onClick={() => void readPreview(preview.page + 1)}>加载更多文章</Button>}
        <Button type="primary" disabled={blocked || !recipientReady || shareMode === 'FIXED' && selected.length === 0
          || selected.length > 100} onClick={submitRule}>确认共享</Button>
      </div>}
      <Space wrap className="my-2">
        <Select aria-label="排除的文章" placeholder="全部文章" allowClear value={exceptionArticle}
                onChange={setExceptionArticle}
                options={preview?.items.map(item => ({
                  value: item.articleId,
                  label: item.title || '未命名文章'
                })) ?? []}/>
        <Input placeholder="排除成员的主体 ID" value={exceptionSubject}
               onChange={event => setExceptionSubject(event.target.value)}/>
        <Button disabled={blocked || !exceptionArticle && !exceptionSubject.trim()}
                onClick={addExclusion}>添加例外</Button>
      </Space>
      {exclusions.map((item, index) => <Tag key={index} closable
                                            onClose={() => setExclusions(list => list.filter((_, at) => at !== index))}>
        {preview?.items.find(article => article.articleId === item.articleId)?.title ?? item.articleId ?? '全部文章'} · {item.subjectId ?? '全部成员'}
      </Tag>)}
      {results?.map(item => <div key={item.articleId}
                                 className="mt-2 text-sm">{item.articleId} · {item.shareable ? '已授权' : item.reason}</div>)}
      {rules.map(rule => <div key={rule.id} className="my-3 border-t pt-3">
        <Space wrap>
          <span>{describeRecipient(rule.recipient)} · {rule.mode === 'AUTOMATIC' ? '自动共享' : '固定清单'}</span>
          <Button size="small" onClick={() => void getRuleStatus(target.scope, rule.id).then(setStatus).catch(error =>
            operation.setError(error instanceof Error ? error.message : '读取规则状态失败'))}>查看状态</Button>
          <Button size="small" disabled={blocked}
                  onClick={() => changeRule(rule, rule.mode, [...rule.exclusions, ...exclusions])}>保存新增例外</Button>
          {rule.mode === 'AUTOMATIC' &&
            <Button size="small" disabled={blocked} onClick={() => changeRule(rule, 'FIXED')}>保留已生效分享</Button>}
          <Button size="small" danger disabled={blocked} onClick={() => changeRule(rule, 'REVOKED')}>撤销规则</Button>
        </Space>
        {rule.exclusions.map((item, index) => <Tag key={index} closable={!blocked}
                                                   onClose={event => {
                                                     event.preventDefault();
                                                     changeRule(rule, rule.mode, rule.exclusions.filter((_, at) => at !== index));
                                                   }}>{item.articleId ?? '全部文章'} · {item.subjectId ?? '全部成员'}</Tag>)}
      </div>)}
      {status && <div className="mt-2">
        <Typography.Text strong>自动共享处理记录</Typography.Text>
        {status.attempts.length === 0 && <p>暂无可查看的处理记录。</p>}
        {status.attempts.map((job, index) => <div key={`${job.articleId}:${index}`} className="mt-2">
          {job.articleId} · {job.state} {job.reason}
          {['FAILED', 'SKIPPED'].includes(job.state) && status.rule.mode === 'AUTOMATIC' &&
            <Button size="small" disabled={blocked} onClick={() => operation.run('sharing/rules/retry', {
              container: target, id: status.rule.id, expectedVersion: status.rule.version, articleId: job.articleId,
            }, () => setStatus(undefined))}>重试此条</Button>}
        </div>)}
      </div>}
    </div>}
    {!access && !rules && grants.length === 0 && <Empty description="没有可管理的授权来源"/>}
  </>;
  return editorSharing ? <Modal open title="分享文章" onCancel={onClose} width={680} loading={loading} footer={null}>
    {content}
  </Modal> : <Drawer open title="管理访问" onClose={onClose} width={680} loading={loading}>{content}</Drawer>;
}
