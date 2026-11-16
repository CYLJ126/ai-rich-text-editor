import {Button, Checkbox, Collapse, Flex, Input, Select, Typography} from 'antd';
import {useId, useRef} from 'react';
import type {
  MessageField, PersonalMessageTemplate, TemplateEditorContract, TemplateIssue,
} from '@/services/arte-ai/actionConfiguration';

const issueText: Record<string, string> = {
  UNSUPPORTED_LANGUAGE: '模板语言版本不可用',
  EMPTY_OVERRIDE: '请填写自定义消息或恢复默认模板',
  BLANK_MESSAGE: '自定义消息不能为空',
  MESSAGE_TOO_LONG: '消息超过字数限制',
  INVALID_PLACEHOLDER: '占位符格式不正确',
  TOO_MANY_PLACEHOLDERS: '消息中的占位符过多',
  UNKNOWN_VARIABLE: '未注册的占位符',
  WRONG_ROLE: '该消息角色不能使用此占位符',
  WRONG_ENCODING: '占位符编码与变量定义不匹配',
  REPEATED_VARIABLE: '变量出现次数超过上限',
  REQUIRED_VARIABLE: '当前设置或资料需要此变量',
};

export function describeTemplateIssue(issue: TemplateIssue, text?: string) {
  const normalized = text?.replaceAll('\r\n', '\n');
  const prefix = issue.start != null ? normalized?.slice(0, issue.start) : undefined;
  const lines = prefix?.split('\n');
  const location = lines ? `第 ${lines.length} 行第 ${(lines.at(-1)?.length ?? 0) + 1} 列` : '';
  return [location, issueText[issue.code] ?? issue.code, issue.variable].filter(Boolean).join(' · ');
}

export default function ActionMessageTemplateEditor({contract, value, onChange, disabled, issues, onValidate, validating}: {
  contract: TemplateEditorContract;
  value?: PersonalMessageTemplate;
  onChange(value?: PersonalMessageTemplate): void;
  disabled: boolean;
  issues: TemplateIssue[];
  onValidate(): void;
  validating: boolean;
}) {
  const label = useId();
  const selection = useRef<Partial<Record<MessageField, [number, number]>>>({});
  function setField(field: MessageField, text?: string) {
    const next = {...value, languageVersion: contract.languageVersion, [field]: text};
    onChange(next.system === undefined && next.user === undefined ? undefined : next);
  }

  function insert(field: MessageField, variable: string) {
    const current = value?.[field] ?? contract.defaultMessages[field];
    const [start, end] = selection.current[field] ?? [current.length, current.length];
    setField(field, current.slice(0, start) + variable + current.slice(end));
    const caret = start + variable.length;
    selection.current[field] = [caret, caret];
    requestAnimationFrame(() => {
      const input = document.getElementById(`${label}-${field}`);
      if (input instanceof HTMLTextAreaElement) {
        input.focus();
        input.setSelectionRange(caret, caret);
      }
    });
  }

  return <Collapse size="small" items={[{
    key: 'messages',
    label: `消息模板 · ${value ? '含个人覆盖' : '继承系统默认'}`,
    children: <Flex vertical gap={12}>
      <details>
        <summary>查看系统默认模板</summary>
        {contract.editableRoles.map(role => <div key={role}>
          <Typography.Text strong>{role === 'SYSTEM' ? 'System message' : 'User message'}</Typography.Text>
          <pre className="tool-action-template-text">{contract.defaultMessages[role === 'SYSTEM' ? 'system' : 'user']}</pre>
        </div>)}
      </details>
      {contract.editableRoles.map(role => {
        const field = role === 'SYSTEM' ? 'system' : 'user';
        const fieldIssues = issues.filter(issue => issue.role === role);
        const text = value?.[field] ?? contract.defaultMessages[field];
        return <Flex key={field} vertical gap={6}>
          <Flex wrap justify="space-between" gap={8}>
            <label htmlFor={`${label}-${field}`}>{role === 'SYSTEM' ? 'System message' : 'User message'}</label>
            <Checkbox
              checked={value?.[field] !== undefined} disabled={disabled}
              onChange={event => setField(field, event.target.checked ? contract.defaultMessages[field] : undefined)}
            >自定义</Checkbox>
          </Flex>
          <Input.TextArea id={`${label}-${field}`} value={text} readOnly={disabled || value?.[field] === undefined}
                          status={fieldIssues.length ? 'error' : undefined} autoSize={{minRows: 3, maxRows: 12}}
                          onSelect={event => {
                            selection.current[field] = [event.currentTarget.selectionStart, event.currentTarget.selectionEnd];
                          }}
                          onChange={event => setField(field, event.target.value)}/>
          {fieldIssues.map((issue, index) => <Typography.Text type="danger" key={`${issue.code}-${index}`}>
            {describeTemplateIssue(issue, text)}
          </Typography.Text>)}
          <Select<string | null> aria-label={`插入 ${role} 占位符`} placeholder="插入占位符" value={null} disabled={disabled}
                  onChange={token => { if (token) insert(field, token); }} options={contract.variables.filter(item => item.allowedRoles.includes(role)).map(item => {
                    const token = `{{@${item.key}${item.encoding === 'JSON' ? '|json' : ''}@}}`;
                    const required = {ALWAYS: '必填', NEVER: '可选', CONTEXT_ENABLED: '启用该侧时必填', INPUT_PRESENT: '有对应资料时必填'};
                    return {value: token, label: `${item.label} · ${token} · ${item.valueType} · ${required[item.requiredWhen]} · ${item.description}`};
                  })}/>
        </Flex>;
      })}
      {issues.filter(issue => !issue.role).map((issue, index) =>
        <Typography.Text type="danger" key={`${issue.code}-${index}`}>{describeTemplateIssue(issue)}</Typography.Text>)}
      <details>
        <summary>任务固定规则（随 System message 发送）</summary>
        <pre className="tool-action-template-text">{contract.fixedSystemSuffix}</pre>
      </details>
      <Typography.Text type="secondary">
        每条消息最多 {contract.maxCharactersPerMessage} 字符，最多 {contract.maxPlaceholdersPerMessage} 处占位符。
      </Typography.Text>
      <Flex gap={8} wrap>
        <Button disabled={disabled} loading={validating} onClick={onValidate}>校验模板</Button>
        <Button disabled={disabled || !value} onClick={() => onChange(undefined)}>恢复默认模板</Button>
      </Flex>
    </Flex>,
  }]}/>;
}
