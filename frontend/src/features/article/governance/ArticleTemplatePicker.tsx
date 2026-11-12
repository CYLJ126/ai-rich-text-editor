import {Alert, Button, Drawer, Input, Select, Space} from 'antd';
import {useEffect, useState} from 'react';
import type {ArticleScope} from '@/services/arte-article/contract';
import {governanceRead, governanceWrite, type Template,} from '@/services/arte-article/governance';

export default function ArticleTemplatePicker({
                                                scope,
                                                subjectId,
                                                initialTitle,
                                                onCreate,
                                                onClose,
                                              }: {
  scope: ArticleScope;
  subjectId: string;
  initialTitle: string;
  onCreate(id: string): void;
  onClose(): void;
}) {
  const [templates, setTemplates] = useState<Template[]>([]);
  const [id, setId] = useState<string>();
  const [title, setTitle] = useState(initialTitle);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  useEffect(() => {
    const controller = new AbortController();
    void governanceRead<Template[]>('templates/list', scope, controller.signal)
      .then((value) => {
        if (!controller.signal.aborted) setTemplates(value);
      })
      .catch((failure) => {
        if (!controller.signal.aborted)
          setError(failure instanceof Error ? failure.message : '模板读取失败');
      });
    return () => controller.abort();
  }, [scope.tenantId, scope.workspaceId]);

  async function create() {
    const selected = templates.find((item) => item.id === id);
    if (!selected || busy) return;
    setBusy(true);
    setError('');
    try {
      const receipt = await governanceWrite<{ articleId: string }>(
        subjectId,
        'templates/use',
        {
          scope,
          id: selected.id,
          version: selected.version,
          title: title.trim() || undefined,
        },
      );
      onCreate(receipt.value.articleId);
    } catch (failure) {
      setError(
        failure instanceof Error
          ? failure.message
          : '创建结果待确认，请使用相同模板和标题重试。',
      );
    } finally {
      setBusy(false);
    }
  }

  return (
    <Drawer
      open
      title="从模板新建"
      onClose={busy ? undefined : onClose}
      size="default"
    >
      <Space vertical className="w-full">
        {error && <Alert type="error" title={error}/>}
        <Select
          className="w-full"
          aria-label="写作模板"
          placeholder="选择固定版本模板"
          value={id}
          onChange={setId}
          disabled={busy}
          options={templates.map((item) => ({
            value: item.id,
            label: `${item.name} · 修订 ${item.source.revisionNo}`,
          }))}
        />
        <Input
          aria-label="新文章标题"
          value={title}
          maxLength={500}
          disabled={busy}
          onChange={(event) => setTitle(event.target.value)}
        />
        <div>新文章创建为本人私有文章。</div>
        <Button
          type="primary"
          disabled={!id}
          loading={busy}
          onClick={() => void create()}
        >
          创建私有文章
        </Button>
      </Space>
    </Drawer>
  );
}
