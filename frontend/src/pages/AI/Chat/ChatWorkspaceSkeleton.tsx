import {
  AppstoreOutlined,
  ArrowUpOutlined,
  DownOutlined,
  FileWordOutlined,
  FunctionOutlined,
  HomeOutlined,
  LoadingOutlined,
  MessageOutlined,
  PaperClipOutlined,
  PlusOutlined,
  RightOutlined,
  RobotOutlined,
  SearchOutlined,
} from '@ant-design/icons';
import type {ReactNode} from 'react';
import ChatWorkspaceLayout from '@/features/ai/ChatWorkspaceLayout';
import type {ChatLayout} from '@/features/ai/useChatLayout';

export function ChatLoadingRows() {
  return <div className="ai-loading-directory" aria-hidden="true">
    {[72, 61, 77, 51, 66].map(width => <div className="ai-loading-row" key={width}>
      <span className="ai-placeholder ai-placeholder-avatar"/>
      <span className="ai-placeholder" style={{width: `${width}%`}}/>
    </div>)}
  </div>;
}

export function ChatLoadingContent({message = '正在加载会话…'}: { message?: string }) {
  return <div className="ai-main">
    <div className="ai-empty">
      <div className="ai-chat-loading-status" role="status">
        <LoadingOutlined aria-hidden/> {message}
      </div>
    </div>
    <div className="ai-loading-composer" aria-hidden="true">
      <span className="ai-placeholder ai-placeholder-prompt"/>
      <div className="ai-loading-composer-actions">
        <PaperClipOutlined/><span className="ai-placeholder ai-placeholder-model"/>
        <span className="ai-placeholder ai-placeholder-send"><ArrowUpOutlined/></span>
      </div>
    </div>
  </div>;
}

function ChatLoadingSettings({loading}: { loading: boolean }) {
  return <aside className="ai-loading-settings" aria-label="会话设置" aria-busy={loading}>
    <div className="ai-loading-settings-tabs" aria-hidden="true">
      <span className="is-current"><MessageOutlined/></span>
      <span><HomeOutlined/></span>
      <span><AppstoreOutlined/></span>
      <span><RobotOutlined/></span>
      <span><FunctionOutlined/></span>
      <span><FileWordOutlined/></span>
    </div>
    {loading && <div className="ai-loading-settings-fields">
      <div className="ai-loading-settings-heading">会话设置</div>
      {['模型', '预算'].map(label => <div className="ai-loading-settings-field" key={label}>
        <span>{label}</span>
        <div className="ai-loading-settings-select" aria-hidden="true">
          <span className="ai-placeholder"/><DownOutlined/>
        </div>
      </div>)}
      <div className="ai-loading-settings-advanced"><RightOutlined aria-hidden/> 高级参数</div>
    </div>}
  </aside>;
}

export default function ChatWorkspaceSkeleton({layout, picker, message, status}: {
  layout: ChatLayout;
  picker: ReactNode;
  message?: string;
  status?: ReactNode;
}) {
  return <div className="ai-workspace">
    <ChatWorkspaceLayout layout={layout}
                         list={<aside className="ai-directory ai-loading-sidebar" aria-label="会话列表">
                           <div className="ai-directory-header">{picker}</div>
                           {!status && <>
                             <div className="ai-loading-directory-actions" aria-hidden="true">
                               <span><PlusOutlined/> 新建会话</span>
                               <span><SearchOutlined/></span>
                             </div>
                             <ChatLoadingRows/>
                           </>}
                         </aside>}
                         settings={<ChatLoadingSettings loading={!status}/>}>
      {status ? <div className="ai-main">
          <div className="ai-empty ai-chat-load-error">{status}</div>
        </div>
        : <ChatLoadingContent message={message}/>}
    </ChatWorkspaceLayout>
  </div>;
}
