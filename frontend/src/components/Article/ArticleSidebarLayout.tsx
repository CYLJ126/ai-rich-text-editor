import '@/features/article/ai/articleAiSidebar.css';
import './ArticleSidebarLayout.css';
import {
  CommentOutlined,
  FileWordOutlined,
  FolderOutlined,
  HistoryOutlined,
  MenuOutlined,
  MessageOutlined,
  TagsOutlined,
} from '@ant-design/icons';
import {Button, ConfigProvider, Drawer, Splitter, theme} from 'antd';
import {
  createContext,
  type ReactNode,
  useCallback,
  useContext,
  useEffect,
  useLayoutEffect,
  useRef,
  useState
} from 'react';
import RightSidebar, {type SidePanel} from '@/components/RightSidebar';
import {tinyScrollbarPopups} from '@/components/tinyScrollbarPopups';
import {i18nText} from '@/utils/i18n';
import {useComponentHeight} from '@/utils/useDynamicHeight';
import type {TagSelection} from '@/services/platform/resourceTags';
import type {ArticleTarget} from '@/services/arte-article/writing';
import {handleSidebarDialogShortcut, sidebarModalConfig} from './components/sidebar/sidebarDialogShortcut';
import EmptySidebar from './components/sidebar/EmptySidebar';

const sidebarTabs = [
  {id: 'toc', name: i18nText('app.article.basicwriting.3b9e7e6b'), icon: <MenuOutlined/>},
  {id: 'catalog', name: i18nText('app.article.basicwriting.373c02f4'), icon: <FolderOutlined/>},
  {id: 'writeManage', name: i18nText('app.article.basicwriting.574a5bae'), icon: <FileWordOutlined/>},
  {id: 'aiChat', name: 'AI', icon: <MessageOutlined/>},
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
const ArticleAiSlot = createContext<{
  target: HTMLDivElement | null;
  active: boolean;
  register: (enabled: boolean) => void;
  open: () => void;
  closeDrawer: () => void;
} | null>(null);
const ArticleNavigation = createContext<ArticleNavigationRef | null>(null);
type CatalogTitle = { target: ArticleTarget; title: string };
const CatalogTitleContext = createContext<CatalogTitle | undefined>(undefined);
const SetCatalogTitleContext = createContext<((value: CatalogTitle | undefined) => void) | undefined>(undefined);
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
  current: (((navigate: () => void) => void) & {
    canChangeCatalog: () => boolean;
    catalogArticleVersion: () => number;
    moved: (previous: number) => void;
  }) | null;
}

