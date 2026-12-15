const fs = require('node:fs/promises');
const path = require('node:path');
const {spawn} = require('node:child_process');
const assert = require('node:assert/strict');
const {setTimeout:delay} = require('node:timers/promises');
const {parseArgs} = require('node:util');
const {endpoint,login,logout,readAccounts} = require('../../../materials/test/tools/clean-pool-common.cjs');
const {values,positionals} = parseArgs({allowPositionals:true,options:{
 'backend-url':{type:'string'},'frontend-url':{type:'string'},credentials:{type:'string'},
 plan:{type:'string'},output:{type:'string'},conversation:{type:'string'},chrome:{type:'string'},
}});
assert(values.plan && values.output && values.credentials, 'Specify --plan, --output and --credentials');
const out = path.resolve(values.output);
const frontend = new URL(values['frontend-url']).origin;
assert(['127.0.0.1','localhost','[::1]'].includes(new URL(frontend).hostname), 'Browser acceptance uses a local frontend');
const api=endpoint(values['backend-url']);
const chromePath=values.chrome ?? '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome';
const accountFile=values.credentials;
const pending=new Map();
let messageId=0, socket, chrome, token, profile, caseData;
const steps=[], commands=[]; let activeStep;
function rpc(method, params={}) {
 return new Promise((resolve,reject)=>{
  const id=++messageId;
  pending.set(id,{resolve,reject});
  socket.send(JSON.stringify({id,method,params}));
 });
}
async function evaluate(expression) {
 const r=await rpc('Runtime.evaluate',{expression,awaitPromise:true,returnByValue:true});
 if(r.exceptionDetails) throw Error(r.exceptionDetails.exception?.description??r.exceptionDetails.text);
 return r.result.value;
}
async function wait(read,ms=30000) {
 const deadline=Date.now()+ms;
 do {try {const value=await read();if(value)return value;} catch {} await delay(150);} while(Date.now()<deadline);
 throw Error('Timed out waiting for browser state');
}
const pageHelper=`(() => {
  const visible = e => {const r=e.getBoundingClientRect(); return r.width>0 && r.height>0 && getComputedStyle(e).visibility!=='hidden'};
  const controls = () => [...document.querySelectorAll('button,[role=tab],summary,[role=menuitem],input,textarea')].filter(visible);
  const name=e => [e.getAttribute('aria-label'), e.getAttribute('title'), e.textContent?.trim(), e.placeholder].filter(Boolean).join('|');
  window.arteBrowser = {
    controls:()=>controls().map(name), options:()=>[...document.querySelectorAll('.ant-select-item-option,[role=option]')].filter(visible).map(e=>e.textContent.trim()), text:()=>document.body.innerText,
    scope:()=>{const tab=[...document.querySelectorAll('[role=tab]')].find(e=>name(e).split('|').includes('知识库引用')); const panel=tab?.closest('.ant-tabs');return panel?{width:panel.clientWidth,scrollWidth:panel.scrollWidth}:null},
    choose:(value)=>{const e=[...document.querySelectorAll('.ant-select-item-option,[role=option]')].filter(visible).find(x=>x.textContent.includes(value));if(!e)return false;e.click();return true},
    hit:()=>{const box=[...document.querySelectorAll('input[type=checkbox]')].find(e=>visible(e)&&!e.disabled&&e.closest('label')?.textContent.includes('片段'));if(!box)return false;box.click();return true},
    click:(value)=>{const x=controls().find(e=>name(e).split('|').includes(value));if(!x)return false; if(x.getAttribute('role')==='combobox'){x.dispatchEvent(new MouseEvent('mousedown',{bubbles:true}));} x.click();return true;},
    setLimit:value=>{const x=[...document.querySelectorAll('input[id$="-maxInputTokens"]')].find(visible);
       if(!x)return false;Object.getOwnPropertyDescriptor(HTMLInputElement.prototype,'value').set.call(x,value);x.dispatchEvent(new Event('input',{bubbles:true}));return true;},
    fill:(value,wanted)=>{const x=controls().find(e=>e.tagName==='TEXTAREA'&&name(e).split('|').includes(wanted));
      if(!x)return false;Object.getOwnPropertyDescriptor(HTMLTextAreaElement.prototype,'value').set.call(x,value);x.dispatchEvent(new Event('input',{bubbles:true}));return true;}
  };
})();`;
const click=(value)=>wait(()=>evaluate(`arteBrowser.click(${JSON.stringify(value)})`),12000);
const body=()=>evaluate('arteBrowser.text()');
async function screenshot(name) {
 const {data}=await rpc('Page.captureScreenshot',{format:'png',captureBeyondViewport:false});
 await fs.writeFile(path.join(out,name),Buffer.from(data,'base64'),{mode:0o600});
}
(async()=>{
 await fs.mkdir(out,{recursive:true,mode:0o700});
 const plan=JSON.parse(await fs.readFile(values.plan));
 caseData=plan.cases.find(r=>r.id==='H03');
 token=await login(api,caseData.actor,readAccounts(accountFile).get(caseData.actor));
 profile=await fs.mkdtemp(out+'/chrome-');
 chrome=spawn(chromePath,['--headless=new','--disable-gpu','--no-first-run','--no-default-browser-check',
   '--user-data-dir='+profile,'--remote-debugging-port=0','--window-size=1365,950','about:blank'],{stdio:'ignore'});
 const port=await wait(async()=>Number((await fs.readFile(path.join(profile,'DevToolsActivePort'),'utf8')).split('\n')[0]));
 const target=await (await fetch('http://127.0.0.1:'+port+'/json/new?about:blank',{method:'PUT'})).json();
 socket=new WebSocket(target.webSocketDebuggerUrl);
 await new Promise((accept,reject)=>{socket.onopen=accept;socket.onerror=reject});
 socket.onmessage=({data})=>{
  const event=JSON.parse(data);
  if(event.method==='Network.responseReceived'){
   const url=new URL(event.params.response.url);
   if(url.origin===frontend && /\/ai\/chat\/commands\/(preflight|send|result-evidence)$/.test(url.pathname) || url.origin===frontend && /\/article\/ai\/chat-auto\/(quote|confirm)$/.test(url.pathname)){
    commands.push({path:url.pathname,status:event.params.response.status,id:event.params.requestId});
   }
  }
  const receiver=pending.get(event.id);if(receiver){pending.delete(event.id);event.error?receiver.reject(Error(event.error.message)):receiver.resolve(event.result)}
 };
 await rpc('Page.enable'); await rpc('Network.enable');
 await rpc('Page.addScriptToEvaluateOnNewDocument',{source:`if(location.origin===${JSON.stringify(frontend)}) localStorage.setItem('user_token',${JSON.stringify(token)}); ${pageHelper}`});
 let url=frontend+'/Article?articleId='+caseData.target.articleId;
 if(values.conversation){
   const conversationId=values.conversation;
   assert(/^[a-f0-9-]{36}$/.test(conversationId),'Invalid browser acceptance conversation id');
   const scope=caseData.target.scope;
   url=frontend+'/AI/Chat?'+new URLSearchParams({articleConversation:conversationId,...scope});
 }
 await rpc('Page.navigate',{url});
 await wait(async()=>/梅谷退票/.test(await body()),110000);
 steps.push('打开隔离库文章');
 for(const label of positionals){
  activeStep=label;
  if(label===':ask') {
   assert(await evaluate(`arteBrowser.fill('本期梅谷退票的退款门槛是多少？请只引用选定的正文片段。','输入问题')`));
  } else if(label===':await-answer') {
   await wait(()=>evaluate("arteBrowser.controls().some(name=>name.includes('复制回答'))"),45000);
   await wait(()=>commands.some(call=>call.path.endsWith('/send')&&call.status===200));
   await screenshot('browser-fixed-answer.png');
  } else if(label===':full-route') {
   await wait(()=>evaluate("location.pathname.toLowerCase()==='/ai/chat'"),40000);
   await wait(()=>evaluate("arteBrowser.controls().some(name=>name.includes('复制回答'))"),40000);
   await screenshot('browser-full-chat.png');
  } else if(label===':trial-query') {
   assert(await evaluate(`arteBrowser.fill('本期退款门槛和补签角色是什么？','试检索查询词')`));
  } else if(label===':assert-hit') {
   await wait(async()=>/命中 [1-9]/.test(await body()));
   await wait(()=>evaluate('arteBrowser.hit()'));
  } else if(label===':fixed-label') {
   await wait(async()=>/试检索选定片段/.test(await body()));
  } else if(label===':limit') {
   await wait(()=>evaluate("arteBrowser.setLimit('100')"));
  } else if(label===':assert-capacity') {
   const failed=await wait(()=>commands.find(call=>call.path.endsWith('/preflight')&&call.status>=400&&call.status<500),25000);
   const rejection=JSON.parse((await rpc('Network.getResponseBody',{requestId:failed.id})).body);
   assert.equal(String(rejection.code),'205010');
   assert(!commands.some(call=>call.path.endsWith('/send')),'超限之后出现发送请求');
   await wait(async()=>/输入超过上下文容量/.test(await body()));
   await screenshot('browser-capacity.png');
  } else if(label===':quote-cap') {
   const text=await wait(async()=>{const t=await body(); return t.match(/资料判别费用上限 ([\d.]+) CNY/);});
   assert(Number(text[1])<0.10,'判别报价超过测试上限');
  } else if(label===':assert-evidence') {
   await wait(async()=>/回答来源|实际发送|已发送资料|所选回答资料/.test(await body()),25000);
   await wait(()=>commands.some(call=>call.path.endsWith('/result-evidence')&&call.status===200),25000);
   await screenshot('browser-source-evidence.png');
  } else if(label===':auto-prepared') {
   await wait(async()=>/资料已准备/.test(await body()),30000);
   assert(!commands.some(call=>call.path.endsWith('/send')),'自动选材预检阶段提前发送聊天');
   await screenshot('browser-auto-prepared.png');
  } else if(label===':narrow') {
   await rpc('Emulation.setDeviceMetricsOverride',{width:860,height:900,deviceScaleFactor:1,mobile:false});
   const metrics=await evaluate('arteBrowser.scope()');
   assert(metrics && metrics.width>0 && metrics.scrollWidth<=metrics.width+2,JSON.stringify(metrics));
   steps.push({viewport:860,metrics});
   await screenshot('browser-article-narrow.png');
  } else if(label.startsWith(':choose=')) {
   await wait(()=>evaluate(`arteBrowser.choose(${JSON.stringify(label.slice(8))})`),10000);
  } else {
   await click(label);
  }
  await delay(500);
  steps.push(label);
 }
 await screenshot('browser-current.png');
 const snapshot={steps,commands:commands.map(({path,status})=>({path,status})),text:(await body()).slice(0,2500),controls:await evaluate('arteBrowser.controls()'),options:await evaluate('arteBrowser.options()')};
 await fs.writeFile(out+'/browser-state.json',JSON.stringify(snapshot,null,2),{mode:0o600});
 console.log(JSON.stringify({steps, commands:snapshot.commands, output:out}));
})().catch(async error=>{
 console.error(activeStep,error.message,JSON.stringify(steps));
 if(socket?.readyState===WebSocket.OPEN) console.error(JSON.stringify({text:(await body().catch(()=>'' )).slice(0,1200),controls:await evaluate('arteBrowser.controls()').catch(()=>[])}));
 process.exitCode=1;
}).finally(async()=>{
 socket?.close();chrome?.kill('SIGTERM');
 if(token) await logout(api,caseData.actor,token);
 if(profile){await delay(600);await fs.rm(profile,{recursive:true,force:true,maxRetries:5,retryDelay:100});}
});
