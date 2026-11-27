import {PlusOutlined} from '@ant-design/icons';
import {Alert, Button, Flex, Popover, Select, Typography} from 'antd';
import {useEffect, useState} from 'react';
import type {ChatPanelOptions} from './ChatComposer';
import type {ArticleScope} from '@/services/arte-article/contract';
import {type ArticleSummary, listWritingArticles} from '@/services/arte-article/writing';

type PickerControls = Parameters<NonNullable<ChatPanelOptions['renderMaterialPicker']>>[0];

/** The chat entry can reference formal article revisions from its current workspace. */
export default function ChatArticlePicker({scope, materials, onChange, disabled, children}: PickerControls & {
  scope: ArticleScope
}) {
  const [open, setOpen] = useState(false);
  const [articles, setArticles] = useState<ArticleSummary[]>([]);
  const [cursor, setCursor] = useState<string>();
  const [nextCursor, setNextCursor] = useState<string | null>(null);
  const [selected, setSelected] = useState<string>();
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState('');
  const [listFailed, setListFailed] = useState(false);
  const [retry, setRetry] = useState(0);

  useEffect(() => {
    if (!open) return;
    const controller = new AbortController();
    if (!cursor) setArticles([]);
    setLoading(true);
    setError('');
    setListFailed(false);
    void listWritingArticles({workspaceFilters: [scope], limit: 30, cursor}, controller.signal)
      .then(result => {
        if (controller.signal.aborted) return;
        const inScope = result.items.filter(item => item.scope.tenantId === scope.tenantId && item.scope.workspaceId === scope.workspaceId);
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
  }, [open, cursor, retry, scope.tenantId, scope.workspaceId]);

  function add() {
    const article = articles.find(item => item.articleId === selected);
    if (!article || loading || disabled || materials.length >= 16 ||
      article.scope.tenantId !== scope.tenantId || article.scope.workspaceId !== scope.workspaceId) return;
    const selection = {
      resourceType: 'article' as const,
      resourceId: article.articleId,
      version: String(article.revisionNo)
    };
    if (materials.some(item => JSON.stringify(item.selection) === JSON.stringify(selection))) {
      setError('这篇文章的当前版本已添加。');
      return;
    }
    onChange([...materials, {label: article.title, selection}]);
    setSelected(undefined);
    setOpen(false);
  }

  return <>{children}<Popover open={open} onOpenChange={value => {
    setOpen(value);
    if (value) {
      setCursor(undefined);
      setSelected(undefined);
      setArticles([]);
      setNextCursor(null);
    }
  }} trigger="click" placement="topLeft" content={<Flex vertical gap={8} className="ainew-material-picker">
    <Typography.Text strong>引用工作空间文章</Typography.Text>
    <Select aria-label="选择参考文章" placeholder="选择文章" value={selected} loading={loading}
            disabled={disabled || materials.length >= 16} showSearch={{optionFilterProp: 'label'}}
            options={articles.map(article => ({
              value: article.articleId,
              label: `${article.title} · 修订 ${article.revisionNo}`
            }))}
            onChange={value => {
              setSelected(value);
              setError('');
            }}/>
    {nextCursor && <Button size="small" disabled={loading} onClick={() => setCursor(nextCursor)}>加载更多</Button>}
    {materials.length >= 16 && <Typography.Text type="secondary">最多添加 16 项资料。</Typography.Text>}
    {error && <Alert type="warning" title={error} action={listFailed &&
      <Button size="small" onClick={() => setRetry(value => value + 1)}>重试</Button>}/>}
    <Button size="small" type="primary" disabled={!selected || loading || disabled || materials.length >= 16}
            onClick={add}>添加文章</Button>
  </Flex>}>
    <Button className="ainew-material-add" shape="circle" type="text" aria-label="添加资料" disabled={disabled}
            icon={<PlusOutlined/>}/>
  </Popover></>;
}
