import React, {useState} from 'react';
import {Alert, Button, Dropdown, theme, Tooltip} from 'antd';
import {MyDynamicIcon as DynamicIcon} from '@/components/DynamicIcon';
import WorkspaceQuickSelect from '@/features/workspace/WorkspaceQuickSelect';
import type {AiScope} from '@/services/arte-ai';

export default function ConversationDirectoryHeader({
                                                      userId,
                                                      scope,
                                                      name,
                                                      writable,
                                                      creating,
                                                      pendingCreate,
                                                      refreshing,
                                                      searching = false,
                                                      onRefresh,
                                                      onCreate,
                                                      onCollapse,
                                                      workspaceSelectOpen,
                                                      onWorkspaceSelectOpenChange,
                                                      onConnect,
                                                      onPlatformConfig
                                                    }: {
  userId: string; scope: AiScope; name: string; writable: boolean; creating: boolean; pendingCreate: boolean;
  refreshing: boolean; onRefresh: () => void;
  searching?: boolean;
  onCreate: () => void; onCollapse: () => void;
  workspaceSelectOpen?: boolean; onWorkspaceSelectOpenChange?: (open: boolean) => void;
  onConnect: (scope: AiScope) => void; onPlatformConfig: () => void;
}) {
  const {token: {colorTextTertiary}} = theme.useToken();
  const [notice, setNotice] = useState('');
  const createLabel = pendingCreate ? '确认原创建操作' : '新建会话';
  const createDisabled = !writable || creating;
  return <>
    <header className="ai-directory-header">
      <WorkspaceQuickSelect userId={userId} scope={scope} name={name}
                            open={workspaceSelectOpen} onOpenChange={onWorkspaceSelectOpenChange}
                            onConnect={onConnect} onPlatformConfig={onPlatformConfig}/>
      <div className="ai-directory-tools">
        <Tooltip title={searching ? '按 Enter 重新搜索' : '刷新会话列表'}>
          <Button type="text" size="small" aria-label="刷新会话列表" loading={refreshing} disabled={searching}
                  icon={<DynamicIcon iconName="ReloadOutlined" size={18}/>}
                  onClick={onRefresh}/>
        </Tooltip>
        <Tooltip title={createLabel}>
          <Button type="text" size="small" aria-label={createLabel} disabled={createDisabled}
                  loading={creating}
                  icon={<DynamicIcon iconName="MessageTwoTone" size={18}
                                     twoToneColor={createDisabled ? colorTextTertiary : '#64bd89'}/>}
                  onClick={onCreate}/>
        </Tooltip>
        <Tooltip title="临时会话（暂未开放）">
          <Button type="text" size="small" aria-label="临时会话"
                  icon={<DynamicIcon iconName="MessageOutlined" size={18}/>}
                  onClick={() => setNotice('临时会话暂未开放，当前聊天保持不变。')}/>
        </Tooltip>
        <Dropdown trigger={['hover', 'click']} menu={{
          items: [
            {key: 'date', label: '按日期'}, {key: 'type', label: '按类型'}, {key: 'group', label: '按归属组'},
          ], onClick: () => setNotice('分组暂未开放，当前排列保持不变。')
        }}>
          <Tooltip title="分组方式">
            <Button type="text" size="small" aria-label="分组方式"
                    icon={<DynamicIcon iconName="GroupOutlined" size={18}/>}/>
          </Tooltip>
        </Dropdown>
        <Tooltip title="收起会话列表">
          <Button type="text" size="small" aria-label="收起会话列表"
                  icon={<DynamicIcon iconName="MenuFoldOutlined" size={18}/>}
                  onClick={onCollapse}/>
        </Tooltip>
      </div>
    </header>
    {notice && <Alert type="info" title={notice} closable onClose={() => setNotice('')}/>}
  </>;
}
