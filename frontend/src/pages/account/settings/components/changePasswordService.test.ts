import { beforeEach, describe, expect, it, vi } from 'vitest';
import { changeAccountPassword } from './changePasswordService';

const { request } = vi.hoisted(() => ({ request: vi.fn() }));
vi.mock('@umijs/max', () => ({ request }));

const payload = { userName: 'alice', oldPassword: 'old-ciphertext', newPassword: 'new-ciphertext' };

describe('changeAccountPassword', () => {
  beforeEach(() => request.mockReset());

  it('uses scoped error handling and only accepts a committed response', async () => {
    request.mockResolvedValueOnce({ success: true, data: true });
    await expect(changeAccountPassword(payload, 'submitted-token')).resolves.toBe('committed');
    expect(request).toHaveBeenCalledWith('/arte/auth/changePassword', {
      method: 'POST', data: payload, headers: { Authorization: 'Bearer submitted-token' }, skipErrorHandler: true,
    });
    request.mockResolvedValueOnce({ success: true, data: false });
    await expect(changeAccountPassword(payload, null)).resolves.toBe('unknown');
  });

  it.each([
    [400, 'invalid', 'PLATFORM_INVALID_ARGUMENT'],
    [401, 'expired', 'PLATFORM_UNAUTHENTICATED'],
    [403, 'denied', 'PLATFORM_ACCESS_DENIED'],
    [409, 'conflict', 'PLATFORM_VERSION_CONFLICT'],
  ])(
    'interprets HTTP %s as %s only with the platform response', async (status, result, code) => {
      request.mockRejectedValueOnce({ response: { status, data: { success: false, code } } });
      await expect(changeAccountPassword(payload, 'token')).resolves.toBe(result);
      request.mockRejectedValueOnce({ response: { status } });
      await expect(changeAccountPassword(payload, 'token')).resolves.toBe('unknown');
    },
  );

  it('requires an explicit not-committed marker to allow a later attempt', async () => {
    const failure = { status: 503, data: { success: false, code: 'PLATFORM_AUTHORITY_UNAVAILABLE' } };
    request.mockRejectedValueOnce({ response: { ...failure,
      data: { ...failure.data, data: { commitStatus: 'NOT_COMMITTED' } },
    } });
    await expect(changeAccountPassword(payload, 'token')).resolves.toBe('unavailable');
    request.mockRejectedValueOnce({ response: { ...failure,
      data: { ...failure.data, data: { commitStatus: 'UNKNOWN' } },
    } });
    await expect(changeAccountPassword(payload, 'token')).resolves.toBe('unknown');
    request.mockRejectedValueOnce({ response: failure });
    await expect(changeAccountPassword(payload, 'token')).resolves.toBe('unknown');
  });

  it('does not send the command again after losing the response', async () => {
    request.mockRejectedValueOnce(new Error('connection closed'));
    await expect(changeAccountPassword(payload, 'token')).resolves.toBe('unknown');
    expect(request).toHaveBeenCalledTimes(1);
  });
});
