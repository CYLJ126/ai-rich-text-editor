import {Alert, Button, Flex, Popover, Select} from 'antd';
import {PlusOutlined} from '@ant-design/icons';
import {type ReactNode, useEffect, useState} from 'react';
import type {ComposerMaterial} from '@/features/ainew/chatComposerDraft';
import type {ArticleAiBase} from '@/services/arte-article/ai';
import {type ArticleSummary, type ArticleTarget, listWritingArticles} from '@/services/arte-article/writing';
import type {CapturedRange} from './ArticleAiPanel';

type Kind = 'formal' | 'draft' | 'chapter' | 'range' | 'reference';

export default function ArticleChatMaterials({
                                               materials,
                                               onChange,
                                               disabled,
                                               active,
                                               target,
                                               base,
                                               clean,
                                               chapters,
                                               capture,
                                               children,
                                             }: {
  materials: ComposerMaterial[];
  onChange: (materials: ComposerMaterial[]) => void;
  disabled: boolean;
  active: boolean;
  target: ArticleTarget;
  base: ArticleAiBase;
  clean: boolean;
  chapters: { id: string; title: string }[];
  capture: () => CapturedRange;
  children: ReactNode;
}) {
  const [kind, setKind] = useState<Kind>();
  const [chosen, setChosen] = useState<string>();
  const [references, setReferences] = useState<ArticleSummary[]>([]);
  const [cursor, setCursor] = useState<string>();
  const [nextCursor, setNextCursor] = useState<string | null>();
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState('');
  const [open, setOpen] = useState(false);
  useEffect(() => {
    if (kind !== 'reference' || !active) return;
    const controller = new AbortController();
    setLoading(true);
    setError('');
    void listWritingArticles({workspaceFilters: [target.scope], limit: 30, cursor}, controller.signal)
      .then(result => {
        if (controller.signal.aborted) return;
        const incoming = result.items.filter(item => item.articleId !== target.articleId);
        setReferences(previous => [...new Map([...(cursor ? previous : []), ...incoming].map(item => [item.articleId, item])).values()]);
        setNextCursor(result.nextCursor);
      }).catch(() => {
        if (!controller.signal.aborted) setError('暂时无法读取同空间参考文章，可重新选择资料范围后重试。');
      }).finally(() => {
        if (!controller.signal.aborted) setLoading(false);
      });
    return () => controller.abort();
  }, [active, kind, cursor, target.articleId, target.scope.tenantId, target.scope.workspaceId]);

  function add() {
    setError('');
    if (!kind || disabled || materials.length >= 16) return;
    try {
      let item: ComposerMaterial;
      if (kind === 'reference') {
        const reference = references.find(article => article.articleId === chosen);
        if (!reference) return;
        item = {
          label: reference.title,
          selection: {resourceType: 'article', resourceId: reference.articleId, version: String(reference.revisionNo)}
        };
      } else {
        if (!clean && kind !== 'formal') throw new Error('请先同步修改，再选取当前编辑资料。');
        if (kind === 'draft' && (!base.draftId || base.draftRevision == null)) throw new Error('当前没有已同步私有草稿。');
        const range = kind === 'range' ? capture() : undefined;
        const chapter = kind === 'chapter' ? chapters.find(chapter => chapter.id === chosen) : undefined;
        if (kind === 'chapter' && !chapter) return;
        const fixed = range?.base ?? base;
        const draft = kind !== 'formal' && !!fixed.draftId;
        item = {
          label: range ? '正文选区' : chapter?.title ?? (draft ? '整篇已同步草稿' : '整篇正式正文'),
          selection: {
            resourceType: 'article', resourceId: target.articleId, version: String(fixed.revisionNo),
            ...(draft ? {draftId: fixed.draftId, draftRevision: fixed.draftRevision} : {}),
            ...(range ? {rangeRef: `${range.range.nodeId}:${range.range.from}:${range.range.to}`}
              : chapter ? {rangeRef: `chapter:${chapter.id}`} : {})
          },
        };
      }
      if (materials.some(value => JSON.stringify(value.selection) === JSON.stringify(item.selection))) {
        setError('已添加这份固定资料。');
        return;
      }
      onChange([...materials, item]);
      setKind(undefined);
      setChosen(undefined);
      setOpen(false);
    } catch (failure) {
      setError(failure instanceof Error ? failure.message : '当前资料无法选取。');
    }
  }

  return <>
    {children}
    <Popover open={open} onOpenChange={setOpen} trigger="click" placement="topLeft"
             content={<Flex vertical gap={8} className="ainew-material-picker">
      <Select size="small" aria-label="添加本次资料" placeholder="添加本次资料" allowClear value={kind}
              disabled={disabled || materials.length >= 16}
              options={[
                {value: 'formal', label: '整篇正式正文'},
                {value: 'draft', label: '整篇已同步草稿', disabled: !base.draftId || !clean},
                {value: 'chapter', label: '固定章节', disabled: !chapters.length || !clean},
                {value: 'range', label: '当前选区', disabled: !clean},
                {value: 'reference', label: '同空间参考文章'},
              ]}
              onChange={value => {
                setKind(value);
                setChosen(undefined);
                setError('');
                if (value === 'reference') setCursor(undefined);
              }}/>
      {(kind === 'chapter' || kind === 'reference') && <Select size="small"
                                                               aria-label={kind === 'chapter' ? '选择固定章节' : '选择参考文章'}
                                                               value={chosen}
                                                               placeholder={kind === 'chapter' ? '选择章节' : '选择文章'}
                                                               loading={loading} onChange={setChosen}
                                                               showSearch={{optionFilterProp: 'label'}}
                                                               options={kind === 'chapter' ? chapters.map(value => ({
                                                                   value: value.id,
                                                                   label: value.title
                                                                 }))
                                                                 : references.map(value => ({
                                                                   value: value.articleId,
                                                                   label: `${value.title} · 修订 ${value.revisionNo}`
                                                                 }))}/>}
      {kind === 'reference' && nextCursor &&
        <Button size="small" disabled={loading} onClick={() => setCursor(nextCursor)}>加载更多</Button>}
      {kind && <Button size="small" disabled={disabled || ((kind === 'reference' || kind === 'chapter') && !chosen)}
                       onMouseDown={event => event.preventDefault()} onClick={add}>添加</Button>}
      {!!materials.length &&
        <Button size="small" disabled={disabled} onClick={() => onChange([])}>清除本轮资料</Button>}
               {error && <Alert type="warning" title={error}/>}
             </Flex>}>
      <Button className="ainew-material-add" shape="circle" type="text" aria-label="添加资料" disabled={disabled}
              icon={<PlusOutlined/>}/>
    </Popover>
  </>;
}
