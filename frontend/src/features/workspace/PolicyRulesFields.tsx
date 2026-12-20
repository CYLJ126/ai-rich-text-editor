import React from 'react';
import {Button, Card, Checkbox, Flex, Form, type FormInstance, Select, Switch, Typography} from 'antd';
import type {PolicyConnectionOptions} from '@/services/platform/policy';
import {
  creationResourceOptions,
  type PolicyFormValues,
  resourceOptions,
  roleOptions,
  targetOptions
} from './policyForm';

export default function PolicyRulesFields({form, directory, tenant, example}: {
  form: FormInstance<PolicyFormValues>;
  directory?: PolicyConnectionOptions;
  tenant: boolean;
  example?: () => void;
}) {
  const creationTypes = Form.useWatch('allowedCreationTypes', form) ?? [];
  const customTypes = [...new Set<string>(creationTypes)]
    .filter(value => !creationResourceOptions.some(option => option.value === value))
    .map(value => ({value, label: value}));
  const creationOptions = [...creationResourceOptions, ...customTypes];
  const deliveryOptions = [...resourceOptions, ...customTypes];
  const options = (values: string[] | undefined) => values?.map(value => ({value}));
  return <Flex vertical gap={12}>
    <Card size="small" title={tenant ? 'AI 相关配置' : 'AI 与外部连接'}>
      <Typography.Paragraph type="secondary">
        常用选项来自当前可读的审核目录。高级输入可手动添加精确标识，空名单表示禁止。
      </Typography.Paragraph>
      {example && <Button onClick={example}>填入 DeepSeek 个人凭据规则</Button>}
      <Form.Item name="personalCredentialsAllowed" label="允许个人凭据" valuePropName="checked"
                 extra="租户和空间都允许时，模型才可以用个人凭据调用符合政策的连接。">
        <Switch aria-label="允许个人凭据"/>
      </Form.Item>

      <Form.Item name="workspaceCredentialsAllowed" label="允许空间共用凭据" valuePropName="checked"
                 extra="租户和空间均须允许，凭据责任人还须批准指定模型当前的密钥代次。">
        <Switch aria-label="允许空间共用凭据"/>
      </Form.Item>
      <Form.Item name="allowedProtocols" label="允许的协议"
                 extra="填写协议标识，例如 chat-completions-sse。空列表表示全部禁止。">
        <Select aria-label="允许的协议" mode="tags" tokenSeparators={[',', '，']}
                options={options(directory?.protocols)}/>
      </Form.Item>

      <Form.Item name="allowedProviders" label="允许的供应商" extra="填写供应商标识，例如 deepseek。">
        <Select aria-label="允许的供应商" mode="tags" tokenSeparators={[',', '，']}
                options={options(directory?.providers)}/>
      </Form.Item>

      <Form.Item name="allowedDestinations" label="允许的目的地主机"
                 extra="填写连接中的主机名，例如 api.deepseek.com；不包含 https://、端口或路径。">
        <Select aria-label="允许的目的地主机" mode="tags" tokenSeparators={[',', '，']}
                options={options(directory?.hosts)}/>
      </Form.Item>

      <Form.Item name="guestAiAllowed" label="允许访客 AI" valuePropName="checked"
                 extra="这项政策上限不代替模型与 AI 使用授权。">
        <Switch aria-label="允许访客 AI"/>
      </Form.Item>
    </Card>
    <Card size="small" title="资源创建">
      {tenant && <Form.Item name="membersMayCreateWorkspace" label="允许成员创建工作空间" valuePropName="checked">
        <Switch aria-label="允许成员创建工作空间"/>
      </Form.Item>}
      <Form.Item name="allowedCreationTypes" label="允许创建的资源类型">
        <Select aria-label="允许创建的资源类型" mode="tags" options={creationOptions}/>
      </Form.Item>
      <Typography.Paragraph>额外创建角色补充基础角色规则，只能关联已允许创建的资源类型。</Typography.Paragraph>

      <Form.List name="extraRoles">{(fields, {add, remove}) =>
        <Flex vertical gap={8}>
          {fields.map(field =>
            <Flex key={field.key} gap={8} wrap align="start">

              <Form.Item name={[field.name, 'resourceType']} label="资源类型" rules={[{required: true}]}>
                <Select aria-label={`额外创建资源 ${field.name + 1}`} options={creationOptions}
                        style={{minWidth: 150}}/>
              </Form.Item>

              <Form.Item name={[field.name, 'roles']} label="额外角色"><Checkbox.Group
                options={roleOptions}/></Form.Item>

              <Button onClick={() => remove(field.name)}>移除此组角色</Button>
            </Flex>)}

          <Button onClick={() => add({resourceType: undefined, roles: []})}>添加额外创建角色</Button>
        </Flex>}
      </Form.List>

    </Card>
    <Card size="small" title="导出与分享">
      <Form.Item name="exportTypes" label="允许导出的资源类型">
        <Select aria-label="允许导出的资源类型" mode="tags" options={deliveryOptions}/>
      </Form.Item>

      <Form.Item name="egressTypes" label="允许外发的资源类型">
        <Select aria-label="允许外发的资源类型" mode="tags" options={deliveryOptions}/>
      </Form.Item>

      <Form.Item name="shareTargetKinds" label="允许分享的目标类型">
        <Checkbox.Group options={targetOptions}/>
      </Form.Item>
    </Card>
  </Flex>;
}
