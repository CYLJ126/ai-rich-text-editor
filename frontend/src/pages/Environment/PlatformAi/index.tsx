import React, {useEffect, useState} from 'react';
import {useModel} from '@umijs/max';
import {Alert, Button} from 'antd';
import ViewportPage from '@/components/MasterDetailLayout/ViewportPage';
import ConfigurationBoundary from '@/features/configuration/ConfigurationBoundary';
import ModelEgressPolicyEditor from '@/features/ai/ModelEgressPolicyEditor';
import {type ConfigurationCapabilities, getConfigurationCapabilities} from '@/services/platform/ai';

export default function PlatformAiPage() {
  const {initialState} = useModel('@@initialState');
  const userId = String(initialState?.currentUser?.id ?? initialState?.currentUser?.userid ?? '');
  if (!userId) return <Alert type="info" title="请登录后查看平台出口策略。"/>;
  return <ConfigurationBoundary userId={userId}>
    <PlatformAiPolicy key={userId} userId={userId}/>
  </ConfigurationBoundary>;
}

function PlatformAiPolicy({userId}: {userId: string}) {
  const [capabilities, setCapabilities] = useState<ConfigurationCapabilities>();
  const [failed, setFailed] = useState(false);
  const [attempt, setAttempt] = useState(0);
  useEffect(() => {
    const read = new AbortController();
    setFailed(false);
    void getConfigurationCapabilities({signal: read.signal}).then(value => {
      if (!read.signal.aborted) setCapabilities(value);
    }).catch(() => {
      if (!read.signal.aborted) setFailed(true);
    });
    return () => read.abort();
  }, [attempt]);
  const authorized = capabilities?.available && (capabilities.manageEgress || capabilities.viewEgress);
  return <ViewportPage label="AI 出口与策略">
    {authorized ? <ModelEgressPolicyEditor userId={userId} canEdit={capabilities.manageEgress}/>
      : failed ? <Alert type="warning" title="平台出口权限读取失败。"
          action={<Button onClick={() => setAttempt(value => value + 1)}>重新读取</Button>}/>
        : <Alert type="info" title={capabilities ? '当前账号没有平台出口策略权限。' : '正在核验平台出口策略权限。'}/>}
  </ViewportPage>;
}
