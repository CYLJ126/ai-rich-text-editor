import React, {useState} from 'react';
import {Alert, Button, Card, Checkbox, Collapse, DatePicker, Flex, Input, Popconfirm, Select, Table, Tag, Typography} from 'antd';
import dayjs from 'dayjs';
import {type ModelAccess, type ModelGrant, modelGrantActions, type SharingCommand} from '@/services/platform/modelSharing';

type GrantCommand = Extract<SharingCommand, {kind: 'grant'}>;
type VisibilityCommand = Extract<SharingCommand, {kind: 'visibility'}>;
type AclCommand = GrantCommand | VisibilityCommand | Extract<SharingCommand, {kind: 'revoke'}>;
type Target = GrantCommand['request']['target'];
type Rule = VisibilityCommand['request']['sharedGrants'][number];
type Action = Rule['actions'][number];
type Role = Extract<Rule['recipient'], {kind: 'SPACE_ROLE'}>['role'];
type DraftRule = Rule & {key: number};
type Editor = {kind: 'sharing'; workspaceId: string; drafts: Map<string, DraftRule[]>}
  | {kind: 'member'; workspaceId: string; subjectId: string; actions: Action[]; expiresAt?: string};
type Props = {
  access?: ModelAccess;
  target: Target;
  tenantModel: boolean;
  mayAddUse?: boolean;
  spaces: {value: string; label: string}[];
  members: {value: string; label: string; displayName: string}[];
  grants: ModelGrant[];
  page: number;
  total: number;
  pageSize: number;
  grantsUnavailable: boolean;
  locked: boolean;
  stale: boolean;
  originalCommand?: SharingCommand;
  onDirty: (dirty: boolean) => void;
  onReadSpace: (workspaceId: string) => void;
  onPage: (page: number) => void;
  onSubmit: (command: AclCommand) => void;
};

const actionNames: Record<Action, string> = {
  'model:read': '读取', 'model:edit': '编辑', 'model:validate': '验证', 'model:publish': '发布',
  'model:use': '使用', 'model:disable': '停用', 'model:share': '分享', 'resource:access:manage': '管理授权',
};
const roleNames: Record<Role, string> = {OWNER: '负责人', ADMIN: '管理员', MEMBER: '成员', GUEST: '访客'};
const sharedActions: Action[] = ['model:read', 'model:edit', 'model:use'];
const actionName = (action: string) => actionNames[action as Action] ?? action;
const actionOptions = (actions: readonly Action[]) => actions.map(value => ({value, label: actionNames[value]}));
const sharedTargetName = (role: Role | null) => role ? `空间角色 · ${roleNames[role]}` : '整个空间';
const expiresLabel = (expiresAt?: string | null) => expiresAt ? dayjs(expiresAt).format('YYYY-MM-DD HH:mm:ss') : '长期有效';
const expired = (expiresAt?: string | null) => !!expiresAt && dayjs(expiresAt).valueOf() <= Date.now();

type SavedRule = Rule & {key: string; workspaceId: string};

function groupSharedRules(grants: ModelAccess['sharedGrants']): SavedRule[] {
  const rules = new Map<string, SavedRule>();
  for (const grant of grants ?? []) {
    const {kind, role, scope} = grant.recipient;
    const recipient = kind === 'SPACE_ROLE' ? {kind, role} as const : {kind} as const;
    const key = ruleKey(scope.workspaceId, {recipient, actions: [], expiresAt: grant.expiresAt ?? undefined});
    const current = rules.get(key);
    if (current) current.actions.push(grant.action);
    else rules.set(key, {key, workspaceId: scope.workspaceId, actions: [grant.action],
      recipient, expiresAt: grant.expiresAt ?? undefined});
  }
  return [...rules.values()];
}

function sharingChanges(before: SavedRule[], next: SavedRule[]) {
  const diff = (source: SavedRule[], retained: SavedRule[], change: '新增' | '撤销') => {
    const matching = new Map(retained.map(rule => [rule.key, rule.actions]));
    return source.flatMap(rule => {
      const actions = rule.actions.filter(action => !matching.get(rule.key)?.includes(action));
      return actions.length ? [{...rule, actions, change}] : [];
    });
  };
  return [...diff(before, next, '撤销'), ...diff(next, before, '新增')];
}

