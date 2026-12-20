import {CheckOutlined, CloseCircleFilled, DownOutlined} from '@ant-design/icons';
import {history} from '@umijs/max';
import {Alert, Button, Dropdown, Flex, Form, Input, type MenuProps, Modal, Tooltip, Typography} from 'antd';
import {type ReactNode, useCallback, useEffect, useId, useRef, useState} from 'react';
import {chatScopeSchema} from '@/features/ai/config';
import {workspaceConfigurationLocation} from '@/features/configuration/configurationLocation';
import {protectWorkspaceChange, useWorkspaceDirectory} from '@/features/workspace/useWorkspace';
import {workspaceOwnership} from '@/features/workspace/workspaceIdentity';
import type {WorkspaceScope, WorkspaceView} from '@/services/platform/workspace';
import './WorkspaceDropdown.css';

export type WorkspaceSelection = Pick<WorkspaceView, 'scope' | 'name' | 'state'>;

export interface WorkspaceDropdownProps {
  userId: string;
  scope?: WorkspaceScope;
  name?: string;
  allowClear?: boolean;
  disabled?: boolean;
  multiple?: boolean;
  maxSelected?: number;
  /** Local selection is used when value, multiple, or allowClear is supplied. */
  value?: readonly WorkspaceSelection[];
  onChange?: (value: WorkspaceSelection[]) => void;
  open?: boolean;
  onOpenChange?: (open: boolean) => void;
  /** Called after the workspace guard accepts the manually entered AI scope. */
  onConnect?: (scope: WorkspaceScope) => void;
  configuration?: {label: string; onOpen: () => void};
  className?: string;
  children?: ReactNode;
}

const scopeKey = ({tenantId, workspaceId}: WorkspaceScope) => JSON.stringify([tenantId, workspaceId]);

/**
 * 工作空间下拉组件
 */
