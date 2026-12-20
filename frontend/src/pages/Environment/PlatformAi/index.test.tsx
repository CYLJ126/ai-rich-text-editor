import React from 'react';
import {render, screen} from '@testing-library/react';
import {expect, it, vi} from 'vitest';
import {getConfigurationCapabilities} from '@/services/platform/ai';
import {getEgressPolicy, updateEgressPolicy} from '@/services/platform/modelEgress';
import PlatformAiPage from './index';

vi.mock('@umijs/max', () => ({useModel: () => ({initialState: {currentUser: {id: 'reader'}}}), request: vi.fn()}));
vi.mock('@/services/platform/ai', () => ({getConfigurationCapabilities: vi.fn()}));
vi.mock('@/services/platform/modelEgress', async original => ({
  ...(await original<typeof import('@/services/platform/modelEgress')>()),
  getEgressPolicy: vi.fn(),
  updateEgressPolicy: vi.fn(),
}));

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