export function useArticleAiSlot() {
  return useContext(ArticleAiSlot);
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

export function useCatalogTitle() {
  return useContext(CatalogTitleContext);
}

export function useSetCatalogTitle() {
  return useContext(SetCatalogTitleContext);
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
  const {token: {colorBorder}} = theme.useToken();
  const height = useComponentHeight(0, viewingArticle ? 300 : 500);
  const [sidebarWidth, setSidebarWidth] = useState(20);
  useEffect(() => {
    document.addEventListener('keydown', handleSidebarDialogShortcut, true);
    return () => document.removeEventListener('keydown', handleSidebarDialogShortcut, true);
  }, []);
  const [catalogTitle, setCatalogTitle] = useState<CatalogTitle>();
  const expandedWidth = useRef(20);
  const sidebarCollapsed = sidebarWidth === 0;
  const [activeTab, setActiveTab] = useState('toc');
  const [outlineTarget, setOutlineTarget] = useState<HTMLDivElement | null>(null);
  const [discussionTarget, setDiscussionTarget] = useState<HTMLDivElement | null>(null);
  const [propertiesTarget, setPropertiesTarget] = useState<HTMLDivElement | null>(null);
  const [versionsTarget, setVersionsTarget] = useState<HTMLDivElement | null>(null);
  const [tagsTarget, setTagsTarget] = useState<HTMLDivElement | null>(null);
  const [aiTarget, setAiTarget] = useState<HTMLDivElement | null>(null);
  const [aiEnabled, setAiEnabled] = useState(false);
  const [aiDrawer, setAiDrawer] = useState(false);
  const [narrow, setNarrow] = useState(() => typeof window.matchMedia === 'function' && window.matchMedia('(max-width: 767px)').matches);
  const aiOpen = viewingArticle && aiEnabled && activeTab === 'aiChat' && (narrow ? aiDrawer : !sidebarCollapsed);
  const sidebarHidden = sidebarCollapsed && !(narrow && aiOpen);
  useLayoutEffect(() => {
    const panel = aiTarget?.closest('.article-ai-drawer-panel');
    if (!panel) return;
    panel.setAttribute('role', narrow ? 'dialog' : 'region');
    if (narrow) panel.setAttribute('aria-modal', 'true');
    else panel.removeAttribute('aria-modal');
  }, [aiTarget, narrow, aiOpen]);
  useEffect(() => {
    if (typeof window.matchMedia !== 'function') return;
    const media = window.matchMedia('(max-width: 767px)');
    const changed = () => setNarrow(media.matches);
    media.addEventListener('change', changed);
    return () => media.removeEventListener('change', changed);
  }, []);
  // A single portal host changes presentation with CSS. The drawer and desktop share its DOM.
  const openAi = useCallback(() => {
    setSidebarWidth(width => width || expandedWidth.current);
    setActiveTab('aiChat');
    setAiDrawer(true);
  }, []);
  const closeAiDrawer = useCallback(() => setAiDrawer(false), []);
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
    ) : tab.id === 'aiChat' ? (
      <div className="h-full min-h-0 w-full">
        {!viewingArticle && activeTab === 'aiChat' && <EmptySidebar/>}
        {viewingArticle && activeTab === 'aiChat' && !aiEnabled &&
          <div className="p-3" role="status">当前文章工作台未开放共享 AI 会话。</div>}
        {narrow && viewingArticle && aiEnabled && <Button onClick={() => setAiDrawer(true)}>打开文章 AI</Button>}
        {viewingArticle && aiEnabled && <Drawer open={aiOpen} title="文章 AI" onClose={closeAiDrawer}
                                                classNames={{section: 'article-ai-drawer-panel'}}
                                                forceRender destroyOnHidden={false} getContainer={false} mask={narrow}
                                                closable={narrow}
                                                autoFocus={narrow} keyboard={narrow}
                                                focusable={{trap: narrow, focusTriggerAfterClose: narrow}}
                                                rootClassName={narrow ? 'article-ai-mobile-drawer' : 'article-ai-desktop-drawer'}>
          <div ref={setAiTarget} className="h-full min-h-0 w-full"/>
        </Drawer>}
      </div>
    ) : tab.id === 'catalog' ? catalog?.(activeTab === 'catalog' && !sidebarCollapsed) : null,
  }));

  return <SetCatalogTitleContext.Provider value={setCatalogTitle}><CatalogTitleContext.Provider value={catalogTitle}>
    <Splitter style={{height}} onResize={resizeSidebar}>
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
                  <ArticleAiSlot.Provider value={{
                    target: aiTarget, register: setAiEnabled, open: openAi, closeDrawer: closeAiDrawer,
                    active: aiOpen,
                  }}>
                    {children}
                  </ArticleAiSlot.Provider>
                </ArticleVersionsSlot.Provider>
              </ArticlePropertiesSlot.Provider>
            </ArticleTagsSlot.Provider>
          </ArticleDiscussionSlot.Provider>
        </ArticleOutlineTarget.Provider>
      </ArticleNavigation.Provider>
    </Splitter.Panel>
    <Splitter.Panel size={`${sidebarWidth}%`} min="10%" max="70%" style={{overflow: 'hidden', minWidth: 0}}
                    collapsible={{start: true, showCollapsibleIcon: true}}>
      <aside className="article-sidebar h-full tiny-scrollbar-scope" inert={sidebarHidden} aria-hidden={sidebarHidden}>
        <ConfigProvider {...tinyScrollbarPopups} modal={{...tinyScrollbarPopups.modal, ...sidebarModalConfig}}
                        theme={{token: {colorBorderSecondary: colorBorder, colorSplit: colorBorder}}}>
          <RightSidebar panels={sidebarPanels} activeId={activeTab} onActiveIdChange={id => {
            if (id === 'aiChat') openAi();
            else setActiveTab(id);
          }}/>
        </ConfigProvider>
      </aside>
    </Splitter.Panel>
    </Splitter></CatalogTitleContext.Provider></SetCatalogTitleContext.Provider>;
}
