import ArticleTooltip from '@/components/Article/components/ArticleTooltip';
import {useInfiniteQuery} from '@tanstack/react-query';
import {Button, Checkbox, Input, InputNumber, Select} from 'antd';
import {useEffect, useState} from 'react';
import type {ArticleScope} from '@/services/arte-article/contract';
import {type ArticleAuthorOption, type ArticleSearchFilters, listArticleAuthors} from '@/services/arte-article/search';
import {i18nText} from '@/utils/i18n';

const label = (name: string) => i18nText(`app.article.article.articlehome.${name}`);

export default function ArticleHomeFilters({
                                             userId,
                                             workspaceFilters,
                                             catalogId,
                                             tag,
                                             tagSearch,
                                             onTag,
                                             onApplyTag,
                                             keywordSearch,
                                             titleOnly, onTitleOnly, semanticSearch, onSemanticSearch,
                                             folderName, onChooseFolder, onClearFolder, author, onAuthor,
                                             characterCount, onCharacterCount, disabled = false
                                           }: {
  userId: string;
  disabled?: boolean;
  workspaceFilters: ArticleScope[];
  catalogId?: string;
  tag: string;
  tagSearch: boolean;
  onTag: (value: string) => void;
  onApplyTag?: (value: string) => void;
  keywordSearch: boolean;
  titleOnly: boolean;
  onTitleOnly: (value: boolean) => void;
  semanticSearch: boolean;
  onSemanticSearch?: (value: boolean) => void;
  folderName?: string;
  onChooseFolder?: () => void;
  onClearFolder: () => void;
  author?: ArticleAuthorOption;
  onAuthor: (value?: ArticleAuthorOption) => void;
  characterCount: Pick<ArticleSearchFilters, 'minCharacterCount' | 'maxCharacterCount'>;
  onCharacterCount: (value: Pick<ArticleSearchFilters, 'minCharacterCount' | 'maxCharacterCount'>) => void;
}) {
  const [authorOpen, setAuthorOpen] = useState(false);
  const [authorInput, setAuthorInput] = useState('');
  const [authorKeyword, setAuthorKeyword] = useState('');
  useEffect(() => {
    const timer = setTimeout(() => setAuthorKeyword(authorInput.trim()), 250);
    return () => clearTimeout(timer);
  }, [authorInput]);
  const waitingForAuthorKeyword = authorInput.trim() !== authorKeyword;
  const [min, setMin] = useState(characterCount.minCharacterCount);
  const [max, setMax] = useState(characterCount.maxCharacterCount);
  const invalidRange = min !== undefined && max !== undefined && min > max;
  const authors = useInfiniteQuery({
    queryKey: ['article-search-authors', userId, workspaceFilters, catalogId, authorKeyword],
    enabled: !disabled && keywordSearch && authorOpen && !waitingForAuthorKeyword,
    initialPageParam: undefined as string | undefined,
    queryFn: ({pageParam, signal}) => listArticleAuthors({
      workspaceFilters, catalogId, keyword: authorKeyword || undefined, limit: 50, cursor: pageParam,
    }, signal),
    getNextPageParam: page => page.nextCursor ?? undefined,
    retry: false,
    gcTime: 0,
  });
  const authorOptions = new Map<string, ArticleAuthorOption>();
  for (const page of waitingForAuthorKeyword ? [] : authors.data?.pages ?? []) {
    for (const item of page.items) authorOptions.set(item.value, item);
  }

  const applyCharacterCount = () => {
    if (!disabled && !invalidRange) onCharacterCount({minCharacterCount: min, maxCharacterCount: max});
  };

  return <div className="flex flex-col gap-3 rounded-lg border border-[#f0f0f0] px-4 py-3">
    <div className="grid grid-cols-1 gap-3 sm:grid-cols-2 lg:grid-cols-4">
      {tagSearch && (onApplyTag
        ? <Input.Search aria-label={label('tag')} placeholder={label('tag')} maxLength={100} allowClear
                        disabled={disabled} value={tag} onChange={event => onTag(event.target.value)}
                        onSearch={onApplyTag}/>
        : <Input aria-label={label('tag')} placeholder={label('tag')} maxLength={100} allowClear
                 disabled={disabled} value={tag} onChange={event => onTag(event.target.value)}/>)}
      {onChooseFolder && <div className="flex min-w-0 gap-2">
        <ArticleTooltip title={folderName}>
          <span className="inline-flex min-w-0 flex-1">
            <Button block disabled={disabled} className="disabled:pointer-events-none" onClick={onChooseFolder}>
              <span className="truncate">{folderName ?? label('searchInFolder')}</span>
            </Button>
          </span>
        </ArticleTooltip>
        {folderName && <Button disabled={disabled} onClick={onClearFolder}>{label('clearFolder')}</Button>}
      </div>}
      {keywordSearch && <Select aria-label={label('author')} placeholder={label('author')} value={author?.value}
                                disabled={disabled} open={!disabled && authorOpen} allowClear
                                labelRender={option => author?.label ?? option.label}
                                showSearch={{
                                  filterOption: false,
                                  searchValue: authorInput,
                                  onSearch: value => setAuthorInput(value.slice(0, 100))
                                }}
                                options={Array.from(authorOptions.values())}
                                onOpenChange={open => {
                                  setAuthorOpen(open);
                                  if (!open) setAuthorInput('');
                                }} loading={authors.isFetching || waitingForAuthorKeyword}
                                onChange={value => onAuthor(value ? authorOptions.get(value) : undefined)}
                                notFoundContent={label(waitingForAuthorKeyword || authors.isLoading ? 'searchOptionsLoading'
                                  : authors.isError ? 'authorLoadFailed' : 'noAuthors')}
                                popupRender={menu => <>{menu}{!waitingForAuthorKeyword && (authors.isError || authors.hasNextPage) &&
                                  <div className="p-2">
                                    <Button block size="small" loading={authors.isFetching}
                                            onMouseDown={event => event.preventDefault()}
                                            onClick={() => void (authors.isError && !authors.isFetchNextPageError ? authors.refetch() : authors.fetchNextPage())}>
                                      {label(authors.isError ? 'retry' : 'moreAuthors')}
                                    </Button>
                                  </div>}</>}/>}
      {keywordSearch && <div>
        <fieldset className="flex min-w-0 items-center gap-2" aria-label={label('characterCount')}>
          <InputNumber aria-label={label('minCharacters')} placeholder={label('minCharacters')} min={0} max={2147483647}
                       className="!w-full" disabled={disabled} precision={0} value={min ?? null}
                       status={invalidRange ? 'error' : undefined}
                       onChange={value => setMin(value ?? undefined)} onBlur={applyCharacterCount}
                       onPressEnter={event => event.currentTarget.blur()}/>
          <span aria-hidden>–</span>
          <InputNumber aria-label={label('maxCharacters')} placeholder={label('maxCharacters')} min={0} max={2147483647}
                       className="!w-full" disabled={disabled} precision={0} value={max ?? null}
                       status={invalidRange ? 'error' : undefined}
                       onChange={value => setMax(value ?? undefined)} onBlur={applyCharacterCount}
                       onPressEnter={event => event.currentTarget.blur()}/>
        </fieldset>
        {!disabled && invalidRange &&
          <div role="alert" className="mt-1 text-red-600">{label('invalidCharacterCount')}</div>}
      </div>}
    </div>
    {keywordSearch && <div className="flex flex-wrap items-center gap-x-4 gap-y-2">
      <Checkbox checked={titleOnly} disabled={disabled}
                onChange={event => onTitleOnly(event.target.checked)}>{label('titleOnly')}</Checkbox>
      {onSemanticSearch && <Checkbox checked={semanticSearch} disabled={disabled || titleOnly}
                                     onChange={event => onSemanticSearch(event.target.checked)}>
        {i18nText('app.article.article.articlesearch.d8d78e37')}
      </Checkbox>}
    </div>}
  </div>;
}
