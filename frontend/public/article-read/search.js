(() => {
  'use strict';

  const form = document.getElementById('search');
  const keyword = document.getElementById('keyword');
  const results = document.getElementById('results');
  const status = document.getElementById('status');
  const more = document.getElementById('more');
  let active;
  let cursor;
  let query;

  async function load(next) {
    active?.abort();
    const controller = new AbortController();
    active = controller;
    if (!next) results.replaceChildren();
    more.disabled = true;
    status.textContent = '正在查找…';
    try {
      const params = new URLSearchParams({keyword: query});
      if (next) params.set('cursor', next);
      const response = await fetch('/arte/article-public/search?' + params, {
        signal: controller.signal, cache: 'no-store', referrerPolicy: 'no-referrer', credentials: 'omit',
      });
      if (!response.ok) throw new Error();
      const page = await response.json();
      if (controller.signal.aborted) return;
      for (const result of page.items) {
        const item = document.createElement('article');
        const heading = document.createElement('h2');
        const link = document.createElement('a');
        const args = new URLSearchParams({channel: 'publications', id: result.publicationId});
        link.href = '/article-read/index.html?' + args;
        link.textContent = result.title || '未命名文章';
        heading.append(link);
        item.append(heading);
        if (result.excerpt) {
          const excerpt = document.createElement('p');
          excerpt.textContent = result.excerpt;
          item.append(excerpt);
        }
        results.append(item);
      }
      cursor = page.nextCursor;
      more.hidden = !cursor;
      status.textContent = page.scanLimited ? '已达到本页扫描范围，可继续查找。'
        : results.childElementCount ? '' : '没有匹配的公开文章。';
    } catch {
      if (!controller.signal.aborted) status.textContent = '公开文章检索当前不可用。';
    } finally {
      if (!controller.signal.aborted) more.disabled = false;
    }
  }

  form.addEventListener('submit', event => {
    event.preventDefault();
    query = keyword.value.trim();
    if (query) {
      cursor = undefined;
      more.hidden = true;
      void load();
    }
  });
  more.addEventListener('click', () => {
    if (cursor) void load(cursor);
  });
})();
