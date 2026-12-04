import { request } from '@umijs/max';

type PasswordChangeResult =
  | 'committed'
  | 'expired'
  | 'invalid'
  | 'denied'
  | 'conflict'
  | 'unavailable'
  | 'unknown';

type PasswordChangeResponse = {
  success?: boolean;
  code?: string;
  data?: boolean | { commitStatus?: string };
};

type HttpError = { response?: { status?: number; data?: PasswordChangeResponse } };

export async function changeAccountPassword(data: {
  userName: string;
  oldPassword: string;
  newPassword: string;
}, sessionToken: string | null): Promise<PasswordChangeResult> {
  try {
    const response = await request<PasswordChangeResponse>('/arte/auth/changePassword', {
      method: 'POST',
      data,
      headers: { Authorization: sessionToken === null ? '' : `Bearer ${sessionToken}` },
      skipErrorHandler: true,
    });
    return response?.success === true && response.data === true ? 'committed' : 'unknown';
  } catch (error) {
    const response = (error as HttpError | null)?.response;
    const payload = response?.data;
    if (payload?.success !== false) return 'unknown';
    switch (`${response?.status}:${payload.code}`) {
      case '400:PLATFORM_INVALID_ARGUMENT':
        return 'invalid';
      case '401:PLATFORM_UNAUTHENTICATED':
        return 'expired';
      case '403:PLATFORM_ACCESS_DENIED':
        return 'denied';
      case '409:PLATFORM_VERSION_CONFLICT':
        return 'conflict';
      case '503:PLATFORM_AUTHORITY_UNAVAILABLE':
        return typeof payload.data === 'object' && payload.data?.commitStatus === 'NOT_COMMITTED'
          ? 'unavailable'
          : 'unknown';
      default:
        return 'unknown';
    }
  }
}