function ruleKey(workspaceId: string, rule: Rule) {
  const {recipient, expiresAt} = rule;
  return JSON.stringify([workspaceId, recipient.kind, recipient.kind === 'SPACE_ROLE' ? recipient.role : null,
    expiresAt ? dayjs(expiresAt).valueOf() : null]);
}

function restoreEditor(original?: SharingCommand): Editor | undefined {
  if (original?.kind === 'grant' && original.request.recipient.kind === 'SUBJECT') {
    const {target, recipient, actions, expiresAt} = original.request;
    return {kind: 'member', workspaceId: target.scope.workspaceId, subjectId: recipient.subjectId, actions, expiresAt};
  }
  if (original?.kind === 'visibility') {
    const workspaceId = original.request.target.scope.workspaceId;
    const rules = original.request.sharedGrants.map((rule, key) => ({...rule, key}));
    return {kind: 'sharing', workspaceId, drafts: new Map([[workspaceId, rules]])};
  }
  return undefined;
}

function Deadline({label, value, disabled, onChange}: {
  label: string; value?: string; disabled: boolean; onChange: (value?: string) => void;
}) {
  return <Flex vertical gap={4} style={{minWidth: 0}}>
    <Typography.Text>到期时间（可选）</Typography.Text>
    <DatePicker aria-label={label} placeholder="长期有效" showTime format="YYYY-MM-DD HH:mm:ss"
                style={{width: '100%'}} disabled={disabled} value={value ? dayjs(value) : null}
                onChange={date => onChange(date?.toISOString())}/>
  </Flex>;
}

