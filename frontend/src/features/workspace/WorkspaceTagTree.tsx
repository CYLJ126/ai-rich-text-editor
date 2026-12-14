import React, {useCallback, useEffect, useRef, useState} from 'react';
import {Alert, Button, Checkbox, Dropdown, Empty, Flex, type MenuProps, Tooltip} from 'antd';
import {
  DownOutlined,
  HolderOutlined,
  InboxOutlined,
  MoreOutlined,
  RightOutlined,
  UndoOutlined
} from '@ant-design/icons';
import {MyTagTreeRow} from '@/components/MyTagTree';
import AddIcon from '@/icons/AddIcon';
import TagIcon from '@/icons/TagIcon';
import {AiApiError} from '@/services/arte-ai/request';
import {listTagChildren, type ResourceTagNode, type TagPlacement} from '@/services/platform/resourceTags';
import type {WorkspaceScope} from '@/services/platform/workspaceTypes';
import {getColorByIndex} from '@/utils/colorUtil';
import {useTagPages} from './useTagPages';

export function tagUnavailable(failure: unknown) {
  return failure instanceof AiApiError && (failure.code === 'PLATFORM_CAPABILITY_NOT_ENABLED'
    || (failure.httpStatus === 404 && failure.code !== 'PLATFORM_NOT_FOUND'));
}

export function tagReadError(failure: unknown) {
  if (failure instanceof AiApiError) {
    if (failure.httpStatus === 401) return '请重新登录后查看标签。';
    if (failure.httpStatus === 403 || failure.code === 'PLATFORM_NOT_FOUND') return '当前无法访问这些标签。';
    if (tagUnavailable(failure)) return '此环境尚未启用公共标签。';
  }
  return '标签加载失败，请重试。';
}

export function tagPath(node: ResourceTagNode) {
  return node.path.map(item => item.name).join(' / ') || '根层';
}

export function isTagDescendant(candidate: ResourceTagNode, source: ResourceTagNode) {
  return candidate.id === source.id || candidate.path.some(ancestor => ancestor.id === source.id);
}

function relativePlacement(sibling: ResourceTagNode, placement: 'BEFORE' | 'AFTER'): TagPlacement {
  return {placement, targetParentId: sibling.parentId, siblingId: sibling.id, expectedSiblingVersion: sibling.version};
}

export type WorkspaceTagChange = { previous?: ResourceTagNode; node: ResourceTagNode; sequence: number };

export function applyTagChanges(records: readonly ResourceTagNode[], changes: readonly WorkspaceTagChange[],
                                matches: (node: ResourceTagNode) => boolean, snapshot = 0) {
  const visible = new Map(records.map(node => [node.id, node]));
  for (const {node, previous, sequence} of changes) {
    if (sequence <= snapshot) continue;
    for (const update of node.branchChanges ?? []) {
      const current = visible.get(update.id);
      if (current && update.version >= current.version) visible.set(update.id, {...current, ...update});
    }
    const current = visible.get(node.id);
    if (current && node.version < current.version) continue;
    if (matches(node)) visible.set(node.id, node);
    else visible.delete(node.id);
    if (previous?.parentId === node.parentId && previous?.state === node.state && previous?.name === node.name) continue;
    for (const [id, child] of visible) {
      const index = child.path.findIndex(parent => parent.id === node.id);
      if (index >= 0) visible.set(id, {
        ...child, path: [...node.path,
          {id: node.id, state: node.state, name: node.name}, ...child.path.slice(index + 1)]
      });
    }
  }
  return [...visible.values()];
}

function tagOrder(a: ResourceTagNode, b: ResourceTagNode) {
  return a.rank - b.rank || (a.id < b.id ? -1 : Number(a.id > b.id));
}

type DropPosition = 'BEFORE' | 'AFTER' | 'LAST';

function dropPosition(event: React.DragEvent<HTMLDivElement>): DropPosition {
  const {top, height} = event.currentTarget.getBoundingClientRect();
  const offset = event.clientY - top;
  if (height && offset < height / 4) return 'BEFORE';
  if (height && offset > height * 3 / 4) return 'AFTER';
  return 'LAST';
}

