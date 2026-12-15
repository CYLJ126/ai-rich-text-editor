import {createRoot} from 'react-dom/client';
import {QueryClient, QueryClientProvider} from '@tanstack/react-query';
import {ConfigProvider} from 'antd';
import {BrowserRouter} from 'react-router-dom';
import {LayoutMenuContextProvider} from '@/contexts/LayoutMenuContext';
import ChatPage from '@/pages/AI/Chat';
import ArticleWritingEntry from '@/pages/Writing/BasicWriting/ArticleWritingEntry';

const params = new URLSearchParams(location.search);
const account = params.get('account') ?? 'writer';
const colorTextTertiary = params.get('colorTextTertiary');
localStorage.setItem('user_token', account);
const root = document.getElementById('root');
if (!root) throw new Error('Missing fixture root');
createRoot(root).render(
  <QueryClientProvider client={new QueryClient()}>
    <LayoutMenuContextProvider>
      <BrowserRouter>
        <ConfigProvider theme={colorTextTertiary ? {cssVar: {prefix: 'ant'}, token: {colorTextTertiary}} : undefined}>
          {location.pathname === '/AI/Chat' ? <ChatPage/>
            : <ArticleWritingEntry identity={account}/>}
        </ConfigProvider>
      </BrowserRouter>
    </LayoutMenuContextProvider>
  </QueryClientProvider>,
);
