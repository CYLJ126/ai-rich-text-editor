import React from 'react';
import {history} from '@umijs/max';
import {Button} from 'antd';
import {useConfigurationNavigation} from '@/features/configuration/ConfigurationBoundary';
import type {PolicyField} from '@/services/platform/policy';
import type {WorkspaceView} from '@/services/platform/workspace';
import PolicyEditor from './PolicyEditor';
import type {WorkspaceVersionChange} from './workspaceVersionChange';

export default function WorkspacePolicyPane({userId, view, revision, versionChange, focus, onSaved, onUnsafeChange}: {
  focus?: { field: PolicyField };
  userId: string; view: WorkspaceView; revision: number; versionChange?: WorkspaceVersionChange;
  onSaved: (change?: WorkspaceVersionChange) => void; onUnsafeChange: (unsafe: boolean) => void;
}) {
  const {tenantId} = view.scope;
  const navigation = useConfigurationNavigation();
  return <PolicyEditor userId={userId} scope={view.scope} kind="workspace" workspaceName={view.name}
                       workspacePolicyLink={<Button onClick={() => navigation.request(() => history.push(
            `/Environment/Tenants?${new URLSearchParams({account: userId, tenantId, tab: 'policy'})}`
          ))}>查看租户政策</Button>}
                       focus={focus} versionChange={versionChange} refreshRevision={revision}
                       onSaved={onSaved} onUnsafeChange={onUnsafeChange}/>;
}
