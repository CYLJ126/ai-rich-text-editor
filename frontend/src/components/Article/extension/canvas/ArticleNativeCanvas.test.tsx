// @vitest-environment-options {"settings":{"disableIframePageLoading":true}}
import {cleanup, render} from '@testing-library/react';
import {afterEach, expect, it, vi} from 'vitest';
import {ArticleNativeCanvas, emptyDiagram} from './ArticleNativeCanvas';

afterEach(cleanup);

function load(zoom?: number, readOnly = false) {
  render(<ArticleNativeCanvas kind="drawio" source={emptyDiagram} zoom={zoom} readOnly={readOnly}/>);
  const frame = document.querySelector('iframe')!;
  const post = vi.fn();
  const frameWindow = {postMessage: post} as unknown as Window;
  Object.defineProperty(frame, 'contentWindow', {configurable: true, value: frameWindow});
  window.dispatchEvent(new MessageEvent('message', {
    source: frame.contentWindow, origin: window.location.origin, data: JSON.stringify({event: 'init'}),
  }));
  expect(post).toHaveBeenCalled();
  return JSON.parse(post.mock.calls.at(-1)![0] as string);
}

it('新 Draw.io 图按 100% 加载，长图保留可读文字', () => {
  expect(load()).toMatchObject({action: 'load', scale: 1, scaleBorder: 24});
});

it('普通草稿恢复保留用户明确保存的缩放', () => {
  expect(load(0.5)).toMatchObject({scale: 0.5});
});

it('只读预览不强制编辑器的 100% 缩放', () => {
  expect(load(undefined, true)).not.toHaveProperty('scale');
});
