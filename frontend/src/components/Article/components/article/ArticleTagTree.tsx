import {Button, Checkbox} from 'antd';
import {useCallback, useState} from 'react';
import {listTagChildren, type ResourceTagNode, searchTagTree} from '@/services/platform/resourceTags';
import type {ArticleScope} from '@/services/arte-article/contract';
import {useTagPages} from '@/features/workspace/useTagPages';

export function ArticleTagResults({scope, term, revision, includeArchived, empty, renderTag}: {
  scope: ArticleScope;
  term: string;
  revision: string;
  includeArchived?: boolean;
  empty: string;
  renderTag: (tag: ResourceTagNode) => React.ReactNode;
}) {
  const read = useCallback((page: number, signal: AbortSignal) => searchTagTree(scope, term, page, {signal}, includeArchived),
    [scope, term, includeArchived]);
  const data = useTagPages(read, revision);
  return <div className="flex flex-col gap-1">
    {data.records.map(tag => <div key={tag.id}>{renderTag(tag)}</div>)}
    <TagPageStatus data={data} empty={empty}/>
  </div>;
}

function TagPageStatus({data, empty}: { data: ReturnType<typeof useTagPages>; empty: string }) {
  if (data.failure) return <div role="alert">标签加载失败。<Button size="small" onClick={data.retry}>重试</Button></div>;
  if (data.loading) return <div role="status">正在加载标签…</div>;
  if (!data.records.length) return <div className="text-sm text-[var(--ant-color-text-secondary)]">{empty}</div>;
  return data.hasMore ? <Button size="small" onClick={data.more}>加载更多</Button> : null;
}

interface ArticleTagTreeProps {
  scope: ArticleScope;
  selected: ReadonlySet<string>;
  paths: ResourceTagNode[];
  revision: string;
  disabled: boolean;
  onToggle: (tag: ResourceTagNode, checked: boolean) => void;
  onEmpty?: React.ReactNode;
  openBranches?: Readonly<Record<string, boolean>>;
  onExpand?: (id: string, expanded: boolean) => void;
}

/** 文章标签使用稳定选中项，父子节点各自勾选。 */
export function ArticleTagTree(props: ArticleTagTreeProps) {
  const [localBranches, setLocalBranches] = useState<Record<string, boolean>>({});
  const {
    paths, openBranches = localBranches,
    onExpand = (id: string, expanded: boolean) => setLocalBranches(value => ({...value, [id]: expanded})), ...tree
  } = props;
  const reveal = new Map<string | null, Set<string>>();
  for (const tag of paths) {
    let parent: string | null = null;
    for (const id of [...tag.path.map(item => item.id), tag.id]) {
      if (!reveal.has(parent)) reveal.set(parent, new Set());
      reveal.get(parent)?.add(id);
      parent = id;
    }
  }
  return <TagBranch {...tree} reveal={reveal} parentId={null} openBranches={openBranches} onExpand={onExpand}/>;
}

function TagBranch({parentId, reveal, scope, revision, selected, disabled, onToggle, onEmpty, openBranches, onExpand}:
                     Omit<ArticleTagTreeProps, 'paths' | 'openBranches' | 'onExpand'> & {
                     parentId: string | null;
                     reveal: ReadonlyMap<string | null, ReadonlySet<string>>;
                     openBranches: Readonly<Record<string, boolean>>;
                     onExpand: (id: string, expanded: boolean) => void;
                   }) {
  const read = useCallback((page: number, signal: AbortSignal) => listTagChildren(scope, parentId, page, {signal}),
    [scope, parentId]);
  const data = useTagPages(read, revision, {revealMany: reveal.get(parentId)});
  return <div className={parentId ? 'ml-3 border-l border-[var(--ant-color-border-secondary)] pl-2' : ''}>
    {data.records.map(tag => {
      const expanded = openBranches[tag.id] ?? reveal.has(tag.id);
      return <div key={tag.id}>
        <div className="flex min-w-0 items-start gap-1">
          {tag.hasChildren ? <Button type="text" size="small" aria-expanded={expanded}
                                     aria-label={`${expanded ? '收起' : '展开'} ${tag.name}`}
                                     onClick={() => onExpand(tag.id, !expanded)}>{expanded ? '▾' : '▸'}</Button>
            : <span className="w-6 shrink-0"/>}
          <Checkbox checked={selected.has(tag.id)} disabled={disabled}
                    onChange={event => onToggle(tag, event.target.checked)}>{tag.name}</Checkbox>
        </div>
        {expanded && tag.hasChildren && <TagBranch parentId={tag.id} reveal={reveal} scope={scope} revision={revision}
                                                   selected={selected} disabled={disabled} onToggle={onToggle}
                                                   openBranches={openBranches} onExpand={onExpand}/>}
      </div>;
    })}
    <TagPageStatus data={data} empty={parentId ? '暂无子标签' : '工作空间暂无可用标签'}/>
    {!parentId && !data.loading && !data.failure && data.total === 0 && onEmpty}
  </div>;
}