export default function WorkspaceDropdown({
                                            userId,
                                            scope,
                                            name,
                                            allowClear,
                                            disabled,
                                            multiple,
                                            maxSelected,
                                            value,
                                            onChange,
  open, onOpenChange, onConnect, configuration, className, children,
}: WorkspaceDropdownProps) {
  const directory = useWorkspaceDirectory(userId);
  const [localSelection, setLocalSelection] = useState<WorkspaceSelection[]>();
  const [localOpen, setLocalOpen] = useState(false);
  const [connectionUser, setConnectionUser] = useState<string>();
  const triggerRef = useRef<HTMLButtonElement>(null);
  const closeConnection = useCallback(() => setConnectionUser(undefined), []);
  const current = directory.current;
  const currentScope = scope ?? current?.scope;
  const selectedKey = currentScope && scopeKey(currentScope);
  const options = new Map(directory.records.map(item => [scopeKey(item.scope), item]));
  const selected = selectedKey ? options.get(selectedKey) : undefined;
  const matchingCurrent = current && scopeKey(current.scope) === selectedKey ? current : undefined;
  const initialSelection = selected ?? matchingCurrent;
  const filterMode = value !== undefined || multiple === true || allowClear === true;
  const selection = value ?? localSelection ?? (initialSelection ? [initialSelection] : []);
  const showClear = allowClear && selection.length > 0;
  const isOpen = !disabled && (open ?? localOpen);
  const entries = new Map<string, WorkspaceSelection>(options);
  if (filterMode) {
    for (const item of selection) {
      const key = scopeKey(item.scope);
      if (!options.has(key)) entries.set(key, item);
    }
  }
  const filterKeys = selection.map(item => scopeKey(item.scope));
  const limitReached = maxSelected !== undefined && filterKeys.length >= maxSelected;
  const selectedKeys = filterMode ? filterKeys : selectedKey ? [selectedKey] : [];
  const names = selection.map(item => options.get(scopeKey(item.scope))?.name ?? item.name);
  const currentName = filterMode
    ? names.length > 1 ? `已选 ${names.length} 个工作空间` : names[0] ?? (allowClear ? '全部空间' : '选择工作空间')
    : name ?? initialSelection?.name ?? '选择工作空间';
  const configScope = filterMode ? (selection.length === 1 ? selection[0].scope : undefined) : currentScope;
  const blocked = directory.selecting || directory.unsafeToLeave || directory.recoveryBlocked;
  const setOpen = (next: boolean) => {
    if (next && disabled) return;
    if (open === undefined) setLocalOpen(next);
    onOpenChange?.(next);
  };
  const updateSelection = (next: WorkspaceSelection[]) => {
    if (value === undefined) setLocalSelection(next);
    onChange?.(next);
  };
  const notice = directory.error instanceof Error ? directory.error.message
    : directory.error != null ? '空间读取或切换失败，请重新读取后再选择。' : directory.warning;
  const items: MenuProps['items'] = [
    ...Array.from(entries, ([key, item]) => {
      const record = options.get(key);
      const checked = selectedKeys.includes(key);
      return {
        key,
        'aria-label': item.name,
        ...(multiple ? {role: 'menuitemcheckbox', 'aria-checked': checked} : {}),
        label: <span className="workspace-dropdown-option">
          <span className="workspace-dropdown-name">{item.name}</span>
          {record && <span className="workspace-dropdown-ownership">{workspaceOwnership(record)}</span>}
        </span>,
        extra: multiple && checked ? <CheckOutlined aria-hidden/> : undefined,
        disabled: filterMode ? (!record && !multiple) || (limitReached && !checked) : blocked,
      };
    }),
    ...(!entries.size ? [{
      key: 'empty', label: directory.loading ? '正在读取空间…' : '暂无可选空间', disabled: true,
    }] : []),
    ...(!directory.exhausted && directory.nextCursor ? [{
      key: 'more', label: '加载更多工作空间', disabled: directory.loading,
    }] : []),
    ...(directory.error != null || directory.cursorExpired ? [{
      key: 'reload', label: '重新读取工作空间', disabled: directory.loading,
    }] : []),
    {type: 'divider'},
    ...(onConnect ? [{key: 'connect', label: '连接已有 AI 工作空间', disabled: blocked}] : []),
    {key: 'configuration', label: configuration?.label ?? '工作空间配置'},
  ];

  const onMenuClick: MenuProps['onClick'] = ({key}) => {
    switch (key) {
      case 'connect':
        if (multiple) setOpen(false);
        setConnectionUser(userId);
        return;
      case 'configuration':
        if (multiple) setOpen(false);
        if (configuration) configuration.onOpen();
        else history.push(configScope
          ? workspaceConfigurationLocation(userId, configScope, 'overview')
          : '/Environment/Workspaces');
        return;
      case 'more':
        void directory.loadMore();
        return;
      case 'reload':
        void directory.load();
        return;
      default: {
        const target = options.get(key);
        if (filterMode) {
          if (multiple && filterKeys.includes(key)) updateSelection(selection.filter(item => scopeKey(item.scope) !== key));
          else if (target) updateSelection(multiple ? [...selection, target] : [target]);
        } else if (target) protectWorkspaceChange(userId, target.scope, () => {
          void directory.select(target.scope);
        });
      }
    }
  };

  return <Flex vertical gap={4} className={['workspace-dropdown', className].filter(Boolean).join(' ')}>
    <div className="workspace-dropdown-field" data-clearable={showClear || undefined}>
      <Dropdown open={isOpen} onOpenChange={setOpen} disabled={disabled} trigger={['click']} placement="bottomLeft"
                classNames={{root: 'workspace-dropdown-popup'}}
                menu={{selectable: multiple, multiple, selectedKeys, items, onClick: onMenuClick}}>
        <Tooltip title={filterMode && names.length ? names.join('、') : currentName}>
          <Button ref={triggerRef} className="workspace-dropdown-trigger" aria-label="选择工作空间" aria-haspopup="menu"
                  aria-expanded={isOpen} disabled={disabled} loading={directory.selecting}>
            <span className="workspace-dropdown-name">{currentName}</span><DownOutlined/>
          </Button>
        </Tooltip>
      </Dropdown>
      {showClear &&
        <button type="button" className="workspace-dropdown-clear" aria-label="清空工作空间筛选" disabled={disabled}
                            title="清空工作空间筛选" onClick={() => {
        updateSelection([]);
        if (isOpen) setOpen(false);
        triggerRef.current?.focus();
      }}><CloseCircleFilled aria-hidden/></button>}
    </div>
    {children}
    {notice && <Alert type="warning" title={notice}/>}
    {directory.versionConflict && <Alert type="warning" title="空间或偏好版本已更新，请检查刷新后的内容再操作。"
                                         closable={{'aria-label': '关闭版本冲突提示', onClose: directory.dismissVersionConflict}}/>}
    {directory.preferenceRefresh === 'loading' && <Alert type="info" title="正在重新读取个人空间偏好…"/>}
    {directory.preferenceRefresh === 'failed' && <Alert type="warning" title="暂时无法读取最新的个人空间偏好。"
      description={<Button size="small" onClick={() => void directory.refreshRecentSpacePreference()}>重试读取偏好</Button>}/>}
    {onConnect && connectionUser === userId && <WorkspaceConnectionDialog
      key={userId} userId={userId} onConnect={onConnect} onClose={closeConnection}/>}
  </Flex>;
}

