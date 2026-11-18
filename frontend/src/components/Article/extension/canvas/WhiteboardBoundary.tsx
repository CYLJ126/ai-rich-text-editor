import {Component, type ReactNode} from 'react';

/** SDK 加载或渲染故障只影响白板，文章和本机源文件仍可恢复。 */
export class WhiteboardBoundary extends Component<{ children: ReactNode; failed(error: string): void }, {
  error: boolean
}> {
  state = {error: false};

  static getDerivedStateFromError() {
    return {error: true};
  }

  componentDidCatch(error: Error) {
    this.props.failed(`白板加载失败：${error.message}。本机草稿保留，可先下载源文件。`);
  }

  render() {
    return this.state.error ? <p>白板未能启动，请下载源文件后重新打开。</p> : this.props.children;
  }
}
