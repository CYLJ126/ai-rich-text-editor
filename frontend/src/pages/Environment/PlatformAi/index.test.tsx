import React from 'react';
import {cleanup, fireEvent, render, screen, waitFor} from '@testing-library/react';
import {afterEach, expect, it, vi} from 'vitest';
import {getConfigurationCapabilities} from '@/services/platform/ai';
import {getEgressPolicy, updateEgressPolicy} from '@/services/platform/modelEgress';
import PlatformAiPage from './index';

vi.mock('@umijs/max', () => ({
  useModel: () => ({initialState: {currentUser: {id: 'reader'}}}),
  history: {block: vi.fn(() => () => {})}, request: vi.fn(),
}));
vi.mock('@/services/platform/ai', () => ({getConfigurationCapabilities: vi.fn()}));
vi.mock('@/services/platform/modelEgress', async original => ({
  ...(await original<typeof import('@/services/platform/modelEgress')>()),
  getEgressPolicy: vi.fn(),
  updateEgressPolicy: vi.fn(),
}));

afterEach(() => {
  cleanup();
  vi.resetAllMocks();
});

it('allows an authorized operator to read the platform policy without offering a write action', async () => {
  vi.mocked(getConfigurationCapabilities).mockResolvedValue({
    available: true, manageConnections: false, managePlans: false, manageDefaultTemplate: false,
    manageEgress: false, viewEgress: true,
  });
  vi.mocked(getEgressPolicy).mockResolvedValue({version: 3, origins: ['https://fixture.example']});
  render(<PlatformAiPage/>);
  await screen.findByText('当前策略版本 3 · 1 个 origin');
  const policy = screen.getByRole('textbox', {name: '模型出口 origin 白名单'});
  expect(policy).toHaveAttribute('readonly');
  expect(policy).toHaveValue('https://fixture.example');
  expect(screen.queryByRole('button', {name: '保存策略'})).not.toBeInTheDocument();
  expect(updateEgressPolicy).not.toHaveBeenCalled();
});

it('lets an authorized maintainer save a platform policy from the independent page', async () => {
  vi.mocked(getConfigurationCapabilities).mockResolvedValue({
    available: true, manageConnections: false, managePlans: false, manageDefaultTemplate: false,
    manageEgress: true, viewEgress: true,
  });
  const origins = ['https://fixture.example'];
  vi.mocked(getEgressPolicy).mockResolvedValueOnce({version: 0, origins: []}).mockResolvedValue({version: 1, origins});
  vi.mocked(updateEgressPolicy).mockResolvedValue({version: 1, origins});
  render(<PlatformAiPage/>);
  const editor = await screen.findByRole('textbox', {name: '模型出口 origin 白名单'});
  await waitFor(() => expect(editor).toBeEnabled());
  fireEvent.change(editor, {target: {value: origins[0]}});
  fireEvent.click(screen.getByRole('button', {name: '保存策略'}));
  fireEvent.click(await screen.findByRole('button', {name: '确认保存'}));
  expect(await screen.findByText('策略版本 1 已保存。')).toBeInTheDocument();
  expect(updateEgressPolicy).toHaveBeenCalledWith({expectedVersion: 0, origins}, expect.any(String));
});
