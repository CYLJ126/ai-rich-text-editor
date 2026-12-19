import { act, fireEvent, render, screen } from '@testing-library/react';
import { beforeEach, expect, it, vi } from 'vitest';
import UserForm from './UserForm';

const mocks = vi.hoisted(() => ({
  addUser: vi.fn(),
  navigate: vi.fn(),
  success: vi.fn().mockResolvedValue(undefined),
  error: vi.fn().mockResolvedValue(undefined),
}));

vi.mock('react-router-dom', () => ({
  useNavigate: () => mocks.navigate,
  useSearchParams: () => [new URLSearchParams()],
}));
vi.mock('@/services/ant-design-pro/rbac', () => ({
  addUser: mocks.addUser,
  getUserByName: vi.fn(),
  updateUser: vi.fn(),
}));
vi.mock('@/components', () => ({ JsonEditor: () => null }));
vi.mock('@/components/DynamicIcon', () => ({ IconPicker: () => null }));
vi.mock('antd', async (importOriginal) => ({
  ...(await importOriginal<typeof import('antd')>()),
  message: { success: mocks.success, error: mocks.error },
}));

beforeEach(() => {
  vi.clearAllMocks();
});

async function submitNewUser() {
  render(<UserForm />);
  fireEvent.change(screen.getByPlaceholderText('请输入用户名'), { target: { value: 'new_user' } });
  fireEvent.change(screen.getByPlaceholderText('请输入手机号'), { target: { value: '13800000000' } });
  fireEvent.change(screen.getByPlaceholderText('请输入邮箱地址'), { target: { value: 'new@example.com' } });
  await act(async () => {
    fireEvent.click(screen.getByRole('button', { name: '创建 (Ctrl+S)' }));
  });
  expect(mocks.addUser).toHaveBeenCalledTimes(1);
}

it('shows one success message and returns to the user list after creation', async () => {
  mocks.addUser.mockResolvedValueOnce(true);
  await submitNewUser();

  expect(mocks.success).toHaveBeenCalledExactlyOnceWith('创建用户成功');
  expect(mocks.navigate).toHaveBeenCalledExactlyOnceWith('/Administration/UserManagement');
});

it('shows the failure message without a success message when creation fails', async () => {
  mocks.addUser.mockResolvedValueOnce(false);
  await submitNewUser();

  expect(mocks.error).toHaveBeenCalledExactlyOnceWith('创建用户失败');
  expect(mocks.success).not.toHaveBeenCalled();
});
