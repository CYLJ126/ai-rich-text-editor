import {QueryClient, QueryClientProvider} from '@tanstack/react-query';
import {App, ConfigProvider} from 'antd';
import zhCN from 'antd/es/locale/zh_CN';
import {createRoot} from 'react-dom/client';
import ArticlePage from '@/pages/Article';
import {LayoutMenuContextProvider} from '@/contexts/LayoutMenuContext';


const client = new QueryClient({defaultOptions: {queries: {retry: false}}});
createRoot(document.getElementById('root')!).render(
  <ConfigProvider locale={zhCN}>
    <App>
      <QueryClientProvider client={client}>
        <LayoutMenuContextProvider><ArticlePage/></LayoutMenuContextProvider>
      </QueryClientProvider>
    </App>
  </ConfigProvider>,
);
