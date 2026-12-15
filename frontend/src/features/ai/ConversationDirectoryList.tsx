import './chatPanels.css';
import React, {memo, useEffect, useLayoutEffect, useRef, useState} from 'react';
import {Alert, Avatar, Button, Dropdown, Empty, Flex, Input, Spin, Tooltip, Typography} from 'antd';
import {MyDynamicIcon as DynamicIcon} from '@/components/DynamicIcon';
import type {ConversationListItem} from '@/services/arte-ai';
import type {ConversationDirectory, DirectoryAnchor, TitleEditor} from './useConversationDirectory';

interface RowActions {
  open: (id: string) => void;
  configure?: (id: string) => void;
  rowClick: (id: string, event: React.MouseEvent) => void;
  rowDoubleClick: (id: string, event: React.MouseEvent) => void;
  edit: (id: string) => void;
  pin: (item: ConversationListItem) => void;
  change: (text: string) => void;
  save: (explicit?: boolean) => void;
  cancel: () => void;
}

const dateFormatter = new Intl.DateTimeFormat('en-GB', {
  timeZone: 'Asia/Shanghai', year: 'numeric', month: '2-digit', day: '2-digit',
  hour: '2-digit', minute: '2-digit', second: '2-digit', hourCycle: 'h23',
});

function timestampParts(value: number) {
  const {year, month, day, hour, minute, second} = Object.fromEntries(
    dateFormatter.formatToParts(value).map(part => [part.type, part.value]),
  );
  return {date: `${year.padStart(4, '0')}-${month}-${day}`, hour, minute, second};
}

function dateLabel(value: string | null, today: string) {
  const timestamp = value ? Date.parse(value) : NaN;
  if (!Number.isFinite(timestamp)) return null;
  const {date, hour, minute, second} = timestampParts(timestamp);
  const time = `${hour}:${minute}`;
  const sameYear = date.slice(0, 4) === today.slice(0, 4);
  const short = date === today ? time : date.slice(sameYear ? 5 : 2);
  return {short, full: `${date} ${time}:${second}`};
}

export interface DirectoryPresentation {
  onConfigure?: (id: string) => void;
  mouseShortcuts?: boolean;
  canRename?: (item: ConversationListItem) => boolean;
  canPin?: (item: ConversationListItem) => boolean;
  emptyText?: string;
  emptyAction?: React.ReactNode;
  centerEmptyState?: boolean;
  hideUnavailableActions?: boolean;
}

