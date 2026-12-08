import {articleRandomId} from '@/services/arte-article/browserCrypto';
import {useEffect, useRef, useState} from 'react';
import {AiApiError, currentAiCredential} from '@/services/arte-ai/request';
import {organizationWrite} from '@/services/arte-article/organization';

interface Command {
  path: string;
  body: object;
  key: string;
  complete: (value: unknown) => void;
  onFailure?: (failure: AiApiError) => Promise<void>;
}

export function useArticleOrganizationCommand() {
  const credential = useRef(currentAiCredential());
  const frozen = useRef<Command | undefined>(undefined);
  const active = useRef(false);
  const mounted = useRef(true);
  const [busy, setBusy] = useState(false);
  const [pending, setPending] = useState(false);
  const [error, setError] = useState('');

  useEffect(() => {
    mounted.current = true;
    return () => {
      mounted.current = false;
    };
  }, []);

  const submit = async (command: Command) => {
    if (!mounted.current || active.current || credential.current !== currentAiCredential()) return;
    active.current = true;
    setBusy(true);
    setError('');
    try {
      const receipt = await organizationWrite(command.path, command.body, command.key);
      frozen.current = undefined;
      setPending(false);
      if (mounted.current && credential.current === currentAiCredential()) command.complete(receipt.value);
    } catch (failure) {
      const definitive = failure instanceof AiApiError && failure.httpStatus >= 400
        && failure.httpStatus < 500 && failure.httpStatus !== 408 && failure.httpStatus !== 429;
      frozen.current = definitive ? undefined : command;
      setPending(!definitive);
      setError(definitive ? failure.message : '操作结果待确认，请用原请求重试。');
      if (definitive && mounted.current && credential.current === currentAiCredential()) {
        await command.onFailure?.(failure);
      }
    } finally {
      active.current = false;
      setBusy(false);
    }
  };

  const run = <T, >(path: string, body: object, complete: (value: T) => void,
                    onFailure?: Command['onFailure']) => {
    if (frozen.current) return;
    void submit({path, body, key: articleRandomId(), complete: value => complete(value as T), onFailure});
  };
  const retry = () => {
    if (frozen.current) void submit(frozen.current);
  };
  return {run, retry, busy, pending, error, setError};
}
