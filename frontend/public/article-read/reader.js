(() => {
  'use strict';

  const query = new URLSearchParams(window.location.search);
  const channel = query.get('channel');
  const id = query.get('id');
  const status = document.getElementById('status');
  const content = document.getElementById('content');
  const refresh = document.getElementById('refresh');

  let secret = window.location.hash.slice(1);
  if (window.location.hash) {
    window.history.replaceState(null, '', window.location.pathname + window.location.search);
  }
  if (!['links', 'publications'].includes(channel) || !id || !/^[A-Za-z0-9_-]{1,64}$/.test(id)) {
    status.textContent = '此阅读入口当前不可用';
    return;
  }

  if (channel === 'publications') {
    const discovery = document.createElement('a');
    discovery.href = '/article-read/search.html';
    discovery.textContent = '检索公开文章';
    document.querySelector('main').append(discovery);
  }

  const path = '/arte/article-public/' + channel + '/' + encodeURIComponent(id);
  const request = {credentials: 'same-origin', cache: 'no-store', referrerPolicy: 'no-referrer'};
  const tags = new Map(Object.entries({
    paragraph: 'p', horizontalRule: 'hr', hardBreak: 'br', blockquote: 'blockquote',
    bulletList: 'ul', taskList: 'ul', orderedList: 'ol', listItem: 'li', taskItem: 'li',
    codeBlock: 'pre', mermaid: 'pre', table: 'table', tableRow: 'tr',
    tableCell: 'td', tableHeader: 'th', details: 'details', detailsSummary: 'summary',
  }));
  const marks = new Map(Object.entries({bold: 'strong', italic: 'em', strike: 's', code: 'code', underline: 'u'}));

  function textNode(node) {
    let result = document.createTextNode(node.text || '');
    for (const mark of node.marks || []) {
      const tag = marks.get(mark.type);
      const href = mark.attrs?.href;
      const externalLink = mark.type === 'link' && typeof href === 'string' && /^https?:\/\//i.test(href);
      if (tag || externalLink) {
        const element = document.createElement(tag || 'a');
        if (externalLink) {
          element.href = href;
          element.target = '_blank';
          element.rel = 'noreferrer noopener';
        }
        element.append(result);
        result = element;
      }
    }
    return result;
  }

  function render(node, asset) {
    if (node.type === 'text') return textNode(node);
    if (node.type === 'image') {
      const url = asset(node.attrs?.attachmentId);
      if (!url) return document.createTextNode('［图片］');
      const image = document.createElement('img');
      image.alt = node.attrs?.alt || '图片';
      image.src = url;
      image.referrerPolicy = 'no-referrer';
      image.addEventListener('error', () => {
        status.hidden = false;
        status.textContent = '部分附件当前不可用，请刷新文章。';
      });
      return image;
    }
    const level = Number(node.attrs?.level);
    const tag = node.type === 'heading' && Number.isInteger(level) && level >= 1 && level <= 6 ? 'h' + level : tags.get(node.type);
    const element = tag ? document.createElement(tag) : document.createDocumentFragment();
    if (tag === 'td' || tag === 'th') {
      element.colSpan = Number(node.attrs?.colspan) || 1;
      element.rowSpan = Number(node.attrs?.rowspan) || 1;
    }
    if (tag === 'ol') element.start = Number(node.attrs?.start) || 1;
    if (tag === 'pre') {
      element.textContent = (node.content || []).map(child => child.text || '').join('');
      return element;
    }
    for (const child of node.content || []) element.append(render(child, asset));
    return element;
  }

  function publishCopyOption(copy) {
    if (channel !== 'publications') return;
    if (window.parent !== window) {
      window.parent.postMessage({type: 'article-publication-snapshot', id, copy}, window.location.origin);
      return;
    }
    document.getElementById('copy-publication')?.remove();
    if (copy) {
      const action = document.createElement('a');
      action.id = 'copy-publication';
      action.href = '/Article?' + new URLSearchParams({publicationId: id, publicationItem: copy.articleId});
      action.textContent = '登录后另存到我的空间';
      document.querySelector('main').append(action);
    }
  }

  async function load() {
    publishCopyOption(null);
    status.hidden = false;
    status.textContent = '正在读取文章…';
    refresh.hidden = true;
    content.replaceChildren();
    try {
      if (channel === 'links' && /^[A-Za-z0-9_-]{43}$/.test(secret)) {
        const body = JSON.stringify({secret});
        secret = '';
        const session = await fetch(path + '/session', {
          ...request,
          method: 'POST',
          headers: {'Content-Type': 'application/json'},
          body
        });
        if (!session.ok) throw new Error();
      }
      secret = '';
      const response = await fetch(path + '/content', request);
      if (!response.ok) throw new Error();
      const snapshot = await response.json();
      const articles = snapshot.items.map(item => {
        const article = document.createElement('article');
        article.dataset.articleId = item.articleId;
        const title = document.createElement('h1');
        title.textContent = item.title || '未命名文章';
        const revision = document.createElement('p');
        revision.className = 'revision';
        revision.textContent = '修订 ' + item.revisionNo;
        const assets = new Set(item.attachments);
        article.append(title, revision, render(JSON.parse(item.canonicalJson), attachmentId => assets.has(attachmentId)
          ? path + '/attachments/' + snapshot.contentGeneration + '/' + encodeURIComponent(item.articleId) + '/' + encodeURIComponent(attachmentId)
          : undefined));
        return article;
      });
      status.hidden = true;
      content.replaceChildren(...articles);
      if (snapshot.allowCopy && snapshot.items.length === 1) {
        const {articleId, title} = snapshot.items[0];
        publishCopyOption({articleId, title, generation: snapshot.contentGeneration});
      }
      if (channel === 'publications' && query.has('article')) {
        articles.find(article => article.dataset.articleId === query.get('article'))?.scrollIntoView({block: 'start'});
      }
    } catch {
      status.textContent = '此阅读入口当前不可用';
    } finally {
      refresh.hidden = false;
    }
  }

  refresh.addEventListener('click', load);
  void load();
})();
