import {beforeEach, expect, it, vi} from 'vitest';
import {request} from '@umijs/max';
import * as api from './model';
import {readModelCommand, saveModelCommand} from '@/features/ainew/modelManagementState';

vi.mock('@umijs/max', () => ({request: vi.fn()}));
const scope = {tenantId: 'tenant', workspaceId: 'space'};
const context = {userId: 'user', scope};
const model = {
  resourceId: 'model',
  scope,
  name: '私有模型',
  createdBy: 'other',
  state: 'DRAFT',
  bindingId: null,
  version: 0,
  createdAt: 'now'
};
const answer = (data: unknown) => ({status: 200, data: {success: true, code: '200', desc: 'OK', data}});
const receipt = (value: unknown) => ({
  operationId: 'op',
  status: 1,
  delivery: 0,
  value,
  resultVersion: 1,
  acceptedAt: 'now',
  completedAt: 'now'
});
beforeEach(() => {
  vi.resetAllMocks();
  sessionStorage.clear();
  localStorage.clear();
});

it('uses the current scope and opaque cursor, preserving empty readable pages with continuation', async () => {
  vi.mocked(request).mockResolvedValue(answer({records: [], nextCursor: 'next'}));
  expect((await api.listManagedModels(scope)).body.data).toEqual({records: [], nextCursor: 'next'});
  expect(request).toHaveBeenCalledWith('/arte/ai-new/model-draft/listModelResources', expect.objectContaining({
    data: {
      scope,
      cursor: null,
      size: 20
    }, method: 'POST'
  }));
});
it('sends server filters with the continuation and rejects a mismatched returned state', async () => {
  const filter = {search: '精确模型', modelKind: 'TENANT', state: 'PUBLISHED'} as const;
  vi.mocked(request).mockResolvedValue(answer({records: [], nextCursor: 'after'}));
  await api.listManagedModels(scope, 'before', undefined, filter);
  expect(request).toHaveBeenCalledWith('/arte/ai-new/model-draft/listModelResources', expect.objectContaining({
    data: {scope, cursor: 'before', size: 20, ...filter},
  }));
  vi.mocked(request).mockResolvedValue(answer({records: [{...model, ownershipType: 'TENANT'}], nextCursor: null}));
  await expect(api.listManagedModels(scope, null, undefined, filter)).rejects.toMatchObject({code: 'INVALID_MODEL_RESPONSE'});
});
it('rejects cross-scope resources and duplicate identities', async () => {
  vi.mocked(request).mockResolvedValue(answer({
    records: [{...model, scope: {...scope, workspaceId: 'other'}}],
    nextCursor: null
  }));
  await expect(api.listManagedModels(scope)).rejects.toThrow();
  vi.mocked(request).mockResolvedValue(answer({records: [model, model], nextCursor: null}));
  await expect(api.listManagedModels(scope)).rejects.toThrow();
});
it('accepts workspace ownership in the response to a personal model filter', async () => {
  const personal = {...model, ownershipType: 'WORKSPACE'};
  vi.mocked(request).mockResolvedValue(answer({records: [personal], nextCursor: null}));
  expect((await api.listManagedModels(scope, null, undefined, {modelKind: 'PERSONAL'})).body.data.records)
    .toEqual([personal]);
});
it('keeps safe draft/credential fields only and rejects identity substitutions', async () => {
  vi.mocked(request).mockResolvedValue(answer({
    draft: null,
    credential: {
      resourceId: 'model',
      state: 'MISSING',
      version: 0,
      mayMaintain: false,
      token: 'must-not-escape',
      ciphertext: 'hidden'
    }
  }));
  expect(JSON.stringify((await api.getModelDraft(scope, 'model')).body.data)).not.toMatch(/must-not-escape|ciphertext|hidden/);
  await expect(api.getModelDraft(scope, 'other')).rejects.toThrow();
});
it('sends a private credential only in its dedicated request and keeps the caller key', async () => {
  const command = {
    kind: 'credential',
    key: 'same-key',
    request: {scope, resourceId: 'model', expectedVersion: 2}
  } as const;
  vi.mocked(request).mockResolvedValue(answer(receipt({
    resourceId: 'model',
    state: 'CONFIGURED',
    version: 3,
    mayMaintain: true
  })));
  await api.executeModelCommand(command, 'private-fixture-key');
  expect(request).toHaveBeenCalledWith('/arte/ai-new/model-draft/replaceModelCredential', expect.objectContaining({
    data: {...command.request, token: 'private-fixture-key'},
    headers: expect.objectContaining({'Idempotency-Key': 'same-key'}),
  }));
  expect(saveModelCommand(context, command)).toBe(true);
  expect(sessionStorage.getItem([...Object.keys(sessionStorage)][0]) ?? JSON.stringify(sessionStorage)).not.toContain('private-fixture-key');
  expect(readModelCommand(context).command).toEqual(command);
  expect(saveModelCommand(context, {
    ...command,
    request: {...command.request, token: 'private-fixture-key'}
  } as never)).toBe(false);
});
it('refuses missing or malformed credential input without transport', async () => {
  const command = {
    kind: 'credential',
    key: 'same-key',
    request: {scope, resourceId: 'model', expectedVersion: 2}
  } as const;
  await expect(api.executeModelCommand(command)).rejects.toThrow();
  await expect(api.executeModelCommand(command, 'invalid key')).rejects.toThrow();
  expect(request).not.toHaveBeenCalled();
});
it('uses ordinary creation without platform catalog endpoints or client-owned identities', async () => {
  vi.mocked(request).mockResolvedValue(answer(receipt(model)));
  await api.executeModelCommand({
    kind: 'create',
    key: 'create-key',
    request: {scope, name: '私有模型', modelKind: 'PERSONAL'}
  });
  expect(request).toHaveBeenCalledWith('/arte/ai-new/model-resource/createModelResource', expect.objectContaining({
    data: {
      scope,
      name: '私有模型', modelKind: 'PERSONAL'
    }
  }));
});
it('previews plans before a resource exists and submits one atomic initial draft request', async () => {
  const plan = {
    planRef: {type: 'model-plan', id: 'plan', version: 'v1'},
    displayName: '审核方案', connection: {type: 'connection', id: 'connection', version: 'v1'},
    remoteModel: 'fixture', features: ['TEXT_INPUT'], contextWindowTokens: 8192,
    rate: {type: 'rate', id: 'rate', version: 'v1'}, publishedAt: 'now', publishedBy: 'admin', catalogRevision: 7
  };
  vi.mocked(request).mockResolvedValueOnce(answer({records: [plan], catalogRevision: 7, nextCursor: null}));
  expect((await api.listModelCreationPlans(scope, 'PERSONAL')).body.data).toEqual([plan]);
  expect(request).toHaveBeenNthCalledWith(1, '/arte/ai-new/model-draft/listModelCreationPlans', expect.objectContaining({
    data: {scope, modelKind: 'PERSONAL', cursor: null, size: 100}
  }));
  const settings = {
    planRef: plan.planRef as api.ModelFields['planRef'],
    contextWindowTokens: 8192,
    maxOutputTokens: 512
  };
  const command = {
    kind: 'createDraft',
    key: 'first-draft',
    request: {scope, modelKind: 'PERSONAL', name: model.name, settings}
  } as const;
  const draft = {
    resource: {type: 'model', resourceId: model.resourceId, tenantId: scope.tenantId},
    name: model.name, scope, settings, plan, version: 1, updatedAt: 'now'
  };
  const created = {...model, ownershipType: 'WORKSPACE', allowedActions: ['model:edit']};
  vi.mocked(request).mockResolvedValueOnce(answer(receipt({model: created, draft})));
  expect(await api.executeModelCommand(command)).toMatchObject({value: {model: created}});
  expect(request).toHaveBeenNthCalledWith(2, '/arte/ai-new/model-draft/createModelDraft', expect.objectContaining({
    data: command.request, headers: expect.objectContaining({'Idempotency-Key': command.key}),
  }));
  expect(request).toHaveBeenCalledTimes(2);
  vi.mocked(request).mockResolvedValueOnce(answer(receipt({model: {...created, resourceId: 'other'}, draft})));
  await expect(api.executeModelCommand(command)).rejects.toMatchObject({code: 'INVALID_MODEL_RESPONSE'});
});
it('requires each permission decision to match its requested target and order', async () => {
  const checks = api.MODEL_ACTIONS.map(action => ({
    target: {scope, resourceType: 'model', resourceId: 'model'},
    action,
    allowed: true,
    reason: 'ALLOWED',
    checkedAt: 'now'
  }));
  vi.mocked(request).mockResolvedValue(answer(checks));
  expect((await api.checkModelActions(scope, 'model')).has('model:publish')).toBe(true);
  vi.mocked(request).mockResolvedValue(answer([...checks].reverse()));
  await expect(api.checkModelActions(scope, 'model')).rejects.toThrow();
});
it('queries the original validation identity and compares publication references by fields', async () => {
  vi.mocked(request).mockResolvedValue(answer({
    validationId: 'other-validation', resourceId: 'model', draftVersion: 1, credentialVersion: 1,
    state: 'SUCCEEDED', code: 'MODEL_FOUND', expiresAt: 'now', checkedAt: 'now'
  }));
  await expect(api.getModelValidation(scope, 'original-validation')).rejects.toThrow();
  const binding = {version: 'v1', id: 'personal-binding', type: 'binding'};
  vi.mocked(request).mockResolvedValue(answer({
    binding,
    valid: true,
    reason: 'VALID',
    maxOutputTokens: 512
  }));
  expect((await api.getPublicationStatus(scope, 'model', binding)).body.data.reason).toBe('VALID');
  await expect(api.getPublicationStatus(scope, 'model', {...binding, version: 'v2'})).rejects.toThrow();
});
it('isolates command recovery by user and scope and blocks corrupted records', () => {
  const command = {kind: 'create', key: 'same-key', request: {scope, name: '私有模型', modelKind: 'PERSONAL'}} as const;
  saveModelCommand(context, command);
  expect(readModelCommand({...context, userId: 'other'}).command).toBeNull();
  expect(readModelCommand({...context, scope: {...scope, workspaceId: 'other'}}).command).toBeNull();
  const key = sessionStorage.key(0)!;
  sessionStorage.setItem(key, '{bad');
  expect(readModelCommand(context).blocked).toBe(true);
});


