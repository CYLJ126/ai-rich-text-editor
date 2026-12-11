import {Button, Input, Modal} from 'antd';
import {i18nText} from '@/utils/i18n';
import {sidebarCancelButton, sidebarConfirmButton} from './components/sidebar/sidebarDialogShortcut';
import type {ArticleVersionSelection} from './ArticleVersionView';
import type {useArticleWritingSession} from './useArticleWritingSession';

const messages = 'app.article.versions.';
const checkpointNameLimit = 100;
type RestoreSelection = Extract<ArticleVersionSelection, { kind: 'restore' }>;
type Action = { kind: 'checkpoint'; revision: number; name: string } | RestoreSelection;
type Writing = ReturnType<typeof useArticleWritingSession>;

interface Props {
  action: Action | undefined;
  waiting: boolean;
  error?: string;
  blocked: boolean;
  conflict: boolean;
  writing: Writing;
  setAction: (action: Action | undefined) => void;
  onSubmit: (action: Action) => void;
  onRecompare: (source: number) => void;
}

export function ArticleVersionActions({
                                        action,
                                        waiting,
                                        error,
                                        blocked,
                                        conflict,
                                        writing,
                                        setAction,
                                        onSubmit,
                                        onRecompare
                                      }: Props) {
  if (!action) return null;
  const restoring = action.kind === 'restore';
  const pending = writing.model.pending?.kind === action.kind;
  const busy = waiting || pending && writing.status === 'saving';
  const submitLabel = i18nText(messages + (pending ? 'checkReceipt' : restoring ? 'restore' : 'saveCheckpoint'));
  return <Modal open title={i18nText(messages + (restoring ? 'confirmRestoreTitle' : 'nameCheckpoint'))}
                okText={submitLabel}
                cancelText={i18nText(messages + (pending ? 'closeAction' : 'cancelAction'))}
                keyboard={!busy} mask={{closable: false}} closable={!busy}
                confirmLoading={busy} cancelButtonProps={{...sidebarCancelButton, disabled: busy}}
                okButtonProps={{
                  ...sidebarConfirmButton,
                  'aria-label': submitLabel,
                  disabled: busy || !pending && (blocked || (restoring ? conflict : !action.name.trim()))
                }}
                onCancel={() => {
                  if (!busy) setAction(undefined);
                }}
                onOk={() => onSubmit(action)}>
    {restoring ? <>
      <p>{i18nText(messages + 'restoreConfirmation', {current: action.base.revision, source: action.source})}</p>
      <p>{i18nText(messages + 'restoreScope')}</p>
      <p>{i18nText(messages + 'restorePublication')}</p>
    </> : <>
      <p>{i18nText(messages + 'checkpointDescription', {revision: action.revision})}</p>
      <Input aria-label={i18nText(messages + 'checkpointInput')} maxLength={checkpointNameLimit} showCount
             value={action.name} readOnly={busy || pending}
             onChange={event => setAction({...action, name: event.target.value})}/>
    </>}
    {!busy && (error || pending || restoring && conflict) &&
      <p role="alert">{pending ? i18nText(messages + 'receiptUncertain')
        : restoring && conflict ? i18nText(messages + 'restoreConflict') : error}</p>}
    {restoring && !pending && conflict &&
      <Button onClick={() => onRecompare(action.source)} disabled={blocked}>
        {i18nText(messages + 'compareRestoreLatest')}
      </Button>}
  </Modal>;
}

export type ArticleVersionAction = Action;
