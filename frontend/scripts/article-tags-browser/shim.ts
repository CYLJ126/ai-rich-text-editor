import {useState as useStateValue} from 'react';

const params = new URLSearchParams(location.search);
export const fixtureUser = params.get('user') ?? 'alice';
export const history = {
  listen: () => () => {
  }
};
export const getLocale = () => 'zh-CN';
export const useIntl = () => ({
  formatMessage: (value: { id: string; defaultMessage?: string }) =>
    value.defaultMessage ?? value.id
});
export const useModel = () => ({initialState: {currentUser: {id: fixtureUser}}});
export const useLocation = () => location;
export const useSearchParams = () => useStateValue(params);

interface RequestOptions {
  method?: string;
  headers?: Record<string, string>;
  data?: unknown;
  signal?: AbortSignal;
  getResponse?: boolean;
}

export async function request(path: string, options: RequestOptions = {}) {
  const response = await fetch(path, {
    method: options.method ?? 'GET',
    headers: {...options.headers, 'X-Fixture-User': fixtureUser},
    body: options.data === undefined ? undefined : JSON.stringify(options.data),
    signal: options.signal,
  });
  const data = await response.json();
  return options.getResponse ? {status: response.status, data} : data;
}

export const getIntl = useIntl;
export const getAllLocales = () => ['zh-CN'];
export const setLocale = () => {
};
