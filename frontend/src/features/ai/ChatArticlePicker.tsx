import {Alert, Button, Flex, Select, Typography} from 'antd';
import {useEffect, useRef, useState, type ComponentRef} from 'react';
import type {ChatPanelOptions} from './ChatComposer';
import {ARTICLE_MARKDOWN_WHOLE} from './chatComposerDraft';
import type {ArticleScope} from '@/services/arte-article/contract';
import {type ArticleSummary, listWritingArticles} from '@/services/arte-article/writing';

type PickerControls = Parameters<NonNullable<ChatPanelOptions['renderMaterialPicker']>>[0];

/** The chat entry can reference formal article revisions from its current workspace. */
export default function ChatArticlePicker({
                                            scope,
                                            materials,
                                            onChange,
                                            disabled,
                                            onClose,
                                            excludeArticleId
                                          }: PickerControls & {
  scope: ArticleScope;
  excludeArticleId?: string;
}) {
  const [articles, setArticles] = useState<ArticleSummary[]>([]);
  const [cursor, setCursor] = useState<string>();
  const [nextCursor, setNextCursor] = useState<string | null>(null);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState('');
  const [listFailed, setListFailed] = useState(false);
  const [retry, setRetry] = useState(0);
  const [open, setOpen] = useState(true);
  const picker = useRef<ComponentRef<typeof Select>>(null);
  const pickerDisabled = disabled || loading || materials.length >= 16;

  useEffect(() => {
    const controller = new AbortController();
    if (!cursor) setArticles([]);
    setLoading(true);
    setError('');
    setListFailed(false);
    void listWritingArticles({workspaceFilters: [scope], limit: 30, cursor}, controller.signal)
      .then(result => {
        if (controller.signal.aborted) return;
        const inScope = result.items.filter(item => item.articleId !== excludeArticleId &&
          item.scope.tenantId === scope.tenantId && item.scope.workspaceId === scope.workspaceId);
        setArticles(previous => [...new Map([...(cursor ? previous : []), ...inScope].map(item => [item.articleId, item])).values()]);
        setNextCursor(result.nextCursor && result.nextCursor !== cursor ? result.nextCursor : null);
      })
      .catch(() => {
        if (!controller.signal.aborted) {
          setError('文章列表读取失败，请重试。');
          setListFailed(true);
        }
      })
      .finally(() => {
        if (!controller.signal.aborted) setLoading(false);
      });
    return () => controller.abort();
  }, [cursor, retry, scope.tenantId, scope.workspaceId, excludeArticleId]);

  useEffect(() => {
    if (open && !pickerDisabled) picker.current?.focus();
  }, [open, pickerDisabled]);

  function add(articleId: string) {
    const article = articles.find(item => item.articleId === articleId);
    if (!article || loading || disabled || materials.length >= 16 || article.articleId === excludeArticleId ||
      article.scope.tenantId !== scope.tenantId || article.scope.workspaceId !== scope.workspaceId) return;
    const selection = {
      resourceType: 'article' as const,
      resourceId: article.articleId,
      version: String(article.revisionNo),
      rangeRef: ARTICLE_MARKDOWN_WHOLE,
    };
    if (materials.some(item => JSON.stringify(item.selection) === JSON.stringify(selection))) {
      setError('这篇文章的当前版本已添加。');
      return;
    }
    onChange([...materials, {label: article.title, selection}]);
    onClose();
  }

  return <Flex vertical gap={8} className="ai-material-picker">
    <Typography.Text strong>引用工作空间文章</Typography.Text>
    <Select<string> ref={picker} aria-label="选择参考文章" placeholder="选择文章并添加" value={null} loading={loading}
                    disabled={pickerDisabled} open={open} onOpenChange={setOpen} showSearch={{optionFilterProp: 'label'}}
            options={articles.map(article => ({
              value: article.articleId,
              label: `${article.title} · 修订 ${article.revisionNo}`
            }))}
                    onSelect={add}/>
    {nextCursor && <Button size="small" disabled={loading} onClick={() => setCursor(nextCursor)}>加载更多</Button>}
    {materials.length >= 16 && <Typography.Text type="secondary">最多添加 16 项资料。</Typography.Text>}
    {error && <Alert type="warning" title={error} action={listFailed &&
      <Button size="small" onClick={() => setRetry(value => value + 1)}>重试</Button>}/>}
  </Flex>;
}
