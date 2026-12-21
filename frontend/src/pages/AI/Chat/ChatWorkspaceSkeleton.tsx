import {
  AppstoreOutlined,
  DownOutlined,
  FileWordOutlined,
  FunctionOutlined,
  HomeOutlined,
  LoadingOutlined,
  MessageOutlined,
  PlusOutlined,
  RightOutlined,
  RobotOutlined,
  SearchOutlined,
} from '@ant-design/icons';
import {Flex} from 'antd';
import type {ReactNode} from 'react';
import ChatWorkspaceLayout from '@/features/ai/ChatWorkspaceLayout';
import type {ChatLayout} from '@/features/ai/useChatLayout';

const directoryWidths = [
  [66, 92], [48, 76], [79, 96], [57, 83], [71, 65],
  [43, 91], [62, 78], [76, 88], [54, 72],
];

export function ChatLoadingRows() {
  return <div className="ai-loading-directory" aria-hidden="true">
    {directoryWidths.map(([title, preview]) => <div className="ai-loading-row" key={title}>
      <span className="ai-placeholder ai-placeholder-avatar"/>
      <span className="ai-placeholder ai-placeholder-title" style={{width: `${title}%`}}/>
      <span className="ai-placeholder ai-placeholder-time"/>
      <span className="ai-placeholder ai-placeholder-preview" style={{width: `${preview}%`}}/>
      <span className="ai-placeholder ai-placeholder-count"/>
    </div>)}
  </div>;
}

export function ChatLoadingContent({message = '正在加载会话…'}: { message?: string }) {
  return <div className="ai-main ai-chat">
    <div className="ai-empty">
      <div className="ai-chat-loading-status" role="status">
        <LoadingOutlined aria-hidden/> {message}
      </div>
    </div>
    <Flex vertical gap={8} className="ai-composer ai-loading-composer" aria-hidden="true">
      <div className="ai-loading-composer-text">
        <span className="ai-placeholder ai-placeholder-prompt"/>
      </div>
      <Flex align="center" className="ai-compose-actions">
        <span className="ai-placeholder ai-placeholder-collapse"/>
        <span className="ai-placeholder ai-placeholder-add"/>
        <span className="ai-placeholder ai-placeholder-history"/>
        <span className="ai-placeholder ai-placeholder-assistant"/>
        <span className="ai-placeholder ai-placeholder-tools"/>
        <span className="ai-placeholder ai-placeholder-model"/>
        <span className="ai-placeholder ai-placeholder-send"/>
      </Flex>
    </Flex>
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
