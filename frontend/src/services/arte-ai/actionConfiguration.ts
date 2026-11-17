import {type AiRequestOptions, postResult, requireIdempotencyKey} from './request';
import type {AiScope, DefinitionRef} from './types';

export type ActionOverride = number | boolean | string;

export interface ActionField {
  title: string;
  kind: 'INTEGER' | 'BOOLEAN' | 'TEXT';
  defaultValue: ActionOverride;
  min: number;
  max: number;
}

export interface ActionRevisionRef {
  presetId: string;
  presetRevision: string;
}

export type MessageRole = 'SYSTEM' | 'USER';
export type MessageField = 'system' | 'user';

export interface PersonalMessageTemplate {
  languageVersion: string;
  system?: string;
  user?: string;
}

export interface TemplateIssue {
  code: string;
  field: string;
  role?: MessageRole | null;
  variable?: string | null;
  start?: number | null;
  end?: number | null;
}

export interface TemplateEditorContract {
  languageVersion: string;
  editableRoles: MessageRole[];
  defaultMessages: Record<MessageField, string>;
  fixedSystemSuffix: string;
  variables: {
    key: string; label: string; description: string; valueType: string; allowedRoles: MessageRole[];
    encoding: 'TEXT' | 'JSON'; requiredWhen: 'ALWAYS' | 'NEVER' | 'CONTEXT_ENABLED' | 'INPUT_PRESENT';
    emptyValue: unknown; maxOccurrences: number;
  }[];
  maxCharactersPerMessage: number;
  maxPlaceholdersPerMessage: number;
}

export interface ActionRevision {
  ref: ActionRevisionRef;
  definitionRef: DefinitionRef;
  overrides: Record<string, ActionOverride>;
  messageTemplate?: PersonalMessageTemplate;
}

export type ActionSelection = 'SYSTEM_DEFAULT' | 'PERSONAL';
export type ActionVersionFilter = ActionSelection | 'UNAVAILABLE';

export interface ActionActive {
  selection: ActionSelection;
  definitionRef: DefinitionRef;
  ref: ActionRevisionRef | null;
  available: boolean;
  enabled?: boolean;
}

interface ActionPage<T> {
  records: T[];
  nextCursor: string | null;
}

export interface ActionSummary {
  entryId: string;
  title: string;
  active: ActionActive;
  configurationVersion?: string;
}

export interface ActionConfiguration {
  definition: {
    definitionRef: DefinitionRef;
    title: string;
    fields: Record<string, ActionField>;
    ranges: { lower: string; upper: string }[];
  };
  configurationVersion: string;
  active: ActionActive;
  history: ActionPage<ActionRevision>;
  activeRevision?: ActionRevision | null;
  templateEditor?: TemplateEditorContract;
}

export interface ActionConfigurationReceipt {
  operationKey: string;
  configurationVersion: string;
  active: ActionActive;
  savedRevision: ActionRevision | null;
}

export function listActionConfigurations(scope: AiScope, cursor: string | null, options?: AiRequestOptions,
                                         filters?: {keyword?: string; versionFilter?: ActionVersionFilter}) {
  return postResult<ActionPage<ActionSummary>>('action/listConfigurations', {scope, cursor, ...filters}, options);
}

export function getActionConfiguration(scope: AiScope, entryId: string, cursor: string | null, options?: AiRequestOptions) {
  return postResult<ActionConfiguration>('action/getConfiguration', {scope, entryId, cursor}, options);
}

export function actionConfigurationReceipt(scope: AiScope, entryId: string, operationKey: string, options?: AiRequestOptions) {
  return postResult<ActionConfigurationReceipt>('action/configurationReceipt', {scope, entryId, operationKey}, options);
}

export const ACTION_CONFIGURATION_CHANGED = 'arte-action-configuration-changed';

export function writeActionConfiguration(path: 'saveRevision' | 'setActiveRevision' | 'setEnabled', input: object,
                                         key: string, options?: AiRequestOptions) {
  return postResult<ActionConfigurationReceipt>(`action/${path}`, input, options, requireIdempotencyKey(key));
}

export function validateActionTemplate(input: {
  scope: AiScope; entryId: string; definitionRef: DefinitionRef;
  overrides: Record<string, ActionOverride>; messageTemplate?: PersonalMessageTemplate;
}, options?: AiRequestOptions) {
  return postResult<{valid: boolean; issues: TemplateIssue[]}>('action/validateTemplate', input, options);
}
