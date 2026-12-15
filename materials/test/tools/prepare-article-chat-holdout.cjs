const fs = require('node:fs');
const {createHash} = require('node:crypto');
const assert = require('node:assert/strict');
const {resolve} = require('node:path');
const {parseArgs} = require('node:util');
const {endpoint,login,logout,post,readAccounts} = require('./clean-pool-common.cjs');
const {values} = parseArgs({options: {
  'base-url': {type: 'string'}, prior: {type: 'string'}, credentials: {type: 'string'}, output: {type: 'string'},
}});
assert(values['base-url'] && values.prior && values.credentials && values.output, 'Specify --base-url, --prior, --credentials and --output');
const output = resolve(values.output);
fs.mkdirSync(output, {recursive: true, mode: 0o700});
const prior=JSON.parse(fs.readFileSync(values.prior));
const source=JSON.parse(fs.readFileSync(resolve(__dirname, '../article-chat-top-k-holdout.json')));
const dataset=new Map(fs.readFileSync(resolve(__dirname, '../dataset.jsonl'),'utf8').trim().split('\n').map(l=>{const row=JSON.parse(l);return [row.id,row]}));
const articles=new Map(JSON.parse(fs.readFileSync(resolve(__dirname, '../corpus-manifest.json'))).articles.map(a=>[a.ref,a]));
const accounts=readAccounts(values.credentials);
const sha=(item)=>createHash('sha256').update(item).digest('hex');
const addRule='请仅据本篇已提供的材料直接回答，用简短条目列出依据。对缺失的信息请明确说明。';
function document(row) {
 const [id,name,size,a,x,b,y,c,z]=row;
 const blocks=[];
 const node = (kind,suffix,text)=>({type:kind,attrs:{nodeId:id.toLowerCase()+'-'+suffix,...(kind==='heading'?{level:2}:{})},content:[{type:'text',text}]});
 const add=(suffix,heading,paragraph)=>{blocks.push(node('heading',suffix+'-title',heading),node('paragraph',suffix,paragraph));};
 add('base','本文范围',name+'本期事务。查询任何数值、角色或时限，请按本期各专门条款执行。以往试行记录可以用于追溯。');
 add('first','本期 '+a,'本期'+name+'的'+a+'为'+x+'。受理时使用该约定，并填写记录；需要临时修改时请另作书面交接。');
 const standby=['预案','窗口备勤','旧版登记','培训演练','操作日志','例外反馈','其他站点','电话登记','试运行','补发演示','历史清单'];
 const alternateValues=['8 件','12 人','06:30','90 天','4 日','15 小时'];
 const filler=(from,to)=>{
  for(let i=from;i<to;i++){
   const field=[a,b,c][i%3];
   const paragraph= i%2===0 ?
    name+standby[i]+'中出现的'+field+'仅供该流程参考。登记表里以 '+alternateValues[i%alternateValues.length]+' 为训练样例，原规则仍按本期专门约定。处理人员应登记来源、审批及交接时间，相关事项由所在区域的文员留档。' :
    '这份'+name+standby[i]+'记录只用于复核期间核对。'+field+'如空白可由协作员登记为待确认。使用旧目录不得代替本期业务规则，超出流程则另行通知。';
   add('filler-'+i,standby[i],paragraph);
  }
 };
 if(size==='长') filler(0,5);
 add('second','本期 '+b,'本期'+name+'必须由'+y+'担任'+b+'，他人只能登记和传递材料。询问责任归属时以此角色为准。');
 if(size==='长') filler(5,11);
 add('third','本期 '+c,'本期'+name+'的'+c+'为'+z+'，该约定适用于正式记录。逾期由值班组在另案登记。');
 return {schemaVersion:'article-tiptap-v1',json:{type:'doc',content:blocks}};
}
(async()=>{
 const base=endpoint(values['base-url']),tokens=new Map(),cases=[],labels=[];
 const existing=fs.existsSync(output+'/created.json')?JSON.parse(fs.readFileSync(output+'/created.json')):{};
 try{
  const owners=[...new Map(prior.cases.map(x=>[x.actor,x])).values()];
  for (const [i,row] of source.fixtures.entries()) {
   const [id,name,size,a,x,b,y,c,z]=row;
   const owner=owners[i%owners.length], scope=owner.target.scope;
   if (!tokens.has(owner.actor)) tokens.set(owner.actor,await login(base,owner.actor,accounts.get(owner.actor)));
   const token=tokens.get(owner.actor);
   const doc=document(row);
   if(!existing[id]){
    const receipt=await post(base,'/article/articles/create',{scope,title:'Top K 留出 · '+name,document:doc},token,'holdout-art-'+sha(source.version+id).slice(0,32));
    const saved=receipt.value;
    if (!saved?.articleId) throw Error('Invalid article creation receipt '+JSON.stringify(Object.keys(saved??receipt)));
    existing[id]={articleId:saved.articleId,revision:saved.revisionNo??1};
    fs.writeFileSync(output+'/created.json',JSON.stringify(existing,null,2),{mode:0o600});
   }
   const target={scope,articleId:existing[id].articleId};
   cases.push({id,actor:owner.actor,target,revision:existing[id].revision,text:'请核对'+name+'本期的'+a+'、'+b+'和'+c+'各是什么？'+addRule,settings:owner.settings});
   labels.push({id,group:'holdout',size,disposition:'answer',values:[x,y,z],nodeIds:['first','second','third'].map(s=>id.toLowerCase()+'-'+s),document:doc.json});
  }
  for(const id of source.existingNegativeCases){
   const q=dataset.get(id),article=articles.get(q.evidence[0].article_ref);
   const match=prior.cases.find(c=>c.target.articleId===article.article_id);
   if(!match) throw Error('Missing fixture owner '+id);
   cases.push({id,actor:match.actor,target:match.target,revision:match.revision,text:q.input.question+addRule,settings:match.settings});
   labels.push({id,group:'negative',disposition:q.expected.disposition,expected:q.expected.reference_answer,points:q.expected.required_points,nodeIds:q.evidence.map(e=>e.node_id)});
  }
  const selected=new Set(['QA-041','QA-042','QA-048','QA-051','QA-056','QA-062','QA-064','QA-066','QA-047']);
  for(const q of prior.cases.filter(c=>selected.has(c.id))){
   cases.push({...q,text:q.text+addRule});
   const r=dataset.get(q.id);
   labels.push({id:q.id,group:'regression',disposition:'answer',expected:r.expected.reference_answer,points:r.expected.required_points,nodeIds:r.evidence.map(e=>e.node_id)});
  }
  fs.writeFileSync(output+'/plan.json',JSON.stringify({version:source.version,cases},null,2),{mode:0o600});
  fs.writeFileSync(output+'/labels.json',JSON.stringify(labels,null,2),{mode:0o600});
  console.log('Prepared',cases.length,'cases',owners.length,'fixture actors');
 } finally{for(const [actor,token] of tokens)await logout(base,actor,token);}
})().catch(e=>{console.error(e.message);process.exitCode=1;});
