import {WorkspaceDropdown, type WorkspaceDropdownProps} from '@/components/Workspace';
import InvitationCenter from './InvitationCenter';

/** Existing chat and tool headers also show account invitation notices. */
export default function WorkspaceQuickSelect({
  onPlatformConfig, ...props
}: Omit<WorkspaceDropdownProps, 'children' | 'className' | 'configuration'> & {onPlatformConfig?: () => void}) {
  return <WorkspaceDropdown {...props} className="ainew-workspace-picker"
                            configuration={onPlatformConfig ? {label: '平台 AI 配置', onOpen: onPlatformConfig} : undefined}>
    <InvitationCenter key={props.userId} userId={props.userId}/>
  </WorkspaceDropdown>;
}
