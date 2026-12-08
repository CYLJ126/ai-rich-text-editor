import {useSyncExternalStore} from 'react';
export {Navigate, Link, Outlet, useNavigate} from 'react-router-dom';

declare global {
  interface Window {
    performanceUser: {id: string};
  }
}

const locale = {formatMessage: ({defaultMessage, id}: {defaultMessage?: string; id?: string}) => defaultMessage ?? id ?? ''};
export const getLocale = () => 'zh-CN';
export const getIntl = () => locale;
export const useIntl = getIntl;
export const useModel = (name: string) => name === '@@initialState'
  ? {initialState: {currentUser: window.performanceUser}} : {};
export const useLocation = () => window.location;
function subscribe(onChange: () => void) {
  window.addEventListener('popstate', onChange);
  return () => window.removeEventListener('popstate', onChange);
}
function navigate(url: string, replace = false, state?: unknown) {
  if (replace) window.history.replaceState(state, '', url);
  else window.history.pushState(state, '', url);
  window.dispatchEvent(new PopStateEvent('popstate'));
}
export const history = {get location() { return window.location; }, push: navigate, replace: (url: string) => navigate(url, true)};
export function useSearchParams() {
  const search = useSyncExternalStore(subscribe, () => window.location.search);
  return [new URLSearchParams(search), (params: URLSearchParams, options?: {replace?: boolean; state?: unknown}) =>
    navigate(window.location.pathname + '?' + params.toString(), options?.replace, options?.state)] as const;
}

export async function request(path: string, options: {
  method?: string; headers?: Record<string, string>; params?: Record<string, string>;
  data?: unknown; signal?: AbortSignal; getResponse?: boolean; validateStatus?: (status: number) => boolean;
} = {}) {
  const url = new URL(path, window.location.origin);
  if (url.origin !== window.location.origin || !url.pathname.startsWith('/arte/')) throw new Error('Expected local ARTE API');
  for (const [name, value] of Object.entries(options.params ?? {})) {
    if (value !== undefined && value !== null) url.searchParams.set(name, value);
  }
  const token = localStorage.getItem('user_token');
  const response = await fetch(url, {
    method: options.method ?? 'GET',
    headers: {'Content-Type': 'application/json', Authorization: 'Bearer ' + token, ...options.headers},
    body: options.data === undefined ? undefined : JSON.stringify(options.data),
    signal: options.signal,
  });
  const body = await response.json();
  if (!(options.validateStatus ?? (status => status < 400))(response.status)) throw new Error(body.desc ?? 'Request failed');
  return options.getResponse ? {status: response.status, data: body, headers: response.headers} : body;
}

export const getAllLocales = () => ['zh-CN'];
export const setLocale = () => undefined;