type BranchProps = {
  scope: WorkspaceScope;
  revision: string;
  expandMode: 'manual' | 'all' | 'top' | 'bound';
  binding?: TagBindingControls;
  expanded: ReadonlyMap<string, boolean>;
  selected?: ResourceTagNode;
  revealId?: string;
  manage: boolean;
  disabled: boolean;
  changes: readonly WorkspaceTagChange[];
  archived: readonly ResourceTagNode[];
  showArchived: boolean;
  onToggle: (id: string, open: boolean) => void;
  onSelect: (node: ResourceTagNode) => void;
  onMove: (node: ResourceTagNode, placement: TagPlacement) => void;
  onFindAdjacent: (node: ResourceTagNode, direction: 'BEFORE' | 'AFTER', nextPage?: number) => void;
  onEdit: (action: 'create' | 'rename' | 'move', node: ResourceTagNode) => void;
  onArchiveChange: (node: ResourceTagNode) => void;
  onReady: (available: boolean) => void;
  onExpandedChange: (expanded: boolean) => void;
  emptyAction: React.ReactNode;
};

export type TagBindingControls = {
  selected: ReadonlySet<string>;
  paths: readonly ResourceTagNode[];
  disabled: boolean;
  checkboxDisabled?: boolean;
  onToggle: (node: ResourceTagNode, checked: boolean) => void;
};

export function TagBindingCheckbox({binding, node, className}: {
  binding: TagBindingControls; node: ResourceTagNode; className: string;
}) {
  const checked = binding.selected.has(node.id);
  return <Checkbox checked={checked}
                   disabled={binding.disabled || binding.checkboxDisabled || (!checked && node.state === 'ARCHIVED')}
                   styles={{root: {minWidth: 0, alignItems: 'center', gap: 6}, label: {minWidth: 0, paddingInline: 8}}}
                   classNames={{label: className}}
                   onChange={event => binding.onToggle(node, event.target.checked)}>{node.name}</Checkbox>;
}

const ACTION_ICON_SIZE = 20;

export function WorkspaceTagTitle({node, index, renderName, disabled, onAdd, onArchiveChange, children}: {
  node: ResourceTagNode;
  index: number;
  renderName: (className: string) => React.ReactNode;
  disabled: boolean;
  onAdd?: () => void;
  onArchiveChange?: () => void;
  children?: React.ReactNode;
}) {
  const archived = node.state === 'ARCHIVED';
  const action = archived ? '恢复' : '归档';
  const color = archived ? 'var(--ant-color-text-tertiary, #8c8c8c)' : getColorByIndex(index);
  const archiveBlocked = !archived && node.hasChildren;
  const actionColor = archived ? 'var(--ant-color-text-disabled, rgba(0, 0, 0, 0.25))' : 'inherit';
  const actionStyle = disabled ? undefined : {color: actionColor};
  const ArchiveIcon = archived ? UndoOutlined : InboxOutlined;
  return <MyTagTreeRow name={node.name} chip color={color} level={node.path.length}
                       icon={<TagIcon width={18} height={18} color={color}/>} renderName={renderName}
                       addAction={onAdd &&
                         <Tooltip title={archived ? '恢复后可添加子标签' : '添加子标签'}><span><Button size="small"
                                                                                                       type="text"
                                                                                                       icon={<AddIcon
                                                                                                         width={ACTION_ICON_SIZE}
                                                                                                         height={ACTION_ICON_SIZE}
                                                                                                         color="currentColor"
                                                                                                         onClick={undefined}/>}
                                                                                                       aria-label={`添加 ${node.name} 的子标签`}
                                                                                                       disabled={disabled || archived}
                                                                                                       onClick={onAdd}
                                                                                                       style={actionStyle}/></span></Tooltip>}
                       extraActions={onArchiveChange && <>
                         <Tooltip title={archiveBlocked ? '请先移动或归档活跃子标签' : `${action}标签`}><span><Button
                           size="small" type="text"
                           icon={<ArchiveIcon style={{fontSize: ACTION_ICON_SIZE}}/>}
                           aria-label={`${action} ${node.name}`}
                           disabled={disabled || archiveBlocked} onClick={onArchiveChange} style={actionStyle}/></span></Tooltip>
                         {children}
                       </>}/>;
}

