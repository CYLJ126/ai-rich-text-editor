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
import {createContext, type ReactNode, useCallback, useContext, useRef, useState} from 'react';
import RightSidebar, {type SidePanel} from '@/components/RightSidebar';
import {i18nText} from '@/utils/i18n';
import {useComponentHeight} from '@/utils/useDynamicHeight';
import type {TagSelection} from '@/services/platform/resourceTags';
import EmptySidebar from './components/sidebar/EmptySidebar';

const sidebarTabs = [
  {id: 'toc', name: i18nText('app.article.basicwriting.3b9e7e6b'), icon: <MenuOutlined/>},
  {id: 'catalog', name: i18nText('app.article.basicwriting.373c02f4'), icon: <FolderOutlined/>},
  {id: 'writeManage', name: i18nText('app.article.basicwriting.574a5bae'), icon: <FileWordOutlined/>},
  {id: 'aiChat', name: 'AI', icon: <MessageOutlined/>, disabled: true},
  {id: 'comments', name: i18nText('app.article.basicwriting.3ce391de'), icon: <CommentOutlined/>},
  {id: 'tagManage', name: i18nText('app.article.basicwriting.01999ddb'), icon: <TagsOutlined/>},
  {id: 'versionManage', name: i18nText('app.article.basicwriting.2467722a'), icon: <HistoryOutlined/>},
];

const ArticleOutlineTarget = createContext<HTMLDivElement | null>(null);
const ArticlePropertiesSlot = createContext<{ target: HTMLDivElement | null; active: boolean } | null>(null);
const ArticleVersionsSlot = createContext<{
  target: HTMLDivElement | null;
  active: boolean;
  open: () => void
} | null>(null);
const ArticleNavigation = createContext<ArticleNavigationRef | null>(null);
const ArticleDiscussionSlot = createContext<{
  target: HTMLDivElement | null;
  active: boolean;
  open: () => void;
} | null>(null);
const ArticleTagsSlot = createContext<{
  target: HTMLDivElement | null;
  active: boolean;
  onChanged?: () => void;
  onFilter?: (tag: TagSelection) => void;
} | null>(null);

export interface ArticleNavigationRef {
  current: ((navigate: () => void) => void) | null;
}

export function useArticleOutlineTarget() {
  return useContext(ArticleOutlineTarget);
}

export function useArticlePropertiesSlot() {
  return useContext(ArticlePropertiesSlot);
}

export function useArticleVersionsSlot() {
  return useContext(ArticleVersionsSlot);
}

export function useArticleNavigation() {
  return useContext(ArticleNavigation);
}

export function useArticleDiscussionSlot() {
  return useContext(ArticleDiscussionSlot);
}

export function useArticleTagsSlot() {
  return useContext(ArticleTagsSlot);
}

