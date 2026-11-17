import React, {useEffect, useMemo, useState} from 'react';
import {history, useLocation, useModel} from '@umijs/max';
import {Alert, Typography} from 'antd';
import type {WorkspaceSelection} from '@/components/Workspace';
import WorkspaceQuickSelect from '@/features/workspace/WorkspaceQuickSelect';
import {protectWorkspaceChange, useCurrentWorkspace} from '@/features/workspace/useWorkspace';
import ToolWorkspace from '@/features/aitool/ToolWorkspace';
import WorkspaceAiPreparation from '@/features/workspace/WorkspaceAiPreparation';
import {getWorkspace, workspaceScopeSchema, type WorkspaceView} from '@/services/platform/workspace';
import '@/features/aitool/tools.css';

/** 与 ChatNew 共用真实工作空间及按需 AI 准备入口；不自动发布工具或执行调用。 */
export default function ToolsPage() {
  const {initialState} = useModel('@@initialState');
  const userId = String(
    initialState?.currentUser?.id ?? initialState?.currentUser?.userid ?? '',
  );
  const current = useCurrentWorkspace(userId);
  const {search} = useLocation();
  const deepLink = useMemo(() => {
    const params = new URLSearchParams(search);
    const scope = workspaceScopeSchema.safeParse({
      tenantId: params.get('tenantId'),
      workspaceId: params.get('workspaceId')
    });
    const task = params.get('task');
    if (!scope.success || !task?.trim() || task.length > 256) return undefined;
    const sourceId = params.get('trialSource');
    const trialSourceId = task === 'continue' && sourceId && /^[0-9a-f-]{36}$/.test(sourceId) ? sourceId : undefined;
    return {scope: scope.data, task, trialSourceId};
  }, [search]);
  const [linked, setLinked] = useState<{ scope: string; userId: string; workspace?: WorkspaceView; error?: boolean }>();
  const scopeKey = deepLink && JSON.stringify(deepLink.scope);
  const sameScope = !!deepLink && deepLink.scope.tenantId === current?.scope.tenantId && deepLink.scope.workspaceId === current.scope.workspaceId;
  useEffect(() => {
    if (!userId || !deepLink || sameScope || !scopeKey) return;
    const controller = new AbortController();
    void getWorkspace(deepLink.scope, {signal: controller.signal}).then(({body}) => {
      if (controller.signal.aborted) return;
      const workspace = body.data;
      if (workspace.scope.tenantId !== deepLink.scope.tenantId || workspace.scope.workspaceId !== deepLink.scope.workspaceId)
        throw new Error('工作空间不匹配');
      setLinked({scope: scopeKey, userId, workspace});
    }).catch(() => {
      if (!controller.signal.aborted) setLinked({scope: scopeKey, userId, error: true});
    });
    return () => controller.abort();
  }, [deepLink, sameScope, scopeKey, userId]);
  const selected = linked?.scope === scopeKey && linked?.userId === userId ? linked : undefined;
  const workspace = deepLink && !sameScope ? selected?.workspace : current;
  if (!userId) return <Alert type="info" title="请登录后查看 AI 工具。"/>;
  const workspaceSelect = <WorkspaceQuickSelect userId={userId} scope={workspace?.scope} name={workspace?.name}
                                                {...(deepLink ? {
                                                  value: workspace ? [workspace] : [],
                                                  onChange: ([next]: WorkspaceSelection[]) => {
                                                    if (!next) return;
                                                    protectWorkspaceChange(userId, next.scope, () => {
                                                      const params = new URLSearchParams({
                                                        ...next.scope,
                                                        task: deepLink.task
                                                      });
                                                      history.replace(`/AI/Tools?${params}`);
                                                    });
                                                  },
                                                } : {})}/>;
  const workspaceFallback = <div className="tool-workspace-select">{workspaceSelect}</div>;
  return (
    <main className="tool-page">
      {!workspace ? (
        <>{workspaceFallback}<Typography.Paragraph>{deepLink
          ? selected?.error ? '无法读取文章归属工作空间。' : '正在读取文章归属工作空间…'
          : '请从上方选择工作空间。'}</Typography.Paragraph></>
      ) : (
        <WorkspaceAiPreparation
          key={JSON.stringify([userId, workspace.scope, deepLink?.task, deepLink?.trialSourceId])}
          scope={workspace.scope}
          context={{userId, scope: workspace.scope}}
          legacy={false}
          fallback={workspaceFallback}
        >
          <ToolWorkspace userId={userId} workspace={workspace} tabBarExtraContent={workspaceSelect}
                         initialAction={deepLink?.task} trialSourceId={deepLink?.trialSourceId}/>
        </WorkspaceAiPreparation>
      )}
    </main>
  );
}
