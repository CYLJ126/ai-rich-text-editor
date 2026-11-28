import type {InvocationStatusResponse, ModelResult} from '@/services/arte-ai';

/** Only report causes supported by the recorded execution error or finish reason. */
export function generationFailure(status?: InvocationStatusResponse | null, result?: ModelResult | null): string | null {
  if (!status || ['ACCEPTED', 'WAITING_APPROVAL', 'QUEUED', 'RUNNING', 'CANCELLED'].includes(status.state)) return null;
  const code = status.error?.code;
  let message: string | null = null;
  if (code === 'RESPONSE_LIMIT_EXCEEDED')
    message = '模型响应超过连接响应字节上限。请联系管理员检查模型连接配置，或缩短问题与预期回答。';
  else if (code === 'OUTPUT_LIMIT_EXCEEDED')
    message = '模型输出超过字节或文本长度上限。请缩短问题与预期回答，或联系管理员检查模型输出限制。';
  else if (code === 'SSE_FRAME_LIMIT_EXCEEDED')
    message = '模型返回的数据片段超过大小限制。请联系管理员检查模型连接配置。';
  else if (code === 'OUTPUT_BUFFER_EXCEEDED')
    message = '模型输出处理缓冲区已满，回复未完成。请联系管理员检查服务状态。';
  else if (code === 'PROVIDER_STREAM_INTERRUPTED')
    message = '模型响应流中断，回复未完成。请检查网络与模型服务状态。';
  else if (code === 'INVALID_PROVIDER_RESPONSE' || code === 'UNSUPPORTED_PROVIDER_OUTPUT')
    message = '模型服务返回了无法处理的数据。请联系管理员检查模型连接。';
  else if (code === 'INVOCATION_TIMED_OUT' || status.state === 'TIMED_OUT')
    message = '本次生成超时。请检查模型服务，或在高级参数中适当增加超时。';
  else if (code === 'AUTHORIZATION_DENIED')
    message = '模型调用权限校验未通过。请检查登录状态和模型使用权限。';
  else if (code === 'PROVIDER_INTERACTION_FAILED')
    message = '与模型服务通信失败。请检查网络与模型服务状态。';
  else if (code)
    message = `生成异常${/^[A-Z0-9_]{1,80}$/.test(code) ? `（${code}）` : ''}。请查看执行详情或联系管理员。`;
  else if (result?.finishReason === 'LENGTH' && !result.complete)
    message = '回复达到输出 Token 限制。可在高级参数中调整最大输出 Token，或缩短问题。';
  else if (result?.finishReason === 'CONTENT_FILTER' && !result.complete)
    message = '模型服务的内容过滤限制了回复。请调整问题后再试。';
  else if (status.state === 'INTERRUPTED')
    message = '生成已中断。请检查模型服务状态，或查看执行详情。';
  else if (status.state === 'FAILED')
    message = '生成失败，未记录具体原因。请查看执行详情或联系管理员。';
  else if (result && !result.complete && status.state !== 'UNKNOWN')
    message = '回复未完成，未记录具体原因。请查看执行详情或联系管理员。';

  if (status.state === 'UNKNOWN')
    return message ? `${message} 远端结果及费用仍待核对。` : '本次结果未知，远端结果及费用仍待核对。请查看执行详情或费用记录。';
  return message;
}
