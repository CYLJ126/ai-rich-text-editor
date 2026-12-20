import {beforeEach, expect, it, vi} from 'vitest';
import {AiApiError, postResult} from '@/services/arte-ai/request';
import {getModelPlans, publishModelPlan, setModelPlanEnabled} from './modelPlan';
import {managedPlan, planAudience, planCommand, planTenantId} from '@root/tests/fixtures/modelPlan';

vi.mock('@umijs/max', () => ({request: vi.fn()}));
vi.mock('@/services/arte-ai/request', async original => ({
  ...(await original<typeof import('@/services/arte-ai/request')>()),
  postResult: vi.fn()
}));
type TestCatalog = {version: number; initialized: boolean; plans: typeof managedPlan[]};
const scoped = (version: string) => /^v[1-9][0-9]*$/.test(version) ? `${version}-t-${'a'.repeat(64)}` : version;
function tenantCatalog(view: TestCatalog) {
  const plans = view.plans.map(plan => ({
    ...plan, planRef: {...plan.planRef, version: scoped(plan.planRef.version)},
    rate: {...plan.rate, version: scoped(plan.rate.version)},
  }));
  return {...view, tenantId: planTenantId, plans,
    audiences: plans.map(plan => ({planRef: plan.planRef, audience: planAudience}))};
}
const response = (data: TestCatalog | ({value: TestCatalog} & Record<string, unknown>)) => ({
  httpStatus: 200,
  body: {success: true as const, code: '200', desc: 'OK', data: 'value' in data
    ? {...data, value: tenantCatalog(data.value)} : tenantCatalog(data)}
});
const receipt = () => ({
  operationId: 'operation', status: 1, delivery: 0, resultVersion: 2, acceptedAt: 'now', completedAt: 'now',
  value: {version: 2, initialized: true, plans: [managedPlan]}
});
beforeEach(() => vi.resetAllMocks());

it('sends exact decimal strings, a fixed connection and the original key without file model references', async () => {
  vi.mocked(postResult).mockResolvedValue(response(receipt()));
  await publishModelPlan(planCommand, 'original-key', planTenantId);
  expect(postResult).toHaveBeenCalledWith('publishModelPlan', planCommand, undefined, 'original-key', '/arte/tenant/arte-company/ai');
});
it('rejects injected secrets and floating or negative prices before transport', async () => {
  for (const extra of [{apiKey: 'secret'}, {inputPerMillion: 0.1}, {outputPerMillion: '-1'}, {inputPerMillion: '1e-8'}]) {
    await expect(publishModelPlan({
      ...planCommand,
      settings: {...planCommand.settings, ...extra}
    } as typeof planCommand, 'original-key', planTenantId)).rejects.toThrow();
  }
  expect(postResult).not.toHaveBeenCalled();
});
it('treats mismatching returned model, connection, price or version as uncertain', async () => {
  for (const extra of [{remoteModel: 'different'}, {inputPerMillion: '1'}, {
    connection: {
      ...managedPlan.connection,
      version: 'db-v99'
    }
  },
    {planRef: {...managedPlan.planRef, version: 'db-v99'}}, {rate: {...managedPlan.rate, version: 'db-v99'}}]) {
    const wrong = receipt();
    wrong.value.plans = [{...managedPlan, ...extra}];
    vi.mocked(postResult).mockResolvedValueOnce(response(wrong));
    await expect(publishModelPlan(planCommand, 'original-key', planTenantId)).rejects.toMatchObject({
      httpStatus: 200,
      code: 'INVALID_MODEL_PLAN_RESPONSE'
    });
  }
});
it('compares normalized decimal strings without floating point conversion', async () => {
  const value = receipt();
  value.value.plans[0] = {...managedPlan, inputPerMillion: '1', outputPerMillion: '2.123456789012345678'};
  vi.mocked(postResult).mockResolvedValue(response(value));
  await publishModelPlan({
    ...planCommand,
    settings: {...planCommand.settings, inputPerMillion: '01.00'}
  }, 'original-key', planTenantId);
});
it('rejects malformed or inconsistent directory data instead of presenting an empty list', async () => {
  vi.mocked(postResult).mockResolvedValue(response({version: 0, initialized: true, plans: []}));
  await expect(getModelPlans(undefined, planTenantId)).rejects.toMatchObject({code: 'INVALID_MODEL_PLAN_RESPONSE'});
});
it('returns a valid empty database catalog and preserves permission failures', async () => {
  vi.mocked(postResult).mockResolvedValueOnce(response({version: 0, initialized: false, plans: []}));
  expect((await getModelPlans(undefined, planTenantId)).plans).toEqual([]);
  const denied = new AiApiError(403, {});
  vi.mocked(postResult).mockRejectedValueOnce(denied);
  await expect(getModelPlans(undefined, planTenantId)).rejects.toBe(denied);
});
it('reads large valid historical prices without applying the new form input limit', async () => {
  vi.mocked(postResult).mockResolvedValue(response({
    version: 2, initialized: true,
    plans: [{...managedPlan, inputPerMillion: '123456789012345678901234567890'}]
  }));
  expect((await getModelPlans(undefined, planTenantId)).plans[0].inputPerMillion).toBe('123456789012345678901234567890');
});

