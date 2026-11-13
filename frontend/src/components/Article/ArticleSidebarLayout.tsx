import {
  CommentOutlined,
  FileWordOutlined,
  FolderOutlined,
  HistoryOutlined,
  MenuOutlined,
  MessageOutlined,
  TagsOutlined,
} from '@ant-design/icons';
import {Splitter} from 'antd';
import {createContext, type ReactNode, useContext, useState} from 'react';
import RightSidebar, {type SidePanel} from '@/components/RightSidebar';
import {i18nText} from '@/utils/i18n';
import {useComponentHeight} from '@/utils/useDynamicHeight';
import EmptySidebar from './components/sidebar/EmptySidebar';

const sidebarTabs = [
  {id: 'toc', name: i18nText('app.article.basicwriting.3b9e7e6b'), icon: <MenuOutlined/>},
  {id: 'catalog', name: i18nText('app.article.basicwriting.373c02f4'), icon: <FolderOutlined/>},
  {id: 'aiChat', name: 'AI Chat', icon: <MessageOutlined/>},
  {id: 'comments', name: i18nText('app.article.basicwriting.3ce391de'), icon: <CommentOutlined/>},
  {id: 'writeManage', name: i18nText('app.article.basicwriting.574a5bae'), icon: <FileWordOutlined/>},
  {id: 'tagManage', name: i18nText('app.article.basicwriting.01999ddb'), icon: <TagsOutlined/>},
  {id: 'versionManage', name: i18nText('app.article.basicwriting.2467722a'), icon: <HistoryOutlined/>},
];

const ArticleOutlineTarget = createContext<HTMLDivElement | null>(null);
const ArticleNavigation = createContext<ArticleNavigationRef | null>(null);

export interface ArticleNavigationRef {
  current: ((navigate: () => void) => void) | null;
}

export function useArticleOutlineTarget() {
  return useContext(ArticleOutlineTarget);
}

export function useArticleNavigation() {
  return useContext(ArticleNavigation);
}

export function ArticleSidebarLayout({viewingArticle, children, catalog, navigation}: {
  viewingArticle: boolean;
  children: ReactNode;
  catalog?: (active: boolean) => ReactNode;
  navigation?: ArticleNavigationRef;
}) {
  const height = useComponentHeight(0, viewingArticle ? 300 : 500);
  const [sidebarCollapsed, setSidebarCollapsed] = useState(false);
  const [activeTab, setActiveTab] = useState('toc');
  const [outlineTarget, setOutlineTarget] = useState<HTMLDivElement | null>(null);
  const sidebarPanels: SidePanel[] = sidebarTabs.map(tab => ({
    ...tab,
    noPadding: true,
    component: tab.id === 'toc' ? (
      <div ref={setOutlineTarget} className="h-full">
        {!viewingArticle && <EmptySidebar/>}
      </div>
    ) : tab.id === 'catalog' ? catalog?.(activeTab === 'catalog' && !sidebarCollapsed) : null,
  }));

  return <Splitter style={{height}} onCollapse={([, collapsed]) => setSidebarCollapsed(collapsed)}>
    <Splitter.Panel defaultSize="80%" min="30%" style={{minWidth: 0}}>
      <ArticleNavigation.Provider value={navigation ?? null}>
        <ArticleOutlineTarget.Provider value={outlineTarget}>{children}</ArticleOutlineTarget.Provider>
      </ArticleNavigation.Provider>
    </Splitter.Panel>
    <Splitter.Panel defaultSize="20%" min="10%" max="70%" style={{overflow: 'hidden', minWidth: 0}}
                    collapsible={{start: true, showCollapsibleIcon: true}}>
      <aside className="h-full" inert={sidebarCollapsed} aria-hidden={sidebarCollapsed}>
        <RightSidebar panels={sidebarPanels} onActiveIdChange={setActiveTab}/>
      </aside>
    </Splitter.Panel>
  </Splitter>;
}
