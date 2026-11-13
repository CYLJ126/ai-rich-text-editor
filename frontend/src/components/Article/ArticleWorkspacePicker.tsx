import {Alert, Button, Modal, Select} from 'antd';
import type {WorkspaceSelection} from '@/components/Workspace';
import {useWorkspaceDirectory} from '@/features/workspace/useWorkspace';
import {i18nText} from '@/utils/i18n';

const scopeKey = ({scope}: WorkspaceSelection) => JSON.stringify([scope.tenantId, scope.workspaceId]);

export function ArticleWorkspacePicker({userId, workspaces, title, onSelect, onClose}: {
  userId: string;
  workspaces: WorkspaceSelection[];
  title: string;
  onSelect: (workspace: WorkspaceSelection) => void;
  onClose: () => void;
}) {
  const directory = useWorkspaceDirectory(userId);
  const available = workspaces.length ? workspaces : directory.records;
  return <Modal open title={title} footer={null} onCancel={onClose}>
    <div className="flex flex-col gap-2">
      <Select aria-label={title} placeholder={title} loading={!workspaces.length && directory.loading}
              showSearch={{optionFilterProp: 'label'}}
              options={available.map(item => ({value: scopeKey(item), label: item.name}))}
              onChange={key => {
                const workspace = available.find(item => scopeKey(item) === key);
                if (workspace) onSelect(workspace);
              }}/>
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
