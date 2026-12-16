import {Button, Flex, Input, Typography} from 'antd';
import {type ReactNode, useEffect, useState} from 'react';
import type {ChatDraftSources} from './ChatSourcesPanel';

export function useArticleChatQuestion(draft: ChatDraftSources) {
  const chatText = draft.question ?? '';
  const [edit, setEdit] = useState<{ text: string; base: string }>();
  const [feedback, setFeedback] = useState<{ text: string; synced: boolean }>();
  const [confirmAgainst, setConfirmAgainst] = useState<string>();
  const text = edit?.text ?? chatText;
  const changed = text !== chatText;
  const confirming = changed && confirmAgainst === chatText;
  useEffect(() => {
    if (edit?.text === chatText) setEdit(undefined);
  }, [chatText, edit]);

  return {
    text,
    changed,
    confirming,
    canSync: !!draft.onSyncQuestion,
    feedback: feedback?.text === chatText ? feedback.synced ? '已同步到聊天框' : '聊天草稿已更新，请重试。' : undefined,
    setText(value: string) {
      setFeedback(undefined);
      setConfirmAgainst(undefined);
      setEdit(value === chatText ? undefined : {text: value, base: edit?.base ?? chatText});
    },
    sync() {
      if (!changed || !draft.onSyncQuestion) return;
      if (edit?.base !== chatText && !confirming) {
        setConfirmAgainst(chatText);
        return;
      }
      const synced = draft.onSyncQuestion(text, chatText);
      setConfirmAgainst(undefined);
      if (synced) setEdit(undefined);
      setFeedback({text: synced ? text : chatText, synced});
    },
    cancelSync() {
      setConfirmAgainst(undefined);
    },
  };
}

export default function ArticleChatQuestionField({label, maxLength, question}: {
  label: string;
  maxLength: number;
  question: ReturnType<typeof useArticleChatQuestion>;
}) {
  return <Input.TextArea size="small" aria-label={label} placeholder={label} value={question.text} maxLength={maxLength}
                         autoSize={{minRows: 2, maxRows: 4}} onChange={event => question.setText(event.target.value)}/>;
}

export function ArticleChatQuestionActions({question, children, syncFirst}: {
  question: ReturnType<typeof useArticleChatQuestion>;
  children?: ReactNode;
  syncFirst?: boolean;
}) {
  const sync = question.changed &&
    <Button size="small" style={{flex: 1}} disabled={!question.canSync} onClick={question.sync}>
      {question.confirming ? '替换并同步' : '同步到聊天框'}
    </Button>;
  if (!children && !sync) return null;
  return <Flex gap={8}>
    {syncFirst && sync}
    {children}
    {!syncFirst && sync}
  </Flex>;
}

export function ArticleChatQuestionFeedback({question}: { question: ReturnType<typeof useArticleChatQuestion> }) {
  if (question.confirming) return <Flex align="center" gap={8} wrap>
    <Typography.Text type="secondary" role="status">替换聊天框中的新问题？</Typography.Text>
    <Button size="small" onClick={question.cancelSync}>取消</Button>
  </Flex>;
  return question.feedback ?
    <Typography.Text type="secondary" role="status">{question.feedback}</Typography.Text> : null;
}
