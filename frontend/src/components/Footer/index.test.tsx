import { cleanup, render, screen } from '@testing-library/react';
import { afterEach, it, vi } from 'vitest';
import { IcpFiling } from './index';

const number = 'TEST-ICP';
const domains = 'example.com, WWW.EXAMPLE.COM ,';

afterEach(() => {
  cleanup();
  vi.restoreAllMocks();
  vi.unstubAllGlobals();
});

it.each([
  ['localhost', { number, domains: 'localhost,127.0.0.1' }, true],
  ['127.0.0.1', { number, domains: 'localhost,127.0.0.1' }, true],
  ['localhost', { number, domains }, false],
  ['example.com', { number, domains }, true],
  ['www.example.com', { number: ` ${number} `, domains }, true],
  ['other.example.com', { number, domains }, false],
  ['example.com.invalid', { number, domains }, false],
  ['example.com', { number, domains: 'https://example.com' }, false],
  ['example.com', { number, domains: ' , ' }, false],
  ['example.com', { number: '  ', domains }, false],
  ['example.com', {}, false],
  ['example.com', undefined, false],
] as const)('备案号显示规则 %s %j', (hostname, config, visible) => {
  vi.stubGlobal('__ARTE_ICP__', config);
  vi.spyOn(window.location, 'hostname', 'get').mockReturnValue(hostname);
  render(<IcpFiling />);
  const link = screen.queryByRole('link');
  if (visible) {
    expect(link).toHaveTextContent(number);
    expect(link).toHaveAttribute('href', 'https://beian.miit.gov.cn/');
    expect(link).toHaveAttribute('target', '_blank');
  } else {
    expect(link).toBeNull();
  }
});