function WorkspaceConnectionDialog({userId, onConnect, onClose}: {
  userId: string;
  onConnect: (scope: WorkspaceScope) => void;
  onClose: () => void;
}) {
  const id = useId();
  const [tenantId, setTenantId] = useState('');
  const [workspaceId, setWorkspaceId] = useState('');
  const pending = useRef<WorkspaceScope | null>(null);
  useEffect(() => {
    const onLogout = (event: Event) => {
      if ((event as CustomEvent<string>).detail !== userId) return;
      pending.current = null;
      onClose();
    };
    window.addEventListener('arte-account-session-cleared', onLogout);
    return () => {
      pending.current = null;
      window.removeEventListener('arte-account-session-cleared', onLogout);
    };
  }, [onClose, userId]);
  const scope = chatScopeSchema.safeParse({tenantId, workspaceId});

  return <Modal title="连接已有 AI 工作空间" open okText="连接" onCancel={() => {
    pending.current = null;
    onClose();
  }}
                okButtonProps={{disabled: !scope.success}} onOk={() => {
    if (!scope.success) return;
    const target = pending.current ?? scope.data;
    pending.current = target;
    protectWorkspaceChange(userId, target, () => {
      if (pending.current !== target) return;
      pending.current = null;
      onConnect(target);
      onClose();
    });
  }}>
    <Typography.Paragraph>填写当前账号已有授权的租户 ID 和工作空间 ID。</Typography.Paragraph>
    <Form layout="vertical" component="div" className="workspace-connection-form">
      <Form.Item label="租户 ID" htmlFor={`${id}-tenant`} required>
        <Input id={`${id}-tenant`} aria-label="已有 AI 租户 ID" placeholder="租户 ID" maxLength={256}
               value={tenantId} onChange={event => {
          pending.current = null;
          setTenantId(event.target.value);
        }}/>
      </Form.Item>
      <Form.Item label="工作空间 ID" htmlFor={`${id}-workspace`} required>
        <Input id={`${id}-workspace`} aria-label="已有 AI 空间 ID" placeholder="工作空间 ID" maxLength={256}
               value={workspaceId} onChange={event => {
          pending.current = null;
          setWorkspaceId(event.target.value);
        }}/>
      </Form.Item>
    </Form>
  </Modal>;
}
