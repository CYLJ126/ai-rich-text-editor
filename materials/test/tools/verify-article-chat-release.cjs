const fs = require('node:fs');
const path = require('node:path');
const {parseArgs} = require('node:util');
const assert = require('node:assert/strict');
const {randomUUID} = require('node:crypto');
const {setTimeout:delay} = require('node:timers/promises');
const {endpoint,login,logout,post,readAccounts,readJson} = require('./clean-pool-common.cjs');
const {values} = parseArgs({options: {
  candidate:{type:'string'}, previous:{type:'string'}, 'env-override':{type:'string'},
  'cli-override':{type:'string'}, rollback:{type:'string'}, pilot:{type:'string'},
  credentials:{type:'string'}, output:{type:'string'},
}});
assert(values.pilot && values.credentials && values.output, 'Specify --pilot, --credentials and --output');
const urls={};
if(values.rollback) urls.rollback=endpoint(values.rollback);
else for(const name of ['candidate','previous','env-override','cli-override']) urls[name]=endpoint(values[name]);
const calls=new Map();
const {cases:[item]}=readJson(values.pilot);
const accounts=readAccounts(values.credentials);
const file=path.resolve(values.output);
fs.mkdirSync(path.dirname(file),{recursive:true,mode:0o700});
const {scope,articleId}=item.target;
const journal=fs.existsSync(file)?readJson(file):{key:randomUUID(),createKey:randomUUID(),observedDefaults:{}};
const save=()=>fs.writeFileSync(file,JSON.stringify(journal,null,2),{mode:0o600});
async function request(port,route,input,key) {
 const url=urls[port];
 if(!calls.has(url))calls.set(url,await login(url,item.actor,accounts.get(item.actor)));
 return post(url,route,input,calls.get(url),key);
}
const chat=(port,method,input,key)=>request(port,'/ai/chat/commands/'+method,input,key);
(async()=>{
 save();
 if(!journal.conversationId) {
  const result=await request('candidate','/article/ai/conversations/public-create',{target:item.target,title:'RAG 本地发布续接验收',settings:{assistant:null,tools:[]}},journal.createKey);
  journal.conversationId=result.conversationId;
  save();
 }
 const query={scope,conversationId:journal.conversationId};
 const target={...query,articleId,revision:item.revision};
 const question=item.text+'只根据本篇材料直接作答，限百字。';
 const dynamic={resourceType:'article',resourceId:articleId,version:String(item.revision),rangeRef:'@retrieve-v1'};
 if(values.rollback){
  const port='rollback';
  assert(journal.receipt?.state==='ACCEPTED');
  const before=await chat(port,'status',{...query,operationKey:journal.key});
  assert.equal(before.executionId,journal.receipt.executionId);
  const evidence=await chat(port,'result-evidence',{scope,candidate:{conversationId:query.conversationId,turnId:before.turnId,candidate:{kind:'INVOCATION',executionId:before.executionId}}});
  assert.deepEqual(evidence.sources,journal.plan.materials.included);
  const current=await request(port,'/ai/conversation/getConversationExecutionState',query);
  let rejection;
  await assert.rejects(chat(port,'preflight',{scope,intent:{...journal.intent,conversationVersion:current.version,resources:[dynamic]}}),
    error=>{rejection={status:error.httpStatus,code:error.code};return error.httpStatus>=400;});
  journal.rollback={sameExecution:true,sourceCount:evidence.sources.length,dynamicRetrievalBlocked:rejection};
  save();
  console.log('Rollback preserved prior receipt and citations; feature-off blocked new discovery.');
  return;
 }
 for(const [port,expected] of [['candidate',20],['env-override',10],['cli-override',5],['previous',20]]){
  const result=await request(port,'/article/ai/chat-trial/prepare',{target,question});
  assert.equal(result.topK,expected,`Unexpected Top K on port ${port}`);
  journal.observedDefaults[port]=result.topK;
  console.log('Effective Top K',port,result.topK);
 }
 if(!journal.plan){
  const current=await request('candidate','/ai/conversation/getConversationExecutionState',query);
  const defaults=await chat('candidate','defaults/get',query);
  journal.intent={conversationId:query.conversationId,conversationVersion:current.version,defaultsVersion:defaults.version,
   text:question,assistant:{mode:'NONE',values:[]},tools:{mode:'NONE',values:[]},historyMode:'NONE',resources:[dynamic],...item.settings};
  journal.plan=await chat('candidate','preflight',{scope,intent:journal.intent});
  assert(journal.plan.materials.resolved.length<=20);
  assert(journal.plan.fees.every(f=>f.currency==='CNY') && journal.plan.fees.reduce((s,f)=>s+Number(f.amount),0)<1);
  save();
 }
 const original={...query,operationKey:journal.key};
 const submission={scope,intent:journal.intent,confirmation:journal.plan.confirmation,mode:'ONCE'};
 if(!journal.receipt){
  journal.receipt=await chat('previous','status',original)??await chat('previous','send',submission,journal.key);
  save();
 }
 assert.equal(journal.receipt.state,'ACCEPTED');
 const replay=await chat('candidate','send',submission,journal.key);
 assert.equal(replay.executionId,journal.receipt.executionId);
 assert.equal(replay.turnId,journal.receipt.turnId);
 const final=await chat('previous','status',original);
 assert.equal(final.executionId,replay.executionId);
 for(let attempt=0;attempt<90;attempt++){
  const invocation=await request('candidate','/ai/invocation/getInvocationStatus',{scope,invocationId:replay.executionId});
  if(invocation.state==='SUCCEEDED'&&invocation.budgetState==='SETTLED'){journal.status=invocation;break;}
  assert(!['FAILED','UNKNOWN','CANCELLED','INTERRUPTED'].includes(invocation.state),'unexpected real generation state '+invocation.state);
  await delay(400);
 }
 assert.equal(journal.status?.budgetState,'SETTLED');
 const evidence=await chat('previous','result-evidence',{scope,candidate:{conversationId:query.conversationId,turnId:replay.turnId,candidate:{kind:'INVOCATION',executionId:replay.executionId}}});
 assert.deepEqual(evidence.sources,journal.plan.materials.included);
 journal.result={sourceCount:evidence.sources.length,sameExecutionAcrossVersions:true};
 save();
 console.log('Candidate preflight, previous-binary send, candidate replay, previous-binary evidence, settled once');
})().catch(e=>{console.error(e.message);process.exitCode=1;}).finally(async()=>{
 for(const [url,token] of calls)await logout(url,item.actor,token);
});