export function ArticleSidebarLayout({viewingArticle, children, catalog, navigation, onTagsChanged, onTagFilter}: {
  viewingArticle: boolean;
  children: ReactNode;
  catalog?: (active: boolean) => ReactNode;
  navigation?: ArticleNavigationRef;
  onTagsChanged?: () => void;
  onTagFilter?: (tag: TagSelection) => void;
}) {
  const height = useComponentHeight(0, viewingArticle ? 300 : 500);
  const [sidebarWidth, setSidebarWidth] = useState(20);
  const expandedWidth = useRef(20);
  const sidebarCollapsed = sidebarWidth === 0;
  const [activeTab, setActiveTab] = useState('toc');
  const [outlineTarget, setOutlineTarget] = useState<HTMLDivElement | null>(null);
  const [discussionTarget, setDiscussionTarget] = useState<HTMLDivElement | null>(null);
  const [propertiesTarget, setPropertiesTarget] = useState<HTMLDivElement | null>(null);
  const [versionsTarget, setVersionsTarget] = useState<HTMLDivElement | null>(null);
  const [tagsTarget, setTagsTarget] = useState<HTMLDivElement | null>(null);
  const openDiscussions = useCallback(() => {
    setSidebarWidth(width => width || expandedWidth.current);
    setActiveTab('comments');
  }, []);
  const openVersions = useCallback(() => {
    setSidebarWidth(width => width || expandedWidth.current);
    setActiveTab('versionManage');
  }, []);
  const resizeSidebar = ([main, side]: number[]) => {
    if (main + side <= 0) return;
    const width = (side / (main + side)) * 100;
    if (width > 0) expandedWidth.current = width;
    setSidebarWidth(width);
  };
  const sidebarPanels: SidePanel[] = sidebarTabs.map(tab => ({
    ...tab,
    noPadding: true,
    component: tab.id === 'toc' ? (
      <div ref={setOutlineTarget} className="h-full">
        {!viewingArticle && <EmptySidebar/>}
      </div>
    ) : tab.id === 'writeManage' ? (
      <div ref={setPropertiesTarget} className="h-full min-h-0">
        {!viewingArticle && activeTab === 'writeManage' && <EmptySidebar/>}
      </div>
    ) : tab.id === 'comments' ? (
      <div ref={setDiscussionTarget} className="h-full min-h-0">
        {!viewingArticle && activeTab === 'comments' && <EmptySidebar/>}
      </div>
    ) : tab.id === 'tagManage' ? (
      <div ref={setTagsTarget} className="h-full min-h-0">
        {!viewingArticle && activeTab === 'tagManage' && <EmptySidebar/>}
      </div>
    ) : tab.id === 'versionManage' ? (
      <div ref={setVersionsTarget} className="h-full min-h-0">
        {!viewingArticle && activeTab === 'versionManage' && <EmptySidebar/>}
      </div>
    ) : tab.id === 'catalog' ? catalog?.(activeTab === 'catalog' && !sidebarCollapsed) : null,
  }));

  return <Splitter style={{height}} onResize={resizeSidebar}>
    <Splitter.Panel size={`${100 - sidebarWidth}%`} min="30%" style={{minWidth: 0}}>
      <ArticleNavigation.Provider value={navigation ?? null}>
        <ArticleOutlineTarget.Provider value={outlineTarget}>
          <ArticleDiscussionSlot.Provider value={{
            target: discussionTarget,
            active: viewingArticle && activeTab === 'comments' && !sidebarCollapsed, open: openDiscussions
          }}>
            <ArticleTagsSlot.Provider value={{
              target: tagsTarget, active: viewingArticle && activeTab === 'tagManage' && !sidebarCollapsed,
              onChanged: onTagsChanged, onFilter: onTagFilter,
            }}>
              <ArticlePropertiesSlot.Provider value={{
                target: propertiesTarget, active: viewingArticle && activeTab === 'writeManage' && !sidebarCollapsed,
              }}>
                <ArticleVersionsSlot.Provider value={{
                  target: versionsTarget, active: viewingArticle && activeTab === 'versionManage' && !sidebarCollapsed,
                  open: openVersions,
                }}>
                  {children}
                </ArticleVersionsSlot.Provider>
              </ArticlePropertiesSlot.Provider>
            </ArticleTagsSlot.Provider>
          </ArticleDiscussionSlot.Provider>
        </ArticleOutlineTarget.Provider>
      </ArticleNavigation.Provider>
    </Splitter.Panel>
    <Splitter.Panel size={`${sidebarWidth}%`} min="10%" max="70%" style={{overflow: 'hidden', minWidth: 0}}
                    collapsible={{start: true, showCollapsibleIcon: true}}>
      <aside className="h-full" inert={sidebarCollapsed} aria-hidden={sidebarCollapsed}>
        <RightSidebar panels={sidebarPanels} activeId={activeTab} onActiveIdChange={setActiveTab}/>
      </aside>
    </Splitter.Panel>
  </Splitter>;
}
