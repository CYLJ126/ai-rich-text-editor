import {useEffect, useRef, useState} from 'react';
import {type ResourceTagNode, TAG_PAGE_SIZE, type TagPageReader} from '@/services/platform/resourceTags';

interface TagPages {
  read: TagPageReader;
  revision: string;
  current: number;
  total: number;
  records: ResourceTagNode[];
  snapshot: number;
}

/** 分支及搜索共用分页读取。重新定位时只继续读取直到目标所在页。 */
export function useTagPages(read: TagPageReader, revision: string, {
  reveal, revealMany, loadAll = false, enabled = true,
  mutationSequence = 0
}: {
  reveal?: string; revealMany?: ReadonlySet<string>; loadAll?: boolean; enabled?: boolean;
  mutationSequence?: number
} = {}) {
  const revealKey = JSON.stringify(revealMany ? [...revealMany].sort() : reveal ? [reveal] : []);
  const cache = useRef<TagPages | null>(null);
  const [view, setView] = useState<TagPages>();
  const [problem, setProblem] = useState<{ read: TagPageReader; revision: string; failure: unknown }>();
  const [request, setRequest] = useState({page: 1, attempt: 0, reload: 0});
  const completedReload = useRef(0);
  const latestMutation = useRef(mutationSequence);
  latestMutation.current = mutationSequence;
  const [loaded, setLoaded] = useState(false);
  const current = view?.read === read && view.revision === revision ? view : undefined;

  useEffect(() => {
    if (!enabled) return;
    const controller = new AbortController();
    const targets = JSON.parse(revealKey) as string[];
    const previous = cache.current;
    const sameReader = previous?.read === read;
    let data = sameReader && previous.revision === revision && completedReload.current === request.reload ? previous : {
      read, revision, records: [], current: 0, total: 0, snapshot: latestMutation.current,
    };
    const through = sameReader ? Math.max(request.page, previous.current) : 1;
    setProblem(undefined);
    setLoaded(false);
    void (async () => {
      try {
        while (!data.current || (data.current * TAG_PAGE_SIZE < data.total &&
          (loadAll || data.current < through || targets.some(id => !data.records.some(record => record.id === id))))) {
          const page = await read(data.current + 1, controller.signal);
          if (controller.signal.aborted) return;
          const records = new Map(data.records.map(tag => [tag.id, tag]));
          for (const tag of page.records) records.set(tag.id, tag);
          data = {...data, current: page.current, total: page.total, records: [...records.values()]};
        }
        cache.current = data;
        completedReload.current = request.reload;
        setView(data);
        setRequest(value => value.page === data.current ? value : {...value, page: data.current});
      } catch (failure) {
        if (!controller.signal.aborted) setProblem({read, revision, failure});
      } finally {
        if (!controller.signal.aborted) setLoaded(true);
      }
    })();
    return () => controller.abort();
  }, [read, revision, revealKey, request.page, request.attempt, request.reload, loadAll, enabled]);

  const failure = problem?.read === read && problem.revision === revision ? problem : undefined;
  return {
    records: current?.records ?? [], snapshot: current?.snapshot ?? 0,
    total: current?.total ?? 0,
    hasMore: !!current && current.current * TAG_PAGE_SIZE < current.total,
    nextPage: (current?.current ?? 0) + 1,
    failure: failure?.failure,
    loading: enabled && !failure && (!loaded || !current),
    more: () => setRequest(value => ({...value, page: (current?.current ?? 0) + 1})),
    rebaseMore: () => setRequest(value => ({...value, page: (current?.current ?? 0) + 1, reload: value.reload + 1})),
    retry: () => setRequest(value => ({...value, attempt: value.attempt + 1})),
  };
}