export default function ModelActionAuthorization({access, target, tenantModel, mayAddUse = true, spaces, members, grants, page, total, pageSize,
                                                   grantsUnavailable, locked, stale, originalCommand,
                                                   onDirty, onReadSpace, onPage, onSubmit}: Props) {
  const [editor, setEditor] = useState(() => restoreEditor(originalCommand));
  const [preview, setPreview] = useState<VisibilityCommand | GrantCommand>();
  const [nextKey, setNextKey] = useState(originalCommand?.kind === 'visibility' ? originalCommand.request.sharedGrants.length : 0);
  const savedRules = groupSharedRules(access?.sharedGrants);
  const knowsSharing = access?.visibility === 'EXPLICIT' || access?.sharedGrants !== undefined;
  const workspaceName = (id: string) => spaces.find(space => space.value === id)?.label ?? id;
  const memberName = (id: string) => members.find(member => member.value === id)?.displayName ?? id;
  const groupLabel = (rule: Rule) => sharedTargetName(rule.recipient.kind === 'SPACE_ROLE' ? rule.recipient.role : null);
  const targetLabel = (grant: ModelGrant) => grant.recipient.subjectId ? memberName(grant.recipient.subjectId)
    : `${workspaceName(grant.recipient.scope?.workspaceId ?? target.scope.workspaceId)} · ${sharedTargetName(grant.recipient.role)}`;
  const openWorkspace = savedRules[0]?.workspaceId ?? target.scope.workspaceId;
  const scopeOptions = tenantModel ? spaces : spaces.filter(space => space.value === target.scope.workspaceId);
  const groupMemberGrants = new Map<string, {key: string; subjectId: string; expiresAt: string | null; actions: string[]}>();
  for (const grant of grants) {
    const subjectId = grant.recipient.subjectId;
    if (grant.recipient.kind !== 'SUBJECT' || !subjectId || grant.state !== 'ACTIVE') continue;
    const key = JSON.stringify([subjectId, grant.expiresAt]);
    const row = groupMemberGrants.get(key);
    if (!row) groupMemberGrants.set(key, {key, subjectId, expiresAt: grant.expiresAt, actions: [grant.action]});
    else if (!row.actions.includes(grant.action)) row.actions.push(grant.action);
  }

  function openSharing() {
    const drafts = new Map<string, DraftRule[]>();
    savedRules.forEach((rule, key) => {
      const rules = drafts.get(rule.workspaceId) ?? [];
      rules.push({key, recipient: rule.recipient, actions: rule.actions, expiresAt: rule.expiresAt});
      drafts.set(rule.workspaceId, rules);
    });
    setNextKey(savedRules.length);
    setEditor({kind: 'sharing', workspaceId: openWorkspace, drafts});
  }

  function updateEditor(value: Editor) {
    setEditor(value);
    onDirty(true);
  }

  function cancel() {
    setPreview(undefined);
    setEditor(undefined);
    onDirty(false);
  }

  if (!access) return <Card size="small" title="模型动作授权">
    <Flex vertical gap={8}>
      <Typography.Text type="secondary">{locked ? '正在读取授权…' : '暂时无法读取模型授权。'}</Typography.Text>
      {tenantModel && scopeOptions.length > 1 && <Select aria-label="授权所在空间" options={scopeOptions}
        value={target.scope.workspaceId} disabled={locked || !!editor} onChange={onReadSpace}/>}
      {editor && <Button disabled={locked} onClick={cancel}>放弃授权草稿</Button>}
    </Flex>
  </Card>;

  const disabled = locked || stale;
  const baseRequest = {target, expectedAclVersion: access.aclVersion};
  const previewExpired = preview && preview.request.expectedAclVersion !== access.aclVersion;
  const changesFor = (workspaceId: string, rules: Rule[]) => sharingChanges(savedRules,
    rules.map(rule => ({...rule, workspaceId, key: ruleKey(workspaceId, rule)})));
  const draft = editor?.kind === 'sharing' ? editor.drafts.get(editor.workspaceId) ?? [] : [];
  const workspaceId = editor?.kind === 'sharing' ? editor.workspaceId : target.scope.workspaceId;
  const draftRules = draft.map(({key: _key, ...rule}) => rule);
  const draftPairs = draftRules.flatMap(rule => rule.actions.map(action => JSON.stringify([rule.recipient, action])));
  const draftError = draft.some(rule => expired(rule.expiresAt)) ? '请移除已到期的规则，或将到期时间调整到未来。'
    : draftPairs.length !== new Set(draftPairs).size ? '同一共享对象的动作不能重复。' : '';
  const draftChanges = changesFor(workspaceId, draftRules);
  const editRules = (rules: DraftRule[]) => {
    if (editor?.kind === 'sharing') updateEditor({...editor, drafts: new Map(editor.drafts).set(workspaceId, rules)});
  };
  const reviseRule = (key: number, changes: Partial<Rule>) => editRules(draft.map(rule => rule.key === key ? {...rule, ...changes} : rule));
  const openSharingPreview = (close = false) => {
    const scope = {...target.scope, workspaceId: close ? target.scope.workspaceId : workspaceId};
    setPreview({kind: 'visibility', request: {...baseRequest, target: {...target, scope},
      visibility: close ? 'EXPLICIT' : 'SPACE_SHARED', sharedGrants: close ? [] : draftRules}});
    onDirty(true);
  };

  return <Card size="small" title={preview ? (preview.kind === 'grant' ? '核对指定成员授权'
    : preview.request.visibility === 'EXPLICIT' ? '确认关闭空间共享' : '核对空间共享变更')
    : editor ? editor.kind === 'sharing' ? '配置空间共享' : '授权指定成员' : '模型动作授权'}
    extra={!editor && <Tag color={access.visibility === 'SPACE_SHARED' ? 'green' : undefined} style={{marginInlineEnd: 0}}>
      {access.visibility === 'SPACE_SHARED' ? '空间共享已开启' : '空间共享已关闭'}</Tag>}>
    {preview ? <Flex vertical gap={12}>
      {preview.kind === 'visibility' ? <>
        <Alert type="info" title={preview.request.visibility === 'EXPLICIT' ? '此模型的空间共享规则将被撤下。指定成员授权保留。'
          : `保存后共享空间为 ${workspaceName(preview.request.target.scope.workspaceId)}。指定成员授权保留。`}/>
        <ul aria-label="共享规则变更" style={{margin: 0, paddingInlineStart: 20}}>
          {changesFor(preview.request.target.scope.workspaceId, preview.request.sharedGrants).map(change =>
            <li key={`${change.change}:${change.key}`}><Typography.Text strong type={change.change === '撤销' ? 'danger' : undefined}>{change.change}</Typography.Text>
              {'　'}{workspaceName(change.workspaceId)} / {groupLabel(change)} · {change.actions.map(actionName).join('、')} · {expiresLabel(change.expiresAt)}</li>)}
        </ul>
      </> : <>
        <Alert type="info" title="本次新增独立成员授权，空间共享规则保持原样。"/>
        <Typography.Text>{memberName(preview.request.recipient.kind === 'SUBJECT' ? preview.request.recipient.subjectId : '')}
          {' · '}{preview.request.actions.map(actionName).join('、')} · {expiresLabel(preview.request.expiresAt)}</Typography.Text>
        <Typography.Text type="secondary">核验空间 {workspaceName(preview.request.target.scope.workspaceId)}</Typography.Text>
      </>}
      {previewExpired && <Alert type="warning" title="授权版本已变化，请返回编辑并重新核对。"/>}
      <Flex justify="end" gap={8} wrap>
        <Button disabled={locked} onClick={() => setPreview(undefined)}>返回编辑</Button>
        <Button type="primary" disabled={disabled || previewExpired} danger={preview.kind === 'visibility' && preview.request.visibility === 'EXPLICIT'}
                onClick={() => onSubmit(preview)}>{preview.kind === 'grant' ? '确认授权' : preview.request.visibility === 'EXPLICIT' ? '确认关闭' : '确认保存'}</Button>
      </Flex>
    </Flex> : editor?.kind === 'sharing' ? <Flex vertical gap={12}>
      <Flex vertical gap={4} style={{maxWidth: 360}}>
        <Typography.Text>授权空间</Typography.Text>
        <Select aria-label="授权空间" value={workspaceId} options={scopeOptions} disabled={locked || scopeOptions.length <= 1}
                onChange={value => updateEditor({...editor, workspaceId: value})}/>
      </Flex>
      {savedRules.some(rule => rule.workspaceId !== workspaceId) && <Alert type="warning" title="保存会撤下其他空间的共享规则。"/>}
      <Flex align="center" justify="space-between" wrap gap={8}>
        <Typography.Text strong>保存后的共享规则</Typography.Text>
        <Button disabled={locked || draft.length >= 100} onClick={() => {
          setNextKey(nextKey + 1);
          editRules([...draft, {key: nextKey, recipient: {kind: 'SPACE_ROLE', role: 'MEMBER'}, actions: []}]);
        }}>添加规则</Button>
      </Flex>
      {!draft.length && <Typography.Text type="secondary">暂无规则，请添加共享对象和动作。</Typography.Text>}
      {draft.map((rule, index) => <Card key={rule.key} size="small" title={`共享规则 ${index + 1}`}
        extra={<Button type="text" danger disabled={locked} onClick={() => editRules(draft.filter(item => item.key !== rule.key))}>移除规则</Button>}>
        <Flex vertical gap={10}>
          <Flex wrap gap={12}>
            <Flex vertical gap={4} flex="1 1 190px" style={{minWidth: 0}}>
              <Typography.Text>共享对象</Typography.Text>
              <Select aria-label={`共享对象 ${index + 1}`} disabled={locked}
                value={rule.recipient.kind === 'SPACE_ROLE' ? rule.recipient.role : 'SPACE'}
                options={[...Object.keys(roleNames).map(role => ({value: role, label: sharedTargetName(role as Role)})), {value: 'SPACE', label: '整个空间'}]}
                onChange={value => reviseRule(rule.key, {recipient: value === 'SPACE' ? {kind: 'SPACE'} : {kind: 'SPACE_ROLE', role: value as Role}})}/>
            </Flex>
            <div style={{flex: '1 1 220px', minWidth: 0}}><Deadline label={`共享规则 ${index + 1} 到期时间`} value={rule.expiresAt} disabled={locked}
              onChange={expiresAt => reviseRule(rule.key, {expiresAt})}/></div>
          </Flex>
          <Checkbox.Group aria-label={`共享规则 ${index + 1} 的动作`} disabled={locked} value={rule.actions}
              options={actionOptions([...new Set([...sharedActions, ...rule.actions])]
                .filter(action => mayAddUse || action !== 'model:use' || rule.actions.includes(action)))}
              onChange={actions => reviseRule(rule.key, {actions})}/>
        </Flex>
      </Card>)}
      {draftError && <Alert type="warning" title={draftError}/>}
      <Flex align="center" justify="space-between" wrap gap={8}>
        {access.visibility === 'SPACE_SHARED' && <Button type="text" danger disabled={disabled || !knowsSharing}
          onClick={() => openSharingPreview(true)}>关闭空间共享</Button>}
        <Flex gap={8} wrap style={{marginInlineStart: 'auto'}}>
          <Button disabled={locked} onClick={cancel}>取消</Button>
          <Button type="primary" disabled={disabled || !knowsSharing || !draft.length || !!draftError || !draftChanges.length
            || draft.some(rule => !rule.actions.length)
            || !mayAddUse && draftChanges.some(change => change.change === '新增' && change.actions.includes('model:use'))}
            onClick={() => openSharingPreview()}>核对变更</Button>
        </Flex>
      </Flex>
    </Flex> : editor?.kind === 'member' ? <Flex vertical gap={12}>
      {tenantModel && scopeOptions.length > 1 && <Flex vertical gap={4} style={{maxWidth: 360}}>
        <Typography.Text>核验空间</Typography.Text>
        <Select aria-label="成员授权核验空间" value={editor.workspaceId} options={scopeOptions} disabled={locked}
          onChange={workspaceId => updateEditor({...editor, workspaceId})}/>
      </Flex>}
      {members.length > 0 && <Flex vertical gap={4}>
        <Typography.Text>{tenantModel ? '租户成员' : '成员'}</Typography.Text>
        <Select aria-label={tenantModel ? '从租户成员选择接收方' : '选择接收成员'} value={editor.subjectId || undefined}
          placeholder="选择成员" options={members} fieldNames={{label: 'displayName'}} disabled={locked} showSearch
          onChange={subjectId => updateEditor({...editor, subjectId})}/>
      </Flex>}
      <Flex vertical gap={4}>
        <Typography.Text>接收成员稳定主体 ID</Typography.Text>
        <Input aria-label="接收成员稳定主体 ID" value={editor.subjectId} disabled={locked}
          onChange={event => updateEditor({...editor, subjectId: event.target.value})}/>
      </Flex>
      <Checkbox.Group aria-label="授予的模型动作" value={editor.actions}
        options={actionOptions(modelGrantActions.filter(action => mayAddUse || action !== 'model:use'))} disabled={locked}
        onChange={actions => updateEditor({...editor, actions})}/>
      <Deadline label="授权到期时间" value={editor.expiresAt} disabled={locked} onChange={expiresAt => updateEditor({...editor, expiresAt})}/>
      {expired(editor.expiresAt) && <Alert type="warning" title="请选择未来的到期时间。"/>}
      <Flex justify="end" gap={8} wrap>
        <Button disabled={locked} onClick={cancel}>取消</Button>
        <Button type="primary" disabled={disabled || !editor.subjectId.trim() || !editor.actions.length || expired(editor.expiresAt)
          || !mayAddUse && editor.actions.includes('model:use')} onClick={() => {
          setPreview({kind: 'grant', request: {...baseRequest, target: {...target, scope: {...target.scope, workspaceId: editor.workspaceId}},
            recipient: {kind: 'SUBJECT', subjectId: editor.subjectId.trim()},
            actions: editor.actions, expiresAt: editor.expiresAt}});
          onDirty(true);
        }}>核对授权</Button>
      </Flex>
    </Flex> : <Flex vertical gap={14}>
      <section aria-label="空间共享">
        <Flex align="center" justify="space-between" wrap gap={8}>
          <Typography.Text strong>空间共享</Typography.Text>
          <Button type="primary" disabled={disabled || !knowsSharing} onClick={openSharing}>配置空间共享</Button>
        </Flex>
        {!knowsSharing ? <Alert type="warning" title="未读取到完整共享规则，请更新服务端后重读。"/>
          : <Table size="small" rowKey="key" pagination={false} scroll={{x: 400}} dataSource={savedRules} locale={{emptyText: '暂无空间共享规则'}} columns={[
            {title: '授权对象与空间', render: (_, rule) => <Flex vertical><Typography.Text>{groupLabel(rule)}</Typography.Text>
              <Typography.Text type="secondary">{workspaceName(rule.workspaceId)}</Typography.Text></Flex>},
            {title: '动作', render: (_, rule) => rule.actions.map(actionName).join('、')},
            {title: '到期', render: (_, rule) => `${expiresLabel(rule.expiresAt)}${expired(rule.expiresAt) ? ' · 已到期' : ''}`},
          ]}/>}
      </section>
      <section aria-label="指定成员">
        <Flex align="center" justify="space-between" wrap gap={8}>
          <Typography.Text strong>指定成员</Typography.Text>
          <Button disabled={disabled} onClick={() => setEditor({kind: 'member', workspaceId: target.scope.workspaceId,
            subjectId: '', actions: mayAddUse ? ['model:read', 'model:use'] : ['model:read']})}>授权指定成员</Button>
        </Flex>
        {grantsUnavailable ? <Alert type="warning" title="授权记录读取失败，请重新读取。"/>
          : <Table size="small" rowKey="key" pagination={false} scroll={{x: 400}} dataSource={[...groupMemberGrants.values()]}
              locale={{emptyText: total > pageSize ? '本页无指定成员授权' : '暂无指定成员授权'}} columns={[
              {title: '授权对象', render: (_, row) => memberName(row.subjectId)},
              {title: '动作', render: (_, row) => row.actions.map(actionName).join('、')},
              {title: '到期', render: (_, row) => `${expiresLabel(row.expiresAt)}${expired(row.expiresAt) ? ' · 已到期' : ''}`},
            ]}/>}
        {total > pageSize && <Flex gap={8} align="center" wrap>
          <Button disabled={locked || page <= 1} onClick={() => onPage(page - 1)}>上一页授权</Button>
          <Typography.Text type="secondary">授权记录第 {page} 页</Typography.Text>
          <Button disabled={locked || page * pageSize >= total} onClick={() => onPage(page + 1)}>下一页授权</Button>
        </Flex>}
      </section>
      <Collapse size="small" items={[{key: 'details', label: '授权明细', children: <>
        <Typography.Text type="secondary">ACL 版本 {access.aclVersion}</Typography.Text>
        <Table size="small" rowKey="id" pagination={false} scroll={{x: 550}} dataSource={grants} columns={[
          {title: '接收方', render: (_, grant) => targetLabel(grant)},
          {title: '动作', render: (_, grant) => actionName(grant.action)},
          {title: '状态', render: (_, grant) => grant.state === 'REVOKED' ? '已撤销' : expired(grant.expiresAt) ? '已到期' : '已保存'},
          {title: '到期', render: (_, grant) => expiresLabel(grant.expiresAt)},
          {title: '操作', render: (_, grant) => <Popconfirm title={`撤销 ${targetLabel(grant)} 的「${actionName(grant.action)}」授权？`}
            okText="确认撤销" cancelText="取消" onConfirm={() => onSubmit({kind: 'revoke', request: {...baseRequest, grantId: grant.id,
              expectedGrantVersion: grant.version}})}><Button danger disabled={disabled || grant.state !== 'ACTIVE'}>撤销</Button></Popconfirm>},
        ]}/>
      </>}]}/>
    </Flex>}
  </Card>;
}
