import React, {useCallback, useEffect, useRef, useState} from 'react';
import {Alert, Button, Empty, Flex, Input, Modal, Radio} from 'antd';
import MyTagTree from '@/components/MyTagTree';
import {AiApiError, currentAiCredential} from '@/services/arte-ai/request';
import {checkWorkspaceAccess, type WorkspaceScope} from '@/services/platform/workspace';
import {
  getTagNode,
  listArchivedTags,
  listTagChildren,
  type ResourceTagCommand,
  type ResourceTagNode,
  searchTagTree,
  TAG_PAGE_SIZE,
  type TagPlacement,
  writeResourceTag,
} from '@/services/platform/resourceTags';
import {useConfigurationDraft} from '@/features/configuration/ConfigurationBoundary';
import WorkspaceTagTree, {
  applyTagChanges,
  isTagDescendant,
  TagBindingCheckbox,
  type TagBindingControls,
  tagPath,
  tagReadError,
  type WorkspaceTagChange,
  WorkspaceTagTitle
} from './WorkspaceTagTree';
import {useTagPages} from './useTagPages';
import './workspaceTags.css';

type Editor = { action: 'create' | 'rename' | 'move' | 'restore'; node?: ResourceTagNode };
type Operation = { key: string; command: ResourceTagCommand; previous?: ResourceTagNode };

const title = {
  create: '创建标签', rename: '改名', move: '移动标签', restore: '恢复标签',
};

function tagWriteError(failure: AiApiError) {
  if (failure.code === 'PLATFORM_VERSION_CONFLICT') return '标签或落点已变化。已重新读取，请核对后重试。';
  if (failure.code === 'PLATFORM_TAG_HAS_ACTIVE_CHILDREN') return '请先移动或归档活跃子标签。';
  if (failure.httpStatus === 403) return '标签管理权限已变化，请核对当前权限。';
  if (failure.httpStatus === 404) return '标签或落点已不可用，请重新选择。';
  return failure.desc || '标签操作未完成，请核对后重试。';
}

