import {DownOutlined, LeftOutlined, RightOutlined, UpOutlined} from '@ant-design/icons';
import {Button, Flex, Modal, Tag, Typography} from 'antd';
import {useRef, useState} from 'react';
import type {ChatImageTarget} from '@/services/arte-ai/images';
import type {ChatImageArtifact, ChatImageVersion} from './chatMediaHistory';
import {HistoricalChatImage} from './ChatImageUploads';

export default function ChatImagePreview({target, versions, versionId, imageIndex, onClose, onUse, useDisabled}: {
  target: ChatImageTarget;
  versions: ChatImageVersion[];
  versionId: string;
  imageIndex: number;
  onClose: () => void;
  onUse?: (image: ChatImageArtifact) => void;
  useDisabled?: boolean;
}) {
  const [open, setOpen] = useState(true);
  const [selection, setSelection] = useState({versionId, imageIndex});
  const [seenLatest, setSeenLatest] = useState(() => versions.at(-1)?.id);
  const surface = useRef<HTMLDivElement>(null);
  const touch = useRef<{x: number; y: number} | undefined>(undefined);
  const versionIndex = versions.findIndex(version => version.id === selection.versionId);
  const version = versions[versionIndex];
  const latest = versions.at(-1);
  const image = version?.artifacts[selection.imageIndex];
  const hasVersions = versions.length > 1;
  const hasImages = (version?.artifacts.length ?? 0) > 1;

  function selectVersion(next: ChatImageVersion | undefined) {
    if (next) {
      setSelection({versionId: next.id, imageIndex: 0});
      if (next.id === latest?.id) {
        setSeenLatest(next.id);
      }
    }
  }

  function moveImage(delta: number) {
    const next = selection.imageIndex + delta;
    if (version?.artifacts[next]) {
      setSelection({versionId: selection.versionId, imageIndex: next});
    }
  }

  return <Modal title="图片预览" open={open} centered width="min(900px, calc(100vw - 32px))" footer={null}
                onCancel={() => setOpen(false)} afterClose={onClose} afterOpenChange={visible => {
                  if (visible) {
                    surface.current?.focus();
                  }
                }}>
    <div ref={surface} tabIndex={-1} className="ai-chat-image-preview" onKeyDown={event => {
      switch (event.key) {
        case 'ArrowLeft':
          if (versionIndex > 0) {
            event.preventDefault();
            selectVersion(versions[versionIndex - 1]);
          }
          break;
        case 'ArrowRight':
          if (versionIndex >= 0 && versionIndex < versions.length - 1) {
            event.preventDefault();
            selectVersion(versions[versionIndex + 1]);
          }
          break;
        case 'ArrowUp':
        case 'ArrowDown':
          if (hasImages) {
            event.preventDefault();
            moveImage(event.key === 'ArrowUp' ? -1 : 1);
          }
          break;
      }
    }}>
      <div className="ai-chat-image-preview-stage" onTouchStart={event => {
        const point = event.touches[0];
        touch.current = event.touches.length === 1 && point ? {x: point.clientX, y: point.clientY} : undefined;
      }} onTouchEnd={event => {
        const start = touch.current;
        touch.current = undefined;
        const end = event.changedTouches[0];
        if (start && end && !event.touches.length && versionIndex >= 0) {
          const horizontal = end.clientX - start.x;
          if (Math.abs(horizontal) >= 40 && Math.abs(horizontal) > Math.abs(end.clientY - start.y)) {
            selectVersion(versions[versionIndex + (horizontal > 0 ? -1 : 1)]);
          }
        }
      }}>
        {image
          ? <HistoricalChatImage key={JSON.stringify([image.artifactId, image.version])} target={target}
                                 id={image.artifactId} version={image.version} mediaType={image.mediaType} enlarged/>
          : <Typography.Text role="status">此图片暂不可用。</Typography.Text>}
      </div>
      {hasVersions && <Flex justify="center" align="center" gap={8}>
        <Button size="small" icon={<LeftOutlined/>} aria-label="上一版本"
                disabled={versionIndex <= 0} onClick={() => selectVersion(versions[versionIndex - 1])}/>
        <Flex justify="center" align="center" gap={6} className="ai-chat-image-preview-count" aria-live="polite">
          <span>{versionIndex >= 0 ? `第 ${versionIndex + 1} 版 / 共 ${versions.length} 版` : `共 ${versions.length} 版`}</span>
          {version && version.id === latest?.id && <Tag color="green">最新</Tag>}
        </Flex>
        <Button size="small" icon={<RightOutlined/>} aria-label="下一版本"
                disabled={versionIndex < 0 || versionIndex >= versions.length - 1}
                onClick={() => selectVersion(versions[versionIndex + 1])}/>
      </Flex>}
      {hasImages && <Flex justify="center" align="center" gap={8}>
        <Button size="small" icon={<UpOutlined/>} aria-label="上一张图片"
                disabled={selection.imageIndex === 0} onClick={() => moveImage(-1)}/>
        <span aria-live="polite">第 {selection.imageIndex + 1} 张 / 共 {version.artifacts.length} 张</span>
        <Button size="small" icon={<DownOutlined/>} aria-label="下一张图片"
                disabled={selection.imageIndex === version.artifacts.length - 1} onClick={() => moveImage(1)}/>
      </Flex>}
      <Flex justify="center" wrap>
        {latest && latest.id !== seenLatest && latest.id !== selection.versionId &&
          <Button type="link" onClick={() => selectVersion(latest)}>新版本已生成，查看</Button>}
        {image && onUse && <Button type="link" disabled={useDisabled}
                                    onClick={() => onUse(image)}>用于下一轮提问</Button>}
      </Flex>
    </div>
  </Modal>;
}
