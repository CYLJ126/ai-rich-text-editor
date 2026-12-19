import {Button, Checkbox, Input, Modal, Select} from 'antd';
import {useState} from 'react';
import type {WorkspaceSelection} from '@/components/Workspace';
import {readWorkspaceSelection, rememberWorkspaceSelection} from '@/features/workspace/workspaceSelection';
import {useDefaultWorkspace} from '@/features/workspace/useDefaultWorkspace';
import type {WorkspacePreference} from '@/services/platform/workspace';
import type {TagSelection} from '@/services/platform/resourceTags';
import {ArticleTagResults, ArticleTagTree} from './components/article/ArticleTagTree';

export function ArticleHomeTagPicker({userId, preference, workspaces, onClose, onSelect}: {
  userId: string;
  preference?: WorkspacePreference | null;
  workspaces: WorkspaceSelection[];
  onClose: () => void;
  onSelect: (tag: TagSelection) => void;
}) {
  const purpose = 'article-tag-filter-scope';
  const preferred = useDefaultWorkspace({userId, available: workspaces, recent: [readWorkspaceSelection(userId, purpose)], preference});
  const [chosenIndex, setIndex] = useState<number>();
  const index = chosenIndex ?? Math.max(0, workspaces.findIndex(item => item === preferred));
  const [term, setTerm] = useState('');
  const [includeArchived, setIncludeArchived] = useState(false);
  const [selected, setSelected] = useState<string>();
  const scope = workspaces[index]?.scope;
  return <Modal open title="选择筛选标签" cancelText="取消" okText="应用标签筛选" onCancel={onClose}
                okButtonProps={{disabled: !selected || !scope}} onOk={() => {
    if (scope && selected) {
      rememberWorkspaceSelection(userId, purpose, scope);
      onSelect({scope, tagId: selected});
    }
  }}>
    <div className="flex flex-col gap-2">
      {workspaces.length > 1 && <Select aria-label="标签所属工作空间" value={index}
                                        options={workspaces.map((item, value) => ({value, label: item.name}))}
                                        onChange={value => {
                                          setIndex(value);
                                          setSelected(undefined);
                                        }}/>}
      {!scope ? <div>请先在主页选择工作空间。</div> : <>
        <Input.Search aria-label="查找筛选标签" placeholder="搜索标签名称" maxLength={100} allowClear
                      onSearch={setTerm}/>
        <Checkbox checked={includeArchived}
                  onChange={event => setIncludeArchived(event.target.checked)}>包含已归档标签</Checkbox>
        <div className="max-h-64 overflow-auto">
          {term || includeArchived ?
            <ArticleTagResults scope={scope} term={term.trim()} revision="filter" includeArchived={includeArchived}
                               empty="没有找到匹配标签"
                               renderTag={tag => <Button size="small" type={selected === tag.id ? 'primary' : 'text'}
                                                         onClick={() => setSelected(tag.id)}>{[...tag.path.map(item => item.name), tag.name].join(' / ')}
                                 {tag.state === 'ARCHIVED' && ' · 已归档'}</Button>}/>
            : <ArticleTagTree key={index} scope={scope} revision="filter" paths={[]}
                              selected={new Set(selected ? [selected] : [])} disabled={false}
                              onToggle={(tag, checked) => setSelected(checked ? tag.id : undefined)}/>}
        </div>
      </>}
    </div>
  </Modal>;
}
