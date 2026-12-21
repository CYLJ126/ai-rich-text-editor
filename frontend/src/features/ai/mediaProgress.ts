import type {ConversationExecutionState} from '@/services/arte-ai/types';

export function mediaWaitingForAccess(stage?: string | null) {
  return stage === 'WAITING_DOWNLOAD_POLICY' || stage === 'WAITING_QUERY_AUTHORIZATION' || stage === 'WAITING_QUERY_CREDENTIAL';
}

export function mediaProgressText(state?: ConversationExecutionState | null, compact = false) {
  const detail = state?.mediaProgress;
  const stage = state?.activeMediaStage;
  if (state && detail?.saveUntil != null && Date.parse(state.observedAt) >= detail.saveUntil
    && (stage === 'SAVING' || mediaWaitingForAccess(stage) || stage === 'RETRYING_DOWNLOAD' || stage === 'RETRYING_QUERY')) {
    return '图片保存已超时，正在处理任务及费用';
  }
  const until = detail?.saveUntil ? new Date(detail.saveUntil).toLocaleString() : '';
  const limit = until ? `保存截止时间为 ${until}。` : '';
  switch (stage) {
    case 'WAITING_QUERY_AUTHORIZATION':
      if (compact) return '原任务查询授权未通过';
      return `原任务查询授权未通过。请核对模型使用权限、费率和模型 API 白名单。系统会自动复查，无需重新生成。${limit}`;
    case 'WAITING_QUERY_CREDENTIAL':
      if (compact) return '原任务查询凭据或权限异常';
      return `原任务查询凭据或权限异常。请核对供应商连接的凭据和任务访问权限。系统会自动复查，无需重新生成。${limit}`;
    case 'RETRYING_QUERY':
      return `暂时无法查询供应商原任务，正在重试查询。${limit}`;
    case 'WAITING_DOWNLOAD_POLICY':
      if (compact) return '图片已生成，等待平台放行下载';
      return `图片已生成，等待平台管理员放行下载来源${detail?.blockedOrigin ? ` ${detail.blockedOrigin}` : ''}。请在「模型配置 → 平台出口策略 → 结果下载白名单」审核。${limit}放行后自动重试保存，无需重新生成。`;
    case 'RETRYING_DOWNLOAD':
      return `图片已生成，正在重试下载和保存原图。${limit}`;
    case 'QUEUED': {
      const seconds = detail && state ? Math.max(0, Math.floor((Date.parse(state.observedAt) - detail.acceptedAt) / 1000)) : 0;
      return seconds > 0 ? `图片排队中，已等待 ${seconds} 秒，尚未提交供应商。` : '图片排队中';
    }
    case 'GENERATING': return '正在提交生图';
    case 'REMOTE_PENDING': return '远端已受理，等待生成';
    case 'REMOTE_RUNNING': return '远端正在生图';
    case 'SAVING': return '正在保存图片';
    case 'REMOTE_RECONCILING': return '远端结果待核对';
    default: return '图片生成中';
  }
}

export function mediaFailureText(code?: string) {
  switch (code) {
    case 'MEDIA_AUTHORIZATION_CHANGED':
      return '生图授权或配置已变更，未发送至供应商。请核对模型权限和模型 API 白名单。';
    case 'MEDIA_DOWNLOAD_TARGET_REJECTED':
      return '下载地址或响应未通过安全校验，图片未保存。请核对原任务费用。';
    case 'MEDIA_RESULT_UNAVAILABLE':
      return '图片未能在期限内保存。供应商可能已计费，请查看原任务费用后再决定是否重新生成。';
    case 'MEDIA_QUEUE_TIMED_OUT':
      return '排队超时，未发送至供应商';
    default: return undefined;
  }
}
