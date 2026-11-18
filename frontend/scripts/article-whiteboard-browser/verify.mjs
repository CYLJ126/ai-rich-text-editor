// 本地浏览器验收：真实 SDK + HTTP + 原生指针事件。不能替代真实平板书写验收。
import {createServer} from 'node:http';
import {spawn} from 'node:child_process';
import {createRequire} from 'node:module';
import {mkdtemp, readFile, rm, writeFile} from 'node:fs/promises';
import {join, extname} from 'node:path';
import {tmpdir} from 'node:os';
import {fileURLToPath} from 'node:url';

const frontend = fileURLToPath(new URL('../../', import.meta.url));
const require = createRequire(join(frontend, 'package.json'));
const {build} = require('esbuild');
const work = await mkdtemp(join(tmpdir(), 'arte-whiteboard-'));
const out = join(work, 'bundle');
await build({
  plugins: [{
    name: 'isolated-http-boundary', setup(builder) {
      builder.onResolve({filter: /^@umijs\/max$/}, () => ({path: 'article-http-boundary', namespace: 'fixture'}));
      builder.onLoad({
        filter: /.*/,
        namespace: 'fixture'
      }, () => ({
        contents: 'export function request(){throw new Error("HTTP is outside this isolated SDK fixture");}',
        loader: 'js'
      }));
    }
  }],
  stdin: {
    loader: 'tsx', resolveDir: frontend, contents: `
import React,{useRef,useState} from 'react';
import {createRoot} from 'react-dom/client';
import {ArticleWhiteboardPrototype} from './src/components/Article/extension/canvas/ArticleWhiteboardPrototype';
import {ArticleWhiteboardEditor} from './src/components/Article/extension/canvas/ArticleWhiteboardEditor';
import {emptyWhiteboard,whiteboardDraft} from './src/components/Article/extension/canvas/whiteboardPrototype';
import {canvasEditorLease} from './src/components/Article/extension/canvas/articleCanvasRecovery';
window.EXCALIDRAW_ASSET_PATH='/article-whiteboard/0.18.1/';
window.canvasEditorLease=canvasEditorLease;
window.readLocal=()=>whiteboardDraft('fixture-author-article');
window.downloads=[];
HTMLAnchorElement.prototype.click=function(){if(this.download) window.downloads.push({name:this.download,href:this.href});};
function Harness(){
 const [open,setOpen]=useState(false);const ref=useRef(null);window.adapter=ref;
 return <><div id="article-scroll" style={{height:200,overflow:'auto'}}><div style={{height:800}}>
 <button id="open" style={{marginTop:300}} onClick={()=>setOpen(true)}>打开原型</button></div></div>
 {['?adapter','?assets'].includes(location.search)?<div style={{height:700}}><ArticleWhiteboardEditor ref={ref} initial={emptyWhiteboard()} fingerDrawing={false} allowAssets={location.search==='?assets'}
   onReady={()=>window.ready=true} onChange={()=>{}} onPen={()=>{}} onInterrupt={reason=>window.interrupted=reason}/></div>:null}
 {open&&<ArticleWhiteboardPrototype draftKey="fixture-author-article" preferenceKey="fixture-finger" onClose={()=>setOpen(false)}/>}</>;
}
createRoot(document.getElementById('root')).render(<Harness/>);
`
  },
  bundle: true, splitting: true, format: 'esm', jsx: 'automatic', outdir: out, write: true, conditions: ['production'],
  alias: {'@': join(frontend, 'src')},
  loader: {'.woff2': 'file'},
  define: {'process.env.NODE_ENV': '"production"', global: 'globalThis'},
});
const fonts = join(frontend, 'node_modules/@excalidraw/excalidraw/dist/prod');
const fixture = createServer(async (request, response) => {
  const path = new URL(request.url, 'http://fixture').pathname;
  try {
    const file = path.startsWith('/article-whiteboard/0.18.1/') ? join(fonts, path.slice('/article-whiteboard/0.18.1/'.length))
      : path.startsWith('/bundle/') ? join(out, path.slice('/bundle/'.length)) : undefined;
    if (file) {
      response.setHeader('Content-Type', {
        '.js': 'application/javascript',
        '.css': 'text/css',
        '.woff2': 'font/woff2'
      }[extname(file)] ?? 'application/octet-stream');
      response.end(await readFile(file));
      return;
    }
    response.setHeader('Content-Type', 'text/html;charset=utf-8');
    response.end('<!doctype html><meta charset="utf-8"><link rel="stylesheet" href="/bundle/stdin.css"><div id="root"></div><script type="module" src="/bundle/stdin.js"></script>');
  } catch {
    response.writeHead(404);
    response.end();
  }
});
let child;
let socket;
const errors = [];
const requests = [];
try {
  await new Promise((resolve, reject) => fixture.once('error', reject).listen(0, '127.0.0.1', resolve));
  child = spawn(process.env.CHROME_PATH ?? '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome', [
    '--headless=new', '--no-first-run', '--disable-background-networking', '--disable-sync', '--no-proxy-server',
    '--host-resolver-rules=MAP tablet.arte.test 127.0.0.1, MAP * ~NOTFOUND, EXCLUDE 127.0.0.1',
    '--disable-component-update', '--remote-debugging-port=0', '--user-data-dir=' + join(work, 'chrome'), 'about:blank',
  ]);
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
  let sequence = 0;
  const pending = new Map();
  socket.on('message', raw => {
    const message = JSON.parse(raw);
    if (message.method === 'Runtime.exceptionThrown') errors.push(message.params.exceptionDetails.exception?.description);
    if (message.method === 'Network.requestWillBeSent') requests.push(message.params.request.url);
    if (!message.id) return;
    const next = pending.get(message.id);
    pending.delete(message.id);
    if (message.error) next.reject(new Error(message.error.message)); else next.resolve(message.result);
  });
  const send = (method, params = {}, sessionId) => new Promise((resolve, reject) => {
    pending.set(++sequence, {resolve, reject});
    socket.send(JSON.stringify({id: sequence, method, params, sessionId}));
  });
  const {targetId} = await send('Target.createTarget', {url: 'about:blank'});
  const {sessionId} = await send('Target.attachToTarget', {targetId, flatten: true});
  const call = (method, params = {}) => send(method, params, sessionId);
  await call('Runtime.enable');
  await call('Network.enable');
  await call('Emulation.setDeviceMetricsOverride', {width: 1180, height: 820, deviceScaleFactor: 1, mobile: false});
  await call('Emulation.setTouchEmulationEnabled', {enabled: true, maxTouchPoints: 5});
  const url = 'http://tablet.arte.test:' + fixture.address().port;

  async function evaluate(expression) {
    const value = await call('Runtime.evaluate', {
      expression,
      returnByValue: true,
      awaitPromise: true,
      userGesture: true
    });
    if (value.exceptionDetails) throw new Error(value.exceptionDetails.exception?.description);
    return value.result.value;
  }

  async function wait(expression) {
    for (let i = 0; i < 300; i++) {
      if (await evaluate(expression)) return;
      await new Promise(resolve => setTimeout(resolve, 50));
    }
    throw new Error('Timed out: ' + expression + '\n' + errors.join('\n'));
  }

  function assert(value, message) {
    if (!value) throw new Error(message);
  }

  await call('Page.navigate', {url: url + '?adapter'});
  await wait('!!window.ready && !!adapter.current');
  const leases = await evaluate("Promise.all([canvasEditorLease('concurrent-fixture','tab-a'),canvasEditorLease('concurrent-fixture','tab-b')])");
  assert(leases.filter(Boolean).length === 1, 'Concurrent local canvas writers were admitted');
  await evaluate(`canvasEditorLease('concurrent-fixture', '${leases[0] ? 'tab-a' : 'tab-b'}', true)`);
  assert(await evaluate("canvasEditorLease('concurrent-fixture','tab-c')"), 'Released canvas lease could not be reacquired');
  await evaluate("canvasEditorLease('concurrent-fixture','tab-c',true)");
  console.log('PASS canvas lease: concurrent IndexedDB writers excluded, release and reacquire');
  assert(await evaluate('!isSecureContext && !crypto.randomUUID'), 'Must use LAN HTTP compatibility path');
  const canvas = await evaluate(`(()=>{const r=document.querySelector('canvas.interactive').getBoundingClientRect();return {x:r.x+400,y:r.y+250};})()`);

  async function pen(type, x, y, pressure = 0.2) {
    await call('Input.dispatchMouseEvent', {
      type, x, y, button: type === 'mouseMoved' ? 'none' : 'left',
      buttons: type === 'mouseReleased' ? 0 : 1, pointerType: 'pen', force: pressure
    });
  }

  await pen('mousePressed', canvas.x, canvas.y);
  for (let i = 1; i <= 20; i++) await pen('mouseMoved', canvas.x + i * 4, canvas.y + Math.sin(i / 3) * 25, i / 20);
  await pen('mouseReleased', canvas.x + 80, canvas.y);
  const source = await evaluate('adapter.current.snapshot()');
  const doc = JSON.parse(source);
  assert(doc.elements.length === 1 && doc.elements[0].type === 'freedraw' && doc.elements[0].points.length > 10, 'Pen stroke missing');
  assert(doc.elements[0].pressures.some(value => value > 0), 'Pen pressure missing');
  await evaluate('adapter.current.undo()');
  await wait('adapter.current.readDraft().document.elements.length===0');
  await evaluate('adapter.current.redo()');
  await wait('adapter.current.readDraft().document.elements.length===1');
  await call('Input.dispatchTouchEvent', {type: 'touchStart', touchPoints: [{x: canvas.x, y: canvas.y, id: 22}]});
  await call('Input.dispatchTouchEvent', {
    type: 'touchMove',
    touchPoints: [{x: canvas.x + 60, y: canvas.y + 30, id: 22}]
  });
  await call('Input.dispatchTouchEvent', {type: 'touchEnd', touchPoints: []});
  assert(await evaluate('adapter.current.readDraft().document.elements.length===1 && adapter.current.getView().panX!==0'), 'Finger must pan without ink');
  const zoom = await evaluate('adapter.current.getView().zoom');
  await call('Input.dispatchTouchEvent', {
    type: 'touchStart',
    touchPoints: [{x: canvas.x, y: canvas.y, id: 22}, {x: canvas.x + 100, y: canvas.y, id: 23}]
  });
  await call('Input.dispatchTouchEvent', {
    type: 'touchMove',
    touchPoints: [{x: canvas.x - 50, y: canvas.y, id: 22}, {x: canvas.x + 150, y: canvas.y, id: 23}]
  });
  await call('Input.dispatchTouchEvent', {type: 'touchEnd', touchPoints: []});
  assert(await evaluate(`adapter.current.getView().zoom>${zoom}`), 'Pinch zoom missing');
  await pen('mousePressed', canvas.x + 120, canvas.y + 100);
  await pen('mouseMoved', canvas.x + 150, canvas.y + 120);
  await evaluate("document.querySelector('canvas.interactive').dispatchEvent(new PointerEvent('pointercancel',{pointerId:1,pointerType:'pen',bubbles:true}))");
  await wait('!!window.interrupted');
  await evaluate('adapter.current.snapshot()');
  const png = await evaluate('(async()=>{const blob=await adapter.current.exportPreview();return {size:blob.size,type:blob.type};})()');
  assert(png.size > 100 && png.type === 'image/png', 'PNG export missing');
  await evaluate(`adapter.current.load(${JSON.stringify(source)})`);
  await wait('adapter.current.readDraft().document.elements.length===1');
  assert(await evaluate(`adapter.current.readDraft().document.elements[0].id===${JSON.stringify(doc.elements[0].id)}`), 'Native import lost stable ID');
  await evaluate("adapter.current.restoreView({zoom:0.8,panX:31,panY:42,activeTool:'selection'})");
  await wait("adapter.current.getView().panX===31 && adapter.current.getView().activeTool==='selection'");
  await evaluate('adapter.current.dispose()');
  assert(await evaluate("(()=>{try{adapter.current.getView();return false;}catch{return true;}})()"), 'Disposed adapter remained active');
  console.log('PASS actual SDK: HTTP pen/pressure, undo/redo, finger pan, cancellation, PNG and native round trip');

  await call('Page.navigate', {url: url + '?assets'});
  await wait('!!window.ready && !!adapter.current');
  const imageResult = await evaluate(`(async()=>{
    const canvas=document.createElement('canvas');canvas.width=20;canvas.height=10;
    const context=canvas.getContext('2d');context.fillStyle='#0055ff';context.fillRect(0,0,20,10);
    const original=${JSON.stringify(doc.elements[0])};
    const element={...original,id:'image-element',type:'image',fileId:'image-file',status:'saved',scale:[1,1],crop:null,x:0,y:0,width:80,height:40,angle:0};
    delete element.points;delete element.pressures;delete element.simulatePressure;delete element.lastCommittedPoint;
    await adapter.current.load(JSON.stringify({type:'excalidraw',version:2,source:'arte-article',appState:{viewBackgroundColor:'#ffffff'},elements:[element],
      files:{'image-file':{id:'image-file',mimeType:'image/png',created:0,dataURL:canvas.toDataURL('image/png')}}}));
    const snapshot=JSON.parse(await adapter.current.snapshot());
    const blob=await adapter.current.exportPreview();const bitmap=await createImageBitmap(blob);
    const preview=document.createElement('canvas');preview.width=bitmap.width;preview.height=bitmap.height;
    const pixels=preview.getContext('2d');pixels.drawImage(bitmap,0,0);const data=pixels.getImageData(0,0,bitmap.width,bitmap.height).data;
    let blue=0;for(let i=0;i<data.length;i+=4){if(data[i+2]>200&&data[i]<30)blue++;}
    return {files:Object.keys(snapshot.files),type:snapshot.elements[0].type,blue};
  })()`);
  assert(imageResult.files.includes('image-file') && imageResult.type === 'image' && imageResult.blue > 10, 'Native whiteboard image or exported pixels were lost');
  console.log('PASS actual SDK assets: native PNG rehydration, snapshot and preview pixels');

  await call('Page.navigate', {url});
  await wait("!!document.getElementById('open')");
  await evaluate("document.getElementById('article-scroll').scrollTop=280;document.getElementById('open').focus();document.getElementById('open').click()");
  await wait("[...document.querySelectorAll('button')].some(b=>b.textContent==='导入原生文件'&&!b.disabled)");
  await evaluate(`(()=>{const file=new File([${JSON.stringify(source)}],'draft.excalidraw',{type:'application/json'});const data=new DataTransfer();data.items.add(file);const input=document.querySelector('input[type=file]');input.files=data.files;input.dispatchEvent(new Event('change',{bubbles:true}));})()`);
  await wait('(async()=>!!(await window.readLocal())?.document.elements.length)()');
  await evaluate("[...document.querySelectorAll('button')].find(b=>b.textContent==='下载原生文件').click()");
  await wait('window.downloads.length===1');
  const exported = await evaluate('(async()=>JSON.parse(await (await fetch(window.downloads[0].href)).text()))()');
  assert(exported.elements[0].id === doc.elements[0].id, 'Workspace export lost source');
  await evaluate("[...document.querySelectorAll('button')].find(b=>b.textContent==='返回文章').click()");
  await wait("!document.querySelector('[aria-label=\"手绘白板原型\"]')");
  assert(await evaluate("document.getElementById('article-scroll').scrollTop===280 && document.activeElement.id==='open'"), 'Return scroll/focus changed');
  await call('Page.reload');
  await wait("!!document.getElementById('open')");
  await evaluate("document.getElementById('open').click()");
  await wait("document.body.textContent.includes('已恢复本机白板草稿')");
  assert((await evaluate('window.readLocal()')).document.elements[0].id === doc.elements[0].id, 'Reload lost local source');
  assert(!requests.some(request => /^https?:/.test(request) && !request.startsWith(url)), 'Unexpected external SDK resource request');
  assert(errors.length === 0, 'Browser exceptions: ' + errors.join('\n'));
  console.log('PASS actual workspace: local IndexedDB, native import/download, close scroll/focus, reload recovery, local assets');
  if (process.env.ARTE_WHITEBOARD_SCREENSHOT) {
    await wait("[...document.querySelectorAll('button')].some(b=>b.textContent==='导入原生文件'&&!b.disabled)");
    const screenshot = await call('Page.captureScreenshot', {format: 'png'});
    await writeFile(process.env.ARTE_WHITEBOARD_SCREENSHOT, Buffer.from(screenshot.data, 'base64'));
  }
  await evaluate("window.originalPut=IDBObjectStore.prototype.put;IDBObjectStore.prototype.put=function(){throw new DOMException('fixture quota','QuotaExceededError')}");
  await evaluate("[...document.querySelectorAll('button')].find(b=>b.textContent==='返回文章').click()");
  await wait("document.body.textContent.includes('退出前保留白板')");
  assert(await evaluate("Number(getComputedStyle(document.querySelector('.ant-modal-wrap')).zIndex)>2000"), 'Failure recovery dialog hidden behind workspace');
  assert(await evaluate("!!document.querySelector('[aria-label=\"手绘白板原型\"]')"), 'Storage failure closed workspace');
  await evaluate("[...document.querySelectorAll('.ant-modal button')].find(b=>b.textContent==='继续编辑').click();IDBObjectStore.prototype.put=window.originalPut");
  console.log('PASS local storage failure: workspace retained, recovery dialog visible, continue editing');
  await writeFile(join(work, 'result.json'), JSON.stringify({png, requests, errors}, null, 2));
} finally {
  socket?.close();
  if (child) {
    const done = new Promise(resolve => child.once('close', resolve));
    child.kill();
    await done;
  }
  await new Promise(resolve => fixture.close(resolve));
  await rm(work, {recursive: true, force: true});
}
