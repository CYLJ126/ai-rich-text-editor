import {Alert, Button, Flex, Input, Select, Typography} from 'antd';
import {useEffect, useMemo, useState} from 'react';
import {type ChatModelOption, discoverChatOptions} from '@/services/arte-ai';
import {modelOptionKey} from '@/features/ainew/config';
import type {ArticleDetail} from '@/services/arte-article/writing';
import {getWorkspace} from '@/services/platform/workspace';
import {i18nText} from '@/utils/i18n';
import CharacterCount from './components/article/CharacterCount';
import {getVisibleFolderPath} from './getVisibleFolderPath';

interface Props {
  detail: ArticleDetail;
  active: boolean;
  organization?: boolean;
  aiWriting?: boolean;
  characterCount: number;
  ready: boolean;
  modelKey: string | undefined;
  onModelChange: (key: string | undefined) => void;
  onSaveSummary: (summary: string) => Promise<boolean | undefined> | undefined;
  onRetrySave: () => void;
  pendingSummary: boolean;
  onGenerateSummary: (modelKey?: string) => void;
  sharedAi?: boolean;
  summaryRefreshPending?: boolean;
  summaryRefreshing?: boolean;
  onRefreshSummary?: () => void;
}

const articleTypes: Record<ArticleDetail['metadata']['articleType'], string> = {
  generic: '通用', note: '笔记', blog: '博客', novel: '小说', essay: '散文',
};

