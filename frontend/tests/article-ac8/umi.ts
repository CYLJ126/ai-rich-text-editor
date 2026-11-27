/** 仅替换 Umi 传输和全局壳，业务路由与文章组件使用生产代码。 */
export const getLocale = () => 'zh-CN';
export const useIntl = () => ({
  formatMessage: ({defaultMessage, id}: {
    defaultMessage?: string;
    id: string
  }) => defaultMessage ?? id
});
export const getIntl = useIntl;
export const getAllLocales = () => ['zh-CN'];
export const setLocale = () => undefined;
export const useModel = (name: string) => name === '@@initialState'
  ? {initialState: {currentUser: {id: localStorage.getItem('user_token')}}} : {};
export const history = {push: (path: string) => location.assign(path)};
export const Link = 'a';
export const useAccess = () => ({});
export const useLocation = () => location;
export const useRequest = () => ({});
export const getDvaApp = () => undefined;

export async function request<T>(url: string, options: {
  method?: string;
  headers?: Record<string, string>;
  data?: unknown;
  signal?: AbortSignal;
  getResponse?: boolean;
}) {
  const response = await fetch(url, {
    method: options.method,
    headers: {...options.headers, 'X-Fixture-Account': localStorage.getItem('user_token') ?? ''},
    body: options.data === undefined ? undefined : JSON.stringify(options.data),
    signal: options.signal,
  });
  const data: T = await response.json();
  return options.getResponse ? {response, status: response.status, data} : data;
}
