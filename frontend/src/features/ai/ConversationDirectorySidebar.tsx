import './chatPanels.css';
import React, {useRef, useState} from 'react';
import {Button, Flex, Input, theme, Tooltip} from 'antd';
import {MyDynamicIcon as DynamicIcon} from '@/components/DynamicIcon';
import type {ConversationDirectory} from './useConversationDirectory';
import ConversationDirectoryList, {type DirectoryPresentation} from './ConversationDirectoryList';
import type {ConversationSearch} from './useConversationSearch';
import type {ConversationSearchItem} from '@/services/arte-ai';
import ConversationSearchResults from './ConversationSearchResults';

type DirectorySearchInput = Pick<ConversationSearch, 'active' | 'input' | 'change' | 'composition' | 'submit' | 'exit' | 'error'>;

export default function ConversationDirectorySidebar({
                                                       directory,
                                                       writable,
                                                       readBlocked,
                                                       onOpen,
                                                       onCreate,
                                                       header,
                                                       search: controller,
                                                       onSearchOpen,
                                                       presentation,
                                                       initialLoading,
                                                       titleSearch,
                                                       scopeControl,
                                                       createActionLabel,
                                                       createBesideSearch = false,
                                                     }: {
  directory: ConversationDirectory; writable: boolean; readBlocked: boolean;
  onOpen: (id: string) => void; onCreate: () => void; header?: React.ReactNode;
  presentation?: DirectoryPresentation;
  initialLoading?: React.ReactNode;
  createBesideSearch?: boolean;
  scopeControl?: React.ReactNode;
  createActionLabel?: string;
  titleSearch?: DirectorySearchInput & { results: ConversationDirectory };
  search?: ConversationSearch; onSearchOpen?: (row: ConversationSearchItem, mode: 'message' | 'conversation') => void;
}) {
  const {token: {colorTextTertiary}} = theme.useToken();
  const [search, setSearch] = useState('');
  const input = controller ?? titleSearch;
  const composing = useRef(false);
  const createLabel = directory.hasPendingCreate ? '确认原创建操作' : createActionLabel ?? '新建会话';
  const createDisabled = readBlocked || !writable || directory.creating;
  const searchInput = <Input aria-label="搜索会话"
                             placeholder={controller ? '搜索会话或消息' : titleSearch ? '搜索会话标题' : '搜索（暂未开放）'}
                             maxLength={titleSearch ? 256 : undefined}
                             value={input?.input ?? search} disabled={readBlocked} allowClear
                             prefix={<DynamicIcon iconName="SearchOutlined"/>}
                             onChange={event => input ? input.change(event.target.value) : setSearch(event.target.value)}
                             onClear={() => {
                               if (input) void input.exit();
                             }}
                             onCompositionStart={() => {
                               composing.current = true;
                               input?.composition(true);
                             }}
                             onCompositionEnd={event => {
                               composing.current = false;
                               input?.composition(false, event.currentTarget.value);
                             }}
                             onKeyDown={event => {
                               if (event.key === 'Enter' && !composing.current && !event.nativeEvent.isComposing && event.keyCode !== 229) {
                                 event.preventDefault();
                                 void input?.submit();
                               }
                             }}/>;

  return <Flex component="aside" vertical gap={12} className="ai-sidebar ai-directory" aria-label="会话列表">
    <Flex vertical gap={12} className="ai-directory-top">
      {createBesideSearch ? <Flex align="center" className="ai-directory-search-toolbar">
        {searchInput}
        {scopeControl}
        <Tooltip title={directory.hasPendingCreate ? createLabel : '创建新会话'} trigger={['hover', 'focus']}>
          <Button type="text" aria-label={createLabel} disabled={createDisabled}
                  loading={directory.creating} aria-busy={directory.creating} onClick={onCreate}
                  icon={<DynamicIcon iconName="PlusSquareOutlined"
                                     color={createDisabled ? colorTextTertiary : '#64bd89'}
                                     style={{fontSize: '2em'}} aria-hidden="true"/>}/>
        </Tooltip>
      </Flex> : <>
        {header ?? <Button block type="primary" disabled={createDisabled}
                           loading={directory.creating} onClick={onCreate}>{createLabel}</Button>}
        {searchInput}
      </>}
    </Flex>
    {!readBlocked && controller?.active ?
      <ConversationSearchResults search={controller} onOpen={onSearchOpen ?? (() => {
      })}/>
      : initialLoading && !readBlocked && directory.listLoading && !directory.records.length ? initialLoading :
      <ConversationDirectoryList key={titleSearch?.active ? 'title-search' : 'directory'}
                                 directory={titleSearch?.active ? titleSearch.results : directory} writable={writable}
                                 readBlocked={readBlocked} onOpen={onOpen} presentation={presentation}/>}
    {!controller?.active && input?.error && <p role="alert">{input.error}</p>}
  </Flex>;
}
