import {useModel} from '@umijs/max';
import ArticleHome, {type ArticleHomeSelection} from '@/components/Article/ArticleHome';

function openArticle(_selection: ArticleHomeSelection) {
  // 详情页接入后，使用工作空间、文章 ID 和可选的正文节点 ID 定位。
}

export default function ArticlePage() {
  const {initialState} = useModel('@@initialState');
  const user = initialState?.currentUser;
  const userId = String(user?.id ?? user?.userid ?? '');
  return userId ? <ArticleHome key={userId} userId={userId} onArticleSelect={openArticle} onArticleCreated={openArticle}/> : null;
}