it('loads reviewed plans without a saved draft and rejects a repeated continuation cursor', async () => {
  vi.mocked(request).mockResolvedValue(answer({records: [], catalogRevision: 7, nextCursor: 'same-cursor'}));
  await expect(api.listPublicationOptions(scope, 'new-model')).rejects.toThrow();
  expect(request).toHaveBeenCalledTimes(2);
  expect(request).toHaveBeenNthCalledWith(1, '/arte/ai-new/model-draft/listReviewedModelPlans', expect.objectContaining({
    data: {scope, resourceId: 'new-model', cursor: null, size: 100}
  }));
});

it('rejects a reviewed catalog revision change between pages instead of publishing a mixed plan list', async () => {
  vi.mocked(request).mockResolvedValueOnce(answer({records: [], catalogRevision: 7, nextCursor: 'next'}))
    .mockResolvedValueOnce(answer({records: [], catalogRevision: 8, nextCursor: null}));
  await expect(api.listPublicationOptions(scope, 'model')).rejects.toMatchObject({code: 'MODEL_PLAN_REVISION_CHANGED'});
});

it('reads scoped creation choices from the server and rejects malformed permission snapshots', async () => {
  vi.mocked(request).mockResolvedValue(answer(['PERSONAL']));
  expect((await api.getModelCreationOptions(scope)).body.data).toEqual(['PERSONAL']);
  expect(request).toHaveBeenLastCalledWith('/arte/ai-new/model-resource/getModelCreationOptions', expect.objectContaining({data: {scope}}));
  vi.mocked(request).mockResolvedValue(answer(['ADMIN']));
  await expect(api.getModelCreationOptions(scope)).rejects.toThrow();
});