it('accepts a new plan version that reuses its exact rate after an unrelated global revision', async () => {
  const original = {...managedPlan, inputPerMillion: planCommand.settings.inputPerMillion};
  vi.mocked(postResult).mockResolvedValue(response({
    operationId: 'revision-seven', status: 1, delivery: 0,
    resultVersion: 7, acceptedAt: 'now', completedAt: 'now', value: {
      version: 7, initialized: true,
      plans: [original, {
        ...original,
        planRef: {...original.planRef, version: 'v2'},
        contextWindowTokens: 16384,
        catalogRevision: 7
      }]
    }
  }));
  await publishModelPlan({
    expectedVersion: 6, audience: planAudience,
    settings: {...planCommand.settings, contextWindowTokens: 16384}
  }, 'same-rate-key', planTenantId);
});
it('does not accept an undeclared or missing tool capability in a successful response', async () => {
  vi.mocked(postResult).mockResolvedValue(response(receipt()));
  await expect(publishModelPlan({...planCommand, settings: {...planCommand.settings, toolCalls: true}}, 'tool-key', planTenantId))
    .rejects.toMatchObject({code: 'INVALID_MODEL_PLAN_RESPONSE'});
});

it('requires the new version to be the only enabled version of its family when retirement was requested', async () => {
  const command = {...planCommand, expectedVersion: 2, retireOtherVersions: true};
  const newPlan = {...managedPlan, catalogRevision: 3, planRef: {...managedPlan.planRef, version: 'v2'}};
  const otherPlan = {
    ...managedPlan,
    planRef: {...managedPlan.planRef, id: 'reviewed-other'},
    rate: {...managedPlan.rate, id: 'reviewed-other'}
  };
  const value = {
    ...receipt(),
    resultVersion: 3,
    value: {version: 3, initialized: true, plans: [managedPlan, newPlan, otherPlan]}
  };
  vi.mocked(postResult).mockResolvedValueOnce(response(value));
  await expect(publishModelPlan(command, 'replacement-key', planTenantId)).rejects.toMatchObject({code: 'INVALID_MODEL_PLAN_RESPONSE'});
  value.value.plans[0] = {...managedPlan, enabled: false};
  vi.mocked(postResult).mockResolvedValueOnce(response(value));
  await publishModelPlan(command, 'replacement-key', planTenantId);
  expect(postResult).toHaveBeenLastCalledWith('publishModelPlan', command, undefined, 'replacement-key', '/arte/tenant/arte-company/ai');
});

it('requires the exact plan version and requested state in the command receipt', async () => {
  const command = {expectedVersion: 2, planRef: {...managedPlan.planRef, version: scoped(managedPlan.planRef.version)}, enabled: false};
  const value = {
    ...receipt(), resultVersion: 3,
    value: {version: 3, initialized: true, plans: [{...managedPlan, enabled: false}]}
  };
  vi.mocked(postResult).mockResolvedValueOnce(response(value));
  await setModelPlanEnabled(command, 'retire-v1', planTenantId);
  expect(postResult).toHaveBeenCalledWith('setModelPlanEnabled', command, undefined, 'retire-v1', '/arte/tenant/arte-company/ai');
  vi.mocked(postResult).mockResolvedValueOnce(response({...value, value: {...value.value, plans: [managedPlan]}}));
  await expect(setModelPlanEnabled(command, 'retire-v1', planTenantId)).rejects.toMatchObject({code: 'INVALID_MODEL_PLAN_RESPONSE'});
  vi.mocked(postResult).mockResolvedValueOnce(response({
    ...value, value: {
      ...value.value, plans: [
        managedPlan, {
          ...managedPlan,
          enabled: false,
          catalogRevision: 3,
          planRef: {...managedPlan.planRef, version: 'v2'}
        }
      ]
    }
  }));
  await expect(setModelPlanEnabled(command, 'retire-v1', planTenantId)).rejects.toMatchObject({code: 'INVALID_MODEL_PLAN_RESPONSE'});
});
