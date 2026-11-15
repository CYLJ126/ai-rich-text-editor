import {createRoot} from 'react-dom/client';
import {QueryClient, QueryClientProvider} from '@tanstack/react-query';
import {BrowserRouter} from 'react-router-dom';
import {LayoutMenuContextProvider} from '@/contexts/LayoutMenuContext';
import ChatNewPage from '@/pages/AI/ChatNew';
import ArticleWritingEntry from '@/pages/Writing/BasicWriting/ArticleWritingEntry';

const account = new URLSearchParams(location.search).get('account') ?? 'writer';
localStorage.setItem('user_token', account);
const root = document.getElementById('root');
if (!root) throw new Error('Missing fixture root');
createRoot(root).render(
  <QueryClientProvider client={new QueryClient()}>
    <LayoutMenuContextProvider>
      <BrowserRouter>
        {location.pathname === '/AI/ChatNew' ? <ChatNewPage/>
          : <ArticleWritingEntry identity={account} legacy={<div>旧入口夹具</div>}/>}
      </BrowserRouter>
    </LayoutMenuContextProvider>
  </QueryClientProvider>,
);