export default function WorkspaceTagsPanel({
                                             scope,
                                             authorityRevision,
                                             onMembers,
                                             binding,
                                             active = true,
                                             onDictionaryChange,
                                             onWriteStatusChange
                                           }: {
  scope: WorkspaceScope; authorityRevision: string; onMembers?: () => void;
  binding?: TagBindingControls; active?: boolean; onDictionaryChange?: () => void;
  onWriteStatusChange?: (locked: boolean) => void;
}) {
  const inArticleSidebar = !!binding;
  const [revision, setRevision] = useState(0);
  const [manageGrant, setManageGrant] = useState<{ revision: string; allowed: boolean }>();
  const [rightsRevision, setRightsRevision] = useState(0);
  const [authorityError, setAuthorityError] = useState(false);
  const [treeReady, setTreeReady] = useState(false);
  const [showArchived, setShowArchived] = useState(false);
  const [changes, setChanges] = useState<WorkspaceTagChange[]>([]);
  const [query, setQuery] = useState('');
  const [term, setTerm] = useState('');
  const [expandMode, setExpandMode] = useState<'manual' | 'all' | 'top' | 'bound'>(binding ? 'bound' : 'manual');
  const [expanded, setExpanded] = useState<ReadonlyMap<string, boolean>>(new Map());
  const [hasOpenBranch, setHasOpenBranch] = useState(false);
  const [selected, setSelected] = useState<ResourceTagNode>();
  const [revealId, setRevealId] = useState<string>();
  const [editor, setEditor] = useState<Editor>();
  const [busy, setBusy] = useState(false);
  const [pending, setPending] = useState<Operation>();
  const [feedback, setFeedback] = useState<string>();
  const [editorError, setEditorError] = useState('');
  const live = useRef(false);
  const credential = useRef(currentAiCredential());
  const isCurrent = () => live.current && credential.current === currentAiCredential();
  const working = useRef(false);
  const reads = useRef<AbortController | null>(null);
  const version = `${authorityRevision}:${revision}`;
  const canManage = treeReady && manageGrant?.revision === authorityRevision && manageGrant.allowed;
  const ready = !busy && !pending && !binding?.disabled;
  const showArchive = canManage && showArchived;
  const readArchived = useCallback((current: number, signal: AbortSignal) => listArchivedTags(scope, '', current, {signal}), [scope]);
  const archivePages = useTagPages(readArchived, version, {
    loadAll: true,
    enabled: active && showArchive,
    mutationSequence: changes.at(-1)?.sequence
  });
  const archived = showArchive ? applyTagChanges(archivePages.records, changes,
    node => node.state === 'ARCHIVED', archivePages.snapshot) : [];

  useConfigurationDraft({
    group: 'workspace-tags',
    label: '工作空间标签',
    status: busy ? 'submitting' : pending ? 'pending' : 'clean'
  });
  useEffect(() => {
    live.current = true;
    return () => {
      live.current = false;
      reads.current?.abort();
    };
  }, []);
  useEffect(() => {
    if (!active) return;
    const controller = new AbortController();
    setAuthorityError(false);
    void checkWorkspaceAccess(scope, 'workspace', 'workspace:tag:manage', {signal: controller.signal})
      .then(({body}) => {
        if (!controller.signal.aborted) setManageGrant({revision: authorityRevision, allowed: body.data.allowed});
      }).catch(() => {
        if (!controller.signal.aborted) {
          setManageGrant(undefined);
          setAuthorityError(true);
        }
      });
    return () => controller.abort();
  }, [scope, authorityRevision, revision, rightsRevision, active]);
  useEffect(() => {
    if (!pending && !busy) return;
    const warn = (event: BeforeUnloadEvent) => {
      event.preventDefault();
    };
    window.addEventListener('beforeunload', warn);
    return () => window.removeEventListener('beforeunload', warn);
  }, [pending, busy]);
  useEffect(() => {
    onWriteStatusChange?.(busy || !!pending);
  }, [busy, pending, onWriteStatusChange]);
  const reloadTree = useCallback(() => {
    setChanges([]);
    setRevision(value => value + 1);
  }, []);
  useEffect(() => {
    if (!active) reloadTree();
  }, [active, reloadTree]);

  function reveal(node: ResourceTagNode, returnToTree = true) {
    setSelected(node);
    setRevealId(node.id);
    setExpanded(value => new Map([...value, ...node.path.map(parent => [parent.id, true] as const)]));
    if (returnToTree) clearSearch();
  }

  function clearSearch() {
    setQuery('');
    setTerm('');
  }

  async function readSelection(id: string, signal: AbortSignal) {
    try {
      const node = await getTagNode(scope, id, {signal});
      if (!signal.aborted && (node.state === 'ACTIVE' || showArchive)) reveal(node);
      else if (!signal.aborted) {
        setSelected(undefined);
        setRevealId(undefined);
      }
    } catch (failure) {
      if (signal.aborted) return;
      if (failure instanceof AiApiError && [403, 404].includes(failure.httpStatus)) {
        setSelected(undefined);
        setRevealId(undefined);
      } else {
        setFeedback('无法读取标签当前位置。请在标签树中重试。');
      }
    }
  }

  function start() {
    if (working.current || !isCurrent()) return null;
    working.current = true;
    setBusy(true);
    setFeedback(undefined);
    setEditorError('');
    reads.current?.abort();
    const controller = new AbortController();
    reads.current = controller;
    return controller;
  }

  function finish() {
    working.current = false;
    if (isCurrent()) setBusy(false);
  }

  async function persist(operation: Operation, signal: AbortSignal, replay = false) {
    const {command} = operation;
    try {
      const receipt = await writeResourceTag(scope, command, operation.key);
      if (!isCurrent()) return;
      setPending(undefined);
      setEditor(undefined);
      const node = replay ? await getTagNode(scope, receipt.value.id, {signal}).then(current => ({
        ...current,
        branchChanges: current.version === receipt.value.version ? receipt.value.branchChanges : undefined,
      })).catch(() => receipt.value) : receipt.value;
      if (!isCurrent() || signal.aborted) return;
      setChanges(current => [...current, {
        node,
        previous: operation.previous,
        sequence: (current.at(-1)?.sequence ?? 0) + 1
      }]);
      if (command.action === 'create' || command.action === 'move'
        || (command.action === 'restore' && node.parentId !== operation.previous?.parentId)) reveal(node, false);
      else if (node.state === 'ACTIVE' || showArchive) select(node);
      else {
        setSelected(undefined);
        setRevealId(undefined);
      }
      onDictionaryChange?.();
    } catch (failure) {
      if (!isCurrent()) return;
      if (!(failure instanceof AiApiError) || ![400, 401, 403, 404, 409].includes(failure.httpStatus)) {
        setPending(operation);
        setEditor(undefined);
        return;
      }
      setPending(undefined);
      if ([401, 403].includes(failure.httpStatus)) {
        setManageGrant(undefined);
        setRightsRevision(value => value + 1);
      }
      if (failure.code === 'PLATFORM_TAG_NAME_CONFLICT' && !replay) {
        setEditorError(tagWriteError(failure));
        return;
      }
      setEditor(undefined);
      setFeedback(replay ? '无法确认原操作，请核对重新读取的标签。' : tagWriteError(failure));
      if (failure.httpStatus === 409 || failure.httpStatus === 404) {
        if ('tagId' in command) await readSelection(command.tagId, signal);
        if (!signal.aborted) reloadTree();
      }
    }
  }

  async function submit(command: ResourceTagCommand, previous?: ResourceTagNode, retry?: Operation) {
    if (!retry && (!canManage || !ready)) return;
    const controller = start();
    if (!controller) return;
    try {
      await persist(retry ?? {command, previous, key: crypto.randomUUID()}, controller.signal, !!retry);
    } finally {
      finish();
    }
  }

  function move(node: ResourceTagNode, placement: TagPlacement) {
    return submit({action: 'move', tagId: node.id, expectedVersion: node.version, ...placement}, node);
  }

  async function findAdjacent(node: ResourceTagNode, direction: 'BEFORE' | 'AFTER', nextPage?: number) {
    if (!canManage || !ready) return;
    const controller = start();
    if (!controller) return;
    try {
      const options = {signal: controller.signal};
      const siblings: ResourceTagNode[] = [];
      for (let current = nextPage ? nextPage - 1 : 1; !controller.signal.aborted; current++) {
        const page = await listTagChildren(scope, node.parentId, current, options);
        siblings.push(...page.records);
        const index = siblings.findIndex(tag => tag.id === node.id);
        if (current * TAG_PAGE_SIZE >= page.total || (index >= 0 && (direction === 'BEFORE' || index < siblings.length - 1))) break;
      }
      if (controller.signal.aborted || !isCurrent()) return;
      const index = siblings.findIndex(tag => tag.id === node.id);
      if (siblings[index]?.version !== node.version || (nextPage && index !== TAG_PAGE_SIZE - 1)) {
        setFeedback('相邻标签已变化，请核对顺序后重试。');
        await readSelection(node.id, controller.signal);
        if (!controller.signal.aborted) reloadTree();
        return;
      }
      const adjacent = siblings[index + (direction === 'BEFORE' ? -1 : 1)];
      if (!adjacent) return;
      await persist({
        key: crypto.randomUUID(), previous: node, command: {
          action: 'move', tagId: node.id, expectedVersion: node.version, targetParentId: node.parentId,
          placement: direction, siblingId: adjacent.id, expectedSiblingVersion: adjacent.version,
        }
      }, controller.signal);
    } catch (failure) {
      if (!controller.signal.aborted) setFeedback(tagReadError(failure));
    } finally {
      finish();
    }
  }

  function select(node: ResourceTagNode) {
    setSelected(node);
    setRevealId(undefined);
  }

  function edit(action: Editor['action'], node?: ResourceTagNode) {
    setEditorError('');
    if (node) select(node);
    setEditor({action, node});
  }

  function changeArchive(node: ResourceTagNode) {
    const existing = {tagId: node.id, expectedVersion: node.version};
    if (node.state === 'ACTIVE') {
      if (!node.hasChildren) void submit({action: 'archive', ...existing}, node);
    } else if (node.path.some(parent => parent.state === 'ARCHIVED')) {
      edit('restore', node);
    } else {
      void submit({action: 'restore', ...existing, targetParentId: node.parentId}, node);
    }
  }

  function expand(mode: typeof expandMode) {
    setExpandMode(mode);
    setExpanded(new Map());
    setRevealId(undefined);
  }

  const treeBinding = binding && {...binding, disabled: !ready || !active};
  return <section aria-label={inArticleSidebar ? '文章标签树' : '工作空间标签管理'}
                  className={inArticleSidebar ? 'flex min-h-0 flex-1 flex-col' : undefined}>
    <MyTagTree fillAvailableSpace={inArticleSidebar} toolbar={{
      expanded: hasOpenBranch,
      onToggleExpand: () => expand(hasOpenBranch ? 'manual' : 'all'),
      onExpandTop: () => expand('top'),
      disableExpansion: !treeReady || !ready || !!term,
      disableAdd: !ready,
      onAdd: canManage ? () => edit('create') : undefined,
      extra: canManage && <Button size="small" disabled={!ready} onClick={() => setShowArchived(!showArchived)}>
        {showArchive ? '隐藏归档' : '显示归档'}
      </Button>,
    }} beforeTree={<Flex vertical gap={8} className={inArticleSidebar ? 'shrink-0' : undefined}>
      {authorityError && <Alert type="warning" title="暂时无法核实标签管理权限。"
                                action={<Button
                                  onClick={() => setRightsRevision(value => value + 1)}>重新核实</Button>}/>}
      <Input.Search aria-label={binding ? '搜索文章标签' : '搜索标签'} placeholder="搜索标签"
                    allowClear maxLength={100} value={query} onChange={event => setQuery(event.target.value)}
                    onSearch={value => setTerm(value.trim())} disabled={!ready || !treeReady}/>
      {pending && <Alert type="warning" title="保存结果待确认，请使用原操作重试。"
                         action={<Button disabled={busy}
                                         onClick={() => void submit(pending.command, pending.previous, pending)}>重试原操作</Button>}/>}
      {feedback && <Alert type="warning" title={feedback} showIcon/>}
      {showArchive && !!archivePages.failure && <Alert type="error" title={tagReadError(archivePages.failure)}
                                                       action={<Button onClick={archivePages.retry}>重试</Button>}/>}
    </Flex>}>
      {active && (term ?
        <TagResults scope={scope} archived={archived} term={term} revision={version} disabled={!ready} changes={changes}
                    binding={treeBinding}
                    onClear={clearSearch} onLocate={reveal}
                    onArchiveChange={canManage ? changeArchive : undefined}/>
        : <WorkspaceTagTree scope={scope} revision={version} expandMode={expandMode} expanded={expanded}
                            binding={treeBinding}
                            selected={selected} revealId={revealId} manage={canManage} disabled={!ready}
                            changes={changes} archived={archived} showArchived={showArchive}
                            onArchiveChange={changeArchive}
                            onToggle={(id, open) => setExpanded(value => new Map(value).set(id, open))}
                            onSelect={select} onMove={(node, placement) => void move(node, placement)}
                            onFindAdjacent={(node, direction, nextPage) => void findAdjacent(node, direction, nextPage)}
                            onEdit={edit}
                            onReady={setTreeReady} onExpandedChange={setHasOpenBranch}
                            emptyAction={manageGrant?.revision === authorityRevision && !manageGrant.allowed &&
                              <Flex gap={8} vertical align="center">
                                <span>标签由工作空间管理员维护。</span>{onMembers &&
                                <Button onClick={onMembers}>查看工作空间成员</Button>}
                              </Flex>}/>)}
    </MyTagTree>
    {editor &&
      <TagEditor scope={scope} editor={editor} revision={version} error={editorError} busy={busy} allowed={canManage}
                 onCancel={() => setEditor(undefined)} onSubmit={command => void submit(command, editor.node)}/>}
  </section>;
}

