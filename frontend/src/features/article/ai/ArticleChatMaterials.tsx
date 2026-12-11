import {Alert, Button, Flex, Select} from 'antd';
import {useState} from 'react';
import ChatArticlePicker from '@/features/ai/ChatArticlePicker';
import type {ComposerMaterial} from '@/features/ai/chatComposerDraft';
import type {ArticleAiBase} from '@/services/arte-article/ai';
import type {ArticleTarget} from '@/services/arte-article/writing';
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
                                               onClose,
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
  onClose: () => void;
}) {
  const [kind, setKind] = useState<Kind>();
  const [chosen, setChosen] = useState<string>();
  const [error, setError] = useState('');

  function add() {
    setError('');
    if (!kind || kind === 'reference' || disabled || materials.length >= 16) return;
    try {
      if (!clean && kind !== 'formal') throw new Error('请先同步修改，再选取当前编辑资料。');
      if (kind === 'draft' && (!base.draftId || base.draftRevision == null)) throw new Error('当前没有已同步私有草稿。');
      const range = kind === 'range' ? capture() : undefined;
      const chapter = kind === 'chapter' ? chapters.find(chapter => chapter.id === chosen) : undefined;
      if (kind === 'chapter' && !chapter) return;
      const fixed = range?.base ?? base;
      const draft = kind !== 'formal' && !!fixed.draftId;
      const excerpt = range?.text.trim().replace(/\s+/g, ' ');
      const item: ComposerMaterial = {
        label: range ? '正文选区' : chapter?.title ?? (draft ? '整篇已同步草稿' : '整篇正式正文'),
        ...(excerpt ? {preview: excerpt.length > 120 ? `${excerpt.slice(0, 120).replace(/[\uD800-\uDBFF]$/, '')}…` : excerpt} : {}),
        selection: {
          resourceType: 'article', resourceId: target.articleId, version: String(fixed.revisionNo),
          ...(draft ? {draftId: fixed.draftId, draftRevision: fixed.draftRevision} : {}),
          ...(range ? {rangeRef: `${range.range.nodeId}:${range.range.from}:${range.range.to}`}
            : chapter ? {rangeRef: `chapter:${chapter.id}`} : {})
        },
      };
      if (materials.some(value => JSON.stringify(value.selection) === JSON.stringify(item.selection))) {
        setError('已添加这份固定资料。');
        return;
      }
      onChange([...materials, item]);
      onClose();
    } catch (failure) {
      setError(failure instanceof Error ? failure.message : '当前资料无法选取。');
    }
  }

  return <Flex vertical gap={8} className="ai-material-picker">
    <Select size="small" aria-label="选择资料类型" placeholder="选择资料类型" allowClear value={kind}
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
              }}/>
    {kind === 'chapter' &&
      <Select size="small" aria-label="选择固定章节" value={chosen} placeholder="选择章节" onChange={setChosen}
              showSearch={{optionFilterProp: 'label'}}
              options={chapters.map(chapter => ({value: chapter.id, label: chapter.title}))}/>}
    {kind === 'reference' && active && <ChatArticlePicker scope={target.scope} excludeArticleId={target.articleId}
                                                          materials={materials} onChange={onChange} disabled={disabled}
                                                          onClose={onClose}/>}
    {kind && kind !== 'reference' && <Button size="small" disabled={disabled || (kind === 'chapter' && !chosen)}
                       onMouseDown={event => event.preventDefault()} onClick={add}>添加资料</Button>}
      {!!materials.length &&
        <Button size="small" disabled={disabled} onClick={() => onChange([])}>清除本轮资料</Button>}
      {error && <Alert type="warning" title={error}/>}
  </Flex>;
}
