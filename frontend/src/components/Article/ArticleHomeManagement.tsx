import {skipToken, useQueries, useQuery} from '@tanstack/react-query';
import {Alert, Button, Divider, Drawer, Modal, Popover, Select, Spin} from 'antd';
import {type KeyboardEvent as ReactKeyboardEvent, useEffect, useId, useRef, useState} from 'react';
import type {WorkspaceSelection} from '@/components/Workspace';
import {ArticleInbox} from '@/features/article/governance/ArticleInbox';
import {useWorkspaceDirectory} from '@/features/workspace/useWorkspace';
import {type ArticleTarget, getWritingSession} from '@/services/arte-article/writing';
import {checkWorkspaceAccess} from '@/services/platform/workspace';
import {i18nText} from '@/utils/i18n';
import {ArticleOrganizationPanel} from './ArticleOrganizationPanel';
import {ArticleProjectionPanel} from './ArticleProjectionPanel';
import {ArticleWorkspaceCollaboration} from './ArticleWorkspaceCollaboration';

const panels = ['organization', 'inbox', 'trash', 'projection', 'policy'] as const;
type Panel = typeof panels[number];
type PermissionPanel = 'projection' | 'policy';
const actions = {projection: 'workspace:resource:govern', policy: 'workspace:policy:write'} as const;
const label = (key: string, values?: Record<string, string>) =>
  i18nText(`app.article.article.articlehome.management.${key}`, values);
const scopeKey = ({scope}: WorkspaceSelection) => JSON.stringify([scope.tenantId, scope.workspaceId]);
const isPermissionPanel = (kind: Panel): kind is PermissionPanel => kind === 'projection' || kind === 'policy';

