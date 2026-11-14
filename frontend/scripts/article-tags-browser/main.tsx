import React, {useState} from 'react';
import {createRoot} from 'react-dom/client';
import {ConfigProvider} from 'antd';
import {QueryClient, QueryClientProvider} from '@tanstack/react-query';
import 'antd/dist/reset.css';
import ArticleHome from '@/components/Article/ArticleHome';
import {ArticlePublicTagsPanel} from '@/components/Article/ArticlePublicTagsPanel';
import WorkspaceTagsPanel from '@/features/workspace/WorkspaceTagsPanel';
import {type ArticleDetail, type ArticleTarget, getWritingArticle} from '@/services/arte-article/writing';
import type {TagSelection} from '@/services/platform/resourceTags';
import {fixtureUser, request} from './shim';

const queryClient = new QueryClient();
const params = new URLSearchParams(location.search);

async function run() {
  const {scope, articleId} = await request('/arte/tag-fixture') as ArticleTarget;
  const target = {scope, articleId};
  const panel = params.get('panel');
  let detail: ArticleDetail | undefined;
  if (panel === 'article') detail = await getWritingArticle(target);
  const root = document.getElementById('root');
  if (!root) throw new Error('Missing browser acceptance root');
  createRoot(root).render(<ConfigProvider theme={{cssVar: {key: 'tag-acceptance'}}}>
    <QueryClientProvider client={queryClient}>
      <main style={{maxWidth: 850, minHeight: '90vh', padding: 12, margin: '0 auto'}}>
        {panel === 'workspace' ? <WorkspaceTagsPanel scope={scope} authorityRevision="initial"/>
          : detail ? <ArticlePanel detail={detail} target={target}/> : <Home/>}
      </main>
    </QueryClientProvider>
  </ConfigProvider>);
}

function ArticlePanel({detail, target}: { detail: ArticleDetail; target: ArticleTarget }) {
  const [active, setActive] = useState(true);
  const [version, setVersion] = useState(detail.article.articleVersion);
  return <>
    <h2>{detail.article.title}</h2>
    <button type="button" onClick={() => setActive(value => !value)}>切换标签页</button>
    <div hidden={!active}>
      <ArticlePublicTagsPanel active={active} target={target} editable={detail.editable} version={version}
                              accountId={fixtureUser}
                              onChanged={(_, next) => setVersion(next)} onFilter={tag => {
        location.href = `/?user=${fixtureUser}&tagId=${tag.tagId}&tenantId=${tag.scope.tenantId}&workspaceId=${tag.scope.workspaceId}`;
      }}/>
    </div>
  </>;
}

function Home() {
  const id = params.get('tagId');
  const tenantId = params.get('tenantId');
  const workspaceId = params.get('workspaceId');
  const [tag, setTag] = useState<TagSelection | undefined>(() =>
    id && tenantId && workspaceId ? {tagId: id, scope: {tenantId, workspaceId}} : undefined);
  return <ArticleHome userId={fixtureUser} tagSelection={tag} onTagSelection={setTag}/>;
}

void run().catch(error => {
  document.body.textContent = error instanceof Error ? error.message : String(error);
});
