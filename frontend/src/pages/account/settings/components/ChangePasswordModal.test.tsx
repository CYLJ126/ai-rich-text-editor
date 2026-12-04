import { fireEvent, render, screen, waitFor } from '@testing-library/react';
import type { PropsWithChildren } from 'react';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import ChangePasswordModal from './ChangePasswordModal';

const mocks = vi.hoisted(() => ({
  request: vi.fn(),
  clearAccountSession: vi.fn(),
  replace: vi.fn(),
  setInitialState: vi.fn(),
  success: vi.fn(),
  warning: vi.fn(),
  error: vi.fn(),
}));
vi.mock('@umijs/max', () => ({ request: mocks.request }));
vi.mock('@@/core/history', () => ({ history: { replace: mocks.replace } }));
vi.mock('@@/exports', () => ({
  useModel: () => ({
    initialState: { currentUser: { id: 7, userName: 'alice' } },
    setInitialState: mocks.setInitialState,
  }),
}));
vi.mock('@/features/ai/storage', () => ({ clearAccountSession: mocks.clearAccountSession }));
vi.mock('@/utils/i18n', () => ({ i18nText: (key: string) => key }));
vi.mock('@/utils/crypto/gmCrypto', () => ({
  GMCrypto: { sm2Encrypt: (value: string) => `encrypted-${value}` },
}));
vi.mock('antd', async (importOriginal) => ({
  ...(await importOriginal<typeof import('antd')>()),
  message: { success: mocks.success, warning: mocks.warning, error: mocks.error },
  Modal: ({ children, onOk, okButtonProps }: PropsWithChildren<{
    onOk: () => void;
    okButtonProps: { disabled: boolean };
  }>) => (
    <section role="dialog">
      {children}
      <button type="button" disabled={okButtonProps.disabled} onClick={onOk}>Submit change</button>
    </section>
  ),
}));

const committed = { success: true, data: true };
const expired = { response: { status: 401, data: { success: false, code: 'PLATFORM_UNAUTHENTICATED' } } };

function submitChange() {
  const onCancel = vi.fn();
  render(<ChangePasswordModal open onCancel={onCancel} />);
  const fields = screen.getAllByPlaceholderText(/changepasswordmodal/);
  ['old-password', 'new-password', 'new-password'].forEach((value, index) => {
    fireEvent.change(fields[index], { target: { value } });
  });
  const submit = screen.getByRole('button', { name: 'Submit change' });
  fireEvent.click(submit);
  return { onCancel, submit };
}

describe('ChangePasswordModal', () => {
  beforeEach(() => {
    vi.resetAllMocks();
    localStorage.clear();
    localStorage.setItem('platform-public-key', 'fixture-key');
    localStorage.setItem('user_token', 'submitted-token');
  });

  it.each([200, 401])('clears the submitted session and redirects once on HTTP %s', async (status) => {
    if (status === 200) mocks.request.mockResolvedValueOnce(committed);
    else mocks.request.mockRejectedValueOnce(expired);
    const { onCancel } = submitChange();
    await waitFor(() => expect(mocks.replace).toHaveBeenCalledExactlyOnceWith('/user/login'));
    expect(mocks.request).toHaveBeenCalledTimes(1);
    expect(localStorage.getItem('user_token')).toBeNull();
    expect(mocks.clearAccountSession).toHaveBeenCalledExactlyOnceWith('7');
    const updateState = mocks.setInitialState.mock.calls[0][0];
    expect(updateState({ currentUser: { id: 7 } })).toEqual({ currentUser: undefined });
    localStorage.setItem('user_token', 'replacement-token');
    const replacement = { currentUser: { id: 8 } };
    expect(updateState(replacement)).toBe(replacement);
    expect(onCancel).toHaveBeenCalledTimes(1);
    expect(status === 200 ? mocks.success : mocks.warning).toHaveBeenCalledTimes(1);
    expect(mocks.error).not.toHaveBeenCalled();
  });

  it.each([200, 401])('preserves a replacement session when HTTP %s arrives late', async (status) => {
    let reply!: () => void;
    mocks.request.mockImplementationOnce(() => new Promise((resolve, reject) => {
      reply = status === 200 ? () => resolve(committed) : () => reject(expired);
    }));
    const { onCancel } = submitChange();
    await waitFor(() => expect(mocks.request).toHaveBeenCalledTimes(1));
    expect(mocks.request.mock.calls[0][1].headers.Authorization).toBe('Bearer submitted-token');
    localStorage.setItem('user_token', 'replacement-token');
    reply();
    await waitFor(() => expect(onCancel).toHaveBeenCalledTimes(1));
    expect(localStorage.getItem('user_token')).toBe('replacement-token');
    expect(mocks.clearAccountSession).not.toHaveBeenCalled();
    expect(mocks.setInitialState).not.toHaveBeenCalled();
    expect(mocks.replace).not.toHaveBeenCalled();
  });

  it.each([
    [400, 'PLATFORM_INVALID_ARGUMENT', undefined, 'invalid'],
    [403, 'PLATFORM_ACCESS_DENIED', undefined, 'denied'],
    [409, 'PLATFORM_VERSION_CONFLICT', undefined, 'conflict'],
    [503, 'PLATFORM_AUTHORITY_UNAVAILABLE', 'NOT_COMMITTED', 'unavailable'],
    [503, 'PLATFORM_AUTHORITY_UNAVAILABLE', 'UNKNOWN', 'unknown'],
  ])('handles %s %s %s without closing or signing out', async (status, code, commitStatus, outcome) => {
    mocks.request.mockRejectedValueOnce({ response: { status, data: { success: false, code, data: { commitStatus } } } });
    const { onCancel, submit } = submitChange();
    await waitFor(() => expect(mocks.error).toHaveBeenCalledExactlyOnceWith(`app.account.passwordChange.${outcome}`));
    expect(onCancel).not.toHaveBeenCalled();
    expect(mocks.replace).not.toHaveBeenCalled();
    expect(localStorage.getItem('user_token')).toBe('submitted-token');
    if (outcome === 'unknown') {
      expect(submit).toBeDisabled();
      expect(screen.getAllByPlaceholderText(/changepasswordmodal/)[0]).toHaveValue('');
      fireEvent.click(submit);
    } else {
      expect(submit).toBeEnabled();
    }
    expect(mocks.request).toHaveBeenCalledTimes(1);
  });
});
