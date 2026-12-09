import {Modal} from 'antd';
import {type DragEvent, useRef, useState} from 'react';
import {sameScope} from '@/features/ai/storage';
import type {ArticleScope} from '@/services/arte-article/contract';
import {type Folder, getJoinPreview, getPosition, type Position, resource} from '@/services/arte-article/organization';
import type {ArticleSummary, ArticleTarget} from '@/services/arte-article/writing';
import {errorText} from '../../ArticleDiscussionPanel';
import {describeRecipient} from '../../ArticleSharingPanel';
import {useArticleOrganizationCommand} from '../../useArticleOrganizationCommand';
import type {CatalogChange} from './ArticleCatalogActions';

export type CatalogDragItem = { kind: 'root'; scope: ArticleScope }
  | { kind: 'folder'; folder: Folder; ancestors: string[] }
  | { kind: 'article'; article: ArticleSummary; parentId: string | null };

type Source = Exclude<CatalogDragItem, { kind: 'root' }>;
type Side = 'BEFORE' | 'AFTER' | 'INSIDE';
type Destination = { scope: ArticleScope; parentId: string | null; side: Side; anchorId?: string };

const scopeOf = (row: CatalogDragItem) => row.kind === 'root' ? row.scope
  : row.kind === 'folder' ? row.folder.scope : row.article.scope;
const idOf = (row: CatalogDragItem) => row.kind === 'root' ? null
  : row.kind === 'folder' ? row.folder.id : row.article.articleId;
const rowKey = (row: CatalogDragItem) => JSON.stringify([row.kind, scopeOf(row), idOf(row)]);

function destination(source: Source, row: CatalogDragItem, fraction: number): Destination | undefined {
  const scope = scopeOf(row);
  if (!sameScope(scopeOf(source), scope) || idOf(source) === idOf(row)) return;
  if (row.kind === 'root') return {scope, parentId: null, side: 'INSIDE'};
  if (row.kind === 'article') {
    if (source.kind === 'article') {
      return {
        scope,
        parentId: row.parentId,
        side: fraction < 0.5 ? 'BEFORE' : 'AFTER',
        anchorId: row.article.articleId
      };
    }
    return;
  }
  if (source.kind === 'folder' && row.ancestors.includes(source.folder.id)) return;
  if (source.kind === 'article' || (fraction >= 0.25 && fraction <= 0.75)) {
    return {scope, parentId: row.folder.id, side: 'INSIDE'};
  }
  return {
    scope, parentId: row.ancestors.at(-1) ?? null, side: fraction < 0.25 ? 'BEFORE' : 'AFTER',
    anchorId: row.folder.id
  };
}

