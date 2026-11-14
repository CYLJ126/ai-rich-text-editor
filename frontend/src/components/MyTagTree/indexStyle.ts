import {createStyles} from 'antd-style';
import {calculateStringValue} from '@/utils/stringUtil';

const useTreeStyles = createStyles(
  ({css}, {pageHeight}: { pageHeight?: number }) => ({
    container: css`
      padding-left: 5px;
      display: flex;
      flex-direction: column;
      ${pageHeight === undefined ? 'gap: 8px;' : `height: ${pageHeight}px; overflow: hidden;`}
    `,
    buttonBar: css`
      flex-shrink: 0;
      padding-left: 5px;
      min-height: 35px;
      align-items: center;
    `,
    toggleBtn: css`
      height: 25px;
      font-size: 14px;
    `,
    addBtn: css`
      height: 25px;
      padding: 0 12px;
      font-size: 14px;
    `,
    treeScrollWrapper: css`
      flex: 1;
      min-height: 0;
      overflow-y: auto;
      overflow-x: hidden;
      /* ── 隐藏滚动条，保留滚动功能 ── */
      scrollbar-width: none;
      -ms-overflow-style: none;

      &::-webkit-scrollbar {
        display: none;
      }
    `,
    tagTree: css`
      overflow: visible !important;
    `,
  }),
);

const useTagStyles = createStyles(
  ({css}, {title, color, level}: { title: string; color: string; level: number }) => {
    let titleWidth = calculateStringValue(title);
    titleWidth = titleWidth < 40 ? 45 : titleWidth;
    let opacity = 1 - level / 10;
    opacity = opacity < 0.3 ? 0.3 : opacity;
    return {
      tag: css`
        svg {
          color: ${color};
          opacity: ${opacity};
        }
      `,
      title: css`
        width: ${titleWidth}px;
        height: 25px;
        color: #ffffff !important;
        background-color: ${color};
        opacity: ${opacity};
        text-align: center;
        border: none;
        font-size: 14px;

        &:hover {
          background-color: ${color};
        }

        &:focus {
          background-color: ${color};
        }
      `,
      chip: css`
        box-sizing: border-box;
        height: auto;
        min-height: 25px;
        width: auto;
        min-width: 0;
        padding: 2px 12px;
        border-radius: 6px;
        font-weight: 600;
        line-height: 20px;
        overflow-wrap: anywhere;
        cursor: pointer;
      `,
      row: css`
        display: inline-flex;
        align-items: center;
        flex-wrap: wrap;
        gap: 6px;
        min-width: 0;
        color: ${color};
      `,
      actions: css`
        display: inline-flex;
        align-items: center;
        gap: 2px;
        flex-shrink: 0;
      `,
      deleteIcon: css`
        svg {
          width: 25px;
          height: 25px;
          fill: ${color};

          line {
            stroke: ${color};
          }

          rect {
            stroke: ${color};
          }
        }
      `,
    };
  },
);

export {useTreeStyles, useTagStyles};