function TagResults({scope, archived, term, revision, disabled, changes, binding, onClear, onLocate, onArchiveChange}: {
  scope: WorkspaceScope; archived: readonly ResourceTagNode[]; term: string; revision: string; disabled: boolean;
  changes: readonly WorkspaceTagChange[];
  binding?: TagBindingControls;
  onClear: () => void; onLocate: (node: ResourceTagNode) => void; onArchiveChange?: (node: ResourceTagNode) => void;
}) {
  const read = useCallback((current: number, signal: AbortSignal) => searchTagTree(scope, term, current, {signal}), [scope, term]);
  const data = useTagPages(read, revision, {mutationSequence: changes.at(-1)?.sequence});
  const normalized = term.normalize('NFKC').toLowerCase();
  const matches = (node: ResourceTagNode) => node.name.normalize('NFKC').toLowerCase().includes(normalized);
  const active = applyTagChanges(data.records, changes, node => node.state === 'ACTIVE' && matches(node), data.snapshot);
  const records = [...active, ...archived.filter(matches)];
  const changedResults = changes.some(change => change.sequence > data.snapshot
    && (change.node.state === 'ACTIVE' && matches(change.node)) !== (!!change.previous && change.previous.state === 'ACTIVE' && matches(change.previous)));
  return <Flex vertical gap={8} aria-label="标签搜索结果" className={binding ? 'flex-1' : undefined}>
    {records.map((node, index) => <Flex key={node.id} gap={12} wrap align="center" className="workspace-tag-result">
      <WorkspaceTagTitle node={node} index={index} disabled={disabled}
                         renderName={className => binding ?
                           <TagBindingCheckbox binding={binding} node={node} className={className}/>
                           : <span className={className}>{node.name}</span>}
                         onArchiveChange={onArchiveChange && (() => onArchiveChange(node))}/>
      <div>
        <div>{tagPath(node)}</div>
        {node.archivedAt && <time dateTime={node.archivedAt}>{new Date(node.archivedAt).toLocaleString()}</time>}
      </div>
      <Button disabled={disabled} onClick={() => onLocate(node)}
              aria-label={`在树中定位 ${node.name}`}>在树中定位</Button>
    </Flex>)}
    {data.failure ?
      <Alert type="error" title={tagReadError(data.failure)} action={<Button onClick={data.retry}>重试</Button>}/>
      : data.loading ? <span role="status">正在读取标签…</span>
        : records.length === 0 && !data.hasMore &&
        <div className={binding ? 'workspace-tag-empty flex flex-1 items-center justify-center' : 'contents'}>
          <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description="没有匹配的标签"><Button
            onClick={onClear}>清除搜索</Button></Empty>
        </div>}
    {data.hasMore && !data.loading && !data.failure &&
      <Button onClick={changedResults ? data.rebaseMore : data.more}>加载更多</Button>}
  </Flex>;
}

