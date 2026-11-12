import {createRoot} from 'react-dom/client';
import {BrowserRouter} from 'react-router-dom';
import ArticleWritingEntry from '@/pages/Writing/BasicWriting/ArticleWritingEntry';

const account = new URLSearchParams(location.search).get('account') ?? 'writer';
localStorage.setItem('user_token', account);
const root = document.getElementById('root');
if (!root) throw new Error('Missing fixture root');
createRoot(root).render(
  <BrowserRouter>
    <ArticleWritingEntry identity={account} legacy={<div>旧入口夹具</div>}/>
  </BrowserRouter>,
);
