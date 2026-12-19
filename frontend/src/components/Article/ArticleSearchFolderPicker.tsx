import {useQuery} from '@tanstack/react-query';
import {Button, Modal, Select} from 'antd';
import {useState} from 'react';
import type {WorkspaceSelection} from '@/components/Workspace';
import {useWorkspaceDirectory} from '@/features/workspace/useWorkspace';
import {readWorkspaceSelection, rememberWorkspaceSelection} from '@/features/workspace/workspaceSelection';
import {useDefaultWorkspace} from '@/features/workspace/useDefaultWorkspace';
import {type Folder, listFolders} from '@/services/arte-article/organization';
import {i18nText} from '@/utils/i18n';

const label = (name: string) => i18nText(`app.article.article.articlehome.${name}`);
const scopeKey = ({scope}: WorkspaceSelection) => JSON.stringify([scope.tenantId, scope.workspaceId]);

export interface ArticleSearchFolder {
  folder: Folder;
  path: string;
}

export default function ArticleSearchFolderPicker({userId, workspaces, onSelect, onClose}: {
  userId: string;
  workspaces: WorkspaceSelection[];
  onSelect: (folder: ArticleSearchFolder) => void;
  onClose: () => void;
}) {
  const directory = useWorkspaceDirectory(userId);
  const purpose = 'article-search-folder-scope';
  const currentWorkspace = directory.current;
  const available = workspaces.length ? workspaces : currentWorkspace && !directory.records.some(item => scopeKey(item) === scopeKey(currentWorkspace))
    ? [...directory.records, currentWorkspace] : directory.records;
  const [workspaceKey, setWorkspaceKey] = useState<string>();
  const preferred = useDefaultWorkspace({userId, available, preference: directory.preference,
    recent: [readWorkspaceSelection(userId, purpose), currentWorkspace?.scope, directory.preference?.lastScope],
    readOutsideDirectory: !workspaces.length && directory.loaded});
  const options = preferred && !available.some(item => scopeKey(item) === scopeKey(preferred)) ? [...available, preferred] : available;
  const workspace = workspaceKey ? options.find(item => scopeKey(item) === workspaceKey)
    : workspaces.length === 1 ? workspaces[0] : preferred;
  const scope = workspace?.scope;
  const [parents, setParents] = useState<Folder[]>([]);
  const [page, setPage] = useState(1);
  const current = parents.at(-1);
  const folders = useQuery({
    queryKey: ['article-search-folders', userId, scope, current?.id, page],
    queryFn: scope ? ({signal}) => listFolders(scope, current?.id ?? null, page, signal) : undefined,
    enabled: !!scope,
    retry: false,
    gcTime: 0,
  });

  return <Modal open title={label('searchInFolder')} onCancel={onClose} footer={null}>
    <div className="flex flex-col gap-3">
      <Select aria-label={label('folderWorkspace')} placeholder={label('folderWorkspace')}
              value={scope ? JSON.stringify([scope.tenantId, scope.workspaceId]) : undefined}
              options={options.map(item => ({value: scopeKey(item), label: item.name}))}
              showSearch={{optionFilterProp: 'label'}} loading={directory.loading}
              onChange={value => {
                const selected = options.find(item => scopeKey(item) === value);
                if (selected) rememberWorkspaceSelection(userId, purpose, selected.scope);
                setWorkspaceKey(value);
                setParents([]);
                setPage(1);
              }}/>
      {!workspaces.length && directory.nextCursor && <Button onClick={() => void directory.loadMore()}>
        {label('moreWorkspaces')}
      </Button>}
      {scope && <>
        <div className="flex flex-wrap gap-2">
          <Button size="small" disabled={!current} onClick={() => {
            setParents(value => value.slice(0, -1));
            setPage(1);
          }}>{label('parentFolder')}</Button>
          <span>{parents.map(folder => folder.name).join(' / ') || label('rootFolder')}</span>
        </div>
        {current && <div className="flex items-center gap-3">
          <Button type="primary" onClick={() => onSelect({
            folder: current, path: [workspace?.name, ...parents.map(folder => folder.name)].join(' / '),
          })}>{label('searchInFolder')}</Button>
          <span>{label('directFolderArticles')}</span>
        </div>}
        {folders.isPending && <span>{label('searchOptionsLoading')}</span>}
        {folders.isError && <Button onClick={() => void folders.refetch()}>{label('folderLoadFailed')}</Button>}
        {folders.data?.folders.length === 0 && <span>{label('noFolders')}</span>}
        <div className="flex max-h-72 flex-col gap-1 overflow-y-auto">
          {folders.data?.folders.map(folder => <Button key={folder.id} type="text" className="justify-start"
                                                       onClick={() => {
                                                         setParents(value => [...value, folder]);
                                                         setPage(1);
                                                       }}>{folder.name}</Button>)}
        </div>
        {(page > 1 || folders.data?.folders.length === 30) && <div className="flex gap-2">
          <Button disabled={page === 1} onClick={() => setPage(page - 1)}>{label('previousFolders')}</Button>
          <Button disabled={folders.data?.folders.length !== 30}
                  onClick={() => setPage(page + 1)}>{label('moreFolders')}</Button>
        </div>}
      </>}
    </div>
  </Modal>;
}