const DirectoryRow = memo(function DirectoryRow({
                                                  item,
                                                  today,
                                                  selected,
                                                  editor,
                                                  actions,
                                                  writable,
                                                  pinFull,
                                                  busy,
                                                  menuOpen,
                                                  onMenu,
                                                  canRename,
                                                  canPin,
                                                  canConfigure,
                                                  hideUnavailableActions,
                                                }: {
  item: ConversationListItem; today: string; selected: boolean; editor: TitleEditor | null;
  actions: React.RefObject<RowActions>; writable: boolean; pinFull: boolean; busy: boolean;
  menuOpen: boolean; onMenu: (id: string | null) => void;
  canRename: boolean; canPin: boolean; canConfigure: boolean; hideUnavailableActions: boolean;
}) {
  const input = useRef<import('antd').InputRef>(null);
  const composing = useRef(false);
  const date = dateLabel(item.lastMessageGeneratedAt, today);
  useEffect(() => {
    if (editor && editor.status !== 'saving') input.current?.focus({preventScroll: true});
  }, [!!editor, editor?.status, editor?.error]);

  return <Flex component="li" align="flex-start" gap={8}
               className={`ai-directory-row${selected ? ' is-selected' : ''}`}
               data-conversation-id={item.conversationId} data-normal-id={item.pinned ? undefined : item.conversationId}
               aria-current={selected ? 'true' : undefined}
               onClick={event => actions.current.rowClick(item.conversationId, event)}
               onDoubleClick={event => actions.current.rowDoubleClick(item.conversationId, event)}>
    {/* 会话图标 */}
    <Button type="text" shape="circle" className="ai-directory-icon" aria-label={`打开会话：${item.title}`}
            onClick={event => {
              event.stopPropagation();
              actions.current.open(item.conversationId);
            }}>
      <Avatar
        icon={<DynamicIcon iconName="MessageOutlined" size={16}/>}
        size={36}
        style={{
          background: item.pinned ? 'var(--color-chinese-orange)' : 'var(--color-chinese-green)',
          fontSize: 16,
        }}
      />
    </Button>
    {/* 会话标题 */}
    <div className="ai-directory-text">
      {editor ? <div className="ai-directory-edit" onClick={event => event.stopPropagation()}>
        <Input ref={input} aria-label={`会话名称：${item.conversationId}`} autoFocus
               value={editor.draft} maxLength={256}
               readOnly={editor.status === 'saving' || editor.status === 'uncertain'}
               status={editor.error ? 'error' : undefined}
               onChange={event => actions.current.change(event.target.value)}
               onCompositionStart={() => {
                 composing.current = true;
               }} onCompositionEnd={() => {
          composing.current = false;
        }}
               onKeyDown={event => {
                 event.stopPropagation();
                 if (composing.current || event.nativeEvent.isComposing || event.keyCode === 229) return;
                 if (event.key === 'Escape') {
                   event.preventDefault();
                   actions.current.cancel();
                 }
                 if (event.key === 'Enter') {
                   event.preventDefault();
                   actions.current.save(true);
                 }
               }} onBlur={() => actions.current.save(false)}/>
        {editor.error && <Flex vertical className="ai-directory-edit-error" role="alert">
          <Typography.Text type="danger">{editor.error}</Typography.Text>
          {editor.ready && <Typography.Text type="danger">当前名称：{editor.target.title}</Typography.Text>}
        </Flex>}
        {editor.status === 'saving' ? <Flex align="center" gap={6} role="status">
          <Spin size="small"/><Typography.Text>正在保存…</Typography.Text>
        </Flex> : editor.status !== 'uncertain' &&
          <Flex gap={6} className="ai-directory-edit-actions">
            <Button size="small" onMouseDown={event => event.preventDefault()}
                    onClick={() => actions.current.save(true)}>
              {editor.status === 'error' ? '重新保存' : '保存'}</Button>
            <Button size="small" onMouseDown={event => event.preventDefault()}
                    onClick={() => actions.current.cancel()}>取消</Button>
          </Flex>}
      </div> : <Button type="text" block autoInsertSpace={false} className="ai-directory-title"
                       disabled={!writable || !canRename}
                       aria-label={`修改会话名称：${item.title}`} title={item.title}
                       onClick={event => {
                         event.stopPropagation();
                         actions.current.edit(item.conversationId);
                       }}>{item.title}</Button>}
      {/* 会话摘要（一般截取最后一条用户消息适当字数） */}
      <Typography.Paragraph ellipsis={{rows: 1}}
                            className="ai-directory-preview">{item.previewText || (item.userMessageCount === 0 ? '暂无消息……' : '—')}</Typography.Paragraph>
    </div>
    <div className="ai-directory-facts">
      <Tooltip title={menuOpen ? null : date?.full}>
        <div className={`ai-directory-date${menuOpen ? ' is-open' : ''}`} onClick={event => event.stopPropagation()}>
          {/* 会话日期 */}
          <time dateTime={date ? item.lastMessageGeneratedAt ?? undefined : undefined}>{date?.short ?? '—'}</time>
          {/* 会话下拉操作列表 */}
          {(canPin || canRename || !hideUnavailableActions) &&
            <Dropdown trigger={['click']} placement="bottomRight" classNames={{root: 'ai-directory-menu'}}
                      open={menuOpen} onOpenChange={open => onMenu(open ? item.conversationId : null)}
                      menu={{
                        items: [
                          ...(canPin ? [{
                            key: 'pin', label: item.pinned ? '取消置顶' : '置顶',
                            icon: <DynamicIcon iconName={item.pinned ? 'PushpinFilled' : 'PushpinOutlined'}/>,
                            title: !item.pinned && pinFull ? '置顶已达7个上限，请先取消一个置顶。' : undefined,
                            disabled: !writable || busy || (!item.pinned && pinFull)
                          }] : []),
                          ...(canRename ? [{
                            key: 'edit', label: '编辑', icon: <DynamicIcon iconName="EditOutlined"/>,
                            disabled: !writable || busy
                          }] : []),
                          ...(!hideUnavailableActions ? [{
                            key: 'archive', label: '归档', icon: <DynamicIcon iconName="InboxOutlined"/>,
                            title: '归档（暂未开放）', disabled: true
                          },
                            {type: 'divider' as const},
                            {
                              key: 'delete', label: '删除', icon: <DynamicIcon iconName="DeleteOutlined"/>,
                              title: '删除（暂未开放）', danger: true, disabled: true
                            }] : []),
                        ], onClick: ({key, domEvent}) => {
                          domEvent.stopPropagation();
                          onMenu(null);
                          if (key === 'pin') actions.current.pin(item);
                          if (key === 'edit') actions.current.edit(item.conversationId);
                        }
                      }}>
              {/* 会话操作...图标，悬浮展示下拉操作列表 */}
              <Button type="text" size="small" aria-label={`会话操作：${item.title}`}
                      icon={<DynamicIcon iconName="MoreOutlined" size={18}/>}/>
            </Dropdown>}
        </div>
      </Tooltip>
      {canConfigure && <Button type="text" size="small" aria-label={`配置会话：${item.title}`}
                               onClick={event => {
                                 event.stopPropagation();
                                 actions.current.configure?.(item.conversationId);
                               }}>配置</Button>}
      {item.executionState && <Typography.Text type="secondary">
        {item.executionState === 'PENDING' ? '发送待确认' : item.executionState === 'TOOL_CHAT_RUN' ? '工具执行中' : '生成中'}
      </Typography.Text>}
      {/* 会话轮数 */}
      <span>{item.userMessageCount == null ? '—' : `${item.userMessageCount}轮`}</span>
    </div>
  </Flex>;
});