export default function WorkspaceTagTree(props: BranchProps) {
  const dragged = useRef<ResourceTagNode | null>(null);
  const [landing, setLanding] = useState<{ id: string | null; position: DropPosition }>();

  function stopDrag() {
    dragged.current = null;
    setLanding(undefined);
  }

  function placement(id: string | null, position: DropPosition) {
    setLanding(value => value?.id === id && value.position === position ? value : {id, position});
  }

  const drag = {
    dragged, landing, setLanding: placement, stopDrag, clearLanding: () => setLanding(undefined),
    start: (event: React.DragEvent, node: ResourceTagNode) => {
      if (!props.manage || props.disabled) {
        event.preventDefault();
        return;
      }
      event.dataTransfer.effectAllowed = 'move';
      event.dataTransfer.setData('text/plain', node.id);
      dragged.current = node;
      props.onSelect(node);
    },
  };

  const boundPaths = new Map<string | null, Set<string>>();
  for (const node of props.binding?.paths ?? []) {
    let parentId: string | null = null;
    for (const id of [...node.path.map(item => item.id), node.id]) {
      const children = boundPaths.get(parentId) ?? new Set<string>();
      children.add(id);
      boundPaths.set(parentId, children);
      parentId = id;
    }
  }
  return <Flex vertical gap={8} className={props.binding ? 'flex-1' : undefined} onDragEnd={stopDrag}>
    {props.manage && <fieldset className="workspace-tag-root-drop" aria-label="根层落点"
                               data-drop={landing?.id === null ? 'LAST' : undefined}
                               onDragOver={event => {
                                 if (!props.disabled && dragged.current) {
                                   event.preventDefault();
                                   event.dataTransfer.dropEffect = 'move';
                                   placement(null, 'LAST');
                                 }
                               }}
                               onDragLeave={() => setLanding(value => value?.id === null ? undefined : value)}
                               onDrop={event => {
                                 if (props.disabled || !dragged.current) return;
                                 event.preventDefault();
                                 props.onMove(dragged.current, {placement: 'LAST', targetParentId: null});
                                 stopDrag();
                               }}>拖到此处移至根层末尾</fieldset>}
    <TagBranch {...props} drag={drag} parentId={null} boundPaths={boundPaths}/>
  </Flex>;
}

type DragContext = {
  dragged: React.RefObject<ResourceTagNode | null>;
  landing?: { id: string | null; position: DropPosition };
  setLanding: (id: string | null, position: DropPosition) => void;
  clearLanding: () => void;
  start: (event: React.DragEvent, node: ResourceTagNode) => void;
  stopDrag: () => void;
};

