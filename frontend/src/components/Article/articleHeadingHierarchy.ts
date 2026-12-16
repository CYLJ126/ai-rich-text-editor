export const ARTICLE_HEADING_INDENT = 12;

export function articleHeadingHierarchy(headings: ReadonlyArray<{level?: number}>) {
  const ancestors: Array<{level: number; index: number}> = [];
  return headings.map(({level = 1}, index) => {
    while (ancestors.length && ancestors[ancestors.length - 1].level >= level) {
      ancestors.pop();
    }
    const position = {depth: ancestors.length, parentIndex: ancestors.at(-1)?.index};
    ancestors.push({level, index});
    return position;
  });
}