export default function ConversationDirectoryList({directory, writable, readBlocked, onOpen, presentation}: {
  directory: ConversationDirectory; writable: boolean; readBlocked: boolean;
  onOpen: (id: string) => void; presentation?: DirectoryPresentation;
}) {
  const scroller = useRef<HTMLElement>(null);
  const latest = useRef(directory);
  latest.current = directory;
  const [today, setToday] = useState(() => timestampParts(Date.now()).date);
  const [menu, setMenu] = useState<string | null>(null);
  useEffect(() => {
    let timer: ReturnType<typeof setTimeout> | undefined;
    const updateToday = () => {
      clearTimeout(timer);
      const now = Date.now();
      const {date, hour, minute, second} = timestampParts(now);
      setToday(date);
      const elapsedSeconds = Number(hour) * 3600 + Number(minute) * 60 + Number(second);
      timer = setTimeout(updateToday, (86_400 - elapsedSeconds) * 1000 - now % 1000);
    };
    updateToday();
    window.addEventListener('focus', updateToday);
    return () => {
      clearTimeout(timer);
      window.removeEventListener('focus', updateToday);
    };
  }, []);
  const clickTimer = useRef<number | undefined>(undefined);
  const cancelClick = React.useCallback(() => {
    window.clearTimeout(clickTimer.current);
    clickTimer.current = undefined;
  }, []);
  const onMenu = React.useCallback((id: string | null) => {
    cancelClick();
    setMenu(id);
  }, [cancelClick]);
  useLayoutEffect(() => cancelClick, [directory.revision, readBlocked, presentation?.mouseShortcuts, cancelClick]);
  const interactive = (event: React.MouseEvent) =>
    event.target instanceof Element && !!event.target.closest('button, input, a, [role="menu"], .ai-directory-edit');
  const mouse = (event: React.MouseEvent) => (event.nativeEvent as PointerEvent).pointerType === 'mouse' ||
    !(event.nativeEvent as PointerEvent).pointerType && !('sourceCapabilities' in event.nativeEvent &&
      (event.nativeEvent.sourceCapabilities as { firesTouchEvents?: boolean } | null)?.firesTouchEvents);
  const open = (id: string) => {
    cancelClick();
    onOpen(id);
  };
  const handlers: RowActions = {
    open,
    configure: id => {
      cancelClick();
      presentation?.onConfigure?.(id);
    },
    rowClick: (id, event) => {
      if (readBlocked || interactive(event)) return;
      if (!presentation?.mouseShortcuts || !presentation.onConfigure || !mouse(event) || event.detail === 0) {
        open(id);
        return;
      }
      cancelClick();
      if (event.detail === 1) clickTimer.current = window.setTimeout(() => actions.current.configure?.(id), 300);
    },
    rowDoubleClick: (id, event) => {
      if (!readBlocked && presentation?.mouseShortcuts && presentation.onConfigure && mouse(event) && !interactive(event)) open(id);
    },
    edit: id => {
      cancelClick();
      void directory.beginEdit(id);
    }, pin: item => {
      void directory.setPinned(item);
    },
    change: directory.changeDraft, save: explicit => {
      void directory.finishEdit(explicit);
    }, cancel: directory.cancelEdit
  };
  const actions = useRef(handlers);
  actions.current = handlers;
  const programmatic = useRef(false);
  const intent = useRef(false);
  const previousTop = useRef(0);
  const findAnchor = React.useCallback((exclude?: string): DirectoryAnchor | null => {
    const root = scroller.current;
    if (!root) return null;
    const box = root.getBoundingClientRect();
    const row = Array.from(root.querySelectorAll<HTMLElement>('[data-normal-id]')).find(node => node.dataset.normalId !== exclude && node.getBoundingClientRect().bottom > box.top && node.getBoundingClientRect().top < box.bottom);
    const id = row?.dataset.normalId;
    return row && id ? {id, offset: row.getBoundingClientRect().top - box.top} : null;
  }, []);
  useLayoutEffect(() => directory.captureAnchor(findAnchor), [directory.captureAnchor, findAnchor]);
  useLayoutEffect(() => {
    const root = scroller.current;
    if (!root) return;
    programmatic.current = true;
    intent.current = false;
    if (directory.placement.locateId) {
      const row = Array.from(root.querySelectorAll<HTMLElement>('[data-conversation-id]')).find(node => node.dataset.conversationId === directory.placement.locateId);
      if (row) root.scrollTop += row.getBoundingClientRect().top - root.getBoundingClientRect().top;
    } else if (directory.placement.top) root.scrollTop = 0;
    else if (directory.placement.anchor) {
      const anchor = directory.placement.anchor;
      const row = Array.from(root.querySelectorAll<HTMLElement>('[data-normal-id]')).find(node => node.dataset.normalId === anchor.id);
      if (row) root.scrollTop += row.getBoundingClientRect().top - root.getBoundingClientRect().top - anchor.offset;
    }
    previousTop.current = root.scrollTop;
    const frame = requestAnimationFrame(() => {
      programmatic.current = false;
    });
    return () => cancelAnimationFrame(frame);
  }, [directory.revision]);
  useEffect(() => {
    const root = scroller.current;
    if (!root) return;
    const fill = () => {
      const value = latest.current;
      if (root.clientHeight > 0 && root.scrollHeight <= root.clientHeight && value.hasMore
        && !value.listLoading && !value.loadingMore && !value.listError && !value.moreError && !value.paused) void value.loadMore();
    };
    const frame = requestAnimationFrame(fill);
    const observer = new ResizeObserver(fill);
    observer.observe(root);
    return () => {
      cancelAnimationFrame(frame);
      observer.disconnect();
    };
  }, [directory.revision, directory.listLoading, directory.loadingMore, directory.paused, directory.moreError]);
  const renderRow = (item: ConversationListItem) => <DirectoryRow key={item.conversationId} item={item} today={today}
                                                                  selected={directory.selectedId === item.conversationId}
                                                                  editor={directory.editor?.target.conversationId === item.conversationId ? directory.editor : null}
                                                                  actions={actions}
                                                                  writable={writable && !readBlocked && !directory.listLoading}
                                                                  busy={directory.commandBusy || !!directory.pendingCommand || directory.listLoading}
                                                                  pinFull={directory.pinned.length >= 7}
                                                                  canPin={presentation?.canPin?.(item) ?? true}
                                                                  canRename={presentation?.canRename?.(item) ?? true}
                                                                  canConfigure={!!presentation?.onConfigure && !readBlocked}
                                                                  hideUnavailableActions={presentation?.hideUnavailableActions ?? false}
                                                                  menuOpen={menu === item.conversationId}
                                                                  onMenu={onMenu}/>;
  if (readBlocked) return <Typography.Text type="secondary" className="ai-muted" role="status">
    当前账号暂时无法读取此空间的会话列表。
  </Typography.Text>;
  const showEmpty = !directory.listLoading && !directory.listError && directory.records.length === 0;
  const centerEmpty = presentation?.centerEmptyState && showEmpty && !directory.temporary &&
    !directory.loadingMore && !directory.paused && !directory.moreError && !directory.headEvicted;
  return <Flex vertical gap={12} className="ai-directory-content">
    {directory.createError != null
      && <Alert type="error" title="创建结果未确认或被拒绝，请确认原创建操作。"/>}
    {directory.pendingCommand
      && <Alert type="warning"
                title={directory.pendingCommand.request.kind === 'rename' ? '名称保存结果待确认' : '置顶结果待确认'}
                action={<Button size="small" loading={directory.commandBusy}
                                onClick={() => void directory.confirmCommand()}>确认原操作</Button>}/>}
    {directory.commandError && !directory.editor && <Alert type="error" title={directory.commandError}/>}
    {/* 会话名称修改 */}
    {directory.editor && !directory.records.some(item => item.conversationId === directory.editor?.target.conversationId) &&
      <Flex component="section" vertical gap={8} aria-label="恢复名称编辑" onClick={event => event.stopPropagation()}>
        <Typography.Text>恢复的名称草稿</Typography.Text>
        <Input aria-label={`会话名称：${directory.editor.target.conversationId}`} value={directory.editor.draft}
               maxLength={256}
               readOnly={directory.editor.status === 'uncertain' || directory.editor.status === 'saving'}
               onChange={event => directory.changeDraft(event.target.value)}
               onBlur={() => void directory.finishEdit(false)} onKeyDown={event => {
          if (event.nativeEvent.isComposing || event.keyCode === 229) return;
          if (event.key === 'Escape') {
            event.preventDefault();
            directory.cancelEdit();
          }
          if (event.key === 'Enter') {
            event.preventDefault();
            void directory.finishEdit(true);
          }
        }}/>
        {directory.editor.error && <Alert type="error" title={directory.editor.error}/>}
        {!directory.pendingCommand
          && <Flex gap={6} wrap>
            <Button loading={directory.commandBusy}
                    onMouseDown={event => event.preventDefault()}
                    onClick={() => void directory.finishEdit(true)}>保存草稿</Button>
            <Button onMouseDown={event => event.preventDefault()}
                    onClick={directory.cancelEdit}>取消编辑</Button>
          </Flex>}
      </Flex>}

    {directory.listError != null
      && <Alert type="error" title="会话列表暂时加载失败" description="已有会话仍然保留，请重试读取。"
                action={<Button onClick={() => void directory.refreshFirst()}>重试加载</Button>}/>}

    {/* 保留 section 语义和真实滚动节点，支持键盘方向键及 Home/End。 */}
    <Flex component="section" vertical gap={0} ref={scroller}
          className={`ai-directory-scroll${centerEmpty ? ' is-empty' : ''}`}
          aria-label="会话滚动列表" tabIndex={0} onMouseLeave={cancelClick} onPointerDownCapture={cancelClick}
          onWheel={event => {
            intent.current = true;
            programmatic.current = false;
            if (event.deltaY < 0 && event.currentTarget.scrollTop <= 1 && directory.headEvicted) {
              intent.current = false;
              void directory.refreshFirst();
            }
          }}
          onTouchMove={() => {
            intent.current = true;
            programmatic.current = false;
          }}
          onPointerDown={event => {
            if (event.target === event.currentTarget) {
              intent.current = true;
              programmatic.current = false;
            }
          }}
          onKeyDown={event => {
            if (event.target === event.currentTarget && ['Home', 'PageUp', 'ArrowUp', 'PageDown', 'ArrowDown', 'End'].includes(event.key)) {
              intent.current = true;
              programmatic.current = false;
              if (event.key === 'Home' && directory.headEvicted && event.currentTarget.scrollTop === 0) {
                event.preventDefault();
                void directory.refreshFirst();
              }
            }
          }} onScroll={event => {
      setMenu(null);
      const root = event.currentTarget, top = root.scrollTop;
      if (root.clientHeight <= 0 || root.closest('[hidden]') || programmatic.current) return;
      if (directory.headEvicted && top <= 1 && intent.current && !programmatic.current && top < previousTop.current) {
        intent.current = false;
        void directory.refreshFirst();
      } else if (root.scrollHeight - root.clientHeight - top < 100 && !directory.listLoading && !directory.listError) void directory.loadMore();
      previousTop.current = top;
    }}>
      {directory.temporary && <Flex component="ul" vertical gap={0} className="ai-directory-rows"
                                    aria-label="定位的会话">{renderRow(directory.temporary)}</Flex>}
      {/* 置顶会话列表 */}
      <Flex component="ul" vertical gap={0} className="ai-directory-rows"
            aria-label="置顶会话">{directory.pinned.map(renderRow)}</Flex>
      {/* 普通会话列表 */}
      <Flex component="ul" vertical gap={0} className="ai-directory-rows"
            aria-label="普通会话">{directory.normal.map(renderRow)}</Flex>
      {showEmpty &&
        <Empty description={presentation?.emptyText ?? "此空间还没有会话。"}>{presentation?.emptyAction}</Empty>}
      {(directory.listLoading || directory.loadingMore)
        && <Flex align="center" justify="center" gap={8} role="status" className="ai-directory-status">
          <Spin size="small"/>
          <Typography.Text>{directory.listLoading ? '正在读取会话列表…' : '正在加载下一页…'}</Typography.Text>
        </Flex>}
      {directory.paused && <Typography.Paragraph role="status"
                                                 className="ai-directory-status">请先完成当前名称编辑，再加载后续会话。 </Typography.Paragraph>}
      {directory.moreError && <Alert type="error" className="ai-directory-more-error" title={directory.moreError}
                                     action={<Button size="small"
                                                     onClick={() => void directory.loadMore(true)}>重试下一页</Button>}/>}
      {!readBlocked && !directory.listLoading && !directory.listError && !directory.hasMore && directory.records.length > 0 &&
        <Typography.Paragraph className="ai-directory-status">— 已加载全部 —</Typography.Paragraph>}
      {directory.headEvicted && <Typography.Paragraph type="secondary"
                                                      className="ai-directory-status ai-muted">前部会话可返回顶部重新读取。</Typography.Paragraph>}
    </Flex>
    {/* 返回顶部按钮 */}
    <Button className="ai-directory-backtop ai-scroll-button" shape="circle" aria-label="返回会话顶部"
            title="返回顶部" loading={directory.listLoading}
            icon={<DynamicIcon iconName="ArrowUpOutlined" size={14}/>}
            onClick={() => void directory.refreshFirst()}/>
  </Flex>;
}
