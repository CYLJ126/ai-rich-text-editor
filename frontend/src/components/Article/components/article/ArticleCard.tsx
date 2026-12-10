import {i18nText} from '@/utils/i18n';
import type React from 'react';
import {Card, Typography} from "antd";
import {createStyles} from "antd-style";
import {FileTextOutlined} from "@ant-design/icons";

export interface ArticleCardPreviewProps {
  showType: 'card' | 'list';
  chunkId?: string;
  breadcrumb?: string;
  content?: string;
  cover?: string;
  title?: string;
  summary?: string;
  highlights?: string[];
  coverContent?: React.ReactNode;
  keyword?: string;
  onClick?: () => void;
}

const {Title, Paragraph} = Typography;

const useStyles = createStyles(() => ({
  cardCard: {
    '& .ant-card-body': {
      padding: '16px',
    },
  },
  listCard: {
    '& .ant-card-body': {
      display: 'grid',
      gridTemplateColumns: '180px minmax(0, 1fr)',
      gap: '16px',
      alignItems: 'center',
    },
  },
}));

// ── 封面渲染 ──
export const renderCover = (
  cover?: string, title?: string, {onLoad, onError}: { onLoad?: () => void; onError?: () => void } = {},
) => (
  <div className="flex aspect-video w-full items-center justify-center overflow-hidden bg-[#f5f7fb] text-[#8c8c8c]">
    {cover ? (
      <img
        key={cover}
        src={cover}
        alt={title || i18nText("app.article.article.articlecard.63d211db")}
        className="h-full w-full object-cover"
        onLoad={onLoad}
        onError={onError}
      />
    ) : (
      <FileTextOutlined className="text-[32px]"/>
    )}
  </div>
);

// ── 高亮文本渲染 ──
export const renderHighlightedText = (highlights?: string[], chunkId?: string) => {
  if (!highlights || highlights.length === 0) {
    return <span>{i18nText("app.article.article.articlecard.a934b067")}</span>;
  }

  /**
   * 将单条包含 <em> 标签的字符串解析为 React 节点数组
   * 例："从<em>苏轼</em>的作品" => ["从", <mark>苏轼</mark>, "的作品"]
   */
  const parseEmToHighlight = (
    text: string,
    baseKey: string,
  ): React.ReactNode[] => {
    // 按 <em>...</em> 分割，捕获组保留分隔符内容
    const parts = text.split(/(<em>.*?<\/em>)/g);
    let offset = 0;
    return parts.map((part) => {
      const partOffset = offset;
      offset += part.length;
      const emMatch = part.match(/^<em>(.*?)<\/em>$/);
      if (emMatch) {
        // <em> 包裹的内容 → 高亮样式
        return (
          <mark
            key={`${baseKey}-em-${partOffset}-${emMatch[1]}`}
            className="bg-[#fff1b8] text-[#ad4e00]"
          >
            {emMatch[1]}
          </mark>
        );
      }
      // 普通文本
      return part ? (
        <span key={`${baseKey}-text-${partOffset}-${part}`}>{part}</span>
      ) : null;
    });
  };

  return (
    <>
      {highlights.map((content: string, index: number) => {
        const baseKey = `${chunkId}-${index}`;
        return (
          // 每条 highlight 之间用省略号分隔，与 ES 高亮片段展示保持一致
          <span key={baseKey}>
              {parseEmToHighlight(content, baseKey)}
            {index < highlights.length - 1 && (
              <span className="mx-1 text-[#999]">...</span>
            )}
            </span>
        );
      })}
    </>
  );
};

function highlightExcerpt(content: string, keyword?: string) {
  if (!keyword) return content;
  const literal = keyword.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
  const parts = content.split(new RegExp(`(${literal})`, 'giu'));
  let offset = 0;
  return parts.map((part, index) => {
    const start = offset;
    offset += part.length;
    return index % 2 === 0 ? part : <mark key={start} className="bg-[#fff1b8] text-[#ad4e00]">{part}</mark>;
  });
}

export function ArticleCardPreview({
                                     showType,
                                     chunkId,
                                     breadcrumb,
                                     content,
                                     cover,
                                     coverContent,
                                     title,
                                     highlights,
                                     summary,
                                     keyword,
                                     onClick
                                   }: ArticleCardPreviewProps) {
  const {styles} = useStyles();

  if (showType === 'card') {
    return (
      <Card
        hoverable
        className={`${styles.cardCard} w-[calc(25%-11.25px)] min-w-[200px] flex-shrink-0`}
        cover={coverContent ?? renderCover(cover, title)}
        onClick={onClick}
      >
        <Title level={5} ellipsis>{title || i18nText("app.article.article.articlecard.90c2ecec")}</Title>

        <Paragraph type="secondary" ellipsis={{rows: 2}} className="!mb-0">
          {summary || content || i18nText("app.article.article.articlecard.a934b067")}
        </Paragraph>
      </Card>
    )
  }

  return (
    <Card hoverable onClick={onClick} className={`${styles.listCard} w-[80%] mb-4`}>
      {coverContent ?? renderCover(cover, title)}
      <div className="min-w-0">
        <Title level={5} ellipsis className="!mb-2">
          {breadcrumb || title || i18nText("app.article.article.articlecard.90c2ecec")}
        </Title>

        <Paragraph type="secondary" ellipsis={{rows: 2}} className="!mb-0">
          {content ? highlightExcerpt(content, keyword) : renderHighlightedText(highlights, chunkId)}
        </Paragraph>
      </div>
    </Card>
  );
}
