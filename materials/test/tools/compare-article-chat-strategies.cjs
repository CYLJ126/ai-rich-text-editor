const fs = require('node:fs');
const assert = require('node:assert/strict');
const {parseArgs} = require('node:util');
const path = require('node:path');
const {setTimeout:delay} = require('node:timers/promises');
const {endpoint,login,logout,post,readAccounts,readJson} = require('./clean-pool-common.cjs');
const {capture,reserve,cnyUnits} = require('./article-chat-top-k.cjs');
const {values} = parseArgs({options: {
  plan:{type:'string'}, pilot:{type:'string'}, history:{type:'string'}, credentials:{type:'string'},
  output:{type:'string'}, profile:{type:'string',multiple:true}, 'max-cny':{type:'string'},
}});
assert(values.plan && values.pilot && values.history && values.credentials && values.output && values.profile?.length,
  'Specify --plan, --pilot, --history, --credentials, --output and --profile name=url');
const root=path.resolve(values.output);
const accounts=readAccounts(values.credentials);
const allowed=new Set(['baseline','rewrite','branches','rerank','contextual','combined']);
const profiles=values.profile.map(value=>{
  const separator=value.indexOf('=');
  const name=value.slice(0,separator);
  assert(separator>0 && allowed.has(name), 'Unknown strategy profile');
  return [name,endpoint(value.slice(separator+1))];
});
const ids=new Set(['H05','H07','H09','H11','H14','H16']);
const cases=readJson(values.plan).cases.filter(c=>ids.has(c.id));
assert.equal(cases.length,ids.size,'Study requires all six frozen cases');
const {cases:[pilot]}=readJson(values.pilot);
const prior=readJson(values.history);
assert(prior.conversationId,'Missing existing follow-up conversation');
const fixture=readJson(path.resolve(__dirname,'../article-chat-top-k-holdout.json'));
const maximum=cnyUnits(values['max-cny']??'7');
async function ready(base,token,item) {
 const end=Date.now()+95000;
 while(Date.now()<end) {
   const value=await post(base,'/article/ai/chat-version/index',{scope:item.target.scope,articleId:item.target.articleId,revision:item.revision,retry:false},token);
   if(value.state==='DONE')return;
   if(value.state==='FAILED')throw Error('INDEX_FAILED '+item.id);
   await delay(550);
 }
 throw Error('INDEX_TIMEOUT '+item.id);
}
function query(item) {
 const entry=fixture.fixtures.find(f=>f[0]===item.id);
 const [,name,,a,,b,,c]=entry;
 return {...item,text:`请核对${name}本期${a}；分别说明本期${b}；并比较本期${c}。请仅据本篇资料简短作答。`};
}
async function run(name,base) {
 const directory=path.join(root,'variants',name), tokens=new Map();
 fs.mkdirSync(directory,{recursive:true,mode:0o700});
 const hold=reserve(directory,maximum);
 async function session(actor) {
  if(!tokens.has(actor)) tokens.set(actor,login(base,actor,accounts.get(actor)));
  return tokens.get(actor);
 }
 const contextual=['contextual','combined'].includes(name);
 const pending=[];
 try {
  const model=await session(pilot.actor);
  const followup={...pilot,id:'F01',historyMode:'DEFAULT',text:'那稳定节点 ID 有什么用？以及本篇的正文格式是什么？'};
  for(const [item,token] of [[followup,model], ...await Promise.all(cases.map(async item=>[query(item),await session(item.actor)]))]) {
   const isFollow=item.id==='F01';
   try {
    if(contextual)await ready(base,token,item);
    const resources=[{resourceType:'article',resourceId:item.target.articleId,version:String(item.revision),rangeRef:'@retrieve-v1'}];
    const observed=await capture(base,token,item,path.join(directory,item.id+'.json'),resources,item.settings,
      isFollow ? undefined : hold,undefined,isFollow?prior.conversationId:undefined);
    if(!isFollow&&!observed.answer)pending.push(item.id);
    console.log(name,item.id, observed.status?.state??'PREFLIGHT', observed.plan.materials.resolved.length,observed.preflightMs);
   }catch(e){console.error(name,item.id,e.message);pending.push(item.id);}
  }
 }finally{for(const [actor,token] of tokens)await token.then(value=>logout(base,actor,value)).catch(()=>{});}
 if(pending.length)throw Error(name+' pending '+pending.join(','));
}
(async()=>{
 for(const [name,base] of profiles) await run(name,base);
})().catch(e=>{console.error(e.message);process.exitCode=1;});