export default function ArticleHomeManagement({userId, workspaces, enabled, onOpen, onRefresh}: {
  userId: string;
  workspaces: WorkspaceSelection[];
  enabled: Record<Panel, boolean>;
  onOpen?: (target: ArticleTarget) => void;
  onRefresh: () => void;
}) {
  const [open, setOpen] = useState(false);
  const [panel, setPanel] = useState<Panel>();
  const [target, setTarget] = useState<WorkspaceSelection>();
  const popupId = useId();
  const trigger = useRef<HTMLButtonElement>(null);
  const popup = useRef<HTMLDivElement>(null);
  const focusPopup = useRef(false);
  useEffect(() => {
    if (!open) return;
    if (focusPopup.current) {
      focusPopup.current = false;
      requestAnimationFrame(() => popup.current?.querySelector('button')?.focus());
    }
    const dismissOnEscape = (event: KeyboardEvent) => {
      if (event.key !== 'Escape') return;
      setOpen(false);
      if (popup.current?.contains(document.activeElement)) trigger.current?.focus();
    };
    document.addEventListener('keydown', dismissOnEscape);
    return () => document.removeEventListener('keydown', dismissOnEscape);
  }, [open]);
  const singleWorkspace = workspaces.length === 1 ? workspaces[0] : undefined;
  const permissionScope = target?.scope ?? singleWorkspace?.scope;
  const [projectionAccess, policyAccess] = useQueries({
    queries: (['projection', 'policy'] as const).map(kind => ({
      queryKey: ['article-management-access', userId, permissionScope, kind],
      enabled: !!permissionScope && enabled[kind] && (open || panel === kind),
      queryFn: permissionScope ? async ({signal}: { signal: AbortSignal }) => {
        const response = await checkWorkspaceAccess(permissionScope, 'workspace', actions[kind], {signal});
        return response.body.data.allowed;
      } : skipToken,
      retry: false,
      gcTime: 0,
    })),
  });
  const access = {projection: projectionAccess, policy: policyAccess};
  const session = useQuery({
    queryKey: ['article-management-session', userId],
    enabled: panel === 'inbox' && !!target,
    queryFn: async ({signal}) => {
      const result = await getWritingSession(signal);
      if (!result.success || !result.data?.subjectId) throw new Error('Missing article subject');
      return result.data.subjectId;
    },
    retry: false,
    gcTime: 0,
  });

  const available = panels.filter(kind => enabled[kind] &&
    (!isPermissionPanel(kind) || !singleWorkspace || access[kind].isError || access[kind].data === true));
  const close = () => {
    if (target && (panel === 'organization' || panel === 'trash')) onRefresh();
    setPanel(undefined);
    setTarget(undefined);
  };
  const launch = (kind: Panel) => {
    setOpen(false);
    setTarget(singleWorkspace);
    setPanel(kind);
  };
  const title = panel && target ? label('panelTitle', {panel: label(panel), workspace: target.name}) : '';
  const openArticle = (articleId: string) => {
    if (!target) return;
    close();
    onOpen?.({scope: target.scope, articleId});
  };
  const chooseWorkspace = panel && !target;
  const activeAccess = panel && isPermissionPanel(panel) ? access[panel] : undefined;
  const canOpen = !activeAccess || activeAccess.data === true;
  const navigatePopup = (event: ReactKeyboardEvent<HTMLButtonElement>) => {
    if (!available.length || (event.key !== 'ArrowDown' && !(event.key === 'Tab' && !event.shiftKey && open))) return;
    event.preventDefault();
    if (open) popup.current?.querySelector('button')?.focus();
    else {
      focusPopup.current = true;
      setOpen(true);
    }
  };

  if (!panels.some(kind => enabled[kind])) return null;
  return <>
    <Popover placement="bottomLeft" trigger={['hover', 'click']} open={open} onOpenChange={setOpen} destroyOnHidden
             content={<div id={popupId} ref={popup} className="flex min-w-36 flex-col items-stretch">
               {available.map((kind, index) => <div key={kind}>
                 {index > 0 && isPermissionPanel(kind) && !isPermissionPanel(available[index - 1]) &&
                   <Divider className="!my-1"/>}
                 <Button type="text" className="!w-full !justify-start"
                         onClick={() => launch(kind)}>{label(kind)}</Button>
               </div>)}
               {!available.length && <span className="px-2 py-1">
          {label(projectionAccess.isFetching || policyAccess.isFetching ? 'checking' : 'unavailable')}
        </span>}
             </div>}>
      <Button ref={trigger} aria-expanded={open} aria-controls={open ? popupId : undefined}
              onClick={event => {
                if (event.detail === 0 && !open) focusPopup.current = true;
              }}
              onKeyDown={navigatePopup}>{label('button')}</Button>
    </Popover>
    {chooseWorkspace && <ManagementWorkspacePicker userId={userId} workspaces={workspaces}
                                                   onSelect={setTarget} onClose={close}/>}
    {panel && target && activeAccess && !canOpen && <Modal open title={title} footer={null} onCancel={close}>
      {activeAccess.isPending ? <Spin aria-label={label('checking')}/> : <Alert type="warning"
                                                                                title={label(activeAccess.isError ? 'checkFailed' : 'denied')}
                                                                                action={activeAccess.isError &&
                                                                                  <Button size="small"
                                                                                          onClick={() => void activeAccess.refetch()}>{label('retry')}</Button>}/>}
    </Modal>}
    {panel && target && canOpen && <>
      {panel === 'organization' && <ArticleOrganizationPanel scope={target.scope} panelTitle={title}
                                                             onOpen={openArticle} onClose={close}
                                                             collaboration={enabled.trash}/>}
      {panel === 'inbox' && <Drawer open title={title} onClose={close}>
        {session.isError ? <Alert type="warning" title={label('inboxFailed')}
                                  action={<Button size="small"
                                                  onClick={() => void session.refetch()}>{label('retry')}</Button>}/>
          : session.data ? <ArticleInbox scope={target.scope} subjectId={session.data} onOpenArticle={openArticle}/>
            : <Spin/>}
      </Drawer>}
      {panel === 'projection' && <ArticleProjectionPanel scope={target.scope} panelTitle={title} onClose={close}/>}
      {(panel === 'trash' || panel === 'policy') && <ArticleWorkspaceCollaboration kind={panel}
                                                                                   scope={target.scope}
                                                                                   panelTitle={title} close={close}
                                                                                   onOpen={openArticle}/>}
    </>}
  </>;
}

function ManagementWorkspacePicker({userId, workspaces, onSelect, onClose}: {
  userId: string;
  workspaces: WorkspaceSelection[];
  onSelect: (workspace: WorkspaceSelection) => void;
  onClose: () => void;
}) {
  const directory = useWorkspaceDirectory(userId);
  const available = workspaces.length ? workspaces : directory.records;
  return <Modal open title={label('selectWorkspace')} footer={null} onCancel={onClose}>
    <div className="flex flex-col gap-2">
      <Select aria-label={label('selectWorkspace')} placeholder={label('selectWorkspace')}
              loading={!workspaces.length && directory.loading} showSearch={{optionFilterProp: 'label'}}
              options={available.map(item => ({value: scopeKey(item), label: item.name}))}
              onChange={key => {
                const workspace = available.find(item => scopeKey(item) === key);
                if (workspace) onSelect(workspace);
              }}/>
      {!workspaces.length && directory.nextCursor && <Button loading={directory.loading}
                                                             onClick={() => void directory.loadMore()}>{label('loadMore')}</Button>}
      {!workspaces.length && directory.error != null && <Alert type="warning" title={label('workspaceFailed')}
                                                               action={<Button size="small"
                                                                               onClick={() => void directory.load()}>{label('retry')}</Button>}/>}
    </div>
  </Modal>;
}