function TagEditor({scope, editor, revision, error, busy, allowed, onCancel, onSubmit}: {
  scope: WorkspaceScope; editor: Editor; revision: string; error: string; busy: boolean; allowed: boolean;
  onCancel: () => void; onSubmit: (command: ResourceTagCommand) => void;
}) {
  const {node, action} = editor;
  const [name, setName] = useState(action === 'rename' ? node?.name ?? '' : '');
  const [parent, setParent] = useState<{ id: string | null; label: string } | undefined>(() => {
    if (action !== 'restore') return undefined;
    if (node?.parentId === null) return {id: null, label: '根层'};
    const original = node?.path.at(-1);
    if (original?.state === 'ACTIVE' && original.id === node?.parentId) return {id: original.id, label: tagPath(node)};
    return undefined;
  });
  const clean = name.trim();
  const destination = action === 'move' || action === 'restore';
  const canConfirm = allowed && (!destination || !!parent)
    && (action !== 'create' && action !== 'rename' || !!clean && (action !== 'rename' || clean !== node?.name));

  function confirm() {
    if (!canConfirm || busy) return;
    if (action === 'create') {
      onSubmit({action, name: clean, parentId: node?.id ?? null});
      return;
    }
    if (!node) return;
    const id = {tagId: node.id, expectedVersion: node.version};
    if (action === 'rename') onSubmit({action, ...id, name: clean});
    if (action === 'move' && parent) onSubmit({action, ...id, targetParentId: parent.id, placement: 'LAST'});
    if (action === 'restore' && parent) onSubmit({action, ...id, targetParentId: parent.id});
  }

  return <Modal open title={title[action]} okText={title[action]} cancelText="取消" onOk={confirm}
                onCancel={busy ? undefined : onCancel}
                closable={!busy} keyboard={!busy} mask={{closable: !busy}} confirmLoading={busy}
                okButtonProps={{disabled: !canConfirm}}
                cancelButtonProps={{disabled: busy}}>
    <Flex vertical gap={12}>
      {error && <Alert type="error" title={error}/>}
      {!allowed && <Alert type="warning" title="当前无法管理此工作空间的标签。"/>}
      {node && <div>{node.name} · {tagPath(node)}</div>}
      {(action === 'create' || action === 'rename') && <>
        <Input aria-label="标签名称" placeholder="标签名称" maxLength={100} value={name} autoFocus disabled={busy}
               onPressEnter={confirm} onChange={event => setName(event.target.value)}/>
        {action === 'create' && <span>有工作空间读取权限的用户可看到标签名称和路径。</span>}
      </>}
      {destination && node && <>
        {action === 'restore' && !parent && <span>原父级不可用，请选择活跃父级或根层。</span>}
        <span>目标位置 · {parent ? `${parent.label}末尾` : '请选择'}</span>
        <TagParentPicker scope={scope} node={node} selected={parent?.id} revision={revision} disabled={busy}
                         onPick={setParent}/>
      </>}
    </Flex>
  </Modal>;
}

