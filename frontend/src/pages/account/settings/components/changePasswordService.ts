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
}): Promise<PasswordChangeResult> {
  try {
    const response = await request<PasswordChangeResponse>('/arte/auth/changePassword', {
      method: 'POST',
      data,
      skipErrorHandler: true,
    });
    return response?.success === true && response.data === true ? 'committed' : 'unknown';
  } catch (error) {
    const response = (error as HttpError | null)?.response;
    switch (response?.status) {
      case 400:
        return 'invalid';
      case 401:
        return 'expired';
      case 403:
        return 'denied';
      case 409:
        return 'conflict';
      case 503: {
        const payload = response.data;
        return payload?.success === false && payload.code === 'PLATFORM_AUTHORITY_UNAVAILABLE'
          && typeof payload.data === 'object' && payload.data?.commitStatus === 'NOT_COMMITTED'
          ? 'unavailable'
          : 'unknown';
      }
      default:
        return 'unknown';
    }
  }
}
