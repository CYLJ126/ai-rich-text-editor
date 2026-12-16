import {i18nText} from '@/utils/i18n';
import React, {useEffect, useRef, useState} from 'react';
import ProgressBar from "@/components/ProgressBar";
import {createStyles} from "antd-style";

export interface CharacterCountProps {
  /** 当前文章字数 */
  characterCount: number,
}

// tiptap 在几十万字符下性能依旧 OK，先限制在 200000 字以内（Markdown格式 13万字）
export const MAX_CHARACTER_COUNT = 200000;

const useStyles = createStyles(({token, css}, hasCharacters: boolean) => ({
  progressBar: css`
    .ant-progress-rail {
      background-color: ${token.colorFillSecondary} !important;
    }

    .ant-progress-track {
      min-width: ${hasCharacters ? 4 : 0}px;
    }
  `
}));

const CharacterCount: React.FC<CharacterCountProps> = ({characterCount}) => {
  const {styles} = useStyles(characterCount > 0);
  const containerRef = useRef<HTMLDivElement>(null);
  const [progressBarWidth, setProgressBarWidth] = useState(300);
  const percent = characterCount / MAX_CHARACTER_COUNT * 100;
  let strokeColor = '#64bd89';
  if (percent >= 70) {
    strokeColor = '#f78922';
  } else if (percent >= 30) {
    strokeColor = '#59aec6';
  }

  useEffect(() => {
    // 监听容器宽度变化，更新进度条宽度
    const container = containerRef.current;
    if (!container) return;
    const observer = new ResizeObserver(([entry]) => {
      setProgressBarWidth(Math.floor(entry.contentRect.width));
    });
    observer.observe(container);
    return () => observer.disconnect();
  }, []);

  return (
    <div ref={containerRef} className="w-full min-w-0 h-5">
      <ProgressBar
        progress={percent}
        strokeColor={strokeColor}
        size={{height: 20, width: progressBarWidth}}
        showInfo={false}
        className={styles.progressBar}
      >
        <span>{i18nText("app.article.article.charactercount.b67f2e87")}{characterCount}/{MAX_CHARACTER_COUNT}</span>
      </ProgressBar>
    </div>
  )
};

export default CharacterCount;
