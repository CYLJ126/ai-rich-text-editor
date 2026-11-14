import {type Folder, getFolder, getPosition} from '@/services/arte-article/organization';
import type {ArticleTarget} from '@/services/arte-article/writing';

export async function getVisibleFolderPath(target: ArticleTarget, signal: AbortSignal): Promise<Folder[]> {
  const {folderId} = await getPosition(target, signal);
  const ancestors: Folder[] = [];
  const visited = new Set<string>();
  let id = folderId;
  while (id) {
    if (visited.has(id)) throw new Error('Invalid folder path');
    visited.add(id);
    const folder = await getFolder(target.scope, id, signal);
    ancestors.unshift(folder);
    id = folder.parentId;
  }
  return ancestors;
}
