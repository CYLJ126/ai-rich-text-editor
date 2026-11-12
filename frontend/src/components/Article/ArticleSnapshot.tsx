import type {JSONContent} from '@tiptap/core';
import type {ReactNode} from 'react';

export function ArticleSnapshot({canonical, asset}: { canonical: string; asset?: (id: string) => string | undefined }) {
  const node: JSONContent = JSON.parse(canonical);
  return <div className="prose max-w-none break-words dark:prose-invert">{render(node, asset)}</div>;
}

function render(node: JSONContent, asset?: (id: string) => string | undefined): ReactNode {
  const children = node.content?.map((child, index) => <span key={index}
                                                             style={{display: 'contents'}}>{render(child, asset)}</span>);
  switch (node.type) {
    case 'text': {
      let value: ReactNode = node.text;
      for (const mark of node.marks ?? []) {
        switch (mark.type) {
          case 'bold':
            value = <strong>{value}</strong>;
            break;
          case 'italic':
            value = <em>{value}</em>;
            break;
          case 'strike':
            value = <s>{value}</s>;
            break;
          case 'code':
            value = <code>{value}</code>;
            break;
          case 'underline':
            value = <u>{value}</u>;
            break;
          case 'link': {
            const href: unknown = mark.attrs?.href;
            if (typeof href === 'string' && /^https?:\/\//i.test(href)) {
              value = <a href={href} target="_blank" rel="noreferrer noopener">{value}</a>;
            }
            break;
          }
        }
      }
      return value;
    }
    case 'paragraph':
      return <p>{children}</p>;
    case 'heading': {
      const tags = ['h1', 'h2', 'h3', 'h4', 'h5', 'h6'] as const;
      const Heading = tags[Number(node.attrs?.level) - 1] ?? 'h2';
      return <Heading>{children}</Heading>;
    }
    case 'horizontalRule':
      return <hr/>;
    case 'hardBreak':
      return <br/>;
    case 'blockquote':
      return <blockquote>{children}</blockquote>;
    case 'bulletList':
    case 'taskList':
      return <ul>{children}</ul>;
    case 'orderedList':
      return <ol start={Number(node.attrs?.start) || 1}>{children}</ol>;
    case 'listItem':
    case 'taskItem':
      return <li>{children}</li>;
    case 'codeBlock':
    case 'mermaid':
      return <pre>{node.content?.map(child => child.text ?? '').join('')}</pre>;
    case 'table':
      return <table>
        <tbody>{children}</tbody>
      </table>;
    case 'tableRow':
      return <tr>{children}</tr>;
    case 'tableCell':
      return <td colSpan={node.attrs?.colspan} rowSpan={node.attrs?.rowspan}>{children}</td>;
    case 'tableHeader':
      return <th colSpan={node.attrs?.colspan} rowSpan={node.attrs?.rowspan}>{children}</th>;
    case 'image': {
      const url = asset?.(node.attrs?.attachmentId);
      const alt = node.attrs?.alt || '图片';
      return url ? <img src={url} alt={alt} referrerPolicy="no-referrer"/> : <p>［{alt}］</p>;
    }
    case 'audio':
    case 'video':
    case 'youtube':
      return <p>［媒体附件］</p>;
    case 'details':
      return <details>{children}</details>;
    case 'detailsSummary':
      return <summary>{children}</summary>;
    default:
      return children;
  }
}