function TagBranch({parentId, parentArchived = false, drag, boundPaths, ...props}: BranchProps & {
  parentId: string | null; parentArchived?: boolean; drag: DragContext;
  boundPaths: ReadonlyMap<string | null, Set<string>>;
}) {
  const {
    scope,
    revision,
    selected,
    revealId,
    expandMode,
    expanded,
    manage,
    disabled,
    changes,
    archived,
    showArchived,
    binding,
    onSelect,
    onToggle,
    onMove,
    onFindAdjacent,
    onEdit,
    onArchiveChange,
    onReady,
    onExpandedChange
  } = props;
  const read = useCallback((current: number, signal: AbortSignal) => listTagChildren(scope, parentId, current, {signal}), [scope, parentId]);
  const path = revealId && selected ? [...selected.path.map(item => item.id), selected.id] : [];
  const parentIndex = parentId === null ? -1 : path.indexOf(parentId);
  const target = parentId === null || parentIndex >= 0 ? path[parentIndex + 1] : undefined;
  const branchTarget = changes.findLast(({node}) => node.id === target)?.node.parentId === parentId
  || archived.some(node => node.id === target && node.parentId === parentId) ? undefined : target;
  const reveal = new Set(boundPaths.get(parentId));
  if (branchTarget) reveal.add(branchTarget);
  const data = useTagPages(read, revision, {
    revealMany: reveal,
    loadAll: expandMode === 'all' || (expandMode === 'top' && parentId === null), enabled: !parentArchived,
    mutationSequence: changes.at(-1)?.sequence
  });
  const active = parentArchived ? [] : applyTagChanges(data.records, changes,
    node => node.state === 'ACTIVE' && node.parentId === parentId, data.snapshot).sort(tagOrder);
  const records = showArchived ? [...active, ...archived.filter(node => node.parentId === parentId)].sort(tagOrder) : active;
  const loading = !parentArchived && data.loading;
  const failure = !parentArchived && data.failure;
  const changedOrder = changes.some(({node, previous, sequence}) => sequence > data.snapshot
    && (node.parentId === parentId || previous?.parentId === parentId)
    && (node.state !== previous?.state || node.parentId !== previous?.parentId || node.rank !== previous?.rank));
  const selectedRow = useRef<HTMLDivElement>(null);
  const visibleTarget = !!revealId && records.some(tag => tag.id === revealId);
  const rootAvailable = active.length > 0 || !failure;
  const archivedParents = showArchived ? new Set(archived.map(node => node.parentId)) : undefined;
  const canExpand = (tag: ResourceTagNode) => tag.hasChildren || !!archivedParents?.has(tag.id);
  const expandByDefault = expandMode === 'all' || (expandMode === 'top' && parentId === null);
  const isOpen = (tag: ResourceTagNode) => expanded.get(tag.id) ?? (expandByDefault || (expandMode === 'bound' && boundPaths.has(tag.id)));
  const rootExpanded = parentId === null && records.some(tag => canExpand(tag) && isOpen(tag));
  useEffect(() => {
    if (parentId === null && !loading) onReady(rootAvailable);
  }, [parentId, loading, rootAvailable, onReady]);
  useEffect(() => {
    if (parentId === null) onExpandedChange(rootExpanded);
  }, [parentId, rootExpanded, onExpandedChange]);
  useEffect(() => {
    if (visibleTarget) {
      selectedRow.current?.querySelector<HTMLElement>(binding ? 'input' : '.workspace-tag-name')?.focus({preventScroll: true});
      selectedRow.current?.scrollIntoView?.({block: 'nearest'});
    }
  }, [visibleTarget, revealId, revision, !!binding]);

  if (failure && !records.length) return <Alert type="error" title={tagReadError(failure)}
                                                action={<Button onClick={data.retry}>重试</Button>}/>;
  if (!records.length && !loading && (parentArchived || !data.hasMore)) {
    if (parentId !== null) return <span>暂无子标签</span>;
    const empty = <Empty image={Empty.PRESENTED_IMAGE_SIMPLE}
                         description="工作空间暂无可用标签">{props.emptyAction}</Empty>;
    return binding ? <div className="workspace-tag-empty flex flex-1 items-center justify-center">{empty}</div> : empty;
  }

  const activePositions = new Map(active.map((tag, index) => [tag.id, index]));
  return <ul className={parentId === null ? 'workspace-tag-branch' : 'workspace-tag-branch workspace-tag-children'}
             aria-label={parentId === null ? '工作空间标签树' : undefined}>
    {records.map(tag => {
      const isArchived = tag.state === 'ARCHIVED';
      const index = activePositions.get(tag.id) ?? -1;
      const open = isOpen(tag);
      const next = active[index + 1];
      const previous = active[index - 1];
      const needsRebase = changedOrder && data.hasMore;
      const hasChildren = canExpand(tag);
      const menu: MenuProps['items'] = [
        {key: 'create', label: '创建子标签', onClick: () => onEdit('create', tag)},
        {key: 'rename', label: '改名', onClick: () => onEdit('rename', tag)},
        {
          key: 'up', label: '上移', disabled: !previous && !needsRebase, onClick: () => {
            if (needsRebase) onFindAdjacent(tag, 'BEFORE');
            else if (previous) onMove(tag, relativePlacement(previous, 'BEFORE'));
          }
        },
        {
          key: 'down', label: '下移', disabled: !next && !data.hasMore, onClick: () => {
            if (needsRebase) onFindAdjacent(tag, 'AFTER');
            else if (next) onMove(tag, relativePlacement(next, 'AFTER'));
            else if (data.hasMore) onFindAdjacent(tag, 'AFTER', data.nextPage);
          }
        },
        {key: 'move', label: '移动到…', onClick: () => onEdit('move', tag)},
      ];
      return <li key={tag.id}>
        <div className="workspace-tag-row" data-selected={selected?.id === tag.id} data-archived={isArchived}
             ref={revealId === tag.id ? selectedRow : undefined}
             data-drop={drag.landing?.id === tag.id ? drag.landing.position : undefined}
             onDragLeave={event => {
               if (drag.landing?.id === tag.id && (!event.relatedTarget || !event.currentTarget.contains(event.relatedTarget as Node))) {
                 drag.clearLanding();
               }
             }}
             onDragOver={event => {
               const source = drag.dragged.current;
               if (!source || disabled || !manage || isArchived || isTagDescendant(tag, source)) return;
               event.preventDefault();
               event.dataTransfer.dropEffect = 'move';
               drag.setLanding(tag.id, dropPosition(event));
             }}
             onDrop={event => {
               const source = drag.dragged.current;
               if (!source || disabled || !manage || isArchived || isTagDescendant(tag, source)) return;
               event.preventDefault();
               const position = dropPosition(event);
               onMove(source, position === 'LAST' ? {
                 placement: position,
                 targetParentId: tag.id
               } : relativePlacement(tag, position));
               drag.stopDrag();
             }}>
          {manage && <span className="workspace-tag-grip" aria-hidden="true" draggable={!disabled && !isArchived}
                           onDragStart={isArchived ? undefined : event => drag.start(event, tag)}>{!isArchived &&
            <HolderOutlined/>}</span>}
          {hasChildren ? <Button size="small" type="text" aria-label={`${open ? '收起' : '展开'} ${tag.name}`}
                                 aria-expanded={open} icon={open ? <DownOutlined/> : <RightOutlined/>}
                                 onClick={() => onToggle(tag.id, !open)}/>
            : <span className="workspace-tag-spacer"/>}
          <WorkspaceTagTitle node={tag} index={Math.max(0, index)} disabled={disabled}
                             onAdd={manage ? () => onEdit('create', tag) : undefined}
                             onArchiveChange={manage ? () => onArchiveChange(tag) : undefined}
                             renderName={className => binding ?
                               <TagBindingCheckbox binding={binding} node={tag} className={className}/>
                               : <button type="button" className={`${className} workspace-tag-name`}
                                         aria-pressed={selected?.id === tag.id}
                                         onClick={() => onSelect(tag)}>{tag.name}</button>}>
            {manage && !isArchived && <Dropdown menu={{items: menu}} trigger={['click']} disabled={disabled} autoFocus>
              <Button size="small" type="text" icon={<MoreOutlined/>} aria-haspopup="menu"
                      aria-label={`${tag.name} 的操作`}
                      disabled={disabled} onKeyDown={event => {
                if (event.key === 'ArrowDown' || event.key === 'Enter' || event.key === ' ') {
                  event.preventDefault();
                  event.currentTarget.click();
                }
              }}/>
            </Dropdown>}
          </WorkspaceTagTitle>
        </div>
        {open && hasChildren &&
          <TagBranch {...props} drag={drag} boundPaths={boundPaths} parentId={tag.id} parentArchived={isArchived}/>}
      </li>;
    })}
    {loading && <li role="status">正在读取标签…</li>}
    {!!failure &&
      <li><Alert type="error" title={tagReadError(failure)} action={<Button onClick={data.retry}>重试</Button>}/></li>}
    {!parentArchived && data.hasMore && !loading && !failure && <li><Button size="small"
                                                                            onClick={changedOrder ? data.rebaseMore : data.more}>加载更多{parentId ? '子标签' : '根标签'}</Button>
    </li>}
  </ul>;
}
