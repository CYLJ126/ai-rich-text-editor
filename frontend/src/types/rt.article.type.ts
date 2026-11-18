// 文章保存状态：0-没有变化；1-保存中；2-保存成功；3-保存失败；4-未保存
export type ArticleSaveStatus = 0 | 1 | 2 | 3 | 4;

// 文章章节结构
export interface ArticleHeading {
  id: string;
  level: number;
  text: string;
  /** 该标题在文档中的字符偏移 */
  offset?: number;
}
