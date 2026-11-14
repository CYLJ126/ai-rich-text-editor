import {i18nText} from '@/utils/i18n';
import {ArrowLeftOutlined} from '@ant-design/icons';
import {Button, Empty, Select, Spin, Typography} from 'antd';
import React, {useCallback, useEffect, useMemo, useState,} from 'react';
import {getArticleHistoryById} from '@/services/ant-design-pro/richText';
import type {ArticleHistoryVersion, ArticleInfoType} from '@/types/rt.type';
import {ArticleHistoryDiff} from './ArticleHistoryDiff';

export interface ArticleHistoryCompareProps {
  article: ArticleInfoType;
  currentContent: string;
  versions: ArticleHistoryVersion[];
  selectedHistoryId?: number;
  height: number;
  onExit: () => void;
}

type VersionValue = 'current' | number;

const ArticleHistoryCompare: React.FC<ArticleHistoryCompareProps> = ({
  article,
  currentContent,
  versions,
  selectedHistoryId,
  height,
  onExit,
}) => {
  const [historyContents, setHistoryContents] = useState<
    Record<number, string>
  >({});
  const [loading, setLoading] = useState(false);
  const [leftVersion, setLeftVersion] = useState<VersionValue>('current');
  const [rightVersion, setRightVersion] = useState<VersionValue>(
    selectedHistoryId ?? 'current',
  );

  useEffect(() => {
    if (selectedHistoryId) {
      setRightVersion(selectedHistoryId);
    }
  }, [selectedHistoryId]);

  useEffect(() => {
    setHistoryContents({});
  }, [article.id]);

  useEffect(() => {
    const historyIds = Array.from(
      new Set(
        [leftVersion, rightVersion].filter(
          (value): value is number => value !== 'current',
        ),
      ),
    );
    const missingIds = historyIds.filter(
      (id) => historyContents[id] === undefined,
    );
    if (missingIds.length === 0) {
      setLoading(false);
      return;
    }

    let disposed = false;
    setLoading(true);
    Promise.all(
      missingIds.map((id) =>
        getArticleHistoryById(id).then(
          (detail) => [id, detail.content ?? ''] as const,
        ),
      ),
    )
      .then((details) => {
        if (!disposed) {
          setHistoryContents((current) => ({
            ...current,
            ...Object.fromEntries(details),
          }));
        }
      })
      .catch(() => undefined)
      .finally(() => {
        if (!disposed) setLoading(false);
      });
    return () => {
      disposed = true;
    };
  }, [historyContents, leftVersion, rightVersion]);

  const options = useMemo(
    () => [
      { label: i18nText("app.article.historysidebar.articlehistorycompare.84f7e479"), value: 'current' as const },
      ...versions.map((version) => ({
        label: `V${version.versionNo} · ${version.modifiedBy} · ${version.modifiedTime}`,
        value: version.id,
      })),
    ],
    [versions],
  );

  const resolveContent = useCallback(
    (value: VersionValue) => {
      if (value === 'current') return currentContent;
      return historyContents[value] ?? '';
    },
    [currentContent, historyContents],
  );

  const originalContent = resolveContent(leftVersion);
  const modifiedContent = resolveContent(rightVersion);
  const comparisonReady = [leftVersion, rightVersion].every(
    (value) => value === 'current' || historyContents[value] !== undefined,
  );

  if (versions.length === 0) {
    return (
      <div style={{ height, width: '100%', paddingTop: 80 }}>
        <Empty description={i18nText("app.article.historysidebar.articlehistorycompare.1df0ad4d")}>
          <Button onClick={onExit}>{i18nText("app.article.historysidebar.articlehistorycompare.ffa54d79")}</Button>
        </Empty>
      </div>
    );
  }

  return (
    <div style={{ height, width: '100%', minWidth: 0 }}>
      <div
        style={{
          height: 48,
          padding: '8px 12px',
          display: 'flex',
          alignItems: 'center',
          gap: 8,
          borderBottom: '1px solid var(--ant-color-border-secondary)',
        }}
      >
        <Button icon={<ArrowLeftOutlined />} onClick={onExit}>
          {i18nText("app.article.historysidebar.articlehistorycompare.ffa54d79")}
        </Button>
        <Select
          aria-label={i18nText("app.article.historysidebar.articlehistorycompare.fd9a5c58")}
          style={{ minWidth: 220, flex: 1 }}
          options={options}
          value={leftVersion}
          onChange={(value) => setLeftVersion(value)}
        />
        <Typography.Text type="secondary">{i18nText("app.article.historysidebar.articlehistorycompare.5a096142")}</Typography.Text>
        <Select
          aria-label={i18nText("app.article.historysidebar.articlehistorycompare.b24c8a0a")}
          style={{ minWidth: 220, flex: 1 }}
          options={options}
          value={rightVersion}
          onChange={(value) => setRightVersion(value)}
        />
      </div>
      <div className="flex min-h-0 flex-col" style={{height: height - 48}}>
        {loading ? <Spin/> : comparisonReady &&
          <ArticleHistoryDiff key={`${article.id}-${leftVersion}-${rightVersion}`} language="markdown"
                              original={originalContent} modified={modifiedContent}/>}
      </div>
    </div>
  );
};

export default ArticleHistoryCompare;