export function ArticlePropertiesPanel({
                                         detail,
                                         active,
                                         organization,
                                         aiWriting,
                                         sharedAi,
                                         summaryRefreshPending,
                                         summaryRefreshing,
                                         onRefreshSummary,
                                         characterCount,
                                         ready,
                                         modelKey,
                                         onModelChange,
                                         onSaveSummary,
                                         onRetrySave,
                                         pendingSummary,
                                         onGenerateSummary,
                                       }: Props) {
  const {article, metadata, editable} = detail;
  const {tenantId, workspaceId} = article.scope;
  const target = useMemo(() => ({scope: {tenantId, workspaceId}, articleId: article.articleId}),
    [tenantId, workspaceId, article.articleId]);
  const [location, setLocation] = useState<{ workspace?: string; path?: string }>({});
  const [models, setModels] = useState<ChatModelOption[]>();
  const [modelError, setModelError] = useState(false);
  const [refresh, setRefresh] = useState(0);
  const [draft, setDraft] = useState<{ base: string; value: string }>();
  const [saving, setSaving] = useState(false);
  const [saveMessage, setSaveMessage] = useState('');
  const summary = draft?.value ?? metadata.summary;
  const stale = !!draft && draft.base !== metadata.summary && summary !== metadata.summary;
  const selectedModel = models?.find(option => modelOptionKey(option) === modelKey);

  useEffect(() => {
    if (!active) return;
    const controller = new AbortController();
    const {signal} = controller;
    void getWorkspace(target.scope, {signal}).then(({body}) => {
      if (!signal.aborted) setLocation(previous => ({...previous, workspace: body.data.name}));
    }).catch(() => {
      if (!signal.aborted) setLocation(previous => ({...previous, workspace: undefined}));
    });
    if (organization) void getVisibleFolderPath(target, signal).then(folders => {
      if (!signal.aborted) setLocation(previous => ({
        ...previous,
        path: folders.map(folder => folder.name).join(' / ')
      }));
    }).catch(() => {
      if (!signal.aborted) setLocation(previous => ({...previous, path: undefined}));
    });
    return () => controller.abort();
  }, [active, organization, target, article.articleVersion]);

  useEffect(() => {
    if (!active || !aiWriting || sharedAi) return;
    const controller = new AbortController();
    const {signal} = controller;
    setModels(undefined);
    setModelError(false);
    void discoverChatOptions({scope: target.scope, includeUnpreparedModels: true}, {signal})
      .then(({body}) => {
        if (!signal.aborted) setModels(body.data.modelOptions);
      })
      .catch(() => {
        if (!signal.aborted) setModelError(true);
      });
    return () => controller.abort();
  }, [active, aiWriting, sharedAi, target, refresh]);

  async function saveSummary() {
    setSaving(true);
    setSaveMessage('');
    try {
      if (await onSaveSummary(summary)) {
        setDraft(undefined);
        setSaveMessage('摘要已保存');
      } else {
        setSaveMessage('摘要保存尚未完成，输入已保留。请检查编辑器的保存状态。');
      }
    } catch {
      setSaveMessage('摘要保存失败，输入已保留。');
    } finally {
      setSaving(false);
    }
  }

  return <section aria-label="文章属性" className="p-2">
    <Flex vertical gap="small">
      {!sharedAi && <Select aria-label="文章 AI 模型" placeholder={aiWriting ? '选择文章 AI 模型' : '当前未启用文章 AI'}
              value={selectedModel ? modelKey : undefined} onChange={onModelChange}
              allowClear showSearch={{optionFilterProp: 'label'}}
              disabled={!aiWriting || !models?.length} loading={!!aiWriting && active && !models && !modelError}
              options={models?.map(model => ({
                value: modelOptionKey(model),
                label: `${model.displayName} · ${model.binding.version}${model.budgetRefs.length ? '' : ' · 预算待准备'}`,
              }))}/>}
      {!sharedAi && aiWriting && active && (modelError || models?.length === 0) &&
        <Alert type={modelError ? 'warning' : 'info'}
               title={modelError ? '暂时无法读取文章 AI 模型' : '该工作空间暂无可用的文章 AI 模型'}
               action={<Button size="small" onClick={() => setRefresh(value => value + 1)}>重新读取</Button>}/>}
      <CharacterCount characterCount={characterCount}/>
      <dl className="m-0 grid grid-cols-[auto_minmax(0,1fr)] gap-x-3 gap-y-1 text-sm">
        <dt>归属空间</dt>
        <dd className="m-0 break-all">{location.workspace ?? workspaceId}</dd>
        {location.path !== undefined && <>
          <dt>目录</dt>
          <dd className="m-0 break-words">{location.path || '根目录'}</dd>
        </>}
        <dt>作者</dt>
        <dd className="m-0">{detail.authorLoginName || article.author}</dd>
        <dt>正式版本</dt>
        <dd className="m-0">{article.revisionNo}</dd>
        <dt>类型</dt>
        <dd className="m-0">{articleTypes[metadata.articleType]}</dd>
        <dt>封面</dt>
        <dd className="m-0">{metadata.cover || metadata.coverAttachmentId ? '已设置' : '默认封面'}</dd>
      </dl>
      <Input.TextArea aria-label="文章摘要" placeholder={i18nText('app.article.article.articlesummary.60f5f0c8')}
                      rows={7} maxLength={1000}
                      value={summary} readOnly={!editable || saving}
                      onChange={event => {
                        setDraft({base: stale && draft ? draft.base : metadata.summary, value: event.target.value});
                        setSaveMessage('');
                      }}/>
      {summaryRefreshPending && <Alert type="warning" title="摘要已保存，属性待刷新"
                                       action={<Button size="small" loading={summaryRefreshing}
                                                       onClick={onRefreshSummary}>重读正式摘要</Button>}/>}
      {stale && <Alert type="warning" title="文章摘要已更新，请核对后再保存。"
                       description={<div className="whitespace-pre-wrap">{metadata.summary || '当前摘要为空'}</div>}
                       action={<Flex vertical gap={4}>
                         <Button size="small" onClick={() => setDraft({
                           base: metadata.summary,
                           value: summary
                         })}>保留我的输入</Button>
                         <Button size="small" onClick={() => setDraft(undefined)}>使用当前摘要</Button>
                       </Flex>}/>}
      {editable && !ready && !saving && !pendingSummary &&
        <Typography.Text type="secondary">请先处理正文保存状态，再修改正式摘要。</Typography.Text>}
      {saveMessage && !pendingSummary && <Typography.Text role="status">{saveMessage}</Typography.Text>}
      {pendingSummary && !saving && <Alert type="warning" title="摘要保存结果待确认"
                                           action={<Button size="small" onClick={onRetrySave}>核对保存结果</Button>}/>}
      {editable && <Flex wrap justify="end" gap={8}>
        {aiWriting &&
          <Button disabled={(!sharedAi && !selectedModel) || !ready || saving || summaryRefreshPending}
                  onMouseDown={event => event.preventDefault()}
                  onClick={() => onGenerateSummary(selectedModel ? modelOptionKey(selectedModel) : undefined)}>AI
            生成摘要</Button>}
        <Button type="primary" aria-label="保存摘要" loading={saving}
                disabled={!ready || stale || summaryRefreshPending || summary === metadata.summary}
                onClick={() => void saveSummary()}>保存摘要</Button>
      </Flex>}
    </Flex>
  </section>;
}
