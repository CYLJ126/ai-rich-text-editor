// 真实工作区、Splitter 和 Mind Elixir 的隔离布局验收；HTTP 使用替身，不调用模型。
import {createServer, request as requestHttp} from 'node:http';
import {spawn} from 'node:child_process';
import {createRequire} from 'node:module';
import {mkdtemp, readFile, rm, writeFile} from 'node:fs/promises';
import {extname, join} from 'node:path';
import {tmpdir} from 'node:os';
import {fileURLToPath} from 'node:url';

const frontend = fileURLToPath(new URL('../../', import.meta.url));
const require = createRequire(join(frontend, 'package.json'));
const work = await mkdtemp(join(tmpdir(), 'arte-canvas-splitter-'));
const out = join(work, 'bundle');
const preflight = await readFile(join(frontend, 'node_modules/tailwindcss/preflight.css'), 'utf8');
const globalStyle = await readFile(join(frontend, 'src/global.less'), 'utf8');
const tinyStyle = globalStyle.slice(globalStyle.indexOf('.tiny-scrollbar,'), globalStyle.indexOf('.colorWeak'));
await require('esbuild').build({
  entryPoints: [join(frontend, 'scripts/article-canvas-splitter-browser/main.tsx')],
  entryNames: 'main',
  bundle: true,
  splitting: true,
  format: 'esm',
  jsx: 'automatic',
  outdir: out,
  conditions: ['production'],
  alias: {'@': join(frontend, 'src'), '@umijs/max': join(frontend, 'scripts/article-canvas-splitter-browser/shim.ts')},
  loader: {'.woff2': 'file'},
  define: {'process.env.NODE_ENV': '"production"', global: 'globalThis'}
});
const fixture = createServer(async (req, res) => {
  const path = new URL(req.url, 'http://fixture').pathname;
  try {
    if (path.startsWith('/drawio/') && process.env.DRAWIO_BROWSER_TARGET) {
      const upstream = requestHttp(new URL(req.url, process.env.DRAWIO_BROWSER_TARGET), response => {
        res.writeHead(response.statusCode ?? 502, response.headers);
        response.pipe(res);
      });
      upstream.on('error', () => {
        res.writeHead(502);
        res.end();
      });
      upstream.end();
    } else if (path.startsWith('/bundle/')) {
      res.setHeader('Content-Type', {
        '.js': 'application/javascript',
        '.css': 'text/css'
      }[extname(path)] ?? 'application/octet-stream');
      res.end(await readFile(join(out, path.slice('/bundle/'.length))));
    } else {
      res.setHeader('Content-Type', 'text/html;charset=utf-8');
      res.end('<!doctype html><meta charset="utf-8"><style>' + preflight + tinyStyle + 'body{margin:0}.size-full{width:100%;height:100%}.w-full{width:100%}.overflow-hidden{overflow:hidden}.mb-2{margin-bottom:8px}</style><link rel="stylesheet" href="/bundle/main.css"><div id="root"></div><script type="module" src="/bundle/main.js"></script>');
    }
  } catch {
    res.writeHead(404);
    res.end();
  }
});
let child, socket;
const errors = [];
try {
  await new Promise((resolve, reject) => fixture.once('error', reject).listen(0, '127.0.0.1', resolve));
  child = spawn(process.env.CHROME_PATH ?? '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome', [
    '--headless=new', '--no-first-run', '--disable-background-networking', '--disable-sync', '--no-proxy-server',
    '--host-resolver-rules=MAP * ~NOTFOUND, EXCLUDE 127.0.0.1', '--disable-component-update',
    '--remote-debugging-port=0', '--user-data-dir=' + join(work, 'chrome'), 'about:blank']);
  const endpoint = await new Promise((resolve, reject) => {
    const timer = setTimeout(() => reject(new Error('Chrome startup timeout')), 15000);
    child.once('error', reject);
    child.stderr.on('data', data => {
      const match = /DevTools listening on (ws:\/\/\S+)/.exec(data.toString());
      if (match) {
        clearTimeout(timer);
        resolve(match[1]);
      }
    });
  });
  socket = new (require('ws'))(endpoint);
  await new Promise((resolve, reject) => {
    socket.once('open', resolve);
    socket.once('error', reject);
  });
  let id = 0;
  const pending = new Map();
  socket.on('message', raw => {
    const msg = JSON.parse(raw);
    if (msg.method === 'Runtime.exceptionThrown') errors.push(msg.params.exceptionDetails.exception?.description);
    if (!msg.id) return;
    const item = pending.get(msg.id);
    pending.delete(msg.id);
    msg.error ? item.reject(new Error(msg.error.message)) : item.resolve(msg.result);
  });
  const send = (method, params = {}, sessionId) => new Promise((resolve, reject) => {
    pending.set(++id, {resolve, reject});
    socket.send(JSON.stringify({id, method, params, sessionId}));
  });
  const {targetId} = await send('Target.createTarget', {url: 'about:blank'});
  const {sessionId} = await send('Target.attachToTarget', {targetId, flatten: true});
  const call = (method, params = {}) => send(method, params, sessionId);
  await call('Runtime.enable');
  await call('Emulation.setDeviceMetricsOverride', {width: 1180, height: 820, deviceScaleFactor: 1, mobile: false});

  async function evaluate(expression) {
    const r = await call('Runtime.evaluate', {expression, returnByValue: true, awaitPromise: true, userGesture: true});
    if (r.exceptionDetails) throw new Error(r.exceptionDetails.exception?.description);
    return r.result.value;
  }

  async function wait(expression) {
    for (let i = 0; i < 200; i++) {
      if (await evaluate(expression)) return;
      await new Promise(r => setTimeout(r, 50));
    }
    throw new Error('Timeout: ' + expression + '\n' + errors.join('\n'));
  }

  const assert = (ok, message) => {
    if (!ok) throw new Error(message);
  };
  await call('Page.navigate', {url: 'http://127.0.0.1:' + fixture.address().port});
  await wait("!!document.querySelector('#open')");
  await evaluate("document.querySelector('#open').click()");
  await wait("!!document.querySelector('me-tpc') && !!document.querySelector('.article-canvas-ai-pane textarea')");
  await new Promise(r => setTimeout(r, 350));
  const metrics = () => evaluate(`(()=>{
    const modal=document.querySelector('.article-canvas-workspace-fullscreen').getBoundingClientRect();
    const editor=document.querySelector('.article-canvas-workspace-editor').getBoundingClientRect();
    const topic=document.querySelector('me-tpc').getBoundingClientRect();
    const pane=document.querySelector('.article-canvas-ai-pane').getBoundingClientRect();
    const body=document.querySelector('.article-canvas-ai-pane-body');
    const toolbar=document.querySelector('.article-canvas-workspace-toolbar').getBoundingClientRect();
    return{modal:{x:modal.x,y:modal.y,width:modal.width,height:modal.height},ratio:editor.width/(editor.width+pane.width),
      centerX:topic.x+topic.width/2-editor.x-editor.width/2,centerY:topic.y+topic.height/2-editor.y-editor.height/2,
      toolbarBottom:toolbar.bottom,editorTop:editor.top,editorHeight:editor.height,editorBottom:editor.bottom,overflow:body.scrollWidth>body.clientWidth+1};})()`);
  // 模拟路由切换后通用滚动条样式晚于组件加载，面板隐藏规则仍须生效。
  await evaluate("(()=>{const style=document.createElement('style');style.textContent=" + JSON.stringify(tinyStyle) + ";document.head.append(style);})()");
  let size = await metrics();
  assert(size.modal.x === 0 && size.modal.y === 0 && Math.abs(size.modal.width - 1180) < 2 && Math.abs(size.modal.height - 820) < 2, 'Viewport: ' + JSON.stringify(size));
  assert(Math.abs(size.ratio - 0.8) < 0.02, 'Initial 8:2 ratio: ' + JSON.stringify(size));
  assert(size.editorHeight > 500 && size.editorTop >= size.toolbarBottom && size.editorBottom > 790, 'Remaining editor height: ' + JSON.stringify(size));
  assert(await evaluate("!document.querySelector('.article-canvas-workspace-fullscreen .ant-modal-header') && !document.querySelector('.article-canvas-workspace-fullscreen .ant-modal-footer')"), 'Workspace title or bottom actions remain');
  const buttons = await evaluate("[...document.querySelectorAll('.article-canvas-workspace-toolbar button')].map(b=>b.textContent)");
  const aiButton = buttons.indexOf('收起 AI 绘图');
  assert(JSON.stringify(buttons.slice(aiButton + 1, aiButton + 4)) === JSON.stringify(['下载当前源文件', '下载恢复副本', '保存并返回文章']), 'Toolbar action order: ' + JSON.stringify(buttons));
  assert(!size.overflow, 'AI panel horizontal overflow');
  assert(await evaluate("!document.querySelector('.article-canvas-workspace-fullscreen .ant-modal-body > .ant-alert, .article-canvas-workspace-fullscreen .ant-modal-body > [role=status]')"), 'Workspace still inserts a top notice');
  assert(await evaluate("getComputedStyle(document.querySelector('.article-canvas-ai-pane-body')).scrollbarWidth==='none' && getComputedStyle(document.querySelector('.article-canvas-ai-pane-body'),'::-webkit-scrollbar').display==='none' && document.querySelector('[aria-label=\"绘图要求\"]').classList.contains('tiny-scrollbar')"), 'AI panel scrollbar is visible or input lost tiny scrollbar');
  await evaluate(`(()=>{window.originalTopic=document.querySelector('me-tpc');const input=document.querySelector('[aria-label="绘图要求"]');Object.getOwnPropertyDescriptor(HTMLTextAreaElement.prototype,'value').set.call(input,'保留 AI 绘图要求');input.dispatchEvent(new Event('input',{bubbles:true}));})()`);
  const separator = await evaluate("(()=>{const r=document.querySelector('[role=separator]').getBoundingClientRect();return{x:r.x+r.width/2,y:r.y+r.height/2};})()");
  for (const [type, offset, buttons] of [['mousePressed', 0, 1], ['mouseMoved', -200, 1], ['mouseReleased', -200, 0]]) await call('Input.dispatchMouseEvent', {
    type,
    x: separator.x + offset,
    y: separator.y,
    button: 'left',
    buttons
  });
  await new Promise(r => setTimeout(r, 200));
  size = await metrics();
  assert(size.ratio < 0.7, 'Mouse drag: ' + JSON.stringify(size));
  const draggedRatio = size.ratio;
  assert(Math.abs(size.centerX) < 2 && Math.abs(size.centerY) < 2, 'Drag changed viewing center: ' + JSON.stringify(size));
  assert(await evaluate("document.querySelector('me-tpc')===window.originalTopic"), 'Dragging remounted editor');
  await evaluate("document.querySelector('[aria-label=\"收起 AI 绘图面板\"]').click()");
  await wait("document.querySelector('.article-canvas-ai-pane').hidden");
  assert(await evaluate("document.querySelector('me-tpc')===window.originalTopic"), 'Collapsing remounted editor');
  await evaluate("[...document.querySelectorAll('button')].find(b=>b.textContent==='AI 绘图').click()");
  await wait("!document.querySelector('.article-canvas-ai-pane').hidden");
  assert(await evaluate("document.querySelector('[aria-label=\"绘图要求\"]').value==='保留 AI 绘图要求'"), 'AI input lost');
  assert(Math.abs((await metrics()).ratio - draggedRatio) < 0.02, 'Dragged ratio lost');
  await call('Emulation.setDeviceMetricsOverride', {width: 1024, height: 600, deviceScaleFactor: 1, mobile: false});
  await new Promise(r => setTimeout(r, 200));
  size = await metrics();
  assert(Math.abs(size.modal.height - 600) < 2 && size.editorHeight > 300 && !size.overflow, 'Short viewport: ' + JSON.stringify(size));
  assert(Math.abs(size.centerX) < 2 && Math.abs(size.centerY) < 2, 'Resize changed viewing center: ' + JSON.stringify(size));
  assert(await evaluate("document.querySelector('me-tpc')===window.originalTopic"), 'Resizing remounted editor');
  await evaluate("document.querySelector('.article-canvas-workspace-fullscreen .ant-modal-close').click()");
  await wait("document.body.textContent.includes('保留当前画布修改？')");
  await evaluate("[...document.querySelectorAll('button')].find(b=>b.textContent==='保留草稿并退出').click()");
  await wait("!document.querySelector('.article-canvas-workspace-fullscreen')");
  await evaluate("document.querySelector('#edit').click()");
  await wait("[...document.querySelectorAll('me-tpc')].some(node=>node.textContent==='文章版本')");
  assert(await evaluate("![...document.querySelectorAll('.ant-modal-title')].some(node=>node.textContent==='画布草稿')"), 'Editing still opens draft chooser');

  async function chooseDraft(label) {
    await wait("!document.querySelector('[aria-label=\"草稿版本\"]').disabled");
    const trigger = await evaluate("(()=>{const r=document.querySelector('[aria-label=\"草稿版本\"]').closest('.ant-select').getBoundingClientRect();return{x:r.x+r.width/2,y:r.y+r.height/2};})()");
    await call('Input.dispatchMouseEvent', {type: 'mousePressed', ...trigger, button: 'left', clickCount: 1});
    await call('Input.dispatchMouseEvent', {type: 'mouseReleased', ...trigger, button: 'left', clickCount: 1});
    const activePopup = "document.getElementById(document.querySelector('[aria-label=\"草稿版本\"]').getAttribute('aria-controls'))?.closest('.article-canvas-select-popup')";
    await wait("(()=>{const popup=" + activePopup + ";return popup?.getBoundingClientRect().width>0 && popup.querySelector('.ant-select-dropdown-list-scrollbar-thumb') && [...popup.querySelectorAll('.ant-select-item-option-content')].some(node=>node.textContent.includes(" + JSON.stringify(label) + "));})()");
    const scroll = await evaluate(`(()=>{const popup=${activePopup};
      const thumb=popup?.querySelector('.ant-select-dropdown-list-scrollbar-thumb');
      return {list:!!popup?.querySelector('.tiny-scrollbar'),virtual:!!thumb,color:thumb&&getComputedStyle(thumb).backgroundColor};})()`);
    assert(scroll.list && scroll.virtual && scroll.color === 'rgb(217, 217, 217)', 'Virtual dropdown tiny scrollbar: ' + JSON.stringify(scroll));
    await evaluate("document.documentElement.classList.add('dark'); document.querySelectorAll('.article-canvas-select-popup').forEach(node=>node.style.setProperty('--ant-color-border','#595959'))");
    await wait("[...document.querySelectorAll('.article-canvas-select-popup')].filter(node=>node.getBoundingClientRect().width>0).some(node=>getComputedStyle(node.querySelector('.ant-select-dropdown-list-scrollbar-thumb')).backgroundColor==='rgb(89, 89, 89)')");
    await evaluate("document.documentElement.classList.remove('dark'); document.querySelectorAll('.article-canvas-select-popup').forEach(node=>node.style.removeProperty('--ant-color-border'))");
    await evaluate("[...(" + activePopup + ").querySelectorAll('.ant-select-item-option-content')].find(node=>node.textContent.includes(" + JSON.stringify(label) + ")).click()");
  }

  await chooseDraft('本机草稿');
  await wait("[...document.querySelectorAll('me-tpc')].some(node=>node.textContent==='本机草稿')");
  await chooseDraft('文章中的版本');
  await wait("[...document.querySelectorAll('me-tpc')].some(node=>node.textContent==='文章版本')");
  await chooseDraft('远程草稿');
  await wait("[...document.querySelectorAll('me-tpc')].some(node=>node.textContent==='远程草稿')");
  await wait("!document.querySelector('[aria-label=\"草稿版本\"]').disabled");
  await wait("![...document.querySelectorAll('button')].find(b=>b.textContent==='保存并返回文章').disabled");
  await new Promise(r => setTimeout(r, 200));
  size = await metrics();
  assert(Math.abs(size.modal.width - 1024) < 2 && Math.abs(size.modal.height - 600) < 2, 'Switch lost fullscreen: ' + JSON.stringify(size));
  assert(await evaluate("!document.querySelector('.article-canvas-workspace-fullscreen .ant-modal-body > .ant-alert, .article-canvas-workspace-fullscreen .ant-modal-body > [role=status]')"), 'Draft switch inserted a top notice');
  const scrollPoint = await evaluate("(()=>{const node=document.querySelector('.article-canvas-ai-pane-body');node.scrollTop=0;const r=node.getBoundingClientRect();return{x:r.right-10,y:r.y+r.height/2,overflow:node.scrollHeight>node.clientHeight};})()");
  assert(scrollPoint.overflow, 'AI panel fixture must overflow');
  await call('Input.dispatchMouseEvent', {
    type: 'mouseWheel',
    x: scrollPoint.x,
    y: scrollPoint.y,
    deltaX: 0,
    deltaY: 180
  });
  await wait("document.querySelector('.article-canvas-ai-pane-body').scrollTop>0");
  await evaluate(`(()=>{const input=document.querySelector('[aria-label="画布标题"]');Object.getOwnPropertyDescriptor(HTMLInputElement.prototype,'value').set.call(input,'退出前的本地修改');input.dispatchEvent(new Event('input',{bubbles:true}));})()`);
  const draftKeys = "new Promise((resolve,reject)=>{const request=indexedDB.open('arte-article-canvas',2);request.onerror=()=>reject(request.error);request.onsuccess=()=>{const db=request.result,transaction=db.transaction('drafts','readonly'),query=transaction.objectStore('drafts').getAllKeys();transaction.oncomplete=()=>{db.close();resolve(query.result);};};})";
  await wait(draftKeys + ".then(keys=>keys.some(key=>String(key).endsWith(':remote-editor')))");
  await evaluate("document.querySelector('.article-canvas-workspace-fullscreen .ant-modal-close').click()");
  await wait("document.body.textContent.includes('保留当前画布修改？')");
  assert(await evaluate("[...document.querySelectorAll('button')].some(button=>button.textContent==='不保存并退出')"), 'Missing exit without saving');
  await new Promise(resolve => setTimeout(resolve, 300));
  if (process.env.CANVAS_EXIT_SCREENSHOT) {
    const png = await call('Page.captureScreenshot', {format: 'png'});
    await writeFile(process.env.CANVAS_EXIT_SCREENSHOT, Buffer.from(png.data, 'base64'));
  }
  await evaluate("[...document.querySelectorAll('button')].find(button=>button.textContent==='不保存并退出').click()");
  await wait("!document.querySelector('.article-canvas-workspace-fullscreen')");
  const remaining = await evaluate(draftKeys);
  assert(!remaining.some(key => String(key).endsWith(':remote-editor')), 'Exit retained current local draft');
  assert(remaining.some(key => String(key).endsWith(':saved-local')), 'Exit removed another draft');
  if (process.env.DRAWIO_BROWSER_TARGET) {
    await call('Emulation.setDeviceMetricsOverride', {width: 1180, height: 820, deviceScaleFactor: 1, mobile: false});
    await evaluate("document.querySelector('#drawio').click()");
    await wait("!!document.querySelector('iframe[title=\"Draw.io 画布编辑器\"]')?.contentDocument?.querySelector('.geDiagramContainer') && !document.body.textContent.includes('正在加载 Draw.io…')");
    await wait("!!document.querySelector('.article-canvas-ai-pane textarea')");
    await new Promise(resolve => setTimeout(resolve, 250));
    const drawioMetrics = () => evaluate(`(()=>{const modal=document.querySelector('.article-canvas-workspace-fullscreen'),editor=modal.querySelector('.article-canvas-workspace-editor'),pane=modal.querySelector('.article-canvas-ai-pane'),frame=modal.querySelector('iframe'),body=pane.querySelector('.article-canvas-ai-pane-body');const m=modal.getBoundingClientRect(),e=editor.getBoundingClientRect(),p=pane.getBoundingClientRect(),f=frame.getBoundingClientRect();return{width:m.width,height:m.height,ratio:e.width/(e.width+p.width),editorHeight:e.height,frameHeight:f.height,bodyRight:getComputedStyle(body).paddingRight,hiddenBar:getComputedStyle(body).scrollbarWidth==='none'&&getComputedStyle(body,'::-webkit-scrollbar').display==='none',iframeBar:getComputedStyle(frame.contentDocument.querySelector('.geDiagramContainer'),'::-webkit-scrollbar').width,hasFrameStyle:!!frame.contentDocument.querySelector('style[data-article-canvas-scrollbars]')};})()`);
    let drawio = await drawioMetrics();
    assert(Math.abs(drawio.width - 1180) < 2 && Math.abs(drawio.height - 820) < 2 && Math.abs(drawio.ratio - 0.8) < 0.02, 'Draw.io fullscreen ratio: ' + JSON.stringify(drawio));
    assert(Math.abs(drawio.frameHeight - drawio.editorHeight) < 2 && drawio.editorHeight > 500, 'Draw.io iframe height: ' + JSON.stringify(drawio));
    assert(drawio.bodyRight === '0px' && drawio.hiddenBar && drawio.iframeBar === '8px' && drawio.hasFrameStyle, 'Draw.io scrollbar styles: ' + JSON.stringify(drawio));
    assert(await evaluate("!document.querySelector('.article-canvas-workspace-fullscreen .ant-modal-header, .article-canvas-workspace-fullscreen .ant-modal-footer, .ant-drawer')"), 'Draw.io kept heading/footer or separate drawer');
    const drawioButtons = await evaluate("[...document.querySelectorAll('.article-canvas-workspace-toolbar button')].map(button=>button.textContent)");
    const toggle = drawioButtons.indexOf('收起 AI 绘图');
    assert(JSON.stringify(drawioButtons.slice(toggle + 1, toggle + 4)) === JSON.stringify(['下载当前源文件', '下载恢复副本', '保存并返回文章']), 'Draw.io toolbar order: ' + JSON.stringify(drawioButtons));
    assert(await evaluate("!!document.querySelector('[aria-label=\"正文封面页\"]')"), 'Draw.io multipage selection lost');
    await evaluate(`(()=>{window.drawioFrame=document.querySelector('iframe[title="Draw.io 画布编辑器"]');window.drawioDocument=window.drawioFrame.contentDocument;window.fixtureDownloads=[];HTMLAnchorElement.prototype.click=function(){if(this.download){fetch(this.href).then(response=>response.text()).then(text=>window.fixtureDownloads.push(text));}};const input=document.querySelector('[aria-label="绘图要求"]');Object.getOwnPropertyDescriptor(HTMLTextAreaElement.prototype,'value').set.call(input,'保留 Draw.io AI 输入');input.dispatchEvent(new Event('input',{bubbles:true}));})()`);
    await evaluate("[...document.querySelectorAll('.article-canvas-workspace-toolbar button')].find(button=>button.textContent==='下载当前源文件').click()");
    await wait("window.fixtureDownloads.length===1");
    assert(await evaluate("window.fixtureDownloads[0].includes('Drawio分栏测试') && window.fixtureDownloads[0].includes('第二页')"), 'Draw.io initial native export');
    const divider = await evaluate("(()=>{const r=document.querySelector('[role=separator]').getBoundingClientRect();return{x:r.x+r.width/2,y:r.y+r.height/2};})()");
    for (const [type, offset, buttons] of [['mousePressed', 0, 1], ['mouseMoved', -160, 1], ['mouseReleased', -160, 0]]) await call('Input.dispatchMouseEvent', {
      type,
      x: divider.x + offset,
      y: divider.y,
      button: 'left',
      buttons
    });
    await new Promise(resolve => setTimeout(resolve, 200));
    drawio = await drawioMetrics();
    assert(drawio.ratio < 0.7 && Math.abs(drawio.frameHeight - drawio.editorHeight) < 2, 'Draw.io drag: ' + JSON.stringify(drawio));
    const drawioRatio = drawio.ratio;
    await evaluate("document.querySelector('[aria-label=\"收起 AI 绘图面板\"]').click()");
    await wait("document.querySelector('.article-canvas-ai-pane').hidden");
    assert(await evaluate("document.querySelector('iframe[title=\"Draw.io 画布编辑器\"]')===window.drawioFrame && window.drawioFrame.contentDocument===window.drawioDocument"), 'Draw.io collapse reloaded iframe');
    await evaluate("[...document.querySelectorAll('.article-canvas-workspace-toolbar button')].find(button=>button.textContent==='AI 绘图').click()");
    await wait("!document.querySelector('.article-canvas-ai-pane').hidden");
    assert(Math.abs((await drawioMetrics()).ratio - drawioRatio) < 0.02, 'Draw.io reopen lost ratio');
    assert(await evaluate("document.querySelector('[aria-label=\"绘图要求\"]').value==='保留 Draw.io AI 输入'"), 'Draw.io reopen lost AI input');
    await call('Emulation.setDeviceMetricsOverride', {width: 1024, height: 600, deviceScaleFactor: 1, mobile: false});
    await new Promise(resolve => setTimeout(resolve, 200));
    drawio = await drawioMetrics();
    assert(Math.abs(drawio.height - 600) < 2 && Math.abs(drawio.frameHeight - drawio.editorHeight) < 2 && drawio.editorHeight > 300, 'Draw.io short viewport: ' + JSON.stringify(drawio));
    await evaluate("[...document.querySelectorAll('.article-canvas-workspace-toolbar button')].find(button=>button.textContent==='下载当前源文件').click()");
    await wait("window.fixtureDownloads.length===2");
    const exported = await evaluate(`(()=>{const cells=xml=>{const document=new DOMParser().parseFromString(xml,'application/xml');return [...document.querySelectorAll('diagram')].map(page=>({id:page.getAttribute('id'),name:page.getAttribute('name'),cells:[...page.querySelectorAll('mxCell')].map(cell=>new XMLSerializer().serializeToString(cell))}));};return{sameDocument:window.drawioFrame.contentDocument===window.drawioDocument,before:cells(window.fixtureDownloads[0]),after:cells(window.fixtureDownloads[1])};})()`);
    // Draw.io 会更新导出时间与视口尺寸，图页、节点和几何数据应保持一致。
    assert(exported.sameDocument && JSON.stringify(exported.before) === JSON.stringify(exported.after), 'Draw.io resize changed document or graph: ' + JSON.stringify(exported));
    await evaluate(`(()=>{window.drawioLoads=[];window.addEventListener('message',event=>{try{const value=typeof event.data==='string'?JSON.parse(event.data):event.data;if(value?.event==='load'&&event.source===document.querySelector('iframe[title="Draw.io 画布编辑器"]')?.contentWindow)window.drawioLoads.push(value);}catch{}});const input=document.querySelector('[aria-label="绘图要求"]');Object.getOwnPropertyDescriptor(HTMLTextAreaElement.prototype,'value').set.call(input,'按主要朝代顺序生成纵向流程图');input.dispatchEvent(new Event('input',{bubbles:true}));})()`);
    await wait("[...document.querySelectorAll('button')].some(button=>button.textContent==='预检本轮资料'&&!button.disabled)");
    await evaluate("[...document.querySelectorAll('button')].find(button=>button.textContent==='预检本轮资料').click()");
    await wait("[...document.querySelectorAll('button')].some(button=>button.textContent==='确认发送并生成'&&!button.disabled)");
    await evaluate("[...document.querySelectorAll('button')].find(button=>button.textContent==='确认发送并生成').click()");
    await wait("[...document.querySelectorAll('button')].some(button=>button.textContent==='采纳到当前草稿'&&!button.disabled)");
    await evaluate("[...document.querySelectorAll('button')].find(button=>button.textContent==='采纳到当前草稿').click()");
    await wait("window.drawioLoads.length>0 && document.body.textContent.includes('撤销本次采纳')");
    await new Promise(resolve => setTimeout(resolve, 250));
    const adoption = await evaluate(`(()=>{const frame=document.querySelector('iframe[title="Draw.io 画布编辑器"]'),frameDocument=frame.contentDocument,container=frameDocument.querySelector('.geDiagramContainer');const texts=frameDocument.createTreeWalker(container,NodeFilter.SHOW_TEXT);let text;while((text=texts.nextNode())&&text.nodeValue?.trim()!=='秦'){}const rect=text?.parentElement?.getBoundingClientRect(),viewport=container.getBoundingClientRect();return{scale:window.drawioLoads.at(-1).scale,labelHeight:rect?.height,firstVisible:!!rect&&rect.bottom>viewport.top&&rect.top<viewport.bottom,page:window.drawioLoads.at(-1).currentPage};})()`);
    console.log('Draw.io AI adoption view', adoption);
    assert(adoption.scale >= 0.75 && adoption.labelHeight >= 10 && adoption.firstVisible, 'Draw.io adoption shrank text or hid beginning: ' + JSON.stringify(adoption));
    assert(Math.abs((await drawioMetrics()).ratio - drawioRatio) < 0.02, 'Adoption changed splitter ratio');
    if (process.env.DRAWIO_SPLIT_SCREENSHOT) {
      const png = await call('Page.captureScreenshot', {format: 'png'});
      await writeFile(process.env.DRAWIO_SPLIT_SCREENSHOT, Buffer.from(png.data, 'base64'));
    }
    console.log('PASS real Draw.io iframe: full viewport, 8:2 splitter, drag/collapse/resize without reload, AI input retention, native XML exports, inner tiny scrollbar and outer hidden scrollbar');
  }
  assert(!errors.length, 'Browser exceptions: ' + errors.join('\n'));
  if (process.env.CANVAS_SPLIT_SCREENSHOT) {
    const png = await call('Page.captureScreenshot', {format: 'png'});
    await writeFile(process.env.CANVAS_SPLIT_SCREENSHOT, Buffer.from(png.data, 'base64'));
  }
  console.log('PASS full viewport, split/drag/state/draft switching, exit and local draft cleanup; hidden AI body scrollbar with wheel scrolling; inner and virtual tiny scrollbars, light/dark');
} finally {
  socket?.close();
  if (child) {
    const done = new Promise(r => child.once('close', r));
    child.kill();
    await done;
  }
  await new Promise(r => fixture.close(r));
  await rm(work, {recursive: true, force: true});
}
