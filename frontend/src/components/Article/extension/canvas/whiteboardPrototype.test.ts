import {describe, expect, it} from 'vitest';
import type {ExcalidrawElement} from '@excalidraw/excalidraw/element/types';
import {
  emptyWhiteboard,
  parseWhiteboard,
  validateWhiteboard,
  whiteboardNative,
  whiteboardPrototypeKey
} from './whiteboardPrototype';

const stroke = (changes: object = {}) => ({
  id: 'pen-1', type: 'freedraw', x: 10, y: 20, width: 30, height: 40,
  angle: 0, points: [[0, 0], [10, 12], [30, 40]], pressures: [0.1, 0.5, 1], simulatePressure: false,
  isDeleted: false, ...changes
} as unknown as ExcalidrawElement);

describe('手绘白板原型文件与范围隔离', () => {
  it('保留笔迹顺序、稳定 ID 与压力，原生文件可重新读取', () => {
    const original = whiteboardNative([stroke()], {});
    const restored = parseWhiteboard(JSON.stringify(original));
    expect(restored.elements).toEqual(original.elements);
    expect(restored.elements[0].id).toBe('pen-1');
  });

  it('源文件只保留场景属性，删除元素和本机视图不写入文件', () => {
    const source = whiteboardNative([stroke(), stroke({id: 'removed', isDeleted: true})], {
      viewBackgroundColor: '#ff0000', scrollX: 123, scrollY: 456, selectedElementIds: {'pen-1': true}, penMode: true,
    });
    expect(source.elements).toHaveLength(1);
    expect(source.appState).toEqual({
      viewBackgroundColor: '#ff0000',
      gridSize: 20,
      gridStep: 5,
      gridModeEnabled: false
    });
    expect(JSON.stringify(source)).not.toContain('selectedElementIds');
  });

  it.each([
    [stroke({x: Infinity}), 'x'],
    [stroke({height: -1}), 'height'],
    [stroke({points: [[0, NaN]]}), '笔迹坐标'],
    [stroke({pressures: [1.1]}), '压力值'],
    [stroke({type: 'text', text: '字'.repeat(4097)}), '4,096'],
    [stroke({type: 'embeddable'}), '原型支持'],
    [stroke({link: 'javascript:alert(1)'}), 'HTTP'],
  ])('给出具体问题元素和字段', (element, message) => {
    expect(() => validateWhiteboard({...emptyWhiteboard(), elements: [element]})).toThrow(message);
  });

  it('重复元素和超限笔迹在导入前失败', () => {
    expect(() => validateWhiteboard({...emptyWhiteboard(), elements: [stroke(), stroke()]})).toThrow('ID');
    expect(() => validateWhiteboard({
      ...emptyWhiteboard(),
      elements: [stroke({points: Array(20001).fill([0, 0])})]
    })).toThrow('20,000');
    expect(() => validateWhiteboard({...emptyWhiteboard(), elements: Array(5001).fill(stroke())})).toThrow('5,000');
  });

  it('非法 JSON、过大文件及图片素材均保留原工作稿并返回可操作提示', () => {
    expect(() => parseWhiteboard('{')).toThrow('JSON');
    expect(() => parseWhiteboard(' '.repeat(4 * 1024 * 1024 + 1))).toThrow('4 MiB');
    expect(() => validateWhiteboard({
      ...emptyWhiteboard(),
      files: {photo: {dataURL: 'data:image/png;base64,AA=='}}
    })).toThrow('图片');
    expect(() => validateWhiteboard({
      ...emptyWhiteboard(),
      appState: {viewBackgroundColor: {invalid: true}}
    })).toThrow('背景颜色');
  });

  it('账号、租户、空间、文章、分支分别隔离本机草稿', () => {
    const keys = [
      ['user', 'tenant', 'workspace', 'article'], ['other', 'tenant', 'workspace', 'article'],
      ['user', 'other', 'workspace', 'article'], ['user', 'tenant', 'other', 'article'],
      ['user', 'tenant', 'workspace', 'other'], ['user', 'tenant', 'workspace', 'article', 'draft'],
    ].map(args => whiteboardPrototypeKey(args[0], args[1], args[2], args[3], args[4]));
    expect(new Set(keys).size).toBe(keys.length);
  });
});