function TagParentPicker({scope, node, selected, revision, disabled, onPick}: {
  scope: WorkspaceScope; node: ResourceTagNode; selected?: string | null; revision: string; disabled: boolean;
  onPick: (parent: { id: string | null; label: string }) => void;
}) {
  const [term, setTerm] = useState('');
  const read = useCallback((current: number, signal: AbortSignal) => searchTagTree(scope, term, current, {signal}), [scope, term]);
  const data = useTagPages(read, revision);
  const candidates = data.records.filter(candidate => !isTagDescendant(candidate, node));
  return <Flex vertical gap={8}>
    <Input.Search aria-label="搜索目标父标签" placeholder="搜索目标父标签" maxLength={100} allowClear
                  disabled={disabled}
                  onSearch={value => setTerm(value.trim())}/>
    <Radio.Group aria-label="目标父级" value={selected ?? (selected === null ? '' : undefined)} disabled={disabled}>
      <Flex vertical gap={6} className="workspace-tag-options">
        <Radio value="" onChange={() => onPick({id: null, label: '根层'})}>根层</Radio>
        {candidates.map(candidate => <Radio key={candidate.id} value={candidate.id}
                                            onChange={() => onPick({
                                              id: candidate.id,
                                              label: `${tagPath(candidate)} / ${candidate.name}`
                                            })}>
          {tagPath(candidate)} / {candidate.name}
        </Radio>)}
      </Flex>
    </Radio.Group>
    {data.loading && <span role="status">正在读取目标父级…</span>}
    {!!data.failure &&
      <Alert type="error" title={tagReadError(data.failure)} action={<Button onClick={data.retry}>重试</Button>}/>}
    {data.hasMore && !data.loading && !data.failure &&
      <Button onClick={data.more} disabled={disabled}>加载更多父标签</Button>}
  </Flex>;
}
