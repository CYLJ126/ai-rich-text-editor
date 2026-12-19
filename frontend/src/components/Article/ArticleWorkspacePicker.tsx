import {Alert, Button, Modal, Select} from 'antd';
import {useState} from 'react';
import type {WorkspaceSelection} from '@/components/Workspace';
import {useWorkspaceManagement} from '@/features/workspace/useWorkspace';
import {readWorkspaceSelection, rememberWorkspaceSelection} from '@/features/workspace/workspaceSelection';
import {useDefaultWorkspace} from '@/features/workspace/useDefaultWorkspace';
import {i18nText} from '@/utils/i18n';

const scopeKey = ({scope}: WorkspaceSelection) => JSON.stringify([scope.tenantId, scope.workspaceId]);

export function ArticleWorkspacePicker({userId, workspaces, title, purpose, onSelect, onClose}: {
  userId: string;
  workspaces: WorkspaceSelection[];
  title: string;
  purpose: string;
  onSelect: (workspace: WorkspaceSelection) => void;
  onClose: () => void;
}) {
  const directory = useWorkspaceManagement(userId);
  const available = workspaces.length ? workspaces : directory.records;
  const [selected, setSelected] = useState<string>();
  const preferred = useDefaultWorkspace({userId, available, preference: directory.preference,
    recent: [readWorkspaceSelection(userId, purpose), readWorkspaceSelection(userId, 'recentWorkspace'), directory.preference?.lastScope],
    readOutsideDirectory: !workspaces.length && directory.loaded});
  const options = preferred && !available.some(item => scopeKey(item) === scopeKey(preferred)) ? [...available, preferred] : available;
  const target = selected ? options.find(item => scopeKey(item) === selected)
    : workspaces.length === 1 ? workspaces[0] : preferred;
  return <Modal open title={title} okText="确认选择" cancelText="取消" onCancel={onClose}
                okButtonProps={{disabled: !target}} onOk={() => {
                  if (!target) return;
                  rememberWorkspaceSelection(userId, purpose, target.scope);
                  onSelect(target);
                }}>
    <div className="flex flex-col gap-2">
      <Select aria-label={title} placeholder={title} loading={!workspaces.length && directory.loading}
              showSearch={{optionFilterProp: 'label'}}
              options={options.map(item => ({value: scopeKey(item), label: item.name}))}
              value={target && scopeKey(target)} onChange={setSelected}/>
      {!workspaces.length && directory.nextCursor && <Button loading={directory.loading}
                                                             onClick={() => void directory.loadMore()}>{i18nText('app.article.article.articlehome.management.loadMore')}</Button>}
      {!workspaces.length && directory.error != null && <Alert type="warning"
                                                               title={i18nText('app.article.article.articlehome.management.workspaceFailed')}
                                                               action={<Button size="small"
                                                                               onClick={() => void directory.load()}>
                                                                 {i18nText('app.article.article.articlehome.retry')}
                                                               </Button>}/>}
    </div>
  </Modal>;
}