export function useArticleCatalogDrag({
                                        canChangeArticle,
                                        currentArticleVersion,
                                        onChanged,
                                        onArticleReordered,
                                        onOpenFolder
                                      }: {
  canChangeArticle?: (target: ArticleTarget) => boolean;
  currentArticleVersion?: (target: ArticleTarget) => number | undefined;
  onChanged: (change?: CatalogChange) => void;
  onArticleReordered: (target: ArticleTarget, destination: Destination) => void;
  onOpenFolder: (scope: ArticleScope, folderId: string | null) => void;
}) {
  const source = useRef<Source>(null);
  const preparing = useRef(false);
  const [highlight, setHighlight] = useState<{ key: string; side: Side }>();
  const command = useArticleOrganizationCommand();
  const [modal, holder] = Modal.useModal();

  function clear() {
    source.current = null;
    setHighlight(undefined);
  }

  async function place(item: Source, destination: Destination) {
    const {scope, parentId, ...point} = destination;
    const placement = {scope, ...point};
    const done = (change?: CatalogChange) => {
      onOpenFolder(scope, parentId);
      onChanged(change);
    };
    const refresh = async () => onChanged();
    if (item.kind === 'folder') {
      const {id, version} = item.folder;
      const sourceParent = item.ancestors.at(-1) ?? null;
      command.run(sourceParent === parentId ? 'folders/reorder' : 'folders/move',
        {scope, id, expectedVersion: version, parentId, placement}, () => done(), refresh);
      return;
    }

    const target = {scope: item.article.scope, articleId: item.article.articleId};
    const moving = item.parentId !== parentId;
    const editorReady = () => !moving || canChangeArticle?.(target) !== false;
    if (!editorReady()) {
      command.setError('请先处理当前文章的修改或退出私有草稿，再移动文章。');
      return;
    }
    preparing.current = true;
    command.setError('');
    try {
      const position = await getPosition(target);
      if (position.folderId !== item.parentId) throw new Error('文章位置已变化，请刷新目录后重试。');
      let sharingConfirmation: string | undefined;
      if (moving && parentId) {
        const impact = await getJoinPreview(resource(scope, 'article-folder', parentId));
        if (impact.recipients.length && !await modal.confirm({
          title: '确认目标目录的共享范围',
          content: impact.recipients.map(describeRecipient).join('、'),
          okText: '继续移动',
        })) return;
        sharingConfirmation = impact.confirmation;
      }
      if (!editorReady()) throw new Error('当前文章有未处理的修改，请处理后重试。');
      const articleVersion = currentArticleVersion?.(target) ?? item.article.articleVersion;
      command.run<Position>(moving ? 'articles/move' : 'articles/reorder', {
        target, expectedArticleVersion: articleVersion, expectedPositionVersion: position.version,
        folderId: parentId, placement, sharingConfirmation,
      }, result => {
        if (moving) {
          done(result.version !== position.version ? {kind: 'move', target, previous: articleVersion} : undefined);
        } else {
          onOpenFolder(scope, parentId);
          onArticleReordered(target, destination);
        }
      }, refresh);
    } catch (failure) {
      command.setError(errorText(failure));
      onChanged();
    } finally {
      preparing.current = false;
    }
  }

  function rowProps(row: CatalogDragItem, {drag = false, inside = false, beside = false, empty = false}: {
    drag?: boolean; inside?: boolean; beside?: boolean; empty?: boolean;
  }) {
    const key = rowKey(row);
    const canStart = () => !preparing.current && !command.busy && !command.pending;

    function placement(event: DragEvent<HTMLElement>) {
      const item = source.current;
      if (!item || !canStart()) return;
      const bounds = event.currentTarget.getBoundingClientRect();
      const fraction = !empty && bounds.height ? (event.clientY - bounds.top) / bounds.height : 0.5;
      const drop = destination(item, row, fraction);
      return drop && (drop.side === 'INSIDE' ? inside : beside) ? drop : undefined;
    }

    return {
      draggable: drag && !empty && row.kind !== 'root',
      'data-drop-side': highlight?.key === key ? highlight.side : undefined,
      onDragStart: (event: DragEvent<HTMLElement>) => {
        if (!drag || empty || row.kind === 'root' || !canStart()) {
          event.preventDefault();
          return;
        }
        source.current = row;
        command.setError('');
        event.dataTransfer.effectAllowed = 'move';
        event.dataTransfer.setData('application/x-arte-article-catalog', 'move');
      },
      onDragEnd: clear,
      onDragOver: (event: DragEvent<HTMLElement>) => {
        if (!source.current) return;
        const drop = placement(event);
        if (!drop) {
          event.dataTransfer.dropEffect = 'none';
          setHighlight(undefined);
          return;
        }
        event.preventDefault();
        event.dataTransfer.dropEffect = 'move';
        setHighlight(current => current?.key === key && current.side === drop.side ? current : {key, side: drop.side});
      },
      onDragLeave: (event: DragEvent<HTMLElement>) => {
        if (event.relatedTarget instanceof Node && event.currentTarget.contains(event.relatedTarget)) return;
        setHighlight(current => current?.key === key ? undefined : current);
      },
      onDrop: (event: DragEvent<HTMLElement>) => {
        const item = source.current;
        if (!item) return;
        event.preventDefault();
        const drop = placement(event);
        clear();
        if (drop) void place(item, drop);
      },
    };
  }

  return {rowProps, holder, error: command.error, pending: command.pending, retry: command.retry};
}
